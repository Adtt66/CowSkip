package com.sheepskip.app.engine

import java.io.File
import kotlinx.coroutines.runBlocking
import li.gkd.app.matching.ForegroundRuleSnapshot
import li.gkd.app.matching.MatchWork
import li.gkd.app.matching.diagnostics.MatchDiagnostics
import li.gkd.app.matching.input.MatchTimingPolicy
import li.gkd.app.matching.query.MatchQueryIncomplete
import li.gkd.app.matching.query.MatchQueryIncompleteReason
import li.gkd.app.matching.query.RuleQueryNodes
import li.gkd.app.model.ActionResult
import li.gkd.app.rule.*
import org.junit.Assert.*
import org.junit.Test

class GkdGlobalSplashFallbackTest {
    private fun loaded(appRule: String = "{matches:'[text=\"dedicated\"]'}", globalProps: String = "") =
        GkdNativeLoader.load("""{id:667,name:'test',version:1,globalGroups:[
            {key:0,name:'开屏广告-全局',order:-20,disableIfAppGroupMatch:'开屏广告',$globalProps
                rules:[{matches:'[text="global"]',actionMaximum:2,resetMatch:'app'}]},
            {key:1,name:'更新提示-全局',disableIfAppGroupMatch:'更新提示',rules:[{matches:'[text="update"]'}]}
        ],apps:[{id:'com.douban.frodo',groups:[
            {key:0,name:'开屏广告',resetMatch:'app',rules:[$appRule]},
            {key:1,name:'更新提示',rules:[{matches:'[text="update-local"]'}]}
        ]}]}""")

