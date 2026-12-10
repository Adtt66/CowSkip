package com.sheepskip.app.engine

import li.gkd.app.model.AppInfo
import li.gkd.app.rule.AppRule
import li.gkd.app.rule.GlobalRule
import li.gkd.app.rule.ResolvedAppGroup
import li.gkd.app.rule.ResolvedGlobalGroup
import li.gkd.app.rule.ResolvedRule
import li.gkd.app.rule.RuleRuntime
import li.gkd.app.rule.RuleSummary
import li.gkd.app.subscription.RawSubscription
import li.gkd.db.SubsItem

/** One definition graph per configuration, not per foreground package. */
internal class GkdExecutionCatalog(
    subscriptions: List<RawSubscription>,
    metadata: List<Rule>,
    private val runtime: RuleRuntime,
    private val appInfo: (String) -> AppInfo?,
    private val enabled: (String, Rule) -> Boolean,
    private val nativeDocuments: List<GkdRuleDocument.Loaded> = emptyList(),
    private val globalSplashEnabledApps: Set<String> = emptySet(),
    private val customSplashLabels: Set<String> = emptySet(),
) {
    private val supplementRules = java.util.Collections.newSetFromMap(
        java.util.IdentityHashMap<ResolvedRule, Boolean>())
    fun isSupplement(rule: ResolvedRule) = rule in supplementRules
    private data class AppEntry(val subscription: RawSubscription, val app: RawSubscription.RawApp,
        val group: RawSubscription.RawAppGroup)
    private data class GlobalEntry(val subscription: RawSubscription, val group: RawSubscription.RawGlobalGroup)
    private val apps = linkedMapOf<Pair<String, String>, AppEntry>()
    private val globals = linkedMapOf<String, GlobalEntry>()
    private val documentIds = nativeDocuments.mapTo(hashSetOf()) { it.subscription.id }
    private val modelIndex = (metadata.filter { it.nativeSubscriptionId !in documentIds } +
        nativeDocuments.flatMap { it.models }).filter { it.nativeScopeId != null }.groupBy {
        listOf(it.nativeSubscriptionId, it.pkg, it.groupKey, it.groupName, it.nativeRuleIndex)
    }
    private val diagnosticModels = modelIndex.values.flatten().groupBy { it.pkg }
    fun diagnosticModelsFor(pkg: String): List<Rule> = diagnosticModels[pkg].orEmpty()
    private val modelsByRule = java.util.IdentityHashMap<ResolvedRule, List<Rule>>()
    val identities = java.util.IdentityHashMap<ResolvedRule, Rule>()

    init {
        for (subscription in subscriptions) {
            for (app in subscription.apps) for (group in app.groups)
                apps[app.id to group.name] = AppEntry(subscription, app, group)
            for (group in subscription.globalGroups) globals[group.name] = GlobalEntry(subscription, group)
        }
        for (document in nativeDocuments) {
            val subscription = document.subscription
            for (app in subscription.apps) for (group in app.groups)
                apps[app.id to "${subscription.id}:${group.key}"] = AppEntry(subscription, app, group)
            for (group in subscription.globalGroups)
                globals["${subscription.id}:${group.key}"] = GlobalEntry(subscription, group)
        }
    }

    private fun identify(rule: ResolvedRule, subscription: RawSubscription, pkg: String,
        group: RawSubscription.RawGroupProps, index: Int) {
        val models = modelIndex[listOf(subscription.id, pkg, group.key, group.name, index)].orEmpty()
        modelsByRule[rule] = models
        models.firstOrNull()?.let { identities[rule] = it }
        if (subscription.id == GkdRuleDocument.BUILTIN_ID) supplementRules.add(rule)
    }

    private fun selected(pkg: String, rule: ResolvedRule): Boolean =
        modelsByRule[rule].orEmpty().let { it.isNotEmpty() && it.all { model -> enabled(pkg, model) } }

    // The construction/binding order follows GKD RuleSummaryBuilder.build(groups, appInfo, runtime).
    // SheepSkip's existing group-name layer replacement and per-rule switches are UI adapters only.
    val definitions: RuleSummary by lazy {
        val appRules = linkedMapOf<String, MutableList<AppRule>>()
        val appGroups = linkedMapOf<String, MutableList<ResolvedAppGroup>>()
        val globalRules = arrayListOf<GlobalRule>()
        val globalGroups = arrayListOf<ResolvedGlobalGroup>()
        val installed = (apps.keys.map { it.first } + globals.values.flatMap { entry ->
            entry.group.apps.orEmpty().map { it.id } + entry.group.rules.flatMap { raw -> raw.apps.orEmpty().map { it.id } }
        }).distinct().mapNotNull { pkg -> appInfo(pkg)?.let { pkg to it } }.toMap()
        // Scope keys are local to an app AND subscription. Global rules have a separate domain.
        val domains = linkedMapOf<Pair<RawSubscription, String?>,
            MutableMap<RawSubscription.RawGroupProps, List<ResolvedRule>>>()
        for ((key, entry) in apps) {
            val pkg = key.first
            if (!entry.group.valid) continue
            val group = ResolvedAppGroup(entry.group, entry.subscription, SubsItem(entry.subscription.id), null, entry.app, true)
            val rules = entry.group.rules.mapIndexedNotNull { index, raw ->
                AppRule(raw, group, installed[pkg], runtime).takeIf { it.enable }?.also { rule ->
                    identify(rule, entry.subscription, pkg, entry.group, index)
                }
            }
            appGroups.getOrPut(pkg) { arrayListOf() }.add(group)
            appRules.getOrPut(pkg) { arrayListOf() }.addAll(rules.filter { selected(pkg, it) })
            // Non-selected prerequisites remain bound; disabling a first step must not
            // turn a successor into an unconditional action.
            domains.getOrPut(entry.subscription to pkg) { linkedMapOf() }[entry.group] = rules
        }
        for (entry in globals.values) {
            if (!entry.group.valid) continue
            val manualApps = if (GkdJson5Converter.ruleType(entry.group.name, "") == SkipType.SPLASH.key)
                globalSplashEnabledApps else emptySet()
            val config = manualApps.takeIf { it.isNotEmpty() }?.let { apps ->
                li.gkd.db.SubsGlobalGroupConfig(exclude = apps.sorted().joinToString("\n") { "!$it" })
            }
            val labelSelector = if (entry.subscription.id == 667L && entry.group.key == 0 &&
                GkdJson5Converter.ruleType(entry.group.name, "") == SkipType.SPLASH.key)
                GlobalSplashPolicy.customLabelSelector(customSplashLabels) else null
            // 扩展原规则本身的候选条件，共享同一配额/冷却/排除，不创建第二执行器。
            val effectiveGroup = if (labelSelector == null) entry.group else entry.group.copy(
                rules = entry.group.rules.mapIndexed { index, raw ->
                    if (index != 0) raw else if (raw.matches.isNullOrEmpty())
                        raw.copy(anyMatches = raw.anyMatches.orEmpty() + labelSelector)
                    else raw.copy(matches = raw.matches.dropLast(1) + "(${raw.matches.last()}) || ($labelSelector)")
                })
            val group = ResolvedGlobalGroup(effectiveGroup, entry.subscription, SubsItem(entry.subscription.id), config)
            val rules = effectiveGroup.rules.mapIndexed { index, raw ->
                GlobalRule(raw, group, installed, runtime).also { rule ->
                    identify(rule, entry.subscription, "", entry.group, index)
                }
            }
            globalGroups.add(group)
            globalRules.addAll(rules.filter { identities.containsKey(it) })
            domains.getOrPut(entry.subscription to null) { linkedMapOf() }[effectiveGroup] = rules
        }
        for (domain in domains.values) domain.values.flatten().forEach { it.bindGroupRules(domain) }
        RuleSummary(globalRules = globalRules, globalGroups = globalGroups,
            appIdToRules = appRules, appIdToGroups = appGroups.mapValues { (_, groups) -> groups.map { it.group } },
            appIdToAllGroups = appGroups)
    }

    fun tier(snapshot: li.gkd.app.matching.ForegroundRuleSnapshot, extra: Boolean): li.gkd.app.matching.ForegroundRuleSnapshot =
        li.gkd.app.matching.ForegroundRuleSnapshot(snapshot.topActivity, snapshot.blockMatch,
            snapshot.ruleSummary.copy(
                globalRules = snapshot.ruleSummary.globalRules.filter { isSupplement(it) == extra },
                appIdToRules = mapOf(snapshot.topActivity.appId to snapshot.appRules.filter { isSupplement(it) == extra })))

    fun summary(pkg: String): RuleSummary {
        val all = definitions
        // Global switches are package-specific, but their native state and scope are not rebuilt.
        return RuleSummary(globalRules = all.globalRules.filter { selected(pkg, it) },
            globalGroups = all.globalGroups, appIdToRules = all.appIdToRules,
            appIdToGroups = all.appIdToGroups, appIdToAllGroups = all.appIdToAllGroups)
    }
}
