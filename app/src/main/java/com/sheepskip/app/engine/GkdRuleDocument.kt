package com.sheepskip.app.engine

import kotlinx.serialization.json.*
import li.gkd.app.subscription.RawSubscription
import li.gkd.app.subscription.SubscriptionJson
import li.songe.json5.Json5

/** Canonical storage is a GKD subscription. _sheepskip is display/identity metadata only. */
internal object GkdRuleDocument {
    const val LOCAL_ID = -2L
    const val BUILTIN_ID = -2026120401L
    private const val META = "_sheepskip"
    data class Loaded(val document: JsonObject, val subscription: RawSubscription, val models: List<Rule>)

    fun empty(id: Long = LOCAL_ID, name: String = "用户本地规则") = buildJsonObject {
        put("id", id); put("name", name); put("version", 1); put("apps", JsonArray(emptyList()))
    }

    fun parse(text: String): JsonObject = Json5.parseToJsonElement(text).jsonObject
    fun isNative(root: JsonObject): Boolean = root["apps"] !is JsonObject && root["id"] != null && root["version"] != null
    private fun list(value: JsonElement?): List<JsonElement> = when (value) {
        null, JsonNull -> emptyList()
        is JsonArray -> value.toList()
        else -> listOf(value)
    }
    private fun ruleObject(entry: JsonElement): JsonObject =
        entry as? JsonObject ?: buildJsonObject { put("matches", entry) }

    fun load(root: JsonObject, defaultSource: RuleSource = RuleSource.USER): Loaded {
        require(isNative(root)) { "不是原生 GKD 订阅格式" }
        val loaded = GkdNativeLoader.load(root.toString())
        val subscription = loaded.subscription
        val apps = list(root["apps"]).map { it.jsonObject }
        require(apps.map { it.getValue("id") }.distinct().size == apps.size) { "应用 id 重复" }
        for ((pkg, groups) in apps.map { it.getValue("id").jsonPrimitive.content to list(it["groups"]) } +
            listOf("" to list(root["globalGroups"]))) {
            require(groups.map { it.jsonObject.getValue("key") }.distinct().size == groups.size) { "分组 key 重复：$pkg" }
            for (entry in groups) {
                val group = entry.jsonObject
                val keys = list(group["rules"]).mapNotNull { ruleObject(it)["key"] }
                require(keys.distinct().size == keys.size) { "规则 key 重复：$pkg/${group["key"]}" }
            }
        }
        for (group in subscription.globalGroups + subscription.apps.flatMap { it.groups })
            require(group.valid) { "规则组 ${group.name} 无效：${group.validationError}" }
        val byApp = apps.associateBy { it.getValue("id").jsonPrimitive.content }
        val models = (loaded.byApp.values.flatten() + loaded.global).map { model ->
            val groups = if (model.pkg.isEmpty()) list(root["globalGroups"])
                else list(byApp.getValue(model.pkg)["groups"])
            val group = groups[model.nativeGroupIndex!!].jsonObject
            val native = ruleObject(list(group["rules"])[model.nativeRuleIndex!!])
            val meta = native[META] as? JsonObject
            val identity = meta?.get("id")?.jsonPrimitive?.content
                ?: "local:${model.pkg}:${model.groupKey}:${model.key ?: "index${model.nativeRuleIndex}"}"
            model.copy(id = identity, source = meta?.get("source")?.jsonPrimitive?.content?.let {
                    RuleSource.valueOf(it) } ?: defaultSource,
                category = meta?.get("category")?.jsonPrimitive?.content?.let { RuleCategory.valueOf(it) } ?: model.category,
                skipType = meta?.get("type")?.jsonPrimitive?.content ?: model.skipType,
                note = meta?.get("note")?.jsonPrimitive?.content ?: model.note,
                appName = meta?.get("appName")?.jsonPrimitive?.content ?: byApp[model.pkg]?.get("name")?.jsonPrimitive?.content.orEmpty(),
                nativeRuleJson = native.toString(), nativeGroupJson = JsonObject(group - "rules").toString())
                .also { it.isGlobal = model.pkg.isEmpty() }
        }
        // The UI adapter must not silently make an imported native rule disappear.
        val represented = models.map { Triple(it.pkg, it.groupKey, it.nativeRuleIndex) }.toSet()
        for ((pkg, groups) in subscription.apps.map { it.id to it.groups } + listOf("" to subscription.globalGroups))
            for (group in groups) for (index in group.rules.indices)
                require(Triple(pkg, group.key, index) in represented) { "规则无法映射：$pkg/${group.key}/$index（检查选择器与动作）" }
        val entries = models.distinctBy { Triple(it.pkg, it.groupKey, it.nativeRuleIndex) }
        require(entries.map { it.pkg to it.id }.distinct().size == entries.size) { "本地规则身份重复" }
        return Loaded(root, subscription, models)
    }

