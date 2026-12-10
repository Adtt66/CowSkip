package com.sheepskip.app.engine

import org.junit.Assert.*
import org.junit.Test

class RuntimeCompatibilityTest {
    private val raw = """{id:7,name:'test',version:1,apps:[{id:'test.app',groups:[
        {key:1,name:'first',rules:[{key:9,anyMatches:['[text="a"]','[text="b"]'],action:'none'}]},
        {key:2,name:'second',scopeKeys:[1],rules:[{key:10,preKeys:[9],actionMaximumKey:9,
            actionCdKey:9,matches:'[text="close"]'}]},
        {key:3,name:'isolated',rules:[{key:9,matches:'[text="other"]'}]}
    ]}]}"""

    @Test fun prerequisiteUsesLatestScopedExecutionAndAcceptsItsAlternative() {
        val rules = GkdNativeLoader.load(raw).byApp.getValue("test.app")
        val foreign = GkdNativeLoader.load(raw).byApp.getValue("test.app").first()
        val (first, alternative, next, other) = rules
        assertTrue(NativeRuleRuntime.prerequisiteReady(next, first, rules))
        assertTrue(NativeRuleRuntime.prerequisiteReady(next, alternative, rules))
        assertFalse(NativeRuleRuntime.prerequisiteReady(next, other, rules))
        assertFalse(NativeRuleRuntime.prerequisiteReady(next, foreign, rules + foreign))
        assertFalse(NativeRuleRuntime.prerequisiteReady(next, null, rules))
    }

    @Test fun nativeAppActivityIncludesUseGkdPrefixesNotSuffixes() {
        val pkg = "test.app"
        val includes = listOf(".feed.Detail", "test.app.Main", "com.sdk.AdActivity")
        for (activity in listOf("test.app.feed.DetailV8", "test.app.Main", "com.sdk.AdActivity2")) {
            assertTrue(activity, NativeRuleRuntime.appActivityEligible(pkg, activity, includes, emptyList()))
        }
        for (activity in listOf("test.app.other.feed.Detail", "other.app.feed.Detail", "other.com.sdk.AdActivity")) {
            assertFalse(activity, NativeRuleRuntime.appActivityEligible(pkg, activity, includes, emptyList()))
        }
    }

    @Test fun nativeAppActivityAllowsUnknownAndKeepsExistingExclusionGuards() {
        val pkg = "test.app"
        // 读不到 Activity 时不做页面判定（对齐 GKD 的 `activityId ?: return true`，2026-12-02 定板）
        assertTrue(NativeRuleRuntime.appActivityEligible(pkg, null, listOf(".feed."), emptyList()))
        assertTrue(NativeRuleRuntime.appActivityEligible(pkg, null, null, emptyList()))
        assertFalse(NativeRuleRuntime.appActivityEligible(pkg, "test.app.feed.DetailV8", listOf(".feed."), listOf(".feed.Detail")))
        assertFalse(NativeRuleRuntime.appActivityEligible(pkg, "test.app.other.feed.Detail", null, listOf(".feed.Detail")))
        assertTrue(NativeRuleRuntime.appActivityEligible(pkg, "com.sdk.AdActivity", null, listOf(".feed.Detail")))
    }

    @Test fun ordinaryNativeClickUsesOnlyMatchedNodeThenItsAllowedCenter() {
        val calls = mutableListOf<String>()
        fun dispatch(clickable: Boolean, allowCenter: Boolean, nodeOk: Boolean, centerOk: Boolean) =
            NativeRuleRuntime.dispatchOrdinaryClick(clickable, allowCenter,
                { calls.add("node"); nodeOk }, { calls.add("center"); centerOk })

        assertEquals(NativeRuleRuntime.ClickOutcome.NODE, dispatch(true, true, true, true))
        assertEquals(listOf("node"), calls)
        calls.clear()
        assertEquals(NativeRuleRuntime.ClickOutcome.CENTER, dispatch(true, true, false, true))
        assertEquals(listOf("node", "center"), calls)
        calls.clear()
        assertEquals(NativeRuleRuntime.ClickOutcome.CENTER_REJECTED, dispatch(false, true, false, false))
        assertEquals(listOf("center"), calls)
        calls.clear()
        assertEquals(NativeRuleRuntime.ClickOutcome.FALLBACK_BLOCKED, dispatch(true, false, false, true))
        assertEquals(listOf("node"), calls)
        calls.clear()
        assertEquals(NativeRuleRuntime.ClickOutcome.FALLBACK_BLOCKED, dispatch(false, false, false, true))
        assertTrue(calls.isEmpty())
    }

