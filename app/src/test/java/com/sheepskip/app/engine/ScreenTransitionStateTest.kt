package com.sheepskip.app.engine

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.ArrayDeque

class ScreenTransitionStateTest {
    private class Fixture {
        val queue = ArrayDeque<Runnable>()
        val applied = mutableListOf<Pair<Boolean, Long>>()
        val state = ScreenTransitionState({ queue.addLast(it) }) { on, revision ->
            applied.add(on to revision)
        }
        fun drain() { while (queue.isNotEmpty()) queue.removeFirst().run() }
    }

    @Test fun startsPausedUntilServiceHasAppliedMask() {
        val f = Fixture()
        assertFalse(f.state.interactive)
        assertFalse(f.state.isCurrent(0))
        assertTrue(f.queue.isEmpty())
    }

    @Test fun repeatedUnlockSignalsScheduleOnlyOneWake() {
        val f = Fixture()
        repeat(1000) { f.state.submit(true) }
        assertEquals(1, f.queue.size)
        f.drain()
        assertEquals(listOf(true to 1L), f.applied)
        f.state.submit(true)
        assertTrue(f.queue.isEmpty())
    }

    @Test fun rapidOnThenOffNeverRunsStaleWake() {
        val f = Fixture()
        f.state.submit(true)
        f.state.submit(false)
        assertFalse(f.state.interactive)
        assertEquals(1, f.queue.size)
        f.drain()
        assertEquals(listOf(false to 2L), f.applied)
    }

    @Test fun thousandRapidTogglesHaveBoundedBacklogAndLatestStateWins() {
        val f = Fixture()
        repeat(1000) {
            f.state.submit(true)
            f.state.submit(false)
            assertEquals(1, f.queue.size)
        }
        f.state.submit(true)
        f.drain()
        assertEquals(listOf(true to 2001L), f.applied)
    }

    @Test fun offInvalidatesRunningReadImmediatelyBeforeQueueDrains() {
        val f = Fixture()
        f.state.submit(true)
        f.drain()
        val readRevision = f.state.revision
        assertTrue(f.state.isCurrent(readRevision))
        f.state.submit(false)
        assertFalse(f.state.isCurrent(readRevision))
        assertEquals(1, f.queue.size)
    }

    @Test fun offThenOnStillRejectsPreSleepRead() {
        val f = Fixture()
        f.state.submit(true)
        f.drain()
        val readRevision = f.state.revision
        f.state.submit(false)
        f.state.submit(true)
        assertTrue(f.state.interactive)
        assertFalse(f.state.isCurrent(readRevision))
        f.drain()
        assertTrue(f.state.isCurrent(f.state.revision))
    }

    @Test fun newTransitionDuringDrainSchedulesOneSuccessor() {
        val queue = ArrayDeque<Runnable>()
        val applied = mutableListOf<Boolean>()
        lateinit var state: ScreenTransitionState
        state = ScreenTransitionState({ queue.addLast(it) }) { on, _ ->
            applied.add(on)
            if (on) state.submit(false)
        }
        state.submit(true)
        queue.removeFirst().run()
        assertFalse(state.interactive)
        assertEquals(1, queue.size)
        queue.removeFirst().run()
        assertEquals(listOf(true, false), applied)
        assertTrue(queue.isEmpty())
    }

    @Test fun noTimerOrBackgroundPollingInTransitionQueue() {
        val source = File("src/main/java/com/sheepskip/app/engine/ScreenTransitionState.kt").readText()
        assertFalse(source.contains("postDelayed"))
        assertFalse(source.contains("Thread("))
        assertFalse(source.contains("Timer("))
        assertFalse(source.contains("WakeLock"))
    }

    @Test fun engineUsesMaskAdmissionAndInvalidatesReadsAcrossSleep() {
        val source = File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        assertTrue(source.contains("screenTransitions = ScreenTransitionState"))
        assertTrue(source.contains("scanScreenRevision = screenTransitions.revision"))
        assertTrue(source.contains("screenTransitions.isCurrent(scanScreenRevision)"))
        assertTrue(source.contains("?.screenWorkAllowed ?: true"))
        assertTrue(source.contains("requestScreenReconcile(\"window-paused\")"))
        assertTrue(source.contains("requestScreenReconcile(\"content-paused\")"))
        assertTrue(source.contains("requestScreenReconcile(\"windows-paused\")"))
        val start = source.indexOf("fun screenAwake()")
        val end = source.indexOf("private var gateSig", start)
        val powerBody = source.substring(start, end)
        assertTrue(powerBody.contains("setScreenOn(false)"))
        assertFalse(powerBody.contains("setScreenOn(true)"))
        val applyStart = source.indexOf("private fun applyScreenState(")
        val applyEnd = source.indexOf("fun screenAwake()", applyStart)
        val applyBody = source.substring(applyStart, applyEnd)
        assertFalse(applyBody.contains("resetActionQuota"))
        assertFalse(applyBody.contains("resetMatch"))
        assertFalse(applyBody.contains("postDelayed"))
    }
}
