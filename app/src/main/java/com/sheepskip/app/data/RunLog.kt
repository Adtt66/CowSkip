package com.sheepskip.app.data

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 运行日志：统一日志入口 + 有界环形缓冲 + 一键导出分享。
 *
 * 结构参考 GKD 的 LogUtils / FileLogWriter（统一入口、有界队列、导出归档、
 * FileProvider + ACTION_SEND），按牛跳跳的约束做了三处收敛：
 *  1. 只留内存，不常驻写文件 —— 静止时零 IO，符合「静止零扫描」；
 *     只有用户主动点「分享」才在 cache 落一份临时 zip。
 *  2. 结构化日志只收白名单字段；旧文本日志仅按 [sanitize] 处理特定格式。
 *  3. 出口只有系统分享控件，应用不申请网络权限。
 */
object RunLog {
    private const val MAX_LINES = 3000
    private const val MAX_CHARS = 900

    private val lock = Any()
    private val lines = ArrayDeque<String>()
    private val structured = StructuredRunLog()
    private var dropped = 0L
    private val startedAt = System.currentTimeMillis()
    // append始终在lock内；复用格式器，避免每条日志构造Locale/Calendar等对象。
    private val lineFormatter = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.CHINA)
    private val lineDate = Date()
    @Volatile private var enabled = true

    /**
     * 中间行前缀。命中这些前缀的行**只进内存缓冲，不写 logcat**。
     *
     * 中间行实测约 20 行/秒，每次写 logcat 都是一次跨进程 socket 写 + 系统日志服务
     * 处理，是持续开销；而它们的价值只在「导出运行日志」时才体现 —— 缓冲里照样全有。
     * 动作行（MATCH / INDEX-SKIP / SKIP / GESTURE / TOAST-CALL）照旧写 logcat，便于实时观察。
     * 需要全量 logcat 时 touch files/debug_log_full。
     */
    private val TRACE_PREFIXES = arrayOf(
        "CAND ", "WXDIAG ", "FB-CHECK ", "RULES ", "IDX ", "HOLD ", "NODE ",
        "WINS ", "ACT-RESET ", "EVTDIAG ", "EVENT ", "APPS ", "TYPES "
    )

    /** 全量模式：中间行也写 logcat（默认关）。 */
    @Volatile
    private var verbose = false

    private val matchFields = Regex("""\b(text|desc)=([^\s,]+)""")
    private val labelField = Regex("""label=.*?(?=\s@|$)""")

    fun setEnabled(v: Boolean) {
        synchronized(lock) {
            enabled = v
            structured.setEnabled(v)
            if (!v) {
                lines.clear()
                dropped = 0
            }
        }
    }

    fun isEnabled(): Boolean = enabled

    internal fun countWork(work: DiagnosticWork) {
        if (enabled) synchronized(lock) { structured.countWork(work) }
    }

    internal fun endRejectionSession() {
        if (enabled) synchronized(lock) { structured.endRejectionSession() }
    }

    internal fun ruleRejected(pkg: String, session: Long, ruleId: String, code: Int, reason: String,
        activity: String?, native: Boolean, count: Int, total: Int?, remainingMs: Long) {
        if (enabled) synchronized(lock) {
            structured.ruleRejected(pkg, session, ruleId, code, reason, activity, native, count, total, remainingMs)
        }
    }

    fun setVerbose(v: Boolean) {
        verbose = v
    }

    fun lineCount(): Int = synchronized(lock) { lines.size }

    /** 启动方把此 ID 传给其他进程，并在各进程首条结构化事件前调用 [bindRunId]。 */
    fun runId(): String = synchronized(lock) { structured.runId }

    /** 仅接受 1..64 位 ASCII 字母、数字、下划线、连字符；已有事件后拒绝换 ID。 */
    fun bindRunId(runId: String): Boolean = synchronized(lock) { structured.bindRunId(runId) }

    /** 关键动作进入独立的 1024 条缓冲。stage 和字符串字段必须是程序代码或标识符。 */
    fun event(stage: String, vararg fields: Pair<String, Any?>) {
        synchronized(lock) { structured.event(stage, fields) }
    }

    /**
     * 诊断进入独立的 2048 条缓冲，最多保留 256 个采样键。
     * 同键在 intervalMs 内抑制；需立即区分的 ruleId/reason 等变化应拼入 key，勿放界面内容。
     */
    fun sampleEvent(key: String, intervalMs: Long, stage: String, vararg fields: Pair<String, Any?>) {
        synchronized(lock) { structured.sampleEvent(key, intervalMs, stage, fields) }
    }

    fun i(msg: String) {
        /*
         * 发版总闸：SHIPPING=true 时一律不写 logcat，只进内存缓冲。
         *
         * 2026-11-17 教训：判断行（CAND / RULES / RUN / FQ …）在排查期约 20 行/秒，
         * 动作行平时少但有 incident 时会突然密集。写 logcat 是一次跨进程 socket 写 +
         * 系统日志服务处理，是实打实的持续开销；而它们进内存缓冲是纯本地数组操作。
         * 「导出运行日志」从缓冲取，所以发版后用户报问题照样能复盘 —— 只砍掉实时写
         * logcat 这一条路。开发时把 DebugGate.SHIPPING 改 false 即可恢复实时输出。
         */
        if (!DebugGate.allowed()) {
            append('I', msg)
            return
        }
        if (!verbose && isTrace(msg)) {
            append('I', msg)
            return
        }
        android.util.Log.i("SheepSkip", msg)
        append('I', msg)
    }

    /** 判断是不是「中间行」（只看行首标签，不全文匹配，避免误伤动作行内容）。 */
    private fun isTrace(msg: String): Boolean {
        for (p in TRACE_PREFIXES) if (msg.startsWith(p)) return true
        return false
    }

    fun w(msg: String) {
        if (DebugGate.allowed()) android.util.Log.w("SheepSkip", msg)
        append('W', msg)
    }

    fun w(msg: String, t: Throwable) {
        if (DebugGate.allowed()) android.util.Log.w("SheepSkip", msg, t)
        append('W', "$msg | ${t.javaClass.simpleName}")
    }

    fun e(msg: String) {
        if (DebugGate.allowed()) android.util.Log.e("SheepSkip", msg)
        append('E', msg)
    }

    fun e(msg: String, t: Throwable) {
        if (DebugGate.allowed()) android.util.Log.e("SheepSkip", msg, t)
        append('E', "$msg | ${t.javaClass.simpleName}")
    }

    private fun append(level: Char, raw: String) {
        synchronized(lock) {
            if (!enabled) return
            val clean = sanitize(raw)
            val one = if (clean.length > MAX_CHARS) clean.take(MAX_CHARS) + "…" else clean
            lineDate.time = System.currentTimeMillis()
            val stamp = lineFormatter.format(lineDate)
            lines.addLast("$stamp $level $one")
            while (lines.size > MAX_LINES) {
                lines.removeFirst()
                dropped++
            }
        }
    }

    /** 旧文本格式的局部替换，不保证任意 msg 中的界面内容均已脱敏。 */
    private fun sanitize(raw: String): String {
        // 快筛：绝大多数行不含界面文字，别为它们白分配一遍
        if (raw.indexOf("text=") < 0 && raw.indexOf("desc=") < 0 &&
            raw.indexOf("label=") < 0
        ) return raw
        val s = raw.replace('\n', ' ')
        return when {
            // TOAST-CALL 里的 text= 是应用自己的提示语，不是界面文字；
            // 一并抹掉，免得导出文件里出现 text=中文 被误读成「保存了界面文字」。
            s.startsWith("MATCH ") || s.startsWith("TOAST-CALL ") ->
                matchFields.replace(s) { it.groupValues[1] + "=<略>" }
            s.startsWith("INDEX-SKIP ") -> labelField.replace(s, "label=<略>")
            else -> s
        }
    }

    private data class ExportSnapshot(
        val lines: List<String>,
        val dropped: Long,
        val structured: StructuredRunLog.Snapshot,
    )

    /** 三条流在同一锁下取内存快照，释放锁后才写临时 ZIP。 */
    fun export(context: Context): File {
        val snapshot = synchronized(lock) {
            ExportSnapshot(lines.toList(), dropped, structured.snapshot())
        }
        val dir = File(context.cacheDir, "logs").apply { mkdirs() }
        dir.listFiles()?.forEach { runCatching { it.delete() } }
        val stamp = SimpleDateFormat("MMdd_HHmmss", Locale.CHINA).format(Date())
        val zip = File(dir, "牛跳跳_运行日志_$stamp.zip")
        ZipOutputStream(zip.outputStream().buffered()).use { z ->
            z.writeText("运行日志.txt", buildString {
                append("牛跳跳 运行日志\n")
                append("采集起点: ${fmt(startedAt)}\n")
                append("本次进程共 ${snapshot.lines.size} 行，溢出丢弃 ${snapshot.dropped} 行\n")
                append("说明: 旧文本日志仅对特定格式局部脱敏，可能包含未识别的界面内容，请检查后分享\n\n")
                snapshot.lines.forEach { append(it).append('\n') }
            })
            z.writeText("诊断信息.txt", diagnose(context))
            z.writeText("关键事件.jsonl", snapshot.structured.events.jsonl())
            z.writeText("匹配诊断.jsonl", snapshot.structured.diagnostics.jsonl())
            z.writeText("无障碍状态.jsonl", com.sheepskip.app.A11yRestore.exportLedger(context))
            z.writeText("进程服务历史.jsonl", com.sheepskip.app.KeepAliveDiagnostics.export(context))
            z.writeText("进程退出原因.jsonl", com.sheepskip.app.KeepAliveDiagnostics.exits(context))
            z.writeText("日志元数据.json", snapshot.structured.metadata(
                snapshot.lines.size, snapshot.dropped, MAX_LINES,
            ))
        }
        return zip
    }

    private fun ZipOutputStream.writeText(name: String, text: String) {
        putNextEntry(ZipEntry(name))
        write(text.toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    private fun diagnose(context: Context): String {
        val ver = try {
            context.packageManager.getPackageInfo(context.packageName, 0)
        } catch (_: Exception) {
            null
        }
        val s = Settings(context)
        val activeSub = (context.applicationContext as? com.sheepskip.app.SkipApp)
            ?.repo?.activeSubscription?.value
        return buildString {
            append("版本: ${ver?.versionName} (${ver?.versionCode})\n")
            append(
                "设备: ${Build.MANUFACTURER} ${Build.MODEL} / " +
                    "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n"
            )
            append("内置规则库: v${AppState.gkdVersion.value} · 生效规则合计 ${AppState.ruleCount.value} 条\n")
            append("生效下载订阅: ${activeSub?.let { "id=${it.id} · v${it.version}" } ?: "无"}\n")
            append("工作模式: ${if (com.sheepskip.app.priv.AutomationRuntime.isSelected(context)) "自动化" else "无障碍"}\n")
            append("自动化会话: ${com.sheepskip.app.priv.AutomationRuntime.status.value}\n")
            append("无障碍 enabled: ${secure(context, "accessibility_enabled")}\n")
            append("已启用服务: ${secure(context, "enabled_accessibility_services")}\n")
            append("静默模式: ${s.silentMode}\n")
            append("记录开关: ${s.recordEnabled}\n")
            append("文字兜底: ${s.fallbackEnabled}\n")
            append("运行日志: ${s.runLogEnabled}\n")
            append("节点上限: ${s.nodeLimit} · 扫描窗口: ${s.scanWindowSec}s\n")
            append(com.sheepskip.app.KeepAliveDiagnostics.snapshot(context))
        }
    }

    private fun secure(context: Context, key: String): String = try {
        android.provider.Settings.Secure.getString(context.contentResolver, key) ?: "(空)"
    } catch (_: Exception) {
        "(读取失败)"
    }

    private fun fmt(t: Long) =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(t))

    /** 唯一出口：系统分享控件。用户自己选发给谁，应用不碰网络。 */
    fun share(context: Context) {
        val zip = export(context)
        val uri = FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", zip
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "分享运行日志"))
    }
}