    @Test fun undeclaredDialogClassDoesNotReplaceTheCurrentPage() {
        val pkg = "com.tencent.mm"
        fun page(cls: String, declared: Boolean = false) =
            com.sheepskip.app.WindowPageClass.isPage(pkg, cls, declared)
        // 2026-12-01 19:56 朋友圈：第一条关闭后弹出的 f4 不是页面，不能让朋友圈规则 activity_mismatch。
        assertFalse(page("$pkg.ui.widget.dialog.f4"))
        assertFalse(page("$pkg.ui.widget.dialog.MMAlertDialog"))
        assertFalse(page("$pkg.ui.dialog.f4"))
        assertTrue(page("$pkg.ui.widget.dialog.f4", declared = true))
        // 未登记的插件页、小程序容器和 SDK 广告 Activity 仍按原规则识别。
        assertTrue(page("$pkg.plugin.sns.ui.improve.ImproveSnsTimelineUI"))
        assertTrue(page("$pkg.plugin.appbrand.ui.AppBrandPluginUI"))
        assertTrue(page("$pkg.ui.LauncherUI"))
        assertTrue(page("$pkg.ui.dialog.ChooseDialogActivity"))
        assertTrue(page("com.beizi.ad.v2.activity.BeiZiNewInterstitialActivity"))
        assertFalse(page("android.widget.FrameLayout", declared = true))
        assertFalse(page("$pkg.ui.widget.MMEditText"))
    }

    @Test fun sharedReferencesUseTheActualStateOfTheScopedTarget() {
        val rules = GkdNativeLoader.load(raw).byApp.getValue("test.app")
        val (first, alternative, next, other) = rules
        val refs = NativeRuleRuntime.references(next, rules)
        assertTrue(first.actionState.sharesCountWith(refs.count))
        assertTrue(alternative.actionState.sharesCooldownWith(refs.cooldown))
        assertFalse(first.sharesActionStateWith(next))
        refs.count.actionCount++
        refs.cooldown.lastActionAt = 42L
        assertEquals(1, alternative.actionCount)
        assertEquals(42L, first.lastActionAt)
        assertEquals(0, other.actionCount)
    }

    @Test fun missingMaximumAllowsRepeatedActionsAfterEachDefaultCooldown() {
        val rule = loadActionRule()
        val rules = listOf(rule)
        assertNull(rule.nativeActionMaximum)
        repeat(5) { index ->
            val now = (index + 1) * 1_000L
            assertTrue(NativeRuleRuntime.actionAllowed(rule, rules, now))
            rule.actionCount++
            rule.lastActionAt = now
            assertFalse(NativeRuleRuntime.actionAllowed(rule, rules, now + 999L))
        }
        assertEquals(5, rule.actionCount)
        assertTrue(NativeRuleRuntime.actionAllowed(rule, rules, 6_000L))
    }

    @Test fun explicitZeroMaximumForbidsEvenTheFirstAction() {
        val rule = loadActionRule("actionMaximum:0,actionCd:0,")
        assertFalse(NativeRuleRuntime.actionAllowed(rule, listOf(rule), 10_000L))
        assertEquals(0, rule.actionCount)
    }

    @Test fun explicitOneMaximumAllowsOnlyOneAction() {
        val rule = loadActionRule("actionMaximum:1,")
        assertTrue(NativeRuleRuntime.actionAllowed(rule, listOf(rule), 1_000L))
        rule.actionCount++
        rule.lastActionAt = 1_000L
        assertFalse(NativeRuleRuntime.actionAllowed(rule, listOf(rule), 100_000L))
    }

