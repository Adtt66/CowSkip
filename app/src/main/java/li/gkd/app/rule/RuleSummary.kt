package li.gkd.app.rule

import li.gkd.app.subscription.RawSubscription

// Execution summary from GKD; SheepSkip renders its own settings and status UI.
data class RuleSummary(
    val globalRules: List<GlobalRule> = emptyList(),
    val globalGroups: List<ResolvedGlobalGroup> = emptyList(),
    val appIdToGlobalGroupCount: Map<String, Int> = emptyMap(),
    val appIdToRules: Map<String, List<AppRule>> = emptyMap(),
    val appIdToGroups: Map<String, List<RawSubscription.RawAppGroup>> = emptyMap(),
    val appIdToAllGroups: Map<String, List<ResolvedAppGroup>> = emptyMap(),
)
