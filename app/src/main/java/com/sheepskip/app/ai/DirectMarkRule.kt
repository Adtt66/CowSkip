package com.sheepskip.app.ai

import kotlinx.serialization.json.*

/** Local single-step generation. Screen coordinates are used to select evidence, never as actions. */
internal fun markedTargetAt(snapshot: AiSnapshot, x: Int, y: Int): AiSnapshotNode? = snapshot.nodes
    .filter { node ->
        val a = node.attr
        a["clickable"]?.jsonPrimitive?.booleanOrNull == true &&
            a["enabled"]?.jsonPrimitive?.booleanOrNull == true &&
            a["visibleToUser"]?.jsonPrimitive?.booleanOrNull == true &&
            x >= a.int("left") && x < a.int("right") && y >= a.int("top") && y < a.int("bottom")
    }.minByOrNull { (it.attr.int("right").toLong() - it.attr.int("left")) * (it.attr.int("bottom") - it.attr.int("top")) }

internal fun directMarkCandidate(snapshot: AiSnapshot, targetId: Int, scene: AiRecordingScene): String {
    snapshot.validate()
    require(snapshot.complete) { "页面读取不完整，请重新标记" }
    require(scene != AiRecordingScene.Unspecified) { "请选择广告场景" }
    val node = snapshot.nodes.single { it.id == targetId }
    val a = node.attr
    require(a["clickable"]?.jsonPrimitive?.booleanOrNull == true &&
        a["enabled"]?.jsonPrimitive?.booleanOrNull == true &&
        a["visibleToUser"]?.jsonPrimitive?.booleanOrNull == true) { "目标不是可用的可点击按钮" }
    val fields = listOf("id", "desc", "text", "name").mapNotNull { key ->
        a[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it.length <= 200 }?.let { key to it }
    }.toMap()
    require(fields["id"] != null || fields["desc"] != null ||
        (fields["text"] != null && snapshot.activityId != null)) { "按钮缺少稳定特征，已保留标记，请补充样本" }
    val duplicates = snapshot.nodes.count { other -> fields.all { (k, v) -> other.attr[k]?.jsonPrimitive?.contentOrNull == v } }
    require(duplicates == 1) { "页面有相同按钮，无法安全区分，请补充样本" }
    val selector = "[" + (fields.map { (k, v) -> "$k=${JsonPrimitive(v)}" } +
        listOf("clickable=true", "visibleToUser=true")).joinToString("][") + "]"
    val title = when (scene) {
        AiRecordingScene.Splash -> "开屏广告-手动标记"
        AiRecordingScene.Feed -> "信息流广告-手动标记"
        AiRecordingScene.Popup -> "弹窗广告-手动标记"
        else -> error("请选择场景")
    }
    return buildJsonObject {
        put("id", snapshot.appId)
        putJsonArray("groups") { add(buildJsonObject {
            put("key", 0); put("name", title); put("enable", false)
            put("actionMaximum", 1); put("resetMatch", "app"); put("actionCd", 1000)
            if (scene == AiRecordingScene.Splash) put("matchTime", 10000)
            snapshot.activityId?.let { putJsonArray("activityIds") { add(it) } }
            putJsonArray("rules") { add(buildJsonObject {
                put("key", 0); put("matches", selector); put("action", "clickNode")
            }) }
        }) }
    }.toString().also { candidate ->
        require(reviewAiCandidate(snapshot, setOf(targetId), candidate).single().let { it.selected && !it.incomplete }) {
            "本地规则未通过目标检查"
        }
    }
}

internal fun JsonObject.int(key: String): Int = this[key]?.jsonPrimitive?.intOrNull ?: 0

internal fun directMarkLabel(node: AiSnapshotNode): String = listOf("text", "desc", "vid", "name")
    .firstNotNullOfOrNull { node.attr[it]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank) }?.take(80) ?: "未命名控件"

internal fun prepareMarkedDraftDocument(recording: AiRecording, draftId: String, current: String): JsonObject {
    recording.validate()
    val root = com.sheepskip.app.engine.GkdRuleDocument.parse(current)
    if (markedDraftEnabled(current, recording.appId, draftId)) return root
    val variant = recording.variants.single { it.id == draftId }
    val sample = variant.samples.single()
    val step = sample.steps.single()
    require(sample.candidate.isNotBlank()) { "按钮特征尚不能生成可用规则，请补充录制" }
    val reviewed = AiRuleReview.prepare(step.snapshot, step.selectedIds, sample.candidate, current).prepareDocument(current)
    return JsonObject(reviewed + ("apps" to JsonArray(reviewed.getValue("apps").jsonArray.map { entry ->
        val app = entry.jsonObject
        if (app.getValue("id").jsonPrimitive.content != recording.appId) entry else {
            val groups = app.getValue("groups").jsonArray
            JsonObject(app + ("groups" to JsonArray(groups.mapIndexed { index, group ->
                if (index != groups.lastIndex) group else JsonObject(group.jsonObject + buildJsonObject {
                    val prefix = when (variant.scene) {
                        AiRecordingScene.Splash -> "开屏广告"
                        AiRecordingScene.Feed -> "信息流广告"
                        AiRecordingScene.Popup -> "弹窗广告"
                        else -> error("请选择广告场景")
                    }
                    put("name", "$prefix-${variant.name}")
                    putJsonObject("_sheepskip") { put("recordingDraftId", draftId) }
                })
            })))
        }
    }))).also { com.sheepskip.app.engine.GkdRuleDocument.load(it) }
}

internal fun markedDraftEnabled(text: String, appId: String, draftId: String): Boolean {
    val root = com.sheepskip.app.engine.GkdRuleDocument.parse(text)
    return root["apps"]?.jsonArray.orEmpty().any { entry ->
        val app = entry.jsonObject
        app["id"]?.jsonPrimitive?.content == appId && app["groups"]?.jsonArray.orEmpty().any {
            (it.jsonObject["_sheepskip"] as? JsonObject)?.get("recordingDraftId")?.jsonPrimitive?.content == draftId
        }
    }
}

internal object DirectMarkNavigation {
    val destination = kotlinx.coroutines.flow.MutableStateFlow<Pair<String, String>?>(null)
}

data class DirectMarkState(
    val appId: String = "",
    val goal: String = "",
    val scene: AiRecordingScene = AiRecordingScene.Splash,
    val active: Boolean = false,
    val message: String = "到目标页面直接标记按钮，无需配置 AI",
    val step: AiRecordingStep? = null,
    val candidate: String? = null,
    val draftId: String? = null,
)
