package com.sheepskip.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleSchedulerWakeContractTest {
    private class Queue {
        var now = 1_000L
        val pending = linkedMapOf<Runnable, Long>()
        val wake = SingleScanWake({ now }, { task, delay -> pending[task] = now + delay }, { pending.remove(it) })

        fun runNext() {
            val next = pending.minByOrNull { it.value } ?: error("没有待执行任务")
            pending.remove(next.key)
            now = maxOf(now, next.value)
            next.key.run()
        }
    }

    @Test fun finalSignalInsideCoalescingWindowIsGuaranteedOnce() {
        val q = Queue()
        var scans = 0
        q.wake.request(1_100L) { scans++ }
        q.now = 1_099L
        repeat(30) { q.wake.request(1_100L) { scans++ } }
        assertEquals(1, q.pending.size)
        assertEquals(1_100L, q.pending.values.single())
        q.runNext()
        assertEquals(1, scans)
        assertFalse(q.wake.scheduled)
        assertTrue(q.pending.isEmpty())
    }

    @Test fun earliestDeadlineReplacesLaterWakeWithoutDuplicatingIt() {
        val q = Queue()
        val scans = arrayListOf<String>()
        q.wake.request(5_000L) { scans.add("late") }
        val stale = q.pending.keys.single()
        q.wake.request(2_000L) { scans.add("early") }
        q.wake.request(3_000L) { scans.add("middle") }
        assertEquals(1, q.pending.size)
        stale.run()
        assertTrue(scans.isEmpty())
        q.runNext()
        assertEquals(listOf("early"), scans)
        assertTrue(q.pending.isEmpty())
    }

    @Test fun stateUpdatesStayOrderedBeforeMergedQuery() {
        val q = Queue()
        val order = arrayListOf<String>()
        var activity = "old"
        q.wake.request(1_100L) { order.add("query:$activity") }
        activity = "new"
        order.add("activity:$activity")
        order.add("input")
        q.wake.request(1_100L) { order.add("duplicate") }
        q.runNext()
        assertEquals(listOf("activity:new", "input", "query:new"), order)
    }

    @Test fun screenOffCancellationMakesAlreadyDequeuedCallbackHarmless() {
        val q = Queue()
        var scans = 0
        q.wake.request(2_000L) { scans++ }
        val alreadyDequeued = q.pending.keys.single()
        q.wake.clear()
        alreadyDequeued.run()
        assertEquals(0, scans)
        assertFalse(q.wake.scheduled)
        assertTrue(q.pending.isEmpty())
        q.now = 2_000L
        q.wake.request(q.now) { scans++ }
        q.runNext()
        assertEquals(1, scans)
    }

    @Test fun ruleReplacementInvalidatesOldTaskEvenAtSameDeadline() {
        val q = Queue()
        val rules = arrayListOf<String>()
        q.wake.request(2_000L) { rules.add("old-rule") }
        val oldTask = q.pending.keys.single()
        q.wake.clear()
        q.wake.request(2_000L) { rules.add("new-rule") }
        oldTask.run()
        assertTrue(rules.isEmpty())
        assertEquals(1, q.pending.size)
        q.runNext()
        assertEquals(listOf("new-rule"), rules)
    }

    @Test fun runningQueryCanRetainOneNewPendingRequest() {
        val q = Queue()
        val scans = arrayListOf<Int>()
        q.wake.request(1_100L) {
            scans.add(1)
            q.wake.request(1_200L) { scans.add(2) }
            q.wake.request(1_200L) { scans.add(3) }
        }
        q.runNext()
        assertEquals(listOf(1), scans)
        assertTrue(q.wake.scheduled)
        assertEquals(1, q.pending.size)
        q.runNext()
        assertEquals(listOf(1, 2), scans)
        assertFalse(q.wake.scheduled)
    }

    @Test fun readyOrNoMatchDoesNotRearmWithoutExplicitStateOrEventRequest() {
        val q = Queue()
        var scans = 0
        q.wake.request(q.now) { scans++ }
        q.runNext()
        q.now = 100_000L
        assertEquals(1, scans)
        assertFalse(q.wake.scheduled)
        assertTrue(q.pending.isEmpty())
    }
}
