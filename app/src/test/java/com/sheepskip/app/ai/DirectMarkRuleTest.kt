package com.sheepskip.app.ai

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class DirectMarkRuleTest {
    private fun button(id: Int, label: String = "跳过", x: Int = 100, resource: String = "app.test:id/skip") = AiSnapshotNode(id, 0, buildJsonObject {
        put("index", id - 1); put("childCount", 0); put("name", "android.widget.Button")
        put("id", resource); put("text", label); put("clickable", true); put("enabled", true); put("visibleToUser", true)
        put("left", x); put("right", x + 80); put("top", 100); put("bottom", 150)
    })
    private fun snapshot(vararg targets: AiSnapshotNode) = AiSnapshot("app.test", "app.test.Main", listOf(
        AiSnapshotNode(0, -1, buildJsonObject { put("index", 0); put("childCount", targets.size); put("name", "android.widget.FrameLayout") })
    ) + targets)

    @Test fun targetSelectionUsesBoundsButGeneratedRuleDoesNot() {
        val tree = snapshot(button(1))
        assertEquals(1, markedTargetAt(tree, 110, 110)?.id)
        assertNull(markedTargetAt(tree, 180, 110))
        val candidate = directMarkCandidate(tree, 1, AiRecordingScene.Splash)
        val rule = admitAiCandidate(candidate, tree.appId).groups.single().rules.single()
        assertEquals("clickNode", rule.action)
        assertFalse(candidate.contains("left")); assertFalse(candidate.contains("position"))
        val moved = snapshot(button(1, x = 400))
        assertTrue(reviewAiCandidate(moved, setOf(1), candidate).single().selected)
    }

    @Test fun identicalBusinessButtonIsRejectedInsteadOfChoosingFirst() {
        assertThrows(IllegalArgumentException::class.java) {
            directMarkCandidate(snapshot(button(1), button(2)), 1, AiRecordingScene.Feed)
        }
    }

    @Test fun differentIdWithSameTextIsNotSelected() {
        val tree = snapshot(button(1), button(2, resource = "app.test:id/order"))
        val candidate = directMarkCandidate(tree, 1, AiRecordingScene.Popup)
        assertEquals(1, reviewAiCandidate(tree, setOf(1), candidate).single().target)
        val business = snapshot(button(1, resource = "app.test:id/order"))
        assertNull(reviewAiCandidate(business, setOf(1), candidate).single().target)
    }

    @Test fun incompleteAndDisabledTargetRejected() {
        val tree = snapshot(button(1))
        assertThrows(IllegalArgumentException::class.java) { directMarkCandidate(tree.copy(complete = false), 1, AiRecordingScene.Splash) }
        val disabled = button(1).let { it.copy(attr = JsonObject(it.attr + ("enabled" to JsonPrimitive(false)))) }
        assertNull(markedTargetAt(snapshot(disabled), 110, 110))
        assertThrows(IllegalArgumentException::class.java) { directMarkCandidate(snapshot(disabled), 1, AiRecordingScene.Splash) }
    }

    @Test fun textOnlyRequiresKnownActivityAndUsableIdentity() {
        val textOnly = button(1).let { it.copy(attr = JsonObject(it.attr - "id")) }
        assertThrows(IllegalArgumentException::class.java) { directMarkCandidate(snapshot(textOnly).copy(activityId = null), 1, AiRecordingScene.Popup) }
        assertTrue(directMarkCandidate(snapshot(textOnly), 1, AiRecordingScene.Popup).contains("activityIds"))
        val blank = textOnly.copy(attr = JsonObject(textOnly.attr - "text"))
        assertThrows(IllegalArgumentException::class.java) { directMarkCandidate(snapshot(blank), 1, AiRecordingScene.Popup) }
    }

    @Test fun markedDraftAutoSaveIsSeparateFromEnableAndRepeatedEnableIsIdempotent() {
        val files = object : AiRecordingFiles {
            val data = mutableMapOf<String, String>()
            override fun read(name: String) = data[name]
            override fun write(name: String, text: String) { data[name] = text }
        }
        val store = AiRecordingStore(files)
        val tree = snapshot(button(1))
        val step = AiRecordingStep("marked1", tree, setOf(1))
        val candidate = directMarkCandidate(tree, 1, AiRecordingScene.Splash)
        val recording = store.saveMarkedStep(step, AiRecordingScene.Splash, "关闭启动广告", candidate)
        assertEquals(recording, store.saveMarkedStep(step, AiRecordingScene.Splash, "关闭启动广告", candidate))
        val edited = store.updateMarkedDraft("app.test", "marked1", "自定名称", "关闭弹窗", AiRecordingScene.Popup)
        assertEquals("自定名称", AiRecordingStore(files).load("app.test").variants.single().name)
        assertFalse(admitAiCandidate(edited.variants.single().samples.single().candidate, "app.test").groups.single().enable!!)
        val baseline = """{"id":-2,"name":"local","version":1,"apps":[]}"""
        assertFalse(markedDraftEnabled(baseline, "app.test", "marked1"))
        val enabled = prepareMarkedDraftDocument(edited, "marked1", baseline)
        assertTrue(markedDraftEnabled(enabled.toString(), "app.test", "marked1"))
        assertEquals(enabled, prepareMarkedDraftDocument(edited, "marked1", enabled.toString()))
        val group = enabled.getValue("apps").jsonArray.single().jsonObject.getValue("groups").jsonArray.single().jsonObject
        assertEquals("弹窗广告-自定名称", group.getValue("name").jsonPrimitive.content)
        assertTrue(group.getValue("enable").jsonPrimitive.boolean)
    }

    @Test fun ambiguousMarkedDraftStillPersistsButCannotEnable() {
        val files = object : AiRecordingFiles {
            val data = mutableMapOf<String, String>()
            override fun read(name: String) = data[name]
            override fun write(name: String, text: String) { data[name] = text }
        }
        val store = AiRecordingStore(files)
        val tree = snapshot(button(1), button(2))
        val saved = store.saveMarkedStep(AiRecordingStep("ambiguous", tree, setOf(1)), AiRecordingScene.Splash, "", "")
        assertEquals("ambiguous", store.load("app.test").variants.single().id)
        assertThrows(IllegalArgumentException::class.java) {
            prepareMarkedDraftDocument(saved, "ambiguous", """{"id":-2,"name":"local","version":1,"apps":[]}""")
        }
    }

    @Test fun sceneNamesMapToNativeCategoriesAndOneActionBudget() {
        AiRecordingScene.entries.filter { it != AiRecordingScene.Unspecified }.forEach { scene ->
            val app = admitAiCandidate(directMarkCandidate(snapshot(button(1)), 1, scene), "app.test")
            assertEquals(1, app.groups.single().actionMaximum)
            assertEquals("app", app.groups.single().resetMatch)
        }
    }
}
