package com.sheepskip.app.priv

import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.sheepskip.app.A11yRestore
import com.sheepskip.app.RootShell
import com.sheepskip.app.SkipService
import com.sheepskip.app.data.RunLog
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * 特权执行层：root 与 Shizuku 两条通道。
 *
 * 设计文档第 6 章「特权模块（adb）」的口径：
 *  - 兼顾 root + Shizuku，按检测结果走对应通道；
 *  - 命令白名单在 [CommandRegistry]，**这里只负责执行，不负责决定能不能执行**；
 *  - 订阅规则与网络内容永远到不了这里 —— 唯一的调用方是「工具」页的按钮。
 *
 * 唯一的例外是 [autoGrantWriteSecure]：它不经过命令白名单，见那个方法的说明。
 *
 * Shizuku 侧走 `IShizukuService.newProcess`（aidl aar 里自带，不引 privileged.api，
 * 那个包不在 Maven Central）。root 侧走 `su -c`。
 */
object Privilege {

    /** 申请 Shizuku 权限用的请求码（自选，只要不与别的冲突）。 */
    private const val REQUEST_CODE = 0x5348

    /**
     * 可用的执行通道。
     *
     * [ADB] 指「应用自己当 adb 客户端，通过无线调试配对换 shell 权限」——
     * 那是给**没有 root** 的用户用的路（对应瞬启的 priv-kit 方案）。
     * 配对和连接复用同一 RSA 身份，只有连接通过身份验证后才能执行。
     */
    enum class Channel { SHIZUKU, ROOT, ADB, NONE }

    data class Result(
        val ok: Boolean,
        val exitCode: Int,
        val output: String,
        val channel: Channel,
        val error: String? = null
    )

    /** 已显式启动的 ADB 优先，否则保留原 Shizuku / root 顺序。 */
    fun detect(context: Context): Channel {
        if (AdbConnectionClient.isConnected()) return Channel.ADB
        if (shizukuReady()) return Channel.SHIZUKU
        if (rootReady(context)) return Channel.ROOT
        return Channel.NONE
    }

    /** Shizuku 的状态，页面上要分开说 —— 「没运行」和「没授权」是两回事，混成一句会让人以为按钮坏了。 */
    enum class ShizukuState { NOT_INSTALLED, NOT_RUNNING, NOT_AUTHORIZED, AUTHORIZED }

    fun shizukuState(): ShizukuState {
        return try {
            if (!Shizuku.pingBinder()) return ShizukuState.NOT_RUNNING
            val binder = Shizuku.getBinder() ?: return ShizukuState.NOT_RUNNING
            val svc = IShizukuService.Stub.asInterface(binder) ?: return ShizukuState.NOT_RUNNING
            if (svc.checkSelfPermission()) ShizukuState.AUTHORIZED else ShizukuState.NOT_AUTHORIZED
        } catch (_: Throwable) {
            ShizukuState.NOT_RUNNING
        }
    }

    /** Shizuku 是否在跑，且已给牛跳跳授权。 */
    fun shizukuReady(): Boolean = shizukuState() == ShizukuState.AUTHORIZED

    /** 自动补授失败后的冷却，避免 Shizuku 刚起还不稳时反复重试。 */
    private const val AUTO_GRANT_RETRY_MS = 10 * 60 * 1000L
    @Volatile
    private var lastAutoGrantAt = 0L

    /** root 自动探测只做一次：`su -c id` 会弹 KernelSU/Magisk 的授权框，不能被反复弹。 */
    private const val AUTO_PREFS = "priv_auto_grant"
    private const val KEY_ROOT_TRIED = "root_tried"
    @Volatile private var grantInFlight = false
    private var lastGrantChannel = Channel.NONE

