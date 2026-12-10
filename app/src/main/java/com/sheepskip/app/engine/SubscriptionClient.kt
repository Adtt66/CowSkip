package com.sheepskip.app.engine

import android.content.Context
import com.sheepskip.app.data.RunLog
import com.sheepskip.app.data.Settings
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.long
import li.songe.json5.Json5
import org.json.JSONObject

/**
 * GKD 订阅客户端（2026-11-20，按 2.0 设计文档「联网仅用于订阅与 APK 更新」）。
 *
 * 设计文档里的口径（原文）：
 *   - 三源 = 基线 assets + 单订阅 files + 本机增量 files，统一 gkd.json5；
 *   - 订阅文件里的 `id` 是订阅身份，`version` 只是该订阅自己的构建序号：
 *     只有 **id 相同** 才比 version（GKD `SubscriptionRepository` 的判据）；
 *   - 订阅更新只替换订阅分区，绝不冲掉本机学的规则。
 *
 * 本类只负责「把远端 gkd.json5 拉下来、校验、落到本机订阅分区」这一件事；
 * 合并进运行期规则集由 [RuleRepository] 负责（资产基线及品牌 → 下载订阅 → 本机，品牌特调保留）。
 */
object SubscriptionClient {

    /** 订阅文件落在 files/sheepskip/ 下，与 gkd_local.json 同级。 */
    private const val SUB_FILE = "gkd_subscription.json5"

    data class Result(
        val ok: Boolean,
        /** 是否真的写入了新版本（false 表示已是最新或失败） */
        val updated: Boolean,
        val message: String,
        val id: Long = 0L,
        val version: Int = 0
    )

    internal data class Identity(val id: Long, val version: Int)

    internal fun bundledIdentity(context: Context): Identity? = runCatching {
        context.assets.open("rules_meta.json").bufferedReader().use {
            val meta = JSONObject(it.readText())
            Identity(meta.getLong("gkdId"), meta.getInt("gkdVersion"))
        }
    }.getOrNull()

    internal fun canOverrideBundled(download: Identity, bundled: Identity?): Boolean =
        bundled == null || download.id != bundled.id || download.version > bundled.version

    fun subFile(context: Context): File =
        File(File(context.filesDir, "sheepskip"), SUB_FILE)

    /**
     * 拉取并落盘。**必须在后台线程调用**（内部是阻塞 IO）。
     *
     * 不做「静默失败」：任何异常都折成一句人能看懂的话交给界面显示，
     * 否则用户只会看到「检查更新点了没反应」。
     */
    /**
     * 带备用源的刷新（2026-11-23 用户要求）。
     *
     * 先试主链接；主链接**失败**（网络异常 / HTTP 非 2xx / 不是合法订阅）才试备用链接。
     * 「已是最新」算成功，不会再去打备用源 —— 那属于正常结果，不是失败。
     * 两条都失败时把两边的错误都写出来，否则用户只看到一句「更新失败」无从判断。
     */
    fun refresh(context: Context, primary: String, backup: String = ""): Result {
        val p = primary.trim()
        val b = backup.trim()
        val r1 = refreshOne(context, p)
        if (r1.ok) return r1
        if (b.isEmpty() || b == p) return r1
        RunLog.i("SUB 主链接失败，改用备用源：${r1.message}")
        val r2 = refreshOne(context, b)
        return if (r2.ok) {
            r2.copy(message = r2.message + "\n（主链接不可用，已改用备用源）")
        } else {
            Result(false, false, "主链接失败：${r1.message}\n备用链接失败：${r2.message}")
        }
    }

