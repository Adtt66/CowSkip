package com.sheepskip.app.engine

import org.json.JSONArray
import org.json.JSONObject
import java.util.LinkedHashMap

/**
 * GKD 订阅 (json5) -> 牛跳跳内部格式 的转换器。
 *
 * 与 tools/convert_rules.py 保持同一套规则:
 *   - 跳过类型 -> 内部规则分类 (splash / popup / inapp), 由类型反推, 不各算一遍
 *   - 分组名 -> 跳过类型, 类型与 GKD 顶层 `categories` 一一对应
 *   - 全局分组的「该应用禁用」清单原样带出
 *   - rules 字段可能是 list / str / dict, 统一为 list
 *
 * json5 解析: 手写一个最小实现, 只需支持 GKD 订阅用到的语法
 *   - 单引号字符串 / 双引号字符串
 *   - 无引号的 key (identifier)
 *   - 注释 (// 与 /* */)
 *   - 尾随逗号
 */
object GkdJson5Converter {

    data class Converted(
        val version: Int,
        val coreJson: String,
        val inappJson: String,
        val metaJson: String,
        val coreRules: Int,
        val inappRules: Int
    )

    /**
     * 跳过类型 -> 内部规则分类。
     *
     * 局部广告 / 分段广告 / 功能类 归 inapp —— 它们不是「刚进应用才出现」的东西,
     * 而是刷到哪儿都可能冒出来, 塞进启动期的窗口限制里反而永远跑不到。
     * 其余 (开屏、各类提示、全屏广告) 都发生在启动那一段。
     */
    /**
     * 【2026-11-18 F-130】分类 → 引擎类目修正。
     *
     * 原实现把「非 splash / 非 inapp」一律归 POPUP，于是更新提示 / 评价提示 /
     * 通知提示 / 权限提示 / 其他 这些**行为上是"点某个具体控件"**的类型被当成
     * 弹窗广告处理 —— 受弹窗类闸门（CTA 文案、目标面积 ≤1/4 屏、容器型判废）约束，
     * 用户开了这些类型仍然不生效。
     *
     * GKD 里 category 只是**开关分组**，不参与匹配判定。我们保留三值只是为了
     * 分级闸门，因此按「行为性质」重新归：
     *   - SPLASH   ：开屏类（保持最严格的上下文与闸门）
     *   - POPUP    ：**只有全屏广告**（真正的弹窗素材，闸门保持严格）
     *   - INAPP    ：分段 / 局部 / 功能 / 更新 / 评价 / 通知 / 权限 / 其他
     *                （都是"找到那个控件点它"，按 GKD 语义放行）
     */
    private fun categoryOfType(type: String): String = when (type) {
        SkipType.SPLASH.key -> "splash"
        SkipType.FULL_AD.key -> "popup"
        else -> "inapp"
    }

    fun categorize(name: String): String = categoryOfType(ruleType(name, ""))

    /**
     * 按 GKD 的分类判定跳过类型。
     *
     * 判据的优先级:
     *   1. **分组名的分类前缀** —— AIsouler 的订阅里, 分组名就是「分类名-描述」
     *      (「全屏广告-下单后出现的弹窗」「功能类-自动展开回复」), 取第一个破折号前面那段,
     *      直接查分类表。这是最准的一条, 因为那是订阅作者自己标的分类。
     *   2. **整名就是分类名** —— 「开屏广告」「青少年模式」这类没带描述的分组。
     *   3. **关键词回落** —— 官方默认订阅的分组名不带分类前缀 (「弹窗广告」「更新弹窗」
     *      「信息流广告」…), 只能按词猜。判断顺序即优先级:
     *      「请求通知权限弹窗」既含「通知」也含「权限」, 必须先判通知 (GKD 里那是「通知提示」);
     *      「青少年模式弹窗」含「弹窗」, 必须排在「全屏广告」之前。
     */
    fun ruleType(
        groupName: String,
        selector: String,
        actionKind: String = "",
        trigger: String = "",
    ): String {
        val g = groupName
        SkipType.byGkdName(g)?.let { return it.key }
        if (g.contains("青少年") || trigger.contains("青少年")) return SkipType.TEEN.key
        if (g.contains("开屏") || g.contains("倒计时")) return SkipType.SPLASH.key
        if (g.contains("评价") || g.contains("评分") || g.contains("打分")) return SkipType.REVIEW.key
        if (g.contains("更新") || g.contains("升级") || g.contains("版本")) return SkipType.UPDATE.key
        if (g.contains("定位")) return SkipType.LOCATION.key
        if (g.contains("通知") || g.contains("推送")) return SkipType.NOTIFY.key
        if (g.contains("权限") || g.contains("授权")) return SkipType.PERMISSION.key
        if (g.contains("分段") || g.contains("信息流")) return SkipType.SEGMENT_AD.key
        if (listOf("局部", "悬浮", "浮窗", "卡片", "横幅", "小窗").any { g.contains(it) }) {
            return SkipType.LOCAL_AD.key
        }
        // 李跳跳规则没有分组名, 只能看触发条件里的控件 ID (card_view / banner / feed_ad)
        val trigLower = trigger.lowercase()
        if (listOf("card_view", "banner", "feed_ad", "float_view").any { trigLower.contains(it) }) {
            return SkipType.LOCAL_AD.key
        }
        if (g.contains("功能")) return SkipType.FEATURE.key
        if (actionKind == "gesture" || actionKind == "back" || actionKind == "clickCenter") {
            return SkipType.FEATURE.key
        }
        val lower = selector.lowercase()
        if (lower.contains("count") && lower.contains("down") && !lower.contains("download")) {
            return SkipType.SPLASH.key
        }
        if (listOf("弹窗", "广告", "更新", "升级", "提示", "浮层").any { g.contains(it) }) {
            return SkipType.FULL_AD.key
        }
        if (listOf("通知", "推送", "权限", "定位").any { trigger.contains(it) }) return SkipType.NOTIFY.key
        return SkipType.FULL_AD.key
    }

