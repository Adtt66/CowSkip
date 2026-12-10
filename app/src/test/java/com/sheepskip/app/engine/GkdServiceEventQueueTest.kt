package com.sheepskip.app.engine

import li.gkd.app.matching.input.MatchEventKey
import li.gkd.app.matching.input.MatchEventKind
import org.junit.Assert.*
import org.junit.Test

class GkdServiceEventQueueTest {
    private data class Event(val id: Int, val kind: MatchEventKind = MatchEventKind.WindowState,
        val name: String = "state", var releases: Int = 0)
    private class Fixture(capacity: Int = 64) {
        val tasks = arrayListOf<Runnable>()
        val consumed = arrayListOf<Int>()
        val failures = arrayListOf<Exception>()
        var acceptPost = true
        var callback: (Event, () -> Boolean) -> Unit = { event, _ -> consumed.add(event.id) }
        val queue = GkdServiceEventQueue<Event>(capacity,
            { MatchEventKey(it.kind, "app", it.name) }, { it.releases++ },
            { if (acceptPost) tasks.add(it); acceptPost },
            { event, current -> callback(event, current) }, { failures.add(it) })
        fun drain() { while (tasks.isNotEmpty()) tasks.removeAt(0).run() }
    }

    @Test fun noSourceWorkRunsOnServiceAdmission() {
        val f = Fixture()
        f.queue.offer { Event(1) }
        assertTrue(f.consumed.isEmpty())
        assertEquals(1, f.tasks.size)
        f.drain()
        assertEquals(listOf(1), f.consumed)
    }

    @Test fun overflowIsBoundedAndEveryCloneReleasedOnce() {
        val f = Fixture(3)
        val events = (1..8).map { Event(it) }
        events.forEach { event -> f.queue.offer { event } }
        assertEquals(1, f.tasks.size)
        assertEquals(5, events.sumOf { it.releases })
        f.drain()
        assertEquals(listOf(6, 7, 8), f.consumed)
        assertTrue(events.all { it.releases == 1 })
    }

    @Test fun contentMergesButEveryRecordingClickSurvives() {
        val f = Fixture()
        val content = (1..3).map { Event(it, MatchEventKind.Content) }
        val clicks = (4..6).map { Event(it, name = "recording_click") }
        (content + clicks).forEach { event -> f.queue.offer { event } }
        f.drain()
        assertEquals(listOf(3, 4, 5, 6), f.consumed)
        assertTrue((content + clicks).all { it.releases == 1 })
    }

    @Test fun pauseDropsQueuedAndAlreadyTakenEventsWithoutDroppingNewGeneration() {
        val f = Fixture()
        val events = (1..3).map { Event(it) }
        var oldCurrent: (() -> Boolean)? = null
        f.callback = { event, current ->
            f.consumed.add(event.id)
            if (event.id == 1) {
                oldCurrent = current
                f.queue.invalidate()
                assertFalse(current())
                f.queue.offer { events[2] }
            }
        }
        f.queue.offer { events[0] }
        f.queue.offer { events[1] }
        f.drain()
        assertEquals(listOf(1, 3), f.consumed)
        assertFalse(oldCurrent!!())
        assertTrue(events.all { it.releases == 1 })
    }

    @Test fun pauseBeforeDrainAndResumeCannotReplayOldClick() {
        val f = Fixture()
        val old = Event(1, name = "recording_click")
        val fresh = Event(2, name = "recording_click")
        f.queue.offer { old }
        f.queue.invalidate()
        f.queue.offer { fresh }
        f.drain()
        assertEquals(listOf(2), f.consumed)
        assertEquals(1, old.releases)
        assertEquals(1, fresh.releases)
    }

    @Test fun rejectedPostReleasesCloneAndAllowsNextPost() {
        val f = Fixture()
        val dropped = Event(1)
        f.acceptPost = false
        f.queue.offer { dropped }
        assertEquals(1, dropped.releases)
        f.acceptPost = true
        f.queue.offer { Event(2) }
        f.drain()
        assertEquals(listOf(2), f.consumed)
    }

    @Test fun exceptionInOneRecordingDoesNotDiscardNextClick() {
        val f = Fixture()
        val events = (1..2).map { Event(it, name = "recording_click") }
        f.callback = { event, _ ->
            if (event.id == 1) error("unavailable source")
            f.consumed.add(event.id)
        }
        events.forEach { event -> f.queue.offer { event } }
        f.drain()
        assertEquals(listOf(2), f.consumed)
        assertEquals(1, f.failures.size)
        assertTrue(events.all { it.releases == 1 })
    }

    @Test fun blockedAdmissionDoesNotCloneOrSchedule() {
        val f = Fixture()
        var clones = 0
        f.queue.offer(accept = { false }) { clones++; Event(1) }
        assertEquals(0, clones)
        assertTrue(f.tasks.isEmpty())
    }

    @Test fun productionRecordingUsesBackgroundLaneAndChecksPauseAfterSourceRead() {
        val engine = java.io.File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        val service = java.io.File("src/main/java/com/sheepskip/app/SkipService.kt").readText()
        val entry = service.substring(service.indexOf("if (com.sheepskip.app.engine.GkdExecutionHost.READY_FOR_DEVICE"),
            service.indexOf("        when (event.eventType)", service.indexOf("if (com.sheepskip.app.engine.GkdExecutionHost.READY_FOR_DEVICE")))
        assertTrue(entry.contains("TYPE_VIEW_CLICKED && settings.captureEnabled && !keyboard"))
        assertTrue(entry.contains("e.enqueueNativeEvent(event)"))
        assertFalse(entry.contains("event.source"))
        assertTrue(engine.contains("settings.captureSince == owned.captureSince"))
        val capture = engine.substring(engine.indexOf("private fun captureClick("), engine.indexOf("// ---------- 主流程 ----------"))
        val read = capture.indexOf("event.source")
        val candidate = capture.indexOf("buildCandidate(")
        val commit = capture.indexOf("onLearn(")
        assertTrue(capture.indexOf("if (!current()", read) in read until candidate)
        assertTrue(capture.indexOf("if (!current()", candidate) in candidate until commit)
        assertTrue(capture.contains("src.recycle()"))
        assertTrue(engine.contains("if (on) nativeIngress.invalidate()"))
        assertTrue(engine.contains("if (!on) nativeIngress.invalidate()"))
        assertTrue(engine.contains("nativeIngress.close()"))
    }

    @Test fun closedServiceNeverClonesOrConsumesFurtherEvents() {
        val f = Fixture()
        val old = Event(1)
        f.queue.offer { old }
        f.queue.close()
        var clones = 0
        f.queue.offer { clones++; Event(2) }
        f.drain()
        assertEquals(0, clones)
        assertEquals(1, old.releases)
        assertTrue(f.consumed.isEmpty())
    }
}
