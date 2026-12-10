package com.sheepskip.app.engine

import android.accessibilityservice.AccessibilityService
import android.content.pm.ApplicationInfo
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.sheepskip.app.data.RunLog
import com.sheepskip.app.data.Settings
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import li.gkd.app.matching.ForegroundRuleSnapshot
import li.gkd.app.matching.MatchCoordinator
import li.gkd.app.matching.MatchExecutionState
import li.gkd.app.matching.MatchInvalidationReason
import li.gkd.app.matching.MatchWork
import li.gkd.app.matching.action.ActionPerformer
import li.gkd.app.matching.input.A11yEvent
import li.gkd.app.matching.input.CONTENT_CHANGED
import li.gkd.app.matching.input.MatchEventKey
import li.gkd.app.matching.input.MatchEventKind
import li.gkd.app.matching.input.MatchEventQueue
import li.gkd.app.matching.input.STATE_CHANGED
import li.gkd.app.matching.input.appChangeTime
import li.gkd.app.matching.input.foregroundRulesFlow
import li.gkd.app.matching.input.isUseful
import li.gkd.app.matching.input.toA11yEvent
import li.gkd.app.matching.query.A11yQueryContext
import li.gkd.app.matching.query.MatchNodeReadUnavailable
import li.gkd.app.matching.query.MatchNodeReader
import li.gkd.app.matching.query.RuleQueryNodes
import li.gkd.app.matching.query.isExpired
import li.gkd.app.matching.query.setGeneratedTime
import li.gkd.app.matching.retainUnaffectedExecution
import li.gkd.app.model.ActionResult
import li.gkd.app.model.AppInfo
import li.gkd.app.rule.ResolvedRule
import li.gkd.app.rule.RuleMatchEnvironment
import li.gkd.app.rule.RuleRuntime
import li.gkd.app.rule.RuleSummary
import li.gkd.app.rule.TopActivity
import li.gkd.app.util.monotonicTimeMillis

/**
 * Adapted from GKD 301e7e0 AndroidMatchHost: bounded event batching, independent source/root
 * acquisition, page-owned nodes and native serial matching. Product settings/records stay here.
 * Query follow-ups, forced windows and event-cache invalidation follow AndroidMatchHost.
 * Product pauses still invalidate all pending work.
 */
