package com.sheepskip.app.ui.pages
import com.sheepskip.app.data.RunLog

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.roundToInt
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.A11yRestore
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import com.sheepskip.app.R
import com.sheepskip.app.SkipService
import com.sheepskip.app.data.AppState
import com.sheepskip.app.data.AppIconCache
import com.sheepskip.app.data.Settings
import com.sheepskip.app.ui.LsAlertDialog
import com.sheepskip.app.ui.*
import com.sheepskip.app.ui.theme.LsSpace
import com.sheepskip.app.ui.theme.ls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 冷启动宽限期的进程级标志。
 *
 * 一次冷启动只等一次，不随页面重新组合重置 —— 见 HomePage 里的用法。
 */
private object PermGate {
    @Volatile
    var armed = false
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HomePage(
    settings: Settings,
    /**
     * 整屏共享的 HazeState（2.0 新增）。
     *
     * 玻璃组件必须引用**同一个** HazeState 才能抓到背景层 ——
     * Haze 的「谁抓谁」是按 state 对应的，各页面自己建一个就抓不到别处的内容。
     */
    hazeState: dev.chrisbanes.haze.HazeState,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val c = ls
    // 系统授权与服务连接分开检查，首帧不做跨进程查询。
    var authorized by remember { mutableStateOf<Boolean?>(null) }
    var serviceBound by remember { mutableStateOf(SkipService.instance != null) }
    val automation by com.sheepskip.app.priv.AutomationRuntime.status.collectAsState()
    val automationMode = com.sheepskip.app.priv.AutomationRuntime.isSelected(context)
    val serviceOn = if (automationMode) automation.connected else authorized == true && serviceBound
    var authorizationPending by remember { mutableStateOf(false) }
    var switchReset by remember { mutableIntStateOf(0) }
    var batteryOk by remember { mutableStateOf<Boolean?>(null) }
    var permDialogDismissed by rememberSaveable { mutableStateOf(false) }
    var showPermDialog by remember { mutableStateOf(false) }
    val todayCount by AppState.todayCount.collectAsState()
    val monthCount by AppState.monthCount.collectAsState()
    val totalCount by AppState.totalCount.collectAsState()
    val ruleCount by AppState.ruleCount.collectAsState()
    val coveredApps by AppState.coveredApps.collectAsState()
    val metricProgress = remember { Animatable(0f) }
    val rulesLoaded by AppState.rulesLoaded.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, rulesLoaded) {
        if (!rulesLoaded) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            metricProgress.snapTo(0f)
            metricProgress.animateTo(1f, tween(900, easing = FastOutSlowInEasing))
        }
    }
    // 共用一次入场进度；数据仍来自真实统计，后台取消动画，结束后不再调度帧。
    fun metric(value: Int): Int = (value * metricProgress.value).roundToInt()
    /*
     * 应用跳过 Top3：从跳过记录按包名聚合计数（订阅数据卡，2026-11-20）。
     *
     * records 变化（新跳过 / 换页回来重载）才重算；上限 300 条，
     * 统计口径是「近 300 条记录里跳得最多的三个应用」—— 不是全量历史，
     * 卡片副标题已写明「按跳过记录统计」，不夸大。
     */
    val records by AppState.records.collectAsState()
    val learnedRules by AppState.learnedRules.collectAsState()
    val userRules by AppState.userRules.collectAsState()
    val repo = (context.applicationContext as? com.sheepskip.app.SkipApp)?.repo
    /*
     * 排行榜数据源（订阅数据卡用前 3，最近跳过卡用前 10）。
     * 一次聚合两次 take —— 不重复分组。
     */
    val rankedApps = remember(records) {
        records.groupBy { it.pkg }
            .map { (pkg, list) ->
                TopApp(pkg, list.firstOrNull()?.appName?.ifEmpty { pkg } ?: pkg, list.size)
            }
            .sortedByDescending { it.count }
    }
    val topApps = remember(rankedApps) { rankedApps.take(3) }
    /*
     * 最近跳过的 10 条记录（2026-11-20 用户纠正口径）。
     * records 在写入端就是 add(0, record) 的倒序表，直接取前 10 即可，不用重排。
     */
    val recentRecords = remember(records) { records.take(10) }
    SubscribeSettings(settings)
    /*
     * 设备信息读取已随「设备信息卡」一起移除（2026-11-20 用户定板：首页不放机型参数）。
     */
    /*
     * 在**本页**读一次 revision，建立真正的重组依赖。
     *
     * 只调用 `SubscribeSettings(settings)` 是不够的：那次 State 读取发生在它自己
     * 那个 composable 内部，重组范围不会扩到 HomePage —— 于是出现过
     * 「开关滑块动了、标题还写着守护中、无障碍那行还写着已开启」。
     * 滑块之所以会动，是因为 LSSwitch 自己有一份乐观本地状态。
     * `AppsPage` 里也是同样的写法（`val rev = settings.revision.intValue`）。
     */
    val rev = settings.revision.intValue
    // 2026-12-05：总开关与系统无障碍联动；主动停用优先于所有恢复入口。
    val silent = remember(rev) { settings.silentMode }

    LaunchedEffect(Unit) {
        while (true) {
            val (enabled, exempt) = withContext(Dispatchers.IO) {
                A11yRestore.isMainAuthorized(context) to isBatteryWhitelisted(context)
            }
            authorized = enabled
            serviceBound = SkipService.instance != null
            batteryOk = exempt
            delay(1500)
        }
    }

    val missingPerms = buildList {
        // 已授权但未连接不等于缺权限；静默期间也不催开启无障碍。
        if (!automationMode && authorized == false && !silent) add("无障碍服务")
        if (batteryOk == false) add("电池优化白名单")
    }
    /*
     * 冷启动宽限期。
     *
     * 启动后先让首页可操作，再检查实际缺少的权限；不因暂未连接而提示开启无障碍。
     */
    var permCheckArmed by remember { mutableStateOf(PermGate.armed) }
    LaunchedEffect(Unit) {
        /*
         * 宽限期是**进程级**的，不是「进一次页面算一次」。
         *
         * 原来用 `remember`，切到别的 tab 再切回来、或者退到后台再回来，
         * 这个页面重新组合 → LaunchedEffect(Unit) 重跑 → 宽限期又从 6 秒开始算。
         * 每次回前台都要等 6 秒才可能体检，期间状态显示是旧的；
         * 而一旦那 6 秒里服务正好在重绑，就会误判成「没开」，弹出面板。
         *
         * 进程级标志：一次冷启动只等一次。
         */
        if (PermGate.armed) return@LaunchedEffect
        delay(6000)
        PermGate.armed = true
        permCheckArmed = true
    }
    /*
     * 缺项就提醒。轮询结果没变化时，用户点了「稍后」就不再弹。
     */
    LaunchedEffect(authorized, silent, batteryOk, permDialogDismissed, permCheckArmed) {
        if (missingPerms.isEmpty()) {
            showPermDialog = false
            permDialogDismissed = false
        } else if (!permDialogDismissed && permCheckArmed) {
            showPermDialog = true
        }
    }

    /*
     * 权限提示用**非模态浮层**，不用 AlertDialog（2026-11-17）。
     *
     * AlertDialog 是模态窗口：它盖住整屏并吃掉所有触摸，**包括底部导航**。
     * 用户反馈「返回桌面再切回来会有几秒无法操作导航」——只要这个面板弹出来，
     * 底栏就是点不动的，哪怕它只存在两三秒。
     *
     * 现在它浮在底部导航**上方**（留出胶囊高度），导航始终可点。
     */
    Box(modifier.fillMaxSize()) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
    ) {
        /*
         * 顶部标题（2026-11-20 统一）：改用与其他四页同一个 [PageHeader]。
         * 之前是自写的一套 Row —— 顶部留白 12dp（别页 8dp）、字距也不同，
         * 5 个页面并排切会看到标题在轻微跳动。现在字号 27sp / 位置 / 留白全一致。
         */
        PageHeader("牛跳跳", "开屏广告，一跳即走")

        /*
         * 标题区与守护卡之间（2026-11-20 用户要求「至少 25px」）。
         * 原来这里**没有间距**，副标题直接贴着绿卡上缘 —— 挤的主因。
         * 10dp ≈ 35px @560dpi。
         */
        Spacer(Modifier.height(LsSpace.card))

        /*
         * 守护中大卡（第一排，2026-11-20 用户定板：守护状态放最前）。
         *
         * 关闭联动系统服务；开启失败进入系统授权页，实际连接后显示运行。
         */
        GreenGradientCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(21.dp))
                        .background(c.heroIconBg),
                    contentAlignment = Alignment.Center
                ) {
                    // 应用自己的头像比通用符号更像「牛跳跳在守着」（放大一档裁掉留白）
                    Image(
                        painter = painterResource(R.drawable.ic_sheep),
                        contentDescription = null,
                        modifier = Modifier.size(54.dp)
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        when {
                            authorizationPending || automationMode && automation.busy -> "正在切换"
                            automationMode -> if (automation.connected && !silent) "守护中" else "未启动"
                            authorized == null -> "正在检查"
                            authorized == false -> "未开启"
                            !serviceBound -> "未连接"
                            silent -> "已暂停"
                            else -> "守护中"
                        },
                        fontSize = 21.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        when {
                            automationMode -> "自动化 · ${automation.message}"
                            authorizationPending -> "正在同步系统无障碍状态"
                            authorized == null -> "正在检查系统无障碍状态"
                            authorized == false -> "系统无障碍未开启，应用不会自动打开"
                            !serviceBound -> "系统已授权，但服务尚未连接"
                            silent -> "已停用；开启后等待系统连接无障碍服务"
                            else -> "默认启用全局开屏广告与青少年弹窗组；其他组别可按需启用。"
                        },
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        color = Color.White.copy(alpha = 0.88f)
                    )
                }
                Spacer(Modifier.width(10.dp))
                key(switchReset) {
                    LSSwitch(
                        checked = serviceOn && !silent,
                        hero = true,
                        interactive = !authorizationPending,
                        onCheckedChange = { on ->
                            if (automationMode) {
                                authorizationPending = true
                                if (on) com.sheepskip.app.priv.AutomationRuntime.start(context) { ok ->
                                    authorizationPending = false; switchReset++
                                    if (!ok) android.widget.Toast.makeText(context,
                                        com.sheepskip.app.priv.AutomationRuntime.status.value.message, android.widget.Toast.LENGTH_LONG).show()
                                } else com.sheepskip.app.priv.AutomationRuntime.disableByUser(context) {
                                    authorizationPending = false; switchReset++
                                }
                            } else if (!on) {
                                authorizationPending = true
                                A11yRestore.disableByUserAsync(context) { disabled ->
                                    authorized = A11yRestore.isMainAuthorized(context)
                                    serviceBound = SkipService.instance != null
                                    authorizationPending = false
                                    switchReset += 1
                                    if (!disabled) openAccessibilitySettings(context)
                                }
                            } else {
                                settings.silentMode = false
                                SkipService.instance?.engine?.onSilentModeChanged()
                                if (authorized != true) {
                                    authorizationPending = true
                                    A11yRestore.enableByUserAsync(context) { enabled ->
                                        authorized = enabled
                                        serviceBound = SkipService.instance != null
                                        authorizationPending = false
                                        // 重置 LSSwitch 的乐观状态，避免授权失败时滑块仍亮着。
                                        switchReset += 1
                                        if (!enabled) openAccessibilitySettings(context)
                                    }
                                } else if (!serviceBound) {
                                    switchReset += 1
                                    openAccessibilitySettings(context)
                                }
                            }
                        }
                    )
                }
            }
        }

        Spacer(Modifier.height(LsSpace.card))

        /*
         * 统计三瓦片（图1 C17 隐私卡片样式，2026-11-20 用户定板）：
         * 无标题；标签在左上，大数字压左下，单位「次」小字随基线；
         * 本月尚无历史时显示灰色「–」，不补 0、不伪造。
         */
        /*
         * 支持应用 / 生效规则（2026-11-21 用户要求：从底部移到守护卡下方，
         * 两张方形卡增高到与统计卡同高，文字样式与「今日跳过」一致）。
         */
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SubMetric("支持应用", "${metric(coveredApps)}", "个", Modifier.weight(1f))
            SubMetric("生效规则", "${metric(ruleCount)}", "条", Modifier.weight(1f))
        }

        Spacer(Modifier.height(LsSpace.card))

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StatTile("今日跳过", metric(todayCount), Modifier.weight(1f))
            StatTile("本月已跳", monthCount.takeIf { it > 0 }?.let { metric(it) }, Modifier.weight(1f))
            StatTile("累计已跳", metric(totalCount), Modifier.weight(1f))
        }

        Spacer(Modifier.height(LsSpace.card))


        /*
         * 排行榜（酷安 / 微信 / 豆瓣）：恢复白卡（2026-11-21 用户反馈「去掉背景改丑了」）。
         */
        LSCard(padding = 16.dp, radius = 26.dp) {
            if (topApps.isEmpty()) {
                Text(
                    "暂无跳过记录 · 开启记录功能后，这里显示最常跳的应用",
                    fontSize = 12.sp,
                    color = c.textTertiary,
                    modifier = Modifier.padding(vertical = 10.dp)
                )
            } else {
                // 第一行：排行榜（第一名凸起，与图2 中间凸起的应用小卡同构）
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Bottom
                ) {
                    topApps.forEachIndexed { idx, app ->
                        val first = idx == 0
                        Column(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(16.dp))
                                .background(
                                    if (first) c.accent.copy(alpha = 0.08f)
                                    /*
                                     * 第 2、3 名：半透明，透出底下的卡片色（2026-11-22 反馈
                                     * 「微信和豆瓣这两个卡片背景色太实了」）。
                                     *
                                     * 要跟着毛玻璃开关走：关掉毛玻璃时外层 LSCard 变成
                                     * 更实的 glassFallback，如果小卡还用同一档白，两者就糊成
                                     * 一个色块（用户反馈「和背景一样」）。所以关模糊时再透一档，
                                     * 靠 0.42 的 alpha 保持层次。
                                     */
                                    else if (com.sheepskip.app.ui.LocalBlurEnabled.current)
                                        c.glassFill.copy(alpha = c.glassFill.alpha * 0.78f)
                                    else
                                        com.sheepskip.app.ui.glassFallback().copy(alpha = 0.42f)
                                )
                                /*
                                 * 排行榜小卡也要有 C17 描边（2026-11-20 用户反馈
                                 * 「三个小卡糊在背景里」）。灰底/淡绿底压在玻璃白卡上
                                 * 只靠色差，边缘完全化开；补同一套光影描边
                                 * （上高光 / 下暗影 / 左右羽化）才能把卡片「立」起来。
                                 */
                                .lsEdge(RoundedCornerShape(16.dp))
                                .padding(vertical = if (first) 12.dp else 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            TopAppIcon(app.pkg)
                            Spacer(Modifier.height(5.dp))
                            Row(verticalAlignment = Alignment.Bottom) {
                                Text(
                                    metric(app.count).toString(),
                                    fontSize = if (first) 17.sp else 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = c.textMetric
                                )
                                Text("次", fontSize = 9.sp, color = c.textSecondary, modifier = Modifier.padding(bottom = 2.dp))
                            }
                            Text(
                                app.name,
                                fontSize = 9.sp,
                                color = c.textSecondary,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                            )
                        }
                    }
                    repeat(3 - topApps.size) { Spacer(Modifier.weight(1f)) }
                }
                /*
                 * 「支持应用 / 生效规则」已移到守护卡下方（2026-11-21 用户要求），
                 * 这里不再重复渲染。
                 */
            }
        }

        Spacer(Modifier.height(LsSpace.groupBefore))

        /*
         * 最近跳过（2026-11-20 用户纠正：是**最近 10 条跳过记录**，不是 Top10）。
         *
         * 上一版做成「聚合前十名应用」是理解错了 —— 用户要看的是「刚才都跳了什么」，
         * 按时间倒序取前 10 条（records 本身就最新在前，见 SkipService.handleSkip）。
         * 每行：图标 + 应用名 + 类别，右侧相对时间。
         */
        SectionHeader("最近跳过", hint = "最近 10 条记录")
        // 标题与卡片之间留 ≥18px（6dp≈21px）——原来是紧贴的，显得局促
        Spacer(Modifier.height(LsSpace.groupAfter))
        // 最近跳过：恢复白卡（2026-11-21 用户反馈「改丑了」）
        LSCard(padding = 0.dp, radius = 26.dp) {
            if (recentRecords.isEmpty()) {
                Text(
                    "暂无跳过记录",
                    fontSize = 12.sp,
                    color = c.textTertiary,
                    modifier = Modifier.padding(16.dp)
                )
            } else {
                recentRecords.forEachIndexed { idx, rec ->
                    val groupLabel = remember(rec, repo?.loaded, repo?.gkdVersion, learnedRules, userRules) {
                        val currentGroup = if (rec.groupName.isNotEmpty()) null else
                            (repo?.gkdByApp?.get(rec.pkg).orEmpty().asSequence() +
                                repo?.gkdGlobal.orEmpty().asSequence() +
                                learnedRules.asSequence().filter { it.pkg == rec.pkg } +
                                userRules.asSequence().filter { it.pkg == rec.pkg })
                                .firstOrNull { it.id == rec.ruleId }?.groupName
                        rec.groupLabel(currentGroup)
                    }
                    if (idx > 0) {
                        LSHorizontalDivider(Modifier.padding(start = 62.dp, end = 16.dp))
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TopAppIcon(rec.pkg)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                rec.appName.ifEmpty { rec.pkg },
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = c.textPrimary,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                groupLabel,
                                fontSize = 11.sp,
                                color = c.textTertiary,
                                maxLines = 1
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(
                            formatAgo(rec.time),
                            fontSize = 11.sp,
                            color = c.textTertiary
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(LsSpace.card))

        // 底部导航是覆盖层, 留出胶囊高度, 免得最后一张卡片被压住
        Spacer(Modifier.height(LsSpace.navClearance))
    }

    // 扫描节奏微调弹窗已移除：扫描间隔 / 扫描窗口 / 节点上限统一固定，
    // 不再暴露给用户，也不再允许修改。

    if (showPermDialog && missingPerms.isNotEmpty()) {
        Surface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                /* 底部导航是浮岛，给它让出高度，面板不能压住导航 */
                .padding(bottom = 124.dp),
            shape = RoundedCornerShape(18.dp),
            color = c.card,
            border = BorderStroke(1.dp, c.accent.copy(alpha = 0.35f)),
            shadowElevation = 8.dp
        ) {
            Column(Modifier.padding(16.dp)) {
                Text(
                    "运行权限不完整",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = c.textPrimary
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "还差这些设置：" +
                        missingPerms.joinToString("") { "\n\u00b7 $it" } +
                        "\n\n返回后，状态会自动更新。",
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = c.textSecondary
                )
                Spacer(Modifier.height(14.dp))
                /*
                 * C17 双胶囊（2026-11-22 用户反馈「权限不完整的按钮没有同步改成
                 * C17 样式」）。原来是两个贴右的 Material TextButton，和弹窗、
                 * 设置页那一套胶囊完全不搭。
                 * 现在按 LsAlertDialog 的规格：等宽、48dp 高、全圆角，
                 * 左「稍后」用中性灰底，右「去设置」用品牌绿浅底。
                 */
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(RoundedCornerShape(50))
                            .background(c.neutralPillBg)
                            .clickable {
                                showPermDialog = false
                                permDialogDismissed = true
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text("稍后", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = c.textSecondary)
                    }
                    Box(
                        Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(RoundedCornerShape(50))
                            .background(c.accent.copy(alpha = 0.14f))
                            .clickable {
                                showPermDialog = false
                                when {
                                    authorized == false && !silent -> openAccessibilitySettings(context)
                                    batteryOk == false -> requestBatteryWhitelist(context)
                                    else -> Unit
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text("去设置", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = c.accentText)
                    }
                }
            }
        }
    }
    }

}

/** 修改跳过提示语 */
@Composable
/**
 * 修改跳过提示语。
 *
 * internal：设置页（AboutPage）的「跳过提示」卡也用它 ——
 * 提示卡 2026-11-20 从首页迁到设置页，编辑弹窗跟着共用一份，不复制两份 UI。
 */
internal fun ToastTextDialog(settings: Settings, onDismiss: () -> Unit, onSaved: (String) -> Unit) {
    val c = ls
    var text by remember { mutableStateOf(settings.toastText) }
    LsAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("修改跳过提示", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.textPrimary) },
        text = {
            OutlinedTextField(
                shape = RoundedCornerShape(14.dp),
                /*
                 * 描边用品牌绿（2026-11-21 用户要求「描边是发光的，而不是灰色」）：
                 * 未聚焦时淡绿，聚焦时实绿；底色仍是卡片白。
                 */
                colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = ls.accent,
                    unfocusedBorderColor = ls.accent.copy(alpha = 0.35f),
                    focusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                    unfocusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                    cursorColor = ls.accent
                ),
                value = text,
                onValueChange = { text = it },
                placeholder = {
                    Text(
                        com.sheepskip.app.data.Settings.TOAST_DEFAULT,
                        fontSize = 13.sp, color = c.textTertiary
                    )
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = {
                val v = text.trim().ifEmpty { com.sheepskip.app.data.Settings.TOAST_DEFAULT }
                settings.toastText = v
                onSaved(v)
                onDismiss()
            }) { Text("保存", color = c.accentText) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("算了", color = c.textSecondary) } }
    )
}

