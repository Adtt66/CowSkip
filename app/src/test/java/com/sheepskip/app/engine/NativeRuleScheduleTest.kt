package com.sheepskip.app.engine

import org.junit.Assert.*
import org.junit.Test

class NativeRuleScheduleTest {
    private fun rules(body: String): List<Rule> = GkdNativeLoader.load("""{id:1,name:'schedule',version:1,
        apps:[{id:'test.app',groups:{key:1,name:'开屏广告',resetMatch:'app',rules:[$body]}}]}""")
        .byApp.getValue("test.app").also { list -> list.forEach { it.wakeAt = 10_000L } }
    private fun state(rule: Rule, now: Long, pre: Boolean = true) = NativeRuleSchedule.state(rule, now, pre)

    @Test fun sameRuleCanTryTwiceAtCooldownButStopsAtMaximum() {
        val r = rules("{matches:'[text=\"skip\"]',actionMaximum:2,actionCd:1000}").single()
        assertEquals(NativeRuleSchedule.Status.READY, state(r, 10_000).status)
        r.actionCount++; r.lastActionAt = 10_000
        assertEquals(NativeRuleSchedule.State(NativeRuleSchedule.Status.COOLDOWN, 11_000), state(r, 10_001))
        assertEquals(NativeRuleSchedule.Status.READY, state(r, 11_000).status)
        r.actionCount++; r.lastActionAt = 11_000
        assertEquals(NativeRuleSchedule.State(NativeRuleSchedule.Status.LIMIT), state(r, 11_001))
    }

    @Test fun independentRuleReadyWhileFirstCoolsAndChainWaitsForSuccessfulIdentity() {
        val list = rules("""{key:1,matches:'[text="a"]',actionCd:1000},
            {key:2,matches:'[text="b"]'}, {key:3,preKeys:[1],matches:'[text="c"]'}""")
        list[0].lastActionAt = 10_000
        assertEquals(NativeRuleSchedule.Status.COOLDOWN, state(list[0], 10_100).status)
        assertEquals(NativeRuleSchedule.Status.READY, state(list[1], 10_100).status)
        assertEquals(NativeRuleSchedule.Status.PREREQUISITE,
            state(list[2], 10_100, NativeRuleRuntime.prerequisiteReady(list[2], null, list)).status)
        assertEquals(NativeRuleSchedule.Status.READY,
            state(list[2], 10_100, NativeRuleRuntime.prerequisiteReady(list[2], list[0], list)).status)
    }

    @Test fun cooldownBeyondMatchTimeHasNoWakeAndAtExpiryIsStillEligible() {
        val r = rules("{matches:'[text=\"skip\"]',matchTime:500,actionCd:1000}").single()
        r.lastActionAt = 10_000
        assertEquals(NativeRuleSchedule.State(NativeRuleSchedule.Status.COOLDOWN), state(r, 10_001))
        assertEquals(NativeRuleSchedule.Status.TIMEOUT, state(r, 10_501).status)
        r.lastActionAt = 0
        assertEquals(NativeRuleSchedule.Status.READY, state(r, 10_500).status)
    }

    @Test fun matchAndActionDelaysHaveExactDeadlineAndNoDeadlineAfterExpiry() {
        val r = rules("{matches:'[text=\"skip\"]',matchDelay:200,matchTime:500,actionCd:0}").single()
        assertEquals(NativeRuleSchedule.State(NativeRuleSchedule.Status.MATCH_DELAY, 10_200), state(r, 10_199))
        assertEquals(NativeRuleSchedule.State(NativeRuleSchedule.Status.ACTION_DELAY, 10_400),
            NativeRuleSchedule.state(r, 10_200, true, 10_400))
        assertNull(NativeRuleSchedule.state(r, 10_200, true, 10_800).deadline)
        assertEquals(NativeRuleSchedule.Status.READY, NativeRuleSchedule.state(r, 10_400, true, 10_400).status)
    }

    @Test fun nullAndZeroMaximumStayDistinctAndZeroCooldownDoesNotInventDeadline() {
        val list = rules("""{matches:'[text="a"]',actionCd:0},
            {matches:'[text="b"]',actionMaximum:0}""")
        list[0].actionCount = 100
        list[0].lastActionAt = 10_000
        assertEquals(NativeRuleSchedule.State(NativeRuleSchedule.Status.READY), state(list[0], 10_000))
        assertEquals(NativeRuleSchedule.State(NativeRuleSchedule.Status.LIMIT), state(list[1], 10_000))
    }

