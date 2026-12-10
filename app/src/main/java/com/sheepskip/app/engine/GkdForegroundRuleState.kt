package com.sheepskip.app.engine

import li.gkd.app.matching.ForegroundRuleSnapshot
import li.gkd.app.rule.RuleRuntime
import li.gkd.app.rule.RuleSummary

/** State transitions from AndroidForegroundState.applyTopActivity, including ScreenOn. */
internal class GkdForegroundRuleState {
    var screenResetPending = false
        private set

    fun screenOn() { screenResetPending = true }

    /** Called only after foreground confirmation; unrelated resume/reload calls do not mark ScreenOn. */
    fun apply(runtime: RuleRuntime, definitions: RuleSummary, previous: ForegroundRuleSnapshot,
        next: ForegroundRuleSnapshot, appReentered: Boolean, activityChanged: Boolean,
        definitionsChanged: Boolean, time: Long): Boolean {
        val appChanged = screenResetPending || appReentered || previous.topActivity.appId != next.topActivity.appId
        screenResetPending = false
        if (appChanged) {
            runtime.onAppChanged(time)
            definitions.globalRules.forEach { it.resetState(time) }
            definitions.appIdToRules[previous.topActivity.appId].orEmpty().forEach { it.resetState(time) }
            next.appRules.forEach { it.resetState(time) }
        } else if (activityChanged || definitionsChanged) next.currentRules.forEach { rule ->
            val retained = previous.currentRules.any { it.sameExecution(rule) }
            if (activityChanged || !retained) rule.onActivityTransition(time, retained)
        }
        return appChanged
    }
}