    /**
     * Shizuku 已授权、或设备有 root、但仍没拿到 WRITE_SECURE_SETTINGS 时，自动补授一次。
     *
     * 为什么要自动：这一步只是给牛跳跳自己加一个已经写进清单的权限，不改别的应用、
     * 不碰用户数据。少了这一步，用户还得先找到「特权服务」页再点一次按钮，
     * 同类应用（GKD）在授权后就直接做了。
     *
     * 通道选择：**Shizuku 优先**（静默、不弹窗）；没有才退到 root。
     * root 那条第一次会弹 KernelSU/Magisk 的授权框 —— 所以只自动探一次，
     * 结果记在 [AUTO_PREFS]，用户拒绝之后不再打扰。
     *
     * 边界（不可破）：
     *  - 命令是硬编码常量，不吃任何外部输入；规则引擎 / 订阅 / 网络层到不了这里；
     *  - 绝不主动触发 Shizuku 授权弹窗（那必须由用户在 Activity 里点）；
     *  - 失败隔 10 分钟才重试，不轮询、不常驻。
     */
    fun autoGrantWriteSecure(context: Context, reason: String) {
        val app = context.applicationContext
        synchronized(this) {
            if (grantInFlight) return
            grantInFlight = true
        }
        Thread {
            try {
                val prefs = app.getSharedPreferences(AUTO_PREFS, Context.MODE_PRIVATE)
                val channel = when {
                    AdbConnectionClient.isConnected() -> Channel.ADB
                    shizukuReady() -> Channel.SHIZUKU
                    prefs.getBoolean("root_authorized", false) && RootShell.available() -> Channel.ROOT
                    else -> Channel.NONE
                }
                if (com.sheepskip.app.priv.AutomationRuntime.isSelected(app)) {
                    com.sheepskip.app.priv.AutomationRuntime.checkEvent(app, reason)
                    return@Thread
                }
                val now = SystemClock.elapsedRealtime()
                val explicitEvent = reason == "channel_connected" || reason == "activity_resume" || reason == "shizuku_permission_granted"
                if (!com.sheepskip.app.KeepAlivePolicy.allowGrantRetry(now, lastAutoGrantAt,
                        channel == lastGrantChannel, explicitEvent)) return@Thread
                if (channel == Channel.NONE && !SkipService.canWriteSecure(app)) return@Thread
                lastAutoGrantAt = now
                lastGrantChannel = channel
                if (com.sheepskip.app.A11yRestore.shouldRun(app)) PrivilegedTouch.prepare(app, channel)
                if (!SkipService.canWriteSecure(app) && channel != Channel.NONE) {
                    val r = exec(app, channel,
                        "pm grant ${app.packageName} android.permission.WRITE_SECURE_SETTINGS", 5_000L)
                    val ok = r.ok && SkipService.canWriteSecure(app)
                    A11yRestore.recordAutoGrant(app, ok, r.error, channel.name)
                    if (!ok) return@Thread
                }
                if (SkipService.canWriteSecure(app)) {
                    if (!A11yRestore.shouldRun(app)) return@Thread
                    A11yRestore.ensureExempt(app)
                    com.sheepskip.app.AccessibilityShortcut.ensureAutomatic(app)
                    if (channel != Channel.NONE && A11yRestore.shouldRun(app)) {
                        val result = exec(app, channel,
                            "cmd deviceidle whitelist +${app.packageName}", 5_000L)
                        val verified = app.getSystemService(android.os.PowerManager::class.java)
                            ?.isIgnoringBatteryOptimizations(app.packageName) == true
                        com.sheepskip.app.KeepAliveDiagnostics.record(app, "battery_exemption", channel.name,
                            "exit=${result.exitCode},verified=$verified")
                    }
                    if (A11yRestore.shouldRun(app)) PrivilegedKeepAlive.sync(app, channel)
                    if (channel == Channel.ROOT && A11yRestore.shouldRun(app)) A11yRestore.installBootScript(app)
                    A11yRestore.restoreAsync(app)
                }
            } finally { grantInFlight = false }
        }.apply { name = "priv-auto-grant" }.start()
    }

