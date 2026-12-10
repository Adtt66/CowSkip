package com.sheepskip.app.engine

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** 入口保护顺序属于宿主集成约束；防止以后在白名单重置之前漏掉IME过滤。 */
class EngineSchedulingIntegrationTest {
    private val source = File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()

    @Test fun selectedInputMethodUsesTheSystemComponentAndNotAnEnabledOrOemList() {
        assertTrue(source.contains("Settings.Secure.DEFAULT_INPUT_METHOD"))
        assertTrue(source.contains("ComponentName.unflattenFromString(it)?.packageName"))
        assertFalse(source.contains("KNOWN_IME_PKGS"))
        assertFalse(source.contains("enabledInputMethodList"))
        assertFalse(source.contains("\"enabled_input_methods\""))
    }

    @Test fun unverifiableKeyboardStateDoesNotReachEitherHostSessionPath() {
        val service = File("src/main/java/com/sheepskip/app/SkipService.kt").readText()
        assertTrue(service.contains("if (e.isKeyboardInput(evPkg) && !declared) return@post"))
        assertTrue(service.contains("if (!current.isKeyboardInput(p) || (p != null && c != null && isDeclaredActivity(p, c)))"))
        assertTrue(service.contains("if (declared) windowId else -1"))
    }

    @Test fun sameWindowEmptyResultIsReusedOnlyForUnchangedRuleSources() {
        val content = source.substringAfter("fun onContentChanged(").substringBefore("private fun isMuted(")
        assertTrue(content.indexOf("windowId == confirmedContentWindowId") in 0 until content.indexOf("lastAnyEventAt = now"))
        assertTrue(content.contains("pkg == currentPkg && pkg == sessionPkg && pkg == lastForegroundPkg"))
        assertTrue(content.contains("emptyContentRevision == settings.revision.intValue"))
        assertTrue(content.contains("emptyContentRules === userRules"))
        assertTrue(content.contains("!settings.captureEnabled"))
        assertTrue(content.contains("now - sessionStart >= fallbackWindowMs"))
        assertTrue(source.contains("if (!structural) canRememberEmpty = false"))
        assertTrue(source.contains("revision.takeIf { out.isEmpty() && canRememberEmpty }"))
        for (entry in listOf("fun onWindowStateChanged(", "fun onWindowsChanged(", "private fun cancelRuleWork()")) {
            assertTrue(source.substringAfter(entry).take(250).contains("clearContentWindow()"))
        }
    }

    @Test fun imeWindowEvidenceIsScopedToItsIdAndReusesExistingWindowLists() {
        val windowCheck = source.substringAfter("private fun confirmFocusedApp(")
            .substringBefore("fun onWindowsChanged(")
        assertEquals(1, Regex("windowList\\(").findAll(windowCheck).count())
        assertTrue(windowCheck.contains("isInputMethodWindow(windows, eventWindowId)"))
        assertTrue(source.contains("if (focus == FocusedWindow.INPUT_METHOD) return"))
        assertTrue(source.contains("isInputMethodWindow(rootSnap.windows, root.windowId)"))
        val idCheck = source.substringAfter("private fun isInputMethodWindow(").substringBefore("private fun imeVisible()")
        assertTrue(idCheck.contains("it.id == id && it.type =="))
        assertFalse(idCheck.contains("windowList()"))
    }

    @Test fun cachedKeyboardEventsDoNotTouchForegroundAndMethodChangeOnlyRefreshesCache() {
        val service = File("src/main/java/com/sheepskip/app/SkipService.kt").readText()
        val dispatch = service.substringAfter("override fun onAccessibilityEvent(")
            .substringBefore("private fun handleEventSource(")
        val earlyIme = dispatch.indexOf("if (keyboard && (windowEvent || t == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)) return")
        assertTrue(earlyIme in 0 until dispatch.indexOf("if (windowEvent) eventGeneration++"))
        assertTrue(earlyIme < dispatch.indexOf("val page = paymentPage(p, c, packageName)"))
        assertTrue(dispatch.contains("e.onUserInput(keyboard = keyboardInput)"))
        assertTrue(dispatch.contains("if (!keyboardInput) e.onUserClick(event)"))
        assertTrue(dispatch.contains("if ((paymentQuiet || paymentResumePending) && selectedIme) return"))
        val input = source.substringAfter("fun onUserInput(").substringBefore("private fun scheduleDeferred(")
        assertTrue(input.indexOf("if (keyboard)") in 0 until input.indexOf("startSession("))
        assertTrue(input.substringAfter("if (keyboard)").substringBefore("if (now - lastAutoActionAt").contains("lastUserInputAt = now\n            return"))
        assertTrue(service.contains("Intent.ACTION_INPUT_METHOD_CHANGED -> engine?.let { e -> e.post { e.refreshInputMethods(changed = true) } }"))
        assertTrue(service.indexOf("eng.refreshInputMethods()") in 0 until service.indexOf("engine = eng"))
        val refresh = source.substringAfter("internal fun refreshInputMethods(").substringBefore("/** 主线程")
        assertTrue(refresh.contains("if (changed) imePackages.invalidate()"))
        assertTrue(refresh.contains("imePackages.refreshIfNeeded()"))
        assertFalse(refresh.contains("requestScan"))
    }

