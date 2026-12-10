package com.sheepskip.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.data.AppIconCache
import com.sheepskip.app.data.AppState
import com.sheepskip.app.data.Settings
import com.sheepskip.app.data.Store
import com.sheepskip.app.engine.Rule
import com.sheepskip.app.engine.RuleCategory
import com.sheepskip.app.engine.RuleRepository
import com.sheepskip.app.engine.RuleSource
import com.sheepskip.app.engine.ActionKind
import com.sheepskip.app.ui.LsAlertDialog
import com.sheepskip.app.ui.FloatingNavBar
import com.sheepskip.app.ui.LSGradientBackdrop
import com.sheepskip.app.ui.LocalHazeState
import com.sheepskip.app.ui.NavTab
import androidx.compose.runtime.CompositionLocalProvider
import dev.chrisbanes.haze.rememberHazeState
import com.sheepskip.app.ui.pages.AboutPage
import com.sheepskip.app.ui.pages.AppDetailPage
import com.sheepskip.app.ui.pages.AppEntry
import com.sheepskip.app.ui.pages.AppsListHolder
import com.sheepskip.app.ui.pages.AppsPage
import com.sheepskip.app.ui.pages.appListStamp
import com.sheepskip.app.ui.pages.buildAppEntries
import com.sheepskip.app.ui.pages.scanAppBases
import com.sheepskip.app.ui.pages.toAppEntries
import com.sheepskip.app.ui.pages.HomePage
import com.sheepskip.app.ui.pages.RecordsPage
import com.sheepskip.app.ui.pages.RulesPage
import com.sheepskip.app.ui.pages.SplashLabelsPage
import com.sheepskip.app.ui.pages.AiRuleAssistantPage
import com.sheepskip.app.ui.pages.ReleaseNotesPage
import com.sheepskip.app.ui.theme.SheepSkipTheme
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.hazeBlur
import androidx.compose.ui.graphics.Brush
import dev.chrisbanes.haze.hazeSource
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.foundation.shape.RoundedCornerShape

private val keepAliveDispatcher = Dispatchers.IO.limitedParallelism(1)

class MainActivity : ComponentActivity() {
    private fun syncKeepAlive() {
        val context = applicationContext
        // Re-read the preference on the serial worker so an older resume cannot win over a toggle.
        lifecycleScope.launch(keepAliveDispatcher) {
            val enabled = context.getSharedPreferences("sheepskip_settings", MODE_PRIVATE)
                .getBoolean("foreground_service", false)
            KeepAliveService.sync(context, enabled)
        }
    }

