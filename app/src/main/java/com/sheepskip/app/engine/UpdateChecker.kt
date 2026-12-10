package com.sheepskip.app.engine

import android.content.Context
import android.content.pm.PackageManager
import com.sheepskip.app.data.RunLog
import com.sheepskip.app.data.Settings
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 应用版本检查：本分支已禁用。
 *
 * DEFAULT_UPDATE_URL 指向无效地址，检查更新不会请求任何服务器，
 * 用户点「检查更新」只会得到失败提示，不会下载任何东西。
 * 如需恢复更新通道，改 DEFAULT_UPDATE_URL 并按下面的 JSON 格式提供版本描述：
 * {"versionCode": 2026121100, "versionName": "3.1.261210.01", "url": "https://.../牛跳跳.apk"}
 * 判据：远端 versionCode > 本机 versionCode 才算有新版。
 */
object UpdateChecker {

    /**
     * 更新信息源：已禁用，指向无效地址。
     * 用户侧也可通过 [com.sheepskip.app.data.Settings.updateUrl] 覆盖。
     */
    const val DEFAULT_UPDATE_URL = "https://example.invalid/disabled.json"

    data class Result(
        val ok: Boolean,
        val hasUpdate: Boolean,
        val message: String,
        val versionName: String = "",
        val versionCode: Long = 0L,
        /** 新版安装包直链；为空表示只有版本号、没有下载地址 */
        val url: String = "",
        val sizeBytes: Long = 0L,
        val notes: String = ""
    )

