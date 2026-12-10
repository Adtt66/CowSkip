package li.gkd.app.rule

// Host presentation resources are omitted; execution states and evaluation are upstream.
enum class RuleStatus {
    Ready,
    ActionLimitReached,
    PrerequisitePending,
    MatchDelay,
    MatchTimeout,
    Cooldown,
    ActionDelay;

    val ok: Boolean
        get() = this == Ready

    val alive: Boolean
        get() = this != ActionLimitReached && this != PrerequisitePending && this != MatchTimeout
}

/** Shared production gate, with no diagnostic snapshots or strings on the normal path. */
fun evaluateRuleStatus(
    count: Int,
    maximum: Int?,
    prerequisite: Boolean,
    time: Long,
    changed: Long,
    matchDelay: Long,
    matchTime: Long?,
    trigger: Long,
    cooldown: Long,
    delay: Long,
    actionDelay: Long,
): RuleStatus =
    when {
        maximum != null && count >= maximum -> RuleStatus.ActionLimitReached
        !prerequisite -> RuleStatus.PrerequisitePending
        matchDelay > 0 && time - changed < matchDelay -> RuleStatus.MatchDelay
        matchTime != null && time - changed > matchTime + matchDelay -> RuleStatus.MatchTimeout
        trigger + cooldown > time -> RuleStatus.Cooldown
        delay > 0 && delay + actionDelay > time -> RuleStatus.ActionDelay
        else -> RuleStatus.Ready
    }
