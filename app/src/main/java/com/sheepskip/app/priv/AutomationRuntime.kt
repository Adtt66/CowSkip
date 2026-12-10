package com.sheepskip.app.priv

import android.accessibilityservice.AccessibilityService
import android.content.*
import android.content.pm.PackageManager
import android.os.*
import android.provider.Settings as AndroidSettings
import android.view.accessibility.AccessibilityEvent
import com.sheepskip.app.*
import com.sheepskip.app.data.*
import com.sheepskip.app.engine.*
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import priv.kit.core.Privilege as BinderPrivilege

/** One event-driven UiAutomation owner. No heartbeat, periodic discovery, or periodic tree reads. */
object AutomationRuntime {
    data class Status(val connected: Boolean = false, val matching: Boolean = false,
        val busy: Boolean = false, val message: String = "未启动")
    val status = MutableStateFlow(Status())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val lock = Mutex()
    private val generation = AtomicLong()
    private var app: Context? = null
    @Volatile private var session: Session? = null
    @Volatile var selected = false
        private set
    val active: Boolean get() = session?.effective == true && status.value.connected
    internal fun contextForScreen(): Context? = session?.takeIf { it.effective }?.context

    fun initialize(context: Context) {
        if (app != null) return
        app = context.applicationContext
        selected = isSelected(context)
        if (Build.VERSION.SDK_INT < 26) return
        scope.launch {
            AutomationConnection.enableHiddenApiAccess()
            BinderPrivilege.serverState.collect { info ->
                val current = session
                if (current != null && info?.lifecycleBinder !== current.connection.server.lifecycleBinder) {
                    writeIntent(context, true, false)
                    stop("特权连接已断开；请重新启动", keepSelected = true) {
                        KeepAliveRuntime.syncGuard()
                        KeepAliveService.sync(context, false)
                    }
                    return@collect
                }
                if (info != null && selected && desired(context) && !active && !status.value.busy)
                    start(context, explicit = false)
            }
        }
        scope.launch { runCatching {
            AutomationConnection.enableHiddenApiAccess()
            BinderPrivilege.connectReadyServer()
        } }
    }

