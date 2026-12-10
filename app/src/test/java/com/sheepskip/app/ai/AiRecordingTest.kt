package com.sheepskip.app.ai

import java.io.IOException
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AiRecordingTest {
    private class Files : AiRecordingFiles {
        val committed = mutableMapOf<String, String>()
        var failWrite = false
        var writes = 0
        override fun read(name: String) = committed[name]
        override fun write(name: String, text: String) {
            writes++
            if (failWrite) throw IOException("injected interrupted write")
            committed[name] = text
        }
    }
    private fun snapshot(pkg: String = "app.test") = AiSnapshot(pkg, nodes = listOf(
        AiSnapshotNode(0, -1, buildJsonObject { put("childCount", 1); put("index", 0); put("name", "FrameLayout") }),
        AiSnapshotNode(1, 0, buildJsonObject { put("childCount", 0); put("index", 0); put("name", "Button"); put("text", "跳过") }),
    ))
    private fun step(id: String = "s1") = AiRecordingStep(id, snapshot(), setOf(1),
        context = AiRecordingContext(3, 9, 10, 100), logRange = AiRecordingLogRange("run-1", 12, 21, sampledOut = 2, dropped = 1))
    private fun recording() = AiRecording("app.test").addVariant(AiRecordingVariant("v1", "开屏类型一", AiRecordingScene.Splash,
        goal = "跳过开屏广告", samples = listOf(AiRecordingSample("a1", listOf(step())))))
    private val candidate = """{"id":"app.test","groups":[{"key":0,"name":"开屏广告","rules":[{"matches":"[text=\"跳过\"]"}]}]}"""

    @Test fun addingVariantSampleAndStepHaveDifferentEffects() {
        val original = recording()
        val withSample = original.addSample("v1", AiRecordingSample("a2", listOf(step())))
        val withVariant = withSample.addVariant(AiRecordingVariant("v2", "类型二", AiRecordingScene.Splash))
        val next = withVariant.appendStep("v1", "a2", step("s2"))
        assertEquals(2, next.variants.size)
        assertEquals(listOf(1, 2), next.variants.first().samples.map { it.steps.size })
        assertEquals(1, original.variants.single().samples.size)
        assertEquals(1, original.variants.single().samples.single().steps.size)
    }

    @Test fun stepOrderingAndUndoInvalidateCandidateAndEvidence() {
        val three = recording().appendStep("v1", "a1", step("s2")).appendStep("v1", "a1", step("s3"))
        val sample = three.variants.single().samples.single().copy(candidate = candidate)
        val prepared = three.copy(variants = listOf(three.variants.single().copy(samples = listOf(sample))))
        val token = AiRecordingEvidenceToken.capture(prepared)
        val reordered = prepared.reorderSteps("v1", "a1", listOf("s3", "s1", "s2"))
        assertEquals(listOf("s3", "s1", "s2"), reordered.variants.single().samples.single().steps.map { it.id })
        assertEquals("", reordered.variants.single().samples.single().candidate)
        assertFalse(token.matches(reordered))
        assertEquals(listOf("s3", "s1"), reordered.undoLastStep("v1", "a1").variants.single().samples.single().steps.map { it.id })
        assertThrows(IllegalArgumentException::class.java) { three.reorderSteps("v1", "a1", listOf("s1", "s1", "s3")) }
        assertThrows(IllegalArgumentException::class.java) { three.appendStep("v1", "a1", step("s4")) }
    }

    @Test fun roundTripKeepsContextGapsAndAfterEvidence() {
        val sample = AiRecordingSample("a1", listOf(step().copy(afterSnapshot = snapshot().copy(complete = false))))
        val variant = recording().variants.single().copy(samples = listOf(sample))
        val source = recording().copy(variants = listOf(variant))
        val decoded = AiRecordingCodec.decode(AiRecordingCodec.encode(source))
        assertEquals(source, decoded)
        val evidence = decoded.variants.single().samples.single().steps.single()
        assertEquals(2L, evidence.logRange!!.sampledOut)
        assertEquals(1L, evidence.logRange.dropped)
        assertFalse(evidence.afterSnapshot!!.complete)
    }

    @Test fun wrongPackageMissingTargetAndDuplicateIdsRejectedBeforeWrite() {
        val files = Files(); val store = AiRecordingStore(files)
        val invalidSteps = listOf(step().copy(snapshot = snapshot("other.app")), step().copy(selectedIds = setOf(99)),
            step().copy(afterSnapshot = snapshot("other.app")))
        invalidSteps.forEach { bad ->
            val r = recording().copy(variants = listOf(recording().variants.single().copy(samples = listOf(AiRecordingSample("a1", listOf(bad))))))
            assertThrows(IllegalArgumentException::class.java) { store.save(r, 0) }
        }
        assertThrows(IllegalArgumentException::class.java) { recording().addSample("v1", AiRecordingSample("a1")) }
        assertThrows(IllegalArgumentException::class.java) { recording().addVariant(recording().variants.single()) }
        assertThrows(IllegalArgumentException::class.java) { recording().appendStep("v1", "a1", step()) }
        assertEquals(0, files.writes)
    }

    @Test fun staleStoreInstanceCannotOverwriteNewerRevision() {
        val files = Files(); val first = AiRecordingStore(files); val second = AiRecordingStore(files)
        val old = second.load("app.test")
        val saved = first.save(recording(), 0)
        assertEquals(1L, saved.revision)
        assertThrows(IllegalArgumentException::class.java) { second.save(old, old.revision) }
        assertEquals(saved, second.load("app.test"))
        val next = second.save(saved.addSample("v1", AiRecordingSample("a2")), saved.revision)
        assertEquals(2L, next.revision)
    }

    @Test fun failedWriteKeepsOldDocumentAndRetrySucceeds() {
        val files = Files(); val store = AiRecordingStore(files)
        val first = store.save(recording(), 0)
        val bytes = files.committed.toMap()
        val next = first.appendStep("v1", "a1", step("s2"))
        files.failWrite = true
        assertThrows(IOException::class.java) { store.save(next, first.revision) }
        assertEquals(bytes, files.committed)
        assertEquals(first, AiRecordingStore(files).load("app.test"))
        files.failWrite = false
        assertEquals(2, store.save(next, first.revision).variants.single().samples.single().steps.size)
    }

    @Test fun oldDraftMigratesOnceWithoutChangingLegacyOrActiveFiles() {
        val files = Files()
        val legacy = AiAssistantDraft(snapshot(), setOf(1), candidate)
        files.committed["draft.json"] = Json.encodeToString(AiAssistantDraft.serializer(), legacy)
        files.committed["capture.json"] = Json.encodeToString(AiSnapshot.serializer(), snapshot())
        files.committed["gkd_local.json"] = "active-rule-sentinel"
        val before = files.committed.toMap()
        val migrated = AiRecordingStore(files).load("app.test")
        val sample = migrated.variants.single().samples.single()
        assertEquals(candidate, sample.candidate)
        assertEquals(AiRecordingScene.Unspecified, migrated.variants.single().scene)
        assertNull(sample.steps.single().context)
        assertEquals(legacy.snapshot, sample.steps.single().snapshot)
        assertEquals(migrated, AiRecordingStore(files).load("app.test"))
        assertEquals(1, files.writes)
        before.forEach { (name, text) -> assertEquals(text, files.committed[name]) }
    }

    @Test fun legacyCaptureCanMigrateWithNoSelectedTarget() {
        val files = Files()
        files.committed["capture.json"] = Json.encodeToString(AiSnapshot.serializer(), snapshot().copy(complete = false))
        val loaded = AiRecordingStore(files).load("app.test")
        val s = loaded.variants.single().samples.single().steps.single()
        assertTrue(s.selectedIds.isEmpty())
        assertFalse(s.snapshot.complete)
        assertEquals(AiRecording("other.app"), AiRecordingStore(files).load("other.app"))
    }

    @Test fun failedMigrationRetriesAndMalformedLegacyIsNotOverwritten() {
        val files = Files()
        files.committed["capture.json"] = Json.encodeToString(AiSnapshot.serializer(), snapshot())
        val before = files.committed.toMap()
        files.failWrite = true
        assertThrows(IOException::class.java) { AiRecordingStore(files).load("app.test") }
        assertEquals(before, files.committed)
        files.failWrite = false
        assertEquals(1L, AiRecordingStore(files).load("app.test").revision)
        val malformed = Files().apply { committed["draft.json"] = "{bad-json" }
        assertThrows(IllegalArgumentException::class.java) { AiRecordingStore(malformed).load("app.test") }
        assertEquals("{bad-json", malformed.committed["draft.json"])
        assertEquals(0, malformed.writes)
    }

    @Test fun unsupportedAndCorruptDocumentsDoNotFallBackToOldDraft() {
        val files = Files()
        files.committed["recording-app.test.json"] = """{"appId":"app.test","schemaVersion":2}"""
        assertThrows(IllegalArgumentException::class.java) { AiRecordingStore(files).load("app.test") }
        files.committed["recording-app.test.json"] = AiRecordingCodec.encode(AiRecording("other.app"))
        assertThrows(IllegalArgumentException::class.java) { AiRecordingStore(files).load("app.test") }
        assertEquals(0, files.writes)
        assertThrows(IllegalArgumentException::class.java) { AiRecordingStore(files).load("../invalid") }
    }

    @Test fun tokenDetectsGoalSelectionContextAndLogGapChanges() {
        val source = recording(); val token = AiRecordingEvidenceToken.capture(source)
        assertTrue(token.matches(AiRecordingCodec.decode(AiRecordingCodec.encode(source))))
        val variant = source.variants.single(); val sample = variant.samples.single(); val s = sample.steps.single()
        val changes = listOf(s.copy(selectedIds = emptySet()), s.copy(context = s.context!!.copy(pageGeneration = 11)),
            s.copy(logRange = s.logRange!!.copy(dropped = 2)), s.copy(snapshot = s.snapshot.copy(complete = false)))
        changes.forEach { changed ->
            assertFalse(token.matches(source.copy(variants = listOf(variant.copy(samples = listOf(sample.copy(steps = listOf(changed))))))))
        }
        assertFalse(token.matches(source.copy(variants = listOf(variant.copy(goal = "新需求")))))
    }

    @Test fun callerMutableCollectionsCannotChangePersistedEvidence() {
        val files = Files(); val targets = mutableSetOf(1); val steps = mutableListOf(step().copy(selectedIds = targets))
        val input = recording().copy(variants = listOf(recording().variants.single().copy(samples = listOf(AiRecordingSample("a1", steps)))))
        val saved = AiRecordingStore(files).save(input, 0)
        targets.clear(); steps.clear()
        assertEquals(setOf(1), saved.variants.single().samples.single().steps.single().selectedIds)
        assertEquals(saved, AiRecordingStore(files).load("app.test"))
    }

    @Test fun concurrentSavesAcceptOnlyOneWriterForTheSameRevision() {
        val files = Files(); val first = AiRecordingStore(files); val second = AiRecordingStore(files)
        val start = java.util.concurrent.CountDownLatch(1)
        val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val attempts = listOf(first, second).map { store ->
                workers.submit<Boolean> { start.await(); runCatching { store.save(recording(), 0) }.isSuccess }
            }
            start.countDown()
            assertEquals(1, attempts.count { it.get(5, java.util.concurrent.TimeUnit.SECONDS) })
            assertEquals(1L, first.load("app.test").revision)
            assertEquals(1, files.writes)
        } finally { workers.shutdownNow() }
    }

    @Test fun unknownCredentialFieldAndInvalidBudgetsAreRejected() {
        val text = AiRecordingCodec.encode(recording())
        assertThrows(IllegalArgumentException::class.java) { AiRecordingCodec.decode(text.dropLast(1) + ",\"apiKey\":\"must-not-persist\"}") }
        assertThrows(IllegalArgumentException::class.java) { recording().copy(variants = List(33) { recording().variants.single().copy(id = "v$it") }).validate() }
        assertThrows(IllegalArgumentException::class.java) { recording().copy(revision = Long.MAX_VALUE).validate() }
        assertThrows(IllegalArgumentException::class.java) { recording().addSample("missing", AiRecordingSample("a2")) }
        assertThrows(IllegalArgumentException::class.java) { recording().appendStep("v1", "missing", step()) }
    }

    @Test fun invalidLogRangeAndForeignCandidateRejected() {
        val s = step().copy(logRange = AiRecordingLogRange("run-1", 20, 10))
        assertThrows(IllegalArgumentException::class.java) { recording().copy(variants = listOf(recording().variants.single().copy(samples = listOf(AiRecordingSample("a1", listOf(s)))))).validate() }
        assertThrows(IllegalArgumentException::class.java) { recording().addSample("v1", AiRecordingSample("a2", candidate = candidate.replace("app.test", "other.app"))) }
    }
}
