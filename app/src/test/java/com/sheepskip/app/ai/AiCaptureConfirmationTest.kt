package com.sheepskip.app.ai

import com.sheepskip.app.engine.GkdRuleDocument
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AiCaptureConfirmationTest {
    private class Node(val label: String, val children: List<Node?> = emptyList(), override val sensitive: Boolean = false) : AiCaptureNode {
        var released = 0
        override val childCount get() = children.size
        override fun attributes(index: Int, depth: Int) = buildJsonObject { put("name", "Button"); put("text", label) }
        override fun child(index: Int) = children[index]
        override fun release() { released++ }
    }
    private val candidate = """{"id":"app.test","groups":[{"key":0,"name":"开屏广告","enable":false,"scopeKeys":[0],"customGroup":42,"rules":[{"key":1,"matches":"[text=\"跳过\"]","customRule":7}]}]}"""
    private fun snapshot() = captureAiNodes("app.test", "app.test.Main", Node("root", listOf(Node("跳过"))), { true })
    private fun baseline() = GkdRuleDocument.parse("""{id:-2,name:'local',version:1,customRoot:42,apps:[{id:'app.test',enable:false,customApp:99,groups:[{key:0,name:'old',enable:false,rules:[{matches:'[text="old"]'}]}]}]}""").toString()

    @Test fun captureKeepsOriginalIndicesAndReleasesEveryHandle() {
        val child = Node("跳过")
        val root = Node("root", listOf(null, child))
        val result = captureAiNodes("app.test", null, root, { true })
        assertFalse(result.complete)
        assertEquals(1, result.nodes[1].attr.getValue("index").jsonPrimitive.int)
        assertEquals(2, result.nodes[0].attr.getValue("childCount").jsonPrimitive.int)
        assertEquals(1, root.released); assertEquals(1, child.released)
        assertTrue(reviewAiCandidate(result, setOf(1), candidate).single().incomplete)
    }

    @Test fun passwordOrEditableMarkerAbortsWithoutReturningPartialData() {
        val child = Node("secret", sensitive = true)
        val root = Node("root", listOf(child))
        assertThrows(IllegalArgumentException::class.java) { captureAiNodes("app.test", null, root, { true }) }
        assertEquals(1, root.released); assertEquals(1, child.released)
    }

    @Test fun cancellationAndDeadlineReleaseRoot() {
        val cancelled = Node("root")
        assertThrows(IllegalStateException::class.java) { captureAiNodes("app.test", null, cancelled, { false }) }
        assertEquals(1, cancelled.released)
        var now = 0L
        val timeout = Node("root")
        assertThrows(IllegalStateException::class.java) {
            captureAiNodes("app.test", null, timeout, { true }, { now.also { now += 3_000_000_000L } })
        }
        assertEquals(1, timeout.released)
    }

    @Test fun nodeBudgetTruncationIsVisibleAndAllAcquiredNodesAreReleased() {
        val children = List(650) { Node("$it") }
        val root = Node("root", children)
        val result = captureAiNodes("app.test", null, root, { true })
        assertEquals(600, result.nodes.size); assertFalse(result.complete)
        assertEquals(599, children.sumOf { it.released })
        assertEquals(1, root.released)
    }

    @Test fun confirmationAppendsEnabledNativeGroupsAndKeepsExistingAppPause() {
        val before = baseline()
        val review = AiRuleReview.prepare(snapshot(), setOf(1), candidate, before)
        assertTrue(review.canImport)
        val next = review.prepareDocument(before)
        val old = GkdRuleDocument.parse(before)
        val app = next.getValue("apps").jsonArray.single().jsonObject
        val oldApp = old.getValue("apps").jsonArray.single().jsonObject
        assertEquals(oldApp["enable"], app["enable"])
        assertEquals(oldApp["customApp"], app["customApp"])
        assertEquals(old["customRoot"], next["customRoot"])
        val groups = app.getValue("groups").jsonArray
        assertEquals(oldApp.getValue("groups").jsonArray.single(), groups.first())
        val added = groups.last().jsonObject
        assertEquals(JsonPrimitive(true), added["enable"])
        val key = added.getValue("key").jsonPrimitive.int
        assertNotEquals(0, key)
        assertEquals(key, added.getValue("scopeKeys").jsonArray.single().jsonPrimitive.int)
        assertTrue(added.getValue("name").jsonPrimitive.content.startsWith("开屏广告"))
        assertEquals(JsonPrimitive(42), added["customGroup"])
        assertEquals(JsonPrimitive(7), added.getValue("rules").jsonArray.single().jsonObject["customRule"])
        GkdRuleDocument.load(next)
    }

    @Test fun changedDocumentAndRepeatedConfirmationAreRejected() {
        val before = baseline()
        val review = AiRuleReview.prepare(snapshot(), setOf(1), candidate, before)
        val next = review.prepareDocument(before).toString()
        assertThrows(IllegalArgumentException::class.java) { review.prepareDocument(next) }
    }

    @Test fun missingTreeOrOutsideSelectionCannotBeConfirmed() {
        val full = snapshot()
        for ((tree, ids) in listOf(full.copy(complete = false) to setOf(1), full to setOf(0))) {
            val review = AiRuleReview.prepare(tree, ids, candidate, baseline())
            assertFalse(review.canImport)
            assertThrows(IllegalArgumentException::class.java) { review.prepareDocument(baseline()) }
        }
    }

    @Test fun selectedSetAndSnapshotMapsAreFrozenByReview() {
        val selected = hashSetOf(1)
        val tree = snapshot()
        val review = AiRuleReview.prepare(tree, selected, candidate, baseline())
        selected.clear()
        assertTrue(review.canImport)
        assertEquals(setOf(1), review.selectedIds)
        assertEquals(2, GkdRuleDocument.load(review.prepareDocument(baseline())).subscription.apps.single().groups.size)
    }

    @Test fun modelSourceMetadataCannotChooseLocalIdentity() {
        val forged = candidate.replace("\"customRule\":7", "\"customRule\":7,\"_sheepskip\":{\"source\":\"LEARNED\",\"id\":\"old\"}")
        val next = AiRuleReview.prepare(snapshot(), setOf(1), forged, baseline()).prepareDocument(baseline())
        assertFalse(next.getValue("apps").jsonArray.single().jsonObject.getValue("groups").jsonArray.last()
            .jsonObject.getValue("rules").jsonArray.single().jsonObject.containsKey("_sheepskip"))
    }
}