internal class GkdExecutionHost(
    private val service: android.content.Context,
    private val settings: Settings,
    private val repo: RuleRepository,
    private val allowed: () -> Boolean,
    private val selectedInputMethod: () -> String,
    private val actionAllowed: (Rule, AccessibilityNodeInfo) -> Boolean,
    private val completed: (Rule, TopActivity, ActionResult, String, String) -> Unit,
    private val readRoot: () -> AccessibilityNodeInfo? = { (service as AccessibilityService).rootInActiveWindow },
    private val readWindows: () -> List<android.view.accessibility.AccessibilityWindowInfo> = { (service as AccessibilityService).windows },
    private val actionContext: kotlin.coroutines.CoroutineContext = kotlin.coroutines.EmptyCoroutineContext,
) : AutoCloseable {
    companion object {
        // Enabled for the authorized native-chain device candidate. Legacy execution stays inactive;
        // limited platform validation does not imply complete upstream behavioral equivalence.
        const val READY_FOR_DEVICE = true
    }

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val eventDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val coordinator = MatchCoordinator(scope, Dispatchers.Default, onFailure = {
        RunLog.w("GKD execution failed: ${it.javaClass.simpleName}: ${it.message}")
    })
    private val reader = MatchNodeReader(coordinator.diagnostics)
    private val input = GkdExecutionInput(invalidate = {
        coordinator.invalidate(MatchInvalidationReason.ForegroundConflict)
    })
    private val runtime = RuleRuntime(cancelPending = coordinator::cancelRuleDelays,
        environment = { RuleMatchEnvironment(launcher, systems) })
    private val appInfos = hashMapOf<String, AppInfo?>()
    @Volatile private var systems = emptySet<String>()
    private val launcher = service.packageManager.resolveActivity(
        android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME), 0
    )?.activityInfo?.packageName.orEmpty()
    private var catalog: GkdExecutionCatalog? = null
    private var summary = RuleSummary()
    private var snapshot = ForegroundRuleSnapshot(blockMatch = true)
    private var revision = -1
    private var definitionGeneration = Any()
    private var suspended = true
    private val foregroundState = GkdForegroundRuleState()
    private var appRecordSession = java.util.UUID.randomUUID().toString()
    private var activityRecordSession = appRecordSession
    @Volatile private var closed = false
    private data class PageNode(val page: Any, val node: AccessibilityNodeInfo)
    private var rootNode: PageNode? = null
    private var blockedWindowPage: Any? = null
    private var pendingSource: PageNode? = null
    private var queryRoot: PageNode? = null
    private var rootRequest: Job? = null
    private var rootRequestPage: Any? = null
    private var queryRoute: GkdQueryRoute? = null
    private val context = A11yQueryContext(getRoot = { queryRootNode() }, nodeReader = reader,
        diagnostics = coordinator.diagnostics, onReadOperation = { queryRoute?.record(it) })
    private val events = MatchEventQueue<A11yEvent>(64, { it.key }, { it.close() })
    private var eventConsumer: Job? = null
    private val foregroundConfirmation = GkdForegroundConfirmation(scope,
        effective = { !closed && allowed() },
        needsConfirmation = { synchronized(lock) {
            suspended || input.foreground.pending != null || !input.windowKnown ||
                (rootNode?.page !== input.page && blockedWindowPage !== input.page)
        } },
        readRoot = { requestRoot()?.join() })

    private fun confirmForeground() {
        synchronized(lock) {
            if (closed || !allowed() || catalog == null || revision != settings.revision.intValue) return
            foregroundConfirmation.start(input.confirmationBoundary, coordinator.policy.value)
        }
    }

    init { coordinator.attach(this) }

    private fun diagnostic(stage: String, reason: String, pkg: String? = null,
        ruleId: String? = null, vararg fields: Pair<String, Any?>) {
        if (!RunLog.isEnabled()) return
        val boundary = fields.filter { it.first == "eventType" || it.first == "windowId" || it.first == "activity" }
            .joinToString(":") { it.second.toString() }
        RunLog.sampleEvent("gkd:$stage:$pkg:$ruleId:$reason:$boundary".take(256), 2_000L, stage,
            "pkg" to pkg, "ruleId" to ruleId, "reason" to reason, "native" to true, *fields)
    }

    private fun observedRule(rule: ResolvedRule, reason: String, matched: Boolean, result: ActionResult?,
        catalog: GkdExecutionCatalog, top: TopActivity, queryId: Long) {
        val model = catalog.identities[rule] ?: return
        if (result != null) {
            // Successful actions are logged by completed; failed actions never reach that callback.
            if (!result.result) RunLog.event("action.result", "pkg" to top.appId, "ruleId" to model.id,
                "action" to result.action, "success" to false, "method" to "gkd_native",
                "activity" to top.activityId, "reason" to result.outcomeReason, "taskId" to queryId)
        } else diagnostic("native.rule", reason, top.appId, model.id,
            "matched" to matched, "activity" to top.activityId, "taskId" to queryId)
    }

    @Synchronized
    private fun info(pkg: String): AppInfo? = appInfos.getOrPut(pkg) {
        runCatching {
            val pi = service.packageManager.getPackageInfo(pkg, 0)
            val app = pi.applicationInfo
            val system = app != null && app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            if (system) systems = systems + pkg
            @Suppress("DEPRECATION")
            AppInfo(pkg, pkg, if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else pi.versionCode,
                pi.versionName, system, pi.lastUpdateTime, false, 0)
        }.getOrNull()
    }

    private fun enabled(pkg: String, model: Rule): Boolean {
        if (settings.isWhitelisted(pkg) || !settings.isAppEnabled(pkg) ||
            repo.isDisabledFor(pkg, model) || settings.isRuleDisabled(pkg, model.id)) return false
        if (model.nativeSubscriptionId == GkdRuleDocument.BUILTIN_ID && model.category == RuleCategory.SPLASH && model.groupName == "全屏品牌广告")
            return settings.canUseBrandFallback(pkg) && settings.groupEnabledOverride(pkg, model.groupName) != false
        return settings.isRuleGroupEnabled(pkg, model)
    }

    /** Package-manager Binder reads and graph construction never hold the foreground lock. */
    private fun prepareCatalog(pkg: String) {
        info(pkg)
        val nextRevision = settings.revision.intValue
        val expectedGeneration = synchronized(lock) {
            if (catalog != null && revision == nextRevision) return
            definitionGeneration
        }
        val source = repo.nativeSnapshot()
        val next = GkdExecutionCatalog(source.subscriptions, source.models, runtime, ::info, ::enabled,
            nativeDocuments = listOfNotNull(source.local, source.brand),
            globalSplashEnabledApps = settings.explicitGlobalSplashApps(),
            customSplashLabels = settings.customSplashLabels())
        val definitions = next.definitions
        synchronized(lock) {
            if (closed || definitionGeneration !== expectedGeneration || nextRevision != settings.revision.intValue) return
            definitions.retainUnaffectedExecution(catalog?.definitions ?: summary)
            catalog = next
            revision = nextRevision
        }
    }

    /** The reset/retain ordering follows AndroidForegroundState.applyTopActivity. */
    private fun update(): ForegroundRuleSnapshot {
        val decision = input.foreground
        val pkg = decision.confirmed.appId
        val activity = decision.confirmed.activityId
        val old = snapshot
        val reentered = input.takeAppReentry()
        val changed = old.topActivity.appId != pkg || old.topActivity.activityId != activity || reentered
        val currentCatalog = catalog ?: return old
        val definitionsChanged = old.ruleSummary.appIdToRules !== currentCatalog.definitions.appIdToRules
        if (changed || definitionsChanged || suspended || foregroundState.screenResetPending) {
            val next = currentCatalog.summary(pkg)
            val value = ForegroundRuleSnapshot(TopActivity(pkg, activity),
                blockMatch = !settings.isAppEnabled(pkg) || settings.isWhitelisted(pkg) || pkg == service.packageName ||
                    pkg == launcher || pkg == "com.android.systemui", ruleSummary = next)
            val time = runtime.now()
            if (changed || foregroundState.screenResetPending) input.invalidatePage()
            if (foregroundState.apply(runtime, currentCatalog.definitions, old, value,
                    reentered, changed, definitionsChanged, time)) {
                appChangeTime = time
                appRecordSession = java.util.UUID.randomUUID().toString()
                activityRecordSession = appRecordSession
            } else if (changed) {
                activityRecordSession = java.util.UUID.randomUUID().toString()
            }
            summary = next
            snapshot = value
            foregroundRulesFlow.value = value
            suspended = false
            coordinator.updateRules(value)
            diagnostic("native.foreground", if (value.currentRules.isEmpty()) value.emptyReason else "confirmed", pkg,
                fields = arrayOf("activity" to activity, "count" to value.currentRules.size,
                    "foregroundPkg" to decision.confirmed.appId, "status" to decision.reason.wireValue))
            if (RunLog.isEnabled()) {
                // Metadata only: disabled models never enter native definitions; report those exclusions here.
                currentCatalog.diagnosticModelsFor(pkg).forEach { model ->
                    if (!enabled(pkg, model)) diagnostic("native.rule", "switch_or_disabled", pkg, model.id,
                        "activity" to activity, "allowed" to false)
                }
                val active = value.currentRules.toSet()
                next.appIdToRules[pkg].orEmpty().filter { it !in active }.forEach { rule ->
                    currentCatalog.identities[rule]?.let { model ->
                        diagnostic("native.rule", "activity_or_scope_excluded", pkg, model.id, "activity" to activity)
                    }
                }
            }
        }
        return snapshot
    }

    /** Called on the engine reception queue; no source/root Binder reads happen here. */
    fun event(event: AccessibilityEvent, activity: String?) {
        if (closed || Build.VERSION.SDK_INT >= 33 && event.displayId != Display.DEFAULT_DISPLAY) return
        val pkg = event.packageName?.toString()
        if (pkg == service.packageName) {
            if (event.eventType != STATE_CHANGED) return
            pause()
            if (event.eventType == STATE_CHANGED) synchronized(lock) {
                input.windowState(event.windowId, pkg, activity, event.eventTime, coordinator.policy.value)
            }
            return
        }
        // Launcher/SystemUI still supply foreground evidence, as in AndroidMatchHost.
        // A blocked surface is not an executor fallback and must not erase the return window.
        if (!allowed()) { diagnostic("native.event", "service_blocked", pkg); pause(); return }
        diagnostic("native.event", "received", pkg, fields = arrayOf(
            "eventType" to event.eventType, "windowId" to event.windowId,
            "eventClass" to event.className?.toString(), "activity" to activity))
        // WINDOWS_CHANGED is not a GKD source event; it only invalidates window evidence.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            val foregroundChanges = AccessibilityEvent.WINDOWS_CHANGE_ACTIVE or AccessibilityEvent.WINDOWS_CHANGE_FOCUSED or
                AccessibilityEvent.WINDOWS_CHANGE_ADDED or AccessibilityEvent.WINDOWS_CHANGE_REMOVED
            if (event.windowChanges and foregroundChanges == 0) return
            diagnostic("native.window", "window_evidence_changed", pkg,
                fields = arrayOf("windowId" to event.windowId, "status" to event.windowChanges.toString()))
            synchronized(lock) { input.windowEvidenceChanged() }
            confirmForeground()
            return
        }
        if (!event.isUseful()) return
        val key = MatchEventKey(if (event.eventType == CONTENT_CHANGED) MatchEventKind.Content
            else MatchEventKind.WindowState, event.packageName.toString(), event.className.toString())
        synchronized(lock) {
            val now = monotonicTimeMillis()
            val accepted = input.inputs.acceptAccessibility(key, allowed(), service.packageName, false, selectedInputMethod(),
                    input.foreground.confirmed.appId, now - runtime.appChangeTime,
                    now - runtime.lastTriggerTime,
                    Build.VERSION.SDK_INT < 33 || event.displayId == Display.DEFAULT_DISPLAY,
                    event.recordCount, event.action, event.isFullScreen, coordinator.policy.value, event.eventTime)
            if (!accepted) {
                diagnostic("native.event", "input_filtered", pkg, fields = arrayOf(
                    "eventType" to event.eventType, "windowId" to event.windowId))
                return
            }
            if (event.eventType == STATE_CHANGED) input.windowState(event.windowId, key.appId,
                activity, event.eventTime, coordinator.policy.value)
        }
        if (event.eventType == STATE_CHANGED) confirmForeground()
        val owned = event.toA11yEvent(key) ?: return
        synchronized(events) {
            if (closed || scope.coroutineContext[Job]?.isActive != true) { owned.close(); return }
            events.offer(owned)
            consumePendingEvents()
        }
    }

    // GKD AndroidMatchHost.consumePendingEvents: one lazy serial consumer, bounded owned events.
    private fun consumePendingEvents() {
        if (eventConsumer != null) return
        val job = scope.launch(eventDispatcher, start = CoroutineStart.LAZY) {
            while (true) {
                val head = events.firstOrNull() ?: break
                try { consumeEvent(head) }
                catch (error: CancellationException) { throw error }
                catch (error: Exception) { RunLog.w("GKD event failed: ${error.javaClass.simpleName}") }
            }
        }
        eventConsumer = job
        job.invokeOnCompletion {
            synchronized(events) {
                eventConsumer = null
                if (events.isNotEmpty() && !closed && scope.coroutineContext[Job]?.isActive == true) consumePendingEvents()
            }
        }
        job.start()
    }

    private suspend fun consumeEvent(head: A11yEvent) {
        val batch = events.takeBatch(head)
        if (batch.isEmpty()) return
        try {
            val event = batch.last()
            val start = synchronized(lock) {
                if (input.isStale(event.sourceTimeMillis)) {
                    diagnostic("native.source", "stale_event", event.key.appId)
                    return
                }
                if (event.key.kind == MatchEventKind.Content && !suspended && input.foreground.pending == null &&
                    rootNode?.page === input.page && input.isCurrentWindow(event.windowId, event.key.appId) &&
                    snapshot.currentRules.isEmpty() && revision == settings.revision.intValue) return
                input.page to input.latestState
            }
            prepareCatalog(event.key.appId)
            requestRoot(byEvent = true)
            confirmForeground()
            val available = synchronized(lock) {
                catalog?.summary(event.key.appId)?.let { rules ->
                    rules.appIdToRules[event.key.appId].isNullOrEmpty() &&
                        rules.globalRules.none { it.matchActivity(event.key.appId, null) }
                } == false
            }
            if (!available || !allowed()) {
                diagnostic("native.source", if (!available) "no_enabled_rules" else "service_blocked", event.key.appId)
                return
            }
            val node = readNode(start.first) { event.takeSource() } ?: run {
                diagnostic("native.source", "source_unavailable", event.key.appId)
                return
            }
            synchronized(lock) {
                if (closed || !allowed() || node.packageName?.toString() != event.key.appId ||
                    !input.acceptSource(start.first, start.second, event.sourceTimeMillis,
                        node.windowId, event.key.appId, coordinator.policy.value)) {
                    diagnostic("native.source", "source_context_rejected", event.key.appId,
                        fields = arrayOf("windowId" to event.windowId, "freshWindowId" to node.windowId,
                            "foregroundPkg" to input.foreground.confirmed.appId))
                    return
                }
                val value = update()
                if (value.skipConsumeEvent) {
                    value.currentRules.forEach { rule -> catalog?.identities?.get(rule)?.let { model ->
                        diagnostic("native.rule", rule.status.name, event.key.appId, model.id)
                    } }
                    return
                }
                pendingSource = PageNode(input.page, node)
            }
            context.interruptKey++
            request(byEvent = true)
        } catch (error: MatchNodeReadUnavailable) {
            diagnostic("native.source", error.reason.wireValue, head.key.appId)
            // A failed read is not a normal miss and cannot hand ownership to legacy matching.
        } catch (_: IllegalStateException) {
            diagnostic("native.source", "event_unavailable", head.key.appId)
            // An event cleared by the platform no longer has a usable source.
        } finally { batch.forEach { it.close() } }
    }

    private suspend fun <T> readNode(page: Any, read: () -> T?): T? = reader.query {
        reader.read(coordinator.policy.value.rootWaitMillis, page = page, block = read)
    }

    private sealed interface ActiveRoot {
        data class Node(val node: AccessibilityNodeInfo) : ActiveRoot
        data class BlockedSystemUi(val windowId: Int) : ActiveRoot
    }

    /** Same non-privileged active-window proof as AndroidMatchHost around blocked SystemUI. */
    private fun readActiveRoot(): ActiveRoot? {
        val checkSystemUi = synchronized(lock) {
            input.foreground.pending?.appId == "com.android.systemui" ||
                input.foreground.confirmed.appId == "com.android.systemui" ||
                input.currentWindowApp == "com.android.systemui"
        }
        if (checkSystemUi) {
            val active = readWindows().firstOrNull { it.isActive }
            if (active != null) {
                val owner = synchronized(lock) { input.knownWindowApp(active.id) }
                if (owner == "com.android.systemui") return ActiveRoot.BlockedSystemUi(active.id)
                if (owner != null) return active.root?.setGeneratedTime()?.let { ActiveRoot.Node(it) }
            }
        }
        return readRoot()?.setGeneratedTime()?.let { ActiveRoot.Node(it) }
    }

    /** Root and source reads are independent, as in upstream; neither stalls event reception. */
    private fun requestRoot(byEvent: Boolean = false): Job? {
        val job = synchronized(lock) {
            if (closed || !allowed()) return null
            val page = input.page
            if (rootRequest?.isCompleted == false && rootRequestPage === page) return rootRequest
            rootRequest?.cancel()
            rootRequestPage = page
            scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    RunLog.countWork(com.sheepskip.app.data.DiagnosticWork.ROOT_SUBMITTED)
                    val result = readNode(page) { readActiveRoot() } ?: run {
                        diagnostic("native.root", "root_unavailable")
                        return@launch
                    }
                    if (result is ActiveRoot.BlockedSystemUi) {
                        synchronized(lock) {
                            if (!closed && allowed() && catalog != null && revision == settings.revision.intValue &&
                                input.acceptBlockedSystemUi(page, result.windowId, coordinator.policy.value)) {
                                update()
                                rootNode = null
                                blockedWindowPage = input.page
                            }
                        }
                        return@launch
                    }
                    val node = (result as ActiveRoot.Node).node
                    val pkg = node.packageName?.toString() ?: return@launch
                    info(pkg)
                    val accepted = synchronized(lock) {
                        if (closed || !allowed() || catalog == null || revision != settings.revision.intValue ||
                            !input.acceptRoot(page, node.windowId, pkg, coordinator.policy.value)) false
                        else {
                            update()
                            rootNode = PageNode(input.page, node)
                            true
                        }
                    }
                    diagnostic("native.root", if (accepted) "accepted" else "root_context_rejected", pkg,
                        fields = arrayOf("windowId" to node.windowId))
                    if (accepted) request(byEvent = byEvent)
                } catch (error: MatchNodeReadUnavailable) {
                    diagnostic("native.root", error.reason.wireValue)
                    // Only the external transition's finite confirmation budget may retry.
                    // A failed Binder read never rearms that budget or invokes matching.
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    RunLog.w("GKD root failed: ${error.javaClass.simpleName}")
                }
            }.also { rootRequest = it }
        }
        job.start()
        return job
    }

    private fun queryRootNode(): AccessibilityNodeInfo? = synchronized(lock) {
        rootNode?.takeIf { it.page === input.page &&
            (context.queryPage == null || it.page === context.queryPage) && !it.node.isExpired(1000) &&
            input.isCurrentWindow(it.node.windowId, it.node.packageName?.toString()) }
            .also { queryRoot = it }?.node
    }

    private fun request(byEvent: Boolean = false) {
        synchronized(lock) {
            val reason = when {
                closed -> "host_closed"
                suspended -> "suspended"
                !allowed() -> "service_blocked"
                input.foreground.pending != null -> "foreground_pending"
                snapshot.currentRules.isEmpty() -> snapshot.emptyReason
                revision != settings.revision.intValue -> "configuration_changed"
                else -> null
            }
            if (reason != null) {
                diagnostic("native.query", reason, input.foreground.confirmed.appId,
                    fields = arrayOf("activity" to input.foreground.confirmed.activityId,
                        "foregroundPkg" to input.foreground.pending?.appId))
                return
            }
            coordinator.request(this) { runQuery(this, byEvent = byEvent) }
        }
    }

    private suspend fun runQuery(work: MatchWork, byEvent: Boolean = false, forced: Boolean = false) {
        try { query(work, byEvent, forced) }
        finally { checkFutureStartJob() }
    }

    // GKD AndroidMatchHost.checkFutureStartJob: preserve native follow-up and forced semantics.
    private fun checkFutureStartJob() {
        synchronized(lock) {
            if (closed || suspended || !allowed() || revision != settings.revision.intValue) return
            val time = monotonicTimeMillis()
            val recent = time - runtime.lastTriggerTime < coordinator.policy.value.followUpWindowMillis ||
                time - runtime.appChangeTime < coordinator.policy.value.followUpWindowMillis
            if (recent || snapshot.hasFeatureAction) coordinator.scheduleFollowUp(this) {
                runQuery(this, forced = !recent)
            }
        }
    }

    private data class QueryStart(val snapshot: ForegroundRuleSnapshot, val page: Any,
        val catalog: GkdExecutionCatalog?, val appSession: String, val activitySession: String)

    private suspend fun query(work: MatchWork, byEvent: Boolean = false, forced: Boolean = false) {
        work.ensureCurrent()
        val start = synchronized(lock) {
            if (!allowed() || closed || suspended || input.foreground.pending != null ||
                revision != settings.revision.intValue) return
            QueryStart(snapshot, input.page, catalog, appRecordSession, activityRecordSession)
        }
        val value = start.snapshot
        work.trackRules(value)
        RunLog.countWork(com.sheepskip.app.data.DiagnosticWork.SCAN_STARTED)
        diagnostic("native.query", "started", value.topActivity.appId, fields = arrayOf(
            "taskId" to work.id, "activity" to value.topActivity.activityId, "count" to value.currentRules.size))
        val source = synchronized(lock) {
            pendingSource.also { pendingSource = null }?.takeIf { it.page === start.page }?.node
        }
        if (!context.clearOldAppNodeCache() && (byEvent || source != null)) context.clearNodeCache(source)
        if (queryRootNode() == null) {
            // A configured delay may outlive the 1s root cache. Refresh once for that
            // request; a missing/conflicting root cannot reschedule itself.
            val node = try { readNode(start.page) { readRoot()?.setGeneratedTime() } }
                catch (_: MatchNodeReadUnavailable) { null }
            synchronized(lock) {
                if (node != null && input.page === start.page && input.foreground.pending == null &&
                    node.packageName?.toString() == value.topActivity.appId &&
                    input.isCurrentWindow(node.windowId, node.packageName?.toString())) {
                    rootNode = PageNode(start.page, node)
                }
            }
        }
        context.rootCache.value = queryRootNode()
        context.queryJob = currentCoroutineContext()[Job]
        context.queryRunId = work.id
        context.queryPage = start.page
        val nodes = object : RuleQueryNodes<AccessibilityNodeInfo> {
            override suspend fun root() = queryRootNode().also { if (it == null) requestRoot() }
            override fun appId(node: AccessibilityNodeInfo) = node.packageName?.toString()
            override suspend fun refresh(node: AccessibilityNodeInfo) = context.refresh(node)
            override suspend fun match(rule: ResolvedRule, node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                queryRoute = GkdQueryRoute()
                RunLog.countWork(com.sheepskip.app.data.DiagnosticWork.LIVE_QUERY_SUBMITTED)
                return try {
                    reader.query { context.queryRule(rule, node, coordinator.diagnostics) }
                } catch (error: MatchNodeReadUnavailable) {
                    start.catalog?.identities?.get(rule)?.let { model ->
                        diagnostic("native.rule", error.reason.wireValue, value.topActivity.appId, model.id,
                            "taskId" to work.id)
                    }
                    throw error
                }
            }
            override suspend fun perform(rule: ResolvedRule, node: AccessibilityNodeInfo): ActionResult {
                val model = start.catalog?.identities?.get(rule) ?: return ActionResult("none", false)
                val current = synchronized(lock) {
                    input.page === start.page && input.foreground.pending == null &&
                        input.isCurrentWindow(node.windowId, node.packageName?.toString()) &&
                        revision == settings.revision.intValue && enabled(value.topActivity.appId, model)
                }
                if (!current || !allowed()) throw CancellationException("action_window_changed")
                if (!actionAllowed(model, node)) {
                    diagnostic("native.action", "action_guard_blocked", value.topActivity.appId, model.id,
                        "taskId" to work.id, "windowId" to node.windowId)
                    return ActionResult("none", false)
                }
                val action = rule.parameters.action ?: rule.parameters.position?.let { "clickCenter" }
                    ?: rule.parameters.swipeArg?.let { "swipe" }
                var actionNode = node
                return withContext(GkdActionGuard {
                    synchronized(lock) {
                        !closed && !suspended && allowed() && input.page === start.page &&
                            input.foreground.pending == null && revision == settings.revision.intValue &&
                            input.isCurrentWindow(node.windowId, node.packageName?.toString()) &&
                            input.isCurrentWindow(actionNode.windowId, actionNode.packageName?.toString()) &&
                            enabled(value.topActivity.appId, model)
                    } && actionAllowed(model, node) && (actionNode == node || actionAllowed(model, actionNode))
                } + actionContext) {
                    if (!SplashNodeClickPolicy.applies(value.topActivity.appId, model.category))
                        ActionPerformer.getAction(action).perform(node, rule.parameters)
                    else {
                        fun target(node: AccessibilityNodeInfo = actionNode): SplashNodeClickPolicy.Target {
                            val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
                            return SplashNodeClickPolicy.Target(node.packageName?.toString(), node.windowId,
                                node.viewIdResourceName, GlobalSplashPolicy.Box(bounds.left, bounds.top, bounds.right, bounds.bottom),
                                node.text?.toString(), node.contentDescription?.toString(), node.childCount,
                                node.isVisibleToUser, node.isEnabled, node.isClickable, node.isEditable, node.isScrollable,
                                node.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK))
                        }
                        SplashNodeClickPolicy.perform(action, rule.parameters.position != null,
                            rule.parameters.swipeArg != null,
                            refreshAndValidate = {
                                readNode(start.page) {
                                    val before = target()
                                    val refreshed = node.refresh()
                                    val fresh = if (refreshed) target() else before
                                    val size = li.gkd.app.util.ScreenUtils.getSize()
                                    var valid = refreshed && SplashNodeClickPolicy.accepts(before, fresh,
                                        value.topActivity.appId, before.windowId, size.width, size.height)
                                    if (!valid && refreshed && !fresh.clickable &&
                                        value.topActivity.appId == "com.alibaba.ailabs.tg") {
                                        val parent = node.parent
                                        if (parent != null) {
                                            fun children(): List<SplashNodeClickPolicy.Target>? {
                                                if (parent.childCount !in 1..3) return null
                                                return (0 until parent.childCount).map { index ->
                                                    val child = parent.getChild(index) ?: return null
                                                    target(child)
                                                }
                                            }
                                            val parentBefore = target(parent)
                                            val childrenBefore = children()
                                            if (childrenBefore != null && parent.refresh() && node.refresh() && node.parent == parent &&
                                                parent.childCount in 1..3 && (0 until parent.childCount).any { parent.getChild(it) == node }) {
                                                val parentFresh = target(parent)
                                                val childrenFresh = children()
                                                valid = childrenFresh != null && SplashNodeClickPolicy.acceptsCapsule(
                                                    before, target(node), parentBefore, parentFresh, childrenBefore, childrenFresh,
                                                    value.topActivity.appId, before.windowId, size.width, size.height)
                                                if (valid) actionNode = parent
                                            }
                                        }
                                    }
                                    diagnostic("native.action", if (valid && actionNode != node) "skip_capsule_verified"
                                        else if (valid) "skip_leaf_verified" else "unsafe_skip_target",
                                        value.topActivity.appId, model.id, "taskId" to work.id,
                                        "windowId" to fresh.windowId, "clickable" to fresh.clickable,
                                        "count" to fresh.childCount, "left" to fresh.bounds.left,
                                        "top" to fresh.bounds.top, "right" to fresh.bounds.right, "bottom" to fresh.bounds.bottom)
                                    valid
                                } == true
                            }, current = {
                                synchronized(lock) {
                                    !closed && !suspended && allowed() && input.page === start.page &&
                                        input.foreground.pending == null && revision == settings.revision.intValue &&
                                        input.isCurrentWindow(node.windowId, node.packageName?.toString()) &&
                                        enabled(value.topActivity.appId, model)
                                } && actionAllowed(model, node)
                            }, click = { ActionPerformer.ClickNode.perform(actionNode, rule.parameters).result })
                    }
                }
            }
        }
        try {
            val catalog = checkNotNull(start.catalog)
            queryGkdWithSupplements(work, catalog.tier(value, false), catalog.tier(value, true), nodes, source,
                isCurrent = { synchronized(lock) {
                    !suspended && revision == settings.revision.intValue && MatchExecutionState(
                        page = input.page, serviceEffective = !closed, interactive = allowed(),
                        foregroundPending = input.foreground.pending != null,
                        windowKnown = input.windowKnown, matchingEnabled = allowed()
                    ).permits(start.page)
                } },
                schedule = { rule, kind, delay ->
                    catalog.identities[rule]?.let { model -> diagnostic("native.rule", "delay_${kind.name}",
                        value.topActivity.appId, model.id, "delayMs" to delay, "taskId" to work.id) }
                    coordinator.scheduleRule(this, rule, kind, delay) { runQuery(this) }
                },
                correctApp = { requestRoot() },
                forced = forced,
                isGlobalSplash = { catalog.identities[it]?.isUnifiedGlobalSplash == true },
                observed = { rule, reason, matched, result ->
                    observedRule(rule, reason, matched, result, catalog, value.topActivity, work.id)
                },
                completed = { rule, _, result ->
                    synchronized(lock) {
                        if (input.page === start.page && input.foreground.pending == null &&
                            coordinator.canCommit(work.id, rule)) rule.trigger()
                    }
                    // Always associate a physical result with the captured execution owner,
                    // never with whichever app happens to be foreground when the callback arrives.
                    start.catalog?.identities?.get(rule)?.let {
                        val session = if (rule.parameters.resetMatchType == li.gkd.app.rule.ResetMatchType.App)
                            start.appSession else start.activitySession
                        completed(it, value.topActivity, result,
                            (queryRoute ?: GkdQueryRoute()).description(result.action), session)
                    }
                })
        } catch (error: MatchNodeReadUnavailable) {
            diagnostic("native.query", error.reason.wireValue, value.topActivity.appId,
                fields = arrayOf("taskId" to work.id, "activity" to value.topActivity.activityId))
            throw error
        } catch (error: CancellationException) {
            diagnostic("native.query", "query_cancelled", value.topActivity.appId,
                fields = arrayOf("taskId" to work.id))
            throw error
        } finally {
            queryRoute = null
            context.queryJob = null
            context.queryPage = null
            queryRoot = null
        }
    }

    fun rulesChanged() {
        synchronized(lock) {
            definitionGeneration = Any()
            revision = -1
            input.windowEvidenceChanged()
        }
        resume()
    }

    fun captureActivity(appId: String, windowId: Int): String? = synchronized(lock) {
        if (closed || suspended) null else input.captureActivity(appId, windowId)
    }

    /** A real screen-on is distinct from payment/configuration resume, even while matching is blocked. */
    fun screenOn() {
        synchronized(lock) {
            if (closed) return
            diagnostic("native.lifecycle", "screen_on_reset")
            foregroundState.screenOn()
            input.windowEvidenceChanged()
            rootNode = null
            blockedWindowPage = null
            pendingSource = null
            rootRequest?.cancel()
        }
        resume()
    }

    /** A real lifecycle/configuration boundary reads once, then confirms only if unresolved. */
    fun resume() {
        if (closed || !allowed()) return
        diagnostic("native.lifecycle", "resumed")
        scope.launch(eventDispatcher) {
            val pkg = synchronized(lock) { input.foreground.confirmed.appId }
            prepareCatalog(pkg)
            requestRoot()
            confirmForeground()
        }
    }

    fun pause() {
        diagnostic("native.lifecycle", "paused")
        synchronized(lock) {
            suspended = true
            foregroundConfirmation.cancel()
            input.pause(retainWindows = true)
            rootNode = null
            blockedWindowPage = null
            pendingSource = null
            rootRequest?.cancel()
            coordinator.invalidate(MatchInvalidationReason.ScreenOff)
        }
        synchronized(events) { events.clear() }
    }

    suspend fun awaitClosed() { scope.coroutineContext[Job]?.join() }

    override fun close() {
        closed = true
        pause()
        coordinator.close()
        scope.cancel()
        reader.close()
        scope.coroutineContext[Job]?.invokeOnCompletion { eventDispatcher.close() }
    }
}
