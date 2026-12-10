package com.sheepskip.app.engine

import li.gkd.app.matching.ForegroundRuleSnapshot
import li.gkd.app.matching.MatchWork
import li.gkd.app.matching.query.RuleQueryNodes
import li.gkd.app.matching.query.queryRules
import li.gkd.app.model.ActionResult
import li.gkd.app.rule.ResolvedRule
import li.gkd.app.rule.RuleDelayKind
import li.gkd.app.rule.RuleStatus

/** 专属/本地 → 全局开屏 → 品牌补充；各层复用同一原生查询与动作通道。 */
internal suspend fun <N : Any> queryGkdWithSupplements(
    work: MatchWork,
    primary: ForegroundRuleSnapshot,
    supplements: ForegroundRuleSnapshot,
    nodes: RuleQueryNodes<N>,
    source: N?,
    isCurrent: () -> Boolean,
    schedule: (ResolvedRule, RuleDelayKind, Long) -> Unit,
    correctApp: (String) -> Unit,
    completed: (ResolvedRule, N, ActionResult) -> Unit,
    observed: ((ResolvedRule, String, Boolean, ActionResult?) -> Unit)? = null,
    isGlobalSplash: (ResolvedRule) -> Boolean = { false },
    forced: Boolean = false,
) {
    val globals = primary.globalRules.filter(isGlobalSplash)
    val tiers = if (globals.isEmpty()) listOf(primary, supplements) else listOf(
        ForegroundRuleSnapshot(primary.topActivity, primary.blockMatch,
            primary.ruleSummary.copy(globalRules = primary.ruleSummary.globalRules.filterNot(isGlobalSplash))),
        ForegroundRuleSnapshot(primary.topActivity, primary.blockMatch,
            primary.ruleSummary.copy(globalRules = globals, appIdToRules = emptyMap())),
        supplements,
    ).filter { it.currentRules.isNotEmpty() }
    for ((index, tier) in tiers.withIndex()) {
        var blocked = tier.currentRules.any {
            val status = it.status
            status == RuleStatus.MatchDelay || status == RuleStatus.ActionDelay || status == RuleStatus.Cooldown
        }
        var dispatched = false
        val tierNodes = object : RuleQueryNodes<N> by nodes {
            override suspend fun root(): N? = nodes.root().also { if (it == null) blocked = true }
            override fun appId(node: N): String? = nodes.appId(node).also { if (it == null) blocked = true }
            override suspend fun perform(rule: ResolvedRule, node: N): ActionResult {
                dispatched = true
                return nodes.perform(rule, node)
            }
        }
        suspend fun queryTier(eventSource: N?) {
            queryRules(work, tier, tierNodes, eventSource, forced,
                { isCurrent() && (index == 0 || !dispatched) },
                { rule, kind, delay -> blocked = true; schedule(rule, kind, delay) }, correctApp, completed,
                observed = { rule, reason, matched, result ->
                    observed?.invoke(rule, reason, matched, result)
                    if (matched || (reason != "not_matched" && reason != "ActionLimitReached" &&
                            reason != "MatchTimeout" && reason != "PrerequisitePending" && reason != "app_scope_excluded")) blocked = true
                })
        }
        queryTier(if (index == 0) source else null)
        work.ensureCurrent()
        if (blocked || dispatched || !isCurrent()) return
        // 同一次事件有界补一次完整根核对；局部未命中不能直接跳层，也不能饿死后续全局候选。
        if (index == 0 && source != null) {
            queryTier(null)
            work.ensureCurrent()
            if (blocked || dispatched || !isCurrent()) return
        }
    }
}
