package com.sheepskip.app.ai

import com.sheepskip.app.engine.GkdRuleDocument
import kotlinx.serialization.json.*

/** Exact immutable inputs are rechecked inside Store's existing local-rule lock. */
class AiRuleReview private constructor(
    private val snapshotText: String,
    private val selection: Set<Int>,
    val candidate: String,
    val baseline: String,
    private val checkedEvidence: List<AiRuleEvidence>,
    val appId: String,
) {
    val selectedIds: Set<Int> get() = selection.toSet()
    val evidence: List<AiRuleEvidence> get() = checkedEvidence.toList()
    val canImport: Boolean get() = checkedEvidence.isNotEmpty() && checkedEvidence.all {
        it.target != null && it.selected && !it.incomplete
    }

    fun prepareDocument(current: String): JsonObject {
        require(current == baseline) { "本地规则已变化，请重新审阅" }
        require(canImport) { "每条规则必须在完整原树命中所选目标" }
        val snapshot = AiSnapshot.parse(snapshotText)
        require(reviewAiCandidate(snapshot, selectedIds, candidate) == evidence) { "审阅结果已失效" }
        val root = GkdRuleDocument.parse(current)
        GkdRuleDocument.load(root)
        val raw = aiCandidateAppObject(candidate)
        admitAiCandidate(candidate, appId)
        fun entries(value: JsonElement?): List<JsonElement> = when (value) {
            null, JsonNull -> emptyList()
            is JsonArray -> value.toList()
            else -> listOf(value)
        }
        val apps = entries(root["apps"])
        val old = apps.firstOrNull { it.jsonObject["id"]?.jsonPrimitive?.content == appId }?.jsonObject
        val oldGroups = entries(old?.get("groups"))
        val incoming = raw.getValue("groups").jsonArray
        val used = oldGroups.map { it.jsonObject.getValue("key").jsonPrimitive.int }.toMutableSet()
        val reserved = (used + incoming.map { it.jsonObject.getValue("key").jsonPrimitive.int }).toMutableSet()
        val assigned = linkedMapOf<Int, Int>()
        var next = 0
        incoming.forEach { entry ->
            val key = entry.jsonObject.getValue("key").jsonPrimitive.int
            assigned[key] = if (key !in used) key else {
                while (next in reserved && next < Int.MAX_VALUE) next++
                require(next !in reserved) { "分组key已耗尽" }
                next.also { reserved.add(it) }
            }
        }
        val names = oldGroups.map { it.jsonObject.getValue("name").jsonPrimitive.content }.toMutableSet()
        val added = incoming.map { entry ->
            val group = entry.jsonObject
            val key = assigned.getValue(group.getValue("key").jsonPrimitive.int)
            val original = group.getValue("name").jsonPrimitive.content
            var name = "$original · AI-$key"
            while (name in names) name += " · 新"
            names.add(name)
            JsonObject(group + buildJsonObject {
                put("key", key); put("name", name); put("enable", true)
                group["scopeKeys"]?.takeIf { it != JsonNull }?.let { scope ->
                    put("scopeKeys", JsonArray(entries(scope).map { JsonPrimitive(assigned.getValue(it.jsonPrimitive.int)) }))
                }
                put("rules", JsonArray(group.getValue("rules").jsonArray.map { rule ->
                    // Only the product writes source/identity metadata, never model-generated values.
                    JsonObject(rule.jsonObject - "_sheepskip")
                }))
            })
        }
        val app = JsonObject((old ?: JsonObject(raw - setOf("groups", "enable"))) + mapOf(
            "id" to JsonPrimitive(appId), "groups" to JsonArray(oldGroups + added)))
        val nextApps = if (old == null) apps + app else apps.map {
            if (it.jsonObject["id"]?.jsonPrimitive?.content == appId) app else it
        }
        return JsonObject(root + ("apps" to JsonArray(nextApps))).also { GkdRuleDocument.load(it) }
    }

    companion object {
        fun prepare(snapshot: AiSnapshot, selected: Set<Int>, candidate: String, baseline: String): AiRuleReview {
            val text = Json.encodeToString(AiSnapshot.serializer(), snapshot)
            val frozen = AiSnapshot.parse(text)
            GkdRuleDocument.load(GkdRuleDocument.parse(baseline))
            return AiRuleReview(text, selected.toSet(), candidate, baseline,
                reviewAiCandidate(frozen, selected, candidate).toList(), frozen.appId)
        }
    }
}

internal fun aiCandidateAppObject(text: String): JsonObject {
    val content = text.trim()
    val source = if (content.startsWith("```")) {
        require(content.indexOf('\n') >= 0 && content.endsWith("```"))
        content.substring(content.indexOf('\n') + 1, content.length - 3).trim()
    } else content
    val root = Json.parseToJsonElement(source).jsonObject
    return if (root.containsKey("apps")) root.getValue("apps").jsonArray.single().jsonObject else root
}