    fun convert(raw: String, sourceKey: String = ""): Converted {
        val root = Json5Parser.parseObject(raw)
        val version = root.optInt("version", 0)

        val coreApps = LinkedHashMap<String, MutableList<JSONObject>>()
        val coreGlobal = mutableListOf<JSONObject>()
        val inappApps = LinkedHashMap<String, MutableList<JSONObject>>()
        val inappGlobal = mutableListOf<JSONObject>()
        val seen = HashSet<String>()
        var total = 0

        fun emit(appId: String?, rule: JSONObject) {
            val key = "$appId|${rule.optString("m")}|${rule.optString("c")}|${rule.optLong("t")}"
            if (!seen.add(key)) return
            total++
            val cat = rule.optString("c", "popup")
            if (appId == null) {
                if (cat == "inapp") inappGlobal.add(rule) else coreGlobal.add(rule)
            } else {
                val target = if (cat == "inapp") inappApps else coreApps
                target.getOrPut(appId) { mutableListOf() }.add(rule)
            }
        }

        fun makeRules(groupName: String, group: JSONObject, r: Any?, rid: String): List<JSONObject> {
            // 注: group.key 是「组在该应用内的编号」, 不是分类编号, 这里不用它
            // matches 可能是字符串, 也可能是字符串数组 (多选择器 -> 拆成多条规则)
            val selectors: List<String> = when (r) {
                is String -> listOf(r)
                is JSONObject -> {
                    val mv = r.opt("matches")
                    when (mv) {
                        is JSONArray -> (0 until mv.length()).map { mv.optString(it, "") }
                        is String -> listOf(mv)
                        else -> {
                            /*
                             * anyMatches: 「这几条里命中任意一条就算」。
                             * 我们的规则是一条规则配一个选择器, 所以直接拆成多条 ——
                             * 命中任意一条的效果与「命中任意一条」等价, 拆开还能各自记命中次数。
                             */
                            val av = r.opt("anyMatches")
                            when (av) {
                                is JSONArray -> (0 until av.length()).map { av.optString(it, "") }
                                is String -> listOf(av)
                                else -> emptyList()
                            }
                        }
                    }
                }
                is JSONArray -> (0 until r.length()).map { r.optString(it, "") }
                else -> emptyList()
            }
            if (selectors.isEmpty()) return emptyList()
            val out = mutableListOf<JSONObject>()
            for ((idx, m) in selectors.withIndex()) {
                if (m.isBlank()) continue
                // 先定类型, 再由类型反推规则分类 —— 两者不会互相矛盾
                val ty = ruleType(groupName, m)
                val o = JSONObject()
                o.put("i", if (selectors.size > 1) "$rid:$idx" else rid)
                o.put("c", categoryOfType(ty))
                o.put("g", groupName)
                o.put("ty", ty)
                o.put("m", m)
                if (r is JSONObject) {
                    /*
                     * excludeMatches 可以是数组 (排除若干个节点之一)。
                     * 我们内部只存一个排除选择器, 取第一条 —— 数组形式只有十几条规则,
                     * 丢掉后面的不会造成误点 (排除条件是「更严格」的方向)。
                     */
                    val ex = r.opt("excludeMatches")
                    when (ex) {
                        is String -> ex.takeIf { it.isNotEmpty() }?.let { o.put("x", it) }
                        is JSONArray -> (0 until ex.length()).map { ex.optString(it, "") }
                            .firstOrNull { it.isNotEmpty() }?.let { o.put("x", it) }
                        else -> {}
                    }
                    r.optString("action", "").takeIf { it.isNotEmpty() && it != "click" }?.let { o.put("ak", it) }
                    r.optJSONArray("preKeys")?.let { o.put("p", it) }
                    if (r.has("key") && !r.isNull("key")) o.put("k", r.optInt("key"))
                    r.optJSONArray("activityIds")?.let { o.put("a", it) }
                    // GKD position: 相对已命中节点 rect 的落点，订阅文本、非记忆落点。
                    // 与 tools/convert_rules.py 的 "pos" 字段保持同一套内部格式。
                    r.optJSONObject("position")?.let { p ->
                        val q = JSONObject()
                        for (k in arrayOf("left", "top", "right", "bottom")) {
                            p.optString(k, "").takeIf { it.isNotEmpty() }?.let { q.put(k, it) }
                        }
                        if (q.length() > 0) o.put("pos", q)
                    }
                }
                group.optLong("matchTime", 0).takeIf { it > 0 }?.let { o.put("t", it) }
                // 组级上限进 gn, 不能写进 n (n 是单条规则的上限)
                group.optInt("actionMaximum", 0).takeIf { it > 0 }?.let { o.put("gn", it) }
                group.optString("disableIfAppGroupMatch", "").takeIf { it.isNotEmpty() }
                    ?.let { o.put("dgm", it) }
                group.optLong("actionDelay", 0).takeIf { it > 0 }?.let { o.put("d", it) }
                group.optInt("actionCd", 0).takeIf { it > 0 }?.let { o.put("cd", it) }
                if (!o.has("a")) group.optJSONArray("activityIds")?.let { o.put("a", it) }
                out.add(o)
            }
            return out
        }

        // ---- 全局分组 ----
        val globalGroups = root.optJSONArray("globalGroups")
        if (globalGroups != null) {
            for (gi in 0 until globalGroups.length()) {
                val g = globalGroups.optJSONObject(gi) ?: continue
                val gName = g.optString("name", "")
                // 官方「该应用禁用全局规则」清单
                val disabled = mutableListOf<String>()
                val gApps = g.optJSONArray("apps")
                if (gApps != null) {
                    for (i in 0 until gApps.length()) {
                        val a = gApps.optJSONObject(i) ?: continue
                        if (!a.optBoolean("enable", true)) a.optString("id", "").takeIf { it.isNotEmpty() }?.let { disabled.add(it) }
                    }
                }
                val rules: List<Any?> = when {
                    g.has("rules") -> {
                        val v = g.get("rules")
                        when (v) {
                            is JSONArray -> (0 until v.length()).map { v.opt(it) }
                            is String -> listOf(v)
                            is JSONObject -> listOf(v)
                            else -> emptyList()
                        }
                    }
                    else -> emptyList()
                }
                for (ri in rules.indices) {
                    val r = rules[ri]
                    for (rule in makeRules(gName, g, r, "gkd:g$gi:$ri")) {
                        if (disabled.isNotEmpty()) rule.put("dis", JSONArray(disabled))
                        rule.put("gs", 1)
                        emit(null, rule)
                    }
                }
            }
        }

        // ---- 每个应用 ----
        val apps = root.optJSONArray("apps")
        if (apps != null) {
            for (ai in 0 until apps.length()) {
                val a = apps.optJSONObject(ai) ?: continue
                val appId = a.optString("id", "")
                if (appId.isEmpty()) continue
                val groups = a.optJSONArray("groups") ?: continue
                for (gi in 0 until groups.length()) {
                    val g = groups.optJSONObject(gi) ?: continue
                    val gName = g.optString("name", "")
                    // rules 可能是 list / 单条 str / 单条 dict, 统一成 list 处理
                    val rawRules: List<Any?> = when {
                        g.has("rules") -> {
                            val v = g.get("rules")
                            when (v) {
                                is JSONArray -> (0 until v.length()).map { v.opt(it) }
                                is String -> listOf(v)
                                is JSONObject -> listOf(v)
                                else -> emptyList()
                            }
                        }
                        else -> emptyList()
                    }
                    for (ri in rawRules.indices) {
                        val r = rawRules[ri]
                        for (rule in makeRules(gName, g, r, "gkd:$appId:$gi:$ri")) emit(appId, rule)
                    }
                }
            }
        }

        fun dump(appsMap: Map<String, MutableList<JSONObject>>, glob: List<JSONObject>): String {
            val o = JSONObject()
            o.put("v", version)
            val a = JSONObject()
            for ((k, v) in appsMap) a.put(k, JSONArray(v))
            o.put("apps", a)
            o.put("global", JSONArray(glob))
            return o.toString()
        }

        val coreJson = dump(coreApps, coreGlobal)
        val inappJson = dump(inappApps, inappGlobal)

        val meta = JSONObject()
        meta.put("gkdVersion", version)
        meta.put("gkdName", root.optString("name", "默认订阅"))
        meta.put("gkdAuthor", root.optString("author", ""))
        meta.put("gkdSupportUri", root.optString("supportUri", ""))
        meta.put("gkdUpdateUrl", root.optString("updateUrl", ""))
        meta.put("gkdCheckUpdateUrl", root.optString("checkUpdateUrl", ""))
        meta.put("builtAt", System.currentTimeMillis())
        meta.put("ruleCount", total)
        // 记下这份规则来自哪份订阅 (aisouler / official), 界面上要能说清「现在是哪份」
        if (sourceKey.isNotEmpty()) meta.put("gkdSource", sourceKey)
        return Converted(
            version = version,
            coreJson = coreJson,
            inappJson = inappJson,
            metaJson = meta.toString(),
            coreRules = coreApps.values.sumOf { it.size } + coreGlobal.size,
            inappRules = inappApps.values.sumOf { it.size } + inappGlobal.size
        )
    }
}