    @Test fun actionCooldownHasInclusiveBoundaryAndUsesDefaultWhenMissing() {
        val rule = loadActionRule().copy(nativeActionCdMs = null)
        rule.lastActionAt = 2_000L
        assertFalse(NativeRuleRuntime.actionAllowed(rule, listOf(rule), 2_999L))
        assertTrue(NativeRuleRuntime.actionAllowed(rule, listOf(rule), 3_000L))
        assertTrue(NativeRuleRuntime.actionAllowed(rule, listOf(rule), 3_001L))
    }

    @Test fun explicitZeroCooldownAllowsRepeatedActionsAtTheSameTime() {
        val rule = loadActionRule("actionCd:0,")
        repeat(3) {
            assertTrue(NativeRuleRuntime.actionAllowed(rule, listOf(rule), 2_000L))
            rule.actionCount++
            rule.lastActionAt = 2_000L
        }
        assertEquals(3, rule.actionCount)
    }

    @Test fun actionAllowedUsesSeparateReferencedCountAndCooldownStates() {
        val rules = GkdNativeLoader.load("""{id:1,name:'test',version:1,apps:[{id:'test.app',groups:{key:1,name:'test',rules:[
            {key:1,actionMaximum:2,matches:'[text="count"]'},
            {key:2,actionCd:500,matches:'[text="cooldown"]'},
            {actionMaximumKey:1,actionCdKey:2,matches:'[text="target"]'}
        ]}}]}""").byApp.getValue("test.app")
        val (count, cooldown, rule) = rules
        count.actionCount = 1
        count.lastActionAt = 20_000L
        cooldown.actionCount = 20
        cooldown.lastActionAt = 2_000L
        assertEquals(1, rule.actionCount)
        assertEquals(2_000L, rule.lastActionAt)
        assertFalse(NativeRuleRuntime.actionAllowed(rule, rules, 2_499L))
        assertTrue(NativeRuleRuntime.actionAllowed(rule, rules, 2_500L))
        count.actionCount = 2
        assertFalse(NativeRuleRuntime.actionAllowed(rule, rules, 20_000L))
        val unlimited = rule.copy(nativeActionMaximum = null)
        assertTrue(NativeRuleRuntime.actionAllowed(unlimited, rules, 20_000L))
        assertEquals(2, count.actionCount)
        assertEquals(2_000L, cooldown.lastActionAt)
    }

    @Test fun missingActionReferencesFallBackToOwnState() {
        val rule = loadActionRule("actionMaximum:2,actionMaximumKey:99,actionCd:500,actionCdKey:98,")
        val rules = listOf(rule)
        rule.actionCount = 1
        rule.lastActionAt = 2_000L
        assertFalse(NativeRuleRuntime.actionAllowed(rule, rules, 2_499L))
        assertTrue(NativeRuleRuntime.actionAllowed(rule, rules, 2_500L))
        rule.actionCount = 2
        assertFalse(NativeRuleRuntime.actionAllowed(rule, rules, 10_000L))
    }

    @Test fun backwardChainSharesCountAndCooldownButKeepsExecutionStateSeparate() {
        val rules = loadChain("""
            {key:1,matches:'[text="base"]'},
            {key:2,actionMaximumKey:1,actionCdKey:1,matches:'[text="middle"]'},
            {key:3,actionMaximumKey:2,actionCdKey:2,matches:'[text="last"]'}
        """)
        val (base, middle, last) = rules
        last.actionCount++
        last.lastActionAt = 2_000L
        assertEquals(listOf(1, 1, 1), rules.map { it.actionCount })
        assertEquals(listOf(2_000L, 2_000L, 2_000L), rules.map { it.lastActionAt })
        assertFalse(NativeRuleRuntime.sameExecution(base, middle))
        assertFalse(NativeRuleRuntime.sameExecution(middle, last))
        last.wakeAt = 3_000L
        last.dormant = true
        assertEquals(0L, base.wakeAt)
        assertFalse(middle.dormant)
        middle.resetActionQuota()
        assertEquals(listOf(0, 0, 0), rules.map { it.actionCount })
        assertEquals(1L, middle.actionState.quotaEpoch)
        assertEquals(0L, base.actionState.quotaEpoch)
        assertEquals(0L, last.actionState.quotaEpoch)
    }

