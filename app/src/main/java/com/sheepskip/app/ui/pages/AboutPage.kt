package com.sheepskip.app.ui.pages

import android.app.ActivityManager
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.A11yRestore
import com.sheepskip.app.AccessibilityShortcut
import com.sheepskip.app.SkipService
import com.sheepskip.app.R
import com.sheepskip.app.data.FluidCloudNotification
import com.sheepskip.app.data.RecentsVisibility
import com.sheepskip.app.data.RunLog
import com.sheepskip.app.data.Settings
import com.sheepskip.app.engine.UpdateChecker
import com.sheepskip.app.engine.SubscriptionClient
import com.sheepskip.app.ui.LsAlertDialog
import com.sheepskip.app.ui.ChoiceChip
import com.sheepskip.app.ui.GreenGradientCard
import com.sheepskip.app.ui.GreenPill
import com.sheepskip.app.ui.StatusDot
import com.sheepskip.app.ui.NeutralPill
import com.sheepskip.app.ui.isBatteryWhitelisted
import com.sheepskip.app.ui.openAccessibilitySettings
import com.sheepskip.app.ui.openAutoStartSettings
import com.sheepskip.app.ui.requestBatteryWhitelist
import com.sheepskip.app.ui.openPaymentGuard
import com.sheepskip.app.ui.hasPaymentGuard
import com.sheepskip.app.ui.openAppDetails
import com.sheepskip.app.ui.LSCard
import com.sheepskip.app.ui.LSHorizontalDivider
import com.sheepskip.app.ui.LSSwitch
import com.sheepskip.app.ui.PageHeader
import com.sheepskip.app.ui.SettingRow
import com.sheepskip.app.ui.SectionHeader
import com.sheepskip.app.ui.TinyBadge
import com.sheepskip.app.ui.theme.LsSpace
import com.sheepskip.app.ui.theme.ls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 设置页（原关于我）: 外观、提示、版本、整合人、使用说明与声明 */
@Composable
fun AboutPage(
    /**
     * 复用 Activity 传入的 Settings；同一份偏好文件的版本号也与服务共享。
     */
    settings: Settings,
    onForegroundServiceChange: (Boolean) -> Unit,
    onOpenReleaseNotes: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenCompanionScope: () -> Unit = {}
) {
    val c = ls
    val context = LocalContext.current
    val bundled = remember(context) { SubscriptionClient.bundledIdentity(context) }
    val repo = (context.applicationContext as? com.sheepskip.app.SkipApp)?.repo
    val active = repo?.activeSubscription?.collectAsState()?.value
    val subscriptionLabel = (active ?: bundled)?.let { "v${it.version}" } ?: "订阅规则"
    var logOn by remember { mutableStateOf(RunLog.isEnabled()) }

    settings.revision.intValue
    /*
     * 外观 / 提示两个卡的本地状态（2026-11-20 自首页迁入）。
     *
     * themeMode 变化会触发 MainActivity 根部的重组（那里读了 settings.revision），
     * 整棵树立即换主题 —— 首页那版「切了不生效」的 bug 根因就是根部没订阅 revision。
     */
    var themeMode by remember { mutableStateOf(settings.themeMode) }
    var toastText by remember { mutableStateOf(settings.toastText) }
    var showToastDialog by remember { mutableStateOf(false) }
    var showFluidCloudPermission by remember { mutableStateOf(false) }
    var fluidCloudHint by remember { mutableStateOf<String?>(null) }
    val fluidCloudScope = rememberCoroutineScope()
    fun refreshFluidCloudHint(showPermission: Boolean = false) {
        fluidCloudScope.launch {
            fluidCloudHint = FluidCloudNotification.permissionHint(context)
            if (showPermission && settings.fluidCloudEnabled) showFluidCloudPermission = fluidCloudHint != null
        }
    }
    val notificationPermission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) {
        refreshFluidCloudHint(showPermission = settings.fluidCloudEnabled)
    }
    fun setFluidCloudEnabled(enabled: Boolean) {
        settings.fluidCloudEnabled = enabled
        if (enabled) {
            if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) {
                notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            } else refreshFluidCloudHint(showPermission = true)
        } else {
            showFluidCloudPermission = false
            refreshFluidCloudHint()
        }
    }
    if (showFluidCloudPermission) {
        LsAlertDialog(
            onDismissRequest = { showFluidCloudPermission = false },
            title = { Text("流体云上岛", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = { Text("$fluidCloudHint。请在系统通知设置中开启；实际展示由系统决定。", color = c.textSecondary, fontSize = 13.sp) },
            confirmButton = { Text("去设置", color = c.accentText) },
            onConfirm = {
                showFluidCloudPermission = false
                if (!FluidCloudNotification.openSettings(context)) {
                    Toast.makeText(context, "请在应用通知设置中开启相关权限", Toast.LENGTH_SHORT).show()
                }
            },
            dismissButton = { Text("稍后", color = c.textSecondary) }
        )
    }

    // 运行时读取版本名, 保证与应用实际版本一致
    val versionName = remember {
        try {
            val pm = context.packageManager
            val info = if (android.os.Build.VERSION.SDK_INT >= 33)
                pm.getPackageInfo(context.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0))
            else
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            info.versionName ?: "1.0"
        } catch (_: Exception) {
            "1.0"
        }
    }

    /*
     * ---- 检查更新（2026-11-22）----
     *
     * 版本这一行右侧从纯文字版本号改成「版本号 + 检查更新胶囊」，
     * 与「复制」按钮同一套 GreenPill 样式。
     *
     * 状态机：
     *   idle        —— 还没查过 / 已查完且无新版（胶囊写「检查更新」）
     *   checking    —— 正在请求（胶囊写「检查中…」，点击无效）
     *   hasUpdate   —— 有新版，弹窗让用户选择「去下载 / 稍后」
     *   downloading —— 正在下 APK
     *
     * 全在后台线程跑，UI 只收结果 —— 与 v79/v81 定下的「主线程不做 IO」一致。
     */
    var updateState by remember { mutableStateOf(UpdateUiState.IDLE) }
    var updateMsg by remember { mutableStateOf("") }
    var updateInfo by remember { mutableStateOf<UpdateChecker.Result?>(null) }
    var showUpdateDialog by remember { mutableStateOf(false) }
    var downloadMsg by remember { mutableStateOf("") }
    /*
     * 等待用户去系统页开「安装未知应用」的那个 APK（2026-11-22）。
     *
     * 流程：点「去下载」→ 下载完成 → 发现没有安装权限 → 跳系统设置 →
     * 用户打开开关返回 → 这里在 ON_RESUME 时自动续上安装，不用再点一遍。
     * 不这样做的话用户要「返回 → 再点检查更新 → 再点去下载」两次，很容易以为卡住了。
     */
    var pendingInstall by remember { mutableStateOf<java.io.File?>(null) }

    /** 调起系统安装器；Android 8+ 要先确认「安装未知应用」权限。 */
    fun installApk(file: java.io.File) {
        try {
            val canInstall = if (android.os.Build.VERSION.SDK_INT >= 26)
                context.packageManager.canRequestPackageInstalls()
            else true
            if (!canInstall) {
                // 记住它，等用户从系统页返回时自动继续
                pendingInstall = file
                val intent = android.content.Intent(
                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    android.net.Uri.parse("package:${context.packageName}")
                ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                updateMsg = "请在系统页打开「允许安装未知应用」，返回后会自动继续"
                updateState = UpdateUiState.IDLE
                return
            }
            pendingInstall = null
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", file
            )
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            updateMsg = "调起安装器失败：${e.message ?: e.javaClass.simpleName}"
            updateState = UpdateUiState.IDLE
        }
    }

    /*
     * 从系统「安装未知应用」页返回时，自动把刚才的 APK 交给安装器。
     *
     * 用 ON_RESUME 而不是轮询：用户可能在系统页里犹豫很久，轮询白耗电；
     * 回到前台这一个时机正好就是「他刚授完权」。
     */
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                refreshFluidCloudHint()
                val f = pendingInstall
                if (f != null && f.exists()) {
                    val ok = if (android.os.Build.VERSION.SDK_INT >= 26)
                        context.packageManager.canRequestPackageInstalls() else true
                    if (ok) installApk(f)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    /*
     * 常见问题作为本页的子页面：点进去整页替换，返回即回关于我。
     * 没有再往 MainActivity 里加导航状态 —— 它只从这一处进入，没必要扩大改动面。
     */
    val settingsScroll = rememberScrollState()
    var showFaq by remember { mutableStateOf(false) }

    /* 点「特权服务」先弹一段说明，确认后再进那一页。 */
    var showPrivilegeIntro by remember { mutableStateOf(false) }
    var openSourceLicense by remember { mutableStateOf<OpenSourceLicense?>(null) }

    /*
     * 两个页面叠在同一个 Box 里做转场：
     * 关于我向左退、常见问题从右侧滑进来，返回时反过来。
     * 用 AnimatedVisibility 而不是 if/else，是为了**退场**也能看到动画 ——
     * 直接 return 的话旧页面会瞬间消失。
     */
    Box(modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = !showFaq,
            enter = fadeIn() + slideInHorizontally { -it / 10 },
            exit = fadeOut() + slideOutHorizontally { -it / 10 }
        ) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(settingsScroll)
            .padding(horizontal = 16.dp)
    ) {
        // 版本号在下面出现两处（名片角标、设置行），顶部不再重复
        /*
         * 页头改名「设置」（2026-11-20 用户定板）。
         *
         * 原关于我页升级为设置页：首页迁来的「外观」「跳过提示」落在这里，
         * 底部导航第五项同步改名 + 齿轮图标（MainActivity）。
         * 原页面的版本 / 使用说明 / 信息 / 声明一条不丢（设计文档 12.8.8）。
         */

        PageHeader("设置", "")


        // ---- 应用名片 ----
        GreenGradientCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(60.dp)
                        .clip(RoundedCornerShape(19.dp))
                        .background(Color.White.copy(alpha = 0.22f)),
                    contentAlignment = Alignment.Center
                ) {
                    // 与桌面图标同一份 drawable；图标自带自适应安全边距，
                    // 这里放大后由圆角容器裁掉外圈留白，视觉尺寸才与桌面一致
                    Image(
                        painter = painterResource(R.drawable.ic_sheep),
                        contentDescription = null,
                        modifier = Modifier.size(76.dp)
                    )
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "牛跳跳",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "开屏广告，一跳即走",
                        fontSize = 12.sp,
                        color = Color.White.copy(alpha = 0.9f)
                    )
                }
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(50),
                    color = Color.White.copy(alpha = 0.22f)
                ) {
                    Text(
                        versionName,
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }
            }
        }

        Spacer(Modifier.height(LsSpace.groupBefore))


        // ---- 版本信息（原「信息」，2026-11-20 改名）----
        SectionHeader("版本信息")
        Spacer(Modifier.height(LsSpace.groupAfter))
        LSCard(padding = 14.dp) {
            /*
             * 版本行（2026-11-22 改造）：右侧从纯文字版本号换成「检查更新」胶囊。
             *
             * 点击后后台线程请求更新源 JSON 比对 versionCode：
             *   - 有新版 → LsAlertDialog 弹窗（展示版本号 / 更新说明 / 下载按钮）
             *   - 无新版 → 胶囊下方一行小字「已是最新版」
             * 状态提示写在 subtitle 里，不用 Toast —— 设置页本身就在眼前，
             * Toast 一闪而过反而看不到结果。
             */
            SettingRow(
                title = "版本",
                subtitle = when {
                    updateState == UpdateUiState.CHECKING -> "正在检查…"
                    updateState == UpdateUiState.DOWNLOADING -> downloadMsg
                    updateMsg.isNotEmpty() -> updateMsg
                    else -> null
                },
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(versionName, fontSize = 14.sp, color = c.textSecondary)
                        Spacer(Modifier.width(10.dp))
                        GreenPill(
                            text = when (updateState) {
                                UpdateUiState.CHECKING -> "检查中…"
                                UpdateUiState.DOWNLOADING -> "下载中…"
                                else -> "检查更新"
                            },
                            onClick = {
                                if (updateState != UpdateUiState.CHECKING &&
                                    updateState != UpdateUiState.DOWNLOADING
                                ) {
                                    updateMsg = ""
                                    updateState = UpdateUiState.CHECKING
                                    // 后台线程：网络请求绝不上主线程（v79/v81 同一条铁律）
                                    Thread {
                                        android.os.Process.setThreadPriority(
                                            android.os.Process.THREAD_PRIORITY_BACKGROUND
                                        )
                                        val r = try { UpdateChecker.check(context) } catch (e: Exception) {
                                            UpdateChecker.Result(
                                                false, false,
                                                "检查失败：${e.message ?: e.javaClass.simpleName}"
                                            )
                                        }
                                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                                            updateInfo = r
                                            updateMsg = r.message
                                            updateState = if (r.hasUpdate) UpdateUiState.HAS_UPDATE
                                            else UpdateUiState.IDLE
                                            if (r.hasUpdate) {
                                                showUpdateDialog = true
                                            } else {
                                                /*
                                                 * 无新版 / 失败都用 Toast 说一句（2026-11-22）。
                                                 *
                                                 * 原来只写 subtitle，实测用户点完看不到任何反馈 ——
                                                 * 「点了没反应」是最糟的交互。Toast 不依赖重组，
                                                 * 一定看得见；subtitle 保留作为常驻留痕。
                                                 */
                                                android.widget.Toast.makeText(
                                                    context,
                                                    r.message,
                                                    android.widget.Toast.LENGTH_SHORT
                                                ).show()
                                            }
                                        }
                                    }.apply { name = "sheepskip-update-check" }.start()
                                }
                            },
                            small = true
                        )
                    }
                }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "整合人",
                trailing = { Text("牛跳跳", fontSize = 14.sp, color = c.textSecondary) }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "规则来源",
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TinyBadge(subscriptionLabel)
                        Spacer(Modifier.width(6.dp))
                        TinyBadge("仅供学习测试")
                    }
                }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "数据存储",
                trailing = { Text("全部保存在本机", fontSize = 13.sp, color = c.textSecondary) }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "开源地址",
                subtitle = "https://github.com/Adtt66/CowSkip",
                trailing = {
                    GreenPill("复制", onClick = {
                        try {
                            val cm = context.getSystemService(
                                android.content.ClipboardManager::class.java
                            )
                            cm?.setPrimaryClip(
                                android.content.ClipData.newPlainText("链接", "https://github.com/Adtt66/CowSkip")
                            )
                            android.widget.Toast.makeText(
                                context, "已复制", android.widget.Toast.LENGTH_SHORT
                            ).show()
                        } catch (_: Exception) {
                        }
                    }, small = true)
                }
            )
        }

        Spacer(Modifier.height(LsSpace.groupBefore))


        // ---- 外观（自首页迁入）----
        SectionHeader("外观", hint = "跟随系统时随夜间模式自动切换")
        Spacer(Modifier.height(LsSpace.groupAfter))
        LSCard(padding = 14.dp) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                listOf(
                    "system" to "跟随系统",
                    "light" to "浅色",
                    "dark" to "深色"
                ).forEach { (mode, label) ->
                    ChoiceChip(label, themeMode == mode, {
                        themeMode = mode
                        settings.themeMode = mode
                    }, Modifier.weight(1f))
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                when (themeMode) {
                    "light" -> "始终使用浅色界面"
                    "dark" -> "始终使用深色界面"
                    else -> "与系统设置保持一致，系统切换夜间模式时自动切换"
                },
                fontSize = 11.5.sp, lineHeight = 18.sp,
                color = c.textTertiary
            )
            LSHorizontalDivider()
            SettingRow(
                title = "毛玻璃效果",
                subtitle = "背景模糊更通透，但会增加 GPU 负担；卡顿或黑屏时请保持关闭",
                trailing = {
                    LSSwitch(checked = settings.glassBlur) { settings.glassBlur = it }
                }
            )
        }

        Spacer(Modifier.height(LsSpace.groupBefore))


        // ---- 提示（自首页迁入）----
        SectionHeader("提示", hint = "跳过后给一句反馈")
        Spacer(Modifier.height(LsSpace.groupAfter))
        LSCard {
            SettingRow(
                title = "跳过提示",
                subtitle = "在屏幕下方显示提示语；关闭不影响流体云上岛",
                trailing = {
                    LSSwitch(checked = settings.toastEnabled) { settings.toastEnabled = it }
                }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "流体云",
                subtitle = if (settings.fluidCloudEnabled && fluidCloudHint != null) fluidCloudHint
                    else "跳过开屏广告后上岛显示提示；需系统支持并允许通知",
                trailing = {
                    LSSwitch(checked = settings.fluidCloudEnabled) { setFluidCloudEnabled(it) }
                },
                onClick = {
                    if (settings.fluidCloudEnabled && fluidCloudHint != null) showFluidCloudPermission = true
                    else setFluidCloudEnabled(!settings.fluidCloudEnabled)
                }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "提示文案",
                subtitle = toastText.ifEmpty { "（未设置）" },
                trailing = {
                    Icon(Icons.Outlined.ChevronRight, null, tint = c.textTertiary, modifier = Modifier.size(18.dp))
                },
                onClick = { showToastDialog = true }
            )
        }

        Spacer(Modifier.height(LsSpace.groupBefore))
        KeepAliveSettings(settings, onForegroundServiceChange, onOpenCompanionScope) { showPrivilegeIntro = true }

        Spacer(Modifier.height(LsSpace.groupBefore))
        // ---- 跳过记录（2026-11-20 自记录页迁入，对应设计文档「我的 → 跳过记录」）----
        SectionHeader("跳过记录", hint = "全量保存在本机，可随时关掉")
        Spacer(Modifier.height(LsSpace.groupAfter))
        LSCard(padding = 14.dp) {
            SettingRow(
                title = "记录跳明明细",
                subtitle = "关闭后不再写入记录，已有记录保留",
                trailing = {
                    LSSwitch(checked = settings.recordEnabled) { settings.recordEnabled = it }
                }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "跳过时轻微振动",
                subtitle = "需要确认点准时再打开",
                trailing = {
                    LSSwitch(checked = settings.vibrateEnabled) { settings.vibrateEnabled = it }
                }
            )
        }

        Spacer(Modifier.height(LsSpace.groupBefore))

        /*
         * ---- 常见问题 ----
         *
         * 「首次使用问题请看这里」放在**分节标题的提示位**（标题旁的灰色小字），
         * 不塞进卡片副标题 —— 那里是描述这一节有什么内容的，混一句引导语会挤成一行长文。
         * 卡片里也不再重复「常见问题」这个标题（分节标题已经写了），只留一句内容说明。
         */
        SectionHeader("常见问题", hint = "首次使用问题请看这里")
        Spacer(Modifier.height(LsSpace.groupAfter))
        /*
             * 内边距与全页其它卡片统一为 16dp（2026-11-21 用户反馈
             * 「特权服务 / 常见问题 / 运行日志这三张卡的左右边框没了，文字撑满」）：
             * 这三处之前是 4dp，与相邻的「记录跳明明细」等卡片差 12dp，一眼就看出不对。
             */
            LSCard() {
            SettingRow(
                title = "各品牌开启无障碍、后台保活、跳不了怎么查",
                trailing = {
                    Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = c.textTertiary)
                },
                onClick = { showFaq = true }
            )
        }

        Spacer(Modifier.height(LsSpace.groupBefore))


        // ---- 运行日志 ----
        SectionHeader("运行日志")
        Spacer(Modifier.height(LsSpace.groupAfter))
        /*
             * 内边距与全页其它卡片统一为 16dp（2026-11-21 用户反馈
             * 「特权服务 / 常见问题 / 运行日志这三张卡的左右边框没了，文字撑满」）：
             * 这三处之前是 4dp，与相邻的「记录跳明明细」等卡片差 12dp，一眼就看出不对。
             */
            LSCard() {
            SettingRow(
                title = "记录全部过程日志",
                subtitle = "跳不过的应用，可抓日志反馈；界面文字脱敏，静止时不写文件",
                trailing = {
                    LSSwitch(checked = logOn) {
                        settings.runLogEnabled = it
                        RunLog.setEnabled(it)
                        logOn = it
                    }
                }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "一键导出日志",
                subtitle = "打包运行日志与诊断信息，不要杀掉问题app的进程。",
                trailing = {
                    GreenPill("分享", onClick = {
                        runCatching { RunLog.share(context) }.onFailure {
                            android.widget.Toast.makeText(
                                context,
                                "导出失败：${it.message}",
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        }
                    }, small = true)
                }
            )
        }

        Spacer(Modifier.height(LsSpace.card))
        LSCard {
            SettingRow(title = "更新日志", onClick = onOpenReleaseNotes, trailing = {
                Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = c.textTertiary)
            })
        }

        Spacer(Modifier.height(LsSpace.groupBefore))

        // ---- 声明 ----
        SectionHeader("声明")
        Spacer(Modifier.height(LsSpace.groupAfter))

        // ① 隐私声明：排第一位，把能验证的边界一次说清
        // 版式与下面的测试声明完全一致（同一套卡片 / 图标块 / 标题 / 两级正文），
        // 只换图标与配色，避免两张卡一张「绿底无边框 + 裸图标」、一张「白底描边 + 色块图标」。
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = c.card,
            border = BorderStroke(1.dp, c.cardBorder)
        ) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(30.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(c.accentSoft),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Filled.Shield,
                            contentDescription = null,
                            tint = c.accentText,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "隐私声明",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.textPrimary
                    )
                }
                Spacer(Modifier.height(11.dp))
                Text(
                    "规则与草稿本地存储 · 联网获取规则与版本更新；使用 AI 规则助手时，仅在你点击生成后向所填服务商发送目标描述及预览中的节点数据。不发送截图或设备使用记录。\n\n" +
                        "AI 功能默认不请求网络，发送前可预览所选快照的节点内容；" +
                        "跳过记录与已安装应用列表不会随 AI 请求发送。\n\n" +
                        "无障碍服务只在窗口切换或开屏广告出现时检查界面控件，命中规则后点「跳过」，" +
                        "用完即弃；主动使用 AI 快照采集时，节点文字保存在本机独立快照和草稿区，密码或可编辑页面不保存。" +
                        "直接标记时，仅按需截取一帧用于冻结画面，图片只留内存，停止或确认后释放，不保存、不上传。" +
                        "息屏、桌面、白名单应用一概不检查。\n\n" +
                        "支付保护页面整页静默：不读取控件、不识别页面、不执行任何规则。",
                    fontSize = 13.sp,
                    lineHeight = 21.sp,
                    color = c.textSecondary
                )
                Spacer(Modifier.height(9.dp))
                Text(
                    "另外两处都由你主动触发：开启「运行日志」后只在本机记下脱敏的判断过程，" +
                        "点「分享」才生成临时文件；点「开始录制」时会把点到的控件信息写到本机用于生成规则，" +
                        "停止录制后不再记录。详见「常见问题 → 隐私与读屏」。",
                    fontSize = 11.5.sp,
                    lineHeight = 18.sp,
                    color = c.textTertiary
                )
            }
        }

        Spacer(Modifier.height(LsSpace.card))

        // ② 测试声明（原「说明备注」）
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = c.card,
            border = BorderStroke(1.dp, c.cardBorder)
        ) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(30.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0x1AFF9500)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Filled.Info,
                            contentDescription = null,
                            tint = Color(0xFFFF9500),
                            modifier = Modifier.size(17.dp)
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "测试声明",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.textPrimary
                    )
                }
                Spacer(Modifier.height(11.dp))
                Text(
                    "本版本用于学习参考和测试，按现状提供。此说明不限制开源许可证授予的权利。",
                    fontSize = 13.sp,
                    lineHeight = 21.sp,
                    color = c.textSecondary
                )
                Spacer(Modifier.height(9.dp))
                Text(
                    "内置规则库来自社区续更的 GKD 订阅（Lin-arm/GKD_subscription）。" +
                        "订阅规则数据与应用代码分别授权，分享规则文件时请遵守规则作者的许可。" +
                        "日常跳过只读取本机界面控件；直接标记时按需截取一帧在本机临时显示，不保存或上传图片。",
                    fontSize = 11.5.sp,
                    lineHeight = 18.sp,
                    color = c.textTertiary
                )
            }
        }

        Spacer(Modifier.height(LsSpace.card))

        LSCard(padding = 16.dp) {
            Text("开源声明", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = c.textPrimary)
            Spacer(Modifier.height(8.dp))
            Text(
                "牛跳跳不是 GKD 官方应用。原生订阅解析移植自 GKD，原始版权归 GKD 作者及贡献者所有。",
                fontSize = 13.sp, lineHeight = 21.sp, color = c.textSecondary
            )
            SettingRow(
                title = "GKD v1.13.2（301e7e0）",
                subtitle = "GPL-3.0 · github.com/gkd-kit/gkd",
                trailing = {
                    Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = c.textTertiary)
                },
                onClick = { openSourceLicense = OpenSourceLicense.GKD }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "Shizuku API 13.1.5",
                subtitle = "MIT · github.com/RikkaApps/Shizuku-API",
                trailing = {
                    Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = c.textTertiary)
                },
                onClick = { openSourceLicense = OpenSourceLicense.SHIZUKU }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "Priv Kit Core 0.20.0 / Input 0.21.0 · HiddenApiBypass 6.2",
                subtitle = "Apache-2.0 · github.com/priv-kit/priv-kit · github.com/LSPosed/AndroidHiddenApiBypass",
                trailing = { Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = c.textTertiary) },
                onClick = { openSourceLicense = OpenSourceLicense.APACHE }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "LibADB Android 3.1.1",
                subtitle = "Apache-2.0 / BSD-3-Clause · Muntashir Al-Islam、Cameron Gutman",
                trailing = { Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = c.textTertiary) },
                onClick = { openSourceLicense = OpenSourceLicense.LIBADB }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "SPAKE2 Android 2.2.1",
                subtitle = "LGPL-3.0 · Muntashir Al-Islam · MuntashirAkon/spake2-java",
                trailing = { Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = c.textTertiary) },
                onClick = { openSourceLicense = OpenSourceLicense.SPAKE2 }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "XXPermissions 28.3 / DeviceCompat 2.6",
                subtitle = "Apache-2.0 · getActivity · 应用列表权限适配",
                trailing = { Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = c.textTertiary) },
                onClick = { openSourceLicense = OpenSourceLicense.APACHE }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "Conscrypt 2.5.3",
                subtitle = "Apache-2.0 · The Conscrypt Project Authors · google/conscrypt",
                trailing = { Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = c.textTertiary) },
                onClick = { openSourceLicense = OpenSourceLicense.APACHE }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "Bouncy Castle 1.81",
                subtitle = "MIT · The Legion of the Bouncy Castle Inc.",
                trailing = { Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = c.textTertiary) },
                onClick = { openSourceLicense = OpenSourceLicense.BOUNCY_CASTLE }
            )
            LSHorizontalDivider()
            SettingRow(
                title = "JSON5 与 Kotlin 序列化",
                subtitle = "Apache-2.0 · kotlin-json5、kotlinx.serialization",
                trailing = {
                    Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = c.textTertiary)
                },
                onClick = { openSourceLicense = OpenSourceLicense.APACHE }
            )
            LSHorizontalDivider()
            Spacer(Modifier.height(9.dp))
            Text(
                "请在本 APK 的原发布渠道查找与 $versionName 对应的完整源码包；未找到时，请向该渠道的发布者索取。" +
                    "GKD 上游仓库不含牛跳跳的修改，不能代替本版本的对应源码。",
                fontSize = 12.sp, lineHeight = 19.sp, color = c.textSecondary
            )
        }

        Spacer(Modifier.height(LsSpace.card))

        // 底部落款
        Column(
            Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                "牛跳跳 $versionName",
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = c.textTertiary
            )
            Spacer(Modifier.height(3.dp))
            Text(
                "维护：牛跳跳",
                fontSize = 11.5.sp, lineHeight = 18.sp,
                color = c.textTertiary
            )
            Spacer(Modifier.height(3.dp))
            Text(
                "学习与测试版本",
                fontSize = 11.5.sp, lineHeight = 18.sp,
                color = c.textTertiary
            )
        }

        Spacer(Modifier.height(LsSpace.card))
    }
        }

        AnimatedVisibility(
            visible = showFaq,
            enter = slideInHorizontally { it } + fadeIn(),
            exit = slideOutHorizontally { it } + fadeOut()
        ) {
            FaqPage(onBack = { showFaq = false }, modifier = modifier)
        }
    }

    openSourceLicense?.let { license ->
        OpenSourceLicenseDialog(license, onDismiss = { openSourceLicense = null })
    }

    if (showPrivilegeIntro) {
        LsAlertDialog(
            onDismissRequest = { showPrivilegeIntro = false },
            title = { Text("特权服务", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "此页面用于管理特权服务。授权后，牛跳跳可执行少数固定操作，" +
                        "例如写入系统设置或加入电池优化白名单。\n\n" +
                        "支持 ADB、Shizuku 或 Root；请按所选通道完成连接和授权。" +
                        "基础跳过功能仍由 Android 无障碍服务提供，不需要特权服务。",
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = c.textSecondary
                )
            },
            confirmButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = {
                    showPrivilegeIntro = false
                    try {
                        context.startActivity(
                            android.content.Intent(
                                context,
                                com.sheepskip.app.PrivilegeActivity::class.java
                            )
                        )
                    } catch (_: Exception) {
                    }
                }) { Text("我知道了") }
            }
        )
    }

    // 提示文案编辑弹窗（与首页共用一份，见 ToastTextDialog 的注释）
    if (showToastDialog) {
        ToastTextDialog(
            settings = settings,
            onDismiss = { showToastDialog = false },
            onSaved = { toastText = it }
        )
    }

    /*
     * 发现新版本弹窗（2026-11-22）。
     *
     * 用 LsAlertDialog 保持全局一致的视觉（C17 靠下弹窗 + 两个等宽胶囊）。
     * 「去下载」先下到 filesDir/update/ 再交给系统安装器 —— 不给用户一个
     * 只会跳浏览器的按钮，那样装完还得自己找文件。
     */
    if (showUpdateDialog && updateInfo != null) {
        val info = updateInfo!!
        val sizeText = if (info.sizeBytes > 0)
            " · ${"%.1f".format(info.sizeBytes / 1024.0 / 1024.0)}MB" else ""
        LsAlertDialog(
            onDismissRequest = { showUpdateDialog = false },
            title = {
                Text(
                    "发现新版本 ${info.versionName}",
                    color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column {
                    Text(
                        "当前版本 $versionName$sizeText",
                        fontSize = 13.sp, lineHeight = 19.sp, color = c.textSecondary
                    )
                    if (info.notes.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        /*
                         * 更新说明可能很长（2026-11-22 2.0 大版本是 6 条）：
                         * 高度随内容长，最多 300dp；超出后内容内部滚动，
                         * 右侧给一条 3dp 的细指示条（只有内容超高时才出现），
                         * 这样底部两个胶囊永远不会被顶出屏幕。
                         */
                        val notesScroll = rememberScrollState()
                        androidx.compose.foundation.layout.BoxWithConstraints(
                            Modifier.fillMaxWidth().heightIn(max = 300.dp)
                        ) {
                            val trackH = maxHeight
                            Text(
                                info.notes,
                                fontSize = 12.5.sp, lineHeight = 19.sp, color = c.textSecondary,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .verticalScroll(notesScroll)
                                    .padding(end = 10.dp)
                            )
                            if (notesScroll.maxValue > 0) {
                                // 轨道
                                Box(
                                    Modifier
                                        .align(Alignment.CenterEnd)
                                        .width(3.dp)
                                        .height(trackH)
                                        .clip(androidx.compose.foundation.shape.RoundedCornerShape(2.dp))
                                        .background(c.divider.copy(alpha = 0.55f))
                                )
                                // 滑块：长度按 可见高度/总内容 估算，位置按滚动进度
                                val thumbH =
                                    (trackH * (trackH / (trackH + notesScroll.maxValue.dp)))
                                        .coerceAtLeast(26.dp)
                                val progress =
                                    notesScroll.value.toFloat() / notesScroll.maxValue.toFloat()
                                Box(
                                    Modifier
                                        .align(Alignment.TopEnd)
                                        .offset(y = (trackH - thumbH) * progress)
                                        .width(3.dp)
                                        .height(thumbH)
                                        .clip(androidx.compose.foundation.shape.RoundedCornerShape(2.dp))
                                        .background(c.textTertiary.copy(alpha = 0.60f))
                                )
                            }
                        }
                    }
                    if (downloadMsg.isNotEmpty() && updateState == UpdateUiState.DOWNLOADING) {
                        Spacer(Modifier.height(10.dp))
                        Text(downloadMsg, fontSize = 12.5.sp, color = c.accentText)
                    }
                    if (info.url.isEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "更新源没有提供下载地址，请到下载页手动下载。",
                            fontSize = 12.5.sp, lineHeight = 19.sp, color = c.textTertiary
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    onClick = {
                        if (updateState != UpdateUiState.DOWNLOADING) {
                            if (info.url.isEmpty()) {
                                showUpdateDialog = false
                            } else {
                                updateState = UpdateUiState.DOWNLOADING
                                downloadMsg = "正在下载 ${info.versionName}…"
                                // 后台线程下载，完成后回主线程调系统安装器
                                Thread {
                                    android.os.Process.setThreadPriority(
                                        android.os.Process.THREAD_PRIORITY_BACKGROUND
                                    )
                                    val result: java.io.File? = try {
                                        UpdateChecker.downloadApk(context, info.url, info.versionName)
                                    } catch (e: Exception) {
                                        downloadMsg = "下载失败：${e.message ?: e.javaClass.simpleName}"
                                        null
                                    }
                                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                                        if (result == null) {
                                            updateState = UpdateUiState.HAS_UPDATE
                                        } else {
                                            downloadMsg = ""
                                            updateState = UpdateUiState.IDLE
                                            showUpdateDialog = false
                                            installApk(result)
                                        }
                                    }
                                }.apply { name = "sheepskip-update-download" }.start()
                            }
                        }
                    }
                ) { Text(if (updateState == UpdateUiState.DOWNLOADING) "下载中…" else "去下载") }
            },
            dismissButton = {
                TextButton(
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    onClick = { showUpdateDialog = false }
                ) { Text("稍后") }
            }
        )
    }

}

