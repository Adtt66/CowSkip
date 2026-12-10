package com.sheepskip.app.engine

import li.gkd.app.subscription.RawSubscription
import li.gkd.app.subscription.RawSubscriptionParser

/** Maps upstream GKD v1.13.2 parsed subscriptions to the existing dispatcher model. */
object GkdNativeLoader {
    internal const val COOLAPK_FEEDBACK_ROW = "@[clickable=true] >(1,2) [text=\"不感兴趣\"][visibleToUser=true]"

    data class Loaded(
        val version: Int,
        val byApp: HashMap<String, MutableList<Rule>>,
        val global: MutableList<Rule>,
        val ruleCount: Int,
        val appCount: Int,
        val categoryEnable: Map<String, Boolean>,
        val subscriptionId: Long,
        val subscription: RawSubscription,
    )

    fun load(raw: String): Loaded {
        val subscription = RawSubscriptionParser.parse(raw, preservePositions = true)
        val byApp = HashMap<String, MutableList<Rule>>()
        val global = ArrayList<Rule>()
        val appIds = HashSet<String>()
        // A built-in and a downloaded layer can declare the same subscription ID.
        val loadScope = "${subscription.id}:${java.util.UUID.randomUUID()}"
        for (app in subscription.apps) {
            if (app.id.isBlank() || !appIds.add(app.id)) continue
            val rules = adaptGroups(app.groups, app.id, "gkd:${app.id}", subscription.id, loadScope)
            if (rules.isNotEmpty()) byApp[app.id] = rules
        }
        global.addAll(adaptGroups(subscription.globalGroups, "", "gkd:global", subscription.id, loadScope,
            subscription.globalGroupAppGroupNameDisableMap))
        return Loaded(
            subscription.version, byApp, global, global.size + byApp.values.sumOf { it.size },
            byApp.size, categoryDefaults(subscription),
            subscription.id, subscription,
        )
    }

    private fun adaptGroups(
        groups: List<RawSubscription.RawGroupProps>, pkg: String, prefix: String, subscriptionId: Long, loadScope: String,
        excludedAppsByGroup: Map<Int, Set<String>> = emptyMap(),
    ): MutableList<Rule> {
        val groupKeys = HashSet<Int>()
        val explicitKeys = groups.mapNotNullTo(HashSet()) { it.key.takeIf { key -> key >= 0 } }
        val rules = ArrayList<Rule>()
        for ((index, group) in groups.withIndex()) {
            if (!groupKeys.add(group.key)) continue
            val legacyGroupId = if (group.key >= 0) group.key else index
            val groupId = if (group.key < 0 && index in explicitKeys) group.key else legacyGroupId
            val legacyPrefix = if (groupId != legacyGroupId) "$prefix:$legacyGroupId" else null
            rules.addAll(adaptGroup(group, pkg, "$prefix:$groupId", legacyPrefix, subscriptionId, loadScope, index,
                excludedAppsByGroup[group.key].orEmpty()))
        }
        NativeRuleRuntime.bindRules(rules)
        return rules
    }

    private fun adaptGroup(
        group: RawSubscription.RawGroupProps, pkg: String, prefix: String, legacyPrefix: String?,
        subscriptionId: Long, loadScope: String, groupIndex: Int, excludedApps: Set<String>,
    ): List<Rule> {
        val groupScope = if (pkg.isEmpty()) "$loadScope:global:$groupIndex" else "$loadScope:app:$pkg:$groupIndex"
        val type = GkdJson5Converter.ruleType(group.name, "")
        val category = GkdRuleFormat.mapCategory(GkdJson5Converter.categorize(group.name))
        val disabledApps = (group as? RawSubscription.RawGlobalGroup)?.apps.orEmpty()
            .filter { it.enable == false }.mapTo(HashSet()) { it.id }
        val ruleKeys = HashSet<Int>()
        val out = ArrayList<Rule>()
        val states = HashMap<String, RuleActionState>()
        var legacyIndex = 0
        for ((rawIndex, raw) in group.rules.withIndex()) {
            val matches = raw.matches.orEmpty()
            val targets = if (matches.isEmpty()) raw.anyMatches.orEmpty() else listOf(matches.last())
            if (targets.isEmpty()) continue
            val ruleIndex = legacyIndex++
            val id = "$prefix:$ruleIndex"
            if (raw.key?.let { !ruleKeys.add(it) } == true) continue
            // Dropping an invalid prerequisite could turn it into an unconditional click.
            if (raw.getAllSelectorStrings().any { it.isBlank() }) continue
            val alternativesId = if (targets.size > 1) "$groupScope:$rawIndex" else null
            for ((branch, target) in targets.withIndex()) {
                val rule = toRule(
                    raw, group, "$id:$branch", pkg, category, type, target, disabledApps,
                    legacyPrefix?.let { "$it:$ruleIndex:$branch" }, alternativesId,
                    subscriptionId, loadScope, groupIndex, rawIndex,
                ).copy(nativeGlobalExcludedApps = excludedApps).also { it.isGlobal = pkg.isEmpty() }
                // 未知动作不能冒充 none 前置成功；只有显式 none 可以保留。
                if (rule.actionKind == ActionKind.NONE && raw.action != "none") continue
                rule.shareActionState(states)
                out.add(rule)
            }
        }
        return out
    }

