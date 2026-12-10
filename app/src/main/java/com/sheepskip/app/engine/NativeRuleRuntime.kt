package com.sheepskip.app.engine

/** 扫描信号可合并，窗口状态/输入事件仍由原串行队列保序。 */
internal class CoalescedScanEvents(
    private val enqueue: (Runnable) -> Unit,
    private val cancel: (Runnable) -> Unit,
) {
    private val pending = hashMapOf<String, Runnable>()

    @Synchronized
    fun post(key: String, action: () -> Unit) {
        pending.remove(key)?.let(cancel)
        lateinit var task: Runnable
        task = Runnable {
            val current = synchronized(this) {
                if (pending[key] !== task) false else { pending.remove(key); true }
            }
            if (current) action()
        }
        pending[key] = task
        enqueue(task)
    }
}

/** 快路只允许使用完整有序候选的旧格式前缀，遇原生或无法安全表达的规则立即止步。 */
internal fun legacyFastPrefix(ordered: List<Rule>, safe: (Rule) -> Boolean): List<Rule> =
    ordered.takeWhile { it.nativeScopeId == null && safe(it) }

/** 首批仅接应用内广告点击；整批预检，不能跳过不支持的优先规则。 */
internal object InappLiveQueryPolicy {
    fun supports(rule: Rule): Boolean {
        if (!rule.valid || rule.compiled == null || rule.category == RuleCategory.SPLASH ||
            rule.skipType !in setOf("segment_ad", "local_ad") || rule.position != null ||
            rule.coordPoint != null || rule.actionSelector != null || rule.clickTimes > 1 ||
            rule.matchRoot == true) return false
        if (rule.nativeScopeId != null) {
            return rule.actionKind == ActionKind.CLICK || rule.actionKind == ActionKind.CLICK_CENTER ||
                (rule.actionKind == ActionKind.CLICK_NODE && rule.nativeSubscriptionId == 667L &&
                    rule.pkg == "com.coolapk.market" && rule.groupKey == 0 && rule.key == 1 &&
                    rule.groupName == "分段广告-信息流广告" && rule.preKeys == listOf(0, 2) &&
                    rule.matchSelector == GkdNativeLoader.COOLAPK_FEEDBACK_ROW)
        }
        if (!rule.id.startsWith("brand_") || !rule.fastQuery || rule.actionKind != ActionKind.CLICK_CENTER) return false
        val conditions = listOfNotNull(rule.compiled, rule.compiledExclude) +
            rule.compiledContext + rule.compiledAnyContext + rule.compiledExcludeAll
        return conditions.all { it.fastQueryList.isNotEmpty() && !LocalQuerySafety.requiresFullTree(it) }
    }

    fun supportsBatch(ordered: List<Rule>): Boolean = ordered.isNotEmpty() && ordered.all(::supports)
}

/** 原生运行身份只在同一次订阅加载和应用查询域内解析。 */
internal object NativeRuleRuntime {
    /** GKD app include：点号开头按包名展开，其余保留完整前缀。未知页和旧排除不放宽。 */
    fun appActivityEligible(pkg: String, activity: String?, includes: List<String>?, excludes: List<String>): Boolean {
        /*
         * Activity 读不到 = 不做页面判定，直接放行（2026-12-02 用户定板，对齐 GKD）。
         *
         * GKD 的 AppRule.matchActivity（gkd-app/.../rule/AppRule.kt:39-45）第一句就是
         * `activityId ?: return true` —— 读不到 Activity 时连 excludeActivityIds 都不看，
         * 规则照常参与匹配，只要求包名一致。原来的 `return includes.isNullOrEmpty()`
         * 是我们自己加的更严的闸：服务重连时若目标应用已在前台、且页面没有切换，
         * 系统不会再发窗口事件，currentActivity 一直为空，于是所有带 activityIds 的
         * 规则整组失效（1202_004755 实测 REJ6-NULL 2061 次，微信原图组 0 命中）。
         * 用户明确选择「走第一条」：完全对齐 GKD，接受读不到页面时的误触风险。
         */
        if (activity.isNullOrEmpty()) return true
        val full = if (activity.startsWith('.')) pkg + activity else activity
        if (!includes.isNullOrEmpty() && includes.none { id ->
                full.startsWith(if (id.startsWith('.')) pkg + id else id)
            }) return false
        val short = if (full.startsWith("$pkg.")) full.substring(pkg.length) else full
        return excludes.none { id ->
            full.endsWith(id) || short.startsWith(id) || full.startsWith(id)
        }
    }

    enum class ClickOutcome(val accepted: Boolean, val reason: String) {
        NODE(true, "matched_node_accepted"),
        CENTER(true, "matched_center_dispatched"),
        CENTER_REJECTED(false, "matched_center_rejected"),
        FALLBACK_BLOCKED(false, "matched_center_not_allowed"),
    }