    @Test fun sharedCountAndCooldownAreReadFromAlreadyBoundCells() {
        val list = rules("""{key:1,matches:'[text="a"]',actionMaximum:2,actionCd:700},
            {key:2,actionMaximumKey:1,actionCdKey:1,matches:'[text="b"]'}""")
        list[0].actionCount = 1; list[0].lastActionAt = 10_000
        assertEquals(NativeRuleSchedule.State(NativeRuleSchedule.Status.COOLDOWN, 10_700), state(list[1], 10_100))
        list[0].actionCount = 2
        assertEquals(NativeRuleSchedule.Status.LIMIT, state(list[1], 10_700).status)
        list[0].resetActionQuota()
        assertEquals(NativeRuleSchedule.Status.READY, state(list[1], 10_700).status)
    }

    @Test fun prerequisiteWinsOverTimeoutButItsSuccessCannotReviveExpiredRule() {
        val (first, next) = rules("""{key:1,matches:'[text="first"]'},
            {key:2,matches:'[text="next"]',preKeys:[1],matchDelay:200,matchTime:0,actionCd:0,actionMaximum:1}""")
        val pending = NativeRuleSchedule.State(NativeRuleSchedule.Status.PREREQUISITE)
        assertEquals(pending, state(next, 10_199, false))
        assertEquals(pending, state(next, 10_201, false))
        assertNull(NativeRuleSchedule.nextDeadline(listOf(pending), 10_201))
        assertTrue(NativeRuleRuntime.prerequisiteReady(next, first, listOf(first, next)))
        assertEquals(NativeRuleSchedule.Status.MATCH_DELAY, state(next, 10_199).status)
        assertEquals(NativeRuleSchedule.Status.READY, state(next, 10_200).status)
        assertEquals(NativeRuleSchedule.State(NativeRuleSchedule.Status.TIMEOUT), state(next, 10_201))
        next.actionCount = 1
        assertEquals(NativeRuleSchedule.State(NativeRuleSchedule.Status.LIMIT), state(next, 10_201, false))
    }

    @Test fun earliestDeadlineExcludesReadyTerminalAndPastStates() {
        val states = listOf(
            NativeRuleSchedule.State(NativeRuleSchedule.Status.READY, 10_001),
            NativeRuleSchedule.State(NativeRuleSchedule.Status.LIMIT, 10_002),
            NativeRuleSchedule.State(NativeRuleSchedule.Status.TIMEOUT, 10_003),
            NativeRuleSchedule.State(NativeRuleSchedule.Status.PREREQUISITE, 10_004),
            NativeRuleSchedule.State(NativeRuleSchedule.Status.MATCH_DELAY, 9_999),
            NativeRuleSchedule.State(NativeRuleSchedule.Status.COOLDOWN, 10_000),
            NativeRuleSchedule.State(NativeRuleSchedule.Status.ACTION_DELAY, 10_400),
            NativeRuleSchedule.State(NativeRuleSchedule.Status.MATCH_DELAY, 10_200),
        )
        assertEquals(10_200L, NativeRuleSchedule.nextDeadline(states, 10_000))
        assertNull(NativeRuleSchedule.nextDeadline(states, 10_400))
        assertNull(NativeRuleSchedule.nextDeadline(emptyList(), 10_000))
    }

    @Test fun longMatchDelayAndCooldownKeepTheirOwnDeadlineBeyondFollowUpWindow() {
        val r = rules("{matches:'[text=\"skip\"]',matchDelay:5000,actionCd:5000,actionMaximum:2}").single()
        assertEquals(15_000L, state(r, 10_000).deadline)
        assertEquals(NativeRuleSchedule.Status.READY, state(r, 15_000).status)
        r.actionCount++; r.lastActionAt = 15_000
        assertEquals(20_000L, state(r, 15_001).deadline)
        assertEquals(NativeRuleSchedule.Status.READY, state(r, 20_000).status)
    }

    @Test fun noneExecutionOpensItsSuccessorWithoutChangingItsOwnQuotaRules() {
        val list = rules("""{key:1,action:'none',matches:'[text="evidence"]',actionCd:0,actionMaximum:1},
            {key:2,preKeys:[1],matches:'[text="next"]',actionCd:0}""")
        val first = list[0]
        assertEquals(ActionKind.NONE, first.actionKind)
        assertEquals(NativeRuleSchedule.Status.READY, state(first, 10_000).status)
        first.actionCount++
        first.lastActionAt = 10_000
        assertEquals(NativeRuleSchedule.Status.LIMIT, state(first, 10_000).status)
        assertEquals(NativeRuleSchedule.Status.READY, state(list[1], 10_000,
            NativeRuleRuntime.prerequisiteReady(list[1], first, list)).status)
        assertNull(NativeRuleSchedule.nextDeadline(list.map { state(it, 10_000) }, 10_000))
    }

