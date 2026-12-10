package com.sheepskip.app.ui.pages

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.SkipService
import com.sheepskip.app.data.*
import com.sheepskip.app.engine.*
import com.sheepskip.app.ui.LsAlertDialog
import com.sheepskip.app.ui.*
import com.sheepskip.app.ui.theme.LsSpace
import com.sheepskip.app.ui.theme.ls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

@Composable
fun RulesPage(
    settings: Settings,
    repo: RuleRepository,
    store: Store,
    onOpenSplashLabels: () -> Unit,
    onOpenAiAssistant: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    SubscribeSettings(settings)
    val c = ls
    val rulesLoaded by AppState.rulesLoaded.collectAsState()
    val active by repo.activeSubscription.collectAsState()
    val bundled = remember(context) { SubscriptionClient.bundledIdentity(context) }
    val stats = remember(rulesLoaded, active) { repo.stats() }
    val pending by AppState.pendingLearns.collectAsState()
    val learned by AppState.learnedRules.collectAsState()
    val userRules by AppState.userRules.collectAsState()
    val ruleCount by AppState.ruleCount.collectAsState()
    val localRuleError by Store.localRulesError.collectAsState()
    var showAddDialog by remember { mutableStateOf(false) }
    var showWhitelistDialog by remember { mutableStateOf(false) }
    var showLibraryDialog by remember { mutableStateOf(false) }
    var installedApps by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    /*
     * 白名单里有几条, 只算**装了的**应用。
     *
     * 默认名单按包名写死 (微信、相机、相册…), 里面难免有本机没装的 ——
     * 直接报存储里的大小会出现「这里写 11 个，应用列表里只找得到 6 个」,
     * 两个地方口径不一样，用户会以为丢了。
     */
    val whitelistCount = remember(settings.revision.intValue, installedApps, rulesLoaded) {
        installedApps.count { settings.isWhitelisted(it.first) }
    }


    // 备份与恢复
    val backup = remember { RuleBackup(context) }
    var backupMsg by remember { mutableStateOf("") }
    var pendingImportText by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    // 导出: SAF 创建文件
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data ?: return@rememberLauncherForActivityResult
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val summary = backup.writeDocument(uri, store.nativeRulesText(), settings)
                    "已导出 ${summary.learned + summary.user} 条规则"
                } catch (e: Exception) {
                    "导出失败：${e.message ?: "未知错误"}"
                }
            }
            backupMsg = res
        }
    }

    // 导入: SAF 打开文件
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data ?: return@rememberLauncherForActivityResult
        scope.launch {
            val read = withContext(Dispatchers.IO) { runCatching { backup.readDocument(uri) } }
            read.onSuccess { pendingImportText = it }
                .onFailure { backupMsg = "读取文件失败：${it.message ?: "未知错误"}" }
        }
    }

    fun launchExport() {
        exportLauncher.launch(
            Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = RuleBackup.MIME
                putExtra(Intent.EXTRA_TITLE, backup.suggestedFileName())
            }
        )
    }

    fun launchImport() {
        importLauncher.launch(
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
        )
    }

    LaunchedEffect(Unit) {
        installedApps = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            pm.getInstalledApplications(0)
                .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
                .map { it.packageName to pm.getApplicationLabel(it).toString() }
                .sortedBy { it.second }
        }
    }

    fun reloadAll() {
        val learnedList = store.loadLearnedRules()
        val userList = store.loadUserRules()
        AppState.learnedRules.value = learnedList
        AppState.userRules.value = userList
        AppState.pendingLearns.value = store.loadPending()
        com.sheepskip.app.priv.AutomationRuntime.reloadCurrentRules()
        AppState.ruleCount.value = repo.effectiveCount(
            settings.gkdSplash, settings.gkdPopup, settings.gkdInapp, settings.lttEnabled,
            learnedList, userList
        )
        AppState.coveredApps.value = repo.coveredApps(learnedList, userList)
    }

    // 学到的规则按应用聚合
    val learnedByApp = remember(learned) {
        learned.groupBy { it.appName.ifEmpty { it.pkg } }
            .map { (k, v) -> k to v.size }
            .sortedByDescending { it.second }
    }

    Box(modifier = modifier.fillMaxSize()) {
        /*
         * 顶部让位统一（2026-11-20 用户反馈「规则页标题位置和设置页不一致」）：
         * 原来自带 top=12dp 的 contentPadding + PageHeader 内部的 inset，
         * 等于让了两次，标题比设置页低二十多 dp。现在只由 contentPadding 让一次，
         * PageHeader 传 insetTop = false。
         */
        val statusTop = androidx.compose.foundation.layout.WindowInsets.statusBars
            .asPaddingValues().calculateTopPadding()
        LazyColumn(
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = statusTop + com.sheepskip.app.ui.theme.LsSpace.statusGlass,
                bottom = 110.dp
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item { PageHeader("规则", "默认走规则匹配，再全局兜底", insetTop = false) }
            /* 2026-12-09：暂时隐藏 AI 规则助手入口，保留实现以便后续恢复。
            item {
                LSCard {
                    SettingRow(
                        title = "AI 规则助手",
                        subtitle = "采集节点、生成草稿，审阅后确认启用",
                        onClick = onOpenAiAssistant,
                        trailing = { Text("›", fontSize = 22.sp, color = c.textTertiary) }
                    )
                }
            }
            */

            item {
                SectionHeader("规则来源", trailing = {
                    Text("当前生效 $ruleCount 条", fontSize = 12.sp, color = c.accentText)
                })
            }

            // GKD 规则订阅：内置基线与实际叠加的下载订阅分别标注。
            item {
                var checkResult by remember { mutableStateOf<String?>(null) }
                var showSourceEdit by remember { mutableStateOf(false) }
                LSCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("规则订阅", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = c.textPrimary)
                        Spacer(Modifier.width(8.dp))
                        TinyBadge("仅供学习测试")
                        Spacer(Modifier.weight(1f))
                        // 右侧「检查更新」：胶囊按钮，与首页/设置页的 GreenPill 同一形态
                        val scope = rememberCoroutineScope()
                        var checking by remember { mutableStateOf(false) }
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(c.accent.copy(alpha = 0.12f))
                                .clickable(enabled = !checking) {
                                    checking = true
                                    checkResult = "正在检查…"
                                    scope.launch {
                                        /*
                                         * 真实联网检查（2026-11-20，按 2.0 设计文档：联网仅用于订阅与版本更新）。
                                         * 成功后 reload，引擎立刻用上新规则，不需要重启应用。
                                         */
                                        /*
                                         * 用页面传入的主 Settings 实例（2026-11-22）：
                                         * 自建实例的 revision 不订阅主实例，而且每次点击都新建一个对象。
                                         */
                                        val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                            com.sheepskip.app.engine.SubscriptionClient.refresh(
                                                context, settings.subUrl, settings.subUrlBackup
                                            )
                                        }
                                        checkResult = res.message
                                        checking = false
                                        if (res.updated) {
                                            repo.reload()
                                            com.sheepskip.app.priv.AutomationRuntime.reloadCurrentRules()
                                        }
                                    }
                                }
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(if (checking) "检查中…" else "检查更新", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = c.accentText)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    /*
                     * 统计行：按 GKD 订阅页的排法（应用数 / 规则数 / 全局规则数）。
                     * 数字全部取运行时加载结果，不写死。
                     */
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        @androidx.compose.runtime.Composable
                        fun stat(v: String, label: String) {
                            Row(verticalAlignment = Alignment.Bottom) {
                                Text(v, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = c.textPrimary)
                                Spacer(Modifier.width(3.dp))
                                Text(label, fontSize = 10.sp, color = c.textTertiary, modifier = Modifier.padding(bottom = 2.dp))
                            }
                        }
                        stat("${stats.gkdApps}", "应用")
                        stat("${stats.gkdSplash + stats.gkdPopup + stats.gkdInapp}", "规则")
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        listOfNotNull(
                            bundled?.let { "内置订阅 · id${it.id} · v${it.version}" },
                            active?.let { "下载订阅 · id${it.id} · v${it.version}" }
                        ).joinToString("\n").ifEmpty { "订阅信息暂不可用" },
                        fontSize = 12.sp,
                        color = c.textSecondary
                    )
                    Spacer(Modifier.height(4.dp))
                    /*
                     * 订阅源可编辑（2026-11-23 用户要求）。
                     *
                     * 之前地址只由服务端下发、界面不显示也不让改 —— 上游镜像挂了
                     * 用户只能干等。现在主链接、备用链接都能自己填，检查更新时
                     * 主链接失败会自动落到备用链接。
                     */
                    Text(
                        if (settings.subUrlBackup.isBlank()) "修改订阅源" else "修改订阅源 · 已配备用",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.accentText,
                        /*
                         * 横向不留 padding（2026-11-24 用户反馈「左边距太大」）。
                         *
                         * 原来 clickable 里侧还有 10dp 横向 padding，文字就被推进去 10dp，
                         * 比同列的「1012 应用」明显多缩一截。这里只留纵向 padding 撑触摸区，
                         * 文字起始位置与上方几行对齐。
                         */
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .clickable { showSourceEdit = true }
                            .padding(vertical = 5.dp)
                    )
                    /*
                     * 这里原来显示「订阅链接：https://…」。
                     * 2026-11-22 用户要求取消显示：订阅地址改为在服务端 JSON 里下发
                     * （见 UpdateChecker 的 sub_url 同步），界面上再摆一条长链接
                     * 既占地方、又容易被截图带出去。
                     */
                    checkResult?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(it, fontSize = 12.sp, color = c.accentText)
                    }
                    /*
                     * 这里以前是三档粗分类开关（开屏类 / 弹窗类 / 应用内）。
                     * 它们与详情页的十一个类型开关语义重叠, 而且会互相打架: 详情页写着
                     * 「更新提示 2 条规则」、开关也开着, 却因为这里关着一条都不跑, 界面上
                     * 看不出原因（实测踩过: cat_gkd_popup=false）。
                     * 现在这两个开关已废弃恒为 true, 留着只是两个点了没反应的假开关,
                     * 所以整块删掉, 换成一句话说明真闸在哪。
                     */
                    Spacer(Modifier.height(2.dp))
                }
                /*
                 * 订阅源编辑弹窗（2026-11-23）。
                 *
                 * 两个输入框：主链接、备用链接（主链接失败时自动尝试）。
                 * 保存只写设置，不自动联网 —— 用户改完自己点「检查更新」即可，
                 * 避免在弹窗关闭瞬间触发一次请求、结果还没地方显示。
                 */
                if (showSourceEdit) {
                    var primaryInput by remember { mutableStateOf(settings.subUrl) }
                    var backupInput by remember { mutableStateOf(settings.subUrlBackup) }
                    LsAlertDialog(
                        onDismissRequest = { showSourceEdit = false },
                        title = { Text("订阅源", fontSize = 18.sp, fontWeight = FontWeight.Bold) },
                        text = {
                            Column {
                                Text(
                                    "主链接",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = c.textSecondary
                                )
                                Spacer(Modifier.height(4.dp))
                                OutlinedTextField(
                                    value = primaryInput,
                                    onValueChange = { primaryInput = it },
                                    singleLine = false,
                                    maxLines = 3,
                                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(Modifier.height(12.dp))
                                Text(
                                    "备用链接（主链接访问失败时自动尝试）",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = c.textSecondary
                                )
                                Spacer(Modifier.height(4.dp))
                                OutlinedTextField(
                                    value = backupInput,
                                    onValueChange = { backupInput = it },
                                    singleLine = false,
                                    maxLines = 3,
                                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    "留空表示不启用备用源。改完点「检查更新」立即拉取。",
                                    fontSize = 11.sp,
                                    color = c.textTertiary
                                )
                            }
                        },
                        /*
                         * 【2026-11-24 修「点文字没反应、点周围才行」】
                         *
                         * 原来这两个槽里放的是 TextButton —— 它自带 clickable，
                         * 而外层的 48dp 胶囊 Box 也有一层 clickable：
                         *   · 点到文字 → 被内层 TextButton 吃掉（它的点击区只有文字那么大）
                         *   · 点到胶囊边缘 → 落到外层 Box，但外层没拿到动作，
                         *     取消位只会关弹窗、确认位什么都不做
                         * 用户看到的就是「恢复默认点文字没反应，点文字外围却可以」。
                         *
                         * 按 LsAlertDialog 的设计（onDismissClick / onConfirm）改成纯文本，
                         * 整个胶囊绑同一个动作。
                         */
                        onDismissClick = {
                            primaryInput = Settings.DEFAULT_SUB_URL
                            backupInput = Settings.DEFAULT_SUB_URL_BACKUP
                            checkResult = "已填入默认订阅源，点「保存」生效"
                        },
                        onConfirm = {
                            val pUrl = primaryInput.trim()
                            val bUrl = backupInput.trim()
                            if (pUrl.isNotEmpty()) settings.subUrl = pUrl
                            settings.subUrlBackup = bUrl
                            checkResult = "订阅源已保存"
                            showSourceEdit = false
                        },
                        dismissButton = {
                            Text(
                                "恢复默认",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = c.textSecondary
                            )
                        },
                        confirmButton = {
                            Text(
                                "保存",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                color = c.accentText
                            )
                        }
                    )
                }
            }

            // ---- 全屏品牌广告（通用兜底） ----
            item {
                LSCard {
                    /*
                     * 开关就放在标题这一行。
                     *
                     * 原来标题下面还有一行 SettingRow（「启用全屏品牌广告兜底」+ 副标题），
                     * 和卡片开头的标题/徽章/说明重复了一遍，用户明确要求合并成一行。
                     */
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "全局开屏广告", fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                            color = c.textPrimary
                        )
                        Spacer(Modifier.width(8.dp))
                        TinyBadge("默认启用")
                        Spacer(Modifier.weight(1f))
                        LSSwitch(checked = settings.fallbackEnabled) {
                            settings.fallbackEnabled = it
                            reloadAll()
                        }
                    }
                    Spacer(Modifier.height(5.dp))
                    Text(
                        "结合文案、控件和页面特征识别开屏广告，也支持有结构特征的无文字按钮。",
                        fontSize = 12.5.sp,
                        lineHeight = 19.sp,
                        color = c.textSecondary
                    )
                    Spacer(Modifier.height(8.dp))
                    LSHorizontalDivider()
                    val customCount = remember(settings.revision.intValue) { settings.customSplashLabels().size }
                    SettingRow(
                        title = "开屏跳过文案",
                        subtitle = "跳过、skip、广告 · 已自定义 $customCount 条",
                        onClick = onOpenSplashLabels,
                        trailing = { Text("›", fontSize = 16.sp, color = c.textTertiary) }
                    )
                }
            }

            // ---- 手动添加规则 ----
            item {
                LSCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("手动添加规则", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = c.textPrimary)
                        Spacer(Modifier.width(8.dp))
                        TinyBadge("自定义")
                    }
                    Spacer(Modifier.height(5.dp))
                    Text(
                        "${userRules.size} 条 · ${userRules.map { it.pkg }.distinct().size} 个应用 · 自定义",
                        fontSize = 12.sp,
                        color = c.textSecondary
                    )
                    Spacer(Modifier.height(4.dp))
                    if (userRules.isEmpty()) {
                        Text("还没有手动规则，点下方按钮添加", fontSize = 11.5.sp, color = c.textTertiary)
                    }
                }
            }

            // ---- 备份与恢复 ----
            item {
                SectionHeader("备份与恢复", hint = "导出到本地文件")
            }
            item {
                /*
                 * 改用 SettingRow 结构（2026-11-20 用户反馈「行距和左边距不统一」）：
                 * 原来这里是 16sp 标题 + 5dp 间距的自定义排版，与同页「应用白名单」卡
                 * 的 SettingRow（15sp 标题 + 2dp 间距 + 10dp 行内上下留白）不是一套。
                 * 现在两张卡同构，左边距与行距自然一致。
                 */
                LSCard {
                    SettingRow(
                        title = "导出为 JSON 文件",
                        subtitle = "自学习 ${learned.size} 条 · 手动 ${userRules.size} 条 · 含开关配置",
                        trailing = {
                            GreenPill("导出", small = true, onClick = { launchExport() })
                        }
                    )
                    LSHorizontalDivider()
                    SettingRow(
                        title = "导入恢复",
                        subtitle = "支持牛跳跳备份、GKD 原生规则与李跳跳导出",
                        trailing = {
                            OutlinePill("导入", small = true, onClick = { launchImport() })
                        }
                    )
                    if (localRuleError != null) {
                        Text("本地规则未更新：$localRuleError\n原文件已保留；有可用旧快照时继续使用旧快照。", fontSize = 11.5.sp, color = c.textSecondary)
                    }
                    if (backupMsg.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(backupMsg, fontSize = 11.5.sp, color = c.textTertiary)
                    }
                }
            }

            // ---- 牛跳跳学习 ----
            item {
                LSCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("牛跳跳学习", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = c.textPrimary)
                        Spacer(Modifier.width(8.dp))
                        TinyBadge("自动")
                    }
                    Spacer(Modifier.height(5.dp))
                    Text(
                        "${learned.size} 条 · ${learnedByApp.size} 个应用 · 订阅规则 + 牛跳跳学习",
                        fontSize = 12.sp,
                        color = c.textSecondary
                    )
                    if (learnedByApp.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        learnedByApp.take(10).forEach { (app, cnt) ->
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                StatusDot(true)
                                Spacer(Modifier.width(8.dp))
                                Text(app, fontSize = 13.sp, color = c.textPrimary, modifier = Modifier.weight(1f))
                                Text("$cnt", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = c.textSecondary)
                            }
                        }
                    }
                }
            }

            // ---- 通过规则库学习 ----
            item {
                AddActionButton("通过规则库学习") { showLibraryDialog = true }
            }

            /*
             * ---- 应用白名单 ----
             *
             * 白名单是「这个应用我完全不想被碰」, 和「关掉开关」不是一回事 (见详情页说明)。
             * 单独列一个入口, 是因为它是**唯一**一个跨应用、需要集中查看与撤销的名单 ——
             * 分散在每个应用的详情页里, 用户加过哪些根本记不住。
             */
            item {
                Spacer(Modifier.height(4.dp))
                SectionHeader("应用白名单", hint = "引擎完全不介入")
            }
            item {
                LSCard {
                    SettingRow(
                        title = "白名单应用",
                        subtitle = "在应用中加入白名单后，会显示在此",
                        onClick = { showWhitelistDialog = true },
                        trailing = {
                            Text(
                                if (whitelistCount > 0) "$whitelistCount 个 ›" else "›",
                                fontSize = 13.sp,
                                color = c.textTertiary
                            )
                        }
                    )
                }
            }

            /* 2026-12-09：暂时隐藏学习模式录制及其待确认界面，已有规则管理继续保留。
            // ---- 学习模式 ----
            item {
                Spacer(Modifier.height(4.dp))
                SectionHeader("学习模式", hint = "只有点「开始」才记录")
            }
            item {
                LSCard {
                    /*
                     * 录制学习是**唯一**的学习入口（2026-11-11 按用户要求）。
                     *
                     * 原来的「自动学习」由引擎猜场景后布防，用户碰巧点一下就被记成候选，
                     * 「允许」「底部 tab」这类正常点击会混进来，确认后变成乱点规则。
                     * 现在因果顺序反过来：用户点「开始」→ 引擎记录 → 回来逐条确认。
                     * 噪声由用户在确认环节筛掉，不靠引擎猜。
                     */
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "录制学习",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = c.textPrimary
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                if (settings.captureEnabled) {
                                    val who = installedApps
                                        .firstOrNull { it.first == settings.capturePkg }?.second
                                        ?: settings.capturePkg.ifEmpty { "等你切到目标应用" }
                                    "录制中 · $who · 已录 ${settings.captureCount} 条"
                                } else {
                                    "打开后去目标应用里正常操作，点过的按钮会记下来，回来逐条确认"
                                },
                                fontSize = 11.sp,
                                color = if (settings.captureEnabled) c.accentText else c.textSecondary,
                                lineHeight = 15.sp
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        if (settings.captureEnabled) {
                            OutlinePill("停止", small = true, onClick = {
                                val engine = SkipService.instance?.engine
                                if (engine == null) {
                                    android.widget.Toast
                                        .makeText(context, "无障碍服务没开，录制本来也没在跑", android.widget.Toast.LENGTH_SHORT)
                                        .show()
                                    settings.captureEnabled = false
                                } else {
                                    engine.stopCapture("用户停止")
                                }
                            })
                        } else {
                            GreenPill("开始", small = true, onClick = {
                                val engine = SkipService.instance?.engine
                                if (engine == null) {
                                    android.widget.Toast
                                        .makeText(context, "先开启无障碍服务再录", android.widget.Toast.LENGTH_SHORT)
                                        .show()
                                } else {
                                    engine.startCapture("")
                                    android.widget.Toast
                                        .makeText(context, "开始录制，切到目标应用操作即可", android.widget.Toast.LENGTH_SHORT)
                                        .show()
                                }
                            })
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "已学习 ${learned.size} 条，${pending.size} 条待确认",
                            fontSize = 12.sp,
                            color = c.textSecondary
                        )
                        Spacer(Modifier.weight(1f))
                        OutlinePill("清空", small = true, onClick = {
                            runCatching {
                                store.saveLearnedRules(emptyList())
                                store.savePending(emptyList())
                                settings.captureCount = 0
                                reloadAll()
                            }.onFailure { backupMsg = "保存失败：${it.message}" }
                        })
                    }
                }
            }

            // 待确认候选
            if (pending.isNotEmpty()) {
                item {
                    Text(
                        "待确认 (选择匹配方式后记住)",
                        fontSize = 12.sp,
                        color = Color(0xFFFF9500),
                        modifier = Modifier.padding(start = 4.dp, top = 4.dp)
                    )
                }
                items(pending.size) { idx ->
                    val cand = pending[idx]
                    LSCard() {
                        Text(cand.appName, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.textPrimary)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            buildString {
                                append(
                                    com.sheepskip.app.engine.SkipType.of(cand.skipType)?.label ?: "开屏广告"
                                )
                                // 录制是按顺序点的，把「第几步」显示出来，用户才知道要不要一起记住
                                if (cand.step > 0) append(" · 第 ${cand.step} 步")
                                append(" · ")
                                cand.text?.let { append("文案「$it」") }
                                cand.vid?.let { if (length > 0 && !endsWith(" · ")) append(" · "); append("ID $it") }
                                if (endsWith(" · ")) append("区域 ${cand.bounds.joinToString()}")
                            },
                            fontSize = 11.sp,
                            color = c.textSecondary
                        )
                        Spacer(Modifier.height(8.dp))
                        val strategies = listOf(
                            LearnStrategy.TEXT to "文案精确",
                            LearnStrategy.TEXT_CONTAINS to "文案模糊",
                            LearnStrategy.VIEW_ID to "控件ID",
                            LearnStrategy.REGION to "控件类型",
                            LearnStrategy.STRUCTURE to "结构位置"
                        ).filter { (s, _) ->
                            when (s) {
                                LearnStrategy.TEXT, LearnStrategy.TEXT_CONTAINS -> cand.text != null
                                // 只认短名：完整 id 里可能是 0_resource_name_obfuscated 这类混淆值，
                                // 拿它写规则会在整个应用里到处命中（见 RuleEngine.buildCandidate）
                                LearnStrategy.VIEW_ID -> cand.vid != null
                                else -> true
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            strategies.forEach { (s, label) ->
                                ChoiceChip(label, cand.strategy == s, {
                                    val list = store.loadPending().toMutableList()
                                    val item = list.find { it.time == cand.time } ?: return@ChoiceChip
                                    item.strategy = s
                                    store.savePending(list)
                                    AppState.pendingLearns.value = list
                                })
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        /*
                         * 跳过方式。
                         *
                         * 加这一行是因为录制模式暴露出一类以前看不见的情况：用户是**按返回键**
                         * 把弹窗关掉的，那个界面上根本没有可点的关闭按钮。无障碍里没有
                         * 「返回键按下」这种事件，采集不到，只能在这里由用户指认一次。
                         */
                        Text("跳过方式", fontSize = 10.sp, color = c.textTertiary)
                        Spacer(Modifier.height(4.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(
                                ActionKind.CLICK to "点击",
                                ActionKind.BACK to "返回"
                            ).forEach { (k, label) ->
                                ChoiceChip(label, cand.actionKind == k, {
                                    val list = store.loadPending().toMutableList()
                                    val item = list.find { it.time == cand.time } ?: return@ChoiceChip
                                    item.actionKind = k
                                    store.savePending(list)
                                    AppState.pendingLearns.value = list
                                })
                            }
                        }
                        /*
                         * 两步广告的顺序提示。
                         *
                         * 第 2 步的规则带 preKeys，必须等第 1 步真的成功过才会执行；
                         * 只记第 2 步、把第 1 步忽略掉，它就会一直等一个不会来的前置，
                         * 用户会以为「记住了但没效果」。这里把因果关系写在确认按钮上方。
                         */
                        if (cand.step > 1) {
                            Text(
                                "第 ${cand.step} 步会等第 ${cand.step - 1} 步成功后自动接着点，请一起记住前面的步骤",
                                fontSize = 10.sp,
                                color = c.accentText,
                                lineHeight = 14.sp
                            )
                            Spacer(Modifier.height(6.dp))
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            GreenPill("记住它", small = true, onClick = {
                                val learnedList = store.loadLearnedRules().toMutableList()
                                val rule = SkipService.instance?.engine?.candidateToRule(cand, learnedList.size)
                                if (rule != null) {
                                    learnedList.add(rule)
                                    val saved = runCatching { store.saveLearnedRules(learnedList) }
                                    if (saved.isFailure) {
                                        backupMsg = "保存失败：${saved.exceptionOrNull()?.message}"
                                        return@GreenPill
                                    }
                                }
                                store.savePending(store.loadPending().filter { it.time != cand.time })
                                reloadAll()
                            })
                            OutlinePill("忽略", small = true, onClick = {
                                store.savePending(store.loadPending().filter { it.time != cand.time })
                                AppState.pendingLearns.value = store.loadPending()
                            })
                        }
                    }
                }
            }

            */

            // 已学习规则
            if (learned.isNotEmpty()) {
                item {
                    Text("学习 · 规则推荐", fontSize = 12.sp, color = c.textSecondary, modifier = Modifier.padding(start = 4.dp, top = 4.dp))
                }
                items(learned.size) { idx ->
                    val r = learned[idx]
                    LSCard() {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(r.appName.ifEmpty { r.pkg }, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.textPrimary)
                                Text("${r.note} · ${r.matchSelector}", fontSize = 11.sp, color = c.textTertiary, maxLines = 1)
                            }
                            IconButton(onClick = {
                                runCatching {
                                    store.saveLearnedRules(store.loadLearnedRules().filter { it.id != r.id })
                                    reloadAll()
                                }.onFailure { backupMsg = "删除失败：${it.message}" }
                            }) {
                                Icon(Icons.Filled.Delete, null, tint = c.textTertiary)
                            }
                        }
                    }
                }
            }

            // ---- 手动添加规则入口 ----
            item {
                Spacer(Modifier.height(2.dp))
                AddActionButton("手动添加规则") { showAddDialog = true }
            }
        }
    }

    if (showAddDialog) {
        AddRuleDialog(
            apps = installedApps,
            onDismiss = { showAddDialog = false },
            onSave = save@{ rule ->
                rule.compile()
                if (!rule.valid) {
                    android.widget.Toast.makeText(context, "规则无效，未保存", android.widget.Toast.LENGTH_SHORT).show()
                    return@save
                }
                try {
                    store.upsertUserRule(rule)
                } catch (e: Exception) {
                    com.sheepskip.app.data.RunLog.w("MANUAL_RULE save failed pkg=${rule.pkg}", e)
                    android.widget.Toast.makeText(context, "保存规则失败，请重试", android.widget.Toast.LENGTH_SHORT).show()
                    return@save
                }
                repo.reloadLocal()
                reloadAll()
                showAddDialog = false
            }
        )
    }

    if (showLibraryDialog) {
        RuleLibraryDialog(
            repo = repo,
            settings = settings,
            nameOf = remember(installedApps) { installedApps.toMap() },
            onDismiss = { showLibraryDialog = false },
            onChanged = { reloadAll() }
        )
    }

    if (showWhitelistDialog) {
        WhitelistDialog(
            settings = settings,
            nameOf = remember(installedApps) { installedApps.toMap() },
            onDismiss = { showWhitelistDialog = false },
            onChanged = { reloadAll() }
        )
    }

    // 导入确认
    val importText = pendingImportText
    if (importText != null) {
        var parsed by remember { mutableStateOf<RuleBackup.Parsed?>(null) }
        var parseErr by remember { mutableStateOf<String?>(null) }
        var acceptPartial by remember(importText) { mutableStateOf(false) }
        LaunchedEffect(importText) {
            try {
                parsed = withContext(Dispatchers.Default) {
                    backup.parseBackup(importText, installedApps.mapTo(hashSetOf()) { it.first } + repo.gkdByApp.keys)
                }
            } catch (e: Exception) {
                parseErr = e.message ?: "文件格式不正确"
            }
        }
        val p = parsed
        LsAlertDialog(
            onDismissRequest = { pendingImportText = null },
            title = { Text("导入规则", fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                if (parseErr != null) {
                    Text("无法解析该文件：$parseErr", fontSize = 13.sp, color = c.textSecondary)
                } else if (p != null) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text(
                            "可导入：\n· 自学习规则 ${p.learned.size} 条\n· 本地规则 ${p.user.size} 条\n" +
                                "\n按应用、分组 key 合并；同 key 同名组整体替换，其余原样保留。" +
                                (if (p.settings != null) "\n同时恢复备份中的分类配置。" else "\n不会更改现有分类配置。"),
                            fontSize = 13.sp, color = c.textSecondary
                        )
                        if (p.notices.isNotEmpty()) {
                            Text("\n转换说明：\n${p.notices.joinToString("\n")}", fontSize = 12.sp, color = c.textSecondary)
                        }
                        if (p.issues.isNotEmpty() || p.notices.isNotEmpty()) {
                            if (p.issues.isNotEmpty()) Text("\n以下 ${p.issues.size} 项未转换：\n${p.issues.joinToString("\n")}", fontSize = 12.sp, color = c.textSecondary)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = acceptPartial, onCheckedChange = { acceptPartial = it })
                                Text("我已了解转换说明，仅导入上述规则", fontSize = 12.sp, color = c.textSecondary)
                            }
                        }
                    }
                } else {
                    Text("解析中…", fontSize = 13.sp, color = c.textSecondary)
                }
            },
            confirmButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), 
                    onClick = {
                        val pp = p
                        if (pp != null) {
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    try {
                                        // Validate and atomically save the complete native document first.
                                        store.importNativeRules(pp.nativeRulesText)
                                        if (pp.settings != null) backup.applyBackup(pp, settings, replace = false)
                                        "已导入 ${pp.learned.size + pp.user.size} 条规则"
                                    } catch (e: Exception) {
                                        "导入失败：${e.message ?: "未知错误"}"
                                    }
                                }
                                backupMsg = res
                                pendingImportText = null
                                reloadAll()
                            }
                        } else {
                            pendingImportText = null
                        }
                    },
                    enabled = p != null && (p.learned.isNotEmpty() || p.user.isNotEmpty() || p.settings != null) &&
                        ((p.issues.isEmpty() && p.notices.isEmpty()) || acceptPartial)
                ) { Text("导入", color = c.accentText) }
            },
            dismissButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = { pendingImportText = null }) {
                    Text("取消", color = c.textSecondary)
                }
            }
        )
    }
}