    /**
     * 请求 Shizuku 给牛跳跳授权。
     *
     * 必须在 Activity 里调 —— Shizuku 会弹它自己的授权窗。
     *
     * **Shizuku 没运行的时候请求不了**：授权窗在 Shizuku 那个进程里，
     * binder 连不上就什么都不会发生（2026-11-16 用户反馈「授权无响应」就是这个）。
     * 所以先判 pingBinder，并把失败原因带回去显示，不能静默。
     */
    fun requestShizukuPermission(onResult: (Boolean, String) -> Unit) {
        val listener = object : Shizuku.OnRequestPermissionResultListener {
            override fun onRequestPermissionResult(code: Int, grantResult: Int) {
                if (code != REQUEST_CODE) return
                Shizuku.removeRequestPermissionResultListener(this)
                val ok = grantResult == PackageManager.PERMISSION_GRANTED
                onResult(ok, if (ok) "已授权" else "授权被拒绝")
            }
        }
        try {
            if (!Shizuku.pingBinder()) {
                onResult(false, "Shizuku 没在运行 —— 授权窗在它自己的进程里，得先把它启动起来")
                return
            }
            Shizuku.addRequestPermissionResultListener(listener)
            Shizuku.requestPermission(REQUEST_CODE)
        } catch (t: Throwable) {
            Shizuku.removeRequestPermissionResultListener(listener)
            onResult(false, "请求失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /**
     * 用 root 把 Shizuku 拉起来。
     *
     * Shizuku 有两种装法，启动入口完全不同，这里都要覆盖：
     *  1. **Magisk / KernelSU 模块**：starter 在 `/data/adb/modules/shizuku/`，开机自启；
     *  2. **普通 APK**：没有模块目录，靠 Shizuku 自己写在外部存储的 `start.sh`
     *     （官方手动启动命令就是 `sh /sdcard/Android/data/moe.shizuku.privileged.api/start.sh`）。
     *
     * 早期只找第一种，装了 APK 版就必然报「没找到启动脚本」—— 2026-11-30 用户反馈。
     * 现在逐个试、看退出码，最后给出该走哪条路的指引，而不是一句「没找到」。
     */
    fun startShizukuWithRoot(onResult: (Boolean, String) -> Unit) {
        Thread {
            val candidates = listOf(
                "/data/adb/modules/shizuku/tools/shizuku_starter",
                "sh /data/adb/modules/shizuku/start.sh",
                "sh /storage/emulated/0/Android/data/moe.shizuku.privileged.api/start.sh",
                "sh /sdcard/Android/data/moe.shizuku.privileged.api/start.sh"
            )
            var started = false
            for (c in candidates) {
                try {
                    val p = Runtime.getRuntime().exec(arrayOf("su", "-c", c))
                    p.inputStream.bufferedReader().use { it.readText() }
                    if (p.waitFor() == 0) {
                        started = true
                        break
                    }
                } catch (_: Throwable) {
                }
            }
            if (!started) {
                onResult(false, "Shizuku 可能尚未运行并启动 adb 模式。请先打开 Shizuku 应用完成启动，再回来授权。")
                return@Thread
            }
            // starter 是后台跑的，等 binder 起来
            var up = false
            var tries = 0
            while (tries < 10) {
                tries++
                Thread.sleep(400)
                if (Shizuku.pingBinder()) {
                    up = true
                    break
                }
            }
            onResult(up, if (up) "Shizuku 已启动" else "启动脚本跑完了，但 Shizuku 还没连上")
        }.start()
    }

    /**
     * 用无线调试启动 Shizuku 的命令（**没有 root 的用户走这条**）。
     *
     * Shizuku 官方给的启动方式：在电脑上执行
     * `adb shell sh /storage/emulated/0/Android/data/moe.shizuku.privileged.api/start.sh`
     * 前提是手机开了「开发者选项 → 无线调试」并已配对。
     *
     * 没装 Shizuku 就返回 null —— 页面上不显示这条。
     */
    fun shizukuStartCommand(context: Context): String? {
        val installed = try {
            context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        } catch (_: Throwable) {
            false
        }
        if (!installed) return null
        return "adb shell sh /storage/emulated/0/Android/data/moe.shizuku.privileged.api/start.sh"
    }

    /** Shizuku 的身份：0 = root，2000 = shell（adb）。 */
    fun shizukuUid(): Int = try {
        val binder = Shizuku.getBinder()
        if (binder == null) -1 else (IShizukuService.Stub.asInterface(binder)?.uid ?: -1)
    } catch (_: Throwable) {
        -1
    }

    private fun rootReady(context: Context): Boolean = RootShell.available()

    /**
     * 执行一条命令。
     *
     * @param command 单条 shell 命令（内部按 `sh -c` 处理）
     * @param timeoutMs 超时上限，超了就掐掉
     */
    fun exec(
        context: Context?,
        channel: Channel,
        command: String,
        timeoutMs: Long
    ): Result = when (channel) {
        Channel.SHIZUKU -> execShizuku(command, timeoutMs)
        Channel.ROOT -> execRoot(command, timeoutMs)
        Channel.ADB -> AdbConnectionClient.exec(command, timeoutMs)
        Channel.NONE -> Result(false, -1, "", Channel.NONE, "没有可用的特权通道")
    }

    // ---------------- Shizuku ----------------

    private fun execShizuku(command: String, timeoutMs: Long): Result {
        var proc: moe.shizuku.server.IRemoteProcess? = null
        return try {
            val binder = Shizuku.getBinder()
                ?: return Result(false, -1, "", Channel.SHIZUKU, "Shizuku 未连接")
            val svc = IShizukuService.Stub.asInterface(binder)
                ?: return Result(false, -1, "", Channel.SHIZUKU, "Shizuku 服务不可用")
            if (!svc.checkSelfPermission()) {
                return Result(false, -1, "", Channel.SHIZUKU, "Shizuku 尚未授权牛跳跳")
            }
            proc = svc.newProcess(arrayOf("sh", "-c", command), null, null)
            val out = StringBuilder()
            val err = StringBuilder()
            val t = Thread { readAll(proc.getInputStream(), out) }
            val te = Thread { readAll(proc.getErrorStream(), err) }
            t.isDaemon = true
            te.isDaemon = true
            t.start()
            te.start()
            /*
             * 单位的字符串必须是 TimeUnit 的**枚举名**（MILLISECONDS / SECONDS …），
             * 写 "ms" 会抛「No enum constant java.util.concurrent.TimeUnit.ms」——
             * 2026-11-16 真机实测踩到，Shizuku 通道因此完全用不了。
             */
            val timedOut = try {
                !proc.waitForTimeout(timeoutMs, "MILLISECONDS")
            } catch (_: Throwable) {
                false
            }
            if (timedOut) {
                runCatching { proc.destroy() }
                t.join(300)
                te.join(300)
                Result(false, -1, out.toString(), Channel.SHIZUKU, "命令超时（${timeoutMs}ms），已掐断")
            } else {
                t.join(1500)
                te.join(1500)
                val code = proc.exitValue()
                val text = buildString {
                    append(out)
                    if (err.isNotEmpty()) {
                        if (isNotEmpty()) append('\n')
                        append(err)
                    }
                }
                Result(code == 0, code, text.trim(), Channel.SHIZUKU)
            }
        } catch (t: Throwable) {
            Result(false, -1, "", Channel.SHIZUKU, t.message ?: t.javaClass.simpleName)
        }
    }

    private fun readAll(pfd: ParcelFileDescriptor?, sb: StringBuilder) {
        if (pfd == null) return
        try {
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { ins: InputStream ->
                val buf = ByteArray(4096)
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    sb.append(String(buf, 0, n))
                    if (sb.length > 64 * 1024) break
                }
            }
        } catch (_: Throwable) {
        }
    }

    // ---------------- root ----------------

    private fun execRoot(command: String, timeoutMs: Long): Result {
        var p: Process? = null
        return try {
            p = Runtime.getRuntime().exec(arrayOf("su", "-c", command))
            val out = StringBuilder()
            val err = StringBuilder()
            val t = Thread { p?.inputStream?.use { out.append(String(it.readBytes())) } }
            val te = Thread { p?.errorStream?.use { err.append(String(it.readBytes())) } }
            t.isDaemon = true
            te.isDaemon = true
            t.start()
            te.start()
            val finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                p.destroy()
                t.join(300)
                te.join(300)
                Result(false, -1, out.toString(), Channel.ROOT, "命令超时（${timeoutMs}ms），已掐断")
            } else {
                t.join(1500)
                te.join(1500)
                val code = p.exitValue()
                val text = buildString {
                    append(out)
                    if (err.isNotEmpty()) {
                        if (isNotEmpty()) append('\n')
                        append(err)
                    }
                }
                Result(code == 0, code, text.trim(), Channel.ROOT)
            }
        } catch (t: Throwable) {
            Result(false, -1, "", Channel.ROOT, t.message ?: t.javaClass.simpleName)
        }
    }
}
