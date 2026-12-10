package com.sheepskip.app

/** Pure decisions shared by recovery paths; elapsed clocks may reset across reboot. */
internal object KeepAlivePolicy {
    fun acceptCallback(active: Long, callback: Long): Boolean = active == callback
    fun allowGrantRetry(now: Long, last: Long, sameChannel: Boolean, userEvent: Boolean): Boolean =
        last == 0L || now < last || !sameChannel || now - last >= if (userEvent) 2_000L else 600_000L
    fun mergeShortcut(existing: List<String>, target: String): List<String> =
        (existing.filter { it.isNotBlank() && it != "null" } + target).distinct()
}