    /** Legacy Rule conversion belongs only at the creation/import/migration boundary. */
    fun fromModels(models: List<Rule>, id: Long = LOCAL_ID, name: String = "用户本地规则"): JsonObject {
        for (entries in models.groupBy { it.pkg to it.id }.values) {
            require(entries.size == 1 || entries.all {
                it.nativeRuleJson != null && it.nativeRuleJson == entries.first().nativeRuleJson &&
                    it.nativeGroupJson == entries.first().nativeGroupJson
            }) { "本地规则 ID 冲突：${entries.first().id}" }
        }
        val unique = models.distinctBy { it.pkg to it.id }
        require(unique.all { (it.nativeRuleJson == null) == (it.nativeGroupJson == null) }) { "原生规则载荷不完整" }
        val converted = unique.filter { it.nativeRuleJson == null }
        val legacy = GkdSupplementRules.load(converted, userLocal = id == LOCAL_ID)
        require(legacy.suspendedIds.isEmpty()) { "无法等价转换：${legacy.suspendedIds.joinToString()}" }
        val legacyJson = parse(SubscriptionJson.toJson5String(legacy.subscription))
        val mapped = list(legacyJson["apps"]).flatMap { a ->
            val pkg = a.jsonObject.getValue("id").jsonPrimitive.content
            list(a.jsonObject["groups"]).flatMap { g ->
                val group = g.jsonObject
                val entries = legacy.models.getValue(pkg to group.getValue("key").jsonPrimitive.int)
                list(group["rules"]).mapIndexed { index, rule ->
                    (pkg to entries[index].id) to (JsonObject(group - "rules") to rule.jsonObject)
                }
            }
        }.toMap()
        fun groups(rules: List<Rule>): JsonArray {
            val definitions = rules.map { rule ->
                val pair = if (rule.nativeRuleJson != null && rule.nativeGroupJson != null)
                    parse(rule.nativeGroupJson) to parse(rule.nativeRuleJson)
                else mapped.getValue(rule.pkg to rule.id)
                Triple(rule, pair.first, withMetadata(pair.second, rule))
            }
            return JsonArray(definitions.groupBy { it.second.getValue("key") }.values.map { entries ->
                val first = entries.first().second
                require(entries.all { it.second == first }) { "同 key 分组定义冲突：${entries.first().first.pkg}" }
                JsonObject(first + ("rules" to JsonArray(entries.map { it.third })))
            })
        }
        val apps = unique.filter { it.pkg.isNotEmpty() }.groupBy { it.pkg }.map { (pkg, rules) ->
            buildJsonObject { put("id", pkg); put("groups", groups(rules)) }
        }
        return JsonObject(empty(id, name) + mapOf("apps" to JsonArray(apps),
            "globalGroups" to groups(unique.filter { it.pkg.isEmpty() }))).also { load(it) }
    }

    /** Native imports replace whole matching groups, never round-trip through the UI model. */
    fun merge(root: JsonObject, incoming: JsonObject): JsonObject {
        load(root); load(incoming)
        fun mergeGroups(old: List<JsonElement>, added: List<JsonElement>): JsonArray {
            val byKey = added.associate { it.jsonObject.getValue("key") to it.jsonObject }.toMutableMap()
            val merged = old.map { entry ->
                val group = entry.jsonObject
                val next = byKey.remove(group.getValue("key")) ?: return@map entry
                require(group["name"] == next["name"]) { "导入分组 key 冲突：${group["key"]}，请先调整原生分组 key" }
                next
            } + byKey.values
            return JsonArray(merged)
        }
        val apps = list(incoming["apps"]).associate { it.jsonObject.getValue("id") to it.jsonObject }.toMutableMap()
        val merged = list(root["apps"]).map { entry ->
            val app = entry.jsonObject
            val next = apps.remove(app.getValue("id")) ?: return@map entry
            JsonObject(app + next + ("groups" to mergeGroups(list(app["groups"]), list(next["groups"]))))
        } + apps.values
        val result = root.toMutableMap()
        for ((key, value) in incoming) {
            if (key in setOf("id", "name", "version", "apps", "globalGroups", "updateUrl", "checkUpdateUrl")) continue
            require(result[key] == null || result[key] == value) { "订阅字段冲突：$key，未写入" }
            result[key] = value
        }
        result["apps"] = JsonArray(merged)
        if (root["globalGroups"] != null || incoming["globalGroups"] != null)
            result["globalGroups"] = mergeGroups(list(root["globalGroups"]), list(incoming["globalGroups"]))
        return JsonObject(result).also { load(it) }
    }

