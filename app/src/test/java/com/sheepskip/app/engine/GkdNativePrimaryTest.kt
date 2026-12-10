package com.sheepskip.app.engine

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import li.gkd.app.matching.ForegroundRuleSnapshot
import li.gkd.app.matching.MatchWork
import li.gkd.app.matching.diagnostics.MatchDiagnostics
import li.gkd.app.matching.input.*
import li.gkd.app.matching.query.*
import li.gkd.app.model.ActionResult
import li.gkd.app.rule.*
import org.junit.Assert.*
import org.junit.Test

class GkdNativePrimaryTest {
    private val now = 10_000L
    private fun model(id: String = "brand", action: ActionKind = ActionKind.CLICK) = Rule(id,
        RuleSource.GKD, RuleCategory.SPLASH, "app.test", "[text=\"skip\"]", groupName = "全屏品牌广告", actionKind = action)
    private fun catalog(rawRule: String, supplements: List<Rule> = listOf(model())): GkdExecutionCatalog {
        val raw = """{id:667,name:'test',version:1,apps:[{id:'app.test',groups:[{key:0,name:'开屏广告-test',rules:[$rawRule]}]}]}"""
        val loaded = GkdNativeLoader.load(raw)
        val builtin = supplements.filterNot(GkdSupplementRules::isUserLocal)
        val local = supplements.filter(GkdSupplementRules::isUserLocal)
        return GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            RuleRuntime(now = { now }), { null }, { _, _ -> true },
            nativeDocuments = listOfNotNull(
                builtin.takeIf { it.isNotEmpty() }?.let { GkdRuleDocument.load(GkdRuleDocument.fromModels(it,
                    GkdRuleDocument.BUILTIN_ID, "brand"), RuleSource.GKD) },
                local.takeIf { it.isNotEmpty() }?.let { GkdRuleDocument.load(GkdRuleDocument.fromModels(it)) }))
    }

    private fun runQuery(raw: String = "{matches:'[text=\"ad\"]'}", hit: Boolean = false,
        result: Boolean = true, incomplete: Boolean = false, missingRoot: Boolean = false,
        source: Int? = null, forced: Boolean = false): List<String> = runBlocking {
        val catalog = catalog(raw)
        val snapshot = ForegroundRuleSnapshot(TopActivity("app.test"), false, catalog.summary("app.test"))
        val calls = arrayListOf<String>()
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root(): Int? = if (missingRoot) null else 1
            override fun appId(node: Int) = "app.test"
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int): Int? {
                if (!catalog.isSupplement(rule) && incomplete) throw MatchQueryIncomplete(MatchQueryIncompleteReason.ChildUnavailable)
                return if (catalog.isSupplement(rule) || hit) node else null
            }
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                calls.add(if (catalog.isSupplement(rule)) "brand" else "gkd")
                return ActionResult("clickNode", result)
            }
        }
        queryGkdWithSupplements(MatchWork(1, MatchTimingPolicy(), MatchDiagnostics()) { true },
            catalog.tier(snapshot, false), catalog.tier(snapshot, true), nodes, source,
            { true }, { _, _, _ -> }, {}, { r, _, _ -> r.trigger() }, forced = forced)
        calls
    }

    @Test fun nativeForcedFollowUpDoesNotTurnIntoAnUnboundedNormalQuery() {
        assertTrue(runQuery(hit = true, forced = true).isEmpty())
        assertEquals(listOf("gkd"), runQuery("{forcedTime:20000,matches:'[text=\"ad\"]'}", hit = true, forced = true))
    }

    @Test fun nativeSuccessDoesNotRunBrandAfterward() { assertEquals(listOf("gkd"), runQuery(hit = true)) }
    @Test fun nativeFalseActionStillOwnsChain() { assertEquals(listOf("gkd"), runQuery(hit = true, result = false)) }
    @Test fun completedNormalMissCanRunSupplement() { assertEquals(listOf("brand"), runQuery()) }
    @Test fun sourceSubtreeMissMustBeConfirmedAtRootBeforeSupplement() {
        assertEquals(listOf("brand"), runQuery(source = 1))
        assertTrue(runQuery(source = 1, missingRoot = true).isEmpty())
        assertTrue(runQuery(source = 1, incomplete = true).isEmpty())
    }
    @Test fun unavailableRootCannotRunSupplement() { assertTrue(runQuery(missingRoot = true).isEmpty()) }
    @Test fun incompleteReadCannotRunSupplement() { assertTrue(runQuery(incomplete = true).isEmpty()) }
    @Test fun matchDelayCannotBeBypassedByBrand() {
        assertTrue(runQuery("{matchDelay:20000,matches:'[text=\"ad\"]'}").isEmpty())
    }
    @Test fun actionDelayCannotBeBypassedByBrand() {
        assertTrue(runQuery("{actionDelay:800,matches:'[text=\"ad\"]'}", hit = true).isEmpty())
    }

    @Test fun supplementalDefinitionsKeepHistoricalIdsButUseNativeStateAndActions() {
        val rules = listOf(model("tap"), model("back", ActionKind.BACK), model("swipe", ActionKind.SWIPE_LEFT))
        val catalog = catalog("{matches:'[text=\"ad\"]'}", rules)
        val snapshot = ForegroundRuleSnapshot(TopActivity("app.test"), false, catalog.summary("app.test"))
        val native = catalog.tier(snapshot, true).currentRules
        assertEquals(listOf("tap", "back", "swipe"), native.map { catalog.identities.getValue(it).id })
        assertEquals(listOf("click", "back", "swipe"), native.map { it.parameters.action })
        assertEquals(3, native.map { it.executionIdentity }.distinct().size)
        assertTrue(native[2].parameters.swipeArg!!.start.x!!.contains("0.85"))
    }

    @Test fun unsupportedLegacyBlindCoordinatesAreSuspendedNotSilentlyReplayed() {
        val result = GkdSupplementRules.load(listOf(model(), model("coord").copy(coordPoint = .9f to .1f),
            model("budget").copy(groupMax = 2)))
        assertEquals(listOf("coord", "budget"), result.suspendedIds)
        assertEquals(1, result.subscription.apps.single().groups.single().rules.size)
    }

    @Test fun customExplicitZeroCooldownAndMaximumRemainZero() {
        val loaded = GkdSupplementRules.load(listOf(model().copy(nativeActionCdMs = 0, nativeActionMaximum = 0)))
        val raw = loaded.subscription.apps.single().groups.single().rules.single()
        assertEquals(0L, raw.actionCd)
        assertEquals(0, raw.actionMaximum)
    }

    @Test fun allBundledBrandDefinitionsTranslateAndCompileWithoutPerAppPatches() {
        val loaded = GkdRuleDocument.load(GkdRuleDocument.parse(File("src/main/assets/rules_brand.json").readText()), RuleSource.GKD)
        assertEquals(62, loaded.models.size)
        assertEquals(62, loaded.subscription.apps.sumOf { a -> a.groups.sumOf { it.rules.size } })
        loaded.subscription.apps.forEach { a -> a.groups.forEach { assertNull(it.validationError) } }
        assertEquals(62, loaded.models.map { it.id }.distinct().size)
        val cmcc = loaded.models.single { it.id == "brand_cmcc_splash_video_pos" }
        assertNotNull(cmcc.position)
        assertEquals("width*0.13", cmcc.position!!.right)
    }

    @Test fun duplicateSupplementMatchesDispatchOnlyOneActionPerPass() = runBlocking {
        val catalog = catalog("{matches:'[text=\"ad\"]'}", listOf(model("one"), model("two")))
        val snapshot = ForegroundRuleSnapshot(TopActivity("app.test"), false, catalog.summary("app.test"))
        val actions = arrayListOf<String>()
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root() = 1
            override fun appId(node: Int) = "app.test"
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int) = node.takeIf { catalog.isSupplement(rule) }
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                actions.add(catalog.identities.getValue(rule).id)
                return ActionResult("clickNode", true)
            }
        }
        queryGkdWithSupplements(MatchWork(1, MatchTimingPolicy(), MatchDiagnostics()) { true },
            catalog.tier(snapshot, false), catalog.tier(snapshot, true), nodes, null,
            { true }, { _, _, _ -> }, {}, { r, _, _ -> r.trigger() })
        assertEquals(listOf("one"), actions)
    }

    @Test fun nativeInputMethodFilterKeepsSettingsPagesAndHostEvents() {
        val reducer = MatchInputReducer(ForegroundIdentity("host"))
        fun accept(pkg: String, full: Boolean, records: Int = 0) = reducer.acceptEvent(
            MatchEventKey(MatchEventKind.WindowState, pkg, "View"), true, "own", false, "ime", "host",
            10000, 10000, true, records, 0, full, MatchTimingPolicy(), now, now)
        assertEquals(MatchEventDecision.InputMethodEvent, accept("ime", false))
        assertEquals(MatchEventDecision.EventAccepted, accept("ime", true))
        assertEquals(MatchEventDecision.EventAccepted, accept("ime", false, 1))
        assertEquals(MatchEventDecision.EventAccepted, accept("host", false))
    }

    @Test fun bundledAndUserLocalSameGroupAndKeyNeverSharePrerequisites() {
        val brand = listOf(model("brand0").copy(key = 0), model("brand1").copy(key = 1, preKeys = listOf(0)))
        val user = listOf(model("user0").copy(source = RuleSource.USER, key = 0),
            model("user1").copy(source = RuleSource.USER, key = 1, preKeys = listOf(0)))
        val catalog = catalog("{matches:'[text=\"ad\"]'}", brand + user)
        val rules = catalog.summary("app.test").appIdToRules.getValue("app.test").associateBy { catalog.identities.getValue(it).id }
        assertNotEquals(rules.getValue("brand0").subsItem.id, rules.getValue("user0").subsItem.id)
        rules.getValue("brand0").trigger()
        assertEquals(RuleStatus.Ready, rules.getValue("brand1").status)
        assertEquals(RuleStatus.PrerequisitePending, rules.getValue("user1").status)
        rules.getValue("user0").trigger()
        assertEquals(RuleStatus.Ready, rules.getValue("user1").status)
        assertEquals(RuleStatus.PrerequisitePending, rules.getValue("brand1").status)
    }

    @Test fun supplementIdentitySurvivesUnrelatedGroupAndRuleInsertion() {
        fun identity(extra: List<Rule>): String {
            val catalog = catalog("{matches:'[text=\"ad\"]'}", extra + model("stable"))
            return catalog.summary("app.test").appIdToRules.getValue("app.test")
                .single { catalog.identities.getValue(it).id == "stable" }.matchIdentity()
        }
        assertEquals(identity(emptyList()), identity(listOf(model("new-group").copy(groupName = "another"))))
        assertEquals(identity(emptyList()), identity(listOf(model("new-rule"))))
    }

    @Test fun lifecycleRecoveryUsesNativeOneShotAndRecordingUsesWindowOwner() {
        val engine = File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        val screen = engine.substring(engine.indexOf("private fun applyScreenState"), engine.indexOf("fun screenAwake"))
        assertTrue(screen.contains("gkdHost.screenOn()"))
        assertTrue(screen.indexOf("gkdHost.screenOn()") < screen.indexOf("val pkg = topAppWindowPkg()"))
        val payment = engine.substring(engine.indexOf("fun setPaymentQuiet"), engine.indexOf("fun onRulesChanged"))
        assertTrue(payment.contains("gkdHost.resume()"))
        assertTrue(engine.contains("gkdHost.captureActivity(pkg, info.windowId)"))
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        val resume = host.substring(host.indexOf("    fun resume()"), host.indexOf("    fun pause()"))
        assertTrue(resume.contains("prepareCatalog(pkg)"))
        assertTrue(resume.contains("requestRoot()"))
        assertFalse(resume.contains("delay("))
        assertTrue(host.contains("definitionGeneration !== expectedGeneration"))
    }

    @Test fun nativeSessionDisablesAllLegacyScanAndDispatchEntrypoints() {
        val source = File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        for (entry in listOf("private fun requestScan(", "private fun run(", "fun onWindowStateChanged(",
                "fun onContentChanged(", "fun onWindowsChanged(", "private fun execute(", "private fun doAction(")) {
            val start = source.indexOf(entry)
            assertTrue(entry, start >= 0)
            val end = source.indexOf("\n    }", start)
            assertTrue(entry, source.substring(start, end).contains("if (GkdExecutionHost.READY_FOR_DEVICE) return"))
        }
        assertTrue(source.contains("GkdServiceEventQueue<NativeServiceEvent>(64"))
        val service = File("src/main/java/com/sheepskip/app/SkipService.kt").readText()
        val nativeEntry = service.substring(service.indexOf("if (com.sheepskip.app.engine.GkdExecutionHost.READY_FOR_DEVICE"),
            service.indexOf("        when (event.eventType)", service.indexOf("if (com.sheepskip.app.engine.GkdExecutionHost.READY_FOR_DEVICE")))
        assertTrue(nativeEntry.contains("e.enqueueNativeEvent(event)"))
        assertFalse(nativeEntry.contains("e.post"))
    }

    @Test fun paymentGuardIsWiredAtAllActualPlatformDispatchBoundaries() {
        val actions = File("src/main/java/li/gkd/app/matching/action/ActionPerformer.kt").readText()
        for (label in listOf("performAction:CLICK", "performAction:LONG_CLICK")) {
            val end = actions.indexOf(label)
            assertTrue(label, end >= 0 && actions.substring((end - 120).coerceAtLeast(0), end).contains("checkGkdActionGuard()"))
        }
        val gesture = File("src/main/java/li/gkd/app/matching/action/A11yGestures.kt").readText()
        assertTrue(gesture.indexOf("checkGkdActionGuard()") < gesture.indexOf("val finished ="))
        val back = File("src/main/java/li/gkd/app/matching/action/AndroidGlobalActions.kt").readText()
        assertTrue(back.indexOf("checkGkdActionGuard()") < back.indexOf("?.performGlobalAction"))
    }

    @Test fun paymentGuardRechecksEveryPhysicalOperationWithoutImeBlanketGate() = runBlocking {
        var allowed = true
        var dispatched = 0
        withContext(GkdActionGuard { allowed }) {
            checkGkdActionGuard(); dispatched++ // node click
            allowed = false // payment became protected before fallback gesture
            try { checkGkdActionGuard(); dispatched++; fail("Gesture must not dispatch") }
            catch (_: CancellationException) { }
        }
        assertEquals(1, dispatched)
    }
}