    @Test fun forwardChainCapturesTargetsCellAtBindingTimeAndNeverRebindsOnQuery() {
        val rules = loadChain("""
            {key:1,order:100,actionMaximumKey:2,actionCdKey:2,matches:'[text="first"]'},
            {key:2,actionMaximumKey:3,actionCdKey:3,matches:'[text="middle"]'},
            {key:3,order:-100,matches:'[text="last"]'}
        """)
        val (first, middle, last) = rules
        first.actionCount = 1
        first.lastActionAt = 1_000L
        last.actionCount = 2
        last.lastActionAt = 2_000L
        assertEquals(2, middle.actionCount)
        assertEquals(2_000L, middle.lastActionAt)
        assertFalse(first.actionState.sharesCountWith(middle.actionState))
        assertFalse(first.actionState.sharesCooldownWith(middle.actionState))
        repeat(3) {
            val refs = NativeRuleRuntime.references(first, listOf(last, first, middle))
            NativeRuleRuntime.references(middle, listOf(middle))
            NativeRuleRuntime.bindRules(rules.reversed())
            assertEquals(1, refs.count.actionCount)
            assertEquals(1_000L, refs.cooldown.lastActionAt)
            assertEquals(2, last.actionCount)
        }
    }

    @Test fun cyclicReferencesFollowOnePassOrderInsteadOfCollapsingTheCycle() {
        val rules = loadChain("""
            {key:1,actionMaximumKey:2,actionCdKey:2,matches:'[text="first"]'},
            {key:2,actionMaximumKey:3,actionCdKey:3,matches:'[text="middle"]'},
            {key:3,actionMaximumKey:1,actionCdKey:1,matches:'[text="last"]'}
        """)
        rules[0].actionCount = 4
        rules[0].lastActionAt = 400L
        rules[1].actionCount = 7
        rules[1].lastActionAt = 700L
        assertEquals(listOf(4, 7, 4), rules.map { it.actionCount })
        assertEquals(listOf(400L, 700L, 400L), rules.map { it.lastActionAt })
        assertTrue(rules[0].actionState.sharesCountWith(rules[2].actionState))
        assertFalse(NativeRuleRuntime.sameExecution(rules[0], rules[2]))
    }

    @Test fun countAndCooldownChainsAreIndependentAndAlternativesBindOnlyOnce() {
        val rules = loadChain("""
            {key:1,matches:'[text="count"]'},
            {key:2,matches:'[text="cooldown"]'},
            {key:3,actionMaximumKey:1,actionCdKey:2,anyMatches:['[text="a"]','[text="b"]']},
            {key:4,actionMaximumKey:3,actionCdKey:3,matches:'[text="last"]'}
        """)
        val (count, cooldown, a, b, last) = rules
        b.actionCount = 5
        last.lastActionAt = 600L
        assertEquals(5, count.actionCount)
        assertEquals(0, cooldown.actionCount)
        assertEquals(5, last.actionCount)
        assertEquals(600L, cooldown.lastActionAt)
        assertEquals(0L, count.lastActionAt)
        assertEquals(600L, a.lastActionAt)
        assertTrue(NativeRuleRuntime.sameExecution(a, b))
        assertFalse(NativeRuleRuntime.sameExecution(a, last))
    }