private enum class OpenSourceLicense(val title: String, val assetPath: String) {
    LIBADB("LibADB · Apache-2.0 / BSD-3-Clause", "open_source/LibADB-COPYING.txt"),
    GKD("GKD · GPL-3.0", "open_source/GPL-3.0.txt"),
    SHIZUKU("Shizuku API · MIT", "open_source/Shizuku-MIT.txt"),
    SPAKE2("SPAKE2 · LGPL-3.0", "open_source/SPAKE2-LGPL-3.0.txt"),
    BOUNCY_CASTLE("Bouncy Castle · MIT", "open_source/BouncyCastle-LICENSE.html"),
    APACHE("Apache License 2.0", "open_source/Apache-2.0.txt")
}

@Composable
private fun OpenSourceLicenseDialog(license: OpenSourceLicense, onDismiss: () -> Unit) {
    val c = ls
    val assets = LocalContext.current.assets
    val maxTextHeight = (LocalConfiguration.current.screenHeightDp.dp * 0.48f).coerceAtMost(420.dp)
    var licenseText by remember(license) { mutableStateOf<String?>(null) }
    LaunchedEffect(assets, license) {
        val text = withContext(Dispatchers.IO) {
            try {
                assets.open(license.assetPath).bufferedReader().use { it.readText() }
            } catch (_: java.io.IOException) {
                "无法读取随应用附带的许可证正文。"
            }
        }
        licenseText = text
    }
    LsAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(license.title, color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
        text = {
            Text(
                text = licenseText ?: "正在读取许可证…",
                modifier = Modifier.fillMaxWidth().heightIn(max = maxTextHeight)
                    .verticalScroll(rememberScrollState()),
                fontSize = 13.sp, lineHeight = 20.sp, color = c.textSecondary
            )
        },
        confirmButton = { Text("关闭", color = c.accentText) },
        onConfirm = onDismiss
    )
}

