package com.sheepskip.app

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** Lifecycle-only durable log. Each process owns its file; no rule/UI content is accepted. */
object KeepAliveDiagnostics {
    private val writer = Executors.newSingleThreadExecutor { task ->
        Thread(task, "keepalive-log").apply { isDaemon = true }
    }
    private const val LIMIT = 96 * 1024

    fun processName(context: Context): String = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName()
        else context.getSystemService(ActivityManager::class.java)?.runningAppProcesses
            ?.firstOrNull { it.pid == Process.myPid() }?.processName ?: context.packageName

    fun record(context: Context, event: String, reason: String = "", result: String = "") {
        val app = context.applicationContext
        val wall = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        writer.execute {
            runCatching {
                val info = ActivityManager.RunningAppProcessInfo()
                ActivityManager.getMyMemoryState(info)
                val entry = JSONObject().put("timeMs", wall).put("elapsedMs", elapsed)
                    .put("pid", Process.myPid()).put("uid", Process.myUid())
                    .put("process", processName(app)).put("event", event)
                    .put("reason", reason.take(100)).put("result", result.take(160))
                    .put("importance", info.importance)
                val file = logFile(app)
                if (file.length() > LIMIT) {
                    val kept = file.readLines().takeLast(128)
                    file.writeText(kept.joinToString("\n", postfix = "\n"))
                }
                file.appendText(entry.toString() + "\n")
            }
        }
    }

    private fun logFile(context: Context): File = File(context.filesDir,
        if (processName(context).endsWith(":guard")) "keepalive-guard.jsonl" else "keepalive-main.jsonl")

    fun export(context: Context): String = listOf("keepalive-main.jsonl", "keepalive-guard.jsonl")
        .joinToString("\n") { name -> runCatching { File(context.filesDir, name).readText() }.getOrDefault("") }

    fun snapshot(context: Context): String {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        val am = context.getSystemService(ActivityManager::class.java)
        val processes = am?.runningAppProcesses.orEmpty().filter { it.uid == Process.myUid() }
            .joinToString { "${it.processName}:pid=${it.pid}:importance=${it.importance}" }
        val service = SkipService.instance
        return buildString {
            append("进程: $processes\n当前进程重要性: ${info.importance}\n")
            append("用户主动停用: ${A11yRestore.isExplicitOff(context)}\n")
            append("WRITE_SECURE_SETTINGS: ${SkipService.canWriteSecure(context)}\n")
            append("实际绑定: ${service != null} · 连接代次: ${service?.connectionGeneration ?: 0}\n")
            append("事件掩码: ${runCatching { service?.serviceInfo?.eventTypes }.getOrNull()}\n")
            append("引擎就绪: ${service?.engine != null} · 屏幕工作允许: ${service?.screenWorkAllowed}\n")
            append("特权输入可用: ${com.sheepskip.app.priv.PrivilegedTouch.available}\n")
            append("纯伴生绑定: ${PureCompanionController.bound} · 保活悬浮层: ${PureCompanionController.overlayAttached}\n")
            append("前台服务: ${KeepAliveService.running} · 守护已连接: ${KeepAliveRuntime.guardConnected}\n")
            append("特权守护: ${com.sheepskip.app.priv.PrivilegedKeepAlive.connected} · ADB通道: ${com.sheepskip.app.priv.AdbConnectionClient.isConnected()} · Shizuku: ${com.sheepskip.app.priv.Privilege.shizukuState()}\n")
            append("系统运行时长: ${SystemClock.elapsedRealtime()}ms\n")
            append("电池豁免: ${context.getSystemService(android.os.PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName)}\n")
            append("后台受限: ${if (Build.VERSION.SDK_INT >= 28) am?.isBackgroundRestricted else "unknown"}\n")
        }
    }

    /** Own UID only; called on startup/export, never polled. */
    fun exits(context: Context): String = if (Build.VERSION.SDK_INT < 30) "系统不支持进程退出记录"
        else runCatching {
            context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, 12).joinToString("\n") { exit ->
                    JSONObject().put("timeMs", exit.timestamp).put("pid", exit.pid)
                        .put("process", exit.processName).put("reason", exit.reason)
                        .put("status", exit.status).put("importance", exit.importance)
                        .put("pssKb", exit.pss).put("rssKb", exit.rss).toString()
                }
        }.getOrElse { "读取失败:${it.javaClass.simpleName}" }
}