    @Test fun deferredScanUsesOneSlotAndExistingSafetyGatesBeforeAnyWindowRead() {
        val body = source.substringAfter("private fun scheduleDeferred(").substringBefore("private fun isMuted(")
            .substringBefore("fun onContentChanged(")
        assertTrue(body.contains("if (deferredScan.scheduled || now - lastDeferredAt < DEFER_GAP_MS || !screenWorkAllowed()"))
        assertTrue(body.contains("lastUserInputAt + INPUT_QUIET_MS + 120L"))
        assertTrue(body.contains("screenWorkAllowed() && !paymentSuspended && !settings.silentMode"))
        assertTrue(body.contains("currentPkg == owner && sessionPkg == owner && sessionStart == session && lastForegroundPkg == owner"))
        assertTrue(body.indexOf("!screenshotQuiet(") in 0 until body.indexOf("!activeWindowIsSystemUi()"))
        assertTrue(body.contains("input != lastUserInputAt && completedAt - lastUserInputAt < INPUT_QUIET_MS"))
        assertTrue(source.substringAfter("private fun cancelRuleWork()").substringBefore("fun setPaymentQuiet")
            .contains("deferredScan.clear()"))
    }

    @Test fun unifiedSplashHasNoParallelShallowNetdiskOrTextRuntimeHandoff() {
        val run = source.substringAfter("private fun run(force:").substringBefore("private fun globalSplashEligible(")
        assertFalse(run.contains("tryGlobalSplash("))
        assertFalse(run.contains("tryNetdiskSplashId("))
        assertFalse(run.contains("brandFallbackAfterRules"))
        assertFalse(run.contains("afterMiss"))
        assertFalse(run.contains("execute(globalSplashRule"))
        val mp = run.substringAfter("val mpTextFallback: () -> Boolean = {").substringBefore("\n            }")
        assertTrue(mp.contains("isMiniProgramAct(currentActivity ?: \"\")"))
        assertTrue(mp.contains("settings.canUseMiniProgramFallback(pkg)"))
        assertTrue(mp.contains("tryIndexSkip(root, pkg)"))
        val live = source.substringAfter("private fun tryLiveRulePath(").substringBefore("private fun fastPathGates(")
        assertFalse(live.contains("postDelayed"))
        assertFalse(live.contains("takeProbe"))
        assertTrue(live.contains("LiveRuleQuerySession(root, screenW, screenH, pkg, root.windowId).captureRuleRead(rule)"))
    }

    @Test fun globalSplashParticipatesInTypesAndSharesCandidateAndActionScope() {
        val types = source.substringAfter("private fun refreshTypes(").substringBefore("supportedTypes = sup")
        assertTrue(types.contains("unifiedGlobalSplashAllowed(pkg, it)"))
        val scope = source.substringAfter("private fun unifiedGlobalSplashAllowed(").substringBefore("private fun hasApplicableGlobalSplash(")
        assertTrue(scope.contains("rule.isUnifiedGlobalSplash"))
        assertTrue(scope.contains("rule.matchesGlobalApp(pkg, isSystemApp(pkg), isLauncher(pkg)"))
        assertTrue(scope.contains("settings.isAppEnabled(pkg)"))
        assertTrue(scope.contains("ruleSwitchEnabled(pkg, rule)"))
        val accept = source.substringAfter("fun accept(r: Rule): Boolean").substringBefore("if (repo.isDisabledFor(pkg, r))")
        assertTrue(accept.contains("if (r.isUnifiedGlobalSplash)"))
        assertTrue(accept.contains("!unifiedGlobalSplashAllowed(pkg, r)"))
        assertFalse(accept.substringAfter("if (r.isUnifiedGlobalSplash)").substringBefore("else if (r.isGlobal)")
            .contains("sessionMatchedGroups"))
        val action = source.substringAfter("private fun doAction(").substringBefore("val windowId = matchedWindowId")
        assertTrue(action.contains("!unifiedGlobalSplashAllowed(owner, rule)"))
        assertTrue(action.contains("!activityEligible(rule, owner, activity)"))
        val activity = source.substringAfter("private fun activityEligible(").substringBefore("val props =")
        assertTrue(activity.contains("r.matchesGlobalApp(pkg, isSystemApp(pkg), isLauncher(pkg)"))
    }

