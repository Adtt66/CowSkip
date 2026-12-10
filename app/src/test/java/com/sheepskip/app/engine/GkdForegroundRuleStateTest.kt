package com.sheepskip.app.engine

import java.io.File
import java.util.ArrayDeque
import li.gkd.app.matching.ForegroundRuleSnapshot
import li.gkd.app.rule.*
import org.junit.Assert.*
import org.junit.Test

class GkdForegroundRuleStateTest {
    private class Fixture {
        var now = 10_000L
        val cancelled = arrayListOf<ResolvedRule>()
        val runtime = RuleRuntime(now = { now }, cancelPending = { cancelled.add(it) })
        val loaded = GkdNativeLoader.load("""{id:667,name:'test',version:1,
            globalGroups:[{key:0,name:'global',rules:[{matches:'[text="global"]',actionMaximum:1}]}],
            apps:[{id:'app.test',groups:[{key:0,name:'test',rules:[
                {key:0,matches:'[text="limit"]',actionMaximum:1,actionCd:0},
                {key:1,matches:'[text="cooldown"]',actionCd:1000},
                {key:2,matches:'[text="delay"]',actionDelay:800,actionCd:0},
                {key:3,matches:'[text="timeout"]',matchTime:100,actionCd:0},
                {key:4,matches:'[text="never"]',actionMaximum:0},
                {key:5,matches:'[text="match-delay"]',matchDelay:300,actionCd:0}
            ]}]},{id:'app.other',groups:[{key:0,name:'other',rules:[
                {matches:'[text="other"]',actionMaximum:1,actionCd:0}]}]}]}""")
        val catalog = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten() + loaded.global,
            runtime, { null }, { _, _ -> true })
        val state = GkdForegroundRuleState()
        var snapshot = snapshot("app.test")
        fun snapshot(pkg: String) = ForegroundRuleSnapshot(TopActivity(pkg, "$pkg.Home"), false, catalog.summary(pkg))
        fun app(index: Int) = catalog.definitions.appIdToRules.getValue("app.test")[index]
        fun apply(next: ForegroundRuleSnapshot = snapshot, changed: Boolean = false, definitionsChanged: Boolean = false) {
            state.apply(runtime, catalog.definitions, snapshot, next, false, changed, definitionsChanged, now)
            snapshot = next
        }
        init {
            catalog.definitions.appIdToRules.values.flatten().forEach { it.resetState(now) }
            catalog.definitions.globalRules.forEach { it.resetState(now) }
            cancelled.clear()
        }
    }

    @Test fun wakeResetsQuotaCooldownDelayAndExpiredWindowWithNativeReset() {
        val f = Fixture()
        f.app(0).trigger()
        f.app(1).trigger()
        assertTrue(f.app(2).checkDelay())
        f.now += 200
        assertEquals(RuleStatus.ActionLimitReached, f.app(0).status)
        assertEquals(RuleStatus.Cooldown, f.app(1).status)
        assertEquals(RuleStatus.ActionDelay, f.app(2).status)
        assertEquals(RuleStatus.MatchTimeout, f.app(3).status)
        f.state.screenOn()
        f.apply()
        for (index in 0..3) assertEquals("index=$index", RuleStatus.Ready, f.app(index).status)
        assertEquals(RuleStatus.ActionLimitReached, f.app(4).status)
        assertEquals(RuleStatus.MatchDelay, f.app(5).status)
        assertEquals(f.now, f.runtime.appChangeTime)
        assertTrue(f.cancelled.containsAll(f.snapshot.appRules))
        assertTrue(f.app(2).checkDelay()) // a new match starts a fresh actionDelay
    }

    @Test fun genericResumeAndUnchangedReloadDoNotGrantQuota() {
        val f = Fixture()
        f.app(0).trigger()
        f.now += 10
        f.apply()
        f.apply(definitionsChanged = true)
        assertEquals(RuleStatus.ActionLimitReached, f.app(0).status)
        assertTrue(f.cancelled.isEmpty())
        assertEquals(0L, f.runtime.appChangeTime)
    }

    @Test fun wakeIntentWaitsWhilePaymentOrSilentModePreventsConfirmation() {
        val f = Fixture()
        f.app(0).trigger()
        f.state.screenOn()
        f.now += 5000
        assertTrue(f.state.screenResetPending)
        assertEquals(RuleStatus.ActionLimitReached, f.app(0).status)
        assertTrue(f.cancelled.isEmpty())
        f.apply()
        assertEquals(RuleStatus.Ready, f.app(0).status)
        assertFalse(f.state.screenResetPending)
    }

    @Test fun confirmedWakeConsumedOnceEvenWithRepeatedRootConfirmations() {
        val f = Fixture()
        f.state.screenOn()
        f.apply()
        f.app(0).trigger()
        f.cancelled.clear()
        repeat(10) { f.apply() }
        assertEquals(RuleStatus.ActionLimitReached, f.app(0).status)
        assertTrue(f.cancelled.isEmpty())
    }

    @Test fun wakeResetsGlobalAndPreviousAndNextAppButLeavesUnrelatedAppAlone() {
        val f = Fixture()
        val global = f.catalog.definitions.globalRules.single()
        val other = f.catalog.definitions.appIdToRules.getValue("app.other").single()
        global.trigger(); other.trigger(); f.app(0).trigger()
        f.state.screenOn()
        f.apply()
        assertEquals(RuleStatus.Ready, global.status)
        assertEquals(RuleStatus.ActionLimitReached, other.status)
        f.state.screenOn()
        f.apply(f.snapshot("app.other"))
        assertEquals(RuleStatus.Ready, other.status)
        assertEquals(RuleStatus.Ready, f.app(0).status)
    }

    @Test fun repeatedUnlockNotificationsOnlyResetOnceAndLaterWakeResetsAgain() {
        val f = Fixture()
        val tasks = ArrayDeque<Runnable>()
        val screen = ScreenTransitionState({ tasks.add(it) }) { on, _ -> if (on) f.state.screenOn() }
        repeat(1000) { screen.submit(true) }
        while (tasks.isNotEmpty()) tasks.removeFirst().run()
        f.apply()
        f.app(0).trigger()
        repeat(1000) { screen.submit(true) }
        assertTrue(tasks.isEmpty())
        f.apply()
        assertEquals(RuleStatus.ActionLimitReached, f.app(0).status)
        screen.submit(false); screen.submit(true)
        while (tasks.isNotEmpty()) tasks.removeFirst().run()
        f.apply()
        assertEquals(RuleStatus.Ready, f.app(0).status)
    }

    @Test fun wakePreservesUpstreamLastTriggerBookkeepingRatherThanInventingAReset() {
        val f = Fixture()
        f.app(0).trigger()
        val triggerTime = f.runtime.lastTriggerTime
        f.now += 20
        f.state.screenOn()
        f.apply()
        assertSame(f.app(0), f.runtime.lastTriggerRule)
        assertEquals(triggerTime, f.runtime.lastTriggerTime)
    }

    @Test fun productionWakeIsMarkedBeforePaymentSilentGatesButGenericResumeDoesNotMarkIt() {
        val engine = File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        val screen = engine.substring(engine.indexOf("private fun applyScreenState("), engine.indexOf("fun screenAwake()"))
        assertTrue(screen.indexOf("screenTransitions.isCurrent(revision)") < screen.indexOf("gkdHost.screenOn()"))
        assertTrue(screen.indexOf("gkdHost.screenOn()") < screen.indexOf("if (paymentSuspended || settings.silentMode)"))
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        val resume = host.substring(host.indexOf("    fun resume()"), host.indexOf("    fun pause()"))
        assertFalse(resume.contains("foregroundState.screenOn()"))
        assertTrue(host.contains("foregroundState.apply(runtime, currentCatalog.definitions"))
        assertTrue(host.contains("foregroundState.screenResetPending) input.invalidatePage()"))
    }
}