/** 时间戳格式化 */
private fun fmtDate(ts: Long): String =
    java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
        .format(java.util.Date(ts))

@Composable
private fun CategoryRow(
    name: String,
    count: Int,
    checked: Boolean,
    subtitle: String? = null,
    interactive: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    val c = ls
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(if (checked) c.accent else c.textTertiary)
        )
        Spacer(Modifier.width(9.dp))
        Column {
            Text(name, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = c.textPrimary)
            if (subtitle != null) {
                Text(subtitle, fontSize = 10.sp, color = c.textTertiary)
            }
        }
        Spacer(Modifier.width(6.dp))
        Text("$count", fontSize = 12.sp, color = c.textTertiary)
        Spacer(Modifier.weight(1f))
        if (interactive) {
            LSSwitch(checked = checked, onCheckedChange = onCheckedChange)
        } else {
            LSSwitch(checked = false, interactive = false, onCheckedChange = {})
        }
    }
}

/** 规则库学习: 按应用批量启用/停用 */
/**
 * 「＋ 通过规则库学习 / ＋ 手动添加规则」共用的按钮。
 *
 * 两个入口做的是同一件事的两面 (一个从规则库抄、一个自己写), 样式必须一致 ——
 * 之前一个是实心绿药丸、一个是浅绿描边条, 看起来像两种不同性质的操作。
 */
