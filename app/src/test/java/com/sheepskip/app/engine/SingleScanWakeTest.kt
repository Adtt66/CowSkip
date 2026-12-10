package com.sheepskip.app.engine

import org.junit.Assert.*
import org.junit.Test

class SingleScanWakeTest {
    private class Fake {
        var now = 0L
        val queue = linkedMapOf<Runnable, Long>()
        val wake = SingleScanWake({ now }, { task, delay -> queue[task] = now + delay }, { queue.remove(it) })
        fun advance(time: Long) {
            now = time
            while (true) {
                val entry = queue.entries.firstOrNull { it.value <= now } ?: return
                queue.remove(entry.key)
                entry.key.run()
            }
        }
    }

    @Test fun uniqueTailEventAt99msIsExecutedAt100ms() {
        val f = Fake(); var reads = 0
        f.now = 99
        f.wake.request(100) { reads++ }
        assertEquals(0, reads)
        f.advance(100)
        assertEquals(1, reads)
        assertFalse(f.wake.scheduled)
    }

    @Test fun repeatedRequestsDoNotPostponeOrDuplicateEarliestQuery() {
        val f = Fake(); var queries = 0
        f.wake.request(100) { queries++ }
        repeat(20) { f.wake.request(100L + it) { queries++ } }
        assertEquals(1, f.queue.size)
        f.advance(100)
        assertEquals(1, queries)
        f.advance(1000)
        assertEquals(1, queries)
    }

    @Test fun earlierDeadlineReplacesTaskAndOldRunnableCannotCommit() {
        val f = Fake(); var reads = 0
        f.wake.request(1000) { reads += 100 }
        val old = f.queue.keys.single()
        f.wake.request(500) { reads++ }
        old.run()
        assertEquals(0, reads)
        f.advance(500)
        assertEquals(1, reads)
        assertTrue(f.queue.isEmpty())
    }

    @Test fun screenOffClearInvalidatesAlreadyQueuedCallbackAndAllowsNewContextLater() {
        val f = Fake(); var reads = 0
        f.wake.request(100) { reads++ }
        val old = f.queue.keys.single()
        f.wake.clear()
        old.run()
        f.advance(500)
        assertEquals(0, reads)
        f.wake.request(800) { reads++ }
        f.advance(800)
        assertEquals(1, reads)
    }

    @Test fun manyContentEventsDoNotRequeueAndNewInputOnlyExtendsAtDeadline() {
        val f = Fake(); var quietUntil = 1_620L; var scans = 0
        f.wake.requestWhenReady({ quietUntil }, { true }) { scans++ }
        val first = f.queue.keys.single()
        repeat(1_027) { f.wake.requestWhenReady({ quietUntil }, { true }) { scans++ } }
        assertSame(first, f.queue.keys.single())
        quietUntil = 2_100L
        f.advance(1_620)
        assertEquals(2_100L, f.queue.values.single())
        assertEquals(0, scans)
        f.advance(2_100)
        f.advance(30_000)
        assertEquals(1, scans)
        assertTrue(f.queue.isEmpty())
    }

    @Test fun blockedOrCancelledDeferralCannotQueryOrRearm() {
        val f = Fake(); var current = true; var scans = 0
        f.wake.requestWhenReady({ 100L }, { current }) { scans++ }
        current = false
        f.advance(100)
        assertFalse(f.wake.scheduled)
        current = true
        f.wake.requestWhenReady({ 200L }, { current }) { scans++ }
        val stale = f.queue.keys.single()
        f.wake.clear()
        stale.run()
        f.advance(1_000)
        assertEquals(0, scans)
        assertTrue(f.queue.isEmpty())
    }

    @Test fun waitingRulesCauseNoReadUntilTheirEarliestValidDeadline() {
        val f = Fake(); var reads = 0
        val rule = GkdNativeLoader.load("""{id:1,name:'test',version:1,apps:[{id:'test.app',groups:
            {key:1,name:'开屏广告',rules:{matches:'[text="skip"]',actionMaximum:2,actionCd:1000}}}]}""")
            .byApp.getValue("test.app").single()
        rule.wakeAt = 10_000; rule.lastActionAt = 10_000; rule.actionCount = 1
        f.now = 10_100
        val plan = NativeRuleSchedule.state(rule, f.now, true)
        plan.deadline?.let { f.wake.request(it) {
            if (NativeRuleSchedule.state(rule, f.now, true).status == NativeRuleSchedule.Status.READY) reads++
        } }
        f.advance(10_999); assertEquals(0, reads)
        f.advance(11_000); assertEquals(1, reads)
        f.advance(50_000); assertEquals(1, reads)
    }
}