    @Test fun unifiedSplashIsOrderedAfterSpecificRulesInBothQueryRoutes() {
        val order = source.substringAfter("private fun orderedForQuery(").substringBefore("private fun ruleSortKey(")
        assertTrue(order.indexOf("it.isUnifiedGlobalSplash -> 1") in 0 until order.indexOf("it.order ?: 0"))
        val tree = source.substringAfter("val splashWindowOpen =").substringBefore("if (delayedRule != null) return")
        assertTrue(tree.contains("for (rule in orderedForQuery(candidates, pkg, now))"))
        assertTrue(tree.contains("!rule.isUnifiedGlobalSplash && !splashContext"))
        assertTrue(tree.contains("rule.matchingTreeTargets(queryWindow(sel), ::queryWindow)"))
        assertTrue(tree.contains("GkdMatcher.findFirst(condition, snap, rule.fastQuery, complete)"))
    }

    @Test fun unavailableOrIncompleteReadsStopBeforeAnyLaterGlobalRule() {
        val run = source.substringAfter("private fun run(force:").substringBefore("private fun globalSplashEligible(")
        assertTrue(run.contains("fallbackReadUnavailable = false"))
        assertTrue(run.contains("if (fallbackReadUnavailable) return"))
        assertTrue(run.contains("candidates = candidates.filterNot { it.id in incompleteLiveRules }"))
        for (entry in listOf("private fun tryInappLiveRulePath(", "private fun tryLiveRulePath(")) {
            val live = source.substringAfter(entry).substringBefore("\n    }\n")
            assertTrue(live.contains("LiveRuleReadOutcome.UNAVAILABLE -> return true"))
            val incomplete = live.substringAfter("LiveRuleReadOutcome.INCOMPLETE -> {").substringBefore("LiveRuleReadOutcome.NO_MATCH")
            assertTrue(incomplete.contains("incompleteLiveRules.add(rule.id)"))
            assertTrue(incomplete.contains("continue"))
            assertFalse(incomplete.contains("return true"))
            assertTrue(live.contains("rule.isUnifiedGlobalSplash && unifiedGlobalSplashBlocked()) return true"))
        }
        val tree = run.substringAfter("val splashWindowOpen =").substringAfter("} catch (_: SnapshotQueryIncomplete) {")
            .substringBefore("if (matched.isEmpty())")
        assertTrue(tree.contains("incompleteLiveRules.add(rule.id)"))
        assertTrue(tree.contains("continue"))
        assertFalse(tree.contains("return"))
        val timeout = source.substringAfter("private fun <T> readNodeWithTimeout(").substringBefore("private fun readRootWithTimeout(")
        assertTrue(timeout.contains("fallbackReadUnavailable = true"))
    }

    @Test fun waitingAndAcceptedActionsCannotFallThroughToGlobalSplash() {
        val blocked = source.substringAfter("private fun unifiedGlobalSplashBlocked()").substringBefore("private fun isTypeWorthRunning(")
        assertTrue(blocked.contains("splashRuleWaiting || fallbackReadUnavailable || incompleteLiveRules.isNotEmpty()"))
        val live = source.substringAfter("private fun tryLiveRulePath(").substringBefore("private fun fastPathGates(")
        assertTrue(live.contains("rule.isUnifiedGlobalSplash && unifiedGlobalSplashBlocked()) return true"))
        assertTrue(live.contains("ActionDispatch.ACCEPTED, ActionDispatch.WAITING -> return true"))
        assertTrue(live.contains("ActionDispatch.REJECTED -> continue"))
        val tree = source.substringAfter("val splashWindowOpen =").substringBefore("if (delayedRule != null) return")
        assertTrue(tree.contains("rule.isUnifiedGlobalSplash && unifiedGlobalSplashBlocked()) return"))
        assertTrue(tree.contains("ActionDispatch.WAITING -> return"))
        assertTrue(tree.contains("acted = true\n                        break"))
    }

    @Test fun customLabelsShareTheNativeTemplateStateAndEveryRuntimeDomain() {
        val labels = source.substringAfter("private fun globalRulesWithLabels(): List<Rule>")
            .substringBefore("private fun isTypeWorthRunning(")
        assertTrue(labels.contains("globalLabelRevision == revision"))
        assertTrue(labels.contains("globalLabelSources[it] === sources[it]"))
        assertTrue(labels.contains("template.nativeRuleIndex != 0"))
        assertTrue(labels.contains("mutableMapOf(identity to template.actionState)"))
        assertTrue(labels.contains("kotlinx.serialization.json.JsonPrimitive(label).toString()"))
        assertTrue(labels.contains("matchSelector = \"[text=\$literal || desc=\$literal]\""))
        assertTrue(labels.contains("shareActionState(states)"))
        assertTrue(labels.contains("NativeRuleRuntime.bindRules(expanded)"))
        assertTrue(labels.contains("isGlobal = template.isGlobal"))
        assertFalse(labels.contains("resetActionQuota"))
        assertFalse(labels.contains("actionCount ="))
        val collect = source.substringAfter("private fun collectCandidates(").substringBefore("private fun quickHasSkipText(")
        assertTrue(collect.contains("val globalRules = globalRulesWithLabels()"))
        assertTrue(collect.contains("globalRules.forEach { it.compile() }"))
        assertTrue(collect.contains("for (r in globalRules) if (accept(r)) out.add(r)"))
        val domain = source.substringAfter("private fun nativeDomain(").substringBefore("private fun nativeActionAllowed(")
        assertTrue(domain.contains("if (rule.pkg.isEmpty()) globalRulesWithLabels()"))
        assertTrue(domain.contains("NativeRuleRuntime.references(rule, nativeDomain(rule, pkg))"))
        val wake = source.substringAfter("private fun wakeRules(").substringBefore("private fun resetCounts(")
        assertTrue(wake.contains("globalRulesWithLabels().forEach(fn)"))
        assertTrue(wake.contains("resetStates.add(r.actionState)"))
    }

