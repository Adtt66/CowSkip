package li.gkd.app.matching.input

import kotlinx.coroutines.flow.MutableStateFlow
import li.gkd.app.matching.ForegroundRuleSnapshot
import li.gkd.app.rule.TopActivity

// Owned by the one bound SheepSkip service; execution semantics stay in GKD.
val foregroundRulesFlow = MutableStateFlow(ForegroundRuleSnapshot(blockMatch = true))
val currentTopActivity: TopActivity get() = foregroundRulesFlow.value.topActivity
@Volatile var appChangeTime: Long = 0L
