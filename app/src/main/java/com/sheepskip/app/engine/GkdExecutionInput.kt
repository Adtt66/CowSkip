package com.sheepskip.app.engine

import li.gkd.app.matching.input.ForegroundDecision
import li.gkd.app.matching.input.ForegroundIdentity
import li.gkd.app.matching.input.ForegroundSource
import li.gkd.app.matching.input.ForegroundWindowTracker
import li.gkd.app.matching.input.MatchInput
import li.gkd.app.matching.input.MatchInputStream
import li.gkd.app.matching.input.MatchTimingPolicy
import li.gkd.app.util.monotonicTimeMillis

/** AndroidMatchHost's page/window admission boundary. Callers serialize through the host lock. */
internal class GkdExecutionInput(
    initial: ForegroundIdentity = ForegroundIdentity("com.android.systemui"),
    now: () -> Long = ::monotonicTimeMillis,
    private val invalidate: () -> Unit,
) {
    val inputs = MatchInputStream(initial, now)
    private var windows = ForegroundWindowTracker()
    var page: Any = Any()
        private set
    var latestState: Any = Any()
        private set
    /** External transition identity, never renewed by root/source results or repeated state noise. */
    var confirmationBoundary: Any = Any()
        private set

    fun windowEvidenceChanged() {
        confirmationBoundary = Any()
        invalidatePage()
    }
    private var latestStateTime: Long? = null
    val foreground: ForegroundDecision get() = inputs.foregroundSnapshot()
    private var appReentered = false

    fun takeAppReentry(): Boolean = appReentered.also { appReentered = false }

    fun invalidatePage() {
        page = Any()
        invalidate()
    }

    private fun observe(source: ForegroundSource, identity: ForegroundIdentity,
        windowId: Int, policy: MatchTimingPolicy, sourceTime: Long? = null): ForegroundDecision {
        val result = inputs.accept(MatchInput.Foreground(source, identity, windowId), policy, sourceTime)
        val decision = checkNotNull(result.foreground)
        appReentered = appReentered || decision.appReentered
        // AndroidForegroundState invalidates pending work here; confirmed page transitions
        // are applied by the rule-snapshot owner.
        if (decision.pending != null && result.cancelWork) invalidatePage()
        return decision
    }

    fun windowState(windowId: Int, appId: String, activity: String?, sourceTime: Long,
        policy: MatchTimingPolicy) {
        latestState = Any()
        latestStateTime = sourceTime
        val foreground = foreground
        val identity = activity?.let { ForegroundIdentity(appId, it) }
            ?: windows.knownIdentity(windowId, appId)
            ?: foreground.pending?.takeIf { it.appId == appId }
            ?: foreground.confirmed.takeIf { it.appId == appId }
            ?: ForegroundIdentity(appId)
        val previousPending = foreground.pending
        val windowChanged = windows.observeState(windowId, identity)
        if (windowChanged) invalidatePage()
        if (activity != null) observe(ForegroundSource.Accessibility, identity, windowId, policy, sourceTime)
        if (windowChanged || previousPending != this.foreground.pending) confirmationBoundary = Any()
    }

    fun isStale(sourceTime: Long): Boolean = latestStateTime?.let { sourceTime < it } == true

    val windowKnown: Boolean get() = windows.identity != null
    val currentWindowApp: String? get() = windows.identity?.appId

    fun isCurrentWindow(windowId: Int, appId: String?): Boolean =
        windows.isCurrentKnownWindow(windowId, appId)

    fun knownWindowApp(windowId: Int): String? = windows.knownAppId(windowId)

    /** Only actual active-window metadata can confirm a blocked SystemUI with no readable root. */
    fun acceptBlockedSystemUi(expectedPage: Any, windowId: Int, policy: MatchTimingPolicy): Boolean {
        if (page !== expectedPage || windowId < 0 || windows.knownAppId(windowId) != "com.android.systemui") return false
        if (foreground.pending?.appId?.let { it != "com.android.systemui" } == true) return false
        val identity = windows.knownIdentity(windowId, "com.android.systemui") ?: return false
        if (windows.observeState(windowId, identity)) invalidatePage()
        return observe(ForegroundSource.ActiveWindow, identity, windowId, policy).pending == null
    }

    fun acceptSource(expectedPage: Any, expectedState: Any, sourceTime: Long,
        windowId: Int, appId: String, policy: MatchTimingPolicy): Boolean {
        if (page !== expectedPage || latestState !== expectedState || isStale(sourceTime)) return false
        val foreground = foreground
        if (appId != foreground.confirmed.appId && appId != foreground.pending?.appId) return false
        // Sources cannot establish a new window. Only state metadata or an active root can.
        if (!isCurrentWindow(windowId, appId)) return false
        val decision = observe(ForegroundSource.Nodes,
            ForegroundIdentity(appId, windows.identity?.activityId), windowId, policy)
        return decision.pending == null && decision.confirmed.appId == appId
    }

    fun acceptRoot(expectedPage: Any, windowId: Int, appId: String,
        policy: MatchTimingPolicy): Boolean {
        if (page !== expectedPage) return false
        if (windows.observeRoot(windowId, appId, foreground.confirmed)) invalidatePage()
        val identity = windows.identity ?: return false
        // AndroidMatchHost confirms a blocked SystemUI active window through ActiveWindow
        // evidence, not repeated content nodes from the application underneath it.
        val source = if (appId == "com.android.systemui") ForegroundSource.ActiveWindow else ForegroundSource.Nodes
        val decision = observe(source, identity, windowId, policy)
        return decision.pending == null && decision.confirmed.appId == appId
    }

    /** Recording uses the confirmed window, never the legacy engine's remembered Activity. */
    fun captureActivity(appId: String, windowId: Int): String? =
        foreground.takeIf { it.pending == null && it.confirmed.appId == appId &&
            isCurrentWindow(windowId, appId) }?.confirmed?.activityId

    fun pause(retainWindows: Boolean = false) {
        confirmationBoundary = Any()
        invalidatePage()
        latestState = Any()
        // Native AndroidMatchHost keeps associations for its service connection. A screen/
        // payment pause drops node/page ownership, not evidence about already observed windows.
        if (!retainWindows) windows = ForegroundWindowTracker()
    }
}
