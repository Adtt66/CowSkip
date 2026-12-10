package com.sheepskip.app.ui.pages

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.sheepskip.app.data.Settings
import com.sheepskip.app.priv.AdbDiscovery
import com.sheepskip.app.priv.AdbKey
import com.sheepskip.app.priv.AdbPairService
import com.sheepskip.app.priv.BrandSetup
import com.sheepskip.app.priv.CommandRegistry
import com.sheepskip.app.priv.Privilege
import com.sheepskip.app.priv.PrivilegeService
import com.sheepskip.app.ui.LsAlertDialog
import com.sheepskip.app.ui.*
import com.sheepskip.app.ui.theme.LsSpace
import com.sheepskip.app.ui.theme.ls
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Info
import com.sheepskip.app.ui.lsEdge
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import rikka.shizuku.Shizuku

/**
 * 特权服务页。
 *
 * 形态参照 GKD 的 priv 模块（「特权服务」页）：状态卡 + 通道页签 + 启动 + 启动日志。
 * 下面的「一键配置」是牛跳跳自己的东西：按机型品牌给出**有针对性**的系统命令。
 */
@Composable
fun PrivilegePage(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val c = ls
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val main = remember { Handler(Looper.getMainLooper()) }
    var tab by remember { mutableStateOf(0) }
    var showIntro by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var lastResult by remember { mutableStateOf<String?>(null) }
    var showStopAsk by remember { mutableStateOf(false) }
    val setupCmds = remember { BrandSetup.commands() }

    val lifecycleOwner = LocalLifecycleOwner.current
    var shizukuState by remember { mutableStateOf(Privilege.shizukuState()) }
    DisposableEffect(lifecycleOwner) {
        val onReceived = Shizuku.OnBinderReceivedListener { shizukuState = Privilege.shizukuState() }
        val onDead = Shizuku.OnBinderDeadListener { shizukuState = Privilege.shizukuState() }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) shizukuState = Privilege.shizukuState()
        }
        Shizuku.addBinderReceivedListener(onReceived)
        Shizuku.addBinderDeadListener(onDead)
        lifecycleOwner.lifecycle.addObserver(observer)
        shizukuState = Privilege.shizukuState()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            Shizuku.removeBinderDeadListener(onDead)
            Shizuku.removeBinderReceivedListener(onReceived)
        }
    }

    BackHandler { onBack() }

    fun runCommand(title: String, command: String, timeoutMs: Long = 20_000L) {
        if (busy) return
        busy = true
        lastResult = null
        val channel = when (PrivilegeService.source) {
            "Root" -> Privilege.Channel.ROOT
            "Shizuku" -> Privilege.Channel.SHIZUKU
            "ADB" -> Privilege.Channel.ADB
            else -> if (Privilege.shizukuReady()) Privilege.Channel.SHIZUKU
            else Privilege.Channel.ROOT
        }
        Thread {
            val r = Privilege.exec(context, channel, command, timeoutMs)
            main.post {
                busy = false
                lastResult = "${title}：${if (r.ok) "成功" else "失败"}" +
                    (r.error ?: r.output.take(200).ifEmpty { "退出码 ${r.exitCode}" })
                PrivilegeService.log(lastResult!!)
            }
        }.start()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(c.background)
    ) {
        /*
         * 页头与应用详情统一（2026-11-20）：透明底 + 40dp 白底圆形返回 + 黑字标题；
         * 右侧「说明」也换成同尺寸的圆形按钮，不再是无底色的白色图标。
         */
        Row(
            Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(top = 10.dp + com.sheepskip.app.ui.theme.LsSpace.statusGlass)
                .padding(horizontal = 16.dp)
                .padding(bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(50))
                    .background(c.card)
                    .lsEdge(RoundedCornerShape(50))
                    .clickable(onClick = onBack),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Outlined.ArrowBack,
                    contentDescription = "返回",
                    tint = c.textPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Text(
                "特权服务",
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold,
                color = c.textPrimary,
                modifier = Modifier.weight(1f)
            )
            Box(
                Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(50))
                    .background(c.card)
                    .lsEdge(RoundedCornerShape(50))
                    .clickable { showIntro = true },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Outlined.Info,
                    contentDescription = "说明",
                    tint = c.textPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            Spacer(Modifier.height(14.dp))

            // ---- 状态卡 ----
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = if (PrivilegeService.running) c.accentSoft else c.card
            ) {
                Row(
                    Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            PrivilegeService.stateText(),
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = c.textPrimary
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            PrivilegeService.sourceText(),
                            fontSize = 12.sp,
                            color = c.textSecondary
                        )
                    }
                    if (PrivilegeService.running) {
                        /* 停止做成一个圆形按钮（跟瞬启的「特权服务」页一致） */
                        Surface(
                            modifier = Modifier
                                .size(42.dp)
                                .clickable { showStopAsk = true },
                            shape = RoundedCornerShape(50),
                            color = c.accentSoft
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Filled.Stop,
                                    contentDescription = "停止",
                                    tint = c.accent,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            SegmentedTabs(
                tabs = listOf("Root", "ADB", "手动", "外部"),
                selected = tab,
                onSelect = { tab = it }
            )
            Spacer(Modifier.height(14.dp))

            // ---- 各页签 ----
            when (tab) {
                0 -> RootTab(
                    busy = busy,
                    onStart = { PrivilegeService.startRoot(context) { } },
                    onInstallBootScript = {
                        if (busy) return@RootTab
                        busy = true
                        lastResult = null
                        Thread {
                            val ok = com.sheepskip.app.RootShell.available() &&
                                com.sheepskip.app.A11yRestore.installBootScript(context.applicationContext)
                            main.post {
                                busy = false
                                lastResult = if (ok) "开机自愈脚本已备份并更新" else "开机自愈脚本安装失败，请检查 Root 授权和日志"
                                PrivilegeService.log(lastResult!!)
                            }
                        }.apply { name = "sheepskip-boot-script-install" }.start()
                    }
                )
                1 -> AdbTab(
                    /*
                     * PrivilegePage 是独立 Activity（不是主 tab），拿不到主实例，
                     * 这里记住一个单例复用；revision 订阅在页内通过 settings.revision 读实现。
                     */
                    remember { com.sheepskip.app.data.Settings(context) }
                )
                2 -> ManualTab()
                else -> ExternalTab(
                    busy = busy,
                    state = shizukuState,
                    onStart = { PrivilegeService.startShizuku { } },
                    onRequestPermission = {
                        Privilege.requestShizukuPermission { ok, msg ->
                            shizukuState = Privilege.shizukuState()
                            PrivilegeService.log("Shizuku 授权：$msg")
                            lastResult = msg
                            // 刚授权就顺手把写系统设置权限补上，不用用户再点一次工具按钮。
                            if (ok) com.sheepskip.app.priv.Privilege
                                .autoGrantWriteSecure(context, "shizuku_permission_granted")
                        }
                    },
                    onStartWithRoot = {
                        Thread {
                            Privilege.startShizukuWithRoot { ok, msg ->
                                main.post {
                                    PrivilegeService.log("Shizuku 启动：$msg")
                                    lastResult = msg
                                }
                            }
                        }.start()
                    }
                )
            }

            // ---- 启动日志（手动那一页不显示：命令是在电脑上跑的，我们这边不会有日志）----
            if (tab != 2) {
                Spacer(Modifier.height(16.dp))
                SectionHeader(
                    "启动日志",
                    hint = "最近 ${PrivilegeService.logs.size} 条",
                    trailing = {
                        Row {
                            IconButton(onClick = {
                                clipboard.setText(
                                    AnnotatedString(PrivilegeService.logs.joinToString("\n"))
                                )
                            }) {
                                Icon(
                                    Icons.Filled.ContentCopy,
                                    contentDescription = "复制日志",
                                    tint = c.textSecondary
                                )
                            }
                            IconButton(onClick = { PrivilegeService.clearLogs() }) {
                                Icon(
                                    Icons.Filled.Close,
                                    contentDescription = "清空",
                                    tint = c.textSecondary
                                )
                            }
                        }
                    }
                )
                LSCard(padding = 10.dp) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = c.background
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            if (PrivilegeService.logs.isEmpty()) {
                                Text(
                                    "还没有记录",
                                    fontSize = 12.sp,
                                    color = c.textSecondary
                                )
                            } else {
                                PrivilegeService.logs.forEach {
                                    Text(
                                        it,
                                        fontSize = 11.sp,
                                        lineHeight = 16.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = c.textSecondary
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // ---- 一键配置（按品牌的有针对性命令）----
            Spacer(Modifier.height(18.dp))
            SectionHeader("一键配置", hint = BrandSetup.brandLabel())
            Text(
                if (BrandSetup.isColorOs()) {
                    "按你这台机器的牌子挑好了这几条，逐条执行即可。"
                } else {
                    "你的机型没有那套专有页面，只保留 WSS 授权和解除权限限制。"
                },
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = c.textSecondary
            )
            Spacer(Modifier.height(8.dp))
            setupCmds.forEach { cmd ->
                Spacer(Modifier.height(8.dp))
                LSCard(padding = 12.dp) {
                    Text(
                        cmd.title,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.textPrimary
                    )
                    cmd.note?.let {
                        Spacer(Modifier.height(3.dp))
                        Text(it, fontSize = 11.sp, lineHeight = 16.sp, color = c.textSecondary)
                    }
                    Spacer(Modifier.height(8.dp))
                    CommandLine(cmd.displayCommand, onCopy = { clipboard.setText(AnnotatedString(cmd.displayCommand)) })
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GreenPill(
                            if (busy) "执行中" else "执行",
                            onClick = { runCommand(cmd.title, cmd.command) },
                            small = true
                        )
                        GreenPill(
                            "复制",
                            onClick = { clipboard.setText(AnnotatedString(cmd.displayCommand)) },
                            small = true
                        )
                    }
                }
            }

            // ---- 自定义命令（设计文档：允许用户自行添加）----
            Spacer(Modifier.height(18.dp))
            SectionHeader("自定义命令", hint = "自己加的命令也要显式确认")
            CustomCommandSection(context)

            Spacer(Modifier.height(26.dp))
        }
    }

    if (showStopAsk) {
        LsAlertDialog(
            onDismissRequest = { showStopAsk = false },
            title = { Text("停止服务？", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "当前授权连接将被关闭",
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = c.textSecondary
                )
            },
            confirmButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = {
                    showStopAsk = false
                    PrivilegeService.stop()
                }) { Text("停止", color = c.accent) }
            },
            dismissButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = { showStopAsk = false }) { Text("取消", color = c.textSecondary) }
            }
        )
    }

    if (showIntro) {
        LsAlertDialog(
            onDismissRequest = { showIntro = false },
            title = { Text("特权服务", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "此页面用于启动和管理特权服务。连通后，牛跳跳可以用它执行少数几条系统级命令" +
                        "（写入系统设置、加入电池豁免名单等）；断开后，这些功能将不可用。\n\n" +
                        "特权服务参考开源项目 priv-kit（自有特权运行时）的思路实现，" +
                        "不依赖外部授权器授权：能用 root 就走 root，没有 root 就用 Shizuku，" +
                        "两者都拿不到时这一页的命令都执行不了。",
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = c.textSecondary
                )
            },
            confirmButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = { showIntro = false }) { Text("我知道了") }
            }
        )
    }
}