    private fun setKeepAliveEnabled(settings: Settings, enabled: Boolean) {
        settings.foregroundService = enabled
        syncKeepAlive()
        if (enabled && android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1002)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        readDirectMarkDestination(intent)
        enableEdgeToEdge()
        setContent {
            SheepSkipTheme {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
                    contentAlignment = Alignment.Center) {
                    Text("正在准备本地设置…", color = MaterialTheme.colorScheme.onBackground)
                }
            }
        }
        lifecycleScope.launch {
            val settings = try {
                (application as SkipApp).settingsReady.await()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                setContent {
                    SheepSkipTheme {
                        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
                            .padding(24.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center) {
                            Text("本地设置读取失败，请退出后重新打开。", color = MaterialTheme.colorScheme.onBackground)
                            TextButton(onClick = { finish() }) { Text("退出") }
                        }
                    }
                }
                return@launch
            }
            showMainContent(settings)
        }
    }

    private fun showMainContent(settings: Settings) {
        applyWindowBackground(settings)
        val store = Store(applicationContext)
        val repo = (application as SkipApp).repo
        /*
         * 应用列表预热 —— 放在 onCreate，不放在组合里的 LaunchedEffect。
         *
         * `LaunchedEffect(Unit)` 要等组合完成之后再排一次主线程调度才会执行；
         * 而启动那两三秒主线程正忙着组合、布局、把规则回填进界面，实测被推迟到
         * 进程起来 3 秒后才开始扫应用 —— 于是「先给名字」这一步也跟着晚了。
         * 这里直接从 onCreate 起协程，只做查询、不碰 UI，能早两秒多拿到结果。
         *
         * 扫到的数据写进进程级单例 [AppsListHolder]，列表页切过去直接命中。
         */
        lifecycleScope.launch {
            kotlinx.coroutines.delay(80)
            withContext(Dispatchers.IO) {
                if (AppsListHolder.base.isNotEmpty()) return@withContext
                AppsListHolder.scanning = true
                try {
                    val base = scanAppBases(applicationContext) { quick ->
                        /*
                         * 扫描过程中的中间结果：可能是「上回的缓存」（已带图标），
                         * 也可能是「只有名字」（缓存作废、正在重扫）。
                         * 两种都先把列表撑起来 —— 用户切过去立刻能看见、能滑、能搜。
                         * 回调在 IO 线程，这里只写状态，不碰 UI。
                         */
                        if (AppsListHolder.data.isEmpty()) {
                            AppsListHolder.base = quick
                            AppsListHolder.data = toAppEntries(quick, settings, repo)
                            AppsListHolder.stamp = appListStamp()
                        }
                    }
                    AppsListHolder.base = base
                    /*
                     * 这里就算规则还没加载好也先跑一遍：算出来的 types 可能是空的，
                     * 但「名字 + 图标」已经能上屏了。空角标比空列表好得多 ——
                     * 用户至少能立刻看到自己装了什么、能开始滑。
                     */
                    val (stamp, list) = buildAppEntries(applicationContext, settings, repo, base)
                    AppsListHolder.data = list
                    AppsListHolder.stamp = stamp
                    /*
                     * 把全部图标预热进内存 LRU（详见 AppIconCache.prewarmAll）。
                     *
                     * 这是「首次快速滑动发涩」的根治点：内存缓存原本只有 96 项 < 164 个应用，
                     * 冷启动后第一次 fling 会边滑边淘汰、每行进场都起一个协程读磁盘 + 建 Bitmap，
                     * 主线程跟不上（实测 90 分位 32ms / 33 次丢 vsync）。这里在后台把图标一次性
                     * 读满，用户进应用页时 `getCached` 全命中，首次滑动就和缓存热了一样顺。
                     *
                     * 时机：列表数据刚上屏、用户此刻多半还在首页，预热不挡首帧；
                     * 只读已编码字节、不调 getApplicationIcon，全程 IO 线程。
                     */
                    AppIconCache.prewarmAll(applicationContext)
                } finally {
                    AppsListHolder.scanning = false
                }
            }
        }
        setContent {
            /*
             * 主题切换实时生效的修复（2026-11-20 用户反馈「点外观不能实时切换」）。
             *
             * 原来这里直接 `SheepSkipTheme(themeMode = settings.themeMode)`：
             * themeMode 是普通 getter（SharedPreferences 读），Compose 无法感知它变了，
             * 所以切换后主题不动，要等下一次无关重组才刷新。
             *
             * 修法：在组合里先读一次 `settings.revision.intValue`（MutableIntState）。
             * Settings 的所有 setter 都会 bump revision（见 Settings.kt 顶部注释），
             * 这一读就在「主题所在的重组作用域」建立了订阅 ——
             * settings.themeMode = "dark" 写入 → revision +1 → 这里重组 → 主题立即切换。
             */
            settings.revision.intValue
            SheepSkipTheme(themeMode = settings.themeMode) {
                MainScreen(settings, store, repo) { enabled -> setKeepAliveEnabled(settings, enabled) }
            }
        }
    }

    override fun onPause() {
        (application as? SkipApp)?.uiForeground = false
        /*
         * 这里原来会调 setSelfExcluded(false)，把监听范围从「除自己外全部应用」
         * 改回「全部」。**2026-11-17 删除**，理由是和 GKD 对齐：
         *
         * 写一次 `serviceInfo.packageNames` 就是一次跨进程调用进 system_server，
         * 它要在自己的锁里重建监听集合、重算事件投递，慢的时候主线程同步等上几秒。
         * 而且改回「全部」再在 onResume 改回「除自己」，一次前台往返 = 两写。
         * GKD 全仓库一次都不写 serviceInfo（它靠 XML 静态配置），实测没有任何
         * 「切前后台卡住」的问题 —— 我们没有理由比它多做这一步。
         *
         * 监听范围现在在 onServiceConnected 里设定一次，之后不再变。
         * 自己的界面靠 onAccessibilityEvent 入口早退，不靠收缩监听范围。
         */
        super.onPause()
    }

    /**
     * singleTask：从后台切回时复用已有实例，不再重建。
     *
     * 重建的代价是实打实的：界面卡一下、输入法被收起（输入法绑在 Activity 上），
     * 状态也丢一次。2026-11-16 用户反馈「后台切回界面还会卡一下，输入法都被收回了」。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readDirectMarkDestination(intent)
    }

    private fun readDirectMarkDestination(intent: Intent?) {
        val app = intent?.getStringExtra("direct_mark_app") ?: return
        val draft = intent.getStringExtra("direct_mark_draft") ?: return
        if (runCatching { com.sheepskip.app.ai.AiRecording(app).validate() }.isSuccess &&
            draft.matches(Regex("[A-Za-z0-9_-]{1,64}"))) {
            com.sheepskip.app.ai.DirectMarkNavigation.destination.value = app to draft
        }
        intent.removeExtra("direct_mark_app"); intent.removeExtra("direct_mark_draft")
    }

    override fun onResume() {
        super.onResume()
        KeepAliveRuntime.check("activity_resume")
        val t0 = android.os.SystemClock.elapsedRealtime()
        (application as? SkipApp)?.uiForeground = true
        val t1 = android.os.SystemClock.elapsedRealtime()
        try {
            lifecycleScope.launch(Dispatchers.IO) {
                com.sheepskip.app.data.RecentsVisibility.sync(applicationContext)
            }
            val t2 = android.os.SystemClock.elapsedRealtime()
            // 恢复已有配置；设置页开关走同一个后台通道，不等 Activity 再次 onResume。
            syncKeepAlive()
            val t3 = android.os.SystemClock.elapsedRealtime()
            // 只统计主线程提交后台任务的耗时。
            if (com.sheepskip.app.data.DebugGate.allowed()) {
                android.util.Log.i(
                    "SheepSkip",
                    "RESUME ui=${t1 - t0}ms recents=${t2 - t1}ms " +
                        "keepalive=${t3 - t2}ms total=${t3 - t0}ms"
                )
            }
        } catch (_: Exception) {}
    }
}

@Composable
private fun MainScreen(
    settings: Settings,
    store: Store,
    repo: RuleRepository,
    onForegroundServiceChange: (Boolean) -> Unit
) {
    /*
     * 2.0：整屏共享的 HazeState。
     *
     * 背景层用它标记自己（hazeSource），各页面的玻璃组件用它抓取（hazeBlur）。
     * 必须整屏一个 —— 各页面各建一个的话，玻璃抓不到别处的背景。
     */
    val hazeState = rememberHazeState()
    /*
     * 整屏共享同一个 HazeState。
     *
     * 用 CompositionLocal 下发，而不是给每个页面函数加参数 ——
     * 玻璃卡片分布在六个页面里，逐个加参数既啰嗦又容易漏。
     */
    CompositionLocalProvider(LocalHazeState provides hazeState) {
        MainScreenContent(settings, store, repo, hazeState, onForegroundServiceChange)
    }
}

