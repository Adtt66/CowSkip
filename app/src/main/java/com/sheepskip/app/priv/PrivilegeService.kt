package com.sheepskip.app.priv

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 特权服务的状态与启动日志。
 *
 * 页面形态参照 GKD 的 priv 模块（「特权服务」页）：状态卡 + 通道页签 + 启动 + 启动日志。
 *
 * 通道负责启动与授权；自动化和特权输入复用 priv-kit Binder 进程。
 * 一次性管理命令仍通过现有 ADB / Shizuku / Root 通道执行。
 */
object PrivilegeService {

    /** 是否已连上特权通道。 */
    var running by mutableStateOf(false)
        private set

    /** 通道来源：Root / Shizuku / ADB。 */
    var source by mutableStateOf<String?>(null)
        private set

    /** 启动日志（页面上的那块深色代码框）。 */
    private val _logs = mutableStateListOf<String>()
    val logs: List<String> get() = _logs

    fun log(line: String) {
        _logs.add(0, line)
        while (_logs.size > 60) _logs.removeAt(_logs.size - 1)
    }

    fun clearLogs() {
        _logs.clear()
    }

    /** 状态卡上那句「已启动 / 未启动」。 */
    fun stateText(): String = if (running) "已启动" else "未启动"

    /** 状态卡上那句「来源：xxx」。 */
    fun sourceText(): String = when {
        running && source != null -> "来源：$source"
        else -> "就绪"
    }

    /**
     * 启动 Root 通道：确认 su 可用、真的拿到 uid=0 才算连上。
     *
     * su 第一次调用可能弹授权框（Magisk / KernelSU），那一瞬间会阻塞，所以放到后台线程。
     */
    fun startRoot(context: Context, onDone: (Boolean) -> Unit) {
        log("启动来源：Root")
        Thread {
            val ok = try {
                val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
                val out = p.inputStream.bufferedReader().use { it.readText() }.trim()
                p.waitFor()
                val got = out.contains("uid=0")
                log("su -c id → ${out.ifEmpty { "(无输出)" }}")
                got
            } catch (t: Throwable) {
                log("su 调用失败：${t.message ?: t.javaClass.simpleName}")
                false
            }
            if (ok) {
                running = true
                source = "Root"
                PrivilegedTouch.prepare(context.applicationContext, Privilege.Channel.ROOT)
                context.getSharedPreferences("priv_auto_grant", Context.MODE_PRIVATE)
                    .edit().putBoolean("root_authorized", true).commit()
                Privilege.autoGrantWriteSecure(context, "channel_connected")
                log("已连接")
            } else {
                running = false
                source = null
                log("连接失败：设备没有 root，或还没在 Magisk / KernelSU 里给牛跳跳授权")
            }
            onDone(ok)
        }.start()
    }

    /**
     * 启动 Shizuku 通道（外部 tab）。
     *
     * 「已授权」看的是 Shizuku 侧给不给牛跳跳权限；权限过了才谈得上执行命令。
     */
    fun startShizuku(onDone: (Boolean) -> Unit) {
        log("启动来源：Shizuku")
        if (!Privilege.shizukuReady()) {
            log("Shizuku 不可用：没装、没运行，或还没给牛跳跳授权")
            onDone(false)
            return
        }
        val uid = Privilege.shizukuUid()
        val who = when (uid) {
            0 -> "root 身份"
            2000 -> "adb 身份"
            else -> "uid=$uid"
        }
        log("Shizuku 已授权（$who）")
        val r = Privilege.exec(
            null, Privilege.Channel.SHIZUKU, "id", 10_000L
        )
        log("id → ${r.output.ifEmpty { r.error ?: "(无输出)" }}")
        if (r.ok) {
            running = true
            source = "Shizuku"
            log("已连接")
        } else {
            running = false
            source = null
        }
        onDone(r.ok)
    }

    private val adbMain = android.os.Handler(android.os.Looper.getMainLooper())
    private var adbDiscovery: AdbDiscovery? = null
    @Volatile private var adbGeneration = 0L
    private var adbDone: ((Boolean, String) -> Unit)? = null
    private var adbTimeout: Runnable? = null
    var adbStarting by mutableStateOf(false)
        private set