    @Test fun miniProgramFixedWordsHaveIndependentAdmissionAndDispatchAuthorization() {
        val index = source.substringAfter("private fun tryIndexSkip(").substringBefore("private fun skipNodeStillAt(")
        assertTrue(index.contains("settings.canUseMiniProgramFallback(pkg)"))
        assertTrue(index.contains("!isMiniProgramAct(currentActivity.orEmpty())"))
        assertFalse(index.contains("settings.isBrandAdapt(pkg)"))
        assertFalse(index.contains("subSplashCovered(pkg)"))
        assertTrue(index.contains("scanSkipByIndex(root, maxArea)"))
        assertFalse(index.contains("customSplashLabels"))
        val action = source.substringAfter("private fun doAction(").substringBefore("val brandText =")
        assertTrue(action.contains("rule === textIndexRule"))
        assertTrue(action.contains("settings.canUseMiniProgramFallback(owner)"))
        assertTrue(action.contains("!isMiniProgramAct(currentActivity.orEmpty())"))
    }

    @Test fun globalSystemAppExceptionsKeepExistingHardProtections() {
        assertTrue(source.contains("if (isSystemApp(pkg) && !hasApplicableGlobalSplash(pkg))"))
        val windows = source.substringAfter("if (focus == FocusedWindow.APPLICATION").substringBefore("startSession(pkg)")
        assertTrue(windows.contains("(isSystemApp(pkg) && !hasApplicableGlobalSplash(pkg))"))
        assertTrue(windows.contains("isLauncher(pkg) || isMuted(pkg) || settings.isWhitelisted(pkg)"))
        val run = source.substringAfter("val pkg = rootSnap.pkg").substringBefore("currentPkg = pkg")
        assertTrue(run.contains("if (pkg in NEVER_SCAN)"))
        assertTrue(run.contains("isInputMethodWindow(rootSnap.windows, root.windowId)"))
        assertTrue(run.contains("if (!financialWindowAllowsScan(pkg, root.windowId)) return"))
        assertTrue(run.contains("if (!appEnabled)"))
    }

    @Test fun resumeHasNoTripleTimerAndDesktopHasNoLaunchPollingCaller() {
        val start = source.indexOf("if (sessionResumed && settings.isAppEnabled(p))")
        val body = source.substring(start, source.indexOf("\n    }", start))
        assertTrue(body.contains("requestScan(true, null, true)"))
        assertFalse(body.contains("postDelayed"))
        assertFalse(body.contains("longArrayOf"))
        assertEquals(1, Regex("fun armLaunchWatch\\(").findAll(source).count())
        val withoutDeclaration = source.replace("fun armLaunchWatch()", "disabledFunction")
        assertFalse(Regex("(?m)^\\s*armLaunchWatch\\(\\)").containsMatchIn(withoutDeclaration))
    }

    /** 2026-11-29 微博：落点被 coerceIn 夹到 screenH-1，点在按钮上方 84px。 */
    @Test fun gestureLandingIsValidatedInsteadOfClipped() {
        assertFalse(source.contains("coerceIn(0f, maxX)"))
        assertTrue(source.contains("GestureLanding.inside(cx, cy, screenW, screenH)"))
        assertTrue(source.contains("!bound.contains(cx.toInt(), cy.toInt())"))
        assertTrue(source.contains("displayRealSize(displayId)"))
    }

    @Test fun ordinaryNativeClickExitsBeforeLegacyClickableAncestorRoute() {
        val start = source.indexOf("private fun clickNode(")
        val end = source.indexOf("private fun findSkipTextChild(", start)
        val body = source.substring(start, end)
        val native = body.indexOf("NativeRuleRuntime.dispatchOrdinaryClick(")
        val legacyAncestor = body.indexOf("val anc = node.selfOrClickableAncestor()")
        assertTrue(native >= 0 && native < legacyAncestor)
        assertTrue(body.substring(native, legacyAncestor).contains("return outcome.accepted"))
        assertTrue(body.substring(native, legacyAncestor).contains("gestureAt(node.bounds"))
        assertTrue(source.contains("nativeRule = rule.takeIf { it.nativeScopeId != null }"))
    }