/**
 * 主界面内容。
 *
 * 单独拆出来是为了让 [CompositionLocalProvider] 包住整棵树 ——
 * 如果 Provider 写在 MainScreen 内部，HomePage 等子组件虽然能读到，
 * 但 Provider 的重组范围会小很多。
 */
@Composable
private fun MainScreenContent(
    settings: Settings,
    store: Store,
    repo: RuleRepository,
    hazeState: dev.chrisbanes.haze.HazeState,
    onForegroundServiceChange: (Boolean) -> Unit
) {
    /*
     * 内容层的独立 HazeState（2026-11-20，顶部玻璃用）。
     *
     * 主 hazeState 只抓「背景渐变」，玻璃卡片模糊它 —— 那是"玻璃后面的底色"。
     * 但顶部状态栏那一层要模糊的是**滚动内容本身**（参考图里「相机界面」
     * 滚上去被糊掉的效果）。内容不能混进主 state，否则卡片会连带模糊到别的卡片。
     * 单独注册一份：内容 → contentHaze，只有顶部玻璃条读它。
     */
    val contentHaze = rememberHazeState()
    /*
     * 顶部玻璃的可见度（2026-11-20 第四版）。
     *
     * 静态玻璃条即使只做模糊，静止时也会因为「模糊到透明区域」比背景略深，
     * 上沿/下沿各留一道淡淡的色差 —— 用户仍然说「割裂」。
     * 所以让它**跟着滚动淡入**：停在顶部时 alpha=0（完全看不见，绝对无缝），
     * 往下滑 120px 内渐显到 1（内容滑到玻璃下被糊掉）。
     * 用嵌套滚动累计位移，不新增定时器、静止零开销。
     */
    var glassProgress by remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    /*
     * 模糊总闸（2026-11-20，修「从其他应用切回卡 2 秒」）。
     *
     * 数据：切回后 4 帧里 3 帧 janky、90 分位单帧 500ms、`Slow issue draw commands: 3`；
     * 进程没被杀、Activity 是 HOT 启动（60ms）—— 卡在**绘制**：
     * 界面上每层毛玻璃都是独立 RenderEffect，窗口恢复时要在首帧全部重建。
     * 这里让 resume 后先关 300ms，之后自动打开：切回升效是「先清晰、随即玻璃浮现」。
     */
    // blurOn 见下方：恒 true（不做 resume 切换，见那段注释）

    /*
     * ⚠️ 这里原来有一段「resume 时先关模糊 300ms 再开」的逻辑（v023），
     * 用来规避「切回前台重建全部 RenderEffect」的 500ms 卡顿。
     *
     * 但它在部分设备上会**让窗口的 Surface 销毁后不再重建 —— 直接黑屏**
     * （2026-11-20 实测 logcat：`state from READY_TO_SHOW to NO_SURFACE;
     * reason: destroySurface` + `SkiaOpenGLPipeline::setSurface: surface=NULL`
     * + `onWindowVisibilityChanged: visibility changes to 8`）。
     * 切回时窗口本就在重建 surface，此时再把整屏模糊链的 modifier 换掉，
     * 渲染线程拿不到有效 surface 就不再画了。
     *
     * 现在改为**不切换**：模糊常开，改用降半径（16→12 / 18→14 / 22→16 / 26→20）
     * 与 noiseFactor(0f) 来压首帧重建成本 —— 没有状态翻转就没有这个崩溃面。
     */
    /*
     * 毛玻璃总开关（2026-11-22 实时化）。
     *
     * 原来这里 `Settings(ctx)` 新建了一个实例读取 —— revision 是实例字段，
     * 新实例与 onCreate 建的主实例不是同一个 MutableIntState，设置页切换
     * glassBlur 时主实例 bump 通知不到它，blurOn 永远是启动时的快照，
     * 用户要杀掉应用重开才能生效。
     *
     * 现在读参数里的主实例，并显式订阅 revision：设置页写入 → bump →
     * setContent 顶层订阅重组 → 这里重读 → LocalBlurEnabled 翻转 →
     * 全部玻璃组件实时切换（无需重启）。
     */
    settings.revision.intValue
    val blurOn = settings.glassBlur

    var tab by rememberSaveable { mutableStateOf(0) }
    var showSplashLabels by rememberSaveable { mutableStateOf(false) }
    var showCompanionScope by rememberSaveable { mutableStateOf(false) }
    var showAiAssistant by rememberSaveable { mutableStateOf(false) }
    val directMarkDestination by com.sheepskip.app.ai.DirectMarkNavigation.destination.collectAsState()
    LaunchedEffect(directMarkDestination) { if (directMarkDestination != null) showAiAssistant = true }
    var showReleaseNotes by rememberSaveable { mutableStateOf(false) }
    // 页面切换时重置顶部玻璃进度，避免把旧页面的滚动状态带到新页面。
    LaunchedEffect(tab, showSplashLabels, showReleaseNotes, showAiAssistant, showCompanionScope) { glassProgress = 0f }
    var detailApp by remember { mutableStateOf<AppEntry?>(null) }
    var addRulePkg by remember { mutableStateOf<String?>(null) }
    /*
     * 应用列表的滚动位置与搜索词, 放在这一层存。
     *
     * 打开某个应用的详情页时, 应用列表整个从组合里被摘掉 (详情页顶替了它),
     * 列表自己的 remember 状态就跟着没了 —— 返回时回到最上面。
     * 145 个应用翻到第 80 个, 点进去看一眼再退回来又得从头找, 很烦。
     *
     * 状态提到这一层, 列表离开屏幕时状态还留着, 回来时原地不动;
     * 搜索词同理 (rememberSaveable, 转屏、进程被杀都还在)。
     */
    val appsListState = rememberLazyListState()
    var appsQuery by rememberSaveable { mutableStateOf("") }
    // 进程级单例: 界面重建不再丢列表数据（见 AppsListHolder 的说明）
    val appsHolder = AppsListHolder
    // 应用列表预热要用的 Context（在 composition 里取，LaunchedEffect 内部拿不到 this@MainActivity）
    val preloadCtx = androidx.compose.ui.platform.LocalContext.current
    val tabs = listOf(
        NavTab("首页", Icons.Filled.Home),
        NavTab("应用", Icons.Filled.Apps),
        NavTab("规则", Icons.Filled.Tune),
        NavTab("记录", Icons.Filled.History),
        /*
         * 「关于我」→「设置」（设计文档 12.8.4 方案 A，2026-11-20 用户定板）：
         * 原关于我页升级为设置页，合并首页迁出的外观 / 跳过提示；
         * 图标从人形改齿轮。tab 数量与页面映射不动。
         */
        NavTab("设置", Icons.Filled.Settings)
    )

    /*
     * 系统返回 / 全局手势返回。
     *
     * 页面切换是自己用 state 做的, 没有 Navigation 的返回栈, 所以手势返回默认直接
     * finish() 掉 Activity —— 在应用详情页往右一滑就回到桌面, 而不是退回应用列表。
     * 这里按层补上返回栈：对话框 → 二级页 → 首页 tab → 交给系统退出。
     */
    androidx.activity.compose.BackHandler(
        enabled = addRulePkg != null || detailApp != null || showSplashLabels || showReleaseNotes || showAiAssistant || showCompanionScope || tab != 0
    ) {
        when {
            addRulePkg != null -> addRulePkg = null
            detailApp != null -> detailApp = null
            showCompanionScope -> showCompanionScope = false
            showAiAssistant -> showAiAssistant = false
            showSplashLabels -> showSplashLabels = false
            showReleaseNotes -> showReleaseNotes = false
            else -> tab = 0
        }
    }
    val rulesLoaded by AppState.rulesLoaded.collectAsState()

    fun refreshCounts() {
        val learned = store.loadLearnedRules()
        val user = store.loadUserRules()
        AppState.learnedRules.value = learned
        AppState.userRules.value = user
        AppState.ruleCount.value = repo.effectiveCount(
            settings.gkdSplash, settings.gkdPopup, settings.gkdInapp, settings.lttEnabled,
            learned, user
        )
        AppState.coveredApps.value = repo.coveredApps(learned, user)
    }

    LaunchedEffect(rulesLoaded) {
        if (rulesLoaded) {
            // 初始加载全是磁盘 IO（规则文件 + 记录 JSON），一次性挪 IO 线程（2026-11-22）
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                refreshCounts()
                AppState.ruleHits.value = store.loadRuleHits()
                AppState.records.value = store.loadRecords()
                AppState.pendingLearns.value = store.loadPending()
            }
            AppState.todayCount.value = settings.todayCount
            AppState.monthCount.value = settings.monthCount
            AppState.totalCount.value = settings.totalCount
        }
    }

    /*
     * 应用列表预热只补一次 types。
     *
     * 扫描本身已经挪到 `onCreate` 里（见那边的注释）：名称、图标跟规则库无关，
     * 越早开扫越好，而且要赶在组合完成后的主线程繁忙期之外。
     * 这里只处理「规则库晚于扫描就绪」的情况 —— 那时列表已经有名字和图标，
     * 但类型角标是空的，补一遍就完整了。纯 HashMap 查询，一两帧的事。
     */
    LaunchedEffect(rulesLoaded, AppsListHolder.base.size) {
        if (!rulesLoaded) return@LaunchedEffect
        val base = AppsListHolder.base
        if (base.isEmpty()) return@LaunchedEffect
        val (stamp, list) = buildAppEntries(preloadCtx, settings, repo, base)
        /*
         * 只有类型角标真的变了才替换列表。
         * 145 个新 AppEntry 实例会让 LazyColumn 把可见行全部重组一遍，
         * 用户正好在滑动时那两帧就掉了。
         */
        val same = list.size == AppsListHolder.data.size &&
            list.indices.all { list[it].types == AppsListHolder.data[it].types &&
                list[it].systemApp == AppsListHolder.data[it].systemApp &&
                list[it].firstInstallTime == AppsListHolder.data[it].firstInstallTime }
        if (!same) AppsListHolder.data = list
        AppsListHolder.stamp = stamp
    }

    /*
     * 回到前台时刷新统计。
     *
     * 这里原来每 2 秒无条件跑一次 refreshCounts(): 读两个规则文件并解析 JSON、
     * 再遍历全部规则算条数、建一张应用集合。全在主线程, 每 2 秒一次,
     * 正好撞在列表滚动上 —— 这就是「滑动发涩、偶尔一顿」的直接来源。
     * 现在轮询只读两个整数, 规则真有增删时才重算。
     */
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(2000)
            AppState.todayCount.value = settings.todayCount
            AppState.monthCount.value = settings.monthCount
            AppState.totalCount.value = settings.totalCount
            /*
             * 记录列表**不在这里重载**（2026-11-22 黑屏定案）。
             *
             * 原来这里每 2 秒跑一次 store.loadRecords() + 整表替换 AppState.records：
             * 磁盘 IO + JSON 解析 + 整个列表 StateFlow 换引用 → 首页最近跳过整块重组，
             * 毛玻璃层跟着重建 RenderEffect → GPU 打满 → 首帧画不出（黑屏复现）。
             * 而服务侧 handleSkip 早就做了增量推送：保存记录后直接
             * `AppState.records.value = list`（新记录在头部），根本不需要轮询重载。
             * 这里只同步三个计数字段就够了 —— 它们是纯整数赋值，不触发列表重组。
             * 记录页自己进入时会 loadRecords()，也不依赖这里的整表刷新。
             */
            if (AppState.ruleDirty.value) {
                AppState.ruleDirty.value = false
                // refreshCounts 读规则文件并遍历全规则（磁盘 + CPU），也挪 IO 线程
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    refreshCounts()
                }
            }
        }
    }

    /*
     * 底部导航做成真正的覆盖层, 不再交给 Scaffold 的 bottomBar。
     *
     * 用 bottomBar 时, 那块高度会被 Scaffold 从内容区里切走并填成 containerColor,
     * 于是胶囊左右和下方永远是一块纯背景色 (浅色主题下就是「浅白底」), 看着像贴了一张白纸。
     * 现在把内容铺满整屏, 导航以 Box 覆盖在底部, 滚动内容会从胶囊下方穿过去,
     * 胶囊缝隙里透出的就是页面本身 —— 这才是悬浮。
     *
     * 2.0：这一层现在是**渐变背景**（而不是纯色），底部导航也换成毛玻璃 ——
     * 胶囊能透出背景的光斑，层次比实色胶囊好得多。
     */
    androidx.compose.runtime.CompositionLocalProvider(
        com.sheepskip.app.ui.LocalBlurEnabled provides blurOn
    ) {
    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        /*
         * 背景层：渐变 + 光斑，并标记为 hazeSource。
         *
         * 这一层是 2.0 所有玻璃效果的底 —— 没有它，毛玻璃抓到的
         * 只是一块纯色，模糊出来还是纯色，看不出玻璃感。
         */
        Box(
            /*
             * 不再 .statusBarsPadding()：内容要能滚进状态栏区域
             * （2026-11-20 用户反馈「顶部和状态栏截断很割裂」）。
             * 各页面自己用 WindowInsets.statusBars 把标题让下来，
             * 顶部的玻璃条负责模糊穿过去的内容。
             *
             * nestedScroll 只旁听滚动位移，用来驱动玻璃条的淡入淡出 ——
             * 返回 Offset.Zero，不消费任何滚动，各页面的滚动行为不受影响。
             */
            Modifier
                .fillMaxSize()
                .hazeSource(contentHaze)
                .background(MaterialTheme.colorScheme.background)
                .nestedScroll(object : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {
                    override fun onPreScroll(
                        available: androidx.compose.ui.geometry.Offset,
                        source: androidx.compose.ui.input.nestedscroll.NestedScrollSource
                    ): androidx.compose.ui.geometry.Offset {
                        // available.y < 0 = 内容上滑（往下浏览）→ 进度增加
                        glassProgress = (glassProgress - available.y / 380f).coerceIn(0f, 1f)
                        return androidx.compose.ui.geometry.Offset.Zero
                    }
                }),
            contentAlignment = Alignment.TopCenter
        ) {
            // 内容采样必须包含不透明的渐变底：搜索结果短时不能让导航模糊透明空白。
            LSGradientBackdrop(hazeState = hazeState)
            // 与设置 → 常见问题一致：子页从右侧进出，母页向左退 1/10；不单独移动图标。
            val tabStateHolder = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            AnimatedContent(
                targetState = Triple(detailApp, showSplashLabels, if (showCompanionScope) 3 else if (showAiAssistant) 2 else if (showReleaseNotes) 1 else 0),
                transitionSpec = {
                    if (targetState.first != null || targetState.second || targetState.third != 0) {
                        ((slideInHorizontally { it } + fadeIn()) togetherWith
                            (fadeOut() + slideOutHorizontally { -it / 10 })).apply {
                            targetContentZIndex = 1f
                        }
                    } else {
                        (fadeIn() + slideInHorizontally { -it / 10 }) togetherWith
                            (slideOutHorizontally { it } + fadeOut())
                    }
                },
                modifier = Modifier.fillMaxSize()
            ) { (detail, splashLabels, extraPage) ->
                if (detail != null) {
                    AppDetailPage(
                        pkg = detail.pkg,
                        appName = detail.name,
                        settings = settings,
                        repo = repo,
                        onBack = { detailApp = null },
                        onAddRule = { addRulePkg = it }
                    )
                } else if (splashLabels) {
                    SplashLabelsPage(
                        settings = settings,
                        isCurrent = showSplashLabels,
                        onBack = { showSplashLabels = false }
                    )
                } else if (extraPage == 3) {
                    com.sheepskip.app.ui.pages.CompanionScopePage(settings, showCompanionScope,
                        onBack = { showCompanionScope = false })
                } else if (extraPage == 2) {
                    AiRuleAssistantPage(store = store, isCurrent = showAiAssistant,
                        onImported = {
                            val learned = store.loadLearnedRules()
                            val user = store.loadUserRules()
                            AppState.learnedRules.value = learned
                            AppState.userRules.value = user
                            com.sheepskip.app.priv.AutomationRuntime.reloadCurrentRules()
                            AppState.ruleCount.value = repo.effectiveCount(settings.gkdSplash, settings.gkdPopup,
                                settings.gkdInapp, settings.lttEnabled, learned, user)
                            AppState.coveredApps.value = repo.coveredApps(learned, user)
                        }, onBack = { showAiAssistant = false })
                } else if (extraPage == 1) {
                    ReleaseNotesPage(onBack = { showReleaseNotes = false })
                } else {
                    tabStateHolder.SaveableStateProvider("tab$tab") {
                        when (tab) {
                            0 -> HomePage(settings, hazeState)
                            1 -> AppsPage(
                                settings, repo,
                                onOpenDetail = { detailApp = it },
                                listState = appsListState,
                                query = appsQuery,
                                onQueryChange = { appsQuery = it },
                                holder = appsHolder
                            )
                            2 -> RulesPage(
                                settings, repo, store,
                                onOpenSplashLabels = { showSplashLabels = true },
                                onOpenAiAssistant = { showAiAssistant = true }
                            )
                            3 -> RecordsPage(settings, store)
                            else -> AboutPage(settings, onForegroundServiceChange = onForegroundServiceChange,
                                onOpenReleaseNotes = { showReleaseNotes = true },
                                onOpenCompanionScope = { showCompanionScope = true })
                        }
                    }
                }
            }
        }

        if (detailApp == null && !showSplashLabels && !showReleaseNotes && !showAiAssistant && !showCompanionScope) {
            FloatingNavBar(
                tabs = tabs,
                current = tab,
                onSelect = { tab = it },
                /*
                 * 用 contentHaze（内容层）而不是背景层（2026-11-22 用户反馈「顶部和悬浮岛
                 * 不是同一种材质、有割裂」）。两处现在糊的都是同一层内容 → 质感一致，
                 * 浮岛底下有列表时也能糊到列表，不再只糊一层纯色渐变。
                 */
                hazeState = contentHaze,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
            )
        }

        /*
         * 顶部状态栏玻璃层（2026-11-20 用户反馈「顶部直接和状态栏截断，比较割裂」）。
         *
         * 起因：内容是 statusBarsPadding 的 —— 从状态栏下沿才开始，滚动到顶部就「被裁掉」，
         * 上沿是一条硬边。C17 的做法是状态栏那一带本身是一层玻璃：
         * 底色半透 + 背景模糊，内容从它下面滑过，边界是渐隐的。
         *
         * 这里补一层与之等高的玻璃条（抓整屏背景做模糊），并在下沿加一道极淡的亮线，
         * 视觉上「页面从玻璃顶下展开」，而不是「内容撞到状态栏被剪断」。
         * 状态栏图标由系统绘制在这层之上，不受影响。
         */
        val statusInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        if (statusInset > 0.dp) {
            /*
             * 顶部玻璃条（2026-11-22 重做，对齐「顶部和悬浮岛同一种材质」）。
             *
             * 三个问题一起修：
             *  1) 半径原来是 20dp、浮岛 16dp → 颗粒感不同，并排看是两种玻璃。统一 16dp。
             *  2) 原来是「纯模糊 + 矩形区域」，下缘是**一条硬切线**（模糊到这里突然没有）。
             *     现在用 Haze 的 mask 做垂直遮罩：上 72% 全强度，最后 28% 渐隐到透明，
             *     模糊自然淡出，不再有切边。
             *  3) 填充也用同一套垂直渐变（glassFill → 透明），否则填充自身又会形成一条边。
             *     再加一条上缘亮线（0.95 → 0.05）当作玻璃边缘的反光。
             *
             * 注意：这条不能像浮岛那样用 blurEnabled 关模糊 —— 它的 alpha 就是由
             * glassProgress 驱动的，关掉等于让它在唯一可见的时候没有模糊。
             */
            val cs = com.sheepskip.app.ui.theme.ls
            val barStyle = remember {
                HazeBlurStyle {
                    blurRadius(16.dp)
                    noiseFactor(0f)
                    mask(
                        Brush.verticalGradient(
                            0.00f to Color.Black,
                            0.72f to Color.Black,
                            1.00f to Color.Transparent
                        )
                    )
                }
            }
            /*
             * 玻璃区高度 = 状态栏 + 44dp（2026-11-20 用户要求「模糊可以超出状态栏、
             * 够到标题栏，沉浸感更好」）。44dp 在 560dpi 上约 154px，正好盖住
             * 页头标题那一行 —— 内容下滑时标题也会被糊掉，顶部是一整片毛玻璃，
             * 而不是「状态栏一小条 + 下面清晰」。
             *
             * 同时**去掉白色遮罩**：之前那层 10% 白让状态栏一带比标题区更白，
             * 下沿就是一条横向色带 —— 用户看到的「割裂」正是它。纯模糊时，
             * 初始态模糊的是同色背景（等于没变），滚动时糊开的是内容本身，
             * 上下天然同色，无边界。
             */
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(statusInset + com.sheepskip.app.ui.theme.LsSpace.statusGlass)
                    .graphicsLayer { alpha = glassProgress }
                    .then(
                        if (blurOn) Modifier
                            .hazeBlur(input = HazeInput.Sources(contentHaze), style = barStyle)
                            /*
                             * 只保留模糊 + 渐变填充，**不加描边/高光**（2026-11-22 用户：
                             * 「顶部不需要特地加上下缘高光，夜间模式时会显眼，不和谐」）。
                             *
                             * 玻璃边缘的亮线在浅色下好看，但深色主题里 1.5dp 白色描边
                             * 会成为屏幕上最亮的一条线，比内容还抢眼。顶部这段本来就靠
                             * mask 渐隐收口，不需要额外用描边去"框"它。
                             */
                            .background(
                                Brush.verticalGradient(
                                    0.00f to cs.glassFill.copy(alpha = cs.glassFill.alpha * 0.96f),
                                    0.72f to cs.glassFill.copy(alpha = cs.glassFill.alpha * 0.58f),
                                    /* 末档必须归零：留 0.14 会在下缘留一层薄色，看起来就是一条分割线 */
                                    1.00f to cs.glassFill.copy(alpha = 0.00f)
                                )
                            )
                        else Modifier
                    )
            )
        }
    }
    }  // CompositionLocalProvider(LocalBlurEnabled)

    // 为指定应用添加自定义规则
    val pkg = addRulePkg
    if (pkg != null) {
        var trigger by remember { mutableStateOf("") }
        var action by remember { mutableStateOf("") }
        LsAlertDialog(
            onDismissRequest = { addRulePkg = null },
            title = { Text("为该应用添加规则", fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Text("触发文案 (出现什么时动手)", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.padding(4.dp))
                    OutlinedTextField(
                        shape = RoundedCornerShape(14.dp),
                        /*
                         * 描边用品牌绿（2026-11-21 用户要求「描边是发光的，而不是灰色」）：
                         * 未聚焦时淡绿，聚焦时实绿；底色仍是卡片白。
                         */
                        colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = com.sheepskip.app.ui.theme.ls.accent,
                            unfocusedBorderColor = com.sheepskip.app.ui.theme.ls.accent.copy(alpha = 0.35f),
                            focusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                            unfocusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                            cursorColor = com.sheepskip.app.ui.theme.ls.accent
                        ),
                        value = trigger,
                        onValueChange = { trigger = it },
                        placeholder = { Text("如：青少年模式", fontSize = 13.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.padding(6.dp))
                    Text("点击什么 (留空则点触发文案本身)", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.padding(4.dp))
                    OutlinedTextField(
                        shape = RoundedCornerShape(14.dp),
                        /*
                         * 描边用品牌绿（2026-11-21 用户要求「描边是发光的，而不是灰色」）：
                         * 未聚焦时淡绿，聚焦时实绿；底色仍是卡片白。
                         */
                        colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = com.sheepskip.app.ui.theme.ls.accent,
                            unfocusedBorderColor = com.sheepskip.app.ui.theme.ls.accent.copy(alpha = 0.35f),
                            focusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                            unfocusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                            cursorColor = com.sheepskip.app.ui.theme.ls.accent
                        ),
                        value = action,
                        onValueChange = { action = it },
                        placeholder = { Text("如：我知道了", fontSize = 13.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp),
                    onClick = save@{
                        if (trigger.isNotBlank()) {
                            val rule = Rule(
                                id = "user:$pkg:${System.currentTimeMillis()}",
                                source = RuleSource.USER,
                                category = RuleCategory.POPUP,
                                pkg = pkg,
                                matchSelector = "[text*=\"${trigger.replace("\"", "\\\"")}\"]",
                                actionKind = ActionKind.CLICK,
                                actionSelector = if (action.isNotBlank() && action != trigger)
                                    "[text*=\"${action.replace("\"", "\\\"")}\"]" else null,
                                appName = detailApp?.name ?: pkg,
                                note = "手动添加"
                            )
                            rule.compile()
                            if (!rule.valid) {
                                android.widget.Toast.makeText(preloadCtx, "规则无效，未保存", android.widget.Toast.LENGTH_SHORT).show()
                                return@save
                            }
                            try {
                                store.upsertUserRule(rule)
                            } catch (e: Exception) {
                                com.sheepskip.app.data.RunLog.w("MANUAL_RULE save failed pkg=$pkg", e)
                                android.widget.Toast.makeText(preloadCtx, "保存规则失败，请重试", android.widget.Toast.LENGTH_SHORT).show()
                                return@save
                            }
                            repo.reloadLocal()
                            refreshCounts()
                            com.sheepskip.app.priv.AutomationRuntime.reloadCurrentRules()
                        }
                        addRulePkg = null
                    },
                    enabled = trigger.isNotBlank()
                ) { Text("保存", color = MaterialTheme.colorScheme.primary) }
            },
            dismissButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = { addRulePkg = null }) {
                    Text("取消", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        )
    }
}
