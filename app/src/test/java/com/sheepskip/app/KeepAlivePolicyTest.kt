package com.sheepskip.app

import org.junit.Assert.*
import org.junit.Test

class KeepAlivePolicyTest {
    @Test fun oldDisconnectCannotInvalidateReplacement() {
        assertFalse(KeepAlivePolicy.acceptCallback(2, 1))
        assertTrue(KeepAlivePolicy.acceptCallback(2, 2))
        assertFalse(KeepAlivePolicy.acceptCallback(2, 3))
    }
    @Test fun newChannelRetriesImmediatelyButRepeatedEventsAreBounded() {
        assertTrue(KeepAlivePolicy.allowGrantRetry(1001, 1000, false, false))
        assertFalse(KeepAlivePolicy.allowGrantRetry(1001, 1000, true, true))
        assertTrue(KeepAlivePolicy.allowGrantRetry(3000, 1000, true, true))
        assertFalse(KeepAlivePolicy.allowGrantRetry(3000, 1000, true, false))
        assertTrue(KeepAlivePolicy.allowGrantRetry(601000, 1000, true, false))
    }
    @Test fun rebootedElapsedClockDoesNotPermanentlySuppressGrant() {
        assertTrue(KeepAlivePolicy.allowGrantRetry(100, 900000, true, false))
        assertTrue(KeepAlivePolicy.allowGrantRetry(100, 0, true, false))
    }
    @Test fun automaticShortcutPreservesOtherAssistiveTools() {
        assertEquals(listOf("talkback/.Service", "sheep/.Service"),
            KeepAlivePolicy.mergeShortcut(listOf("talkback/.Service", "null", ""), "sheep/.Service"))
        assertEquals(listOf("sheep/.Service"),
            KeepAlivePolicy.mergeShortcut(listOf("sheep/.Service", "sheep/.Service"), "sheep/.Service"))
    }
}