/** 扫描节奏微调 */
@Composable
private fun ScanDialog(settings: Settings, onDismiss: () -> Unit) {
    val c = ls
    var interval by remember { mutableStateOf(settings.scanIntervalMs) }
    var limit by remember { mutableStateOf(settings.nodeLimit) }
    var window by remember { mutableStateOf(settings.scanWindowSec) }
    LsAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("扫描节奏", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.textPrimary) },
        text = {
            Column {
                Text("扫描间隔", fontSize = 12.sp, color = c.textSecondary)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(33 to "灵敏", 120 to "标准", 300 to "省电（默认）").forEach { (v, label) ->
                        ChoiceChip(label, interval == v, {
                            interval = v
                            settings.scanIntervalMs = v
                        })
                    }
                }
                Spacer(Modifier.height(16.dp))
                Text("扫描窗口", fontSize = 12.sp, color = c.textSecondary)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(5, 10, 15).forEach { v ->
                        val label = if (v == Settings.SCAN_WINDOW_DEFAULT) "${v}s（默认）" else "${v}s"
                        ChoiceChip(label, window == v, {
                            window = v
                            settings.scanWindowSec = v
                        })
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "打开应用后只在前 ${window} 秒内主动扫描，开屏广告和首屏弹窗基本都在这段时间出完。" +
                        "之后不再主动扫描，只响应新弹出的窗口。",
                    fontSize = 12.5.sp,
                    lineHeight = 19.sp,
                    color = c.textSecondary
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "从后台切回应用（间隔超过 20 秒）会重新开一次窗口 —— " +
                        "B站、酷安这类应用回到前台时会再弹一次全屏广告。",
                    fontSize = 12.5.sp,
                    lineHeight = 19.sp,
                    color = c.textSecondary
                )
                Spacer(Modifier.height(16.dp))
                Text("节点上限", fontSize = 12.sp, color = c.textSecondary)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(200, 300, 500, 600).forEach { v ->
                        val label = if (v == Settings.NODE_LIMIT_DEFAULT) "$v（默认）" else "$v"
                        ChoiceChip(label, limit == v, {
                            limit = v
                            settings.nodeLimit = v
                        })
                    }
                }
                Spacer(Modifier.height(14.dp))
                Text(
                    "「灵敏」只在扫描窗口内有区别，窗口外统一按 300ms 巡检 —— 那时已经没有广告可跳了。" +
                        "数值越大，越耗性能和电量：间隔越小抓得越勤，节点上限越大每次读得越多。" +
                        "日常觉得卡就往下调，某应用总是匹配不到再往上加。",
                    fontSize = 11.5.sp,
                    color = c.textTertiary
                )
            }
        },
        confirmButton = { TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = onDismiss) { Text("完成", color = c.accentText) } }
    )
}

