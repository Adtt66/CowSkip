package com.sheepskip.app.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import li.gkd.app.matching.input.MatchTimingPolicy
import li.gkd.app.util.monotonicTimeMillis

/** AndroidMatchHost.confirmForeground's finite node-confirmation window, not a match poller. */
internal class GkdForegroundConfirmation(
    private val scope: CoroutineScope,
    private val effective: () -> Boolean,
    private val needsConfirmation: () -> Boolean,
    private val readRoot: suspend () -> Unit,
    private val now: () -> Long = ::monotonicTimeMillis,
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    private var boundary: Any? = null
    private var job: Job? = null

    /** One budget per external boundary. Node results/content events cannot renew an expired one. */
    @Synchronized
    fun start(key: Any, policy: MatchTimingPolicy): Job? {
        if (boundary === key) return job
        boundary = key
        job?.cancel()
        val next = scope.launch(start = CoroutineStart.LAZY) {
            val deadline = now() + policy.foregroundWaitMillis
            while (effective() && needsConfirmation() && now() < deadline) {
                val completed = withTimeoutOrNull((deadline - now()).coerceAtLeast(1)) {
                    readRoot()
                    true
                } ?: false
                if (!completed || !effective() || !needsConfirmation()) break
                val remaining = deadline - now()
                if (remaining <= 0) break
                wait(minOf(policy.foregroundRetryMillis, remaining))
            }
        }
        job = next
        next.start()
        return next
    }

    @Synchronized
    fun cancel() {
        job?.cancel()
        job = null
        // Keep the consumed boundary. Only a real new boundary can rearm it.
    }
}
