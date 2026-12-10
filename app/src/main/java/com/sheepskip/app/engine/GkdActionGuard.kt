package com.sheepskip.app.engine

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext

/** Product payment/page guard at the actual platform operation, including click fallback. */
internal class GkdActionGuard(private val permitted: () -> Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<GkdActionGuard>
    fun check() {
        if (!permitted()) throw CancellationException("host_action_protected")
    }
}

internal suspend fun checkGkdActionGuard() {
    currentCoroutineContext()[GkdActionGuard]?.check()
}