/**
 * 厂商识别。
 *
 * 无障碍本身是 Android 标准 API，四家都能跑；真正不同的是**设置入口的分层**：
 * 小米藏在「更多设置」下、vivo 在「快捷与辅助」下、荣耀叫「辅助功能」、
 * ColorOS 在「其他设置 → 辅助功能」。文案写错一层，用户就翻不到。
 * 2026-11-08 按各家官方路径补齐。
 */
/** 订阅数据卡的单个 Top 应用（包名 / 展示名 / 跳过次数） */
private data class TopApp(val pkg: String, val name: String, val count: Int)

/**
 * Top 应用图标。
 *
 * 与列表页 AppRow 同一条按需加载路径：组合期只查内存 LRU，
 * 未命中才在 IO 线程读磁盘解码这一张 —— 不在组合线程做 IO。
 */
@Composable
private fun TopAppIcon(pkg: String) {
    // 2026-11-22：逻辑提到公共层 AppIcon（记录页也用它），这里只保留入口，
    // 免得同一套「LRU → IO 线程加载」写两份、以后改一处漏一处。
    com.sheepskip.app.ui.AppIcon(pkg = pkg, size = 40.dp, radius = 12.dp)
}

/**
 * 相对时间（刚刚 / x 分钟前 / x 小时前 / 具体日期）。
 *
 * 最近跳过列表用：这十有八九是刚刚发生的事，绝对时间反而要多读一遍才能换算。
 * 超过一天就退回「MM-dd HH:mm」——再往前，相对时间（比如「3 天前」）也没意义了。
 */
private fun formatAgo(t: Long): String {
    val now = System.currentTimeMillis()
    val d = (now - t).coerceAtLeast(0)
    return when {
        d < 60_000L -> "刚刚"
        d < 3_600_000L -> "${d / 60_000L} 分钟前"
        d < 86_400_000L -> "${d / 3_600_000L} 小时前"
        else -> java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(t))
    }
}
