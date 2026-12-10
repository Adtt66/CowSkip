package com.sheepskip.app.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import li.gkd.app.subscription.RawSubscription
import li.gkd.app.subscription.RawSubscriptionParser

/** Creation/migration boundary only. Never called by the execution catalog or host. */
internal object GkdSupplementRules {
    const val SUBSCRIPTION_ID = -2026120401L
    const val USER_SUBSCRIPTION_ID = -2L

    fun isUserLocal(rule: Rule): Boolean = rule.source == RuleSource.USER || rule.source == RuleSource.LEARNED
    data class Loaded(val subscription: RawSubscription,
        val models: Map<Pair<String, Int>, List<Rule>>, val suspendedIds: List<String>)

    fun load(models: List<Rule>, userLocal: Boolean = false): Loaded {
        val suspended = arrayListOf<String>()
        val accepted = models.distinctBy { it.pkg to it.id }.filter { rule ->
            val supported = rule.nativeScopeId == null && rule.pkg.isNotEmpty() &&
                rule.matchSelector.isNotBlank() && rule.coordPoint == null && rule.edge == null &&
                rule.gestureBounds == null && rule.excludeSelector == null && rule.groupMax == 0 &&
                !rule.forceClick && rule.disableIfAppGroupMatch.isEmpty() &&
                rule.clickTimes == 1 && rule.scopeKeys.isNullOrEmpty() && rule.pkg !in rule.disabledApps &&
                rule.actionKind in setOf(ActionKind.CLICK, ActionKind.CLICK_NODE,
                    ActionKind.CLICK_CENTER, ActionKind.LONG_CLICK, ActionKind.LONG_CLICK_NODE,
                    ActionKind.LONG_CLICK_CENTER, ActionKind.BACK, ActionKind.SWIPE_LEFT, ActionKind.SWIPE_ARG)
            if (!supported) suspended.add(rule.id)
            supported
        }
        val index = linkedMapOf<Pair<String, Int>, List<Rule>>()
        val apps = accepted.groupBy { it.pkg }.map { (pkg, rules) ->
            val groups = rules.groupBy { it.groupName }.entries.map { (name, entries) ->
                // Group identity must survive adding/removing another group or changing input order.
                val key = name.hashCode()
                check(pkg to key !in index) { "Conflicting local group identity: $pkg/$name" }
                check(entries.map { it.key ?: it.id.hashCode() }.distinct().size == entries.size) {
                    "Conflicting local rule identity: $pkg/$name"
                }
                index[pkg to key] = entries
                buildJsonObject {
                    put("key", key)
                    put("name", name.ifEmpty { "本地补充" })
                    put("ignoreGlobalGroupMatch", true)
                    put("rules", JsonArray(entries.map(::rawRule)))
                }
            }
            buildJsonObject { put("id", pkg); put("groups", JsonArray(groups)) }
        }
        val json = buildJsonObject {
            put("id", if (userLocal) USER_SUBSCRIPTION_ID else SUBSCRIPTION_ID)
            put("name", if (userLocal) "用户本地规则" else "牛跳跳内置补充规则"); put("version", 1)
            put("apps", JsonArray(apps))
        }
        return Loaded(RawSubscriptionParser.parse(json.toString(), preservePositions = true), index, suspended)
    }

    private fun strings(values: List<String>) = JsonArray(values.map(::JsonPrimitive))
    private fun position(x: String, y: String) = buildJsonObject { put("x", x); put("y", y) }

    private fun rawRule(rule: Rule): JsonObject = buildJsonObject {
        put("key", rule.key ?: rule.id.hashCode())
        put("name", rule.id)
        put("matches", strings(rule.contextSelectors + rule.matchSelector + listOfNotNull(rule.actionSelector)))
        if (rule.anyContextSelectors.isNotEmpty()) put("anyMatches", strings(rule.anyContextSelectors))
        if (rule.excludeAllMatches.isNotEmpty()) put("excludeAllMatches", strings(rule.excludeAllMatches))
        rule.activityIds?.let { put("activityIds", strings(it)) }
        if (rule.excludeActivityIds.isNotEmpty()) put("excludeActivityIds", strings(rule.excludeActivityIds))
        if (rule.preKeys.isNotEmpty()) put("preKeys", JsonArray(rule.preKeys.map(::JsonPrimitive)))
        put("action", when (rule.actionKind) {
            ActionKind.CLICK -> if (rule.position == null) "click" else "clickCenter"
            ActionKind.CLICK_NODE -> "clickNode"
            ActionKind.CLICK_CENTER -> "clickCenter"
            ActionKind.LONG_CLICK -> "longClick"
            ActionKind.LONG_CLICK_NODE -> "longClickNode"
            ActionKind.LONG_CLICK_CENTER -> "longClickCenter"
            ActionKind.BACK -> "back"
            ActionKind.SWIPE_LEFT, ActionKind.SWIPE_ARG -> "swipe"
            else -> error("Unsupported action ${rule.actionKind}")
        })
        rule.position?.let { p -> put("position", buildJsonObject {
            p.left?.let { put("left", it) }; p.right?.let { put("right", it) }
            p.top?.let { put("top", it) }; p.bottom?.let { put("bottom", it) }
        }) }
        if (rule.actionKind == ActionKind.SWIPE_LEFT || rule.actionKind == ActionKind.SWIPE_ARG) {
            val left = rule.actionKind == ActionKind.SWIPE_LEFT
            put("swipeArg", buildJsonObject {
                put("start", position(if (left) "screenWidth * 0.85" else rule.swipeStartX,
                    if (left) "screenHeight / 2" else rule.swipeStartY))
                put("end", position(if (left) "screenWidth * 0.15" else rule.swipeEndX,
                    if (left) "screenHeight / 2" else rule.swipeEndY))
                put("duration", rule.swipeDurationMs)
            })
        }
        put("fastQuery", rule.fastQuery)
        rule.matchRoot?.let { put("matchRoot", it) }
        put("resetMatch", rule.resetMatch)
        if (rule.matchTimeMs > 0) put("matchTime", rule.matchTimeMs)
        if (rule.matchDelayMs > 0) put("matchDelay", rule.matchDelayMs)
        if (rule.actionDelayMs > 0) put("actionDelay", rule.actionDelayMs)
        (rule.nativeActionMaximum ?: rule.actionMax.takeIf { it > 0 })?.let { put("actionMaximum", it) }
        // Custom cd is seconds; preserve an explicit zero separately from the native default.
        (rule.nativeActionCdMs ?: (rule.actionCdS * 1000L).takeIf { it > 0 })?.let { put("actionCd", it) }
        rule.actionMaximumKey?.let { put("actionMaximumKey", it) }
        rule.actionCdKey?.let { put("actionCdKey", it) }
        if (rule.priorityTimeMs > 0) put("priorityTime", rule.priorityTimeMs)
        if (rule.forcedTimeMs > 0) put("forcedTime", rule.forcedTimeMs)
        if (rule.verCodeMin != Int.MIN_VALUE || rule.verCodeMax != Int.MAX_VALUE) put("versionCode", buildJsonObject {
            if (rule.verCodeMin != Int.MIN_VALUE) put("minimum", rule.verCodeMin)
            if (rule.verCodeMax != Int.MAX_VALUE) put("maximum", rule.verCodeMax)
        })
        if (rule.verNameRegex.isNotEmpty()) put("versionName", buildJsonObject { put("pattern", rule.verNameRegex) })
    }
}
