package com.sheepskip.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class A11yRestorePolicyTest {
    @Test
    fun explicitOffAlwaysBlocksRecovery() {
        for (authorized in listOf(false, true)) {
            val result = A11yRestorePolicy.decide(true, true, false, true, authorized, true)
            assertFalse(result.shouldAttempt)
            assertEquals("explicit_user_disable", result.reason)
        }
    }

    @Test
    fun externalUnknownIsDiagnosticAndDoesNotBlockPriorAuthorization() {
        val result = A11yRestorePolicy.decide(false, true, true, true, false, true)
        assertTrue(result.shouldAttempt)
        assertEquals("system_event_recovery", result.reason)
    }

    @Test
    fun observerRecoversNonUserClosureWithoutBootEvent() {
        val result = A11yRestorePolicy.decide(false, true, true, false, false, true)
        assertTrue(result.shouldAttempt)
        assertEquals("settings_recovery", result.reason)
    }

    @Test
    fun missingPermissionDoesNotAttemptRecovery() {
        val result = A11yRestorePolicy.decide(false, true, false, true, false, false)
        assertFalse(result.shouldAttempt)
        assertEquals("write_permission_missing", result.reason)
    }

    @Test
    fun firstInstallWithoutAuthorizationNeverOptsIn() {
        val result = A11yRestorePolicy.decide(false, false, true, true, false, true)
        assertFalse(result.shouldAttempt)
        assertEquals("not_previously_enabled", result.reason)
    }

    @Test
    fun alreadyAuthorizedDoesNotWriteEvenAfterSystemEvent() {
        val result = A11yRestorePolicy.decide(false, true, false, true, true, true)
        assertFalse(result.shouldAttempt)
        assertEquals("already_authorized", result.reason)
    }

    @Test
    fun bootDetectedWhileHealthyThenClearedStillRecoversSameToken() {
        assertFalse(A11yRestorePolicy.decide(false, true, false, true, true, true).shouldAttempt)
        assertTrue(A11yRestorePolicy.shouldSchedule("boot:22", null, "boot:22"))
        assertTrue(A11yRestorePolicy.decide(false, true, true, true, false, true).shouldAttempt)
    }

    @Test
    fun duplicatePendingTokenCoalescesButPastAttemptIsNotAVeto() {
        assertFalse(A11yRestorePolicy.shouldSchedule("boot:22", "boot:22", null))
        assertTrue(A11yRestorePolicy.shouldSchedule("boot:22", null, "boot:22"))
        assertTrue(A11yRestorePolicy.shouldSchedule("boot:23", null, "boot:22"))
    }

    @Test
    fun bootCountAndVersionProduceDistinctStableTokens() {
        assertEquals("boot:22", A11yRestorePolicy.eventToken("boot", 22L))
        assertEquals("my_package_replaced:2026112801", A11yRestorePolicy.eventToken("my_package_replaced", 2026112801L))
        assertTrue(A11yRestorePolicy.eventToken("boot", 22L) != A11yRestorePolicy.eventToken("boot", 23L))
    }

    @Test
    fun firstInstallOnlyConfirmsAlreadyEnabledState() {
        assertTrue(A11yRestorePolicy.initialConfirmedOn(true, false))
        assertFalse(A11yRestorePolicy.initialConfirmedOn(false, false))
        assertFalse(A11yRestorePolicy.initialConfirmedOn(true, true))
    }

    @Test
    fun rebindRemovesOnlyOwnMainAndLegacyAndPreservesOthers() {
        val entries = listOf("other.pkg/.Reader", "com.sheepskip.app/.SkipService",
            "com.sheepskip.app/com.google.android.accessibility.selecttospeak.SelectToSpeakService", "reader.pkg/.Service")
        assertEquals(listOf("other.pkg/.Reader", "reader.pkg/.Service"),
            A11yRestorePolicy.withoutOwn(entries, "com.sheepskip.app"))
    }

    @Test
    fun authorizedButDisconnectedRebindsOnlyAfterSettledCheck() {
        assertTrue(A11yRestorePolicy.shouldRebindDisconnected(true, false, true))
        assertFalse(A11yRestorePolicy.shouldRebindDisconnected(true, false, false))
        assertFalse(A11yRestorePolicy.shouldRebindDisconnected(true, true, true))
        assertFalse(A11yRestorePolicy.shouldRebindDisconnected(false, false, true))
    }

    @Test
    fun pendingEventClosesOnlyAfterSettledHealthyCheck() {
        assertFalse(A11yRestorePolicy.shouldClearPendingAfterSettledCheck(true, false))
        assertFalse(A11yRestorePolicy.shouldClearPendingAfterSettledCheck(false, true))
        assertTrue(A11yRestorePolicy.shouldClearPendingAfterSettledCheck(true, true))
    }
}
