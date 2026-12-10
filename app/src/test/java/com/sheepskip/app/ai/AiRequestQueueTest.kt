package com.sheepskip.app.ai

import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class AiRequestQueueTest {
    private fun request(text: String = "{}") = AiTextRequest("http://127.0.0.1/ai", AiTextProtocol.ChatCompletions, text, emptyMap())

    @Test fun serialFailureDoesNotBlockNextTask() = runTest {
        val calls = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        val queue = AiRequestQueue(backgroundScope) { req ->
            calls += req.body
            if (req.body == "first") { gate.await(); throw AiHttpFailure(503) }
            AiReply(req.body)
        }
        val first = queue.submit(request("first"))
        val second = queue.submit(request("second"))
        runCurrent()
        assertEquals(listOf("first"), calls)
        gate.complete(Unit)
        assertFailsWith<AiHttpFailure> { first.await() }
        assertEquals(AiReply("second"), second.await())
        assertEquals(AiTaskPhase.Failed, first.phase.value)
        assertEquals(AiTaskPhase.Completed, second.phase.value)
        assertEquals(0, queue.pendingCount.value)
        assertEquals(0L, queue.inputBytes.value)
        queue.close()
    }

    @Test fun pendingCancelImmediatelyReleasesCapacityAndByteBudget() = runTest {
        val gate = CompletableDeferred<Unit>()
        val req = request()
        val queue = AiRequestQueue(backgroundScope, capacity = 2, maxInputBytes = req.byteSize * 2) {
            gate.await(); AiReply("ok")
        }
        val running = queue.submit(req)
        val pending = queue.submit(req)
        runCurrent()
        assertFailsWith<AiQueueFull> { queue.submit(req) }
        pending.cancel()
        assertEquals(1, queue.pendingCount.value)
        val replacement = queue.submit(req)
        assertFailsWith<AiQueueFull> { queue.submit(request("x".repeat(100))) }
        gate.complete(Unit)
        running.await()
        replacement.await()
        assertEquals(0L, queue.inputBytes.value)
        assertFailsWith<CancellationException> { pending.await() }
        queue.close()
    }

    @Test fun runningCancelWaitsForCleanupBeforeNextRequest() = runTest {
        var cleaned = false
        val queue = AiRequestQueue(backgroundScope) { req ->
            if (req.body == "first") {
                try { awaitCancellation() } finally { withContext(NonCancellable) { delay(50); cleaned = true } }
            }
            assertTrue(cleaned)
            AiReply("ok")
        }
        val first = queue.submit(request("first"))
        val second = queue.submit(request("second"))
        runCurrent()
        first.cancel()
        assertEquals(AiTaskPhase.Queued, second.phase.value)
        advanceTimeBy(50)
        assertEquals(AiReply("ok"), second.await())
        assertEquals(AiTaskPhase.Cancelled, first.phase.value)
        queue.close()
    }

    @Test fun callerCancelTimeoutAndScopeShutdownReleaseTasks() = runTest {
        val parent = SupervisorJob(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + parent)
        var cleaned = 0
        val queue = AiRequestQueue(scope) { req ->
            try {
                if (req.body == "timeout") withTimeout(10) { awaitCancellation() }
                else awaitCancellation()
            } finally { cleaned++ }
        }
        val timed = queue.submit(request("timeout"))
        assertFailsWith<TimeoutCancellationException> { timed.await() }
        assertEquals(AiTaskPhase.Cancelled, timed.phase.value)
        val running = queue.submit(request())
        val waiter = launch { running.await() }
        runCurrent()
        waiter.cancelAndJoin()
        runCurrent()
        assertEquals(AiTaskPhase.Cancelled, running.phase.value)
        val pending = queue.submit(request())
        parent.cancelAndJoin()
        assertFailsWith<CancellationException> { pending.await() }
        assertEquals(0, queue.pendingCount.value)
        assertTrue(cleaned >= 2)
        assertFailsWith<IllegalStateException> { queue.submit(request()) }
    }

    @Test fun closeBeforeWorkerStartsCancelsAllQueuedEntries() = runTest {
        val queue = AiRequestQueue(backgroundScope) { error("must not run") }
        val task = queue.submit(request())
        queue.close()
        runCurrent()
        assertFailsWith<CancellationException> { task.await() }
        assertEquals(0, queue.pendingCount.value)
    }
}
