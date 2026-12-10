package com.sheepskip.app.ai

import android.util.AtomicFile
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Separate private storage: never handed to the active rule Store or its backups. No API key field. */
class AiAssistantStore(private val directory: File) {
    /** Recording consumers use the same private root without replacing legacy draft files. */
    fun recordings(): AiRecordingStore = AiRecordingStore(directory)

    fun markedDrafts(): List<AiRecording> = directory.listFiles().orEmpty()
        .map { it.name.removeSuffix(".bak") }
        .filter { it.startsWith("recording-") && it.endsWith(".json") }.distinct()
        .map { recordings().load(it.removePrefix("recording-").removeSuffix(".json")) }

    @Synchronized fun loadProvider(): AiProviderSettings = read("provider.json")?.let {
        Json.decodeFromString<AiProviderSettings>(it)
    } ?: AiProviderSettings()

    @Synchronized fun saveProvider(settings: AiProviderSettings) {
        settings.validate()
        write("provider.json", Json.encodeToString(AiProviderSettings.serializer(), settings))
    }

    @Synchronized fun saveDraft(snapshot: AiSnapshot, selected: Set<Int>, candidate: String) {
        reviewAiCandidate(snapshot, selected, candidate)
        write("draft.json", Json.encodeToString(AiAssistantDraft.serializer(), AiAssistantDraft(snapshot, selected, candidate)))
    }

    @Synchronized fun loadDraft(): AiAssistantDraft? = read("draft.json")?.let {
        Json.decodeFromString<AiAssistantDraft>(it).also { draft ->
            reviewAiCandidate(draft.snapshot, draft.selectedIds, draft.candidate)
        }
    }

    @Synchronized fun saveSnapshot(snapshot: AiSnapshot) {
        snapshot.validate()
        write("capture.json", Json.encodeToString(AiSnapshot.serializer(), snapshot))
    }

    @Synchronized fun loadSnapshot(): AiSnapshot? = read("capture.json")?.let(AiSnapshot::parse)

    private fun read(name: String): String? {
        val file = File(directory, name)
        if (!file.exists() && !File(directory, "$name.bak").exists()) return null
        return AtomicFile(file).openRead().use { it.readBytes().decodeToString() }
    }
    private fun write(name: String, text: String) {
        check(directory.isDirectory || directory.mkdirs())
        val file = AtomicFile(File(directory, name))
        val stream = file.startWrite()
        try {
            stream.write(text.encodeToByteArray()); file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream); throw e
        }
    }
}

@Serializable
data class AiAssistantDraft(val snapshot: AiSnapshot, val selectedIds: Set<Int>, val candidate: String)
