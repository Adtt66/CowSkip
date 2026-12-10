package com.sheepskip.app.engine

import kotlinx.serialization.json.*
import li.gkd.app.rule.RuleRuntime
import li.gkd.app.subscription.RawSubscription
import li.gkd.selector.MatchOptions
import li.gkd.selector.NodeAdapter
import li.gkd.selector.Selector
import org.junit.Assert.*
import org.junit.Test

/** Executable examples from the user's library manual, not a second LTT matcher. */
class LttManualSemanticsTest {
    private fun parse(definition: String) = LttNativeImport.parse("""{"app.test":$definition}""", emptySet())
    private fun rules(result: LttNativeImport.Result): List<RawSubscription.RawAppRule> =
        GkdRuleDocument.load(result.document).subscription.apps.single().groups.flatMap { it.rules }
    private fun matches(selector: String, vararg attributes: Pair<String, Any>): Boolean {
        val node = attributes.toMap()
        val adapter = object : NodeAdapter<Map<String, Any>>() {
            override fun getAttr(target: Any, name: String) = (target as Map<*, *>)[name]
            override fun getName(node: Map<String, Any>) = "android.view.View"
            override fun getChildCount(node: Map<String, Any>) = 0
            override fun getChild(node: Map<String, Any>, index: Int): Map<String, Any>? = null
            override fun getParent(node: Map<String, Any>): Map<String, Any>? = null
            override fun getNodeKey(node: Map<String, Any>): Any = node
        }
        val compiled = when (val result = Selector.compile(selector)) {
            is li.gkd.selector.SelectorCompileResult.Success -> result.value
            is li.gkd.selector.SelectorCompileResult.Failure -> error(result.error.message)
        }
        return compiled.match(node, adapter, MatchOptions()) != null
    }

    @Test fun ampersandCombinesPrefixAndSuffixOnSameNode() {
        val result = parse("""{"popup_rules":[{"id":"+检测到&-用户体验","action":"=以后再说"}]}""")
        assertTrue(result.issues.isEmpty())
        val selectors = rules(result).single().matches!!
        assertTrue(matches(selectors.first(), "text" to "检测到更新，提高用户体验"))
        assertFalse(matches(selectors.first(), "text" to "检测到更新"))
        assertFalse(matches(selectors.first(), "text" to "提高用户体验"))
        assertTrue(matches(selectors.last(), "text" to "以后再说"))
        assertFalse(matches(selectors.last(), "text" to "以后再说吧"))
    }

    @Test fun boundsAreExactNodePredicatesNotUnconditionalScreenCoordinates() {
        val result = parse("""{"popup_rules":[{"id":"=天天神券","action":"500,900,620,1020"}]}""")
        val rule = rules(result).single()
        val selector = rule.matches!!.last()
        assertTrue(matches(selector, "left" to 500, "top" to 900, "right" to 620, "bottom" to 1020))
        assertFalse(matches(selector, "left" to 501, "top" to 900, "right" to 620, "bottom" to 1020))
        assertNull(rule.position)
        assertNull(rule.swipeArg)
        assertTrue(result.notices.any { "不是盲点" in it })
    }

    @Test fun checkboxSuffixPreservesBothExactBoundsAndState() {
        val result = parse("""{"popup_rules":[{"id":"原图","action":"100,200,300,400,0"}]}""")
        val selector = rules(result).single().matches!!.last()
        val rect = arrayOf("left" to 100, "top" to 200, "right" to 300, "bottom" to 400, "checkable" to true)
        assertTrue(matches(selector, *rect, "checked" to false))
        assertFalse(matches(selector, *rect, "checked" to true))
        assertFalse(matches(selector, *rect, "checkable" to false, "checked" to false))
        val checked = parse("""{"keywords_append":["100,200,300,400,1"]}""")
        assertTrue(matches(rules(checked).single().matches!!.single(), *rect, "checked" to true))
    }

    @Test fun malformedBoundsCannotBecomeBroadTextMatchOrBlindAction() {
        val result = parse("""{"keywords_append":["500,900,400,1020","1,2,3,4,2","1,2,3,4,0,0"]}""")
        assertEquals(0, result.accepted)
        assertEquals(3, result.issues.size)
    }

    @Test fun pipeIsLiteralNotInventedOrOperator() {
        val selector = rules(parse("""{"keywords_append":["| 跳过"]}""")).single().matches!!.single()
        assertTrue(matches(selector, "text" to "2 | 跳过"))
        assertFalse(matches(selector, "text" to "跳过"))
    }

    @Test fun completeResourceIdIsNotMistakenForShortVid() {
        val selector = rules(parse("""{"keywords_append":["=app.test:id/skip"]}""")).single().matches!!.single()
        assertTrue(matches(selector, "id" to "app.test:id/skip", "vid" to "skip"))
        assertFalse(matches(selector, "id" to "other:id/skip", "vid" to "skip"))
    }

    @Test fun documentedDelayFieldsApplyOnlyToTheirOwnRuleType() {
        val result = parse("""{"keywords_append":["跳过"],"popup_rules":[{"id":"广告","action":"关闭"}],"delay":200,"delay_popup":450,"click_way_popup":1}""")
        val rules = rules(result)
        assertEquals(450L, rules[0].actionDelay)
        assertEquals("clickCenter", rules[0].action)
        assertEquals(200L, rules[1].actionDelay)
        assertEquals("click", rules[1].action)
    }