@Composable
private fun AddActionButton(text: String, onClick: () -> Unit) {
    val c = ls
    Surface(
        modifier = Modifier.fillMaxWidth().clickable { onClick() },
        shape = RoundedCornerShape(16.dp),
        color = c.accentSoft
    ) {
        Row(
            Modifier.padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Filled.Add, null, tint = c.accentText, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(text, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = c.accentText)
        }
    }
}

/** 应用列表里的一行: 包名 + 显示名(可能为空) + 规则条数 */
private data class PkgRow(val pkg: String, val name: String, val count: Int)

/**
 * 带实时搜索的应用列表。
 *
 * 搜「应用名」和「包名」都行 —— 用户记得住「酷安」, 记不住 `com.coolapk.market`;
 * 反过来做规则时又常常按包名找。两个都匹配才不用来回切。
 */
@Composable
private fun PkgSearchList(
    rows: List<PkgRow>,
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    listHeight: androidx.compose.ui.unit.Dp,
    onPick: ((PkgRow) -> Unit)? = null,
    trailing: (@Composable (PkgRow) -> Unit)? = null
) {
    val c = ls
    val filtered = remember(rows, query) {
        val q = query.trim()
        if (q.isEmpty()) rows.take(120)
        else rows.filter {
            it.pkg.contains(q, true) || (it.name.isNotEmpty() && it.name.contains(q, true))
        }.take(120)
    }
    Column {
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = { Text(placeholder, fontSize = 13.sp, color = c.textTertiary) },
            leadingIcon = { Icon(Icons.Filled.Search, null, tint = c.textTertiary, modifier = Modifier.size(18.dp)) },
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(LsSpace.card))
        Text("${filtered.size} 个应用", fontSize = 11.sp, color = c.textTertiary)
        Spacer(Modifier.height(LsSpace.card))
        LazyColumn(Modifier.height(listHeight)) {
            items(filtered.size) { i ->
                val e = filtered[i]
                Row(
                    Modifier
                        .fillMaxWidth()
                        .then(if (onPick != null) Modifier.clickable { onPick.invoke(e) } else Modifier)
                        .padding(vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            e.name.ifEmpty { e.pkg },
                            fontSize = 13.sp,
                            color = c.textPrimary,
                            maxLines = 1
                        )
                        Text(
                            e.pkg + if (e.count > 0) " · ${e.count} 条" else "",
                            fontSize = 10.sp,
                            color = c.textTertiary,
                            maxLines = 1
                        )
                    }
                    trailing?.invoke(e)
                }
            }
        }
    }
}

