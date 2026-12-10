package com.sheepskip.app

import org.junit.Assert.*
import org.junit.Test

class ServiceStartupStateTest {
    @Test fun bindingAndEventRequestsShareOneAttemptUntilItPublishes() {
        val state = ServiceStartupState()
        assertNull(state.request(0))
        val connection = state.connect()
        val binding = requireNotNull(state.request(0))
        assertSame(connection, binding.connection)
        assertFalse(binding.retry)
        // 两路入口在主线程串行，但在后台构建及主线程发布之间可能交错。
        assertNull(state.request(1))
        assertNull(state.request(20_000))
        assertTrue(state.complete(binding, success = true))
        assertFalse(state.complete(binding, success = true))
        assertNull(state.request(30_000))
    }

    @Test fun aRealEventCanRetryAfterFailureAndRetriesKeepTheExistingThrottle() {
        val state = ServiceStartupState()
        state.connect()
        val binding = requireNotNull(state.request(10))
        assertTrue(state.complete(binding, success = false))
        val retry = requireNotNull(state.request(11))
        assertTrue(retry.retry)
        assertFalse(state.complete(binding, success = true))
        assertNull(state.request(12))
        assertTrue(state.complete(retry, success = false))
        assertNull(state.request(10_010))
        val next = requireNotNull(state.request(10_011))
        assertTrue(state.complete(next, success = true))
        assertNull(state.request(30_000))
    }

    @Test fun disconnectAndSameInstanceReconnectRejectOldSuccessAndFailure() {
        val state = ServiceStartupState()
        val first = state.connect()
        val old = requireNotNull(state.request(100))
        state.disconnect()
        assertNull(state.connection)
        assertNull(state.request(101))
        assertFalse(state.complete(old, success = true))
        val second = state.connect()
        val current = requireNotNull(state.request(102))
        assertNotSame(first, second)
        assertSame(second, current.connection)
        assertFalse(state.complete(old, success = true))
        assertFalse(state.complete(old, success = false))
        assertNull(state.request(103))
        assertTrue(state.complete(current, success = true))
        assertNull(state.request(104))
    }
}