@Composable
private fun RootTab(busy: Boolean, onStart: () -> Unit, onInstallBootScript: () -> Unit) {
    val c = ls
    LSCard(padding = 14.dp) {
        Text(
            "设备有 root 时走这条。点「启动」会真的调一次 su 确认拿得到权限" +
                "（第一次可能弹授权框，同意即可）。",
            fontSize = 12.sp,
            lineHeight = 18.sp,
            color = c.textSecondary
        )
        Spacer(Modifier.height(12.dp))
        PrimaryButton(if (busy) "处理中" else "启 动", enabled = !busy, onClick = onStart)
        Spacer(Modifier.height(com.sheepskip.app.ui.theme.LsSpace.groupAfter))
        TextButton(onClick = onInstallBootScript, enabled = !busy) { Text("安装 / 更新开机自愈脚本") }
        Text(
            "可选 Root 增强：先备份现有牛跳跳脚本，再更新为单服务开机恢复；不安装常驻轮询。普通自动恢复仍使用写系统设置权限。",
            fontSize = 12.sp, lineHeight = 18.sp, color = c.textSecondary
        )
    }
}

@Composable
private fun AdbTab(settings: com.sheepskip.app.data.Settings) {
    val c = ls
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(settings.adbChannelEnabled) }
    var fingerprint by remember { mutableStateOf<String?>(null) }
    var services by remember { mutableStateOf(listOf<AdbDiscovery.Found>()) }
    var showPair by remember { mutableStateOf(false) }
    var pairHint by remember { mutableStateOf<String?>(null) }
    val pairPrefs = remember { context.getSharedPreferences("adb_pairing", Context.MODE_PRIVATE) }
    var adbPaired by remember { mutableStateOf(pairPrefs.getBoolean("paired", false)) }
    val main = remember { Handler(Looper.getMainLooper()) }
    var showPairHelp by remember { mutableStateOf(false) }
    var showTcpHelp by remember { mutableStateOf(false) }
    var manualPort by remember { mutableStateOf(pairPrefs.getInt("connect_port", 0).takeIf { it > 0 }?.toString().orEmpty()) }
    val discovery = remember { AdbDiscovery(context) { services = it } }
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentEnabled by rememberUpdatedState(enabled)
    val permissions = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (!currentEnabled) return@rememberLauncherForActivityResult
        if (adbPairPermissions(context).isEmpty()) {
            discovery.stop()
            discovery.start()
            AdbPairService.start(context)
            showPair = true
        } else {
            pairHint = "通知配对需要通知和本地网络权限，请在系统应用权限中允许后重试。"
        }
    }
    fun beginPairing() {
        if (android.os.Build.VERSION.SDK_INT < 30) {
            pairHint = "系统无线调试配对需要 Android 11 或更新版本。"
            return
        }
        val missing = adbPairPermissions(context)
        if (missing.isNotEmpty()) permissions.launch(missing.toTypedArray())
        else {
            AdbPairService.start(context)
            showPair = true
        }
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                adbPaired = pairPrefs.getBoolean("paired", false)
                PrivilegeService.refreshAdbState()
                if (currentEnabled && PrivilegeService.source != "ADB") discovery.start()
            } else if (event == Lifecycle.Event.ON_PAUSE) {
                discovery.stop()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    /*
     * 这条通道不常驻：开关打开才生成密钥、才跑 mDNS 发现；关掉立刻停。
     * 它连的是**局域网里的本机**（无线调试），不是互联网，也不上传任何东西。
     *
     * Android 16 起，发现局域网里的 mDNS 服务要**运行时**申请 ACCESS_LOCAL_NETWORK ——
     * 只在 manifest 里声明不够（2026-11-16 实测：声明了但没申请，NsdManager 收不到任何服务，
     * 而设备确实在广播 _adb-tls-connect._tcp）。
     */
    /*
     * 配对服务（前台服务 + 常驻通知）把进展和结果用广播发回来，
     * 这里接收后更新界面上的提示。
     */
    DisposableEffect(Unit) {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, i: android.content.Intent?) {
                val title = i?.getStringExtra(AdbPairService.EXTRA_STATUS) ?: return
                val text = i.getStringExtra(AdbPairService.EXTRA_TEXT).orEmpty()
                pairHint = if (text.isBlank() || text == title) title else "$title：$text"
                // 配对成功后把「无线调试 未配对」那行改掉
                if (title.contains("配对成功")) adbPaired = true
                if (title == "ADB 已启动") discovery.stop()
            }
        }
        val filter = android.content.IntentFilter(AdbPairService.EVENT)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(
                receiver, filter, android.content.Context.RECEIVER_NOT_EXPORTED
            )
        } else {
            context.registerReceiver(receiver, filter)
        }
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    DisposableEffect(enabled) {
        if (enabled) {
            Thread {
                val ok = AdbKey.ensure(context)
                main.post { fingerprint = if (ok) AdbKey.fingerprint() else "密钥生成失败，请查看配对结果" }
            }.apply { name = "adb-key-load" }.start()
            fingerprint = AdbKey.fingerprint()
            if (PrivilegeService.source != "ADB") discovery.start()
        } else {
            discovery.stop()
        }
        onDispose { discovery.stop() }
    }

    LSCard(padding = 14.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "启用 ADB 通道",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = c.textPrimary
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    "连的是局域网里的这台设备（无线调试），不连互联网，也不上传任何东西。" +
                        "要在设备上维持一条连接，所以不常驻：只有打开这个开关时才连，关掉立刻断开。",
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = c.textSecondary
                )
            }
            Spacer(Modifier.width(10.dp))
            LSSwitch(checked = enabled) {
                settings.adbChannelEnabled = it
                enabled = it
                // 权限要在用户点击时申请（必须处于 resumed 状态，组合里申请会被系统拒绝）
                if (!it) {
                    AdbPairService.stop(context)
                    PrivilegeService.stopAdb()
                }
            }
        }
    }

    if (!enabled) {
        Spacer(Modifier.height(10.dp))
        Text(
            "这条是给没有 root 的用户准备的：牛跳跳自己当 adb 客户端，通过无线调试连到设备。" +
                "打开后可以在通知栏完成无线调试配对。",
            fontSize = 11.sp,
            lineHeight = 17.sp,
            color = c.textSecondary
        )
        return
    }

    Spacer(Modifier.height(10.dp))
    LSCard(padding = 14.dp) {
        KeyValueRow("设备指纹", "使用教程 ↗", onClick = { showPairHelp = true })
        Spacer(Modifier.height(2.dp))
        Text(
            fingerprint ?: "正在生成…",
            fontSize = 11.sp,
            lineHeight = 16.sp,
            fontFamily = FontFamily.Monospace,
            color = c.textPrimary
        )
        Spacer(Modifier.height(LsSpace.groupAfter))
        LSHorizontalDivider()
        Spacer(Modifier.height(LsSpace.groupAfter))
        KeyValueRow("无线调试", if (adbPaired) "已配对" else "未配对")
        Spacer(Modifier.height(LsSpace.card))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedPill("配对", modifier = Modifier.weight(1f), onClick = {
                pairHint = null
                beginPairing()
            })
            PrimaryButton(
                if (PrivilegeService.adbStarting) "启动中…" else if (PrivilegeService.running && PrivilegeService.source == "ADB") "已启动 · 断开" else "启 动",
                modifier = Modifier.weight(2f),
                enabled = !PrivilegeService.adbStarting,
                onClick = {
                    if (PrivilegeService.running && PrivilegeService.source == "ADB") {
                        PrivilegeService.stopAdb()
                        pairHint = "ADB 已断开"
                    } else {
                        pairHint = "正在启动 ADB…"
                        PrivilegeService.startAdb(context) { ok, message ->
                            pairHint = message
                            if (ok) discovery.stop()
                        }
                    }
                }
            )
        }
        Spacer(Modifier.height(LsSpace.card))
        LSHorizontalDivider()
        Spacer(Modifier.height(LsSpace.groupAfter))
        KeyValueRow("指定连接端口", manualPort.ifEmpty { "未配置" })
        Spacer(Modifier.height(LsSpace.card))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedPill("控制", modifier = Modifier.weight(1f), onClick = { showTcpHelp = true })
            PrimaryButton("启 动", modifier = Modifier.weight(2f),
                enabled = !PrivilegeService.adbStarting && manualPort.toIntOrNull() in 1..65535,
                onClick = {
                    PrivilegeService.startAdb(context, manualPort.toIntOrNull()) { ok, message ->
                        pairHint = message
                        if (ok) discovery.stop()
                    }
                })
        }
        Spacer(Modifier.height(LsSpace.groupAfter))
    }

    if (services.isNotEmpty()) {
        Spacer(Modifier.height(10.dp))
        LSCard(padding = 12.dp) {
            Text(
                "发现的无线调试服务",
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = c.textPrimary
            )
            Spacer(Modifier.height(6.dp))
            services.forEach { f ->
                Text(
                    "${f.host}:${f.port}  （${f.label}）",
                    fontSize = 11.sp,
                    lineHeight = 17.sp,
                    fontFamily = FontFamily.Monospace,
                    color = c.textSecondary
                )
            }
        }
    }

    // ---- 执行命令：启动按钮下方的状态卡，和页面其它卡片同风格 ----
    Spacer(Modifier.height(LsSpace.card))
    val adbStatus = when {
        PrivilegeService.adbStarting -> "连接中"
        PrivilegeService.running && PrivilegeService.source == "ADB" -> "已连接"
        else -> "已断开"
    }
    LSCard(padding = 14.dp) {
        KeyValueRow("执行命令", adbStatus)
        Spacer(Modifier.height(LsSpace.groupAfter))
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = c.background
        ) {
            Column(Modifier.padding(12.dp)) {
                val lines = listOfNotNull(pairHint) + PrivilegeService.logs.take(3)
                if (lines.isEmpty()) {
                    Text(
                        "点「启动」或执行命令后，这里会显示连接和命令结果。",
                        fontSize = 11.sp,
                        lineHeight = 17.sp,
                        color = c.textSecondary
                    )
                } else {
                    lines.forEach {
                        Text(
                            it,
                            fontSize = 11.sp,
                            lineHeight = 17.sp,
                            fontFamily = FontFamily.Monospace,
                            color = c.textSecondary
                        )
                    }
                }
            }
        }
    }

    if (showPair) {
        LsAlertDialog(
            onDismissRequest = { showPair = false },
            title = { Text("无线调试配对", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Text(
                        pairHint ?: "配对通知已开启，请进入系统无线调试页面。",
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = c.textSecondary
                    )
                    Spacer(Modifier.height(12.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = c.background
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Text(
                                "如何输入配对码",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = c.textPrimary
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "1. 点击下方「开发者选项」，打开「无线调试」。\n" +
                                    "2. 选择「使用配对码配对设备」，保持六位配对码窗口打开。\n" +
                                    "3. 下拉通知栏，展开牛跳跳的配对通知，点「输入配对码」，输入六位数字后点纸飞机提交。\n\n" +
                                    "地址和配对端口会自动发现，不需要切回本应用填写。",
                                fontSize = 11.sp,
                                lineHeight = 17.sp,
                                color = c.textSecondary
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = {
                    showPair = false
                    com.sheepskip.app.priv.WirelessDebuggingSettings.open(context)
                }) { Text("开发者选项", color = c.accent) }
            },
            dismissButton = {
                Row {
                    TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = { showPairHelp = true }) {
                        Text("查看配对教程", color = c.accent)
                    }
                    TextButton(onClick = {
                        AdbPairService.stop(context)
                        showPair = false
                    }) {
                        Text("取消", color = c.textSecondary)
                    }
                }
            }
        )
    }

    if (showPairHelp) {
        LsAlertDialog(
            onDismissRequest = { showPairHelp = false },
            title = { Text("无线调试配对", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "1. 点击「配对」，允许通知和本地网络权限。\n" +
                        "2. 点击「开发者选项」，在无线调试中选择「使用配对码配对设备」。\n" +
                        "3. 保持系统配对码窗口打开，下拉通知栏，在牛跳跳通知中点「输入配对码」，输入六位数字并点击纸飞机。\n" +
                        "4. 通知显示「配对成功」后，系统会记住牛跳跳的设备指纹。\n\n" +
                        "配对端口与无线调试连接端口不同，均由系统动态分配，无需手填。配对成功后会自动连接并启动 ADB 特权服务；已配对时可直接点击「启动」。只有验证 shell 身份通过后才显示已启动。",
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = c.textSecondary
                )
            },
            confirmButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = { showPairHelp = false }) { Text("知道了") }
            }
        )
    }

    if (showTcpHelp) {
        LsAlertDialog(
            onDismissRequest = { showTcpHelp = false },
            title = { Text("指定连接端口", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Text("自动发现不到服务时，填写系统「无线调试」首页的 IP 地址和端口中，冒号后面的数字。不是六位配对码窗口里的配对端口。关闭再开无线调试后，端口可能变化。", fontSize = 13.sp, lineHeight = 19.sp, color = c.textSecondary)
                    androidx.compose.material3.OutlinedTextField(
                        value = manualPort,
                        onValueChange = { manualPort = it.filter { ch -> ch in '0'..'9' }.take(5) },
                        label = { Text("ADB 连接端口") }, singleLine = true,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number)
                    )
                }
            },
            confirmButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp),
                    enabled = manualPort.toIntOrNull() in 1..65535,
                    onClick = {
                        pairPrefs.edit().putInt("connect_port", manualPort.toInt()).apply()
                        showTcpHelp = false
                    }) { Text("保存") }
            }
        )
    }
}

