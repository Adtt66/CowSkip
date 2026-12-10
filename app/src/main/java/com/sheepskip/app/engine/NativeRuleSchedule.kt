package com.sheepskip.app.engine

/** 原生执行资格的纯内存视图；Ready只允许查询，不证明选择器命中或授权自动循环。 */
internal object NativeRuleSchedule {
    enum class Status { READY, LIMIT, PREREQUISITE, MATCH_DELAY, TIMEOUT, COOLDOWN, ACTION_DELAY }
    data class State(val status: Status, val deadline: Long? = null)

    fun state(rule: Rule, now: Long, prerequisite: Boolean, actionDeadline: Long? = null,
        ignoreMatchTime: Boolean = false): State {
        val maximum = rule.nativeActionMaximum
        if (maximum != null && rule.actionCount >= maximum) return State(Status.LIMIT)
        if (!prerequisite) return State(Status.PREREQUISITE)
        val matchDelay = rule.matchDelayMs
        val matchStart = rule.wakeAt + matchDelay
        val matchTime = if (ignoreMatchTime) null else rule.nativeMatchTimeMs
        val expires = matchTime?.let { matchStart + it }
        fun waiting(status: Status, at: Long) = State(status, at.takeIf { expires == null || it <= expires })
        if (matchDelay > 0L && NativeRuleRuntime.matchDelayRemaining(now, rule.wakeAt, matchDelay) > 0L)
            return waiting(Status.MATCH_DELAY, matchStart)
        if (NativeRuleRuntime.matchExpired(now, rule.wakeAt, matchDelay, matchTime)) return State(Status.TIMEOUT)
        val cooldown = rule.lastActionAt + rule.actionCooldownMs(1_000L)
        if (now < cooldown) return waiting(Status.COOLDOWN, cooldown)
        if (actionDeadline != null && now < actionDeadline) return waiting(Status.ACTION_DELAY, actionDeadline)
        return State(Status.READY)
    }

    /** 聚合只提供未来状态转换点；Ready、前置等待及终结均不创建自唤醒。 */
    fun nextDeadline(states: Iterable<State>, now: Long): Long? = states.asSequence()
        .filter { it.status == Status.MATCH_DELAY || it.status == Status.COOLDOWN || it.status == Status.ACTION_DELAY }
        .mapNotNull { it.deadline }.filter { it > now }.minOrNull()
}

/** 同一查询槽保留最终请求；执行间至少100ms，重复信号不推迟原截止而饿死尾事件。 */
internal class RuleScanRequests(
    private val clock: () -> Long,
    enqueue: (Runnable, Long) -> Unit,
    cancel: (Runnable) -> Unit,
) {
    private val wake = SingleScanWake(clock, enqueue, cancel)
    private var lastStartedAt: Long? = null
    private var requested: (() -> Unit)? = null
    val scheduled: Boolean get() = wake.scheduled

    fun request(action: () -> Unit) {
        requested = action
        val now = clock()
        wake.request(maxOf(now, lastStartedAt?.plus(100L) ?: now)) {
            val next = requested
            requested = null
            lastStartedAt = clock()
            next?.invoke()
        }
    }

    fun clear() {
        requested = null
        wake.clear()
    }
}
