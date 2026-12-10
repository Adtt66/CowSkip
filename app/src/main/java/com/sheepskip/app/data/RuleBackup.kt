package com.sheepskip.app.data

import android.content.Context
import com.sheepskip.app.engine.ActionKind
import com.sheepskip.app.engine.GkdRuleDocument
import com.sheepskip.app.engine.LttNativeImport
import kotlinx.serialization.json.jsonPrimitive
import com.sheepskip.app.engine.Rule
import com.sheepskip.app.engine.RuleCategory
import com.sheepskip.app.engine.RuleSource
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 规则的本地导出备份与导入。
 *
 * 导出内容: 自学习规则 + 手动规则 + 分类开关配置 + 统计,
 * 打包成一个 JSON 文件 (通过 SAF 写到用户选择的位置, 如「下载」目录)。
 * 导入时: 合并或覆盖, 并恢复分类开关。
 */
class RuleBackup(private val context: Context) {

    companion object {
        const val FILE_VERSION = 2
        const val MIME = "application/json"
    }

    data class Summary(
        val learned: Int,
        val user: Int,
        val settings: Int,
        val exportedAt: Long
    )

    /**
     * 生成备份 JSON 文本。
     */
    fun buildBackup(
        nativeRulesText: String,
        settings: Settings
    ): Pair<String, Summary> {
        val native = GkdRuleDocument.load(GkdRuleDocument.parse(nativeRulesText))
        val learned = native.models.distinctBy { it.pkg to it.id }.filter { it.source == RuleSource.LEARNED }
        val user = native.models.distinctBy { it.pkg to it.id }.filter { it.source != RuleSource.LEARNED }
        val now = System.currentTimeMillis()
        val root = JSONObject()
        root.put("app", "sheepskip")
        root.put("formatVersion", FILE_VERSION)
        root.put("exportedAt", now)
        root.put("exportedAtText", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(now)))

        root.put("rules", JSONObject(native.document.toString()))

        // 分类开关配置
        val s = JSONObject()
        s.put("gkdSplash", settings.gkdSplash)
        s.put("gkdPopup", settings.gkdPopup)
        s.put("gkdInapp", settings.gkdInapp)
        s.put("lttEnabled", settings.lttEnabled)
        s.put("learningEnabled", settings.learningEnabled)
        s.put("recordEnabled", settings.recordEnabled)
        s.put("vibrateEnabled", settings.vibrateEnabled)
        s.put("toastEnabled", settings.toastEnabled)
        s.put("fluidCloudEnabled", settings.fluidCloudEnabled)
        s.put("toastText", settings.toastText)
        s.put("themeMode", settings.themeMode)
        root.put("settings", s)

        // 已禁用的细分场景 / 类型
        /*
         * 分组黑名单从 2026-11-18 起改为**按应用**存（disabled_groups_<pkg>），
         * 没有「全局分组」这个概念了，所以不再导出 disabledGroups。
         * 旧备份里的这个字段仍能解析（见 parseBackup），只是不再写回。
         */
        root.put("disabledTypes", JSONArray(settings.disabledTypeKeys().toList()))
        // 默认关闭的类型 (权限弹窗) 里被显式打开的那些, 也要一起备份, 否则换机后权限类会退回默认关
        root.put("enabledTypes", JSONArray(settings.enabledTypeKeys().toList()))

