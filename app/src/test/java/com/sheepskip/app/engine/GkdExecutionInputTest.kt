package com.sheepskip.app.engine

import li.gkd.app.matching.input.ForegroundIdentity
import li.gkd.app.matching.input.MatchEventKey
import li.gkd.app.matching.input.MatchEventKind
import li.gkd.app.matching.input.MatchEventQueue
import li.gkd.app.matching.input.MatchTimingPolicy
import org.junit.Assert.*
import org.junit.Test

/** Tests the admission object used by GkdExecutionHost, not a second simulated state machine. */
class GkdExecutionInputTest {
    private val policy = MatchTimingPolicy()

    @Test fun newWindowInSameActivityInvalidatesOldPageAndSource() {
        var invalidations = 0
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) { invalidations++ }
        input.windowState(10, "app", "app.Home", 100, policy)
        val page = input.page
        val state = input.latestState
        assertTrue(input.acceptSource(page, state, 100, 10, "app", policy))
        input.windowState(11, "app", null, 200, policy)
        assertNotSame(page, input.page)
        assertFalse(input.acceptSource(page, state, 100, 10, "app", policy))
        assertTrue(input.acceptSource(input.page, input.latestState, 200, 11, "app", policy))
        assertEquals("app.Home", input.foreground.confirmed.activityId)
        assertTrue(invalidations >= 2)
    }

    @Test fun sameWindowNewActivityDoesNotAcceptOlderSourceWithSamePackage() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        val page = input.page
        val state = input.latestState
        input.windowState(10, "app", "app.Search", 200, policy)
        assertFalse(input.acceptSource(page, state, 100, 10, "app", policy))
        assertTrue(input.isStale(199))
        assertFalse(input.isStale(200))
        assertTrue(input.acceptSource(input.page, input.latestState, 200, 10, "app", policy))
        assertEquals("app.Search", input.foreground.confirmed.activityId)
    }

    @Test fun unassociatedSourceCannotSelectNewWindowButRootCan() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        val page = input.page
        assertFalse(input.acceptSource(page, input.latestState, 101, 11, "app", policy))
        assertTrue(input.isCurrentWindow(10, "app"))
        assertTrue(input.acceptRoot(page, 11, "app", policy))
        assertNotSame(page, input.page)
        assertTrue(input.isCurrentWindow(11, "app"))
        assertFalse(input.isCurrentWindow(10, "app"))
    }

    @Test fun pendingOtherAppRejectsLatePreviousWindowNodes() {
        val input = GkdExecutionInput(ForegroundIdentity("app.a", "app.a.Home"), { 10_000L }) {}
        input.windowState(10, "app.a", "app.a.Home", 100, policy)
        input.windowState(20, "app.b", "app.b.Home", 200, policy)
        assertEquals("app.b", input.foreground.pending?.appId)
        assertFalse(input.acceptSource(input.page, input.latestState, 201, 10, "app.a", policy))
        assertTrue(input.acceptRoot(input.page, 20, "app.b", policy))
        assertNull(input.foreground.pending)
        assertEquals("app.b", input.foreground.confirmed.appId)
    }

    @Test fun rapidAppReturnRequiresNewNodesAndReportsReentry() {
        val input = GkdExecutionInput(ForegroundIdentity("app.a", "app.a.Home"), { 10_000L }) {}
        input.windowState(10, "app.a", "app.a.Home", 100, policy)
        val oldPage = input.page
        input.windowState(20, "app.b", "app.b.Home", 200, policy)
        input.windowState(10, "app.a", "app.a.Home", 300, policy)
        assertNotSame(oldPage, input.page)
        assertNotNull(input.foreground.pending)
        assertTrue(input.acceptSource(input.page, input.latestState, 300, 10, "app.a", policy))
        assertTrue(input.takeAppReentry())
        assertFalse(input.takeAppReentry())
        assertNull(input.foreground.pending)
        assertEquals("app.a", input.foreground.confirmed.appId)
    }

    @Test fun pauseRejectsInflightRootAndReleasesWindowIdentity() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        val page = input.page
        input.pause()
        assertFalse(input.isCurrentWindow(10, "app"))
        assertFalse(input.acceptRoot(page, 10, "app", policy))
        assertFalse(input.acceptSource(page, input.latestState, 100, 10, "app", policy))
    }

    @Test fun sourceTimestampOrderingAndContentMergingUseNativeInputReducer() {
        var time = 10_000L
        val input = GkdExecutionInput(ForegroundIdentity("app"), { time }) {}
        fun accept(kind: MatchEventKind, source: Long) = input.inputs.acceptAccessibility(
            MatchEventKey(kind, "app", "View"), true, "own", false, "ime", "app", 10_000, 10_000,
            true, 0, 0, true, policy, source)
        assertTrue(accept(MatchEventKind.Content, 1000))
        time += 10
        assertFalse(accept(MatchEventKind.Content, 1010))
        // A delayed state event can still supersede Activity identity after newer content.
        assertTrue(accept(MatchEventKind.WindowState, 900))
        assertFalse(accept(MatchEventKind.WindowState, 899))
        time += 200
        assertFalse(accept(MatchEventKind.Content, 999))
        time += 200
        assertTrue(accept(MatchEventKind.Content, 1200))
    }

    @Test fun recordingActivityRequiresConfirmedPackageAndExactWindow() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        assertEquals("app.Home", input.captureActivity("app", 10))
        assertNull(input.captureActivity("app", 11))
        assertNull(input.captureActivity("another", 10))
        input.windowState(20, "another", "another.Home", 200, policy)
        assertNull(input.captureActivity("app", 10))
        input.pause()
        assertNull(input.captureActivity("another", 20))
    }

    @Test fun pausedSameAppRootResumesWithoutInventingReentry() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        val old = input.page
        input.pause()
        assertTrue(input.acceptRoot(input.page, 10, "app", policy))
        assertNotSame(old, input.page)
        assertEquals("app.Home", input.captureActivity("app", 10))
        assertFalse(input.takeAppReentry())
    }

    @Test fun blockedSystemUiRootPreventsUnderlyingAppSourceAndRestoresKnownWindow() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        input.windowState(20, "com.android.systemui", null, 200, policy)
        assertTrue(input.acceptRoot(input.page, 20, "com.android.systemui", policy))
        assertEquals("com.android.systemui", input.foreground.confirmed.appId)
        assertNull(input.captureActivity("app", 10))
        assertFalse(input.acceptSource(input.page, input.latestState, 201, 10, "app", policy))
        // No app Activity event is required to close the shade: the existing window has identity.
        assertTrue(input.acceptRoot(input.page, 10, "app", policy))
        assertEquals("app.Home", input.captureActivity("app", 10))
    }

    @Test fun screenPauseRetainsWindowEvidenceButRejectsPrePauseNodes() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        val oldPage = input.page
        val oldState = input.latestState
        input.pause(retainWindows = true)
        assertFalse(input.acceptSource(oldPage, oldState, 100, 10, "app", policy))
        assertFalse(input.acceptRoot(oldPage, 10, "app", policy))
        assertTrue(input.acceptRoot(input.page, 10, "app", policy))
        assertEquals("app.Home", input.captureActivity("app", 10))
        assertFalse(input.takeAppReentry())
    }

    @Test fun unreadableSystemUiCanOnlyBeConfirmedByKnownActiveWindowMetadata() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10000 }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        input.windowState(20, "com.android.systemui", null, 200, policy)
        val page = input.page
        assertFalse(input.acceptBlockedSystemUi(page, 21, policy))
        assertFalse(input.acceptBlockedSystemUi(page, 10, policy))
        assertTrue(input.acceptBlockedSystemUi(page, 20, policy))
        assertEquals("com.android.systemui", input.foreground.confirmed.appId)
        assertFalse(input.acceptSource(input.page, input.latestState, 201, 10, "app", policy))
        assertTrue(input.acceptRoot(input.page, 10, "app", policy))
        assertEquals("app.Home", input.captureActivity("app", 10))
    }

    @Test fun staleSystemUiActiveWindowCannotOverrideNewAppTransition() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10000 }) {}
        input.windowState(20, "com.android.systemui", null, 100, policy)
        val page = input.page
        input.windowState(30, "next", "next.Home", 200, policy)
        assertFalse(input.acceptBlockedSystemUi(page, 20, policy))
        assertFalse(input.acceptBlockedSystemUi(input.page, 20, policy))
        assertEquals("next", input.foreground.pending?.appId)
    }

    @Test fun nodeReadsNeverRenewTheExternalConfirmationBudget() {
        var time = 10000L
        val input = GkdExecutionInput(now = { time }) {}
        val boundary = input.confirmationBoundary
        assertFalse(input.acceptRoot(input.page, 10, "app", policy))
        assertSame(boundary, input.confirmationBoundary)
        time += policy.foregroundRetryMillis
        assertTrue(input.acceptRoot(input.page, 10, "app", policy))
        assertSame(boundary, input.confirmationBoundary)
        input.pause(retainWindows = true)
        assertNotSame(boundary, input.confirmationBoundary)
    }

    private data class Event(val id: Int, val key: MatchEventKey)

    @Test fun boundedNativeQueueDropsAndClosesOldReferencesAndBatchesOnlyAdjacentKeys() {
        val discarded = arrayListOf<Int>()
        val queue = MatchEventQueue<Event>(3, { it.key }, { discarded.add(it.id) })
        val content = MatchEventKey(MatchEventKind.Content, "app", "View")
        val state = MatchEventKey(MatchEventKind.WindowState, "app", "Home")
        queue.offer(Event(1, content))
        val replacedHead = queue.firstOrNull()!!
        queue.offer(Event(2, content))
        queue.offer(Event(3, state))
        queue.offer(Event(4, content))
        assertEquals(listOf(1), discarded)
        assertTrue(queue.takeBatch(replacedHead).isEmpty())
        val batch = queue.takeBatch(queue.firstOrNull()!!)
        assertEquals(listOf(2), batch.map { it.id })
        assertEquals(listOf(3), queue.takeBatch(queue.firstOrNull()!!).map { it.id })
        queue.clear()
        assertEquals(listOf(1, 4), discarded)
        assertFalse(queue.isNotEmpty())
    }
}