private enum class KeepAliveRom(
    val label: String,
    val accessibilityPath: String,
    val autostartPath: String?,
    val backgroundPath: String,
    val recentsLock: String? = "长按牛跳跳卡片，或点卡片菜单，选择「锁定」（部分机型需下拉卡片）。"
) {
    COLOROS("ColorOS", "其他设置 → 辅助功能 → 无障碍 → 已下载服务",
        "设置 → 应用 → 自启动，找到牛跳跳打开；同页的「关联启动」也建议允许。",
        "应用详情 → 耗电管理，选「完全允许后台」或开启「允许后台活动」。"),
    HYPEROS("澎湃OS / MIUI", "更多设置 → 无障碍 → 已下载的服务",
        "若应用详情没有此开关，到「设置 → 应用设置 → 授权管理 → 自启动」允许牛跳跳。",
        "应用详情 → 省电策略，选择「无限制」。"),
    ORIGINOS("vivo / iQOO", "快捷与辅助 → 无障碍 → 已下载服务",
        "若应用详情没有此开关，到「i管家 → 应用管理 → 权限管理 → 自启动」允许牛跳跳。",
        "设置 → 电池 → 后台耗电管理，允许牛跳跳后台高耗电。"),
    MAGICOS("华为 / 荣耀", "辅助功能 → 无障碍 → 已安装的服务",
        "若应用详情没有此开关，到「设置 → 应用 → 应用启动管理」，关闭自动管理并开启自启动和关联启动。",
        "设置 → 应用 → 应用启动管理，关闭牛跳跳的自动管理，再允许后台活动。"),
    FLYME("Flyme", "无障碍 → 已下载的服务",
        "若应用详情没有此开关，到「手机管家 → 权限管理 → 自启动」查看。",
        "手机管家 → 权限管理 → 后台管理，允许牛跳跳后台运行。"),
    SAMSUNG("One UI", "辅助功能 → 已安装的应用", null,
        "应用详情 → 电池，选择「不受限制」；如有休眠应用列表，也请检查牛跳跳不在其中。",
        "点牛跳跳卡片顶部的应用图标，若菜单有「保持打开」就选择它。"),
    OTHER("Android", "无障碍 → 已下载的服务", null,
        "应用详情 → 电池，若有「不受限制」或「允许后台运行」就开启。", null);

    companion object {
        fun detect(manufacturer: String, brand: String, colorOsDetected: Boolean): KeepAliveRom {
            val device = "$manufacturer $brand".lowercase()
            return when {
                "meizu" in device || "flyme" in device -> FLYME
                colorOsDetected || "oppo" in device || "realme" in device -> COLOROS
                listOf("xiaomi", "redmi", "poco").any { it in device } -> HYPEROS
                "vivo" in device || "iqoo" in device -> ORIGINOS
                "honor" in device || "huawei" in device -> MAGICOS
                "samsung" in device -> SAMSUNG
                else -> OTHER
            }
        }
    }
}

