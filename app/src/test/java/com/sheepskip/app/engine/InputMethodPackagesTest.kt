package com.sheepskip.app.engine

import org.junit.Assert.*
import org.junit.Test

class InputMethodPackagesTest {
    @Test fun onlyTheSystemSelectedOemPackageMatchesWithoutReadingOnTheCallback() {
        var reads = 0
        val cache = InputMethodPackages({ 0L }) { reads++; "vendor.custom.ime" }
        assertFalse(cache.containsCached("vendor.custom.ime"))
        assertEquals(0, reads)
        assertTrue(cache.contains("vendor.custom.ime"))
        assertFalse(cache.contains("third.party.keyboard"))
        assertFalse(cache.contains("vendor.custom.ime.fake"))
        assertEquals(1, reads)
    }

    @Test fun imeOverlayEvidenceDoesNotSwallowStandaloneOrOtherEvents() {
        val cache = InputMethodPackages({ 0L }) { "vendor.custom.ime" }
        cache.refreshIfNeeded()
        fun keyboard(pkg: String? = "vendor.custom.ime", host: String? = "app.feed",
            records: Int = 0, action: Int = 0, fullScreen: Boolean = false) =
            cache.isKeyboardEvent(pkg, host, records, action, fullScreen)
        assertTrue(keyboard())
        assertFalse(keyboard(host = "vendor.custom.ime"))
        assertFalse(keyboard(pkg = "vendor.other.ime"))
        assertFalse(keyboard(pkg = null))
        assertFalse(keyboard(fullScreen = true))
        assertFalse(keyboard(records = 1))
        assertFalse(keyboard(action = 16))
    }

    @Test fun switchInvalidatesWithoutDoingWorkUntilNextEvent() {
        var reads = 0
        var current = "vendor.original"
        val cache = InputMethodPackages({ 0L }) { reads++; current }
        assertTrue(cache.contains("vendor.original"))
        current = "vendor.new"
        cache.invalidate()
        assertEquals(1, reads)
        assertTrue(cache.contains("vendor.new"))
        assertFalse(cache.contains("vendor.original"))
        assertEquals(2, reads)
    }

    @Test fun emptyOrFailedReadIsThrottledAndDoesNotLeaveAnOldSelectedPackage() {
        var now = 0L
        var reads = 0
        val cache = InputMethodPackages({ now }) {
            reads++
            when (reads) {
                1 -> "vendor.selected"
                2 -> throw IllegalStateException("vendor binder")
                else -> null
            }
        }
        assertTrue(cache.contains("vendor.selected"))
        cache.invalidate()
        repeat(100) { assertFalse(cache.contains("vendor.selected")) }
        now = 59_999L
        assertFalse(cache.contains("ordinary.app"))
        assertEquals(2, reads)
        now = 60_000L
        repeat(100) { assertFalse(cache.contains("vendor.selected")) }
        assertEquals(3, reads)
    }
}