    @Test fun alternativesShareCooldownAndQuotaAfterResetWithoutSharingSuccessorIdentity() {
        val list = rules("""{key:1,anyMatches:['[text="a"]','[text="b"]'],actionMaximum:1,actionCd:500},
            {key:2,preKeys:[1],matches:'[text="next"]'}""")
        val (first, alternate, next) = list
        first.actionCount++; first.lastActionAt = 10_000
        assertEquals(NativeRuleSchedule.Status.LIMIT, state(alternate, 10_100).status)
        assertTrue(NativeRuleRuntime.prerequisiteReady(next, alternate, list))
        alternate.resetActionQuota()
        assertEquals(NativeRuleSchedule.State(NativeRuleSchedule.Status.COOLDOWN, 10_500), state(first, 10_100))
        assertEquals(NativeRuleSchedule.Status.READY, state(alternate, 10_500).status)
        assertFalse(NativeRuleRuntime.sameExecution(first, next))
    }

    private class ScanQueue {
        var now = 10_000L
        val pending = linkedMapOf<Runnable, Long>()
        val requests = RuleScanRequests({ now }, { task, delay -> pending[task] = now + delay }, { pending.remove(it) })
        fun runNext() {
            val next = pending.minByOrNull { it.value } ?: error("没有待执行任务")
            pending.remove(next.key)
            now = maxOf(now, next.value)
            next.key.run()
        }
    }

    @Test fun mergedRequestsKeepLatestSignalAtOneHundredMillisecondBoundary() {
        val q = ScanQueue()
        val calls = arrayListOf<String>()
        q.requests.request { calls.add("first") }
        q.runNext()
        q.now = 10_001
        q.requests.request { calls.add("old") }
        q.now = 10_099
        q.requests.request { calls.add("final") }
        assertEquals(1, q.pending.size)
        assertEquals(10_100L, q.pending.values.single())
        q.runNext()
        assertEquals(listOf("first", "final"), calls)
        assertFalse(q.requests.scheduled)
    }

    @Test fun continuousSignalsCannotPostponeTheOnlyPendingQuery() {
        val q = ScanQueue()
        var value = -1
        q.requests.request { value = 0 }
        q.runNext()
        for (index in 1..99) {
            q.now = 10_000L + index
            q.requests.request { value = index }
        }
        assertEquals(1, q.pending.size)
        assertEquals(10_100L, q.pending.values.single())
        q.runNext()
        assertEquals(99, value)
        assertTrue(q.pending.isEmpty())
    }

    @Test fun screenOffOrRuleChangeClearsPendingAndInvalidatesDequeuedCallback() {
        val q = ScanQueue()
        val calls = arrayListOf<String>()
        q.requests.request { calls.add("old") }
        val obsolete = q.pending.keys.single()
        q.requests.clear()
        q.requests.request { calls.add("current") }
        obsolete.run()
        assertTrue(calls.isEmpty())
        assertEquals(1, q.pending.size)
        q.runNext()
        assertEquals(listOf("current"), calls)
    }

    @Test fun requestDuringExecutionIsRetainedAndUsesSameMergeInterval() {
        val q = ScanQueue()
        val calls = arrayListOf<Int>()
        q.requests.request {
            calls.add(1)
            q.requests.request { calls.add(2) }
            q.requests.request { calls.add(3) }
        }
        q.runNext()
        assertEquals(listOf(1), calls)
        assertEquals(10_100L, q.pending.values.single())
        q.runNext()
        assertEquals(listOf(1, 3), calls)
        assertTrue(q.pending.isEmpty())
    }

    @Test fun readyZeroCooldownAndNoMatchNeverScheduleTheirOwnQuery() {
        val q = ScanQueue()
        val r = rules("{matches:'[text=\"skip\"]',actionCd:0}").single()
        var queries = 0
        q.requests.request {
            queries++
            assertEquals(NativeRuleSchedule.Status.READY, state(r, q.now).status)
            assertNull(NativeRuleSchedule.nextDeadline(listOf(state(r, q.now)), q.now))
        }
        q.runNext()
        q.now += 100_000
        assertEquals(1, queries)
        assertFalse(q.requests.scheduled)
        assertTrue(q.pending.isEmpty())
    }
}