@Composable
private fun WhitelistDialog(
    settings: Settings,
    nameOf: Map<String, String>,
    onDismiss: () -> Unit,
    onChanged: () -> Unit
) {
    val c = ls
    /*
     * 读一次版本号即订阅: 移出一个之后列表要立刻少一行。
     * 白名单是 Set, Compose 感知不到它内部的变化, 只能靠这个版本号。
     */
    val rev = settings.revision.intValue
    val rows = remember(rev, nameOf) {
        nameOf.keys
            // 与应用详情一致，包含系统默认免扫描及用户手动加入的应用。
            .filter { settings.isWhitelisted(it) }
            .map { PkgRow(it, nameOf[it] ?: "", 0) }
            .sortedBy { it.name }
    }
    LsAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("应用白名单", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.textPrimary) },
        text = {
            Column {
                Text(
                    "普通系统应用默认免扫描，主题、商店和浏览器等明确例外按规则处理。\n" +
                        "白名单中的应用不扫描、不跑规则；手动加入或移出只影响该应用。", 
                    fontSize = 12.5.sp,
                    lineHeight = 19.sp,
                    color = c.textSecondary
                )
                Spacer(Modifier.height(10.dp))
                if (rows.isEmpty()) {
                    Text(
                        "还没有应用加入白名单。\n在任意应用的详情页打开「加入白名单」即可。",
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = c.textSecondary
                    )
                } else {
                    LazyColumn(Modifier.height(340.dp)) {
                        items(rows.size) { i ->
                            val r = rows[i]
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        r.name.ifEmpty { r.pkg },
                                        fontSize = 13.5.sp,
                                        color = c.textPrimary,
                                        maxLines = 1
                                    )
                                    if (r.name.isNotEmpty()) {
                                        Text(r.pkg, fontSize = 10.sp, color = c.textTertiary, maxLines = 1)
                                    }
                                }
                                OutlinePill("移出", small = true, onClick = {
                                    settings.setWhitelisted(r.pkg, false)
                                    onChanged()
                                })
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = onDismiss) { Text("完成", color = c.accentText) } }
    )
}