    private fun catalog(loaded: GkdNativeLoader.Loaded, globalOn: Boolean = true,
        dedicatedOn: Boolean = true, manual: Boolean = false): GkdExecutionCatalog =
        GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten() + loaded.global,
            RuleRuntime(now = { 10000L }), { null }, { _, model ->
                if (model.isUnifiedGlobalSplash) globalOn else dedicatedOn
            }, globalSplashEnabledApps = if (manual) setOf("com.douban.frodo") else emptySet())

    private fun query(hit: Boolean = false, result: Boolean = true, incomplete: Boolean = false,
        missingRoot: Boolean = false, source: Int? = null, globalOn: Boolean = true,
        dedicatedOn: Boolean = true, manual: Boolean = true, rootHit: Boolean = false,
        raw: String = "{matches:'[text=\"dedicated\"]'}"): List<String> = runBlocking {
        val loaded = loaded(raw)
        val catalog = catalog(loaded, globalOn, dedicatedOn, manual = manual)
        val snapshot = ForegroundRuleSnapshot(TopActivity("com.douban.frodo"), false,
            catalog.summary("com.douban.frodo"))
        val calls = arrayListOf<String>()
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root(): Int? = if (missingRoot) null else 1
            override fun appId(node: Int) = "com.douban.frodo"
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int): Int? {
                val model = catalog.identities.getValue(rule)
                if (model.category != RuleCategory.SPLASH) return null
                if (!model.isUnifiedGlobalSplash && incomplete)
                    throw MatchQueryIncomplete(MatchQueryIncompleteReason.ChildUnavailable)
                return node.takeIf { model.isUnifiedGlobalSplash || hit || (rootHit && node == 1) }
            }
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                calls.add(if (catalog.identities.getValue(rule).isUnifiedGlobalSplash) "global" else "dedicated")
                return ActionResult("clickNode", result)
            }
        }
        queryGkdWithSupplements(MatchWork(1, MatchTimingPolicy(), MatchDiagnostics()) { true },
            catalog.tier(snapshot, false), catalog.tier(snapshot, true), nodes, source,
            { true }, { _, _, _ -> }, {}, { rule, _, _ -> rule.trigger() },
            isGlobalSplash = { catalog.identities[it]?.isUnifiedGlobalSplash == true })
        calls
    }

    @Test fun dedicatedPresenceExcludesGlobalByDefaultAndExplicitEnableOnlyOverridesSplash() {
        val loaded = loaded()
        val catalog = catalog(loaded)
        val snapshot = ForegroundRuleSnapshot(TopActivity("com.douban.frodo"), false,
            catalog.summary("com.douban.frodo"))
        assertFalse(loaded.global.first().matchesGlobalApp("com.douban.frodo", false, false))
        assertTrue(snapshot.globalRules.isEmpty())
        val explicit = catalog(loaded, manual = true)
        assertEquals(listOf("开屏广告-全局"), ForegroundRuleSnapshot(TopActivity("com.douban.frodo"), false,
            explicit.summary("com.douban.frodo")).globalRules.map { it.group.name })
        // 原生订阅和静态信息保留，产品仅对开屏应用运行适配。
        assertEquals(setOf("com.douban.frodo"), loaded.subscription.globalGroupAppGroupNameDisableMap[0])
        assertEquals("开屏广告", loaded.subscription.globalGroups.first().disableIfAppGroupMatch)
    }

    @Test fun subscriptionDefaultOffNeverClicksChatTextAfterDedicatedMiss() {
        // match() 会把全局文字视为命中；默认排除必须让它根本不进入执行。
        assertTrue(query(manual = false).isEmpty())
    }
    @Test fun completeDedicatedMissHandsOffToGlobalAfterExplicitEnable() { assertEquals(listOf("global"), query()) }
    @Test fun dedicatedSuccessWinsEvenWhenGlobalOrderIsEarlier() {
        assertEquals(listOf("dedicated"), query(hit = true))
    }
    @Test fun dedicatedFalseActionDoesNotRunGlobalInSamePass() {
        assertEquals(listOf("dedicated"), query(hit = true, result = false))
    }
    @Test fun partialReadIsNotASelectorMiss() { assertTrue(query(incomplete = true).isEmpty()) }
    @Test fun unavailableRootDoesNotEnableGlobal() { assertTrue(query(missingRoot = true).isEmpty()) }
    @Test fun eventSubtreeMissOnlyHandsOffAfterCompleteRootMiss() {
        assertEquals(listOf("global"), query(source = 2))
        assertEquals(listOf("dedicated"), query(source = 2, rootHit = true))
        assertTrue(query(source = 2, incomplete = true).isEmpty())
        assertTrue(query(source = 2, missingRoot = true).isEmpty())
    }
    @Test fun manualGlobalOffRemovesFallback() { assertTrue(query(globalOn = false).isEmpty()) }
    @Test fun noEnabledDedicatedRuleAllowsGlobalEventSourceDirectly() {
        assertEquals(listOf("global"), query(dedicatedOn = false, source = 1))
    }
    @Test fun dedicatedActionDelayKeepsItsPlace() {
        assertTrue(query(hit = true, raw = "{matches:'[text=\"dedicated\"]',actionDelay:800}").isEmpty())
    }
    @Test fun dedicatedMatchDelayKeepsItsPlace() {
        assertTrue(query(raw = "{matches:'[text=\"dedicated\"]',matchDelay:20000}").isEmpty())
    }
    @Test fun doubanPrerequisiteStepsStillExecuteBeforeGlobal() {
        assertEquals(listOf("dedicated", "dedicated"), query(hit = true,
            raw = "{key:10,actionMaximum:1,actionCd:0,matches:'[text=\"first\"]'}," +
                "{key:11,preKeys:[10],actionMaximum:1,actionCd:0,matches:'[text=\"second\"]'}"))
    }
    @Test fun explicitAppAndSystemScopeExclusionsArePreserved() {
        val loaded = loaded(globalProps = "apps:[{id:'com.douban.frodo',enable:false}],")
        val model = loaded.global.first()
        assertFalse(model.matchesGlobalApp("com.douban.frodo", false, false))
        assertFalse(model.matchesGlobalApp("system.app", true, false))
        assertFalse(model.matchesGlobalApp("launcher.app", false, true))
        val snapshot = ForegroundRuleSnapshot(TopActivity("com.douban.frodo"), false,
            catalog(loaded).summary("com.douban.frodo"))
        assertTrue(snapshot.globalRules.isEmpty())
    }
    @Test fun bundledDefaultsAndManualOverridesAgreeForQqWeChatAndOriginalDualApps() {
        val loaded = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        val closed = setOf("com.tencent.mobileqq", "com.tencent.mm", "com.coolapk.market", "com.douban.frodo")
        fun graph(manual: Set<String>) = GkdExecutionCatalog(listOf(loaded.subscription),
            loaded.byApp.values.flatten() + loaded.global, RuleRuntime(now = { 10000L }), { null },
            { _, _ -> true }, globalSplashEnabledApps = manual)
        val defaults = graph(emptySet())
        for (pkg in closed) {
            assertTrue(pkg, ForegroundRuleSnapshot(TopActivity(pkg), false, defaults.summary(pkg)).globalRules
                .none { defaults.identities[it]?.isUnifiedGlobalSplash == true })
        }
        val manual = graph(closed)
        for (pkg in closed) {
            assertTrue(pkg, ForegroundRuleSnapshot(TopActivity(pkg), false, manual.summary(pkg)).globalRules
                .any { manual.identities[it]?.isUnifiedGlobalSplash == true })
        }
        val dual = loaded.subscription.apps.filter { app ->
            val splash = app.groups.filter { it.name.startsWith("开屏广告") }
            splash.isNotEmpty() && splash.all { it.ignoreGlobalGroupMatch == true }
        }.map { it.id }.toSet()
        assertEquals(setOf("com.excean.gspace", "com.mm.android.lc", "com.Qunar", "com.sys.washmashine", "com.UCMobile"), dual)
        for (pkg in dual) assertTrue(pkg,
            ForegroundRuleSnapshot(TopActivity(pkg), false, defaults.summary(pkg)).globalRules
                .any { defaults.identities[it]?.isUnifiedGlobalSplash == true })
        // 纳入仅作用于目标应用，不顺开同名更新提示或其它包。
        assertTrue(ForegroundRuleSnapshot(TopActivity("com.tencent.mobileqq"), false,
            manual.summary("com.tencent.mobileqq")).globalRules.all {
                manual.identities[it]?.isUnifiedGlobalSplash == true })
    }

    @Test fun explicitEnableStillRespectsNativePageExclusions() {
        val loaded = loaded(globalProps = "apps:[{id:'com.douban.frodo',enable:false,excludeActivityIds:['.Chat']}],")
        val graph = catalog(loaded, manual = true)
        fun splashAt(activity: String) = ForegroundRuleSnapshot(TopActivity("com.douban.frodo", activity), false,
            graph.summary("com.douban.frodo")).globalRules.filter {
                graph.identities[it]?.isUnifiedGlobalSplash == true }
        assertTrue(splashAt("com.douban.frodo.Home").isNotEmpty())
        assertTrue(splashAt("com.douban.frodo.Chat").isEmpty())
    }

    @Test fun unrelatedGlobalSourceMissCannotStarveWeiboSplashAndRootRetryIsBounded() = runBlocking {
        val pkg = "com.sina.weibo"
        val loaded = GkdNativeLoader.load("""{id:667,name:'test',version:654,globalGroups:[
            {key:0,name:'开屏广告-全局',rules:[{matches:'[text="跳过"]'}]},
            {key:2,name:'更新提示-全局',rules:[{matches:'[text="更新"]'}]}
        ]}""")
        val graph = GkdExecutionCatalog(listOf(loaded.subscription), loaded.global,
            RuleRuntime(now = { 10000L }), { null }, { _, _ -> true })
        val snapshot = ForegroundRuleSnapshot(TopActivity(pkg), false, graph.summary(pkg))
        val queries = arrayListOf<Pair<Int, Int>>()
        val actions = arrayListOf<Int>()
        var roots = 0
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root(): Int { roots++; return 1 }
            override fun appId(node: Int) = pkg
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int): Int? {
                val key = graph.identities.getValue(rule).groupKey!!
                queries.add(key to node)
                return node.takeIf { key == 0 && node == 1 }
            }
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                actions.add(graph.identities.getValue(rule).groupKey!!)
                return ActionResult("clickNode", true)
            }
        }
        queryGkdWithSupplements(MatchWork(1, MatchTimingPolicy(), MatchDiagnostics()) { true },
            graph.tier(snapshot, false), graph.tier(snapshot, true), nodes, 2,
            { true }, { _, _, _ -> }, {}, { rule, _, _ -> rule.trigger() },
            isGlobalSplash = { graph.identities[it]?.isUnifiedGlobalSplash == true })
        assertEquals(listOf(2 to 2, 2 to 1, 0 to 1), queries)
        assertEquals(2, roots)
        assertEquals(listOf(0), actions)
    }

    @Test fun customLabelsExtendOneNativeRuleAndKeepScopeExclusionsAndQuota() {
        val loaded = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        val original = loaded.subscription.globalGroups.first { it.key == 0 }
        fun graph(labels: Set<String>) = GkdExecutionCatalog(listOf(loaded.subscription),
            loaded.byApp.values.flatten() + loaded.global, RuleRuntime(now = { 10000L }),
            { null }, { _, _ -> true }, customSplashLabels = labels)
        val plain = graph(emptySet())
        val custom = graph(setOf("略过", "No thanks"))
        val before = plain.definitions.globalRules.first { it.g.group.key == 0 }
        val after = custom.definitions.globalRules.first { it.g.group.key == 0 }
        assertEquals(before.parameters.actionMaximum, after.parameters.actionMaximum)
        assertEquals(before.parameters.actionCd, after.parameters.actionCd)
        assertEquals(before.parameters.excludeMatches, after.parameters.excludeMatches)
        assertEquals(before.key, after.key)
        assertEquals(before.index, after.index)
        assertEquals(before.anyMatches.size + 1, after.anyMatches.size)
        assertEquals(plain.definitions.globalRules.size, custom.definitions.globalRules.size)
        assertFalse(after.matchActivity("com.tencent.mobileqq"))
        assertFalse(after.matchActivity("com.tencent.mm"))
        val sibling = custom.definitions.globalRules.first { it.g.group.key == 0 && it.key == 1 }
        assertTrue("原生计数共享必须仍绑定到扩展后的组", after.sharesState(sibling))
        assertSame("持久化订阅原文不可被自定义词改写", original, loaded.subscription.globalGroups.first { it.key == 0 })
        assertTrue(original.rules.first().anyMatches.orEmpty().none { it.contains("No thanks", true) })
    }

    @Test fun actualBundledDoubanRequiresManualEnableForGlobalSplash() {
        val loaded = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        val global = loaded.global.filter { it.isUnifiedGlobalSplash }
        assertTrue(global.isNotEmpty())
        assertTrue(global.none { it.matchesGlobalApp("com.douban.frodo", false, false) })
        val catalog = catalog(loaded)
        val snapshot = ForegroundRuleSnapshot(TopActivity("com.douban.frodo"), false,
            catalog.summary("com.douban.frodo"))
        assertTrue(snapshot.activityRules.any { catalog.identities[it]?.category == RuleCategory.SPLASH })
        assertTrue(snapshot.globalRules.none { catalog.identities[it]?.isUnifiedGlobalSplash == true })
        val explicit = catalog(loaded, manual = true)
        assertTrue(ForegroundRuleSnapshot(TopActivity("com.douban.frodo"), false,
            explicit.summary("com.douban.frodo")).globalRules.isNotEmpty())
    }
}
