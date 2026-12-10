package com.sheepskip.app.engine

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LttNativeImportTest {
    @Test fun nestedExportResolvesUniquePackageHashAndProducesOnlyNativeGkd() {
        val pkg = "app.test"
        val definition = buildJsonObject { put("popup_rules", JsonArray(listOf(buildJsonObject {
            put("id", "青少年模式"); put("action", "=我知道了")
        }))) }
        val export = JsonArray(listOf(buildJsonObject { put(pkg.hashCode().toString(), definition.toString()) }))
        val result = LttNativeImport.parse(JsonPrimitive(export.toString()).toString(), setOf(pkg))
        assertEquals(1, result.accepted)
        assertTrue(result.issues.isEmpty())
        val loaded = GkdRuleDocument.load(result.document)
        val raw = loaded.subscription.apps.single().groups.single().rules.single()
        assertEquals(2, raw.matches!!.size)
        assertTrue(raw.matches!!.first().contains("text*="))
        assertTrue(raw.matches!!.last().contains("text="))
        assertFalse(raw.matches!!.last().contains("desc="))
        assertEquals("click", raw.action)
        assertEquals(RuleSource.USER, loaded.models.single().source)
        assertTrue(result.document["apps"] is JsonArray)
        assertFalse(result.document.toString().contains("popup_rules"))
    }

    @Test fun ambiguousAndMissingPackageHashesAreReportedWithoutGuessing() {
        assertEquals("app.Aa".hashCode(), "app.BB".hashCode())
        val definition = """{"keywords":["跳过"]}"""
        val input = buildJsonObject {
            put("app.Aa".hashCode().toString(), definition)
            put("123", definition)
        }
        val result = LttNativeImport.parse(input.toString(), setOf("app.Aa", "app.BB"))
        assertEquals(0, result.accepted)
        assertEquals(2, result.issues.size)
        assertTrue(result.issues.any { "冲突" in it })
        assertTrue(result.issues.any { "未解析" in it })
    }

    @Test fun backAndKeywordPrefixesMapToNativeMatchesAndActions() {
        val result = LttNativeImport.parse("""{"app.test":{"popup_rules":[
            {"id":"弹窗","action":"GLOBAL_ACTION_BACK"}],"keywords":["+跳过","-关闭"]}}""", emptySet())
        val rules = GkdRuleDocument.load(result.document).subscription.apps.single().groups.flatMap { it.rules }
        assertEquals(3, rules.size)
        assertEquals("back", rules.first().action)
        assertEquals(1, rules.first().matches!!.size)
        assertTrue(rules[1].matches!!.single().contains("text^="))
        assertTrue(rules[2].matches!!.single().contains("text$="))
    }

    @Test fun documentedCompoundBoundsAndForceAreAcceptedButEmptyActionIsStillRejected() {
        val result = LttNativeImport.parse("""{"app.test":{"popup_rules":[
            {"id":"广告&推广","action":"关闭"}, {"id":"广告","action":"1,2,3,4"},
            {"id":"广告","action":""}, {"id":"安全例子","action":"取消"}]},
            "app.other":{"popup_rules":[{"id":"广告","action":"关闭"}],"click_way_popup":1}}""", emptySet())
        assertEquals(4, result.accepted)
        assertEquals(1, result.issues.size)
        assertTrue(result.issues.single().contains("空动作"))
        val other = GkdRuleDocument.load(result.document).subscription.apps.single { it.id == "app.other" }
        assertEquals("clickCenter", other.groups.single().rules.single().action)
    }

    @Test fun jsonFieldOrderDoesNotChangeImportedExecutionIdentity() {
        val first = LttNativeImport.parse("""{"app.test":{"popup_rules":[{"id":"广告","action":"关闭"}]}}""", emptySet())
        val second = LttNativeImport.parse("""{"app.test":{"popup_rules":[{"action":"关闭","id":"广告"}]}}""", emptySet())
        assertEquals(first.document, second.document)
    }

    @Test fun malformedStringsAndSelectorErrorsAreReportedPerEntry() {
        val result = LttNativeImport.parse("""{"app.test":{"keywords":[null,42,"跳过"]}}""", emptySet())
        assertEquals(1, result.accepted)
        assertEquals(2, result.issues.size)
    }

    @Test fun repeatImportHasStableKeysAndEscapesSelectorLiterals() {
        val input = buildJsonObject { put("app.test", buildJsonObject {
            put("keywords", JsonArray(listOf(JsonPrimitive("跳过\"\\test"))))
        }) }.toString()
        val first = LttNativeImport.parse(input, emptySet())
        assertEquals(1, first.accepted)
        assertEquals(first.document, LttNativeImport.parse(input, emptySet()).document)
        val merged = GkdRuleDocument.merge(first.document, first.document)
        assertEquals(1, GkdRuleDocument.load(merged).models.size)
    }
}
