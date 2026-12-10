package com.sheepskip.app.engine

import java.io.File
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class GkdRuleDocumentTest {
    private fun doc(groups: String, extra: String = "") = GkdRuleDocument.parse("""{
        id:-2,name:'local',version:1,$extra apps:[{id:'app.test',name:'App',customApp:{keep:true},groups:[$groups]}]
    }""")
    private val group = """{key:7,name:'分段广告-test',customGroup:[1,2],actionMaximum:0,actionCd:0,rules:[
        {key:0,anyMatches:['[text="a"]','[text="b"]'],order:-2,matchTime:0,customRule:{v:42}},
        {key:1,preKeys:[0],matches:['[text="context"]','[text="target"]'],action:'clickCenter',
         position:{left:'width / 2',top:'height / 2'},actionDelay:800},
        {key:2,matches:'[text="swipe"]',action:'swipe',swipeArg:{start:{x:'screenWidth / 2',y:'screenHeight / 2'},end:{x:'0',y:'screenHeight / 2'},duration:300}}
    ]}"""

    @Test fun nativeAnyMatchesKeepsOneLogicalIdentityAndEveryField() {
        val root = doc(group)
        val loaded = GkdRuleDocument.load(root)
        assertEquals(4, loaded.models.size) // UI alternatives, not executable identities
        assertEquals(3, loaded.models.map { it.id }.distinct().size)
        val roundTrip = GkdRuleDocument.fromModels(loaded.models)
        val rules = roundTrip["apps"]!!.jsonArray.single().jsonObject["groups"]!!.jsonArray.single().jsonObject["rules"]!!.jsonArray
        assertEquals(3, rules.size)
        assertEquals(2, rules[0].jsonObject["anyMatches"]!!.jsonArray.size)
        assertEquals(JsonPrimitive(42), rules[0].jsonObject["customRule"]!!.jsonObject["v"])
        val native = GkdRuleDocument.load(roundTrip).subscription.apps.single().groups.single()
        assertEquals(0, native.actionMaximum)
        assertEquals(0L, native.actionCd)
        assertEquals(0L, native.rules[0].matchTime)
        assertEquals(listOf(0), native.rules[1].preKeys)
        assertNotNull(native.rules[1].position)
        assertNotNull(native.rules[2].swipeArg)
    }

    @Test fun noOpAndUnrelatedInsertPreserveOriginalJsonAndMetadata() {
        val root = doc(group, "customRoot:{keep:[1,2]},")
        assertEquals(root, GkdRuleDocument.replace(root, emptyList()) { false })
        val incoming = Rule("new", RuleSource.USER, RuleCategory.POPUP, "app.other", "[text=\"new\"]")
        val next = GkdRuleDocument.replace(root, listOf(incoming)) { false }
        assertEquals(root["apps"]!!.jsonArray.single(), next["apps"]!!.jsonArray.first())
        assertEquals(root["customRoot"], next["customRoot"])
    }

    @Test fun keylessNamelessRulesMustNotCollapseIntoOne() {
        val loaded = GkdRuleDocument.load(doc("""{key:0,name:'popup',rules:['[text="a"]','[text="b"]']}"""))
        val next = GkdRuleDocument.fromModels(loaded.models)
        assertEquals(2, GkdRuleDocument.load(next).subscription.apps.single().groups.single().rules.size)
    }

    @Test fun shorthandGroupAndRulesUseNativeFlexibleListSemantics() {
        val root = GkdRuleDocument.parse("""{id:-2,name:'local',version:1,apps:[{id:'app.test',groups:{key:0,name:'popup',rules:'[text="a"]'}}]}""")
        assertEquals(1, GkdRuleDocument.load(root).models.size)
        assertEquals(root, GkdRuleDocument.replace(root, emptyList()) { false })
    }

    @Test fun editingOneEntryKeepsItsPositionAndUntouchedSiblings() {
        val root = doc(group)
        val loaded = GkdRuleDocument.load(root)
        val target = loaded.models.first { it.key == 1 }
        val next = GkdRuleDocument.replace(root, listOf(target)) { it.id == target.id }
        val before = root["apps"]!!.jsonArray.single().jsonObject["groups"]!!.jsonArray.single().jsonObject
        val after = next["apps"]!!.jsonArray.single().jsonObject["groups"]!!.jsonArray.single().jsonObject
        assertEquals(before["rules"]!!.jsonArray[0], after["rules"]!!.jsonArray[0])
        assertEquals(before["rules"]!!.jsonArray[2], after["rules"]!!.jsonArray[2])
        assertEquals(listOf(0, 1, 2), GkdRuleDocument.load(next).subscription.apps.single().groups.single().rules.map { it.key })
    }

    @Test fun globalNativeRulesAreNotDroppedByLocalEdits() {
        val root = GkdRuleDocument.parse("""{id:-2,name:'local',version:1,globalGroups:[{key:0,name:'开屏广告-global',matchAnyApp:false,
            apps:[{id:'app.test',enable:true}],rules:[{key:1,matches:'[text="skip"]',actionMaximum:0}]}]}""")
        val model = GkdRuleDocument.load(root).models.single()
        assertEquals("", model.pkg)
        val next = GkdRuleDocument.replace(root, listOf(model)) { true }
        assertEquals(1, GkdRuleDocument.load(next).subscription.globalGroups.single().rules.size)
        assertEquals(false, GkdRuleDocument.load(next).subscription.globalGroups.single().matchAnyApp)
    }

    @Test fun invalidOrDuplicateDefinitionsFailBeforeReplacement() {
        assertThrows(IllegalArgumentException::class.java) { GkdRuleDocument.load(doc("""{key:0,name:'bad',rules:'[unknownAttr=true]'}""")) }
        assertThrows(IllegalArgumentException::class.java) { GkdRuleDocument.load(doc("""{key:0,name:'dup',rules:[{key:1,matches:'[text="a"]'},{key:1,matches:'[text="b"]'}]}""")) }
        assertThrows(IllegalArgumentException::class.java) { GkdRuleDocument.fromModels(listOf(
            Rule("blind", RuleSource.USER, RuleCategory.POPUP, "app.test", "[text=\"a\"]", coordPoint = .9f to .1f))) }
    }

    @Test fun mergePreservesUnknownNativeFieldsAndRejectsGroupKeyCollisions() {
        val original = doc(group, "customRoot:42,")
        val incoming = doc("""{key:8,name:'new',futureField:{keep:1},rules:[{matches:'[text="new"]'}]}""")
        val merged = GkdRuleDocument.merge(original, incoming)
        assertEquals(original["customRoot"], merged["customRoot"])
        assertEquals(2, GkdRuleDocument.load(merged).subscription.apps.single().groups.size)
        val repeated = GkdRuleDocument.merge(merged, incoming)
        assertEquals(merged, repeated)
        val conflict = doc("""{key:7,name:'different',rules:'[text="wrong"]'}""")
        assertThrows(IllegalArgumentException::class.java) { GkdRuleDocument.merge(original, conflict) }
        assertEquals(3, GkdRuleDocument.load(original).subscription.apps.single().groups.single().rules.size)
    }

    @Test fun deletingBoundPredecessorMustNotUnlockRemainingSuccessor() {
        val root = doc(group)
        assertThrows(IllegalArgumentException::class.java) {
            GkdRuleDocument.replace(root, emptyList()) { it.key == 0 }
        }
        val next = GkdRuleDocument.replace(root, emptyList()) { it.key in listOf(0, 1) }
        assertEquals(listOf(2), GkdRuleDocument.load(next).subscription.apps.single().groups.single().rules.map { it.key })
    }

    @Test fun storeHasNoShortFormatWriterAndPropagatesMigrationFailure() {
        val source = File("src/main/java/com/sheepskip/app/data/Store.kt").readText()
        assertFalse(source.contains("fun ruleToGkdJson"))
        assertFalse(source.contains("fun newLocalRuleDocument"))
        val save = source.substringAfter("private fun saveLocalRules(").substringBefore("private fun writeLocalRuleDocument")
        assertTrue(save.contains("GkdRuleDocument.replace"))
        assertFalse(save.contains("catch ("))
        assertTrue(source.contains("gkd_local.pre-native.json"))
        assertTrue(source.contains("localRulesError.value = e.message"))
        val backup = File("src/main/java/com/sheepskip/app/data/RuleBackup.kt").readText()
        assertTrue(backup.contains("root.put(\"rules\", JSONObject(native.document.toString()))"))
        assertFalse(backup.contains("fun ruleToJson"))
        val ui = File("src/main/java/com/sheepskip/app/ui/pages/RulesPage.kt").readText()
        assertTrue(ui.contains("store.importNativeRules(pp.nativeRulesText)"))
        assertTrue(ui.contains("p.issues.isEmpty() && p.notices.isEmpty()"))
        assertTrue(ui.contains("|| acceptPartial"))
    }
}