    private fun toRule(
        raw: RawSubscription.RawRuleProps,
        group: RawSubscription.RawGroupProps,
        id: String,
        pkg: String,
        category: RuleCategory,
        type: String,
        target: String,
        disabledApps: Set<String>,
        legacyDisableId: String?,
        alternativesId: String?,
        subscriptionId: Long,
        loadScope: String,
        groupIndex: Int,
        rawIndex: Int,
    ): Rule {
        val props = raw as? RawSubscription.RawAppRuleProps
        val groupProps = group as? RawSubscription.RawAppRuleProps
        val version = props?.versionCode ?: groupProps?.versionCode
        val versionName = props?.versionName ?: groupProps?.versionName
        val globalGroupApps = (group as? RawSubscription.RawGlobalGroup)?.apps.orEmpty().associateBy { it.id }
        val globalRuleApps = (raw as? RawSubscription.RawGlobalRule)?.apps.orEmpty().associateBy { it.id }
        val globalApps = (globalGroupApps.keys + globalRuleApps.keys).associateWith { appId ->
            val parent = globalGroupApps[appId]
            val child = globalRuleApps[appId]
            RawSubscription.RawGlobalApp(
                id = appId, enable = parent?.enable,
                activityIds = child?.activityIds ?: parent?.activityIds,
                excludeActivityIds = child?.excludeActivityIds ?: parent?.excludeActivityIds,
                versionCode = child?.versionCode ?: parent?.versionCode,
                versionName = child?.versionName ?: parent?.versionName,
            )
        }
        val swipe = raw.swipeArg
        val start = swipe?.start
        val end = swipe?.end ?: start
        val sx = start?.x ?: start?.left.orEmpty()
        val sy = start?.y ?: start?.top.orEmpty()
        val actionKind = when {
            raw.action == "swipe" && sx.isNotEmpty() && sy.isNotEmpty() -> ActionKind.SWIPE_ARG
            raw.action == "longClickCenter" -> ActionKind.LONG_CLICK_CENTER
            raw.action == "clickNode" -> ActionKind.CLICK_NODE
            raw.action == "longClickNode" -> ActionKind.LONG_CLICK_NODE
            // 酷安反馈行本身可点。「跳过」文案不是此行的动作依据，只允许节点点击。
            (raw.action == null || raw.action == "click") && raw.position == null && raw.swipeArg == null &&
                subscriptionId == 667L && pkg == "com.coolapk.market" && group.key == 0 &&
                group.name == "分段广告-信息流广告" && raw.key == 1 &&
                raw.preKeys == listOf(0, 2) && raw.matches.isNullOrEmpty() &&
                target == COOLAPK_FEEDBACK_ROW -> ActionKind.CLICK_NODE
            else -> GkdRuleFormat.mapAction(raw.action)
        }
        val position = raw.position?.takeUnless { actionKind.isNodeOnly }?.let { p ->
            RulePosition(p.left, p.top, p.right, p.bottom)
        }?.takeIf { it.left != null || it.top != null || it.right != null || it.bottom != null }
        val matches = raw.matches.orEmpty()
        val actionMaximumKey = raw.actionMaximumKey ?: group.actionMaximumKey
        val actionCdKey = raw.actionCdKey ?: group.actionCdKey
        // 数值只继承同组原始规则；scopeKeys 仅参与运行时状态引用。
        val actionMaximum = raw.actionMaximum
            ?: actionMaximumKey?.let { key -> group.rules.find { it.key == key }?.actionMaximum }
            ?: group.actionMaximum
        val actionCd = raw.actionCd
            ?: actionCdKey?.let { key -> group.rules.find { it.key == key }?.actionCd }
            ?: group.actionCd
            ?: 1_000L
        return Rule(
            id = id, source = RuleSource.GKD, category = category, pkg = pkg,
            matchSelector = target, groupName = group.name, groupDesc = group.desc.orEmpty(), groupKey = group.key,
            skipType = type,
            contextSelectors = if (matches.isNotEmpty()) matches.dropLast(1) else emptyList(),
            anyContextSelectors = if (matches.isNotEmpty()) raw.anyMatches.orEmpty() else emptyList(),
            excludeAllMatches = raw.excludeMatches.orEmpty() + raw.excludeAllMatches.orEmpty(),
            activityIds = (props?.activityIds ?: groupProps?.activityIds)?.takeUnless { it.isEmpty() },
            excludeActivityIds = (props?.excludeActivityIds ?: groupProps?.excludeActivityIds).orEmpty(),
            nativeVersionCode = version, nativeVersionName = versionName, nativeGlobalApps = globalApps,
            key = raw.key, preKeys = raw.preKeys.orEmpty(),
            matchTimeMs = raw.matchTime ?: group.matchTime ?: 0L,
            matchDelayMs = raw.matchDelay ?: group.matchDelay ?: 0L,
            actionMax = actionMaximum ?: 0,
            actionDelayMs = raw.actionDelay ?: group.actionDelay ?: 0L,
            nativeActionCdMs = actionCd,
            resetMatch = raw.resetMatch ?: group.resetMatch ?: "activity",
            actionMaximumKey = actionMaximumKey,
            actionCdKey = actionCdKey,
            priorityTimeMs = raw.priorityTime ?: group.priorityTime ?: 0L,
            forcedTimeMs = raw.forcedTime ?: group.forcedTime ?: 0L,
            fastQuery = raw.fastQuery ?: group.fastQuery ?: false,
            actionKind = actionKind,
            swipeStartX = sx, swipeStartY = sy,
            swipeEndX = end?.x ?: end?.left ?: sx, swipeEndY = end?.y ?: end?.top ?: sy,
            swipeDurationMs = swipe?.duration?.coerceIn(50L, 2000L) ?: 300L,
            position = position, note = group.name, disabledApps = disabledApps,
            disableIfAppGroupMatch = (group as? RawSubscription.RawGlobalGroup)?.disableIfAppGroupMatch.orEmpty(),
            legacyDisableId = legacyDisableId,
            nativeAlternativesId = alternativesId,
            defaultEnabled = group.enable,
            nativeSubscriptionId = subscriptionId, nativeScopeId = loadScope,
            nativeGroupIndex = groupIndex, nativeRuleIndex = rawIndex,
            scopeKeys = group.scopeKeys,
            order = raw.order ?: group.order,
            priorityActionMaximum = raw.priorityActionMaximum ?: group.priorityActionMaximum,
            matchRoot = raw.matchRoot ?: group.matchRoot,
            nativeMatchTimeMs = raw.matchTime ?: group.matchTime,
            nativeActionMaximum = actionMaximum,
            matchAnyApp = (group as? RawSubscription.RawGlobalGroup)?.matchAnyApp ?: true,
            matchSystemApp = (group as? RawSubscription.RawGlobalGroup)?.matchSystemApp ?: false,
            matchLauncher = (group as? RawSubscription.RawGlobalGroup)?.matchLauncher ?: false,
            nativeGlobalIncludedApps = globalGroupApps.keys,
        ).also { it.isGlobal = pkg.isEmpty() }
    }

    /** 缓存路径也复用原生解析语义；失败返回空表，不能混入上次的类别默认值。 */
    fun parseCategoriesHeader(raw: String): Map<String, Boolean> = try {
        categoryDefaults(RawSubscriptionParser.parse(raw, preservePositions = true))
    } catch (_: Exception) {
        emptyMap()
    }

    private fun categoryDefaults(subscription: RawSubscription): Map<String, Boolean> =
        subscription.categories.distinctBy { it.key }.associate { it.name to (it.enable ?: false) }
}
