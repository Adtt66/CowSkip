package com.sheepskip.app.engine

import kotlinx.serialization.json.*
import li.songe.json5.Json5

/** LTT is an import format only. Output is GKD JSON, with no LTT runtime/executor. */
internal object LttNativeImport {
    data class Result(val document: JsonObject, val accepted: Int, val issues: List<String>,
        val notices: List<String> = emptyList())
    private val packageName = Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)+")
    private val bounds = Regex("-?\\d+\\s*,\\s*-?\\d+\\s*,\\s*-?\\d+\\s*,\\s*-?\\d+(?:\\s*,\\s*[01])?")
    private val supported = setOf("popup_rules", "keywords", "keywords_append", "click_way_popup",
        "delay", "delay_popup", "search_times_popup", "unite_popup_rules")

    /** Each & operand constrains the SAME node, not independent nodes somewhere in the page. */
    private fun selector(value: String, includeDescription: Boolean = true): String {
        require(value.isNotBlank()) { "条件为空" }
        require(!value.startsWith("GLOBAL_ACTION_")) { "未知系统动作" }
        return value.split('&').joinToString("") { part ->
            require(part.isNotBlank()) { "& 前后条件不能为空" }
            if (bounds.matches(part.trim())) {
                val numbers = part.split(',').map { it.trim().toInt() }
                require(numbers[2] > numbers[0] && numbers[3] > numbers[1]) { "bounds 必须为有效控件矩形" }
                "[left=${numbers[0]}][top=${numbers[1]}][right=${numbers[2]}][bottom=${numbers[3]}]" +
                    if (numbers.size == 5) "[checkable=true][checked=${numbers[4] == 1}]" else ""
            } else {
                // '|' is not an OR operator in the manual; retain it as literal button text.
                require(!Regex("-?\\d+(?:\\s*,\\s*-?\\d+){2,}").matches(part.trim())) { "无效 bounds 或 CheckBox 状态位" }
                val (op, word) = when (part.first()) {
                    '=' -> "=" to part.drop(1)
                    '+' -> "^=" to part.drop(1)
                    '-' -> "$=" to part.drop(1)
                    else -> "*=" to part
                }
                require(word.isNotBlank()) { "条件为空" }
                val escaped = JsonPrimitive(word).toString()
                "[text$op$escaped || id$op$escaped || vid$op$escaped${if (includeDescription) " || desc$op$escaped" else ""}]"
            }
        }
    }

    private fun integer(root: JsonObject, key: String, default: Int = 0): Int {
        val value = root[key] ?: return default
        val primitive = value as? JsonPrimitive
        require(primitive != null && !primitive.isString && primitive.intOrNull != null) { "$key 必须是整数" }
        return primitive.int.also { require(it >= 0) { "$key 不能为负数" } }
    }

    private fun boolean(root: JsonObject, key: String): Boolean {
        val value = root[key] ?: return false
        val primitive = value as? JsonPrimitive
        require(primitive != null && !primitive.isString && primitive.booleanOrNull != null) { "$key 必须是布尔值" }
        return primitive.booleanOrNull!!
    }

    fun parse(text: String, knownPackages: Set<String>): Result {
        val issues = arrayListOf<String>()
        val notices = linkedSetOf<String>()
        val apps = linkedMapOf<String, MutableList<JsonObject>>()
        val hashes = knownPackages.groupBy { it.hashCode().toString() }
        val seen = hashSetOf<Pair<String, String>>()
        var recognized = false
        var accepted = 0
        fun entry(key: String, raw: JsonElement) {
            recognized = true
            val pkg = if (packageName.matches(key)) key else {
                val candidates = hashes[key].orEmpty()
                if (candidates.size != 1) {
                    issues.add("$key：${if (candidates.isEmpty()) "包名哈希未解析" else "包名哈希冲突"}，未转换")
                    return
                }
                candidates.single()
            }
            try {
                var value = raw
                repeat(5) {
                    if (value is JsonPrimitive && value.isString) value = Json5.parseToJsonElement(value.content)
                }
                val definition = value.jsonObject
                require(definition.keys.any { it in setOf("popup_rules", "keywords", "keywords_append") }) { "没有支持的规则字段" }
                val unknown = definition.keys - supported
                require(unknown.isEmpty()) { "规则说明未定义参数 ${unknown.joinToString()}，整包未转换" }
                val force = integer(definition, "click_way_popup")
                require(force in 0..1) { "click_way_popup 仅支持说明中的 0/1" }
                val splashDelay = integer(definition, "delay")
                val popupDelay = integer(definition, "delay_popup")
                val united = boolean(definition, "unite_popup_rules")
                val searchCount = definition["search_times_popup"]?.let { integer(definition, "search_times_popup") }
                for (field in listOf("popup_rules", "keywords", "keywords_append"))
                    require(definition[field] == null || definition[field] is JsonArray) { "$field 必须是数组，整包未转换" }
                if (definition["keywords"] is JsonArray && definition.getValue("keywords").jsonArray.isEmpty())
                    issues.add("$pkg/keywords：空覆盖列表会移除李跳跳默认开屏关键词，不能等价为关闭牛跳跳现有订阅，未转换该覆盖行为")
                val popupEntries = (definition["popup_rules"] as? JsonArray).orEmpty()
                if (popupEntries.isEmpty() && definition.keys.any { it in setOf("click_way_popup", "delay_popup", "search_times_popup", "unite_popup_rules") })
                    issues.add("$pkg/popup_rules：只有参数没有显式弹窗规则；作用于李跳跳内置规则的配置不能迁移到牛跳跳订阅")
                for (field in listOf("popup_rules", "keywords", "keywords_append")) {
                    val entries = definition[field] ?: continue
                    require(entries is JsonArray) { "$field 必须是数组" }
                    val splash = field != "popup_rules"
                    if (!splash && entries.isNotEmpty() && (united || searchCount != null)) {
                        if (united) issues.add("$pkg/popup_rules：unite_popup_rules 联合持续任务的搜索/顺序/重入机制未完整定义，不能冒充 preKeys，整组未转换")
                        if (searchCount != null) issues.add("$pkg/popup_rules：search_times_popup=$searchCount 是搜索次数，不是 actionMaximum/forcedTime；缺搜索间隔与停止语义，整组未转换")
                        continue
                    }
                    var acceptedInField = 0
                    entries.forEachIndexed { index, item ->
                        try {
                            val trigger: String
                            val action: String
                            val times: Int
                            if (splash) {
                                require(item is JsonPrimitive && item.isString) { "$field 条目必须是字符串" }
                                trigger = item.content
                                action = trigger
                                times = 1
                            } else {
                                val rule = item.jsonObject
                                require((rule.keys - setOf("id", "action", "times")).isEmpty()) { "规则对象含说明未定义字段" }
                                require(rule["id"] is JsonPrimitive && rule.getValue("id").jsonPrimitive.isString &&
                                    rule["action"] is JsonPrimitive && rule.getValue("action").jsonPrimitive.isString) { "id/action 必须是字符串" }
                                trigger = rule.getValue("id").jsonPrimitive.content
                                action = rule.getValue("action").jsonPrimitive.content
                                require(action.isNotBlank()) { "空动作未在说明中定义，未转换" }
                                times = integer(rule, "times", 1)
                                require(times <= 1) { "times=$times 表示多次点击，不等于会话配额；缺少重复间隔/重查语义，未转换" }
                            }
                            val condition = selector(trigger)
                            val back = action == "GLOBAL_ACTION_BACK"
                            val target = if (back) null else selector(action, includeDescription = splash)
                            val delay = if (splash) splashDelay else popupDelay
                            val nativeAction = when {
                                times == 0 -> "none"
                                back -> "back"
                                !splash && force == 1 -> "clickCenter"
                                else -> "click"
                            }
                            if (times == 0) notices.add("$pkg：times=0 转为原生 none，仅识别、不记跳过；不会因此自动获得李跳跳持续搜索机制")
                            // Keep the old rule identity for basic imports, even after adding parameters.
                            val identity = "$field:${JsonArray(listOf(JsonPrimitive(trigger), JsonPrimitive(action)))}"
                            val groupKey = "ltt:$identity".hashCode()
                            val rule = buildJsonObject {
                                put("key", 0)
                                put("matches", JsonArray(listOfNotNull(condition, target.takeIf { it != condition }).map(::JsonPrimitive)))
                                put("action", nativeAction)
                                if (delay > 0 && times != 0) put("actionDelay", delay)
                                put("_sheepskip", buildJsonObject {
                                    put("id", "ltt:$pkg:$groupKey"); put("source", "USER")
                                    put("category", if (splash) "SPLASH" else "POPUP")
                                    put("type", if (splash) "splash" else "popup")
                                    put("note", "李跳跳导入：$trigger → $action${if (times == 0) "（仅识别）" else ""}")
                                })
                            }
                            val group = buildJsonObject {
                                put("key", groupKey)
                                put("name", "${if (splash) "开屏广告" else "弹窗"}-李跳跳导入-$groupKey")
                                put("rules", JsonArray(listOf(rule)))
                            }
                            val existing = apps[pkg].orEmpty().firstOrNull { it.getValue("key").jsonPrimitive.int == groupKey }
                            require(existing == null || existing == group) { "稳定规则 key 冲突或同条规则参数冲突" }
                            if (pkg to identity in seen) return@forEachIndexed
                            GkdRuleDocument.load(JsonObject(GkdRuleDocument.empty() + ("apps" to JsonArray(listOf(
                                buildJsonObject { put("id", pkg); put("groups", JsonArray(listOf(group))) })))))
                            seen.add(pkg to identity)
                            apps.getOrPut(pkg) { arrayListOf() }.add(group)
                            if (bounds.containsMatchIn(trigger) || bounds.containsMatchIn(action)) notices.add(
                                "$pkg：bounds 保留为原像素矩形控件匹配，不是盲点；换分辨率或布局后可能不匹配")
                            accepted++
                            acceptedInField++
                        } catch (e: Exception) {
                            issues.add("$pkg/$field/${index + 1}：${e.message}，未转换")
                        }
                    }
                    if (acceptedInField > 0 && field == "keywords") notices.add(
                        "$pkg：keywords 在李跳跳中覆盖其默认开屏规则；本次仅迁入显式规则，保留牛跳跳现有订阅，不属于默认规则覆盖等价转换")
                }
            } catch (e: Exception) {
                issues.add("$pkg：${e.message}，未转换")
            }
        }
        fun walk(value: JsonElement, depth: Int) {
            require(depth <= 6) { "导出嵌套过深" }
            when (value) {
                is JsonPrimitive -> {
                    require(value.isString) { "不是李跳跳导出" }
                    walk(Json5.parseToJsonElement(value.content), depth + 1)
                }
                is JsonArray -> value.forEach { walk(it, depth + 1) }
                is JsonObject -> value.forEach { (key, raw) ->
                    require(packageName.matches(key) || key.toIntOrNull() != null) { "不是带包名或包名哈希的李跳跳导出：$key" }
                    entry(key, raw)
                }
            }
        }
        walk(Json5.parseToJsonElement(text), 0)
        require(recognized) { "没有识别到李跳跳应用条目" }
        val document = JsonObject(GkdRuleDocument.empty() + ("apps" to JsonArray(apps.map { (pkg, groups) ->
            buildJsonObject { put("id", pkg); put("groups", JsonArray(groups)) }
        })))
        GkdRuleDocument.load(document)
        return Result(document, accepted, issues, notices.toList())
    }
}