        val summary = Summary(learned.size, user.size, s.length(), now)
        return root.toString(2) to summary
    }

    /** Called on IO dispatcher. A provider returning null is a failure, never an exported backup. */
    fun writeDocument(uri: android.net.Uri, nativeRulesText: String, settings: Settings): Summary {
        val (text, summary) = buildBackup(nativeRulesText, settings)
        val output = context.contentResolver.openOutputStream(uri, "wt")
            ?: throw java.io.IOException("无法打开目标文档")
        output.use { it.write(text.toByteArray(Charsets.UTF_8)); it.flush() }
        return summary
    }

    /** Called on IO dispatcher; explicit UTF-8 matches the exported format. */
    fun readDocument(uri: android.net.Uri): String {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw java.io.IOException("无法打开规则文档")
        return input.bufferedReader(Charsets.UTF_8).use { it.readText() }.also {
            require(it.isNotBlank()) { "规则文档为空" }
        }
    }

    /** 备份文件名: 牛跳跳-规则备份-20260101-120000.json */
    fun suggestedFileName(): String {
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date())
        return "牛跳跳-规则备份-$ts.json"
    }

    /**
     * 解析备份文件。
     * @return 解析结果, 失败时抛异常
     */
    fun parseBackup(text: String, knownPackages: Set<String> = emptySet()): Parsed {
        val json = runCatching { GkdRuleDocument.parse(text) }.getOrNull()
        if (json == null || (!GkdRuleDocument.isNative(json) && json["app"]?.jsonPrimitive?.content != "sheepskip")) {
            val result = LttNativeImport.parse(text, knownPackages)
            val models = GkdRuleDocument.load(result.document).models.distinctBy { it.pkg to it.id }
            return Parsed(emptyList(), models, result.document.toString(), null, emptySet(), emptySet(),
                formatVersion = FILE_VERSION, issues = result.issues, notices = result.notices)
        }
        val direct = GkdRuleDocument.isNative(json)
        val root = if (direct) JSONObject() else JSONObject(json.toString())
        if (!direct) require(root.optString("app") == "sheepskip" &&
            root.optInt("formatVersion", 1) in 1..FILE_VERSION) { "不支持的规则或备份格式" }
        val document = when {
            direct -> json
            root.has("rules") -> GkdRuleDocument.parse(root.getJSONObject("rules").toString())
            else -> GkdRuleDocument.fromModels(parseRules(root.optJSONArray("learnedRules")) +
                parseRules(root.optJSONArray("userRules")))
        }
        val models = GkdRuleDocument.load(document).models.distinctBy { it.pkg to it.id }
        val learned = models.filter { it.source == RuleSource.LEARNED }
        val user = models.filter { it.source != RuleSource.LEARNED }
        val s = root.optJSONObject("settings")
        val disabledGroups = root.optJSONArray("disabledGroups")
            ?.let { a -> (0 until a.length()).map { a.getString(it) } }?.toSet() ?: emptySet()
        val disabledTypes = root.optJSONArray("disabledTypes")
            ?.let { a -> (0 until a.length()).map { a.getString(it) } }?.toSet() ?: emptySet()
        val enabledTypes = root.optJSONArray("enabledTypes")
            ?.let { a -> (0 until a.length()).map { a.getString(it) } }?.toSet() ?: emptySet()
        return Parsed(
            learned = learned,
            user = user,
            nativeRulesText = document.toString(),
            settings = s,
            disabledGroups = disabledGroups,
            disabledTypes = disabledTypes,
            enabledTypes = enabledTypes,
            exportedAt = root.optLong("exportedAt", 0L),
            formatVersion = root.optInt("formatVersion", 1)
        )
    }

    data class Parsed(
        val learned: List<Rule>,
        val user: List<Rule>,
        val nativeRulesText: String,
        val settings: JSONObject?,
        val disabledGroups: Set<String>,
        val disabledTypes: Set<String>,
        /** 默认关闭的类型里被显式打开的 */
        val enabledTypes: Set<String> = emptySet(),
        val exportedAt: Long = 0L,
        val formatVersion: Int,
        val issues: List<String> = emptyList(),
        val notices: List<String> = emptyList(),
    )

    private fun parseRules(arr: JSONArray?): List<Rule> {
        if (arr == null) return emptyList()
        val out = mutableListOf<Rule>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val rule = Rule(
                id = o.optString("id", "imported:$i:${System.currentTimeMillis()}"),
                source = runCatching { RuleSource.valueOf(o.optString("src", "LEARNED")) }
                    .getOrDefault(RuleSource.LEARNED),
                category = runCatching { RuleCategory.valueOf(o.optString("cat", "POPUP")) }
                    .getOrDefault(RuleCategory.POPUP),
                pkg = o.getString("pkg"),
                matchSelector = o.optString("m"),
                skipType = o.optString("ty"),
                activityIds = o.optJSONArray("a")?.let { a -> List(a.length()) { a.getString(it) } },
                excludeSelector = o.optString("x").ifEmpty { null },
                actionKind = runCatching { ActionKind.valueOf(o.optString("ak", "CLICK")) }
                    .getOrDefault(ActionKind.CLICK),
                actionSelector = o.optString("asel").ifEmpty { null },
                gestureBounds = if (o.has("gb")) {
                    val b = o.getJSONArray("gb")
                    IntArray(b.length()) { b.getInt(it) }
                } else null,
                coordPoint = o.optJSONArray("pt")?.let { a ->
                    if (a.length() < 2) null else {
                        val fx = a.optDouble(0, Double.NaN).toFloat()
                        val fy = a.optDouble(1, Double.NaN).toFloat()
                        if (fx in 0f..1f && fy in 0f..1f) fx to fy else null
                    }
                },
                edge = o.optString("edge").ifEmpty { null },
                dxDp = if (o.has("dx")) o.optDouble("dx", 0.0).toFloat() else null,
                dyDp = if (o.has("dy")) o.optDouble("dy", 0.0).toFloat() else null,
                key = if (o.has("k")) o.optInt("k") else null,
                preKeys = o.optJSONArray("p")?.let { a -> List(a.length()) { a.getInt(it) } }
                    ?: emptyList(),
                matchTimeMs = o.optLong("t", 0L),
                actionMax = o.optInt("n", 0),
                actionCdS = o.optInt("cd", 0),
                nativeActionCdMs = if (o.has("cd")) o.getLong("cd") * 1000L else null,
                nativeActionMaximum = if (o.has("n")) o.getInt("n") else null,
                groupName = o.optString("g"),
                clickTimes = o.optInt("times", 1),
                forceClick = o.optBoolean("force", false),
                note = o.optString("note"),
                appName = o.optString("appName")
            )
            /*
             * 坐标类规则 (开屏固化) 没有选择器, 只有落点, 不能按「选择器为空」丢掉。
             *
             * 判据必须覆盖全部三种落点写法：gb（旧绝对像素）、pt（相对坐标）、
             * edge+dx+dy（锚点 dp）。原来只认 gb，于是新版规则导出→导入必丢。
             */
            val pointRule = rule.actionKind == ActionKind.GESTURE &&
                (rule.gestureBounds != null || rule.coordPoint != null || rule.edge != null)
            require(rule.matchSelector.isNotBlank() || pointRule) { "旧备份第 ${i + 1} 条规则缺少匹配条件" }
            rule.compile()
            require(rule.valid) { "旧备份规则无效：${rule.id}" }
            out.add(rule)
        }
        return out
    }

    /**
     * 应用导入结果。
     * @param replace true = 覆盖现有规则; false = 合并 (按 id 去重)
     */
    fun applyBackup(parsed: Parsed, settings: Settings, replace: Boolean) {
        if (replace) {
            settings.setTypeEnabledBulk(parsed.disabledTypes, disabled = true)
        } else {
            // 合并: 现有禁用项 + 导入项
            val merged = settings.disabledTypeKeys().toMutableSet()
            merged.addAll(parsed.disabledTypes)
            settings.setTypeEnabledBulk(merged, disabled = true)
        }
        // 显式打开过的权限类: 备份里带了就恢复 (这是用户自己点开的选择, 不能丢)
        if (parsed.enabledTypes.isNotEmpty()) {
            settings.setTypeEnabledBulk(parsed.enabledTypes, disabled = false)
        }
        parsed.settings?.let { s ->
            s.optBoolean("gkdSplash", settings.gkdSplash).takeIf { s.has("gkdSplash") }
                ?.let { settings.gkdSplash = it }
            s.optBoolean("gkdPopup", settings.gkdPopup).takeIf { s.has("gkdPopup") }
                ?.let { settings.gkdPopup = it }
            s.optBoolean("gkdInapp", settings.gkdInapp).takeIf { s.has("gkdInapp") }
                ?.let { settings.gkdInapp = it }
            s.optBoolean("lttEnabled", settings.lttEnabled).takeIf { s.has("lttEnabled") }
                ?.let { settings.lttEnabled = it }
            s.optBoolean("learningEnabled", settings.learningEnabled).takeIf { s.has("learningEnabled") }
                ?.let { settings.learningEnabled = it }
            s.optBoolean("recordEnabled", settings.recordEnabled).takeIf { s.has("recordEnabled") }
                ?.let { settings.recordEnabled = it }
            s.optBoolean("vibrateEnabled", settings.vibrateEnabled).takeIf { s.has("vibrateEnabled") }
                ?.let { settings.vibrateEnabled = it }
            s.optBoolean("toastEnabled", settings.toastEnabled).takeIf { s.has("toastEnabled") }
                ?.let { settings.toastEnabled = it }
            s.optBoolean("fluidCloudEnabled", settings.fluidCloudEnabled).takeIf { s.has("fluidCloudEnabled") }
                ?.let { settings.fluidCloudEnabled = it }
            s.optString("toastText", "").takeIf { it.isNotEmpty() }?.let { settings.toastText = it }
            s.optString("themeMode", "").takeIf { it.isNotEmpty() }?.let { settings.themeMode = it }
        }
    }
}