    /** GKD 的顺序；中心手势仍须通过宿主的安全条件。 */
    inline fun dispatchOrdinaryClick(clickable: Boolean, allowCenter: Boolean,
        clickMatchedNode: () -> Boolean, clickMatchedCenter: () -> Boolean): ClickOutcome {
        if (clickable && clickMatchedNode()) return ClickOutcome.NODE
        if (!allowCenter) return ClickOutcome.FALLBACK_BLOCKED
        return if (clickMatchedCenter()) ClickOutcome.CENTER else ClickOutcome.CENTER_REJECTED
    }

    fun sameExecution(first: Rule, second: Rule): Boolean =
        first === second || first.sharesActionStateWith(second)

    fun scopedRules(rule: Rule, rules: List<Rule>): List<Rule> {
        val scope = rule.nativeScopeId ?: return rules.filter {
            it.pkg == rule.pkg && it.groupKey == rule.groupKey && it.groupName == rule.groupName &&
                it.id.substringBeforeLast(':').substringBeforeLast(':') ==
                rule.id.substringBeforeLast(':').substringBeforeLast(':')
        }
        val candidates = rules.filter {
            it.nativeScopeId == scope && it.nativeSubscriptionId == rule.nativeSubscriptionId && it.pkg == rule.pkg
        }
        val own = candidates.filter { it.nativeGroupIndex == rule.nativeGroupIndex }
        val others = rule.scopeKeys.orEmpty().distinct().filter { it != rule.groupKey }.flatMap { key ->
            val group = candidates.firstOrNull { it.groupKey == key }?.nativeGroupIndex
            if (group == null) emptyList() else candidates.filter { it.nativeGroupIndex == group }
        }
        return own + others
    }

    fun prerequisiteReady(rule: Rule, previous: Rule?, rules: List<Rule>): Boolean {
        if (rule.preKeys.isEmpty()) return true
        if (previous == null) return false
        // 无法解析的前置保持拒绝；这是防误触的有意安全收紧。
        return scopedRules(rule, rules).any {
            it.key in rule.preKeys && sameExecution(it, previous)
        }
    }

    data class References(val count: RuleActionState, val cooldown: RuleActionState)

    fun bindRules(rules: List<Rule>) {
        val states = HashMap<String, RuleActionState>()
        // 动态加入同一原始规则的替代分支时，优先接回已经绑定的执行状态。
        rules.filter { it.actionState.referencesBound }.forEach { it.shareActionState(states) }
        rules.forEach { it.shareActionState(states) }
        // 上游先构造完整域，再按组和原始规则顺序逐条绑定；排序参数不参与此顺序。
        val ordered = rules.sortedWith(compareBy<Rule> { it.nativeGroupIndex ?: 0 }
            .thenBy { it.nativeRuleIndex ?: 0 })
        for (rule in ordered) {
            if (rule.actionState.referencesBound) continue
            val domain = if (rule.actionMaximumKey == null && rule.actionCdKey == null) emptyList()
                else scopedRules(rule, ordered)
            rule.actionState.bindReferences(
                domain.firstOrNull { rule.actionMaximumKey != null && it.key == rule.actionMaximumKey }?.actionState,
                domain.firstOrNull { rule.actionCdKey != null && it.key == rule.actionCdKey }?.actionState,
            )
        }
    }

    fun references(rule: Rule, rules: List<Rule>): References {
        if (!rule.actionState.referencesBound) {
            // 动态构造/复制的规则只首次绑定；每轮重绑会把正向引用错误合并到链尾。
            bindRules(if (rules.any { it === rule }) rules else rules + rule)
        }
        return References(rule.actionState, rule.actionState)
    }

    fun actionAllowed(rule: Rule, rules: List<Rule>, now: Long): Boolean {
        val refs = references(rule, rules)
        val maximum = rule.nativeActionMaximum
        return (maximum == null || refs.count.actionCount < maximum) &&
            now - refs.cooldown.lastActionAt >= rule.actionCooldownMs(1_000L)
    }

    fun matchDelayRemaining(now: Long, changedAt: Long, matchDelay: Long): Long =
        (matchDelay - (now - changedAt)).coerceAtLeast(0L)

    fun matchExpired(now: Long, changedAt: Long, matchDelay: Long, matchTime: Long?): Boolean =
        matchTime != null && now - changedAt > matchDelay + matchTime

    fun priorityReady(now: Long, changedAt: Long, matchDelay: Long, priorityTime: Long,
        count: Int, maximum: Int): Boolean =
        priorityTime > 0L && count < maximum && now - changedAt < matchDelay + priorityTime
}