    @Test fun scopedBindingsUseOwnGroupThenScopeKeyOrderAndIsolateAppSubscriptionAndLoad() {
        val subscription = """{id:1,name:'test',version:1,apps:[{id:'test.app',groups:[
            {key:1,name:'first',rules:{key:9,matches:'[text="first"]'}},
            {key:2,name:'second',rules:{key:9,matches:'[text="second"]'}},
            {key:3,name:'scope',scopeKeys:[2,1,2],rules:{key:10,actionMaximumKey:9,actionCdKey:9,matches:'[text="target"]'}},
            {key:4,name:'own',scopeKeys:[2,1],rules:[{key:9,matches:'[text="own"]'},
                {actionMaximumKey:9,actionCdKey:9,matches:'[text="own target"]'}]}
        ]},{id:'other.app',groups:{key:2,name:'other app',rules:{key:9,matches:'[text="other"]'}}}],
        globalGroups:[{key:2,name:'global',rules:[{key:9,matches:'[text="global"]'}]}]}"""
        val loaded = GkdNativeLoader.load(subscription)
        val rules = loaded.byApp.getValue("test.app")
        val foreignLoad = GkdNativeLoader.load(subscription).byApp.getValue("test.app")
        val foreignSubscription = GkdNativeLoader.load(subscription.replace("id:1,name", "id:2,name")).byApp.getValue("test.app")
        val foreignApp = loaded.byApp.getValue("other.app").single()
        val global = loaded.global.single()
        rules[2].actionCount = 3
        rules[2].lastActionAt = 300L
        rules[4].actionCount = 4
        rules[4].lastActionAt = 400L
        val combined = foreignLoad + foreignSubscription + listOf(foreignApp, global) + rules
        NativeRuleRuntime.bindRules(combined.reversed())
        assertEquals(listOf(0, 3, 3, 4, 4), rules.map { it.actionCount })
        assertEquals(listOf(0L, 300L, 300L, 400L, 400L), rules.map { it.lastActionAt })
        assertTrue((foreignLoad + foreignSubscription + listOf(foreignApp, global)).all {
            it.actionCount == 0 && it.lastActionAt == 0L
        })
        assertTrue(rules[1].actionState.sharesCountWith(NativeRuleRuntime.references(rules[2], combined).count))
    }

    @Test fun dynamicallyCopiedRulesBindInOriginalOrderOnceWithoutDiscardingExistingValues() {
        val originals = loadChain("""
            {key:1,actionMaximumKey:2,actionCdKey:2,matches:'[text="first"]'},
            {key:2,actionMaximumKey:3,actionCdKey:3,matches:'[text="middle"]'},
            {key:3,matches:'[text="last"]'}
        """)
        val rules = originals.map { it.copy() }
        val (first, middle, last) = rules
        NativeRuleRuntime.references(first, rules.reversed()).count.actionCount = 8
        last.actionCount = 9
        first.lastActionAt = 800L
        last.lastActionAt = 900L
        val extra = originals[2].copy(id = "gkd:test.app:1:3:0", nativeRuleIndex = 3,
            actionMaximumKey = 1, actionCdKey = 1)
        NativeRuleRuntime.references(extra, listOf(extra) + rules.reversed())
        assertEquals(8, first.actionCount)
        assertEquals(9, middle.actionCount)
        assertEquals(8, extra.actionCount)
        assertEquals(800L, extra.lastActionAt)
        assertTrue(originals.all { it.actionCount == 0 && it.lastActionAt == 0L })
    }

    @Test fun forwardCrossGroupReferencesUseGroupConstructionOrder() {
        val rules = GkdNativeLoader.load("""{id:1,name:'test',version:1,apps:[{id:'test.app',groups:[
            {key:30,name:'first',scopeKeys:[20],rules:{key:1,actionMaximumKey:2,actionCdKey:2,matches:'[text="first"]'}},
            {key:20,name:'middle',scopeKeys:[10],rules:{key:2,actionMaximumKey:3,actionCdKey:3,matches:'[text="middle"]'}},
            {key:10,name:'last',rules:{key:3,matches:'[text="last"]'}}
        ]}]}""").byApp.getValue("test.app")
        rules[0].actionCount = 1
        rules[0].lastActionAt = 100L
        rules[2].actionCount = 2
        rules[2].lastActionAt = 200L
        assertEquals(listOf(1, 2, 2), rules.map { it.actionCount })
        assertEquals(listOf(100L, 200L, 200L), rules.map { it.lastActionAt })
    }

    @Test fun dynamicallyAddedAlternativeRetainsAlreadyBoundExecutionAndSharedValues() {
        val rules = loadChain("""
            {key:1,matches:'[text="source"]'},
            {key:2,actionMaximumKey:1,actionCdKey:1,anyMatches:['[text="a"]','[text="b"]']}
        """)
        val (source, existing) = rules
        existing.actionCount = 6
        existing.lastActionAt = 600L
        existing.wakeAt = 1_000L
        val added = existing.copy(id = "gkd:test.app:1:1:2")
        NativeRuleRuntime.references(added, listOf(added, existing, source))
        assertTrue(NativeRuleRuntime.sameExecution(existing, added))
        assertEquals(6, added.actionCount)
        assertEquals(600L, added.lastActionAt)
        assertEquals(1_000L, added.wakeAt)
        added.actionCount++
        assertEquals(7, source.actionCount)
    }

