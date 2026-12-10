package com.sheepskip.app.engine

import kotlinx.coroutines.*
import li.gkd.app.matching.input.ForegroundIdentity
import li.gkd.app.matching.input.MatchTimingPolicy
import org.junit.Assert.*
import org.junit.Test

class GkdForegroundConfirmationTest {
    private val policy = MatchTimingPolicy()

    @Test fun attachingToAlreadyOpenAppGetsSecondNativeEvidenceWithoutAnActivityEvent() = runBlocking {
        var time = 0L
        var reads = 0
        val input = GkdExecutionInput(now = { time }) {}
        val confirmation = GkdForegroundConfirmation(this, { true }, { input.foreground.pending != null || !input.windowKnown }, {
            reads++
            input.acceptRoot(input.page, 10, "app.test", policy)
        }, { time }, { time += it })
        confirmation.start(Any(), policy)!!.join()
        assertEquals(2, reads)
        assertEquals(100L, time)
        assertEquals("app.test", input.foreground.confirmed.appId)
        assertNull(input.foreground.pending)
    }

    @Test fun nullRootsExhaustOneFiniteBudgetAndContentCannotRestartIt() = runBlocking {
        var time = 0L
        var reads = 0
        val boundary = Any()
        val confirmation = GkdForegroundConfirmation(this, { true }, { true }, { reads++ }, { time }, { time += it })
        confirmation.start(boundary, policy)!!.join()
        assertEquals(30, reads)
        assertEquals(3000L, time)
        repeat(100) { confirmation.start(boundary, policy)!!.join() }
        assertEquals(30, reads)
        assertEquals(3000L, time)
    }

    @Test fun slowReadTimeCountsAgainstDeadlineInsteadOfAddingAnotherWindow() = runBlocking {
        var time = 0L
        var reads = 0
        val confirmation = GkdForegroundConfirmation(this, { true }, { true }, { reads++; time += 750 }, { time }, { time += it })
        confirmation.start(Any(), policy)!!.join()
        assertEquals(4, reads)
        assertTrue(time < 4000)
    }

    @Test fun cancellingParentServiceStopsTheConfirmationWorker() = runBlocking {
        val owner = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + owner)
        val entered = CompletableDeferred<Unit>()
        val confirmation = GkdForegroundConfirmation(scope, { true }, { true }, {
            entered.complete(Unit)
            awaitCancellation()
        }, now = { 0 })
        val job = confirmation.start(Any(), policy)!!
        entered.await()
        owner.cancelAndJoin()
        assertTrue(job.isCancelled)
    }

    @Test fun stalledRootWaitCannotKeepConfirmationAliveBeyondItsBudget() = runBlocking {
        var reads = 0
        val confirmation = GkdForegroundConfirmation(this, { true }, { true }, {
            reads++
            awaitCancellation()
        }, now = { 0 })
        withTimeout(2000) {
            confirmation.start(Any(), MatchTimingPolicy(foregroundRetryMillis = 1, foregroundWaitMillis = 10))!!.join()
        }
        assertEquals(1, reads)
    }

    @Test fun confirmedPageNeverStartsAnIdleRootRead() = runBlocking {
        var reads = 0
        val confirmation = GkdForegroundConfirmation(this, { true }, { false }, { reads++ }, now = { 0 })
        confirmation.start(Any(), policy)!!.join()
        assertEquals(0, reads)
    }

    @Test fun pauseStopsReadsAndOnlyANewLifecycleBoundaryCanResume() = runBlocking {
        var time = 0L
        var reads = 0
        var effective = true
        val boundary = Any()
        val confirmation = GkdForegroundConfirmation(this, { effective }, { true }, { reads++; effective = false },
            { time }, { time += it })
        confirmation.start(boundary, policy)!!.join()
        assertEquals(1, reads)
        confirmation.cancel()
        effective = true
        assertNull(confirmation.start(boundary, policy))
        assertEquals(1, reads)
        confirmation.start(Any(), policy)!!.join()
        assertEquals(2, reads)
    }

    @Test fun newBoundaryCancelsOldWaitAndNeverSharesItsBudget() = runBlocking {
        var reads = 0
        val entered = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val confirmation = GkdForegroundConfirmation(this, { true }, { true }, { reads++ }, now = { 0 }, wait = {
            entered.complete(Unit)
            released.await()
        })
        val old = confirmation.start(Any(), policy)!!
        entered.await()
        val next = confirmation.start(Any(), policy)!!
        old.join()
        assertTrue(old.isCancelled)
        yield()
        assertEquals(2, reads)
        confirmation.cancel()
        next.join()
        assertTrue(next.isCancelled)
    }

    @Test fun temporarilyNullRootOnResumeRecoversAndThenStopsWithoutMatchingPolls() = runBlocking {
        var time = 10000L
        var reads = 0
        var hasRoot = false
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { time }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        input.pause(retainWindows = true)
        val confirmation = GkdForegroundConfirmation(this, { true }, { !hasRoot || input.foreground.pending != null }, {
            reads++
            if (reads >= 2) hasRoot = input.acceptRoot(input.page, 10, "app", policy)
        }, { time }, { time += it })
        confirmation.start(input.confirmationBoundary, policy)!!.join()
        assertEquals(2, reads)
        assertTrue(hasRoot)
        assertFalse(input.takeAppReentry())
        repeat(20) { confirmation.start(input.confirmationBoundary, policy)!!.join() }
        assertEquals(2, reads)
    }

    @Test fun concurrentRequestsForTheSameBoundaryShareOneReadAndOneWaiter() = runBlocking {
        var reads = 0
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var needed = true
        val confirmation = GkdForegroundConfirmation(this, { true }, { needed }, {
            reads++
            entered.complete(Unit)
            release.await()
            needed = false
        }, now = { 0 })
        val key = Any()
        val first = confirmation.start(key, policy)!!
        entered.await()
        repeat(100) { assertSame(first, confirmation.start(key, policy)) }
        release.complete(Unit)
        first.join()
        assertEquals(1, reads)
    }

    @Test fun productionHostWiresConfirmationAndRestoresNativeFollowUpMatching() {
        val source = java.io.File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        assertTrue(source.contains("GkdForegroundConfirmation(scope"))
        assertTrue(source.contains("readRoot = { requestRoot()?.join() }"))
        assertTrue(source.contains("foregroundConfirmation.cancel()"))
        assertTrue(source.contains("input.acceptBlockedSystemUi(page"))
        assertTrue(source.contains("blockedWindowPage = input.page"))
        assertTrue(source.contains("if (event.windowChanges and foregroundChanges == 0) return"))
        assertTrue(source.contains("coordinator.scheduleFollowUp(this)"))
        assertTrue(source.contains("finally { checkFutureStartJob() }"))
        assertTrue(source.contains("runQuery(this, forced = !recent)"))
        assertTrue(source.contains("(byEvent || source != null)"))
        assertTrue(source.contains("queryRootNode().also { if (it == null) requestRoot() }"))
        val matcher = source.substringAfter("private suspend fun query(work:").substringBefore("fun rulesChanged()")
        assertFalse(matcher.contains("confirmForeground()"))
        assertTrue(source.contains("const val READY_FOR_DEVICE = true"))
    }

    @Test fun repeatedStateDoesNotRearmButNewWindowDoes() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10000 }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        val first = input.confirmationBoundary
        input.windowState(10, "app", "app.Home", 101, policy)
        assertSame(first, input.confirmationBoundary)
        input.windowState(11, "app", null, 102, policy)
        assertNotSame(first, input.confirmationBoundary)
    }
}