    @Test fun zeroTimesIsNativeNoneNotDisabledQuotaZero() {
        val result = parse("""{"popup_rules":[{"id":"还剩&秒","action":"还剩&秒","times":0}]}""")
        val raw = rules(result).single()
        assertEquals("none", raw.action)
        assertNull(raw.actionMaximum)
        val loaded = GkdRuleDocument.load(result.document)
        val catalog = GkdExecutionCatalog(emptyList(), emptyList(), RuleRuntime(now = { 10000 }), { null }, { _, _ -> true }, nativeDocuments = listOf(loaded))
        assertEquals("none", catalog.summary("app.test").appIdToRules.getValue("app.test").single().parameters.action)
        val engine = java.io.File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        assertTrue(engine.contains("if (!result.result || result.action == \"none\") return@completed"))
    }

    @Test fun searchCountNeverPretendsToBeCooldownMaximumOrForcedWindow() {
        val result = parse("""{"popup_rules":[{"id":"广告","action":"关闭"}],"search_times_popup":5,"keywords_append":["跳过"]}""")
        assertEquals(1, result.accepted)
        assertTrue(result.issues.single().contains("不是 actionMaximum/forcedTime"))
        assertNull(rules(result).single().actionMaximum)
    }

    @Test fun unitedCountdownExampleIsRejectedAsAWholeInsteadOfUnlockingFinalButton() {
        val result = parse("""{"popup_rules":[{"id":"还剩&秒","action":"还剩&秒","times":0},
            {"id":"弹窗","action":"关闭按钮"}],"unite_popup_rules":true}""")
        assertEquals(0, result.accepted)
        assertTrue(result.issues.single().contains("不能冒充 preKeys"))
    }

    @Test fun repeatedClicksAreNotMislabeledAsPerSessionQuota() {
        val result = parse("""{"popup_rules":[{"id":"广告","action":"关闭","times":2}]}""")
        assertEquals(0, result.accepted)
        assertTrue(result.issues.single().contains("不等于会话配额"))
    }

    @Test fun replacementKeywordsHaveExplicitNoticeWhileAppendDoesNotOverrideAnything() {
        val replace = parse("""{"keywords":["跳过"]}""")
        val append = parse("""{"keywords_append":["跳过"]}""")
        assertEquals(1, replace.accepted)
        assertTrue(replace.notices.single().contains("保留牛跳跳现有订阅"))
        assertTrue(append.notices.isEmpty())
    }

    @Test fun sameBasicIdentitySurvivesNewDelayAndForceParameters() {
        val old = GkdRuleDocument.load(parse("""{"popup_rules":[{"id":"广告","action":"关闭"}]}""").document).models.single()
        val next = GkdRuleDocument.load(parse("""{"popup_rules":[{"id":"广告","action":"关闭"}],"delay_popup":200,"click_way_popup":1}""").document).models.single()
        assertEquals(old.id, next.id)
        assertEquals(old.groupKey, next.groupKey)
        assertEquals(200L, next.actionDelayMs)
    }

    @Test fun malformedSiblingFieldCannotLeaveAnUnreportedPartialApp() {
        val result = parse("""{"popup_rules":[{"id":"广告","action":"关闭"}],"keywords":42}""")
        assertEquals(0, result.accepted)
        assertEquals(1, result.issues.size)
        assertTrue(result.issues.single().contains("keywords 必须是数组"))
    }

    @Test fun repeatedSameRuleWithConflictingParametersIsReportedNotSilentlyDeduplicated() {
        val result = LttNativeImport.parse("""[{"app.test":{"popup_rules":[{"id":"广告","action":"关闭"}]}},
            {"app.test":{"popup_rules":[{"id":"广告","action":"关闭"}],"click_way_popup":1}}]""", emptySet())
        assertEquals(1, result.accepted)
        assertEquals(1, result.issues.size)
        assertTrue(result.issues.single().contains("参数冲突"))
    }

    @Test fun boundsFailureNeverDegradesToTheTriggerAsTheClickTarget() {
        val result = parse("""{"popup_rules":[{"id":"=天天神券","action":"500,900,620,1020"}]}""")
        val raw = rules(result).single()
        val native = GkdRuleDocument.load(result.document)
        val catalog = GkdExecutionCatalog(emptyList(), emptyList(), RuleRuntime(now = { 10000 }), { null }, { _, _ -> true }, nativeDocuments = listOf(native))
        val rule = catalog.summary("app.test").appIdToRules.getValue("app.test").single()
        var checked = 0
        val target = li.gkd.app.matching.query.matchRuleSelectors(rule, "root", { "root" }, { _, _ ->
            checked++
            if (checked == 1) "trigger" else null
        })
        assertNull(target)
        assertEquals(2, checked)
        assertNull(raw.position)
    }

    @Test fun parametersForLttDefaultsAndEmptyKeywordOverrideAreNeverSilentlyIgnored() {
        val config = parse("""{"popup_rules":[],"click_way_popup":1,"keywords_append":["跳过"]}""")
        assertEquals(1, config.accepted)
        assertTrue(config.issues.single().contains("只有参数没有显式"))
        val empty = parse("""{"keywords":[],"popup_rules":[{"id":"广告","action":"关闭"}]}""")
        assertEquals(1, empty.accepted)
        assertTrue(empty.issues.single().contains("空覆盖列表"))
    }

    @Test fun invalidDocumentedParameterTypesFailWithoutDroppingParameters() {
        for (parameter in listOf("\"delay\":-1", "\"delay_popup\":\"200\"", "\"click_way_popup\":2", "\"unite_popup_rules\":1", "\"unite_popup_rules\":\"true\"")) {
            val result = parse("""{"popup_rules":[{"id":"广告","action":"关闭"}],$parameter}""")
            assertEquals(parameter, 0, result.accepted)
            assertEquals(parameter, 1, result.issues.size)
        }
    }
}