    @Test fun legacyFastQueryNeverCrossesNativeOrUnknownPriorityBoundary() {
        val native = loadActionRule()
        val brand = native.copy(id = "brand_first", nativeScopeId = null)
        val legacy = native.copy(id = "legacy_later", nativeScopeId = null)
        assertEquals(listOf(brand), legacyFastPrefix(listOf(brand, native, legacy)) { true })
        assertTrue(legacyFastPrefix(listOf(native, brand)) { true }.isEmpty())
        assertTrue(legacyFastPrefix(listOf(brand, legacy)) { it !== brand }.isEmpty())
        assertEquals(listOf(brand, legacy), legacyFastPrefix(listOf(brand, legacy)) { true })
    }

    @Test fun repeatedScanSignalsMoveToTailWithoutOvertakingStateOrVerification() {
        val queue = arrayListOf<Runnable>()
        val events = CoalescedScanEvents({ queue.add(it) }, { queue.remove(it) })
        val output = arrayListOf<String>()
        events.post("content:a") { output.add("stale-content") }
        queue.add(Runnable { output.add("window-state") })
        queue.add(Runnable { output.add("verify") })
        events.post("content:a") { output.add("latest-content") }
        events.post("windows:a") { output.add("stale-windows") }
        queue.add(Runnable { output.add("input") })
        events.post("windows:a") { output.add("latest-windows") }
        while (queue.isNotEmpty()) queue.removeAt(0).run()
        assertEquals(listOf("window-state", "verify", "latest-content", "input", "latest-windows"), output)
        events.post("content:a") { output.add("new-content") }
        queue.single().run()
        assertEquals("new-content", output.last())
    }

    @Test fun executingScanCannotDeleteItsNewerPendingReplacement() {
        val queue = arrayListOf<Runnable>()
        val events = CoalescedScanEvents({ queue.add(it) }, { queue.remove(it) })
        val output = arrayListOf<Int>()
        events.post("content") { output.add(1); events.post("content") { output.add(2) } }
        queue.removeAt(0).run()
        queue.removeAt(0).run()
        assertEquals(listOf(1, 2), output)
    }

    private fun loadChain(rules: String): List<Rule> = GkdNativeLoader.load("""
        {id:1,name:'test',version:1,apps:[{id:'test.app',groups:{key:1,name:'chain',rules:[$rules]}}]}
    """).byApp.getValue("test.app")

    private fun loadActionRule(props: String = ""): Rule = GkdNativeLoader.load("""
        {id:1,name:'test',version:1,apps:[{id:'test.app',groups:{key:1,name:'test',rules:{
            $props matches:'[text="target"]'
        }}}]}
    """.trimIndent()).byApp.getValue("test.app").single()

    @Test fun matchDurationStartsAfterMatchDelayAndHasInclusiveEnd() {
        assertEquals(1L, NativeRuleRuntime.matchDelayRemaining(1_999, 1_000, 1_000))
        assertEquals(0L, NativeRuleRuntime.matchDelayRemaining(2_000, 1_000, 1_000))
        assertFalse(NativeRuleRuntime.matchExpired(2_500, 1_000, 1_000, 500))
        assertTrue(NativeRuleRuntime.matchExpired(2_501, 1_000, 1_000, 500))
        assertTrue(NativeRuleRuntime.matchExpired(2_001, 1_000, 1_000, 0))
        assertFalse(NativeRuleRuntime.matchExpired(2_001, 1_000, 1_000, null))
    }

    @Test fun priorityRespectsTheSharedCountAndTimeBoundaries() {
        assertTrue(NativeRuleRuntime.priorityReady(2_499, 1_000, 1_000, 500, 0, 1))
        assertFalse(NativeRuleRuntime.priorityReady(2_500, 1_000, 1_000, 500, 0, 1))
        assertFalse(NativeRuleRuntime.priorityReady(2_499, 1_000, 1_000, 500, 1, 1))
        assertFalse(NativeRuleRuntime.priorityReady(2_499, 1_000, 1_000, 500, 0, 0))
    }
}