    @Test fun xunleiSplashDispatchIsNodeOnlyBeforeAnyLegacyFallback() {
        val dispatch = source.substringAfter("private fun doAction(").substringBefore("private fun clickSkipInSubtree(")
        val policy = dispatch.indexOf("XunleiSplashClick.applies(owner, rule.category)")
        val window = dispatch.indexOf("if (!actionWindowReady(owner, windowId")
        val nodeOnly = dispatch.indexOf("if (xunleiNodeOnly && !globalSplash)")
        val center = dispatch.indexOf("} else if (splashCenter)")
        assertTrue(policy in 0 until window)
        assertTrue(dispatch.substring(policy, window).contains("target?.info == null"))
        assertTrue(dispatch.substring(policy, window).contains("rectHit != null || rule.position != null || rule.actionSelector != null"))
        assertTrue(dispatch.substring(window, nodeOnly).contains("rejectIme = globalSplash || rule.actionKind.isNodeOnly || xunleiNodeOnly || financialHost"))
        assertTrue(window in 0 until nodeOnly && nodeOnly < center)
        val route = dispatch.substring(nodeOnly, dispatch.indexOf("} else if (owner == CAIYUN_PACKAGE", nodeOnly))
        assertTrue(route.contains("clickXunleiSplashNode("))
        assertFalse(route.contains("||"))
        assertTrue(dispatch.contains("return if (accepted) ActionDispatch.ACCEPTED else ActionDispatch.REJECTED"))
        val click = dispatch.substringAfter("private fun clickXunleiSplashNode(")
        assertTrue(click.contains("info.refresh() && info.windowId == windowId"))
        assertTrue(click.contains("info.packageName?.toString() == owner"))
        assertTrue(click.contains("== hit.bounds"))
        assertTrue(click.contains("info.childCount == 0"))
        assertTrue(click.contains("info.isClickable"))
        assertTrue(click.contains("XunleiSplashClick.hasSkipLabel(info.text, info.contentDescription)"))
        assertEquals(1, Regex("performAction\\(").findAll(click).count())
        assertTrue(click.contains("info.performAction(AccessibilityNodeInfo.ACTION_CLICK)"))
        assertFalse(click.contains("gestureAt("))
        assertFalse(click.contains(".parent"))
        assertFalse(click.contains("getChild("))
    }

    @Test fun xunleiRectOnlyIndexCannotReplaceTheLiveNodeMatch() {
        val scan = source.substringAfter("val orderedCandidates = orderedForQuery(candidates, pkg, now)")
            .substringBefore("when (legacyIndexOutcome)")
        assertTrue(scan.contains("!XunleiSplashClick.applies(pkg, it.category) && legacyIndexSafe(it)"))
        val action = source.substringAfter("private fun doAction(").substringBefore("private fun clickSkipInSubtree(")
        assertTrue(action.contains("XunleiSplashClick.applies(owner, rule.category)"))
        assertTrue(action.contains("if (xunleiNodeOnly && !globalSplash)"))
    }

    @Test fun financialLaunchMustMatchTheCurrentWindowAndDoesNotEnableOrdinaryActions() {
        val scan = source.substringAfter("val pkg = rootSnap.pkg").substringBefore("currentPkg = pkg")
        assertTrue(scan.contains("if (!financialWindowAllowsScan(pkg, root.windowId)) return"))
        val check = source.substringAfter("private fun actionWindowReady(").substringBefore("fun onScreenshot()")
        assertEquals(2, Regex("financialWindowAllowsScan\\(pkg, windowId\\)").findAll(check).count())
        val action = source.substringAfter("private fun doAction(").substringBefore("if (brandText || globalSplash)")
        assertTrue(action.contains("rule.category != RuleCategory.SPLASH || !financialWindowAllowsScan(owner, windowId)"))
        assertTrue(action.contains("looksLikePaymentScreen(snap, \"\")"))
        assertTrue(action.contains("rule.position != null || rule.actionSelector != null || rectHit != null"))
        assertTrue(action.contains("GlobalSplashPolicy.evidence(hit.text, hit.desc, null) != GlobalSplashPolicy.Evidence.TEXT"))
        val window = source.substringAfter("private fun doAction(").substringBefore("val remainingAge =")
        assertTrue(window.contains("if (!actionWindowReady(owner, windowId"))
        assertTrue(window.contains("|| financialHost,"))
    }