/**
 * 检查更新的界面状态（2026-11-22）。
 *
 * IDLE 兼「还没查」与「查完无新版」两种情形 —— 两者界面表现一致（胶囊可点、无提示），
 * 不额外拆一个 NEVER_CHECKED，避免状态机无谓地变复杂。
 */
private enum class UpdateUiState { IDLE, CHECKING, HAS_UPDATE, DOWNLOADING }

private data class KeepAliveStatus(
    val authorized: Boolean,
    val batteryWhitelisted: Boolean,
    val backgroundRestricted: Boolean?,
    val shortcut: AccessibilityShortcut.Status
)

private enum class KeepAlivePrompt { AUTOMATION, SHORTCUT, HIDE_RECENTS }

@Composable
private fun KeepAliveSettings(
    settings: Settings,
    onForegroundServiceChange: (Boolean) -> Unit,
    onCompanionScope: () -> Unit,
    onPrivilege: () -> Unit
) {
    val context = LocalContext.current
    val app = context.applicationContext
    val c = ls
    val scope = rememberCoroutineScope()
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val hasColorGuard = remember(app) { hasPaymentGuard(app) }
    val rom = remember(app, hasColorGuard) {
        val colorOsDetected = hasColorGuard || runCatching {
            @Suppress("DEPRECATION")
            app.packageManager.getPackageInfo("com.oplus.customize.coreapp", 0)
        }.isSuccess
        KeepAliveRom.detect(Build.MANUFACTURER, Build.BRAND, colorOsDetected)
    }
    var status by remember { mutableStateOf<KeepAliveStatus?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var expanded by remember { mutableStateOf(false) }
    val automation by com.sheepskip.app.priv.AutomationRuntime.status.collectAsState()
    val automationMode = com.sheepskip.app.priv.AutomationRuntime.isSelected(app)
    var modeBusy by remember { mutableStateOf(false) }
    var prompt by remember { mutableStateOf<KeepAlivePrompt?>(null) }
    var shortcutBusy by remember { mutableStateOf(false) }
    var recentsBusy by remember { mutableStateOf(false) }
    val shortcutSet = status?.shortcut?.let { it.enabled && it.targetsMainService } == true
    settings.revision.intValue
    val hidden = settings.hideFromRecents

    DisposableEffect(app, lifecycle) {
        val lifecycleObserver = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) refresh++
        }
        val resolver = app.contentResolver
        val secureObserver = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) refresh++
            }
        }
        listOf(
            android.provider.Settings.Secure.ACCESSIBILITY_ENABLED,
            android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "accessibility_shortcut_enabled",
            "accessibility_shortcut_target_service"
        ).forEach { key ->
            runCatching {
                resolver.registerContentObserver(android.provider.Settings.Secure.getUriFor(key), false, secureObserver)
            }
        }
        lifecycle.addObserver(lifecycleObserver)
        onDispose {
            lifecycle.removeObserver(lifecycleObserver)
            resolver.unregisterContentObserver(secureObserver)
        }
    }
    LaunchedEffect(app, refresh) {
        status = withContext(Dispatchers.IO) {
            KeepAliveStatus(
                A11yRestore.isMainAuthorized(app),
                isBatteryWhitelisted(app),
                if (Build.VERSION.SDK_INT >= 28) runCatching {
                    app.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted
                }.getOrNull() else null,
                AccessibilityShortcut.status(app)
            )
        }
    }

    fun updateRecents(hide: Boolean) {
        if (recentsBusy) return
        recentsBusy = true
        scope.launch {
            try {
                val applied = withContext(Dispatchers.IO) {
                    RecentsVisibility.update(app, settings, hide)
                }
                if (!applied) Toast.makeText(context, "系统未能更改最近任务显示", Toast.LENGTH_SHORT).show()
            } finally {
                recentsBusy = false
            }
        }
    }

    SectionHeader("保活运行", hint = rom.label)
    Spacer(Modifier.height(LsSpace.groupAfter))
    LSCard {
        SettingRow(
            title = "工作模式",
            subtitle = if (automationMode) automation.message else "使用系统无障碍服务，无需特权服务。",

            trailing = {
                Box {
                    Row(
                        Modifier.clickable { expanded = true }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(if (modeBusy || automation.busy) "正在切换" else if (automationMode) "自动化" else "无障碍服务", fontSize = 13.sp, color = c.accentText)
                        Icon(Icons.Filled.ExpandMore, "选择工作模式", Modifier.size(18.dp), tint = c.accentText)
                    }
                    com.sheepskip.app.ui.LsDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        com.sheepskip.app.ui.LsMenuChoice(text = "无障碍服务", selected = !automationMode,
                            enabled = !modeBusy && !automation.busy, onClick = {
                                expanded = false
                                if (automationMode) {
                                    modeBusy = true
                                    com.sheepskip.app.priv.AutomationRuntime.useAccessibility(app) { ok ->
                                        modeBusy = false
                                        if (!ok) openAccessibilitySettings(context)
                                    }
                                }
                            })
                        com.sheepskip.app.ui.LsMenuChoice(text = "自动化", selected = automationMode,
                            enabled = !modeBusy && !automation.busy, onClick = {
                                expanded = false
                                prompt = KeepAlivePrompt.AUTOMATION
                            })
                    }
                }
            },
            onClick = { expanded = true }
        )
        LSHorizontalDivider()
        SettingRow(title = "暂停伴生", subtitle = "已选择 ${settings.companionPausedApps().size} 个应用 · 仅自动化模式生效",
            trailing = { Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = c.textTertiary) },
            onClick = onCompanionScope)
        LSHorizontalDivider()
        val authorized = status?.authorized
        SettingRow(
            title = "无障碍服务",
            subtitle = if (automationMode) "无需开启普通服务；纯伴生由自动化自动管理，请勿手工开启。" else when (authorized) {
                true -> if (settings.silentMode) "系统开关已开启；首页已暂停跳过规则。" else "系统无障碍开关已开启。"
                false -> "设置 → ${rom.accessibilityPath} → 牛跳跳。若开关不可用，请先看应用详情中的系统提示。"
                null -> "正在读取系统设置…"
            },
            leading = { StatusDot(authorized == true, neutral = authorized == null) },
            trailing = {
                if (automationMode) NeutralPill("无需开启", small = true)
                else when (authorized) {
                    true -> NeutralPill("已启用", small = true)
                    false -> GreenPill("去设置", { openAccessibilitySettings(context) }, small = true)
                    null -> Unit
                }
            },
            onClick = { openAccessibilitySettings(context) }
        )
        rom.recentsLock?.let { path ->
            LSHorizontalDivider()
            SettingRow(
                title = "最近任务锁定牛跳跳",
                subtitle = if (hidden) "后台隐藏已开启。请先关闭隐藏，再到最近任务锁定牛跳跳。"
                else "从屏幕底部上滑并停顿（或按多任务键）。$path 锁定可避免一键清理；应用无法检测锁定状态。"
            )
        }
        rom.autostartPath?.let { path ->
            LSHorizontalDivider()
            SettingRow(
                title = "允许自启动",
                subtitle = "$path 应用无法读取厂商开关，请在系统中确认。",
                trailing = {
                    GreenPill("去设置", {
                        if (!openAutoStartSettings(context) && rom == KeepAliveRom.COLOROS) {
                            Toast.makeText(context, "请到 设置 → 应用 → 自启动 中允许牛跳跳", Toast.LENGTH_LONG).show()
                        }
                    }, small = true)
                }
            )
        }
        LSHorizontalDivider()
        SettingRow(
            title = "完全允许后台",
            subtitle = rom.backgroundPath + when (status?.backgroundRestricted) {
                true -> " Android 报告后台受限。"
                false -> " Android 未报告后台受限；厂商开关仍需手动确认。"
                null -> " 厂商开关需手动确认。"
            },
            trailing = { GreenPill("去设置", { openAppDetails(context) }, small = true) }
        )
        LSHorizontalDivider()
        SettingRow(
            title = "电池优化白名单",
            subtitle = "这是 Android 的电池优化豁免，与厂商后台开关不同。",
            leading = { StatusDot(status?.batteryWhitelisted == true, neutral = status == null) },
            trailing = {
                if (status?.batteryWhitelisted == true) NeutralPill("已豁免", small = true)
                else if (status != null) GreenPill("去设置", { requestBatteryWhitelist(context) }, small = true)
            }
        )
        if (rom == KeepAliveRom.COLOROS && hasColorGuard) {
            LSHorizontalDivider()
            SettingRow(
                title = "支付保护里「信任此应用」",
                subtitle = "手机管家 → 支付保护 → 检测到牛跳跳在用无障碍 → 点「信任此应用」。不加白名单，微信、支付宝可能直接拒付。应用无法读取名单。",
                trailing = {
                    GreenPill("去手机管家", {
                        if (!openPaymentGuard(context)) {
                            Toast.makeText(context, "请手动打开手机管家 → 支付保护", Toast.LENGTH_LONG).show()
                        }
                    }, small = true)
                }
            )
        } else if (rom == KeepAliveRom.FLYME) {
            LSHorizontalDivider()
            SettingRow(
                title = "关闭支付保护（可选）",
                subtitle = "若确认支付保护影响服务，可到手机管家 → 设置 → Flyme 支付保护查看。关闭会减少系统支付防护，建议保持开启。",
                trailing = {
                    GreenPill("去查看", {
                        val opened = runCatching {
                            val entry = context.packageManager.getLaunchIntentForPackage("com.meizu.safe")
                                ?: return@runCatching false
                            context.startActivity(entry.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            true
                        }.getOrDefault(false)
                        if (!opened) Toast.makeText(context, "请手动打开手机管家 → 设置 → 支付保护", Toast.LENGTH_LONG).show()
                    }, small = true)
                }
            )
        }
    }

    Spacer(Modifier.height(LsSpace.groupBefore))
    SectionHeader("增强的保活策略", hint = "服务易掉线时再按需启用")
    Spacer(Modifier.height(LsSpace.groupAfter))
    LSCard {
        SettingRow(
            title = "无障碍快捷键",
            subtitle = if (automationMode) "此快捷键只控制无障碍模式。自动化请用首页开关或快捷磁贴启停。"
            else if (shortcutSet) "系统快捷键已指向牛跳跳。长按音量＋和音量－可尝试启停。"
            else "长按音量＋和音量－启停牛跳跳。有系统设置权限时可直接绑定，否则到系统无障碍设置手动配置。",
            trailing = {
                if (automationMode) NeutralPill("不适用", small = true)
                else if (shortcutSet) NeutralPill("已配置", small = true)
                else GreenPill(if (shortcutBusy) "设置中…" else "启用", {
                    if (!shortcutBusy) {
                        if (SkipService.canWriteSecure(app)) prompt = KeepAlivePrompt.SHORTCUT
                        else openAccessibilitySettings(context)
                    }
                }, small = true)
            }
        )
        LSHorizontalDivider()
        SettingRow(
            title = "前台服务",
            subtitle = if (automationMode) "自动化运行时必须保留静默通知；此开关仅保存无障碍模式下的偏好。"
                else "开启后可降低被系统回收的概率，可能增加耗电。通知获准时会常驻通知栏。",
            trailing = { LSSwitch(checked = settings.foregroundService, onCheckedChange = onForegroundServiceChange) }
        )
        LSHorizontalDivider()
        SettingRow(
            title = "后台隐藏",
            subtitle = "从最近任务移除牛跳跳卡片。与任务锁定二选一，开启前请先手动解锁。",
            trailing = {
                LSSwitch(checked = hidden) { hide ->
                    if (!recentsBusy) {
                        if (hide) prompt = KeepAlivePrompt.HIDE_RECENTS else updateRecents(false)
                    }
                }
            }
        )
        LSHorizontalDivider()
        SettingRow(
            title = "特权服务",
            subtitle = "通过 ADB、Shizuku 或 Root 配置辅助权限。服务异常断开时，已有的无障碍自愈会在权限允许时尝试重新绑定。",
            trailing = { Icon(Icons.Outlined.ChevronRight, null, tint = c.textSecondary) },
            onClick = onPrivilege
        )
    }

    when (prompt) {
        KeepAlivePrompt.AUTOMATION -> KeepAliveDialog("启用自动化",
            "通过特权服务接收界面事件并执行同一套规则，不依赖普通无障碍服务。需要 Android 8 以上。可连接 ADB、Shizuku，或在此次启用时确认 Root 授权。\n\n启动成功后停用牛跳跳的普通规则无障碍，自动管理「牛跳跳纯伴生服务（请勿手工开启）」以辅助后台运行；纯伴生不读取界面、不执行手势，不影响其他辅助工具。特权失效时停止动作，不暗中切回无障碍。自动化运行期间保留一条静默通知，不修改你的前台服务开关。",
            "启用", { prompt = null }, {
                modeBusy = true
                com.sheepskip.app.priv.AutomationRuntime.start(app) { ok ->
                    modeBusy = false
                    if (!ok) Toast.makeText(context, com.sheepskip.app.priv.AutomationRuntime.status.value.message, Toast.LENGTH_LONG).show()
                    refresh++
                }
            })
        KeepAlivePrompt.HIDE_RECENTS -> KeepAliveDialog("先解除最近任务锁定",
            "如果牛跳跳已锁定，请先在最近任务中手动解锁。牛跳跳无法检测锁定状态。",
            "已解锁或未锁定", { prompt = null }, { updateRecents(true) })
        KeepAlivePrompt.SHORTCUT -> KeepAliveDialog("绑定双音量键",
            "这会把双音量键的快捷目标改为牛跳跳，替换原有目标，但不会关闭其他无障碍服务。",
            "确认绑定", { prompt = null }, {
                shortcutBusy = true
                scope.launch {
                    try {
                        val ok = withContext(Dispatchers.IO) { AccessibilityShortcut.restore(app) }
                        refresh++
                        if (!ok) openAccessibilitySettings(context)
                    } finally {
                        shortcutBusy = false
                    }
                }
            })
        null -> Unit
    }
}

@Composable
private fun KeepAliveDialog(
    title: String,
    description: String,
    confirm: String,
    onDismiss: () -> Unit,
    onConfirm: (() -> Unit)? = null
) {
    val c = ls
    LsAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
        text = { Text(description, color = c.textSecondary, fontSize = 13.sp, lineHeight = 20.sp) },
        confirmButton = { Text(confirm, color = c.accentText) },
        onConfirm = { onDismiss(); onConfirm?.invoke() },
        dismissButton = if (onConfirm == null) null else { { Text("取消", color = c.textSecondary) } }
    )
}