@Composable
private fun RuleLibraryDialog(
    repo: RuleRepository,
    settings: Settings,
    nameOf: Map<String, String>,
    onDismiss: () -> Unit,
    onChanged: () -> Unit
) {
    val c = ls
    var query by remember { mutableStateOf("") }
    /*
     * 列表按「规则条数」从多到少 —— 用户点开这个入口, 通常是想关掉某个规则特别多的应用。
     * 同时把应用名补上: 满屏 `com.xxx.yyy` 根本认不出是哪个 App。
     */
    val rows = remember(nameOf) {
        val count = HashMap<String, Int>()
        for ((pkg, rules) in repo.gkdByApp) count[pkg] = (count[pkg] ?: 0) + rules.size
        for ((pkg, rules) in repo.lttByApp) count[pkg] = (count[pkg] ?: 0) + rules.size
        count.entries.sortedByDescending { it.value }
            .map { PkgRow(it.key, nameOf[it.key] ?: "", it.value) }
    }
    LsAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("通过规则库学习", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.textPrimary) },
        text = {
            Column {
                Text(
                    "这里只控制「这个应用要不要被规则库管」；具体跳过哪几类，去「应用」里点进该 App 调。",
                    fontSize = 12.5.sp,
                    lineHeight = 19.sp,
                    color = c.textSecondary
                )
                Spacer(Modifier.height(8.dp))
                PkgSearchList(
                    rows = rows,
                    query = query,
                    onQueryChange = { query = it },
                    placeholder = "搜索应用名或包名",
                    listHeight = 360.dp,
                    trailing = { e ->
                        /*
                         * 白名单里的应用这里不给开关。
                         *
                         * 这个开关管的是「要不要被规则库管」, 而白名单在引擎里更靠前 ——
                         * 会话都不会开, 规则库有没有规则都一样。给个能拨却永远没效果的开关,
                         * 用户只会以为软件坏了, 所以直接标出来。
                         */
                        if (settings.isWhitelisted(e.pkg)) {
                            Text("已白名单", fontSize = 11.sp, color = c.textTertiary)
                        } else {
                            LSSwitch(checked = settings.isAppEnabled(e.pkg)) {
                                settings.setAppEnabled(e.pkg, it)
                                onChanged()
                            }
                        }
                    }
                )
            }
        },
        confirmButton = { TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = onDismiss) { Text("完成", color = c.accentText) } }
    )
}