    @Test fun matchedSplashPositionReturnsToTreeBeforeAnyButtonAreaGate() {
        val live = source.substringAfter("private fun tryLiveRulePath(").substringBefore("private fun fastPathGates(")
        val search = live.indexOf("if (rule.category == RuleCategory.SPLASH && searchEvidence == true) continue")
        val route = live.indexOf("if (rule.category == RuleCategory.SPLASH && rule.position != null) return false")
        val button = live.indexOf("!fastPathGates(rule, target)")
        assertTrue(search >= 0 && route in (search + 1) until button)
        assertTrue(button < live.indexOf("when (execute("))
        assertTrue(source.contains("sceneH > 0 && target.bounds.height() < sceneH * 0.6f"))
        assertTrue(source.contains("requireTargetWindow = splashPosition"))
    }

    @Test fun netdiskUsesTheSameCandidateChainWithoutDedicatedFallbackReads() {
        val scan = source.substringAfter("val orderedCandidates = orderedForQuery(candidates, pkg, now)")
            .substringBefore("val quick = System.currentTimeMillis()")
        assertFalse(scan.contains("NetdiskSplashTarget"))
        assertFalse(scan.contains("tryNetdiskSplashId("))
        assertFalse(scan.contains("tryGlobalSplash("))
        assertFalse(scan.contains("afterMiss"))
        assertTrue(scan.contains("else tryRuleIndexSkip(root, pkg, fastPrefix)"))
        assertTrue(scan.contains("tryLiveRulePath(candidates, root, pkg"))
        assertTrue(scan.contains("trySystemIndexPath(candidates, root, pkg, startupWindows)"))
    }

    @Test fun startupWindowReadersShareOnlyAVerifiedSingleApplicationWindow() {
        val scan = source.substringAfter("val rootSnap = readRootWithTimeout()")
            .substringBefore("val t1 = java.lang.System.nanoTime()")
        assertTrue(scan.contains("startupWindowApp(pkg) && delayedRule == null && !settings.captureEnabled"))
        assertTrue(scan.contains("hasSingleScanWindow(it.windows, it.windowRootId,"))
        assertTrue(scan.contains("now - sessionStart in 0 until splashWindowMs"))
        assertTrue(scan.contains("readTopAppWindowSnapshot(quickLimit, 16, rootSnap = startupWindows)"))
        assertTrue(scan.contains("appWindowCount(pkg, startupWindows)"))
        assertTrue(scan.contains("val sameSingleWindow = startupWindows != null && snap.info === root"))
        assertTrue(scan.contains("!reuse && !quick && primaryHasChildren && !sameSingleWindow"))
        assertTrue(scan.contains("val alt = topAppWindowSnap(settings.nodeLimit, 20)"))
        assertFalse(scan.contains("excludeWindowId"))
        val index = source.substringAfter("private fun trySystemIndexPath(")
            .substringBefore("private fun trySystemIndexOn(")
        assertTrue(index.contains("val wins = rootSnap?.windows ?: windowList()"))
        assertTrue(index.contains("if (w.id == rootSnap?.windowRootId) continue"))
        assertTrue(index.contains("r.windowId != w.id || r.packageName?.toString() != pkg"))
        val top = source.substringAfter("private fun topAppWindowSnapRaw(")
            .substringBefore("private fun overlayWindowWithTarget(")
        assertFalse(top.contains("excludeWindowId"))
        assertTrue(top.contains("visibleNodeCount(first) > 3 &&"))
        assertTrue(top.contains("val root = windowRoot(w, rootSnap) ?: continue"))
        val root = source.substringAfter("private fun readRootWithTimeout(").substringBefore("private fun windowList(")
        assertTrue(root.contains("ownedRoot?.also"))
        assertTrue(root.contains("windowRootId.takeIf { fromWindow != null }"))
    }

    @Test fun windowReuseDoesNotReachActionTimeForegroundChecks() {
        val check = source.substringAfter("private fun actionWindowReady(")
            .substringBefore("fun onScreenshot()")
        assertTrue(check.contains("val windows = windowList().orEmpty()"))
        assertTrue(check.contains("foreground.all { windowPkgOf(it) == pkg }"))
        assertFalse(check.contains("rootSnap"))
        val top = source.substringAfter("private fun topAppWindowSnapRaw(")
            .substringBefore("private fun overlayWindowWithTarget(")
        val log = top.substringBefore("var firstSnap")
        assertTrue(log.contains("val r = if (rootSnap == null) windowRoot(w) else null"))
        assertTrue(log.contains("else -> \"unchecked\""))
        assertFalse(log.contains("w.root"))
    }

