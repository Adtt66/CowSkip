package com.sheepskip.app.ai

import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Recording evidence only. Nothing in this document is registered with the running rule engine. */
@Serializable
data class AiRecording(
    val appId: String,
    val variants: List<AiRecordingVariant> = emptyList(),
    val revision: Long = 0,
    val schemaVersion: Int = 1,
) {
    fun validate() {
        require(schemaVersion == 1) { "不支持的录制版本" }
        require(appId.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) { "录制包名无效" }
        require(revision >= 0 && revision < Long.MAX_VALUE) { "录制修订号无效" }
        require(variants.size <= 32) { "广告类型超过32种" }
        uniqueIds(variants.map { it.id })
        variants.forEach { variant ->
            require(variant.name.isNotBlank() && variant.name.length <= 100)
            require(variant.goal.length <= 2000)
            require(variant.samples.size <= 32) { "每种类型最多保存32次录制" }
            uniqueIds(variant.samples.map { it.id })
            variant.samples.forEach { sample ->
                require(sample.steps.size <= 3) { "每次演示最多3步" }
                uniqueIds(sample.steps.map { it.id })
                require(sample.candidate.length <= 1_048_576)
                if (sample.candidate.isNotBlank()) admitAiCandidate(sample.candidate, appId)
                sample.steps.forEach { step ->
                    require(step.note.length <= 2000)
                    step.snapshot.validate()
                    require(step.snapshot.appId == appId) { "录制步骤不属于当前应用" }
                    step.afterSnapshot?.let {
                        it.validate()
                        require(it.appId == appId) { "操作后证据不属于当前应用" }
                    }
                    require(step.selectedIds.all { id -> step.snapshot.nodes.any { it.id == id } }) { "标记目标不存在" }
                    step.context?.let {
                        require(it.connectionId >= 0 && it.windowId >= 0 && it.pageGeneration >= 0 && it.capturedAtElapsedMs >= 0)
                    }
                    step.logRange?.let {
                        require(it.runId.matches(Regex("[A-Za-z0-9_-]{1,64}")))
                        require(it.firstSeq >= 0 && it.lastSeq >= it.firstSeq)
                        require(it.sampledOut >= 0 && it.dropped >= 0)
                    }
                }
            }
        }
    }

    fun addVariant(variant: AiRecordingVariant): AiRecording =
        copy(variants = variants + variant).checked()

    fun addSample(variantId: String, sample: AiRecordingSample): AiRecording = changeVariant(variantId) {
        it.copy(samples = it.samples + sample)
    }

    fun appendStep(variantId: String, sampleId: String, step: AiRecordingStep): AiRecording =
        changeSample(variantId, sampleId) { it.copy(steps = it.steps + step, candidate = "") }

    fun undoLastStep(variantId: String, sampleId: String): AiRecording = changeSample(variantId, sampleId) {
        require(it.steps.isNotEmpty()) { "没有可撤销的步骤" }
        it.copy(steps = it.steps.dropLast(1), candidate = "")
    }

    fun reorderSteps(variantId: String, sampleId: String, ids: List<String>): AiRecording =
        changeSample(variantId, sampleId) { sample ->
            require(ids.size == sample.steps.size && ids.toSet().size == ids.size && ids.toSet() == sample.steps.map { it.id }.toSet()) { "步骤排序必须包含全部原步骤" }
            val byId = sample.steps.associateBy { it.id }
            sample.copy(steps = ids.map { byId.getValue(it) }, candidate = "")
        }

    private fun changeVariant(id: String, change: (AiRecordingVariant) -> AiRecordingVariant): AiRecording {
        require(variants.any { it.id == id }) { "广告类型不存在" }
        return copy(variants = variants.map { if (it.id == id) change(it) else it }).checked()
    }

    private fun changeSample(variantId: String, sampleId: String, change: (AiRecordingSample) -> AiRecordingSample): AiRecording =
        changeVariant(variantId) { variant ->
            require(variant.samples.any { it.id == sampleId }) { "录制样本不存在" }
            variant.copy(samples = variant.samples.map { if (it.id == sampleId) change(it) else it })
        }

    private fun checked() = apply { validate() }
}

@Serializable
enum class AiRecordingScene { Unspecified, Splash, Feed, Popup }

@Serializable
data class AiRecordingVariant(
    val id: String,
    val name: String,
    val scene: AiRecordingScene,
    val goal: String = "",
    val samples: List<AiRecordingSample> = emptyList(),
)

@Serializable
data class AiRecordingSample(
    val id: String,
    val steps: List<AiRecordingStep> = emptyList(),
    val candidate: String = "",
)

@Serializable
data class AiRecordingStep(
    val id: String,
    val snapshot: AiSnapshot,
    val selectedIds: Set<Int>,
    val note: String = "",
    val context: AiRecordingContext? = null,
    val logRange: AiRecordingLogRange? = null,
    val afterSnapshot: AiSnapshot? = null,
)

/** Null on imported legacy data: do not invent a live window identity for an old capture. */
@Serializable
data class AiRecordingContext(
    val connectionId: Long,
    val windowId: Int,
    val pageGeneration: Long,
    val capturedAtElapsedMs: Long,
)

/** References existing bounded logs; gaps remain explicit rather than being interpreted as no events. */
@Serializable
data class AiRecordingLogRange(
    val runId: String,
    val firstSeq: Long,
    val lastSeq: Long,
    val sampledOut: Long = 0,
    val dropped: Long = 0,
)

private fun uniqueIds(ids: List<String>) {
    require(ids.all { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) } && ids.distinct().size == ids.size) { "录制标识无效或重复" }
}

internal object AiRecordingCodec {
    const val MAX_BYTES = 16 * 1024 * 1024
    fun encode(recording: AiRecording): String {
        recording.validate()
        return Json.encodeToString(AiRecording.serializer(), recording).also {
            require(it.encodeToByteArray().size <= MAX_BYTES) { "单应用录制材料超过16MiB" }
        }
    }
    fun decode(text: String): AiRecording {
        require(text.encodeToByteArray().size <= MAX_BYTES) { "单应用录制材料超过16MiB" }
        return Json.decodeFromString<AiRecording>(text).also { it.validate() }
    }
}

/** Invalidates later review when any evidence changes, including selection, order and log gaps. */
class AiRecordingEvidenceToken private constructor(private val digest: List<Byte>) {
    fun matches(recording: AiRecording): Boolean = digest == hash(recording)
    companion object {
        fun capture(recording: AiRecording) = AiRecordingEvidenceToken(hash(recording))
        private fun hash(recording: AiRecording): List<Byte> = MessageDigest.getInstance("SHA-256")
            .digest(AiRecordingCodec.encode(recording).encodeToByteArray()).toList()
    }
}
