package com.sheepskip.app.engine

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Captures the execution owner; never selects a different transport after a failed input. */
internal class AutomationActions(
    val tap: suspend (Float, Float, Long) -> Boolean,
    val swipe: suspend (Float, Float, Float, Float, Long) -> Boolean,
    val back: suspend () -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AutomationActions>
}