    fun localVersionCode(context: Context): Long = try {
        val pm = context.packageManager
        val info = if (android.os.Build.VERSION.SDK_INT >= 33) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, 0)
        }
        if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
    } catch (_: Exception) {
        0L
    }

    /**
     * 检查更新。**必须在后台线程调用**（阻塞 IO）。
     *
     * 失败一律折成一句人话 —— 用户点「检查更新」最怕「点了没反应」。
     */
    fun check(context: Context, urlOverride: String? = null): Result {
        val settings = Settings(context)
        val u = (urlOverride ?: settings.updateUrl.ifEmpty { DEFAULT_UPDATE_URL }).trim()
        if (u.isEmpty()) {
            return Result(false, false, "未配置更新源")
        }
        if (!u.startsWith("https://") && !u.startsWith("http://")) {
            return Result(false, false, "更新源必须是 http(s) 链接")
        }
        val localCode = localVersionCode(context)
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(u).openConnection() as HttpURLConnection).apply {
                connectTimeout = 12_000
                readTimeout = 20_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "SheepSkip/2.0 (Android)")
                // 防止代理/网关缓存：每次都要拿到最新的版本号
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("Accept", "application/json, text/plain, */*")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                return Result(false, false, "服务器返回 HTTP $code")
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            if (text.isBlank()) {
                return Result(false, false, "更新源返回为空")
            }
            val root = try {
                JSONObject(text)
            } catch (e: Exception) {
                // 同样不回显异常：解析错误里会带出原文片段
                return Result(false, false, "更新信息格式不正确")
            }
            val remoteCode = root.optLong("versionCode", 0L)
            if (remoteCode <= 0L) {
                return Result(false, false, "更新源缺少 versionCode")
            }
            val remoteName = root.optString("versionName", remoteCode.toString())
            /*
             * 订阅地址也由服务端下发（2026-11-22 用户要求）。
             *
             * 以后要换订阅源，只改 sheepskip_update.json 里的 `sub_url` 就行，
             * 不用重新发版；用户点一次「检查更新」就同步到本地（写进 Settings.subUrl）。
             * 只在下发值与本地不同时才写，避免每次都触发一次 SharedPreferences commit。
             */
            val remoteSubUrl = root.optString("sub_url", "")
            if (remoteSubUrl.isNotBlank() && remoteSubUrl != settings.subUrl) {
                settings.subUrl = remoteSubUrl
                RunLog.i("UPDATE 订阅地址已同步")
            }
            val dl = root.optString("url", "")
            val size = root.optLong("size", 0L)
            val notes = root.optString("notes", "")
            if (remoteCode > localCode) {
                RunLog.i("UPDATE 发现新版 $remoteName($remoteCode) > 本机 $localCode")
                Result(true, true, "发现新版本 $remoteName", remoteName, remoteCode, dl, size, notes)
            } else {
                settings.updateCheckedAt = System.currentTimeMillis()
                RunLog.i("UPDATE 已是最新 本机 $localCode 远端 $remoteCode")
                Result(true, false, "已是最新版", remoteName, remoteCode)
            }
        } catch (e: Exception) {
            RunLog.i("UPDATE 检查失败 ${e.javaClass.simpleName}: ${e.message}")
            /*
             * 对外文案**不回显底层异常消息**（2026-11-22 用户反馈）。
             *
             * 系统异常的消息里常常带完整主机名 / IP / 端口，例如
             *   Failed to connect to update.example.com/203.0.113.1:2053
             * 截图发出去就等于把服务端地址公开了。这里按异常类型映射成
             * 「用户能做什么」的一句话；详细原因只留在内存日志（RunLog）。
             *
             * 注意顺序：ConnectException 是 SocketException 的子类，
             * 必须排在它前面，否则会被父类分支吃掉。
             */
            val friendly = when (e) {
                is java.net.UnknownHostException -> "远程地址解析失败"
                is java.net.SocketTimeoutException -> "远程连接超时"
                is java.net.ConnectException -> "远程连接失败"
                is java.net.SocketException -> "远程连接中断"
                is javax.net.ssl.SSLException -> "安全连接失败"
                is java.io.IOException -> "网络异常"
                else -> "检查失败"
            }
            Result(false, false, friendly)
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * 把 APK 下载到私有目录，返回可交给系统安装器的 File。
     *
     * 为什么下载到 filesDir 而不是缓存目录：缓存可能被系统在安装前清掉；
     * FileProvider 也已按这个目录配置好了（见 AndroidManifest）。
     */
    @Synchronized
    fun downloadApk(context: Context, url: String, versionName: String): File {
        val dir = File(context.filesDir, "update").apply { mkdirs() }
        // 文件名带版本，避免和上一次的残留混在一起
        val safe = versionName.replace(Regex("[^0-9A-Za-z._-]"), "_")
        val dst = File(dir, "sheepskip-$safe.apk")
        if (dst.exists() && dst.length() > 512 * 1024) return dst
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "SheepSkip/2.0 (Android)")
            }
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            conn.inputStream.use { input ->
                dst.outputStream().use { out ->
                    input.copyTo(out, 64 * 1024)
                }
            }
            if (dst.length() < 512 * 1024) {
                dst.delete()
                throw IOException("下载内容过小（${dst.length()} 字节），可能不是 APK")
            }
            return dst
        } catch (e: Exception) {
            try { dst.delete() } catch (_: Exception) {}
            throw e
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /** 只清理本应用私有更新目录；系统已安装版本是安装成功的依据。后台调用。 */
    @Synchronized
    fun cleanupInstalledApks(context: Context) {
        runCatching {
            val installed = localVersionCode(context)
            cleanupInstalledApks(File(context.filesDir, "update"), installed, context.packageName) archive@ { file ->
                @Suppress("DEPRECATION")
                val info = context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
                    ?: return@archive null
                val code = if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode
                    else @Suppress("DEPRECATION") info.versionCode.toLong()
                info.packageName to code
            }
        }.onFailure { RunLog.w("UPDATE cleanup failed: ${it.javaClass.simpleName}") }
    }

    internal fun cleanupInstalledApks(dir: File, installed: Long, packageName: String,
        archiveInfo: (File) -> Pair<String, Long>?): Int {
        if (installed <= 0 || !dir.isDirectory) return 0
        var deleted = 0
        for (file in dir.listFiles().orEmpty()) {
            if (!file.isFile || !file.name.startsWith("sheepskip-") || file.extension != "apk") continue
            // 不解析文件名版本。无法确认身份/版本的文件，以及尚未安装的较新版，均保留。
            val info = runCatching { archiveInfo(file) }.getOrNull() ?: continue
            if (info.first == packageName && info.second in 1..installed && file.delete()) deleted++
        }
        if (deleted > 0) RunLog.i("UPDATE cleaned installed APKs count=$deleted")
        return deleted
    }

    private class IOException(msg: String) : Exception(msg)
}
