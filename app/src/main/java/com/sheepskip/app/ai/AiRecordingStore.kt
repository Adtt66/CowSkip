package com.sheepskip.app.ai

import android.util.AtomicFile
import java.io.File
import kotlinx.serialization.json.Json

/** Small boundary for deterministic interrupted-write tests; production uses Android AtomicFile. */
internal interface AiRecordingFiles {
    fun read(name: String): String?
    fun write(name: String, text: String)
}

private class AndroidAiRecordingFiles(private val directory: File) : AiRecordingFiles {
    override fun read(name: String): String? {
        val file = File(directory, name)
        if (!file.exists() && !File(directory, "$name.bak").exists()) return null
        return AtomicFile(file).openRead().use { stream ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                require(out.size().toLong() + count <= AiRecordingCodec.MAX_BYTES) { "录制文件超过16MiB" }
                out.write(buffer, 0, count)
            }
            out.toByteArray().decodeToString(throwOnInvalidSequence = true)
        }
    }

    override fun write(name: String, text: String) {
        check(directory.isDirectory || directory.mkdirs()) { "无法创建录制目录" }
        val file = AtomicFile(File(directory, name))
        val stream = file.startWrite()
        try {
            stream.write(text.encodeToByteArray())
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }
}

/** Per-app recording documents, separate from both legacy drafts and active GKD rules. */
class AiRecordingStore internal constructor(private val files: AiRecordingFiles) {
    constructor(directory: File) : this(AndroidAiRecordingFiles(directory))

    companion object {
        // A second page/store instance must not overwrite a newer recording from the same process.
        private val lock = Any()
        private fun fileName(appId: String): String {
            AiRecording(appId).validate()
            return "recording-$appId.json"
        }
    }

    fun load(appId: String): AiRecording = synchronized(lock) {
        loadLocked(appId)
    }

    /** expectedRevision is from load(), not a revision guessed by a page holding old state. */
    fun save(recording: AiRecording, expectedRevision: Long): AiRecording = synchronized(lock) {
        recording.validate()
        val current = loadLocked(recording.appId)
        require(expectedRevision == current.revision && recording.revision == expectedRevision) { "录制材料已变化，请重新读取" }
        val next = recording.copy(revision = current.revision + 1)
        val text = AiRecordingCodec.encode(next)
        files.write(fileName(recording.appId), text)
        // Return a detached copy: caller-owned mutable lists/sets cannot change the saved review input.
        AiRecordingCodec.decode(text)
    }

    /** Called before leaving the overlay; a repeated callback never appends the same draft twice. */
    fun saveMarkedStep(step: AiRecordingStep, scene: AiRecordingScene, goal: String, candidate: String): AiRecording = synchronized(lock) {
        val current = loadLocked(step.snapshot.appId)
        current.variants.firstOrNull { it.id == step.id }?.let {
            require(it.samples.single().steps.single() == step) { "同一录制标识的证据已变化" }
            return@synchronized current
        }
        val variant = AiRecordingVariant(step.id, "手动标记", scene, goal,
            listOf(AiRecordingSample(step.id, listOf(step), candidate)))
        save(current.addVariant(variant), current.revision)
    }

    fun updateMarkedDraft(appId: String, variantId: String, name: String, goal: String, scene: AiRecordingScene): AiRecording = synchronized(lock) {
        val current = loadLocked(appId)
        val variant = current.variants.single { it.id == variantId }
        require(variant.samples.size == 1 && variant.samples.single().steps.size == 1) { "请使用对应的多步编辑入口" }
        val sample = variant.samples.single()
        val step = sample.steps.single()
        val candidate = runCatching { directMarkCandidate(step.snapshot, step.selectedIds.single(), scene) }.getOrDefault("")
        val updated = variant.copy(name = name, goal = goal, scene = scene,
            samples = listOf(sample.copy(candidate = candidate)))
        if (updated == variant) current else save(current.copy(variants = current.variants.map {
            if (it.id == variantId) updated else it
        }), current.revision)
    }

    private fun loadLocked(appId: String): AiRecording {
        val name = fileName(appId)
        files.read(name)?.let { text ->
            return AiRecordingCodec.decode(text).also { require(it.appId == appId) { "录制文件包名不一致" } }
        }
        // Deterministic, additive migration. Never delete/overwrite the legacy draft or capture.
        val draft = files.read("draft.json")?.let { Json.decodeFromString<AiAssistantDraft>(it) }
        val legacy = when {
            draft?.snapshot?.appId == appId -> {
                reviewAiCandidate(draft.snapshot, draft.selectedIds, draft.candidate)
                AiRecordingSample("legacy-sample", listOf(AiRecordingStep("legacy-step", draft.snapshot, draft.selectedIds)), draft.candidate)
            }
            else -> files.read("capture.json")?.let(AiSnapshot::parse)?.takeIf { it.appId == appId }?.let {
                AiRecordingSample("legacy-sample", listOf(AiRecordingStep("legacy-step", it, emptySet())))
            }
        } ?: return AiRecording(appId)
        val migrated = AiRecording(appId, listOf(AiRecordingVariant("legacy-variant", "历史录制", AiRecordingScene.Unspecified, samples = listOf(legacy))), revision = 1)
        val text = AiRecordingCodec.encode(migrated)
        files.write(name, text)
        return AiRecordingCodec.decode(text)
    }
}