    fun isSelected(context: Context): Boolean = context.getSharedPreferences("sheepskip_settings", Context.MODE_PRIVATE)
        .getBoolean("automation_mode", false)
    private fun desired(context: Context): Boolean = context.getSharedPreferences("sheepskip_settings", Context.MODE_PRIVATE)
        .getBoolean("automation_desired", false)
    private fun writeIntent(context: Context, mode: Boolean, enabled: Boolean) {
        context.getSharedPreferences("sheepskip_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("automation_mode", mode).putBoolean("automation_desired", enabled).commit()
        selected = mode
    }

    private fun selectAutomationChannel(context: Context, explicit: Boolean): Privilege.Channel {
        if (AdbConnectionClient.isConnected()) return Privilege.Channel.ADB
        if (Privilege.shizukuReady()) return Privilege.Channel.SHIZUKU
        val prefs = context.getSharedPreferences("priv_auto_grant", Context.MODE_PRIVATE)
        if (!explicit) return if (prefs.getBoolean("root_authorized", false)) Privilege.Channel.ROOT else Privilege.Channel.NONE
        // Only an explicit start may request root. An external grant need not have a local marker.
        val result = Privilege.exec(context, Privilege.Channel.ROOT, "id", 8_000L)
        val granted = result.ok && Regex("(?:^|\\s)uid=0(?:\\D|$)").containsMatchIn(result.output)
        KeepAliveDiagnostics.record(context, "automation_root_probe", "explicit_start",
            "granted=$granted,exit=${result.exitCode}")
        if (!granted) return Privilege.Channel.NONE
        check(prefs.edit().putBoolean("root_authorized", true).commit()) { "Root 已可用，但授权状态保存失败" }
        return Privilege.Channel.ROOT
    }

    fun start(contextArg: Context, explicit: Boolean = true, done: (Boolean) -> Unit = {}) {
        val context = contextArg.applicationContext
        initialize(context)
        if (Build.VERSION.SDK_INT < 26) { status.value = Status(message = "自动化需要 Android 8 或更高版本"); done(false); return }
        val ticket = generation.get()
        scope.launch {
            val ok = lock.withLock {
                if (ticket != generation.get()) return@withLock false
                if (active) return@withLock true
                PureCompanionController.onForegroundChanged(context, null)
                if (!explicit && (!selected || !desired(context))) return@withLock false
                status.value = Status(busy = true, message = "正在连接特权自动化")
                var candidate: Session? = null
                try {
                    AutomationConnection.enableHiddenApiAccess()
                    runCatching { BinderPrivilege.connectReadyServer() }
                    val server = runCatching { BinderPrivilege.getServerInfo() }.getOrNull() ?: run {
                        val channel = selectAutomationChannel(context, explicit)
                        check(channel != Privilege.Channel.NONE) { "没有可用特权通道；请连接 ADB、Shizuku，或允许 Root 授权" }
                        KeepAliveDiagnostics.record(context, "automation_start", "channel_${channel.name.lowercase()}", "starting")
                        val result = Privilege.exec(context, channel, BinderPrivilege.nativeStarterCommand, 15_000L)
                        check(result.ok) { result.error ?: result.output.ifBlank { "特权 Binder 服务启动失败" } }
                        withTimeout(8_000L) {
                            BinderPrivilege.serverState.first { it != null }!!
                        }
                    }
                    check(ticket == generation.get()) { "启动已取消" }
                    check(BinderPrivilege.checkServerPermission("android.permission.RETRIEVE_WINDOW_CONTENT") == PackageManager.PERMISSION_GRANTED) {
                        "特权服务缺少读取界面权限"
                    }
                    check(BinderPrivilege.checkServerPermission("android.permission.INJECT_EVENTS") == PackageManager.PERMISSION_GRANTED) {
                        "特权服务缺少输入权限，请检查系统调试安全设置"
                    }
                    check(!AutomationConnection.isOccupied()) { "系统自动化通道已被其他应用占用，请先停止对方的自动化" }
                    val repo = (context as SkipApp).repo
                    if (!repo.loaded) repo.loadBlocking()
                    val runtimeSettings = Settings(context)
                    repo.userDisabled = { pkg, ruleId -> runtimeSettings.isRuleDisabled(pkg, ruleId) }
                    candidate = Session(context, AutomationConnection(context, server), repo)
                    candidate.connection.connect(candidate::event)
                    check(ticket == generation.get()) { "启动已取消" }
                    // Persist user intent before disabling our ordinary service; its recovery lanes must stand down.
                    writeIntent(context, true, true)
                    A11yRestore.recordExplicitEnable(context, true)
                    Settings(context).silentMode = false
                    // A raw Binder callback does not give an app foreground priority on Android 15+.
                    KeepAliveService.restoreConfigured(context)
                    withTimeout(5_000L) {
                        kotlinx.coroutines.suspendCancellableCoroutine<Unit> { continuation ->
                            if (KeepAliveService.running) continuation.resumeWith(Result.success(Unit))
                            else KeepAliveService.whenReady(continuation)
                        }
                    }
                    val previous = withContext(Dispatchers.Main) { SkipService.instance?.suspendForAutomation() }
                    withTimeout(5_000L) { previous?.awaitNativeStopped() }
                    PrivilegedKeepAlive.stop()
                    check(ticket == generation.get()) { "启动已取消" }
                    session = candidate
                    RunLog.setEnabled(runtimeSettings.runLogEnabled)
                    candidate.begin()
                    check(ticket == generation.get()) { "启动已取消" }
                    status.value = Status(connected = true, matching = candidate.canMatch(), message = "自动化已连接")
                    AppState.serviceRunning.value = true
                    AppState.ruleHits.value = candidate.store.loadRuleHits()
                    AppState.records.value = candidate.store.loadRecords()
                    AppState.ruleCount.value = repo.effectiveCount(true, true, true, true, repo.localLearned(), repo.localUser())
                    AppState.coveredApps.value = repo.coveredApps(repo.localLearned(), repo.localUser())
                    KeepAliveRuntime.syncGuard()
                    KeepAliveService.restoreConfigured(context)
                    PureCompanionController.reconcileNow(context)
                    true
                } catch (error: Exception) {
                    candidate?.close()
                    session = null
                    withContext(NonCancellable) { PureCompanionController.reconcileNow(context) }
                    status.value = Status(message = error.message ?: error.javaClass.simpleName)
                    RunLog.w("AUTOMATION start: ${error.javaClass.simpleName}: ${error.message}")
                    KeepAliveDiagnostics.record(context, "automation_start_failed", error.javaClass.simpleName,
                        (error.message ?: "unknown").take(240))
                    if (ticket == generation.get() && selected) {
                        writeIntent(context, true, false)
                        runtimeStopAfterFailure(context)
                    }
                    if (explicit && !selected) A11yRestore.restoreAsync(context)
                    false
                }
            }
            main.post { done(ok) }
        }
    }

    private fun runtimeStopAfterFailure(context: Context) {
        Settings(context).silentMode = true
        A11yRestore.recordExplicitDisable(context, true)
        KeepAliveRuntime.syncGuard()
        KeepAliveService.sync(context, false)
    }

    fun stop(message: String = "已停用", keepSelected: Boolean = true, done: () -> Unit = {}) {
        val ticket = generation.incrementAndGet()
        val context = app ?: return done()
        // Invalidate action guards synchronously, before waiting for the serialized close.
        val old = session
        old?.effective = false
        scope.launch {
            lock.withLock {
                if (generation.get() != ticket) return@withLock
                val current = session
                session = null
                PureCompanionController.onForegroundChanged(context, null)
                PureCompanionController.reconcileNow(context)
                current?.close()
                current?.host?.awaitClosed()
                if (!keepSelected) writeIntent(context, false, false)
                status.value = Status(message = message)
                AppState.serviceRunning.value = !selected && SkipService.instance != null
            }
            main.post { done() }
        }
    }

    fun disableByUser(context: Context, done: (Boolean) -> Unit = {}) {
        session?.effective = false
        writeIntent(context, true, false)
        Settings(context).silentMode = true
        A11yRestore.recordExplicitDisable(context, true)
        stop(done = { KeepAliveRuntime.syncGuard(); KeepAliveService.sync(context, false); done(true) })
    }

    fun useAccessibility(context: Context, done: (Boolean) -> Unit = {}) {
        stop("已切换到无障碍", keepSelected = false) {
            KeepAliveService.restoreConfigured(context)
            A11yRestore.enableByUserAsync(context, done)
        }
    }

    fun checkEvent(context: Context, reason: String) {
        if (!isSelected(context)) return
        initialize(context)
        if (!desired(context) || A11yRestore.isExplicitOff(context)) return
        if (reason == "screen_on" || reason == "user_present") session?.screenChanged(reason == "screen_on")
        if (!active && !status.value.busy && (reason == "app_start" || reason == "channel_connected" ||
                reason == "activity_resume" || reason == "foreground_service" || reason == "guard_restart"))
            start(context, explicit = false)
    }

    fun reloadCurrentRules() {
        if (selected) reloadRules() else SkipService.instance?.reloadRules()
    }

    fun reloadRules() {
        session?.let { current -> scope.launch {
            current.repo.reloadLocal()
            if (session === current) current.host.rulesChanged()
        } }
    }

    private class Session(contextArg: Context, connectionArg: AutomationConnection, repoArg: RuleRepository) : AutoCloseable {
        val context: Context = contextArg
        val connection: AutomationConnection = connectionArg
        val repo: RuleRepository = repoArg
        val settings = Settings(context)
        val store = Store(context)
        @Volatile var effective = true
        @Volatile private var interactive = false
        @Volatile private var quiet = true
        @Volatile private var maskReady = false
        @Volatile private var screenResetPending = false
        @Volatile private var launch: Pair<String, Int>? = null
        private var paymentOwner: String? = null
        private var paymentWindow = -1
        @Volatile private var selectedIme = ""
        private var receiverRegistered = false
        private val events = HandlerThread("sheep-automation-ingress").apply { start() }
        private val handler = Handler(events.looper)
        private val companionRevision = AtomicLong()
        private val companionForegroundCheck = Runnable {
            val revision = companionRevision.get()
            if (effective && session === this && interactive) {
                val top = runCatching { connection.topComponent() }.getOrNull()
                synchronized(companionRevision) {
                    if (revision == companionRevision.get() && effective && session === this && interactive)
                        PureCompanionController.onForegroundChanged(context, top?.packageName)
                }
            }
        }
        private val recorder = RuleActionRecorder(context, settings, store) { text, _ -> main.post {
            if (effective) android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()
        } }
        private val activities = hashMapOf<Pair<String, String>, Boolean>()
        private val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_INPUT_METHOD_CHANGED) handler.post { readIme() }
                else screenChanged(intent.action == Intent.ACTION_SCREEN_ON)
            }
        }
        private val actions = AutomationActions(
            tap = { x, y, duration -> input { connection.tap(x, y, duration) } },
            swipe = { x1, y1, x2, y2, duration -> input { connection.swipe(x1, y1, x2, y2, duration) } },
            back = { input { connection.back() } })
        val host = GkdExecutionHost(context, settings, repo,
            allowed = ::canMatch, selectedInputMethod = { selectedIme },
            actionAllowed = { rule, node ->
                canMatch() && (!SkipService.isFinancialHost(node.packageName?.toString()) ||
                    rule.category == RuleCategory.SPLASH && launch == (node.packageName?.toString() to node.windowId))
            }, completed = { rule, top, result, route, recordSession ->
                if (result.result && result.action != "none") {
                    val record = SkipRecord(pkg = top.appId, appName = AppNames.get(context, top.appId),
                        appVersion = AppVersions.of(context, top.appId), time = System.currentTimeMillis(),
                        category = when (rule.category) { RuleCategory.SPLASH -> "splash"; RuleCategory.POPUP -> "popup"; else -> "inapp" },
                        matchDesc = route, ruleId = rule.id, groupName = rule.groupName, source = "rule",
                        skipType = if (rule.isUnifiedGlobalSplash) Settings.GLOBAL_SPLASH_TYPE else rule.skipType,
                        splashSession = if (rule.category == RuleCategory.SPLASH) recordSession else "")
                    handler.post { recorder.hit(record)
                        if (ActionFeedbackPolicy.isRecordable(rule)) recorder.skip(record,
                            ActionFeedbackPolicy.shouldPrompt(rule.category, rule.skipType)) }
                }
            }, readRoot = { if (canMatch()) connection.automation.rootInActiveWindow else null },
            readWindows = { if (canMatch()) connection.automation.windows else emptyList() }, actionContext = actions)
        private val queue = GkdServiceEventQueue<AccessibilityEvent>(64, {
            li.gkd.app.matching.input.MatchEventKey(
                if (it.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) li.gkd.app.matching.input.MatchEventKind.Content
                else li.gkd.app.matching.input.MatchEventKind.WindowState, it.packageName?.toString().orEmpty(), it.className?.toString().orEmpty())
        }, { @Suppress("DEPRECATION") it.recycle() }, post = { handler.post(it) }, consume = { event, current ->
            if (current() && effective && interactive && !settings.silentMode) {
                val pkg = event.packageName?.toString()
                val cls = event.className?.toString()
                if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != selectedIme) {
                    val page = SkipService.paymentPage(pkg, cls, context.packageName)
                    val protect = SkipService.keepPaymentProtection(page, paymentOwner, paymentWindow, pkg, cls,
                        event.windowId, event.isFullScreen, quiet)
                    launch = if (!protect && page == SkipService.PaymentPage.LAUNCH && pkg != null && event.windowId >= 0)
                        pkg to event.windowId else null
                    if (page == SkipService.PaymentPage.SENSITIVE) { paymentOwner = pkg; paymentWindow = event.windowId }
                    else if (!protect) { paymentOwner = null; paymentWindow = -1 }
                    val changed = quiet != protect
                    quiet = protect
                    if (protect) host.pause()
                    if (changed || protect) {
                        updateMask()
                        if (session === this) status.value = Status(true, canMatch(),
                            message = if (protect) "支付保护中" else "自动化已连接")
                    }
                }
                if (canMatch()) host.event(event, cls?.takeIf { pkg != null && isActivity(pkg, it) })
            }
        }, onFailure = { RunLog.w("AUTOMATION ingress: ${it.message}") })

        fun canMatch() = effective && session === this && interactive && maskReady && !quiet && !settings.silentMode
        private suspend fun input(block: suspend () -> Unit): Boolean {
            checkGkdActionGuard()
            if (!canMatch()) return false
            return try { withContext(NonCancellable) {
                checkGkdActionGuard()
                if (!canMatch()) throw CancellationException("automation_owner_changed")
                block()
            }; true }
            catch (error: Exception) {
                if (error is CancellationException) throw error
                RunLog.w("AUTOMATION input failed: ${error.javaClass.simpleName}")
                false
            }
        }
        private fun readIme() {
            selectedIme = ComponentName.unflattenFromString(AndroidSettings.Secure.getString(context.contentResolver,
                AndroidSettings.Secure.DEFAULT_INPUT_METHOD).orEmpty())?.packageName.orEmpty()
        }
        private fun isActivity(pkg: String, cls: String) = activities.getOrPut(pkg to cls) {
            runCatching { context.packageManager.getActivityInfo(ComponentName(pkg, cls), 0); true }.getOrDefault(false)
        }
        fun begin() {
            readIme()
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT); addAction(Intent.ACTION_INPUT_METHOD_CHANGED)
            }
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else context.registerReceiver(receiver, filter)
            receiverRegistered = true
            screenChanged(false)
            // A one-shot task metadata read may release ordinary pages; unknown/payment pages stay blocked.
        }
        fun screenChanged(realScreenOn: Boolean) {
            if (realScreenOn && !interactive) screenResetPending = true
            val on = context.getSystemService(PowerManager::class.java).isInteractive &&
                !context.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
            val wasInteractive = interactive
            interactive = on
            if (!on) {
                synchronized(companionRevision) {
                    companionRevision.incrementAndGet()
                    PureCompanionController.onForegroundChanged(context, null)
                }
                handler.removeCallbacks(companionForegroundCheck)
                launch = null; quiet = true; host.pause(); queue.invalidate()
            }
            handler.post {
                if (!effective) return@post
                if (on && !wasInteractive) {
                    val revision = companionRevision.get()
                    val top = runCatching { connection.topComponent() }.getOrNull()
                    synchronized(companionRevision) {
                        if (revision == companionRevision.get() && effective && session === this && interactive)
                            PureCompanionController.onForegroundChanged(context, top?.packageName)
                    }
                    // Unknown/task-mismatched content remains blocked; the native host still confirms the real root/window.
                    if (top != null && SkipService.paymentPage(top.packageName, top.className, context.packageName) == SkipService.PaymentPage.ORDINARY)
                        quiet = false
                }
                updateMask()
                if (on && screenResetPending) {
                    screenResetPending = false
                    host.screenOn()
                } else if (canMatch() && !wasInteractive) host.resume()
                if (session === this) status.value = Status(true, canMatch(), message = if (on) "自动化已连接" else "息屏待机")
            }
        }
        private fun updateMask() {
            val mask = when {
                !interactive || !effective -> 0
                quiet -> AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                else -> AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOWS_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            }
            maskReady = false
            runCatching { connection.setEventMask(mask); maskReady = true }.onFailure {
                effective = false
                stop("自动化连接已失效：${it.message}")
            }
        }
        @Suppress("DEPRECATION") fun event(event: AccessibilityEvent) {
            if (!effective || !interactive || settings.silentMode) return
            if ((event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) &&
                event.packageName?.toString() != selectedIme) {
                synchronized(companionRevision) {
                    companionRevision.incrementAndGet()
                    PureCompanionController.pauseIfSelected(context, event.packageName?.toString())
                }
                handler.removeCallbacks(companionForegroundCheck)
                handler.post(companionForegroundCheck)
            }
            // Close the physical-action gate on reception, before a queued query can dispatch.
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && event.packageName?.toString() != selectedIme) {
                val page = SkipService.paymentPage(event.packageName?.toString(), event.className?.toString(), context.packageName)
                if (page == SkipService.PaymentPage.SENSITIVE || page == SkipService.PaymentPage.UNKNOWN_FINANCIAL) {
                    quiet = true
                    launch = null
                    host.pause()
                }
            }
            queue.offer(accept = { effective && interactive }) { AccessibilityEvent.obtain(event) }
        }
        override fun close() {
            effective = false
            queue.close()
            host.close()
            if (receiverRegistered) runCatching { context.unregisterReceiver(receiver) }
            connection.close()
            // Drain accepted physical-result records before quitting; do not lose a completed action on mode handoff.
            events.quitSafely()
        }
    }
}