@Composable
private fun ManualTab() {
    val c = ls
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val cmds = remember { BrandSetup.commands() }
    val shizukuCmd = remember { Privilege.shizukuStartCommand(context) }

    LSCard(padding = 14.dp) {
        Text(
            "复制下面的命令，在连着这台设备的电脑上执行。执行完配置就生效，不需要一直连着电脑。",
            fontSize = 12.sp,
            lineHeight = 18.sp,
            color = c.textSecondary
        )
    }

    if (shizukuCmd != null) {
        Spacer(Modifier.height(10.dp))
        LSCard(padding = 12.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "启动 Shizuku（没有 root 时用无线调试）",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = c.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                GreenPill(
                    "复制",
                    onClick = { clipboard.setText(AnnotatedString(shizukuCmd)) },
                    small = true
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "手机先开「开发者选项 → 无线调试」并配对一次，然后在电脑上执行这条。",
                fontSize = 11.sp,
                lineHeight = 16.sp,
                color = c.textSecondary
            )
            Spacer(Modifier.height(8.dp))
            CommandLine(shizukuCmd, onCopy = { clipboard.setText(AnnotatedString(shizukuCmd)) })
        }
    }

    cmds.forEach { cmd ->
        Spacer(Modifier.height(10.dp))
        LSCard(padding = 12.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    cmd.title,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = c.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                GreenPill(
                    "复制",
                    onClick = { clipboard.setText(AnnotatedString(cmd.displayCommand)) },
                    small = true
                )
            }
            Spacer(Modifier.height(8.dp))
            CommandLine(cmd.displayCommand, onCopy = { clipboard.setText(AnnotatedString(cmd.displayCommand)) })
        }
    }
}