/**
 * 最小 json5 解析器, 只支持 GKD 订阅用到的语法。
 * 输出标准 JSONObject / JSONArray / String / Int / Double / Boolean / null。
 */
object Json5Parser {

    fun parseObject(text: String): JSONObject {
        val p = P(text)
        p.skipWs()
        return p.readObject()
    }

    private class P(val s: String) {
        var i = 0

        fun skipWs() {
            while (i < s.length) {
                val c = s[i]
                when {
                    c.isWhitespace() -> i++
                    c == '/' && i + 1 < s.length && s[i + 1] == '/' -> {
                        while (i < s.length && s[i] != '\n') i++
                    }
                    c == '/' && i + 1 < s.length && s[i + 1] == '*' -> {
                        i += 2
                        while (i + 1 < s.length && !(s[i] == '*' && s[i + 1] == '/')) i++
                        i = (i + 2).coerceAtMost(s.length)
                    }
                    else -> return
                }
            }
        }

        fun readObject(): JSONObject {
            val o = JSONObject()
            skipWs()
            expect('{')
            while (true) {
                skipWs()
                if (i >= s.length) break
                if (s[i] == '}') { i++; break }
                if (s[i] == ',') { i++; continue }
                val key = readKey()
                skipWs()
                expect(':')
                skipWs()
                val v = readValue()
                o.put(key, v)
            }
            return o
        }