    @Test fun unavailablePrimarySnapshotEndsPassWithoutStartingAnotherTreeRead() {
        val scan = source.substringAfter("val topSnap = if (!reuse && quick)")
            .substringBefore("val t1 = java.lang.System.nanoTime()")
        val stopTop = scan.indexOf("readTopAppWindowSnapshot(quickLimit, 16, rootSnap = startupWindows) ?: return")
        assertTrue(stopTop in 0 until scan.indexOf("topRead.getOrNull()"))
        assertTrue(scan.contains("else topSnap ?: captureOwnedSnapshot("))
        val fallback = scan.indexOf("snap.isConfirmedEmptyWindow()")
        val mainRead = scan.indexOf("captureOwnedSnapshot(")
        assertTrue(mainRead in 0 until fallback)
        val stop = scan.indexOf("RUN bail: capture unavailable", mainRead)
        assertTrue(stop in mainRead until fallback)
        assertTrue(scan.substring(stop, fallback).contains("\n                return\n"))
    }

    @Test fun confirmedEmptySnapshotCanOnlySupplementADifferentApplicationWindow() {
        val scan = source.substringAfter("val primaryHasChildren = snap.children.isNotEmpty()")
            .substringBefore("val t1 = java.lang.System.nanoTime()")
        assertTrue(scan.contains("snap.isConfirmedEmptyWindow()"))
        assertTrue(scan.contains("rootSnap.windows.indexOfFirst { it.id == snapWindowId }"))
        assertTrue(scan.contains("snapWindowId >= 0 && windowIndex > 0"))
        assertTrue(scan.contains("val above = rootSnap.windows.subList(0, windowIndex)"))
        assertTrue(scan.contains("windows = above) ?: return"))
        assertTrue(scan.contains("!reuse && !quick && primaryHasChildren"))
        assertTrue(scan.contains("if (needOverlay) overlayWindowWithTarget(candidates)"))
        val top = source.substringAfter("private fun topAppWindowSnapRaw(")
            .substringBefore("private fun overlayWindowWithTarget(")
        assertTrue(top.contains("if (w.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue"))
        assertTrue(top.contains("if (pkg != expectedPackage) continue"))
        assertTrue(top.contains("if (windowId != w.id) continue"))
    }

    @Test fun pendingWechatSplashIsTheOnlyLegacyRuleAdmittedByItsDeadline() {
        val accept = source.substringAfter("fun accept(r: Rule): Boolean").substringBefore("if (!r.valid)")
        assertTrue(accept.contains("!externalScan && hasNativeRules(pkg) && r.nativeScopeId == null"))
        assertTrue(accept.contains("!wechatSplashDelayDue(r, pkg)"))
        val due = source.substringAfter("private fun wechatSplashDelayDue(").substringBefore("private fun tryRuleIndexSkip(")
        assertTrue(due.contains("rule.id != \"brand_wxmp_skip\""))
        assertTrue(due.contains("currentActivityPkg != pkg"))
        assertTrue(due.contains("!activityEligible(rule, pkg, act)"))
        assertTrue(due.contains("pending.due && pending.context.matches(pkg, windowId ?: pending.context.windowId,"))
        assertTrue(due.contains("rule.wakeAt, lastUserInputAt"))
    }

    @Test fun dueWechatSplashCanReadWithinThrottleWithoutWakingOtherIndexKeys() {
        val index = source.substringAfter("private fun tryRuleIndexSkip(").substringBefore("private fun indexQuery(")
        assertTrue(index.contains("wechatSplashDelayDue(it, pkg, root.windowId)"))
        assertTrue(index.contains("if (dueRule == null && now - lastRuleIdxAt < 500L) return IndexOutcome.CANNOT"))
        assertTrue(index.contains("keys.filter { it.ruleId == dueRule.id }"))
        assertTrue(index.indexOf("queriedActionDelays.add(dueRule.actionState)") in 0 until
            index.indexOf("readNodeWithTimeout(\"rule-index\""))
        assertTrue(index.contains("skipNodeStillAt(root, hit.first)"))
        val scan = source.substringAfter("val prefixOutcome =").substringBefore("val t0 = java.lang.System.nanoTime()")
        assertTrue(scan.contains("candidates = candidates.filterNot { it === dueWechatIndexRule }"))
        assertTrue(source.contains("!wechatSplashDelayDue(dueWechatRule, pkg, rootWindowId)"))
        val action = source.substringAfter("private fun delayedActionStatus(").substringBefore("private fun remainingActionAge(")
        assertTrue(action.contains("!ruleSwitchEnabled(pkg, rule)"))
        assertTrue(action.contains("action-delay-window"))
        assertTrue(action.contains("else maxOf(rule.actionDelayMs, remainingActionAge(rule))"))
    }

    @Test fun samePassCacheAvoidsTopSnapshotCaptureAndInternalFollowUpDoesNotRenewEventWindow() {
        assertTrue(source.contains("val topSnap = if (!reuse && quick) {"))
        assertTrue(source.contains("preparedInput == lastUserInputAt"))
        assertTrue(source.contains("realEventPending = true"))
        assertTrue(source.contains("if (allowLegacy) externalScanPending = true"))
        assertTrue(source.contains("requestScan(true, null, false, allowLegacy = true)"))
        assertTrue(source.contains("r.skipType == SkipType.FEATURE.key && realEventScan"))
    }