    /** 单源刷新。外部一般用带备用源的 [refresh]。 */
    @Synchronized
    fun refreshOne(context: Context, url: String): Result {
        val settings = Settings(context)
        val u = url.trim()
        if (u.isEmpty()) return Result(false, false, "订阅链接为空")
        if (!u.startsWith("https://") && !u.startsWith("http://")) {
            return Result(false, false, "只支持 http(s) 链接")
        }
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(u).openConnection() as HttpURLConnection).apply {
                connectTimeout = 12_000
                readTimeout = 20_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "SheepSkip/2.0 (Android)")
                setRequestProperty("Accept", "application/json, text/plain, */*")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                return Result(false, false, "服务器返回 HTTP $code")
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            if (text.length < 64) {
                return Result(false, false, "返回内容过短（${text.length} 字节），可能不是规则文件")
            }
            // 用同一套解析器校验：解析不出来就不是合法订阅，不落盘
            val loaded = try {
                GkdNativeLoader.load(text)
            } catch (e: Exception) {
                return Result(false, false, "不是合法的 GKD 订阅文件：${e.message ?: "解析失败"}")
            }
            if (loaded.ruleCount <= 0) {
                return Result(false, false, "订阅里没有任何规则，已放弃")
            }
            val newId = loaded.subscriptionId
            val newVer = loaded.version
            val bundled = bundledIdentity(context)
            // 被内置版本压住的缓存不做增量底稿，避免之后把未下发的旧组带回来。
            val file = subFile(context)
            val old = runCatching { GkdNativeLoader.load(file.readText()) }.getOrNull()?.takeIf {
                it.ruleCount > 0 && canOverrideBundled(Identity(it.subscriptionId, it.version), bundled)
            }
            val oldVer = old?.version ?: 0
            if (old != null && old.subscriptionId == newId && newVer <= old.version) {
                settings.subId = old.subscriptionId
                settings.subVersion = old.version
                settings.subUpdatedAt = System.currentTimeMillis()
                return Result(true, false, "已有下载订阅 id=$newId v${old.version}，无需更新", newId, old.version)
            }
            if (bundled != null && !canOverrideBundled(Identity(newId, newVer), bundled)) {
                return Result(true, false, "来源版本未高于内置 id=$newId v${bundled.version}，无需下载", newId, bundled.version)
            }
            /*
             * 增量合并（2026-11-20，按设计文档「更新只替换订阅分区的差异组，不整库覆盖」）。
             *
             * 做法：按 (appId, groupKey) 逐组比对 —— 内容变了的组用新版本替换，
             * 没变的组原样保留，**新订阅里没有的组也保留**（本地多出来的组不被删掉）。
             * 三源里只有「订阅分区」参与替换：基线 assets、品牌、本机增量都不受影响。
             */
            val merged = if (old != null) {
                mergeIncremental(file, text)
            } else {
                Merged(text, 0, 0)
            }
            writeAtomically(context, merged.text, newId, newVer)
            settings.subId = newId
            settings.subVersion = newVer
            settings.subUpdatedAt = System.currentTimeMillis()
            /*
             * 这里**不写** settings.subUrl（2026-11-23）。
             * 备用源成功时若把它写回主链接，用户配置的主地址就被悄悄改掉了；
             * 主链接是用户的显式选择，只在他自己编辑时改。
             */
            RunLog.i(
                "SUB 更新成功 id=$newId v$oldVer→v$newVer rules=${loaded.ruleCount} " +
                    "apps=${loaded.appCount} 增量：替换 ${merged.replaced} 组 / 保留 ${merged.kept} 组"
            )
            Result(
                true, true,
                if (merged.replaced == 0 && merged.kept == 0) {
                    // 首次下载没有旧副本可比对，别显示「替换 0 组 · 保留 0 组」
                    "已下载 v$newVer（${loaded.ruleCount} 条 · ${loaded.appCount} 个应用）"
                } else {
                    "已更新到 v$newVer（${loaded.ruleCount} 条 · ${loaded.appCount} 个应用）\n" +
                        "增量：替换 ${merged.replaced} 组 · 保留 ${merged.kept} 组"
                },
                newId, newVer
            )
        } catch (e: Exception) {
            RunLog.i("SUB 更新失败 ${e.javaClass.simpleName}: ${e.message}")
            Result(false, false, "更新失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /** 落盘：先写临时文件再 rename，避免半截文件被下次启动读进来。 */
    private fun writeAtomically(context: Context, text: String, expectedId: Long, expectedVersion: Int) {
        val dir = File(context.filesDir, "sheepskip").apply { mkdirs() }
        val dst = File(dir, SUB_FILE)
        val tmp = File(dir, "$SUB_FILE.tmp")
        try {
            tmp.writeText(text)
            validateSubscriptionFile(tmp, expectedId, expectedVersion)
            // 同目录 rename 在 Android 上原子覆盖；失败时保留旧副本并向上报告。
            check(tmp.renameTo(dst)) { "无法替换订阅文件" }
            validateSubscriptionFile(dst, expectedId, expectedVersion)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    internal fun validateSubscriptionFile(file: File, expectedId: Long, expectedVersion: Int) {
        val actual = GkdNativeLoader.load(file.readText())
        check(actual.subscriptionId == expectedId && actual.version == expectedVersion && actual.ruleCount > 0) {
            "订阅文件身份或版本不符：期望 id=$expectedId v$expectedVersion，实际 id=${actual.subscriptionId} v${actual.version}"
        }
    }

    /** gkd.json5 头部里的订阅 id（GKD 的 `id` 字段，缺省 0）。 */
    private fun readHeaderId(raw: String): Long = try {
        Json5Parser.parseObject(raw).optLong("id", 0L)
    } catch (_: Exception) {
        0L
    }

    /** 本机订阅副本的版本信息（用于界面显示，不联网）。 */
    data class LocalInfo(val exists: Boolean, val id: Long, val version: Int, val rules: Int, val apps: Int)

    fun localInfo(context: Context): LocalInfo {
        val f = subFile(context)
        if (!f.exists()) return LocalInfo(false, 0L, 0, 0, 0)
        return try {
            val raw = f.readText()
            val loaded = GkdNativeLoader.load(raw)
            LocalInfo(true, loaded.subscriptionId, loaded.version, loaded.ruleCount, loaded.appCount)
        } catch (_: Exception) {
            LocalInfo(false, 0L, 0, 0, 0)
        }
    }

    /**
     * 订阅增量的组级合并（2026-11-20）。
     *
     * 输入两份 gkd.json5 原文，输出合并后的文本：
     *   - 以**新订阅**为骨架；
     *   - 每个 app 下按 `groups[].key` 对齐：新组内容与旧组不同 → 用新组（算"替换"）；
     *     相同 → 保留（算"保留"）；
     *   - 旧订阅里有、新订阅里没有的组 → **保留**（增量，不删本地已有的组）；
     *   - 顶层字段（id/name/version/globalGroups 等）用新订阅的。
     *
     * 为什么在**原文**层面合并而不是 Rule 对象：Rule 是运行期模型，没有反向序列化；
     * 而组是原子的（preKeys 链在组内），按 groupKey 整组搬移正好符合订阅语义。
     */
    internal fun mergeIncremental(oldFile: File, newText: String): Merged {
        if (!oldFile.exists()) return Merged(newText, 0, 0)
        // 与原生加载器使用同一个 JSON5 解析器，避免合法订阅在增量时丢组。
        val oldRoot = Json5.parseToJsonElement(oldFile.readText()) as JsonObject
        val newRoot = Json5.parseToJsonElement(newText) as JsonObject
        // 分组 key 只在同一订阅内有意义；换源不得继承旧订阅的组。
        if ((oldRoot.getValue("id") as JsonPrimitive).long != (newRoot.getValue("id") as JsonPrimitive).long) {
            return Merged(newText, 0, 0)
        }
        val oldApps = (oldRoot["apps"] as? JsonArray)?.filterIsInstance<JsonObject>() ?: return Merged(newText, 0, 0)
        val newApps = newRoot["apps"] as? JsonArray ?: return Merged(newText, 0, 0)
        fun groupKey(group: JsonObject) = (group.getValue("key") as JsonPrimitive).int

        var replaced = 0
        var kept = 0
        val mergedApps = newApps.map { element ->
            val newApp = element as JsonObject
            val appId = (newApp.getValue("id") as JsonPrimitive).content
            val newGroups = newApp["groups"] as? JsonArray ?: return@map newApp
            if (appId.isEmpty()) return@map newApp
            val oldApp = oldApps.firstOrNull { (it.getValue("id") as JsonPrimitive).content == appId }
            val oldGroups = (oldApp?.get("groups") as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
            val oldByKey = oldGroups.associateBy(::groupKey)
            val newKeys = HashSet<Int>()
            val mergedGroups = newGroups.map { group ->
                val newGroup = group as JsonObject
                val key = groupKey(newGroup)
                newKeys.add(key)
                val oldGroup = oldByKey[key]
                if (oldGroup != null && oldGroup == newGroup) {
                    kept++
                    oldGroup
                } else {
                    replaced++
                    newGroup
                }
            } + oldGroups.filter { groupKey(it) !in newKeys }.also { kept += it.size }
            JsonObject(newApp + ("groups" to JsonArray(mergedGroups)))
        }
        val out = JsonObject(newRoot + ("apps" to JsonArray(mergedApps))).toString()
        return Merged(out, replaced, kept)
    }

    internal data class Merged(val text: String, val replaced: Int, val kept: Int)
}