        fun readArray(): JSONArray {
            val a = JSONArray()
            skipWs()
            expect('[')
            while (true) {
                skipWs()
                if (i >= s.length) break
                if (s[i] == ']') { i++; break }
                if (s[i] == ',') { i++; continue }
                a.put(readValue())
            }
            return a
        }

        fun readKey(): String {
            skipWs()
            if (i < s.length && (s[i] == '"' || s[i] == '\'')) return readString()
            // 无引号 identifier
            val sb = StringBuilder()
            while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_' || s[i] == '$')) sb.append(s[i++])
            return sb.toString()
        }

        fun readString(): String {
            val quote = s[i]
            i++
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    val e = s[i + 1]
                    when (e) {
                        'n' -> sb.append('\n')
                        't' -> sb.append('\t')
                        'r' -> sb.append('\r')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('')
                        'u' -> {
                            val hex = s.substring(i + 2, (i + 6).coerceAtMost(s.length))
                            sb.append(hex.toIntOrNull(16)?.toChar() ?: '?')
                            i += 4
                        }
                        else -> sb.append(e)
                    }
                    i += 2
                    continue
                }
                if (c == quote) { i++; break }
                sb.append(c)
                i++
            }
            return sb.toString()
        }

        fun readValue(): Any {
            skipWs()
            if (i >= s.length) return ""
            return when (s[i]) {
                '{' -> readObject()
                '[' -> readArray()
                '"', '\'' -> readString()
                else -> readPrimitive()
            }
        }

        fun readPrimitive(): Any {
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i]
                if (c == ',' || c == '}' || c == ']' || c.isWhitespace() || c == ':') break
                sb.append(c)
                i++
            }
            val t = sb.toString()
            return when {
                t == "true" -> true
                t == "false" -> false
                t == "null" -> JSONObject.NULL
                t.isEmpty() -> ""
                else -> {
                    val num = t.toDoubleOrNull()
                    if (num != null && t.any { it.isDigit() }) {
                        if (num == num.toLong().toDouble()) num.toLong() else num
                    } else t
                }
            }
        }

        fun expect(c: Char) {
            if (i < s.length && s[i] == c) i++
        }
    }
}
