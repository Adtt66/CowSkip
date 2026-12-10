package com.sheepskip.app.ai

import kotlin.test.*
import kotlinx.coroutines.*

class AiSessionTest {
    @Test fun closedLifecycleCannotAcceptRequestsOrLeavePendingBudget() = runBlocking {
        val owner = SupervisorJob(coroutineContext[Job])
        val session = AiSession(CoroutineScope(coroutineContext + owner))
        owner.cancelAndJoin()
        assertFailsWith<IllegalStateException> {
            session.queue.submit(AiTextRequest("http://127.0.0.1/ai", AiTextProtocol.ChatCompletions, "{}", emptyMap()))
        }
        assertEquals(0, session.queue.pendingCount.value)
        assertEquals(0L, session.queue.inputBytes.value)
        session.close()
    }

    @Test fun explicitSessionCloseLeavesItsPageScopeUsable() = runBlocking {
        val owner = SupervisorJob(coroutineContext[Job])
        val session = AiSession(CoroutineScope(coroutineContext + owner))
        session.close()
        assertTrue(owner.isActive)
        assertFailsWith<IllegalStateException> {
            session.queue.submit(AiTextRequest("http://127.0.0.1/ai", AiTextProtocol.ChatCompletions, "{}", emptyMap()))
        }
        owner.cancelAndJoin()
    }
}