@Composable
private fun ExternalTab(
    busy: Boolean,
    state: Privilege.ShizukuState,
    onStart: () -> Unit,
    onRequestPermission: () -> Unit,
    onStartWithRoot: () -> Unit
) {
    val c = ls
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val granted = state == Privilege.ShizukuState.AUTHORIZED
    val startCmd = remember(context, state) { Privilege.shizukuStartCommand(context) }
    LSCard(padding = 14.dp) {
        KeyValueRow(
            "Shizuku",
            when (state) {
                Privilege.ShizukuState.AUTHORIZED -> "已授权"
                Privilege.ShizukuState.NOT_AUTHORIZED -> "已运行，未授权"
                Privilege.ShizukuState.NOT_RUNNING -> "未运行"
                Privilege.ShizukuState.NOT_INSTALLED -> "未安装"
            }
        )
        if (!granted) {
            Spacer(Modifier.height(4.dp))
            Text(
                when (state) {
                    Privilege.ShizukuState.NOT_INSTALLED ->
                        "设备上没装 Shizuku。装好之后用它启动，再用无线调试或 root 让它跑起来。"
                    Privilege.ShizukuState.NOT_RUNNING ->
                        "Shizuku 没在运行。授权窗在它自己的进程里，得先把它启动起来 —— " +
                            "没有 root 就用无线调试：在电脑上跑下面那条命令，" +
                            "手机要先开「开发者选项 → 无线调试」并配对一次。"
                    else ->
                        "Shizuku 在跑，但还没给牛跳跳授权。点下面的按钮会弹出 Shizuku 的授权窗，同意即可。"
                },
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = c.textSecondary
            )
            Spacer(Modifier.height(10.dp))
            if (state == Privilege.ShizukuState.NOT_RUNNING && startCmd != null) {
                Text(
                    "用无线调试启动它（复制到连着手机的电脑上执行）",
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = c.textSecondary
                )
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CommandLine(
                        startCmd,
                        onCopy = { clipboard.setText(AnnotatedString(startCmd)) },
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    GreenPill(
                        "复制",
                        onClick = { clipboard.setText(AnnotatedString(startCmd)) },
                        small = true
                    )
                }
                Spacer(Modifier.height(10.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                when (state) {
                    Privilege.ShizukuState.NOT_RUNNING ->
                        GreenPill("用 root 启动 Shizuku", onClick = onStartWithRoot, small = true)
                    Privilege.ShizukuState.NOT_AUTHORIZED ->
                        GreenPill("向 Shizuku 申请授权", onClick = onRequestPermission, small = true)
                    else -> {}
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        PrimaryButton(
            if (busy) "启动中" else "启 动",
            enabled = !busy && granted,
            onClick = onStart
        )
    }
    Spacer(Modifier.height(10.dp))
    Text(
        "没有 root 的用户走这条：装好 Shizuku，在它里面给牛跳跳授权，" +
            "再用无线调试或 root 启动它。Shizuku 以 adb 身份运行时，能执行的命令和 adb 一样。",
        fontSize = 11.sp,
        lineHeight = 17.sp,
        color = c.textSecondary
    )
}

/** 自定义命令：设计文档要求「允许用户自行添加，每条需显式确认、可启停删除」。 */
@Composable
private fun CustomCommandSection(context: Context) {
    val c = ls
    val main = remember { Handler(Looper.getMainLooper()) }
    var commands by remember { mutableStateOf(CommandRegistry.allWithState(context)) }
    var showAdd by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    commands.forEach { cmd ->
        Spacer(Modifier.height(8.dp))
        LSCard(padding = 12.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    cmd.title,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = c.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                LSSwitch(checked = cmd.enabled) {
                    CommandRegistry.setEnabled(context, cmd.id, it)
                    commands = CommandRegistry.allWithState(context)
                }
            }
            Spacer(Modifier.height(6.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                color = c.background
            ) {
                Text(
                    cmd.command,
                    modifier = Modifier.padding(9.dp),
                    fontSize = 10.sp,
                    lineHeight = 15.sp,
                    fontFamily = FontFamily.Monospace,
                    color = c.textPrimary
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GreenPill(if (busy) "执行中" else "运行", onClick = {
                    if (busy || !cmd.enabled) return@GreenPill
                    busy = true
                    Thread {
                        val ch = when (PrivilegeService.source) {
                            "ADB" -> Privilege.Channel.ADB
                            "Shizuku" -> Privilege.Channel.SHIZUKU
                            "Root" -> Privilege.Channel.ROOT
                            else -> Privilege.detect(context)
                        }
                        val r = Privilege.exec(context, ch, cmd.command, cmd.timeoutMs)
                        main.post {
                            busy = false
                            PrivilegeService.log(
                                "${cmd.title}：${if (r.ok) "成功" else "失败"}" +
                                    (r.error ?: r.output.take(200).ifEmpty { "退出码 ${r.exitCode}" })
                            )
                        }
                    }
                }, small = true)
                if (!cmd.builtin) {
                    GreenPill("删除", onClick = {
                        CommandRegistry.deleteCustom(context, cmd.id)
                        commands = CommandRegistry.allWithState(context)
                    }, small = true)
                }
            }
        }
    }
    Spacer(Modifier.height(10.dp))
    GreenPill("添加自定义命令", onClick = { showAdd = true })

    if (showAdd) {
        AddCommandDialog(
            onDismiss = { showAdd = false },
            onConfirm = { title, command, timeoutSec ->
                CommandRegistry.addCustom(
                    context,
                    com.sheepskip.app.priv.ToolCommand(
                        id = "custom_" + System.currentTimeMillis(),
                        title = title.ifBlank { "自定义命令" },
                        desc = "用户添加",
                        command = command,
                        timeoutMs = timeoutSec * 1000L,
                        builtin = false,
                        enabled = true
                    )
                )
                commands = CommandRegistry.allWithState(context)
                showAdd = false
            }
        )
    }
}

/** 先等运行时授权返回，再启动通知配对服务。 */
private fun adbPairPermissions(context: Context): List<String> = buildList {
    if (android.os.Build.VERSION.SDK_INT >= 33) add("android.permission.POST_NOTIFICATIONS")
    if (android.os.Build.VERSION.SDK_INT >= 36 &&
        runCatching {
            context.packageManager.getPermissionInfo("android.permission.ACCESS_LOCAL_NETWORK", 0)
        }.isSuccess
    ) add("android.permission.ACCESS_LOCAL_NETWORK")
}.filter { context.checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