@Composable
private fun AddRuleDialog(
    apps: List<Pair<String, String>>,
    onDismiss: () -> Unit,
    onSave: (Rule) -> Unit
) {
    val c = ls
    /*
     * 手动加规则的表单, 结构照 GKD 的规则编辑页排:
     *   应用 -> 分类 -> 匹配选择器 -> 排除 -> 动作 -> 时机/次数/延迟
     *
     * 为什么要有「高级」这一层: 大多数时候用户只想填一句文案就完事 (简单模式),
     * 但 GKD 的规则真正难写的地方在**选择器**——同一个「关闭」在弹窗里和列表里
     * 是两回事, 只有写成 [vid="xxx"] 或带 [clickable=true] 才稳。所以原文选择器要能直接填。
     */
    // 不预选第一个应用: 预选会让人以为「已经选好了」, 直接点保存就写到别的应用头上
    var pkg by remember { mutableStateOf("") }
    var appQuery by remember { mutableStateOf("") }
    val appRows = remember(apps) { apps.map { PkgRow(it.first, it.second, 0) } }
    var typeKey by remember { mutableStateOf(SkipType.SPLASH.key) }
    var advanced by remember { mutableStateOf(false) }

    // 简单模式: 文案 / 控件 ID / 描述 -> 自动拼选择器
    var text by remember { mutableStateOf("") }
    var vid by remember { mutableStateOf("") }
    var desc by remember { mutableStateOf("") }

    // 高级模式
    var rawMatch by remember { mutableStateOf("") }
    var rawExclude by remember { mutableStateOf("") }
    var activityIds by remember { mutableStateOf("") }

    var actionKind by remember { mutableStateOf(ActionKind.CLICK) }
    var matchSec by remember { mutableStateOf("") }
    var maxTimes by remember { mutableStateOf("") }
    var delayMs by remember { mutableStateOf("") }

    fun esc(v: String) = v.replace("\\", "\\\\").replace("\"", "\\\"")

    val generated = remember(text, vid, desc, advanced, rawMatch) {
        if (advanced) rawMatch.trim()
        else buildString {
            if (text.isNotBlank()) append("[text*=\"${esc(text.trim())}\"]")
            if (vid.isNotBlank()) append("[vid=\"${esc(vid.trim())}\"]")
            if (desc.isNotBlank()) append("[desc*=\"${esc(desc.trim())}\"]")
        }
    }
    val excludeTrim = if (advanced) rawExclude.trim() else ""
    val matchOk = generated.isNotBlank() && SelectorCache.compile(generated) != null
    val excludeOk = excludeTrim.isEmpty() || SelectorCache.compile(excludeTrim) != null
    val canSave = pkg.isNotBlank() && matchOk && excludeOk

    LsAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("手动添加规则", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.textPrimary) },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
                // ---- 应用: 半屏列表 + 实时搜索, 不用下拉 ----
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("应用", fontSize = 12.sp, color = c.textSecondary)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (pkg.isEmpty()) "未选择"
                        else (apps.firstOrNull { it.first == pkg }?.second ?: pkg),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (pkg.isEmpty()) c.textTertiary else c.accentText,
                        maxLines = 1
                    )
                }
                Spacer(Modifier.height(2.dp))
                if (pkg.isNotEmpty()) Text(pkg, fontSize = 10.5.sp, color = c.textTertiary)
                Spacer(Modifier.height(6.dp))
                PkgSearchList(
                    rows = appRows,
                    query = appQuery,
                    onQueryChange = { appQuery = it },
                    placeholder = "搜索应用名或包名",
                    listHeight = 190.dp,
                    onPick = { appQuery = ""; pkg = it.pkg }
                )

                // ---- 分类 ----
                Spacer(Modifier.height(12.dp))
                Text("分类", fontSize = 12.sp, color = c.textSecondary)
                Spacer(Modifier.height(6.dp))
                SkipType.entries.chunked(3).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 6.dp)) {
                        row.forEach { t ->
                            if (t.key == typeKey) {
                                GreenPill(t.label, small = true, onClick = {})
                            } else {
                                OutlinePill(t.label, small = true, onClick = { typeKey = t.key })
                            }
                        }
                    }
                }

                // ---- 匹配方式 ----
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (advanced) GreenPill("选择器", small = true, onClick = {})
                    else OutlinePill("选择器", small = true, onClick = { advanced = true })
                    if (advanced) OutlinePill("按文案", small = true, onClick = { advanced = false })
                    else GreenPill("按文案", small = true, onClick = {})
                }
                Spacer(Modifier.height(8.dp))
                if (!advanced) {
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
                        value = text, onValueChange = { text = it }, singleLine = true,
                        label = { Text("文案包含", fontSize = 12.sp) },
                        placeholder = { Text("如：青少年模式", fontSize = 13.sp) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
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
                        value = vid, onValueChange = { vid = it }, singleLine = true,
                        label = { Text("控件 ID（可选，更稳）", fontSize = 12.sp) },
                        placeholder = { Text("如：tv_close", fontSize = 13.sp) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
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
                        value = desc, onValueChange = { desc = it }, singleLine = true,
                        label = { Text("描述 contentDescription（可选）", fontSize = 12.sp) },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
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
                        value = rawMatch, onValueChange = { rawMatch = it },
                        label = { Text("匹配选择器 matches", fontSize = 12.sp) },
                        placeholder = { Text("[text=\"跳过\"][clickable=true]", fontSize = 12.sp) },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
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
                        value = rawExclude, onValueChange = { rawExclude = it },
                        label = { Text("排除选择器 excludeMatches（可选）", fontSize = 12.sp) },
                        placeholder = { Text("[text*=\"视频\"]", fontSize = 12.sp) },
                        minLines = 1,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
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
                        value = activityIds, onValueChange = { activityIds = it },
                        label = { Text("限定页面 ActivityId（可选，逗号分隔）", fontSize = 12.sp) },
                        placeholder = { Text(".MainActivity", fontSize = 12.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                // ---- 动作 ----
                Spacer(Modifier.height(12.dp))
                Text("动作", fontSize = 12.sp, color = c.textSecondary)
                Spacer(Modifier.height(6.dp))
                /*
                 * 「返回」和「左滑」都不需要点到某个节点：前者发系统返回，后者发一次滑动手势。
                 * 所以选择器在这里的角色是**触发条件**而不是目标 ——
                 * 比如 `[text*="会员"]` + 返回，意思就是"这个界面上一出现会员字样，就退出去"，
                 * 对那种整块自绘、连关闭按钮都摸不到的弹窗，这比找坐标稳得多。
                 */
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        ActionKind.CLICK to "点击",
                        ActionKind.CLICK_CENTER to "点击中心",
                        ActionKind.LONG_CLICK to "长按"
                    ).forEach { (k, label) ->
                        if (actionKind == k) GreenPill(label, small = true, onClick = {})
                        else OutlinePill(label, small = true, onClick = { actionKind = k })
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        ActionKind.BACK to "返回",
                        ActionKind.SWIPE_LEFT to "左滑翻页"
                    ).forEach { (k, label) ->
                        if (actionKind == k) GreenPill(label, small = true, onClick = {})
                        else OutlinePill(label, small = true, onClick = { actionKind = k })
                    }
                }

                // ---- 时机 / 次数 / 延迟 ----
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                        value = matchSec, onValueChange = { matchSec = it.filter { ch -> ch.isDigit() } },
                        label = { Text("仅启动后(秒)", fontSize = 11.sp) },
                        placeholder = { Text("不限", fontSize = 12.sp) },
                        singleLine = true, modifier = Modifier.weight(1f)
                    )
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
                        value = maxTimes, onValueChange = { maxTimes = it.filter { ch -> ch.isDigit() } },
                        label = { Text("最多次数", fontSize = 11.sp) },
                        placeholder = { Text("不限", fontSize = 12.sp) },
                        singleLine = true, modifier = Modifier.weight(1f)
                    )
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
                        value = delayMs, onValueChange = { delayMs = it.filter { ch -> ch.isDigit() } },
                        label = { Text("延迟(ms)", fontSize = 11.sp) },
                        placeholder = { Text("0", fontSize = 12.sp) },
                        singleLine = true, modifier = Modifier.weight(1f)
                    )
                }

                // ---- 预览 ----
                Spacer(Modifier.height(10.dp))
                Text(
                    if (generated.isBlank()) "选择器预览：（还没填）"
                    else "选择器预览：" + generated + if (matchOk) "" else "  ← 语法有误",
                    fontSize = 11.sp,
                    color = if (matchOk) c.textTertiary else Color(0xFFD9534F)
                )
            }
        },
        confirmButton = {
            TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), 
                enabled = canSave,
                onClick = {
                    val acts = activityIds.split(',', '，').map { it.trim() }.filter { it.isNotEmpty() }
                    val cat = when (typeKey) {
                        SkipType.SPLASH.key -> RuleCategory.SPLASH
                        SkipType.LOCAL_AD.key, SkipType.SEGMENT_AD.key,
                        SkipType.FEATURE.key, SkipType.OTHER.key -> RuleCategory.INAPP
                        else -> RuleCategory.POPUP
                    }
                    onSave(
                        Rule(
                            id = "user:${pkg}:${System.currentTimeMillis()}",
                            source = RuleSource.USER,
                            category = cat,
                            pkg = pkg,
                            matchSelector = generated,
                            excludeSelector = excludeTrim.ifEmpty { null },
                            activityIds = acts.ifEmpty { null },
                            skipType = typeKey,
                            matchTimeMs = (matchSec.toLongOrNull() ?: 0L) * 1000,
                            actionMax = maxTimes.toIntOrNull() ?: 0,
                            actionDelayMs = delayMs.toLongOrNull() ?: 0L,
                            actionKind = actionKind,
                            appName = apps.firstOrNull { it.first == pkg }?.second ?: pkg,
                            note = "手动添加"
                        )
                    )
                }
            ) { Text("保存", color = if (canSave) c.accentText else c.textTertiary) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = c.textSecondary) } }
    )
}