    /** 仅启动时发现连接端口；不复用配对端口、不通过 root 或外部服务兜底。 */
    fun startAdb(context: Context, port: Int? = null, onDone: (Boolean, String) -> Unit = { _, _ -> }) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            adbMain.post { startAdb(context, port, onDone) }
            return
        }
        if (adbStarting) {
            onDone(false, "ADB 正在启动，请稍候")
            return
        }
        val app = context.applicationContext
        if (!com.sheepskip.app.data.Settings(app).adbChannelEnabled) {
            onDone(false, "ADB 通道已关闭")
            return
        }
        if (source == "ADB" && AdbConnectionClient.isConnected()) {
            PrivilegedTouch.prepare(app, Privilege.Channel.ADB)
            onDone(true, "ADB 特权服务已启动")
            return
        }
        adbStarting = true
        val generation = ++adbGeneration
        adbDone = onDone
        log("启动来源：ADB；正在查找本机连接端口")
        fun complete(ok: Boolean, message: String) {
            if (generation != adbGeneration) return
            adbDiscovery?.stop()
            adbDiscovery = null
            adbTimeout?.let { adbMain.removeCallbacks(it) }
            adbTimeout = null
            adbStarting = false
            if (ok) {
                running = true
                source = "ADB"
                PrivilegedTouch.prepare(app, Privilege.Channel.ADB)
                Privilege.autoGrantWriteSecure(app, "channel_connected")
            } else {
                adbGeneration++
                AdbConnectionClient.close()
                if (source == "ADB") { running = false; source = null }
            }
            log(message)
            val callback = adbDone
            adbDone = null
            callback?.invoke(ok, message)
        }
        adbTimeout = Runnable { complete(false, "ADB 启动超时，请确认无线调试已开启；已配对时可直接重试启动") }
            .also { adbMain.postDelayed(it, 25_000L) }
        var connecting = false
        fun connectEndpoint(endpoint: AdbDiscovery.Found) {
            if (!connecting && generation == adbGeneration && adbStarting) {
                connecting = true
                adbDiscovery?.stop()
                log("ADB 连接 ${endpoint.host}:${endpoint.port}")
                Thread {
                    val result = try {
                        AdbConnectionClient.connect(context.applicationContext, endpoint.host, endpoint.port)
                    } catch (e: Exception) {
                        Privilege.Result(false, -1, "", Privilege.Channel.ADB, e.message ?: "连接异常")
                    }
                    // 只补授本应用已声明的写设置权限；失败不冒称授权成功，也不妨碍 shell 通道启动。
                    var grantMessage: String? = null
                    if (result.ok && generation == adbGeneration && !com.sheepskip.app.SkipService.canWriteSecure(context)) {
                        val grant = AdbConnectionClient.exec(
                            "pm grant ${context.packageName} android.permission.WRITE_SECURE_SETTINGS", 5_000L
                        )
                        val granted = grant.ok && com.sheepskip.app.SkipService.canWriteSecure(context)
                        com.sheepskip.app.A11yRestore.recordAutoGrant(context, granted, grant.error, "ADB")
                        grantMessage = if (granted) "已授予写系统设置权限" else "写系统设置授权失败，请检查系统权限监控设置"
                        if (granted) com.sheepskip.app.A11yRestore.restoreAsync(context)
                        Privilege.autoGrantWriteSecure(context, "channel_connected")
                    }
                    adbMain.post {
                        if (generation != adbGeneration || !adbStarting) return@post
                        grantMessage?.let { log(it) }
                        if (result.ok) app.getSharedPreferences("adb_pairing", Context.MODE_PRIVATE)
                            .edit().putInt("connect_port", endpoint.port).apply()
                        complete(result.ok, if (result.ok) "ADB 已启动：${result.output}" else "ADB 启动失败：${result.error ?: result.output}")
                    }
                }.apply { name = "adb-start" }.start()
            }
        }
        val savedPort = app.getSharedPreferences("adb_pairing", Context.MODE_PRIVATE).getInt("connect_port", 0)
        if (port != null) {
            if (port !in 1..65535) complete(false, "ADB 连接端口无效")
            else connectEndpoint(AdbDiscovery.Found(AdbDiscovery.TYPE_CONNECT, "127.0.0.1", port))
        } else {
            adbDiscovery = AdbDiscovery(app, onError = { log(it) }) { found ->
                found.firstOrNull { it.type == AdbDiscovery.TYPE_CONNECT }?.let { connectEndpoint(it) }
            }
            adbDiscovery?.start()
            // 只在本次显式启动期间回退一次；无扫描、无心跳，失败后让用户核对动态端口。
            if (savedPort in 1..65535) adbMain.postDelayed({
                if (!connecting && generation == adbGeneration && adbStarting)
                    connectEndpoint(AdbDiscovery.Found(AdbDiscovery.TYPE_CONNECT, "127.0.0.1", savedPort))
            }, 1_500L)
        }
    }

    fun refreshAdbState() {
        if (source == "ADB" && !AdbConnectionClient.isConnected()) {
            running = false
            source = null
            log("ADB 连接已断开，请重新启动")
        }
    }

    fun stopAdb() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            adbMain.post { stopAdb() }
            return
        }
        adbGeneration++
        adbStarting = false
        adbDiscovery?.stop()
        adbDiscovery = null
        adbTimeout?.let { adbMain.removeCallbacks(it) }
        adbTimeout = null
        val callback = adbDone
        adbDone = null
        AdbConnectionClient.close()
        if (source == "ADB") { running = false; source = null }
        PrivilegedTouch.stop()
        callback?.invoke(false, "ADB 启动已取消")
    }

    /** ADB 停止时也释放连接；Root/外部保留原状态语义。 */
    fun stop() {
        PrivilegedTouch.stop()
        if (com.sheepskip.app.priv.AutomationRuntime.selected)
            com.sheepskip.app.priv.AutomationRuntime.stop("特权通道已停止")
        if (source == "ADB" || adbStarting) stopAdb()
        log("已断开")
        running = false
        source = null
    }
}