    @Test fun appDetailGlobalSplashIsAnIndependentRowBeforeDedicatedTypes() {
        val detail = File("src/main/java/com/sheepskip/app/ui/pages/AppDetailPage.kt").readText()
        assertTrue(detail.contains("val globalSplashRules = repo.globalSplashRulesFor(pkg)"))
        val rowStart = detail.indexOf("val globalSplashUsable =")
        val typeStart = detail.indexOf("SkipType.entries.forEachIndexed")
        assertTrue(rowStart >= 0 && typeStart > rowStart)
        val row = detail.substring(rowStart, typeStart)
        assertTrue(row.contains("\"开屏广告-全局\""))
        assertTrue(row.contains("\"不在通用规则范围\""))
        assertTrue(row.contains("hasGlobalSplash && !muted && !whitelisted"))
        assertFalse(row.contains("&& enabled"))
        assertTrue(row.contains("settings.isGlobalSplashEnabled(pkg) &&"))
        assertTrue(row.contains("globalSplashRules.any { settings.isRuleGroupEnabled(pkg, it) }"))
        assertTrue(row.contains("checked = globalSplashUsable && globalSplashOn"))
        assertTrue(row.contains("interactive = globalSplashUsable"))
        assertTrue(detail.contains("暂无专属开屏规则，可使用「开屏广告-全局」"))
    }

    @Test fun appDetailGlobalSplashSwitchUpdatesOnlyApplicableGlobalGroupsAndItsOwnSetting() {
        val detail = File("src/main/java/com/sheepskip/app/ui/pages/AppDetailPage.kt").readText()
        val row = detail.substringAfter("val globalSplashUsable =")
            .substringBefore("SkipType.entries.forEachIndexed")
        val groups = row.indexOf("globalSplashRules.map { it.groupName }.distinct().forEach { name ->")
        val setter = row.indexOf("settings.setGlobalSplashEnabledFromAppDetail(pkg, on)")
        assertTrue(groups >= 0 && setter > groups)
        assertTrue(row.substring(groups, setter).contains("settings.setGroupEnabled(pkg, name, on)"))
        assertFalse(row.contains("setTypeEnabledFromAppDetail"))
        assertFalse(row.contains("SkipType.SPLASH"))
        val types = detail.substringAfter("SkipType.entries.forEachIndexed")
            .substringBefore("Spacer(Modifier.height(90.dp))")
        assertTrue(types.contains("val typeOn = settings.isTypeEnabled(pkg, t.key)"))
        assertTrue(types.contains("settings.setTypeEnabledFromAppDetail(pkg, t.key, on)"))
        assertFalse(types.contains("globalSplashRules"))
        assertFalse(types.contains("setGlobalSplashEnabledFromAppDetail"))
        assertFalse(types.contains("通用规则覆盖"))
    }

    @Test fun appDetailDedicatedGroupCountsAndLastHitsExcludeGlobalSplashRules() {
        val detail = File("src/main/java/com/sheepskip/app/ui/pages/AppDetailPage.kt").readText()
        val groups = detail.substringAfter("val groupRows = remember(")
            .substringBefore("val groupsByType =")
        assertTrue(groups.contains("repo.gkdByApp[pkg].orEmpty()"))
        assertFalse(groups.contains("globalSplashRules"))
        val hits = detail.substringAfter("val groupStats = remember(")
            .substringBefore("val globalSplashUsable =")
        assertTrue(hits.contains("hitStatsByGroup(pkg, allHits, repo.gkdByApp[pkg].orEmpty())"))
        assertFalse(hits.contains("globalSplashRules"))
        assertTrue(detail.contains("repo.typesFor("))
        assertTrue(detail.contains("val count = maxOf(types[t.key] ?: 0, tGroups.sumOf { it.third.size })"))
    }

    @Test fun appDetailSystemWhitelistUsesRepositoryDefaultsAndRemainsUserRemovable() {
        val detail = File("src/main/java/com/sheepskip/app/ui/pages/AppDetailPage.kt").readText()
        assertTrue(detail.contains("val whitelisted = settings.isWhitelisted(pkg)"))
        assertTrue(detail.contains("val defaultSystemWhitelist = !muted && repo.isDefaultWhitelistedSystemApp(pkg)"))
        assertTrue(detail.contains("defaultSystemWhitelist && whitelisted ->"))
        assertTrue(detail.contains("系统应用默认免扫描，不执行规则、不学习。关闭此开关可移出白名单。"))
        assertTrue(detail.contains("已移出系统默认白名单，可按需启用现有规则"))
        assertTrue(detail.contains("LSSwitch(checked = whitelisted) { settings.setWhitelisted(pkg, it) }"))
        assertFalse(detail.contains("微信、相机、相册这类没有广告可跳"))
        assertFalse(detail.contains("总开关关着时不允许单独操作"))
    }
}