    private fun withMetadata(raw: JsonObject, model: Rule) = JsonObject(raw + (META to JsonObject(
        (raw[META] as? JsonObject).orEmpty() + buildJsonObject {
            put("id", model.id); put("source", model.source.name); put("category", model.category.name)
            put("type", model.skipType); put("note", model.note); put("appName", model.appName)
        })))

    /** Only addressed entries change; untouched JSON, order and unknown fields survive. */
    fun replace(root: JsonObject, incoming: List<Rule>, remove: (Rule) -> Boolean): JsonObject {
        val loaded = load(root)
        val ids = loaded.models.filter(remove).mapTo(hashSetOf()) { it.pkg to it.id }
        if (ids.isEmpty() && incoming.isEmpty()) return root
        val additions = fromModels(incoming)
        fun updateGroups(pkg: String, oldGroups: List<JsonElement>, newGroups: List<JsonElement>): JsonArray {
            val pending = newGroups.associate { g -> g.jsonObject.getValue("key") to g.jsonObject }.toMutableMap()
            val result = oldGroups.mapNotNull { g ->
                val group = g.jsonObject
                val key = group.getValue("key")
                val added = pending.remove(key)
                require(added == null || JsonObject(group - "rules") == JsonObject(added - "rules")) { "导入分组 key 冲突：$pkg/$key" }
                val remaining = list(added?.get("rules")).toMutableList()
                var changed = false
                val rules = list(group["rules"]).mapIndexedNotNull { index, entry ->
                    val model = loaded.models.firstOrNull { it.pkg == pkg && it.groupKey == key.jsonPrimitive.int && it.nativeRuleIndex == index }
                    if (model == null || pkg to model.id !in ids) entry else {
                        changed = true
                        val replacement = remaining.indexOfFirst { ruleObject(it)[META]?.jsonObject?.get("id")?.jsonPrimitive?.content == model.id }
                        if (replacement < 0) null else remaining.removeAt(replacement)
                    }
                } + remaining
                if (!changed && added == null) group
                else if (rules.isEmpty()) null else JsonObject(group + ("rules" to JsonArray(rules)))
            } + pending.values
            return JsonArray(result)
        }
        val pendingApps = list(additions["apps"]).associate { a -> a.jsonObject.getValue("id") to a.jsonObject }.toMutableMap()
        val apps = list(root["apps"]).map { a ->
            val app = a.jsonObject
            val pkg = app.getValue("id")
            val added = pendingApps.remove(pkg)
            JsonObject(app + ("groups" to updateGroups(pkg.jsonPrimitive.content, list(app["groups"]), list(added?.get("groups")))))
        } + pendingApps.values
        val result = root.toMutableMap()
        if (root["apps"] != null || apps.isNotEmpty()) result["apps"] = JsonArray(apps)
        if (root["globalGroups"] != null || list(additions["globalGroups"]).isNotEmpty())
            result["globalGroups"] = updateGroups("", list(root["globalGroups"]), list(additions["globalGroups"]))
        val next = JsonObject(result)
        val validated = load(next)
        // Removing a bound prerequisite must not turn its successor into an unconditional action.
        val beforeApps = loaded.subscription.apps.associate { it.id to it.groups }
        for ((pkg, groups) in validated.subscription.apps.map { it.id to it.groups } + listOf("" to validated.subscription.globalGroups)) {
            val before = if (pkg.isEmpty()) loaded.subscription.globalGroups else beforeApps[pkg].orEmpty()
            for (group in groups) {
                val oldGroup = before.firstOrNull { it.key == group.key } ?: continue
                fun keys(all: List<RawSubscription.RawGroupProps>, own: RawSubscription.RawGroupProps): Set<Int> =
                    all.filter { it.key == own.key || it.key in own.scopeKeys.orEmpty() }
                        .flatMap { it.rules }.mapNotNull { it.key }.toSet()
                val previousKeys = keys(before, oldGroup)
                val currentKeys = keys(groups, group)
                val references = group.rules.flatMap { rule -> rule.preKeys.orEmpty() +
                    listOfNotNull(rule.actionMaximumKey ?: group.actionMaximumKey, rule.actionCdKey ?: group.actionCdKey) }
                require(references.none { it in previousKeys && it !in currentKeys }) {
                    "不能删除仍被前置或共享状态引用的规则：$pkg/${group.key}，请同时处理后继规则"
                }
            }
        }
        return next
    }
}
