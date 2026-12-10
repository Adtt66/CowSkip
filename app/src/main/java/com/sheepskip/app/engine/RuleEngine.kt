package com.sheepskip.app.engine
import com.sheepskip.app.data.DiagnosticWork
import com.sheepskip.app.data.RunLog

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.sheepskip.app.data.LearnCandidate
import com.sheepskip.app.data.Settings
import com.sheepskip.app.data.SkipRecord
import com.sheepskip.app.data.Store
/**
 * 「启动 / 打开 / 下载」这类按钮点了就是替用户做决定，一律不碰。
 *
 * 广告素材里的「启动」按钮经常就躺在跳过区附近 —— 彩云天气的 QQ音乐素材就是
 * 「QQ音乐-听我想听 + 启动」紧挨着跳过角标。
 */
private val DANGER_CTA_WORDS = listOf(
    "启动", "打开", "下载", "立即", "进入", "安装", "领取", "同意", "确认", "查看详情", "更多"
)

internal object XunleiSplashClick {
    const val PACKAGE = "com.xunlei.downloadprovider"
    private val countdownLabel = Regex("[0-9]{1,2}\\s*[|｜]\\s*跳[过過]")

    // 与原生宿主共用停用入口，旧链也不得重新叠加已撤销的迅雷限制。
    fun applies(pkg: String, category: RuleCategory): Boolean = SplashNodeClickPolicy.applies(pkg, category)

    fun allowsAction(action: ActionKind): Boolean = action == ActionKind.CLICK || action == ActionKind.CLICK_NODE

    fun hasSkipLabel(text: CharSequence?, desc: CharSequence?): Boolean {
        fun normalize(value: CharSequence?): String? = value?.toString()?.trim()?.let {
            if (countdownLabel.matches(it)) "跳过" else it
        }
        // ID 和纯倒计时单独都不是按钮语义；有冲突文案（如广告详情）也不点。
        return GlobalSplashPolicy.evidence(normalize(text), normalize(desc), null) == GlobalSplashPolicy.Evidence.TEXT
    }
}

internal fun NodeSnap.isConfirmedEmptyWindow(): Boolean =
    realChildCount == 0 && children.isEmpty() && childrenComplete

/** 活动根即使有同一窗 ID，也不等于已读过窗口列表中的根。 */
internal inline fun <N : Any> readScanWindowRoot(id: Int, knownId: Int?, known: N?, read: () -> N?): N? =
    if (id >= 0 && id == knownId && known != null) known else read()

/** 只认已验证的单个应用窗；其它应用窗即使归属未知，也保留原选窗路径。 */
internal inline fun <W> hasSingleScanWindow(windows: List<W>, rootId: Int?,
    isApplication: (W) -> Boolean, id: (W) -> Int): Boolean {
    if (rootId == null || rootId < 0) return false
    var found = false
    for (w in windows) {
        if (!isApplication(w)) continue
        if (found || id(w) != rootId) return false
        found = true
    }
    return found
}

/**
 * 跳过引擎: 规则匹配 + 动作执行 + 自学习。
 */
class RuleEngine(
    private val service: AccessibilityService,
    private val settings: Settings,
    private val repo: RuleRepository,
    private val store: Store,
    private val onSkip: (SkipRecord, Boolean) -> Unit,
    private val onLearn: (LearnCandidate) -> Unit,
    private val onRuleHit: (SkipRecord) -> Unit = {}
) {
    /**
     * 引擎自己的线程，**不用主线程**。
     *
     * 2026-11-14 对照 GKD 实测（中国移动）：
     *   GKD 启动 00:33:30.538 → 00:33:31.400 命中 `video_time_skip`「3 跳过」并点掉，
     *   全程 0.9 秒；我们同一件事 5.4 秒，而且树里连 `video_time_skip` 都没有。
     *
     * 差别不在 API —— 两边都用 `rootInActiveWindow`，GKD 也没有 getWindows。
     * 差别在**跑在哪个线程**：GKD 的 consumeEvent 在 `pool-3-thread-1`、读树在
     * `Dispatchers.IO`，全在后台；我们整个 run() 挂在主线程 Handler 上，
     * 而里面全是跨进程调用（rootInActiveWindow、逐节点 getChild、dispatchGesture）。
     * 主线程一堵，无障碍事件分发还排在同一个队列后面 —— 越等越慢，
     * 5.4 秒是这么堆出来的，不是系统慢。
     *
     * 引擎的所有状态本来就只在 handler 线程访问，换成单线程 Looper 后仍是串行，不需加锁。
     * 提示语侧由 SkipService.showSkipToast 内部 post 到主线程，不受影响。
     */
    private val engineThread = android.os.HandlerThread("sheep-engine").apply { start() }
    private val handler = Handler(engineThread.looper)
    private val gestureCallbackHandler = Handler(Looper.getMainLooper())
    private val gkdHostDelegate = lazy {
        GkdExecutionHost(service, settings, repo,
            allowed = { !disposed && !com.sheepskip.app.priv.AutomationRuntime.selected &&
                !paymentSuspended && !settings.silentMode && screenWorkAllowed() &&
                (service as? com.sheepskip.app.SkipService)?.directMarkActive != true },
            // Native GKD filters IME event metadata; never drop the selected IME's settings app wholesale.
            selectedInputMethod = { imePackages.selectedAppId },
            actionAllowed = { rule, node ->
                val owner = node.packageName?.toString().orEmpty()
                val financial = service as? com.sheepskip.app.SkipService
                val permitted = !com.sheepskip.app.SkipService.isFinancialHost(owner) ||
                    (rule.category == RuleCategory.SPLASH && financial?.financialLaunchAllowed(owner, node.windowId) == true)
                /* 2026-12-04: native GKD wins. Retained for comparison, not stacked on native actions:
                val nodeAction = rule.actionKind.isNodeOnly ||
                    ((rule.actionKind == ActionKind.CLICK || rule.actionKind == ActionKind.LONG_CLICK) && node.isClickable)
                val typingSafe = nodeAction || !imeVisible()
                val xunleiSafe = !XunleiSplashClick.applies(owner, rule.category) ||
                    (node.isClickable && XunleiSplashClick.hasSkipLabel(node.text, node.contentDescription))
                allowedWindow && typingSafe && xunleiSafe && (!GlobalSplashPolicy.guardsBroadTarget(rule) || run {
                    val bounds = Rect().also(node::getBoundsInScreen)
                    GlobalSplashPolicy.broadTargetRejection(rule, screenW, screenH,
                        GlobalSplashPolicy.Box(bounds.left, bounds.top, bounds.right, bounds.bottom),
                        node.text?.toString(), node.contentDescription?.toString(), node.viewIdResourceName) == null
                })
                */
                permitted && (service as? com.sheepskip.app.SkipService)?.directMarkActive != true
            },
            completed = completed@{ rule, top, result, route, recordSession ->
                // Native `none` acknowledges recognition for prerequisites, not a physical skip.
                if (!result.result || result.action == "none") return@completed
                val owner = top.appId
                val activity = top.activityId
                val record = SkipRecord(pkg = owner, appVersion = com.sheepskip.app.data.AppVersions.of(service, owner),
                    appName = AppNames.get(service, owner), time = System.currentTimeMillis(),
                    category = when (rule.category) { RuleCategory.SPLASH -> "splash"; RuleCategory.POPUP -> "popup"; RuleCategory.INAPP -> "inapp" },
                    matchDesc = route, ruleId = rule.id, groupName = rule.groupName, source = "rule",
                    skipType = if (rule.isUnifiedGlobalSplash) Settings.GLOBAL_SPLASH_TYPE else rule.skipType,
                    splashSession = if (rule.category == RuleCategory.SPLASH) recordSession else "")
                RunLog.event("action.result", "pkg" to owner, "ruleId" to rule.id,
                    "action" to result.action, "success" to result.result, "method" to "gkd_native", "activity" to activity)
                post {
                    lastAutoActionAt = System.currentTimeMillis()
                    runCatching { onRuleHit(record) }.onFailure { RunLog.w("HIT save failed: ${it.javaClass.simpleName}") }
                    if (ActionFeedbackPolicy.isRecordable(rule))
                        onSkip(record, ActionFeedbackPolicy.shouldPrompt(rule.category, rule.skipType))
                }
            })
    }
    private val gkdHost get() = synchronized(gkdHostDelegate) {
        gkdHostDelegate.value.also { if (disposed) it.close() }
    }

    private class NativeServiceEvent(val event: AccessibilityEvent,
        val activity: (String?, String?) -> String?, val captureSince: Long) : AutoCloseable {
        val key = li.gkd.app.matching.input.MatchEventKey(
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
                li.gkd.app.matching.input.MatchEventKind.Content else li.gkd.app.matching.input.MatchEventKind.WindowState,
            event.packageName?.toString().orEmpty(), event.className?.toString().orEmpty())
        @Suppress("DEPRECATION") override fun close() { event.recycle() }
    }
    private val nativeIngress = GkdServiceEventQueue<NativeServiceEvent>(64, { it.key }, { it.close() },
        post = { handler.post(it) },
        consume = { owned, current ->
            if (current() && !disposed && !paymentSuspended && !settings.silentMode && screenWorkAllowed()) {
                if (owned.event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
                    onUserClick(owned.event) { current() && settings.captureSince == owned.captureSince }
                } else {
                    val activity = if (owned.event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
                        owned.activity(owned.key.appId, owned.key.name) else null
                    if (current()) gkdHost.event(owned.event, activity)
                }
            }
        },
        onFailure = { RunLog.w("GKD ingress failed: ${it.javaClass.simpleName}") })

    /** One bounded queue before handler.post; recording source reads use the same background lane. */
    @Suppress("DEPRECATION")
    fun enqueueNativeEvent(event: AccessibilityEvent, activity: (String?, String?) -> String?) {
        if (!GkdExecutionHost.READY_FOR_DEVICE || disposed || paymentSuspended ||
            settings.silentMode || !screenWorkAllowed()) return
        nativeIngress.offer(accept = { !disposed && !paymentSuspended && !settings.silentMode && screenWorkAllowed() }) {
            NativeServiceEvent(AccessibilityEvent.obtain(event), activity, settings.captureSince)
        }
    }
    private val mergedScanWake = RuleScanRequests(System::currentTimeMillis,
        { task, delay ->
            if (handler.postDelayed(task, delay)) RunLog.countWork(DiagnosticWork.SCAN_QUEUED)
        }, handler::removeCallbacks)
    private var drainingScan = false
    private var externalScan = false
    private var externalScanPending = false
    private var realEventScan = false
    private var realEventPending = false
    private var splashEventPending: String? = null
    private var splashEventScan: String? = null
    private var confirmedContentWindowId = -1
    private var emptyContentRevision: Int? = null
    private var emptyContentRules: List<Rule>? = null
    private val globalSplashBudget = GlobalSplashPolicy.Budget()
    private var netdiskIndexProbed = false
    private var splashRuleWaiting = false
    private var splashRuleMatched = false
    /** Per-pass read failure: a timeout is never a normal rule miss or a fallback handoff. */
    private var fallbackReadUnavailable = false
    private var nativeFollowUpUntil = 0L
    private val zeroCooldownCompleted = java.util.Collections.newSetFromMap(
        java.util.IdentityHashMap<RuleActionState, Boolean>())
    private val queriedActionDelays = java.util.Collections.newSetFromMap(
        java.util.IdentityHashMap<RuleActionState, Boolean>())
    private val incompleteLiveRules = hashSetOf<String>()
    @Volatile private var paymentSuspended = false
    private var ruleWake: Runnable? = null
    private var ruleWakeAt = Long.MAX_VALUE
    private var ruleWakeInput = 0L
    private var ruleWakeSession = 0L

    /** 只合并查询意图，前台/Activity/输入状态仍按原事件顺序提交。 */
    private fun requestActionRescan() = requestScan(false, null, false)

    @Suppress("UNUSED_PARAMETER")
    private fun requestScan(force: Boolean, delayedRule: Rule?, external: Boolean, allowLegacy: Boolean = external,
        splashEventPkg: String? = null) {
        if (Looper.myLooper() != handler.looper) {
            post { requestScan(force, delayedRule, external, allowLegacy, splashEventPkg) }
            return
        }
        if (!screenWorkAllowed()) requestScreenReconcile("scan-paused")
        if (disposed || !screenWorkAllowed() || paymentSuspended || settings.silentMode) {
            noteGate("scan disposed=$disposed paused=$paused pay=$paymentSuspended silent=${settings.silentMode}")
            return
        }
        // Old scanner is retained but inactive for the entire native session, even on a miss.
        if (GkdExecutionHost.READY_FOR_DEVICE) return
        val now = System.currentTimeMillis()
        if (external) {
            realEventPending = true
            nativeFollowUpUntil = now + FOLLOW_UP_MS
            zeroCooldownCompleted.clear()
        }
        if (allowLegacy) externalScanPending = true
        if (splashEventPkg != null) splashEventPending = splashEventPkg
        if (pendingAction != null) {
            actionScanPending = true
            return
        }
        mergedScanWake.request {
            externalScan = externalScanPending
            externalScanPending = false
            realEventScan = realEventPending
            realEventPending = false
            splashEventScan = splashEventPending
            splashEventPending = null
            if (!disposed && screenWorkAllowed() && !paymentSuspended && !settings.silentMode) {
                scanScreenRevision = screenTransitions.revision
                drainingScan = true
                try { run(force, null) } finally {
                    drainingScan = false
                    externalScan = false
                    realEventScan = false
                    splashEventScan = null
                }
            } else {
                noteGate("scan-merged disposed=$disposed paused=$paused pay=$paymentSuspended silent=${settings.silentMode}")
            }
        }
    }

    private fun cancelRuleWork() {
        clearContentWindow()
        ruleWake?.let(handler::removeCallbacks)
        ruleWake = null
        ruleWakeAt = Long.MAX_VALUE
        mergedScanWake.clear()
        deferredScan.clear()
        realEventPending = false
        splashEventPending = null
        externalScanPending = false
        actionScanPending = false
        pendingNativeMatchDelays.clear()
        cancelActionDelays()
    }

    fun setPaymentQuiet(on: Boolean) {
        if (paymentSuspended == on) return
        paymentSuspended = on
        if (on) nativeIngress.invalidate()
        if (on && gkdHostDelegate.isInitialized()) gkdHost.pause()
        post {
            if (paymentSuspended) cancelRuleWork()
            else if (!paused && !disposed) {
                if (GkdExecutionHost.READY_FOR_DEVICE) gkdHost.resume()
                else requestScan(true, null, true)
            }
        }
    }

    /** Explicit home pause/resume cancels native work now, without waiting for another app event. */
    fun onSilentModeChanged() {
        if (settings.silentMode) {
            nativeIngress.invalidate()
            if (!disposed && gkdHostDelegate.isInitialized()) gkdHost.pause()
        }
        post {
            if (disposed) return@post
            cancelRuleWork()
            if (!settings.silentMode && !paymentSuspended && screenWorkAllowed()) {
                if (GkdExecutionHost.READY_FOR_DEVICE) gkdHost.resume()
                else requestScan(true, null, true)
            }
        }
    }

    fun onRulesChanged() {
        if (Looper.myLooper() != handler.looper) { post { onRulesChanged() }; return }
        if (gkdHostDelegate.isInitialized()) gkdHost.rulesChanged()
        cancelRuleWork()
        if (!paused && !paymentSuspended && !disposed) requestScan(true, null, true)
    }

    /** 一个最早到期任务；到期仅重算当前规则资格，查询仍走同一合并入口。 */
    private fun scheduleRuleWake(at: Long) {
        val now = System.currentTimeMillis()
        if (paused || paymentSuspended || disposed) return
        val pkg = currentPkg
        val session = sessionStart
        val input = lastUserInputAt
        if (ruleWake != null && ruleWakeInput == input && ruleWakeSession == session && at >= ruleWakeAt) return
        ruleWakeInput = input
        ruleWakeSession = session
        ruleWake?.let(handler::removeCallbacks)
        val task = Runnable {
            ruleWake = null
            ruleWakeAt = Long.MAX_VALUE
            if (paused || paymentSuspended || disposed || settings.silentMode ||
                currentPkg != pkg || sessionStart != session || lastUserInputAt != input) return@Runnable
            requestScan(false, null, false)
        }
        ruleWake = task
        ruleWakeAt = at
        handler.postDelayed(task, at - now)
    }

    private fun hasNativeRules(pkg: String?): Boolean = pkg != null &&
        (repo.gkdByApp[pkg]?.any { it.nativeScopeId != null } == true ||
            repo.gkdGlobal.any { it.nativeScopeId != null })

    private fun nativeActiveUntil(rule: Rule): Long = maxOf(nativeFollowUpUntil,
        if (rule.forcedTimeMs > 0L) rule.wakeAt + rule.matchDelayMs + rule.forcedTimeMs else 0L)
    @Volatile private var disposed = false

    internal suspend fun awaitNativeStopped() {
        val previous = synchronized(gkdHostDelegate) {
            if (gkdHostDelegate.isInitialized()) gkdHostDelegate.value else null
        }
        previous?.awaitClosed()
    }

    fun dispose() {
        synchronized(gkdHostDelegate) {
            disposed = true
            if (gkdHostDelegate.isInitialized()) gkdHostDelegate.value.close()
        }
        nativeIngress.close()
        handler.removeCallbacksAndMessages(null)
        engineThread.quit()
        if (rootExecutorDelegate.isInitialized()) rootExecutor.shutdown()
    }

    /**
     * 把一次事件处理投到引擎线程。
     *
     * 无障碍回调（`onAccessibilityEvent`）跑在主线程上，而 `run()` 里全是跨进程调用
     * （`rootInActiveWindow`、逐节点 `getChild`、`dispatchGesture`）。原来三个入口
     * 是**直接同步调用**的，主线程最多要等 `ROOT_READ_TIMEOUT_MS`（500ms）一次；
     * 事件一多（相册缩略图加载、微信列表刷新）就会累计到 ANR 阈值。
     *
     * 2026-11-18 实测：v637 装机后开相册，主线程栈停在
     * `FutureTask.get ← readNodeWithTimeout ← onAccessibilityEvent`，
     * 系统弹「牛跳跳没有响应」（anr_9616_2026-11-18-21-16-57）。
     *
     * 修法照 GKD：事件只在主线程做**字段拷贝**，所有读写都回到引擎这唯一的线程。
     * 引擎状态本来就只在 handler 线程访问，串行投递不改变语义，也不需要加锁。
     */
    fun post(task: () -> Unit) {
        handler.post(task)
    }

    // 事件携带的页面状态不可取消或重排；查询意图由requestScan合并。
    @Suppress("UNUSED_PARAMETER")
    fun postScanEvent(key: String, task: () -> Unit) {
        post(task)
    }

    @Volatile var learnedRules: List<Rule> = emptyList()
    @Volatile var userRules: List<Rule> = emptyList()

    /*
     * ★ 这两个字段必须 @Volatile（2026-11-21，小程序候选过滤 why=6 的真因）。
     *
     * `onWindowStateChanged` 在主线程/handler 里写它们，而 `collectCandidates`
     * 是在 run() 的另一个线程里读 —— 没有 volatile，读线程可能拿到**旧值**：
     *   15:48:49.804  WIN act=...AppBrandPluginUI
     *   15:48:49.804  RUN enter（同一毫秒）
     *   15:48:49.810  REJ gkd:com.tencent.mm:10 why=6（activityIds 不匹配）
     * 于是「进入小程序」永远判不成，第 10 组（开屏广告-微信小程序）被 activityIds 拒掉。
     */
    @Volatile
    private var currentPkg: String? = null
    @Volatile
    private var currentActivity: String? = null
    /*
     * currentActivity 是**哪个应用**的 Activity（2026-11-25）。
     *
     * 只记类名不够：从迅雷切到招商银行时，如果这次窗口事件没带类名，
     * currentActivity 会继续留着迅雷的 `frame.MainTabActivity` ——
     * 日志实测 `CLICK-OK pkg=cmb.pb ... act=com.xunlei.downloadprovider.frame.MainTabActivity`。
     *
     * 后果不是误点（activityIds 只会更严），而是**漏跳**：
     * 声明了 activityIds 的规则在切应用后的头几轮会被判「不在目标页面」。
     * 有了归属包名，切应用时就能把别人的 Activity 名干净地丢掉。
     */
    @Volatile
    private var currentActivityPkg: String? = null
    private var lastForegroundPkg: String? = null

    /**
     * 写 currentActivity 的唯一入口（顺带记下它属于哪个包）。
     *
     * 直接把 `currentActivity = x` 散在各处，就没人负责「这个值是不是上个应用的」。
     */
    private fun setCurrentActivity(act: String?, ownerPkg: String?) {
        val owner = if (act.isNullOrEmpty()) null else ownerPkg
        if (act != currentActivity || owner != currentActivityPkg) {
            clearContentWindow()
            cancelActionDelays()
        }
        currentActivity = act
        currentActivityPkg = owner
    }

    /**
     * 最后一次「真正的应用窗口事件」的时刻。
     *
     * 桌面 / 系统界面 / 白名单这些分支都直接 return, 不更新它 —— 所以它天然就是
     * 「上一次真的在应用里」的时间。从后台切回来时用它和现在比, 就知道隔了多久。
     */
    private var lastWinEventAt = 0L
    /**
     * 最近一次「任何」无障碍事件（窗口变化 / 内容变化）的时刻。
     *
     * 2026-11-15 重构：这一版起，「还要不要继续扫」不再看「应用启动了几秒」，
     * 而看「最近还有没有事件」。语义对齐 GKD 的 `followUpWindowMillis = 3000` ——
     * 事件来一次，就给 3 秒的重试窗口；3 秒没有新事件，说明这一屏已经稳定，收工。
     *
     * 时间窗口猜的是「界面可能还没渲染完」，但应用启动 2 秒就渲染完的、10 秒才渲染完的
     * 都有，用启动时刻去猜必然两头不讨好：猜短了漏跳（中国移动），猜长了白扫（耗电）。
     * 事件驱动的「渲染完成会发 CONTENT_CHANGED」才是真信号。
     */
    private var lastAnyEventAt = 0L
    /** 最后一次回到桌面的时刻。桌面事件紧接着应用启动窗口 = 从桌面冷启动，不是后台切回。 */
    private var leftToLauncherAt = 0L
    /** 当前会话属于哪个应用 (见 startSession) */
    private var sessionPkg: String? = null
    private var sessionStart = 0L
    /** 上一次盲点开屏的时刻（一次会话只点一次，见 maybeBlindSplashTap） */
    private var lastBlindTapAt = 0L
    /** 本次会话里「兜底按需点亮」探测跑过几次 (硬上限, 省电) */
    private var brandProbeCount = 0
    private val matchedKeys = HashSet<Int>() // 非订阅规则沿用原来的会话键记账
    private var lastDispatchedRule: Rule? = null
    private var lastRunAt = 0L
    /** 连续多少次扫描没有任何规则命中 (用于退避) */
    private var idleScans = 0
    private var lastAutoActionAt = 0L
    /** 上一次索引直点的时刻（冷却用，见 INDEX_SKIP_COOLDOWN_MS） */
    private var lastIndexSkipAt = 0L

    /* ---- 索引快路径统计：每个应用会话汇总一条，用来对比改造前后的抓树次数 ---- */
    private var idxRuns = 0          // 跑过多少次快路径
    private var idxKeys = 0          // 累计查了多少个索引键
    private var idxHits = 0          // 命中次数 = 省掉的抓树次数
    private var idxCostMs = 0L       // 累计耗时
    /** 上一次真正跑了规则索引扫描的时刻（没广告时别每轮都查） */
    private var lastRuleIdxAt = 0L
    /** 本次会话是否已经用「全局规则」在快路径里点过一次 */
    private var globalIndexFired = false
    private var lastFallbackAt = 0L
    /**
     * 「自绘跳过按钮兜底」本次会话是否已经用过。
     *
     * 与 3023 行那段「角落盲点」是两回事：盲点不看语义、挨个角落猜坐标轻点；
     * 这里是树里**真的存在**一个无文字小节点（搜书大师那个
     * `android.view.View @Rect(56,2800-196,2940)`），按它自己的 rect 点一下。
     * 位置由节点给，不是猜的；但因为它没有文字/id 作为语义证据，
     * 一次会话只允许点一次，点完即封，避免反复尝试变成另一种盲点。
     */
    private var unlabeledFallbackDone = false
    /** 上一次「选择器规则」命中的时刻 —— 文字兜底据此让位 */
    private var lastRuleHitAt = 0L
    /** 上一次「文字兜底」命中的时刻 —— 选择器规则据此让位 */
    private var lastTextHitAt = 0L
    /**
     * 短时节点缓存（2026-11-10）。
     *
     * 抓一棵 800 节点的树要 350ms 以上，每次 getChild 都是一次跨进程调用。
     * 同一个窗口在同一拍里被两条路径要求扫描时（定时器 + 内容变化），
     * 第二次完全可以直接用上一棵 —— 200ms 内界面结构不会变到影响判断。
     *
     * 只在**巡检**（force=false）时复用；事件驱动的扫描（force=true）一律重抓，
     * 因为那种扫描的存在理由就是「界面刚变了」。
     */
    private var lastSnap: NodeSnap? = null
    private var lastSnapAt = 0L
    private var lastSnapPkg: String? = null
    private var lastSnapAct: String? = null
    /**
     * 用户最后一次真实操作 (点击 / 滑动) 的时刻。
     * 「应用内操作时不扫描」就是靠它实现的: 用户手指还在屏幕上动, 说明正在正常使用应用,
     * 此刻界面的每一次变化都是他在翻页, 不是广告在弹。
     */
    @Volatile private var lastUserInputAt = 0L
    /**
     * 本次会话是不是「从后台切回来的」。
     *
     * 开屏广告只在冷启动时出现; 从后台切回来看到的是系统恢复出来的界面,
     * 不可能是广告。以前不管这一点, 于是相册被切回前台、正显示着一张全屏照片时,
     * 引擎照样按「自绘开屏」去角落试探, 点空了还弹一句「翻篇吧」。
     */
    private var sessionResumed = false
    /** 每个包上一次开会话的时刻 (用来判断是不是刚从后台切回来) */
    private val pkgLastSessionAt = HashMap<String, Long>()
    /** Desired screen state is published immediately; side effects stay on engineThread. */
    private val screenTransitions = ScreenTransitionState({ handler.post(it) }, ::applyScreenState)
    private val paused: Boolean get() = !screenTransitions.interactive
    private var scanScreenRevision = 0L
    private fun screenWorkAllowed(): Boolean = !paused &&
        ((service as? com.sheepskip.app.SkipService)?.screenWorkAllowed ?: true)

    private fun requestScreenReconcile(reason: String) {
        (service as? com.sheepskip.app.SkipService)?.requestScreenStateCheck(reason)
    }

    /** Reject an in-flight query spanning off/on, even if the final state is on again. */
    private fun screenActionCurrent(): Boolean = screenWorkAllowed() &&
        (!drainingScan || screenTransitions.isCurrent(scanScreenRevision))
    /** 上次问系统「屏幕亮着吗」的时刻 */
    private var lastPowerCheck = 0L
    /** 被推迟的那一次补扫 (用户操作结束后看一眼), 只保留一个 */
    private val deferredScan = SingleScanWake(System::currentTimeMillis,
        { task, delay ->
            if (handler.postDelayed(task, delay)) RunLog.countWork(DiagnosticWork.DEFER_QUEUED)
        }, handler::removeCallbacks)
    private var lastDeferredAt = 0L
    /** 上一次开屏动作的时间: 同一次开屏不要连点两下 (第一下已经生效, 第二下会点到下面的界面) */
    private var lastSplashActionAt = 0L
    /**
     * 上一次手势落点（2026-11-18）：多条点击路径共享，用来抑制「同一点 35ms 内点两次」。
     * 见 [gestureAt] 里的说明。
     */
    private var lastTapX = -1f
    private var lastTapY = -1f
    private var lastTapAt = 0L
    /** 兜底规则的固定实例 (复用, 避免每次新建导致计数归零而无限触发) */
    private val globalSplashRule = Rule(
        id = "fallback:global-splash",
        source = RuleSource.TEXT,
        category = RuleCategory.SPLASH,
        pkg = "",
        matchSelector = "",
        actionKind = ActionKind.CLICK_NODE,
        skipType = SkipType.SPLASH.key,
        note = "全局开屏兜底"
    )
    private val netdiskSplashRule = globalSplashRule.copy(
        id = "fallback:netdisk-splash-id", pkg = NetdiskSplashTarget.PACKAGE, note = "百度网盘开屏控件 ID"
    )
    private val globalSplashCenterRule = globalSplashRule.copy(
        id = "fallback:global-splash-center", actionKind = ActionKind.CLICK_CENTER
    )
    private val fallbackRule = Rule(
        id = "fallback:text",
        source = RuleSource.TEXT,
        category = RuleCategory.SPLASH,
        pkg = "",
        matchSelector = "",
        skipType = SkipType.SPLASH.key,
        note = "文字兜底"
    )
    /**
     * 文字**索引**兜底（小程序容器内那条 tryIndexSkip）的伪规则。
     *
     * 与 [fallbackRule] 分开是刻意的：它们是两个独立的命中通道（索引直查 / 整树找字），
     * 合并成一个会把每会话配额也合并 —— 小程序里索引先跳一次，整树那条就再也轮不到。
     * 它自己的节流仍由 INDEX_SKIP_COOLDOWN_MS 与 2 秒 lastAutoActionAt 让位负责。
     */
    private val textIndexRule = Rule(
        id = "index:text",
        source = RuleSource.TEXT,
        category = RuleCategory.SPLASH,
        pkg = "",
        matchSelector = "",
        skipType = SkipType.SPLASH.key,
        note = "文字索引兜底"
    )
    /** 本会话内「点了但没反应」的目标, 下次换别的候选 (对应跳过按钮位置不固定的 App) */
    private val badTargets = HashSet<String>()

    private var lastRecordPkg = ""
    private var lastRecordAt = 0L
    /**
     * 上一次「左滑翻页」的时间。
     *
     * 一张插页广告会同时命中好几条品牌规则（容器 ID / 广告文案 / 免广按钮文案），
     * 它们各自的 cd 是独立算的，实测 261ms 内连滑了两次 —— 第一次滑走广告，
     * 第二次就把紧跟着的正文页也翻掉了。左滑按「动作」共享一个冷却，不看规则。
     */
    private var lastSwipeAt = 0L
    private var sessionActionDone = false

    /*
     * 动作出口 —— 只有一个（2026-11-25 合并五个出口，对齐 GKD）。
     *
     * GKD 为什么不会重复点击：它**只有一个动作出口**。一次匹配 → 一个 run →
     * 一次动作；点完界面变了，下一次匹配自然换目标。
     *
     * 牛跳跳曾经有五个出口：规则匹配、系统索引快路径、文字兜底、局部树、整树兜底，
     * 每个都能独立出手，彼此不知道对方刚动过手 —— 2026-11-17 小程序一轮连点 18 下
     * 就是这么来的。那时用「界面代次」打补丁拦截，但代次闸本身又是一套自造语义：
     * 它会在**别的出口**出过手时把一条本该执行的规则挡掉（用户反复反馈「规则有在，
     * 为什么没执行」），而且和规则自己的 actionMaximum/actionCd 语义重叠。
     *
     * 现在五个出口全部收进 [execute]，防重复只靠 GKD 原生字段：
     *   actionMaximum（默认 1）/ actionCd / actionCdKey / actionMaximumKey /
     *   groupMax / matchTime / resetMatch + 落空时的 badTargets。
     * 没有任何一处再用「代次」「1.5s 封锁」「同目标 5s」这类自造时间闸。
     */
    /**
     * 本会话每个「应用|组名」已经动作的次数。
     *
     * GKD 组上的 `actionMaximum` 是**整组**在一次应用启动里的上限 (订阅里「开屏广告-全局」= 2)。
     * 以前把它当成每条规则的上限, 于是 10 条全局规则各自能点 2 次 —— 一个应用一次启动
     * 最多能被点 20 次。这是"全局规则乱点"最直接的放大器。
     */
    private val groupFireCount = HashMap<String, Int>()
    /**
     * GKD `actionMaximumKey` 共享配额：同一个 key 的多条规则（常跨组）共用一个
     * 「最多动作 N 次」计数。百度地图开屏组与权限提示组都写 actionMaximumKey:0，
     * 意思是一次启动里这几组加起来只准点一次。以前完全没解析，各组各点各的。
     */
    private val sharedActionCount = HashMap<String, Int>()
    /** GKD `actionCdKey` 共享冷却：同 key 规则共用「最后一次动作时间」 */
    private val sharedLastActionAt = HashMap<String, Long>()
    /** 本轮匹配过的规则 id，供 resetMatch='match' 判断「从不匹配变匹配」 */
    /** 上一次窗口事件的 Activity，用于按 'activity' 唤醒规则 */
    private var lastWakeActivity: String? = null
    /** 本会话允许主动查询的截止时刻（forcedTime 有限窗口），0 表示尚未开窗口 */
    private var forcedWindowUntil = 0L
    /** 上一次事件驱动扫描的时刻，用于 100ms 事件合并 */
    private var lastEventRunAt = 0L
    /**
     * 本会话已经命中过的**应用自有**规则组名。
     * 用于 GKD 的 `disableIfAppGroupMatch`: 应用自己的开屏组处理过了, 全局组就别再插嘴。
     */
    private val sessionMatchedGroups = HashSet<String>()
    /**
     * 当前应用「真的有规则」的类型 (规则库 + 自学习 + 手动), 以及其中用户还开着的部分。
     * 见 refreshTypes(): 没有规则的类型压根不该被拿去匹配 —— 一次界面快照要拿上百条选择器
     * 逐条扫, 扫的是一个空集合, 纯浪费。
     */
    private var supportedTypes: Set<String> = emptySet()
    private var activeTypes: Set<String> = emptySet()
    /*
     * 版本门控缓存（2026-11-23）：pkg → (versionCode, versionName, 查询时间)。
     * 同一应用的规则会连着判很多次，60 秒内复用；App 更新后最多滞后一分钟。
     */
    private val pkgVerCode = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val pkgVerName = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val pkgVerAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private var typesSignature: String = ""
    /** 进入「无事可做」状态的时刻 (0 表示还没进入), 只用来打一条日志 */
    private var idleSince = 0L
    /** 本会话是否已成功跳过开屏 (成功后停止高频重扫) */
    private var splashDone = false
    /**
     * 本会话是否见过「确实像开屏广告」的界面。
     *
     * 它决定扫描节奏, 是这一轮省电改造的核心开关:
     *   - 没见过 → 说明这个应用这次打开大概没有开屏 (或者是秒开), 按 1.5 秒一次低频巡检,
     *     到窗口结束就彻底停手;
     *   - 见过 → 确实是广告在播, 拉回 400ms 抓一次, 尽快点到「跳过」。
     *
     * 之前不管有没有广告, 15 秒里一律 700ms 抓一遍整棵树, 一天打开几十次应用就是
     * 上百万次节点读取 —— 这是「一上午耗电 13.6%」的主要来源。
     */
    private var splashSceneSeen = false
    /**
     * 本会话是否已经确认「应用主界面出来了, 开屏已经过去」。
     *
     * 大部分应用根本没开屏广告, 或者 1 秒内就播完了, 但原来的实现一律扫满 15 秒 ——
     * 一个应用的启动只值 2 秒, 却要按 15 秒付电费。判定出主界面就立刻停手,
     * 这是把「每应用启动 ~15 次抓树」压到「3~5 次」的关键。
     *
     * 判据刻意保守 (见 looksLikeAppHome): 必须节点够多、没有任何全屏广告容器。
     *
     * 但「先出主页、过几秒才把广告盖上来」的应用（百度地图、爱奇艺实测）会被这条
     * 判据误杀：1.5 秒时树上已经是完整首页，2.5 秒广告才作为**浮层加进同一个窗口** ——
     * 既不换 Activity、也不发 TYPE_WINDOWS_CHANGED，只有内容变化，而开屏窗口内的
     * 内容变化是统一忽略的（交给定时器）。定时器一停，这层广告从出现到消失一次都扫不到。
     *
     * 所以判定主界面后不立刻停，而是进入 [homeWatchUntil] 的低频观察期：
     * 1.2 秒一拍、最多 4.5 秒，代价约四次树抓取，换来「晚到的广告浮层」仍能被抓住。
     */
    private var homeDetected = false

    /** 主界面判定后继续低频观察的截止时间（0 = 不在观察期） */
    private var homeWatchUntil = 0L

    /** hasInappBrandRule 的单值缓存（见该函数说明） */
    private var inappProbePkg: String? = null
    private var inappProbeVal = false

    /** 最近一次「录制链步骤」执行的时间；后续步骤只在这个窗口内接着跑 */
    private var lastChainStepAt = 0L
    private var armedAt = 0L
    /**
     * 布防时判定出的场景类型: `splash` / `teen`。
     *
     * 自动学习只在这两类场景里布防 —— 用户点「同意」「首页第一篇文章」这类点击
     * 与跳过无关, 记下来只会让「待确认」里堆一堆噪声规则, 而那些规则一旦被确认,
     * 就会在正常界面上乱点。
     */
    private var armedSceneType = ""
    private var running = false

    /** 本轮扫描进行中被丢弃的强制请求，结束后补跑一次（单飞语义，见 [run]） */
    private var rerunPending = false

    /**
     * 上一次把树写出来给左滑规则做诊断的时间（见 [dumpTreeToFile]）。
     *
     * 用时间而不是「每会话一次」：夸克首页也会命中左滑规则的候选检查，
     * 会话只在切应用时重建，一进夸克就把首页的树写死，等用户翻到广告页时
     * 反而不会再写（2026-11-06 实测踩到）。改成 10 秒一次，翻到广告页会覆盖。
     */
    private var swipeDumpAt = 0L

    /** 阅读页规则「没命中就补扫」的计数，每次会话重置 */
    private var swipeRetry = 0
    private val screenW: Int get() = service.resources.displayMetrics.widthPixels
    private val screenH: Int get() = service.resources.displayMetrics.heightPixels

    /**
     * 当前会话窗口的**实际区域**，每次抓树时按根节点的 bounds 更新。
     *
     * 全屏时它等于整块屏幕，但小窗 / 分屏下只占一部分。而 screenW / screenH 取自
     * displayMetrics，永远是全屏尺寸 —— 用小窗里按全屏比例算出来的坐标去点，
     * 会全部落到窗口外面，点不着任何东西（2026-11-05 用户反馈小窗跳不了）。
     *
     * width / height 为 0 表示还没抓到树，此时退回全屏尺寸。
     */
    private val winRect: android.graphics.Rect = android.graphics.Rect()

    private val sceneW: Int get() = if (winRect.width() > 0) winRect.width() else screenW
    private val sceneH: Int get() = if (winRect.height() > 0) winRect.height() else screenH
    private val sceneLeft: Int get() = if (winRect.width() > 0) winRect.left else 0
    private val sceneTop: Int get() = if (winRect.height() > 0) winRect.top else 0

    /*
     * 扫描窗口。
     *
     * 一个应用从点开图标到广告播完, 只有开头这十几秒是有事可做的; 过了这段时间,
     * 界面还在变, 但那是用户在正常翻应用 —— 再抓整棵控件树、再逐条跑选择器都是空转。
     * 时长由设置决定 (默认 5 秒), 慢机型/广告加载慢的 App 可以调大。
     *
     * 它同时决定了:
     *   - 开屏期间高频重扫的时长
     *   - 通用开屏兜底、角落试探的生效窗口
     *   - 之后「单纯内容变化」是否还值得响应
     * 唯独不影响「新窗口出现」(TYPE_WINDOWS_CHANGED), 那条路不限时, 保证晚到的弹窗照样跳。
     */
    /** 用户设置的主动扫描窗口（不含任何豁免） */
    private val userWindowMs: Long
        get() = settings.scanWindowSec.coerceIn(
            MIN_SCAN_WINDOW_SEC, MAX_SCAN_WINDOW_SEC
        ) * 1000L

    /**
     * 实际扫描窗口。
     *
     * 对**有品牌弹窗规则**的应用延长到 [BRAND_POPUP_WINDOW_MS]。
     *
     * 2026-11-06 实测 123云盘：开屏广告在第 3 秒就跳掉了，但会员弹窗要到
     * 十几二十秒后才弹出来 —— 用户设置的 15 秒窗口早就过期，引擎按设计
     * 「窗口外不再主动扫描」，于是那条 `desc="畅享无广告纯净体验" → back`
     * 的规则一次都没跑到（日志里只有 TYPES，没有 MATCH）。
     *
     * 这类弹窗不受「开屏窗口」约束，因为它本来就不是开屏。
     * 频率上做了区分：过了 [userWindowMs] 之后按 300ms 巡检，不会一直高频扫。
     */
    private val scanWindowMs: Long
        get() {
            val base = userWindowMs
            val p = sessionPkg
            /*
             * 注意：这里**不再**为阅读器插页广告延长窗口。
             *
             * 之前试过「窗口拉到 10 分钟 + 3 秒巡检」，那是定时轮询，等于让夸克前台
             * 一直挂着扫描器 —— 正是之前耗电 13% 的那条路。
             * GKD / 李跳跳 的做法不是拉长窗口，而是**事件驱动**：只有界面变了才查一次。
             * 阅读页的「界面变了」就是用户翻页（内容变化事件），见 onContentChanged 的豁免。
             */
            if (p != null && hasBrandPopupRule(p)) return maxOf(base, BRAND_POPUP_WINDOW_MS)
            return base
        }

    /**
     * 这个应用有没有「阅读页插页广告」这类常驻规则（只有 rules_brand.json 里有）。
     *
     * 带缓存：内容变化事件在阅读页里每秒可能来几十条，每条都去翻一遍规则表
     * 就为了拿一个布尔值，纯属浪费。规则更新时由 [refreshTypes] 清掉。
     */
    private fun hasInappBrandRule(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        if (pkg == inappProbePkg) return inappProbeVal
        val v = repo.gkdByApp[pkg]?.any { it.groupName == INAPP_GROUP } == true
        inappProbePkg = pkg
        inappProbeVal = v
        return v
    }

    /**
     * 需要「常驻内容变化事件」的应用。
     *
     * 2026-11-14 B站暂停广告：`N 秒后将展示广告 [取消]` 是同一个 Activity 内的浮层，
     * 没有新窗口、没有 Activity 切换。开屏窗口一过内容事件就退订，而这条规则属
     * full_ad（WINDOW_EVENT_ONLY_TYPES）又不启动周期巡检 —— 详情页里引擎完全静止，
     * 浮层出现了也没人去点。实机确证：窗口过期后在详情页滑动两次，日志 0 条。
     *
     * 为什么不按 Activity 判：B站有两条详情页路径（`UnitedBizDetailsActivity` 与
     * 挂在 `MainActivityV2` 里的那条，2026-11-14 实测撞在后者），后者与首页同 Activity，
     * 判据会漏一半。改成按整个应用保持订阅，用 [currentInterval] 里更宽的 2500ms 节流控开销。
     */
    private val CONTENT_EVENT_APPS = setOf("tv.danmaku.bili")

    /**
     * 只在指定窗口里常驻内容事件的应用（Activity 短名，前缀匹配）。
     *
     * 微信：小程序的开屏广告在 `AppBrandUI00` / `AppBrandLaunchProxyUI` 里出现，
     * 那一刻树是完整的（2026-11-14 实测 nodes=51、含「跳过」），广告过后微信
     * 返回空树（nodes=1）。但微信不在常驻名单里，开屏窗口一过就 `content=off`
     * 退订 + `HOLD 已过开屏窗口`，用户点开小程序那几秒引擎根本不扫描。
     *
     * 只对这些窗口常驻，聊天界面不订阅 —— 微信的信息流事件太密，不能整个应用开。
     */
    private val CONTENT_EVENT_ACTIVITIES: Map<String, Set<String>> = mapOf(
        // 微信：`.plugin.appbrand.` 覆盖 AppBrandUI00 / AppBrandLaunchProxyUI /
        // AppBrandPluginUI 三种容器（2026-11-18 从逐个写死改为前缀，插件化容器不再漏）
        "com.tencent.mm" to setOf(
            ".plugin.appbrand.",
            ".plugin.appbrand.launching.AppBrandLaunchProxyUI"
        )
    )

    /** 当前这一屏需要常驻内容变化事件吗：跨应用规则、指定应用，或指定窗口 */
    private fun needsInappKeepAlive(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        if (hasInappBrandRule(pkg) || pkg in CONTENT_EVENT_APPS) return true
        val acts = CONTENT_EVENT_ACTIVITIES[pkg] ?: return false
        val act = currentActivity ?: return false
        val short = if (act.startsWith("$pkg.")) act.substring(pkg.length) else act
        return acts.any { short.startsWith(it) || act.startsWith(it) }
    }

    /**
     * 这个应用是否需要长期订阅「内容变化」事件（服务重连时由 SkipService 询问）。
     *
     * 比 [needsInappKeepAlive] 宽一档：只要包名在 [CONTENT_EVENT_ACTIVITIES] 里就补订，
     * 不看当前 Activity。原因是服务刚重连时引擎还没跑过一轮，`currentActivity` 是 null，
     * 严格判定必然失败 —— 2026-11-14 微信小程序实测：重连后
     * `eventTypes` 里始终没有 `TYPE_WINDOW_CONTENT_CHANGED`，引擎从没被唤过。
     * 订阅本身不耗电，真正拦扫描的是 `onContentChanged` 里的 `inappKeepAlive`，
     * 所以这里放宽、那里仍严格。
     */
    fun wantsContentEvents(pkg: String): Boolean =
        needsInappKeepAlive(pkg) || pkg in CONTENT_EVENT_ACTIVITIES

    /**
     * 【2026-11-18 F-118】这个应用的内容变化是否值得触发扫描。
     *
     * 原逻辑：只有 needsInappKeepAlive 的白名单（B站 / 微信小程序 / inappBrand 规则）
     * 能越过 homeDetected / 用户操作静默 / 跟进窗口过期三道早退 —— 分段/局部广告
     * 应用不在名单里，页面停留期间广告出现时唯一的信号就是内容变化，被全部拦死。
     *
     * 现在放宽一档：库里有窗口外类规则（分段/局部/功能/其他）且用户开了对应类型的
     * 应用，与白名单同等对待。仍是「有规则且开了才扫」，不是无条件全扫。
     */
    private fun hasInappScanGrant(pkg: String?): Boolean {
        if (pkg.isNullOrEmpty()) return false
        if (needsInappKeepAlive(pkg)) return true
        if (pkg == sessionPkg && activeTypes.any { it in WINDOW_FREE_TYPES }) return true
        return repo.gkdByApp[pkg].orEmpty().any {
            it.valid && it.skipType in WINDOW_FREE_TYPES && ruleSwitchEnabled(pkg, it)
        }
    }

    /**
     * 服务重连 / 进程被回收后恢复常驻扫描。
     *
     * 系统会重新读无障碍 XML，事件掩码回到默认值（不含 CONTENT_CHANGED）。
     * 阅读页广告和会员弹窗全靠界面变化事件驱动，不补订的话用户正停在弹窗上、
     * 界面又静止，就一条事件都收不到 —— 弹窗会一直挂着（2026-11-06 实测）。
     * 订阅本身不耗电；这里只补一次订阅 + 一轮补扫，不起定时器。
     */
    fun resumeInapp(pkg: String) {
        // 用宽松判定：重连时 currentActivity 还没建立，严格判定会把补订挡掉
        if (!wantsContentEvents(pkg)) return
        setContentEvents(true)
        run(force = true)
    }

    /** 这个应用有没有「会员弹窗」这类品牌规则（只有 rules_brand.json 里有） */
    private fun hasBrandPopupRule(pkg: String): Boolean =
        repo.gkdByApp[pkg]?.any { it.groupName == POPUP_GROUP } == true

    /**
     * 回到前台时可能再弹一次全屏品牌广告的应用。
     *
     * 只给这几类重开会话窗口:
     *   - 用户点名的品牌广告名单（B站 / 酷安 / 豆瓣 / 美团系… 实测会二次弹）；
     *   - 库里真有「全屏品牌广告 / 会员弹窗 / 阅读页插页广告」规则的（规则本身就需要
     *     窗口外的时间）；
     * 其余应用从后台切回来只是一次普通翻页，不该重新进开屏流程。
     */
    private fun pkgReopensWithAd(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        if (pkg in Settings.DEFAULT_BRAND_ADAPT) return true
        if (hasBrandPopupRule(pkg) || hasInappBrandRule(pkg)) return true
        return repo.gkdByApp[pkg]?.any { it.groupName == BRAND_GROUP } == true
    }

    /** 没有可用类型时的停手时间: 窗口结束再多给 1 秒, 让窗口内最后一次扫描跑完 */
    private val startupGraceMs: Long get() = scanWindowMs + 1_000L

    /**
     * 本次会话真正允许「找开屏」的时间上限。
     *
     * 默认就等于 [scanWindowMs]（5 秒）。唯独判定过主界面、进入晚到广告观察期时
     * 放宽到 [homeWatchUntil] —— 百度地图这类应用 1.5 秒出主页、2.5 秒才把广告浮层
     * 盖上来，倒计时 3 秒，正好落在 5 秒窗口之外。不放宽的话观察期扫了也白扫：
     * [findSplashSkip] 会在窗口外的第一行直接返回 null。
     */
    private val splashWindowMs: Long
        get() = if (homeWatchUntil > sessionStart && sessionStart > 0L) {
            maxOf(scanWindowMs, homeWatchUntil - sessionStart)
        } else scanWindowMs

    /**
     * 通用兜底的生效窗口: **固定 10 秒**, 取它与扫描窗口中较小的那个。
     *
     * 为什么不直接用扫描窗口 (默认 15 秒): 用户看到的说明就是"只在打开应用的十秒内动作",
     * 文案与实现必须对得上。10 秒这个数也不是随手取的 —— GKD 全局组的 `matchTime` 就是 10000,
     * 那正是"开屏广告该出完"的时间范围。用户把扫描窗口调到 20 秒, 兜底仍是 10 秒;
     * 调到 8 秒, 兜底跟着缩到 8 秒 (他明确要更省电时, 兜底不该反过来更久)。
     */
    private val fallbackWindowMs: Long get() = minOf(splashWindowMs, FALLBACK_WINDOW_MS)

    companion object {
        private const val CAIYUN_PACKAGE = "com.nowcasting.activity"
        private const val CAIYUN_SKIP_RULE = "brand_caiyun_splash_skip_text"
        // 原先还有一条 CAIYUN_READY_LABEL 正则（要求文案是「跳过|1-4」）。
        // 2026-11-30 删掉：彩云改版后文案不再固定，正则成了硬拦。现在只认结构，
        // 由 clickSkipInSubtree 在子树里找可点节点。
        /** AccessibilityService.getWindowInfos()（@hide）—— 不过滤被应用屏蔽的窗口。 */
        private val windowInfosMethod: java.lang.reflect.Method? by lazy {
            try {
                android.accessibilityservice.AccessibilityService::class.java
                    .getMethod("getWindowInfos")
            } catch (_: Throwable) {
                null
            }
        }

        /** AccessibilityWindowInfo.mPackageName（@hide）—— 反射读窗口归属，避免取 root。 */
        private val windowPkgField: java.lang.reflect.Field? by lazy {
            try {
                android.view.accessibility.AccessibilityWindowInfo::class.java
                    .getDeclaredField("mPackageName").apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            }
        }

        /** 通用兜底 / 角落探测的固定生效窗口 (与 GKD 全局组的 matchTime 对齐) */
        const val FALLBACK_WINDOW_MS = 10_000L
        private const val FOREGROUND_WINDOW_CHANGES = AccessibilityEvent.WINDOWS_CHANGE_ACTIVE or
            AccessibilityEvent.WINDOWS_CHANGE_FOCUSED

        /**
         * 一次会话里「兜底按需点亮」最多探几次。
         *
         * 探测 = 两次整树遍历（找全屏广告容器 / 找跳过按钮）。开屏广告通常 1 秒内就出现了，
         * 给它 12 次（约 3~4 秒的扫描节奏）足够；探不到就说明这个应用这一轮没广告，
         * 不再为它白走树 —— 用户明确要求省电不能靠牺牲自愈，但也不该拿电去猜。
         */
        const val MAX_BRAND_PROBE = 8

        /**
         * 探针用的跳过文案（`findAccessibilityNodeInfosByText` 是子串匹配）。
         *
         * 只放开屏语境里才会出现的词：「关闭」故意不放 —— 内容页/设置页到处都是它，
         * 拿它当证据会把一堆没广告的应用点亮。
         */
        /*
         * 文字索引的查询词。这里是「拿什么去问系统」，不是「什么算跳过」——
         * 后者由 [isSkipLabel] 严格判定，加词不会放宽误触闸门。
         *
         * 2026-11-15：isSkipLabel 一直认「跳過 / 關閉廣告 / 关闭广告」，
         * 词表里却只有简体「跳过」，findAccessibilityNodeInfosByText 是子串匹配，
         * 繁体与「关闭广告」这类按钮永远查不到 —— 表现为「规则都在，就是跳不了」。
         */
        val FAST_SKIP_TEXTS = arrayOf("跳过", "跳過", "Skip", "skip", "关闭", "關閉")

        /**
         * 「开屏窗口对无障碍完全不透明」的应用 → 跳过按钮的实测相对落点。
         *
         * 只有树里什么都读不到（root=null）才会走到这里，位置是抓图量出来的固定值，
         * 不是记忆学习、也不会随会话变化。目前仅万达影城 `com.wandafilm.app`：
         * 1440x3168 下胶囊中心 (1227,270)，即 (0.852, 0.085)；两套素材（黄色夏洛特 / 蓝色十一月）
         * 位置一致。**不要往这里加应用** —— 有树的应用一律走选择器规则。
         */
        val BLIND_SPLASH_TAPS: Map<String, Pair<Float, Float>> = mapOf(
        )

        /** 扫描窗口的默认值/可调范围 (秒) */
        const val DEFAULT_SCAN_WINDOW_SEC = 15
        const val MIN_SCAN_WINDOW_SEC = 5
        const val MAX_SCAN_WINDOW_SEC = 60

        const val LEARN_WINDOW_MS = 25_000L   // 启动后多久内的手动点击才学习
        const val LEARN_MAX_AGE = 30_000L     // armed 状态有效期

        /**
         * 录制式学习的上限。
         *
         * 这两个数字不是技术限制, 是**防呆**: 用户点开录制转头忘了关,
         * 一小时后回到牛跳跳, 待确认列表里堆着两百条"点过的东西", 那条规则也就废了。
         * 15 分钟足够录完一个应用的几套弹窗; 30 条足够覆盖一个应用的全部跳过按钮。
         */
        const val CAPTURE_TIMEOUT_MS = 15 * 60_000L
        const val CAPTURE_MAX_ITEMS = 30
        // 【2026-11-18 F-119】对齐 GKD：actionCd 无字段时的默认冷却 = 1000ms
        // （GKD RuleExecutionParameters.kt:61-67）。原来 3000ms 会拖慢「点完一层
        // 还有第二层」的两段式广告（豆瓣实测 3.04s→2.2s 的第三刀）；连点防护仍有
        // 动作闸 1.5s + 同目标 5s 冷却兜底，总量不失控。
        /*
         * 【2026-11-24 更正】GKD 的 actionCd 默认是 **0**，不是 1 秒。
         * 1_000L 是我们自己拍的，属于「自造时间闸」，用户要求严格对齐 GKD 后改回 0。
         * 防重仍由 GKD 同款手段兜住：actionMaximum（默认 1 次）+ resetMatch，
         * 外加我们动作出口的三道闸（同规则 1.5s / 同落点 5s / 规则自带 actionCd）。
         */
        const val DEFAULT_COOLDOWN_MS = 0L
        /*
         * GKD 的 actionMaximum 默认是 1：一条规则在一次匹配里最多动作一次，
         * 界面（resetMatch）变了才重新计数。原来这里默认 3 是自造的宽松值。
         * 2026-11-25 严格对齐 GKD：只有规则显式写了 actionMax 才用它的值，
         * 否则一律 1。
         */
        const val MAX_FIRE_PER_SESSION = 1      // 规则未声明 actionMaximum 时的默认值(GKD 默认 1)
        const val SWIPE_GUARD_MS = 1_200L       // 任意两条左滑规则之间的最小间隔

        /*
         * 规则唤醒后的「主动查询窗口」(GKD forcedTime)。
         *
         * 以前 splashDone 之后只要这个应用还开着任何非启动期类型，窗口事件就无限期
         * 放行 —— 用户在信息流里翻一小时，就抓一小时的树。现在给这段时间一个硬上界：
         * 规则被唤醒后 N 毫秒内才允许主动查询，超过就休眠，只有新的窗口/Activity
         * 事件能把它再叫醒。订阅里写了 forcedTime 的用订阅值，没写的用这个默认值。
         */
        const val DEFAULT_FORCED_WINDOW_MS = 30_000L
        /** 事件合并窗口：100ms 内的连续事件只查一次（GKD 的入口节流） */
        const val EVENT_COALESCE_MS = 100L

        /*
         * 开屏期间的扫描节奏 —— 按「看见了什么」分档, 而不是一律高频。
         *
         * 一档 (250ms) 只用在刚打开的头 1.5 秒: 开屏广告和启动画面就挤在这段时间里。
         * 之后如果还没看到任何开屏特征, 说明这次大概没有广告, 逐级放慢到 1.5 秒。
         * 一旦确认「这确实是开屏广告」(见 splashSceneSeen), 立刻拉回 400ms。
         *
         * 折算下来, 一次没有广告的启动大约抓 10 次树, 而不是原来的 21 次;
         * 真正有广告的启动反而比原来更灵敏 (400ms vs 700ms)。
         */
        const val SPLASH_SCAN_FAST_MS = 350L
        /** 会话开始后第一次抓树等这么久: 应用刚在渲染, 此刻抓树最贵 (实测 600ms+) */
        const val FIRST_SCAN_DELAY_MS = 150L
        const val SPLASH_SCAN_MID_MS = 700L
        const val SPLASH_SCAN_SLOW_MS = 1_500L
        /** 开屏窗口后半段 (4 秒后仍无迹象) 的巡检间隔 */
        const val SPLASH_SCAN_IDLE_MS = 3_000L
        /**
         * 头这么久**不套用 idleScans 退避**。
         *
         * 退避的本意是「这个应用这次启动没广告，别一直高频抓树」，理由成立；
         * 但开屏广告是延时渲染的，中国移动实测在启动后 1.5~2.5 秒才画出来。
         * 按 idleScans 退到 1500ms 时，19.1 秒的最后一次扫描和 20.6 秒的下一次之间
         * 正好是广告的全部播放时间 —— 等于每次启动都主动避开广告。
         * 这 3 秒内固定用最快节奏，代价是每次启动多抓 2~3 棵树。
         */
        const val SPLASH_NO_BACKOFF_MS = 3_000L
        /**
         * 索引直点的生效窗口。
         *
         * 只在这段时间内用「系统文字索引」直接找跳过按钮。它比抓树便宜两个数量级
         * （几百微秒 vs 350~1000ms），但也正因为便宜，必须有硬上限 ——
         * 否则信息流里每一拍都去问一次系统。
         */
        const val INDEX_SKIP_WINDOW_MS = 5_000L
        /**
         * 读一次 root 最多等多久。
         *
         * 取自 GKD 的 `DEFAULT_NODE_READ_TIMEOUT_MILLIS = 500L`。超过这个时间还没返回，
         * 说明应用主线程正忙，再等下去广告已经播完了 —— 放弃本轮，下一拍再来。
         */
        const val ROOT_READ_TIMEOUT_MS = 500L
        /**
         * 索引直点整块的超时。
         *
         * 比 root 短一些：它是一串 IPC（查索引 + 逐个过滤），能在这段时间内跑完的场合
         * 本来就跑完了；跑不完说明主线程忙着，再等也赶不上广告。
         */
        const val INDEX_SKIP_TIMEOUT_MS = 400L
        /**
         * 索引直点的冷却。
         *
         * 一次点完这段时间内不再点。2026-11-13 美团外卖实测 223ms 内连点两次同一位置，
         * 第一次已关掉广告，第二次落在新页面的按钮上 —— 「跳过了又多点一次」。
         */
        const val INDEX_SKIP_COOLDOWN_MS = 1_200L
        const val SPLASH_SCENE_MS = 400L
        /** 头这么久的扫描用最快节奏 (广告通常在第一帧之后 1 秒内渲染出来) */
        const val SPLASH_FAST_UNTIL_MS = 1_500L
        /** 这段时间内还没见到开屏特征就转入低频巡检 */
        const val SPLASH_MID_UNTIL_MS = 4_000L
        /**
         * 主界面判定的时间窗。
         * 太早 (1 秒内) 还是启动画面, 判不准; 太晚 (6 秒后) 该跳的早跳了, 再判也没多少可省。
         */
        const val HOME_CHECK_FROM_MS = 600L
        const val HOME_CHECK_TO_MS = 6_000L
        /**
         * 判定主界面后继续低频观察多久 / 多慢。
         *
         * 「先出主页、过几秒才把全屏广告作为浮层加进同一个窗口」的应用（百度地图、
         * 爱奇艺实测）不会被 TYPE_WINDOWS_CHANGED 救回来，只能靠定时器继续看着。
         * 4.5 秒 × 1.2 秒间隔 ≈ 4 次树抓取，对一个启动窗口是可接受的代价；
         * 到期若仍没见到任何开屏特征才真正停扫。
         */
        const val HOME_WATCH_MS = 4_500L
        const val HOME_WATCH_INTERVAL_MS = 1_200L
        /**
         * 同一个应用隔了这么久再次出现窗口事件, 当作「重新打开」。见 onWindowStateChanged。
         */
        const val SESSION_REFRESH_MS = 45_000L

        /** 距上次在应用里超过这么久再回来, 就按「从后台切回」处理, 重新开一次会话 */
        const val RETURN_GAP_MS = 20_000L

        /**
         * 事件跟进窗口：最近一次界面事件之后多久内还主动重试扫描。
         *
         * 对齐 GKD 的 `MatchTimingPolicy.followUpWindowMillis = 3000`。
         * 广告渲染完成会发 CONTENT_CHANGED，事件一到窗口就重新计时；
         * 连续 3 秒没有新事件说明这一屏已稳定，再扫也是同一棵树。
         */
        const val FOLLOW_UP_MS = 3_000L
        const val FALLBACK_COOLDOWN_MS = 1_200L // 兜底重试间隔
        const val VERIFY_DELAY_MS = 500L       // 点击后多久校验一次界面是否变化
        const val VERIFY_MAX_ATTEMPTS = 4     // 最多连续校验几次 (共约 2 秒)
        /**
         * 文字兜底与选择器规则的双向让位（2026-11-10）。
         *
         * 两层都盯着同一个「跳过」按钮时，先命中的那一层必须通知另一层别补刀 ——
         * 否则一次开屏会点两下：第一下关掉广告，第二下落在刚出现的首页上。
         * 瞬启的 LingxiSkip 定义了让位接口但**全库没有调用点**，这里是真正接线。
         *
         *  - 规则刚命中：文字兜底 800ms 内不出手（给界面变化留出时间）；
         *  - 文字兜底刚命中：选择器规则 1500ms 内不出手（文字兜底通常更早、更准）。
         */
        const val TEXT_YIELD_AFTER_RULE_MS = 800L
        const val TEXT_YIELD_AFTER_TEXT_MS = 1_500L
        /** 巡检时同一棵控件树可以复用的时长 */
        const val NODE_CACHE_MS = 200L
        /**
         * 手势「轻点」的按压时长。
         *
         * 原来是 80ms。2026-11-10 实测爱奇艺开屏：`input tap`（系统注入，按 100ms）
         * 一次就关掉了广告，而同一坐标的 `dispatchGesture` 80ms 点不掉 —— 广告 SDK 的
         * onTouchEvent 对按压时长敏感。改成 120ms（略高于真实点击），
         * 路径仍然只走 1px，语义还是「点」而不是「滑」。
         */
        const val GESTURE_TAP_MS = 120L
        /**
         * 会话开头多久之内不做开屏点击。
         *
         * 【2026-11-23 归零，对齐 GKD】原来 800ms，起因是「广告壳已在树里、SDK 还没
         * 准备好接受点击」，age=4ms 的第一下白点、2 秒后第二下才关掉。但 GKD 根本
         * 没有这道年龄闸 —— 它靠的是规则级三件套：`actionCd`（默认 1000ms）、
         * `actionMaximum`（最大执行次数）、`actionCdKey`/`actionMaximumKey`
         * （同组多条规则共享次数，一条触发其余休眠），再由 `resetMatch` 重置。
         *
         * 实测代价：21:50:50 那次规则连续三次 `FQ 命中 → DELAY 未到 minAge=800ms`，
         * 结果被文字索引在 827ms 抢先，记录全记在兜底头上。白点问题的根源其实是
         * 「用坐标手势点一个可能还没准备好的按钮」，而现在默认走节点点击
         * （performAction），节点不可点时才用手势 —— 那种情况本来就不该抢第一下。
         *
         * 保留常量 = 0，方便真出现白点问题时一行改回。
         */
        const val MIN_SPLASH_ACTION_AGE_MS = 0L

        /**
         * 微信小程序容器内的**动作年龄下限**（2026-11-23 实测标定）。
         *
         * 把全局年龄闸清零后出现「连点两次才跳」：日志里两次真正生效的点击，
         * age 分别是 **2316ms / 2251ms**，而 age=35ms、411ms、1081ms 的那几次
         * 全部白点（手势 completed、广告不动）。
         * 说明小程序封面广告的跳过按钮要等 SDK 初始化完才真正响应，
         * 大约在进容器 2 秒后。提前点只会浪费一次配额，于是用户体感就是"点两次"。
         *
         * 【2026-11-23 用户实测校准：与 GKD 完全对齐 800ms】
         *
         * GKD 对同一支广告 actionDelay=800 就能跳掉，说明按钮 800ms 时已经可点；
         * 我们之前 800ms 点不掉，不是"按钮没准备好"，而是**点在了旧帧/旧索引节点**上
         * （进容器瞬间索引里还留着上一个小程序的树）。所以正确的做法不是往后拖时间，
         * 而是"点之前确认这一帧的目标是新的"——见 skipNodeStillAt 的二次确认。
         * 拖到 2.2 秒只是把问题绕过，代价是肉眼可见的慢。
         */
        const val MP_MIN_ACTION_AGE_MS = 800L

        /**
         * 必须用**真实触摸**、不能走 ACTION_CLICK 的应用（2026-11-14 / 11-23 实测）。
         *
         * 这批应用做了反无障碍点击：`performAction(ACTION_CLICK)` 会**返回 true
         * 但什么都不做**，日志看着成功、界面纹丝不动。GKD 也一样，它对这类只能靠
         * 手势（或者 Shizuku/root 注入）。
         *
         * 除这批之外一律「先节点点击、失败再手势」——这就是 GKD `action='click'`
         * 的默认语义（文档原话：自动选择使用无障碍点击还是模拟点击）。
         * 之前我们对开屏**无条件**手势优先，等于把可点的原生按钮也绕成了模拟点击，
         * 既不必要，也更容易被触摸拦截/窗口切换影响。
         */
        val GESTURE_ONLY_APPS = setOf(
            "cn.damai",                                      // 大麦：只有真实触摸有效
            "com.wandafilm.app",                             // 万达电影：同上
            "com.greenpoint.android.mc10086.activity",       // 中国移动：ACTION_CLICK 假成功
            "com.mfcloudcalculate.networkdisk"               // 123云盘：素材层拦触摸，需手势落点
        )
        /**
         * 进入小程序容器时，会话够「老」才重建 —— 门槛从 2 秒收到 600ms（2026-11-23）。
         * 只要避开刚建会话那一拍就行；2 秒门槛会让小程序广告明明已渲染却干等。
         */
        const val MP_REBUILD_MIN_MS = 600L
        /**
         * 同一个坐标多久之内不再重复发手势。
         *
         * 2026-11-18 微信小程序实测：规则路径与系统文字索引在 35ms 内各点了一次
         * 同一个「跳过」，第二个手势把第一个顶掉（`GESTURE cancelled`），
         * 用户感知就是「点了好几下才跳掉」。800ms 足够覆盖这种并发，
         * 又不会挡住倒计时按钮「点了没反应后重试」的正常重试节奏。
         */
        const val SAME_POINT_TAP_MS = 800L
        /** 快查否决用的关键词 —— 只放最通用的几个, 查得越少越快 */
        val QUICK_SKIP_WORDS = arrayOf("跳过", "跳過", "关闭广告", "关闭", "skip")

        /**
         * 「只认跳过」的快查词表。
         *
         * 用来判断「这一屏是不是迟到的开屏广告」—— 页面上一个「关闭」按钮太常见，
         * 拿它当广告迹象会让引擎反复抓整树，反而拖慢真正的跳过。
         */
        val QUICK_SKIP_ONLY_WORDS = arrayOf("跳过", "跳過", "skip")

        /** GKD 选择器里的控件 id：`[vid="wm_splash_jump_tv"]` */
        private val VID_RE = Regex("""vid="([^"]+)"""")

        /** 一轮最多按多少个控件 id 查索引（每次查询都是一次跨进程调用） */
        private const val MAX_VID_QUERIES = 12

        /** 控件 id 名字像不像「跳过按钮」，用来把高命中率的排前面 */
        private fun vidLooksLikeSkip(vid: String): Boolean {
            val v = vid.lowercase()
            return v.contains("skip") || v.contains("jump") || v.contains("close") ||
                v.contains("cancel") || v.contains("pass") ||
                v.contains("ads") || v.contains("ad_")
        }
        /**
         * 开屏广告独有的落地提示文案。
         *
         * 它们出现在广告页底部，是「点这里会跳走」的说明；普通页面不会有。
         * 用来给没有广告容器 id 的开屏补一条上下文证据。
         */
        val SPLASH_AD_PHRASES = arrayOf(
            "跳转至第三方应用", "跳转至详情", "扭转手机", "扭动手机", "摇一摇跳转", "互动广告"
        )
    
    
        /** 用户刚操作过的这段时间内不扫描 */
        const val INPUT_QUIET_MS = 1_500L
        /** 启动期过去之后, 一次窗口切换最多多久扫一次 */
        const val LATE_STATE_INTERVAL_MS = 2_500L

        /** 「候选为空时抓整树走 LATE-AD」这条慢路的最短间隔 */
        const val LATE_AD_PROBE_GAP_MS = 800L
        /**
         * 快查已经看到广告迹象时的热间隔。
         *
         * 2026-11-17 用户实测「小程序广告要等 3 秒」：广告素材是延时渲染的 ——
         * 跳过按钮要 2 秒多才出现在树里。而窗口事件的扫描闸门是 2.5 秒一拍，
         * 于是「按钮已经在了」到「我们看见它」之间还要再等一拍，白白多花一秒多。
         *
         * 所以：快查看到广告迹象时改成 600ms 一拍。它**不订阅事件、也不增加树抓取次数的上限**，
         * 只是把节奏加密 —— 代价是那一小段时间里多几次整树抓取。
         *
         * 只在会话开始后的 [LATE_AD_HOT_WINDOW_MS] 内生效：信息流里也常有「跳过」字样，
         * 不设时限就会一直快下去。
         */
        const val LATE_AD_HOT_INTERVAL_MS = 600L
        /** 热间隔的有效期：迟到浮层（小程序广告、贴片广告）都出现在这一小段里。 */
        const val LATE_AD_HOT_WINDOW_MS = 15_000L
        /** 被推迟的补扫之间至少隔这么久, 避免连续操作时反复补扫 */
        const val DEFER_GAP_MS = 4_000L
        /** 两次「屏幕亮着吗」的询问间隔 */
        const val POWER_CHECK_MS = 2_000L
            /** 拦截请求汇总的最短打印间隔 */
        const val HOLD_LOG_MS = 12_000L
        /** 截屏后静默多久 (截图存盘 + 浮窗显示) */
        const val SCREENSHOT_QUIET_MS = 2_500L
        /**
         * 多久之内再次见到同一个包, 就算「从后台切回来」而不是冷启动。
         *
         * 5 分钟: 应用退到后台再切回来几乎都在这个尺度内; 而真正的冷启动 (从桌面点开)
         * 之前, 这个包通常已经安静了更久 —— 或者本次运行里压根没见过它。
         */
        const val RESUME_WINDOW_MS = 300_000L

        /**
         * 系统界面自己的包。通知栏 / 截屏预览 / 电源菜单 / 音量面板都在这里。
         * `android` 是系统对话框 (ANR、权限确认之类), 同样不该被当成前台应用。
         */
        val SYSTEM_UI_PKGS = setOf("com.android.systemui", "android")

        /**
         * 不该被固化成规则的应用。
         *
         * 系统界面 (通知栏 / 截屏浮窗 `com.oplus.screenshot` / 安全中心) 也曾被当成开屏广告
         * 固化过规则 —— 那些规则永远不会有用, 还会让应用列表里多出「截屏」这种条目。
         * 固化前挡一道, 加载历史数据时也用它清洗一次。
         */
        fun isNoRuleTarget(pkg: String?): Boolean {
            val p = pkg ?: return true
            if (p.isEmpty() || p == "android") return true
            if (p in NEVER_SCAN) return true
            return p.startsWith("com.android.systemui") || p.contains("systemui") ||
                p.contains("screenshot") || p.contains("screenrecord") ||
                // 系统安全组件曾经被当成开屏固化过坐标规则, 在系统弹层上乱点
                p == "com.oplus.safecenter" || p == "com.coloros.securityguard" ||
                p == "com.android.permissioncontroller"
        }

        /**
         * 明确**整包排除、完全不扫描**的系统组件。
         *
         * 只留系统组件 —— 它们不会出现在应用列表里, 用户也没法对它们做判断。
         * 微信、相机、相册这类**用户可见**的应用改走「应用白名单」(`Settings.whitelist`):
         * 默认同样完全不碰, 但用户能在列表和详情页里看见、并且随时改。
         *
         * 系统安全组件: `com.oplus.safecenter` / `com.coloros.securityguard` 会以
         * "前台应用"的姿态弹一个提示层, 把真正的应用顶掉 —— 它们没有广告可跳,
         * 却会被当成新会话扫一遍。实测一次启动里有一半的扫描是扫它们。
         */
        val NEVER_SCAN = setOf(
            "com.oplus.safecenter",
            "com.coloros.securityguard",
            "com.android.permissioncontroller",
            // 系统「应用详情 / 安装器」页: 上面全是开关和「继续安装」, 没有任何广告。
            // 之前把它当成开屏, 学过一条 [vid="coui_switch"], 还固化成了坐标规则。
            "com.oplus.appdetail"
        )

        /** 只有扫描窗口内的「开屏」动作才值得弹提示 (窗口时长见 scanWindowMs) */

        /**
         * 判定「这确实是一个启动页」用的短名单。
         *
         * 刻意比 [SPLASH_ACT_HINTS] 窄: 那个用于打分/场景判断, 宽一点没关系;
         * 这份用于**突破「从后台切回」的封锁**, 必须足够确信 ——
         * 误判的代价是在用户正看的界面上点角落。
         * 去掉 launch / guide / ad. 这类容易撞上主界面的词
         * (微信主界面 LauncherUI 就含 launch)。
         */
        /** 「全屏品牌广告」内置规则的分组名, 见 assets/rules_brand.json */
        const val BRAND_GROUP = "全屏品牌广告"

    
    
        /** 「会员弹窗」内置规则的分组名（123云盘那两个弹窗） */
        const val POPUP_GROUP = "会员弹窗"

        /** 「阅读页插页广告」内置规则的分组名（夸克：读到一半插进来的整页广告） */
        const val INAPP_GROUP = "阅读页插页广告"

        /** 有品牌弹窗规则的应用，扫描窗口至少延长到这么久（弹窗比开屏晚十几秒） */
        const val BRAND_POPUP_WINDOW_MS = 60_000L

        val SPLASH_ACT_STRONG = listOf(
            "splash", "splashad", "welcome", "adactivity", "advert", "startup"
        )

        /** Activity 名带这些词, 基本可以认定是开屏/广告页 */
        val SPLASH_ACT_HINTS = listOf(
            "splash", "welcome", "adactivity", "advert", "launch", "startup", "guide", "ad."
        )

        /** 广告 SDK 的容器控件 ID 特征 */
        val AD_CONTAINER_HINTS = listOf(
            "ad_container", "ad_splash", "splash_container", "tt_splash", "ad_layout",
            "ad_root", "adview", "gdt", "ksad", "mobads", "pangle", "beizi", "sigmob",
            "ad_frame", "adviewcontainer"
        )
    }

    /**
     * 信息流「处置类」动作文案。
     *
     * 这类按钮不是「跳过广告」，而是「改变你看到的内容」：点了会减少推荐、屏蔽博主、
     * 甚至让整条信息流变成「不感兴趣，已减少此类内容」。用户只是滑到那里、根本没打算表态，
     * 被自动点一下就是纯损失，而且不可撤销。
     *
     * 规则库里这类条目不少（微博、B 站、酷安都有），它们对「跳过广告」毫无帮助 ——
     * 广告本来就在信息流里，点掉一张只会换来「已减少此类推荐」的提示卡。
     * 所以这里不是「默认关闭的可选功能」，而是硬性不做。
     */
    private val FEED_ACTION_WORDS = listOf(
        "不感兴趣", "对此内容", "屏蔽", "减少推荐", "减少此类", "内容质量",
        "相似内容", "太多重复", "重复或相似", "不推荐", "投诉", "举报", "撤销"
    )

    /**
     * 信息流卡片上「打开更多菜单」的控件 ID 特征。
     *
     * B 站的 `lttx:tv.danmaku.bili:3` 就是拿「广告」二字当触发条件、再点 `more_icon`，
     * 点开的是卡片右下角的负反馈菜单 —— 下一步必然是「不感兴趣」。
     * 这类动作链从头到尾都不该发生。
     */
    private val FEED_ACTION_IDS = listOf(
        "more_icon", "more_btn", "ic_more", "iv_more", "menu_more", "ad_more"
    )

    /**
     * 社交互动类控件 ID 特征 (点赞/评论/转发/收藏/阅读量)。
     * 这些控件常带 count 字样或纯数字, 极易被误认成「倒计时跳过按钮」。
     */
    private val SOCIAL_ID_PATTERNS = listOf(
        "interaction", "like", "comment", "share", "fav", "collect",
        "praise", "thumb", "readcount", "read_count", "viewcount",
        "view_count", "zan", "forward", "reply_count", "digg"
    )

    /**
     * 有「通用能力」的类型: 就算这个应用在规则库里没有对应的规则, 也照样值得跑。
     *
     * 只有开屏一项符合 —— 它是引擎自己兜得住的 (按文案与控件 ID 语义全屏找,
     * 再加上角落探测), 也正是这个应用的核心卖点。
     * 其余十类完全依赖规则库: 库里没有这个应用, 就一条都匹配不上, 跑了也是白跑。
     */
    private val GENERIC_TYPES = setOf(SkipType.SPLASH.key)

    /**
     * 【2026-11-18 F-114/F-118】「窗口外类」：分段 / 局部 / 功能 / 其他。
     * 这四类不再受 inapp 大类开关拦截（accept()），其应用的内容变化可触发扫描
     * （hasInappScanGrant），订阅 categories[].enable 提供类型默认值。
     */
    private val WINDOW_FREE_TYPES = setOf(
        SkipType.SEGMENT_AD.key,
        SkipType.LOCAL_AD.key,
        SkipType.FEATURE.key,
        SkipType.OTHER.key
    )

    private fun ruleSwitchEnabled(pkg: String, rule: Rule): Boolean =
        settings.isRuleGroupEnabled(pkg, rule)

    /** 统一全局开屏在候选与派发前使用相同的应用范围和开关。 */
    private fun unifiedGlobalSplashAllowed(pkg: String, rule: Rule): Boolean =
        rule.isUnifiedGlobalSplash && rule.matchesGlobalApp(pkg, isSystemApp(pkg), isLauncher(pkg)) &&
            settings.isAppEnabled(pkg) && !settings.isWhitelisted(pkg) && ruleSwitchEnabled(pkg, rule)

    private fun hasApplicableGlobalSplash(pkg: String): Boolean =
        repo.gkdGlobal.any { unifiedGlobalSplashAllowed(pkg, it) }

    /** 专属规则的等待或未完成读取不能被更宽的全局规则绕过。 */
    private fun unifiedGlobalSplashBlocked(): Boolean =
        splashRuleWaiting || fallbackReadUnavailable || incompleteLiveRules.isNotEmpty()

    private var globalLabelRevision = -1
    private var globalLabelSources: List<Rule> = emptyList()
    private var globalLabelRules: List<Rule> = emptyList()

    /** 标签只是文字模板的替代选择器，查询、引用、配额和唤醒仍属于同一个原生域。 */
    private fun globalRulesWithLabels(): List<Rule> {
        val sources = repo.gkdGlobal
        val revision = settings.revision.intValue
        if (globalLabelRevision == revision && globalLabelSources.size == sources.size &&
            sources.indices.all { globalLabelSources[it] === sources[it] }) return globalLabelRules
        val labels = settings.customSplashLabels().sorted()
        val expanded = ArrayList<Rule>(sources.size + labels.size)
        val extended = HashSet<String>()
        for (template in sources) {
            expanded.add(template)
            if (!template.isUnifiedGlobalSplash || template.nativeRuleIndex != 0 ||
                !template.matchSelector.contains("text") || labels.isEmpty()) continue
            val identity = template.nativeAlternativesId ?: "${template.id}:custom-labels"
            if (!extended.add(identity)) continue
            val states = mutableMapOf(identity to template.actionState)
            for ((index, label) in labels.withIndex()) {
                val literal = kotlinx.serialization.json.JsonPrimitive(label).toString()
                expanded.add(template.copy(
                    id = "${template.id}:label:$index",
                    matchSelector = "[text=$literal || desc=$literal]",
                    nativeAlternativesId = identity,
                    legacyDisableId = template.legacyDisableId ?: template.id,
                    note = "自定义开屏标签"
                ).apply {
                    isGlobal = template.isGlobal
                    isGlobalSplash = template.isGlobalSplash
                    shareActionState(states)
                })
            }
        }
        NativeRuleRuntime.bindRules(expanded)
        globalLabelSources = sources.toList()
        globalLabelRules = expanded
        globalLabelRevision = revision
        return expanded
    }

    private fun isTypeWorthRunning(type: String): Boolean =
        supportedTypes.contains(SkipType.normalize(type)) || SkipType.normalize(type) in GENERIC_TYPES

    @Volatile
    private var splashScan: Runnable? = null

    /**
     * 快查是否看到了广告迹象（树上有「跳过」文字或全屏广告容器）。
     *
     * true 时窗口事件的扫描闸门从 2.5 秒降到 600ms —— 迟到渲染的广告（微信小程序、
     * B站贴片）能在出现的那一刻就被抓住，而不是等下一拍。
     */
    @Volatile
    private var lateAdSuspect = false

    /**
     * 上一次看到的「当前包的应用窗口数量」。
     *
     * 变了 = 有弹窗/浮层窗口出现或消失（迅雷会员推广弹窗就是独立窗口）。
     * 用来触发「去窗口栈里多看一眼」，比每轮无脑补看窗口栈便宜。
     */
    private var lastAppWindowCount = -1

    /**
     * 上一次「候选为空 + 快查有跳过字样 → 抓整树走 LATE-AD」的时刻。
     *
     * 这条慢路（抓整树）最多 800ms 一次：否则微信小程序页上随时可能触发，
     * 引擎每 300ms 抓一棵几百节点的整树，真正的广告反而被拖慢。
     */
    private var lastLateAdProbeAt = 0L

    /** 上一次打印「快路径入口」的时刻 */
    private var lastFqTraceAt = 0L

    /**
     * 上一次窗口事件里的 Activity 名，用于判「进入小程序容器」这个跳变。
     *
     * 只在 onWindowStateChanged 里更新。小程序内部的浮层 / 半屏面板会连抛好几个
     * 窗口事件（顶层 Activity 仍是 AppBrandUI00），靠跳变判据而不是「是小程序就重建」，
     * 才不会在广告跳完、面板开合时反复重建会话。
     */
    /** 每会话允许「索引查空后抓一次树核实」的次数（第 9 项配套，防漏跳） */
    private var indexMissTreesLeft = 0

    private var lastMpWinAct: String? = null

    /**
     * 本次会话是否已经在小程序容器里建过（2026-11-21）。
     *
     * `mpEnter` 只在**窗口事件**里判断一次：用户从微信点开小程序时会话刚建、
     * 不到 2 秒不重建；之后广告是同一 Activity 里的浮层、不再抛窗口事件，
     * 于是永远等不到重建 —— 第 10 组（开屏广告-微信小程序）的 matchTime
     * 从「进入微信」起算，10 秒后已经过期，候选里根本没有它。
     * 现在扫描时也补一次判断，用这个标记避免反复重建。
     */
    @Volatile
    private var sessionIsMiniProgram = false

    /** 诊断开关: 打印界面控件树 (排查某个 App 跳不掉时打开) */
    @Volatile
    var debugDump = false
        get() = field && com.sheepskip.app.data.DebugGate.allowed()
    /**
     * 整树打印的二级开关（文件 `files/debug_dump_tree`）。
     *
     * 2026-11-14 教训：`debug_dump` 一开，每轮打印整棵树，7 秒就能塞 1677 行，
     * 用户看到广告、切回来打字那几十秒里，关键的 MATCH / SKIP 早被冲掉了 ——
     * 连查三次都是「日志里没有那一刻」。日常排查只要 CAND / MATCH / SKIP，
     * 真要看树时再单独 touch 这个文件。
     */
    @Volatile
    var debugDumpTree = false
        get() = field && com.sheepskip.app.data.DebugGate.allowed()
    /**
     * 现场归档开关 (`files/hunt_tree`)。
     *
     * 和 debugDump 分开是有意的：debugDump 每轮都打整棵树，日常开着费电、把 logcat 刷满；
     * 这个开关只在「遇到全屏广告容器但读不到跳过按钮」那一刻写一次文件，
     * 平时零开销。用来蹲那种开二十次才轮到一回的广告素材。
     */
    @Volatile
    var huntTree = false
        get() = field && com.sheepskip.app.data.DebugGate.allowed()
    /** 临时诊断: 打印每次扫描的耗时拆解 (capture / 规则匹配) */
    @Volatile
    var profiling = false
        get() = field && com.sheepskip.app.data.DebugGate.allowed()

    // ---------- 事件入口 ----------

    /**
     * 息屏 / 亮屏。息屏期间一切扫描停摆。
     *
     * 无障碍事件在息屏后并不会完全停止: 后台应用、音乐播放器、推送到达都会刷新界面,
     * 事件照样投递过来。之前没有任何一道「屏幕是关着的」的判断, 于是在用户睡得最沉的
     * 那几个小时里, 引擎仍在按事件节流一遍遍抓界面树 —— 纯粹的耗电, 而且不可能有产出
     * (屏幕上根本没有广告在播)。这里直接整块关掉, 并把会话清空,
     * 亮屏后由下一次窗口事件重新开始。
     */
    fun setScreenOn(on: Boolean) {
        if (!disposed) screenTransitions.submit(on)
        if (!on) nativeIngress.invalidate()
        if (!on && !disposed && gkdHostDelegate.isInitialized()) gkdHost.pause()
    }

    /** Coalesced screen work; the native host applies GKD ScreenOn resets after confirmation. */
    private fun applyScreenState(on: Boolean, revision: Long) {
        if (disposed) return
        cancelRuleWork()
        // An already submitted gesture may still report its real result, but must
        // not hold the next wake or schedule work on behalf of an old screen.
        pendingAction = null
        actionScanPending = false
        stopSplashScan()
        // Retain legacy bookkeeping; native ScreenOn owns its rule-state reset below.
        idleSince = 0L
        screenshotQuietUntil = 0L
        // A real screen transition must not reuse a pre-transition power sample.
        lastPowerCheck = 0L
        if (!on) {
            RunLog.i("SCREEN off 息屏, 停止全部扫描 rev=$revision")
            return
        }
        if (!screenTransitions.isCurrent(revision) || !screenWorkAllowed()) return
        if (GkdExecutionHost.READY_FOR_DEVICE) {
            // Preserve the wake intent even if payment/silent mode delays foreground confirmation.
            gkdHost.screenOn()
            return
        }
        if (paymentSuspended || settings.silentMode) return
        RunLog.i("SCREEN on 亮屏, 单次确认前台 rev=$revision")
        val pkg = topAppWindowPkg() ?: return
        // A screen switch can arrive while the window IPC is blocked.
        if (!screenTransitions.isCurrent(revision) || !screenWorkAllowed()) return
        if (pkg == service.packageName || isMuted(pkg) || isLauncher(pkg) || isSystemUiPkg(pkg)) return
        currentPkg = pkg
        if (sessionPkg != pkg || sessionStart == 0L) startSession(pkg)
        requestScan(true, null, true)
    }

    /**
     * 屏幕是否亮着。两秒最多问一次系统。
     *
     * 广播是主路径 (响应及时), 这里是保底: ColorOS 上息屏广播实测有收不到的情况,
     * 一旦漏了, 后面所有事件都会被当成「屏幕亮着」照常处理, 白跑一整夜。
     * 两秒一次的 binder 调用开销可以忽略, 而事件本身可能一秒来几十条, 不能每条都问。
     */
    fun screenAwake(): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastPowerCheck < POWER_CHECK_MS) return screenWorkAllowed()
        lastPowerCheck = now
        val on = try {
            (service.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)
                ?.isInteractive ?: return screenWorkAllowed()
        } catch (_: Exception) {
            return screenWorkAllowed()
        }
        if (!on) {
            // Stop action admission immediately, then reconcile the service/mask on main.
            setScreenOn(false)
            requestScreenReconcile("engine-power-off")
            return false
        }
        if (!screenWorkAllowed()) requestScreenReconcile("engine-power-on")
        // Only the service can enable work, after restoring its subscriptions.
        return screenWorkAllowed()
    }

    /**
     * 诊断：静默闸日志（2026-12-02，只记录、不改行为）。
     *
     * 1202_092129 的现象：08:19 之后 62 分钟零规则求值，但窗口事件照收
     * （`ACT-RESET` 09:08/09:15/09:20 仍在打）。能造成这个组合的四道闸
     * —— `paused` / `settings.silentMode` / `paymentSuspended` / 白名单 ——
     * 原来在 return 时**一句话都不打**，日志里根本看不出是谁挡的。
     *
     * 这里只在「挡的闸变了」或同一道闸持续超过 30 秒时写一行；
     * 正常运行（没有任何闸生效）零输出、零分配。
     */
    private var gateSig = ""
    private var gateAt = 0L

    private fun noteGate(sig: String) {
        val now = System.currentTimeMillis()
        if (sig == gateSig && now - gateAt < 30_000L) return
        gateSig = sig
        gateAt = now
        RunLog.i("GATE $sig")
    }

    /**
     * Activity 变了，把 `resetMatch='activity'` 的规则清回可用状态。
     *
     * GKD 的语义是「Activity 变化时重置配额」。我们原来只在**包名变化**时重建会话，
     * `wakeAt`/`actionCount` 的重置挂在 `sessionStart` 上 —— 于是微博
     * `SplashActivity → MainActivity`（同包）永远不重置，规则点一次就 `dormant`，
     * 当天剩下的开屏全部跳不过。
     *
     * 2026-11-15 用户反馈「微博/移动/电信跳不了、app 里也没有记录」就是这条：
     * 五条特调规则全是 `n=1` + 默认 `resetMatch='activity'`，一次会话只够跳一次。
     */
    private fun resetActivityScopedRules(pkg: String, newAct: String) {
        val list = repo.gkdByApp[pkg] ?: return
        var n = 0
        for (r in list) {
            if (r.nativeScopeId == null && r.resetMatch == "activity") {
                /*
                 * 【2026-11-25 小程序组豁免 resetMatch】
                 * 微信容器在 LaunchProxyUI / AppBrandUI00 之间反复切，不是真正的
                 * 页面切换；重置 wakeAt 会让 actionDelay 的 800ms 从头数，用户实测
                 * 「稳定剩 2 秒才跳」。这里只重算配额与休眠，**保留 wakeAt**。
                 */
                val mpExempt = r.category == RuleCategory.SPLASH &&
                    r.activityIds?.any { it.contains("appbrand") } == true
                r.dormant = false
                r.resetActionQuota()
                if (!mpExempt) r.wakeAt = 0L
                n++
            }
        }
        if (n > 0 && debugDump) {
            RunLog.i("ACT-RESET pkg=$pkg act=$newAct rules=$n")
        }
    }

    /**
     * 亮屏 / 服务重连后重算「点击 / 触摸」订阅。
     *
     * 息屏时 eventTypes 归零，收不到任何事件，也就不知道前台是谁；
     * 亮屏后若前台已经停在一个有规则的应用上，不会再有窗口切换事件来触发更新 ——
     * 不重算就会一直少订这两类事件，少了「用户正在操作，别扫」的保护。
     */
    fun refreshInputEventSubscription() {
        val p = currentPkg
        updateInputEventSubscription(if (p.isNullOrEmpty() || p == service.packageName) null else p)
    }

    /**
     * 按需增减「点击 / 触摸」事件订阅（借鉴 GKD 的窄订阅思路）。
     *
     * GKD 只订窗口状态 + 内容变化两类事件；牛跳跳原来还订了点击与触摸，
     * 其中触摸是**每碰一次屏幕一条**、独立进程跨进程投递，后台时每次投递都可能
     * 唤醒进程。而这两类事件在牛跳跳里只服务于「用户正在操作，别扫」一个判断。
     *
     * 规则：只有「规则库里真有规则且已启用的应用在前台」，或「正在录制」时才订阅；
     * 别的应用没有广告要跳，收这些事件纯属浪费。
     */
    private fun updateInputEventSubscription(pkg: String?) {
        val svc = com.sheepskip.app.SkipService.instance ?: return
        val need = if (pkg.isNullOrEmpty()) {
            false
        } else {
            /*
             * 录制中：只有「录制目标就是当前前台」时才需要点击 / 触摸事件。
             * 之前写成 capturePkg 非空就算数 —— 录制一旦没正常停止就永久订阅，
             * 收窄这条路的意义直接被抵消掉。
             */
            val capturing = settings.captureEnabled && settings.capturePkg == pkg
            capturing || !settings.isWhitelisted(pkg) &&
                ((!isSystemApp(pkg) && settings.isAppEnabled(pkg) && repo.hasAnyRule(pkg, learnedRules, userRules)) ||
                    hasApplicableGlobalSplash(pkg))
        }
        if (svc.wantInputEvents != need) svc.setWantInputEvents(need)
    }

    fun onWindowStateChanged(pkg: String?, activity: String?, verifiedWindowId: Int = -1) {
        if (GkdExecutionHost.READY_FOR_DEVICE) return
        clearContentWindow()
        val p = pkg ?: return
        /*
         * 「按前台应用收窄点击 / 触摸订阅」已停用（2026-11-15）。
         *
         * 当时的想法是：没规则的应用不必收「每碰一次屏幕一条」的触摸事件。
         * 但漏判了**全局组规则** —— gkdGlobal / lttGlobal 里的开屏规则适用于**所有应用**，
         * 靠它们匹配的应用（中国移动就是）拿不到点击 / 触摸事件：
         *   - 中国移动：跳不了了（收不到「用户正在操作」的信号，节奏全乱）；
         *   - 迅雷：误触（同样收不到该信号，引擎在信息流里也敢扫）。
         * 结论：有全局组规则在，「用户正在操作」这个信号必须**常订**。
         * 待将来全局组机制改掉（按应用显式授权）后，再评估收窄。
         */
        if (p == service.packageName) {
            if (activity != null) {
                deferredScan.clear()
                cancelActionDelays()
            }
            return
        }
        if (pendingActionDelays.isNotEmpty() && p != currentPkg && !isSystemUiOverlay(p)) cancelActionDelays()
        // Activity 变化 → 重置 activity 作用域的配额（在覆盖 currentActivity 之前判）
        if (!activity.isNullOrEmpty() && activity != currentActivity) {
            resetActivityScopedRules(p, activity)
        }
        /*
         * 微信这类「整包排除」的应用: 连会话都不开。
         * 只记下当前窗口, 让后面的判断知道前台是谁, 然后立刻返回。
         */
        if (p in NEVER_SCAN) {
            if (sessionPkg != p) {
                sessionPkg = p
                setLastForeground(p)
                sessionStart = 0L
                idleSince = 0L
                RunLog.i("MUTE pkg=$p 已整包排除扫描")
            }
            currentPkg = p
            setCurrentActivity(activity, p)
            return
        }
        if (!screenWorkAllowed()) {
            requestScreenReconcile("window-paused")
            noteGate("win-paused pkg=$p act=$activity")
            currentPkg = p
            setCurrentActivity(activity, p)
            return
        }
        /*
         * 静默（首页大开关关掉）: 不建会话、不起开屏定时器、不发通知。
         *
         * 但「前台是谁」必须照记 —— 用户可能在静默期间连着切了好几个应用，
         * 恢复后第一条事件要是拿静默前的 lastForegroundPkg 去比，
         * 会被判成「从后台切回」（sessionResumed），而冷启动才允许按位置点，
         * 于是一恢复就跳不了。这里把当前应用也算作「刚在前台」。
         */
        if (settings.silentMode) {
            noteGate("win-silent pkg=$p act=$activity")
            if (sessionPkg != p) {
                sessionPkg = p
                sessionStart = 0L
                idleSince = 0L
            }
            setLastForeground(p)
            currentPkg = p
            setCurrentActivity(activity, p)
            return
        }
        /*
         * 通知栏下拉 / 截屏预览 / 电源菜单: 这些是系统界面自己的窗口, 不是"换了一个应用"。
         *
         * 之前没有单独判断, 它会被当成新前台 → startSession(systemui): 真正的应用被顶掉,
         * 开屏窗口从头计时、空闲判断错位, 回到应用又开一次会话。现在直接忽略这条事件:
         * 会话不动, 也不扫描。
         */
        if (isSystemUiOverlay(p)) return
        /*
         * 桌面不是「应用启动」。
         *
         * 回到桌面时窗口状态变化会以 launcher 的包名送过来, 以前它会被当成一次新会话:
         * 开 15 秒扫描窗口、订阅内容变化事件、每隔几秒抓一遍桌面那棵大控件树 ——
         * 而桌面上永远不会有开屏广告。用户一天回几十次桌面, 这就是几十次纯浪费。
         */
        if (isLauncher(p)) {
            /*
             * 桌面出现 = 人已经离开了刚才那个应用。
             *
             * 2026-11-09 实测：以前这里直接 return，lastForegroundPkg 还停在原应用包名，
             * 于是下一行 `p != lastForegroundPkg` 永远不成立 —— 「从桌面重新点开」被当成
             * 同一个会话沿用，sessionAge 一轮一轮往上攒（实测 12s → 22s → 33s），
             * 带 matchTimeMs(7s/10s) 的开屏规则全被 collectCandidates 过滤掉，
             * 候选从 13/24 条掉到 4/16 条。广告每次都在，却一次都跳不掉。
             * 清掉前台标记后，下次回应用必然重新开会话，规则窗口重新计时。
             */
            deferredScan.clear()
            lastForegroundPkg = null
            leftToLauncherAt = System.currentTimeMillis()
            /*
             * GKD 式止损（2026-11-17）：回到桌面立刻停掉开屏定时器。
             *
             * 以前只把 sessionStart 留着等它自己过期，于是定时器在桌面上每 300ms
             * 空转一轮 RUN enter → RUN bail: system window，约 8 秒才自停 —— 桌面
             * 永远不会跳广告，这 8 秒纯烧 CPU。停掉后由下面的 armLaunchWatch 接管：
             * 用户点图标那一刻它 150ms 内发现上层变成应用窗口，startSession 会重新
             * startSplashScan，和 GKD 的「前台变化重建 currentRules」是同一套语义。
             */
            stopSplashScan()
            /*
             * 挂一段「可能马上要点图标」的短观察，见 armLaunchWatch()。
             *
             * 中国移动实测：应用的 TYPE_WINDOW_STATE_CHANGED 要等到 1.5 秒才来，
             * 而开屏广告在 0.5~1.5 秒就已经播完 —— 等事件到了再建会话，整段广告已经错过。
             * 用户真正的冷启动路径是从桌面点图标，所以「离开桌面」这一刻就是最早的信号。
             */
            // 由真实窗口/内容事件确认离开桌面，不再每150ms主动读取窗口栈。
            return
        }
        /*
         * 白名单应用: 整包不介入。
         *
         * 不开会话、不抓界面树、不跑规则、不学习 —— 和「关掉这个应用的开关」不同:
         * 那种情况下引擎照样会为它开会话并扫描, 只是命中了不动作。
         *
         * 顺手把会话状态清掉: 白名单应用之前的那个应用可能还留着会话 (开始时间、已动作标记),
         * 不清的话, 用户从白名单应用切到别的应用时窗口计时会沿用旧的 —— 开屏窗口早就过期,
         * 规则反而在广告消失之后才命中。
         */
        if (settings.isWhitelisted(p)) {
            if (lastForegroundPkg != p) {
                // 只在真正切进白名单应用时打一行, 否则每次窗口事件都一条, 日志会被刷满
                RunLog.i("WL skip pkg=$p (白名单, 不扫描)")
            }
            if (sessionPkg != null || sessionStart != 0L) {
                sessionPkg = null
                sessionStart = 0L
                splashDone = false
                sessionActionDone = false
            }
            currentPkg = p
            setCurrentActivity(activity, p)
            setLastForeground(p)
            return
        }
        if (!screenAwake()) {
            currentPkg = p
            setCurrentActivity(activity, p)
            return
        }
        /*
         * 同一个应用再进来一次也算新会话。
         *
         * 从桌面重新打开时包名会先变成 launcher, 这里的 `p != lastForegroundPkg` 自然会成立;
         * 但「杀掉进程再拉起」「从通知/最近任务直接回到同一个应用」这类情况包名没变,
         * 会话计时会一直沿用上一次的 —— 于是开屏窗口早就过期, 固化下来的开屏规则
         * 反而要在十几秒后才被执行 (那次点击已经不在广告上了)。
         * 用一个较长的间隔来判定「这是一次重新打开」, 而不是在应用内切换页面时重置。
         *
         * sessionStart == 0 表示刚息屏过 / 刚被排除过, 同样当作重新打开。
         */
        val nowWin = System.currentTimeMillis()
        // 窗口事件同样重置跟进窗口
        lastAnyEventAt = nowWin
        val prevWinAt = lastWinEventAt
        lastWinEventAt = nowWin
        /*
         * 从后台切回来, 也要当一次「重新打开」。
         *
         * B站 / 酷安这类应用在后台待一会儿再回到前台, 会重新弹一次全屏品牌广告 ——
         * 它盖在主 Activity 上, 不换 Activity, 时间戳却还是老会话的。于是
         * `age > scanWindowMs`, 后面直接 return, 一次都不扫; 即使扫了,
         * 品牌规则的 matchTime(启动后 12 秒) 也早就过期。
         *
         * 判据用「距上次真正的应用窗口事件有多久」, 而不是会话开始时间:
         * 用户按 Home 出去那一下是 launcher, 被上面的分支 return 掉了, 不会污染它。
         *
         * 2026-11-11:「全屏品牌广告」改成全局默认开后, 这条必须收窄 —— 否则用户切回
         * 任何一个应用都会重开一个开屏窗口 (10 秒内反复抓树), 白耗电、也增加误触机会。
         * 只对「确实会在回前台时再弹一次广告」的应用生效: 用户点名的品牌广告名单,
         * 或者库里真有品牌 / 会员弹窗 / 阅读页规则的应用。
         */
        val backFromBackground = prevWinAt != 0L && nowWin - prevWinAt > RETURN_GAP_MS &&
            pkgReopensWithAd(p)
        val stale = p == lastForegroundPkg && sessionStart == 0L ||
            (p == lastForegroundPkg && nowWin - sessionStart > SESSION_REFRESH_MS) ||
            backFromBackground
        /*
         * 进程被杀后重启 / 从通知直达：没有桌面事件，包名也没变，上面三条都不成立。
         * 但冷启动一定会先抛一个系统启动窗口（`android.widget.FrameLayout`），
         * 或直接进 SplashActivity。这时候旧会话早就过了开屏窗口 —— 它是新的一轮
         * 开屏，必须重新计时，否则规则窗口还是过期的。
         *
         * 判据只看「会话确实老了 + 距上次窗口事件很久」，绝不能把「刚跳过广告」
         * 当成新会话的起点（见下面 2026-11-09 的误触修复说明）。
         */
        val actLow = (activity ?: "").lowercase()
        val startWindow = actLow == "android.widget.framelayout" ||
            actLow.contains("splash") || actLow.contains("launch")
        /*
         * 2026-11-09 修「跳过后还误触」：**不能拿 splashDone 当重建理由**。
         *
         * 开屏广告跳完的那一刻，广告层销毁 / 主页入场 / 浮层会连着抛好几个
         * `android.widget.FrameLayout` 窗口事件，间隔经常 >1.2 秒。旧条件把
         * 「这个会话已经跳过广告」当成「该开新一轮了」，于是在广告刚关掉、
         * 人正要翻到消息 / 评论页时重建会话：splashDone 等会话状态被清零，
         * lastUserInputAt 也跟着清掉 —— 坐标规则就在「提醒」页、回复列表里
         * 又按记忆位置点了一刀（豆瓣 0.87/7.5% 正压在右上「全部已读」附近，
         * 酷安 0.865/14.5% 正落在评论图片上）。
         *
         * 现在只认「真的离开过很久」：会话年龄已超过两倍开屏窗口，且距上一次
         * 应用窗口事件 > RETURN_GAP_MS。开屏过程中的窗口切换（几秒内）一律
         * 不再重建；从桌面回来由 `p != lastForegroundPkg` 负责，长时间后台
         * 回来由 backFromBackground 负责，广告迟到由 LATE-AD 负责。
         */
        val reopened = p == sessionPkg && startWindow &&
            nowWin - sessionStart > scanWindowMs * 2L &&
            prevWinAt != 0L && nowWin - prevWinAt > RETURN_GAP_MS
        if (p != lastForegroundPkg || stale || reopened) startSession(p)
        /*
         * 进入小程序容器 = 一轮新的「开屏」。
         *
         * 小程序开屏广告在容器打开后 1~2 秒才渲染出来。以前会话还是微信聊天界面的老会话：
         * splashDone=true、带 matchTime 的开屏规则全部过期，只能靠「抓到树里有精确『跳过』
         * 才重建会话」的 LATE-AD 兜底 —— 那条路要等内容事件、再抓一棵 600 节点的整树，
         * 用户看到的就是「要等 3 秒」。
         *
         * 现在在**从非小程序窗口跳变进容器**的那一刻（LauncherUI → AppBrandLaunchProxyUI /
         * AppBrandUI00）就把会话重建：开屏定时器以 350ms 快扫接管、前 2.5 秒浅抓、
         * 规则 matchTime 从此刻重新起算 —— 和冷启动应用走同一条最快的路。
         *
         * 闸门（缺一不可）：
         *   - 跳变：上一个窗口不是小程序容器。容器内部的浮层 / 广告层销毁也抛窗口事件，
         *     但顶层 Activity 没变，不算进入 —— 否则跳完广告立刻重建，刚执行过的
         *     开屏规则又被放出来一次（零误触闸门）；
         *   - 会话确实老了：now - sessionStart 超过开屏窗口。刚重建过 / 正在开屏窗口内
         *     的会话不动，定时器已经在跑。
         */
        /*
         * 「进入小程序」判定（2026-11-21 修正，用户判断「打开小程序窗口没有被识别」）。
         *
         * 原判据要求「上一个窗口不是小程序容器」。问题：从一个小程序返回微信、
         * 再点开另一个时，微信并不一定抛一个 LauncherUI 的窗口事件 ——
         * `lastMpWinAct` 就一直停在 appbrand，第二次进容器 mpEnter 永远为 false，
         * 会话不重建、品牌规则的每会话配额（actionMax）已经用完 → 不跳。
         * 这正是用户说的「只跳了一个，再开另一个就不跳」。
         *
         * 现在只认「当前窗口是小程序容器」，是否真正重建由下面的 2 秒门槛决定 ——
         * 容器内的活动页切换（AppBrandUI00 → 另一个 AppBrandUI）也会走到这里，
         * 但那本来就该给一轮新的开屏窗口（可能是另一个小程序的广告）。
         */
        /*
         * 【2026-11-25 删掉「窗口标题当容器证据」这条退路】
         *
         * 原来 act=null 时会读 focused 微信窗口的 title：不是「微信」就当在小程序容器里，
         * 借它触发 MP-NEW 重建开屏会话。问题有两个：
         *
         * ① 证明不了。真机实测容器 title 和搜索页 title **都是空串**，
         *    在微信搜索页上会持续误判成「刚进小程序」，每 300ms 重建一次会话
         *    （15:48 那段日志里 25 秒刷了几百行 RULES，就是这么来的）。
         *
         * ② 没用了。真正进容器时 WINDOW_STATE_CHANGED 会给 `AppBrandUI*` / `LaunchProxyUI` /
         *    `PluginUI`，`mpByAct` 那条路就足够（实测在线日志都带着这些类名）。
         *    （2026-12-02 之后读不到 Activity 不再拒绝规则，但 title 仍然不能当页面证据。）
         */
        val mpByAct = activity != null && isMiniProgramAct(activity)
        val mpEnter = mpByAct
        if (mpByAct) lastMpWinAct = activity
        /*
         * ★ 顺序修复（2026-11-21，小程序不跳的真因）。
         *
         * 现场日志：
         *   RULES pkg=com.tencent.mm candidates=4        ← 候选在 currentActivity 更新前算
         *   WIN   pkg=com.tencent.mm act=...AppBrandUI00  ← 3ms 之后才更新
         * 结果候选里只有 4 条不限定 activity 的规则，
         * `gkd:com.tencent.mm:10`（开屏广告-微信小程序，activityIds 限定 appbrand）被过滤掉，
         * 于是树里明明有「广告」按钮却一条规则都跑不到。
         *
         * 重建会话（startSession→startSplashScan）会立即触发一次扫描，
         * 那次扫描读的是**旧的** currentActivity。所以必须先把 activity 写进去。
         */
        if (!activity.isNullOrEmpty()) setCurrentActivity(activity, p)
        if (mpEnter) {
            val nowMp = System.currentTimeMillis()
            /*
             * 门槛从 `> splashWindowMs`（15 秒）收到 2 秒（2026-11-18）。
             *
             * 典型路径是「打开微信 → 20 秒内点开小程序」，原门槛下这种会话**不算老**、
             * 于是不重建：规则 matchTime 仍从微信启动那一刻起算，10 秒窗口可能已经烧掉一半，
             * 广告稍晚渲染就整组休眠 —— 用户感知就是「要等 3 秒」。
             * 「进入容器」这个跳变本身已经很硬（上一个窗口不是小程序容器），
             * 只要避开刚建会话那一下，就不必再等满一个开屏窗口。
             */
            /*
             * 门槛 2 秒 → 600 毫秒（2026-11-23 用户反馈「小程序要等 3 秒才跳」）。
             *
             * 这个门槛的作用只是「避开刚建会话那一下」——进容器本身已经是硬跳变
             * （上一个窗口不是小程序容器），没必要等满 2 秒。2 秒里广告早渲染完了，
             * 用户体感就是「等半天才跳」。600ms 足够跳过会话初始化，
             * 又能在广告出现的第一时间给一轮新的开屏窗口。
             */
            if (nowMp - sessionStart > MP_REBUILD_MIN_MS && !sessionIsMiniProgram) {
                RunLog.i("MP-NEW act=$activity 进入小程序容器, 重建开屏会话 " +
                        "(原会话 age=${nowMp - sessionStart}ms)")
                // 同一个小程序内的重建：保留容器计时点（actionDelay 的起点）
                startSession(p, keepMpClock = true)
            }
        }
        /*
         * P0：Activity 刷新 → 唤醒 resetMatch='activity' 的规则（官方默认值）。
         *
         * 只认**真实 Activity 名**，且必须和上一次不同：开屏跳完后广告层销毁会连抛
         * 好几个 android.widget.FrameLayout，那种伪窗口不是页面切换，唤醒了就等于
         * 把刚点完的开屏规则又放出来一次（零误触闸门，别动）。
         * 会话不重建、不重置 splashDone，只给规则一次新的配额。
         */
        if (activity != null && !activity.startsWith("android.") &&
            activity != lastWakeActivity
        ) {
            val changed = lastWakeActivity != null
            val previousWakeActivity = lastWakeActivity
            lastWakeActivity = activity
            if (changed) {
                wakeRules(p, System.currentTimeMillis(), appStart = false, previousActivity = previousWakeActivity, nextActivity = activity)
                forcedWindowUntil = System.currentTimeMillis() + forcedWindowFor(p)
                if (debugDump) {
                    RunLog.i("WAKE activity=$activity (resetMatch=activity)")
                }
            }
        }
        /*
         * 不要把已知的 Activity 名擦成 null（2026-11-23 小米实测）。
         *
         * 小米上微信的窗口事件经常 act=null。原来的无条件赋值会把好不容易记下来的
         * Activity 名清掉，后续所有按 activityIds 限定的规则（小程序开屏组就是）
         * 全都被过滤。只在拿到非空值、或确实换了应用时才更新/清空。
         */
        val pkgChanged = p != currentPkg
        currentPkg = p
        /*
         * 广告 SDK 的代理 Activity 拿不到类名时，用聚焦窗口 title 兜底
         * （2026-11-23 爱其意：倍孜插屏页 actOk 永远 false，规则一条都跑不到）。
         * 只在本次事件没给类名时读，读不到就沿用旧值 —— 不会把已知值擦掉。
         */
        val actResolved = activity ?: focusedWindowActivityClass()
        if (!actResolved.isNullOrEmpty()) {
            setCurrentActivity(actResolved, p)
        } else if (pkgChanged || (currentActivityPkg != null && currentActivityPkg != p)) {
            /*
             * 读不到类名时本来「沿用旧值」更安全（小米上微信事件常不带类名）。
             * 但沿用的前提是**旧值属于同一个应用**：从迅雷切到招商银行，
             * 留着迅雷的 MainTabActivity 只会让 cmb.pb 自己的 activityIds 规则
             * 全被判「不在目标页面」（2026-11-25 日志实测 CLICK-OK 里 act 还是迅雷的）。
             * 所以归属包名对不上就丢掉，宁可暂时为空 —— 空值不会再拒规则，
             * 而是按 GKD 的语义不做页面判定（2026-12-02 起，见 collectCandidates）。
             */
            setCurrentActivity(null, null)
        }
        if (activity.isNullOrEmpty() && actResolved != null) {
            RunLog.i("ACT-PROBE pkg=$p 事件无类名, 取窗口 title 得 $actResolved")
        }
        // 窗口事件直接给到搜索页 Activity 时，立刻锁定（不依赖 run() 抓树那一轮）
        if (isSearchActivity(activity)) {
            searchPageLatched = true
            searchPageLatchedPkg = p
        }
        RunLog.event("window.changed", "pkg" to p, "eventClass" to activity,
            "activity" to currentActivity)
        RunLog.i("WIN pkg=$p act=$activity")
        // 已验证的 Activity 事件提供窗口 ID，即使没有候选也不必额外取根确认。
        if (p == sessionPkg && p == lastForegroundPkg && verifiedWindowId >= 0) {
            confirmedContentWindowId = verifiedWindowId
        }
        val now = System.currentTimeMillis()
        val age = now - sessionStart
        /*
         * 启动期之后的窗口切换: 这是弹窗最可靠的信号, 但也不能来一次扫一次 ——
         * 用户在应用内连着点几层页面, 每次都是一条窗口事件。
         * 这里限速, 并且如果这次切换是他自己刚点的, 就推迟到手指离开之后再补扫一次。
         */
        /*
         * 开屏已经跳掉了, 而且这个应用没有「窗口外才有意义」的规则: 到此为止。
         * 跳过之后界面会连续冒出好几个新窗口 (广告层销毁、主页入场、浮层),
         * 它们都不是广告, 扫一次就是几百毫秒的树遍历。
         */
        if (splashDone && !hasNativeRules(p) && !hasPostWindowTypes()) return
        /*
         * 启动期之后的窗口切换: 这是弹窗最可靠的信号, 但也不能来一次扫一次 ——
         * 用户在应用内连着点几层页面, 每次都是一条窗口事件。
         * 这里限速, 并且如果这次切换是他自己刚点的, 就推迟到手指离开之后再补扫一次。
         */
        /*
         * 跟进窗口过期了吗 —— 判据从「应用启动了几秒」换成「距上一次界面事件多久」。
         *
         * 2026-11-15 重构（对齐 GKD 的 followUpWindowMillis）：开屏广告可能在启动后
         * 2 秒出来、也可能 8 秒才出来，用启动时刻猜必然一头漏一头白扫。真正的信号是
         * 事件本身 —— 广告渲染完成会发 CONTENT_CHANGED，事件一到窗口就重新计时。
         */
        val inFollowUp = lastAnyEventAt > 0L && nowWin - lastAnyEventAt <= FOLLOW_UP_MS
        if (!inFollowUp) {
            /*
             * 窗口外还值不值得抓树, 取决于「这个应用还有没有窗口外才有意义的东西」。
             *
             * 开屏广告只活在启动那十几秒里; 窗口外再翻页, 页面切换本身不可能产生广告。
             * 真正会在窗口外冒出来的是弹窗 / 青少年提示 —— 而那需要这个应用真的配了这类规则,
             * 并且用户开着它。默认配置只开 splash 与 teen, 于是绝大多数应用
             * (没有青少年规则的那些) 在窗口外一次树都不再抓。
             *
             * 这一条是「装完之后整机变卡、一上午耗电 13%」的最后一块:
             * 用户在信息流里点进点出, 每一步都是一条窗口事件, 以前每次都抓一遍整棵树。
             */
            if (!hasNativeRules(p) && !hasPostWindowTypes()) return
            if (now - lastUserInputAt < INPUT_QUIET_MS) {
                scheduleDeferred(now)
                return
            }
            /*
             * 扫描闸门。快查看到广告迹象时改用热间隔（600ms）——
             * 迟到渲染的广告多等一拍就是多等一秒多，用户看到的就是「要等 3 秒」。
             * 热间隔只在会话开始后的 15 秒内有效，避免信息流里一直快下去。
             */
            val gap = if (lateAdSuspect && now - sessionStart < LATE_AD_HOT_WINDOW_MS) {
                LATE_AD_HOT_INTERVAL_MS
            } else {
                LATE_STATE_INTERVAL_MS
            }
            if (now - lastRunAt < gap) return
        }
        run(force = true, splashEventPkg = p)
        // 换界面了, 之前的空转判断作废 —— 新界面可能立刻就有弹窗
        idleScans = 0
    }

    /**
     * **只在启动那一段出现**的类型 —— 窗口期过后再为它们抓树就是纯耗电。
     *
     *   - 开屏广告 (`splash`): 定义就是「一进应用盖满屏」;
     *   - 青少年模式 (`teen`): GKD 里全是启动时的弹窗。
     *
     * 全屏广告 (`full_ad`) **不在这里**。以前把它算进来, 结果是:
     * 酷安在详情页后台待久了会主动弹一个全屏广告, 而引擎早已进入 IDLE, 一次都不看 ——
     * 用户看到的正是「回来就被广告糊一脸」。
     */
    /**
     * UI 通用文案。出现在绝大多数界面上, 拿它当「跳过按钮」必然误点。
     * 用于固化拦截 (见 solidifySplashRule)。
     */
    private val BROAD_UI_TEXTS = listOf(
        "关闭", "取消", "返回", "确定", "确认", "完成", "知道了", "我知道了",
        "同意", "不允许", "稍后", "下次", "以后再说", "忽略", "不再提示"
    )

    /**
     * 功能性控件的 ID 特征 (开关 / 勾选 / 滑动条 / 标签栏 / 搜索框)。
     * 它们长得像"可点的按钮", 但点下去是在改设置, 不是关广告。
     */
    private val FUNCTIONAL_VIEW_IDS = listOf(
        "switch", "checkbox", "check_box", "toggle", "seekbar", "seek_bar",
        "radio", "tab_", "tabbar", "tab_bar", "search", "menu_item", "nav_back", "iv_back"
    )

    /**
     * 这些控件 ID 是「通用容器」, 学下来毫无意义 —— 点它等于点屏幕中心。
     * 实测酷安学到过 [vid="root_view"], 之后开屏就往屏幕中间点一下。
     */
    private val GENERIC_CONTAINER_IDS = listOf(
        "root_view", "rootview", "content", "decor_content", "decorview",
        "container", "main", "layout", "fragment_container", "action_bar_root"
    )

    /**
     * 打包器生成的占位 / 混淆资源名。
     *
     * 爱奇艺把大量控件统一命名为 `unused_res_a`、`unused_res_b`…，同一棵首页树上就有
     * 五个同名节点。任何以它为选择器的规则都会「命中一次、乱点一片」，绝不能固化。
     */
    private val AMBIGUOUS_VIEW_IDS = listOf(
        "unused_res", "unused_", "undefined", "placeholder", "no_id", "noname"
    )

    private val STARTUP_ONLY_TYPES = setOf(
        SkipType.SPLASH.key, SkipType.TEEN.key
    )

    /**
     * 全屏广告: 任何时候都可能冒出来, 但**只在窗口变化时看一眼**, 不做周期性巡检。
     *
     * 它通常是一个新的 Activity / 对话框窗口 —— 窗口事件就是最准的信号,
     * 而且这类事件本来就很少 (用户翻页才有一条)。周期性抓树 (3 秒一次) 才是耗电大头,
     * 那一档留给「局部广告 / 更新提示」这种需要盯着内容变化的类型。
     */
    private val WINDOW_EVENT_ONLY_TYPES = setOf(SkipType.FULL_AD.key)

    /**
     * 开屏窗口之外, 还有没有值得为它抓一次树的类型 (窗口事件触发)。
     *
     * 判据是 [activeTypes] —— 它已经是「这个应用确实有规则」∩「用户确实开着」的交集,
     * 所以这里不需要再猜: 只要剩下任何一类非启动期的类型, 就继续扫。
     */
    /**
     * 这一条规则是不是「小程序开屏」规则，且当前确实在小程序容器里。
     *
     * 判据两条都要满足：
     *   - 当前 Activity 是小程序容器：AppBrandUI / MiniChatActivity / 名字里带 miniapp；
     *   - 规则所属分组名带「小程序」—— 规则库就是这么命名的（见 assets/gkd.json5）。
     *
     * 微信 / QQ / 支付宝的小程序都用这套容器命名，三家的规则组也能对得上。
     */
    private fun isMiniProgramSplashRule(rule: Rule, act: String): Boolean {
        if (!rule.groupName.contains("小程序")) return false
        return isMiniProgramAct(act)
    }

    /**
     * 当前是不是在小程序容器里（微信 / QQ / 支付宝三家通用这套命名）。
     *
     * 2026-11-17 实测：微信小程序广告的树里**只有「跳过」文字，没有广告 id**，
     * 而「广告迟到」的兜底判据要求「文字 + 广告 id 同时出现」—— 小程序永远不满足，
     * 于是会话不重建、开屏规则不重新计时、候选一直是空的，
     * 只能靠文字兜底（via=root）勉强跳掉，慢了整整一拍。
     */
    /**
     * 微信是否处在小程序容器里 —— 按**窗口标题**判断（2026-11-23 小米实测）。
     *
     * 小米（HyperOS）上微信的窗口事件经常不带类名：日志里就是 `WIN pkg=com.tencent.mm act=null`。
     * 而「进入小程序」的判定、开屏会话重建全都挂在 Activity 名上 —— 拿不到就永远不重建，
     * 订阅里小程序开屏组的 matchTime（10 秒）从微信启动那刻开始算，早过期了，
     * 规则整组休眠。用户看到的就是「小米手机上小程序广告不跳」。
     *
     * 窗口标题是另一条独立证据（v70 实测）：主页 title=「微信」，容器窗口 title=空串。
     * title 读不到（null）时按「不是容器」处理，与旧行为一致。
     */
    /**
     * 从**聚焦窗口的 title** 兜底取当前 Activity 类名（2026-11-23 爱其意实测）。
     *
     * 广告 SDK 的代理 Activity（如倍孜 `com.beizi.ad.v2.activity.BeiZiNewInterstitialActivity`）
     * 不抛带类名的 WINDOW_STATE_CHANGED，`verifiedActivity` 也查不到它（不在 Manifest 里），
     * 于是 currentActivity 永远停在主 Activity，所有 activityIds 限定到广告页的规则
     * 全部 `actOk=false`，一条都跑不到。
     *
     * Android 会把 Activity 类名放进窗口 title（`WindowManager.LayoutParams.getTitle()`），
     * 这里直接读它。只接受「像类名」的值（含 '.' 且以 Activity 结尾），
     * 其它（空串、「微信」这类应用名）一律不认，避免把窗口标题当类名用。
     *
     * 【2026-11-25 用户实测三条问题的共同根因：必须校验窗口归属的包名】
     *
     * 原来是「遍历所有窗口，谁 focused 且 title 像类名就返回谁」，**不看这个窗口属于哪个应用**。
     * 转场瞬间事件不带类名时，就会把**上一个应用**的 Activity 名当成当前应用的：
     *
     *  - 豆瓣冷启动（16:00:42 实测）：
     *    `MATCH rule=gkd:com.douban.frodo:0:5:0 target=id=ad_view`
     *    `SKIP-SEARCH-ACT act=com.tencent.mm.plugin.fts.ui.FTSDetailUI 搜索页不跑开屏规则`
     *    —— 豆瓣规则明明命中了 ad_view，却因为 act 还是微信的 FTSDetailUI（含 `.fts`）
     *    被判成搜索页，整组开屏规则一条都不许动手，用户看到的就是「豆瓣今天都跳不了」。
     *
     *  - 微信搜索页（15:45:20 实测）：`RULE-HIT ... act=com.xunlei.downloadprovider.frame.MainTabActivity`
     *    —— 人正在微信里，引擎却记着迅雷的 Activity。
     *
     * 修法：**只认属于当前前台包的那个窗口**。上游把 currentPkg 传进来比对，
     * 拿不到包名（root=null 的窗口）一律跳过 —— 宁可沿用旧值，也不串包。
     */
    private fun focusedWindowActivityClass(): String? {
        val wantPkg = currentPkg
        if (wantPkg.isNullOrEmpty()) return null
        val wins = windowList() ?: return null
        for (w in wins) {
            if (w.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val focused = try {
                w.isFocused
            } catch (_: Exception) {
                false
            }
            if (!focused) continue
            /*
             * 包名门（本次修复的核心）：窗口的 root 拿不到包名就不认。
             *
             * 不能拿 title 里的类名来反推包名 —— 广告 SDK 的代理 Activity 包名和
             * 宿主应用不同（倍孜那类就是），反推会把正常的兜底也挡掉。
             * 这里只做一件事：证明这个窗口属于当前前台应用，证明不了就不用它。
             */
            val wp = try {
                w.root?.packageName?.toString()
            } catch (_: Exception) {
                null
            }
            if (wp != wantPkg) {
                if (debugDump) {
                    RunLog.i("ACT-PROBE-SKIP focused 窗口属于 $wp, 不是前台 $wantPkg, 不当类名用")
                }
                continue
            }
            val t = try {
                w.title?.toString()
            } catch (_: Exception) {
                null
            } ?: continue
            if (t.contains('.') && t.endsWith("Activity")) return t
        }
        return null
    }

    private fun isMiniProgramAct(act: String): Boolean {
        if (act.isEmpty()) return false
        val a = act.lowercase()
        /*
         * 2026-11-18：判据从 `appbrandui` 放宽到 `appbrand`。
         *
         * 微信现在有两个容器：老的 `AppBrandUI00`（含序号）和新的
         * `AppBrandPluginUI`（插件化）。后者小写是 `appbrandpluginui`，
         * 里面**不含** `appbrandui` 这个子串 —— 原判据漏掉它，导致
         * 「进入小程序容器」不认识、会话不重建、规则 activityIds 也对不上。
         */
        return a.contains("appbrand") || a.contains("minichatactivity") || a.contains("miniapp")
    }

    /**
     * 树里有没有**精确**等于「跳过 / 跳過」的文字节点。
     *
     * 只认精确相等，不认「包含」—— 小程序页面里出现「跳过广告」之类字样的正常内容
     * 不该被当成开屏角标。配合 [isMiniProgramAct] 使用。
     */
    private fun hasExactSkipText(snap: NodeSnap): Boolean {
        val stack = java.util.ArrayDeque<NodeSnap>()
        stack.add(snap)
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            val t = n.text?.trim()
            if (t == "跳过" || t == "跳過" || t == "Skip" || t == "SKIP") return true
            for (c in n.children) stack.add(c)
        }
        return false
    }

    private fun hasPostWindowTypes(): Boolean {
        /*
         * P2：splashDone 之后的放行不再是无限期。
         * 过了 forcedTime 窗口，就只有新的 Activity / 窗口事件能重新唤醒规则，
         * 不再因为「这个应用开着局部广告类型」就一小时抓一小时树。
         */
        if (postWindowExpired(System.currentTimeMillis())) return false
        return activeTypes.any { it !in STARTUP_ONLY_TYPES }
    }

    /**
     * 值不值得**周期性**盯内容变化 (3 秒一次那种巡检)。
     *
     * 只有全屏广告的应用不给这一档: 它的广告是「新窗口」, 窗口事件已经够用,
     * 再按 3 秒一次抓树纯属白烧电。
     */
    private fun hasPolledPostWindowTypes(): Boolean {
        if (postWindowExpired(System.currentTimeMillis())) return false
        return activeTypes.any { it !in STARTUP_ONLY_TYPES && it !in WINDOW_EVENT_ONLY_TYPES }
    }

    /**
     * 用户操作过 (点击 / 滑动)。
     *
     * 这个时刻会被记下来, 之后 [INPUT_QUIET_MS] 内引擎不主动扫描:
     * 手指还在屏幕上, 说明人在正常用应用, 此时界面的变化不可能是「刚弹出来的广告」。
     */
    fun onUserInput(keyboard: Boolean = false) {
        val now = System.currentTimeMillis()
        if (keyboard) {
            // 实际打字仍是用户操作，但键盘事件不能唤醒宿主的规则会话。
            lastUserInputAt = now
            return
        }
        // 自己刚点的那一下不算用户操作 —— 否则跳完开屏会把紧接着的 1.5 秒也一起静默掉
        if (now - lastAutoActionAt < 900) return
        /*
         * 会话刚建立的头 1 秒不记。
         *
         * 点图标那一下的 TOUCH_INTERACTION_START 常常比启动窗口晚几百毫秒才送到，
         * startSession 里的 `lastUserInputAt = 0` 会被它**覆盖** —— 于是整个开屏期
         * 都被判成「用户在操作」，INPUT_QUIET_MS(1500ms) 正好把广告盖完。
         * 2026-11-13 中国移动实测：FB-CHECK 打出 user=true，03.6~05.2 整整 1.5 秒零扫描，
         * 而广告就在那 1.5 秒里播完。这条不是测试假象 —— 真人点图标同样会产生触摸事件。
         */
        if (sessionStart > 0L && now - sessionStart < 1_000L) return
        /*
         * 微信小程序触摸唤醒（2026-11-22 v73，无定时器方案）。
         *
         * 剩余失明场景（13:05 现场日志）：mp 组 matchTime=10s 烧完休眠后，
         * 用户静止看广告不产生事件，MP-REVIVE 挂在扫描循环里等不到下一个
         * 事件 —— 休眠到复活的 12 秒正好盖住广告。GKD 对这一幕的处理是
         * matchReset 在每次进入页面时重置计时；对齐到我们的模型：
         * 「用户点开小程序的那一下触摸」就是进入容器的标志——触摸事件
         * 走 inputEventTypes 通道，优先级最高，不会被内容节流吞掉。
         *
         * 这里只做唤醒（重建会话），不做扫描 —— 点击后 1.5 秒的
         * INPUT_QUIET 静默期由既有的 DEFER 补扫接管，广告在点击后
         * 1.5~3 秒弹出时规则已在窗口内。
         */
        if (currentPkg == "com.tencent.mm" && now - sessionStart > 2_000L) {
            val mpDormant = !hasNativeRules("com.tencent.mm") && repo.gkdByApp["com.tencent.mm"]?.any {
                it.nativeScopeId == null && it.dormant && it.category == RuleCategory.SPLASH &&
                    it.activityIds?.any { a -> a.contains("appbrand") } == true
            } == true
            if (mpDormant) {
                RunLog.i("MP-TOUCH 用户触摸唤醒休眠的小程序组规则 (act=$currentActivity)")
                startSession("com.tencent.mm")
                sessionIsMiniProgram = true
            }
        }
        lastUserInputAt = now
    }

    /**
     * 把这次扫描推迟到「用户操作结束后」。
     *
     * 用户点了一下按钮, 0.3 秒后新页面进来, 1 秒后弹出登录/青少年弹窗 —— 这是国产应用里
     * 最常见的顺序。如果因为「刚操作过」就把这几条事件全丢掉, 弹窗就再也没人管了。
     * 所以不是丢弃, 而是**延后一次**, 等手指离开屏幕再补看一眼。
     */
    private fun scheduleDeferred(now: Long) {
        if (deferredScan.scheduled || now - lastDeferredAt < DEFER_GAP_MS || !screenWorkAllowed() ||
            disposed || paymentSuspended || settings.silentMode) return
        val owner = sessionPkg ?: return
        val session = sessionStart
        if (session == 0L || currentPkg != owner || lastForegroundPkg != owner) return
        fun current() = !disposed && screenWorkAllowed() && !paymentSuspended && !settings.silentMode &&
            currentPkg == owner && sessionPkg == owner && sessionStart == session && lastForegroundPkg == owner &&
            !screenshotQuiet(System.currentTimeMillis())
        deferredScan.requestWhenReady(
            readyAt = { maxOf(now + 200L, lastUserInputAt + INPUT_QUIET_MS + 120L) },
            stillCurrent = ::current,
        ) {
            val input = lastUserInputAt
            if (!activeWindowIsSystemUi() && current()) {
                val completedAt = System.currentTimeMillis()
                if (input != lastUserInputAt && completedAt - lastUserInputAt < INPUT_QUIET_MS) {
                    scheduleDeferred(completedAt)
                } else {
                    lastDeferredAt = completedAt
                    requestScan(true, null, false, allowLegacy = true)
                }
            }
        }
        if (RunLog.isEnabled()) RunLog.i("DEFER 用户操作中, 已合并等待一次补扫")
    }

    /*
     * 扫描节流。
     *
     * 原来固定用 settings.scanIntervalMs (默认 120ms): 不管在哪个应用、离开屏多久,
     * 只要界面有一点变化 (滑一下信息流就能产生几十次事件), 就抓一遍整棵控件树、
     * 再拿上百条全局规则逐条去匹配。这是持续性的 CPU 开销, 装完之后整机变慢主要来自这里。
     *
     * 现在分三档:
     *   1) 息屏 —— 直接不扫;
     *   2) 用户正在操作 (1.5 秒内点过/滑过) —— 直接不扫;
     *   3) 会话前 25 秒 (开屏窗口) 按设定间隔扫, 之后内容变化不再触发扫描,
     *      只保留窗口切换, 并且限速 + 无命中时按倍数退避 (上限 1.2 秒)。
     */
    private fun clearContentWindow() {
        confirmedContentWindowId = -1
        emptyContentRevision = null
        emptyContentRules = null
    }

    fun onContentChanged(pkg: String? = null, windowId: Int = -1) {
        if (GkdExecutionHost.READY_FOR_DEVICE) return
        if (!screenWorkAllowed()) {
            requestScreenReconcile("content-paused")
            return
        }
        if (!screenAwake()) return
        /*
         * 自己界面里的高频事件一律不进引擎。
         *
         * 应用列表搜索框打字时，每敲一个字符就有一条 TYPE_WINDOW_CONTENT_CHANGED
         * （包名就是 com.sheepskip.app），输入法弹起后还有窗口层级变化。若交给引擎，
         * 它会每敲一下抓一次自己这棵几百节点的界面树 —— 用户感受到的就是
         * 「输入法页面打字很卡」。这里挡掉的不可能是广告；切走再切回来时
         * 窗口状态事件会照常重建会话、重置跟进窗口。
         */
        if (pkg == service.packageName) return
        val now = System.currentTimeMillis()
        // 同窗无适用规则才早退；等冷却或延迟的规则、新窗口不在此列。
        if (pkg != null && pkg == currentPkg && pkg == sessionPkg && pkg == lastForegroundPkg &&
            windowId >= 0 && windowId == confirmedContentWindowId &&
            emptyContentRevision == settings.revision.intValue && emptyContentRules === userRules && !settings.captureEnabled &&
            now - sessionStart >= fallbackWindowMs) return
        // 任何内容变化都重置跟进窗口：渲染还在继续，就还有扫的意义
        lastAnyEventAt = now
        /*
         * 「阅读页插页广告」类应用的豁免。
         *
         * 这类广告不在开屏窗口里：用户可能读了几分钟才翻到它，而且它出现的那一刻
         * 唯一的信号就是**内容变化**（翻页），没有新窗口、没有 Activity 切换。
         * 所以只要本应用装了这类规则，窗口外也允许内容变化触发一次扫描。
         *
         * 这不是「一直扫」：用户不翻页就没有内容变化事件，等于零开销。
         * GKD 的 FAQ 也是这个结论 —— 耗电取决于「启用规则数 × 事件刷新频率」，
         * 不是取决于窗口开多久。
         */
        val grant = hasInappScanGrant(currentPkg ?: "")
        /*
         * 开屏窗口内, 内容变化**允许**触发扫描, 但硬性节流到 SPLASH_SCAN_FAST_MS。
         *
         * 原写法是直接 return, 理由是「全部交给开屏定时器」。问题是定时器会按
         * idleScans 退避(最长 5 倍 = 1.75 秒), 于是两头落空:
         *   2026-11-13 中国移动实测 —— 会话 17.6 秒建立, 定时器在 18.6/18.9/19.1 扫了三次
         *   (全是首页树, 因为广告还没渲染), 之后退避到 1500ms, 下一次落在 20.6 秒;
         *   而广告在 19.2~20.2 秒播放。整整一秒的空档里, 既没有事件触发, 也没有定时器。
         *
         * 开屏广告恰恰是「渲染完成的那一刻最该看一眼」: 那时唯一的信号就是内容变化。
         * 这条路径不能堵。频繁本身是病, 但窗口内按 350ms 上限节流并不算频繁 ——
         * 京东 2.4 秒 7 次那种情况是两条路各按各的节奏叠出来的, 这里已经统一到同一档。
         */
        if (!hasNativeRules(currentPkg) && sessionStart > 0L && now - sessionStart <= scanWindowMs &&
            now - lastRunAt < SPLASH_SCAN_FAST_MS
        ) return
        /*
         * 已经确认主界面出来了 (homeDetected): 内容变化再多也不看。
         *
         * 早停原来只停了「开屏定时器」, 而内容变化是另一条独立的路 —— 实测京东启动
         * 2.3 秒判定主界面、停了定时器之后 1.2 秒, 又被一条内容变化事件拉起来抓了一次
         * 1099ms 的树。早停必须两条路一起停, 否则等于没停。
         *
         * **但启动头 3 秒例外** (2026-11-13 中国移动):
         * 它的首页先渲染完, 广告 1.5~2.5 秒才作为浮层盖上来。首页那棵树节点多、
         * 没有广告容器, looksLikeAppHome 在 1.0 秒就判了 true, 于是内容变化被这条
         * 挡死、定时器也退到 1200ms —— 广告盖上来那一刻没有任何路径能触发扫描。
         * 广告浮层出现时 View 树必然有内容变化, 这是最省的一条路, 不能在窗口内关掉。
         */
        if (!hasNativeRules(currentPkg) && homeDetected && !grant && now - sessionStart > SPLASH_NO_BACKOFF_MS) return
        /*
         * 通知栏 / 截屏浮窗盖在应用上时, 它们自己的内容变化会以 systemui 的包名送过来。
         * 这类事件既不该触发扫描, 也不该被当成"应用界面变了"。判据是"此刻最上层是谁" ——
         * 只看事件包名会误伤状态栏时钟那种刷新 (包名是 systemui, 但应用还在最上面)。
         */
        if (pkg != null && isSystemUiOverlay(pkg) && activeWindowIsSystemUi()) {
            noteHold(now, "系统界面覆盖")
            return
        }
        if (screenshotQuiet(now)) {
            blockedDuringShot++
            noteHold(now, "截屏静默")
            return
        }
        if (isMuted(currentPkg)) return
        // 这个应用已经没有可执行的类型, 且过了启动期: 连界面树都不抓
        // 阅读页规则的应用除外: 它的规则就是要等到「很久以后翻到广告」才用得上
        if (!hasNativeRules(currentPkg) && isIdle(now, currentPkg) && !grant) return
        // 用户正在应用内操作: 这些界面变化是他自己翻出来的
        // 例外同上 —— 阅读页广告恰恰是在「翻完页」那一刻冒出来的
        if (now - lastUserInputAt < INPUT_QUIET_MS && !grant) {
            noteHold(now, "用户操作中")
            scheduleDeferred(now)
            return
        }
        // 跟进窗口过期后，单纯的内容变化不再值得扫（弹窗靠窗口状态变化那条路）。
        // 判据是「距上次事件多久」，不是「应用启动了几秒」—— 见 FOLLOW_UP_MS 的注释。
        val followUpExpired = lastAnyEventAt > 0L &&
            now - lastAnyEventAt > FOLLOW_UP_MS
        if (!grant && followUpExpired) {
            // act 一并打出来：小程序被 HOLD 时，到底是 currentActivity 没更新成
            // AppBrandUI00，还是 needsInappKeepAlive 的名单没命中 —— 这两个要分开看，
            // 之前只有一句「已过开屏窗口」，两种原因长得一模一样。
            noteHold(now, "已过开屏窗口 pkg=${currentPkg ?: "?"} act=${currentActivity ?: "?"}")
            return
        }
        // 原生查询只合并，不在事件入口丢掉唯一一次内容变化。
        if (!hasNativeRules(currentPkg) && now - lastRunAt < currentInterval(now)) return
        run(force = false, splashEventPkg = pkg)
    }

    private fun isMuted(pkg: String?): Boolean = pkg != null && pkg in NEVER_SCAN

    private enum class FocusedWindow { APPLICATION, INPUT_METHOD }

    private fun confirmFocusedApp(pkg: String, eventWindowId: Int): FocusedWindow? = readNodeWithTimeout("foreground-window") {
        val windows = windowList().orEmpty()
        if (isInputMethodWindow(windows, eventWindowId)) return@readNodeWithTimeout FocusedWindow.INPUT_METHOD
        val foreground = windows.firstOrNull { it.isFocused } ?: windows.firstOrNull { it.isActive }
        if (foreground != null && foreground.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION &&
            windowPkgOf(foreground) == pkg) FocusedWindow.APPLICATION else null
    }

    /**
     * 有窗口增删 (`TYPE_WINDOWS_CHANGED`)。
     *
     * 这条事件比「界面内容变了」值钱得多: 一个弹窗出现, 通常意味着新 window 被添加。
     * 所以它不受 25 秒开屏窗口的限制, 任何时候都允许扫, 只是要限速、并且避开用户操作。
     * 没有它的话, 启动 25 秒之后才弹出来的青少年/更新提示就再也跳不掉了。
     */
    fun onWindowsChanged(pkg: String? = null, activity: String? = null, windowChanges: Int = 0, windowId: Int = -1) {
        if (GkdExecutionHost.READY_FOR_DEVICE) return
        clearContentWindow()
        if (!screenWorkAllowed()) {
            requestScreenReconcile("windows-paused")
            return
        }
        if (!screenAwake()) return
        val now = System.currentTimeMillis()
        if (pkg != null && isSystemUiOverlay(pkg) && activeWindowIsSystemUi()) return
        val focus = if (windowChanges and FOREGROUND_WINDOW_CHANGES != 0 && pkg != null && pkg != lastForegroundPkg &&
            !isSystemUiOverlay(pkg) && (isLauncher(pkg) || !isSystemWindow(pkg))) confirmFocusedApp(pkg, windowId) else null
        if (focus == FocusedWindow.INPUT_METHOD) return
        if (focus == FocusedWindow.APPLICATION && pkg != null) {
            if (isLauncher(pkg) || isMuted(pkg) || settings.isWhitelisted(pkg) ||
                (isSystemApp(pkg) && !hasApplicableGlobalSplash(pkg)) || pkg == service.packageName) {
                deferredScan.clear()
                lastForegroundPkg = null
                lastAnyEventAt = 0L
                globalSplashBudget.reset(false)
                stopSplashScan()
                return
            }
            startSession(pkg)
            currentPkg = pkg
            setCurrentActivity(activity, pkg)
            lastAnyEventAt = now
            run(force = true, splashEventPkg = pkg)
            return
        }
        /*
         * 窗口变化也可能带来一次页面切换（2026-11-19 酷安实测）。
         *
         * 酷安「搜索框 → 搜索结果页」只抛 WINDOWS_CHANGED，不抛 WINDOW_STATE_CHANGED，
         * currentActivity 会一直停在旧页；订阅里限定新 Activity 的规则（局部广告-信息流广告）
         * 因此永远进不了候选。这里在包名一致时补一次 activity 更新。
         * 只接受「属于本包、且像 Activity」的类名（verifiedActivity 已过滤 View 类名）。
         */
        if (pkg != null && activity != null && pkg == currentPkg &&
            activity != currentActivity && activity.startsWith("$pkg.")
        ) {
            /*
             * ★ 小程序容器不被非小程序页面覆盖（2026-11-21，why=6 的覆盖来源）。
             *
             * 微信的窗口栈里同时挂着主界面和新开的容器，`onWindowsChanged` 取到的
             * 顶层 activity 常常还是 `LauncherUI`（或代理页）—— 它会把
             * `onWindowStateChanged` 刚设好的 `AppBrandUI00/01/PluginUI` **覆盖掉**，
             * 于是 activityIds 限定 appbrand 的第 10 组规则全被拒（REJ why=6），
             * 小程序就只能靠品牌兜底偶尔点一下。
             *
             * 规则：当前是"小程序容器"、而新来的不是 → 保留容器的 activity。
             * 退出小程序时会由 onWindowStateChanged 正常写入 LauncherUI。
             */
            /*
             * ⛔ 彻底不再覆盖（2026-11-21 第二次修正）。
             *
             * 上一版的「保护」写成了 `当前是 appbrand 且新来的不是 → 不覆盖`，
             * 但 currentActivity 早被前面某次覆盖成了 LauncherUI，
             * 保护条件自然不成立，于是继续被覆盖 —— 日志里
             * `REJ6 ... act=com.tencent.mm.ui.LauncherUI` 就是这个结果。
             *
             * 结论：**activity 只能由 onWindowStateChanged 写**。
             * onWindowsChanged 拿到的 activity 来自窗口栈顶部，微信/小程序这种
             * 多窗口应用里它经常是主界面，用它覆盖只会把正确值打回去。
             * 这里只保留诊断，不写字段。
             */
            /*
             * 【2026-11-22 恢复性写入】容器类名是高可信信号，允许单向写入。
             *
             * 上面「彻底不再覆盖」防的是反向误报：窗口栈顶层报 LauncherUI，
             * 把正确的容器值打回去。但用户复现实锤（v68 日志 + GKD 对比）：
             * 微信复用 AppBrandUI Activity 时不抛 WINDOW_STATE_CHANGED，
             * currentActivity 停在 LauncherUI —— mp 组规则 actOk=false 全链路被拒，
             * GKD 靠主动轮询每次都能跳，我们只能靠品牌兜底。
             *
             * 现在只放一个方向：新 activity 是小程序容器（appbrand）而当前不是
             * → 写入。容器类名含 appbrand 前缀，LauncherUI 不会误报成它；
             * 反方向（容器 → LauncherUI）依旧拒绝，v66 的保护语义不变。
             * 退出小程序时由 onWindowStateChanged 正常写入 LauncherUI。
             */
            if (pkg != null && activity != null &&
                isMiniProgramAct(activity) && !isMiniProgramAct(currentActivity ?: "")
            ) {
                setCurrentActivity(activity, pkg)
                if (debugDump) {
                    RunLog.i("WINS-MP act=$activity 容器类名写入")
                }
                /*
                 * 与 onWindowStateChanged 的 MP-NEW 同门槛：容器进入是硬跳变，
                 * 会话超过 2 秒就重建 —— 小程序组的 matchTime 从此刻重新起算。
                 */
                val nowMp = System.currentTimeMillis()
                if (pkg == currentPkg && nowMp - sessionStart > 2_000L &&
                    !sessionIsMiniProgram
                ) {
                    RunLog.i("MP-NEW(win) act=$activity 窗口变化发现容器, 重建会话 " +
                            "(原会话 age=${nowMp - sessionStart}ms)")
                    startSession(pkg, keepMpClock = true)
                    sessionIsMiniProgram = true
                }
            }
            if (debugDump && isMiniProgramAct(activity)) {
                RunLog.i("WINS-ACT 忽略覆盖 cur=$currentActivity new=$activity")
            }
            if (debugDump) RunLog.i("WIN-UPD pkg=$pkg act=$activity (from windows-changed)")
        }
        if (screenshotQuiet(now)) {
            blockedDuringShot++
            return
        }
        /*
         * 小窗 / 分屏：没有 Activity 切换, 只有窗口尺寸和层级在变。
         *
         * 这类场景 onWindowStateChanged 往往一次都不来, 会话于是从没建立过 ——
         * 原来这里直接 `return`，导致小窗里的开屏广告永远不跳（2026-11-05 用户实测）。
         * 改成: 没有会话时, 从窗口栈里认一下当前最上层的应用, 补建一次会话。
         *
         * 只在「本来就没有会话」时做, 不碰已有会话 —— 免得正常应用里每次窗口变化
         * 都把会话重置一遍。
         */
        if (sessionStart == 0L) {
            val top = topAppWindowPkg() ?: return
            if (isMuted(top)) return
            startSession(top)
            run(force = false, splashEventPkg = top)
            return
        }
        if (isMuted(currentPkg)) return
        /*
         * 开屏已经跳掉了, 这条会话的活干完了。
         *
         * 跳过之后界面会连续冒出好几个新窗口 (广告层销毁、主页入场、浮层), 每一条都值得扫吗?
         * 不值得 —— 它们不是广告。实测网易云跳完 1.1 秒又抓了一棵 1515ms 的树, 什么都没找到。
         * 只有这个应用还配了弹窗/青少年这类"窗口外才有意义"的规则时, 才继续看。
         */
        if (!hasNativeRules(currentPkg)) {
            if (splashDone && !hasPolledPostWindowTypes()) return
            if (isIdle(now, currentPkg)) return
            if (now - lastRunAt < LATE_STATE_INTERVAL_MS) return
        }
        if (now - lastUserInputAt < INPUT_QUIET_MS) { scheduleDeferred(now); return }
        run(force = false, splashEventPkg = pkg)
    }

    /** 被抑制掉的扫描计数, 每 12 秒最多汇报一次 (用来证明「真的没在扫」) */
    private var holdCount = 0
    private var lastHoldLogAt = 0L

    // ---------- 系统界面覆盖 / 截屏 ----------

    /*
     * 通知栏下拉、截屏预览、电源菜单都是 com.android.systemui
     * (ColorOS 的截屏浮窗是 com.oplus.screenshot) 的窗口。
     *
     * 这里刻意**不维护**"覆盖层是否打开"的状态: 试过用事件驱动一个状态机, 结果是两头出错 ——
     * 通知栏还开着时底下应用也在报窗口事件, 状态被反复解除又挂上 (实测几百毫秒抖动一次);
     * 覆盖层收起时又只剩内容变化事件, 等不到解除, 只能靠 90 秒兜底。
     * 所以每次都直接问一句"现在最上层的是谁": 一次根节点读取, 换来的是永远准确的判断,
     * 而且不需要任何超时兜底。
     */

    /** 截屏静默期间挡掉的扫描次数 */
    private var blockedDuringShot = 0
    /** 截屏静默截止时刻: 这之前不抓界面树 */
    @Volatile private var screenshotQuietUntil = 0L

    /**
     * 系统界面自己的包名。
     *
     * 通知栏 (shade)、截屏后的预览浮窗、电源菜单、音量面板都挂在 systemui 上 ——
     * 它们出现时前台"看起来"像是换了一个应用, 但那不是用户在用一个新应用, 而是他在
     * 拉通知栏、截屏、准备关机。这种时候扫描毫无意义, 而且很容易误伤 (截图里出现被跳过后的画面)。
     */
    fun isSystemUiOverlay(pkg: String?): Boolean {
        val p = pkg ?: return false
        if (p in SYSTEM_UI_PKGS) return true
        return p.startsWith("com.android.systemui") ||
            p.contains("systemui") ||
            p.contains("screenshot") ||
            p.contains("screenrecord")
    }

    /**
     * 此刻真正盖在最上面的是不是系统界面。
     *
     * 只读一次根节点的包名, 不遍历子树 —— 比抓整棵控件树便宜得多。
     */
    private fun activeWindowIsSystemUi(): Boolean {
        val p = try { service.rootInActiveWindow?.packageName?.toString() } catch (_: Exception) { null }
        return isSystemUiOverlay(p)
    }

    private fun financialWindowAllowsScan(pkg: String, windowId: Int?): Boolean =
        // 翼支付原有启动分类已验证；这个扫描闸用于此前按整包保护的金融应用。
        pkg == com.sheepskip.app.SkipService.BESTPAY_PACKAGE || !com.sheepskip.app.SkipService.isFinancialHost(pkg) ||
            (service as? com.sheepskip.app.SkipService)?.financialLaunchAllowed(pkg, windowId) == true

    /** 动作前读取实际活动/焦点窗口；不能用记住的应用窗口绕开系统覆盖层。 */
    private fun actionWindowReady(pkg: String, windowId: Int? = null, rejectIme: Boolean = false,
        acceptWindows: ((List<android.view.accessibility.AccessibilityWindowInfo>) -> Boolean)? = null): Boolean {
        if (disposed || paymentSuspended || pkg.isEmpty() || isSystemUiOverlay(pkg) ||
            !screenActionCurrent() || settings.silentMode || !screenAwake() ||
            !financialWindowAllowsScan(pkg, windowId)) return false
        return readNodeWithTimeout("action-window") {
            val windows = windowList().orEmpty()
            if (rejectIme && imeVisible(windows)) return@readNodeWithTimeout false
            if (acceptWindows != null && !acceptWindows(windows)) return@readNodeWithTimeout false
            val foreground = windows.filter { it.isActive || it.isFocused }
            if (foreground.isNotEmpty()) {
                foreground.all { windowPkgOf(it) == pkg } &&
                    (windowId == null || foreground.any { it.id == windowId })
            } else {
                val root = service.rootInActiveWindow ?: return@readNodeWithTimeout false
                root.packageName?.toString() == pkg &&
                    (windowId == null || root.windowId == windowId)
            }
        } == true && !paused && !paymentSuspended && !disposed && !settings.silentMode &&
            financialWindowAllowsScan(pkg, windowId)
    }

    /**
     * 截屏 / 录屏。
     *
     * 截屏的瞬间不应该有跳过动作: 用户想要的是眼前这一屏, 不是被点掉之后的下一屏。
     * 这里只做短暂静默 (截屏落盘 + 系统浮窗的时间足够), 过后自动恢复。
     */
    fun onScreenshot() {
        val now = System.currentTimeMillis()
        if (now < screenshotQuietUntil) return
        screenshotQuietUntil = now + SCREENSHOT_QUIET_MS
        RunLog.i("SHOT 检测到截屏, 静默 ${SCREENSHOT_QUIET_MS}ms")
    }

    private fun screenshotQuiet(now: Long): Boolean {
        if (now >= screenshotQuietUntil) {
            if (blockedDuringShot > 0) {
                RunLog.i("SHOT off 截屏静默结束, 期间拦下 $blockedDuringShot 次扫描"
                )
                blockedDuringShot = 0
            }
            return false
        }
        return true
    }

    private fun noteHold(now: Long, why: String) {
        holdCount++
        if (now - lastHoldLogAt < HOLD_LOG_MS) return
        RunLog.i("HOLD pkg=$currentPkg lastReason=$why, 自上次记录以来共拦下 $holdCount 次请求")
        lastHoldLogAt = now
        holdCount = 0
    }

    /**
     * 刷新「这个应用有哪些类型真的会被执行」。
     *
     * 详情页的灰色「暂无」就是这个状态在界面上的样子: 没有规则的类型, 界面不给开关,
     * 引擎也不该为它跑任何东西。之前的实现里, 这个判断只存在于界面上 —— 引擎侧
     * 对「没有任何规则的 App」照样每 120~300ms 抓一遍整棵控件树、再拿上百条选择器去匹配,
     * 匹配的还是一个空集合。装完之后机器发烫变慢, 相当一部分来自这种空转。
     *
     * 签名里带上规则条数和设置版本号: 规则更新、自学习新增、用户改开关都会让它重算,
     * 否则会一直用旧结论。
     */
    private fun refreshTypes(pkg: String) {
        val sig = "$pkg|${settings.revision.intValue}|${repo.gkdByApp[pkg]?.size ?: 0}|" +
            "${repo.gkdGlobal.size}|${repo.lttByApp[pkg]?.size ?: 0}|${learnedRules.size}|${userRules.size}"
        if (sig == typesSignature) return
        typesSignature = sig
        // 规则可能刚更新过（内置库换版 / 用户导入），布尔缓存作废
        inappProbePkg = null
        val sup = HashSet<String>(4)
        val active = HashSet<String>()
        fun addRule(r: Rule, samePkg: Boolean) {
            if (!samePkg || !r.valid || r.skipType.isEmpty()) return
            sup.add(r.skipType)
            if (ruleSwitchEnabled(pkg, r)) active.add(r.skipType)
        }
        repo.gkdByApp[pkg]?.forEach { addRule(it, true) }
        globalRulesWithLabels().forEach { addRule(it, unifiedGlobalSplashAllowed(pkg, it)) }
        repo.lttByApp[pkg]?.forEach { addRule(it, true) }
        learnedRules.forEach { addRule(it, it.pkg == pkg) }
        userRules.forEach { addRule(it, it.pkg == pkg) }
        supportedTypes = sup
        activeTypes = active
        RunLog.i("TYPES pkg=$pkg supported=${sup.joinToString(",")} active=${activeTypes.joinToString(",")}"
        )
    }

    /**
     * 这个应用此刻是否「无事可做」: 没有任何一个开着且有规则的类型, 而且已经过了启动期。
     *
     * 启动期必须保留 —— 开屏广告就在那二十几秒里, 而且规则库里 微博/豆瓣/京东/百度网盘/
     * 网易云 这些有开屏广告的 App 一条 splash 规则都没有, 全靠通用兜底和角落探测;
     * 一上来就停手, 等于把这些 App 的开屏又放回去了。
     */
    /**
     * 开启一个新的「会话」: 一个应用从被打开到离开之间的那段时间。
     *
     * 会话归谁所有要记清楚。早先只看 `pkg != lastForegroundPkg`, 而窗口事件里
     * 系统弹层 (通知栏、系统对话框、toast) 也会来一条 —— 它顺手把会话改判给
     * com.android.systemui, 真正的前台应用就再也对不上号了: 启动窗口、空闲判断全线错位。
     */
    /**
     * 开启新会话。
     *
     * [keepMpClock] = true 用于「同一个小程序内的会话重建」（MP-NEW）：
     * 重建只应重置规则配额与 matchTime，**不能重置「容器出现时刻」**——
     * 那个时刻是 actionDelay(800ms) 的计时起点。2026-11-24 实测：
     * 一次小程序开屏里重建了两次，每次把起点清零，800ms 永远数不完，
     * 表现就是「等了六七秒才点」+「有时干脆不跳」。
     */
    private fun startSession(p: String, keepMpClock: Boolean = false) {
        if (keepMpClock && sessionPkg == p && hasNativeRules(p)) {
            // 容器内场景刷新不是app重进；原生配额由真实适用集/resetMatch负责。
            sessionIsMiniProgram = true
            requestScan(false, null, true)
            return
        }
        cancelRuleWork()
        RunLog.endRejectionSession()
        nativeFollowUpUntil = System.currentTimeMillis() + FOLLOW_UP_MS
        cancelActionDelays()
        /*
         * 上一个应用会话的索引快路径汇总，一次会话只打一条。
         * hit 就是「省掉的抓树次数」，用来对比改造效果与评估耗电。
         */
        if (idxRuns > 0) {
            RunLog.i("IDX-STAT prev=$sessionPkg runs=$idxRuns keys=$idxKeys hits=$idxHits " +
                    "costMs=$idxCostMs savedTrees=$idxHits"
            )
        }
        idxRuns = 0
        idxKeys = 0
        idxHits = 0
        idxCostMs = 0L
        unlabeledFallbackDone = false
        globalIndexFired = false
        val enteredForeground = p != lastForegroundPkg
        sessionPkg = p
        setLastForeground(p)
        sessionStart = System.currentTimeMillis()
        // 同包 Activity 跳转及旧会话计时刷新不等于重新进入前台。
        globalSplashBudget.reset(enteredForeground)
        if (enteredForeground) netdiskIndexProbed = false
        if (!keepMpClock) {
            sessionIsMiniProgram = false
            // 只有真正换了应用/退出小程序，容器计时点才归零
            mpRealContainerAt = 0L
        } else {
            sessionIsMiniProgram = true
        }
        // 每会话给一次「索引查空 → 抓树核实」的机会（第 9 项配套，防漏跳）
        indexMissTreesLeft = 1
        /*
         * 「兜底按需点亮」的探测次数归零。
         *
         * 每次会话最多探 [MAX_BRAND_PROBE] 次（见 BRAND-AUTO 那段）：一趟开屏广告
         * 半秒内就会被抓到，探太多次只是白走树。用户对省电有硬要求，这里给个硬上限。
         */
        brandProbeCount = 0
        // 组级上限与「自有组已命中」都是按会话算的, 换应用就重来
        groupFireCount.clear()
        sessionMatchedGroups.clear()
        // Activity 变化要在会话内单独唤醒（官方默认 resetMatch='activity'）
        lastWakeActivity = null
        // 主动查询的有限窗口：从这里起算，过期后不再无限期放行
        forcedWindowUntil = sessionStart + forcedWindowFor(p)
        /*
         * 刚才是从后台切回来的吗?
         *
         * 判据是「这个包上一次开会话是在多久以前」。应用刚退到后台又切回来,
         * 两次会话之间只隔几秒; 而真正的冷启动 (从桌面点开) 之前, 这个包
         * 通常已经安静了很久 —— 或者本次运行里压根没见过它。
         *
         * 为什么要记这个: 开屏广告是**冷启动**才有的东西。从后台切回来时屏幕上
         * 是恢复出来的界面, 把它当成广告去试探, 点到的就是用户正在看的内容。
         */
        val prev = pkgLastSessionAt[p] ?: 0L
        /*
         * RESUME_WINDOW_MS 是 5 分钟，用户在 5 分钟内反复「回桌面 → 点图标」测一个应用时，
         * 每一次都会被这句判成「后台切回」，lastUserInputAt 于是一直不清零，
         * 逐应用坐标规则一次都跑不了（用户手上那一下点图标是绕不开的）。
         * 刚经过桌面、且紧接着就来启动窗口的，是货真价实的冷启动 —— 按冷启动处理。
         * 不经桌面的「从别的应用直接切回来」仍然是 resumed，防误触语义不变。
         */
        // 冷启动慢的应用（小寻、天猫精灵这类）从点图标到抛启动窗口可能要 4~6 秒，
        // 3 秒窗口会把它们误判成「后台切回」，坐标规则一条都跑不了。放宽到 8 秒。
        val coldFromLauncher = leftToLauncherAt > 0L &&
            sessionStart - leftToLauncherAt in 0L..8_000L
        sessionResumed = !coldFromLauncher && prev > 0L &&
            sessionStart - prev < RESUME_WINDOW_MS
        // 真正的冷启动（从桌面点开）解锁搜索页锁定，避免把下一次开屏也一起静默掉
        if (!sessionResumed && searchPageLatchedPkg == p) {
            searchPageLatched = false
            searchPageLatchedPkg = ""
        }
        pkgLastSessionAt[p] = sessionStart
        sessionActionDone = false
        splashDone = false
        homeDetected = false
        homeWatchUntil = 0L
        splashSceneSeen = false
        lastChainStepAt = 0L
        matchedKeys.clear()
        lastDispatchedRule = null
        badTargets.clear()
        sessionFeedBlocked.clear()
        // 搜索页锁定按包名保留：同一应用里 Activity/会话重建不应解锁（2026-11-19）
        lastSearchPage = false
        swipeDumpAt = 0L
        swipeRetry = 0
        idleSince = 0L
        /*
         * 冷启动才把「用户刚操作过」清零。
         *
         * 打开一个应用必然是从桌面/负一屏点了一下图标 —— 如果沿用那一记点击的时刻,
         * 开屏广告最关键的 1.5 秒就被当成「用户在操作」跳过了, 得不偿失。
         *
         * 2026-11-09 修：从后台切回、或应用内窗口重建（输入法弹出、评论弹窗）时
         * 也会开新会话，此时**不能**清零。实测酷安回复评论：输入法一弹会话重建，
         * 这一清零把「人正在打字」抹掉了，坐标规则误把正常页面当成自绘开屏点了一下，
         * 还弹出「翻篇吧」。从后台切回本来就不该重新试探开屏（见 sessionResumed 注释）。
         */
        /*
         * 2026-11-09 再收紧一次：去掉原来那个「上次输入超过 4 秒也清零」的旁路。
         *
         * 它会在应用内窗口重建（输入法、评论浮层、看图页）时，把人刚刚点过屏幕
         * 这件事抹掉 —— 用户点开评论里的图片，隔四五秒翻一下，重建会话后
         * lastUserInputAt 变回 0，坐标规则就把它当成「用户没碰过屏幕的冷启动第一屏」
         * 按位置点了一刀。酷安回复页看图、豆瓣「提醒」页的偶发误触都是这条。
         *
         * 现在只认真正的冷启动（sessionResumed=false）：从桌面点开、首次打开、
         * 或息屏 / 进程重启之后。应用内的一切窗口变化都不再清零。
         */
        /*
         * 除了真正的冷启动，再加一条：**会话建立前 800ms 内刚点过屏幕**也清零。
         *
         * 用户点图标 → 应用启动 → 会话建立，中间只隔几百毫秒，那一记触摸必然是
         * 「点图标」而不是「应用内操作」。但从桌面停留较久再点、或反复测同一个应用时，
         * coldFromLauncher 的 8 秒窗口会失效、sessionResumed 变成 true，于是
         * lastUserInputAt 被保留下来 —— 紧接着 INPUT_QUIET_MS(1500ms) 正好把广告盖完。
         * 2026-11-13 中国移动实测：FB-CHECK 一路 user=true，整段开屏被当成「用户在操作」，
         * 而广告就在那 1.5 秒里播完。
         *
         * 代价是「点输入框 → 输入法弹窗 → 窗口重建」也会清零，多扫几轮。
         * 坐标机制已删除，多扫不会带来误触，只是多抓几次树。
         */
        if (!sessionResumed || sessionStart - lastUserInputAt in 0L..800L) lastUserInputAt = 0L
        resetCounts(p)
        refreshTypes(p)
        if (settings.isAppEnabled(p)) {
            startSplashScan()
        } else {
            stopSplashScan()
            if (settings.canUseBrandFallback(p)) {
                // 默认未开的应用仅按窗口和内容事件识别，不为兜底常驻或轮询抓树。
                setContentEvents(true)
                val bornAt = sessionStart
                handler.postDelayed({
                    if (sessionPkg == p && sessionStart == bornAt && !wantsContentEvents(p)) setContentEvents(false)
                }, fallbackWindowMs)
            }
        }
        /*
         * 「从最近任务切回」补扫三次（0 / 400 / 1000ms）。
         *
         * 应用从后台恢复时不一定发窗口事件：系统直接恢复 surface，广告这时才渲染出来，
         * 而 startSession 之后的定时扫描已经被用户那次「切回」的操作挡住
         * （lastUserInputAt 在 resumed 会话里不清零），于是一整轮都扫不到广告。
         * 瞬启的 ForegroundBoost 用 5 连击解决同一个问题，但它是全局的、
         * 每个前台变化都打 5 次树，太重。
         *
         * 这里只在**判定为「从后台切回」**时补三次，且不重开会话 ——
         * 应用内窗口重建根本走不到这个分支，酷安「翻篇吧」那类误触不会回来。
         * 三次之后照常交给 startSplashScan 的节奏。
         */
        if (sessionResumed && settings.isAppEnabled(p)) {
            // 恢复只提交一次真实前台查询；后续由新事件、规则延迟/CD截止决定，不盲补三轮。
            requestScan(true, null, true)
            RunLog.i("RESUME pkg=$p 恢复前台，合并一次规则查询")
        }
    }

    /**
     * 把「这次真的跳成功了」的开屏固化成一条**自定义规则**。
     *
     * 为什么要有这一步:
     *   微博、豆瓣、京东、百度网盘、网易云 在 GKD 规则库里一条 splash 规则都没有 (只有弹窗/通知),
     *   它们的开屏全靠通用兜底与角落探测。兜底每屏都要重算一遍、探测每次都要从第一个点试起,
     *   既慢又不稳; 而详情页也因此一直显示「暂无」, 用户连关都关不掉。
     *   跳过成功的那一刻, 落点/控件 ID 就是答案, 记下来即可 —— 之后既能直接命中,
     *   也能让详情页把「开屏广告」变成可用开关。
     *
     * 落点、类型、生效页面都写进 files/sheepskip/user_rules.json, 与 GKD 订阅文件分属两个目录,
     * 规则库更新只覆盖 rules_update/ 下的 gkd 文件, 碰不到这里 (见 RuleUpdateManager)。
     */
    private fun solidifySplashRule(
        pkg: String,
        activity: String?,
        node: NodeSnap?
    ) {
        if (pkg.isEmpty()) return
        // 通用兜底关着的时候不该产生固化 (固化本来就是兜底的产物)
        // 固化只给「开了全屏品牌广告」的应用 (兜底本身也受同一个开关约束, 见下)
        /*
         * 只有用户给这个应用开过「全屏品牌广告适配」才写规则。
         *
         * 固化是一次**猜测**的产物, 不该自动变成永久行为 —— 极空间被写成 `[text="关闭"]`、
         * 相册被写成坐标、系统应用详情页被写成 `[vid="coui_switch"]`, 都是自动固化的结果。
         * 现在改成显式授权: 用户点名哪些应用需要专门适配, 引擎才为它们记规则。
         */
        if (!settings.isBrandAdapt(pkg)) return
        // 系统界面 / 截屏浮窗: 不给它们固化规则 (见 isNoRuleTarget)
        if (isNoRuleTarget(pkg) || isLauncher(pkg) || pkg in NEVER_SCAN) return
        // 白名单应用: 引擎根本没在它上面跑, 也就不该为它留下一条规则
        if (settings.isWhitelisted(pkg)) return
        /*
         * 固化规则一个应用只留一条，重复成功不重复写。
         * 2026-11-11 取消落点记忆后，产物只会是 GKD 选择器规则，不再有「同一应用
         * 并存多条位置」的情形。
         */
        if (userRules.any { it.pkg == pkg && it.skipType == "splash" }) return
        /*
         * 只固化「刚刚打开应用」那一段发生的事。
         *
         * 开屏广告是冷启动的产物; 启动窗口之外的"点击成功后界面变了"可能只是关掉了一个普通弹窗,
         * 拿它当开屏跳过去固化, 等于把日常操作误记成广告。
         */
        if (sessionStart == 0L || System.currentTimeMillis() - sessionStart > scanWindowMs + 3_000) return
        /*
         * 规则库里已经有这个应用自己的开屏规则时, 一般不必再造。
         *
         * 2026-11-11 「全屏品牌广告」改成全局默认开后, 这里必须换个判据 ——
         * 原来写的是 `&& !isBrandAdapt(pkg)`, 而现在 isBrandAdapt 对谁都返回 true,
         * 等于这条闸不存在: 每一个跳过成功的应用都会被写一条本机规则, 即使是 GKD 规则
         * 已经覆盖得好好的应用, 结果是规则越攒越多、还可能和订阅规则各点一次。
         *
         * 现在的口径与用户的要求一致 ——「没有对应的 gkd 规则才兜底」:
         *   - 库里没有开屏规则 → 学一条;
         *   - 库里有, 但这属于用户点名的品牌广告应用 (订阅多半早就对不上) → 也学一条。
         * 其余应用交给规则库, 不重复记。
         */
        val repoHasSplash = repo.gkdByApp[pkg]?.any { it.category == RuleCategory.SPLASH && it.valid } == true ||
            repo.lttByApp[pkg]?.any { it.category == RuleCategory.SPLASH } == true
        if (repoHasSplash && pkg !in Settings.DEFAULT_BRAND_ADAPT) return

        val actId = activity?.takeIf {
            it.contains('.') && !it.startsWith("android.") && it.length < 180 &&
                /*
                 * 【2026-11-25 固化出来的 Activity 必须是这个应用自己的】
                 *
                 * 现场（招商银行）：本机规则被写成了
                 *   "cmb.pb": [{ m:"[vid=\"marketing_count_skip\"]",
                 *                a:["com.xunlei.downloadprovider.frame.MainTabActivity"] }]
                 * —— activityAtClick 是串包残留的迅雷 Activity。
                 * 这条规则永远匹配不到（activityIds 对不上 cmb.pb），
                 * 却每轮都进候选、每轮被拒一次，是纯废规则。
                 * （2026-12-02 起读不到 Activity 不再拒绝规则，但串包写错的类名
                 *  仍是废值，这里「必须是本应用自己的 Activity」的要求不变。）
                 *
                 * 广告 SDK 的代理 Activity 包名和宿主不同，那种情况这里会落空 →
                 * 固化成不带 activityIds 的版本（只靠控件特征），同样是安全的。
                 */
                (it == pkg || it.startsWith("$pkg."))
        }
        var vid = node?.vid?.takeIf { it.isNotBlank() && it.length < 160 }
        var text = node?.text?.takeIf { it.isNotBlank() && it.length <= 8 }
        /*
         * 通用控件不能固化成「跳过按钮」。
         *
         * 实测极空间被固化成了 `[text="关闭"]` —— 任何界面的关闭按钮都命中, 于是
         * 「个别页面操作时突然被跳」。相册、相机被固化成了坐标 86%/7%, 系统「应用详情」
         * 页被固化成了 `[vid="coui_switch"]`(一个开关)。这些应用本来就没有开屏广告。
         *
         * 拦截两类:
         *   - 文案是 UI 通用词 (关闭/取消/确定/返回/完成/知道了/同意…);
         *   - 控件 ID 是功能性控件 (switch / checkbox / seekbar / tab / search …)。
         * 「跳过 / Skip / 跳过广告」这类仍然允许 —— 它们只在开屏语境里出现。
         */
        if (text != null && BROAD_UI_TEXTS.any { text == it || text.contains(it) }) {
            RunLog.i("SOLIDIFY skip pkg=$pkg 文案太泛: $text")
            text = null
        }
        if (vid != null && FUNCTIONAL_VIEW_IDS.any { vid!!.lowercase().contains(it) }) {
            RunLog.i("SOLIDIFY skip pkg=$pkg 控件是功能控件: $vid")
            vid = null
        }
        /*
         * 混淆后的通用资源名 —— 一律不许固化。
         *
         * 2026-11-11 爱奇艺实测：首页某个 `unused_res_a` 被兜底点了一下（界面变了），
         * 连续两次后被写成 `[vid="unused_res_a"]` 的开屏规则。而这个名字在爱奇艺
         * 首页/导航里**成片出现**（同一棵树上就有 5 个），以后每次打开爱奇艺都可能
         * 被这条规则点到推荐卡片或底部导航 —— 典型的"越学越乱点"。
         *
         * 判据用两重，任意一条命中就否掉：
         *   1) 名字本身是打包器生成的占位名（unused_res_* / undefined / placeholder…）；
         *   2) 这个名字在**当前这棵树上出现不止一次**（真正的跳过按钮是唯一的）。
         */
        if (vid != null) {
            val low = vid!!.lowercase()
            if (AMBIGUOUS_VIEW_IDS.any { low.contains(it) }) {
                RunLog.i("SOLIDIFY skip pkg=$pkg 控件名是混淆/占位名: $vid")
                vid = null
            } else if (node != null && countSameVid(node, vid!!) > 1) {
                RunLog.i("SOLIDIFY skip pkg=$pkg 控件在树上不唯一: $vid n=${countSameVid(node, vid!!)}"
                )
                vid = null
            }
        }
        if (vid != null && GENERIC_CONTAINER_IDS.any { vid!!.lowercase().contains(it) }) {
            RunLog.i("SOLIDIFY skip pkg=$pkg 控件是通用容器: $vid")
            vid = null
        }
        // 两者都被否掉 -> 不固化 (宁可下次再猜, 也别写一条乱点的规则)
        // 2026-11-11: 树里读不到按钮时不再退化为「记一个坐标」，直接放弃
        if (vid == null && text == null) return
        /*
         * 连续两次不同会话都成功才固化。
         *
         * 一次成功可能只是"点掉了一个恰好挡在前面的弹窗" —— 这类偶发没必要变成永久规则。
         * 计数在点击失败时会清零 (见 verifyAfterClick), 所以它真的是「连续」。
         */
        val streak = settings.bumpSplashStreak(pkg)
        if (streak < 2) {
            RunLog.i("SOLIDIFY hold pkg=$pkg streak=$streak (再成功一次才写入)")
            return
        }
        val id = "user:splash:$pkg"
        val acts = actId?.let { listOf(it) }
        /*
         * 学习产物就是一条标准 GKD 格式选择器规则（matches + activityIds），
         * 与订阅规则同构、同解析器、同编译链路，追加进本应用的规则组。
         * 不再生成任何坐标 / 屏幕比例 / dp 边距字段。
         */
        /*
         * 「跳过 05」这类带倒计时的文案不能按整串精确匹配。
         *
         * 固化时读到的 text 是当次那一秒的样子，写成 `[text="跳过 05"]` 之后，
         * 下次倒计时走到 3 就不命中 —— 实测百度网盘 / 百度贴吧学到的就是这种规则，
         * 等于白学一次。凡是「跳过」打头的，一律降成前缀匹配 + 小尺寸约束
         * （与订阅里那批开屏规则的写法一致），倒计时位数怎么变都能命中。
         */
        val textSelector = text?.let { raw ->
            val t = raw.trim()
            val prefix = listOf("跳过", "跳過", "Skip", "skip").firstOrNull {
                t.startsWith(it, ignoreCase = true)
            }
            if (prefix != null && t.length > prefix.length) {
                "[text^=\"$prefix\"][text.length<10][width<500][height<300]"
            } else {
                "[text=\"${esc(t)}\"]"
            }
        }
        val rule = when {
            vid != null -> Rule(
                id = id, source = RuleSource.USER, category = RuleCategory.SPLASH, pkg = pkg,
                matchSelector = "[vid=\"${esc(vid)}\"]", skipType = "splash",
                activityIds = acts, note = "开屏自动固化 · 控件 ID",
                appName = AppNames.get(service, pkg)
            )
            textSelector != null -> Rule(
                id = id, source = RuleSource.USER, category = RuleCategory.SPLASH, pkg = pkg,
                matchSelector = textSelector, skipType = "splash",
                activityIds = acts, note = "开屏自动固化 · 文案",
                appName = AppNames.get(service, pkg)
            )
            else -> return
        }
        rule.compile()
        if (!rule.valid) return
        try {
            store.upsertUserRule(rule)
        } catch (e: Exception) {
            RunLog.w("SOLIDIFY 保存失败 pkg=$pkg", e)
            return
        }
        val list = store.loadUserRules()
        userRules = list
        com.sheepskip.app.data.AppState.userRules.value = list
        com.sheepskip.app.data.AppState.ruleDirty.value = true
        refreshTypes(pkg)
        // 让 SkipService 那边也重新读一次 (界面统计、规则页要跟着变)
        (service as? com.sheepskip.app.SkipService)?.reloadRules()
        RunLog.i("SOLIDIFY pkg=$pkg ${rule.note} sel=${rule.matchSelector} act=$actId"
        )
    }

    private fun isIdle(now: Long, pkg: String?): Boolean {
        if (activeTypes.isNotEmpty()) {
            idleSince = 0L
            return false
        }
        // 会话还没开始, 或这个包名不是当前会话的主人 (还在切换中): 不作结论
        if (sessionPkg == null || sessionStart == 0L) return false
        if (pkg != null && pkg != sessionPkg) return false
        if (now - sessionStart <= startupGraceMs) return false
        if (idleSince == 0L) {
            idleSince = now
            RunLog.i("IDLE pkg=$pkg 无可用类型, 停止扫描与匹配 (supported=${supportedTypes.size})"
            )
        }
        return true
    }

    /** 当前这次扫描该等多长时间 */
    private fun currentInterval(now: Long): Long {
        /*
         * 阅读页：事件驱动，固定 1200ms 去抖。
         *
         * 500ms 太密：阅读器翻页/加载时内容事件会连着来好几条，每条都要抓一次整树。
         * 1200ms 仍然比「翻一页」快得多 —— 广告页停留的时间以秒计，用户感知不到延迟。
         * 同样不跟 idleScans 放大（放大到几秒就会整段错过广告页）。
         */
        // B站这类常驻订阅：浮层只存在 3 秒左右（「N秒后将展示广告」），
        // 2500ms 的节流会整段错过，压到 600ms 才能保证至少扫到两次。
        if (currentPkg in CONTENT_EVENT_APPS) return 600L
        // 微信小程序窗口同样：开屏广告只存在几秒，慢了就整段错过
        val cpNow = currentPkg
        if (cpNow != null && cpNow in CONTENT_EVENT_ACTIVITIES && needsInappKeepAlive(cpNow)) {
            return 600L
        }
        if (hasInappBrandRule(currentPkg ?: "")) return 1_200L
        // 【F-118】分段/局部/功能类应用：内容事件是它们唯一的广告信号，
        // 常订后用固定 1200ms 去抖（对齐阅读页档），防止高频 content 事件连抓整树
        if (hasInappScanGrant(currentPkg)) return 1_200L
        val base = settings.scanIntervalMs.toLong().coerceAtLeast(30L)
        val age = now - sessionStart
        /*
         * 窗口期内至少间隔 SPLASH_SCAN_FAST_MS。
         *
         * 「内容变化」触发扫描和「开屏定时器」触发扫描是两条独立的路径, 原来各自按自己的
         * 节奏走: 定时器 250ms 一次、内容变化 120ms 一次, 叠起来就是 ~100ms 抓一遍树 ——
         * 比两条路单独算都要密。这里把内容变化的下限抬到与定时器同档, 两条路互相不会加速。
         */
        /*
         * 窗口期内按用户设置走，但不超过 SPLASH_SCAN_FAST_MS(350)。
         *
         * 原来是 `coerceAtLeast(350)` —— 用户选「灵敏 33ms」会被悄悄抬回 350，
         * 那个选项等于摆设。现在改成 atMost: 33 就是 33, 120 就是 120, 300 会落到 300。
         */
        val normal = if (age <= userWindowMs) base.coerceAtMost(SPLASH_SCAN_FAST_MS)
        else base.coerceAtLeast(300L)
        val factor = when {
            /*
             * 启动头 3 秒不套用退避。
             *
             * 开屏广告延时渲染，退避攒到 1500ms 时，最后一次扫描和下一次之间
             * 正好盖住广告的全部播放时间（中国移动实测数据见 SPLASH_NO_BACKOFF_MS）。
             */
            age <= SPLASH_NO_BACKOFF_MS -> 1L
            idleScans < 3 -> 1L
            idleScans < 6 -> 2L
            idleScans < 10 -> 3L
            else -> 5L
        }
        return normal * factor
    }

    /** 用户手动点击 (自学习入口) */
    fun onUserClick(event: AccessibilityEvent, current: () -> Boolean = { true }) {
        if (!current()) return
        val now = System.currentTimeMillis()
        if (ActionFeedbackPolicy.isAutomaticClickEcho(now, lastAutoActionAt)) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == service.packageName) return

        /*
         * 录制是**唯一**的学习入口（2026-11-11 按用户要求取消自动学习）。
         *
         * 原来还会走「引擎猜场景 → 布防 → 用户碰巧点一下 → 记成候选」那条链，
         * 结果「允许」「底部 tab」「列表第一项」这类正常点击被塞进待确认，
         * 确认后变成在正常界面乱点的规则，用户也无法预期哪一下会被记住。
         * 现在只有用户明确点过「开始录制」，才把点击写进待确认列表；
         * 其余一律不记。
         */
        if (settings.captureEnabled) {
            captureClick(pkg, event, current)
        }
    }

    // ---------- 录制式学习 ----------

    /**
     * 开始录制。
     *
     * @param pkg 目标应用；空串表示不限（录所有前台应用里的点击）
     */
    fun startCapture(pkg: String) {
        settings.capturePkg = pkg
        settings.captureSince = System.currentTimeMillis()
        settings.captureCount = 0
        settings.captureEnabled = true
        RunLog.i("CAPTURE start pkg=${if (pkg.isEmpty()) "*" else pkg}")
    }

    /** 停止录制。reason 只用来打日志，界面会按 [settings.captureEnabled] 自己复位 */
    fun stopCapture(reason: String = "") {
        if (settings.captureEnabled) {
            RunLog.i("CAPTURE stop count=${settings.captureCount}${if (reason.isEmpty()) "" else " ($reason)"}"
            )
        }
        settings.captureEnabled = false
        settings.captureSince = 0L
        settings.capturePkg = ""
    }

    /**
     * 录制模式下的一次点击。
     *
     * 与 [onUserClick] 的后半段相比，去掉了三件事：布防检查、25 秒窗口、节点必须落在布防那一屏。
     * 保留的是**白名单与系统界面排除** —— 这两条不是防噪声，是防误伤：
     * 相机、相册里点一下就被记成"跳过按钮"，确认之后会在看照片时乱点。
     */
    private fun captureClick(pkg: String, event: AccessibilityEvent, current: () -> Boolean) {
        if (!current()) return
        if (isLauncher(pkg) || isSystemUiPkg(pkg)) return
        if (settings.isWhitelisted(pkg)) return
        /*
         * 目标应用在「第一次有效点击」时锁定，而不是在窗口切换时。
         *
         * 用户点「开始」的时候人在牛跳跳里，让他先挑一个应用是多此一举；
         * 而按「第一个出现的前台应用」来锁会把桌面、通知栏、乃至一个误触的跳转算进去。
         * 以「最先点了东西的那个应用」为准，正好等于用户心里那句话：我要教的就是这个。
         *
         * 锁定后不再更改 —— 录到一半切去微信看一眼消息，不该把目标换掉。
         */
        val target = settings.capturePkg
        if (target.isNotEmpty() && target != pkg) return

        val since = settings.captureSince
        val now = System.currentTimeMillis()
        if (since <= 0L || now - since > CAPTURE_TIMEOUT_MS) {
            stopCapture("超时")
            return
        }
        if (settings.captureCount >= CAPTURE_MAX_ITEMS) {
            stopCapture("已录满")
            return
        }

        val src = try { event.source } catch (_: Exception) { null } ?: return
        try {
            if (!current() || !settings.captureEnabled || settings.captureSince != since ||
                src.packageName?.toString() != pkg || src.windowId != event.windowId) return
            /*
             * 场景归类以**引擎自己认出来的**为准，认不出来就当弹窗。
             *
             * 一开始这里写的是「启动 8 秒内算开屏，其余算弹窗」，实测第一轮就露馅：
             * 用户点开小红书、6 秒后点了底部 tab，被归成「开屏广告」。
             * 而开屏类规则只在启动窗口内评估，用户明明想教的是信息流里的东西，
             * 生成出来的规则却永远不会触发。
             *
             * 现在只有布防还在有效期内（说明 detectLearnScene 真的认出了开屏 / 青少年场景）
             * 才沿用那个归类，否则一律按「全屏广告」（弹窗类）处理 ——
             * 弹窗类不受启动窗口限制，在任意时刻都会评估，宁可宽一点，也不能让规则变成死条。
             */
            val armedValid = armedAt != 0L && (now - armedAt) < LEARN_MAX_AGE
            val scene = if (armedValid && armedSceneType.isNotEmpty()) {
                armedSceneType
            } else {
                SkipType.FULL_AD.key
            }
            val cand = buildCandidate(pkg, src, scene) ?: return
            if (!current() || !settings.captureEnabled || settings.captureSince != since) return
            if (target.isEmpty()) {
                settings.capturePkg = pkg
                RunLog.i("CAPTURE lock target=$pkg")
            }
            /*
             * 给这一下打上「第几步」。
             *
             * 录制一批候选时，用户是按顺序点的；以前这个顺序只体现在文件里的先后，
             * 生成规则后两条就彼此无关了。现在把顺序写进候选，再由 candidateToRule
             * 变成规则的 key / preKeys，第 2 步必须等第 1 步成功过才会执行。
             */
            val step = settings.captureCount + 1
            onLearn(cand.copy(step = step, batch = since))
            settings.captureCount = step
            if (step >= CAPTURE_MAX_ITEMS) stopCapture("已录满")
        } finally {
            @Suppress("DEPRECATION")
            src.recycle()
        }
    }

    // ---------- 主流程 ----------

    private fun run(force: Boolean, delayedRule: Rule? = null, splashEventPkg: String? = null) {
        if (disposed || paymentSuspended) return
        // Old scanner is retained but inactive for the entire native session, even on a miss.
        if (GkdExecutionHost.READY_FOR_DEVICE) return
        if (!drainingScan) {
            requestScan(force, delayedRule, true, splashEventPkg = splashEventPkg)
            return
        }
        /*
         * 诊断：开屏窗口内每次进入 run 都留一行。
         *
         * 配合 TREE 日志能区分三种情况 —— 没有 enter（定时器与事件都没来）、
         * 有 enter 没有 TREE（抓树失败或提前 bail）、两者都有（树抓到了但没命中）。
         * 中国移动这条一直查不清，就是因为只有 TREE、没有 enter。
         */
        if (debugDump && sessionStart > 0L) {
            val age = System.currentTimeMillis() - sessionStart
            if (age < 6_000L) RunLog.i("RUN enter force=$force age=$age")
        }
        /*
         * 上一轮的命中结果写入规则的 lastMatched，供 resetMatch='match' 判断
         * 「界面从不匹配变匹配」。每轮只做一次，不受 collectCandidates 重复调用影响。
         */
        // resetMatch=match 由前台适用集变化驱动，不随本轮节点命中翻转。
        /*
         * 静默（首页大开关关掉）: 一条规则都不跑。
         *
         * 注意这里返回的是「规则」不是「服务」—— 无障碍服务仍然 Bound，
         * 只是不再抓树、不再点击。顺手把开屏定时器停掉，
         * 否则它会每几百毫秒醒一次、每次都从这里返回，纯烧电。
         */
        if (settings.silentMode) {
            cancelActionDelays()
            if (splashScan != null) stopSplashScan()
            return
        }
        // 息屏 / 刚截过图: 一律不碰界面树
        if (paused) return
        // 系统手势未回调期间不为排队的扫描重复读树或派发另一手势。
        if (pendingAction != null) {
            actionScanPending = true
            return
        }
        /*
         * 扫描时补一次「进入小程序」判断（2026-11-21）。
         *
         * 窗口事件只在小程序容器**切换那一下**来一次，而那时会话往往还不到 2 秒
         * （门槛见 mpEnter），于是不重建；广告随后在同一 Activity 里浮出来，
         * 再也没有窗口事件 —— 第 10 组（开屏广告-微信小程序）的 matchTime
         * 从进入微信起算，10 秒后过期，候选里根本没有它，自然点不到「广告」。
         * 这里在每轮扫描前再看一眼：只要当前是小程序容器、会话超过 2 秒、
         * 且本次会话还没在小程序里重建过，就重建一次。
         */
        /*
         * 会话层面的判断按用户要求先注释掉（2026-11-21）：
         * 小程序的问题已由上面的「activityIds 先判、再计时」从根上解决，
         * 不需要自创的会话重建。留着这段反而多一个状态不一致的来源。
         */
        val actMp: String? = null
        if (actMp != null && !sessionIsMiniProgram && sessionStart > 0L &&
            System.currentTimeMillis() - sessionStart > 2_000L &&
            isMiniProgramAct(actMp)
        ) {
            val pMp = sessionPkg ?: currentPkg
            if (pMp != null) {
                RunLog.i("MP-NEW(scan) act=$actMp 扫描时发现小程序容器, 重建会话")
                startSession(pMp)
                // startSession 内部会把它重置为 false，所以必须写在调用之后，
                // 否则下次扫描又判定「没在小程序里建过」→ 每轮都重建 → 永远不动作
                sessionIsMiniProgram = true
            }
        }
        /*
         * ⛔ 这里原来有一道「顶层窗口是自己的包就 return」的闸（2026-11-21 上午加的），
         * 现已删除 —— 它是基于错误假设加的，并且造成了全局失效：
         *
         * 我们的提示气泡（TYPE_ACCESSIBILITY_OVERLAY）窗口**常驻**在窗口栈里
         * （`dumpsys window` 里能看到 `Window #3 com.sheepskip.app appop=CREATE_ACCESSIBILITY_OVERLAY`），
         * `topAppWindowPkg()` 会把它算成顶层应用窗口 → 每轮扫描都在这里 return →
         * 微信「查看原图」、应用内弹窗全部失效（用户 2026-11-21 13:00 实测）。
         *
         * 结论：不要在 run() 入口按包名做这种拦截。气泡干扰另有更窄的处理位置。
         */
        /*
         * 单飞（single-flight）。
         *
         * 抓一次树 + 跑上百条选择器可能要几十到几百毫秒，这期间来的事件不该再启动一轮 ——
         * GKD 的做法是「直接丢弃，查完再补一轮」，因为排队查的都是过期快照，纯浪费。
         * 原来是 `running && !force`，也就是 force 能重入，换界面时会叠加两次全树遍历。
         * 现在一律不重入，只记一个待补跑标记，本轮结束后补一次。
         */
        if (running) {
            rerunPending = true
            return
        }
        /*
         * 100ms 入口节流（GKD 的做法）。窗口切换常常一口气抛好几条事件，
         * 每条都抓一次树就是几倍的浪费。只合并**事件驱动**的扫描；开屏定时器
         * 有自己的节奏（最快 350ms），不受这里影响。
         */
        val eventNow = System.currentTimeMillis()
        // requestScan已保证唯一合并任务可达；所有来源共用本次执行时间。
        lastEventRunAt = eventNow
        if (screenshotQuiet(eventNow)) return
        running = true
        // 提前记录本轮开始：根不可用/候选为空也消耗一次读取，不能让排队事件连续重扫。
        lastRunAt = eventNow
        RunLog.countWork(DiagnosticWork.SCAN_STARTED)
        queriedActionDelays.clear()
        incompleteLiveRules.clear()
        splashRuleWaiting = false
        splashRuleMatched = false
        fallbackReadUnavailable = false
        val dueThisPass = pendingActionDelays.entries.filter { it.value.due || eventNow >= it.value.deadline }
            .map { it.value.due = true; it.key to it.value }
        val previousRecheckingDelay = recheckingActionDelay
        recheckingActionDelay = dueThisPass.firstOrNull()?.first
        try {
            /*
             * 只取一次根节点。
             *
             * 原来在函数开头先用 activeWindowIsSystemUi() 读一次 (判覆盖层), 进来以后
             * 再 service.rootInActiveWindow 读一次 —— 同一个东西跨进程问了系统两遍。
             * 开屏窗口里这条路径一秒要跑好几次, 一天下来是白烧的电。
             */
            /*
             * 已知前台是桌面 / 系统窗口时，不必再查根节点。
             *
             * 系统这时没有活动窗口，查了只会拿到 null —— 2026-11-15 用户日志里
             * 12 分钟出现 **457 次** `RUN bail: root=null`，全发生在用户待在桌面、
             * 切窗的这段时间，那是纯粹的跨进程调用，纯烧电。
             *
             * 原来的「系统窗口」判断在拿到 pkg 之后（pkg 来自 root 查询），排得太靠后。
             * 这里用引擎记住的前台包名先判一次；事件晚到时最多漏一轮，下一轮自愈。
             */
            val known = currentPkg
            if (!known.isNullOrEmpty() &&
                (isLauncher(known) || isSystemUiPkg(known) || isSystemWindow(known))
            ) {
                if (debugDump) RunLog.i("RUN bail: system window $known")
                /*
                 * GKD 式止损（2026-11-17）：桌面 / 系统窗口里没有任何广告可跳，
                 * 定时器每 300ms 空转一轮 RUN enter→bail、要等 sessionStart 过
                 * splashWindowMs（约 8 秒）才自停。这里直接停表。
                 *
                 * 恢复靠事件：用户点开应用会抛 WINDOW_STATE_CHANGED，
                 * SkipService 的窗口事件路径会 startSession→startSplashScan 重新建表
                 * （同 GKD 的 foreground 变化重建 currentRules），不会漏跳。
                 */
                stopSplashScan()
                return
            }
            // 同一轮的资格集合只计算一次；身份/设置未变时根读取后复用，避免重复拒绝日志与分配。
            val preparedActivity = currentActivity
            val preparedSession = sessionStart
            val preparedInput = lastUserInputAt
            val preparedRevision = settings.revision.intValue
            val prepared = if (known != null && known == sessionPkg && sessionStart > 0L &&
                hasNativeRules(known) && !settings.captureEnabled) {
                if (!settings.isAppEnabled(known)) {
                    if (confirmedContentWindowId >= 0 && realEventScan && known == lastForegroundPkg) {
                        emptyContentRules = userRules
                        emptyContentRevision = preparedRevision
                    }
                    emptyList()
                } else collectCandidates(known, eventNow, rememberEmptyContent = realEventScan && externalScan)
            } else null
            if (prepared != null && prepared.isEmpty()) return
            val rootSnap = readRootWithTimeout()
            val root = rootSnap?.node
            if (root == null) {
                if (RunLog.isEnabled()) RunLog.sampleEvent("root:$currentPkg:$currentActivity", 2_000L,
                    "query.root", "pkg" to currentPkg, "activity" to currentActivity,
                    "success" to false, "reason" to "root_unavailable")
                if (debugDump) RunLog.i("RUN bail: root=null")
                /*
                 * 整棵树读不到时唯一能做的事：盲点（仅白名单应用）。
                 *
                 * 万达影城的开屏窗口对无障碍完全不透明 —— 窗口可见、已绘制、没加 SECURE，
                 * 但 root 与 windows[i].root 都是 null，连 uiautomator 都 dump 不出来。
                 * 树里既然没有「跳过 3s」，任何选择器规则都写不出来；用户又要求必须能跳，
                 * 只剩这一条路：按实测的固定比例点一下（见 BLIND_SPLASH_TAPS）。
                 * 只对白名单里的包生效、一次会话一次、且在开屏 1.2~3.0s 内。
                 */
                if (delayedRule == null) maybeBlindSplashTap(currentPkg, System.currentTimeMillis())
                return
            }
            val pkg = rootSnap.pkg
            if (prepared != null && prepared.isEmpty() && pkg != known) return
            if (delayedRule != null && pkg != pendingActionDelays[delayedRule.actionState]?.context?.pkg) return
            if (pkg == null) {
                if (debugDump) RunLog.i("RUN bail: pkg=null")
                return
            }
            // WINDOWS_CHANGED 可能早于页面事件。金融应用没有本窗启动证据时不能先跑规则。
            if (!financialWindowAllowsScan(pkg, root.windowId)) return
            // 通知栏 / 截屏浮窗盖在最上面: 这不是应用界面, 不扫描
            if (isSystemUiOverlay(pkg) || isInputMethodWindow(rootSnap.windows, root.windowId)) return
            // 无窗口类型证据时，当前键盘包也不能抢走已知的其他应用会话。
            if (pkg != currentPkg && imePackages.contains(pkg)) return
            if (pkg == service.packageName) return
            /*
             * 广告 SDK 落地页：主动退回。
             *
             * 夸克阅读页底部的常驻 banner 很容易误触，点开就是广告 SDK 的 WebView 落地页
             * （实测 `com.jd.ad.sdk.bl.adinteraction.deeplink.JADWebViewActivity`）。
             * 这类页面接管了返回键，用户按返回会弹「确认离开」，等于关不掉。
             *
             * 只按一次、且 15 秒内不重复：它自己的确认框也是 back 能关的，
             * 连按会把用户带回桌面，比广告本身更糟。
             */
            val actNow = currentActivity
            // 只为全局兜底破例读根时，不触发原本不会运行的落地页返回。
            if (prepared?.isEmpty() != true && delayedRule == null && actNow != null && isAdLandingPage(actNow) &&
                System.currentTimeMillis() - landingBackAt > 15_000
            ) {
                landingBackAt = System.currentTimeMillis()
                RunLog.i("LANDING auto-back pkg=$pkg act=$actNow")
                if (screenActionCurrent()) service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                return
            }
            if (pkg in NEVER_SCAN) {
                if (debugDump) RunLog.i("RUN bail: muted $pkg")
                return
            }
            /*
             * 系统应用整包不扫（2026-11-19 用户定板，对齐 GKD 默认名单）。
             *
             * GKD 的 globalDefaultApps 黑名单把系统应用（相机/相册/设置/时钟…）全排除了，
             * 理由一样：它们没有需要跳的广告，扫描纯属白费电、还容易误触（取景框/全屏看图
             * 被误判成自绘开屏）。这里按 FLAG_SYSTEM 动态判定，0 开销 0 扫描。
             */
            if (isSystemApp(pkg) && !hasApplicableGlobalSplash(pkg)) {
                if (debugDump) RunLog.i("RUN bail: system-app $pkg")
                return
            }
            // 以当前窗口的包名为准: 开屏广告弹在启动过程中时,
            // 事件里的包名可能还停留在上一个应用 (例如桌面), 记录会记错应用。
            // 注意: 系统界面 (通知栏/截屏浮窗) 不算前台应用, 见下面的判断 —— 这时不改 currentPkg,
            // 否则 HOLD / 记录里会出现 pkg=com.android.systemui 这种噪声。
            val appEnabled = settings.isAppEnabled(pkg)
            if (!appEnabled) {
                if (debugDump) RunLog.i("RUN bail: app disabled $pkg")
                return
            }
            if (isSystemUiPkg(pkg) || isSystemWindow(pkg)) {
                if (debugDump) RunLog.i("RUN bail: system window $pkg")
                return
            }
            currentPkg = pkg
            /*
             * 会话归属以「实际窗口的包名」为准。
             *
             * 窗口事件里的包名可能被系统弹层抢走 (systemui), 也可能停留在上一个应用
             * (开屏广告弹在启动过程中时, 事件里的包名还是桌面)。这两种情况下会话都不该
             * 继续挂在原来那个包上 —— 否则启动窗口的计时、空闲判断全都会算在错误的应用头上。
             */
            if (pkg != sessionPkg) startSession(pkg) else refreshTypes(pkg)
            val rootWindowId = root.windowId
            val observedId = if (pkg == lastForegroundPkg && rootSnap.windows.any {
                    it.id == rootWindowId && (it.isActive || it.isFocused)
                }) rootWindowId else -1
            if (confirmedContentWindowId != observedId && !(observedId < 0 && rootWindowId == confirmedContentWindowId)) {
                clearContentWindow()
                confirmedContentWindowId = observedId
            }
            val now = System.currentTimeMillis()
            // 只在本轮且根确实来自已读窗口列表时复用；活动根回退可能是不同的树。
            val startupWindows = rootSnap.takeIf {
                startupWindowApp(pkg) && delayedRule == null && !settings.captureEnabled &&
                    now - sessionStart in 0 until splashWindowMs &&
                    hasSingleScanWindow(it.windows, it.windowRootId,
                        { w -> w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }, { w -> w.id })
            }
            // 先清除旧窗尺寸；只有确实需要开屏/几何判定的扫描才解析已有窗口表。
            winRect.setEmpty()
            val scanGeometry = if (now - sessionStart in 0 until splashWindowMs &&
                SkipType.SPLASH.key in activeTypes) {
                readNodeWithTimeout("scene-window") {
                    splashWindowGeometry(pkg, root.windowId, rootSnap.windows, startupWindows)
                }
            } else null
            scanGeometry?.host?.let { winRect.set(it.left, it.top, it.right, it.bottom) }
            /*
             * 索引直点（李跳跳式）：抓树之前先问一次系统索引，命中就点、不抓树。
             *
             * 位置必须在 startSession / refreshTypes **之后**：
             * tryIndexSkip 用 sessionStart 判 5 秒开屏窗口、用 activeTypes 判 splash 是否开启，
             * 放在前面时冷启动拿到的是**上一个应用**的 sessionStart，
             * `now - sessionStart > 5000` 会直接判过期 —— 2026-11-14 排查
             * 「INDEX-SKIP 时有时无」就是这个原因。
             */
            /*
             * 固定词表的「文字索引直点」停用（2026-11-20 用户定板，11-21 重加）。
             *
             * GKD 的索引永远在规则之内（fastQuery 是规则的一部分）；
             * 而这条路径用固定词表（跳过/skip/关闭）与规则库无关，
             * 微信搜索页、聊天记录里的「跳过」都会被当成按钮。
             * 索引能力由 tryRuleIndexSkip（候选驱动）与 trySystemIndexOn 提供。
             */
            /*
             * 小程序容器内恢复固定词表文字兜底（2026-11-22 用户选 B 方案）。
             *
             * 1.5 的同一位置是 `if (tryIndexSkip(root, pkg)) return`（2789 行），
             * 1.5 源码注释（9427 行）实证：微信小程序的开屏组因 activity 抖动
             * （LauncherUI ↔ AppBrandUI01）+「跳过」在独立上层窗口，几乎从未命中，
             * **v024~v026 一直靠 INDEX-SKIP 跳**。2.0 在 2026-11-20 停用了固定词表
             * （防搜索页/聊天记录误点），改成规则驱动索引后小程序就失去了唯一
             * 可靠的跳过通道 —— 这是 v67~v76 十版修补都没解决的根本差异。
             *
             * 只在小程序容器内恢复：其它应用仍按 2.0 定板停用，误点面不扩大；
             * tryIndexSkip 自身的 10 道闸（会话窗口/跟进窗口/冷却/2 秒年龄/
             * 2 秒手势间隔/类型开/非输入法/品牌开关/同名组抑制/非搜索页）
             * 在 1.5 已验证足够。调用位置仍在 startSession/refreshTypes 之后。
             */
            /*
             * 【2026-11-23 规则优先：固定词表兜底挪到规则索引之后】
             *
             * 原来这条排在最前面（`collectCandidates` 之前），每拍先问一次固定词表，
             * 命中就 return —— 记录里于是几乎全是 `text:跳过`，规则明明也能命中却
             * 永远轮不到（用户实测「有时索引命中、有时文字索引」）。
             *
             * 现在顺序改成：规则索引 →（没命中才）固定词表兜底。
             * 两条路查的是**同一个系统索引**，所以成功率不变，只是执行者从
             * 「无差别词表」换成「带全套闸门的规则」，记录里也能看出是哪条规则。
             * 兜底并没有被删掉：规则索引 CANNOT / 查空时它照旧顶上。
             */
            val mpTextFallback: () -> Boolean = {
                settings.canUseMiniProgramFallback(pkg) && isMiniProgramAct(currentActivity ?: "") &&
                    !unifiedGlobalSplashBlocked() && tryIndexSkip(root, pkg)
            }
            /*
             * 规则级 vid 索引直查 —— **已停用**（2026-11-15）。
             *
             * 这条路径绕过了整树匹配前面的广告上下文与信息流排除判定，
             * 只靠「节点文案像跳过 + 面积够小」就落手；而且它的命中分支
             * 从未在真机上验证过就上了线，结果出现过**误点其它广告**。
             * 零误触优先于覆盖率：停用，方法留在文件里备查，不要再启用。
             */
            // if (tryVidIndexSkip(root, pkg)) return
            /*
             * 这个应用没有任何「开着且有规则」的类型, 而且已经过了启动期:
             * 后面这一整段 (抓界面树 / 遍历选择器 / 兜底 / 探测) 一定不会产生任何结果。
             * 直接返回, 连快照都不抓 —— 这是这台机器上最大的一块空转。
             */
            if (!hasNativeRules(pkg) && isIdle(now, pkg)) {
                if (debugDump) RunLog.i("RUN idle: no active types $pkg")
                return
            }
            /*
             * P1：抓树之前先算出候选，一条都没有就直接收工。
             *
             * 以前 collectCandidates 在抓完整棵树之后才调用（见下面 LATE-AD 那段），
             * 于是「所有规则都已休眠 / 类型没开 / activityIds 对不上」时，
             * 照样花 300~1000ms 抓一棵注定用不上的树。GKD 的 currentRules 为空
             * 就不启动查询，说的就是这一层。现在候选在抓树前算，activityIds
             * 也在 accept 里提前过滤掉了。
             */
            // 小程序 matchTime 已豁免；扫描不能因配额耗尽重建会话，
            // 否则刚接受的点击验证会被 sessionStart 变化自行取消。
            // 新容器/真实用户输入的唤醒仍由窗口和输入事件处理。
            var candidates = if (prepared != null && pkg == known &&
                preparedActivity == currentActivity && preparedSession == sessionStart &&
                preparedInput == lastUserInputAt && preparedRevision == settings.revision.intValue)
                prepared else collectCandidates(pkg, now, rememberEmptyContent = realEventScan && externalScan)
            if (delayedRule != null) {
                if (pendingActionDelays[delayedRule.actionState] == null) return
                candidates = candidates.filter { it.sharesActionStateWith(delayedRule) }
                if (candidates.isEmpty()) return
            }
            val dueWechatRule = candidates.firstOrNull { wechatSplashDelayDue(it, pkg) }
            if (dueWechatRule != null && !wechatSplashDelayDue(dueWechatRule, pkg, rootWindowId)) {
                finishActionDelay(dueWechatRule)
                candidates = candidates.filterNot { it === dueWechatRule }
            }
            /*
             * 规则级索引快路径：候选算出来之后、抓树之前。
             *
             * 到这里会话已建立、类型/开关/休眠规则都筛过了，候选就是「这次真正该试的规则」。
             * 逐条查系统索引，命中即点并结束本轮 —— 一次都不抓树。
             * 没命中才继续往下走 LATE-AD / 整树匹配，语义与原路径完全一致。
             */
            /*
             * 索引优先（第 9 项，2026-11-21 重加）：**默认不自己抓树**。
             * 只有「有规则无法用索引表达」时才往下走整树匹配。
             */
            val nativeCandidates = candidates.filter { it.nativeScopeId != null }
            val orderedCandidates = orderedForQuery(candidates, pkg, now)
            // 全局开屏已并入原生候选，只有正常查空或派发拒绝才按顺序轮到它。
            val independentTreeWork = settings.captureEnabled || isMiniProgramAct(currentActivity.orEmpty())
            if (!independentTreeWork && InappLiveQueryPolicy.supportsBatch(orderedCandidates) &&
                tryInappLiveRulePath(orderedCandidates, root, pkg)) return
            if (nativeCandidates.isNotEmpty() && orderedCandidates.firstOrNull()?.nativeScopeId != null &&
                tryLiveRulePath(candidates, root, pkg, allowNoMatchEnd = !independentTreeWork)) return
            // 读取失败止轮；证据不完整的独立规则不重读，也不能让后续全局开屏绕过。
            if (fallbackReadUnavailable) return
            if (incompleteLiveRules.isNotEmpty()) {
                candidates = candidates.filterNot { it.id in incompleteLiveRules }
                if (candidates.isEmpty()) return
            }
            // 必须先算原有的旧格式前缀，不能因原生规则失败，把后面的旧格式规则提到索引快路。
            val legacyPrefix = legacyFastPrefix(orderedCandidates) {
                !XunleiSplashClick.applies(pkg, it.category) && legacyIndexSafe(it)
            }
            val fastPrefix = if (incompleteLiveRules.isEmpty()) legacyPrefix
                else legacyPrefix.filterNot { it.id in incompleteLiveRules }
            val dueWechatIndexRule = fastPrefix.firstOrNull()?.takeIf { it === dueWechatRule }
            val prefixOutcome = if (fastPrefix.isEmpty()) IndexOutcome.CANNOT
                else tryRuleIndexSkip(root, pkg, fastPrefix)
            if (fallbackReadUnavailable) return
            if (dueWechatIndexRule != null && dueWechatIndexRule.actionState in queriedActionDelays &&
                prefixOutcome != IndexOutcome.HIT && prefixOutcome != IndexOutcome.WAITING) {
                // 到期快查已完成或超时；本轮不再用整树复查同一规则。
                candidates = candidates.filterNot { it === dueWechatIndexRule }
                if (candidates.isEmpty()) return
            }
            val legacyIndexOutcome = if (prefixOutcome == IndexOutcome.NO_HIT &&
                (dueWechatIndexRule != null || fastPrefix.size != candidates.size)) IndexOutcome.CANNOT else prefixOutcome
            when (legacyIndexOutcome) {
                IndexOutcome.HIT, IndexOutcome.WAITING -> return
                IndexOutcome.NO_HIT -> {
                    /*
                     * 每会话给一次「查空 → 抓树核实」的机会。
                     * 广告节点可能还没渲染完、索引正好空手，而之后又没有新事件；
                     * 没有这次核实就会漏跳。用掉之后回到索引优先。
                     */
                    // 到期复查不消耗普通索引查空配额。
                    if (delayedRule == null && indexMissTreesLeft > 0) {
                        indexMissTreesLeft--
                        if (debugDump) RunLog.i("RUN index-miss verify pkg=$pkg 抓一次树确认")
                    } else if (delayedRule == null) {
                        if (mpTextFallback()) return
                        if (debugDump) RunLog.i("RUN index-only pkg=$pkg 本轮不抓树")
                        return
                    }
                }
                IndexOutcome.CANNOT -> {
                    // 规则索引表达不了这一屏 → 兜底先试，命中就不必抓树
                    if (nativeCandidates.isEmpty() && delayedRule == null && mpTextFallback()) return
                }
            }
            if (candidates.isEmpty()) {
                if (hasNativeRules(pkg)) return
                /*
                 * 候选为空也要留痕（2026-11-17）。
                 *
                 * 这一路原来直接静默继续，于是「百度地图跳不掉」在日志里只剩一条
                 * 窗口事件 —— 完全看不出规则在不在库里、为什么没进候选。
                 * 「规则在库里但一条候选都没有」和「这屏根本没有该跳的东西」必须能区分。
                 */
                logEmptyCandidates(pkg, now - sessionStart)
                /*
                 * 别把「广告迟到」的兜底一起挡掉：那条路靠树上的「跳过 + 广告容器」
                 * 重建会话、重新唤醒全部规则（见下面 LATE-AD）。
                 *
                 * 2026-11-17 收紧：这里的快查**只认「跳过」语义**。
                 *
                 * 原来用的是 quickHasSkipText（词表里有「关闭」）+ quickHasFullscreenNode
                 * （任何整屏页面都算，比如小程序页的根容器）—— 两个都是宽判据，于是微信
                 * 小程序页上只要有个「关闭」按钮，每 300ms 就会走进「继续抓树走 LATE-AD」，
                 * 每轮抓一棵几百节点的整树。引擎自己忙不过来，真正的广告反而被拖到
                 * 3 秒后才跳（用户实测「小程序要等 3 秒」）。
                 *
                 * 迟到的开屏广告一定有「跳过」字样，所以判据收窄到跳过语义，
                 * 顺带把这条慢路限速（最多 800ms 一次）。
                 */
                val lateAdHint = try {
                    quickHasSkipWord(root)
                } catch (_: Exception) {
                    true   // 查不动时按「有」处理，宁可多抓一棵树，不能漏跳
                }
                // 记下来：窗口事件的扫描闸门据此从 2.5 秒降到 600ms（见 LATE_AD_HOT_INTERVAL_MS）
                lateAdSuspect = lateAdHint
                if (!lateAdHint) {
                    if (debugDump) {
                        RunLog.i("RUN no-candidates $pkg 无可用候选且未发现跳过节点, 不抓树")
                    }
                    stopSplashScanIfIdle()
                    return
                }
                val nowLate = System.currentTimeMillis()
                if (nowLate - lastLateAdProbeAt < LATE_AD_PROBE_GAP_MS) {
                    // 刚探过，别再连着抓整树
                    return
                }
                lastLateAdProbeAt = nowLate
                if (debugDump) {
                    RunLog.i("RUN no-candidates $pkg 但快查有跳过字样, 继续抓树走 LATE-AD")
                }
            }
            val t0 = java.lang.System.nanoTime()
            /*
             * 系统通道快路径：命中就**不抓整棵树**。
             *
             * 原来每轮都从 root 出发自己 getChild 一层层爬，实测 800 节点的树要
             * 350~1000ms（每次 getChild 一次跨进程调用），而匹配只占 20~50ms ——
             * 瓶颈从头到尾是抓树。系统自带节点索引在系统侧查，一次几百微秒。
             */
            if (nativeCandidates.isEmpty() && candidates.isNotEmpty() &&
                trySystemIndexPath(candidates, root, pkg, startupWindows)) return
            if (fallbackReadUnavailable) return

            /*
             * 浅抓取 / 全量抓取。
             *
             * 开屏广告的控件树很浅 —— 整屏一张图 + 一个「跳过」按钮, 十来层就到底了。
             * 而应用主界面动辄 500 个节点、二十几层, 抓一次要三四百毫秒 (每次 getChild
             * 都是一次跨进程调用)。所以前 2.5 秒 (开屏窗口的核心段) 只抓浅层:
             * 深度 12、120 个节点, 成本通常只有全量的三分之一。
             *
             * 晚到的弹窗 (窗口切换触发的) 走全量, 因为弹层可能嵌在很深的布局里。
             */
            val quick = System.currentTimeMillis() - sessionStart < 2_500
            /*
             * 浅抓的深度从 12 提到 16。
             *
             * 原来是为了省成本（前 2.5 秒一秒要抓好几次），但 12 层会漏掉真实存在的按钮：
             * B站的「跳过 2」(`count_down`) 在树的第 16 层，深度 12 永远抓不到，
             * 于是规则写得再准也没用。深度和节点数是两个独立的闸门 ——
             * 提深度不会让节点数失控，因为 200 个节点的上限还在。
             */
            /*
             * 开屏前 2.5 秒：优先取「最上层的应用窗口」。
             *
             * B站的开屏广告是盖在主 Activity 上的**独立窗口**，`rootInActiveWindow`
             * 给的是下面那个主界面 —— 里面根本没有「跳过 3」。而 uiautomator dump
             * （枚举所有窗口）同一时刻就能抓到，这就是两边对不上的原因。
             * topAppWindowSnap 走的是 service.windows，能拿到广告那一层。
             */
            /*
             * 节点上限从 130 提到 320。
             *
             * 130 是按「开屏树很浅：一张图 + 一个跳过按钮」估的，但那个假设对
             * **广告浮层盖在已渲染首页上**的应用不成立：深度优先会先把首页那 120 多个
             * 节点走完，广告层作为同一个窗口里的兄弟节点排在后面，正好被 130 这一刀切掉。
             * 2026-11-13 中国移动实测：广告在屏幕上（截图 2跳过），连抓 5 次全是
             * `nodes=33 total=130` —— 130 就是上限，广告节点根本没进树。
             * 深度 16 够用（B站跳过在 16 层），节点数才是这里真正的闸门。
             */
            /*
             * 节点上限**不再跟着 settings.nodeLimit**（默认 200）。
             *
             * 2026-11-14 对照 GKD 实测：同一时刻 GKD 读到了中国移动的
             * `video_time_skip`「3 跳过」（clickable TextView，正是跳过按钮），
             * 我们的树却固定停在 200 节点、里面只有首页内容 —— 因为广告层
             * 排在首页那 120 多个节点之后，正好被切掉。
             *
             * GKD 的树没有节点数上限，这是它「读得到」而「我们读不到」的真正原因，
             * 不是 API 差异，也不是窗口选错。抓树在专用线程上跑，多几百个节点
             * 只影响这一轮耗时，不阻塞事件分发。
             */
            val quickLimit = maxOf(settings.nodeLimit, 600)
            /*
             * 快查否决：过了浅抓窗口、这一屏连一个「跳过」字样都没有，就不抓整棵树了。
             *
             * 抓一棵 800 节点的树要 350ms 以上（每次 getChild 都是一次跨进程调用），
             * 而绝大多数轮次的结果是「什么也没有」。系统自带文字索引
             * （findAccessibilityNodeInfosByText）走的是无障碍服务侧的缓存，一次几百微秒，
             * 用它先问一句「有没有跳过」比逐节点爬树便宜一个数量级 —— 这就是瞬启
             * 灵犀跳跃和 GKD fastQuery 的共同思路。
             *
             * 三条限制保证不会漏跳：
             *   1) 只在 2.5 秒之后生效（前 2.5 秒本来就是浅抓，成本已经很低）；
             *   2) 只在**巡检**（force=false）时生效，窗口事件驱动的扫描一律真抓；
             *   3) 2026-11-11 取消落点记忆后不再有「纯坐标开屏规则」，
             *      这条否决对所有应用无条件生效。
             */
            val capNow = System.currentTimeMillis()
            /*
             * 【2026-11-18 F-117 已删除】QUICK-NO 快查否决（巡检时无「跳过」文字且无
             * 85% 全屏节点就整树不抓）。GKD 无此机制——它的省电靠「无规则不读树 +
             * 选择器短路 + 事件合并」，不是广告迹象预判。局部/分段广告常是小 banner、
             * 纯图片，两条判据都不满足 → 整树一次都不抓，这是「开了局部广告读不到」
             * 的抓树层根因。成本由 currentInterval 节流 + 200ms 节点缓存兜底。
             * quickHasSkipText / quickHasFullscreenNode 保留：索引路径 adEvidence 还在用。
             */
            /*
             * 短时节点缓存：200ms 内同一个窗口的巡检直接复用上一棵树。
             * 只在 force=false 时复用 —— 事件驱动的扫描存在理由就是「界面刚变了」。
             */
            val reuse = delayedRule == null && !force && lastSnap != null &&
                capNow - lastSnapAt < NODE_CACHE_MS &&
                lastSnapPkg == pkg && lastSnapAct == currentActivity
            val topSnap = if (!reuse && quick) {
                // 外层 null 是读取失败，不是已查完但没有可用顶窗。
                val topRead = readTopAppWindowSnapshot(quickLimit, 16, rootSnap = startupWindows) ?: return
                topRead.getOrNull()
            } else null
            /*
             * 节点上限：整个开屏窗口内都用 quickLimit，不只看前 2.5 秒。
             *
             * 2026-11-15 用户反馈「中国移动跳不了」，对方首页显示「节点上限 200」。
             * 而 `settings.nodeLimit` 把 800 当历史遗留值强制回 200 —— 中国移动的树
             * 实测正好停在 `total=200`，跳过按钮排在 200 之后，规则写得再准也读不到。
             *
             * quickLimit 原来只在会话前 2.5 秒生效，可中国移动的开屏广告要 2~4 秒
             * 才加载出来，那时已经退回 200 了。开屏窗口内一律用大上限，窗口外仍按用户设置。
             */
            // 「还在跟进中」才算开屏阶段：判据是距上次事件多久，不是应用启动了几秒
            val splashPhase = lastAnyEventAt > 0L && capNow - lastAnyEventAt <= FOLLOW_UP_MS
            /*
             * 【2026-11-18 F-122】窗口外的节点上限按应用分档，而不是提全局默认。
             *
             * 默认 200 是用户 2026-11-08 明确要求降下来的（「日常操作有卡顿感」），
             * 不能为了新功能把它偷偷提回去。但分段/局部广告恰恰常排在深层/后面，
             * 200 节点读不到 —— 所以只对「库里有窗口外类规则且用户开了类型」的应用
             * 用大上限（quickLimit=600），其余应用维持用户设置不动。
             */
            val limitNow = when {
                quick || splashPhase -> quickLimit
                hasInappScanGrant(pkg) -> quickLimit
                else -> settings.nodeLimit
            }
            var snap = if (reuse) lastSnap!! else topSnap ?: captureOwnedSnapshot(
                root, pkg, limitNow, if (quick) 16 else 40
            ) ?: run {
                if (debugDump) RunLog.i("RUN bail: capture unavailable $pkg")
                return
            }
            val primaryHasChildren = snap.children.isNotEmpty()
            /*
             * 把「这一屏是不是搜索页」缓存下来给下一轮的索引直点用。
             * 索引直点在抓树之前跑（省电），拿不到 NodeSnap，只能读上一轮结论。
             */
            lastSearchPage = looksLikeSearchPage(snap, currentActivity)
            lastSearchPageAt = System.currentTimeMillis()
            if (lastSearchPage || isSearchActivity(currentActivity)) {
                searchPageLatched = true
                searchPageLatchedPkg = pkg
            }
            /*
             * 活动窗口是空壳时，改读「本应用最上层的那个窗口」（2026-11-17）。
             *
             * 微信小程序实测：`rootInActiveWindow` 只给一个 `bounds=[0,0][0,0]`、
             * `enabled=false` 的空根（整树 total=1），但同一时刻
             * `findAccessibilityNodeInfosByText("跳过")` 在**上层窗口**里能查到节点
             * （日志 `FQ 探 锚点=TEXT:跳过 命中=1`）。微信把广告放在独立窗口里，
             * 活动窗口只剩一个壳 —— 抓整树抓的是那个壳，规则写得再准也没用。
             *
             * 只为确认无子节点的空壳补读；子节点读取不完整或整次读取失败不是空壳。
             * 复用本轮已有的窗列表，只读空壳之上的不同窗口，不重抓同一窗口。
             */
            if (!reuse && snap.isConfirmedEmptyWindow()) {
                val snapWindowId = snap.info?.windowId ?: -1
                val windowIndex = rootSnap.windows.indexOfFirst { it.id == snapWindowId }
                if (snapWindowId >= 0 && windowIndex > 0) {
                    val above = rootSnap.windows.subList(0, windowIndex)
                    if (above.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }) {
                        val altRead = readTopAppWindowSnapshot(limitNow, 40, windows = above) ?: return
                        val alt = altRead.getOrNull()
                        if (alt != null && alt.children.isNotEmpty()) {
                            if (debugDump) RunLog.i("WIN-ALT 活动窗口空壳(pkg=$pkg), 改用上层窗口")
                            snap = alt
                        }
                    }
                }
            }
            /*
             * 微信小程序的诊断快照（仅调试版）。
             *
             * 树抓到了、规则也在候选里、`IDX none`，但就是没有 MATCH ——
             * 缺的只有一件事实：那个「跳过」节点在树里到底长什么样。
             * 只打含跳过/广告语义的节点，日志量可控（正常一屏 0~3 条）。
             */
            if (debugDump && pkg == "com.tencent.mm") {
                /*
                 * 小程序广告现场留存（2026-11-23）。
                 *
                 * 用户反馈「小程序开屏快结束才跳过」——但抓不到现场：广告只出一次、
                 * 且小程序页是 canvas 渲染（uiautomator 全空）。这里在调试模式下把
                 * 每次扫描的整棵树（文字/描述/ID/可点/位置）追加到
                 * files/sheepskip/mp_tree.log，事后按时间轴就能看出
                 * 「跳过按钮是第几秒才出现在树里」还是「一直在、只是我们没扫到」。
                 * 400ms 一条、文件超 300KB 自动截断，不会把存储撑爆。
                 */
                var shown = 0
                var total = 0
                fun walk(n: NodeSnap, d: Int) {
                    total++
                    if (shown < 10) {
                        val t = n.text ?: ""
                        val ds = n.desc ?: ""
                        if (t.contains("跳过") || t.contains("跳過") || ds.contains("跳过") ||
                            ds.contains("跳過") || t.contains("广告") || ds.contains("广告")
                        ) {
                            shown++
                            RunLog.i(
                                "WXSNAP d=$d text=$t desc=$ds cls=${n.className} " +
                                    "vis=${n.visibleToUser} clk=${n.clickable} en=${n.enabled} " +
                                    "b=${n.bounds}"
                            )
                        }
                    }
                    n.children.forEach { walk(it, d + 1) }
                }
                walk(snap, 0)
                if (shown == 0) RunLog.i("WXSNAP 无跳过/广告节点 total=$total")
            }
            /*
             * 全量抓取后补一层：广告可能是**盖在主界面上的独立窗口**。
             *
             * 2026-11-10 爱奇艺实测：开屏广告在 WelcomeActivity 那个窗口里（uiautomator
             * 能 dump 到 204 个节点，含「关闭」按钮），而 `rootInActiveWindow` 给的是
             * 下面的 MainActivity 主界面，只有 40 个节点、一个跳过按钮都没有。
             * 前 2.5 秒走 topAppWindowSnap 不受影响，2.5 秒之后的全量抓取全都抓错层 ——
             * 表现就是「爱奇艺跳不过」，而且规则库里有没有规则都一样。
             *
             * 只要主窗口读不到跳过按钮就补抓，不再额外要求「也没有广告容器」。
             * 2026-11-11 百度网盘实测：广告容器 `fl_ad_container` 全屏可见、里面只有
             * 一个「查看详情」，跳过按钮自绘 —— 旧条件因为「有容器」直接跳过补抓，
             * 上层窗口里真正的广告层永远看不到。容器在、按钮读不到，恰恰是最该往上看的情况。
             *
             * 时间窗：普通首页（没容器）只在前 6 秒补抓，成本有上限；
             * 广告容器在但没有可读跳过时延长到整个开屏窗口，因为这种界面确实是广告。
             */
            val adcNoSkip = hasFullscreenAdContainer(snap) && !hasReadableSkipButton(snap)
            val altDeadline = if (adcNoSkip) maxOf(10_000L, splashWindowMs) else 6_000L
            /*
             * 常驻订阅的应用（B站）无条件补看窗口栈。
             *
             * 2026-11-14 实测：暂停广告浮层始终不进主树（日志里「取消」0 次）。
             * 原来这里有两道前置 —— needWindowProbe 要求「主树里没有任何动作文字」，
             * 外层又要求「主树里没有跳过按钮」。B站详情页常挂「取消关注」「跳过片头」，
             * 两条一撞，补窗口永远不会执行，浮层在另一个窗口里就永远抓不到。
             * 这类应用每轮多一次 getWindows + 一棵树，代价明确，但功能先要成立。
             */
            /*
             * 【已撤销，2026-11-23】小程序容器内强制补看窗口栈。
             *
             * 当时以为「小程序封面广告盖在独立窗口上，所以读不到跳过」。
             * 后续用 debug 的窗口栈日志证伪：`WINS count=5` 里只有 **1 个** 微信应用窗口
             * （#4 type=1 pkg=com.tencent.mm），另外 4 个都是 systemui。也就是说
             * 小程序根本没有第二个应用窗口可补 —— 补看只会每轮白抓一棵树。
             * 广告按钮读不到的原因是微信不把它暴露给无障碍，不是抓错了窗口。
             */
            val needWindowProbe = currentPkg in CONTENT_EVENT_APPS
            /*
             * 应用窗口数量变了 = 有弹窗 / 浮层窗口出现或消失。
             *
             * 迅雷实测（2026-11-17）：开屏广告跳掉后，**会员推广弹窗**又盖上来，
             * 而它是**独立窗口**（主页面一个窗口、弹窗另一个窗口）。rootInActiveWindow
             * 读到的是主页面，弹窗里的 `close_btn` 根本不在树里 —— 于是「跳过完了又冒出
             * 一个广告、跳不掉」。
             *
             * 窗口数量变化是「有浮层出现了」的精确信号：只看窗口列表元信息（不取 root），
             * 一次几十微秒，比无脑每轮补看窗口栈便宜得多。
             */
            val appWinCount = appWindowCount(pkg, startupWindows)
            val windowStackChanged = appWinCount >= 0 && appWinCount != lastAppWindowCount
            if (appWinCount >= 0) lastAppWindowCount = appWinCount
            /*
             * 什么时候才去看「上层窗口」。
             *
             * 只在**多出一个窗口**、而且主窗口怎么看都不像广告的时候才看：
             *   - 多出一个窗口 = 有弹窗 / 浮层盖上来了（迅雷会员推广是独立窗口，
             *     rootInActiveWindow 读到的是底下那个主页面）；
             *   - 主窗口没有广告特征（读不到跳过按钮、没有全屏广告容器）= 主窗口这棵树
             *     里本来就没东西可点，换成弹窗那棵树不会丢东西。
             *
             * 2026-11-17 教训：一开始把这个搜索放在「开屏窗口期内每轮都做」，
             * 结果每轮多抓 3 棵树（每棵 100~1000ms），开屏扫描节奏整体被拖垮 ——
             * 表现是「几乎所有 app 的广告都跳不了」和小程序晚 3 秒才跳。
             * 现在它是**事件驱动**的：窗口数量变了才看一眼。
             */
            val mainLooksPlain = !hasReadableSkipButton(snap) && !hasFullscreenAdContainer(snap)
            val needOverlay = windowStackChanged && mainLooksPlain
            // 已从唯一应用窗的根抓到主树时，不再补抓同一棵；多窗保持原选窗次序。
            val sameSingleWindow = startupWindows != null && snap.info === root
            if (!reuse && !quick && primaryHasChildren && !sameSingleWindow &&
                (capNow - sessionStart < altDeadline || needWindowProbe || needOverlay)
            ) {
                /*
                 * 先找「候选规则能命中」的那个窗口。
                 *
                 * 迅雷会员弹窗只有 6 个节点，比主页面（67 个）少得多 —— 老的「节点更多就换」
                 * 判据永远换不过来，于是弹窗永远读不到。
                 * 真正的判据是：**这棵树上有没有候选规则要的东西**。
                 * 找到就整棵换过去，后面还是走原来那套带全部闸门的匹配流程。
                 */
                val overlay = if (needOverlay) overlayWindowWithTarget(candidates) else null
                if (overlay != null) {
                    RunLog.i("OVERLAY pkg=$pkg 改用上层弹窗窗口 节点=${visibleNodeCount(overlay)} " +
                            "候选规则命中")
                    snap = overlay
                } else {
                    val alt = topAppWindowSnap(settings.nodeLimit, 20)
                    /*
                     * 采用上层窗口的三个理由，任意一条成立就换：
                     *   1) 节点更多（夸克收银台那种「两层同包 WebView」）；
                     *   2) 上层窗口里**能读到跳过按钮** —— 百度地图 / 爱奇艺的品牌开屏
                     *      是独立窗口盖在首页上，主窗口只有首页的 30~40 个节点，
                     *      光比节点数不一定占优，但「有跳过」是决定性的；
                     *   3) 上层窗口里有全屏广告容器。
                     */
                    if (alt != null &&
                        (visibleNodeCount(alt) > visibleNodeCount(snap) ||
                            hasReadableSkipButton(alt) || hasFullscreenAdContainer(alt) ||
                            // 常驻订阅的应用：上层窗口里读到「取消 / 后将展示广告」也算
                            (needWindowProbe && hasActionText(alt)))
                    ) {
                        if (debugDump) {
                            RunLog.i("TOPSNAP pkg=$pkg 主窗口 ${visibleNodeCount(snap)} 节点无广告特征, " +
                                    "改用上层窗口 ${visibleNodeCount(alt)} 节点 " +
                                    "skip=${hasReadableSkipButton(alt)} adc=${hasFullscreenAdContainer(alt)}"
                            )
                        }
                        snap = alt
                    }
                }
            }
            /*
             * 小程序现场留存放在**窗口补抓之后**（2026-11-23 修正）。
             *
             * 之前放在补抓之前，落盘的是"活动窗口"那棵树 —— 而小程序广告恰恰盖在
             * 另一个窗口上，于是日志里从头到尾没有「跳过」，看起来像"广告没出"，
             * 实际上是我们记错了层。这里改成记录最终参与匹配的那棵树。
             */
            if (debugDump && pkg == "com.tencent.mm") dumpMpTreeToFile(snap, currentActivity)
            if (!snapshotOwnedBy(snap, pkg)) {
                RunLog.event("query.snapshot_rejected", "pkg" to pkg, "reason" to "snapshot_owner_mismatch")
                return
            }
            if (!reuse) {
                lastSnap = snap
                lastSnapAt = capNow
                lastSnapPkg = pkg
                lastSnapAct = currentActivity
            }
            val t1 = java.lang.System.nanoTime()
            /*
             * 广告期现场归档。
             *
             * 「全屏广告容器在、里面读不到任何跳过按钮」正是最需要现场的一类界面
             * （淘宝 / 京东投放素材把「跳过」画在画布上），但它只在用户真遇到广告时
             * 出现五秒钟，开发时根本撞不上 —— 今晚连开十几次都没再轮到这个素材。
             *
             * 所以留着开关时把那一屏完整写进 files/ad_tree_<pkg>.txt：
             * 窗口层级、每层包名、整棵树（含无文字的 View 的 rect 和 id）。
             * 下次用户再碰到，直接读文件就能定论它是自绘还是独立窗口，
             * 不用再靠「连开二十次」这种碰运气的办法。
             */
            if (huntTree && hasFullscreenAdContainer(snap) && !hasReadableSkipButton(snap)) {
                archiveAdTree(pkg, snap)
            }
            /*
             * 只能用坐标关的弹窗（123云盘的会员推广 / 领红包）。
             * 放在规则匹配之前：这类弹窗没有任何可点的语义节点，规则一条都命中不了。
             */
            lastRunAt = now
            var sessionAge = now - sessionStart

            if (debugDumpTree) dumpTree(pkg, snap)

            /*
             * 广告迟到 / 窗口事件丢失时的兜底：树上明明挂着「跳过 + 广告容器」，
             * 会话却已经过了开屏窗口 —— 所有带 matchTimeMs 的开屏规则都被过滤掉了，
             * 表现就是「广告在，牛跳跳一动不动」。2026-11-09 百度网盘连测里
             * candidates 从 26 掉到 16 的那几轮正是这样。
             * 这里重新开一次会话，让规则窗口重新计时；判据很硬（文字 + 广告 id 同时出现），
             * 正常首页不会满足，不会变成一直扫。
             */
            /*
             * 「广告迟到」的兜底：会话过了开屏窗口，但树上明明挂着「跳过」。
             *
             * 两条路：
             *   - 通用路：文字 + 广告 id 同时出现（判据很硬，正常首页不会满足）；
             *   - 小程序路：**在��程序容器里**，只要有一个精确等于「跳过」的文字就算数。
             *     小程序广告的树里没有广告 id（2026-11-17 实测），通用路永远不成立；
             *     而小程序页面里出现精确「跳过」字样的地方，基本就是它的开屏角标。
             */
            val lateSplash = hasLateSplashAd(snap) ||
                (isMiniProgramAct(currentActivity ?: "") && hasExactSkipText(snap))
            if (!hasNativeRules(pkg) && appEnabled && delayedRule == null && sessionStart > 0L && sessionAge > splashWindowMs && lateSplash &&
                !looksLikeAppContentPage(snap, currentActivity ?: "")
            ) {
                RunLog.i("LATE-AD pkg=$pkg 广告迟到，重建开屏会话 age=$sessionAge"
                )
                startSession(pkg)
                sessionAge = now - sessionStart
                // startSession 会按 resetMatch 唤醒规则，候选必须重算
                candidates = collectCandidates(pkg, now)
                if (candidates.isEmpty()) {
                    logEmptyCandidates(pkg, sessionAge)
                    return
                }
            }
            // 复用抓树前算好的候选（P1），不重复遍历规则库
            /*
             * 阅读页规则的自诊断。
             *
             * 夸克实测：规则已加载（GKD[rules_brand.json] total=8 invalid=0），但左滑没触发，
             * 而页面上明明有「赞助正版章节」几个字。要么是候选里没有它，要么是选择器在这棵树上
             * 没找到节点 —— 两种情况的修法完全不同，必须看到树本身才能判断。
             *
             * 这里在「本应用有左滑规则」时，把第一棵完整树落到 files/swipe_tree.txt，
             * 一个会话只写一次，开销可以忽略。用户复现一次，pull 出来就能定位。
             */
            if (debugDump) {
                RunLog.i("RULES pkg=$pkg candidates=${candidates.size} " +
                        "splash=${settings.gkdSplash} popup=${settings.gkdPopup} inapp=${settings.gkdInapp} ltt=${settings.lttEnabled}"
                )
                // 候选明细 + 被剔除的原因（排查「规则在库里却从不匹配」时第一需要的东西）
                RunLog.i("CAND pkg=$pkg " + candidates.joinToString(" | ") { it.id.take(32) } +
                        "  ALL=" + (repo.gkdByApp[pkg]?.size ?: 0) +
                        "  BADV=" + repo.gkdByApp[pkg]
                        ?.filter { !it.valid }?.joinToString(",") { it.id.take(32) }
                )
            }
            /*
             * 首次启动的信息填写 / 引导设置页：这一轮一条规则都不执行。
             *
             * 规则库里有 142 条含「跳过」的开屏规则，它们只判断「这个应用 + 有跳过按钮」，
             * 分不清「广告的跳过」和「初始化向导的跳过」。而向导恰好就在启动后的
             * 开屏窗口里，于是用户正填生日 / 性别时被自动跳过（2026-11-09 酷安评论反馈）。
             * 表单页上任何自动点击都是干扰 —— 不只是「跳过」，「同意 / 下一步」同样不该替用户点，
             * 所以这里直接结束本轮，不做任何动作、不弹提示、不记规则。
             */
            if (looksLikeSetupFlow(snap)) {
                if (debugDump) {
                    RunLog.i("SETUP pkg=$pkg 信息填写/引导页, 本轮不执行任何规则"
                    )
                }
                return
            }
            val actCtx = currentActivity ?: ""
            // 每轮只算一次：这一屏有没有广告结构，供 SPLASH 规则做上下文校验
            val splashContext = hasSplashContext(snap, actCtx)
            var acted = false
            var matchedAny = false
            /*
             * 匹配一次算完。
             *
             * 原来是「每条规则各调一次 SelectorMatcher.findAll」—— 100+ 条候选规则
             * 就把同一棵树递归走 100+ 遍，纯 CPU 白烧（夸克、B站这种规则多的应用最明显）。
             * findAllBatch 把遍历压成一次，并对精确等值条件建了索引；
             * 语义完全一致，只是不再重复走树。
             */
            // 同一选择器的快查/普通遍历、完整域查询分别缓存，不能复用不同语义的结果。
            val conditionHits = HashMap<Pair<Triple<Selector, Boolean, Boolean>, Boolean>, List<NodeSnap>>()
            /*
             * 大麦有一套「强制倒计时」开屏：整屏 splash_layout + 右上
             * homepage_advert_pb 圆环，树里连一个「跳过」文字节点都没有。
             * 2026-11-09 实测：ACTION_CLICK 返回 ok、dispatchGesture 派手势、
             * 7 个不同落点、延迟到 2.0 / 2.6 / 3.2 秒再点，广告一律播满 3~5 秒
             * 自己结束；空白对照（不点 / 只滑动）结束时间完全一样 —— 它点不动。
             * 这套素材上一次都不许试：白点、弹假「翻篇吧」、还会把无效落点
             * 固化成规则。换成树里读得到「跳过」的素材时，所有规则照常执行。
             */
            val forcedDamaiCountdown = pkg == "cn.damai" && hasDamaiCountdown(snap)
            /*
             * 【2026-11-24 多条规则同时命中时，谁先执行】
             *
             * GKD 的语义：一轮只执行一条，按组内规则顺序来；不行再轮到下一条。
             * 我们的索引快路径早就按 [ruleSortKey] 排过（跳过 / 关闭类锚点优先），
             * 但**整树路径这里一直按候选列表的原始顺序遍历** —— 两条都对时，
             * 谁在前面谁先动，于是微信小程序开屏出现了「先点广告标签、跳过没点」
             * （用户 23:22 实拍）。
             *
             * 这里统一成同一套排序：锚点是跳过 / 关闭语义的排最前，其次是有锚点的，
             * 最后是纯结构选择器的。同分时保持原有顺序（sortedBy 是稳定排序），
             * 不会打乱规则库自己的优先级。
             */
            /*
             * 【2026-11-24 开屏类规则只在开屏窗口内评估 —— 对齐 GKD 的 matchTime】
             *
             * 订阅里每个开屏组都带 matchTime（几百毫秒到十几秒），过期即休眠；
             * GKD 因此不会在「打开 App 很久之后的任意页面」上跑开屏规则。
             * 我们原来没有这层限制：微信搜索页的「跳过广告」历史记录被全局开屏规则
             * 命中并点了下去（用户 23:40 实测复现）。微信搜索是 LauncherUI 里的浮层，
             * Activity 名不带 fts、也不带 search，activityIds 与搜索页判断双双落空。
             *
             * 场景闸比任何文案判断都可靠：过了开屏窗口，开屏规则一条都不参与。
             */
            val splashWindowOpen = sessionStart > 0L && now - sessionStart <= splashWindowMs
            for (rule in orderedForQuery(candidates, pkg, now)) {
                if (rule.isUnifiedGlobalSplash && unifiedGlobalSplashBlocked()) return
                if (fallbackReadUnavailable) return
                if (rule.nativeScopeId == null && rule.category == RuleCategory.SPLASH && !splashWindowOpen) continue
                /*
                 * 【2026-11-25 搜索页闸：容器豁免进来的 appbrand 开屏规则，
                 *  树里有输入框（搜索框）就不执行】
                 *
                 * 小程序开屏时 currentActivity 停在 LauncherUI（AppBrandUI 未报上来），
                 * 靠 mpWindowOk 豁免才能进候选；但微信搜索页也是 LauncherUI、标题也非
                 * 「微信」，标题/Activity 都区分不了两者。唯一可靠的区别在树上：
                 * 搜索页有可编辑的搜索框，开屏广告没有。
                 * 豁免只解决「进候选」，这里补「落点前再验一次页面形态」。
                 */
                if (rule.category == RuleCategory.SPLASH &&
                    rule.activityIds?.any { it.contains("appbrand") } == true &&
                    currentActivity?.contains("LauncherUI") == true &&
                    hasEditableNode(snap)
                ) {
                    if (debugDump) RunLog.i("MP-SEARCH-ABORT ${rule.id} 搜索页(有输入框)不放开屏规则")
                    continue
                }
                if (!rule.valid) continue
                if (forcedDamaiCountdown && rule.category == RuleCategory.SPLASH) continue
                /*
                 * 「全屏品牌广告」的规则跟着**每个应用自己的开关**走。
                 *
                 * 它们也叫 splash 类型, 但语义不同: 这批是"这个应用的开屏长这样",
                 * 在应用详情里由「全屏品牌广告」单独授权。用户关掉它就该一条都不跑,
                 * 而不是靠「开屏广告」那个类型开关兜着。
                 */
                if (rule.groupName == BRAND_GROUP && !settings.isBrandAdapt(pkg)) continue
                /*
                 * 爱奇艺开屏那条订阅规则**不要动**（2026-11-11 试过一次又撤回）。
                 *
                 * 试过的改法：让特调 `brand_iqiyi_close` 接管，用 clickCenter 点
                 * 「关闭」文字中心。实测两轮都点不动 —— 爱奇艺的开屏是 WelcomeActivity
                 * 一层不透明窗口盖在 MainActivity 上面，手势落在那一层，广告纹丝不动；
                 * 而订阅那条走 ACTION_CLICK，直接走控件的点击处理器，反而能关掉。
                 * 所以这里保留 ACTION_CLICK。它可能顺带触发广告的点击处理器（淘宝落地页），
                 * 属于素材自身行为，待后续单独取证据再定，不能为了它把跳过本身弄失效。
                 */
                /*
                 * 上下文校验（GKD / 李跳跳语义）。
                 *
                 * 规则库里 142 条含「跳过」的开屏规则，其中 69 条只有文案条件，
                 * 没有任何容器 / Activity 限定。只按「应用 + 有跳过按钮」匹配的话，
                 * 首次启动的信息填写向导也会被点掉 —— 用户反馈的正是这个。
                 *
                 * 现在：规则自己声明了 activityIds 且当前 Activity 匹配 → 信任规则；
                 * 否则这一屏必须有广告结构（可见广告容器 / 整屏 WebView 模板 /
                 * 自绘海报 / 全屏 skip 节点）。表单页三个都不满足，一条都不会执行。
                 * 这跟 GKD 用 `activityIds` + 容器选择器、李跳跳逐应用逐页写死是同一个思路。
                 */
                if (rule.category == RuleCategory.SPLASH && !rule.isUnifiedGlobalSplash && !splashContext) {
                    val actMatched = rule.activityIds?.any {
                        actCtx.isNotEmpty() && (actCtx == it || actCtx.endsWith(".$it"))
                    } == true
                    /*
                     * 小程序里的开屏广告（2026-11-12）。
                     *
                     * 微信 / QQ / 支付宝的小程序跑在 AppBrandUI 这类容器里，那一屏既没有开屏页的
                     * Activity 名（xxxSplashActivity），也没有规则里常见的广告容器 id ——
                     * 但「进入小程序先播一段广告」是事实，规则库也专门为它建了组
                     * （「开屏广告-微信小程序」「开屏广告-QQ小程序开屏广告」「开屏广告-小程序开屏广告」）。
                     *
                     * 所以这里只给**组名带「小程序」**的规则放开这一层，其它开屏规则在小程序容器里
                     * 依旧要求广告结构证据 —— 不能因为进了小程序就把整屏当开屏。
                     * 动作本身还是普通 CLICK，命中节点必须可点且带「跳过」语义。
                     */
                    if (!actMatched && !isMiniProgramSplashRule(rule, actCtx)) continue
                }
                /*
                 * 开屏类动作之间至少隔 500ms。
                 *
                 * 一次开屏里往往有好几条规则同时命中同一个「跳过」按钮 (库里的两条全局规则 +
                 * 自动固化 + 通用兜底)。第一下点完, 界面还没来得及变, 下一条规则 8ms 后又补一下 ——
                 * 第二下落在的是刚出现的首页上。实测微博一次开屏点了 6 下。
                 * 500ms 足够让第一下的效果反映到界面上, 下一次扫描会重新判断。
                 */
                if (rule.category == RuleCategory.SPLASH && now - lastSplashActionAt < 500) continue
                /*
                 * 双向让位的另一半：文字兜底刚命中过，开屏规则 1500ms 内别补刀。
                 *
                 * 文字兜底通常比规则更早看到按钮（它在同一棵树上直接读文案），
                 * 点完一样要等界面变化；这期间再让规则点一次，就是标准的「一次开屏点两下」。
                 */
                if (rule.category == RuleCategory.SPLASH &&
                    now - lastTextHitAt < TEXT_YIELD_AFTER_TEXT_MS
                ) continue
                /*
                 * 2026-11-11 取消落点记忆。
                 *
                 * 旧版这类规则「没有选择器、只有记住的坐标」，走一整套专用闸门
                 * （会话窗口 / 800ms / 最多三次 / 6 秒冷静期 / Activity 语义 / 广告证据）。
                 * 现在学习产物一律是 GKD 选择器规则，落点不再生成；旧文件里残留的
                 * 坐标规则按 F-07「能加载但不执行」处理 —— 有选择器的走下面的正常链路，
                 * 没有选择器的一律跳过，绝不在任意界面按坐标点一下。
                 */
                if (rule.compiled == null) continue
                /*
                 * 2026-11-11：录制顺序链不再按「记下的位置」兜底。
                 *
                 * 旧版两步广告的第 1/2 步在选择器命中不了时，会按 coordPoint 补点一下。
                 * 现在学习产物是 GKD 选择器规则，链上每一步都要求自己的选择器命中；
                 * 命中不了就等下一轮，绝不在未知界面按坐标点。
                 */
                val sel = rule.compiled ?: continue
                // 匹配（整批已在循环外一次算完，这里只查表）
                if ((rule.matchRoot == true || sel.isMatchRoot) && (snap.isLocalSnapshot || snap.parent != null)) continue
                fun queryWindow(condition: Selector): List<NodeSnap> {
                    val complete = condition === rule.compiledExclude || condition in rule.compiledExcludeAll
                    return conditionHits.getOrPut(Triple(condition, rule.fastQuery, complete) to (rule.nativeScopeId != null)) {
                        if (rule.nativeScopeId != null) listOfNotNull(GkdMatcher.findFirst(condition, snap, rule.fastQuery, complete))
                        else if (condition.isMatchRoot && !complete) listOfNotNull(GkdMatcher.matchSelf(condition, snap, rule.fastQuery))
                        else SelectorMatcher.findAll(condition, snap, rule.fastQuery, complete)
                    }
                }
                val matched = try {
                    rule.matchingTreeTargets(queryWindow(sel), ::queryWindow)
                } catch (_: SnapshotQueryIncomplete) {
                    incompleteLiveRules.add(rule.id)
                    RunLog.sampleEvent("incomplete:$pkg:${rule.id}", 2_000L, "query.incomplete",
                        "pkg" to pkg, "ruleId" to rule.id, "reason" to "incomplete_scope")
                    continue
                }
                if (matched.isEmpty()) continue
                matchedAny = true
                // activity 过滤（与 accept() 同一套判据，含小程序 AppBrandUI00 那种短名+序号）
                val aids = rule.activityIds
                val curA = currentActivity
                if (!rule.isUnifiedGlobalSplash && aids != null && curA != null) {
                    val curShort = if (pkg.isNotEmpty() && curA.startsWith("$pkg.")) curA.substring(pkg.length) else curA
                    if (aids.none {
                            curA == it || curA.endsWith(".$it") || curA.endsWith(it) ||
                                curShort.startsWith(it) || curA.startsWith(it)
                        }
                    ) continue
                }
                // 【F-120】excludeActivityIds：命中任一前缀 → 本页不参与（GKD AppRule 同款 startsWith）
                val exAids = rule.excludeActivityIds
                if (!rule.isUnifiedGlobalSplash && exAids.isNotEmpty() && curA != null) {
                    val curShort2 = if (pkg.isNotEmpty() && curA.startsWith("$pkg.")) curA.substring(pkg.length) else curA
                    if (exAids.any {
                            curA == it || curA.endsWith(".$it") || curA.endsWith(it) ||
                                curShort2.startsWith(it) || curA.startsWith(it)
                        }
                    ) continue
                }
                // 录制等非订阅规则沿用旧语义，订阅三条路径共用同组前置判断。
                if (rule.preKeys.isNotEmpty()) {
                    if (isSubscriptionRule(rule) || rule.id.startsWith("brand_")) {
                        if (!subscriptionPreKeysReady(rule, pkg)) {
                            if (debugDump) RunLog.i("PREKEYS-BLOCK tree rule=${rule.id} last=${lastDispatchedRule?.id}")
                            continue
                        }
                    } else if (!rule.preKeys.all { matchedKeys.contains(it) }) continue
                }
                // 冷却与限额
                // 所有左滑规则共享一道闸: 同一张广告只翻一次，别把下一页正文也翻掉
                if (rule.actionKind == ActionKind.SWIPE_LEFT &&
                    now - lastSwipeAt < SWIPE_GUARD_MS
                ) continue
                if (rule.nativeScopeId != null) {
                    if (!nativeActionAllowed(rule, pkg, now)) continue
                } else {
                    if (now - rule.lastActionAt < rule.actionCooldownMs(DEFAULT_COOLDOWN_MS)) continue
                    val maxFire = if (rule.actionMax > 0) rule.actionMax else MAX_FIRE_PER_SESSION
                    if (rule.actionCount >= maxFire) continue
                }

                // 弹窗规则命中的如果全是大块容器 (信息流的每张卡片都满足),
                // 说明这条规则其实盯的是列表容器而不是弹窗 —— 关掉它,
                // 否则会在信息流里每滑一屏点一次 (酷安就是这样被反复触发的)。
                /* 【2026-11-18 F-130】容器型判废只对「全屏广告」生效。
                 * 原来对所有 POPUP 生效，而 POPUP 曾经包含更新/评价/通知/权限/其他
                 * 这些"点具体控件"的类型 —— 它们命中多个同名控件是正常的
                 * （比如列表里多个「关闭」），被判容器型就全被毙掉。 */
                if (rule.category == RuleCategory.POPUP &&
                    rule.skipType == SkipType.FULL_AD.key
                ) {
                    val bigOnly = matched.all {
                        it.bounds.width().toLong() * it.bounds.height() > sceneW.toLong() * sceneH / 4
                    }
                    // 一次命中 3 个以上: 命中的是「每张卡片都叫这个名字」的列表容器。
                    // 弹窗一屏最多一两个, 不会同时命中一堆。
                    if (bigOnly || matched.size >= 3) {
                        if (debugDump) {
                            RunLog.i("POPUP-ABORT container-like rule=${rule.id} n=${matched.size}"
                            )
                        }
                        continue
                    }
                }
                val target = (if (rule.nativeScopeId != null) matched.firstOrNull() else pickTarget(matched)) ?: continue
                /*
                 * 危险文案闸门（主目标）：命中节点自己写着「启动 / 打开 / 下载 / 查看详情…」，
                 * 那就是广告的**行动按钮**，不是关闭它的按钮 —— 点它等于替用户下单、
                 * 跳去广告主。
                 *
                 * 这道闸原先只用在「遮罩节点去找更具体的替代」那条路上，主目标一直没查。
                 * 2026-11-17 起弹窗窗口会被主动采用（迅雷会员推广、123云盘会员弹窗都是
                 * 独立窗口），广告窗口进候选的机会变多，这道闸必须补上。
                 */
                val dangerText = target.text?.takeIf { it.isNotBlank() }
                    ?: target.desc?.takeIf { it.isNotBlank() }
                /*
                 * 关闭类文案豁免：写着「跳过 / 关闭 / 取消 / 忽略」的一律不是 CTA，
                 * 它们本来就是「把这个东西关掉」的按钮 —— 广告素材里常有
                 * 「跳过广告 查看详情」这种连排文案，不能整句毙掉。
                 */
                val dismissal = listOf("跳过", "关闭", "取消", "忽略", "不再", "Skip", "skip")
                /*
                 * 【2026-11-18 F-130】CTA 闸只对 SPLASH / POPUP（全屏广告）生效。
                 *
                 * 功能类 / 分段 / 局部 / 更新 / 评价 / 通知 / 权限 / 其他 这些类型，
                 * 规则的目标**本来就可能写着「打开 / 领取 / 点击查看更多」**——
                 * 一键展开、自动领取、点开更多，正是它们要干的事。原来一刀切
                 * 全类别拦截，等于把这些类型全废掉（用户开了也不生效）。
                 * 开屏与全屏广告则保留：那里的「打开/下载」是广告的 CTA，
                 * 点了等于替用户下单。
                 */
                val strictCta = rule.category == RuleCategory.SPLASH ||
                    rule.category == RuleCategory.POPUP
                if (strictCta && dangerText != null &&
                    DANGER_CTA_WORDS.any { dangerText.contains(it) } &&
                    dismissal.none { dangerText.contains(it) }
                ) {
                    RunLog.i("CTA-ABORT pkg=$pkg rule=${rule.id} target=${dangerText} " +
                            "危险文案(启动/打开/下载/查看详情…), 不是关闭按钮, 不点")
                    continue
                }
                /*
                 * 第一道闸门: 动作本身是「处置信息流」。
                 *
                 * 微博报的是「浏览评论也会关闭信息流」，B 站报的是「首页推荐流一直跳过信息广告」——
                 * 这两件事的成因相同: 规则库里有一批「看到广告卡片 -> 点不感兴趣」的条目
                 * (ltt:com.sina.weibo:5/7、lttx:tv.danmaku.bili:3/4/6)。它们跳的从来不是开屏，
                 * 而是在替用户表态「我不想看这类内容」。
                 *
                 * 这类动作一律不做: 不是默认关，是没有开关 —— 它改变的是内容本身，
                 * 跳过广告从来不需要付这个代价。
                 */
                /*
                 * 【2026-11-18 F-115 已删除】FEED-ABORT 两道闸门（信息流处置动作 /
                 * 目标在滚动容器内 → 本会话拉黑规则）。
                 *
                 * 按 GKD 对齐拍板移除：GKD 无此机制。分段/局部广告本来就长在
                 * 信息流/滚动容器里，这两道闸把它们全部误杀 —— 这是「开了分段/局部
                 * 还是不跳」的直接原因。防误触改由规则数据承担：
                 * activityIds（分段组 97% / 局部组 98% 带限定）、matchTime、
                 * actionMaximum、excludeMatches、preKeys，以及 per-app 类型开关
                 * （分段/局部/功能类默认关，用户开了才跑）。
                 * 索引快路径的 fastPathGates 同步删除。
                 */
                /*
                 * 【F-115 已删】第二道闸门（insideScrollable → 本会话拉黑）与其四个
                 * 豁免变量（isBrandPopup / isSwipeRule / splashGrace / brandInPlayer）。
                 * 历史包袱说明：isBrandPopup 当年是给 123云盘会员弹窗（内部有滚动区）
                 * 开的豁免；splashGrace 是酷安私信列表误触后的收窄；brandInPlayer 是
                 * B站播放器取消按钮。三者都随闸门一起退役 —— 分段/局部广告就长在
                 * 滚动容器里，这道闸与它们结构性冲突。
                 */
                /*
                 * 固化出来的规则如果指着一个铺满整屏的容器，这条规则就是错的。
                 *
                 * 携程的 `[vid="a"]` 就是这样存下来的 —— 那其实是开屏 Activity 的根 FrameLayout，
                 * 点它等于在广告正中间点一下 (可能直接跳去广告主)，而且它一旦命中，
                 * 通用兜底就再没机会去找真正的「跳过」按钮 (兜底只在 !acted 时跑)。
                 * 用户看到的现象就是「携程开屏品牌广告跳不掉」。这里直接判废并落库删除。
                 */
                val solidTargetArea = target.bounds.width().toLong() * target.bounds.height().toLong()
                /*
                 * 固化规则里的「控件 ID」如果一对多，就是废规则。
                 *
                 * 携程把资源 ID 全部混淆成单字母 (a、b、c…)，于是自动固化下来的 `[vid="a"]`
                 * 会同时匹配几十个不相干的节点，pickTarget 挑中面积最小的那个 ——
                 * 实测落在底部导航栏 (0,2996)-(288,3168)，点一下等于点「首页」。
                 * 更糟的是它一旦命中，通用兜底就没机会去找真正的「跳过」，
                 * 用户看到的就是「开屏品牌广告一直跳不掉」。命中多个就说明它没有定位能力，删掉。
                 */
                val solidVidMatches = rule.source == RuleSource.USER &&
                    rule.note.startsWith("开屏自动固化") &&
                    rule.matchSelector.startsWith("[vid=") && matched.size > 1
                if (solidVidMatches ||
                    (rule.source == RuleSource.USER && rule.note.startsWith("开屏自动固化") &&
                        rule.matchSelector.isNotEmpty() &&
                        solidTargetArea > sceneW.toLong() * sceneH * 40 / 100)
                ) {
                    RunLog.i("SOLID-BAD pkg=$pkg rule=${rule.id} n=${matched.size} " +
                            "tgt=${target.vid}@${target.bounds}, 删除该固化规则"
                    )
                    userRules = userRules.filterNot { it.pkg == pkg && it.id == rule.id }
                    runCatching { store.deleteSolidifiedRule(pkg, rule.id) }.onFailure { e ->
                        RunLog.w("SOLID-BAD 删除失败 pkg=$pkg", e)
                    }
                    continue
                }
                /*
                 * 左滑 / 返回是「页面级」动作：命中的节点只是触发证据，根本不会去点它。
                 *
                 * 下面「目标太大不点」「目标还没到可点状态」两道闸门都是为点击类写的，
                 * 套到整屏 WebView / 整块广告容器上会把它们全拦死。夸克实测：
                 * `[text="小说会员收银台"]` 命中 WebView（整屏）hits=1，却一次都没执行；
                 * `[vid="reader_mixed_ad_page_ad_container"]` 命中整块广告容器同样被拦。
                 * 这两条本该覆盖全部插页广告，就因为这条闸门白写了。
                 */
                /*
                 * position 规则同样不点目标本身 —— 它在目标 rect 内按相对位置落点。
                 * 这类规则的命中对象本来就是「整块广告容器」（迅雷 `native_container`
                 * 全屏 1440×2818、中国移动 `video_layout` 全屏），尺寸闸门对它没有意义：
                 * 拦下来只会让这类自绘开屏永远跳不过。
                 * 2026-11-13 实测迅雷就是被这一条 SKIP-ABORT 掉的。
                 */
                val noTargetAction = rule.actionKind == ActionKind.SWIPE_LEFT ||
                    rule.actionKind == ActionKind.BACK ||
                    rule.position != null
                /*
                 * 【2026-11-22 豆瓣误触】position 落点规则要求命中容器「足够高」。
                 *
                 * 订阅里豆瓣开屏组的坐标规则（`0:5:0`/`0:6:0`）anyMatches 匹配
                 * `[vid="ad_view"][width>=720]` / `[vid="sdk_view"] >n [vid="animation_view"]`，
                 * 命中后按容器 rect 的 87.5% 宽 / 10~13.5% 高落点 —— 那是开屏跳过按钮
                 * 的右上角位置。但锚点只要求宽度，没有高度要求：豆瓣信息流广告
                 * 同样用穿山甲 SDK 渲染，树里同样有 `ad_view` 容器（全宽必然 >=720），
                 * 规则照样命中，落点正好压在信息流卡片右上角的关闭按钮上 ——
                 * 「没开局部广告却自动点了信息流广告关闭」的实锤机制。
                 *
                 * 真开屏的 ad_view 铺满整屏（高度 >=80% 屏高），信息流卡片只占
                 * 一屏的一小条。这里要求 SPLASH + position 规则命中的容器
                 * 高度至少 60% 屏高 —— 真开屏全部通过，信息流卡片全部拦截。
                 * 迅雷 native_container（全屏）、中国移动 video_layout（全屏）不受影响。
                 */
                if (rule.position != null && rule.category == RuleCategory.SPLASH &&
                    sceneH > 0 && target.bounds.height() < sceneH * 0.6f
                ) {
                    if (debugDump) {
                        RunLog.i("POS-SHORT pkg=$pkg rule=${rule.id} position 落点规则命中容器过矮 " +
                                "h=${target.bounds.height()} < 60%应用窗口($sceneH), 疑似信息流卡片, 不按坐标点"
                        )
                    }
                    continue
                }
                // 全局开屏规则: 必须确认当前界面真的是「开屏广告」,
                // 否则公众号文章正文里的「跳过」二字会被误点。
                // 判定: 命中节点必须是可点击的小控件 (跳过按钮), 而非正文里的纯文字。
                if (!noTargetAction && rule.isGlobalSplash && !looksLikeSkipButton(target)) {
                    if (debugDump) {
                        RunLog.i("SKIP-ABORT global splash but not a button: pkg=$pkg text=${target.text} " +
                                "clickable=${target.clickable} bounds=${target.bounds}"
                        )
                    }
                    continue
                }
                // 跳转按钮不会占掉一大块屏。命中的若是整个广告容器, 点下去等于点开广告
                // (豆瓣的 ad_parent 就是全屏可点击), 必须排除。
                // 例外: 控件本身就叫 skip / 跳过 —— 豆瓣这类 App 把整块开屏做成一整块
                // 自绘 View (id=skip, 全屏, 文案画在画布上), 整块可点即跳过, 必须放行。
                val tArea = target.bounds.width().toLong() * target.bounds.height().toLong()
                val tVid = target.vid?.lowercase()
                val semanticSkip = (tVid != null && (tVid.contains("skip") || tVid.contains("跳过"))) ||
                    (target.text?.contains("跳过") == true) ||
                    (target.desc?.contains("跳过") == true)
                /*
                 * 【2026-11-18 F-130】面积闸按类目分级。
                 *
                 * SPLASH / POPUP（全屏广告）保持「> 1/4 屏不点」——那里的整块容器
                 * 就是广告素材本身，点了等于点开广告。
                 *
                 * INAPP（分段/局部/功能/更新/评价/通知/权限/其他）放宽到「> 2/3 屏」——
                 * 功能类规则的目标常常是整行 / 整条卡片（自动展开、点开更多），
                 * 1/4 屏的阈值会把它们全部拦死。真正的全屏素材（> 2/3）仍然不点。
                 */
                val areaCap = if (rule.category == RuleCategory.INAPP) {
                    sceneW.toLong() * sceneH * 2 / 3
                } else {
                    sceneW.toLong() * sceneH / 4
                }
                if (!noTargetAction && tArea > areaCap && !semanticSkip) {
                    if (debugDump) {
                        RunLog.i("SKIP-ABORT target too large: pkg=$pkg rule=${rule.id} " +
                                "id=${target.vid} text=${target.text} bounds=${target.bounds}"
                        )
                    }
                    continue
                }
                if (debugDump) {
                    RunLog.i("MATCH rule=${rule.id} n=${matched.size} target=(${matched.size}) " +
                            "text=${target.text} desc=${target.desc} id=${target.vid} " +
                            "cls=${target.className} @${target.bounds}"
                    )
                }
                // 目标还没到可点状态 (倒计时未结束的跳过按钮):
                // 本轮不动作, 等下一次扫描再试。不计入配额, 也不弹提示。
                if (!noTargetAction && !isTargetReady(target)) {
                    if (debugDump) {
                        RunLog.i("WAIT target not ready: pkg=$pkg text=${target.text} " +
                                "clickable=${target.clickable} enabled=${target.enabled}"
                        )
                    }
                    if (rule.category == RuleCategory.SPLASH) splashRuleWaiting = true
                    continue
                }
                when (execute(rule, snap, target, matchedWindowId = target.info?.windowId ?: root.windowId)) {
                    ActionDispatch.REJECTED -> continue
                    // 等待期间不能让后续规则或文字兜底绕过原有动作延迟。
                    ActionDispatch.WAITING -> return
                    ActionDispatch.ACCEPTED -> {
                        acted = true
                        break
                    }
                }
            }

            if (delayedRule != null) return

            // 通用兜底: 全屏找「跳过 / Skip / 倒计时数字」按钮。
            // 不限定角落 —— 微博、豆瓣、百度网盘这类 App 每次把跳过按钮放在不同位置,
            // 甚至换一套样式, 靠固定坐标永远跟不上, 只能靠文案/ID 语义 + 场景判定。
            /*
             * 通用兜底只对「开了全屏品牌广告」的应用生效。
             *
             * 全局的「通用兜底」总开关已经撤掉 —— 各家的跳过按钮五花八门、文案和位置都在变，
             * 无差别地对所有应用去猜，命中率低、误点风险高。现在改成逐应用授权：
             * 你点名开启哪几个，才为它们猜。
             */
            /*
             * 全局语义 / 文本兜底（2026-11-11 按用户要求改成全局通用）。
             *
             * 原来还要求 settings.isBrandAdapt(pkg) —— 只有用户在详情页手工授权过
             * 「全屏品牌广告」的应用才会兜底，等于每个 App 都得先教一遍。
                 * 现在改成：只要这一轮规则没命中（!acted），且开屏窗口内、还没跳过，
                 * 就按界面上的「跳过 / Skip」语义或文案自己找按钮点一下。
                 *
             * 2026-11-11 再改一层：它现在就是「全屏品牌广告」这个开关的落点 ——
             * 逐应用开关，默认关，只有引擎现场看见广告证据才自动点亮（BRAND-AUTO）。
             * 所以判据是：
             *   - 这个应用的「全屏品牌广告」已点亮（用户手动开，或本次自动点亮）；
             *   - 「开屏广告」或「全屏广告」任一类型开着。
                 * 这样新装的小众应用（搜书大师、系统自带浏览器…）不需要先去授权，
                 * 规则库没覆盖也能兜底一次。
                 *
                 * 零误触靠下面这一整串闸门，不靠"手工授权"那道门槛：
                 * 用户没碰过屏幕、必须是强开屏语义（findSplashSkip 打分 >= 45）、
                 * 内容页 / 表单 / 滚动列表 / 看图看视频一律排除、落地热区不点、
                 * 冷却 + 每会话上限 + 点击后验证。少一条都不放行。
                 */
            /*
             * 兜底闸门的自诊断（只在 debugDump 打开时算，平时零开销）。
             *
             * 用户反馈「这个应用跳不掉」时，最耗时间的一步是判断它到底卡在哪一道闸上：
             * 是类型/品牌开关关了、还是被内容页/滚动列表/输入框判掉、还是树里根本没有
             * 跳过按钮。这里把每个判据单独打出来，一次复现就能定位。
             */
            if (debugDump && !acted && !splashDone && sessionAge < fallbackWindowMs) {
                RunLog.i("FB-CHECK pkg=$pkg en=${settings.fallbackEnabled} brand=${settings.isBrandAdapt(pkg)} " +
                        "ty=${settings.isTypeEnabled(pkg, SkipType.SPLASH.key)}/" +
                        "${settings.isTypeEnabled(pkg, SkipType.FULL_AD.key)} " +
                        "user=${lastUserInputAt == 0L} excl=${pkg in settings.textFallbackExcluded()} " +
                        "media=${isMediaViewerScreen(snap)} content=${looksLikeAppContentPage(snap, actCtx)} " +
                        "photo=${looksLikePhotoViewer(snap)} main=${isMainScreenAct(actCtx)} " +
                        "web=${isWebViewSplashAd(snap)} adc=${hasFullscreenAdContainer(snap)} " +
                        "scroll=${hasScrollableNode(snap)} skipBtn=${hasReadableSkipButton(snap)} " +
                        "edit=${hasEditableNode(snap)}"
                )
            }
            /*
             * 兜底授权「按需点亮」(2026-11-11 晚)。
             *
             * 用户的原话是「只要识别到新安装应用有开屏广告，并且没有对应的 gkd 规则，
             * 就可以兜底」，反过来也成立 —— 连内置广告都没有的应用（Clash、相机、工具类）
             * 不该顶着一个假的「已开启」。所以默认全关，只有这一屏真的拿得出广告证据时，
             * 才把这个应用点亮，并且用这一次机会直接把广告跳掉。
             *
             * 证据分两种，都要求是「开屏那一屏」：
             *   1) 结构证据：可见的全屏广告容器（≥70% 屏 + 广告语义 id + 容器里有内容），
             *      或整屏 WebView 广告模板。最硬，不会误判内容页。
             *   2) 语义证据：树里有可读的「跳过 / 关闭 / Skip」按钮，且这一屏没有滚动列表、
             *      没有输入框、不像内容页/看图/播放器、而且不是应用主界面。
             * 两条都不满足就不点亮 —— 宁可这个应用一直关着，也不给没广告的应用发假授权。
             */
            /*
             * BRAND-AUTO：规则库（GKD）没覆盖这个应用，但现场确实看到全屏广告 →
             * **自动为它点亮品牌兜底**，并用这一次机会把广告跳掉。
             *
             * 这是用户定的口径：「在检测 app 内置全屏品牌广告，但是 gkd 没有对应规则，
             * 则自动为其开启，作为兜底的规则。执行优先级应该是 gkd、兜底。」
             *
             * 证据要够宽才有用：自绘的倒计时按钮读不到「跳过」两个字 ——
             * 彩云天气是 tobid_splash_skip_text（text="5"），中国移动是 video_time_skip。
             * 只靠快查（hasSkipEvidenceFast 按文字找）必然扑空，于是从来没点亮过，
             * 用户只能手动开（2026-11-16 反馈「中国移动的全屏品牌广告默认为啥是关闭的」）。
             * 所以再叠一层**整树判定**：树里有可读的跳过按钮（文字含跳过 / id 含 skip）就算数。
             */
            /*
             * BRAND-AUTO 自动点亮【已移除，2026-11-19 用户定板，对齐 GKD】。
             *
             * 旧逻辑：树里见到「跳过 / 关闭 / Skip」按钮，就自动给这个应用打开
             * 「全屏品牌广告」兜底。实测把一堆**没有广告**的应用点亮了 ——
             * 相机（com.oplus.camera，教程里的「跳过」）、瞬启（com.shunqi.gkdx）、
             * 拼多多、微信、QQ、钉钉、百度输入法、时钟/相册/游戏等系统应用，
             * 全进了 brand_adapt_on 名单。
             *
             * 根因：`hasReadableSkipButton` 把「任何以『关闭』开头的按钮」都当广告证据，
             * 加上 `hasSkipEvidenceFast` 的「跳过 / skip 文字」——这两条在几乎所有 app 的
             * 引导页/设置页都能命中，根本不是广告标识。
             *
             * GKD 根本没有运行时自动识别：它的「广告标识」就是订阅规则里的 matches 选择器 +
             * snapshotUrls（人工核对的广告截图）+ activityIds + excludeMatches + matchTime。
             * 没有规则的应用，GKD 什么都不做。所以「见跳过按钮就判定有广告」是土办法，删掉。
             * 全屏品牌广告兜底现在只认：用户手动开启 + DEFAULT_BRAND_ADAPT 点名名单。
             */
            // 普通兜底仅由上面的原生全局开屏候选承担，不再追加浅查或网盘专探。
            /* .25: 已由同一套严格浅查替换，保留历史注释，停用模糊文字与无标签点击。
            if (!acted && !splashDone && dedicatedSplash && brandFallback && sessionAge < fallbackWindowMs &&
                now - lastFallbackAt > FALLBACK_COOLDOWN_MS &&
                now - lastSplashActionAt > 1_200 &&
                /*
                 * 索引直点让位（2026-11-17 测测误触）：
                 *
                 * 实测同一条开屏广告 150ms 内被点两次 —— 第一次 `INDEX-SKIP via=root`
                 * 走系统文字索引点了「跳过」，150ms 后这一层文字兜底又在**同一坐标**
                 * 补了一刀（GESTURE dispatched 同一个点），用户看到的就是"多跳一次进详情页"。
                 *
                 * 根因是让位链断了一节：索引直点在 tryIndexSkip 里写 lastTextHitAt，
                 * 但**不走 doAction**，所以不写 lastSplashActionAt；而这一层只查
                 * lastRuleHitAt（选择器规则）和 lastSplashActionAt，正好都漏掉索引直点。
                 * 这里补上 lastTextHitAt —— 和 3088 行选择器规则路径的让位对称。
                 */
                now - lastTextHitAt > TEXT_YIELD_AFTER_TEXT_MS &&
                /*
                 * 双向让位（2026-11-10）：选择器规则刚命中过，这一层让 800ms。
                 *
                 * 两层盯的是同一个按钮。规则点完到广告层销毁有几百毫秒的窗口期，
                 * 这时候文字兜底再点一下，落点就是刚出现的首页。
                 * 瞬启定义了同样的接口却没接线，实测会连点两次。
                 */
                now - lastRuleHitAt > TEXT_YIELD_AFTER_RULE_MS &&
                // 2026-11-19：同样等过会话开头这 600ms，别在广告壳还没准备好时白点一下
                now - sessionStart >= MIN_SPLASH_ACTION_AGE_MS &&
                /* 用户手指还在屏幕上 —— 此刻界面变化是他在操作，不是广告在弹 */
                lastUserInputAt == 0L &&
                fallbackRule.actionCount < MAX_FIRE_PER_SESSION &&
                fallbackRule.blockedUntil <= now &&
                // 看图看视频的界面里不该有「跳过」按钮, 但以防万一别在这儿动手
                !isMediaViewerScreen(snap) &&
                /*
                 * 内容页 / 消息页 / 看图页，以及应用主界面，一律不许按文字猜。
                 *
                 * 这一层是「规则库没适配时的兜底」，覆盖的面比选择器规则宽得多，
                 * 所以闸门必须比规则更严：内容页上出现「跳过」两个字（评论区、文章标题、
                 * 设置项）的几率远高于开屏。主界面只在有整屏 WebView 广告模板或
                 * 可见广告容器时才放行（天猫精灵的开屏就挂在 HomeActivity 上）。
                 */
                !looksLikeAppContentPage(snap, actCtx) &&
                !looksLikePhotoViewer(snap) &&
                // 支付 / 收银台 / 转账页一律不许按文字猜（2026-11-23 微信付款误触）
                !looksLikePaymentScreen(snap, actCtx) &&
                (!isMainScreenAct(actCtx) || isWebViewSplashAd(snap) ||
                    hasFullscreenAdContainer(snap)) &&
                /*
                 * 列表页 / 编辑页不是开屏。
                 *
                 * 开屏广告是「一张全屏图 + 一个跳过」，不会有滚动列表，也不会有输入框；
                 * 而信息流、动态页、发帖页一定至少有一个。
                 * 2026-11-08 实测：酷安「我的动态」页被通用兜底当成开屏处理，
                 * 点了一下直接打开了别的页面（用户："没有全屏广告，但还是自动打开了页面"）。
                 *
                 * 例外：广告容器 + 树里读得到跳过按钮时放行（百度网盘那种
                 * fl_ad_container 盖在首页上的形态，首页本身带 RecyclerView）。
                 */
                (
                    !hasScrollableNode(snap) ||
                        (hasFullscreenAdContainer(snap) && hasReadableSkipButton(snap))
                    ) &&
                !hasEditableNode(snap)
            ) {
                val textHit = findSplashSkip(snap, sessionAge)
                /*
                 * 自绘按钮兜底（2026-11-14 用户定义）：
                 * 「该应用有开屏广告，但没有规则或者规则无效，就兜底尝试跳过，
                 *   识别该按钮位置，就像搜书大师那样」。
                 *
                 * !acted 保证规则没命中；hasSplashAdEvidence 保证这一屏真的是广告；
                 * textHit == null 保证不是「明明有文字按钮却去点无标识节点」；
                 * unlabeledFallbackDone 保证一次会话只试一次。
                 * 上面那整串闸门（非内容页/看图/列表/编辑页、用户没碰屏、
                 * 落地热区、冷却、让位、次数上限）对两者同时生效。
                 */
                val selfDrawnHit = if (textHit == null && !unlabeledFallbackDone && hasSplashAdEvidence(snap)) {
                    findUnlabeledSkipWidget(snap)
                } else null
                val hit = textHit ?: selfDrawnHit
                if (hit != null) {
                    /*
                     * 跳过按钮压在下半屏的「跳转至详情页 / 向上滑动」热区上时不许点。
                     *
                     * 自绘品牌广告常把整块底部做成点击热区，跳过按钮的包围盒跟它重叠；
                     * 按坐标点的结果就是打开广告落地页（用户反馈里的「跳到京东」）。
                     */
                    if (isSplashLandingHotZone(snap, hit.sy)) {
                        if (debugDump) {
                            RunLog.i("TEXT hotzone pkg=$pkg text=${hit.text} sy=${hit.sy} 落在落地热区, 不点"
                            )
                        }
                    } else {
                        RunLog.i("TEXT splash pkg=$pkg selfDrawn=${selfDrawnHit != null} " +
                                "text=${hit.text} desc=${hit.desc} id=${hit.vid} " +
                                "sx=${hit.sx} sy=${hit.sy} n=${fallbackRule.actionCount}"
                        )
                        // 复用同一个 Rule 实例, 计数才不会归零
                        fallbackRule.pkg = pkg
                        if (execute(fallbackRule, snap, hit) == ActionDispatch.ACCEPTED) {
                            if (selfDrawnHit != null) unlabeledFallbackDone = true
                            lastFallbackAt = lastTextHitAt
                            // 让索引共享文字兜底的成功派发时间，避免下一轮补点。
                            lastIndexSkipAt = lastTextHitAt
                        }
                    }
                }
            }
            */

            /*
             * 角落探测（盲点）已整条路径停用 —— 2026-11-08 用户明确「我不要盲点」。
             *
             * 它不看任何语义，只挨个角落轻点：酷安私信列表、回复评论、相册看图、
             * 相机取景框都被它点过，一天能攒几十条误触记录。
             *
             * 取而代之的是上面那批「专属位置规则」：B站 / 百度网盘 / 中国电信 /
             * 携程 / 测测 的跳过按钮位置写在 rules_brand.json 里（每家可有多条位移备选），
             * 只打这个应用自己的位置，且用户碰过屏幕、或不是刚启动那一屏就一下都不点。
             */

            /*
             * 场景识别（**只用于录制归类**，不再自动记录）。
             *
             * 2026-11-11 取消了自动学习：用户没点「开始录制」时，任何点击都不写候选。
             * 这里保留检测，是因为录制时仍需要一个场景类型 —— 认出开屏就归 splash，
             * 认不出按弹窗（弹窗类不受启动窗口限制，不会变成死规则）。
             * 换句话说：引擎只负责「这一屏像什么」，不再负责「要不要记住这一下」。
             */
            val scene = if (!acted && settings.captureEnabled && !sessionActionDone &&
                now - sessionStart < LEARN_WINDOW_MS && !isLauncher(pkg)
            ) detectLearnScene(snap)?.takeIf {
                settings.isTypeEnabled(pkg, it) && !alreadyCovered(pkg, it)
            } else null
            if (scene != null) {
                if (armedSceneType != scene) {
                    RunLog.i("LEARN arm pkg=$pkg scene=$scene")
                }
                armedAt = now
                armedSceneType = scene
            } else if (acted || armedAt != 0L) {
                armedAt = 0L
                armedSceneType = ""
            }

            /*
             * 主界面早停 —— 这一轮省电最直接的一条。
             *
             * 大部分应用打开后根本没有开屏广告, 或者几百毫秒就播完了; 而原来的实现
             * 不管有没有广告, 都会把整个扫描窗口 (默认 15 秒) 扫满, 每 700ms 抓一次整棵树。
             * 一个只值 2 秒的启动, 却要按 15 秒付电费 —— 一天开几十次应用就是几十万次无用的
             * 节点读取, 这正是"一上午耗电 13.6%"的来源。
             *
             * 这里在 2~6 秒之间做一次判定: 界面明显已经是应用主界面 (节点多、没有全屏广告容器、
             * 也没有跳过语义的节点) 就停手。判定只做一次, 成本是两三次遍历。
             * 万一是"先出主页、过一会儿才弹开屏"的 App, 那次弹窗会走 TYPE_WINDOWS_CHANGED,
             * 新窗口把扫描重新拉起来 (见下面 restart 分支)。
             */
            if (!splashDone) {
                if (acted) {
                    // 有动作 → 还在广告里, 撤销之前可能已经做出的"主界面"判断
                    homeDetected = false
                } else if (!homeDetected && sessionAge in HOME_CHECK_FROM_MS..HOME_CHECK_TO_MS &&
                    looksLikeAppHome(snap)
                ) {
                    homeDetected = true
                    /*
                     * 顺手把「见过开屏」的标记清掉。
                     *
                     * 这个标记原本只用来调节扫描节奏, 但它同时也是「早停之后要不要恢复扫描」
                     * 的依据 —— 不清掉的话, 早停的下一拍就会因为「旧标记还在」立刻重启扫描
                     * (实测 B 站刚判定主界面, 同一毫秒就又抓了一棵 671ms 的树), 早停等于白停。
                     * 只有下一次扫描真的又看到开屏特征, 才会重新置位、重新救回来。
                     */
                    splashSceneSeen = false
                    /*
                     * 例外一：树里已经有全屏广告容器时，别停定时器。
                     *
                     * 百度网盘的广告是「往现有窗口里加一层 fl_ad_container View」，
                     * 盖在 MainActivity 首页上（所以这里会判成主界面）。它既不换 Activity，
                     * 也不发 TYPE_WINDOWS_CHANGED，只有内容变化 —— 而开屏窗口内的内容变化
                     * 被上面那条 early return 全忽略了。定时器一停，广告从出现到消失
                     * 一次都不会被扫到，用户看到的就是「广告每次都有，牛跳跳一动不动」。
                     *
                     * 【2026-11-24 撤掉「晚到浮层」观察期，用户定板】
                     *
                     * 原来这里会给一个 4.5 秒 / 1.2 秒一拍的「低频观察期」，理由写的是
                     * 「百度地图 1.5 秒已是首页、2.5 秒广告浮层才出现」。
                     * 用户纠正：百度地图并没有晚到的浮层，它是**两种开屏素材** ——
                     * 一种反无障碍节点（抓不到，任何方案都没用），另一种正常可跳。
                     * 所谓「2.5 秒才出现」是把抓不到的那种误当成「还没出现」，
                     * 于是拿一个无效观察期去兜，纯属无用功。
                     *
                     * 代价也确实存在：中国移动这类广告出现稍晚的应用，会在 1.6 秒左右
                     * 被判成主界面、降频到 1.2 秒一拍，跳过因此慢一拍。
                     *
                     * 现在恢复成「判到主界面就停表」：真出现新东西会抛窗口事件，
                     * startSplashScan 会重新起表，不需要靠低频空转去赌。
                     */
                    if (!hasFullscreenAdContainer(snap)) {
                        stopSplashScan()
                        RunLog.i("HOME pkg=$pkg age=${sessionAge}ms 已是应用主界面, 停止开屏扫描 (省下" +
                                "${((scanWindowMs - sessionAge) / 1000).coerceAtLeast(0)}秒空转)"
                        )
                    } else {
                        /*
                         * 树上已经有全屏广告容器 —— 广告已经在屏幕上了，只是跳过按钮还没读到，
                         * 绝不能停表（百度网盘那种往现有窗口里加 View 的素材）。
                         */
                        RunLog.i("HOME-KEEP pkg=$pkg age=${sessionAge}ms 树上已有广告容器, 继续按开屏节奏扫"
                        )
                    }
                }
            }
            // 早停之后又冒出开屏 (先主页后弹广告): 新窗口把它救回来
            if (!hasNativeRules(pkg) && appEnabled && homeDetected && splashSceneSeen && splashScan == null && !splashDone &&
                sessionAge < splashWindowMs
            ) {
                homeDetected = false
                startSplashScan()
                RunLog.i("HOME restart pkg=$pkg 又出现开屏特征, 恢复扫描")
            }

            // 空转计数: 一直没东西可跳就逐步放慢扫描频率, 有命中立刻恢复灵敏
            if (acted || matchedAny) idleScans = 0
            else if (idleScans < 12) idleScans++
            /*
             * 「再确认一次」补扫。
             *
             * 夸克会员收银台那个 WebView 的虚拟节点在应用侧**时有时无**：
             * 同一时刻连抓三次，一次 202 节点（能看到「小说会员收银台」）、
             * 两次只剩壳（130 节点，连 WebView 都没有）。规则命中全看抓到哪一棵。
             *
             * 所以只要「本应用装了阅读页规则」且这一轮一无所获，就 400ms 后再扫，
             * 最多三次。只在有这类规则的应用上发生，普通应用不受影响。
             */
            if (!acted && !matchedAny && hasInappBrandRule(pkg) && swipeRetry < 3) {
                swipeRetry++
                val ownerSession = sessionStart
                handler.postDelayed({
                    if (sessionPkg == pkg && sessionStart == ownerSession)
                        requestScan(true, null, false, allowLegacy = true)
                }, 400L)
            }
            if (profiling) {
                val t2 = java.lang.System.nanoTime()
                RunLog.i("PROF pkg=$pkg capture=${(t1 - t0) / 1_000_000}ms " +
                        "match=${(t2 - t1) / 1_000_000}ms total=${(t2 - t0) / 1_000_000}ms " +
                        "nodes=${visibleNodeCount(snap)}"
                )
            }
        } finally {
            // 已到期任务本轮已获重匹配机会；查空也必须结束该次命中计时，下一次命中重新延迟。
            for ((state, pending) in dueThisPass) {
                if (state in queriedActionDelays && pendingActionDelays[state] === pending)
                    pendingActionDelays.remove(state)
            }
            recheckingActionDelay = previousRecheckingDelay
            running = false
            // 本轮进行中被折叠的请求，在这里补一次（见 run 开头的单飞说明）。
            // 延后 100ms 是让这一波连续窗口事件先落齐，只补最新一轮、不排长队。
            if (rerunPending) {
                rerunPending = false
                requestScan(false, null, false)
            }
        }
    }

    /**
     * 全屏寻找开屏广告的「跳过 / Skip / 倒计时」按钮。
     *
     * 为什么不再限定「右上角」: 微博、豆瓣、百度网盘这类 App 每次开屏的广告样式都不一样,
     * 跳过按钮可能出现在左下、右下、甚至屏幕中间, 倒计时文案也从「跳过 5」变成「5s」。
     * 位置判断永远追不上, 所以改成按「语义」找 —— 文案 / 无障碍描述 / 控件 ID 里带
     * skip、跳过、关闭广告、倒计时, 位置只用来加分。
     *
     * 同时用两道闸门避免在信息流里乱点:
     *   1) 只在会话开始 20 秒内 (开屏窗口) 生效;
     *   2) 候选必须有明确的跳过语义, 纯位置猜测只允许「广告容器 + 极角落的小图」这种强场景。
     */
    /**
     * 这一屏**确实有开屏广告**的结构证据。
     *
     * 自绘按钮没有文字/id 可当证据，所以启用它的前提必须比文字兜底更硬：
     * 要么整屏就是广告容器，要么树里有广告标识，要么是强开屏场景。
     * 单纯「有个全屏 FrameLayout」不算 —— 每个应用都有根节点。
     */
    private fun hasSplashAdEvidence(snap: NodeSnap): Boolean =
        hasFullscreenAdContainer(snap) || hasAdLabel(snap) || isSplashSceneStrong(snap)

    /** 屏幕四角区域（跳过按钮几乎只出现在这里） */
    private fun inCorner(sx: Float, sy: Float): Boolean =
        (sx < 0.22f || sx > 0.78f) && (sy < 0.20f || sy > 0.80f)

    /**
     * 自绘跳过按钮：树里真实存在、但没有任何文字/id 的角落小节点。
     *
     * 2026-11-14 搜书大师实测：订阅 `0:2:0` 用结构上下文命中的是
     * `android.view.View @Rect(56,2800-196,2940)`（左下角白色圆形「跳过」），
     * text/desc/id 全空。这类按钮「认得到在哪」，只是认不到叫什么 ——
     * 按它自己的 rect 点即可，不需要猜屏幕百分比。
     *
     * 与已停用的「角落盲点」区别：盲点是挨个角落轻点，没有节点证据；
     * 这里必须先遍历到符合条件的真实节点，找不到就返回 null，一下都不点。
     */
    private fun findUnlabeledSkipWidget(snap: NodeSnap): NodeSnap? {
        /*
         * 【2026-11-25 对齐李跳跳：只看根的直接子节点】
         * 自绘按钮兜底只扫根（事件源）的直接子节点，不做整树遍历 ——
         * 整树遍历会扫到信息流 / 搜索历史里的深层小控件，误触代价高。
         * 李跳跳 `source.getChild(i)` 就是这一层。
         */
        val maxArea = sceneW.toLong() * sceneH / 20
        var best: NodeSnap? = null
        var bestScore = Long.MAX_VALUE
        for (n in snap.children) {
            val b = n.bounds
            val area = b.width().toLong() * b.height().toLong()
            val unlabeled = n.text?.trim().orEmpty().isEmpty() &&
                n.desc?.trim().orEmpty().isEmpty() && n.vid == null
            if (unlabeled && n.visibleToUser && n.childCount == 0 &&
                area in 1600..maxArea &&                 // ≥40×40，排除装饰性小点
                (n.clickable || n.selfOrClickableAncestor(2) != null) &&
                inCorner(n.sx, n.sy) &&
                !isSplashLandingHotZone(snap, n.sy)
            ) {
                // 越靠角落、面积越接近典型跳过按钮越优先
                val corner = minOf(n.sx, 1f - n.sx) + minOf(n.sy, 1f - n.sy)
                val score = (corner * 1000).toLong() +
                    kotlin.math.abs(area - 20000L) / 100
                if (score < bestScore) {
                    bestScore = score
                    best = n
                }
            }
        }
        return best
    }

    // .44 严格浅查兼容实现仅留作历史参考；运行入口已由原生全局开屏候选替代。
    private fun globalSplashEligible(pkg: String, now: Long): Boolean =
        splashEventScan == pkg && sessionPkg == pkg && lastForegroundPkg == pkg &&
            sessionStart > 0L && now - sessionStart in 0 until fallbackWindowMs &&
            globalSplashBudget.available && !splashDone && !sessionActionDone && lastUserInputAt == 0L &&
            !splashRuleWaiting && !fallbackReadUnavailable && incompleteLiveRules.isEmpty() &&
            pendingAction == null && pendingActionDelays.isEmpty() && !settings.captureEnabled &&
            pkg != CAIYUN_PACKAGE && !isMiniProgramAct(currentActivity.orEmpty()) && !isSearchActivity(currentActivity) &&
            !settings.isWhitelisted(pkg) && settings.canUseBrandFallback(pkg)

    private fun Rect.splashBox() = GlobalSplashPolicy.Box(left, top, right, bottom)

    private data class SplashWindowGeometry(
        val hostWindowId: Int,
        val host: GlobalSplashPolicy.Box,
        val target: GlobalSplashPolicy.Box,
    )

    // 直接复用系统窗口列表。独立广告窗、弹窗不能把自己的面积当成宿主面积。
    private fun splashWindowGeometry(pkg: String, windowId: Int,
        windows: List<android.view.accessibility.AccessibilityWindowInfo>, rootSnap: RootSnap? = null): SplashWindowGeometry? {
        val target = windows.firstOrNull { it.id == windowId } ?: return null
        val display = if (android.os.Build.VERSION.SDK_INT >= 30) target.displayId else android.view.Display.DEFAULT_DISPLAY
        fun sameDisplay(w: android.view.accessibility.AccessibilityWindowInfo) =
            android.os.Build.VERSION.SDK_INT < 30 || w.displayId == display
        if (windowPkgOf(target, rootSnap) != pkg ||
            (android.os.Build.VERSION.SDK_INT >= 26 && target.isInPictureInPictureMode)) return null
        val targetBox = Rect().also(target::getBoundsInScreen).splashBox()
        if (targetBox.area == 0L) return null
        val parent = target.parent?.takeIf { sameDisplay(it) && windowPkgOf(it) == pkg }
        val siblings = windows.asSequence().filter {
            it.id != windowId && it.layer < target.layer && sameDisplay(it) &&
                it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION
        }
        val hostWindow = (sequenceOf(parent).filterNotNull() + siblings).mapNotNull { w ->
            val box = Rect().also(w::getBoundsInScreen).splashBox()
            if (box.intersects(targetBox) && windowPkgOf(w) == pkg) w.id to box else null
        }.maxByOrNull { it.second.area }
        val (hostId, host) = hostWindow ?: (windowId to targetBox).takeIf {
            target.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION
        } ?: return null
        return SplashWindowGeometry(hostId, host, targetBox)
    }

    private fun globalSplashScope(root: NodeSnap, geometry: SplashWindowGeometry): NodeSnap? {
        if (!root.visibleToUser || !root.childrenComplete) return null
        fun coversHost(n: NodeSnap): Boolean = n.visibleToUser && geometry.host.coverage(n.bounds.splashBox()) >= 0.70
        return GlobalSplashPolicy.shallowScope(root, root.children,
            isLayer = { it.visibleToUser && GlobalSplashPolicy.permitsAdLayer(geometry.host, it.bounds.splashBox(), it.vid) },
            isBadge = { it.visibleToUser && !it.clickable && GlobalSplashPolicy.isAdBadge(it.text, it.desc) },
            coversScreen = ::coversHost)
    }

    private fun visibleBrandNodes(root: NodeSnap): List<NodeSnap> {
        val nodes = ArrayList<NodeSnap>()
        fun walk(node: NodeSnap) {
            if (!node.visibleToUser) return
            nodes.add(node)
            node.children.forEach(::walk)
        }
        walk(root)
        return nodes
    }

    private fun brandSplashScope(root: NodeSnap, geometry: SplashWindowGeometry): NodeSnap? {
        val nodes = visibleBrandNodes(root)
        val layers = nodes.filter { GlobalSplashPolicy.permitsAdLayer(geometry.host, it.bounds.splashBox(), it.vid) }
        // Multiple independent ad domains stay ambiguous; nested wrappers of one domain are not independent.
        val domains = layers.filter { layer -> generateSequence(layer.parent) { it.parent }.none { it in layers } }
        if (domains.size > 1) return null
        globalSplashScope(root, geometry)?.let { return it }
        if (geometry.host.coverage(root.bounds.splashBox()) < 0.70 ||
            nodes.any { !it.childrenComplete }) return null
        // An ordinary full-screen layout or a skip label alone is not advertising evidence.
        return root.takeIf { nodes.any { node ->
            (!node.clickable && GlobalSplashPolicy.isAdBadge(node.text, node.desc)) ||
                GlobalSplashPolicy.isAdLandingCopy(node.text, node.desc) ||
                GlobalSplashPolicy.permitsAdLayer(geometry.host, node.bounds.splashBox(), node.vid)
        } }
    }

    private fun brandTargetEvidence(node: NodeSnap, labels: Set<String>): GlobalSplashPolicy.Evidence? {
        val own = GlobalSplashPolicy.evidence(node.text, node.desc, node.vid, labels)
        if (node.childCount == 0) return own
        val children = visibleBrandNodes(node)
        if (children.any { !it.childrenComplete || isInputNode(it) } ||
            !GlobalSplashPolicy.isDismissalCapsule(children.map { it.text to it.desc }, labels)) return null
        return GlobalSplashPolicy.Evidence.TEXT
    }

    private fun brandSplashHit(snap: NodeSnap, scope: NodeSnap, geometry: SplashWindowGeometry,
        labels: Set<String>): GlobalSplashPolicy.Hit<NodeSnap>? {
        val domain = visibleBrandNodes(scope)
        if (domain.size > GlobalSplashPolicy.MAX_READ_NODES || domain.any { !it.childrenComplete }) {
            return globalSplashHit(snap, scope, geometry, labels)
        }
        val candidates = domain.filter { node ->
            node !== scope && node.enabled && node.clickable && node.childrenComplete &&
                scope.bounds.contains(node.bounds) && globalSplashTargetBounds(node.bounds, geometry) &&
                !isInputNode(node) && !isSplashLandingHotZone(snap, geometry.host.verticalFraction(node.bounds.splashBox())) &&
                brandTargetEvidence(node, labels)?.let { it != GlobalSplashPolicy.Evidence.UNLABELED } == true
        }
        // Parent and child can expose the same dismissal control. Prefer its deepest clickable node.
        val deepest = candidates.filter { parent -> candidates.none { child ->
            child !== parent && generateSequence(child.parent) { it.parent }.any { it === parent }
        } }
        if (deepest.isNotEmpty()) return GlobalSplashPolicy.select(deepest) { brandTargetEvidence(it, labels) }
        // No semantic target: retain the existing strict, shallow drawn-button policy unchanged.
        return globalSplashHit(snap, scope, geometry, labels)
    }

    private fun tryNetdiskSplashId(rootSnap: RootSnap, geometry: SplashWindowGeometry): Boolean {
        val pkg = NetdiskSplashTarget.PACKAGE
        val root = rootSnap.node
        val windowId = root.windowId
        val now = System.currentTimeMillis()
        if (netdiskIndexProbed || pendingAction != null || !screenActionCurrent() || !globalSplashEligible(pkg, now) ||
            !NetdiskSplashTarget.isMainPage(currentActivityPkg, currentActivity) || SkipType.SPLASH.key !in activeTypes ||
            settings.isRuleDisabled(pkg, netdiskSplashRule.id) || rootSnap.pkg != pkg ||
            rootSnap.windowRootId != windowId || geometry.hostWindowId != windowId ||
            rootSnap.windows.none { it.id == windowId && (it.isActive || it.isFocused) }) return false
        netdiskIndexProbed = true
        val read = readNodeWithTimeout("netdisk-splash-id", INDEX_SKIP_TIMEOUT_MS, DiagnosticWork.INDEX_QUERY_SUBMITTED) {
            fun owned(info: AccessibilityNodeInfo) = info.windowId == windowId && info.packageName?.toString() == pkg
            // 只查精确 ID；查不到不复制树，也不把正常规则截掉。
            val node = root.findAccessibilityNodeInfosByViewId(NetdiskSplashTarget.VIEW_ID)?.singleOrNull()
                ?: return@readNodeWithTimeout "no_unique_id" to null
            if (!owned(node) || !NetdiskSplashTarget.matchesLabel(node.viewIdResourceName,
                    node.text?.toString(), node.contentDescription?.toString()) || node.childCount != 0 ||
                !node.isVisibleToUser || !node.isEnabled || !node.isClickable || node.isEditable || node.isScrollable ||
                !node.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)) {
                return@readNodeWithTimeout "not_actionable" to null
            }
            val leaf = TreeSnapshot.captureSplashIndexLeaf(node, screenW, screenH)
            if (!globalSplashTargetBounds(leaf.bounds, geometry) || isInputNode(leaf)) {
                return@readNodeWithTimeout "bounds_or_input" to null
            }
            val snap = TreeSnapshot.captureSplashScope(root, pkg, windowId, screenW, screenH) { globalSplashScope(it, geometry) }
                ?: return@readNodeWithTimeout "scope_unavailable" to null
            val scope = globalSplashScope(snap, geometry)?.takeIf { it.childrenComplete }
                ?: return@readNodeWithTimeout "no_ad_scope" to null
            val scopeInfo = scope.info ?: return@readNodeWithTimeout "no_ad_scope" to null
            if (!scope.bounds.contains(leaf.bounds) || globalSplashProtected(snap, scope, pkg) ||
                isSplashLandingHotZone(snap, geometry.host.verticalFraction(leaf.bounds.splashBox())) ||
                !NetdiskSplashTarget.belongsToScope(node, scopeInfo, { it.parent }) {
                    owned(it) && it.isVisibleToUser && !it.isEditable && !it.isScrollable
                }) return@readNodeWithTimeout "unsafe_scope" to null
            "candidate" to (snap to leaf)
        }
        if (RunLog.isEnabled()) RunLog.event("query.netdisk_splash_id", "pkg" to pkg,
            "windowId" to windowId, "result" to (read?.first ?: "read_unavailable"))
        val (snap, leaf) = read?.second ?: return false
        if (!globalSplashEligible(pkg, System.currentTimeMillis())) return false
        return execute(netdiskSplashRule, snap, leaf, descTag = "网盘开屏控件 ID vilon_close_text",
            matchedWindowId = windowId, splashGeometry = geometry) == ActionDispatch.ACCEPTED
    }

    private fun tryGlobalSplash(root: AccessibilityNodeInfo, pkg: String,
        geometry: SplashWindowGeometry?, existing: NodeSnap? = null) {
        if (!screenActionCurrent() || !globalSplashEligible(pkg, System.currentTimeMillis())) return
        val windowId = root.windowId
        fun note(result: String, bounds: Rect? = null) {
            if (RunLog.isEnabled()) RunLog.sampleEvent("global-splash:$pkg:$result", 1_000L,
                "splash.fallback", "pkg" to pkg, "result" to result, "windowId" to windowId,
                "bounds" to bounds?.toShortString())
        }
        if (geometry == null) { note("window_unavailable"); return }
        // 只给已确认窗口的浅查扣额；转场取不到根或窗口时等下一次真实事件。
        if (!globalSplashBudget.takeProbe()) return
        val labels = settings.customSplashLabels()
        val snap = existing?.takeIf { it.info?.windowId == windowId }
            ?: readNodeWithTimeout("brand-splash-domain", diagnostic = DiagnosticWork.SNAPSHOT_SUBMITTED) {
                TreeSnapshot.captureBrandSplashScope(root, pkg, windowId, screenW, screenH,
                    adScope = { globalSplashScope(it, geometry) },
                    shallowAccepted = { shallow, scope -> globalSplashHit(shallow, scope, geometry, labels) != null })
            }
        if (snap == null) { note("scope_unavailable"); return }
        val scope = brandSplashScope(snap, geometry)
        if (scope == null || !scope.childrenComplete) { note("no_ad_scope"); return }
        val safetyRoot = if (scope !== snap) scope else snap
        if (globalSplashProtected(safetyRoot, scope, pkg)) { note("protected_page"); return }
        val hit = brandSplashHit(snap, scope, geometry, labels)
        if (hit == null) { note("no_unique_button"); return }
        if (!globalSplashTargetBounds(hit.node.bounds, geometry)) return
        val center = hit.evidence == GlobalSplashPolicy.Evidence.UNLABELED
        val act = currentActivity.takeIf { currentActivityPkg == pkg }
        if (center && (GlobalSplashPolicy.isCenterTapRestrictedPackage(pkg) ||
                com.sheepskip.app.SkipService.isFinancialHost(pkg) ||
                com.sheepskip.app.SkipService.paymentPage(pkg, act, service.packageName) !=
                    com.sheepskip.app.SkipService.PaymentPage.ORDINARY ||
                !permitsGlobalSplashCenter(snap, scope, hit.node))) {
            if (GlobalSplashPolicy.isAdLayer(scope.vid)) note("unlabeled_region", hit.node.bounds)
            return
        }
        if (hit.node.info?.windowId != windowId || !globalSplashBudget.takeAction()) return
        val (result, description) = when (hit.evidence) {
            GlobalSplashPolicy.Evidence.TEXT -> "text" to "开屏跳过文案"
            GlobalSplashPolicy.Evidence.VIEW_ID -> "view_id" to "开屏控件 ID"
            GlobalSplashPolicy.Evidence.UNLABELED -> "bounds_center" to "自绘开屏按钮中心"
        }
        note(result, hit.node.bounds.takeIf { center })
        val rule = if (center) globalSplashCenterRule else globalSplashRule
        if (execute(rule, snap, hit.node, matchedWindowId = windowId,
                descTag = description, splashGeometry = geometry) == ActionDispatch.ACCEPTED && !center) {
            lastFallbackAt = lastTextHitAt
            lastIndexSkipAt = lastTextHitAt
        }
    }

    private fun globalSplashProtected(snap: NodeSnap, scope: NodeSnap, pkg: String): Boolean {
        val act = currentActivity.takeIf { currentActivityPkg == pkg }.orEmpty()
        fun protectedLabel(node: NodeSnap) = node.visibleToUser &&
            GlobalSplashPolicy.isProtectedLabel(node.text, node.desc)
        return visibleBrandNodes(snap).any(::protectedLabel) ||
            looksLikeSetupFlow(snap) || looksLikeSearchPage(snap, act) || searchPageActive() ||
            looksLikeAppContentPage(snap, act) || looksLikePaymentScreen(snap, act) ||
            looksLikePhotoViewer(snap) || isMediaViewerScreen(snap) ||
            hasEditableNode(snap) || hasScrollableNode(scope)
    }

    private fun globalSplashHit(snap: NodeSnap, scope: NodeSnap, geometry: SplashWindowGeometry,
        customLabels: Set<String>): GlobalSplashPolicy.Hit<NodeSnap>? = GlobalSplashPolicy.select(scope.children) { node ->
        val bounds = node.bounds
        if (!node.visibleToUser || !node.enabled || !node.clickable || node.childCount != 0 ||
            !scope.bounds.contains(bounds) || !globalSplashTargetBounds(bounds, geometry) || isInputNode(node) ||
            isSplashLandingHotZone(snap, geometry.host.verticalFraction(bounds.splashBox()))) null
        else GlobalSplashPolicy.evidence(node.text, node.desc, node.vid, customLabels)
    }

    private fun permitsGlobalSplashCenter(snap: NodeSnap, scope: NodeSnap, target: NodeSnap): Boolean {
        if (snap.clickable || snap.longClickable || scope.clickable || scope.longClickable || target.longClickable) return false
        val neighbors = scope.children.asSequence().filter { it !== target && it.visibleToUser }
        val countdowns = neighbors.filter {
            !it.clickable && !it.longClickable && it.childCount == 0 && scope.bounds.contains(it.bounds) &&
                GlobalSplashPolicy.isCountdown(it.text, it.desc)
        }
        // 同层或根层上有其它可交互区域叠住中心，就不能用手势。
        val rootSiblings = if (scope === snap) emptySequence() else
            snap.children.asSequence().filter { it !== scope && it.visibleToUser }
        val competing = (neighbors + rootSiblings).filter {
            (it.clickable || it.longClickable || it.childCount > 0) && it.enabled
        }
        return GlobalSplashPolicy.permitsCenterTap(scope.vid, target.className, target.bounds.splashBox(),
            countdowns.map { it.bounds.splashBox() }, competing.map { it.bounds.splashBox() })
    }

    private fun refreshGlobalSplashCenter(snap: NodeSnap, hit: NodeSnap, pkg: String, windowId: Int,
        geometry: SplashWindowGeometry, labels: Set<String>): Rect? {
        val root = snap.info ?: return null
        if (!root.refresh()) return null
        val fresh = TreeSnapshot.captureSplashScope(root, pkg, windowId, screenW, screenH) {
            globalSplashScope(it, geometry)
        } ?: return null
        val scope = globalSplashScope(fresh, geometry)?.takeIf { it.childrenComplete } ?: return null
        if (globalSplashProtected(fresh, scope, pkg)) return null
        val live = globalSplashHit(fresh, scope, geometry, labels) ?: return null
        if (live.evidence != GlobalSplashPolicy.Evidence.UNLABELED || live.node.info != hit.info ||
            live.node.bounds != hit.bounds || live.node.className != hit.className ||
            !permitsGlobalSplashCenter(fresh, scope, live.node)) return null
        return live.node.bounds
    }

    private fun globalSplashTargetBounds(bounds: Rect, geometry: SplashWindowGeometry): Boolean {
        val box = bounds.splashBox()
        return geometry.target.contains(box) && geometry.host.isSmallCornerTarget(box)
    }

    private fun findSplashSkip(snap: NodeSnap, sessionAge: Long): NodeSnap? {
        if (sessionAge > splashWindowMs) return null
        val strongScene = isSplashSceneStrong(snap)
        val thinScene = visibleNodeCount(snap) <= 30
        /*
         * 见到「强开屏场景」或「几乎空白的启动画面」, 就把本会话标记成"确实有开屏",
         * 扫描节奏随即升到 400ms (见 nextSplashDelay)。
         *
         * 空白启动画面要等 800ms 之后才算数 —— 刚点开图标的头几百毫秒本来就是白屏,
         * 那不是广告, 拿它当证据会让每个应用都变成"有广告"。
         */
        if (strongScene || (thinScene && sessionAge > 800)) splashSceneSeen = true
        // 全屏广告容器: 它的子树里的是广告自己的按钮, 子树外却被它盖住的都是底下的主界面
        val adRoots = fullscreenAdRoots(snap)
        var best: NodeSnap? = null
        var bestScore = 0
        // 【2026-11-25 对齐李跳跳】文字兜底也只扫根的直接子节点（深度 1）。
        for (n in snap.children) {
            val fp = targetFingerprint(n)
            val bad = fp != null && badTargets.contains(fp)
            // 被全屏广告盖住、又不属于广告自己的节点, 不能点 (那是底下的首页工具栏)
            val covered = adRoots.any { ad -> ad !== n && !isSelfOrDescendant(n, ad) && contains(ad.bounds, n.bounds) }
            if (!bad && !covered) {
                val s = splashCandidateScore(n)
                if (s > bestScore) {
                    bestScore = s
                    best = n
                }
            }
        }
        val found = best
        /*
         * 「跳过」按钮必须待在**角落**。
         *
         * 2026-11-16 用户反馈「牛跳跳在一些界面也会显示跳过，比如列表页」——
         * 实测是 GKD 的触发记录列表里出现了「跳过」字样，文字兜底按分数（≥45）直接放行，
         * 于是在一个内容列表页上点了「跳过」。
         *
         * 开屏的跳过角标业界惯例都在四个角落：彩云天气在右上 (1289,146)，
         * 搜书大师在左下 (126,2870)，百度地图/贴吧也在右上 —— 都在角落。
         * 列表正文中间出现的「跳过」不是开屏角标。
         *
         * 宁可漏跳，不可误跳：这里只管文字兜底，规则库命中的正常跳过不受影响。
         */
        if (found == null) return null
        if (!isCornerSkip(found)) {
            RunLog.i("TEXT-SKIP 放弃: 命中节点不在角落 @${found.bounds} " +
                    "text=${found.text} id=${found.vid} score=$bestScore"
            )
            return null
        }
        // 强语义候选 (跳过文案 / skip 类 ID) 直接可用
        if (bestScore >= 45) return found
        // 倒计时数字: 需要场景佐证, 否则容易点到信息流里的阅读量
        if (bestScore >= 30 && (strongScene || thinScene)) return found
        return null
    }

    /**
     * 节点中心是否落在屏幕的四个角落区之一。
     *
     * 角区定义：横向靠左 1/3 或靠右 2/3，纵向在上 1/3 或下 1/4。
     */
    private fun isCornerSkip(n: NodeSnap): Boolean {
        val b = n.bounds
        if (b.width() <= 0 || b.height() <= 0) return false
        val cx = b.centerX() - sceneLeft
        val cy = b.centerY() - sceneTop
        val w = sceneW.toFloat()
        val h = sceneH.toFloat()
        if (w <= 0f || h <= 0f) return false
        val right = cx > w * 2f / 3f
        val left = cx < w / 3f
        val top = cy < h / 3f
        val bottom = cy > h * 3f / 4f
        return (right && top) || (left && top) || (right && bottom) || (left && bottom)
    }

    /**
     * 这个界面是不是应用自己的主界面 —— 也就是「开屏已经过去了」。
     *
     * 判据刻意保守到"宁可漏判", 因为判错的代价是漏跳一次广告:
     *   1) 可见节点要够多 —— 主界面一定有一堆卡片、按钮、文字; 开屏广告通常只有几个节点;
     *   2) 屏幕上不能有「占屏 45% 以上且可点击」的容器 —— 那是开屏广告最典型的根节点;
     *   3) 不能还有带跳过语义的节点 —— 那说明广告还挂在那里。
     *
     * 三条都满足才停手。判错的情况 (先主页、后弹广告) 由 TYPE_WINDOWS_CHANGED 兜住。
     */
    private fun looksLikeAppHome(snap: NodeSnap): Boolean {
        if (visibleNodeCount(snap) < 90) return false
        if (fullscreenAdRoots(snap).isNotEmpty()) return false
        if (hasFullscreenSkipNode(snap)) return false
        return true
    }

    /** 全屏 (占屏 >= 45%) 且可点击的容器 —— 典型的开屏广告根节点 */
    private fun fullscreenAdRoots(snap: NodeSnap): List<NodeSnap> {
        val out = ArrayList<NodeSnap>(2)
        val screenArea = sceneW.toLong() * sceneH
        fun walk(n: NodeSnap) {
            val b = n.bounds
            val area = b.width().toLong() * b.height().toLong()
            /*
             * 必须过滤 visibleToUser。
             *
             * 开屏广告关掉之后，容器往往**还留在树上**（INVISIBLE / gone 只是标记，
             * 节点不一定会被移除）。少了这一条，`splashStillVisible()` 会在已经进入
             * 主界面的情况下继续返回 true —— 于是角落探测认为"广告还在"，
             * 一个点一个点接着盲点，最后点到主界面的按钮上
             * （2026-11-06 酷安实测：跳过之后多点一下，进了「通知中心」，
             * 因为右上角那个点正好压在铃铛上）。
             *
             * 另外，主界面的可点全屏根容器（信息流外层）面积也够 45%，
             * 不过滤就会把它当成广告容器。
             */
            if (n.clickable && n.visibleToUser && area >= screenArea * 45 / 100) out.add(n)
            for (c in n.children) walk(c)
        }
        walk(snap)
        return out
    }

    /**
     * 当前这棵树上有多少个节点的资源名等于 [vid]。
     *
     * 真正的开屏跳过按钮在一屏里是唯一的；同名出现多个，说明它是被打包器合并的
     * 通用控件（爱奇艺 `unused_res_a`），固化下来只会乱点。
     */
    private fun countSameVid(node: NodeSnap, vid: String): Int {
        var root: NodeSnap = node
        var guard = 0
        while (root.parent != null && guard < 80) {
            root = root.parent!!
            guard++
        }
        var n = 0
        fun walk(x: NodeSnap) {
            if (x.vid == vid) n++
            for (c in x.children) walk(c)
        }
        walk(root)
        return n
    }

    private fun isSelfOrDescendant(n: NodeSnap, ancestor: NodeSnap): Boolean {
        var cur: NodeSnap? = n
        var guard = 0
        while (cur != null && guard < 60) {
            if (cur === ancestor) return true
            cur = cur.parent
            guard++
        }
        return false
    }

    private fun contains(outer: Rect, inner: Rect): Boolean =
        outer.left <= inner.left && outer.top <= inner.top &&
            outer.right >= inner.right && outer.bottom >= inner.bottom

    /**
     * 语义打分。返回 0 表示不是跳过按钮。
     * 45 以上 = 有明确的跳过语义。
     */
    private fun splashCandidateScore(n: NodeSnap): Int {
        if (!n.visibleToUser) return 0
        val b = n.bounds
        if (b.width() <= 0 || b.height() <= 0) return 0
        if (b.right <= 0 || b.left >= screenW || b.bottom <= 0 || b.top >= screenH) return 0
        val area = b.width().toLong() * b.height().toLong()
        // 跳过按钮不会占掉四分之一屏
        if (area > sceneW.toLong() * sceneH / 4) return 0

        val t = n.text?.trim()
        val d = n.desc?.trim()
        val v = n.vid?.lowercase()
        val lt = t?.lowercase() ?: ""
        val ld = d?.lowercase() ?: ""
        // 点赞/评论/转发这类互动控件带数字, 极易被当成倒计时
        if (v != null && SOCIAL_ID_PATTERNS.any { v.contains(it) }) return 0

        var score = 0
        val skipWord = (t != null && (t.contains("跳过") || t.contains("跳過") ||
            t.contains("关闭广告") || t.contains("跳过广告") || t == "关闭")) ||
            (d != null && (d.contains("跳过") || d.contains("关闭广告")))
        if (skipWord) score += 60
        if (lt.contains("skip") || ld.contains("skip")) score += 55

        val vidSkip = v != null && (
            v.contains("skip") || v.contains("ad_skip") || v.contains("skip_btn") ||
                v.contains("close_ad") || v.contains("ad_close")
            )
        if (vidSkip) score += 45

        val vidCountdown = v != null && v.contains("count") &&
            (v.contains("down") || v.contains("time")) && !v.contains("download")
        // 倒计时数字: "5" / "5s" / "5 秒"
        val isCountdownNumber = t != null && t.length in 1..4 && t.all {
            it.isDigit() || it == 's' || it == 'S' || it == ' ' || it == '秒'
        } && t.any { it.isDigit() }
        if (isCountdownNumber && (vidCountdown || vidSkip)) score += 40
        if (isCountdownNumber && !vidCountdown && !vidSkip) return 0   // 纯数字无倒计时语义 -> 阅读量/点赞数

        if (score == 0) return 0
        // 文案里带「跳过」不等于它是按钮 —— 聊天记录、文章正文里出现「跳过」两个字太常见。
        // 要求它要么本身可点, 要么小到只有按钮那么大且贴在角落。
        /*
         * 品牌开屏的「跳过」常常既不可点、也不在角落。
         *
         * 携程、飞猪这类品牌广告把跳过做成底部居中的一个小胶囊 (文案写「跳过」/「跳过广告」),
         * 无障碍里它只是 TextView, 自身和祖先都不可点, 位置也不在四角 ——
         * 按原来的条件会被直接判成「不是按钮」，用户看到的就是「跳不掉」。
         * 只要它小到只可能是个按钮 (<= 1/20 屏), 又有明确的跳过语义, 就允许按坐标轻点:
         * 语义词本身就是最强的证据, 位置和 clickable 只是加分项。
         */
        val smallEnough = area < sceneW.toLong() * sceneH / 20
        val clickableNow = n.clickable || n.selfOrClickableAncestor() != null
        val cornerNow = minOf(n.sx, 1f - n.sx) < 0.3f && minOf(n.sy, 1f - n.sy) < 0.3f
        if (!clickableNow && !(smallEnough && (cornerNow || skipWord))) return 0
        // 位置: 角落更像跳过按钮
        val corner = minOf(n.sx, 1f - n.sx) < 0.3f && minOf(n.sy, 1f - n.sy) < 0.3f
        if (corner) score += 12
        if (zoneMatches(n)) score += 25
        if (n.clickable || n.selfOrClickableAncestor() != null) score += 8
        if (area < sceneW.toLong() * sceneH / 120) score += 6
        return score
    }

    /** 用户指定的跳过按钮位置 (auto 表示全屏都接受) */
    private fun zoneMatches(n: NodeSnap): Boolean = when (settings.skipZone) {
        "tr" -> n.sx > 0.55f && n.sy < 0.35f
        "br" -> n.sx > 0.55f && n.sy > 0.65f
        "bl" -> n.sx < 0.45f && n.sy > 0.65f
        "tl" -> n.sx < 0.45f && n.sy < 0.35f
        else -> false
    }

    /** 场景强证据: Activity 名像开屏页, 或界面里存在广告 SDK 的容器控件 */
    private fun isSplashSceneStrong(snap: NodeSnap): Boolean {
        if (hasFullscreenAdContainer(snap)) return true
        val act = (currentActivity ?: "").lowercase()
        if (act.isNotEmpty() && SPLASH_ACT_HINTS.any { act.contains(it) }) return true
        var found = false
        fun walk(n: NodeSnap) {
            if (found) return
            val v = n.vid?.lowercase()
            if (v != null && AD_CONTAINER_HINTS.any { v.contains(it) }) {
                found = true
                return
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return found
    }

    private fun visibleNodeCount(snap: NodeSnap): Int {
        var n = 0
        fun walk(x: NodeSnap) {
            if (n > 200) return
            if (x.visibleToUser) n++
            for (c in x.children) walk(c)
        }
        walk(snap)
        return n
    }

    /**
     * 品牌开屏: 整屏一张图 (或一段视频), 底下的主界面已经渲染完，只是被它盖住。
     *
     * 这种界面两头都判不出来:
     *   hasFullscreenSkipNode —— 树里没有 skip 类 ID；
     *   looksLikePaintedSplash —— 节点数远超 40 (首页的节点都还在树里)。
     * 但它在别的地方有很明确的特征: 会话刚开头、Activity 名带 splash、屏幕上有一张铺满的图。
     * 携程的品牌广告就是这一类，用户看到的现象是「一直停在广告上」。
     */
    private fun brandPosterScene(snap: NodeSnap, sessionAge: Long): Boolean {
        if (sessionAge > 8_000) return false
        if (!isOpeningScreen(snap)) return false
        if (isMediaViewerScreen(snap)) return false
        if (!isSplashSceneStrong(snap)) return false
        val screenArea = sceneW.toLong() * sceneH
        var hit = false
        fun walk(n: NodeSnap) {
            if (hit) return
            val b = n.bounds
            if (b.width().toLong() * b.height().toLong() >= screenArea * 92 / 100) {
                val cls = n.className ?: ""
                if (cls.contains("ImageView") || cls.contains("SurfaceView") ||
                    cls.contains("TextureView")
                ) {
                    hit = true
                    return
                }
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return hit
    }

    /**
     * 「整块广告是一张画布」的补充判据。
     *
     * 豆瓣那类还能在树里看到一个全屏 skip 视图 (hasFullscreenSkipNode), 但京东、网易云
     * 这类直接把广告画进 SurfaceView, 无障碍树里只剩寥寥几个空容器 —— 没有文字、
     * 没有 skip 类 ID, 任何「按语义找按钮」的策略都无从下手。
     * 这类界面唯一稳定的特征就是「节点极少」: 正常主界面动辄几百个节点。
     * 所以: 开屏窗口内 + 可见节点极少, 就按自绘广告处理, 允许按角落试探。
     */
    /**
     * 全屏的「广告容器」—— 控件 ID 里带 splash / ad 的那种。
     *
     * 酷安的开屏就是这样: 整棵树只有 34 个节点, 广告铺在一个
     * `com.coolapk.market:id/main_splash_ad` 上, 「跳过」是画出来的圆形按钮,
     * 无障碍树里**根本没有这个按钮**。没有这条判据, 它在任何"按语义找跳过"的策略下都无解 ——
     * 既找不到按钮, 又因为「树里还有可点的底部 tab」被 painted 判据挡掉。
     */
    private val SPLASH_AD_ID_HINTS = listOf(
        "splash_ad", "splashad", "ad_splash", "splash_container", "main_splash",
        "ad_container", "ad_root", "ad_layout", "adview", "tt_splash",
        "gdt", "ksad", "mobads", "pangle", "beizi", "sigmoid", "ad_frame",
        // 大麦开屏：整屏 splash_layout + homepage_advert_pb（右上跳过）+ splash_ads_click_zone，
        // 这套 id 之前一个都不认，于是点完跳过按钮广告明明还挂着，校验却判「已关掉」，
        // 弹了「翻篇吧」还把无效点击固化成规则。2026-11-09 实测广告每次都播满 5 秒。
        "splash_layout", "splash_ads", "homepage_advert", "advert_pb"
    )

    /** 主界面 / 标签页的 Activity 名字特征（位置规则在这些页面上一下都不许点） */
    private val MAIN_ACT_HINTS = listOf(
        "mainactivity", "maintabactivity", "homeactivity", "maintab", "tabactivity",
        "launcherhome", "homepage"
    )

    /** 整屏 WebView 广告模板的容器 id 特征（ptgAdvertLayout / adTemplateWebView 等） */
    private val AD_WEBVIEW_HINTS = listOf(
        "advert", "splash", "adtemplate", "ptg", "ad_web", "adweb"
    )

    /** 界面上确实挂着一个可跳过的开屏广告（文字 + 广告容器同时出现）。 */
    private fun hasLateSplashAd(snap: NodeSnap): Boolean {
        var skipText = false
        var adContainer = false
        fun walk(n: NodeSnap) {
            val t = n.text
            if (!t.isNullOrEmpty() && (t.contains("跳过") || t.contains("跳過"))) skipText = true
            val v = n.vid?.lowercase().orEmpty()
            if (v.contains("ad_container") || v.contains("splash") || v.contains("advert_pb")) {
                adContainer = true
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return skipText && adContainer
    }

    /**
     * 大麦「强制倒计时」开屏的结构证据：有倒计时圆环 id，且树里读不到「跳过」文字。
     * 这类广告没有可点的跳过按钮（见规则循环里的实测说明）。
     */
    private fun hasDamaiCountdown(snap: NodeSnap): Boolean {
        var countdown = false
        var skipText = false
        fun walk(n: NodeSnap) {
            val v = n.vid?.lowercase().orEmpty()
            if (v.contains("advert_pb")) countdown = true
            val t = n.text
            if (!t.isNullOrEmpty() && (t.contains("跳过") || t.contains("跳過"))) skipText = true
            for (c in n.children) walk(c)
        }
        walk(snap)
        return countdown && !skipText
    }

    /**
     * 广告容器里到底有没有东西。
     *
     * 2026-11-11 百度网盘实测（现场归档 ad_tree_com_baidu_netdisk.txt）：
     * `fl_ad_container` 是**常驻的空广告位**——启动页阶段就全屏可见地挂在树上，
     * 里面只有一个空 FrameLayout，一个文字、一个可点节点都没有。
     * 旧判据只看 id + 面积，于是**每个应用的启动页都被当成「广告正在显示」**。
     *
     * 这个误判的代价不是少跳一次，而是把兜底整段废掉：findSplashSkip 里
     * 「被全屏广告盖住、又不属于广告自己的节点不能点」这条闸会把首页的全部节点
     * 判成 covered，候选集直接空了。
     *
     * 判据：子树里有可见的文字 / 描述，或者一块够大的可点节点（跳过按钮、落地按钮）。
     * 真广告一定至少占一样——「查看详情」「跳过 3」都是可点节点。
     */
    private fun adContainerHasContent(root: NodeSnap): Boolean {
        /*
         * 可点节点的面积门槛压到 0.2% 屏（1440x3168 上约 9100px²）。
         *
         * 按 2% 定是不行的：开屏的「跳过」按钮通常只有 130x130 左右（约 0.12% 屏），
         * 拿 2% 去卡会把「只有跳过按钮、没有文字的广告」判成空容器 —— 那正是
         * 最需要它命中的那一类。这里只要求「有东西可点」，不是「点得到东西」。
         */
        val minArea = sceneW.toLong() * sceneH / 500
        var ok = false
        fun walk(n: NodeSnap, depth: Int) {
            if (ok || depth > 8) return
            if (n !== root && n.visibleToUser) {
                if (!n.text.isNullOrEmpty() || !n.desc.isNullOrEmpty()) {
                    ok = true
                    return
                }
                if (n.clickable &&
                    n.bounds.width().toLong() * n.bounds.height().toLong() >= minArea
                ) {
                    ok = true
                    return
                }
            }
            for (c in n.children) walk(c, depth + 1)
        }
        walk(root, 0)
        return ok
    }

    private fun hasFullscreenAdContainer(snap: NodeSnap): Boolean {
        val screenArea = sceneW.toLong() * sceneH
        var hit = false
        fun walk(n: NodeSnap) {
            if (hit) return
            val b = n.bounds
            /*
             * 必须**可见**才算广告容器。
             *
             * 2026-11-09 酷安复测：广告关掉、前台已经是 MainActivity 之后，
             * `main_splash_ad` 这个全屏容器还留在树里（bounds 仍是整屏、visibleToUser=false）。
             * 旧判据只看 bounds，于是「主界面不许按位置点」和「必须看见广告」两道闸
             * 同时失效，坐标规则在首页左下点了一刀，直接进了动态详情。
             */
            if (n.visibleToUser &&
                b.width().toLong() * b.height().toLong() >= screenArea * 70 / 100
            ) {
                val name = resourceName(n.vid)
                if (name.isNotEmpty() && SPLASH_AD_ID_HINTS.any { name.contains(it) } &&
                    adContainerHasContent(n)
                ) {
                    hit = true
                    return
                }
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return hit
    }

    /*
     * 广告期现场归档的状态。
     *
     * 每个应用只留一份（第一份最有价值：那是广告刚出来时的原始树），
     * 全局最多 20 份，防止长期开着调试开关把存储写满。
     */
    private val archivedAdPkgs = HashSet<String>()
    private var lastArchiveAt = 0L

    /**
     * 把「有全屏广告容器但读不到跳过按钮」的那一屏写到 files/ad_tree_<pkg>.txt。
     *
     * 内容分两段：
     *   1) `windows:` —— AccessibilityService.windows 里每一层的 id / type / layer / 包名 / rect。
     *      广告是不是独立窗口，这一段一眼就能看出来（2026-11-10 爱奇艺就是靠它定位的）。
     *   2) `tree:` —— 整棵树，每个节点带 className、id、text、desc、rect、clickable。
     *      自绘按钮虽然读不到文字，但它如果有 View 承载，rect 会在这里；
     *      如果连 rect 都没有，那就是真的画在画布上，只能按容器比例点。
     */
    private fun archiveAdTree(pkg: String, snap: NodeSnap) {
        if (!huntTree) return
        val now = System.currentTimeMillis()
        if (now - lastArchiveAt < 3_000) return
        if (archivedAdPkgs.size >= 20) return
        val tag = pkg.replace('.', '_')
        if (archivedAdPkgs.contains(tag)) return
        archivedAdPkgs.add(tag)
        lastArchiveAt = now
        val sb = StringBuilder(8 * 1024)
        sb.append("pkg=").append(pkg).append('\n')
        sb.append("act=").append(currentActivity).append('\n')
        sb.append("screen=").append(sceneW).append('x').append(sceneH).append('\n')
        sb.append("sessionAge=").append(System.currentTimeMillis() - sessionStart).append("ms\n")
        sb.append("windows:\n")
        try {
            windowList()?.forEach { w ->
                val root = try { w.root } catch (_: Exception) { null }
                val b = Rect()
                try { root?.getBoundsInScreen(b) } catch (_: Exception) {}
                sb.append("  id=").append(w.id)
                    .append(" type=").append(w.type)
                    .append(" layer=").append(w.layer)
                    .append(" pkg=").append(try { root?.packageName } catch (_: Exception) { null })
                    .append(" nodes=").append(if (root == null) -1 else countNodes(root, 200))
                    .append(" rect=").append(b)
                    .append('\n')
            }
        } catch (e: Exception) {
            sb.append("  <windows failed: ").append(e.message).append(">\n")
        }
        sb.append("tree:\n")
        val budget = intArrayOf(500)
        fun dump(n: NodeSnap, depth: Int) {
            if (budget[0] <= 0) return
            budget[0]--
            sb.append("  ".repeat(depth.coerceAtMost(14)))
            sb.append(n.className?.substringAfterLast('.') ?: "?")
            if (!n.vid.isNullOrEmpty()) sb.append(" id=").append(n.vid)
            if (!n.text.isNullOrEmpty()) sb.append(" text=").append(n.text)
            if (!n.desc.isNullOrEmpty()) sb.append(" desc=").append(n.desc)
            if (n.clickable) sb.append(" CLICK")
            sb.append(' ').append(n.bounds).append('\n')
            for (c in n.children) dump(c, depth + 1)
        }
        dump(snap, 0)
        try {
            val f = java.io.File(service.filesDir, "ad_tree_$tag.txt")
            f.writeText(sb.toString())
            RunLog.i("ARCHIVE pkg=$pkg 广告期控件树已存 ad_tree_$tag.txt (${sb.length}B)"
            )
        } catch (_: Exception) {
        }
    }

    /** 数一棵无障碍子树有多少节点（只用于归档时比较窗口大小） */
    private fun countNodes(n: AccessibilityNodeInfo, limit: Int): Int {
        var c = 0
        fun walk(x: AccessibilityNodeInfo?) {
            if (x == null || c >= limit) return
            c++
            val cnt = try { x.childCount } catch (_: Exception) { 0 }
            for (i in 0 until cnt) {
                if (c >= limit) return
                walk(try { x.getChild(i) } catch (_: Exception) { null })
            }
        }
        walk(n)
        return c
    }

    /**
     * 这一屏有没有「广告上下文」——GKD / 李跳跳式的前置校验。
     *
     * 这两家不是「见到『跳过』就点」：GKD 规则大多带 `activityIds` 或容器限定
     * （`[id$="ksad_container"] > [text="跳过"]`），李跳跳也是逐应用、逐 Activity 写死；
     * 引擎只在规则声明的开屏页 / 广告容器里动作。
     *
     * 我们的规则库是从这两家转来的，但执行时只按「应用 + 文本」匹配，把上下文丢了 ——
     * 于是首次启动的信息填写向导（也有「跳过」）会被当成开屏广告点掉。
     * 这里把上下文补回来：SPLASH 规则要么自己声明了当前 Activity，要么这一屏必须
     * 有广告结构（可见广告容器 / 整屏 WebView 模板 / 自绘海报 / 全屏 skip 节点）。
     *
     * 刻意**不认 guide / welcome**：表单页和引导页常叫 `GuideActivity` / `WelcomeActivity`，
     * 认了它们等于把这道闸又打开。
     */
    private fun hasSplashContext(snap: NodeSnap, act: String): Boolean {
        val a = act.lowercase()
        if (a.contains("splash") || a.contains("launch") ||
            a.contains("adactivity") || a.contains("advert")
        ) return true
        /*
         * 「广告」标签 + 「跳过」按钮：什么值得买这类开屏没有广告容器 id，
         * 树里只有 tv_ads_tag（广告）、tv_skip（跳过 3）、swipe_area（全屏热区）。
         * 但它同时有「广告」标识和跳过按钮 —— 表单页不会有「广告」标签，
         * 所以这个组合足以证明「这一屏确实是广告」，不会把向导页放进来。
         */
        if (hasAdLabel(snap) && splashStillVisible(snap)) return true
        /*
         * 开屏广告专属提示文案。
         *
         * 爱奇艺（2026-11-10 实测）的跳过按钮写的是「关闭」而不是「跳过」，
         * 树里 204 个节点、没有广告容器 id、也没有整屏 WebView —— 上面所有判据都不成立，
         * 于是规则一条都不跑。但它的树里有「跳转至第三方应用或详情页面」「扭转手机」，
         * 这是开屏广告独有的落地提示，信息流广告卡片和表单页都不会有。
         */
        if (SPLASH_AD_PHRASES.any { snapContainsText(snap, it) }) return true
        return hasFullscreenAdContainer(snap) || isWebViewSplashAd(snap) ||
            looksLikePaintedSplash(snap) || hasFullscreenSkipNode(snap)
    }

    /** 树上有没有独立的「广告」标识（信息流广告卡片也有，但那里没有「跳过」按钮） */
    /**
     * 树里有没有「可执行的广告动作文字」。
     *
     * 用于决定要不要补看上层窗口：主树里连一个跳过/取消/广告倒计时都读不到，
     * 才值得多花一次 IPC 去看窗口栈。注意「取消关注」「关闭弹幕」这类不能算 ——
     * B站详情页常年挂着它们，一律 contains 会让这个判据永远为真。
     */
    private fun hasActionText(snap: NodeSnap?): Boolean {
        if (snap == null) return false
        var found = false
        fun walk(n: NodeSnap) {
            if (found) return
            val tx = n.text?.trim().orEmpty()
            val de = n.desc?.trim().orEmpty()
            if (tx == "取消" || de == "取消" ||
                tx.contains("跳过") || de.contains("跳过") ||
                tx.contains("展示广告") || de.contains("展示广告")
            ) {
                found = true
                return
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return found
    }

    private fun hasAdLabel(snap: NodeSnap): Boolean {        var hit = false
        fun walk(n: NodeSnap) {
            if (hit) return
            val t = (n.text ?: "").trim()
            /*
             * 广告标识不止「广告」两个字：百度地图写的是「品牌广告」，
             * 其他 SDK 还有「开屏广告」「广告」。短文本里含「广告」就算，
             * 但排除「广告主」这类正文词。
             */
            if (n.visibleToUser && (
                    t == "AD" || t == "Ad" ||
                        (t.length in 1..6 && t.contains("广告") && !t.contains("广告主"))
                    )
            ) {
                hit = true
                return
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return hit
    }

    /**
     * 「整屏就是内容本身」的界面: 图片/视频查看器、相机取景框。
     *
     * 实测的三个误伤现场 —— 相册全屏看图、谷歌相机取景、钉钉全屏看图 —— 都会弹出「翻篇吧」。
     * 错的不是点了什么按钮, 而是**判断错了**: 这些界面的无障碍树里几乎没有节点
     * (一张照片加一根底栏; 相机取景框更只有三十几个), 于是「树里没东西」这条
     * 「整块广告画在画布上」的判据把它们当成了自绘开屏广告, 于是去角落试探 —— 点空了也弹提示。
     *
     * 这里按**全屏节点的控件资源名**认这类界面: photo_view / pager_container /
     * camera_root / shutter_button / preview_surface …… 都是看图看视频看取景框的专有控件。
     *
     * 只看 `:id/` 后面的资源名, 不看整串: resource-id 前面还带着包名
     * (com.oplus.camera:id/camera_root), 拿整串去匹配会把「包名里带 image 的广告应用」也误伤。
     *
     * 同时要求界面上**没有**全屏广告容器: 有广告容器说明现在显示的是广告, 不是内容。
     */
    private val MEDIA_RESOURCE_HINTS = listOf(
        "photo", "image", "picture", "preview", "viewer", "gallery", "album", "bitmap",
        "shutter", "gl_root", "capture"
    )

    /** 明确的内容类名 (这些类只出现在看图/看视频的界面里) */
    private val MEDIA_CLASS_HINTS = listOf(
        "photopager", "photoview", "imageviewer", "imagepreview", "pictureviewer"
    )

    private fun isMediaViewerScreen(snap: NodeSnap): Boolean {
        val screenArea = sceneW.toLong() * sceneH
        var mediaHit = false
        var adHit = false
        fun walk(n: NodeSnap) {
            val b = n.bounds
            if (b.width().toLong() * b.height().toLong() >= screenArea * 70 / 100) {
                val name = resourceName(n.vid)
                if (name.isNotEmpty()) {
                    if (MEDIA_RESOURCE_HINTS.any { name.contains(it) }) mediaHit = true
                    if (AD_CONTAINER_HINTS.any { name.contains(it) } || name.contains("splash")) {
                        adHit = true
                    }
                }
                val cls = (n.className ?: "").lowercase()
                if (MEDIA_CLASS_HINTS.any { cls.contains(it) }) mediaHit = true
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return mediaHit && !adHit
    }

    /** resource-id 的资源名部分: "com.x.y:id/foo_bar" -> "foo_bar" */
    private fun resourceName(vid: String?): String {
        if (vid.isNullOrEmpty()) return ""
        val i = vid.lastIndexOf(":id/")
        return if (i >= 0) vid.substring(i + 4).lowercase() else vid.lowercase()
    }

    /**
     * 当前这一屏是不是「应用刚打开时的那一屏」。
     *
     * 两条排除, 都是为了不把「用户正在看的东西」当成广告:
     *   1. 用户已经动过 (点/滑过) —— 那么这一屏是他操作的结果, 不可能是开屏广告。
     *      相册里点开一张照片、钉钉里点开一张图, 都会走到这一条。
     *   2. 这个应用刚才是从后台切回来的 —— 开屏广告只在冷启动时出现, 切回来看到的是
     *      系统恢复出来的界面。
     *
     * 只用于**启发式**判断 (自绘开屏、品牌开屏、角落探测); 规则库里写明的开屏规则
     * 不受影响 —— 那些是具体的选择器, 命中就是命中。
     */
    /**
     * 是不是「应用刚打开的那一屏」。
     *
     * 两个条件: 用户还没在这屏上动过; 且这不是「从后台切回来」。
     *
     * 后者原来是一条死规矩 —— 只要 5 分钟内打开过同一个应用, 就直接判成切回来,
     * 探测与品牌开屏判断全关。可进程被系统杀掉后再点开, 一样是冷启动、一样有开屏广告;
     * 用户一天里反复开关同一个应用, 就永远学不到任何东西(实测豆瓣/美团外卖就是这样跳不掉)。
     *
     * 现在补一条出路: **当前 Activity 确实是启动页 / 广告页时**, 即使 5 分钟内重开也放行。
     * 从后台切回来的界面是主界面 (MainActivity), 不会命中这份短名单, 所以该防的仍然防着。
     */
    private fun isOpeningScreen(snap: NodeSnap? = null): Boolean {
        if (lastUserInputAt != 0L) return false
        if (!sessionResumed) return true
        val act = (currentActivity ?: "").lowercase()
        if (act.isNotEmpty() && SPLASH_ACT_STRONG.any { act.contains(it) }) return true
        /*
         * 窗口类名就是 `android.widget.FrameLayout` —— 这本身就是强信号。
         *
         * 正常 Activity 的窗口类名是具体的 Activity 名；只有**浮在主界面上的
         * 自绘广告层**才会把窗口类名报成 FrameLayout。
         * 酷安的开屏正是这样（2026-11-06 实测 `WIN act=android.widget.FrameLayout`）：
         * Activity 名不含 splash、树里又一个节点都没有，上面两条判据全落空，
         * 于是 `looksLikePaintedSplash` 返回 false，角落探测压根不启动。
         *
         * 限定在启动后 8 秒内，避免应用内正常的 FrameLayout 弹层被误判。
         */
        /*
         * 但这条**必须**同时要求「树几乎是空的」。
         *
         * 第一版只看了类名 + 8 秒，结果酷安主界面的窗口类名也报 FrameLayout，
         * 于是引擎在主界面上就启动了角落探测，第一下点在 (1303,269) ——
         * 那正好是右上角的通知铃铛，直接跳进「通知中心」
         * （2026-11-06 用户报的「多点一次、打开其他页面」，日志复现两次）。
         *
         * 真正的自绘广告层是无障碍树里什么都没有；主界面有列表、有按钮。
         * 用「可见节点 ≤ 3」把两者分开。
         */
        if (act.contains("framelayout") && sessionStart > 0L &&
            System.currentTimeMillis() - sessionStart < 8_000L &&
            snap != null && visibleNodeCount(snap) <= 3
        ) return true
        /*
         * 从后台切回时, 广告是**盖在主 Activity 上**的一层, Activity 名不变
         * (B站 MainActivityV2 / 酷安 MainActivity), 靠名字永远判不出来。
         * 这时退一步看界面特征: 会话刚开始 6 秒内, 树里有「跳过 N / 关闭 N」这种倒计时按钮。
         *
         * 不能放宽到整个会话 —— 用户在主界面点开一个写「关闭」的弹窗也会命中,
         * 于是角落探测会在正常界面上四处乱点。6 秒 + 非媒体界面 是能接受的上限。
         */
        val s = snap ?: return false
        if (sessionStart == 0L) return false
        if (System.currentTimeMillis() - sessionStart > 6_000L) return false
        if (isMediaViewerScreen(s)) return false
        return hasCountdownSkipText(s)
    }

    /** 树里有没有「跳过 2 / 关闭 3 / 跳过」这类倒计时按钮的文案 */
    private fun hasCountdownSkipText(snap: NodeSnap): Boolean {
        var hit = false
        fun walk(n: NodeSnap) {
            if (hit || !n.visibleToUser) {
                if (hit) return
            } else {
                val t = (n.text ?: n.desc)?.trim()
                if (t != null && t.length in 1..8) {
                    val isSkip = t.startsWith("跳过") || t.startsWith("跳過") ||
                        t.startsWith("关闭") || t.startsWith("Skip", ignoreCase = true)
                    if (isSkip && (t.length <= 3 || t.any { it.isDigit() })) hit = true
                }
            }
            if (hit) return
            for (c in n.children) walk(c)
        }
        walk(snap)
        return hit
    }

    /**
     * 这个落点是不是「点一下就跳走」的广告热区。
     *
     * 判据: 落点落在某个**大面积节点**（≥5% 屏）内, 且它的文案含
     * 「跳转 / 上滑 / 了解详情 / 详情页 / 第三方应用」。
     * 面积门槛很重要 —— 否则正文里一句「点击了解详情」也会被当成热区。
     */
    private fun isDangerousHotZone(snap: NodeSnap, x: Int, y: Int): Boolean {
        var hit = false
        val minArea = sceneW.toLong() * sceneH * 5 / 100
        fun walk(n: NodeSnap) {
            if (hit) return
            val b = n.bounds
            if (n.visibleToUser && b.contains(x, y)) {
                val t = (n.text ?: "") + "|" + (n.desc ?: "")
                val danger = (t.contains("跳转") || t.contains("上滑") ||
                    t.contains("了解详情") || t.contains("详情页") ||
                    t.contains("第三方应用")) &&
                    b.width().toLong() * b.height().toLong() >= minArea
                if (danger) {
                    hit = true
                    return
                }
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return hit
    }

    /**
     * 这个落点是不是开屏广告的「跳转热区」。
     *
     * 删掉角落盲点时，原来只在盲点里用的 `isDangerousHotZone` 也一起没了调用 ——
     * 于是设备上学到的左下角假位置（酷安 14%/83%、6%/75%）照点不误。那两个点
     * 压在广告底部「向上滑动 / 跳转至详情页或第三方应用」上，点一下就进了看图页 /
     * 动态详情；界面一变又被判成「跳过成功」，错误位置越记越牢。
     *
     * 判据不看具体节点面积（自绘广告那行字很窄），只看两件事：
     * 屏幕上有没有落地引导文案，以及落点是不是在下半屏。跳过按钮一律在上半屏，
     * 所以「有引导文案 + 落点 y>55%」就绝不点。
     */
    private fun isSplashLandingHotZone(snap: NodeSnap, fy: Float): Boolean {
        if (fy < 0.55f) return false
        var hit = false
        fun walk(n: NodeSnap) {
            if (hit) return
            val t = (n.text ?: "") + "|" + (n.desc ?: "")
            if (t.contains("跳转") || t.contains("上滑") || t.contains("摇动") ||
                t.contains("了解详情") || t.contains("了解更多") ||
                t.contains("第三方应用")
            ) {
                hit = true
                return
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return hit
    }

    /** 上次在广告落地页按返回的时间（15 秒内不重复按，连按会把用户带回桌面） */
    private var landingBackAt = 0L

    /**
     * 是不是广告 SDK 的落地页。
     *
     * 判据用 Activity 名里的 SDK 特征，不用页面文案 —— 这类页面是 WebView，
     * 文案随广告主变化，Activity 名反而是稳定的。
     * 覆盖实测到的京东（`.ad.sdk.` / `adinteraction`），顺带带上穿山甲（`openadsdk`）、
     * 广点通（`com.qq.e.`）和快手（`kwad.sdk`）—— 它们都是同一类"接管返回键"的落地页。
     */
    private fun isAdLandingPage(act: String): Boolean {
        val a = act.lowercase()
        return a.contains(".ad.sdk.") || a.contains("adinteraction") ||
            a.contains("openadsdk") || a.contains("com.qq.e.") ||
            a.contains("kwad.sdk")
    }

    /**
     * 树里有没有输入框。
     *
     * 开屏广告不会有 EditText —— 有输入框说明用户正在**编辑内容**（发帖、回复评论、搜索）。
     * 这类页面往往也是全屏、没有滚动区、文本很少，在 [isOpeningScreen] 眼里和自绘开屏
     * 长得一模一样，于是角落探测会去点右上角。
     *
     * 2026-11-08 实测：酷安「发布图文」页与评论输入页连点两次右上角（20:21:03 / 20:21:07），
     * 用户看到两次「翻篇吧」。编辑页必然有输入框，拿这个当闸门最直接。
     */
    /**
     * 树里有没有一个**读得到、点得动**的跳过按钮。
     *
     * 有的话交给选择器规则精确点，不要再按坐标猜位置。2026-11-09 实测迅雷开屏
     * 明明有 `adprof_splash_skip_text` 节点，坐标规则却也跟着补了一刀，
     * 那一下落在广告热区上直接把广告点开了；天猫精灵还点出了「无法关闭」反馈弹窗。
     */
    /**
     * 这一屏有没有「开屏/全屏广告」的现场证据（用来把兜底按需点亮）。
     *
     * **不做整树遍历** —— 按 GKD 的 fastQuery 思路来：让系统按文字索引去找
     * （`findAccessibilityNodeInfosByText`），找到就立刻返回，不做 NodeSnap 全量递归、
     * 也不跑选择器。设计文档里那条「不要遍历整棵树」就是冲这个来的。
     *
     * 判据只有一个：屏幕上存在**小的、可见的**「跳过 / Skip」文字节点。
     *   - 只认小控件（面积 ≤ 1/20 屏），避免命中正文里的「跳过」二字；
     *   - 「关闭」不算：内容页、设置页、弹窗里到处都是「关闭」，拿它当广告证据会误点亮。
     *
     * 为什么敢这么松：点亮只是「允许对这个应用跑兜底」，真正动手前那一整串闸门
     * （内容页 / 表单 / 滚动列表 / 看图 / 落地热区 / 点击后验证）一条都还在。
     * 点亮错了，最坏结果是这个应用被白白授予了权限，而不是被乱点。
     */
    private fun hasSkipEvidenceFast(): Boolean {
        val root = try { service.rootInActiveWindow } catch (_: Exception) { null } ?: return false
        val maxArea = screenW.toLong() * screenH / 20
        for (kw in FAST_SKIP_TEXTS) {
            val hits = try { root.findAccessibilityNodeInfosByText(kw) } catch (_: Exception) { null }
            if (hits.isNullOrEmpty()) continue
            for (n in hits) {
                try {
                    if (!n.isVisibleToUser) continue
                    val r = Rect()
                    n.getBoundsInScreen(r)
                    if (r.width() <= 0 || r.height() <= 0) continue
                    if (r.width().toLong() * r.height() > maxArea) continue
                    return true
                } catch (_: Exception) {
                } finally {
                    try { n.recycle() } catch (_: Exception) {}
                }
            }
        }
        return false
    }

    private fun hasReadableSkipButton(snap: NodeSnap): Boolean {        val maxArea = sceneW.toLong() * sceneH / 20
        fun walk(n: NodeSnap): Boolean {
            if (!n.visibleToUser) return false
            val area = n.bounds.width().toLong() * n.bounds.height().toLong()
            if (area in 1..maxArea) {
                val t = n.text?.toString().orEmpty()
                val d = n.desc?.toString().orEmpty()
                val v = n.vid?.lowercase().orEmpty()
                val closeWord = t.startsWith("关闭") && t.length <= 6
                if (t.contains("跳过") || d.contains("跳过") || closeWord ||
                    v.contains("skip") || v.contains("splash_skip")
                ) return true
            }
            return n.children.any { walk(it) }
        }
        return walk(snap)
    }

    /**
     * 前台 Activity 是不是「应用主界面 / 标签页」。
     *
     * 位置规则只在刚启动那一屏有意义；等前台已经落到主界面，同一个比例位置压到的是
     * 顶部工具栏的「+」「消息」这类按钮。2026-11-09 迅雷实测：开屏跳完、窗口事件
     * 重建会话之后，学到的位置规则在首页 89.5% / 7.5% 又点了一下，正好压在「+」上。
     */
    private fun isMainScreenAct(act: String): Boolean {
        if (act.isEmpty()) return false
        val a = act.lowercase()
        return MAIN_ACT_HINTS.any { a.endsWith(it) || a.contains(".$it") }
    }

    /**
     * 整屏 WebView 广告模板（天猫精灵 / 优量汇系）。
     *
     * 结构长这样：`ptgAdvertLayout > adTemplateWebView`，WebView 铺满整屏、可点，
     * 树里连一个「跳过」节点都没有 —— 跳过按钮画在 H5 里。这类开屏的 Activity
     * 常常就叫 HomeActivity，还带 scrollable，靠 Activity 名和滚动容器两条判据
     * 都会把它当成主界面。这里用「整屏 WebView + 广告语义 id」当结构证据。
     */
    private fun isWebViewSplashAd(snap: NodeSnap): Boolean {
        val screenArea = sceneW.toLong() * sceneH
        var hit = false
        fun walk(n: NodeSnap) {
            if (hit) return
            val cls = n.className ?: ""
            if (cls.contains("WebView") && n.visibleToUser) {
                val b = n.bounds
                val big = b.width().toLong() * b.height().toLong() >= screenArea * 60 / 100
                if (big) {
                    // WebView 自己或往上三层里带广告语义的 id，才算开屏模板
                    var cur: NodeSnap? = n
                    var up = 0
                    while (cur != null && up < 4) {
                        val v = (cur.vid ?: "").lowercase()
                        if (v.isNotEmpty() && AD_WEBVIEW_HINTS.any { v.contains(it) }) {
                            hit = true
                            return
                        }
                        cur = cur.parent
                        up++
                    }
                }
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return hit
    }

    /** 这个应用有没有「靠选择器找跳过按钮」的开屏规则（坐标规则不算） */
    private fun hasSelectorSplashRule(pkg: String): Boolean =        repo.gkdByApp[pkg]?.any {
            it.category == RuleCategory.SPLASH && it.compiled != null && it.valid
        } == true ||
            userRules.any {
                it.pkg == pkg && it.category == RuleCategory.SPLASH && it.compiled != null
            }

    /**
     * 这一屏是不是「首次启动的信息填写 / 引导设置页」。
     *
     * 2026-11-09 用户转来酷安评论反馈：「刚下载一些应用，不是会设置生日、性别什么的吗，
     * 上面有『跳过』，它直接给我飞过去了。」—— 规则库里有 142 条含「跳过」的开屏规则，
     * 只受「开屏广告」类型开关约束，命中就点。这类引导页恰好出现在启动后的开屏窗口里，
     * 于是「跳过」被当成广告跳过按钮，把用户的初始化设置吞掉了。
     *
     * 判据不认识具体应用，只认页面结构：
     *   - 必须有「跳过」文案（没有就根本不会被规则命中，谈不上误点）；
     *   - 且页面里有表单控件（输入框 / 单选 / 复选 / 开关 / 日期 / 下拉 / 拖动条），
     *     或命中两个以上表单词（生日 / 性别 / 昵称 / 头像 / 年龄 / 兴趣 / 下一步…）。
     * 开屏广告页不会有这些控件和词，所以不会误伤正常的开屏跳过。
     *
     * 刻意不认 Activity 名：不少应用的开屏页就叫 WelcomeActivity / GuideActivity，
     * 按名字拦会把这些开屏广告一起漏掉。
     */
    private val SETUP_FORM_WORDS = listOf(
        "生日", "性别", "昵称", "头像", "年龄", "身高", "体重",
        "兴趣", "爱好", "职业", "地区", "学校", "年级",
        "下一步", "开始使用", "同意", "隐私政策", "用户协议",
        "个性化推荐", "偏好设置"
    )

    private fun looksLikeSetupFlow(snap: NodeSnap): Boolean {
        var skipText = false
        var formControl = false
        var formWords = 0
        var nextStep = false
        fun walk(n: NodeSnap) {
            val cls = (n.className ?: "").lowercase()
            if (cls.contains("edittext")) {
                /*
                 * 搜索框不算表单控件。
                 *
                 * 2026-11-09 百度网盘实测：广告层（fl_ad_container +「跳过 03」）
                 * 浮在首页上，首页的搜索框 EditText 和广告的跳过按钮同框，
                 * 于是被误判成「信息填写页」，整轮规则不执行、广告反而漏跳。
                 */
                val id = (n.vid ?: "").lowercase()
                if (!id.contains("search") && !id.contains("搜索")) formControl = true
            } else if (cls.contains("radiobutton") || cls.contains("checkbox") ||
                cls.contains("switch") || cls.contains("datepicker") ||
                cls.contains("spinner") || cls.contains("seekbar") ||
                cls.contains("ratingbar")
            ) {
                formControl = true
            }
            val t = (n.text ?: "") + "|" + (n.desc ?: "")
            if (t.contains("跳过") || t.contains("跳過")) skipText = true
            if (t.contains("下一步") || t.contains("开始使用") || t.contains("完成设置") ||
                t.contains("进入应用") || t.contains("跳过设置")
            ) {
                nextStep = true
            }
            val raw = (n.text ?: "").trim()
            if (raw == "男" || raw == "女") formWords++
            if (SETUP_FORM_WORDS.any { t.contains(it) }) formWords++
            for (c in n.children) walk(c)
        }
        walk(snap)
        if (!skipText) return false
        // 「跳过 + 下一步/开始使用」是向导页的典型按钮组合，广告页不会有
        if (nextStep) return true
        // 光有输入控件不够（首页搜索框也会命中），至少要有一个表单词；
        // 或者纯文字页命中两个表单词（生日、性别这种没有输入框的选择项）
        return (formControl && formWords >= 1) || formWords >= 2
    }

    private fun hasEditableNode(snap: NodeSnap?): Boolean {
        if (snap == null) return false
        var hit = false
        fun walk(n: NodeSnap) {
            if (hit) return
            val cls = n.className ?: ""
            if (cls.contains("EditText", ignoreCase = true)) {
                hit = true
                return
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return hit
    }

    /**
     * 这棵树是不是「图片查看器」。
     *
     * 看图页和自绘开屏长得几乎一样：全屏、一张大图、没有滚动区，包名和 Activity
     * 也都还是宿主页面本身。区别只剩文案 —— 看图器必带下面几个之一，开屏广告不会。
     *
     * 2026-11-08 B站评论图片实测：Activity 仍是 `UnitedBizDetailsActivity`（视频详情页），
     * 开屏固化的坐标规则照样命中，点在了右上角的 ⋮ 上，还弹了一句「翻篇吧」。
     */
    /**
     * 这一屏是不是「用户正在看的内容页」：回复 / 评论列表、消息提醒页、图片查看器。
     *
     * 专属位置规则只该打「刚启动那一屏」。2026-11-09 用户两张截图：
     * 酷安「回复(5)」列表里那张橙色开屏广告截图、豆瓣「提醒 / 全部已读 / 暂无提醒」页，
     * 都在开屏跳完之后被坐标规则又按记忆位置点了一刀（豆瓣 0.87/7.5% 正压在
     * 右上「全部已读」附近，酷安 0.865/14.5% 落在评论图片上）。
     *
     * 这些词 / Activity 名在真开屏广告页里不会出现，所以宁可一律不点。
     * 唯一例外是 Activity 名本身带开屏语义（SplashActivity / LaunchActivity…），
     * 那种情况下由调用方放行 —— 名字比界面文字更硬。
     */
    private val CONTENT_PAGE_TEXT_HINTS = listOf(
        "回复(", "回复（", "查看原动态", "说说你的看法", "全部已读", "暂无提醒",
        "全部提醒", "查看原图", "保存图片", "保存到相册", "我也发一张", "私信列表"
    )
    private val CONTENT_ACT_HINTS = listOf(
        "reply", "comment", "message", "notification", "notice", "inbox",
        "photoview", "imageviewer", "gallery", "bigimage", "pictureview", "bizdetails",
        "feeddetail", "replylist", "msgcenter"
    )

    /*
     * 支付 / 收银台页面的判据（2026-11-23 用户实测反馈）。
     *
     * 现场：微信付款流程里，跳过记录显示「开屏跳过 · 文字兜底」，实际却触发了
     * 「支付返回」—— 文字兜底把支付页上的「关闭 / 返回」按钮当成了开屏跳过按钮。
     *
     * 这类页面一按错就是真金白银（取消支付、退出收银台、返回商家），
     * 必须比内容页更严格：只要这一屏出现支付语义，文字兜底与自绘兜底一律不许动手。
     * 规则库的精确规则不受影响（它们是逐条适配过的，不会认错按钮）。
     */
    private val PAYMENT_ACT_HINTS = listOf(
        "remittance", "cashier", "wxpay", "h5pay", "offlinepay",
        "wallet", "transfer", "payui", "paycenter", "payment"
    )
    private val PAYMENT_TEXT_HINTS = listOf(
        "确认支付", "立即支付", "请输入支付密码", "输入支付密码", "免密支付",
        "收银台", "支付方式", "支付金额", "付款金额", "零钱", "零钱通",
        "银行卡支付", "余额支付", "微信支付", "支付宝支付", "转账给",
        "向商家付款", "付款码", "收款码"
    )

    /** 这一屏是不是支付 / 收银台 / 转账界面（任一线索命中即算） */
    private fun looksLikePaymentScreen(snap: NodeSnap, act: String): Boolean {
        val a = act.lowercase()
        if (a.isNotEmpty() && PAYMENT_ACT_HINTS.any { a.contains(it) }) return true
        var hit = false
        fun walk(n: NodeSnap) {
            if (hit) return
            val t = n.text ?: ""
            val d = n.desc ?: ""
            if (t.isNotEmpty() && PAYMENT_TEXT_HINTS.any { t.contains(it) }) {
                hit = true
                return
            }
            if (d.isNotEmpty() && PAYMENT_TEXT_HINTS.any { d.contains(it) }) {
                hit = true
                return
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return hit
    }

    private fun looksLikeAppContentPage(snap: NodeSnap, act: String): Boolean {
        val a = act.lowercase()
        if (CONTENT_ACT_HINTS.any { a.contains(it) }) return true
        var hit = false
        fun walk(n: NodeSnap) {
            if (hit) return
            val t = n.text ?: ""
            val d = n.desc ?: ""
            if (CONTENT_PAGE_TEXT_HINTS.any { t.contains(it) || d.contains(it) }) {
                hit = true
                return
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return hit
    }

    private fun looksLikePhotoViewer(snap: NodeSnap): Boolean {
        var hit = false
        fun walk(n: NodeSnap) {
            if (hit) return
            val t = n.text ?: ""
            val d = n.desc ?: ""
            if (t.contains("查看原图") || d.contains("查看原图") ||
                t.contains("保存图片") || t.contains("保存到相册") ||
                t.contains("我也发一张")
            ) {
                hit = true
                return
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return hit
    }

    private fun looksLikePaintedSplash(snap: NodeSnap): Boolean {
        if (sessionStart == 0L) return false
        val age = System.currentTimeMillis() - sessionStart
        if (age > scanWindowMs) return false
        if (!isOpeningScreen(snap)) return false
        if (isMediaViewerScreen(snap)) return false
        if (visibleNodeCount(snap) > 40) return false
        // 可滚动 = 已经是正常界面了, 不可能是静态开屏海报
        if (hasScrollableNode(snap)) return false
        /*
         * 画在画布上的广告, 树里几乎**什么都没有** —— 没有可点的控件, 也没有文字。
         * 这条「一个可点的东西都没有」是必须的, 少了它就会误伤普通界面:
         * 实测相册刚打开时的照片墙就中过招 —— 节点少 (缩略图被裁剪过),
         * 于是被当成自绘广告, 引擎去四个角落挨个轻点, 点的其实是用户的照片。
         *
         * 界面里只要有一个可点的控件 (照片墙的缩略图、相机的快门、列表项…),
         * 它就不是「一整块画布」。
         */
        /*
         * 例外: 整棵树只剩一个铺满全屏的可点节点。
         *
         * B站的 HotSplashActivity 就是这样 —— 实测 TREE nodes=1, 只有一个
         * `root_container` 铺满全屏, 海报和「跳过 3」全画在它里面, 无障碍树里
         * 一个子节点都没有。正常界面不可能长这样 (至少有时间、标题、几个按钮),
         * 所以「只有一个可点节点 + 可见节点 ≤2」这个特征足够安全。
         *
         * 少了这一条, 「有可点控件就不是自绘广告」的守卫会把这类广告挡在门外,
         * 角落探测永远启动不了 —— 而按坐标是唯一能点到那个按钮的办法。
         */
        val loneFullscreenClickable = clickableCount(snap) == 1 && visibleNodeCount(snap) <= 2
        // 有明确的全屏广告容器时不受这条限制 —— 酷安的开屏底下还压着它自己的底部 tab
        if (clickableCount(snap) > 0 && !hasFullscreenAdContainer(snap) &&
            !loneFullscreenClickable
        ) return false
        return true
    }

    /** 树里有没有这段文字（text 或 contentDescription） */
    private fun snapContainsText(snap: NodeSnap, kw: String): Boolean {
        var hit = false
        fun walk(n: NodeSnap) {
            if (hit) return
            if ((n.text ?: "").contains(kw) || (n.desc ?: "").contains(kw)) {
                hit = true
                return
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return hit
    }

    /**
     * 树里有没有可滚动的容器。
     *
     * 这是区分「开屏广告」和「正常界面」最稳的一条判据：开屏广告是一张静态图，
     * 不可能有列表；而应用主界面（信息流、时间线、频道页）几乎必有 RecyclerView / ListView。
     *
     * 2026-11-05 用户反馈「酷安跳过之后又会多点击一次」—— 第一下点掉广告后，
     * 引擎还在按预设点位继续盲点，第二下就落到了信息流上。加这条守卫之后，
     * 一旦界面出现可滚动容器就立刻收手。
     */
    private fun hasScrollableNode(snap: NodeSnap): Boolean {
        var hit = false
        fun walk(n: NodeSnap) {
            if (hit) return
            if (n.visibleToUser && n.scrollable) {
                hit = true
                return
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return hit
    }

    /** 树里可点的控件有多少个 */
    private fun clickableCount(snap: NodeSnap): Int {
        var n = 0
        fun walk(x: NodeSnap) {
            if (n > 8) return
            if (x.clickable) n++
            for (c in x.children) walk(c)
        }
        walk(snap)
        return n
    }

    /**
     * 这个应用是不是已经有这一类规则了。
     *
     * 学习的作用是**补空缺**, 不是重复造轮子。规则库里已经写明怎么跳的应用
     * (相册、相机、钉钉、支付宝…), 布防之后用户随便点一下就会被记成一条"跳过按钮",
     * 待确认列表被这些噪声塞满, 真正该学的反而找不出来。
     */
    private fun alreadyCovered(pkg: String, scene: String): Boolean {
        val type = if (scene == "teen") SkipType.TEEN.key else SkipType.SPLASH.key
        /*
         * 只看「自己教过的」规则 (手动加 + 自学习确认), **不看规则库**。
         *
         * 一开始把 GKD / 李跳跳的规则也算作「已覆盖」, 结果微博、酷安这种
         * 规则库里有规则、但规则早就过期 (订阅停在 2026-02, 应用早换过界面) 的应用,
         * 用户想手动教一下就永远教不进去 —— 待确认里一条都不出现。
         * 规则库有没有规则, 和「这条规则现在还能不能用」是两件事。
         */
        return userRules.any { it.pkg == pkg && it.skipType == type } ||
            learnedRules.any { it.pkg == pkg && it.skipType == type }
    }

    /**
     * 自动学习只认两种场景: 开屏广告、青少年/未成年弹窗。
     *
     * 为什么只认这两种:
     *   用户在一个应用里的点击绝大多数是正常使用 (点开一篇文章、点「同意」、点底部 tab)。
     *   早先只要在启动窗口内、只要没自动跳过过, 就一律布防 —— 于是「待确认」里塞满了
     *   与跳过无关的按钮, 用户确认后生成的选择器还会在正常界面上命中, 变成乱点。
     *   开屏与青少年弹窗才是这个工具的靶子, 其余场景一律不监测。
     */
    private fun detectLearnScene(snap: NodeSnap): String? {
        if (hasTeenText(snap)) return "teen"
        if (hasFullscreenSkipNode(snap)) return "splash"
        if (isSplashSceneStrong(snap)) return "splash"
        // 自绘开屏: 树里几乎没有东西, 但有全屏画布 (豆瓣 / 部分 SDK 的贴片广告)
        if (looksLikePaintedSplash(snap) && hasFullscreenCanvas(snap)) return "splash"
        return null
    }

    /** 青少年 / 未成年守护类文案。这几种说法覆盖了国内主流 App 的提示层 */
    private val TEEN_WORDS = listOf(
        "青少年", "未成年", "防沉迷", "成长守护", "健康系统", "适龄提示", "实名认证"
    )

    private fun hasTeenText(snap: NodeSnap): Boolean {
        var found = false
        fun walk(n: NodeSnap) {
            if (found) return
            val t = n.text ?: n.desc
            if (t != null && t.length <= 40 && TEEN_WORDS.any { t.contains(it) }) {
                found = true
                return
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return found
    }

    /** 全屏画布: 自绘开屏广告的典型载体 (整块 View / SurfaceView, 没有文字) */
    private fun hasFullscreenCanvas(snap: NodeSnap): Boolean {
        val screenArea = sceneW.toLong() * sceneH
        var found = false
        fun walk(n: NodeSnap) {
            if (found) return
            val b = n.bounds
            val area = b.width().toLong() * b.height().toLong()
            if (area >= screenArea * 70 / 100 && n.children.isEmpty()) {
                found = true
                return
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return found
    }

    /**
     * 开屏窗口内周期性重扫。
     * 开屏广告的「跳过」按钮在倒计时期间是禁用的, 必须反复尝试才能等到它生效。
     *
     * 节奏由 [nextSplashDelay] 动态决定 —— 没见过开屏特征就逐级放慢, 见过就拉回 400ms。
     * 窗口一结束就调用 [stopSplashScan], 顺手摘掉「内容变化」事件订阅:
     * 那是信息流里最密集的一类事件, 窗口外留着它纯属白烧电。
     */
    private fun startSplashScan() {
        // 原生规则不使用应用级周期巡检；真实事件、有限跟进与规则截止任务负责唤醒。
        if (hasNativeRules(sessionPkg ?: currentPkg)) {
            stopSplashScan()
            requestScan(false, null, true)
            return
        }
        splashScan?.let { handler.removeCallbacks(it) }
        setContentEvents(true)
        splashSceneSeen = false
        val task = object : Runnable {
            override fun run() {
                if (paused || !screenAwake()) {
                    stopSplashScan()
                    return
                }
                val now = System.currentTimeMillis()
                // 2026-11-29：先做内存终止判断，再读窗口；覆盖层不能无限续开屏定时器。
                if (disposed || settings.silentMode || splashDone || now - sessionStart > splashWindowMs) {
                    stopSplashScan()
                    return
                }
                // 通知栏拉下来 / 截屏浮窗盖着: 这一拍不扫, 但定时器继续 (收起后自动接上)
                if (activeWindowIsSystemUi()) {
                    handler.postDelayed(this, SPLASH_SCAN_MID_MS)
                    return
                }
                if (screenshotQuiet(now)) {
                    // 截屏只是短暂静默: 静默结束后接着扫, 不要白丢剩下的开屏窗口
                    handler.postDelayed(this, (screenshotQuietUntil - now).coerceAtLeast(200L))
                    return
                }
                // 本会话已经跳过开屏, 不用再高频重扫
                // 例外: 有「阅读页插页广告」规则的应用（夸克），开屏跳完之后广告还会来
                if (splashDone && !hasInappBrandRule(sessionPkg ?: "")) {
                    stopSplashScan()
                    return
                }
                if (now - sessionStart > splashWindowMs) {
                    stopSplashScan()
                    return
                }
                /*
                 * 主界面观察期到期：这 4.5 秒里没再出现任何开屏特征，是真的没广告了。
                 * 到这里才停扫 —— 之前进来就把定时器停掉，晚到的广告浮层全部错过
                 * （百度地图 / 爱奇艺实测：1.5 秒判主界面、2.5 秒才盖广告）。
                 */
                if (homeDetected && homeWatchUntil > 0L && now >= homeWatchUntil) {
                    stopSplashScan()
                    RunLog.i("HOME-STOP pkg=${sessionPkg ?: ""} 观察期结束仍无开屏特征, 停扫"
                    )
                    return
                }
                handler.postDelayed(this, nextSplashDelay(now))
                requestScan(false, null, false, allowLegacy = true)
            }
        }
        splashScan = task
        handler.postDelayed(task, FIRST_SCAN_DELAY_MS)
    }

    /** 下一次开屏扫描等多久 —— 取决于「这次到底有没有广告」 */
    private fun nextSplashDelay(now: Long): Long {
        val age = now - sessionStart
        val user = settings.scanIntervalMs.toLong().coerceAtLeast(30L)
        // 2026-11-29：退避阶段以maxOf设下限，避免默认300ms把900/1200/3000ms退避全部抵消。
        /*
         * 主界面判定后的低速观察期。
         *
         * 这时界面已经是首页，唯独可能「过几秒再盖一层广告」，所以只保留
         * 1.2 秒一拍的巡检。但一旦这一拍看见了开屏特征（splashSceneSeen 被
         * findSplashSkip 置位）就立刻回到正常节奏 —— 广告已经在屏幕上了，
         * 还按 1.2 秒一拍去找按钮就太慢，倒计时 3 秒内可能一次都点不到。
         */
        if (homeDetected && homeWatchUntil > 0L && !splashSceneSeen) {
            /*
             * 判了主界面之后，广告浮层仍可能盖上来（百度地图 / 爱奇艺 / 中国移动）。
             * 观察期本来就为此存在，问题只在节奏：1200ms 一拍，而中国移动 1.0 秒判主界面、
             * 广告 1.5 秒盖上来、2.5 秒播完 —— 一拍就跨过了整个广告期。
             * 头 3 秒按最快节奏走，之后才退回 1200ms 的低速观察。
             */
            val fast = now - sessionStart <= SPLASH_NO_BACKOFF_MS
            return if (fast) minOf(user, SPLASH_SCAN_FAST_MS) else maxOf(user, HOME_WATCH_INTERVAL_MS)
        }
        if (splashSceneSeen) {
            /*
             * 确认是开屏广告 → 抓紧扫, 尽快点到「跳过」。
             *
             * 但如果连着好几轮都一无所获 (idleScans 累加), 说明这套规则对这个应用无效 ——
             * 再快也没用, 反而把整个窗口烧成满负荷。这时候退到 900ms,
             * 保留「广告自己变了」时还能抓住的机会。
             */
            return if (idleScans >= 6) maxOf(user, 900L) else minOf(user, SPLASH_SCENE_MS)
        }
        return when {
            age < SPLASH_FAST_UNTIL_MS -> minOf(user, SPLASH_SCAN_FAST_MS)
            age < SPLASH_MID_UNTIL_MS -> maxOf(user, SPLASH_SCAN_MID_MS)
            /*
             * 4 秒还没见到任何开屏迹象: 基本可以认定这次没有开屏广告了。
             * 再往后只是「万一它晚点才弹」的保险, 3 秒巡检一次就够 —— 晚到的开屏
             * 通常会伴随新窗口 (TYPE_WINDOWS_CHANGED), 那条路会立刻把它抓回来。
             */
            age < 8_000 -> maxOf(user, SPLASH_SCAN_SLOW_MS)
            else -> maxOf(user, SPLASH_SCAN_IDLE_MS)
        }
    }

    /**
     * 候选为空时收掉开屏定时器 —— 但只在开屏窗口确实结束之后。
     * 窗口内保留定时器：新窗口事件会按 resetMatch 唤醒规则，下一轮候选可能就不空了。
     * 定时器每拍只做几十次布尔判断，不抓树，开销可以忽略。
     */
    private fun stopSplashScanIfIdle() {
        if (splashScan != null && System.currentTimeMillis() - sessionStart > splashWindowMs) {
            stopSplashScan()
        }
    }

    private fun stopSplashScan() {
        splashScan?.let { handler.removeCallbacks(it) }
        splashScan = null
        /*
         * 内容变化事件订阅要不要退。
         *
         * 一般应用窗口结束就退订 —— 那是信息流里最密集的事件，留着纯烧电。
         * 但装了「阅读页插页广告」规则的应用需要它：翻页就是内容变化，退订等于
         * 把这类规则废掉。订阅本身不耗电，耗电的是「每条事件都抓一次树」，
         * 而那条路上有 500ms 去抖（currentInterval），不是来一条抓一条。
         */
        // 用宽松判定：进小程序那一瞬 currentActivity 可能还是 LauncherUI，
        // 严格判定会当场退订，之后就再也不会补回来
        if (!wantsContentEvents(sessionPkg ?: "")) setContentEvents(false)
    }

    /**
     * 开关「内容变化」事件订阅。
     *
     * 无障碍事件是系统推给我们的, 每一条都要跨进程投递, 订阅了就没法"只看不处理" ——
     * 所以省电必须从订阅这一层做起, 而不是在回调里 early-return。
     * 开屏窗口内需要它 (广告常延时渲染), 窗口外完全不需要。
     */
    private fun setContentEvents(on: Boolean) {
        try {
            (service as? com.sheepskip.app.SkipService)?.setContentEvents(on)
        } catch (_: Exception) {}
    }

    /** 候选与reset共用页面范围；声明范围但Activity未知时保留用户要求的严格拒绝。 */
    private fun activityEligible(r: Rule, pkg: String, activity: String?): Boolean {
        if (r.isUnifiedGlobalSplash && !r.matchesGlobalApp(pkg, isSystemApp(pkg), isLauncher(pkg))) return false
        val props = r.nativeGlobalApps[pkg]
        val includes = props?.activityIds ?: r.activityIds
        val excludes = props?.excludeActivityIds ?: r.excludeActivityIds
        if (r.nativeScopeId != null && !r.isGlobal) {
            return NativeRuleRuntime.appActivityEligible(pkg, activity, includes, excludes)
        }
        if (activity == null) {
            /*
             * 读不到 Activity → 放行（2026-12-02 用户定板「走第一条」，对齐 GKD）。
             *
             * 原先是 `return includes.isNullOrEmpty()`，等于「声明了 activityIds 就必须
             * 先证明自己在目标页面」。2026-11-24 加这条是为了挡住微信搜索页那类误点，
             * 但它把「服务重连 + 应用已在前台且不切页面」这种正常场景一起判死：
             * 1202_004755 里微信原图组 60 条记录全是 activity_unknown / activity_mismatch。
             * GKD 的 AppRule.matchActivity 是 `activityId ?: return true`，
             * 读不到就不做页面判定，我们按用户选择对齐它。
             */
            return true
        }
        val short = if (activity.startsWith("$pkg.")) activity.substring(pkg.length) else activity
        fun hits(id: String) = activity == id || activity.endsWith(".$id") || activity.endsWith(id) ||
            short.startsWith(id) || activity.startsWith(id)
        return (includes.isNullOrEmpty() || includes.any(::hits)) && excludes.none(::hits)
    }

    private fun collectCandidates(pkg: String, now: Long, rememberEmptyContent: Boolean = false): List<Rule> {
        val revision = settings.revision.intValue
        val currentUserRules = userRules
        var canRememberEmpty = rememberEmptyContent && confirmedContentWindowId >= 0 && pkg == lastForegroundPkg
        /*
         * 选择器按应用惰性编译（2026-11-12）。
         *
         * 启动时不再把 4349 条规则全部编译一遍：一个应用只在自己成为前台时才用到
         * 自己那几十条规则，全局规则数量极少，第一次有应用进前台时顺带编译。
         * compile() 有 compileTried 短路，之后每轮只是几十次布尔判断。
         * BRAND-AUTO 现场点亮、用户临时改开关都不需要重载规则库，规则对象一直都在。
         */
        repo.gkdByApp[pkg]?.forEach { it.compile() }
        repo.lttByApp[pkg]?.forEach { it.compile() }
        val globalRules = globalRulesWithLabels()
        globalRules.forEach { it.compile() }
        repo.lttGlobal.forEach { it.compile() }
        val sessionAge = now - sessionStart
        /*
         * 【2026-11-18 F-130】不再读三大类开关（gkdSplash/gkdPopup/gkdInapp）：
         * 类型开关（isTypeEnabled）是唯一判据。三个字段保留在 Settings 里是因为
         * UI 的批量开关与设置导入导出仍在使用，引擎侧不再消费。
         */
        val lttOn = settings.lttEnabled
        /*
         * 【2026-11-25 删除「小程序容器窗口证据」豁免（用户实测两条误触的根因）】
         *
         * 原来这里维护一个 mpWindowOk：微信会话里读 focused 窗口的 title，
         * 只要 title 不含「微信」就当「当前在小程序容器里」，用来豁免 mp 组的
         * activityIds 判定（REJ6 / REJ6-NULL）。这条豁免被删掉了，原因有两条：
         *
         * ① 它**证明不了**自己在容器里。真机实测（15:45:20 / 15:48:17 两次复现）：
         *    微信主页 title=「微信」、小程序容器 title=**空串**、
         *    搜索页 title 也是**空串** —— 容器和搜索页这两者用 title 根本分不开。
         *    于是搜索页被当成容器，brand_wxmp_skip 进候选，
         *    在搜索历史里命中「跳过广告」(id=ci2 @Rect(123,856-327,924)) 并真的点了下去。
         *
         * ② 它**不需要**。真容器场景本来就能过：
         *    `AppBrandUI01` / `AppBrandLaunchProxyUI` / `AppBrandPluginUI`
         *    靠 REJ6 里的 `actShort.startsWith(aid)` 就匹配上了（实测在线日志确有
         *    `CLICK-OK act=com.tencent.mm.plugin.appbrand.ui.AppBrandUI01`）。
         *
         * 删掉之后：不能用窗口 title 猜页面（容器和搜索页的 title 都是空串，证明不了）。
         * 2026-12-02 用户定板「走第一条」完全对齐 GKD 之后，读不到 Activity 时
         * 不再拒绝规则（GKD 是 `activityId ?: return true`），误触改由包名、
         * 类型开关、语义闸与动作前检查兜底；微信搜索页误点的风险已由用户明确接受。
         */
        /*
         * 这个应用的「应用内广告」是不是由页面级动作（左滑翻页 / 返回关弹窗）接管。
         *
         * 是的话，订阅里那些「点一下关闭广告」的 INAPP 规则一律不进匹配队列：
         *  - 夸克订阅原本有两条（ad_close_layout_container / append_element_view_remove_ad_ll），
         *    在阅读页里点了没反应，默认冷却 3 秒就再点一次 —— 用户看到的「每 3 秒点一次的
         *    无效规则」就是它。更糟的是它们只在品牌左滑规则处于冷却的空档里抢到执行权，
         *    一次手势落在自绘广告容器上被当成点击，就直接跳进广告落地页（2026-11-07 反馈）。
         *  - 资源文件里已把 com.quark.browser 置空；这里再挡一层，订阅更新重新生成
         *    rules_gkd_inapp.json 也不会把这两条带回来。
         *
         * 【2026-11-18 F-116 已删除】pageLevelOwned 闸门（应用有 back/swipe 规则就
         * 屏蔽它所有 INAPP 点击类规则）按 GKD 对齐拍板移除——GKD 无此机制，全局/应用
         * 组靠同名抑制（disableIfAppGroupMatch，仍保留）。夸克等应用继续由
         * per-app 类型开关与「误触后拉黑」兜底。
         */
        val out = ArrayList<Rule>(96)
        /*
         * 【2026-11-18 F-121】同名 AppGroup 抑制（GKD RuleScopePolicy.globalDefaultOffReason
         * 的 SameNameAppGroup 分支）：该应用自己存在「开屏广告-xx」这类组时，
         * 「开屏广告-全局」默认不参与 —— 应用自己的组更精确，全局组是兜底。
         *
         * 判据取组名第一个破折号前的分类前缀（与 GkdJson5Converter.ruleType 的分类表同源）。
         * 与 disableIfAppGroupMatch（应用组**命中后**才抑制）互补：这里是**存在即抑制**。
         */
        val appGroupPrefixes: Set<String> = repo.gkdByApp[pkg]?.asSequence()
            ?.mapNotNull { it.groupName.takeIf { g -> g.isNotEmpty() }?.substringBefore('-') }
            ?.toHashSet() ?: emptySet()

        /*
         * 诊断（2026-11-21，一次性）：为什么某条规则没进候选。
         * 只对 id 里带 `:10:` 的（微信小程序开屏组）打印，避免刷屏。
         */
        /*
         * 版本门控（2026-11-23）。
         *
         * GKD 规则可以限定「只对这个版本区间生效」（versionCode.minimum/maximum、
         * versionName.pattern）。不判断的话，App 改版后旧规则会继续跑：
         * 要么点了没反应，要么点到别的位置 —— 用户看到的就是「规则失效」。
         *
         * 版本查询带 60 秒缓存（同一应用的规则会连着判很多次）；查不到版本
         * （已卸载、包名异常）时放行，不因为查不到就把规则拦死。
         */
        fun versionAllows(pkg: String, r: Rule): Boolean {
            if (!r.hasVersionRestrictions(pkg)) return true
            val now = System.currentTimeMillis()
            val at = pkgVerAt[pkg]
            var code: Int
            var name: String
            if (at != null && now - at < 60_000L) {
                code = pkgVerCode[pkg] ?: -1
                name = pkgVerName[pkg] ?: ""
            } else {
                code = -1; name = ""
                try {
                    val pi = service.packageManager.getPackageInfo(pkg, 0)
                    code = if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt()
                    else {
                        @Suppress("DEPRECATION")
                        pi.versionCode
                    }
                    name = pi.versionName ?: ""
                } catch (_: Exception) {
                }
                pkgVerCode[pkg] = code; pkgVerName[pkg] = name; pkgVerAt[pkg] = now
            }
            if (code < 0 && name.isEmpty()) return true
            return r.allowsVersion(pkg, code.takeIf { it >= 0 }, name.takeIf { it.isNotEmpty() })
        }

        fun reject(r: Rule, why: Int, structural: Boolean = false): Boolean {
            if (!structural) canRememberEmpty = false
            val reason = when (why) {
                1 -> "invalid_selector"
                2 -> "global_system_app"
                3 -> "global_same_name_group"
                4 -> "repository_disabled"
                5 -> "dormant"
                6 -> "activity_mismatch"
                7 -> "activity_excluded"
                8 -> "match_time_expired"
                9 -> "shared_maximum"
                10 -> "action_quota_or_cooldown"
                11 -> "shared_cooldown"
                12 -> "feed_blocked"
                13 -> "type_not_available"
                14 -> "switch_version_or_disabled_app"
                15 -> "group_maximum"
                16 -> "global_app_group_matched"
                18 -> "disabled_app"
                19 -> "version_mismatch"
                23 -> "learned_splash_expired"
                24 -> "failed_action_cooldown"
                25 -> "legacy_action_maximum"
                26 -> "prerequisite_not_ready"
                27 -> "match_delay"
                28 -> "activity_unknown"
                else -> "other"
            }
            RunLog.ruleRejected(pkg, sessionStart, r.id, why, reason, currentActivity,
                r.nativeScopeId != null, r.actionCount, r.nativeActionMaximum, (r.blockedUntil - now).coerceAtLeast(0L))
            if (debugDump && r.id.contains(":10:")) RunLog.i("REJ ${r.id} why=$why")
            return false
        }
        fun accept(r: Rule): Boolean {
            // 规则截止/动作续接只处理原生任务，不能顺带唤醒文字/品牌兜底再次读树。
            if (!externalScan && hasNativeRules(pkg) && r.nativeScopeId == null &&
                !wechatSplashDelayDue(r, pkg)) return false
            if (!r.valid) return reject(r, 1)
            /*
             * 【F-121】GKD 数据驱动零误触，两条默认关：
             *   1. 系统应用里全局规则不跑（v634 无 matchSystemApp）
             *   2. 应用存在同名组时全局组不跑（SameNameAppGroup）
             * 两者都只作用于 globalGroups（isGlobal），不影响用户显式开启的应用规则。
             */
            if (r.isUnifiedGlobalSplash) {
                if (!unifiedGlobalSplashAllowed(pkg, r)) return reject(r, 14, structural = true)
                // 同订阅专属组默认让位由 matchesGlobalApp 的原生范围统一决定。
            } else if (r.isGlobal) {
                if (isSystemApp(pkg)) return reject(r, 2)
                val prefix = r.groupName.substringBefore('-')
                if (prefix.isNotEmpty() && appGroupPrefixes.contains(prefix)) return reject(r, 3, structural = true)
            }
            /*
             * 品牌库声明的「按应用禁用」（2026-11-17）。
             *
             * 全局规则（开屏广告-全局）对所有应用共享同一批对象，不能物理剔除，
             * 只能在这里逐应用判定。搜书大师就是靠这条把
             * `gkd:global:0:1:0`（会点左下角「立即查看」= 广告落地页入口）挡掉的。
             */
            if (repo.isDisabledFor(pkg, r)) return reject(r, 4, structural = true)
            /*
             * P1 真休眠：达到 actionMaximum / 超过 matchTime 的规则直接从候选里消失，
             * 不再进 findAllBatch。以前只是每轮重新判一次「次数够没够」，规则还留在
             * 候选里被反复求值 —— 这就是「规则不休眠」比订阅全订更费电的地方。
             */
            /*
             * resetMatch='match'：界面从「不匹配」变「匹配」时重新唤醒。
             * 上一轮没命中的休眠规则，这一轮重新给一次配额。
             */
            /*
             * 新会话：上个会话留下的唤醒状态一律作废。
             *
             * 原来 `wakeAt` 只在为 0 时赋值，一条带 matchTime 的规则**第一次**被唤醒后
             * 就永久固定，过了窗口（订阅里常见 7~20 秒）直接 dormant，直到进程重启。
             * 表现就是「第一次能跳，之后同一个应用再也不动手」。
             *
             * 2026-11-14 中国移动实测：装完包第一轮就唤醒并过期，之后连测六轮
             * 全部 `candidates=11` 有、`MATCH` 无 —— 规则在候选里，但每次都被
             * matchTime 判死。这也解释了「百度地图跳几次就没了」的一半原因。
             *
             * 判据用 sessionStart：wakeAt 早于本次会话，就是上一个会话留下的。
             * actionCount 一并清零 —— GKD 默认 resetMatch='app'，配额本就按会话算。
             */
            if (r.nativeScopeId == null && sessionStart > 0L && r.wakeAt > 0L && r.wakeAt < sessionStart) {
                r.wakeAt = now
                r.dormant = false
                r.resetActionQuota()
            }
            val native = r.nativeScopeId != null
            /*
             * ★ activityIds 检查提到计时之前（2026-11-21，对齐 GKD 的关键一处）。
             *
             * 原来先 `wakeAt = now`、再判 matchTime、最后才判 activityIds ——
             * 结果是：规则一进候选就开始倒计时，即使当前页面根本不归它管。
             * 微信小程序第 10 组（activityIds 限定 appbrand、matchTime 10 秒）
             * 于是从「打开微信」那一刻开始烧，用户点开小程序时早过期，
             * 规则直接休眠、候选里根本没有它 —— 这就是「小程序不跳」的真正机制。
             *
             * GKD 的语义是「规则参与查询一段时间后休眠」，而「参与查询」的前提
             * 是当前页面属于这条规则。所以必须**先判页面归属、再起算**：
             * 不属于就返回，不设 wakeAt、不消耗时间窗。
             */
            /*
             * activityIds 在抓树之前就过滤（以前在匹配循环里才判，树已经抓完了）。
             * currentActivity 为空时保持宽松，不因读不到 Activity 而漏跳。
             *
             * 2026-11-14 小程序实测：微信小程序的窗口是 `AppBrandUI00`（末尾带序号），
             * 而订阅写的是 `.plugin.appbrand.ui.AppBrandUI`。原来的三条判据
             * (`==` / `endsWith(".$it")` / `endsWith(it)`) 一条都不成立 —— 整组规则
             * 因此从没进过候选（candidates=0）。GKD 用的是去包名的短名 + `startsWith`，
             * 这里补上这一条，两种写法都能命中。
             */
            /*
             * 只认「属于当前前台应用」的 Activity 名（2026-11-25）。
             *
             * currentActivity 是按事件更新、currentPkg 还会被 run() 顺手同步，
             * 两者能出现「包名已经是新的、类名还是上一个应用」的组合：
             * 17:27 实测 `TYPES pkg=cmb.pb` 之后紧跟
             * `REJ6 gkd:cmb.pb:10:0:0 act=com.xunlei.downloadprovider.launch.LaunchActivity`。
             * 那种值只会把 cmb.pb 自己的 activityIds 规则误拒（漏跳），
             * 所以归属包名对不上就按「读不到」处理 —— 2026-12-02 起读不到不再拒绝规则，
             * 而是按 GKD 的 `activityId ?: return true` 不做页面判定（见下方说明）。
             */
            val act = if (currentActivityPkg != null && currentActivityPkg != pkg) null else currentActivity
            if (native && !activityEligible(r, pkg, act)) {
                r.lastMatched = false
                return reject(r, if (act == null) 28 else 6, structural = act != null)
            }
            /*
             * Activity 读不到 → 放行（2026-12-02 用户定板「走第一条」，对齐 GKD）。
             *
             * 原先这里是 REJ6-NULL 分支：`!native && act == null && r.activityIds != null`
             * 直接 reject(28)。它来自 2026-11-24 的微信搜索页误点 —— 那一刻 act=null，
             * `brand_wxmp_skip`（锚点 [text^="跳过"]）在搜索历史的「跳过广告」上命中
             * 并真的点了下去。但 GKD 的 AppRule.matchActivity
             * （gkd-app/.../rule/AppRule.kt:39-45）第一句是 `activityId ?: return true`：
             * 读不到 Activity 就不做页面判定，规则照常参与匹配。
             *
             * 这条更严的闸把正常场景也判死了：服务重连时若应用已在前台、页面没有切换，
             * 系统不再发窗口事件，currentActivity 一直为空，所有带 activityIds 的规则
             * 整组失效。1202_004755 实测：微信原图组 60 条记录全是
             * activity_unknown / activity_mismatch，REJ6-NULL 2061 次。
             * 用户明确选择完全对齐 GKD、接受该误触风险，故改为放行。
             * act != null 时的 activityIds / excludeActivityIds 判定保持不变。
             */
            if (!native && act != null) {
                val aids = r.activityIds
                val actShort = if (pkg.isNotEmpty() && act.startsWith("$pkg.")) {
                    act.substring(pkg.length)
                } else act
                if (aids != null && aids.none {
                        act == it || act.endsWith(".$it") || act.endsWith(it) ||
                            actShort.startsWith(it) || act.startsWith(it)
                    }
                ) {
                    /*
                     * 诊断（2026-11-21）：`why=6` 一直出现但 WIN 日志里 activity 明明对得上，
                     * 这里把 accept 当场读到的 act 打出来，看它到底是什么（旧值？被覆盖？）。
                     *
                     * 2026-11-25：删掉这里的小程序容器豁免（原 mpExempt）。
                     * 理由同上面 act==null 那处：容器和搜索页的窗口 title 都是空串，
                     * 「标题不含微信」证明不了自己在容器里，反而把搜索页放行了。
                     * 真容器场景的 activityIds 本来就匹配得上（startsWith 短名），不需要豁免。
                     */
                    if (debugDump && r.id.contains(":10:")) {
                        RunLog.i("REJ6 ${r.id} act=$act actShort=$actShort aids=$aids")
                    }
                    return reject(r, 6, structural = true)
                }
                // 【F-120】excludeActivityIds：命中任一前缀 → 该页不进候选（抓树前过滤）
                val exAids = r.excludeActivityIds
                if (exAids.isNotEmpty() && exAids.any {
                        act == it || act.endsWith(".$it") || act.endsWith(it) ||
                            actShort.startsWith(it) || act.startsWith(it)
                    }
                ) return reject(r, 7, structural = true)
            }

            if (!ruleSwitchEnabled(pkg, r)) return reject(r, 14, structural = true)
            if (!versionAllows(pkg, r) || pkg in r.disabledApps) return reject(r, 14)
            if (native && r.resetMatch == "match" && !r.lastMatched) resetRuntimeRule(r, now)
            if (native) r.lastMatched = true
            if (r.wakeAt == 0L) r.wakeAt = now
            if (r.dormant) return reject(r, 5)
            if (native) {
                pendingActionDelays[r.actionState]?.let { pending ->
                    if (!pending.context.matches(pkg, pending.context.windowId, r.wakeAt, lastUserInputAt))
                        finishActionDelay(r)
                    else if (now >= pending.deadline) pending.due = true
                }
                if (!realEventScan && r.actionState in zeroCooldownCompleted) return reject(r, 10)
                val state = NativeRuleSchedule.state(r, now, subscriptionPreKeysReady(r, pkg),
                    pendingActionDelays[r.actionState]?.let { if (it.due) null else it.deadline },
                    ignoreMatchTime = r.category == RuleCategory.SPLASH &&
                        r.activityIds?.any { it.contains("appbrand") } == true)
                if (state.status != NativeRuleSchedule.Status.READY) {
                    if (r.category == RuleCategory.SPLASH &&
                        (state.status == NativeRuleSchedule.Status.MATCH_DELAY ||
                            state.status == NativeRuleSchedule.Status.ACTION_DELAY)) splashRuleWaiting = true
                    state.deadline?.takeIf {
                        state.status == NativeRuleSchedule.Status.MATCH_DELAY ||
                            state.status == NativeRuleSchedule.Status.ACTION_DELAY ||
                            (state.status == NativeRuleSchedule.Status.COOLDOWN &&
                                ((r.skipType == SkipType.FEATURE.key && realEventScan) ||
                                    (r.skipType != SkipType.FEATURE.key &&
                                        (r.nativeActionMaximum != null || it <= nativeActiveUntil(r)))))
                    }?.let(::scheduleRuleWake)
                    return reject(r, when (state.status) {
                        NativeRuleSchedule.Status.PREREQUISITE -> 26
                        NativeRuleSchedule.Status.MATCH_DELAY, NativeRuleSchedule.Status.ACTION_DELAY -> 27
                        NativeRuleSchedule.Status.TIMEOUT -> 8
                        else -> 10
                    })
                }
            }
            /*
             * matchTime 从**规则被唤醒**起算，不是从会话开始。GKD 官方语义是
             * 「参与查询一段时间后休眠此规则」，唤醒点由 resetMatch 决定。
             * 以前用 sessionAge：同一应用里翻几页、广告迟一点弹出来，规则就全过期了。
             */
            /*
             * 【2026-11-22 v74 用户拍板】微信小程序组豁免 matchTime（撤掉 10 秒休眠）。
             *
             * 订阅给小程序组写了 matchTime=10000，而容器复用 Activity 导致
             * 「重新进入」的重置点（GKD 的 matchReset）在我们的事件流里不可靠，
             * 休眠只会制造失明期 —— 用户明确要求撤掉。
             *
             * 安全性由双重闸兜住：①豁免只对 activityIds 含 appbrand 的 SPLASH 组；
             * ②进候选仍要过 REJ6-PASS（容器窗口证据）—— 微信主页 title=「微信」
             * 时 mpWindowOk=false，照常拒绝；③动作仍由选择器兜住（树里要有
             * 「跳过」或「广告+跳过」才点）。规则常驻候选只是查询成本，不是误点面。
             */
            val matchTime = if (native) r.nativeMatchTimeMs else r.matchTimeMs.takeIf { it > 0L }
            if (NativeRuleRuntime.matchExpired(now, r.wakeAt, if (native) r.matchDelayMs else 0L, matchTime)) {
                val mpNoSleep = r.category == RuleCategory.SPLASH &&
                    r.activityIds?.any { it.contains("appbrand") } == true
                if (!mpNoSleep) {
                    r.dormant = true
                    return reject(r, 8)
                }
                if (debugDump && r.id.contains(":10:")) {
                    RunLog.i("MATCH-TIME-EXEMPT ${r.id} 小程序组豁免 matchTime, 常驻候选")
                }
            }
            /*
             * actionMaximumKey 共享配额：同应用里相同 key 的规则（常跨组）共用
             * 一次配额。百度地图开屏组与定位权限组都是 key=0，合计只准点一次。
             */
            if (native && !nativeActionAllowed(r, pkg, now)) return reject(r, 10)
            val maxKey = r.actionMaximumKey
            if (!native && maxKey != null && r.actionMax > 0) {
                val sk = "$pkg|$maxKey"
                if ((sharedActionCount[sk] ?: 0) >= r.actionMax) {
                    r.dormant = true
                    return reject(r, 9)
                }
            }
            if (!native && r.actionMax > 0 && r.actionCount >= r.actionMax) {
                r.dormant = true
                return reject(r, 10)
            }
            // 旧格式保留其非原生的裸键桶；原生按订阅加载域绑定真实状态。
            if (!native) r.actionCdKey?.let {
                val sk = "$pkg|$it"
                val cd = r.actionCooldownMs(1_000L)
                if (now - (sharedLastActionAt[sk] ?: 0L) < cd) return reject(r, 11)
            }
            // 【F-116 已删】pageLevelOwned：不再按动作类型屏蔽 INAPP 点击类规则
            // 本会话已经判定过它是「信息流处置」类: 不必再抓树、再匹配
            if (r.id in sessionFeedBlocked) return reject(r, 12)
            // 这个应用根本没有这类规则 => 这条规则对它没有意义, 不必进入匹配队列。
            // 例: 一个只有弹窗规则的应用, 不该为「青少年弹窗 / 通知权限」去扫一遍界面。
            if (r.skipType.isNotEmpty() && !isTypeWorthRunning(r.skipType)) return reject(r, 13)
            /*
             * GKD 组级上限。整组在一次启动里最多 actionMaximum 次。
             * 全局组尤其重要: 它是"任何应用都能命中"的宽泛规则, 没有组级上限时
             * 一个应用一次启动能被点十几次 (每条规则各算各的)。
             */
            if (r.groupMax > 0 && r.groupName.isNotEmpty() &&
                (groupFireCount["$pkg|${r.groupName}"] ?: 0) >= r.groupMax
            ) return reject(r, 15)
            /*
             * GKD disableIfAppGroupMatch: 这个应用自己的同名组已经命中过, 全局组不再动作。
             * 少一层重复判断, 也少一次重复点击。
             */
            if (r.isGlobal && !r.isUnifiedGlobalSplash && r.disableIfAppGroupMatch.isNotEmpty() &&
                sessionMatchedGroups.any { it.contains(r.disableIfAppGroupMatch) }
            ) return reject(r, 16)
            // 每应用 x 每类型 的开关
            // 类型、组与订阅默认已由 ruleSwitchEnabled 统一准入。
            // 版本门控：这条规则不适用于当前安装的 App 版本（2026-11-23）
            if (!versionAllows(pkg, r)) return reject(r, 19)
            // 官方「该应用禁用全局规则」清单
            if (r.disabledApps.isNotEmpty() && r.disabledApps.contains(pkg)) return reject(r, 18)
            /*
             * 【2026-11-18 F-130 已删】原来的三大类开关 AND 判定：
             *   SPLASH -> if (!splash) return reject(r, 19)
             *   POPUP  -> if (!popup)  return reject(r, 20)
             *   INAPP  -> if (!inapp)  return reject(r, 21)
             *
             * 这是「用户开了某个类型却仍不生效」的主因：GKD 只有**一个开关维度**
             * （分类开关直接决定 group 是否进快照），我们却叠了「per-app 类型开关
             * AND 大类开关」两层。用户开了「功能类 / 评价提示 / 其他」，只要对应的
             * 大类没开，规则照样被毙。
             *
             * 按「规则库有的功能我们都要有」对齐：**类型开关（isTypeEnabled，
             * 5593 行）成为唯一判据**。三个大类开关（gkdSplash/gkdPopup/gkdInapp）
             * 仅保留在 UI 作批量快捷开关（写入类型开关），引擎不再读它们。
             */
            when (r.source) {
                RuleSource.LTT -> if (!lttOn) return reject(r, 22)
                else -> Unit
            }
            // matchTime 已在 accept 开头按 wakeAt 判定（GKD 规则唤醒语义），此处不再看 sessionAge
            /*
             * 固化出来的开屏规则只在开屏窗口内执行。
             * 它盯的是「跳过」这类很可能重复出现的控件, 一旦脱离启动那几十秒,
             * 同一个控件 id 在应用里可能指的是别的东西 —— 没有窗口约束就会乱点。
             */
            if (r.category == RuleCategory.SPLASH && r.source == RuleSource.USER &&
                r.note.startsWith("开屏自动固化") && sessionAge > scanWindowMs + 5_000
            ) return reject(r, 23)
            // 点击无效被拉黑的规则, 本会话不再尝试
            if (r.blockedUntil > now) return reject(r, 24)
            /*
             * 单会话硬上限。
             *
             * 李跳跳规则是「一条广告点一次」的语义, 一条规则在一个会话里连点十几次,
             * 只可能是它把普通界面认成了广告 —— 酷安那条 coolapk_card_view 就是这样:
             * 在信息流里反复命中, 每次都去点一个 close_view, 用户看到的是「左下角总被点」。
             * 宁可少点, 不能乱点。
             */
            if (r.source == RuleSource.LTT && r.actionCount >= 5) return reject(r, 25)
            return true
        }
        // 学习/手动规则优先, 然后 splash, popup, inapp
        for (r in learnedRules) if (r.pkg == pkg && accept(r)) out.add(r)
        for (r in currentUserRules) if (r.pkg == pkg && accept(r)) out.add(r)
        for (r in repo.gkdByApp[pkg].orEmpty()) if (accept(r)) out.add(r)
        for (r in repo.lttByApp[pkg].orEmpty()) if (accept(r)) out.add(r)
        for (r in globalRules) if (accept(r)) out.add(r)
        for (r in repo.lttGlobal) if (accept(r)) out.add(r)
        if (rememberEmptyContent) {
            emptyContentRevision = revision.takeIf { out.isEmpty() && canRememberEmpty }
            emptyContentRules = currentUserRules.takeIf { emptyContentRevision != null }
        }
        // 全局规则按分类排序: splash 最先
        /*
         * GKD priorityTime：唤醒后 N 毫秒内享有优先级（开屏组普遍写 10000）。
         * 只在**同级内**提前，不跨级 —— 左滑与手工品牌规则仍然最高，
         * 否则订阅里带 priorityTime 的规则会把它们挤掉，直接破坏零误触闸门。
         */
        val priorityAdj: (Rule) -> Int = { r ->
            if (r.priorityTimeMs > 0 && now - r.wakeAt in 0..r.priorityTimeMs) -1 else 0
        }
        out.sortBy {
            (when {
                it.isUnifiedGlobalSplash -> 4
                /*
                 * 左滑类规则必须排在**所有**规则之前。
                 *
                 * 阅读页广告页上同时存在应用自带的「关闭广告」容器节点
                 * （夸克的 ad_close_layout_container / rel_close），GKD 订阅里就有这么一条，
                 * 它会先命中、先点击、然后 `acted=true; break` —— 后面的规则本轮全没机会。
                 * 而那个容器实测点了没反应（CLICK-MISS，界面无变化），用户看到的就是
                 * 「停在广告页，什么也没发生」（2026-11-06 实测日志）。
                 *
                 * 左滑是这一页唯一有效的动作，优先级给到最高。
                 */
                it.actionKind == ActionKind.SWIPE_LEFT -> -2
                /*
                 * 手工品牌规则里的「返回」也是页面级处置（关掉整屏 H5 浮层），
                 * 同样要排在 GKD 那些点假关闭按钮的规则之前，否则先被 break 掉。
                 */
                /* 手工维护的品牌规则比订阅规则可靠：大麦订阅那条 `ak=clickCenter`
                 * 只派手势、点了没反应；手工规则可以用 ACTION_CLICK 先试真正的节点点击。
                 * 只提前「带选择器」的品牌规则，纯坐标规则仍然排在后面。 */
                it.id.startsWith("brand_") && it.compiled != null &&
                    (it.actionKind == ActionKind.BACK || it.actionKind == ActionKind.CLICK) -> -1
                /*
                 * 开屏类内部再分一档：**能读到按钮的（选择器）必须排在只能按位置点的前面**。
                 *
                 * 2026-11-09 迅雷实测：`1 | 跳过` 这个 TextView 在树里完整可读
                 * （vid=wm_splash_jump_tv，221x88），GKD 那条文案规则本该一点就中；
                 * 但「开屏自动固化」学出来的位置规则属于 USER 源，本来排在 GKD 之前，
                 * 于是每轮都是先按记忆位置点一下 —— 点不中、广告还在、这一轮就结束了，
                 * 用户看到的就是「迅雷有时跳不了」。位置是易漂移的估计值，选择器是硬证据，
                 * 硬证据必须优先。
                 */
                it.category == RuleCategory.SPLASH && it.compiled != null -> 0
                it.category == RuleCategory.SPLASH -> 1
                it.category == RuleCategory.POPUP -> 2
                else -> 3
            } * 10) + priorityAdj(it)
        }
        return out
    }

    /**
     * 用系统文字索引快查「这一屏有没有跳过字样」。
     *
     * 只需要一个是/否，不需要节点本身 —— 所以不持有返回的节点。
     * 查询抛异常时按「有」处理（返回 true），宁可多抓一棵树，不能因此漏跳。
     */
    private fun quickHasSkipText(root: AccessibilityNodeInfo): Boolean {
        for (kw in QUICK_SKIP_WORDS) {
            val hit = try {
                root.findAccessibilityNodeInfosByText(kw)
            } catch (_: Exception) {
                return true
            }
            if (!hit.isNullOrEmpty()) return true
        }
        return false
    }

    /**
     * 只认「跳过」语义的快查。
     *
     * [quickHasSkipText] 的词表里还有「关闭」，而页面上一个「关闭」按钮太常见
     * （小程序页、设置页都有）；拿它当「广告迹象」会让引擎每 300ms 抓一棵整树，
     * 反而把真正的广告拖慢。迟到的开屏广告一定有「跳过」字样，所以这条单独收紧。
     */
    private fun quickHasSkipWord(root: AccessibilityNodeInfo): Boolean {
        for (kw in QUICK_SKIP_ONLY_WORDS) {
            val hit = try {
                root.findAccessibilityNodeInfosByText(kw)
            } catch (_: Exception) {
                return true
            }
            if (!hit.isNullOrEmpty()) return true
        }
        return false
    }

    /**
     * 索引直点：用系统侧文字索引直接定位「跳过」并点掉，**不抓整棵树**。
     *
     * 为什么值得单独开一条路：
     *   1) 索引由无障碍服务维护、覆盖整棵树，**不受 TreeSnapshot 的 nodeLimit 截断**。
     *      2026-11-13 中国移动实测：广告就在屏幕上（截图右上角「2跳过」），连抓 5 次树
     *      全是 `total=130` —— 130 正是当时的 quickLimit，广告节点根本没进树。
     *   2) 一次查询几百微秒，比抓树（350~1000ms）便宜两个数量级，可以每一拍都问。
     *      李跳跳的 `findAccessibilityNodeInfosByText/ByViewId`、GKD 的 fastQuery，
     *      走的都是这条。我们此前只把它当「要不要抓树」的探针，拿到节点就 recycle 了。
     *
     * 安全边界比选择器更严 —— 它绕过了树结构判据，只能靠文案与尺寸把关：
     *   - 只在开屏会话前 [INDEX_SKIP_WINDOW_MS]，且这个应用确实开着开屏规则；
     *   - 只认「跳过 / 跳过 3 / 跳过广告 / Skip」这类短标签（见 [isSkipLabel]），
     *     「点击跳过」「跳过片头」这类正文不会命中；
     *   - 节点面积 ≤ 1/20 屏、必须 visibleToUser；
     *   - 点击一律走手势（[gestureAt]），与 clickNode 对跳过语义的处理一致 ——
     *     自绘按钮只认真实触摸，ACTION_CLICK 常被广告 SDK 吞掉。
     *
     * 返回 true 表示已经动过手，调用方应当结束本轮。
     */
    /**
     * 读 root 的专用线程与并发槽。
     *
     * Binder 调用**不可中断** —— 中断只会留下更糟的状态，所以只能「放弃等待」，
     * 不能「取消调用」。
     *
     * **槽位必须大于 1**。只有一个槽时，应用启动那次慢查询（实测 5.4 秒）会一直占着它，
     * 后面每一拍 `tryAcquire` 都失败、直接返回 null —— 等于放弃之后**再也没发出过新请求**。
     * 2026-11-13 对照 GKD 实测：它 1.9 秒就读到了 StartPageActivity 的树，
     * 靠的正是 4 个并发槽 + 超时放弃后重新发起。这里取 3，够用且比它保守。
     */
    private val rootExecutor get() = rootExecutorDelegate.value
    private val rootExecutorDelegate = lazy {
        java.util.concurrent.ThreadPoolExecutor(
            3, 3, 0L, java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.ArrayBlockingQueue<Runnable>(3),
            { r: Runnable -> Thread(r, "sheep-root").apply { isDaemon = true } }
        )
    }
    private val rootSlot: java.util.concurrent.Semaphore by lazy {
        java.util.concurrent.Semaphore(3)
    }

    /**
     * 带超时地读当前活动窗口的根节点。
     *
     * 为什么必须这么做 —— 2026-11-13 中国移动实测：
     * 应用启动那一刻主线程在渲染首页，`rootInActiveWindow` 这个 Binder 调用要等它应答，
     * **实测 5.4 秒**才返回；而开屏广告总共只播 1~2 秒。同步读等于每次都错过，
     * 更糟的是一次慢读会把后面的定时器全堵死（单飞 running 标志一直不释放）。
     *
     * 对照 GKD（gkd-kit/gkd `MatchNodeReader.kt`）：节点读取放进 4 个专用线程，
     * `future.get(500ms)` 超时即抛 `MatchNodeReadUnavailable` 放弃本轮，
     * 并明确 `cancel(false)` 不中断 Binder；并发槽满时直接拒绝，不排队。
     * 这里用同一套思路。
     */
    private fun startupWindowApp(pkg: String?): Boolean =
        pkg == "com.baidu.netdisk" || pkg == "com.greenpoint.android.mc10086.activity"

    private data class RootSnap(val node: AccessibilityNodeInfo, val pkg: String?,
        val windows: List<android.view.accessibility.AccessibilityWindowInfo>, val windowRootId: Int?)

    /**
     * 在专用线程里执行一次节点操作，最多等 [timeoutMs]。
     *
     * 关键点：**不只是 root**。`findAccessibilityNodeInfosByText`、
     * `getBoundsInScreen`、`packageName` 全是 Binder 调用，全都要等应用主线程应答。
     * 2026-11-13 实测：把 root 加了超时，可 `run()` 里紧接着的 packageName +
     * 索引查询还是把这一轮拖了 5.6 秒 —— 拦一个漏三个，等于没拦。
     * GKD 是整块 `MatchNodeReader.read { ... }` 包起来，这里照做。
     *
     * 槽位满时直接返回 null（不排队）：未完成的 Binder 调用已经给应用主线程加压了，
     * 再排更多只会更慢。GKD 的 4 个槽是同样道理。
     */
    private fun <T> readNodeWithTimeout(
        name: String,
        timeoutMs: Long = ROOT_READ_TIMEOUT_MS,
        diagnostic: DiagnosticWork? = null,
        block: () -> T
    ): T? {
        if (disposed || !rootSlot.tryAcquire()) {
            fallbackReadUnavailable = true
            return null
        }
        val task = java.util.concurrent.FutureTask<T?> {
            try {
                block()
            } catch (_: Exception) {
                null
            } finally {
                rootSlot.release()
            }
        }
        try {
            rootExecutor.execute(task)
        } catch (_: Exception) {
            rootSlot.release()
            fallbackReadUnavailable = true
            return null
        }
        if (diagnostic != null) RunLog.countWork(diagnostic)
        return try {
            task.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS).also {
                if (it == null) fallbackReadUnavailable = true
            }
        } catch (_: java.util.concurrent.TimeoutException) {
            fallbackReadUnavailable = true
            // 不中断：Binder 调用本身停不下来，中断只会留下更糟的状态
            task.cancel(false)
            if (diagnostic != null && RunLog.isEnabled()) {
                RunLog.sampleEvent("timeout:$diagnostic", 5_000L, "query.timeout",
                    "pkg" to currentPkg, "route" to diagnostic.key, "timeoutMs" to timeoutMs)
            }
            if (debugDump) RunLog.i("NODE timeout $name ${timeoutMs}ms")
            null
        } catch (_: Exception) {
            fallbackReadUnavailable = true
            null
        }
    }

    /**
     * 带超时地读当前活动窗口的根节点**和它的包名**。
     *
     * 为什么必须这么做 —— 2026-11-13 中国移动实测：
     * 应用启动那一刻主线程在渲染首页，`rootInActiveWindow` 这个 Binder 调用要等它应答，
     * **实测 5.4 秒**才返回；而开屏广告总共只播 1~2 秒。同步读等于每次都错过，
     * 更糟的是一次慢读会把后面的定时器全堵死（单飞 running 标志一直不释放）。
     *
     * 包名一起读，是因为 `root.packageName` 本身也是一次 IPC，单独读同样会被卡住。
     */
    private fun readRootWithTimeout(timeoutMs: Long = ROOT_READ_TIMEOUT_MS): RootSnap? =
        readNodeWithTimeout("root", timeoutMs, DiagnosticWork.ROOT_SUBMITTED) {
            /*
             * 先走窗口列表，再退回 rootInActiveWindow。
             *
             * `rootInActiveWindow` 要等「活动窗口」就绪（焦点 + 完成布局），
             * 应用启动期实测卡 5.4 秒；`windows[i].root` 直接取窗口自身的根节点，
             * 不等焦点。GKD 的 readRootAroundBlockedSystemUi 就是这么取窗口 root 的。
             * 两条都试一遍，谁先回来用谁 —— 这是唯一还没试过的读取路径。
             */
            /*
             * 窗口列表优先，取不到再退回 rootInActiveWindow。
             *
             * 2026-11-14 微信小程序对照实测（同一台机器、同一个小程序）：
             *   窗口列表优先  → `nodes=51`，树里有「跳过」，规则 MATCH
             *   rootInActiveWindow 优先 → `nodes=1`，空白占位节点
             * z39 曾把顺序反过来（误判成「取到了 systemui 的窗口」），
             * 结果把唯一验证过能用的路径改坏了，已回退。
             */
            val wins = windowList().orEmpty()
            val target = lastForegroundPkg
            val reuseRoot = startupWindowApp(target) && sessionStart > 0L &&
                System.currentTimeMillis() - sessionStart in 0 until splashWindowMs && !settings.captureEnabled
            var windowRootId: Int? = null
            fun readWindowRoot(w: android.view.accessibility.AccessibilityWindowInfo?): AccessibilityNodeInfo? =
                w?.root?.also { windowRootId = w.id.takeIf { id -> reuseRoot && id >= 0 && it.windowId == id } }
            val fromWindow = try {
                /*
                 * 第一优先：**目标应用自己的窗口**（按包名匹配）。
                 *
                 * 2026-11-16 ColorOS 焦点 bug：通知栏其实没展开
                 * （Statusbar 日志 shadeExpanded=false），但系统仍把「活动窗口」
                 * 算给通知栏（`mCurrentFocus=Window{... NotificationShade}`），
                 * 而且长时间不还 —— 屏幕上看就是一片黑（通知栏的黑底浮在上面），
                 * 引擎这边则表现为：拿到的树里根本没有目标 app 的任何东西，
                 * 表现为「跳不了」。
                 *
                 * 这种时候 `firstOrNull { it.isActive }` 拿到的正是通知栏的窗口。
                 * 所以先按包名找我们自己记着的目标应用 —— 它自己的广告浮层窗口
                 * 包名也是这个，一并命中；找不到再退回活动窗口。
                 */
                val mine = target?.let { p ->
                    if (!reuseRoot) readWindowRoot(wins.firstOrNull { windowPkgOf(it) == p })
                    else {
                        var ownedRoot: AccessibilityNodeInfo? = null
                        val owned = wins.firstOrNull { w ->
                            val hint = windowPackageHint(w)
                            if (hint != null) hint == p
                            else {
                                val probe = try { w.root } catch (_: Exception) { null }
                                (probe?.packageName?.toString() == p).also { if (it) ownedRoot = probe }
                            }
                        }
                        ownedRoot?.also { windowRootId = owned?.id?.takeIf { id -> id >= 0 && it.windowId == id } }
                            ?: readWindowRoot(owned)
                    }
                }
                /*
                 * 优先取「活动窗口」，不是「第一个 TYPE_APPLICATION」。
                 *
                 * GKD 的 readRootAroundBlockedSystemUi 就是 `firstOrNull { it.isActive }`
                 * （AndroidMatchHost.kt:646）。2026-11-14 对照实测：中国移动的开屏浮层
                 * 在窗口栈里 type 常常读成 -1（root=n），而第一个 TYPE_APPLICATION
                 * 拿到的是它底下的首页 —— 树里当然没有 video_time_skip。
                 */
                mine
                    ?: readWindowRoot(wins.firstOrNull { it.isActive })
                    ?: readWindowRoot(wins.firstOrNull {
                        it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION
                    })
            } catch (_: Exception) {
                null
            }
            val n = fromWindow
                ?: (try { service.rootInActiveWindow } catch (_: Exception) { null })
                ?: return@readNodeWithTimeout null
            RootSnap(n, n.packageName?.toString(), wins, windowRootId.takeIf { fromWindow != null })
        }


    /**
     * 窗口列表：**优先 `getWindowInfos()`**（API 30+），退回 `getWindows()`。
     *
     * 2026-11-16 对照 GKD 源码（gkd-app/.../AndroidMatchHost.kt:645
     * `readRootAroundBlockedSystemUi`）发现的差距：
     * GKD 用的是 `service.windowInfos`，我们一直用 `service.windows`。
     * 在部分 ROM（微信尤其明显）上，`getWindows()` 会**过滤掉被应用主动屏蔽的窗口**，
     * 而 `getWindowInfos()` 不会 —— 微信小程序的活动窗口正是被屏蔽的那一层，
     * 这就是「小程序广告跳不了、树只有 1 个节点」的原因。
     *
     * 两者返回类型相同（List<AccessibilityWindowInfo>），切换是安全的。
     */
    private fun windowList(): List<android.view.accessibility.AccessibilityWindowInfo>? {
        /*
         * `getWindowInfos()` 是 @hide 方法（公开 API 里只有 getWindows），
         * GKD 靠自己的 hidden-api 桩直接调；我们没有那套桩，用反射。
         *
         * 它属于 unsupported（灰名单）而非黑名单，反射调用只会被系统警告，不至于抛。
         * 真被拦掉就退回 getWindows()，行为与改动前一致。
         */
        try {
            windowInfosMethod?.let { m ->
                @Suppress("UNCHECKED_CAST")
                val r = m.invoke(service) as? List<android.view.accessibility.AccessibilityWindowInfo>
                if (!r.isNullOrEmpty()) return r
            }
        } catch (_: Throwable) {
        }
        return try {
            service.windows
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 窗口的包名。
     *
     * `AccessibilityWindowInfo.mPackageName` 是 @hide 字段，反射可读 ——
     * 好处是**不用取 root**（root 在被屏蔽窗口上可能拿不到内容，还会多一次 IPC）。
     * GKD 也是走隐藏 API 查窗口包名（IAccessibilityManager.getAccessibilityWindowPackage）。
     * 读不到时退回 root.packageName。
     */
    private fun windowPackageHint(w: android.view.accessibility.AccessibilityWindowInfo): String? = try {
        windowPkgField?.get(w) as? String
    } catch (_: Throwable) {
        null
    }

    private fun windowRoot(w: android.view.accessibility.AccessibilityWindowInfo,
        rootSnap: RootSnap? = null): AccessibilityNodeInfo? =
        readScanWindowRoot(w.id, rootSnap?.windowRootId, rootSnap?.node) {
            try { w.root } catch (_: Exception) { null }
        }

    private fun windowPkgOf(
        w: android.view.accessibility.AccessibilityWindowInfo,
        rootSnap: RootSnap? = null,
    ): String? {
        windowPackageHint(w)?.let { return it }
        if (rootSnap != null && w.id == rootSnap.windowRootId) return rootSnap.pkg
        return try {
            w.root?.packageName?.toString()
        } catch (_: Exception) {
            null
        }
    }

    /*
     * 【2026-11-22 已撤销 MpWatch 主动轮询】（v71 实测有害，已回滚）。
     *
     * GKD 没有「守望定时器」——它是事件驱动 + 每次事件到达时主动查一次窗口栈
     * （requestRoot → updateTopActivity）。我们试验的 300ms 轮询每 10 秒重建
     * 一次会话，把动作时机窗口（600ms 会话冷却 / 点击闸）反复重置，
     * 广告弹出时 FQ 命中十几次却一次点不出去（12:53 现场日志）。
     * 按用户指令：GKD 没有的机制我们也不加。
     * 现行机制回到事件驱动：每次候选计算时的 title 探测（mpWindowOk）+
     * 休眠唤醒（MP-REVIVE）+ 容器类名恢复写入（WINS-MP），均为事件内主动查询。
     */

    /**
     * 规则级索引快路径：按候选规则的 [IndexKey] 逐个查系统索引，命中就点，**树一次不碰**。
     *
     * 与 [tryIndexSkip] 的分工：后者是「没有规则时的通用文案兜底」，只查「跳过」；
     * 这里查的是**订阅规则自己的 id / 文案**，所以连 `[vid="video_time_skip"]`、
     * `[text*="跳过广告"]` 这类非通用文案也能走索引。
     *
     * 安全边界与整树路径一致，甚至更严：
     *   - 只在开屏会话窗口内、有 splash 类型、且过了冷却；
     *   - 生成 IndexKey 时就排除了层级/上下文/exclude/position/全局规则；
     *   - 命中节点仍要过可见性、面积 ≤1/20 屏、严格跳过语义三道；
     *   - 所有节点访问包在 [readNodeWithTimeout] 里，超时按「没查到」退回抓树。
     */
    /**
     * 索引路径的结果（2026-11-21 第 9 项重加，对齐 GKD「不自己抓树」）。
     *
     *   HIT    : 命中并已动作，调用方结束本轮；
     *   NO_HIT : 候选**全部可索引**、索引查过确实没有该元素 → 本轮结束，**不抓树**；
     *   CANNOT : 有候选无法索引（层级/上下文/位置/两段式动作）→ 才抓树。
     */
    private enum class IndexOutcome { HIT, NO_HIT, CANNOT, WAITING }

    private fun legacyIndexSafe(rule: Rule): Boolean =
        rule.valid && rule.actionKind == ActionKind.CLICK && rule.actionSelector == null &&
            rule.position == null && rule.indexKeys.isNotEmpty() && rule.compiled?.let {
                !LocalQuerySafety.requiresFullTree(it, matchRoot = rule.matchRoot == true,
                    requiresCompleteScope = rule.requiresTreeConditions)
            } == true

    private fun wechatSplashDelayDue(rule: Rule, pkg: String, windowId: Int? = null): Boolean {
        if (rule.id != "brand_wxmp_skip" || pkg != "com.tencent.mm" || rule.pkg != pkg ||
            rule.nativeScopeId != null || rule.category != RuleCategory.SPLASH) return false
        val pending = pendingActionDelays[rule.actionState] ?: return false
        val act = currentActivity ?: return false
        if (currentPkg != pkg || sessionPkg != pkg || currentActivityPkg != pkg ||
            !isMiniProgramAct(act) || !activityEligible(rule, pkg, act)) return false
        return pending.due && pending.context.matches(pkg, windowId ?: pending.context.windowId,
            rule.wakeAt, lastUserInputAt)
    }

    private fun tryRuleIndexSkip(
        root: AccessibilityNodeInfo,
        pkg: String,
        candidates: List<Rule>
    ): IndexOutcome {
        if (sessionStart == 0L) return IndexOutcome.CANNOT
        val now = System.currentTimeMillis()
        // 事件驱动：只在最近有界面事件的跟进窗口内走快路径（原来按会话开启后 5 秒），见 FOLLOW_UP_MS
        if (lastAnyEventAt <= 0L || now - lastAnyEventAt > FOLLOW_UP_MS) return IndexOutcome.CANNOT
        if (now - lastIndexSkipAt < INDEX_SKIP_COOLDOWN_MS) return IndexOutcome.CANNOT
        /*
         * 与固定词表兜底（tryIndexSkip）**双向让位**（2026-11-23）。
         *
         * 两条路都靠索引，但此前只有「文字兜底让规则」这半边：tryIndexSkip 里有
         * 2 秒 lastAutoActionAt 闸，而这里只有 1.2 秒冷却。
         * 实测记录：21:34:46.186 文字索引跳掉广告 → 21:34:47.527 规则索引又跳一次
         * （间隔 1.34s，绕过了 1.2s 冷却）。第一次已经把广告关掉，第二次落点就是
         * 刚出现的页面内容 —— 典型的「跳过了又多点一下」。
         * 这里补上同样的 2 秒让位，两条路同一支广告只会动手一次。
         */
        if (lastAutoActionAt > 0L && now - lastAutoActionAt < 2000L) return IndexOutcome.CANNOT
        // 2026-11-19：会话开头 600ms 内不点 —— 广告壳已在树里但 SDK 还没准备好接受点击，
        // 实测 age=4ms 点的第一下白点（手势 1.09s 才被消费），2 秒后第二下才关掉广告。
        if (sessionStart > 0L && now - actionAgeBase() < minActionAgeFloor()) return IndexOutcome.CANNOT
        /*
         * 类型闸门：有 `fastQuery: true` 的候选时不受 splash 限制。
         *
         * 订阅里 3866 条规则中有 2586 条标了 `fastQuery: true`（约 2/3），
         * 那是订阅方给出的承诺 —— 「这条保证能用 vid/text 系统索引定位」。
         * 原来这里只放行 splash 类型，于是这些弹窗 / 应用内规则即使标了也走不到
         * 快路径，只能整树抓，几百毫秒一次。
         *
         * 没有 fastQuery 候选时仍按老规矩只放行开屏 —— 非声明规则走索引一旦误点，
         * 代价比慢一点大得多。
         */
        val hasFastQuery = candidates.any { it.fastQuery }
        if (!hasFastQuery && "splash" !in activeTypes) return IndexOutcome.CANNOT
        // activityIds：与 accept() 同一套判据，读不到 Activity 时宽松放行
        // 全局规则不再一刀切排除：订阅里开屏广告大多是 globalGroups，全挡掉
        // 快路径就只剩几条 brand 规则。改为给全局键单独套四重锁（见 scanByRuleIndex）。
        val curAct = currentActivity
        val curActShort = if (pkg.isNotEmpty() && curAct != null && curAct.startsWith("$pkg.")) {
            curAct.substring(pkg.length)
        } else curAct
        fun indexSafe(r: Rule): Boolean = r.compiled?.let { selector ->
            !LocalQuerySafety.requiresFullTree(selector, matchRoot = r.matchRoot == true,
                requiresCompleteScope = r.requiresTreeConditions)
        } == true
        val ordered = orderedForQuery(candidates.filter { it.nativeScopeId == null }, pkg, now)
        val keys = ordered.asSequence()
            .takeWhile { it.nativeScopeId == null || (indexSafe(it) && it.indexKeys.isNotEmpty()) }
            .filter { r ->
                if (!r.valid || !indexSafe(r) || !subscriptionPreKeysReady(r, pkg) ||
                    (r.nativeScopeId != null && !nativeActionAllowed(r, pkg, now))
                ) return@filter false
                /*
                 * 【2026-11-24 GKD 语义：声明了 activityIds 就必须匹配，读不到不算匹配】
                 *
                 * 原来写的是 `aids == null || curAct == null || aids.any{...}` ——
                 * Activity 读不到时直接放行。微信搜索页转场瞬间 act=null，
                 * 于是「微信小程序开屏」那条（声明了三个 AppBrand Activity、
                 * 锚点 [text^="跳过"]）在搜索页被放行，命中了历史记录「跳过广告」
                 * 并真的点了下去（用户 22:54 实拍）。
                 *
                 * GKD 里 activityIds 是硬约束：对不上这条规则就不参与。
                 * 读不到 Activity 时无法证明自己在该页面 —— 一律不参与。
                 */
                if (r.category == RuleCategory.SPLASH &&
                    (sessionStart <= 0L || now - sessionStart > splashWindowMs)
                ) return@filter false
                val aids = r.activityIds
                aids == null || (curAct != null && aids.any {
                    curAct == it || curAct.endsWith(".$it") || curAct.endsWith(it) ||
                        (curActShort != null && (curActShort.startsWith(it) || curAct.startsWith(it)))
                })
            }
            .flatMap { r -> r.indexKeys.map { k -> IndexKeyRef(r.id, k, r.isGlobal, r.fastQuery) } }
            .distinctBy { it.key.kind.name + ":" + it.key.value + ":" + it.key.match.name }
            .take(16)   // 上限：极端情况下别让一串索引查询吃掉 400ms 超时预算
            .toList()
        if (keys.isEmpty()) {
            if (debugDump && candidates.isNotEmpty() && idxRuns == 0) {
                val detail = candidates.take(12).joinToString(" | ") { r ->
                    "${r.id.take(26)}:p=${r.pkg.isNotEmpty()} c=${r.category.name.take(1)} " +
                        "a=${r.actionKind.name.take(1)} x=${r.contextSelectors.size} " +
                        "e=${r.excludeSelector != null} i=${r.activityIds != null} " +
                        "o=${r.position != null} k=${r.indexKeys.size} " +
                        "sel=${r.matchSelector.take(40)}"
                }
                RunLog.i("IDX none candidates=${candidates.size} $detail"
                )
            }
            return IndexOutcome.CANNOT
        }
        /*
         * 频率限制：没广告时别每轮都查。
         *
         * 实测一个开屏会话会跑 14~17 轮，每轮查 N 个键累计约 50~90ms；
         * 而广告从出现到消失有 3~5 秒，500ms 一次完全够用。
         * 命中后由冷却（INDEX_SKIP_COOLDOWN_MS）接管，不会重复点。
         */
        val dueRule = ordered.firstOrNull()?.takeIf { wechatSplashDelayDue(it, pkg, root.windowId) }
        val queryKeys = if (dueRule == null) keys else keys.filter { it.ruleId == dueRule.id }
        if (queryKeys.isEmpty()) return IndexOutcome.CANNOT
        if (dueRule == null && now - lastRuleIdxAt < 500L) return IndexOutcome.CANNOT
        if (dueRule != null) queriedActionDelays.add(dueRule.actionState)
        lastRuleIdxAt = now
        val maxArea = sceneW.toLong() * sceneH / 20
        val t0 = System.currentTimeMillis()
        val result = readNodeWithTimeout("rule-index", INDEX_SKIP_TIMEOUT_MS, DiagnosticWork.INDEX_QUERY_SUBMITTED) {
            /*
             * 「这一屏确实有广告」的硬证据：树里查得到跳过类文字。
             * 全局键多为「跳过」文字，这次查询同时也是广告页的证据；
             * quickHasFullscreenNode 不能用 —— 每个应用都有全屏根节点，太宽。
             */
            val adEvidence = dueRule == null && quickHasSkipText(root)
            // 用非空包装区分「完成但查空」与读取超时，后者不允许兜底接管。
            listOfNotNull(scanByRuleIndex(root, pkg, queryKeys, maxArea, adEvidence, globalIndexFired))
        }
        val hit = result?.firstOrNull()
        if (result == null || hit != null) splashRuleMatched = true // 不能把未确认的硬失败或有目标当成正常查空。
        val cost = System.currentTimeMillis() - t0
        idxRuns++
        idxKeys += queryKeys.size
        idxCostMs += cost
        if (hit != null) idxHits++
        if (debugDump) {
            RunLog.i("IDX q=${queryKeys.size} hit=${hit != null} ms=$cost pkg=$pkg"
            )
        }
        if (hit == null) {
            /*
             * 没命中时决定要不要抓树：候选里还有无法索引的规则 → 必须抓树，
             * 否则那些规则永远没机会；全部可索引且查过确实没有 → 本轮结束，不抓树。
             */
            val noIdx = candidates.count { it.valid && (!indexSafe(it) || it.indexKeys.isEmpty()) }
            if (debugDump) RunLog.i("IDX miss pkg=$pkg 无索引候选=$noIdx")
            return if (noIdx == 0) IndexOutcome.NO_HIT else IndexOutcome.CANNOT
        }
        /*
         * 搜索页里 SystemIndex 直点一律静默（2026-11-19）。
         * 这条路径不走 doAction，之前所有搜索页闸门都绕得过去；
         * 上面的 scanByRuleIndex 已经按 vid 否掉搜索框/结果标题，这里是第二层。
         */
        if (isSearchActivity(currentActivity) || cachedSearchPage() || searchPageActive()) {
            RunLog.i("IDX-NO-SEARCH pkg=$pkg rule=${hit.second} 搜索页不直点")
            return IndexOutcome.CANNOT
        }
        RunLog.i("IDX-HIT pkg=$pkg rule=${hit.second} @${hit.first} " +
                "age=${System.currentTimeMillis() - sessionStart}"
        )
        // 与 tryIndexSkip 同一道竞态闸：广告层消失后不要按旧坐标点到底层页面
        if (!skipNodeStillAt(root, hit.first)) {
            RunLog.i("IDX-STALE pkg=$pkg rule=${hit.second} 目标节点已消失, 放弃手势 @${hit.first}")
            return IndexOutcome.CANNOT
        }
        val hitRuleId = hit.second.substringBefore('|')
        val hitLabel = hit.second.substringAfter('|', "")
        val idMatches = candidates.filter { it.id == hitRuleId }
        // 不能把一个订阅命中的坐标记到账面 ID 相同的另一个订阅上。
        if (idMatches.size > 1 && idMatches.any { it.nativeAlternativesId != null }) return IndexOutcome.CANNOT
        val hitRule = idMatches.firstOrNull()
        // 订阅可能有重复 ID：回查若落到需整树验证的规则，不能用索引坐标派发。
        if (hitRule != null && (!hitRule.valid || hitRule.requiresTreeConditions)) return IndexOutcome.CANNOT
        /*
         * 【2026-11-25 索引命中统一走 execute】
         *
         * 原来这条路径自己发手势、自己写记录：既不经过 doAction 的那一整套闸门
         * （输入框/搜索页/列表/危险文案/尺寸），也不经过 verifyAfterClick 的
         * 「关掉了没有」校验 —— 所以它既能误点（微信搜索页被点、拼多多点到
         * 个人中心），也会记假成功。现在只把坐标交给唯一出口，语义完全对齐。
         *
         * 没有现成的树，snap传null；2026-11-29按动作执行结果处理，不为消失证据补抓树。
         */
        if (hitRule != null) {
            return when (execute(
                hitRule, null, null, hit.first,
                sourceTag = "rule",
                descTag = "索引命中 ${hitLabel.ifEmpty { hitRuleId }}",
                matchedWindowId = root.windowId
            )) {
                ActionDispatch.ACCEPTED -> {
                    // 全局规则一次会话只放行一次，之后仍可走应用专属规则。
                    if (hitRule.isGlobal) globalIndexFired = true
                    lastIndexSkipAt = lastAutoActionAt
                    IndexOutcome.HIT
                }
                ActionDispatch.REJECTED -> IndexOutcome.CANNOT
                ActionDispatch.WAITING -> IndexOutcome.WAITING
            }
        }
        /*
         * 找不到规则对象（候选在这一拍被刷新掉了）：宁可放弃这一下。
         * 没有规则就没有 actionMaximum 记账，点下去等于无人负责的动作。
         */
        RunLog.i("IDX-LOSTRULE pkg=$pkg rule=$hitRuleId 候选已刷新, 放弃手势 @${hit.first}")
        return IndexOutcome.CANNOT
    }

    /** 一次系统索引查询（VID 要拼完整 viewIdResourceName） */
    private fun indexQuery(
        root: AccessibilityNodeInfo, pkg: String, k: IndexKey
    ): List<AccessibilityNodeInfo>? = try {
        when (k.kind) {
            IndexKind.VID -> {
                val full = if (k.value.contains(":id/")) k.value else "$pkg:id/${k.value}"
                root.findAccessibilityNodeInfosByViewId(full)
            }
            // ByText 同时检索 text 与 contentDescription
            IndexKind.TEXT, IndexKind.DESC ->
                root.findAccessibilityNodeInfosByText(k.value)
        }
    } catch (_: Exception) {
        null
    }

    /** 索引键 + 它属于哪条规则、是否声明了 fastQuery（2026-11-24 替代 Triple）。 */
    private data class IndexKeyRef(
        val ruleId: String,
        val key: IndexKey,
        val isGlobal: Boolean,
        val declared: Boolean
    )

    /** 索引扫描本体：只在超时线程里跑，返回值必须是纯数据，绝不能把节点带出去。 */
    private fun scanByRuleIndex(
        root: AccessibilityNodeInfo,
        pkg: String,
        keys: List<IndexKeyRef>,
        maxArea: Long,
        adEvidence: Boolean,
        globalFired: Boolean
    ): Pair<Rect, String>? {
        for (ref in keys) {
            val ruleId = ref.ruleId
            val k = ref.key
            val isGlobal = ref.isGlobal
            /*
             * 全局规则的四重锁（2026-11-14 用户确认「严格版」）：
             *   1) 开屏会话窗口内 —— tryRuleIndexSkip 开头已判
             *   2) 有明确广告证据 —— 树里查得到跳过类文字
             *   3) 节点小且在屏幕边缘 —— 下面的 maxArea + inCorner
             *   4) 一次会话只点一次 —— globalFired
             * 少任何一条都不查全局键，直接看下一个。
             */
            if (isGlobal && (!adEvidence || globalFired)) continue
            val hits = indexQuery(root, pkg, k)
            if (hits.isNullOrEmpty()) continue
            for (n in hits) {
                try {
                    if (!n.isVisibleToUser) continue
                    val t = n.text?.toString()?.trim().orEmpty()
                    val d = n.contentDescription?.toString()?.trim().orEmpty()
                    val anchorOk = when (k.kind) {
                        IndexKind.VID -> n.viewIdResourceName?.endsWith(k.value) == true
                        IndexKind.TEXT -> when (k.match) {
                            IndexMatch.EXACT -> t == k.value
                            IndexMatch.CONTAINS -> t.contains(k.value)
                            IndexMatch.PREFIX -> t.startsWith(k.value)
                            IndexMatch.SUFFIX -> t.endsWith(k.value)
                        }
                        IndexKind.DESC -> when (k.match) {
                            IndexMatch.EXACT -> d == k.value
                            IndexMatch.CONTAINS -> d.contains(k.value)
                            IndexMatch.PREFIX -> d.startsWith(k.value)
                            IndexMatch.SUFFIX -> d.endsWith(k.value)
                        }
                    }
                    if (!anchorOk) continue
                    if (!indexConstraintsOk(n, k.constraints, t)) continue
                    /*
                     * 零误触底线：索引只是「找得快」，不能因此放宽「什么才算跳过按钮」。
                     * 文字必须是严格跳过标签；纯 id 规则则要求 id 本身带 skip/close 语义
                     * （[vid="native_container"] 这类广告容器不会过这一关）。
                     */
                    /*
                     * 【2026-11-24 严格对齐 GKD：声明 fastQuery 的规则不再套「跳过文案」白名单】
                     *
                     * 原来这里只让「跳过/关闭」类文案通过，其余一律 continue。
                     * 后果：规则库里大量「分段广告」的第一步是点「广告」标签
                     * （如微信朋友圈/公众号广告、酷安信息流），锚点明明查到了却被丢掉，
                     * 用户看到的就是「规则在、永远不触发」。
                     *
                     * GKD 的 fastQuery 语义是「规则怎么写就怎么匹配」，没有这种白名单。
                     * 这里改为：规则自己声明了 fastQuery（fq:true / 订阅 fastQuery:true）时，
                     * 用它自己的锚点值作为 label；未声明的仍走白名单，保持原有零误触底线。
                     */
                    val label = when {
                        ref.declared && t.isNotEmpty() -> t
                        ref.declared && d.isNotEmpty() -> d
                        isSkipLabel(t) -> t
                        isSkipLabel(d) -> d
                        // 只放行明确的 skip 语义；iv_close 这类通用关闭按钮仍走原路径，
                        // 免得抢了内容页弹窗（popup）规则的动作
                        k.kind == IndexKind.VID && (
                            k.value.contains("skip", true) || k.value.contains("跳过")
                            ) -> k.value
                        else -> null
                    } ?: continue
                    /*
                     * 搜索页专属排除（2026-11-19 真机实证，这条路径此前绕过所有闸）。
                     *
                     * SystemIndex 直点（IDX-HIT）不走 doAction，所以输入框闸、列表闸、
                     * 搜索页闸全都拦不到它。酷安搜索历史胶囊实测：
                     *   IDX-HIT rule=brand_coolapk_skip|跳过广告 @Rect(99,507-295,573)
                     *   vid=search_result_text_view
                     * B站则是搜索条 search_fake_text 和结果标题 id=title。
                     * 这些 id 不可能是开屏跳过按钮，直接在这里否掉。
                     */
                    val vid0 = n.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
                    val cls0 = n.className?.toString().orEmpty()
                    if (n.isEditable || cls0.contains("EditText", true) ||
                        cls0.contains("AutoComplete", true)
                    ) continue
                    if (vid0.contains("search") || vid0 == "title" || vid0.endsWith("_title")) continue
                    val r = Rect()
                    n.getBoundsInScreen(r)
                    if (r.width() <= 0 || r.height() <= 0) continue
                    if (r.width().toLong() * r.height().toLong() > maxArea) continue
                    // 对齐 GKD 的尺寸闸：跳过按钮是小控件，搜索条/整行不是（2026-11-19）
                    if (sceneW > 0 && sceneH > 0 &&
                        (r.width() > sceneW * 0.5f || r.height() > sceneH * 0.2f)
                    ) continue
                    if (isGlobal && sceneW > 0 && sceneH > 0) {
                        val sx = (r.centerX() - sceneLeft).toFloat() / sceneW
                        val sy = (r.centerY() - sceneTop).toFloat() / sceneH
                        if (!inCorner(sx, sy)) continue
                    }
                    return Rect(r) to "$ruleId|$label"
                } catch (_: Exception) {
                } finally {
                    try { n.recycle() } catch (_: Exception) {}
                }
            }
        }
        return null
    }

    /** 查到节点后本地校验，不需要再遍历树 */
    private fun indexConstraintsOk(
        n: AccessibilityNodeInfo,
        cs: List<IndexConstraint>,
        text: String
    ): Boolean {
        val r = Rect()
        n.getBoundsInScreen(r)
        for (c in cs) {
            val ok = when (c) {
                IndexConstraint.Visible -> n.isVisibleToUser
                IndexConstraint.Clickable -> n.isClickable
                is IndexConstraint.MaxWidth -> r.width() < c.px
                is IndexConstraint.MaxHeight -> r.height() < c.px
                is IndexConstraint.MaxTextLen -> text.length < c.n
            }
            if (!ok) return false
        }
        return true
    }

    /**
     * 规则级索引直查：按规则里的控件 id 定位「跳过」节点，**不抓整树**。
     *
     * 借鉴 GKD 的查询路径：它用系统原生索引（findAccessibilityNodeInfosByViewId /
     * ByText）定位节点，节点引用由系统维护，不需要自己递归整棵树。
     * 我们原来只有「按 5 个固定文案查文字」这一条索引通道，规则库里大量
     * `[vid="xxx"]` 规则只能靠整树匹配 —— 整树一次 200+ 次 binder（300~1000ms），
     * 是开屏期最大的开销来源。
     *
     * 闸门与 [tryIndexSkip] 完全一致（会话 / 跟进窗口 / 冷却 / splash 类型 /
     * 面积 ≤1/20 屏 / 可见 / 严格跳过文案），命中不了就照旧走整树，语义不变。
     */
    private fun tryVidIndexSkip(root: AccessibilityNodeInfo, pkg: String): Boolean {
        if (sessionStart == 0L) return false
        val now = System.currentTimeMillis()
        if (lastAnyEventAt <= 0L || now - lastAnyEventAt > FOLLOW_UP_MS) return false
        if (now - lastIndexSkipAt < INDEX_SKIP_COOLDOWN_MS) return false
        // 2026-11-19：会话开头 600ms 内不点 —— 广告壳已在树里但 SDK 还没准备好接受点击，
        // 实测 age=4ms 点的第一下白点（手势 1.09s 才被消费），2 秒后第二下才关掉广告。
        if (sessionStart > 0L && now - actionAgeBase() < minActionAgeFloor()) return false
        /*
         * 本会话刚动过手就别再点第二次。
         *
         * 广告被跳掉后那个按钮就没了，第二次落点会落在别的元素上 —— 用户看到的是
         * 「多点了一次」（多余的震动），点到别的东西上就是误触。
         * 2026-11-15 实测：123 云盘跳完后连续震了好几次；迅雷原本能跳，改动后变成误触。
         * 留 2 秒窗口，「两段式广告」的第二段仍然能跳。
         */
        if (lastAutoActionAt > 0L && now - lastAutoActionAt < 2000L) return false
        if ("splash" !in activeTypes) return false
        // 输入法整包不扫（2026-11-19 对齐 GKD，兜底也不跑）
        if (imePackages.contains(pkg)) return false
        /*
         * 文字索引是「李跳跳式」兜底，必须受「全屏品牌广告」逐应用开关控制
         * （2026-11-19 用户定板）：关掉全屏品牌广告，这条兜底立刻失效。
         * 订阅规则（含开屏广告-全局）走的是规则层，不受这个开关影响。
         */
        if (!settings.isBrandAdapt(pkg)) return false
        // 订阅已有开屏规则的应用，不再走品牌文字兜底（GKD disableIfAppGroupMatch）
        if (subSplashCovered(pkg)) return false
        // 搜索页（搜索历史/热门搜索）里的「跳过」是历史词或结果标题，不是按钮（2026-11-19）
        if (isSearchActivity(currentActivity) || cachedSearchPage() || searchPageActive()) return false
        if (!settings.isAppEnabled(pkg)) return false
        val rules = repo.gkdByApp[pkg] ?: return false
        val vids = LinkedHashSet<String>()
        for (r in rules) {
            if (!r.valid) continue
            if (r.category != RuleCategory.SPLASH) continue
            val m = VID_RE.find(r.matchSelector) ?: continue
            val v = m.groupValues.getOrNull(1)?.trim().orEmpty()
            if (v.isNotEmpty()) vids.add(v)
        }
        if (vids.isEmpty()) return false
        // 名字里像跳过按钮的先查：命中概率最高，查询次数也压在最前面
        val ordered = vids.sortedByDescending { vidLooksLikeSkip(it) }.take(MAX_VID_QUERIES)
        val maxArea = sceneW.toLong() * sceneH / 20
        val hit = readNodeWithTimeout("vid-index-skip", INDEX_SKIP_TIMEOUT_MS) {
            scanVidIndex(root, pkg, ordered, maxArea)
        } ?: return false
        RunLog.i("INDEX-SKIP pkg=$pkg via=vid label=${hit.second} @${hit.first} " +
            "age=${System.currentTimeMillis() - sessionStart}"
        )
        lastAutoActionAt = System.currentTimeMillis()
        lastIndexSkipAt = lastAutoActionAt
        sessionActionDone = true
        if (!gestureAt(hit.first, windowId = root.windowId)) return false
        onSkip(
            SkipRecord(
                pkg = pkg,
                appVersion = com.sheepskip.app.data.AppVersions.of(service, pkg),
                appName = AppNames.get(service, pkg),
                time = lastAutoActionAt,
                category = "splash",
                matchDesc = "控件索引 ${hit.second}",
                ruleId = "vid:${hit.second}",
                /*
                 * 第 4 项（2026-11-21 重加）：这里是**控件 ID 索引**命中，不是文字兜底。
                 * 记录里要能区分 —— 前者按 vid 精确定位，后者是按「跳过」文案猜的，
                 * 排查误触时这两类意义完全不同。
                 */
                source = "index"
            ),
            true
        )
        return true
    }

    /** 索引扫描本体：只在超时线程里跑，返回纯数据（Rect + vid），不带节点出块。 */
    private fun scanVidIndex(
        root: AccessibilityNodeInfo,
        pkg: String,
        vids: List<String>,
        maxArea: Long
    ): Pair<Rect, String>? {
        for (vid in vids) {
            val hits = try {
                root.findAccessibilityNodeInfosByViewId("$pkg:id/$vid")
            } catch (_: Exception) {
                null
            }
            if (hits.isNullOrEmpty()) continue
            for (n in hits) {
                try {
                    if (!n.isVisibleToUser) continue
                    // 输入框里的「跳过」是搜索词，不是按钮（2026-11-19 酷安/B站实测定板）
                    if (n.isEditable) continue
                    val cls0 = n.className?.toString().orEmpty()
                    if (cls0.contains("EditText", ignoreCase = true) ||
                        cls0.contains("AutoComplete", ignoreCase = true)
                    ) continue
                    // B站的假搜索框是 TextView + vid search_fake_text，也得排除
                    val vid0 = n.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
                    if (vid0.contains("search")) continue
                    // 近祖先落在搜索框/输入框里也算（搜索联想词、历史词胶囊）
                    var anc = n.parent
                    var up = 0
                    var inSearch = false
                    while (anc != null && up < 3) {
                        val av = anc.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
                        val ac = anc.className?.toString().orEmpty()
                        if (av.contains("search") || ac.contains("EditText", true) ||
                            ac.contains("AutoComplete", true)
                        ) {
                            inSearch = true
                            break
                        }
                        anc = anc.parent
                        up++
                    }
                    if (inSearch) continue
                    val t = n.text?.toString()?.trim().orEmpty()
                    val d = n.contentDescription?.toString()?.trim().orEmpty()
                    val label = if (isSkipLabel(t)) t else if (isSkipLabel(d)) d else null
                    if (label == null) continue
                    val r = Rect()
                    n.getBoundsInScreen(r)
                    if (r.width() <= 0 || r.height() <= 0) continue
                    if (r.width().toLong() * r.height().toLong() > maxArea) continue
                    // 对齐 GKD 的尺寸闸：跳过按钮是小控件，搜索条/整行不是（2026-11-19）
                    if (sceneW > 0 && sceneH > 0 &&
                        (r.width() > sceneW * 0.5f || r.height() > sceneH * 0.2f)
                    ) continue
                    return Rect(r) to vid
                } catch (_: Exception) {
                } finally {
                    try { n.recycle() } catch (_: Exception) {}
                }
            }
        }
        return null
    }

    /**
     * 事件自带 source 作为另一条根。
     *
     * 2026-11-15 EVTDIAG 实测：微信 `rootInActiveWindow` 是 nodes=1 的空壳，
     * 但 AccessibilityEvent.source 是 children=25 的真实 ListView。
     * 之前所有抓树都从 root 出发，等于每轮都对着空壳跑规则。
     * 这里把 source 交给**同一套**文字索引闸门（会话 / 跟进窗口 / 冷却 /
     * splash 类型 / 严格短标签 / 面积 / 可见），不新增误触面。
     */
    fun onEventSource(src: AccessibilityNodeInfo, pkg: String) {
        if (pkg.isBlank()) return
        if (!tryIndexSkip(src, pkg, "event-source")) {
            /*
             * 索引直点没命中 → 用**系统通道**在事件来源上找规则目标。
             *
             * `AccessibilityEvent.source` 是系统给的真实窗口句柄 —— 微信那种
             * `rootInActiveWindow` 只是空壳（nodes=1）的情况，只有它能查到东西。
             * 这一步不需要抓树：索引查询在系统侧完成。
             */
            try {
                val cands = collectCandidates(pkg, System.currentTimeMillis())
                if (cands.isNotEmpty()) {
                    trySystemIndexOn(cands, listOf(src), pkg)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun tryIndexSkip(
        root: AccessibilityNodeInfo,
        pkg: String,
        via: String = "root"
    ): Boolean {
        /*
         * 第 5 项（2026-11-21 重加）：这个应用在「文字兜底排除名单」里时，
         * 固定词表索引一律不跑。
         *
         * 该函数当前**处于停用状态**（调用处已注释，原因见 run 里那段说明：
         * 用户 2026-11-20 反馈微信搜索页被点）。保留这个判断是为了将来
         * 重新启用时不会绕过拉黑名单。
         */
        if (!settings.canUseMiniProgramFallback(pkg) || settings.isWhitelisted(pkg) ||
            !isMiniProgramAct(currentActivity.orEmpty()) || unifiedGlobalSplashBlocked()) return false
        if (sessionStart == 0L) return false
        val now = System.currentTimeMillis()
        // 事件驱动：只在最近有界面事件的跟进窗口内走快路径（原来按会话开启后 5 秒），见 FOLLOW_UP_MS
        if (lastAnyEventAt <= 0L || now - lastAnyEventAt > FOLLOW_UP_MS) return false
        /*
         * 冷却：一次索引直点之后 [INDEX_SKIP_COOLDOWN_MS] 内不再动手。
         *
         * 2026-11-13 美团外卖实测：223ms 内连点两次同一位置
         * （21:42:42.323 与 .546，都是 Rect(1254,222-1352,288)）。
         * 第一次已经把广告关掉了，第二次落点下面已经是新页面的按钮 ——
         * 用户看到的就是「跳过了，但又多点一次，跳到别的页面」。
         * 索引查一次只要几百微秒，不设冷却就会每一拍都点。
         */
        if (now - lastIndexSkipAt < INDEX_SKIP_COOLDOWN_MS) return false
        // 2026-11-19：会话开头 600ms 内不点 —— 广告壳已在树里但 SDK 还没准备好接受点击，
        // 实测 age=4ms 点的第一下白点（手势 1.09s 才被消费），2 秒后第二下才关掉广告。
        if (sessionStart > 0L && now - actionAgeBase() < minActionAgeFloor()) return false
        /*
         * 本会话刚动过手就别再点第二次。
         *
         * 广告被跳掉后那个按钮就没了，第二次落点会落在别的元素上 —— 用户看到的是
         * 「多点了一次」（多余的震动），点到别的东西上就是误触。
         * 2026-11-15 实测：123 云盘跳完后连续震了好几次；迅雷原本能跳，改动后变成误触。
         * 留 2 秒窗口，「两段式广告」的第二段仍然能跳。
         */
        if (lastAutoActionAt > 0L && now - lastAutoActionAt < 2000L) return false
        if ("splash" !in activeTypes) return false
        // 输入法整包不扫（2026-11-19 对齐 GKD，兜底也不跑）
        if (imePackages.contains(pkg)) return false
        // 微信小程序保留独立授权，不借用普通应用的全局范围或专属组抑制。
        // 搜索页（搜索历史/热门搜索）里的「跳过」是历史词或结果标题，不是按钮（2026-11-19）
        if (isSearchActivity(currentActivity) || cachedSearchPage() || searchPageActive()) return false
        // 尺寸在调用线程算好，超时块里不碰任何非节点状态
        val maxArea = sceneW.toLong() * sceneH / 20
        /*
         * 整个「查索引 + 过滤 + 取 bounds」必须留在同一个超时块里。
         *
         * `findAccessibilityNodeInfosByText` 拿到的只是节点对象，后面每一次
         * `isVisibleToUser` / `text` / `getBoundsInScreen` 仍然是 IPC ——
         * 分开包等于没包（2026-11-13 实测：只给 root 加超时，这一串照样把一轮拖了 5.6 秒）。
         */
        val hit = readNodeWithTimeout("$via-index-skip", INDEX_SKIP_TIMEOUT_MS) {
            scanSkipByIndex(root, maxArea)
        } ?: return false
        /*
         * 派手势前再确认一次这个点上还有「跳过」节点（2026-11-19 拼多多实测）。
         *
         * 用户录屏：进拼多多约 5.5 秒，右下角「个人中心」被按下并跳转。
         * 本机复现日志：
         *   INDEX-SKIP label=跳过 2 @Rect(1167,2832-1377,2937) → GESTURE (1272,2884)
         * 广告的「跳过」正好在右下角；广告层一消失，同一个坐标底下就是底部导航标签。
         * 索引查到节点后按坐标派手势，中间没有任何复核，于是点到了底下的页面。
         *
         * GKD 用 fastQuery + 事件节点即时动作规避这类竞态；我们这里在唯一的
         * 派发出口前补一次轻量的文字索引复核，节点没了就不点（宁可漏跳）。
         */
        if (!skipNodeStillAt(root, hit.first)) {
            RunLog.i(
                "INDEX-STALE pkg=$pkg label=${hit.second} 跳过节点已消失, 放弃手势 " +
                    "@${hit.first}"
            )
            return false
        }
        RunLog.i("INDEX-SKIP pkg=$pkg via=$via label=${hit.second} @${hit.first} " +
                "age=${System.currentTimeMillis() - sessionStart}"
        )
        /*
         * 【2026-11-25 文字索引也走唯一出口】
         *
         * 它原来自己发手势 + 自己写记录，因此绕过了 doAction 的输入框/搜索页/列表/
         * 危险文案/尺寸闸，也绕过了 verifyAfterClick 的「关掉了没有」校验。
         * 现在复用兜底伪规则（`fallback:text`，TEXT 来源）交给 [execute]：
         * 记录里仍显示成「文字索引 xxx」/ source=text，长按仍可排除这个应用。
         * 每会话次数由 fallbackRule.actionCount + MAX_FIRE_PER_SESSION 管住，
         * 不再是原来那条独立的「执行完就记一条」的旁路。
         */
        textIndexRule.pkg = pkg
        return when (execute(
            textIndexRule, null, null, hit.first,
            sourceTag = "text",
            descTag = "文字索引 ${hit.second}",
            matchedWindowId = root.windowId
        )) {
            ActionDispatch.ACCEPTED -> {
                lastIndexSkipAt = lastTextHitAt
                true
            }
            ActionDispatch.REJECTED -> false
            ActionDispatch.WAITING -> true // 保持原有等待，不回落到另一条点击路径。
        }
    }

    /**
     * 索引扫描本体：只在 [readNodeWithTimeout] 的线程里跑，返回值必须是纯数据
     * （Rect + 文本），绝不能把节点带出超时块。
     */
    /** 派手势前复核：这个坐标上现在还有没有可见的、小尺寸的「跳过」节点 */
    private fun skipNodeStillAt(root: AccessibilityNodeInfo, r: Rect): Boolean {
        val cx = r.centerX()
        val cy = r.centerY()
        return readNodeWithTimeout("index-stale", INDEX_SKIP_TIMEOUT_MS) {
            var ok = false
            for (kw in arrayOf("跳过", "跳過", "skip", "Skip")) {
                val hits = try {
                    root.findAccessibilityNodeInfosByText(kw)
                } catch (_: Exception) {
                    null
                }
                if (hits != null) {
                    for (n in hits) {
                        try {
                            if (!n.isVisibleToUser) continue
                            val b = Rect()
                            n.getBoundsInScreen(b)
                            val vid = n.viewIdResourceName?.toString()?.lowercase().orEmpty()
                            if (b.contains(cx, cy) &&
                                (b.width().toLong() * b.height() < 500_000L ||
                                    vid.contains("skip") || vid.contains("close"))
                            ) {
                                ok = true
                                break
                            }
                        } catch (_: Exception) {
                        } finally {
                            try { n.recycle() } catch (_: Exception) {}
                        }
                    }
                }
                if (ok) break
            }
            ok
        } ?: false
    }

    private fun scanSkipByIndex(root: AccessibilityNodeInfo, maxArea: Long): Pair<Rect, String>? {
        for (kw in FAST_SKIP_TEXTS) {
            val hits = try {
                root.findAccessibilityNodeInfosByText(kw)
            } catch (_: Exception) {
                null
            }
            if (hits.isNullOrEmpty()) continue
            /*
             * 同一关键词里若出现了搜索框（vid 含 search / EditText），说明「跳过/跳过广告」
             * 是搜索框里的查询词或搜索历史联想词（2026-11-19 B站实测：search_fake_text
             * 与历史胶囊 text 都是「跳过广告」）。整组否掉，别点历史词跳进搜索。
             */
            var searchBoxSeen = false
            for (h in hits) {
                try {
                    val hv = h.viewIdResourceName?.toString()?.lowercase().orEmpty()
                    val hc = h.className?.toString().orEmpty()
                    if (hv.contains("search") || hc.contains("EditText", true) ||
                        hc.contains("AutoComplete", true)
                    ) {
                        searchBoxSeen = true
                        break
                    }
                } catch (_: Exception) {
                }
            }
            if (searchBoxSeen) {
                for (h in hits) { try { h.recycle() } catch (_: Exception) {} }
                continue
            }
            for (n in hits) {
                try {
                    if (!n.isVisibleToUser) continue
                    // 输入框里的「跳过」是搜索词，不是按钮（2026-11-19 酷安/B站实测定板）
                    if (n.isEditable) continue
                    val cls0 = n.className?.toString().orEmpty()
                    if (cls0.contains("EditText", ignoreCase = true) ||
                        cls0.contains("AutoComplete", ignoreCase = true)
                    ) continue
                    // B站的假搜索框是 TextView + vid search_fake_text，也得排除
                    val vid0 = n.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
                    if (vid0.contains("search")) continue
                    // 近祖先落在搜索框/输入框里也算（搜索联想词、历史词胶囊）
                    var anc = n.parent
                    var up = 0
                    var inSearch = false
                    while (anc != null && up < 3) {
                        val av = anc.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
                        val ac = anc.className?.toString().orEmpty()
                        if (av.contains("search") || ac.contains("EditText", true) ||
                            ac.contains("AutoComplete", true)
                        ) {
                            inSearch = true
                            break
                        }
                        anc = anc.parent
                        up++
                    }
                    if (inSearch) continue
                    val t = n.text?.toString()?.trim().orEmpty()
                    val d = n.contentDescription?.toString()?.trim().orEmpty()
                    val label = if (isSkipLabel(t)) t else if (isSkipLabel(d)) d else null
                    if (label == null) continue
                    val r = Rect()
                    n.getBoundsInScreen(r)
                    if (r.width() <= 0 || r.height() <= 0) continue
                    if (r.width().toLong() * r.height().toLong() > maxArea) continue
                    // 对齐 GKD 的尺寸闸：跳过按钮是小控件，搜索条/整行不是（2026-11-19）
                    if (sceneW > 0 && sceneH > 0 &&
                        (r.width() > sceneW * 0.5f || r.height() > sceneH * 0.2f)
                    ) continue
                    return Rect(r) to label
                } catch (_: Exception) {
                } finally {
                    try { n.recycle() } catch (_: Exception) {}
                }
            }
        }
        return null
    }

    /**
     * 「跳过」类短标签的严格判定：宁可漏，不可错。
     *
     * 只接受整串就是跳过语义的短标签。正文里的「点击跳过」「跳过片头」在长度或
     * 后缀上就过不去 —— 这是这条路径唯一的结构性防线，必须收紧。
     */
    private fun isSkipLabel(s: String): Boolean {
        if (s.isEmpty() || s.length > 8) return false
        if (s == "跳过" || s == "跳過" || s == "跳过广告" || s == "跳過廣告" ||
            s == "关闭广告" || s == "關閉廣告"
        ) return true
        if (s.equals("skip", ignoreCase = true)) return true
        // 跳过3 / 跳过 3s / 跳过 5 秒
        for (p in arrayOf("跳过", "跳過")) {
            if (s.startsWith(p)) {
                val rest = s.removePrefix(p).trim()
                return rest.isEmpty() || rest.first().isDigit()
            }
        }
        /*
         * 数字在前：`2 跳过` / `3s 跳过` / `02 跳过`。
         *
         * 2026-11-14 中国移动实测：跳过按钮的文案是「2 跳过」「1 跳过」，
         * 数字在文字前面。上面那条只认「跳过开头」，于是这个节点在树里、
         * 位置也固定（右上角 Rect(1138,138-1383,245)），索引直点却从来没试过它 ——
         * 表现为「节点明明都在，就是不跳」，而 GKD 用同一条文字索引一次就跳掉了。
         */
        for (p in arrayOf("跳过", "跳過")) {
            if (s.endsWith(p)) {
                val head = s.removeSuffix(p).trim()
                if (head.isEmpty()) return false
                val digits = head.removeSuffix("s").removeSuffix("S")
                    .removeSuffix("秒").trim()
                return digits.isNotEmpty() && digits.all { it.isDigit() }
            }
        }
        return false
    }

    /**
     * 命中点的附近有没有**别的可点元素**。
     *
     * 这是「跳过文字碎片」闸门的精确判据：123云盘那次真正危险的是碎片下面压着
     * 一条可点的广告横幅，手势落上去会穿透过去；小程序的开屏角标附近只有广告层本身，
     * 点它是对的。
     *
     * 看法：从命中节点的父容器往下找两层，找**与命中点有重叠**、且**可点**的其它节点。
     * 找到就说明「点下去会穿透到它」→ 该拦。
     */
    private fun hasClickableNeighbor(target: NodeSnap): Boolean {
        val scope = target.parent ?: return false
        val tb = target.bounds
        if (tb.width() <= 0 || tb.height() <= 0) return false
        fun walk(n: NodeSnap, depth: Int): Boolean {
            if (depth > 2) return false
            for (c in n.children) {
                if (c !== target && c.clickable && c.enabled) {
                    val b = c.bounds
                    if (b.width() > 0 && b.height() > 0 && Rect.intersects(tb, b)) return true
                }
                if (walk(c, depth + 1)) return true
            }
            return false
        }
        return walk(scope, 0)
    }

    /**
     * 快查的第二问：这一屏有没有「占满整屏」的可见节点。
     *
     * 只按文字快查会漏掉一整类开屏广告 —— 淘宝 / 京东这类投放素材把「跳过」二字
     * 画在画布上，无障碍树里一个跳过字样都读不到，但广告容器本身是可见的。
     * 2026-11-11 百度网盘实测：`fl_ad_container` 全屏可见（0,0-1440,3168），
     * 里面只有一个「查看详情」节点，跳过按钮是自绘的。只按文字否决的后果是
     * 「广告明明在屏幕上，引擎却认定这一屏什么都没有」，整棵树都不抓，一次都不扫。
     *
     * 所以只要有这么一块全屏节点，就老老实实抓全树。
     * 只走 root 往下三层（通常不到 15 次 getChild），比抓一棵 800 节点的树便宜一个数量级。
     */
    private fun quickHasFullscreenNode(root: AccessibilityNodeInfo): Boolean {
        val screenArea = sceneW.toLong() * sceneH
        val budget = intArrayOf(30)
        fun walk(n: AccessibilityNodeInfo?, depth: Int): Boolean {
            if (n == null || budget[0] <= 0) return false
            budget[0]--
            val b = Rect()
            try { n.getBoundsInScreen(b) } catch (_: Exception) { return false }
            if (b.width().toLong() * b.height().toLong() >= screenArea * 85 / 100) return true
            if (depth >= 2) return false
            val count = try { n.childCount } catch (_: Exception) { 0 }
            for (i in 0 until count) {
                val c = try { n.getChild(i) } catch (_: Exception) { null } ?: continue
                if (walk(c, depth + 1)) return true
            }
            return false
        }
        return try { walk(root, 0) } catch (_: Exception) { false }
    }

    /**
     * 目标是不是「信息流处置类」控件（不感兴趣 / 屏蔽 / 投诉 / 更多菜单）。
     * 是就一律不点，理由见 FEED_ACTION_WORDS。
     */
    private fun isFeedAction(n: NodeSnap?): Boolean {
        if (n == null) return false
        val t = n.text ?: ""
        val d = n.desc ?: ""
        if (t.isNotEmpty() && FEED_ACTION_WORDS.any { t.contains(it) }) return true
        if (d.isNotEmpty() && FEED_ACTION_WORDS.any { d.contains(it) }) return true
        val v = n.vid?.lowercase() ?: ""
        if (v.isNotEmpty() && FEED_ACTION_IDS.any { v == it || v.endsWith("_$it") }) return true
        return false
    }

    /**
     * 这个节点（或它的近祖先）是不是输入框。
     *
     * 2026-11-19 用户实测：在酷安 / B站 搜索框里输入「跳过」，会一直被自动点击。
     * 根因就是规则里的 `[text^="跳过"]` 把输入框里的关键词当成了跳过按钮 ——
     * 输入框本身 clickable，点一下只是拿焦点，于是每一拍都「命中」。
     */
    private fun isInputNode(n: NodeSnap?): Boolean {
        var cur = n
        var up = 0
        while (cur != null && up < 3) {
            val cls = cur.className ?: ""
            if (cls.contains("EditText", ignoreCase = true) ||
                cls.contains("AutoComplete", ignoreCase = true) ||
                cls.contains("TextInputEdit", ignoreCase = true)
            ) return true
            val v = cur.vid?.lowercase() ?: ""
            if (v.contains("edit") || v.contains("input_text")) return true
            /*
             * 「搜索框」不一定是 EditText（2026-11-19 B站实测）。
             *
             * B站搜索页顶部是个假输入框：`TextView` + vid `search_fake_text`，
             * 点它只是跳进搜索页。原判据只认 `search_input`，漏掉了它，于是
             * 全局开屏规则与文字索引都把「跳过」查询词当成按钮点。
             * 只要 vid 落在 search 语义下，就当输入区域处理。
             */
            if (v.contains("search")) return true
            cur = cur.parent
            up++
        }
        return false
    }

    /** 当前页是不是搜索页（靠 Activity 名判断，最稳） */
    private fun isSearchActivity(act: String?): Boolean {
        if (act.isNullOrEmpty()) return false
        val a = act.lowercase()
        /*
         * 微信的搜索页是 FTSMainUI / FTSSearchUI（Full Text Search），
         * 名字里既没有 search 也没有 sousuo —— 用户在微信里搜「跳过」时，
         * 结果列表里的「跳过」字样会被文字路径当成按钮（2026-11-20 实测）。
         * 2026-11-21 重加（源码事故后从 1.5 底座恢复时补齐）。
         */
        return a.contains("search") || a.contains("sousuo") ||
            a.contains(".fts") || a.contains("ftsui") || a.contains("ftsbrowse")
    }

    /**
     * 这一屏是不是「专用搜索页」。
     *
     * 2026-11-19 补：只靠 Activity 名不够 —— B站搜索页是
     * `com.bilibili.search2.main.BiliMainSearchActivity`，但引擎可能还记着 MainActivityV2
     * （搜索页不抛窗口状态事件）。结构判据补上：搜索历史 / 热门搜索 / 大家都在搜
     * 是搜索页独有的文本，首页的搜索栏不会有这些。
     */
    private fun looksLikeSearchPage(snap: NodeSnap?, act: String?): Boolean {
        if (isSearchActivity(act)) return true
        var found = false
        fun walk(n: NodeSnap, d: Int) {
            if (found || d > 7) return
            val t = n.text?.trim().orEmpty()
            if (t in SEARCH_PAGE_TEXTS) {
                found = true
                return
            }
            val v = n.vid?.lowercase() ?: ""
            if (n.focused && (n.className?.contains("EditText", true) == true || v.contains("search"))) {
                found = true
                return
            }
            /*
             * 假搜索框里有「查询词」也算搜索态，不看焦点（2026-11-19 B站实测）。
             *
             * B站 `search_fake_text` 是 TextView，收起输入法后失去焦点，但 text 仍是
             * 上次的查询词「跳过广告」。同时搜索历史里也有一枚「跳过广告」胶囊，
             * 索引直点（INDEX-SKIP）就会点它。首页那个假搜索框 text 为空（只有 hint），
             * 不会误判成搜索页，开屏规则不受影响。
             */
            if (t.isNotEmpty() && v.contains("search")) {
                found = true
                return
            }
            for (c in n.children) {
                walk(c, d + 1)
                if (found) return
            }
        }
        snap?.let { walk(it, 0) }
        if (found && debugDump) RunLog.i("SEARCH-PAGE act=$act 判定为专用搜索页, 开屏规则静默")
        return found
    }

    private val SEARCH_PAGE_TEXTS = setOf(
        "搜索历史", "热门搜索", "搜索发现", "猜你想搜", "大家都在搜", "历史搜索",
        // 微信「搜索指定内容 / 最近搜索」、夸克/百度系「搜索记录」等（2026-11-21 重加）
        "搜索指定内容", "最近搜索", "搜索记录", "常搜内容", "搜索服务"
    )

    /**
     * 上一轮树里判定出的「搜索页」结论。
     *
     * 索引直点发生在抓树**之前**（省电），拿不到 NodeSnap，所以用它上一轮的结论。
     * 搜索页通常会被事件连续扫好几轮，第一轮漏过、第二轮就会静默。
     */
    private var lastSearchPage = false
    private var lastSearchPageAt = 0L
    private fun cachedSearchPage(): Boolean =
        lastSearchPage && System.currentTimeMillis() - lastSearchPageAt < 5_000L
    /**
     * 一旦判定过「这是搜索页」，本次会话就一直按搜索页处理（2026-11-19 B站实测）。
     *
     * 用户输入关键词之后，「搜索历史/热门搜索」这些标签会消失，5 秒缓存也会过期，
     * 于是开屏规则重新放行、过一会儿又自己点了结果里的「跳过」。
     * 搜索页之后不会再出现真正的开屏广告，锁到会话结束是安全的；换应用/重建会话即重置。
     */
    private var searchPageLatched = false
    private var searchPageLatchedPkg = ""
    /** 只要还在这个应用里，搜索页判定就一直有效（Activity/会话重建都不会解锁） */
    private fun searchPageActive(): Boolean =
        searchPageLatched && searchPageLatchedPkg == (currentPkg ?: "")

    /** 这一屏有没有「正在搜索 / 正在编辑」的迹象（真输入框或假搜索框里有文字） */
    private fun hasTypedInput(snap: NodeSnap?): Boolean {
        var found = false
        fun walk(n: NodeSnap, depth: Int) {
            if (found || depth > 7) return
            val cls = n.className ?: ""
            val v = n.vid?.lowercase() ?: ""
            val hasText = !n.text.isNullOrBlank()
            if (hasText && (cls.contains("EditText", ignoreCase = true) ||
                    (v.contains("search") && v.contains("text")))
            ) {
                found = true
                return
            }
            for (c in n.children) {
                walk(c, depth + 1)
                if (found) return
            }
        }
        snap?.let { walk(it, 0) }
        return found
    }

    /**
     * 目标是否位于一个**可滚动列表**里。
     *
     * 这是区分「弹窗」和「信息流内容」最可靠的结构判据:
     *   弹窗 —— 一个 Dialog / 悬浮层，父链上没有 RecyclerView / ScrollView；
     *   信息流 —— 卡片、评论、广告位，往上数几层一定能遇到 scrollable=true 的容器。
     *
     * 实测两个事故都落在这条线上: B 站首页的「广告」卡片、微博评论区的广告处置面板，
     * 命中的节点都在 recyclerview 里；而真正该关的权限弹窗、青少年弹窗都不在。
     */
    private fun insideScrollable(n: NodeSnap?): Boolean {
        var cur = n?.parent
        var up = 0
        var hasScroll = false
        var hasWebView = false
        while (cur != null && up < 30) {
            if (cur.scrollable) hasScroll = true
            if (cur.className?.contains("WebView") == true) hasWebView = true
            cur = cur.parent
            up++
        }
        /*
         * WebView 里的滚动容器不算「信息流」。
         *
         * 这条判据本来是为原生信息流写的：B站/微博的广告卡片往上数几层一定能遇到
         * RecyclerView，那是「点一下就改变了用户看到的内容」。
         * 但 H5 页面（活动页、收银台、会员页）整页都是可滚动的，往上数同样能遇到
         * scrollable 的 View —— 于是「关闭广告」这种明确该点的按钮被当成信息流处置，
         * 整条规则被拉黑，一次都不点。
         *
         * 夸克「小说会员收银台」实测：外层 WebView，内部两个 scrollable View，
         * 「关闭广告」是 WebView 里的 TextView（clickable=false，靠父节点或坐标点）。
         * 2026-11-06 用户截图确认这个弹窗一直关不掉。
         */
        return hasScroll && !hasWebView
    }

    /**
     * 本会话已被判定为「信息流处置类」的规则。
     *
     * 判定一次就够了: 它们的匹配条件 (广告卡片、会员购卡片、评论区面板) 在整个会话里
     * 反复出现, 不记住的话每滑一屏就要重新抓树、重新判一遍 —— B 站首页实测两秒内
     * 复判了十几次。记下来之后这些规则连候选都进不去。
     */
    private val sessionFeedBlocked = HashSet<String>()

    /** 从命中节点中挑选点击目标: 优先可点击/可见/面积小, 并跳过本会话已确认点不动的目标 */
    private fun pickTarget(nodes: List<NodeSnap>): NodeSnap? {
        if (nodes.isEmpty()) return null
        val usable = if (badTargets.isEmpty()) nodes
        else nodes.filter { targetFingerprint(it)?.let { fp -> !badTargets.contains(fp) } ?: true }
        if (usable.isEmpty()) return null
        val clickable = usable.filter { it.clickable && it.enabled && it.visibleToUser }
        val pool = clickable.ifEmpty { usable.filter { it.visibleToUser }.ifEmpty { usable } }
        return pool.minByOrNull { it.bounds.width().toLong() * it.bounds.height() }
            ?: pool.first()
    }

    /**
     * 判断节点是否长得像「跳过按钮」。
     *
     * 开屏广告的跳过按钮特征: 自身或祖先可点击、面积小、位于屏幕边缘区域。
     * 公众号文章正文里的「跳过」是纯文字 (不可点击), 必须排除, 否则返回文章时
     * 会不断触发点击。
     */
    private fun looksLikeSkipButton(node: NodeSnap): Boolean {
        // 滑出屏幕的节点 (返回动画残影) 一律不点
        val b = node.bounds
        if (b.width() <= 0 || b.height() <= 0) return false
        if (b.right <= 0 || b.left >= screenW || b.bottom <= 0 || b.top >= screenH) return false
        // 自身可点击
        if (node.clickable && node.enabled) return true
        // 祖先可点击 (TextView 被包在可点击的 Button 里)
        val anc = node.selfOrClickableAncestor()
        if (anc != null && anc.enabled) return true
        // 控件 ID 明确是跳过/关闭类, 也认
        // 注意: 只认 skip / close_ad / skip_btn / close_btn 这类明确语义,
        // 不能用宽泛的 close (如 interaction_details_header_a 之类的容器)
        val vid = node.vid?.lowercase()
        if (vid != null && (
                vid.contains("skip") ||
                    vid.contains("close_ad") ||
                    vid.contains("close_btn") ||
                    vid.contains("ad_close") ||
                    vid.contains("ad_skip") ||
                    vid == "close"
                )) return true
        // 纯文字节点: 面积小 (像按钮) 才可能是跳过按钮。
        // 位置只在四个角落或底部窄条里算数 —— 不再只认右侧, 因为豆瓣/网盘的「跳过」
        // 会出现在左下角, 微博有时在底部居中。
        val area = b.width().toLong() * b.height().toLong()
        if (area >= sceneW.toLong() * sceneH / 40) return false
        val inCorner = minOf(node.sx, 1f - node.sx) < 0.3f &&
            (node.sy < 0.25f || node.sy > 0.8f)
        val bottomStrip = node.sy > 0.86f
        return inCorner || bottomStrip
    }

    /**
     * 目标当前是否可被真正点击。
     *
     * 开屏广告的「跳过 N」按钮在倒计时期间是 disabled 的, 此时点它毫无作用
     * (广告不会关闭, 但引擎已经记了一次跳过并弹了提示语)。
     * 所以必须等它 enabled 之后再动手。
     */
    private fun isTargetReady(node: NodeSnap): Boolean {
        // 自身或祖先可点击: 要求 enabled
        if (node.clickable) return node.enabled
        val anc = node.selfOrClickableAncestor()
        if (anc != null) return anc.enabled
        // 纯文字节点只能靠手势点击, 只要可见即可 (无 enabled 语义)
        return node.visibleToUser
    }

    /**
     * 界面指纹: 由当前可见的控件 ID / 标签结构构成。
     *
     * 用于判断「点击之后界面有没有真的发生变化」。
     * 注意: 不能用文案做指纹 —— 开屏广告的倒计时数字每秒都在变, 会导致指纹一直变化,
     * 误判为「点击成功」。所以只用稳定的控件 ID 与节点数量。
     */
    private fun screenFingerprint(snap: NodeSnap): String {
        val ids = ArrayList<String>()
        var nodes = 0
        var clickable = 0
        fun walk(node: NodeSnap) {
            if (nodes >= 80) return
            nodes++
            val v = node.vid
            if (v != null) ids.add(v)
            if (node.clickable) clickable++
            for (c in node.children) walk(c)
        }
        walk(snap)
        return "${ids.size}|$clickable|$nodes|${ids.joinToString(",")}"
    }

    // ---------- 动作执行 ----------

    private enum class ActionDispatch { ACCEPTED, REJECTED, WAITING }

    // 仅等待系统动作回调，不读取窗口/节点，也不证明广告已消失。
    private var pendingAction: ActionCompletion? = null
    private var actionScanPending = false

    private fun isSubscriptionRule(rule: Rule): Boolean =
        rule.source == RuleSource.GKD && rule.id.startsWith("gkd:")

    private fun nativeDomain(rule: Rule, pkg: String): List<Rule> =
        if (rule.pkg.isEmpty()) globalRulesWithLabels() else repo.gkdByApp[pkg].orEmpty()

    private fun actionReferences(rule: Rule, pkg: String): NativeRuleRuntime.References =
        NativeRuleRuntime.references(rule, nativeDomain(rule, pkg))

    private fun nativeActionAllowed(rule: Rule, pkg: String, now: Long): Boolean {
        val ignoreMatchTime = rule.category == RuleCategory.SPLASH &&
            rule.activityIds?.any { it.contains("appbrand") } == true
        return NativeRuleRuntime.actionAllowed(rule, nativeDomain(rule, pkg), now) &&
            (ignoreMatchTime || !NativeRuleRuntime.matchExpired(now, rule.wakeAt,
                rule.matchDelayMs, rule.nativeMatchTimeMs))
    }

    private fun subscriptionPreKeysReady(rule: Rule, pkg: String): Boolean {
        if (rule.preKeys.isEmpty()) return true
        if (!isSubscriptionRule(rule)) {
            if (!rule.id.startsWith("brand_")) return true
            return pkg == sessionPkg && pkg == currentPkg &&
                ActionFeedbackPolicy.brandPrerequisiteReady(rule, lastDispatchedRule, pkg)
        }
        if (pkg != sessionPkg || pkg != currentPkg || (rule.pkg.isNotEmpty() && rule.pkg != pkg)) return false
        val scope = nativeDomain(rule, pkg)
        return NativeRuleRuntime.prerequisiteReady(rule, lastDispatchedRule, scope)
    }

    /**
     * 唯一的动作出口（2026-11-25 合并五个出口，对齐 GKD 的「一次匹配一个动作」）。
     *
     * 以前有五条独立出手的路径：整树规则匹配、系统索引快路径、规则索引（IDX）、
     * 文字索引兜底、整树/局部树兜底。它们各自发手势、各自写记录，彼此不知道
     * 对方刚动过手 —— 小程序一轮连点 18 下、同一条广告三条记录都是这么来的。
     *
     * 首次匹配动作从这里走：同一套闸门 → [doAction] → 动作结果成功后 [onSkip]。
     * 2026-11-29 取消消失后验；节点返回true/手势completed只表示动作成功。命中物包括：
     *   - [target]：树里命中的节点（整树路径、系统索引的局部树）；
     *   - [rectHit]：只有坐标没有节点（系统索引/文字索引只返回 Rect）。
     *
     * 防重复不再靠自造的代次闸，而是 GKD 自带的语义：
     * 每条规则自己的 actionMaximum（默认 1）/ actionCd，加上落空时的
     * badTargets 与各索引路径的冷却 —— 这些都是规则数据本身的能力。
     */
    /** 所有命中入口和延迟回调共用；宽文字候选不能绕过按钮几何/业务文案检查。 */
    private fun broadGlobalTargetBlocked(rule: Rule, target: NodeSnap?): Boolean {
        if (!GlobalSplashPolicy.guardsBroadTarget(rule)) return false
        val bounds = target?.bounds
        val reason = GlobalSplashPolicy.broadTargetRejection(rule, screenW, screenH,
            bounds?.let { GlobalSplashPolicy.Box(it.left, it.top, it.right, it.bottom) },
            target?.text, target?.desc, target?.viewId) ?: return false
        RunLog.sampleEvent("global-target:${rule.id}:$reason", 2_000L,
            "action.guard", "pkg" to currentPkg, "ruleId" to rule.id, "reason" to "global_$reason",
            "screenWidth" to screenW, "screenHeight" to screenH,
            "left" to bounds?.left, "top" to bounds?.top, "right" to bounds?.right, "bottom" to bounds?.bottom)
        return true
    }

    private fun execute(
        rule: Rule,
        snapIn: NodeSnap?,
        target: NodeSnap? = null,
        /** 只有坐标的命中（系统索引/文字索引）：直接在这一块上派手势 */
        rectHit: Rect? = null,
        /** 记录里的来源标记（索引路径需要区分 rule / index / text）；null=按规则推断 */
        sourceTag: String? = null,
        /** 记录里的说明（索引路径写成「索引命中 xxx」这类可读文案） */
        descTag: String? = null,
        matchedWindowId: Int? = null,
        actionSelectorResolved: Boolean = false,
        windowSearchPage: Boolean? = null,
        splashGeometry: SplashWindowGeometry? = null,
    ): ActionDispatch {
        // Retain legacy implementation for comparison, but never let it compete with native work.
        if (GkdExecutionHost.READY_FOR_DEVICE) return ActionDispatch.REJECTED
        // 系统仍持有上一手势时不抢占输入通道；不是额外冷却或时间锁。
        if (pendingAction != null) return ActionDispatch.WAITING
        val owner = rule.pkg.ifEmpty { currentPkg.orEmpty() }
        if (broadGlobalTargetBlocked(rule, target)) return ActionDispatch.REJECTED
        val native = rule.nativeScopeId != null
        if (native && !nativeActionAllowed(rule, owner, System.currentTimeMillis())) {
            return ActionDispatch.REJECTED
        }
        if (!subscriptionPreKeysReady(rule, currentPkg.orEmpty())) {
            if (debugDump) RunLog.i("PREKEYS-BLOCK dispatch rule=${rule.id} last=${lastDispatchedRule?.id}")
            return ActionDispatch.REJECTED
        }
        /*
         * 索引路径**不补抓树**（2026-11-25 合并出口时定板）。
         *
         * 索引优先的全部价值就是「不抓树」；在这里补一张快照等于把省下的 300ms
         * 又花回来，而且花在**派手势之前** —— 用户看到的就是「能跳，但慢半拍」。
         * 所以索引命中只带rect下来，动作前安全检查保持；2026-11-29取消动作后消失取证。
         */
        val snap = snapIn
        /*
         * 哪条规则命中的 —— 排查「点了但没跳掉 / 点错东西」时第一需要的字段。
         *
         * 以前只有 RULES candidates=N（数量），点了之后才知道是某条规则干的，
         * 但不知道是哪一条，只能一条条去猜（爱奇艺那次点 unused_res_a 就查了很久）。
         */
        if (debugDump) {
            RunLog.i("RULE-HIT id=${rule.id} src=${rule.source} cat=${rule.category} " +
                    "kind=${rule.actionKind} target=${target?.text}/${target?.vid} act=${currentActivity}"
            )
        }
        /*
         * 「跳过文字碎片」闸门：整条规则放弃，不点、不记 SKIP、不消耗配额。
         *
         * 2026-11-14 123云盘实测：树里 `text=跳过 @Rect(1214,175-1295,220)`
         * 与 `text=5 @Rect(1298,175-1326,220)` 是两个并列 TextView，二者及父链
         * 都不可点击，手势落上去会穿透到下面那条可点的广告横幅 —— 用户被带进广告页。
         *
         * 只拦「有跳过文字 + 无 id + 自身到 3 层祖先全不可点」这一种：
         *   - 有 id 的按钮（video_time_skip / wm_splash_jump_tv / sdm_myoffer_splash_skip）不拦
         *   - 订阅里用结构上下文定位的**无文字**自绘小方块（搜书大师跳过按钮）不拦
         *   - 自身可点、或有可点父容器（「5 | 跳过」胶囊）的正常放行
         */
        if (target != null && target.vid == null &&
            isSkipLabel(target.text?.trim().orEmpty()) &&
            target.selfOrClickableAncestor(3) == null
        ) {
            /*
             * 2026-11-17 微信小程序实测：这里的「跳过」是**不可点**的 TextView（id=null），
             * 正好三条全中 → 规则命中了却被整条放弃，界面纹丝不动，
             * 最后只能等文字兜底（`via=root`）兜住，实测等了 **5.7 秒**。
             *
             * 但 123云盘那次真正怕的是**另一件事**：那个碎片下面压着一条**可点的广告横幅**，
             * 手势落上去会穿透到横幅，把用户带进广告页。
             *
             * 所以别一刀切「不可点就拦」，精确地判这一件事：**命中点附近有没有别的可点元素**。
             *   - 有（123云盘的广告横幅）→ 仍然拦，零误触闸门不动；
             *   - 没有（小程序的开屏角标，附近只有广告层本身）→ 放行。
             */
            if (hasClickableNeighbor(target)) {
                if (debugDump) {
                    RunLog.i("SKIP-ABORT 跳过文字碎片无可点落点 rule=${rule.id} @${target.bounds}"
                    )
                }
                return ActionDispatch.REJECTED
            }
            if (debugDump) {
                RunLog.i("SKIP-ABORT 放行: 附近无可点元素（小程序开屏角标这类）" +
                        " rule=${rule.id} @${target.bounds}"
                )
            }
        }
        val actionWindowId = matchedWindowId ?: target?.info?.windowId ?: snap?.info?.windowId
            ?: readNodeWithTimeout("action-window-id") {
                service.rootInActiveWindow?.takeIf { it.packageName?.toString() == owner }?.windowId
            }
        val actionSession = sessionStart
        val actionInput = lastUserInputAt
        val actionActivity = currentActivity
        val actionQuotaEpoch = rule.actionState.quotaEpoch
        val actionCountResetVersion = rule.actionState.countResetVersion
        // 不让屏外占位节点消耗同一原生规则其他分支的延时时间。
        if ((rule.position != null || rule.actionKind == ActionKind.CLICK_CENTER ||
                rule.actionKind == ActionKind.LONG_CLICK_CENTER) && target?.bounds?.isEmpty == true
        ) return ActionDispatch.REJECTED
        val actionScreenRevision = screenTransitions.revision
        val tap = ActionCompletion()
        val dispatch = if (rule.actionDelayMs > 0L) {
            delayedActionStatus(rule, actionWindowId) ?: doAction(rule, snap, target, rectHit, actionWindowId, tap, actionSelectorResolved, windowSearchPage)
        } else doAction(rule, snap, target, rectHit, actionWindowId, tap, actionSelectorResolved, windowSearchPage, splashGeometry)
        if (dispatch != ActionDispatch.ACCEPTED) {
            if (RunLog.isEnabled()) RunLog.sampleEvent("dispatch:$owner:${rule.id}:$dispatch", 1_000L,
                "action.dispatch", "pkg" to owner, "ruleId" to rule.id,
                "action" to rule.actionKind.name, "result" to dispatch.name,
                "windowId" to actionWindowId, "activity" to actionActivity)
            if (debugDump) RunLog.i("RULE-NO-ACTION id=${rule.id} reason=$dispatch")
            return dispatch
        }

        val hitBounds = rectHit ?: target?.bounds
        RunLog.event("action.dispatch", "pkg" to owner, "ruleId" to rule.id,
            "action" to rule.actionKind.name, "result" to "ACCEPTED",
            "windowId" to actionWindowId, "activity" to actionActivity,
            "left" to hitBounds?.left, "top" to hitBounds?.top,
            "right" to hitBounds?.right, "bottom" to hitBounds?.bottom)
        finishActionDelay(rule)
        val dispatchedAt = System.currentTimeMillis()
        if (rule.actionKind != ActionKind.NONE) lastAutoActionAt = dispatchedAt
        if (tap.awaitingCompletion) {
            pendingAction = tap
            actionScanPending = false
        }
        tap.onResult { success ->
            val followUpEvent = pendingAction === tap && actionScanPending
            if (pendingAction === tap) {
                pendingAction = null
                actionScanPending = false
            }
            try {
                if (success && !disposed) completeActionResult(rule, owner, actionSession, actionInput,
                    actionWindowId, dispatchedAt, sourceTag, descTag,
                    if (tap.awaitingCompletion && rule.actionKind != ActionKind.LONG_CLICK_NODE)
                        "gesture_completed" else "action_returned_true", followUpEvent,
                    actionQuotaEpoch, actionActivity, actionCountResetVersion, actionScreenRevision)
            } finally {
                // 实际已到期的规则任务不能被旧开屏结果吞掉；不新增定时器或重复动作。
                if (!disposed && screenTransitions.isCurrent(actionScreenRevision) &&
                    screenWorkAllowed() && !settings.silentMode &&
                    pendingActionDelays.values.any { it.due }) requestActionRescan()
                // 等待期间确实收到过扫描事件才补回；旧会话/取消不凭空重试。
                if (followUpEvent && !disposed && screenTransitions.isCurrent(actionScreenRevision) &&
                    screenWorkAllowed() && !settings.silentMode &&
                    (!success || sessionPkg != owner || currentPkg != owner || sessionStart != actionSession))
                    requestActionRescan()
            }
        }
        if (!tap.awaitingCompletion) tap.complete(true)
        return ActionDispatch.ACCEPTED
        /*
         * 2026-11-29 停用旧提交/补点/后验入口，保留源码便于核对：
         * 省电及最少动作/IPC优先，对齐GKD动作结果口径。系统动作成功不等于广告消失，
         * 不再为证明消失计算指纹、抓树、重验、补点或固化位置；动作前安全闸保持。
        // 只有系统接受动作才更新规则/会话状态；广告是否消失仍由后验校验。
        val now = System.currentTimeMillis()
        if (rule.source == RuleSource.LEARNED && rule.key != null) lastChainStepAt = now
        val refs = if (native) actionReferences(rule, owner) else null
        if (refs != null) {
            refs.cooldown.lastActionAt = now
            refs.count.actionCount++
        } else {
            rule.lastActionAt = now
            rule.actionCount++
        }
        rule.failCount = 0
        /*
         * 用尽配额立刻真休眠，不等下一轮 collectCandidates 再判。
         * 共享 key 的记账同步进行：同 key 的规则（可能跨组）一起用尽这一份配额。
         */
        if (!native) {
            if (rule.actionMax > 0 && rule.actionCount >= rule.actionMax) rule.dormant = true
            rule.actionMaximumKey?.let {
                val sk = "$owner|$it"
                sharedActionCount[sk] = (sharedActionCount[sk] ?: 0) + 1
            }
            rule.actionCdKey?.let { sharedLastActionAt["$owner|$it"] = now }
        }
        if (rule.groupName.isNotEmpty()) {
            val key = (if (rule.pkg.isNotEmpty()) rule.pkg else (currentPkg ?: "")) +
                "|" + rule.groupName
            groupFireCount[key] = (groupFireCount[key] ?: 0) + 1
            // 只有「应用自有组」才算: 全局组彼此之间不该互相屏蔽
            if (!rule.isGlobal) sessionMatchedGroups.add(rule.groupName)
        }
        val physical = rule.actionKind != ActionKind.NONE
        if (!physical) {
            lastDispatchedRule = rule
            handler.post { if (!paused) run(force = true) }
            return ActionDispatch.ACCEPTED
        }
        lastAutoActionAt = now
        if (rule.category == RuleCategory.SPLASH) lastSplashActionAt = now
        // 让位用的时间戳：文字兜底和选择器规则互相知道对方刚出过手
        if (rule.source == RuleSource.TEXT) lastTextHitAt = now else lastRuleHitAt = now
        sessionActionDone = true
        lastDispatchedRule = rule
        rule.key?.let { matchedKeys.add(it) }

        val times = if (rule.clickTimes > 0) rule.clickTimes else 1
        /*
         * clickTimes 的补点必须自己看着办，不能连点。
         *
         * 第一下点完：界面变了 → 没必要补（多半已经跳走了）；
         *          界面没变 → 补点仍然按同一落点，由 badTargets/冷却决定是否值得再试。
         * 用界面指纹作为「变了没有」的判据（代次闸已删，代次只留给诊断日志用）。
         */
        val beforeForRepeat = snap?.let { screenFingerprint(it) }
        for (idx in 1 until times) {
            handler.postDelayed({
                if (actionWindowId == null || sessionStart != actionSession || lastUserInputAt != actionInput ||
                    currentActivity != actionActivity || lastAutoActionAt != now ||
                    !actionWindowReady(owner, actionWindowId) ||
                    beforeForRepeat == null || currentFingerprint() != beforeForRepeat
                ) {
                    if (debugDump) RunLog.i("GATE 补点取消 rule=${rule.id} 原动作场景无法确认")
                    return@postDelayed
                }
                val original = target ?: return@postDelayed
                val freshRoot = (try { service.rootInActiveWindow } catch (_: Exception) { null }) ?: return@postDelayed
                if (freshRoot.windowId != actionWindowId || freshRoot.packageName?.toString() != owner) return@postDelayed
                val freshSnap = TreeSnapshot.capture(freshRoot, settings.nodeLimit, screenW, screenH) ?: return@postDelayed
                val freshTarget = targetFingerprint(original)?.let { findTarget(freshSnap, it) } ?: return@postDelayed
                if (!freshTarget.visibleToUser || freshTarget.info != original.info || freshTarget.bounds != original.bounds) return@postDelayed
                doAction(rule, freshSnap, freshTarget, rectHit, actionWindowId,
                    actionSelectorResolved = actionSelectorResolved)
            }, 120L * idx)
        }
        /*
         * 动作后立刻再求值（2026-11-19 按用户要求改：不设 450ms 固定间隔）。
         *
         * GKD 不同规则之间没有最小间隔：key0 点「×」、key1 点「不感兴趣」是两条规则，
         * 各自只受自己的 actionCd 约束；第二下发生在下一次界面事件那一轮。
         * 所以这里改成 0ms 立即补一轮 + 160ms 兜一轮（等菜单布局稳定），
         * 剩下的交给窗口事件。**不再用固定 450ms 人为拉开两步**。
         *
         * 防重复只看规则自己的 actionMaximum（默认 1）/ actionCd / actionCdKey——
         * 全是 GKD 原生语义。原来那套 ruleAlreadyActed / claimBlockedAt 代次闸已删。
         */
        // 补扫在 verify 调度后排入同一队列，先给本次动作一个验证机会。

        /*
         * 记录与统计。
         *
         * 规则绑定了应用时一律以 rule.pkg 为准：currentPkg 是按窗口事件更新的，
         * 冷启动转场那一瞬可能还停在**上一个应用**。2026-11-09 实测豆瓣开屏跳成功，
         * 位置却被记成了 com.coolapk.market（前一个前台应用），还多弹了一条提示语。
         * 只有全局规则（pkg 为空）才退回 currentPkg。
         */
        val pkg = if (rule.pkg.isNotEmpty()) rule.pkg else (currentPkg ?: "")
        val appName = rule.appName.ifEmpty { AppNames.get(service, pkg) }
        val matchDesc = descTag ?: describeMatch(rule)
        val sessionAge = now - sessionStart
        RunLog.i("SKIP pkg=$pkg rule=${rule.id} cat=${rule.category} match=$matchDesc " +
                "age=${sessionAge}ms n=${rule.actionCount} " +
                "tgt=${target?.vid}@${target?.bounds}${rectHit?.let { " hit=$it" } ?: ""} " +
                "sel=${rule.matchSelector}" +
                (if (rectHit != null) " via=index" else "")
        )
        val isBrandFallback = rule.groupName == BRAND_GROUP
        // 只有开屏提示；其他广告成功仍按原范围记账，供规则分组统计最近命中。
        val showToast = ActionFeedbackPolicy.shouldPrompt(rule.category, rule.skipType)
        val recordable = ActionFeedbackPolicy.isRecordable(rule.category, rule.skipType, isBrandFallback)
        if (rule.category == RuleCategory.SPLASH) lastSplashActionAt = now

        // 点击后校验: 界面没变化说明这次点击落空 (例如跳过按钮还在倒计时、点不动),
        // 这时不应该记一次「跳过」, 更不该弹提示语, 应当等下一轮重试。
        val record = SkipRecord(
            pkg = pkg,
            appVersion = com.sheepskip.app.data.AppVersions.of(service, pkg),
            appName = appName,
            time = now,
            category = when (rule.category) {
                RuleCategory.SPLASH -> "splash"
                RuleCategory.POPUP -> "popup"
                RuleCategory.INAPP -> "inapp"
            },
            matchDesc = matchDesc,
            ruleId = rule.id,
            source = sourceTag ?: when {
                rule.source == RuleSource.TEXT -> "text"
                rule.compiled == null -> "coord"
                else -> "rule"
            }
        )
        /*
         * 参照指纹：点之前的界面结构。
         *
         * 整树/兜底路径有现成的快照；索引路径**不补抓树**（那会把索引省下的开销
         * 全花回来，而且花在派手势之前）。取不到就按 null 传下去 ——
         * 校验环节会把 null 当成「没有结构证据」，只认目标消失 / Activity 变化，
         * 再加一条索引路径专属的「这一块上还有没有跳过节点」。
         */
        val before = snap?.takeUnless { it.isLocalSnapshot }?.let { screenFingerprint(it) }
        val verifyContext = VerifyContext(
            actionActivity, actionWindowId, actionSession, actionInput, now,
            snap != null && rule.category == RuleCategory.SPLASH && splashStillVisible(snap)
        )
        /*
         * 按位置点之前，界面上到底有没有「广告还在」的证据？
         *
         * 迅雷这种自绘开屏，点的那一刻有时连跳过节点都还没画出来 —— 树里干干净净。
         * 这种情况下点完的「界面变了」纯粹是倒计时在刷新，不能当成点中了，
         * 否则会写进一条错误的位置记忆，下次继续按错位置点。
         */
        val quotaEpoch = rule.actionState.quotaEpoch
        // 用户实测确认：QQ音乐的明确跳过按钮点成即关，首页弹窗不能抹掉本次结果。
        val confirmOnClick = ActionFeedbackPolicy.confirmsOnClick(rule, owner,
            target?.let { isSkipLabel(it.text?.trim().orEmpty()) || isSkipLabel(it.desc?.trim().orEmpty()) } == true)
        val verify = {
            if (confirmOnClick) {
                confirmQqMusicClick(rule, record, showToast, recordable, verifyContext,
                    if (tap.awaitingCompletion) "gesture_completed" else "node_click_accepted")
            } else {
                verifyAfterClick(rule, before, target, rectHit, record, showToast, recordable, 0,
                    quotaEpoch, verifyContext, gestureRetried = tap.awaitingCompletion)
                // 自发补扫仅保留一项；首轮后验优先于它，不再叠加固定160ms补扫。
                if (rule.actionKind == ActionKind.CLICK) requestActionRescan()
            }
        }
        if (tap.awaitingCompletion) tap.verify = verify else verify()
        return ActionDispatch.ACCEPTED
        */
    }

    /** 动作结果只提交已有状态/反馈，不读取新窗口、节点或树，不学习固化规则。 */
    private fun completeActionResult(
        rule: Rule, owner: String, actionSession: Long, actionInput: Long,
        actionWindowId: Int?, actionAt: Long, sourceTag: String?, descTag: String?, basis: String,
        followUpEvent: Boolean, actionQuotaEpoch: Long, actionActivity: String?, actionCountResetVersion: Long,
        actionScreenRevision: Long,
    ) {
        // 只比较现有内存身份；动作日志保留，旧回调不消费reset后的新页面配额/前置。
        val sameSession = sessionPkg == owner && currentPkg == owner && sessionStart == actionSession
        val stateCurrent = ActionFeedbackPolicy.canCommitActionState(rule, sameSession,
            actionQuotaEpoch, actionActivity, currentActivity, actionCountResetVersion)
        val now = System.currentTimeMillis()
        val native = rule.nativeScopeId != null
        if (stateCurrent) {
            val refs = if (native) actionReferences(rule, owner) else null
            if (refs != null) {
                refs.cooldown.lastActionAt = now
                refs.count.actionCount++
            } else {
                rule.lastActionAt = now
                rule.actionCount++
            }
            rule.failCount = 0
            if (rule.source == RuleSource.LEARNED && rule.key != null) lastChainStepAt = now
            if (!native) {
                if (rule.actionMax > 0 && rule.actionCount >= rule.actionMax) rule.dormant = true
                rule.actionMaximumKey?.let {
                    val key = "$owner|$it"
                    sharedActionCount[key] = (sharedActionCount[key] ?: 0) + 1
                }
                rule.actionCdKey?.let { sharedLastActionAt["$owner|$it"] = now }
            }
            if (rule.groupName.isNotEmpty()) {
                val key = "$owner|${rule.groupName}"
                groupFireCount[key] = (groupFireCount[key] ?: 0) + 1
                if (!rule.isGlobal) sessionMatchedGroups.add(rule.groupName)
            }
            lastDispatchedRule = rule
        }
        val inputUnchanged = lastUserInputAt == actionInput
        val sceneActive = sameSession && screenTransitions.isCurrent(actionScreenRevision) &&
            screenWorkAllowed() && !settings.silentMode && inputUnchanged
        if (rule.actionKind == ActionKind.NONE) {
            if (sceneActive && stateCurrent) {
                if (native && rule.actionCooldownMs(1_000L) == 0L) zeroCooldownCompleted.add(rule.actionState)
                requestActionRescan()
            }
            return
        }
        if (stateCurrent) {
            sessionActionDone = true
            if (stateCurrent) rule.key?.let { matchedKeys.add(it) }
            if (rule.source == RuleSource.TEXT) lastTextHitAt = now else lastRuleHitAt = now
            if (rule.category == RuleCategory.SPLASH) {
                lastSplashActionAt = now
                // 动作完成不等于全应用规则结束；该位只收尾通用兜底，不截断原生资格。
                if (!native) splashDone = true
                stopSplashScan()
            }
        }
        if (sceneActive && stateCurrent && native) {
            // 功能动作只等下一次真实事件；按钮未消失也不由成功回调循环点击原图。
            if (rule.actionCooldownMs(1_000L) == 0L) zeroCooldownCompleted.add(rule.actionState)
            if (rule.skipType != SkipType.FEATURE.key &&
                (rule.nativeActionMaximum != null || now < nativeActiveUntil(rule))) requestScan(false, null, false)
        }
        val record = SkipRecord(
            pkg = owner, appVersion = com.sheepskip.app.data.AppVersions.of(service, owner),
            appName = rule.appName.ifEmpty { AppNames.get(service, owner) }, time = actionAt,
            category = when (rule.category) {
                RuleCategory.SPLASH -> "splash"
                RuleCategory.POPUP -> "popup"
                RuleCategory.INAPP -> "inapp"
            },
            matchDesc = descTag ?: describeMatch(rule), ruleId = rule.id,
            groupName = rule.groupName,
            skipType = if (rule.isUnifiedGlobalSplash) Settings.GLOBAL_SPLASH_TYPE else rule.skipType,
            source = sourceTag ?: when {
                rule.source == RuleSource.TEXT -> "text"
                rule.compiled == null -> "coord"
                else -> "rule"
            },
        )
        runCatching { onRuleHit(record) }.onFailure { RunLog.w("HIT save failed: ${it.javaClass.simpleName}") }
        val terminal = ActionFeedbackPolicy.terminalOnActionResult(rule.id)
        val recordable = ActionFeedbackPolicy.isRecordable(rule)
        val duplicate = ActionFeedbackPolicy.duplicateSplash(record.category, owner,
            lastRecordPkg, now - lastRecordAt)
        val handled = terminal && recordable && !duplicate
        val prompt = handled && sceneActive && ActionFeedbackPolicy.shouldPrompt(rule.category, rule.skipType)
        if (handled) {
            lastRecordPkg = owner
            lastRecordAt = now
        }
        if (RunLog.isEnabled()) {
            RunLog.event("action.result", "pkg" to owner, "ruleId" to rule.id,
                "action" to rule.actionKind.name, "success" to true, "method" to basis,
                "durationMs" to (now - actionAt), "windowId" to actionWindowId,
                "handled" to handled, "reason" to if (terminal) "action_succeeded" else "intermediate_step")
            RunLog.event("feedback.policy", "pkg" to owner, "ruleId" to rule.id,
                "type" to rule.category.name, "allowed" to prompt, "handled" to handled,
                "reason" to if (terminal) "action_result_only" else "intermediate_step")
        }
        // 先登记必要的下一步匹配；记录落盘失败不能阻止已收到事件继续处理。
        if (sceneActive && (followUpEvent || (stateCurrent && !native &&
                rule.category != RuleCategory.SPLASH && rule.actionKind == ActionKind.CLICK))) requestActionRescan()
        if (handled) runCatching { onSkip(record, prompt) }
            .onFailure { RunLog.w("ACTION record failed: ${it.javaClass.simpleName}") }
    }

    /*
     * 2026-11-29 整段旧后验停用：不为确认广告消失追加窗口/根/整树读取，
     * 不重验、不CLICK-MISS补手势、不退配额重击，也不据动作结果固化位置。
     * 以下源码仅留作历史对照，不编译、不调度；动作结果由completeActionResult处理。
    /**
     * 点击后校验: 判断这次点击到底有没有生效。
     *
     * 依据两条独立证据, 任一成立即视为成功:
     *   1) 被点的目标节点从界面上消失了 (广告被关掉了)
     *   2) 界面结构发生了变化 (换了窗口/页面)
     * 都没变化 => 点击落空 (例如跳过按钮还在倒计时、点了没反应),
     * 此时不应该记一次「跳过」, 更不该弹提示语, 应当等下一轮重试。
     */
    private data class VerifyContext(
        val activity: String?,
        val windowId: Int?,
        val sessionStart: Long,
        val userInputAt: Long,
        val actionAt: Long,
        val splashEvidence: Boolean,
    )

    private data class VerifyRootIdentity(val pkg: String?, val windowId: Int)

    private data class VerifyRead(
        val snapshot: NodeSnap,
        val windowId: Int,
        val rootCostMs: Long,
        val snapshotCostMs: Long,
    )

    private fun verificationSessionCurrent(pkg: String, context: VerifyContext): Boolean =
        sessionPkg == pkg && currentPkg == pkg && sessionStart == context.sessionStart &&
            lastUserInputAt == context.userInputAt

    private fun confirmQqMusicClick(
        rule: Rule, record: SkipRecord, showToast: Boolean, recordable: Boolean,
        context: VerifyContext, basis: String,
    ) {
        if (disposed || paused || settings.silentMode || !screenAwake() ||
            !verificationSessionCurrent(record.pkg, context)
        ) return
        splashDone = true
        val now = System.currentTimeMillis()
        val duplicate = ActionFeedbackPolicy.duplicateSplash(record.category, record.pkg,
            lastRecordPkg, now - lastRecordAt)
        if (recordable) {
            lastRecordPkg = record.pkg
            lastRecordAt = now
        }
        val feedbackAllowed = ActionFeedbackPolicy.shouldShow(showToast, verified = true,
            inputUnchanged = verificationSessionCurrent(record.pkg, context))
        RunLog.i("CLICK-CONFIRMED pkg=${record.pkg} rule=${rule.id} basis=$basis")
        RunLog.event("action.verified", "pkg" to record.pkg, "ruleId" to rule.id,
            "action" to rule.actionKind.name, "success" to true, "attempt" to 0,
            "durationMs" to (now - context.actionAt), "windowId" to context.windowId,
            "activity" to currentActivity, "handled" to (!duplicate && recordable),
            "reason" to "qqmusic_click_confirmed", "method" to basis)
        RunLog.event("feedback.policy", "pkg" to record.pkg, "ruleId" to rule.id,
            "type" to rule.category.name, "allowed" to feedbackAllowed,
            "handled" to (!duplicate && recordable), "reason" to when {
                duplicate -> "duplicate_splash"
                !feedbackAllowed -> "feedback_not_allowed"
                else -> "qqmusic_click_confirmed"
            })
        // 仅确认并记录这次明确按钮的点击；不靠首页弹窗抓树，也不据此学习新规则。
        if (!duplicate && recordable) onSkip(record, feedbackAllowed)
    }

    private fun verificationRetryCurrent(pkg: String, context: VerifyContext): Boolean =
        context.activity != null && context.windowId != null && !splashDone &&
            verificationSessionCurrent(pkg, context) && currentActivity == context.activity &&
            lastAutoActionAt == context.actionAt &&
            actionWindowReady(pkg, context.windowId)

    private fun verifyAfterClick(
        rule: Rule,
        before: String?,
        target: NodeSnap?,
        /** 只有坐标的命中（索引路径）：这是它自己的「目标」 */
        rectHit: Rect?,
        record: SkipRecord,
        showToast: Boolean,
        recordable: Boolean,
        attempt: Int,
        quotaEpoch: Long,
        context: VerifyContext,
        /** 已经用真实触摸补过一刀（防无限重试） */
        gestureRetried: Boolean = false
    ) {
        val targetFp = targetFingerprint(target)
        /*
         * 按位置点（target 为 null）且点之前树里根本没有广告证据时，一律不算成功。
         *
         * 这种情况下「界面变了」只能说明倒计时在刷新；把它当成成功，
         * 既会立刻置 splashDone（后面那条能读到「跳过」的选择器规则再也没机会跑），
         * 又会把这次的位置写进记忆 —— 迅雷「有时跳不了、越记越偏」就是这么来的。
         */
        /*
         * 【2026-11-24 收窄：只有「纯坐标规则」才算盲点】
         *
         * 原来是 `target == null && splash && !splashEvidenceBefore`。
         * 但索引命中时 target 天然是 null —— 那条路不挑节点、只拿 rect 点击，
         * 于是被误判成「盲点」，既不写记录也不弹提示。
         * 用户看到的就是「小程序能跳，但没记录、没提示」，而其它应用正常。
         *
         * 盲点真正要防的是「没有任何可读依据、纯按坐标点一下」的规则（coordPoint 规则）。
         * 有选择器、有 rect 的命中不算盲点。
         */
        val blind = target == null && rectHit == null && record.category == "splash" &&
            !context.splashEvidence && rule.coordPoint != null
        val verifyDelayMs = if (record.category == "splash" && attempt == 0) 0L else VERIFY_DELAY_MS
        fun trace(reason: String, result: String? = null) {
            RunLog.event("action.verify", "pkg" to record.pkg, "ruleId" to rule.id,
                "reason" to reason, "result" to result, "attempt" to attempt, "windowId" to context.windowId,
                "durationMs" to (System.currentTimeMillis() - context.actionAt))
            if (record.category == "splash") RunLog.i(
                "VERIFY pkg=${record.pkg} rule=${rule.id} attempt=$attempt reason=$reason " +
                    (result?.let { "result=$it " } ?: "") +
                    "elapsed=${System.currentTimeMillis() - context.actionAt}ms"
            )
        }
        val queuedAt = android.os.SystemClock.elapsedRealtime()
        fun postVerification(task: Runnable) {
            if (verifyDelayMs == 0L) handler.post(task)
            else handler.postDelayed(task, verifyDelayMs)
        }
        postVerification(Runnable postDelayed@ {
            val verifyStartedAt = android.os.SystemClock.elapsedRealtime()
            val queueDelayMs = (verifyStartedAt - queuedAt - verifyDelayMs).coerceAtLeast(0L)
            // 系统覆盖层/异包窗口不是「目标消失」；不能绕过活动窗口改抓底下的应用。
            if (!verificationSessionCurrent(record.pkg, context)) {
                trace(when {
                    sessionPkg != record.pkg || currentPkg != record.pkg -> "foreground-package-changed"
                    sessionStart != context.sessionStart -> "session-rebuilt"
                    else -> "user-input-changed"
                })
                return@postDelayed
            }
            val windowCheckStartedAt = android.os.SystemClock.elapsedRealtime()
            val windowReady = actionWindowReady(record.pkg)
            val windowCostMs = android.os.SystemClock.elapsedRealtime() - windowCheckStartedAt
            if (!windowReady) {
                RunLog.event("action.verify_read", "pkg" to record.pkg, "ruleId" to rule.id,
                    "attempt" to attempt, "queueDelayMs" to queueDelayMs,
                    "windowCostMs" to windowCostMs, "reason" to "foreground_not_owned")
                trace("foreground-not-owned")
                return@postDelayed
            }
            val windowCheckedAt = android.os.SystemClock.elapsedRealtime()
            // 复用已有节点读线程及超时：整树读取超时只能放弃本次证据，不能视作目标消失。
            val read = readNodeWithTimeout("verify-snapshot") {
                val rootStartedAt = android.os.SystemClock.elapsedRealtime()
                val activeRoot = service.rootInActiveWindow ?: return@readNodeWithTimeout null
                if (activeRoot.packageName?.toString() != record.pkg) return@readNodeWithTimeout null
                val activeWindowId = activeRoot.windowId
                val rootReadAt = android.os.SystemClock.elapsedRealtime()
                val snapshot = TreeSnapshot.capture(activeRoot, settings.nodeLimit, screenW, screenH)
                    ?: return@readNodeWithTimeout null
                if (activeRoot.packageName?.toString() != record.pkg || activeRoot.windowId != activeWindowId)
                    return@readNodeWithTimeout null
                VerifyRead(snapshot, activeWindowId, rootReadAt - rootStartedAt,
                    android.os.SystemClock.elapsedRealtime() - rootReadAt)
            }
            val readCostMs = android.os.SystemClock.elapsedRealtime() - windowCheckedAt
            val postWindowStartedAt = android.os.SystemClock.elapsedRealtime()
            val freshIdentity = readNodeWithTimeout("verify-owned-root") {
                service.rootInActiveWindow?.let { VerifyRootIdentity(it.packageName?.toString(), it.windowId) }
            }
            val postWindowReady = verificationSessionCurrent(record.pkg, context) &&
                !disposed && !paused && !settings.silentMode && screenAwake() &&
                freshIdentity?.pkg == record.pkg
            val postWindowCostMs = android.os.SystemClock.elapsedRealtime() - postWindowStartedAt
            RunLog.event("action.verify_read", "pkg" to record.pkg, "ruleId" to rule.id,
                "attempt" to attempt, "costMs" to readCostMs,
                "queueDelayMs" to queueDelayMs, "windowCostMs" to windowCostMs,
                "rootCostMs" to read?.rootCostMs, "snapshotCostMs" to read?.snapshotCostMs,
                "postWindowCostMs" to postWindowCostMs, "finalRootCostMs" to postWindowCostMs,
                "foregroundPkg" to freshIdentity?.pkg, "freshWindowId" to freshIdentity?.windowId,
                "success" to (read != null && postWindowReady),
                "durationMs" to (android.os.SystemClock.elapsedRealtime() - verifyStartedAt),
                "delayMs" to (System.currentTimeMillis() - context.actionAt))
            if (!postWindowReady && freshIdentity != null) {
                trace("scene-changed-during-read")
                return@postDelayed
            }
            if (read != null && freshIdentity != null && read.windowId != freshIdentity.windowId) {
                trace("window-changed-during-read",
                    if (attempt < VERIFY_MAX_ATTEMPTS) "retry" else "unknown_exhausted")
                if (attempt < VERIFY_MAX_ATTEMPTS) verifyAfterClick(
                    rule, before, target, rectHit, record, showToast, recordable,
                    attempt + 1, quotaEpoch, context, gestureRetried)
                return@postDelayed
            }
            val afterSnap = read?.snapshot
            if (afterSnap == null || freshIdentity == null) {
                trace(if (afterSnap == null) "no-owned-snapshot" else "owned-root-unavailable",
                    if (attempt < VERIFY_MAX_ATTEMPTS) "retry" else "unknown_exhausted")
                if (attempt < VERIFY_MAX_ATTEMPTS) {
                    verifyAfterClick(
                        rule, before, target, rectHit, record, showToast, recordable,
                        attempt + 1, quotaEpoch, context, gestureRetried
                    )
                }
                return@postDelayed
            }
            val after = screenFingerprint(afterSnap)
            // 证据 1: 目标节点已消失
            /*
             * 索引命中的目标没有节点对象，用「这一块上现在还有没有跳过节点」代替 ——
             * 与文字索引派手势前那道复核（[skipNodeStillAt]）是同一个判据，
             * 只是方向相反：那边防「按旧坐标点到新页面」，这边判「广告确实是它关掉的」。
             */
            val currentTarget = targetFp?.let { findTarget(afterSnap, it) }
            val targetGone = when {
                targetFp != null -> currentTarget == null
                rectHit != null -> !snapshotSkipNodeAt(afterSnap, rectHit)
                else -> false
            }
            // 证据 2: 界面结构变了
            /*
             * 参照指纹为空（索引路径不抓树）时**不能**把「变了」当成成立 ——
             * 那会让每一次索引命中都自动判成功，又回到「跳了没跳都记一条」。
             * 只认剩下的两条证据：目标消失 / Activity 变化。
             */
            val screenChanged = before != null && after != before
            // 证据 3: 前台 Activity 变了 (开屏广告是独立 Activity, 跳过后会切走)
            val activityChanged = currentActivity != context.activity
            /*
             * 开屏广告的判定要更严: 广告是自绘的, 换一张图、轮播下一张广告、
             * 倒计时数字变化都会让「界面结构变了」成立, 于是点击没生效也当成跳过成功,
             * 结果就是「广告还在, 提示语先弹了」(豆瓣会连播两条广告, 就是这么误判的)。
             * 所以开屏类只认一件事: 屏幕上再也没有开屏广告了。
             */
            val splashStill = record.category == "splash" &&
                afterSnap != null && splashStillVisible(afterSnap)
            /*
             * 应用内的「点击类」动作不看整屏指纹。
             *
             * 用户翻一页、广告轮播一张图、底部横幅换一条，screenChanged 都会成立，
             * 于是夸克那个点了毫无反应的 ad_close_layout_container 每 3 秒被判一次
             * 「成功」，永远进不了下面的落空分支 —— 持续空点 + 每轮抓树，白烧电。
             * 点生效的直接证据只有「被点的那个节点不见了」。
             *
             * 左滑 / 返回是页面级动作，本来就该靠界面变化判断，保持原逻辑。
             */
            val clickLike = rule.actionKind != ActionKind.BACK &&
                rule.actionKind != ActionKind.SWIPE_LEFT
            /*
             * 按坐标点完却跳进了内容页（看图页 / 动态详情 / 消息提醒 / 回复列表），
             * 那不是「广告关掉了」，是把广告热区或首页内容点开了。
             *
             * 2026-11-09 酷安实测：左下 14%/83% 那一刀把界面点成了首页卡片，
             * 再一刀直接进 PhotoViewV16Activity（看图页）；旧逻辑只看
             * 「界面变了 + 广告容器没了」，于是判成跳过成功，还把这个假位置
             * 固化成 user_rules.json 里的新规则，下次继续误点。
             * 现在这种情况一律判失败：不置 splashDone、不弹提示、不记位置。
             */
            /*
             * 「界面变了 + 广告容器没了」不一定是跳成功，也可能是点进了内容页。
             * 旧版只在按坐标点过时才查这一条；
             * 2026-11-11 取消落点后不能让这道闸跟着失效 —— 改成对所有 splash
             * 记录都查，保留原有的防误判能力。
             */
            val landedInContent = activityChanged &&
                looksLikeAppContentPage(afterSnap, currentActivity ?: "")
            val sameWindow = context.windowId != null && read?.windowId == context.windowId
            val sameScene = sameWindow && !activityChanged
            val landedOnHome = !currentActivity.isNullOrEmpty() && isMainScreenAct(currentActivity.orEmpty())
            /*
             * 【2026-11-24 假成功：锚点原地没动，就不算跳过】
             *
             * 用户实测（酷安切回前台的开屏）：点了「跳过」，日志 CLICK-OK，
             * 但广告一直放到倒计时结束才进主页 —— 记录是假的。
             * 原因是这个广告是**浮在 MainActivity 上的独立窗口**，
             * `splashStillVisible(afterSnap)` 只看快照里的整屏广告容器，看不见它；
             * 而 Activity 名在点击前后都是 MainActivity，"界面变了"靠窗口刷新也能成立。
             *
             * 直接证据只有一个：**被点的那个锚点还在原地**。
             * 同文案 + 位置差 < 80px 就认为是同一个控件没动。
             */
            val ok = if (record.category == "splash") {
                ActionFeedbackPolicy.splashConfirmed(blind, landedInContent, splashStill,
                    sameWindow, activityChanged, targetGone, screenChanged, landedOnHome)
            } else if (record.category == "inapp" && clickLike) {
                (sameScene && targetGone) || (context.activity != null && activityChanged && !landedInContent)
            } else {
                targetGone || screenChanged || activityChanged
            }
            /*
             * 【2026-11-25 用户实测：豆瓣「没跳过却提示翻篇吧」的根因】
             *
             * 现场日志（16:45）：规则命中整屏 ad_view、按 position 点了两次
             * (1260,144) 都没反应 —— 那一版豆瓣开屏是「上下滑动」样式，右上角
             * 根本没有跳过按钮，只能等倒计时。两次都判了 CLICK-MISS 并把目标
             * 拉进 badTargets；**广告自己在 38.0 秒倒计时结束消失**，
             * 而另一条还在跑的验证链在 39.9 秒看到「目标没了」→ CLICK-OK →
             * 记一条跳过 + 弹「翻篇吧」。用户看到的就是「没跳过还提示」。
             *
             * 判据：**这个目标我们已经判定过「点了没反应」，它之后消失就不是这次的功劳。**
             * 不记跳过、不弹提示、也不改 splashDone —— 那是广告自己结束的，
             * 与我们无关，下一轮照常判。
             *
             * 为什么不用「第几次校验才算成功」：微信小程序实测有 attempt=2/3 才消失的
             * （点击后关闭动画慢），按次数砍会把真实的跳过记录砍掉。
             */
            val alreadyMissed = targetFp != null && badTargets.contains(targetFp)
            if (ok && alreadyMissed) {
                RunLog.i(
                    "VERIFY-LATE pkg=${record.pkg} rule=${rule.id} " +
                        "目标此前已判落空, 之后消失不计本次跳过（疑广告倒计时自己结束）attempt=$attempt"
                )
                return@postDelayed
            }
            if (ok) {
                // 抓树后已经复核完整窗口归属，最终包名仍在下方重新读取；不再重复枚举窗口。
                if (!verificationSessionCurrent(record.pkg, context)) {
                    return@postDelayed
                }
                /*
                 * 被点的节点已消失 = 这个目标完成了它的使命，立即作废
                 * 「同目标已点」指纹（2026-11-22 v76，「又跳一次后不跳」定案）。
                 *
                 * 14:05 现场日志：微信小程序的跳过按钮是广告 SDK 固定位置
                 * （294,207-402,277），下一个广告在同位置渲染同款按钮 ——
                 * 5 秒同目标冷却把它拦死，广告必然错过。v75 靠 startSession
                 * 清指纹，但 v74 豁免 matchTime 后规则不再 dormant，
                 * 所有重建触发器都等不到，会话一直不重建 —— 指纹一直活着。
                 *
                 * 这里按「目标消失」作废：小程序点击后按钮立刻消失 → 立即放行
                 * 下一个广告；搜书大师那种淡出慢、按钮一直在的场景 targetGone
                 * 不成立（靠 screenChanged 判成功）→ 指纹保留，防震动语义不变。
                 */
                /*
                 * 成功留痕（2026-11-24）。
                 *
                 * 日志里原来只有 SKIP（点击前的意图）和 TOAST-CALL（记录时），
                 * 中间"到底关掉没有"完全看不出来 —— 排查云成绩时就是卡在这里：
                 * 同一秒里连续几次 FQ 命中，分不清是"关掉了又弹一条"还是"压根没关"。
                 * 这行只在**验证通过**时打印，带判定依据，一眼能分。
                 */
                /*
                 * 顺带记一下**当前前台包名**（2026-11-24）。
                 *
                 * 云成绩那次点了 `wm_splash_jump_tv`，验证判成功、记录也写了，
                 * 但实际是跳到了抖音 —— 「Activity 变了」被当成了「广告关掉了」。
                 * 落地页通常是别的包（com.byazt.tj/… 这类广告 SDK），
                 * 只要前台包名 != 目标包名，就说明这一下跳错了，日志里要能看出来。
                 */
                // 读后新鲜活动根身份已完成最终归属复核，不重复取根或枚举窗口。
                if (!verificationSessionCurrent(record.pkg, context)) return@postDelayed
                // 确认成功后，本会话的开屏已经处理完；未知证据在上方按原次数重验。
                if (record.category == "splash") splashDone = true
                RunLog.i("CLICK-OK pkg=${record.pkg} rule=${rule.id} cat=${record.category} " +
                    "attempt=$attempt act=${currentActivity}")
                // 打开反馈菜单只是步骤成功，不能报成已关闭广告。
                val hasClosePanel = if (rule.id == "brand_wxmp_moment_ad_close") {
                    fun hasPendingPanel(node: NodeSnap): Boolean =
                        (node.visibleToUser && node.text in setOf("关闭该广告的原因", "直接关闭")) ||
                            node.children.any(::hasPendingPanel)
                    val panelVisible = hasPendingPanel(afterSnap)
                    panelVisible || runCatching {
                        GkdNodeAdapter().requireCompleteSubtree(afterSnap)
                    }.isFailure
                } else false
                val terminal = ActionFeedbackPolicy.terminalAdStep(rule.id, hasClosePanel)
                // 只合并开屏重复验证，不吞掉应用内相邻广告或后续步骤的记录。
                val now = System.currentTimeMillis()
                val dup = ActionFeedbackPolicy.duplicateSplash(record.category, record.pkg,
                    lastRecordPkg, now - lastRecordAt)
                if (terminal && recordable) {
                    lastRecordPkg = record.pkg
                    lastRecordAt = now
                }
                RunLog.event("action.verified", "pkg" to record.pkg, "ruleId" to rule.id,
                    "action" to rule.actionKind.name, "success" to true, "attempt" to attempt,
                    "durationMs" to (now - context.actionAt), "windowId" to context.windowId,
                    "activity" to currentActivity, "handled" to (!dup && recordable && terminal),
                    "reason" to if (terminal) "terminal_action" else "intermediate_step")
                val feedbackAllowed = ActionFeedbackPolicy.shouldShow(
                    isAd = showToast, verified = true,
                    inputUnchanged = verificationSessionCurrent(record.pkg, context)
                )
                RunLog.event("feedback.policy", "pkg" to record.pkg, "ruleId" to rule.id,
                    "type" to rule.category.name, "allowed" to feedbackAllowed,
                    "handled" to (!dup && recordable && terminal), "reason" to when {
                        !showToast -> "non_ad_action"
                        !terminal -> "intermediate_step"
                        dup -> "duplicate_splash"
                        !feedbackAllowed -> "user_input_changed"
                        else -> "verified_ad_feedback"
                    })
                // 成功回调先投递气泡，规则固化的同步落盘和重载留在其后。
                if (!dup && recordable && terminal) onSkip(record, feedbackAllowed)
                if (record.category == "splash") {
                    solidifySplashRule(record.pkg, context.activity, target)
                }
                return@postDelayed
            }
            trace("unconfirmed targetGone=$targetGone adVisible=$splashStill sameWindow=$sameWindow " +
                "activityChanged=$activityChanged home=$landedOnHome content=$landedInContent blind=$blind")
            if (attempt < VERIFY_MAX_ATTEMPTS) {
                verifyAfterClick(
                    rule, before, target, rectHit, record, showToast, recordable, attempt + 1, quotaEpoch, context, gestureRetried
                )
            } else {
                /*
                 * 【2026-11-24 反无障碍点击兜底：performAction 假成功时换真实触摸】
                 *
                 * 云成绩实测（14:31:52）：`CLICK action=ok` 返回 true，可节点原地不动
                 * 1.2 秒 —— 典型的「ACTION_CLICK 假成功」，只有注入的触摸才认。
                 * 原来这种情况直接记落空、把目标拉黑，等于放弃。
                 *
                 * 这里在判定落空之前，对开屏类目标补一刀手势（每个目标只补一次）。
                 * 补完重新走一遍验证；成功就正常记录，不成功再拉黑。
                 */
                if (!gestureRetried && record.pkg != CAIYUN_PACKAGE &&
                    (rule !== fallbackRule || repo.hasDedicatedSplashRule(record.pkg)) &&
                    record.category == "splash" && rule.actionKind == ActionKind.CLICK &&
                    target != null && currentTarget != null && currentTarget.visibleToUser &&
                    currentTarget.bounds == target.bounds && currentTarget.info?.windowId == context.windowId &&
                    currentTarget.info == target.info && verificationRetryCurrent(record.pkg, context)
                ) {
                    /*
                     * 【2026-11-25 修补：补救手势必须落在「跳过」上，不能点容器中心】
                     *
                     * 豆瓣实测（16:36:40）：position 规则命中整屏 `id/ad_view`，
                     * doAction 按 position 算出的落点是 (1260,144) —— 右上角跳过区。
                     * 这里原来一律 `gestureAt(target.bounds)`，即**容器中心 (720,1584)**。
                     * 整屏广告的 ad_view 是 clickable 的（点哪都跳落地页），
                     * 所以这一刀等于主动点开了广告 —— 用户看到的是「跳了半天跳进广告」。
                     *
                     * 现在落点规则与 doAction 完全一致：
                     *   - 声明了 position → 按 position 换算到同一块目标 rect 上；
                     *   - 没有 position 的大容器（宽>50%屏 或 高>20%屏）→ 不补这一刀，
                     *     因为容器中心的语义就是「点开广告」，与 doAction 的尺寸闸同口径；
                     *   - 其余（真正的跳过小按钮）→ 照旧点中心。
                     */
                    val retryRect: Rect? = when {
                        rule.position != null -> {
                            val p = rule.position.point(target.bounds)
                            val px = p?.first?.toInt()
                            val py = p?.second?.toInt()
                            if (px != null && py != null &&
                                screenW > 0 && screenH > 0 &&
                                px in 0 until screenW && py in 0 until screenH
                            ) {
                                Rect(px - 2, py - 2, px + 2, py + 2)
                            } else null
                        }
                        screenW > 0 && screenH > 0 &&
                            (target.bounds.width() > screenW * 0.5f ||
                                target.bounds.height() > screenH * 0.2f) -> null
                        else -> target.bounds
                    }
                    if (retryRect == null) {
                        RunLog.i(
                            "CLICK-MISS→GESTURE 放弃 pkg=${record.pkg} rule=${rule.id} " +
                                "落点不可换算或命中大容器 @${target.bounds}, 不按容器中心点"
                        )
                    } else {
                        RunLog.i(
                            "CLICK-MISS→GESTURE pkg=${record.pkg} rule=${rule.id} " +
                                "performAction 假成功, 改用真实触摸重试 @$retryRect"
                        )
                        val tap = TapVerification().apply {
                            verify = {
                                verifyAfterClick(
                                    rule, before, target, rectHit, record, showToast, recordable, 0,
                                    quotaEpoch, context, gestureRetried = true,
                                )
                            }
                        }
                        if (verificationRetryCurrent(record.pkg, context) && gestureAt(retryRect, tap = tap)) {
                            return@postDelayed
                        }
                    }
                }
                // 一直没变化 => 落空；把这一屏的结构记下来，供下次排查
                if (record.category == "splash") dumpSplashTree("click-miss rule=${rule.id}")
                // 原生规则在系统接收动作时已提交；后验只管记录与防误触。
                if (rule.nativeScopeId == null) rule.refundMissedAction(quotaEpoch)
                // 记住这个点不动的目标, 下次换一个候选:
                // 微博 / 豆瓣这类 App 会把假「跳过」摆在真「跳过」旁边,
                // 不换目标的话会一直点同一个假按钮。
                //
                // 原来只拉黑 SPLASH 类。夸克那条 `ad_close_layout_container`（INAPP）
                // 点了十来次全是 CLICK-MISS，界面上那个容器是块死肉，于是每 3 秒重点一次，
                // 而且它 `acted=true; break` 把后面的左滑规则全挡住了（2026-11-06 实测）。
                // 点了没反应就该放弃这个节点，不分类别。
                if (targetFp != null && badTargets.size < 24) {
                    badTargets.add(targetFp)
                }
                /*
                 * 应用内点击落空 => 整条规则停 30 秒。
                 *
                 * 以前只把「这个节点」拉黑，规则本身仍在候选队列里，默认冷却 3 秒一过
                 * 又点一次；广告轮播换张图、bounds 一变指纹就对不上，于是永远点不停。
                 * 用户明确反馈过「每 3 秒点一次的无效规则」。冷却按规则算，不再按节点算。
                 *
                 * 开屏类不加这条：跳过按钮常在倒计时里，前几次点不动是正常的，
                 * 必须继续每 3 秒重试，否则倒计时结束反而没人去点了。
                 */
                if (record.category == "inapp" && clickLike) {
                    rule.blockedUntil = System.currentTimeMillis() + 30_000L
                }
                /*
                 * 保持「连续成功」这个说法成立: 这次落空了, 之前攒的那次就不算。
                 * 否则「两次成功」很可能是一次真成功 + 一次很早以前的偶发。
                 */
                if (rule.category == RuleCategory.SPLASH) settings.resetSplashStreak(record.pkg)
                RunLog.i("CLICK-MISS pkg=${record.pkg} rule=${rule.id} 界面无变化, 本次不计跳过"
                )
            }
        })
    }
    */

    /**
     * 目标指纹: 控件 ID + 位置（位置**量化**到 64px 一格）。
     *
     * 刻意不含文案 —— 跳过按钮的文案在倒计时期间会变 ("跳过 5" -> "跳过 4"),
     * 带上文案会导致「目标还在」判断失效。
     *
     * 位置必须量化（2026-11-17）：123 云盘开屏广告那个 `ms_skipView_container`
     * 是自绘遮罩，广告布局一动它的 rect 就跟着挪几十像素 —— 精确坐标算出来的指纹
     * 每次都不同，于是「点过没反应」的名单（badTargets）永远认不出它，
     * 引擎就每隔 1.5 秒再点一次：用户看到的是**一直在循环**（每点一次震一下、
     * 弹一次「翻篇吧」）。按 64px 量化后，同一个节点挪动一点仍是同一个指纹，
     * 点过一次就进名单，不再重复点。
     */
    private fun targetFingerprint(node: NodeSnap?): String? {
        if (node == null) return null
        val vid = node.vid ?: ""
        val cls = node.className?.substringAfterLast('.') ?: ""
        fun q(v: Int) = v / 64
        return "$cls#$vid|${q(node.bounds.left)},${q(node.bounds.top)}," +
            "${q(node.bounds.right)},${q(node.bounds.bottom)}"
    }

    private fun findTarget(snap: NodeSnap, fp: String): NodeSnap? {
        if (targetFingerprint(snap) == fp) return snap
        for (child in snap.children) findTarget(child, fp)?.let { return it }
        return null
    }

    private fun snapshotSkipNodeAt(snap: NodeSnap, rect: Rect): Boolean {
        val label = listOf(snap.text, snap.desc).filterNotNull().joinToString(" ")
        if (snap.visibleToUser && snap.bounds.contains(rect.centerX(), rect.centerY()) &&
            (label.contains("跳过") || label.contains("跳過") || label.contains("skip", true))
        ) return true
        return snap.children.any { snapshotSkipNodeAt(it, rect) }
    }

    /** 是否还有可见的、名字里带 skip 的全屏节点 (确认自绘广告仍挂在屏幕上) */
    private fun hasVisibleSkipNode(snap: NodeSnap): Boolean {
        val screenArea = sceneW.toLong() * sceneH
        var hit = false
        fun walk(n: NodeSnap) {
            if (hit) return
            val b = n.bounds
            val area = b.width().toLong() * b.height().toLong()
            val v = n.vid?.lowercase()
            if (area >= screenArea * 60 / 100 && n.visibleToUser &&
                v != null && (v.contains("skip") || v.contains("跳过"))
            ) {
                hit = true
                return
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return hit
    }

    /** 是否有「整块广告＝一个自绘画布」的节点 (豆瓣这类) */
    private fun hasFullscreenSkipNode(snap: NodeSnap): Boolean {
        val screenArea = sceneW.toLong() * sceneH
        var hit = false
        fun walk(n: NodeSnap) {
            if (hit) return
            val b = n.bounds
            val area = b.width().toLong() * b.height().toLong()
            if (area >= screenArea * 80 / 100) {
                val v = n.vid?.lowercase()
                val named = v != null && (v.contains("skip") || v.contains("跳过"))
                val triedAndMissed = badTargets.contains(targetFingerprint(n) ?: "")
                if (named || triedAndMissed) {
                    hit = true
                    return
                }
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        return hit
    }

    /**
     * 页面级左滑（阅读器插页广告）。用窗口区域而不是整屏：小窗 / 分屏下滑出
     * 窗口范围是不生效的。速度快了会被当成 fling 一次翻好几页，慢了会变成拖拽选中文字。
     */
    private fun swipeLeft(snap: NodeSnap? = null, tap: ActionCompletion? = null): Boolean {
        val left = sceneLeft
        val w = sceneW
        val y = safeSwipeY(snap).toFloat()
        if (w <= 0) return false
        val fromX = left + w * 0.86f
        val toX = left + w * 0.14f
        val path = Path().apply {
            moveTo(fromX, y)
            lineTo(toX, y)
        }
        val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(
            path, 0, 180
        )
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(stroke).build()
        val ok = dispatchResultGesture(gesture, tap)
        if (ok) lastSwipeAt = System.currentTimeMillis()
        RunLog.i(if (ok) "SWIPE 左滑翻页 (${fromX.toInt()} -> ${toX.toInt()}, y=${y.toInt()})"
            else "SWIPE 被系统拒绝"
        )
        return ok
    }

    /**
     * 按规则自带的 swipeArg 坐标滑动（2026-11-23）。
     *
     * 坐标是算式，变量有四个：width/height = 命中节点的宽高，screenWidth/screenHeight = 屏幕。
     * 求值只支持实测出现的三种形态（`a * b` / `a / b` / `a`），不引入表达式引擎。
     */
    private fun swipeByArg(snap: NodeSnap?, rule: Rule, tap: ActionCompletion? = null): Boolean {
        if (snap == null) return false
        val b = snap.bounds
        val bw = b.width()
        val bh = b.height()
        val x1 = evalCoord(rule.swipeStartX, bw, bh) + b.left
        val y1 = evalCoord(rule.swipeStartY, bw, bh) + b.top
        val x2 = evalCoord(rule.swipeEndX, bw, bh) + b.left
        val y2 = evalCoord(rule.swipeEndY, bw, bh) + b.top
        if (x1 <= 0f && y1 <= 0f) return false
        val dur = rule.swipeDurationMs.coerceIn(50L, 2000L)
        val path = Path().apply {
            moveTo(x1.coerceIn(0f, screenW.toFloat()), y1.coerceIn(0f, screenH.toFloat()))
            lineTo(x2.coerceIn(0f, screenW.toFloat()), y2.coerceIn(0f, screenH.toFloat()))
        }
        val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, dur)
        val gesture = android.accessibilityservice.GestureDescription.Builder().addStroke(stroke).build()
        val ok = dispatchResultGesture(gesture, tap)
        if (ok) lastSwipeAt = System.currentTimeMillis()
        RunLog.i(
            if (ok) "SWIPE 按规则 (${x1.toInt()},${y1.toInt()} -> ${x2.toInt()},${y2.toInt()} ${dur}ms)"
            else "SWIPE 被系统拒绝"
        )
        return ok
    }

    /** 滑动与点按采用同一动作结果语义：仅completed提交，取消不提交，不追加结果读取。 */
    private fun dispatchResultGesture(
        gesture: android.accessibilityservice.GestureDescription, tap: ActionCompletion?,
    ): Boolean {
        if (!screenActionCurrent() || paymentSuspended || settings.silentMode) return false
        val accepted = try {
            service.dispatchGesture(gesture,
                object : android.accessibilityservice.AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(g: android.accessibilityservice.GestureDescription?) {
                        handler.post { tap?.complete(true) }
                    }
                    override fun onCancelled(g: android.accessibilityservice.GestureDescription?) {
                        handler.post { tap?.complete(false) }
                    }
                }, gestureCallbackHandler)
        } catch (_: Exception) { false }
        if (accepted) tap?.submitted()
        return accepted
    }

    /** 算式求值：把 width/height/screenWidth/screenHeight 换成立即值，再算一次 a*b / a/b / a */
    private fun evalCoord(expr: String, bw: Int, bh: Int): Float {
        if (expr.isBlank()) return 0f
        var t = expr.replace(" ", "")
        // 先换长的变量名，避免 screenWidth 被 width 抢先替换
        t = t.replace("screenWidth", screenW.toString())
        t = t.replace("screenHeight", screenH.toString())
        t = t.replace("width", bw.toString())
        t = t.replace("height", bh.toString())
        val m = Regex("^([0-9.]+)([*/])([0-9.]+)$").find(t)
        if (m != null) {
            val a = m.groupValues[1].toFloatOrNull() ?: return 0f
            val c = m.groupValues[3].toFloatOrNull() ?: return 0f
            return if (m.groupValues[2] == "*") a * c else if (c != 0f) a / c else 0f
        }
        return t.toFloatOrNull() ?: 0f
    }

    /**
     * 给左滑挑一条「不穿过可点控件」的水平线。
     *
     * 插页广告页中部常常就是一整块可点击的广告图，手势起点落在上面时，某些自绘
     * 广告 View 会把这一下当成点击 -> 直接跳进广告落地页，用户得连按几次返回才能
     * 回到小说（2026-11-07 反馈「偶尔误触，退出很繁琐」）。
     *
     * 阅读页根布局本身也常是 clickable 的全屏 ViewGroup（实测夸克正文页就是），
     * 所以只避开「小而明确」的可点控件：高度 < 屏高 1/3、面积 < 屏面积 1/4。
     */
    private fun safeSwipeY(snap: NodeSnap?): Int {
        val top = sceneTop
        val h = sceneH
        if (snap == null || h <= 0 || sceneW <= 0) return top + h / 2
        val bands = ArrayList<IntRange>(16)
        fun walk(n: NodeSnap) {
            val b = n.bounds
            val bw = b.width()
            val bh = b.height()
            if (n.visibleToUser && (n.clickable || n.longClickable) && bw > 0 && bh > 0 &&
                bh < h / 3 && bw.toLong() * bh < sceneW.toLong() * h / 4
            ) {
                bands.add((b.top - 12)..(b.bottom + 12))
            }
            for (c in n.children) walk(c)
        }
        walk(snap)
        // 优先屏幕正中（最像翻页），再往上下找一条干净的水平线
        for (f in floatArrayOf(0.50f, 0.44f, 0.56f, 0.38f, 0.62f, 0.32f, 0.68f)) {
            val y = top + (h * f).toInt()
            if (bands.none { y in it }) return y
        }
        return top + h / 2
    }

    /**
     * 抓一次树，并把「这次抓到的窗口区域」记下来。
     * 小窗 / 分屏下根节点的 bounds 就是那块小窗的范围，面积判定按它来算才不会越界。
     */
    private fun captureSnap(): NodeSnap? {
        val snap = captureSnapRaw()
        if (snap != null) {
            val b = snap.bounds
            if (b.width() > 0 && b.height() > 0 && b.left >= 0 && b.top >= 0) winRect.set(b)
        }
        return snap
    }

    private fun captureSnapRaw(): NodeSnap? {
        /*
         * 优先取「最上层的应用窗口」，**无条件**。
         *
         * `rootInActiveWindow` 在很多场景下给的不是用户看到的那一层：
         *
         *   1. B站开屏广告浮在主界面上 → 给的是主界面空壳（nodes=1）；
         *   2. 123云盘的会员弹窗是独立窗口 → 给的是主界面（nodes=14），
         *      而弹窗那一层有 23 个节点、含「畅享无广告纯净体验」；
         *   3. 酷安的自绘开屏 → 那一层连一个可见节点都没有，探测因此从没启动过
         *      （日志只有 `WIN ... FrameLayout`，没有 PROBE）。
         *
         * 判据是「谁在最上面」—— 那就是用户眼前的东西，跟节点数无关。
         * 连 0 个节点的窗口也照用：自绘广告本来就没有可读节点，只能靠坐标点。
         *
         * 需要 manifest 里的 flagRetrieveInteractiveWindows（已加）。
         */
        val winSnap = topAppWindowSnap()
        /*
         * WebView 页面的补救抓取。
         *
         * 夸克「小说会员收银台」实测：同一时刻连抓三次，有时 202 个节点、WebView 内部
         * （panel / 开通VIP阅读无广告 / 关闭广告）全在；有时只有 130 个节点，WebView
         * 只剩一层壳 —— 子节点一个都读不到。这是 WebView 虚拟节点在应用侧 getChild
         * 的时序问题（uiautomator 走系统权限，每次都能看到）。
         *
         * 所以只要「本应用有阅读页规则」且树里有 WebView，就再从 rootInActiveWindow
         * 抓一棵，取更完整的那个。多抓一棵只在 WebView 页面上发生，普通应用不受影响。
         */
        if (winSnap != null && hasInappBrandRule(currentPkg ?: "") && containsWebView(winSnap)) {
            val alt = try { service.rootInActiveWindow } catch (_: Exception) { null }
            if (alt != null) {
                val altSnap = TreeSnapshot.capture(alt, settings.nodeLimit, screenW, screenH)
                if (altSnap != null &&
                    visibleNodeCount(altSnap) > visibleNodeCount(winSnap)
                ) {
                    return altSnap
                }
            }
        }
        winSnap?.let { return it }

        /* windows 拿不到（极少数机型 / 权限被收回）时才退回 rootInActiveWindow */
        val first = try { service.rootInActiveWindow } catch (_: Exception) { null }
        TreeSnapshot.capture(first, settings.nodeLimit, screenW, screenH)?.let { return it }
        /*
         * SurfaceView 播放的开屏（京东那种）在首帧时根节点可能拿不到内容，
         * 立刻再取一次往往就有了 —— 跨进程调用本身有几十毫秒的间隔，不是空转。
         */
        val second = try { service.rootInActiveWindow } catch (_: Exception) { null } ?: return null
        if (second === first) return null
        return TreeSnapshot.capture(second, settings.nodeLimit, screenW, screenH)
    }

    /** 树里有没有 WebView（判断要不要做那次「补救抓取」） */
    private fun containsWebView(root: NodeSnap): Boolean {
        var found = false
        fun walk(n: NodeSnap) {
            if (found) return
            if (n.className?.contains("WebView") == true) {
                found = true
                return
            }
            for (c in n.children) walk(c)
        }
        walk(root)
        return found
    }

    /** 只取包名: 小窗场景先要知道「现在最上层是哪个应用」, 不需要整棵树 */
    private fun topAppWindowPkg(): String? {
        val wins = windowList() ?: return null
        for (w in wins) {
            if (w.type != android.view.accessibility.AccessibilityWindowInfo
                    .TYPE_APPLICATION
            ) continue
            val root = try { w.root } catch (_: Exception) { null } ?: continue
            val p = try { root.packageName?.toString() } catch (_: Exception) { null }
                ?: continue
            if (p == service.packageName) continue
            if (isSystemUiPkg(p) || isSystemWindow(p)) continue
            return p
        }
        return null
    }

    /**
     * 从桌面点图标之后的一小段「待观察」。
     *
     * 应用的 `TYPE_WINDOW_STATE_CHANGED` 到得很晚 —— 中国移动实测 1.5 秒才来，
     * 而它的开屏广告在 0.5~1.5 秒就播完了。等事件到了再建会话，整段广告已经错过，
     * 这就是「李跳跳能跳、我们跳不了」的差别所在：它应用一露头就开始搜，不等 Activity 事件。
     *
     * 这里在「回到桌面」时挂一个 3 秒的短观察：每 150ms 读一次窗口栈（**只查包名，不抓树**），
     * 一旦有真实应用成为最上层，立刻建会话并扫一次。用户从桌面点图标是绝大多数冷启动的
     * 真实路径，所以这段观察能覆盖到。
     *
     * 开销上限：3 秒 / 150ms = 20 次 `service.windows`，每次不到 1ms，而且只在
     * 「刚离开桌面」这一小段存在；回桌面本身仍然零抓树、零订阅（eventTypes 不变）。
     */
    private var launchWatch: Runnable? = null

    private fun armLaunchWatch() {
        if (settings.silentMode) return
        launchWatch?.let { handler.removeCallbacks(it) }
        launchWatch = null
        val deadline = System.currentTimeMillis() + 3_000L
        val task = object : Runnable {
            override fun run() {
                if (paused || !screenAwake() || System.currentTimeMillis() > deadline) {
                    launchWatch = null
                    return
                }
                val top = topAppWindowPkg()
                if (top != null && top.isNotEmpty() &&
                    !isLauncher(top) && !isSystemUiPkg(top) && !isSystemWindow(top)
                ) {
                    launchWatch = null
                    if (top != sessionPkg || sessionStart == 0L) {
                        startSession(top)
                        run(force = true)
                    }
                    return
                }
                handler.postDelayed(this, 150L)
            }
        }
        launchWatch = task
        handler.postDelayed(task, 150L)
    }

    /**
     * 从窗口栈最上层往下找第一个「别的应用」的应用窗口。
     *
     * 只取 TYPE_APPLICATION —— 输入法、通知栏、截屏浮窗都是别的 type，不能乱抓。
     * 跳过自己的窗口，免得开屏窗口没起来时抓到自己。
     */
    private fun snapshotOwnedBy(snap: NodeSnap, pkg: String): Boolean =
        readNodeWithTimeout("snapshot-owner") {
            snap.info?.let { it.packageName?.toString() == pkg && it.windowId >= 0 } == true
        } == true

    private fun captureOwnedSnapshot(root: AccessibilityNodeInfo, pkg: String,
        nodeLimit: Int, maxDepth: Int): NodeSnap? = readNodeWithTimeout("capture-snapshot", diagnostic = DiagnosticWork.SNAPSHOT_SUBMITTED) {
        val windowId = root.windowId
        if (root.packageName?.toString() != pkg) return@readNodeWithTimeout null
        val snap = TreeSnapshot.capture(root, nodeLimit, screenW, screenH, maxDepth)
        snap?.takeIf { root.packageName?.toString() == pkg && root.windowId == windowId }
    }

    private fun topAppWindowSnap(nodeLimit: Int = settings.nodeLimit, maxDepth: Int = 26): NodeSnap? =
        readTopAppWindowSnapshot(nodeLimit, maxDepth)?.getOrNull()

    // 已完成的查找可以没有目标；超时、无槽或窗口列表不可用由外层 null 表示。
    private fun readTopAppWindowSnapshot(nodeLimit: Int, maxDepth: Int,
        windows: List<android.view.accessibility.AccessibilityWindowInfo>? = null,
        rootSnap: RootSnap? = null): Result<NodeSnap?>? {
        val pkg = currentPkg ?: return null
        return readNodeWithTimeout("top-window-snapshot", diagnostic = DiagnosticWork.SNAPSHOT_SUBMITTED) {
            val wins = windows ?: rootSnap?.windows ?: windowList() ?: return@readNodeWithTimeout null
            Result.success(topAppWindowSnapRaw(pkg, nodeLimit, maxDepth, wins, debugDump && windows == null,
                rootSnap))
        }
    }

    private fun topAppWindowSnapRaw(expectedPackage: String, nodeLimit: Int, maxDepth: Int,
        wins: List<android.view.accessibility.AccessibilityWindowInfo>, logWindows: Boolean,
        rootSnap: RootSnap?): NodeSnap? {
        /*
         * 诊断：把当前窗口栈整个打出来。
         *
         * 启动读取复用时只记录现有的窗口元数据，不为了诊断额外取根；其余保持旧日志。
         * 中国移动这条查了很久没定论，症结就是日志里只有「抓到的那棵树」，
         * 没有「同一时刻窗口栈里到底有几个窗口」—— 分不清「广告不在树里」
         * 和「压根没有这个窗口」。
         */
        if (logWindows) {
            val sb = StringBuilder()
            wins.forEachIndexed { i, w ->
                val t = try { w.type } catch (_: Exception) { -1 }
                val r = if (rootSnap == null) windowRoot(w) else null
                val p = if (rootSnap == null) try { r?.packageName?.toString() } catch (_: Exception) { null }
                    else if (w.id == rootSnap.windowRootId) rootSnap.pkg else windowPackageHint(w)
                sb.append("\n  #").append(i).append(" type=").append(t)
                    .append(" pkg=").append(p ?: "?")
                    .append(" root=").append(when {
                        rootSnap == null -> if (r != null) "y" else "n"
                        w.id == rootSnap.windowRootId -> "y"
                        else -> "unchecked"
                    })
            }
            RunLog.i("WINS count=${wins.size}$sb")
        }
        /*
         * 正序遍历: getWindows() 返回的列表**第一个就是最上层窗口**。
         *
         * 这里原来写的是 asReversed()，等于从最下层开始找 —— B站的开屏广告
         * 是盖在主界面上的独立窗口，结果永远先取到下面那个主界面的空壳
         * (实测 TREE nodes=1)，广告窗口根本轮不到。同一时刻 uiautomator dump
         * 能看到「跳过 2」，我们看不到，差别就在这一个字。
         */
        var firstSnap: NodeSnap? = null
        var secondSnap: NodeSnap? = null
        var seen = 0
        for (w in wins) {
            if (w.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = windowRoot(w, rootSnap) ?: continue
            val pkg = try { root.packageName?.toString() } catch (_: Exception) { null } ?: continue
            if (pkg != expectedPackage) continue
            val windowId = root.windowId
            if (windowId != w.id) continue
            val snap = TreeSnapshot.capture(root, nodeLimit, screenW, screenH, maxDepth) ?: continue
            if (root.packageName?.toString() != expectedPackage || root.windowId != windowId) continue
            if (seen == 0) firstSnap = snap else { secondSnap = snap; break }
            seen++
        }
        /*
         * 取哪一棵：默认「最上面那个」。
         *
         * 但夸克「小说会员收银台」实测是**同包的两个应用窗口**：一个是首页 WebView
         * （130 节点），一个是盖在上面的会员 WebView（202 节点）。getWindows() 在 ColorOS 上
         * 返回的那一个不一定是弹窗，于是同一时刻反复抓树，一会儿 202（能读到弹窗）、
         * 一会儿 130（只有首页）—— 规则命中全看运气。
         *
         * 判据：最上层那个如果是空壳（≤3 个可见节点，自绘广告/刚起来的窗口），
         * 保持原样（只能靠坐标点，不能用下面那层）；否则取节点更多的那个窗口。
         * 最多只抓两个窗口，成本有上限。
         */
        val first = firstSnap ?: return null
        val second = secondSnap ?: return first
        return if (visibleNodeCount(first) > 3 &&
            visibleNodeCount(second) > visibleNodeCount(first)
        ) second else first
    }

    /**
     * 找出「候选规则能命中」的那个上层窗口。
     *
     * 广告弹窗经常是**独立窗口**（迅雷的会员推广弹窗、主页面之上的浮层）：
     * `rootInActiveWindow` 给的是底下那个主页面，弹窗里的控件压根不在树里。
     * 老的「上层窗口节点更多就换」判据在弹窗上永远不成立 —— 弹窗通常只有几个节点，
     * 比主页面少得多。
     *
     * 这里的判据是**内容**：这棵树上有没有候选规则要的东西。有就整棵换过去，
     * 之后仍然走原来那套带全部闸门的匹配流程（信息流排除、面积、可见性…），
     * 动作侧的安全边界一点没松。
     */
    private fun overlayWindowWithTarget(candidates: List<Rule>): NodeSnap? {
        val pkg = currentPkg ?: return null
        return readNodeWithTimeout("overlay-snapshot", diagnostic = DiagnosticWork.SNAPSHOT_SUBMITTED) {
            overlayWindowWithTargetRaw(candidates, pkg)
        }
    }

    private fun overlayWindowWithTargetRaw(candidates: List<Rule>, pkg: String): NodeSnap? {
        if (candidates.isEmpty()) return null
        val sels = candidates.mapNotNull { it.compiled }
        if (sels.isEmpty()) return null
        val wins = windowList() ?: return null
        var seen = 0
        for (w in wins) {
            if (w.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue
            if (seen >= 2) break
            val p = windowPkgOf(w) ?: continue
            if (p != pkg) continue
            val root = try { w.root } catch (_: Exception) { null } ?: continue
            if (root.packageName?.toString() != pkg || root.windowId != w.id) continue
            seen++
            // 弹窗窗口通常很小（迅雷那条只有 6 个节点），浅抓就够，别按开屏的上限抓
            val snap = TreeSnapshot.capture(root, 300, screenW, screenH, 16) ?: continue
            val hit = try {
                SelectorMatcher.findAllBatch(sels, snap).values.any { it.isNotEmpty() }
            } catch (_: Exception) {
                false
            }
            if (hit && root.packageName?.toString() == pkg && root.windowId == w.id) return snap
        }
        return null
    }

    /**
     * 当前这个包有几个应用窗口。
     *
     * 只读窗口列表的元信息（包名靠隐藏字段反射读，不取 root），一次几十微秒。
     * 数量变了 = 有浮层/弹窗窗口出现或消失 —— 这是「去窗口栈里多看一眼」的精确触发条件。
     */
    private fun appWindowCount(pkg: String?, rootSnap: RootSnap?): Int {
        if (pkg.isNullOrEmpty()) return -1
        return readNodeWithTimeout("window-count") {
            val wins = rootSnap?.windows ?: windowList() ?: return@readNodeWithTimeout -1
            wins.count { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION && windowPkgOf(it, rootSnap) == pkg }
        } ?: -1
    }

    /**
     * 目标是不是在**播放器容器**里（视频区 / 播放页）。
     *
     * B站的「N 秒后将展示广告 [取消]」浮层就长在播放器里，而整个详情页是一个 ScrollView ——
     * 目标因此被「在可滚动列表里就不当弹窗处理」那道闸门挡下，规则匹配上了也永远不点。
     *
     * 播放器里的按钮不是信息流卡片的负反馈入口（那是「不感兴趣 / 减少此类」那一类），
     * 点它只是关掉一条广告，所以这里给品牌规则开一个口子：目标在播放器容器里时豁免。
     */
    private fun insidePlayerContainer(n: NodeSnap?): Boolean {
        var cur = n?.parent
        var up = 0
        while (cur != null && up < 24) {
            val v = cur.vid?.lowercase()
            if (v != null && (v.contains("video_container") || v.contains("video_area") ||
                    v.contains("player") || v.contains("video_player")
                )
            ) return true
            cur = cur.parent
            up++
        }
        return false
    }

    /**
     * 系统通道快路径：用系统索引定位目标，命中就动手，**整棵树一次都不抓**。
     *
     * 适用面（其余一律走抓树兜底）：
     *   - 选择器里能抽出**可用系统索引查的条件**（控件 ID / 控件 ID 末段 / 文案）；
     *   - 规则没有必须从同一棵整树验证的前置或排除选择器。
     *
     * Activity 和开屏广告迹象可用于诊断，不代替规则写明的条件。
     *
     * 闸门一条不减：可见、启用、面积、危险文案、信息流处置、列表容器、冷却与配额。
     */
    private fun trySystemIndexPath(
        candidates: List<Rule>,
        root: AccessibilityNodeInfo,
        pkg: String,
        rootSnap: RootSnap?,
    ): Boolean {
        // 要查索引的根：当前活动窗口 + 本应用的上层窗口（广告浮层常是独立窗口）
        val roots = ArrayList<AccessibilityNodeInfo>()
        roots.add(root)
        try {
            val wins = rootSnap?.windows ?: windowList()
            if (wins != null) {
                var seen = 0
                for (w in wins) {
                    if (seen >= 3) break
                    if (w.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    if (w.id == rootSnap?.windowRootId) continue
                    val p = if (rootSnap == null) windowPkgOf(w) else windowPackageHint(w)
                    if ((p != null && p != pkg) || (rootSnap == null && p == null)) continue
                    val r = windowRoot(w, rootSnap) ?: continue
                    if (r === root || (rootSnap != null && (r.windowId != w.id || r.packageName?.toString() != pkg))) continue
                    roots.add(r)
                    seen++
                }
            }
        } catch (_: Exception) {
        }
        return trySystemIndexOn(candidates, roots, pkg)
    }

    /**
     * 系统通道本体：在给定的若干个根上用系统索引找目标。
     *
     * 根的来源决定能看见什么：
     *   - 活动窗口的根：系统节点缓存覆盖得到，索引查得到；
     *   - **事件来源**（`AccessibilityEvent.source`）：系统给的真实窗口句柄 —— 微信那种
     *     `rootInActiveWindow` 是空壳的情况，靠它才查得到（见 [onEventSource]）；
     *   - 上层窗口的根：广告浮层常是独立窗口，系统缓存里没有，索引多半查不到 ——
     *     那种只能靠抓树兜底。
     */
    private fun trySystemIndexOn(
        candidates: List<Rule>,
        roots: List<AccessibilityNodeInfo>,
        pkg: String
    ): Boolean {
        if (candidates.isEmpty() || roots.isEmpty()) return false
        val now = System.currentTimeMillis()
        var queries = 0
        // 入口探针：5 秒一条，确认快路径确实被调用（只在 debugDump 下打印）
        if (debugDump && now - lastFqTraceAt > 5_000L) {
            lastFqTraceAt = now
            RunLog.i("FQ 进入 pkg=$pkg 候选=${candidates.size} 根=${roots.size} " +
                    "首个锚点=${SystemIndex.anchors(candidates.firstOrNull()?.matchSelector ?: "")}")
        }
        // 探针顺序：**关闭类锚点优先**（skip/jump 类控件 ID、「跳过」文案）——
        // 它们才是真正想找的按钮；全局规则里那些「第三方应用 / 扭动手机」之类的
        // 锚点几乎永远查不到，却会把每轮 14 次的查询预算占光。
        for (rule in orderedForQuery(candidates.filter { it.nativeScopeId == null }, pkg, now)) {
            if (queries >= SystemIndex.MAX_QUERIES) break
            if (!rule.valid || !subscriptionPreKeysReady(rule, pkg)) continue
            val sel = rule.compiled ?: continue
            val targets = SystemIndex.anchors(rule.matchSelector)
            if (LocalQuerySafety.requiresFullTree(sel, matchRoot = rule.matchRoot == true,
                    requiresCompleteScope = rule.requiresTreeConditions) || rule.actionSelector != null || targets.isEmpty()) {
                if (rule.nativeScopeId != null) return false
                continue
            }
            // 冷却与配额
            if (rule.nativeScopeId != null) {
                if (!nativeActionAllowed(rule, pkg, now)) continue
            } else {
                val cd = rule.actionCooldownMs(DEFAULT_COOLDOWN_MS)
                if (now - rule.lastActionAt < cd) continue
                val maxFire = if (rule.actionMax > 0) rule.actionMax else MAX_FIRE_PER_SESSION
                if (rule.actionCount >= maxFire) continue
            }
            // 场景诊断与规则条件分开；需整树验证的规则已在上面让位。
            val dismissal = rule.category != RuleCategory.SPLASH &&
                targets.any { SystemIndex.isDismissalTarget(it) }
            val actOk = rule.activityIds?.any { activityMatchesNow(it) } == true
            var adEvidence = false
            if (!dismissal && !actOk && rule.category == RuleCategory.SPLASH) {
                val act = (currentActivity ?: "").lowercase()
                if (act.contains("splash") || act.contains("launch") ||
                    act.contains("adactivity") || act.contains("advert")
                ) {
                    adEvidence = true
                } else {
                    for (w in SPLASH_AD_PHRASES) {
                        queries++
                        if (roots.any { r -> SystemIndex.hasText(r, w) }) {
                            adEvidence = true
                            break
                        }
                    }
                    if (!adEvidence) {
                        queries++
                        adEvidence = roots.any { r -> SystemIndex.hasText(r, "广告") }
                    }
                }
            }
            /*
             * 【2026-11-24 开屏场景本身就是证据 —— 酷安新版开屏】
             *
             * 酷安这一版开屏是 WebView/图片自绘：树里既没有「跳过」也没有「广告」，
             * 上面那段文本证据永远拿不到，于是整组开屏规则被这道闸全部拒掉
             * （日志 `FQ 跳过 rule=gkd:com.coolapk.market:0:0:0 无上下文证据 ... ad=false`）。
             *
             * 用户定板：**不做坐标规则**（要适配不同分辨率和折叠屏），
             * 自绘按钮也一定有可点的绘制区域节点，点它中心即可 —— 订阅里那条
             * `@View[text=null][clickable=true][childCount=0][width<200&&height<200]`
             * 抓的就是这个区域。所以缺的不是选择器，是这道闸。
             *
             * 这里补一条场景证据：**刚被打开的应用 + 仍在开屏窗口内**，
             * 对 SPLASH 类规则就等同于「正在放开屏」。限定 category==SPLASH
             * 且时长在 splashWindowMs 内，应用内规则完全不受影响。
             */
            if (!adEvidence && rule.category == RuleCategory.SPLASH &&
                sessionStart > 0L && now - sessionStart <= splashWindowMs
            ) {
                adEvidence = true
            }
            /*
             * 【2026-11-24 用户定板：规则存在就不能被挡】
             *
             * 这里原来是一道 `continue` 闸：四条证据（dismissal / activityIds /
             * 上下文选择器 / 广告证据）全不成立就跳过这条规则。它是我们自己加的，
             * GKD 没有对应概念 —— GKD 的 fastQuery 语义是「规则怎么写就怎么匹配」。
             *
             * 代价已经出现三次：酷安新版开屏（树里无文字、Activity 不含 splash）、
             * 酷安评论区广告、夸克阅读页插页广告（锚点是「去广告」，不算关闭类），
             * 规则与选择器全对，却全被这道闸整组拒掉。
             *
             * 用户要求：**有规则的一定不能挡**。所以闸去掉，只留一行debug记录便于排查。
             * 兜底责任回到规则本身（选择器宽度）+ 既有的其它安全校验
             * （搜索页、输入框、尺寸、全局规则的边缘与一次性限制）。
             */
            if (debugDump && !dismissal && !actOk && !adEvidence) {
                RunLog.i("FQ 无场景证据但仍匹配 rule=${rule.id} " +
                        "(dismissal=$dismissal act=$actOk ad=$adEvidence)")
            }
            for (t in targets) {
                for (r in roots) {
                    queries++
                    val queryStarted = android.os.SystemClock.elapsedRealtime()
                    val hits = SystemIndex.query(r, t, pkg)
                    if (RunLog.isEnabled()) RunLog.sampleEvent(
                        "index:$pkg:${rule.id}:${t.kind}:${t.value}:${hits.size}", 2_000L,
                        "query.index", "pkg" to pkg, "ruleId" to rule.id,
                        "route" to "system_index", "type" to t.kind.name,
                        "count" to hits.size, "total" to roots.size, "index" to queries,
                        "costMs" to (android.os.SystemClock.elapsedRealtime() - queryStarted),
                        "reason" to if (hits.isEmpty()) "no_anchor" else "anchor_found")
                    if (debugDump) {
                        RunLog.i("FQ 探 rule=${rule.id} 锚点=${t.kind}:${t.value} " +
                                "命中=${hits.size} 根=${roots.size} q=$queries")
                        /*
                         * 索引能查到、选择器判不中时，唯一能定位原因的就是节点属性。
                         * 2026-11-17 微信小程序实测就是这种形态：`FQ 探 命中=1` 之后
                         * 既没有 `FQ 命中` 也没有 `FQ 放弃` —— 说明 `findAll` 返回空，
                         * 而不是被闸门拦下。要么 `visibleToUser` 是 false，要么文案
                         * 不是精确的「跳过」（`findAccessibilityNodeInfosByText` 是包含匹配，
                         * 会把「跳过 3」也查出来，而选择器写的是 `text="跳过"`）。
                         */
                        hits.take(4).forEach { h ->
                            val b = android.graphics.Rect()
                            try { h.getBoundsInScreen(b) } catch (_: Exception) {}
                            RunLog.i("FQ 节点 text=${h.text} desc=${h.contentDescription} " +
                                    "cls=${h.className} vis=${h.isVisibleToUser} " +
                                    "clk=${h.isClickable} en=${h.isEnabled} id=${h.viewIdResourceName} " +
                                    "@$b")
                        }
                    }
                    if (hits.isEmpty()) continue
                    for (info in hits) {
                        // 锚点周围展开局部树，关系运算照样成立
                        val local = SystemIndex.localTree(info, screenW, screenH) ?: continue
                        if (LocalQuerySafety.requiresFullTree(sel, node = local)) continue
                        val matched = try {
                            SelectorMatcher.findAll(sel, local, rule.fastQuery)
                        } catch (_: Exception) {
                            emptyList()
                        }
                        if (debugDump && matched.isEmpty()) {
                            RunLog.i("FQ 求值空 rule=${rule.id} 锚点文案=${info.text} " +
                                    "vis=${info.isVisibleToUser}")
                        }
                        for (m in matched) {
                            if (!fastPathGates(rule, m)) continue
                            /*
                             * 「命中容器但局部树读不到内部跳过文字」—— 交给整树（2026-11-17 爱奇艺）。
                             *
                             * 爱奇艺开屏的 `unused_res_a` 是个右上角小容器，局部树里
                             * 没有内部文字节点，clickNode 会走「容器内无跳过文字」放弃，
                             * 而整树恰好能读到那个字、正常点掉。这种命中要早退让整树来。
                             *
                             * 注意**必须在 doAction 之前**判：不能靠 doAction 之后
                             * lastAutoActionAt 有没有变来猜 —— 实测小程序里 gesture 已经
                             * 发出去了、但那个时间戳不更新，会被误判成「被挡」，退回整树
                             * 再点一次，一轮连点 18 下（2026-11-17 小程序"又跳不掉"）。
                             */
                            val mText = m.text ?: ""
                            val mDesc = m.desc ?: ""
                            val mVid = m.vid?.lowercase() ?: ""
                            val mSkipSemantic = mText.contains("跳过") || mText.contains("跳過") ||
                                mText.contains("关闭广告") || mDesc.contains("跳过") ||
                                mDesc.contains("跳過") || mVid.contains("skip")
                            if (rule.actionKind == ActionKind.CLICK && rule.actionSelector == null &&
                                rule.position == null && !mSkipSemantic &&
                                m.children.isNotEmpty() && findSkipTextChild(m, 0) == null
                            ) {
                                if (debugDump) {
                                    RunLog.i("FQ 命中容器但局部树无内部跳过文字 rule=${rule.id} " +
                                            "id=${m.vid}, 交整树处理")
                                }
                                continue
                            }
                            RunLog.i("FQ 命中 rule=${rule.id} 目标=${m.text ?: m.desc} " +
                                    "id=${m.vid} ${m.bounds}（系统通道，未抓整树）")
                            /*
                             * 【2026-11-25 修「跳了没记录」】
                             * 这里原来直接 doAction —— 只发手势、不写记录，于是 QQ音乐 /
                             * 12306 走系统索引快路径跳成功后，记录页和提示都没有。
                             * 改成execute：同一套「安全准入 + 动作结果 + onSkip」，
                             * 与整树路径、兜底路径口径一致。
                             */
                            if (rule.category == RuleCategory.SPLASH) splashRuleMatched = true
                            when (execute(rule, local, m, matchedWindowId = m.info?.windowId ?: r.windowId)) {
                                ActionDispatch.ACCEPTED, ActionDispatch.WAITING -> return true
                                ActionDispatch.REJECTED -> continue
                            }
                        }
                    }
                }
            }
        }
        return false
    }

    private fun orderedForQuery(rules: List<Rule>, pkg: String, now: Long): List<Rule> =
        rules.sortedWith(compareBy<Rule> {
            when {
                it.isUnifiedGlobalSplash -> 1
                it.actionKind == ActionKind.SWIPE_LEFT && it.nativeScopeId == null -> -2
                it.id.startsWith("brand_") || it.source == RuleSource.USER || it.source == RuleSource.LEARNED -> -1
                else -> 0
            }
        }.thenBy {
            if (it.nativeScopeId != null && NativeRuleRuntime.priorityReady(
                    now, it.wakeAt, it.matchDelayMs, it.priorityTimeMs,
                    actionReferences(it, pkg).count.actionCount, it.priorityActionMaximum ?: 1
                )) 0 else 1
        }.thenBy { it.order ?: 0 }
            .thenBy { if (it.nativeScopeId != null) 0 else ruleSortKey(it) })

    /** 自有规则探针排序：关闭类锚点排前面。 */
    private fun ruleSortKey(rule: Rule): Int {
        /*
         * 【2026-11-25 优先级：特调 > 有 activityIds 的订阅规则 > 订阅全局】
         *
         * 用户定板顺序：
         *   ① 特调（brand_ / 本机 USER / 自学习 LEARNED）—— 人工精调、最可信
         *   ② 有 activityIds 的订阅规则 —— 具体到页面
         *   ③ 订阅全局开屏规则 —— 最宽
         * 同一优先级内再按锚点类型排（跳过/关闭类优先），稳定排序保持库内原顺序。
         */
        val src = when {
            rule.id.startsWith("brand_") -> 0
            rule.source == RuleSource.USER || rule.source == RuleSource.LEARNED -> 0
            rule.activityIds != null -> 1
            else -> 2
        }
        val anchors = SystemIndex.anchors(rule.matchSelector)
        val anchor = if (anchors.isEmpty()) 2
            else (anchors.minOfOrNull { if (SystemIndex.isDismissalTarget(it)) 0 else 1 } ?: 1)
        return src * 10 + anchor
    }

    /** 当前 Activity 是否命中规则声明的 activityId（与 collectCandidates 同一套判据） */
    private fun activityMatchesNow(id: String): Boolean {
        val act = currentActivity ?: return false
        if (act.isEmpty()) return false
        val cp = currentPkg
        val short = if (cp != null && act.startsWith("$cp.")) act.substring(cp.length) else act
        return act == id || act.endsWith(".$id") || act.endsWith(id) ||
            short.startsWith(id) || act.startsWith(id)
    }

    private fun liveSearchPage(root: AccessibilityNodeInfo, pkg: String, windowId: Int): Boolean {
        if (isSearchActivity(currentActivity) || searchPageActive()) return true
        var visited = 0
        fun search(node: AccessibilityNodeInfo, depth: Int): Boolean {
            if (++visited > 4_096 || node.packageName?.toString() != pkg || node.windowId != windowId) {
                throw SnapshotQueryIncomplete()
            }
            val text = node.text?.toString()?.trim().orEmpty()
            val vid = node.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
            if (text in SEARCH_PAGE_TEXTS ||
                (node.isFocused && (node.className?.toString()?.contains("EditText", true) == true || vid.contains("search"))) ||
                (text.isNotEmpty() && vid.contains("search"))) return true
            if (depth >= 7) return false
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: throw SnapshotQueryIncomplete()
                if (search(child, depth + 1)) return true
            }
            return false
        }
        return search(root, 0)
    }

    /** 同分目标原来按完整树顺序取首个；系统快查返回顺序不能替代它。 */
    private fun legacySelectionAmbiguous(nodes: List<NodeSnap>): Boolean {
        val usable = nodes.filter { targetFingerprint(it)?.let { fp -> fp !in badTargets } ?: true }
        val clickable = usable.filter { it.clickable && it.enabled && it.visibleToUser }
        val pool = clickable.ifEmpty { usable.filter { it.visibleToUser }.ifEmpty { usable } }
        val area = pool.minOfOrNull { it.bounds.width().toLong() * it.bounds.height() } ?: return false
        return pool.count { it.bounds.width().toLong() * it.bounds.height() == area } > 1
    }

    /** 读取失败或证据不完整即止轮，不能交给后续全局开屏猜测。 */
    private fun tryInappLiveRulePath(ordered: List<Rule>, root: AccessibilityNodeInfo, pkg: String): Boolean {
        val guard = readNodeWithTimeout("inapp-live-guard") {
            val windowId = root.windowId
            if (root.packageName?.toString() != pkg || windowId < 0) throw SnapshotQueryIncomplete()
            // 原整树 SETUP 判据必须先有跳过文字；存在时交回完整判据，不能用稀疏父链证明无表单。
            val setupHint = root.findAccessibilityNodeInfosByText("跳过").isNotEmpty() ||
                root.findAccessibilityNodeInfosByText("跳過").isNotEmpty()
            if (root.packageName?.toString() != pkg || root.windowId != windowId) throw SnapshotQueryIncomplete()
            windowId to setupHint
        } ?: return true
        if (guard.second) return false
        val windowId = guard.first
        for (rule in ordered) {
            if (rule.isUnifiedGlobalSplash && unifiedGlobalSplashBlocked()) return true
            if (fallbackReadUnavailable) return true
            if (rule.id in incompleteLiveRules) continue
            queriedActionDelays.add(rule.actionState)
            val now = System.currentTimeMillis()
            if (!subscriptionPreKeysReady(rule, pkg)) continue
            if (rule.nativeScopeId != null) {
                if (!nativeActionAllowed(rule, pkg, now)) continue
            } else {
                if (now - rule.lastActionAt < rule.actionCooldownMs(DEFAULT_COOLDOWN_MS)) continue
                val maximum = if (rule.actionMax > 0) rule.actionMax else MAX_FIRE_PER_SESSION
                if (rule.actionCount >= maximum) continue
            }
            val started = android.os.SystemClock.elapsedRealtime()
            // 每条规则独立冻结节点属性；不跨动作/事件复用缓存。
            val query = readNodeWithTimeout("inapp-live:${rule.id}", diagnostic = DiagnosticWork.LIVE_QUERY_SUBMITTED) {
                LiveRuleQuerySession(root, screenW, screenH, pkg, windowId)
                    .captureRuleRead(rule, preserveLegacyTargets = rule.nativeScopeId == null, sparseActionEvidence = true)
            }
            val result = query?.getOrNull()
            val outcome = liveRuleReadOutcome(query)
            if (outcome == LiveRuleReadOutcome.MATCHED) splashRuleMatched = true
            val reason = outcome.reason
            RunLog.sampleEvent("inapp-live:$pkg:${rule.id}:$reason", 2_000L,
                "query.live", "pkg" to pkg, "ruleId" to rule.id,
                "route" to if (rule.fastQuery) "inapp_live_fast_query" else "inapp_live_dfs",
                "count" to (result?.targets?.size ?: 0), "reason" to reason,
                "costMs" to (android.os.SystemClock.elapsedRealtime() - started))
            when (outcome) {
                LiveRuleReadOutcome.UNAVAILABLE -> return true
                LiveRuleReadOutcome.INCOMPLETE -> {
                    incompleteLiveRules.add(rule.id)
                    continue
                }
                LiveRuleReadOutcome.NO_MATCH -> continue
                LiveRuleReadOutcome.MATCHED -> Unit
            }
            result ?: continue
            val native = rule.nativeScopeId != null
            if (!native && legacySelectionAmbiguous(result.targets)) return false
            val target = (if (native) result.targets.firstOrNull() else pickTarget(result.targets)) ?: continue
            if (!target.visibleToUser) continue
            if (!target.enabled) {
                if (rule.category == RuleCategory.SPLASH) splashRuleWaiting = true
                continue
            }
            // 这些安全证据需要读目标子树或相邻节点；未知不能用未读到代替不存在。
            if (target.vid == null && isSkipLabel(target.text?.trim().orEmpty()) &&
                target.selfOrClickableAncestor(3) == null) return false
            if (rule.actionKind == ActionKind.CLICK && !rule.forceClick &&
                target.realChildCount > 0 && !target.childrenComplete) return false
            if ((rule.category == RuleCategory.POPUP && !fastPathGates(rule, target)) ||
                !isTargetReady(target)) continue
            val semanticSkip = target.vid?.let { it.contains("skip", true) || it.contains("跳过") } == true ||
                target.text?.contains("跳过") == true || target.desc?.contains("跳过") == true
            val areaCap = if (rule.category == RuleCategory.INAPP) sceneW.toLong() * sceneH * 2 / 3
                else sceneW.toLong() * sceneH / 4
            if (target.bounds.width().toLong() * target.bounds.height() > areaCap && !semanticSkip) continue
            when (execute(rule, result.root, target, matchedWindowId = windowId,
                actionSelectorResolved = result.actionSelectorResolved)) {
                ActionDispatch.ACCEPTED, ActionDispatch.WAITING -> return true
                ActionDispatch.REJECTED -> continue
            }
        }
        return true
    }

    private fun tryLiveRulePath(candidates: List<Rule>, root: AccessibilityNodeInfo, pkg: String,
        allowNoMatchEnd: Boolean): Boolean {
        val now = System.currentTimeMillis()
        var searchEvidence: Boolean? = null
        for (rule in orderedForQuery(candidates, pkg, now)) {
            if (rule.isUnifiedGlobalSplash && unifiedGlobalSplashBlocked()) return true
            if (fallbackReadUnavailable) return true
            if (rule.id in incompleteLiveRules) continue
            queriedActionDelays.add(rule.actionState)
            // 原生与品牌候选顺序不可跨越；遇旧格式先交回原来的完整链路。
            if (rule.nativeScopeId == null) return false
            if (!rule.valid || rule.compiled == null || !subscriptionPreKeysReady(rule, pkg) ||
                !nativeActionAllowed(rule, pkg, now)) continue
            val startedAt = android.os.SystemClock.elapsedRealtime()
            val query = readNodeWithTimeout("live-rule:${rule.id}", diagnostic = DiagnosticWork.LIVE_QUERY_SUBMITTED) {
                LiveRuleQuerySession(root, screenW, screenH, pkg, root.windowId).captureRuleRead(rule)
            }
            val result = query?.getOrNull()
            val outcome = liveRuleReadOutcome(query)
            val reason = outcome.reason
            RunLog.sampleEvent("live:$pkg:${rule.id}:$reason", 2_000L,
                "query.live", "pkg" to pkg, "ruleId" to rule.id,
                "route" to if (rule.fastQuery) "live_fast_query" else "live_dfs",
                "count" to (result?.targets?.size ?: 0), "reason" to reason,
                "costMs" to (android.os.SystemClock.elapsedRealtime() - startedAt))
            when (outcome) {
                LiveRuleReadOutcome.UNAVAILABLE -> return true // 超时、槽位不足或根失效仍中止本轮。
                LiveRuleReadOutcome.INCOMPLETE -> {
                    incompleteLiveRules.add(rule.id)
                    continue
                }
                LiveRuleReadOutcome.NO_MATCH -> continue
                LiveRuleReadOutcome.MATCHED -> splashRuleMatched = true
            }
            result ?: continue
            val target = result.targets.firstOrNull() ?: continue
            if (!target.visibleToUser) continue
            if (!target.enabled) {
                if (rule.category == RuleCategory.SPLASH) splashRuleWaiting = true
                continue
            }
            // 滑动落点的 getTapPosition 会检查整页可点控件；稀疏父链不能证明安全区域为空。
            if (rule.actionKind == ActionKind.SWIPE_LEFT) return false
            // 稀疏证据不能把未读到的容器内部或邻居当作不存在。
            if (target.vid == null && isSkipLabel(target.text?.trim().orEmpty()) &&
                target.selfOrClickableAncestor(3) == null) return false
            if (rule.actionKind == ActionKind.CLICK && !rule.forceClick && rule.position == null &&
                target.realChildCount > 0 && !target.childrenComplete) return false
            if (rule.category == RuleCategory.SPLASH && searchEvidence == null) {
                searchEvidence = readNodeWithTimeout("live-search-guard") {
                    liveSearchPage(root, pkg, root.windowId)
                } ?: return true
            }
            if (rule.category == RuleCategory.SPLASH && searchEvidence == true) continue
            // position 的命中对象是定位容器，不是按钮。交原树核对容器高度、上下文和落点。
            if (rule.category == RuleCategory.SPLASH && rule.position != null) return false
            if ((rule.category == RuleCategory.SPLASH || rule.category == RuleCategory.POPUP) &&
                !fastPathGates(rule, target)) continue
            when (execute(rule, result.root, target, matchedWindowId = root.windowId,
                actionSelectorResolved = result.actionSelectorResolved,
                windowSearchPage = searchEvidence)) {
                ActionDispatch.ACCEPTED, ActionDispatch.WAITING -> return true
                ActionDispatch.REJECTED -> continue
            }
        }
        return allowNoMatchEnd
    }

    /** 快路径的闸门：与整树路径同一套判据，一条不减 */
    private fun fastPathGates(rule: Rule, snap: NodeSnap): Boolean {
        if (!snap.visibleToUser) return false
        if (!snap.enabled) return false
        val area = snap.bounds.width().toLong() * snap.bounds.height().toLong()
        if (area > screenW.toLong() * screenH / 20) {
            RunLog.i("FQ 放弃: 目标过大 ${snap.bounds}")
            return false
        }
        val txt = snap.text?.takeIf { it.isNotBlank() } ?: snap.desc?.takeIf { it.isNotBlank() }
        if (txt != null && DANGER_CTA_WORDS.any { txt.contains(it) } &&
            listOf("跳过", "关闭", "取消", "忽略", "不再", "Skip", "skip").none { txt.contains(it) }
        ) {
            RunLog.i("FQ 放弃: 危险文案 $txt")
            return false
        }
        /* 【2026-11-18 F-115 已删】isFeedAction / insideScrollable 两道，与整树路径同步。
         * 目标面积与可见性判据保留（不是结构猜测，是节点级安全判据）。 */
        return true
    }

    /**
     * 屏幕上是否还挂着开屏广告。
     *
     * 判据（任一成立）:
     *   1) 有**带广告语义 id** 的整屏容器（wm_splash_main_iv / ptgAdvertLayout / splash_container…）；
     *   2) 整屏 WebView 广告模板；
     *   3) 界面上还有「跳过 / Skip / 跳过广告」这类文字。
     *
     * 2026-11-09 之前这里用的是「任意 ≥45% 面积的可点击容器」，太松了：
     * 迅雷首页的根容器正好满足，于是点击明明已经把广告关掉（10:08:06 停在 MainTabActivity），
     * 校验却一直判「广告还在」，四条规则全记成 CLICK-MISS —— 不计数、不弹提示，
     * 用户那边看起来就是「跳过好像没成功」。整屏可点击 ≠ 广告。
     */
    private fun splashStillVisible(snap: NodeSnap): Boolean {
        if (hasFullscreenAdContainer(snap)) return true
        if (isWebViewSplashAd(snap)) return true
        var found = false
        fun walk(n: NodeSnap) {
            if (found) return
            val t = n.text
            val d = n.desc
            val v = n.vid?.lowercase()
            val hit = (t != null && (t.contains("跳过") || t.contains("跳過") ||
                t.contains("关闭广告"))) ||
                (d != null && d.contains("跳过")) ||
                (v != null && (v.contains("skip") || v.contains("splash_jump")))
            if (hit && n.visibleToUser) found = true
            for (c in n.children) walk(c)
        }
        walk(snap)
        return found
    }

    /** 取当前界面指纹 (取不到返回 null 表示无法判定) */
    private fun currentFingerprint(): String? {
        return try {
            val root = service.rootInActiveWindow ?: return null
            val snap = TreeSnapshot.capture(root, settings.nodeLimit, screenW, screenH) ?: return null
            screenFingerprint(snap)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 候选为空的诊断行。
     *
     * 把「库里有没有这个应用的规则」「开了哪些分类」「会话多老」一起打出来，
     * 这样「跳不掉」时第一眼就能分清三种情况：
     *   - 库里压根没这个应用的规则 → 要加规则
     *   - 库里有但分类开关关着 → 要开开关
     *   - 库里有、开关也开着，但窗口期已过 / 配额用尽 → 才是「广告来晚了」
     */
    private fun logEmptyCandidates(pkg: String, sessionAge: Long) {
        if (!debugDump) return
        val inLib = repo.gkdByApp[pkg]?.size ?: 0
        val inLibLocal = repo.localByApp[pkg]?.size ?: 0
        RunLog.i(
            "RULES pkg=$pkg candidates=0 库里=$inLib 本机=$inLibLocal " +
                "splash=${settings.gkdSplash} popup=${settings.gkdPopup} " +
                "inapp=${settings.gkdInapp} ltt=${settings.lttEnabled} age=${sessionAge}ms"
        )
        /*
         * 逐条列前 4 条规则到底卡在哪道判据（2026-11-18 小程序排查用）。
         *
         * 「candidates=0」只说明全被挡了，但挡在 valid / 类型开关 / activityIds /
         * matchTime 哪一道，不看这个就得逐条读 accept()。只在调试期输出，成本可忽略。
         */
        val now = System.currentTimeMillis()
        val act = currentActivity
        repo.gkdByApp[pkg]?.take(4)?.forEach { r ->
            val actShort = if (act != null && act.startsWith("$pkg.")) act.substring(pkg.length) else act
            val aids = r.activityIds
            val actOk = aids == null || act == null || aids.any {
                act == it || act.endsWith(".$it") || act.endsWith(it) ||
                    (actShort ?: "").startsWith(it) || act.startsWith(it)
            }
            val left = if (r.matchTimeMs > 0 && r.wakeAt > 0) r.matchTimeMs - (now - r.wakeAt) else -1L
            RunLog.i(
                "  WHY ${r.id.take(30)} valid=${r.valid} type=${r.skipType} " +
                    "typeOn=${settings.isTypeEnabled(pkg, r.skipType)} actOk=$actOk " +
                    "act=${actShort ?: "null"} aid=${aids?.firstOrNull() ?: "-"} " +
                    "dormant=${r.dormant} wakeLeft=${left}ms max=${r.actionMax} cnt=${r.actionCount}"
            )
        }
    }

    /**
     * 这一屏是不是已经出过手 —— **已废弃**（2026-11-25 合并出口时删掉实现）。
     *
     * 保留签名只为兼容历史调用点搜索；真正的判重已经回到 GKD 原生字段
     * （actionMaximum / actionCd / actionCdKey），见 [execute] 头部的说明。
     * 现在它永远返回 false：规则该不该出手只由规则自己的字段决定。
     */
    @Deprecated("代次闸已删，判重交给 actionMaximum/actionCd")
    private fun claimBlocked(): Boolean = false

    /**
     * 同一落点是否已点过 —— **已废弃**（2026-11-25）。
     *
     * 原来它按「同一界面代次 + 同规则 + 同落点」拦重复，本质是在替 actionMaximum
     * 打补丁。GKD 里没有这个概念：同一条规则点完界面没变，它会在自己的 actionCd
     * 到期后继续点，界面变了就换目标。落空的目标由 [badTargets] 记住（点过没反应
     * 才是真的要放弃），不需要额外拦「同一个点第二次」。
     */
    @Deprecated("落点判重已删，落空由 badTargets 负责")
    private fun claimBlockedAt(ruleId: String, pointKey: String): Boolean = false

    /**
     * 这条规则是不是已经出过手 —— **已废弃**（2026-11-25）。
     *
     * 它造成的实际后果是「别的出口刚动过手，这条规则就被挡掉」，正是用户反复反馈的
     * 「规则有在，为什么没执行」。GKD 的语义是每条规则各自按 actionMaximum 计数。
     */
    @Deprecated("规则判重已删，交给 actionMaximum")
    private fun ruleAlreadyActed(ruleId: String): Boolean = false

    /**
     * 记录落点 —— **已废弃**（2026-11-25，同上）。
     *
     * 留着空实现是为了让旧调用点编译通过并及时清理；它不再改变任何状态。
     */
    @Deprecated("落点判重已删")
    private fun markClaimed(ruleId: String, pointKey: String) {
        if (debugDump) RunLog.i("CLAIM-DEPRECATED rule=$ruleId key=$pointKey 落点判重已删")
    }

    /**
     * 当前场景的动作年龄下限：小程序容器 2 秒，其余 0（2026-11-23）。
     *
     * 见 [MP_MIN_ACTION_AGE_MS] 的实测数据。
     */
    private var mpRealContainerAt = 0L

    /**
     * 动作年龄的**计时起点**（2026-11-23 对齐 GKD 的关键）。
     *
     * GKD 的 `actionDelay=800` 是从「规则被唤醒」开始算的，而它唤醒在
     * activity 切到真实容器那一刻；我们原来的 `sessionStart` 从**进容器**算，
     * 早了约 1.4 秒 —— 所以同一个 800ms，GKD 落在按钮可点的时刻，
     * 我们落在广告层还没挂好的时刻（点了白点，再点一次才跳）。
     *
     * 现在两边同源：
     *   - 小程序：起点 = 类名出现 `AppBrandUI` 的那一刻（中间页不算）；
     *   - 其它应用：仍用 sessionStart。
     */
    /**
     * 开屏点击判定失败时，把当时的界面结构打进日志（2026-11-24）。
     *
     * 起因：云成绩的短剧广告「跳过」是左下角一个圆形自绘控件，日志里只有
     * `CLICK-OK ... act=com.byazt.tj.Stub_Standard_Activity_T` —— 说明我们点的是广告
     * 落地页按钮，而验证把「换了 Activity」当成了跳过成功。没有树就无从判断，
     * 只能反复猜（wm_splash_jump_tv 就是这么猜错的）。
     *
     * 这里在失败时自动导出：可见 + 小尺寸 + 有文案/id 的节点，最多 40 条，
     * 每行 `text | desc | id | rect | clickable`。用户下次导日志即可带上。
     */
    private fun dumpSplashTree(reason: String) {
        try {
            val root = service.rootInActiveWindow ?: return
            val sb = StringBuilder()
            sb.append("SPLASH-TREE reason=").append(reason)
                .append(" pkg=").append(currentPkg)
                .append(" act=").append(currentActivity)
                .append('\n')
            var count = 0
            fun walk(n: android.view.accessibility.AccessibilityNodeInfo, d: Int) {
                if (count >= 40 || d > 18) return
                val b = Rect(); n.getBoundsInScreen(b)
                val t = n.text?.toString()?.replace('\n', ' ')
                val desc = n.contentDescription?.toString()?.replace('\n', ' ')
                val vid = n.viewIdResourceName?.toString()
                    ?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                if (n.isVisibleToUser && (t != null || desc != null || vid != null) &&
                    b.width() < 900 && b.height() < 900
                ) {
                    count++
                    sb.append("  ").append(t ?: "-").append(" | ")
                        .append(desc ?: "-").append(" | ")
                        .append(vid ?: "-").append(" | ").append(b)
                        .append(if (n.isClickable) " clk" else "").append('\n')
                }
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { walk(it, d + 1) }
                }
            }
            walk(root, 0)
            RunLog.i(sb.toString().trimEnd())
        } catch (e: Exception) {
            RunLog.i("SPLASH-TREE 抓取失败 ${e.message}")
        }
    }

    private fun actionAgeBase(): Long {
        val act = currentActivity ?: ""
        if (isMiniProgramAct(act) || sessionIsMiniProgram) {
            if (act.contains("AppBrandUI") && mpRealContainerAt == 0L) {
                // 只记第一次出现 AppBrandUI 的时刻；MP-NEW 重建会话不再覆盖它，
                // 否则微信容器在 LaunchProxyUI/AppBrandUI00 之间反复跳，800ms 无限重启。
                mpRealContainerAt = System.currentTimeMillis()
            }
            /*
             * 【2026-11-25 修「小程序跳得慢」】
             *
             * 原来只有 act 还带着 AppBrandUI 时才返回容器时刻，act 一旦退回
             * LauncherUI（广告渲染期很常见）就回退到 sessionStart —— 800ms 的
             * actionDelay 起点漂了，用户实测要等近 4 秒。
             *
             * 现在只要确认「正处在小程序内」，就用容器出现时刻作起点，与当前 act 无关。
             * 中间页（PluginUI / LaunchProxyUI）还没出现容器时 mpRealContainerAt 仍为 0，
             * 回退 sessionStart，行为不变。
             */
            return if (mpRealContainerAt > 0L) mpRealContainerAt else sessionStart
        }
        return sessionStart
    }

    private fun minActionAgeFloor(): Long =
        if (isMiniProgramAct(currentActivity ?: "") || sessionIsMiniProgram) {
            MP_MIN_ACTION_AGE_MS
        } else {
            MIN_SPLASH_ACTION_AGE_MS
        }

    /** 上一次「补扫」的调度时间，避免同一次等待里反复 post */
    private var lastRescanAt = 0L

    /** 小程序整树留存的节流时间戳（2026-11-23） */
    private var lastMpDumpAt = 0L

    /**
     * 把当前树落到 files/sheepskip/mp_tree.log（调试模式、仅微信）。
     *
     * 只写「有内容」的节点，避免大量空 FrameLayout 把日志灌满；
     * 每 400ms 最多一条，单文件上限约 300KB（超了就清空重来）。
     */
    private fun dumpMpTreeToFile(snap: NodeSnap?, act: String?) {
        if (!debugDump) return
        val now = System.currentTimeMillis()
        if (now - lastMpDumpAt < 400L) return
        lastMpDumpAt = now
        if (snap == null) return
        val sb = StringBuilder(2048)
        sb.append("=== ").append(java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
            .format(java.util.Date(now)))
            .append(" act=").append(act ?: "null").append('\n')
        var n = 0
        fun walk(x: NodeSnap, d: Int) {
            if (n >= 80) return
            val t = x.text ?: ""
            val ds = x.desc ?: ""
            val id = x.vid ?: ""
            if (t.isNotEmpty() || ds.isNotEmpty() || id.isNotEmpty() || x.clickable) {
                n++
                sb.append("  d=").append(d)
                    .append(" t=").append(t.take(24))
                    .append(" desc=").append(ds.take(18))
                    .append(" id=").append(id.take(28))
                    .append(" clk=").append(x.clickable)
                    .append(" en=").append(x.enabled)
                    .append(" vis=").append(x.visibleToUser)
                    .append(" b=").append(x.bounds)
                    .append('\n')
            }
            for (c in x.children) walk(c, d + 1)
        }
        walk(snap, 0)
        try {
            val dir = java.io.File(service.filesDir, "sheepskip").apply { mkdirs() }
            val f = java.io.File(dir, "mp_tree.log")
            if (f.length() > 300_000L) f.delete()
            f.appendText(sb.toString())
        } catch (_: Exception) {
        }
    }

    /**
     * 安排一次延时重扫（2026-11-23，matchDelay 用）。
     *
     * 引擎平时靠无障碍事件驱动，界面静止时不会再扫 —— 而 matchDelay 恰恰是
     * 「等一会儿再判断」，没有新事件就永远等不到。这里主动补一拍。
     * 200ms 内不重复调度，防止同一屏多个规则一起把队列塞满。
     */
    private fun scheduleRescan(afterMs: Long) {
        // 共享最早截止任务，不另挂一组回调，也不把内部截止冒充新的窗口事件。
        scheduleRuleWake(System.currentTimeMillis() + afterMs.coerceAtLeast(1L))
    }

    private val pendingNativeMatchDelays = java.util.IdentityHashMap<RuleActionState, Long>()

    private fun resetRuntimeRule(rule: Rule, now: Long) {
        val refs = actionReferences(rule, rule.pkg.ifEmpty { sessionPkg.orEmpty() })
        refs.count.resetCount()
        refs.cooldown.lastActionAt = 0L
        rule.dormant = false
        rule.wakeAt = now
        finishActionDelay(rule)
    }

    private fun scheduleNativeMatchDelay(rule: Rule, pkg: String, remaining: Long) {
        val state = rule.actionState
        val wake = rule.wakeAt
        if (pendingNativeMatchDelays[state] == wake) return
        val session = sessionStart
        val activity = currentActivity
        val inputAt = lastUserInputAt
        pendingNativeMatchDelays[state] = wake
        handler.postDelayed({
            if (pendingNativeMatchDelays[state] != wake) return@postDelayed
            pendingNativeMatchDelays.remove(state)
            if (sessionStart != session || currentActivity != activity || lastUserInputAt != inputAt ||
                rule.wakeAt != wake || currentPkg != pkg || !actionWindowReady(pkg)
            ) return@postDelayed
            run(force = false)
        }, remaining)
    }

    private class PendingActionDelay(val context: ActionDelayContext, val task: Runnable, val deadline: Long) {
        var due = false
    }

    // 分支可共享计时，但不能按可能重复的规则 ID 关联到其他订阅或旧实例。
    private val pendingActionDelays = java.util.IdentityHashMap<RuleActionState, PendingActionDelay>()
    private var recheckingActionDelay: RuleActionState? = null

    private fun finishActionDelay(rule: Rule) {
        pendingActionDelays.remove(rule.actionState)?.let { handler.removeCallbacks(it.task) }
    }

    private fun cancelActionDelays() {
        // 息屏广播和用户触摸唤醒可能从服务主线程进来；计时表只在引擎线程访问。
        if (Looper.myLooper() != handler.looper) {
            handler.post { cancelActionDelays() }
            return
        }
        if (pendingActionDelays.isEmpty()) return
        if (debugDump) RunLog.i("ACTION-DELAY cancel count=${pendingActionDelays.size}")
        pendingActionDelays.values.forEach { handler.removeCallbacks(it.task) }
        pendingActionDelays.clear()
    }

    private fun delayedActionStatus(rule: Rule, windowId: Int?): ActionDispatch? {
        val pkg = currentPkg ?: return ActionDispatch.REJECTED
        if (windowId == null || windowId < 0 || pkg != sessionPkg || sessionStart == 0L ||
            (rule.pkg.isNotEmpty() && rule.pkg != pkg)
        ) return ActionDispatch.REJECTED

        val state = rule.actionState
        val pending = pendingActionDelays[state]
        if (recheckingActionDelay === state || pending?.due == true) {
            if (pending == null || !pending.context.matches(pkg, windowId, rule.wakeAt, lastUserInputAt) ||
                paused || settings.silentMode
            ) {
                // 到期上下文已失效，安全作废；下次新命中可重新计时，不能永久卡在due。
                finishActionDelay(rule)
                return ActionDispatch.REJECTED
            }
            // readRootWithTimeout 可能优先取记住的应用窗口；动作前另核对它仍在前台。
            val currentWindow = readNodeWithTimeout("action-delay-window") {
                val windows = windowList() ?: return@readNodeWithTimeout false
                val front = windows.firstOrNull {
                    it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION
                } ?: return@readNodeWithTimeout false
                if (windowPkgOf(front) != pkg) return@readNodeWithTimeout false
                // 支持 ROM 将本应用浮层报成非 APPLICATION，但不点已被覆盖的底层窗口。
                front.id == windowId || windows.any {
                    it.id == windowId && it.isActive && windowPkgOf(it) == pkg
                }
            } == true
            if (!currentWindow || !pending.context.matches(currentPkg.orEmpty(), windowId, rule.wakeAt, lastUserInputAt) ||
                paused || settings.silentMode || (rule.id == "brand_wxmp_skip" &&
                    (!wechatSplashDelayDue(rule, pkg, windowId) || !ruleSwitchEnabled(pkg, rule) ||
                        repo.isDisabledFor(pkg, rule)))
            ) {
                finishActionDelay(rule)
                return ActionDispatch.REJECTED
            }
            if (debugDump) RunLog.i("ACTION-DELAY rematch rule=${rule.id} window=$windowId")
            return null
        }
        if (pending?.context?.matches(pkg, windowId, rule.wakeAt, lastUserInputAt) == true) {
            return ActionDispatch.WAITING
        }
        // 同一规则在其他窗口有命中时，不要让分支轮流重启同一计时器。
        if (rule.nativeAlternativesId != null && pending != null &&
            pending.context.matches(pkg, pending.context.windowId, rule.wakeAt, lastUserInputAt)
        ) return ActionDispatch.WAITING
        finishActionDelay(rule)

        // 只保存页面身份和截止时间；回调不带旧节点、旧快照或旧坐标。
        val context = ActionDelayContext(pkg, windowId, rule.wakeAt, lastUserInputAt)
        val waitMs = if (rule.nativeScopeId != null) rule.actionDelayMs
            else maxOf(rule.actionDelayMs, remainingActionAge(rule))
        val task = Runnable {
            if (pendingActionDelays[state]?.context !== context) return@Runnable
            if (paused || settings.silentMode || !screenAwake() || sessionPkg != pkg ||
                !context.matches(currentPkg.orEmpty(), windowId, rule.wakeAt, lastUserInputAt)
            ) {
                if (debugDump) RunLog.i("ACTION-DELAY discard rule=${rule.id} 场景已变")
                finishActionDelay(rule)
                return@Runnable
            }
            // 只记已到期，不在另一手势执行期间重读；真实回调后按原顺序重匹配，不重启计时。
            if (pendingAction != null) {
                pendingActionDelays[state]?.due = true
                actionScanPending = true
                return@Runnable
            }
            // 已到期身份保留到统一查询完成，合并请求不能提前删掉或重新计完整延时。
            pendingActionDelays[state]?.due = true
            if (debugDump) RunLog.i("ACTION-DELAY due rule=${rule.id} window=$windowId")
            requestScan(false, rule, false)
        }
        pendingActionDelays[state] = PendingActionDelay(context, task, System.currentTimeMillis() + waitMs)
        if (rule.nativeScopeId != null) {
            scheduleRuleWake(System.currentTimeMillis() + waitMs.coerceAtLeast(1L))
        } else if (!handler.postAtTime(task, SystemClock.uptimeMillis() + waitMs)) {
            finishActionDelay(rule)
            return ActionDispatch.REJECTED
        }
        if (debugDump) RunLog.i("ACTION-DELAY start rule=${rule.id} ms=${rule.actionDelayMs} wait=$waitMs window=$windowId")
        return ActionDispatch.WAITING
    }

    // 原有 matchDelay / 小程序下限保留，和首次命中后的 actionDelay 并行。
    private fun remainingActionAge(rule: Rule): Long {
        if (sessionStart <= 0L) return 0L
        val minimum = if (rule.category == RuleCategory.SPLASH) {
            maxOf(minActionAgeFloor(), rule.matchDelayMs)
        } else rule.matchDelayMs
        if (minimum <= 0L) return 0L
        val base = if (rule.wakeAt > 0L) rule.wakeAt else actionAgeBase()
        return (minimum - (System.currentTimeMillis() - base)).coerceAtLeast(0L)
    }

    /** ACCEPTED 表示系统接受动作，不代表广告已经消失。 */
    private fun doAction(
        rule: Rule,
        snap: NodeSnap?,
        target: NodeSnap?,
        /** 只有坐标的命中（系统索引/文字索引）：不走节点点击，直接在这一块上派手势 */
        rectHit: Rect? = null,
        matchedWindowId: Int? = null,
        tap: ActionCompletion? = null,
        actionSelectorResolved: Boolean = false,
        windowSearchPage: Boolean? = null,
        splashGeometry: SplashWindowGeometry? = null,
    ): ActionDispatch {
        if (GkdExecutionHost.READY_FOR_DEVICE) return ActionDispatch.REJECTED
        if (!screenActionCurrent()) return ActionDispatch.REJECTED
        if (broadGlobalTargetBlocked(rule, target)) return ActionDispatch.REJECTED
        val owner = rule.pkg.ifEmpty { currentPkg.orEmpty() }
        if (rule.isUnifiedGlobalSplash) {
            if (unifiedGlobalSplashBlocked()) return ActionDispatch.WAITING
            val activity = currentActivity.takeIf { currentActivityPkg == null || currentActivityPkg == owner }
            if (!unifiedGlobalSplashAllowed(owner, rule) || !activityEligible(rule, owner, activity)) {
                return ActionDispatch.REJECTED
            }
        }
        val windowId = matchedWindowId ?: target?.info?.windowId ?: snap?.info?.windowId
        if (rule === textIndexRule && (!settings.canUseMiniProgramFallback(owner) ||
                settings.isWhitelisted(owner) || !isMiniProgramAct(currentActivity.orEmpty()))) {
            return ActionDispatch.REJECTED
        }
        val brandText = rule === fallbackRule
        val splashCenter = rule === globalSplashCenterRule
        val netdiskSplashId = rule === netdiskSplashRule
        val globalSplash = rule === globalSplashRule || splashCenter || netdiskSplashId
        val financialHost = owner != com.sheepskip.app.SkipService.BESTPAY_PACKAGE &&
            com.sheepskip.app.SkipService.isFinancialHost(owner)
        if (financialHost) {
            // 新放行的只有已验证启动窗里的明确广告跳过控件，不接纯坐标、容器或其它操作。
            val hit = target ?: return ActionDispatch.REJECTED
            if (rule.category != RuleCategory.SPLASH || !financialWindowAllowsScan(owner, windowId) ||
                (rule.actionKind != ActionKind.CLICK && rule.actionKind != ActionKind.CLICK_NODE) ||
                rule.position != null || rule.actionSelector != null || rectHit != null ||
                hit.info == null || hit.childCount != 0 || !hit.visibleToUser || !hit.enabled ||
                GlobalSplashPolicy.evidence(hit.text, hit.desc, null) != GlobalSplashPolicy.Evidence.TEXT ||
                (snap != null && looksLikePaymentScreen(snap, ""))
            ) return ActionDispatch.REJECTED
        }
        val xunleiNodeOnly = XunleiSplashClick.applies(owner, rule.category)
        if (xunleiNodeOnly) {
            if (target?.info == null || windowId == null || windowId < 0 || !XunleiSplashClick.allowsAction(rule.actionKind) ||
                rectHit != null || rule.position != null || rule.actionSelector != null ||
                !XunleiSplashClick.hasSkipLabel(target.text, target.desc)
            ) return ActionDispatch.REJECTED
        }
        if (brandText || globalSplash) {
            if (!settings.canUseBrandFallback(owner) || settings.isWhitelisted(owner)) return ActionDispatch.REJECTED
        } else if (!settings.isAppEnabled(owner)) {
            return ActionDispatch.REJECTED
        }
        val geometryCheck: ((List<android.view.accessibility.AccessibilityWindowInfo>) -> Boolean)? =
            if (globalSplash) {
                if (splashGeometry == null || windowId == null) return ActionDispatch.REJECTED
                val check: (List<android.view.accessibility.AccessibilityWindowInfo>) -> Boolean =
                    { windows -> splashWindowGeometry(owner, windowId, windows) == splashGeometry &&
                        (!netdiskSplashId || (target != null &&
                            centerTargetUncovered(windows, windowId, splashGeometry.target, target.bounds))) }
                check
            } else null
        if (!actionWindowReady(owner, windowId, rejectIme = globalSplash || rule.actionKind.isNodeOnly || xunleiNodeOnly || financialHost,
                acceptWindows = geometryCheck)) {
            if (debugDump) RunLog.i("ACTION-WINDOW-BLOCK rule=${rule.id} pkg=$owner window=$windowId")
            return ActionDispatch.REJECTED
        }
        val remainingAge = remainingActionAge(rule)
        if (remainingAge > 0L) {
            if (rule.matchDelayMs > 0L) scheduleRescan(remainingAge)
            if (debugDump) RunLog.i("DELAY rule=${rule.id} remaining=${remainingAge}ms, 本轮不点")
            return ActionDispatch.WAITING
        }
        /*
         * 输入框永远不点（2026-11-19 用户实测：酷安 / B站 搜索「跳过」会被一直点）。
         *
         * 规则里的 `[text^="跳过"]`（品牌兜底）与订阅的 `[text*="跳过"]` 会把搜索框里
         * 刚输入的关键词当成跳过按钮 —— 输入框本身就是 clickable，点一下只是获得焦点，
         * 于是每一拍都「命中」、每一拍都点。搜索结果标题同理，见下面的列表闸。
         */
        if (target != null && isInputNode(target)) {
            RunLog.i(
                "SKIP-INPUT rule=${rule.id} cls=${target.className} " +
                    "vid=${target.vid} text=${target.text}"
            )
            return ActionDispatch.REJECTED
        }
        /*
         * 搜索页里的「跳过」不是广告按钮（2026-11-19）。
         *
         * 判据组合刻意很窄：**开屏类规则 + 目标在滚动容器里 + 这一屏有正在输入内容的输入框**。
         * 只挡「搜索结果标题/正文里出现跳过」这一种，不影响正常开屏（开屏按钮不在列表里，
         * 也不会有正在输入的搜索框）。
         */
        if (target != null && rule.category == RuleCategory.SPLASH &&
            insideScrollable(target) && hasTypedInput(snap)
        ) {
            RunLog.i(
                "SKIP-SEARCH rule=${rule.id} 目标在列表内且有输入框正在输入, 判定为搜索页"
            )
            return ActionDispatch.REJECTED
        }
        /*
         * 全局开屏规则不许点列表项（2026-11-19 B站/酷安搜索页实测）。
         *
         * `gkd:global:0:0:0` 的选择器是 `[text*="跳过"][text.length<10]` 这类宽匹配，
         * 用户搜「跳过」时，**搜索结果标题**（id=title）会被当成跳过按钮点开：
         *   MATCH rule=gkd:global:0:0:0 n=3 text=跳过 id=title @Rect(42,855-140,921)
         * 真开屏按钮不会长在 RecyclerView/ListView 里，所以对全局开屏规则直接按
         * 「目标是否在滚动容器内」判死，比依赖搜索页识别更稳（假输入框识别不了时也生效）。
         */
        if (target != null && rule.category == RuleCategory.SPLASH &&
            insideScrollable(target)
        ) {
            /*
             * 2026-11-19 扩到**所有**开屏规则（原来只挡全局组）。
             * 酷安搜索页的 `brand_coolapk_skip`（`[text^="跳过"]`）同样会把
             * 搜索结果标题当按钮点；品牌规则没有 activityIds，只能靠这一层。
             * 真开屏按钮不会长在 RecyclerView/ListView 里。
             */
            RunLog.i("SKIP-LIST rule=${rule.id} 开屏规则命中列表项, 不点")
            return ActionDispatch.REJECTED
        }
        /*
         * 搜索页里不跑开屏规则（2026-11-19 酷安「搜索历史」实测）。
         *
         * 搜索页的「搜索历史 / 热门搜索」是**标签胶囊**：小控件、不在滚动容器里、
         * 也不是输入框 —— 尺寸闸、列表闸、输入闸三条都拦不住，品牌规则
         * `[text^="跳过"]` 正好命中历史词「跳过」并点进去。
         *
         * 页面名是最稳的判据：酷安 `SuperSearchActivity` / `SuperSearchResultActivity`、
         * B站 `.search.SearchActivity` 都带 search。开屏广告不会出现在搜索页，
         * 这里对所有开屏类规则一律静默。
         */
        if (rule.category == RuleCategory.SPLASH &&
            ((windowSearchPage ?: looksLikeSearchPage(snap, currentActivity)) || searchPageActive())
        ) {
            RunLog.i("SKIP-SEARCH-ACT rule=${rule.id} act=$currentActivity 搜索页不跑开屏规则")
            return ActionDispatch.REJECTED
        }
        /*
         * 开屏「跳过」必须是小控件（对齐 GKD 全局组的尺寸闸，2026-11-19）。
         *
         * GKD 的 `开屏广告-全局` anyMatches 写死了 `[width<500 && height<300]`，
         * 这一条正好把「搜索框里的 跳过」挡在外面 —— B站搜索条实测
         * `Rect(225,195 - 1090,300)` = 865×105，宽度是屏幕的 60%，不可能是跳过按钮。
         * 我们品牌兜底 `[text^="跳过"]` 没有尺寸约束，才会点它。
         *
         * 阈值按屏幕比例算（GKD 写死 500px 是按 1080~1440 宽的经验值）：
         * 宽 > 50% 屏 或 高 > 20% 屏，一律不当作开屏按钮。
         */
        if (target != null && rule.position == null &&
            rule.category == RuleCategory.SPLASH && screenW > 0 && screenH > 0
        ) {
            val tw = target.bounds.width()
            val th = target.bounds.height()
            if (tw > screenW * 0.5f || th > screenH * 0.2f) {
                RunLog.i(
                    "SKIP-BIG rule=${rule.id} 目标过大 ${tw}x$th " +
                        "(屏 ${screenW}x$screenH), 不当作开屏按钮"
                )
                return ActionDispatch.REJECTED
            }
        }
        /*
         * 同一个尺寸闸对「只有坐标」的命中也生效（2026-11-25）。
         *
         * 索引扫描里已经按面积/宽高过滤过一遍，但那是**查询那一刻**的尺寸；
         * 派发前再判一次，成本为零，语义统一（开屏跳过按钮永远是小控件）。
         */
        if (rectHit != null && target == null &&
            rule.category == RuleCategory.SPLASH && screenW > 0 && screenH > 0 &&
            (rectHit.width() > screenW * 0.5f || rectHit.height() > screenH * 0.2f)
        ) {
            RunLog.i("SKIP-BIG rule=${rule.id} 索引命中块过大 $rectHit, 不当作开屏按钮")
            return ActionDispatch.REJECTED
        }
        /*
         * 走到这里就不再有任何自造的判重闸（2026-11-25）。
         *
         * 原来这里是一道「落点占位」闸（claimBlockedAt / markClaimed），
         * 用「同屏 + 同规则 + 同落点」在 1500ms 内拦住第二次点击。
         * 它实际上把豆瓣两层广告、小程序连点这类**合法的连续动作**也拦掉了，
         * 属于自己另造的一套与 actionMaximum/actionCd 同义的时间闸。
         * 现在判重只由 GKD 原生字段负责：actionMaximum(默认1) / actionCd /
         * actionCdKey / actionMaximumKey / groupMax，落空由 badTargets 负责。
         */
        if (!screenActionCurrent() || paymentSuspended || disposed || settings.silentMode ||
            (financialHost && !financialWindowAllowsScan(owner, windowId))) return ActionDispatch.REJECTED
        val accepted = try {
            if (xunleiNodeOnly && !globalSplash) {
                clickXunleiSplashNode(target ?: return ActionDispatch.REJECTED, owner,
                    windowId ?: return ActionDispatch.REJECTED)
            } else if (owner == CAIYUN_PACKAGE && (rule.category == RuleCategory.SPLASH ||
                    currentActivity == "$CAIYUN_PACKAGE.SplashActivity") && rule.actionKind != ActionKind.NONE
            ) {
                if (rule.id != CAIYUN_SKIP_RULE || windowId == null || lastUserInputAt != 0L ||
                    rule.actionKind != ActionKind.CLICK || rectHit != null || rule.position != null
                ) return ActionDispatch.REJECTED
                /*
                 * 不再要求 currentActivity == SplashActivity（2026-11-30）。
                 *
                 * 彩云的开屏窗口在无障碍侧经常读不到 Activity 名（日志里全程 act=null），
                 * 旧条件在这里直接把规则拒掉，连 ready 都进不去。前台包名已经由
                 * `owner == CAIYUN_PACKAGE` 锁死，页面再由 vid=tobid_splash_skip_ll 限定，
                 * 不需要 Activity 名兜底。
                 */
                val info = target?.info ?: return ActionDispatch.REJECTED
                /*
                 * 2026-11-30 改：不再要求外层可点、也不再校验文案格式。
                 *
                 * 旧实现要求 `tobid_splash_skip_ll` 本身 isClickable=true，且子节点文本匹配
                 * 「跳过|1-4」；彩云把按钮改成外层 LinearLayout（clickable=false）+ 子节点承载
                 * 点击之后，两条同时不成立，规则命中却永远 REJECTED（日志 CAIYUN-READY label=false
                 * clickable=false）。现在只认结构：包名、窗口、可见、id 对得上即可，
                 * 然后在子树里找真正可点的那个点它 —— 不做尺寸约束，也不按屏幕坐标点。
                 */
                val ready = info.refresh() && info.windowId == windowId &&
                    info.packageName?.toString() == owner &&
                    resourceName(info.viewIdResourceName) == "tobid_splash_skip_ll"
                if (debugDump) RunLog.i(
                    "CAIYUN-READY ready=$ready clickable=${info.isClickable} enabled=${info.isEnabled} " +
                        "children=${info.childCount} clickAction=" +
                        info.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
                )
                ready && clickSkipInSubtree(info, owner, windowId)
            } else if (splashCenter) {
                val root = snap ?: return ActionDispatch.REJECTED
                val hit = target ?: return ActionDispatch.REJECTED
                val id = windowId ?: return ActionDispatch.REJECTED
                val geometry = splashGeometry ?: return ActionDispatch.REJECTED
                val labels = settings.customSplashLabels()
                val bounds = readNodeWithTimeout("global-splash-center-target") {
                    refreshGlobalSplashCenter(root, hit, owner, id, geometry, labels)
                } ?: return ActionDispatch.REJECTED
                gestureAt(bounds, tap = tap, windowId = id, requireTargetWindow = true) { windows ->
                    currentPkg == owner && sessionPkg == owner && lastForegroundPkg == owner &&
                        lastUserInputAt == 0L && System.currentTimeMillis() - sessionStart in 0 until fallbackWindowMs &&
                        System.currentTimeMillis() >= screenshotQuietUntil &&
                        settings.canUseBrandFallback(owner) && !settings.isWhitelisted(owner) &&
                        centerTargetUncovered(windows, id, geometry.target, bounds)
                }
            } else if (globalSplash) {
                val hit = target ?: return ActionDispatch.REJECTED
                val info = hit.info ?: return ActionDispatch.REJECTED
                val geometry = splashGeometry ?: return ActionDispatch.REJECTED
                val labels = settings.customSplashLabels()
                val expected = brandTargetEvidence(hit, labels)
                val refreshed = readNodeWithTimeout("global-splash-target") {
                    if (windowId == null || !info.refresh() || info.windowId != windowId ||
                        info.packageName?.toString() != owner || info.viewIdResourceName != hit.viewId ||
                        info.childCount != hit.childCount || !info.isVisibleToUser ||
                        !info.isClickable || !info.isEnabled || info.isEditable || info.isScrollable ||
                        !info.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)) {
                        return@readNodeWithTimeout false
                    }
                    val bounds = Rect().also(info::getBoundsInScreen)
                    val actual = if (hit.childCount == 0) GlobalSplashPolicy.evidence(
                        info.text?.toString(), info.contentDescription?.toString(), info.viewIdResourceName, labels)
                    else {
                        val fresh = TreeSnapshot.captureBrandSplashScope(info, owner, windowId, screenW, screenH)
                            ?: return@readNodeWithTimeout false
                        brandTargetEvidence(fresh, labels)
                    }
                    expected != null && expected != GlobalSplashPolicy.Evidence.UNLABELED && bounds == hit.bounds &&
                        (!xunleiNodeOnly || (hit.childCount == 0 && XunleiSplashClick.hasSkipLabel(info.text, info.contentDescription))) &&
                        (!netdiskSplashId || NetdiskSplashTarget.matchesLabel(info.viewIdResourceName,
                            info.text?.toString(), info.contentDescription?.toString())) &&
                        globalSplashTargetBounds(bounds, geometry) && expected == actual
                } == true
                refreshed && !fallbackReadUnavailable && windowId != null && currentPkg == owner &&
                    sessionPkg == owner && lastForegroundPkg == owner &&
                    System.currentTimeMillis() >= screenshotQuietUntil &&
                    (!netdiskSplashId || (lastForegroundPkg == owner &&
                        NetdiskSplashTarget.isMainPage(currentActivityPkg, currentActivity) &&
                        !settings.isRuleDisabled(owner, rule.id) && !searchPageActive() &&
                        System.currentTimeMillis() >= screenshotQuietUntil)) &&
                    lastUserInputAt == 0L && System.currentTimeMillis() - sessionStart in 0 until fallbackWindowMs &&
                    settings.canUseBrandFallback(owner) && !settings.isWhitelisted(owner) &&
                    !settings.silentMode && !paymentSuspended && !disposed && screenActionCurrent() &&
                    info.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } else if (rectHit != null && target == null && !rule.actionKind.isNodeOnly) {
                RunLog.i("CLICK rect-hit rule=${rule.id} @$rectHit")
                gestureAt(rectHit, tap = tap, windowId = windowId)
            } else when (rule.actionKind) {
                ActionKind.CLICK -> {
                    // 李跳跳式: 点击动作选择器指定的目标
                    val node = if (rule.actionSelector != null && !actionSelectorResolved) {
                        val s = snap
                        if (s != null) rule.compiledAction?.let { SelectorMatcher.findFirst(it, s, rule.fastQuery) }
                            ?: target
                        else target
                    } else target
                    // 没有命中节点就不动作。旧版这里会按录制时记下的坐标补点一下，
                    // 2026-11-11 去掉落点记忆后一并取消：宁可漏跳，不在未知界面按坐标点。
                    if (node == null) return ActionDispatch.REJECTED
                    /*
                     * GKD `position`：命中节点后，按该节点 rect 的相对比例点一个位置，
                     * 而不是点节点本身。自绘开屏的「跳过」常常是命中一个广告容器，
                     * 真正的按钮在容器右上角 —— 不换算就会点在容器中央，直接点开广告。
                     *
                     * 这是订阅文本自带的落点，随节点 rect 自动迁移，不是记忆落点。
                     * 越界一律不点（宁可漏跳也不误触），仅按系统动作结果完成，不做消失后验。
                     */
                    if (rule.position != null) {
                        val pos = rule.position.point(node.bounds)
                            ?: return ActionDispatch.REJECTED
                    if (!pos.first.isFinite() || !pos.second.isFinite()) return ActionDispatch.REJECTED
                    val x = pos.first.toInt()
                    val y = pos.second.toInt()
                    val splashPosition = rule.category == RuleCategory.SPLASH
                    if (node.bounds.isEmpty || pos.first < 0f || pos.second < 0f ||
                            (!splashPosition && (x !in 0 until screenW || y !in 0 until screenH))) {
                            RunLog.i("POSITION out of screen rule=${rule.id} ($x,$y)")
                            return ActionDispatch.REJECTED
                        }
                        RunLog.i("POSITION rule=${rule.id} rect=${node.bounds} -> ($x,$y) ${rule.position}")
                        return if (gestureAt(Rect(x - 2, y - 2, x + 2, y + 2), tap = tap, windowId = windowId,
                                requireTargetWindow = splashPosition)) ActionDispatch.ACCEPTED else ActionDispatch.REJECTED
                    }
                    clickNode(node, rule.forceClick, tap = tap,
                        nativeRule = rule.takeIf { it.nativeScopeId != null }, matchedWindowId = windowId)
                }
                ActionKind.CLICK_NODE, ActionKind.LONG_CLICK_NODE -> {
                    val node = target ?: return ActionDispatch.REJECTED
                    val info = node.info ?: return ActionDispatch.REJECTED
                    if (windowId == null || windowId < 0 || node.bounds.isEmpty || info.windowId != windowId ||
                        info.packageName?.toString() != owner || !info.isVisibleToUser || !info.isEnabled ||
                        info.isEditable
                    ) return ActionDispatch.REJECTED
                    val longClick = rule.actionKind == ActionKind.LONG_CLICK_NODE
                    val completion = if (longClick) tap ?: return ActionDispatch.REJECTED else null
                    val action = if (longClick) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
                    val performed = screenActionCurrent() && info.performAction(action)
                    if (performed) completion?.waitForNodeLongClick { delay, finish ->
                        handler.postDelayed({ finish() }, delay)
                    }
                    performed
                }
                ActionKind.CLICK_CENTER -> target?.let { gestureOnRuleTarget(rule, it, tap = tap) } == true
                ActionKind.BACK ->
                    screenActionCurrent() && service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                ActionKind.LONG_CLICK -> target?.let {
                    (screenActionCurrent() && it.info?.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK) == true) ||
                        (rule.nativeScopeId != null && gestureOnRuleTarget(rule, it, 500L, tap))
                } == true
                ActionKind.LONG_CLICK_CENTER -> target?.let { gestureOnRuleTarget(rule, it, 500L, tap) } == true
                /*
                 * 2026-11-11 取消落点记忆。GESTURE 在旧版里就是「按记住的坐标点一下」，
                 * 现在一律不执行；旧文件里残留的这类规则仍能加载（不会因为字段消失而崩），
                 * 但不会在任何界面动手。保留分支是为了 RuleBackup 的往返兼容。
                 */
                ActionKind.GESTURE -> false
                ActionKind.SWIPE_LEFT -> swipeLeft(snap, tap)
                ActionKind.SWIPE_ARG -> swipeByArg(snap, rule, tap)
                ActionKind.NONE -> isSubscriptionRule(rule)
            }
        } catch (_: Exception) {
            false
        }
        return if (accepted) ActionDispatch.ACCEPTED else ActionDispatch.REJECTED
    }

    /** 迅雷开屏：只点已经命中的同窗按钮；失效或系统拒绝都不转坐标或其它节点。 */
    private fun clickXunleiSplashNode(hit: NodeSnap, owner: String, windowId: Int): Boolean {
        val info = hit.info ?: return false
        if (hit.bounds.isEmpty || hit.bounds.width().toLong() * hit.bounds.height() > screenW.toLong() * screenH / 20) return false
        val inputAt = lastUserInputAt
        val ready = readNodeWithTimeout("xunlei-splash-node") {
            info.refresh() && info.windowId == windowId && info.packageName?.toString() == owner &&
                info.viewIdResourceName == hit.viewId && info.childCount == 0 && info.isVisibleToUser &&
                info.isEnabled && info.isClickable && !info.isEditable && !info.isScrollable &&
                info.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK) &&
                XunleiSplashClick.hasSkipLabel(info.text, info.contentDescription) &&
                Rect().also(info::getBoundsInScreen) == hit.bounds
        } == true
        if (!ready || !screenActionCurrent() || paymentSuspended || disposed || settings.silentMode ||
            currentPkg != owner || lastUserInputAt != inputAt || System.currentTimeMillis() < screenshotQuietUntil
        ) return false
        val ok = info.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (debugDump) RunLog.i("XUNLEI-SPLASH node_click=${if (ok) "accepted" else "rejected"} window=$windowId")
        return ok
    }

    /**
     * 彩云专用：在命中节点的子树里找那个真正可点的控件，点它本身。
     *
     * 只认结构不认文案：外层的 `tobid_splash_skip_ll` 经常是 clickable=false 的布局，
     * 点击实际落在里面某一层子节点上。这里逐层向下找（最多 4 层），命中第一个可点的就点，
     * **不做尺寸约束、也不按屏幕坐标点** —— 找不到就放弃，宁可漏跳也不猜位置。
     */
    private fun clickSkipInSubtree(
        root: AccessibilityNodeInfo,
        owner: String,
        windowId: Int
    ): Boolean {
        var layer = listOf(root)
        repeat(4) {
            for (n in layer) {
                if (n.windowId == windowId && n.packageName?.toString() == owner &&
                    n.isVisibleToUser && n.isEnabled && n.isClickable && !n.isEditable &&
                    !imeVisible() &&
                    n.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK) &&
                    screenActionCurrent() && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                ) return true
            }
            val next = ArrayList<AccessibilityNodeInfo>()
            for (n in layer) {
                for (i in 0 until n.childCount) {
                    val c = n.getChild(i) ?: continue
                    next.add(c)
                }
            }
            if (next.isEmpty()) return false
            layer = next
        }
        return false
    }

    /**
     * 找**同位置但更具体**的节点，用来替换「只用来定位」的遮罩层。
     *
     * 三条判据：
     *   - 中心点落在命中节点的 rect 内（同一个位置，不是旁边的按钮）；
     *   - 面积明显更小（是它的细节，不是它的兄弟或父容器）；
     *   - 有文字或本身可点（有交互意义，不是又一个装饰层）。
     *
     * 另外排除「启动 / 打开 / 下载」这类**危险文案** —— 广告素材里的
     * 「启动」按钮往往就躺在跳过区附近，点它等于替用户下单。
     */
    private fun findMoreSpecificAt(node: NodeSnap): NodeSnap? {
        val cx = node.bounds.centerX()
        val cy = node.bounds.centerY()
        val area = node.bounds.width().toLong() * node.bounds.height().toLong()
        if (area <= 0) return null
        var best: NodeSnap? = null
        var bestArea = Long.MAX_VALUE

        fun walk(n: NodeSnap, depth: Int) {
            if (depth > 4) return
            for (c in n.children) {
                val b = c.bounds
                if (b.width() > 0 && b.height() > 0 && b.contains(cx, cy)) {
                    val cArea = b.width().toLong() * b.height().toLong()
                    if (cArea < area && cArea < bestArea &&
                        (c.text?.isNotEmpty() == true || c.clickable) &&
                        !isDangerCta(c)
                    ) {
                        best = c
                        bestArea = cArea
                    }
                    walk(c, depth + 1)
                }
            }
        }

        // 从命中节点的父容器往下找；命中节点自己就是顶层时放弃这一轮。
        val scope = node.parent ?: return null
        walk(scope, 0)
        return best
    }

    /** 「启动 / 打开 / 下载」这类按钮点了就是替用户做决定，一律不碰。 */
    private fun isDangerCta(n: NodeSnap): Boolean {
        val t = n.text ?: return false
        if (t.isBlank()) return false
        return DANGER_CTA_WORDS.any { t.contains(it) }
    }

    private fun clickNode(node: NodeSnap, force: Boolean, tap: ActionCompletion? = null,
        nativeRule: Rule? = null, matchedWindowId: Int? = null): Boolean {
        fun report(reason: String) {
            val rule = nativeRule ?: return
            val pkg = rule.pkg.ifEmpty { currentPkg.orEmpty() }
            if (RunLog.isEnabled()) RunLog.sampleEvent("native-click:$pkg:${rule.id}:$reason", 1_000L,
                "action.click_path", "pkg" to pkg, "ruleId" to rule.id, "reason" to reason,
                "windowId" to matchedWindowId)
        }
        /*
         * 节点已经失效（bounds 全是 0）时不要点。
         *
         * 2026-11-10 爱奇艺实测：GKD 那条 `@[clickable=true] >(1,2) [text="关闭"]`
         * 命中的是一个 Rect(0,0-0,0) 的占位节点，ACTION_CLICK 却对着它返回 true ——
         * 这一下等于没点，但会记一次「跳过」，还可能把无效落点固化下来。
         */
        if (node.bounds.width() <= 0 || node.bounds.height() <= 0) {
            report("matched_node_empty_bounds")
            RunLog.i("CLICK skip invalid-bounds ${node.bounds} text=${node.text} id=${node.vid}"
            )
            return false
        }
        /*
         * 「跳过 / 跳過 / 关闭广告」这类小按钮优先用真实手势点。
         *
         * 2026-11-10 腾讯视频实测：开屏右上角是一个 `TextView text="跳过" clickable=true`
         * @Rect(1223,202-1398,314)，`performAction(ACTION_CLICK)` **返回 true**，
         * 但广告纹丝不动 —— 那一下被广告 SDK 吞了，它的点击逻辑挂在自定义 View 的
         * onTouchEvent 上，只认真实触摸事件。日志里连续两轮 `CLICK action=ok node=跳过`，
         * 界面一直是广告页，用户看到的就是「腾讯视频跳不过」。
         *
         * 限制条件保证不会变成乱点：
         *   - 必须有跳过语义（文字 / 描述 / id）；
         *   - 必须足够小（≤ 1/20 屏），全屏的「跳过 View」不在此列
         *     —— 豆瓣的 skip 是整屏 View，对它派手势等于点广告正中；
         *   - forceClick 时仍走原来的 ACTION_CLICK 路径。
         */
        val t = node.text ?: ""
        val d = node.desc ?: ""
        val v = node.vid?.lowercase() ?: ""
        val skipSemantic = t.contains("跳过") || t.contains("跳過") || t.contains("关闭广告") ||
            d.contains("跳过") || d.contains("跳過") || v.contains("skip")
        val area = node.bounds.width().toLong() * node.bounds.height().toLong()
        val small = area in 1..(sceneW.toLong() * sceneH / 20)
        val info = node.info
        if (nativeRule != null) {
            val owner = nativeRule.pkg.ifEmpty { currentPkg.orEmpty() }
            /*
             * 2026-12-02 与 GKD 对齐：动作前只校验「页面/窗口归属」，不再拿
             * isVisibleToUser / isEnabled / isEditable 做二次否决。
             *
             * GKD 的 ActionPerformer.Click（ActionPerformer.kt:129-143）只判断
             * `node.isClickable`，节点点击失败就无条件点中心；AndroidMatchHost.perform
             * （AndroidMatchHost.kt:150-155）动作前唯一的校验是 isActionContextCurrent：
             * `queryPage === currentPage && !foregroundPending &&
             * windows.isCurrentKnownWindow(node.windowId, pkg)`，
             * 而 isCurrentKnownWindow（ForegroundWindowTracker.kt:44）只比窗口 id 与包名。
             * 它虽然把 `node.isVisibleToUser` 记进诊断（ActionPerformer.kt:41-59），
             * 但从不据此拦截。
             *
             * 微信「查看原图」实测（1202_000923 / 1202_002637）：规则命中后连续 8~12 次
             * 全是 matched_node_not_safe —— 查询那一刻 visible=true，2ms 后实时读成 false，
             * 每 100ms 重试一次，永远点不出去。
             *
             * 所以这里保留窗口与包名（对应 GKD 的 isCurrentKnownWindow），
             * 把三项实时属性降级为诊断，不再阻断动作。
             */
            if (matchedWindowId == null || matchedWindowId < 0 || info == null ||
                info.windowId != matchedWindowId || info.packageName?.toString() != owner
            ) {
                report("matched_node_not_safe")
                return false
            }
            if (!info.isVisibleToUser || !info.isEnabled || info.isEditable) {
                report("matched_node_stale_attrs")
            }
        }
        /*
         * 命中的是容器（自身没有跳过语义）：如果内部有「跳过」文字节点，改点那个字。
         *
         * 2026-11-13 天猫精灵实测：GKD 全局规则命中 `countdownRoot`（倒计时容器，
         * Rect 1137,280-1403,360），点容器中心 (1270,320) 比真正的「跳过」文字
         * （1214,364-1295,416，中心 1254,390）偏上 70px —— 那 70px 正好是广告热区，
         * 用户看到的就是「误触」。容器本身不该被点，要往下找那个字。
         */
        if (!force && !skipSemantic) {
            val inner = findSkipTextChild(node, 0)
            if (inner != null) {
                if (nativeRule != null) {
                    report("matched_container_not_retargeted")
                    return false
                }
                RunLog.i("CLICK 容器改点内部跳过文字 @${inner.bounds} id=${inner.vid}"
                )
                return clickNode(inner, false, tap)
            }
            /*
             * 容器里找不到「跳过」文字：**这一轮不点**。
             *
             * 天猫精灵实测（2026-11-13）：它的跳过按钮位置是**随机**的（有时左下、有时右上），
             * `countdownRoot` 这类倒计时容器只覆盖其中一块区域。点容器中心等于在赌位置，
             * 赌错就落进广告热区 —— 用户看到的就是「误触」。
             * 宁可这一轮不动，让下一轮的 `[text="跳过"]` 规则命准真实按钮。
             * 手工/强制规则（force=true）不受此限。
             */
            if (node.children.isNotEmpty() || (nativeRule != null && node.realChildCount != 0)) {
                report("matched_container_not_retargeted")
                RunLog.i("CLICK 放弃: 容器内无跳过文字 id=${node.vid} @${node.bounds}"
                )
                return false
            }
        }
        /*
         * 只靠 vid 含 skip 命中的**不可点**节点，绝不直接点它。
         *
         * 2026-11-16 彩云天气实测误触（用户反馈「误触到 qq 音乐」）：
         * 全局规则 `gkd:global:0:0:2` 命中 `tobid_splash_skip_shade` —— 广告 SDK 盖在
         * 「跳过」区上的**遮罩 View**（android.view.View、childCount=0、不可点）。
         * 我们对它派手势 (1289,146) → **遮罩自己的 touch 处理**把用户带去了广告主，
         * 开屏没跳掉，反而打开了 QQ音乐（com.tencent.qqmusic.third.DispacherActivityForThird）。
         *
         * 对照组：同一次复现里命中 `tobid_splash_skip_text`（text=5 / 「跳过｜4」）
         * 点同一坐标就没事 —— 事件冒泡到跳过容器，跳得干干净净。
         *
         * 所以这类节点只用来**定位**，不用来**点击**：找同位置更具体的节点
         * （有文字 / 可点的）点它；找不到就放弃这一轮，等下一轮规则命准真按钮。
         */
        if (!force && !node.clickable && node.info?.isClickable != true &&
            v.contains("skip") && t.isEmpty() && d.isEmpty()
        ) {
            if (nativeRule != null) {
                report("matched_overlay_not_retargeted")
                return false
            }
            val better = findMoreSpecificAt(node)
            if (better != null) {
                RunLog.i("CLICK 遮罩节点改点更具体的 @${better.bounds} " +
                        "text=${better.text} id=${better.vid} (原=${node.vid})"
                )
                return clickNode(better, false, tap)
            }
            RunLog.i("CLICK 放弃: 遮罩节点无可点替代 id=${node.vid} @${node.bounds}")
            return false
        }
        /*
         * 小节点 +（有跳过语义 **或** 完全无标识）= 真实触摸优先。
         *
         * 「完全无标识」这一支是给订阅里用结构上下文定位的自绘按钮用的：
         * 搜书大师 `gkd:...:0:2:0` 命中的是 `android.view.View @Rect(56,2800-196,2940)`
         * （左下角那个白色圆形「跳过」），text/desc/id 全空。它没有跳过语义，
         * 以前落到后面的 ACTION_CLICK，日志 `CLICK action=ok` 却是假成功 ——
         * 这类按钮的点击逻辑挂在 onTouchEvent 上，只认真实触摸。
         *
         * 有文字但无 id、且祖先链全不可点的碎片，已在 execute() 开头拦掉，
         * 不会流到这里（123云盘误触）。
         */
        val unlabeledWidget = t.isEmpty() && d.isEmpty() && v.isEmpty()
        /*
         * 小节点 + 跳过语义 → 真实触摸优先（2026-11-19 恢复 GKD 默认 click 语义）。
         *
         * GKD 的 `action: click`（占订阅 3819/3980 条）默认就是向节点坐标派真实触摸，
         * 不是 ACTION_CLICK：大量广告按钮把点击逻辑挂在 onTouchEvent 上，ACTION_CLICK
         * 返回 true 却不生效（v043~v054 的教训）。恢复到 v026 验证过的语义：
         * 「小节点 + 有跳过语义 / 完全无标识 / 名单应用 / clickCenter」一律手势优先。
         *
         * v043~v054 曾收紧成「只有 TOUCH_FIRST 名单应用 / clickCenter 规则 / 完全无标识
         * 节点才用手势」，结果搜书大师自绘圆钮、GKD 默认 click 命中的不可点节点全部
         * 点不动 —— 日志 `CLICK skip 无可点节点/祖先, 不派手势 id=tobid_splash_skip_text`。
         *
         * 防误触不再靠「禁手势」这个过度手段，而靠误触源头本身：
         *  - 拼多多误触由兜底类型限制 + 弹窗返回规则禁用处理，先观察不再加规则禁用；
         *  - B站/酷安搜索词：输入框闸 + 搜索页闸 + 滚动列表闸 + 危险文案闸（见 doAction）；
         *  - 广告层消失后的坐标竞态：skipNodeStillAt 派发前复核（文字兜底路径）。
         */
        val touchFirst = (currentPkg ?: "") in TOUCH_FIRST_PKGS
        /*
         * 【2026-11-23 改回 GKD 语义：默认先节点点击】
         *
         * 原来只要节点小 + 有「跳过」语义，就一律手势点坐标。出发点是防反无障碍
         * 点击的应用，但结果是**大多数本来可点的原生按钮也被迫走模拟点击**：
         * 模拟点击受窗口切换、触摸拦截、广告层重建影响，比 performAction 更容易空点。
         * 实测 21:50:44 那次就是手势 completed 但广告没关，6 秒后才被兜底关掉。
         *
         * GKD 的 `action='click'` 默认语义是「自动选择使用无障碍点击还是模拟点击」：
         * 节点可点就 performAction，失败才手势。我们照做。
         * 仍然手势优先的只剩三类：
         *   1) GESTURE_ONLY_APPS 名单（实测 ACTION_CLICK 假成功的应用）；
         *   2) 规则显式要求 touchFirst；
         *   3) 无文字/无 id 的自绘控件（本来就没有可点语义，performAction 必然失败）。
         */
        val gestureOnlyPkg = (currentPkg ?: "") in GESTURE_ONLY_APPS
        if (!force && small && (touchFirst || gestureOnlyPkg)) {
            /*
             * 跳过语义 + 小节点：**一律真实触摸（手势）**。
             *
             * 2026-11-14 用户实测结论：「大麦、万达电影都做了反无障碍点击，
             * 只有真实触摸可以跳过」。ADI/旺脉这类 SDK 会拦掉 ACTION_CLICK，
             * 让它返回 true 却什么也不做 —— 日志里看着「点成功了」，界面纹丝不动。
             * 中国移动同一时刻：GKD 用真实触摸点 (1260.5, 191.5) 跳掉，
             * 我们读到的 video_time_skip 中心是 (1260, 191)，位置完全一致，
             * 差的就是这一下是「注入的触摸」还是「节点点击」。
             *
             * 中间那版曾改成 ACTION_CLICK 优先（为了修 123云盘美团素材的误触），
             * 代价是这类反无障碍点击的应用全部失效 —— 那个取舍不成立，改回来。
             * 123云盘若再次出现「点跳过进广告」，那是素材层的触摸拦截，
             * 用 position 落点或规则层专门处理，不该让所有应用一起退回 ACTION_CLICK。
             */
            /*
             * 落点选择：无 id 的「跳过」纯文字碎片，改点它**可点击的父容器**。
             *
             * 2026-11-14 123云盘实测：树里 `text=跳过 @Rect(1214,175-1295,220)`
             * 与 `text=5 @Rect(1298,175-1326,220)` 是两个并列 TextView，
             * 上面才是「5 | 跳过」胶囊。直接点 81×45 的文字碎片，触摸穿透到
             * 下面那条可点的广告横幅，用户就被带进广告页了。
             *
             * 收紧条件：父容器必须包住文字、面积 ≤1/20 屏，且不超过文字面积的 8 倍
             * —— 否则它多半是整条广告横幅，宁可点文字本身也不点横幅。
             */
            var land: Rect = node.bounds
            if (v.isEmpty()) {
                val anc = node.parent?.selfOrClickableAncestor(3)
                if (anc != null && anc !== node) {
                    val a = anc.bounds
                    val aArea = a.width().toLong() * a.height().toLong()
                    val maxArea = sceneW.toLong() * sceneH / 20
                    if (aArea in 1..maxArea && aArea <= area * 8 && a.contains(node.bounds) &&
                        (nativeRule == null || !broadGlobalTargetBlocked(nativeRule, anc))) {
                        land = Rect(a)
                    }
                }
            }
            RunLog.i("CLICK gesture-first @$land text=$t id=${node.vid}" +
                    (if (land !== node.bounds) " parent=true" else "")
            )
            val accepted = gestureAt(land, tap = tap, windowId = node.info?.windowId)
            report(if (accepted) "touch_first_exception" else "touch_first_exception_rejected")
            return accepted
        }
        if (nativeRule != null && info != null) {
            val clickable = info.isClickable
            // 无 ID 且不可点的文字碎片不能从旧祖先路径改成可能穿透的坐标点击。
            val fragment = v.isEmpty() && !clickable && !unlabeledWidget
            val outcome = NativeRuleRuntime.dispatchOrdinaryClick(
                clickable = clickable,
                allowCenter = !fragment && (touchFirst || (small && (unlabeledWidget || skipSemantic))),
                clickMatchedNode = { screenActionCurrent() && info.performAction(AccessibilityNodeInfo.ACTION_CLICK) },
                clickMatchedCenter = { gestureAt(node.bounds, tap = tap, windowId = matchedWindowId, requireTargetWindow = true) },
            )
            report(outcome.reason)
            return outcome.accepted
        }
        if (info != null) {
            try {
                if (info.isClickable && info.isEnabled) {
                    if (screenActionCurrent() && info.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        RunLog.i("CLICK action=ok node=${node.text} id=${node.vid}")
                        return true
                    }
                    RunLog.i("CLICK action=false node=${node.text} id=${node.vid}")
                }
            } catch (e: Exception) {
                RunLog.i("CLICK action=err ${e.message}")
            }
        }
        // 向上找可点击祖先。
        //
        // 这里必须挡住「祖先是一个巨大的容器」的情况: 豆瓣开屏广告把整块广告做成
        // 一个全屏可点击的 ViewGroup (ad_parent),「跳过 5」只是它的子节点。
        // 对 ad_parent 调 ACTION_CLICK 等于点屏幕正中 —— 直接把广告点开了,
        // 表现出来就是「豆瓣跳不了, 还自己弹广告」。所以遇到这种大容器,
        // 改成在目标自己的坐标上手势轻点一下, 触摸会落在这个位置上真正的按钮上。
        val anc = node.selfOrClickableAncestor()
        if (anc != null && anc !== node) {
            val ancArea = anc.bounds.width().toLong() * anc.bounds.height().toLong()
            val nodeArea = node.bounds.width().toLong() * node.bounds.height().toLong()
            val hugeContainer = ancArea > sceneW.toLong() * sceneH / 5 || ancArea > nodeArea * 40
            if (hugeContainer) {
                RunLog.i("CLICK skip huge ancestor ${anc.vid} (${anc.bounds}), 改为手势点目标 ${node.bounds}"
                )
            } else {
                try {
                    val ok = screenActionCurrent() && anc.info?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                    RunLog.i("CLICK ancestor=$ok node=${anc.text} id=${anc.vid}")
                    if (ok) return true
                } catch (e: Exception) {
                    RunLog.i("CLICK ancestor=err ${e.message}")
                }
            }
        }
        /*
         * 最后一层：手势点目标本身（对齐 GKD 的 ClickCenter 兜底）。
         *
         * GKD 的 click 链路是「可点就 performAction，否则模拟点击节点中心」，
         * 没有「放弃」这个分支。我们原来只对 touchFirst 放行手势，于是自绘按钮
         * （无文字无 id、performAction 也失败）会被直接放弃 —— 搜书大师那个
         * 白色圆钮就是这么跳不掉的。
         *
         * 这里放宽到「小节点 + 有跳过语义/无标识」，与手势优先的旧判据同源，
         * 但顺序变成「先试可点、再落坐标」，误触面没有扩大（原来这些目标本来
         * 就直接下手势）。
         */
        if (touchFirst || (small && (unlabeledWidget || skipSemantic))) {
            RunLog.i("CLICK gesture @${node.bounds} text=${node.text} id=${node.vid}")
            return gestureAt(node.bounds, tap = tap, windowId = node.info?.windowId)
        }
        RunLog.i("CLICK skip 无可点节点/祖先, 不派手势 id=${node.vid} @${node.bounds}")
        return false
    }

    /**
     * 在容器内部找「跳过」文字节点。
     *
     * 最多下探 3 层、且必须是 ≤1/20 屏的小控件 —— 只为了把「点容器中心」
     * 换成「点那个字」，不做任何模糊匹配。
     */
    private fun findSkipTextChild(n: NodeSnap, depth: Int): NodeSnap? {
        if (depth > 3) return null
        val maxArea = sceneW.toLong() * sceneH / 20
        for (c in n.children) {
            val ct = c.text ?: ""
            val cd = c.desc ?: ""
            val area = c.bounds.width().toLong() * c.bounds.height().toLong()
            /*
             * 认「关闭」广告语义（2026-11-17 爱奇艺跳不了）。
             *
             * 爱奇艺订阅规则 `@[clickable=true] >(1,2) [text="关闭"]` 命中的是
             * 「关闭」文字的 clickable 祖先容器 `unused_res_a`（右上角 280×126），
             * 里面只有一个 "关闭" 文字节点。这里原先只认「跳过」→ 找不到 →
             * clickableNode 又因为容器有 children 整轮放弃，于是爱奇艺开屏永远跳不掉。
             *
             * 放宽到「关闭广告 / 关闭」有前提：调用方是 GKD 精确命中的按钮容器、
             * 且面积 ≤1/20 屏，这里的子节点又必须是小控件 —— 不会把普通弹窗的
             * 「关闭」当成广告跳过按钮（那种容器不会作为开屏规则的命中目标）。
             */
            val skipLike = ct.contains("跳过") || cd.contains("跳过") ||
                ct.contains("关闭广告") || cd.contains("关闭广告") ||
                ct == "关闭" || cd == "关闭" || ct == "关闭按钮" || cd == "关闭按钮"
            if (skipLike && area in 1..maxArea) return c
            findSkipTextChild(c, depth + 1)?.let { return it }
        }
        return null
    }

    /**
     * 盲点：给「开屏窗口对无障碍完全不透明」的应用留的最后一条路。
     *
     * 目前只有一个应用（见 [BLIND_SPLASH_TAPS]）。它进不来正常链路：
     * `rootInActiveWindow` 和 `service.windows[i].root` 全返回 null，
     * 连 `uiautomator dump` 都报 "null root node"，树里根本没有「跳过」这个节点。
     *
     * 所以这里不猜、不试错，只做用户点名要求的那一下：
     *   - 只对白名单包生效；
     *   - 一次会话只点一次（`lastBlindTapAt` 与 `sessionStart` 比）；
     *   - 只在开屏 1.2~3.0 秒（倒计时 3s 的中段，胶囊已经画出来了）；
     *   - 用户在操作手机时不动；
     *   - 应用详情页把「全屏品牌广告」关掉，这里立刻失效（同一个开关，不另设入口）。
     * 落点是实测比例（三次抓图都是 1440x3168 下 (1227,270)，误差 <5px）。
     */
    private fun maybeBlindSplashTap(pkg: String?, now: Long) {
        if (pkg == null) return
        val point = BLIND_SPLASH_TAPS[pkg] ?: return
        if (sessionStart == 0L) return
        val age = now - sessionStart
        if (age < 1_200 || age > 3_000) return
        if (lastBlindTapAt >= sessionStart) return
        if (!settings.isBrandAdapt(pkg)) return
        if (!settings.isTypeEnabled(pkg, SkipType.SPLASH.key) &&
            !settings.isTypeEnabled(pkg, SkipType.FULL_AD.key)
        ) return
        if (lastUserInputAt != 0L) return
        if (now - lastSplashActionAt < 1_000) return
        if (screenW <= 0 || screenH <= 0) return
        lastBlindTapAt = now
        val x = (screenW * point.first).toInt()
        val y = (screenH * point.second).toInt()
        gestureAt(Rect(x - 2, y - 2, x + 2, y + 2))
        RunLog.i("BLIND-TAP pkg=$pkg age=${age}ms at=($x,$y) 开屏窗口对无障碍不透明, 按实测比例点跳过"
        )
    }

    /**
     * 输入法是不是正盖在屏幕上（2026-11-19）。
     *
     * 用户实测：酷安「收起输入法 → 再点输入框」、B站搜索输入后过一会，
     * 搜索历史胶囊/结果标题又会被自动点掉。共同特征就是**IME 窗口在**——
     * 人正在打字，界面上出现的「跳过」是搜索词或历史标签，不是广告按钮。
     * 这个判据不依赖 Activity、不依赖会话状态，不会被窗口切换重置。
     */
    private fun isInputMethodWindow(windows: List<android.view.accessibility.AccessibilityWindowInfo>, id: Int): Boolean =
        id >= 0 && windows.any { it.id == id && it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }

    private fun imeVisible(): Boolean = imeVisible(windowList())

    /** 复用已读到的窗口列表，避免同一次手势读两遍窗口（2026-11-29）。 */
    private fun imeVisible(
        windows: List<android.view.accessibility.AccessibilityWindowInfo>?
    ): Boolean = windows?.any {
        it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD
    } == true

    private fun gestureOnRuleTarget(
        rule: Rule, node: NodeSnap, durationMs: Long? = null, tap: ActionCompletion? = null,
    ): Boolean {
        if (node.bounds.isEmpty) return false
        val position = rule.position ?: return gestureAt(node.bounds, durationMs, tap, node.info?.windowId)
        val (x, y) = position.point(node.bounds) ?: return false
        if (!x.isFinite() || !y.isFinite() || x < 0f || y < 0f || x >= screenW || y >= screenH) return false
        val px = x.toInt()
        val py = y.toInt()
        return gestureAt(Rect(px - 2, py - 2, px + 2, py + 2), durationMs, tap, node.info?.windowId)
    }

    /**
     * @param windowId 命中目标所在的无障碍窗口（可选）：落点超出资源尺寸时用它核对窗口与显示屏范围。
     * @return 是否真正派发了手势（被 IME / 越界 / 同点去重拦下时返回 false）
     */
    private fun centerTargetUncovered(windows: List<android.view.accessibility.AccessibilityWindowInfo>,
        windowId: Int, expectedWindow: GlobalSplashPolicy.Box, bounds: Rect): Boolean {
        val target = windows.firstOrNull { it.id == windowId } ?: return false
        val rect = Rect().also(target::getBoundsInScreen)
        if (rect.splashBox() != expectedWindow || !rect.contains(bounds.centerX(), bounds.centerY())) return false
        for (window in windows) {
            if (window.id == windowId || window.layer < target.layer) continue
            if (android.os.Build.VERSION.SDK_INT >= 30 && window.displayId != target.displayId) continue
            window.getBoundsInScreen(rect)
            if (rect.contains(bounds.centerX(), bounds.centerY())) return false
        }
        return true
    }

    private fun gestureAt(
        rect: Rect, durationMs: Long? = null, tap: ActionCompletion? = null,
        windowId: Int? = null, requireTargetWindow: Boolean = false,
        beforeDispatch: ((List<android.view.accessibility.AccessibilityWindowInfo>) -> Boolean)? = null,
    ): Boolean {
        if (disposed || !screenActionCurrent() || rect.width() <= 0 || rect.height() <= 0) return false
        /*
         * 人正在打字时一律不自动点（2026-11-19 用户定板）。
         * 放在唯一的手势出口上，任何路径（规则/索引/兜底/盲点）都绕不过去。
         * 窗口列表在这里只读一次，越界校验复用同一份，不额外增加读取。
         */
        val windows = windowList()
        if (imeVisible(windows)) {
            RunLog.i("TAP-SKIP-IME 输入法可见, 不自动点击 @${rect.centerX()},${rect.centerY()}")
            return false
        }
        /*
         * 【2026-11-29 A+C：落点不裁剪，只判合法性】
         *
         * 微博现场（logz/user-1129-191354 第 146 行附近）：索引命中
         * (900,2185)-(1045,2265)、中心 (972,2225)，实际派发的却是 (972,2141)
         * —— 正好是 `screenH - 1`（2142 - 1）。原因就是这里原来的 coerceIn：
         * resources.displayMetrics 只有 2142 高，而按钮在 2225，落点被夹到
         * 屏幕最后一行，点在按钮上方 84px 的广告画面上。手势回调照样 completed，
         * 所以日志看着「跳过了」，广告却没关。
         *
         * 现在：
         *   - 落点保持原坐标，一律不夹（夹就等于换一个位置点）；
         *   - 只有超出 resources 尺寸时才核对「目标窗口矩形 + 所在显示屏真实尺寸」，
         *     核对不上就放弃 —— 宁可漏点，也不在屏幕边缘盲点；
         *   - 负坐标仍然判死（Path bounds 不能为负，2026-11-19 崩溃）。
         * 真实尺寸取不到（多显示屏暂不派发）时同样放弃，不做猜测。
         */
        val cx = rect.centerX().toFloat()
        val cy = rect.centerY().toFloat()
        if (requireTargetWindow) {
            val targetWindow = windows?.firstOrNull { it.id == windowId && (it.isActive || it.isFocused) }
                ?: return false
            if (android.os.Build.VERSION.SDK_INT >= 30 &&
                targetWindow.displayId != android.view.Display.DEFAULT_DISPLAY) return false
            val targetBounds = Rect().also { targetWindow.getBoundsInScreen(it) }
            if (!targetBounds.contains(cx.toInt(), cy.toInt())) return false
            val insideResourceScreen = screenW > 0 && screenH > 0 && GestureLanding.inside(cx, cy, screenW, screenH)
            if (!insideResourceScreen && !displayRealSize(android.view.Display.DEFAULT_DISPLAY)
                    .contains(cx.toInt(), cy.toInt())) return false
        } else if (!GestureLanding.inside(cx, cy, screenW, screenH)) {
            val winRect = windowRectAt(windowId, windows)
            val displayId = windowDisplayId(windowId, windows)
            val displayRect = displayRealSize(displayId)
            val bound = Rect().apply { union(winRect); union(displayRect) }
            val detail = "rect=$rect at=(${cx.toInt()},${cy.toInt()}) res=${screenW}x$screenH " +
                "win=$winRect display=$displayRect displayId=$displayId"
            if (bound.isEmpty || !bound.contains(cx.toInt(), cy.toInt())) {
                RunLog.w("GESTURE skip 落点越界 $detail")
                return false
            }
            // 只在异常场景记一条：常规开屏不增加日志量。
            RunLog.i("GESTURE 落点超出资源尺寸但合法 $detail")
        }
        /*
         * 同一点去重（2026-11-18 微信小程序实测）。
         *
         * 点击有多条独立路径：选择器规则（CLICK gesture-first）、系统文字索引
         * （INDEX-SKIP）、文字兜底。它们各自有让位判据，但不共享「刚刚点过这个点」
         * 的事实 —— 小程序开屏实测：
         *   30.992 CLICK gesture-first (294,207-402,277) → 30.999 dispatched
         *   31.030 INDEX-SKIP 同一 Rect                     → 31.034 dispatched
         *   31.160 系统取消了其中的手势（两个手势相隔 35ms，后一个把前一个顶掉）
         * 用户看到的就是「点了好几下才跳掉」。
         *
         * 这里在**唯一的出口**上兜一层：同一个坐标 800ms 内只发一次手势。
         * 不同坐标（豆瓣两层广告、多窗口弹窗）不受影响；连点防护仍由动作闸与
         * 同目标 5 秒冷却负责。
         */
        val nowTap = System.currentTimeMillis()
        if (lastTapAt > 0L && nowTap - lastTapAt < SAME_POINT_TAP_MS &&
            kotlin.math.abs(cx - lastTapX) <= 12f && kotlin.math.abs(cy - lastTapY) <= 12f
        ) {
            RunLog.i("TAP-SKIP 同一点 ${nowTap - lastTapAt}ms 内重复点击, 已抑制 " +
                    "@(${cx.toInt()},${cy.toInt()})")
            return false
        }
        /*
         * 【2026-11-23 改成与 GKD 完全一致的「纯单点」】
         *
         * GKD 的 ClickCenter 是：
         *   val path = Path(); path.moveTo(x, y)
         *   StrokeDescription(path, 0, ViewConfiguration.getTapTimeout())
         * **没有 lineTo**，时长取系统 tapTimeout（通常 100ms）。
         *
         * 我们原来写的是 `moveTo(cx,cy); lineTo(cx+1f,cy)` + 120ms ——
         * 当时注释说「避免部分机型忽略零长度路径」，但那是猜测。
         * 只要路径有位移，应用侧 onTouchEvent 收到的就包含 ACTION_MOVE，
         * 部分广告 SDK 会把它当成滑动/拖拽而不是点按，直接不触发跳过。
         * 用户实测同一坐标 GKD 100% 能跳、我们跳不掉，差别就在这里。
         *
         * 时长也改成 getTapTimeout()：120ms 只是「略高于真实点击」的猜测值，
         * 系统自己认定的 tap 时长才是应用侧预期。
         * 纯单点构建或派发被拒就放弃，不用位移模拟点击，也不额外补点。
         */
        val tapMs = try {
            android.view.ViewConfiguration.getTapTimeout().toLong().takeIf { it in 30..300 }
                ?: GESTURE_TAP_MS
        } catch (_: Exception) {
            GESTURE_TAP_MS
        }
        val gesture = try {
            val path = Path().apply { moveTo(cx, cy) }
            val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, durationMs ?: tapMs)
            android.accessibilityservice.GestureDescription.Builder().addStroke(stroke).build()
        } catch (_: Exception) {
            // 2026-11-29：构建被拒即放弃，不用1px位移把点按变成拖动，也不额外补动作。
            return false
        }
        /*
         * 手势是「真实触摸」，靠系统无障碍手势通道派发，确实存在设备差异：
         * ColorOS 的「触摸优化」会把使用手势服务的应用单独列出来，部分设备上
         * dispatchGesture 会被拒绝或中途 cancelled。以前回调传 null、返回值也丢掉，
         * 结果是「规则命中、日志写了跳过、屏幕纹丝不动」，而且完全查不出来。
         * 现在把 accept / completed / cancelled 三态写进运行日志，导出即可分辨
         * 「没命中规则」和「手势被系统拦下」。
         */
        val at = "(${cx.toInt()},${cy.toInt()})"
        /*
         * 调用方标记（2026-11-24 排障）。
         *
         * 现场出现过「GESTURE dispatched 有、记录里没有」：说明某条路只发手势、
         * 没走 onSkip。日志里原先只有坐标，分不清是谁发的。
         * 这里把直接调用者的方法名带上，复现一次就能定位。
         */
        val caller = if (debugDump) try {
            Throwable().stackTrace.getOrNull(1)?.methodName ?: "?"
        } catch (_: Exception) { "?" } else "action"
        if (beforeDispatch != null && (windows == null || !beforeDispatch(windows))) return false
        if (!screenActionCurrent() || paymentSuspended || settings.silentMode) return false
        val accepted = try {
            service.dispatchGesture(
                gesture,
                object : android.accessibilityservice.AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(g: android.accessibilityservice.GestureDescription?) {
                        val completedAt = android.os.SystemClock.elapsedRealtime()
                        handler.post {
                            RunLog.i("GESTURE completed $at")
                            RunLog.event("action.gesture_callback", "queueDelayMs" to
                                (android.os.SystemClock.elapsedRealtime() - completedAt), "success" to true)
                            tap?.complete(true)
                        }
                    }

                    override fun onCancelled(g: android.accessibilityservice.GestureDescription?) {
                        handler.post {
                            RunLog.w("GESTURE cancelled $at 系统取消了手势")
                            tap?.complete(false)
                        }
                    }
                },
                gestureCallbackHandler
            )
        } catch (e: Exception) {
            RunLog.w("GESTURE dispatch error $at ${e.javaClass.simpleName}")
            return false
        }
        if (!accepted) {
            RunLog.w("GESTURE rejected $at 系统未接受手势")
            return false
        }
        tap?.submitted()
        lastTapX = cx
        lastTapY = cy
        lastTapAt = nowTap
        RunLog.i("GESTURE dispatched $at caller=$caller")
        return true
    }

    /**
     * 目标窗口的屏幕矩形。
     *
     * 窗口列表由 [gestureAt] 里 IME 判定那次读取提供，这里不再取窗口，零额外 IPC。
     * windowId 为空或窗口已消失时返回空矩形 —— 调用方按「核对不上就放弃」处理。
     */
    private fun windowRectAt(
        windowId: Int?, windows: List<android.view.accessibility.AccessibilityWindowInfo>?
    ): Rect {
        val w = windows?.firstOrNull { windowId != null && it.id == windowId } ?: return Rect()
        return Rect().also { w.getBoundsInScreen(it) }
    }

    /** 目标窗口所在显示屏：API 30 以下只有默认显示屏。 */
    private fun windowDisplayId(
        windowId: Int?, windows: List<android.view.accessibility.AccessibilityWindowInfo>?
    ): Int {
        if (android.os.Build.VERSION.SDK_INT < 30 || windowId == null) {
            return android.view.Display.DEFAULT_DISPLAY
        }
        return windows?.firstOrNull { it.id == windowId }?.displayId
            ?: android.view.Display.DEFAULT_DISPLAY
    }

    /**
     * 显示屏真实像素尺寸。
     *
     * 只在落点超出 resources 尺寸时调用（一次 IPC），常规开屏路径不触发。
     * 多显示屏暂不派发（GestureDescription.Builder.setDisplayId 是 API 30+，
     * 且本机没有多屏场景），非默认屏直接返回空矩形，由调用方放弃。
     */
    @Suppress("DEPRECATION")
    private fun displayRealSize(displayId: Int): Rect {
        if (displayId != android.view.Display.DEFAULT_DISPLAY) return Rect()
        return try {
            val dm = service.getSystemService(android.hardware.display.DisplayManager::class.java)
            val d = dm?.getDisplay(displayId) ?: return Rect()
            val p = android.graphics.Point()
            d.getRealSize(p)
            if (p.x > 0 && p.y > 0) Rect(0, 0, p.x, p.y) else Rect()
        } catch (_: Throwable) {
            Rect()
        }
    }

    private fun describeMatch(rule: Rule): String {
        if (rule.matchSelector.isEmpty() && rule.note.isNotEmpty()) return rule.note
        return when (rule.source) {
        RuleSource.GKD -> when {
            rule.matchSelector.contains("text^=") -> "文案首匹配"
            rule.matchSelector.contains("text$=") -> "文案尾匹配"
            rule.matchSelector.contains("text*=") -> "文案模糊"
            rule.matchSelector.contains("text=") -> "文案精确"
            rule.matchSelector.contains("vid=") || rule.matchSelector.contains("id=") -> "控件ID"
            rule.matchSelector.contains("desc") -> "描述匹配"
            else -> "选择器"
        }
        RuleSource.LTT -> when (rule.actionKind) {
            ActionKind.BACK -> "系统返回"
            ActionKind.GESTURE -> "区域位置"
            else -> "A出现点B"
        }
        else -> rule.note.ifEmpty { "自学习" }
        }
    }

    /**
     * 按 GKD `resetMatch` 唤醒规则 —— 这是「跳几次就不跳了」的根治点。
     *
     *  - appStart=true（重进应用）：所有规则都醒，共享配额也清零；
     *  - appStart=false（Activity 刷新）：只唤醒 resetMatch!='app' 的规则。
     *    v631 里 1139 处显式写了 'app'（开屏组几乎都是），它们按官方语义
     *    本来就只该在重进应用时重置；剩下没写的用官方默认 'activity'。
     *
     * 以前不管什么规则都只在 startSession 清一次 actionCount，等价于把全库
     * 强制当成 resetMatch:'app'。于是在同一个应用里翻几页、广告再来一次时，
     * 规则早已 actionMaximum:1 用尽且永不重置 —— 百度地图 / 高德地图
     * 「跳几次就没有了」就是这么来的。
     *
     * 不重置 lastActionAt：actionCd 是独立的防连点闸，唤醒不该把它一起抹掉。
     */
    private fun wakeRules(pkg: String, now: Long, appStart: Boolean,
        previousActivity: String? = null, nextActivity: String? = null) {
        fun eligible(r: Rule, activity: String?) = activityEligible(r, pkg, activity)
        fun each(fn: (Rule) -> Unit) {
            repo.gkdByApp[pkg]?.forEach(fn)
            repo.lttByApp[pkg]?.forEach(fn)
            globalRulesWithLabels().forEach(fn)
            repo.lttGlobal.forEach(fn)
            learnedRules.forEach { if (it.pkg == pkg) fn(it) }
            userRules.forEach { if (it.pkg == pkg) fn(it) }
        }
        val resetStates = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<RuleActionState, Boolean>())
        each { r ->
            /*
             * 全局开屏规则只按「应用会话」唤醒。应用内翻一次页就把它叫醒，
             * 等于给「任何界面上看到跳过字样就点」的宽泛规则多发一次配额 ——
             * 这正是零误触闸门最不能松的地方。
             */
            if (!appStart && r.nativeScopeId == null && r.isGlobalSplash) return@each
            /*
             * 手工 / 学习 / 兜底规则没有 GKD 的 resetMatch 语义，配额全靠会话管理。
             * 应用内翻一页就把它们的 actionCount 清零，等于放开「一次会话点几次」的闸，
             * 是零误触不能接受的。只对订阅规则按 Activity 唤醒。
             */
            if (!appStart && r.source != RuleSource.GKD) return@each
            if (r.nativeScopeId != null) {
                val current = eligible(r, nextActivity) && ruleSwitchEnabled(pkg, r) &&
                    !repo.isDisabledFor(pkg, r) && pkg !in r.disabledApps
                val previous = r.lastMatched
                val shouldReset = appStart || (current && when (r.resetMatch) {
                    "app" -> false
                    "match" -> !previous
                    else -> previousActivity != nextActivity
                })
                if (shouldReset && resetStates.add(r.actionState)) {
                    resetRuntimeRule(r, now)
                    // app重进合法重置次数，但尚未适用的Activity规则此刻不启动matchTime。
                    if (!current) r.wakeAt = 0L
                }
                r.lastMatched = current
            } else if (appStart || r.resetMatch != "app") {
                r.resetActionQuota()
                r.dormant = false
                r.wakeAt = now
                r.lastMatched = false
            }
        }
        if (appStart) {
            // 兜底规则只有 3 次配额，不清的话累计用满后所有 App 的通用开屏都会失效
            fallbackRule.actionCount = 0
            fallbackRule.blockedUntil = 0L
            fallbackRule.dormant = false
            fallbackRule.wakeAt = now
            textIndexRule.actionCount = 0
            textIndexRule.blockedUntil = 0L
            textIndexRule.dormant = false
            textIndexRule.wakeAt = now
            lastFallbackAt = 0L
            sharedActionCount.keys.removeAll { it.startsWith("$pkg|") }
            sharedLastActionAt.keys.removeAll { it.startsWith("$pkg|") }
        }
    }

    private fun resetCounts(pkg: String) = wakeRules(pkg, System.currentTimeMillis(), true)

    /** 该应用这个唤醒窗口允许主动查询多久（GKD forcedTime，取活跃规则最大值并封顶） */
    private fun forcedWindowFor(pkg: String): Long {
        var max = 0L
        repo.gkdByApp[pkg]?.forEach { if (it.forcedTimeMs > max) max = it.forcedTimeMs }
        if (max <= 0L) max = DEFAULT_FORCED_WINDOW_MS
        return max.coerceIn(DEFAULT_FORCED_WINDOW_MS, 60_000L)
    }

    /** splashDone 之后的「无限期放行」到期没有；到期只靠新窗口/Activity 事件重新唤醒 */
    private fun postWindowExpired(now: Long): Boolean =
        splashDone && forcedWindowUntil > 0L && now > forcedWindowUntil

    /** 诊断: 打印当前界面的可交互控件树 (仅含文字/描述/控件 ID) */
    private fun dumpTree(pkg: String, root: NodeSnap) {
        val sb = StringBuilder()
        var count = 0
        var total = 0
        val sw = root.bounds.width().coerceAtLeast(1)
        val sh = root.bounds.height().coerceAtLeast(1)
        /*
         * 第一遍：把所有「大块头」单独列出来。
         *
         * 整图绘制的广告（一张 ImageView 铺满、跳过角标画在图里）没有 id、没有文字，
         * 按「有文字/描述/id」的规则永远不会出现在日志里 —— 于是很容易得出
         * 「广告根本不在树里」的错误结论。这里不管层级，只看面积：宽过半个屏、
         * 高过三成屏的节点全部列一遍，才能判断广告容器到底在不在、是什么类。
         */
        fun walkBig(n: NodeSnap) {
            if (count < 12) {
                val w = n.bounds.width()
                val h = n.bounds.height()
                if (w >= sw * 0.5 && h >= sh * 0.3) {
                    count++
                    sb.append("\n  BIG [").append(n.className?.substringAfterLast('.') ?: "?")
                    if (n.vid != null) sb.append(" id=").append(n.vid!!.take(28))
                    if (!n.visibleToUser) sb.append(" INVIS")
                    sb.append(" @").append(n.bounds).append("]")
                }
            }
            for (c in n.children) walkBig(c)
        }
        walkBig(root)
        fun walk(n: NodeSnap, depth: Int) {
            total++
            if (count < 220) {
                val t = n.text
                val d = n.desc
                val v = n.vid
                if (!t.isNullOrEmpty() || !d.isNullOrEmpty() || (v != null && n.clickable)) {
                    count++
                    sb.append("\n  ")
                    repeat(depth) { sb.append("  ") }
                    sb.append("[").append(n.className?.substringAfterLast('.') ?: "?")
                    if (!t.isNullOrEmpty()) sb.append(" text=").append(t.take(24))
                    if (!d.isNullOrEmpty()) sb.append(" desc=").append(d.take(20))
                    if (v != null) sb.append(" id=").append(v.take(28))
                    if (n.clickable) sb.append(" CLICK")
                    if (!n.visibleToUser) sb.append(" INVIS")
                    sb.append(" @").append(n.bounds)
                } else if (depth <= 6) {
                    count++
                    sb.append("\n  ")
                    repeat(depth) { sb.append("  ") }
                    sb.append("{").append(n.className?.substringAfterLast('.') ?: "?")
                    if (v != null) sb.append(" id=").append(v.take(28))
                    if (!n.visibleToUser) sb.append(" INVIS")
                    sb.append(" @").append(n.bounds)
                    sb.append("}")
                }
            }
            for (c in n.children) walk(c, depth + 1)
        }
        walk(root, 0)
        RunLog.i("TREE[$pkg] nodes=$count total=$total$sb")
    }

    /**
     * 把当前完整界面树写到 `files/swipe_tree.txt`（不限 40 个节点，带可见性与 bounds）。
     *
     * 只给「阅读页左滑规则」的诊断用：日志会被系统缓冲区冲掉，文件不会。
     * 用户复现一次广告页，`adb pull /data/data/.../files/swipe_tree.txt` 就能看到
     * 那一页到底有哪些节点、文案是什么、谁在滚动容器里。
     */
    private fun dumpTreeToFile(pkg: String, root: NodeSnap) {
        if (!com.sheepskip.app.data.DebugGate.allowed()) return
        try {
            val dir = (service as? android.content.Context)?.filesDir ?: return
            val sb = StringBuilder()
            sb.append("pkg=").append(pkg).append('\n')
            sb.append("activity=").append(currentActivity ?: "?").append('\n')
            sb.append("window=").append(winRect).append('\n')
            val t = System.currentTimeMillis()
            val f = java.io.File(dir, "swipe_tree.txt")
            var count = 0
            fun walk(n: NodeSnap, depth: Int) {
                count++
                sb.append("  ".repeat(depth))
                    .append(n.className?.substringAfterLast('.') ?: "?")
                n.text?.let { sb.append(" text=").append(it) }
                n.desc?.let { sb.append(" desc=").append(it) }
                n.vid?.let { sb.append(" id=").append(it) }
                if (n.clickable) sb.append(" CLICK")
                if (n.scrollable) sb.append(" SCROLL")
                if (!n.visibleToUser) sb.append(" INVIS")
                sb.append(" @").append(n.bounds).append('\n')
                for (c in n.children) walk(c, depth + 1)
            }
            walk(root, 0)
            f.writeText("t=$t nodes=$count\n$sb")
            RunLog.i("SWIPE-TREE 已写入 ${f.absolutePath} nodes=$count")
        } catch (e: Exception) {
            RunLog.w("SWIPE-TREE 写入失败: ${e.message}")
        }
    }

    /**
     * 桌面包名, 只解析一次。
     *
     * 原来每次调用 isLauncher 都要问一次 PackageManager (跨进程查询),
     * 而它在每个事件、每条规则上都会被问到 —— 桌面包名是不会变的, 缓存一次就够。
     */
    private val launcherPkg: String? by lazy {
        try {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            service.packageManager.resolveActivity(
                intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
            )?.activityInfo?.packageName
        } catch (_: Exception) {
            null
        }
    }

    private fun isLauncher(pkg: String): Boolean = pkg.isNotEmpty() && pkg == launcherPkg

    /**
     * 【2026-11-18 F-121】系统应用判定（GKD `globalDefaultOffReason` 的 systemApp 分支）。
     *
     * GKD 的全局规则（globalGroups）默认关闭场景之一：目标是系统应用
     * （`PackageManager.FLAG_SYSTEM`）。v634 订阅里 `matchSystemApp` 出现 0 次
     * ——意味着作者明确不希望全局规则在系统应用里跑。系统设置/相册/文件管理里
     * 没有开屏广告，跑全局规则只是白扫 + 误点风险。
     *
     * 结果按包名缓存：PackageManager 查询是跨进程调用，不能每条规则问一次。
     * 查询失败按「非系统应用」处理（fail-open，宁可多扫一次也不能静默不跳）。
     */
    private val systemAppCache = HashMap<String, Boolean>(64)

    private fun isSystemApp(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        systemAppCache[pkg]?.let { return it }
        val v = try {
            val ai = service.packageManager.getApplicationInfo(pkg, 0)
            (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0 ||
                (ai.flags and android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        } catch (_: Exception) {
            false
        }
        systemAppCache[pkg] = v
        return v
    }

    /** 系统设置类页面不参与学习 (点击是导航而非跳广告) */
    /**
     * 记录「当前目标应用」的包名。
     *
     * 2026-11-16 ColorOS 焦点 bug：通知栏没展开（shadeExpanded=false），
     * 但系统把活动窗口算给它（mCurrentFocus=NotificationShade），而且长时间不还。
     * 这时进来的窗口事件包名是 systemui —— 若让它覆盖 [lastForegroundPkg]，
     * 后面「按包名找目标应用的窗口」就找不到人了（这正是取窗口那层要的锚点）。
     *
     * 所以：systemui / 通知栏 / 桌面一律**不抢**目标包名，只更新 currentPkg/currentActivity。
     */
    private fun setLastForeground(p: String?) {
        if (p != null && (isSystemUiPkg(p) || isSystemWindow(p))) return
        lastForegroundPkg = p
    }

    private fun isSystemUiPkg(pkg: String): Boolean {
        // 通知栏 / 截屏浮窗 (ColorOS 是 com.oplus.screenshot) / 录屏 一律不参与学习
        if (isSystemUiOverlay(pkg)) return true
        if (pkg.startsWith("com.android.settings")) return true
        if (pkg.contains("battery")) return true
        if (pkg.contains("permission")) return true
        if (pkg.contains("systemui")) return true
        if (pkg.contains("launcher")) return true
        if (pkg.startsWith("com.android.systemui")) return true
        if (pkg.startsWith("com.oplus.battery")) return true
        return false
    }

    /**
     * 反无障碍点击的应用：跳过按钮挂在 onTouchEvent 上，ACTION_CLICK 返回 true 但界面不动，
     * 必须用真实触摸。来源是历次实测笔记（大麦/万达/腾讯视频/中国移动/迅雷旺脉）。
     * 不在这个名单里的应用，开屏「跳过」默认走 ACTION_CLICK（GKD 语义）。
     * 本旧链已停用；天猫、迅雷、彩云在原生宿主不叠加本名单或专属节点保护。
     */
    private val TOUCH_FIRST_PKGS = setOf(
        "com.tencent.qqlive",
        "com.greenpoint.android.mc10086.activity",
        XunleiSplashClick.PACKAGE,
        "com.douban.frodo",
        "com.alibaba.ailabs.tg"
    )

    private val imePackages = InputMethodPackages(
        clock = SystemClock::elapsedRealtime,
        readSelected = {
            val id = android.provider.Settings.Secure.getString(service.contentResolver,
                android.provider.Settings.Secure.DEFAULT_INPUT_METHOD)
            id?.let { android.content.ComponentName.unflattenFromString(it)?.packageName }
        },
    )

    /** 仅在引擎线程刷新；真实切换通知不触发窗口或规则扫描。 */
    internal fun refreshInputMethods(changed: Boolean = false) {
        if (changed) imePackages.invalidate()
        imePackages.refreshIfNeeded()
    }

    /** 主线程只查选中包缓存和事件元数据；不会读取窗口或节点。 */
    internal fun isKeyboardEvent(pkg: String?, recordCount: Int, action: Int, fullScreen: Boolean): Boolean =
        imePackages.isKeyboardEvent(pkg,
            if (GkdExecutionHost.READY_FOR_DEVICE) li.gkd.app.matching.input.currentTopActivity.appId else currentPkg,
            recordCount, action, fullScreen)

    internal fun isSelectedInputMethod(pkg: String?): Boolean = imePackages.containsCached(pkg)

    internal fun isKeyboardInput(pkg: String?): Boolean = pkg != currentPkg && isSelectedInputMethod(pkg)

    /**
     * 这个应用的开屏组本会话是否**真正命中过**。
     *
     * GKD `disableIfAppGroupMatch` 的准确语义是「应用自有开屏组**命中后**，全局/品牌
     * 兜底才让位」（见 accept() 里对全局组的同名字段判定），不是「应用存在开屏组就
     * 永远压制兜底」。
     *
     * 2026-11-19 v053 回归：这里曾实现成「存在即抑制」——微信有「开屏广告-微信小程序」
     * 订阅组，于是文字索引兜底（INDEX-SKIP）被一路挡死，而该组自身因小程序窗口
     * activity 抖动（LauncherUI ↔ AppBrandUI01）+ 「跳过」在独立上层窗口，几乎从未
     * 命中，结果小程序开屏广告彻底跳不掉（v024~v026 一直靠 INDEX-SKIP 跳）。
     *
     * 改成「命中过才抑制」后：
     *  - 微信小程序开屏组没命中 → 文字兜底正常运行 → 恢复跳过；
     *  - 有应用开屏组真实命中的场景 → 仍压制文字兜底，避免重复点。
     */
    private fun subSplashCovered(pkg: String): Boolean {
        val splashGroups = repo.gkdByApp[pkg]
            ?.filter { it.category == RuleCategory.SPLASH && it.valid && it.groupName.isNotEmpty() }
            ?.map { it.groupName }
            ?.toSet()
            ?: return false
        if (splashGroups.isEmpty()) return false
        return sessionMatchedGroups.any { it in splashGroups }
    }

    /** 系统窗口 (通知栏/桌面/系统弹窗) 上绝不点击 */
    private fun isSystemWindow(pkg: String): Boolean {
        // ColorOS 的截屏浮窗包名是 com.oplus.screenshot, 不属于 systemui, 单独靠下面几条会漏
        if (isSystemUiOverlay(pkg)) return true
        if (pkg.contains("systemui")) return true
        if (pkg.contains("launcher")) return true
        if (pkg.startsWith("com.android.systemui")) return true
        if (pkg == "android") return true
        if (pkg.startsWith("com.android.permissioncontroller")) return true
        if (pkg.startsWith("com.android.shell")) return true
        if (pkg.contains("inputmethod")) return true
        if (pkg.contains("keyboard")) return true
        return false
    }

    // ---------- 学习候选构建 ----------

    private fun buildCandidate(
        pkg: String,
        info: android.view.accessibility.AccessibilityNodeInfo,
        skipType: String = "splash"
    ): LearnCandidate? {
        return try {
            val rect = Rect()
            info.getBoundsInScreen(rect)
            var text = info.text?.toString()
            var viewId = info.viewIdResourceName
            var vid = viewId?.substringAfterLast('/')
            val desc = info.contentDescription?.toString()
            val className = info.className?.toString()
            val parent = info.parent
            val parentViewId = parent?.viewIdResourceName
            val parentVid = parentViewId?.substringAfterLast('/')
            val index = parent?.let { p -> (0 until p.childCount).firstOrNull { p.getChild(it) == info } } ?: 0
            if (rect.width() <= 0 || rect.height() <= 0) return null
            /*
             * 容器不能当按钮学。
             *
             * 学到的规则是「点这个节点」, 一个铺满屏幕的容器被学下来, 之后就是
             * **在屏幕中心盲点** —— 用户看到的是「跳过按钮跑到别处去了」。
             * 实测酷安就学到过一条 [vid="root_view"]: 点的是全屏根容器的中心。
             */
            val area = rect.width().toLong() * rect.height().toLong()
            if (screenW > 0 && screenH > 0 && area >= sceneW.toLong() * sceneH * 60 / 100) {
                RunLog.i("LEARN skip 目标占屏 ${area * 100 / (sceneW.toLong() * sceneH)}%, 是容器不是按钮")
                return null
            }
            // 通用容器 ID 同样没有意义 (root_view / content / decor_content …)
            val genericVid = vid?.lowercase()
            if (genericVid != null && GENERIC_CONTAINER_IDS.any { genericVid == it || genericVid.endsWith("_$it") }) {
                RunLog.i("LEARN skip 控件 ID 太泛: $vid")
                return null
            }
            // 命中的常是容器节点: 向下找带文案/ID 的子节点, 才能生成可复用的规则
            if (text.isNullOrEmpty() && vid == null) {
                val child = findMeaningfulChild(info, 0)
                if (child != null) {
                    text = child.text?.toString()
                    if (child.viewIdResourceName != null) {
                        viewId = child.viewIdResourceName
                        vid = viewId?.substringAfterLast('/')
                    }
                }
            }
            // 随机文案探测: 含中日韩汉字视为稳定文案
            val stable = text != null && text.length in 2..14 &&
                text.any { it.code in 0x4E00..0x9FFF || it.code in 0x3040..0x30FF }
            /*
             * 混淆过的资源 ID 不能当控件 ID 用。
             *
             * 小红书这类应用把资源名编译成了 `0_resource_name_obfuscated` —— 全 App 几百个
             * 控件共用这一个名字。拿它写规则，等于「页面上随便哪个节点都算命中」。
             * 录制模式实测的第一批候选就是这么来的，两条全都长这样。
             *
             * 这类 id 一律降级：有稳定文案就用文案，没有就退到区域位置。
             */
            val obfuscatedVid = vid != null && (
                vid.contains("0_resource_name") ||
                    vid.length <= 2 ||
                    vid.all { it.isDigit() }
                )
            val usableVid = if (obfuscatedVid) null else vid
            val strategy = when {
                usableVid != null -> LearnStrategy.VIEW_ID
                stable -> LearnStrategy.TEXT
                else -> LearnStrategy.REGION
            }
            LearnCandidate(
                pkg = pkg,
                appName = AppNames.get(service, pkg),
                activity = if (GkdExecutionHost.READY_FOR_DEVICE) gkdHost.captureActivity(pkg, info.windowId)
                    else currentActivity.takeIf { currentActivityPkg == pkg },
                text = text?.ifEmpty { null },
                viewId = viewId?.ifEmpty { null },
                vid = usableVid?.ifEmpty { null },
                desc = desc?.ifEmpty { null },
                className = className?.ifEmpty { null },
                bounds = intArrayOf(rect.left, rect.top, rect.right, rect.bottom),
                parentViewId = parentVid?.ifEmpty { null } ?: parentViewId?.ifEmpty { null },
                index = index,
                time = System.currentTimeMillis(),
                strategy = strategy,
                skipType = skipType
            )
        } catch (_: Exception) {
            null
        }
    }

    /** 在点击节点的子树中寻找有文案或控件 ID 的后代 (最多 3 层) */
    private fun findMeaningfulChild(
        info: android.view.accessibility.AccessibilityNodeInfo,
        depth: Int
    ): android.view.accessibility.AccessibilityNodeInfo? {
        if (depth > 3) return null
        val count = try { info.childCount } catch (_: Exception) { 0 }
        for (i in 0 until count) {
            val child = try { info.getChild(i) } catch (_: Exception) { null } ?: continue
            val t = try { child.text?.toString() } catch (_: Exception) { null }
            if (!t.isNullOrEmpty()) return child
            val vid = try { child.viewIdResourceName } catch (_: Exception) { null }
            if (vid != null) return child
            val deeper = findMeaningfulChild(child, depth + 1)
            if (deeper != null) return deeper
        }
        return null
    }

    /** 录制链的步骤号 -> 规则 key（订阅里的 GKD key 都是小整数，撞不上） */
    private fun chainKeyOf(batch: Long, step: Int): Int = ("$batch#$step").hashCode()

    /** 候选 -> 规则 */
    fun candidateToRule(c: LearnCandidate, idx: Int): Rule {
        val (sel, _, note) = when (c.strategy) {
            LearnStrategy.TEXT -> Triple("[text=\"${esc(c.text ?: "")}\"]", ActionKind.CLICK, "文案精确")
            LearnStrategy.TEXT_CONTAINS -> Triple("[text*=\"${esc(c.text ?: "")}\"]", ActionKind.CLICK, "文案模糊")
            LearnStrategy.VIEW_ID -> Triple(
                if (c.vid != null) "[vid=\"${esc(c.vid)}\"]" else "[id*=\"${esc(c.viewId ?: "")}\"]",
                ActionKind.CLICK, "控件ID"
            )
            /*
             * 2026-11-11：不再按「区域位置」记坐标。
             * 自绘按钮树里没有文案 / 稳定 ID 时，退而用控件类型做选择器，
             * 动作改成普通 CLICK（点命中节点本身），仍是一条标准 GKD 规则。
             */
            LearnStrategy.REGION -> Triple(
                "[name=\"${esc(c.className ?: "android.view.View")}\"]",
                ActionKind.CLICK, "控件类型"
            )
            LearnStrategy.STRUCTURE -> Triple(
                buildString {
                    if (c.parentViewId != null) append("[vid=\"${esc(c.parentViewId)}\"] > ")
                    append("[name=\"${esc(c.className ?: "android.view.View")}\"]")
                },
                ActionKind.CLICK, "结构位置"
            )
            LearnStrategy.AUTO -> Triple("[text*=\"${esc(c.text ?: "")}\"]", ActionKind.CLICK, "自动")
        }
        /*
         * 最终动作：用户选的那个说了算。
         * 选了「返回」时直接返回 —— 这条规则不需要点任何节点，选择器只当触发条件用。
         * 2026-11-11 起不再有「区域位置 → 坐标手势」这条例外。
         */
        val kind = when {
            c.actionKind == ActionKind.BACK -> ActionKind.BACK
            else -> c.actionKind
        }
        /*
         * 录制链：同一轮录制的候选按 step 串成有序规则。
         * 第 2 步的 preKeys 指向第 1 步的 key，引擎只在第 1 步真的成功过之后才放它进执行。
         */
        val chainKey = if (c.step > 0) chainKeyOf(c.batch, c.step) else null
        val pre = if (c.step > 1) listOf(chainKeyOf(c.batch, c.step - 1)) else emptyList()
        /*
         * 2026-11-11 取消落点记忆：录制产物不再带 coordPoint / gestureBounds。
         *
         * 旧版把点击位置换算成全屏相对坐标，选择器命中不了时按那个点补一下。
         * 现在学习产物就是一条标准 GKD 格式规则（matches + activityIds + preKeys/key），
         * 与订阅规则同构；链上每一步都要求自己的选择器命中，不再按坐标兜底。
         */
        val rule = Rule(
            id = "learned:${c.pkg}:${c.time}",
            source = RuleSource.LEARNED,
            /*
             * 分类必须跟着跳过类型走，不能一律记成 SPLASH。
             *
             * 这曾经是个真 bug：录制模式下录到的候选 skipType 是 full_ad（弹窗类），
             * 但 category 被写死成 SPLASH —— 而 SPLASH 类规则只在启动窗口内评估，
             * 于是在信息流里录的规则永远不触发，用户只看到「记住了但没效果」。
             *
             * 映射规则与手动添加表单保持一致：
             *   开屏 -> SPLASH；局部 / 分段 / 功能 / 其他 -> INAPP；其余（弹窗类）-> POPUP。
             */
            category = when (SkipType.normalize(c.skipType)) {
                SkipType.SPLASH.key -> RuleCategory.SPLASH
                SkipType.LOCAL_AD.key, SkipType.SEGMENT_AD.key,
                SkipType.FEATURE.key, SkipType.OTHER.key -> RuleCategory.INAPP
                else -> RuleCategory.POPUP
            },
            pkg = c.pkg,
            matchSelector = sel,
            actionKind = kind,
            key = chainKey,
            preKeys = pre,
            clickTimes = 1,
            skipType = if (c.skipType.isEmpty()) SkipType.SPLASH.key else SkipType.normalize(c.skipType),
            appName = c.appName,
            note = if (c.step > 0) "$note · 第${c.step}步" else note
        )
        rule.compile()
        return rule
    }

    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
}

/** 应用名缓存 */
object AppNames {
    private val cache = HashMap<String, String>()
    fun get(context: android.content.Context, pkg: String): String {
        synchronized(cache) {
            cache[pkg]?.let { return it }
            val name = try {
                val pm = context.packageManager
                val ai = pm.getApplicationInfo(pkg, 0)
                pm.getApplicationLabel(ai).toString()
            } catch (_: Exception) { pkg }
            cache[pkg] = name
            return name
        }
    }
}
