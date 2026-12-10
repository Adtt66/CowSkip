package com.sheepskip.app.engine

import com.sheepskip.app.data.SkipRecord
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ActionFeedbackPolicyTest {
    private fun recorded(ruleId: String, group: String = "", category: String = "splash", source: String = "rule") =
        SkipRecord("test.app", "测试应用", 1L, category, "文案", ruleId, source, groupName = group)

    @Test fun recordsKeepTheActualGlobalDedicatedAndMiniProgramGroupNames() {
        for (name in listOf("开屏广告-全局", "开屏广告", "开屏广告-微信小程序", "开屏广告-特殊结构")) {
            assertEquals(name, recorded("gkd:test.app:0:0:0", name).groupLabel())
        }
        assertEquals("开屏广告-微信小程序", recorded("brand_wxmp_skip", "开屏广告-微信小程序").groupLabel())
    }

    @Test fun storedGroupNamesWinOverLaterSubscriptionChanges() {
        assertEquals("开屏广告-旧组名", recorded("gkd:test.app:0:0:0", "开屏广告-旧组名")
            .groupLabel("开屏广告-新组名"))
        assertEquals("开屏广告-QQ小程序", recorded("gkd:test.app:3:0:0")
            .groupLabel("开屏广告-QQ小程序"))
    }

    @Test fun oldRecordsUseExactKnownIdentityAndDoNotGuessFromHostPackage() {
        assertEquals("开屏广告-全局", recorded("gkd:global:0:0:0").groupLabel())
        assertEquals("开屏广告-全局", recorded("gkd:global:0:0:0:label:1").groupLabel())
        assertEquals("开屏广告-微信小程序", recorded("brand_wxmp_skip").groupLabel())
        assertEquals("开屏广告", recorded("unknown_legacy_rule").copy(pkg = "com.tencent.mm").groupLabel())
        assertEquals("弹窗跳过", recorded("gkd:global:1:0:0", category = "popup").groupLabel())
        assertEquals("应用内跳过", recorded("unknown", category = "inapp").groupLabel())
    }

    @Test fun recordGroupPersistenceAndDisplayDoNotReplaceMatchingDescriptionOrLongPressSource() {
        val store = File("src/main/java/com/sheepskip/app/data/Store.kt").readText()
        assertTrue(store.contains("o.optString(\"groupName\")"))
        assertTrue(store.contains("put(\"groupName\", r.groupName)"))
        assertTrue(store.contains("put(\"match\", r.matchDesc)"))
        assertTrue(store.contains("put(\"src\", r.source)"))
        val engine = File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
            .substringAfter("private fun completeActionResult(")
            .substringBefore("// 先登记必要的下一步匹配")
        assertTrue(engine.contains("groupName = rule.groupName"))
        val page = File("src/main/java/com/sheepskip/app/ui/pages/RecordsPage.kt").readText()
        assertTrue(page.contains("r.groupLabel(currentGroup)"))
        assertTrue(page.contains(".firstOrNull { it.id == r.ruleId }?.groupName"))
        assertFalse(page.contains("r.matchDesc + \" · \" + fmt.format(Date(r.time))"))
        assertTrue(page.contains("r.channelLabel(groupLabel) + (if (ruleOff)"))
        assertTrue(page.contains("fmt.format(Date(r.time)),"))
        val home = File("src/main/java/com/sheepskip/app/ui/pages/HomePage.kt").readText()
        assertTrue(home.contains("rec.groupLabel(currentGroup)"))
        assertFalse(home.contains("when (rec.category)"))
        assertTrue(home.contains("formatAgo(rec.time)"))
    }

    @Test fun segmentAndLocalAdsCanReportSuccessWithoutCountingFeatures() {
        assertTrue(ActionFeedbackPolicy.isAd(RuleCategory.INAPP, "segment_ad", false))
        assertTrue(ActionFeedbackPolicy.isAd(RuleCategory.INAPP, "local_ad", false))
        assertTrue(ActionFeedbackPolicy.isAd(RuleCategory.SPLASH, "", false))
        assertFalse(ActionFeedbackPolicy.isAd(RuleCategory.INAPP, "feature", false))
        assertFalse(ActionFeedbackPolicy.isAd(RuleCategory.INAPP, "feature", true))
        assertFalse(ActionFeedbackPolicy.isAd(RuleCategory.SPLASH, "gesture", true))
    }

    @Test fun onlySplashAdsPromptEvenWhenOtherTypesAreRecorded() {
        for (category in RuleCategory.values()) {
            for (type in listOf("", "splash", "full_ad", "segment_ad", "local_ad", "notify", "feature")) {
                assertEquals(category == RuleCategory.SPLASH && type in listOf("", "splash", "full_ad", "segment_ad", "local_ad"),
                    ActionFeedbackPolicy.shouldPrompt(category, type))
            }
        }
        assertTrue(ActionFeedbackPolicy.shouldPrompt(qqMusicSplash().category, "splash"))
    }

    @Test fun silentFeedAndPopupAdsKeepRecordsButFeaturesAndNonAdInappStayExcluded() {
        for (type in listOf("segment_ad", "local_ad", "full_ad")) {
            assertTrue(ActionFeedbackPolicy.isRecordable(RuleCategory.INAPP, type, false))
            assertFalse(ActionFeedbackPolicy.shouldPrompt(RuleCategory.INAPP, type))
            assertTrue(ActionFeedbackPolicy.isRecordable(RuleCategory.POPUP, type, false))
            assertFalse(ActionFeedbackPolicy.shouldPrompt(RuleCategory.POPUP, type))
        }
        for (category in RuleCategory.values()) {
            assertFalse(ActionFeedbackPolicy.isRecordable(category, "feature", false))
        }
        assertFalse(ActionFeedbackPolicy.isRecordable(RuleCategory.INAPP, "notify", false))
        assertTrue(ActionFeedbackPolicy.isRecordable(RuleCategory.INAPP, "", true))
    }

    @Test fun installedSystemPackagesAreNotLimitedToLauncherEntriesAndFilterHasSymmetricInset() {
        val source = File("src/main/java/com/sheepskip/app/ui/pages/AppsPage.kt").readText()
        val merge = source.substringAfter("val infos = run {").substringBefore("if (infos.isEmpty())")
        assertTrue(merge.contains("pm.getInstalledApplications(0)"))
        assertTrue(merge.contains("merged.add(ai)"))
        assertFalse(merge.contains("ApplicationInfo.FLAG_SYSTEM"))
        assertTrue(source.contains("ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP"))
        val header = File("src/main/java/com/sheepskip/app/ui/Components.kt").readText()
            .substringAfter("fun PageHeader(").substringBefore("fun SubpageHeader(")
        assertTrue(header.contains("end = if (trailing == null) 0.dp else 4.dp"))
    }

    @Test fun appNameAscendingAndRecentInstallUseActualMetadataWithDeterministicTies() {
        val entries = listOf(
            com.sheepskip.app.ui.pages.AppEntry("z", "微信", firstInstallTime = 100L),
            com.sheepskip.app.ui.pages.AppEntry("d", "钉钉", firstInstallTime = 100L),
            com.sheepskip.app.ui.pages.AppEntry("new", "支付宝", firstInstallTime = 300L),
            com.sheepskip.app.ui.pages.AppEntry("unknown", "QQ"))
        val name = entries.sortedWith(com.sheepskip.app.ui.pages.appEntryComparator(com.sheepskip.app.ui.pages.AppSortOrder.NAME))
        assertEquals(listOf("unknown", "d", "z", "new"), name.map { it.pkg })
        val installed = entries.sortedWith(com.sheepskip.app.ui.pages.appEntryComparator(com.sheepskip.app.ui.pages.AppSortOrder.RECENT_INSTALL))
        assertEquals(listOf("new", "d", "z", "unknown"), installed.map { it.pkg })
        val source = File("src/main/java/com/sheepskip/app/ui/pages/AppsPage.kt").readText()
        assertTrue(source.contains("AppSortOrder.valueOf(settings.appsSortOrder)"))
        assertTrue(source.contains("settings.appsSortOrder = it.name"))
        assertTrue(source.contains("settings.appsShowSystem = it"))
        assertTrue(source.contains("settings.appsShowUser = it"))
        assertTrue(source.contains("it.firstInstallTime"))
        assertEquals(1, Regex("AppsFilterMenu\\(").findAll(source.substringAfter("fun AppsPage(").substringBefore("private fun AppRow(")).count())
        assertFalse(source.substringAfter("private fun AppSearchArea").contains("FilterList"))
    }

    @Test fun allNonAdGroupsCountHitsButNeverEnterAdRecordsOrPrompts() {
        val rules = BuiltinFeatureRules.load(File("src/main/assets/rules_features.json5").readText())
            .getValue("com.tencent.mm")
        assertEquals(setOf(7, 9), rules.map { it.groupKey }.toSet())
        for (rule in rules) {
            assertFalse(ActionFeedbackPolicy.isRecordable(rule))
            assertFalse(ActionFeedbackPolicy.shouldPrompt(rule.category, rule.skipType))
            assertFalse(ActionFeedbackPolicy.isRecordable(rule.copy(pkg = "other.app")))
            assertFalse(ActionFeedbackPolicy.isRecordable(rule.copy(groupName = "功能类-其它功能")))
        }
        val dingtalk = BuiltinFeatureRules.load(File("src/main/assets/rules_features.json5").readText())
            .getValue("com.alibaba.android.rimet").single()
        assertFalse(ActionFeedbackPolicy.isRecordable(dingtalk))
        for (category in RuleCategory.entries) for (type in listOf("teen", "update", "review", "notify", "location", "permission", "feature", "other")) {
            assertFalse(ActionFeedbackPolicy.isRecordable(category, type, false))
            assertFalse(ActionFeedbackPolicy.shouldPrompt(category, type))
        }
        val engine = File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        val callback = engine.substringAfter("completed = completed@{").substringBefore("private val gkdHost get()")
        assertTrue(callback.contains("if (!result.result || result.action == \"none\") return@completed"))
        assertTrue(callback.indexOf("onRuleHit(record)") < callback.indexOf("ActionFeedbackPolicy.isRecordable(rule)"))
        assertTrue(callback.contains("ActionFeedbackPolicy.isRecordable(rule)"))
        assertTrue(callback.contains("groupName = rule.groupName"))
        assertTrue(callback.contains("else rule.skipType"))
    }

    @Test fun confirmedAutomaticAdsShowAfterLaunchInputButNotAfterNewInput() {
        assertTrue(ActionFeedbackPolicy.shouldShow(isAd = true, verified = true, inputUnchanged = true))
        assertFalse(ActionFeedbackPolicy.shouldShow(isAd = true, verified = true, inputUnchanged = false))
        assertFalse(ActionFeedbackPolicy.shouldShow(isAd = true, verified = false, inputUnchanged = true))
        assertFalse(ActionFeedbackPolicy.shouldShow(isAd = false, verified = true, inputUnchanged = true))
    }

    @Test fun automaticClickEchoDoesNotBecomeManualInput() {
        assertTrue(ActionFeedbackPolicy.isAutomaticClickEcho(1500, 1000))
        assertFalse(ActionFeedbackPolicy.isAutomaticClickEcho(1900, 1000))
        assertFalse(ActionFeedbackPolicy.isAutomaticClickEcho(500, 0))
        assertFalse(ActionFeedbackPolicy.isAutomaticClickEcho(900, 1000))
    }

    @Test fun articleFeedbackNeedsLatestEntryFromTheSamePackageAndGroup() {
        val entry = Rule("brand_entry", RuleSource.GKD, RuleCategory.INAPP,
            pkg = "com.tencent.mm", matchSelector = "[text=\"广告\"]",
            groupName = "分段广告-公众号评论广告", key = 23501)
        val next = entry.copy(id = "brand_next", preKeys = listOf(23501), key = null)
        assertTrue(ActionFeedbackPolicy.brandPrerequisiteReady(next, entry, "com.tencent.mm"))
        assertFalse(ActionFeedbackPolicy.brandPrerequisiteReady(next, null, "com.tencent.mm"))
        assertFalse(ActionFeedbackPolicy.brandPrerequisiteReady(next, entry.copy(key = 7), "com.tencent.mm"))
        assertFalse(ActionFeedbackPolicy.brandPrerequisiteReady(next, entry.copy(groupName = "其它"), "com.tencent.mm"))
        assertFalse(ActionFeedbackPolicy.brandPrerequisiteReady(next, entry.copy(pkg = "other.app"), "com.tencent.mm"))
    }

    private fun qqMusicSplash() = Rule(
        "gkd:com.tencent.qqmusic:0:0:0", RuleSource.GKD, RuleCategory.SPLASH,
        pkg = "com.tencent.qqmusic", matchSelector = "[text*=\"跳过\"]",
        actionKind = ActionKind.CLICK_CENTER, skipType = "splash",
    )

    @Test fun qqMusicMatchedSplashSkipUsesClickConfirmation() {
        val rule = qqMusicSplash()
        assertTrue(ActionFeedbackPolicy.confirmsOnClick(rule, rule.pkg, targetIsSkip = true))
        assertTrue(ActionFeedbackPolicy.confirmsOnClick(rule.copy(actionKind = ActionKind.CLICK),
            rule.pkg, targetIsSkip = true))
    }

    @Test fun clickConfirmationDoesNotChangeOtherAppsOrGlobalRules() {
        val rule = qqMusicSplash()
        for (pkg in listOf("com.tencent.mm", "com.greenpoint.android.mc10086.activity", "com.douban.frodo")) {
            assertFalse(ActionFeedbackPolicy.confirmsOnClick(rule.copy(pkg = pkg), pkg, true))
        }
        assertFalse(ActionFeedbackPolicy.confirmsOnClick(rule, "other.app", true))
        assertFalse(ActionFeedbackPolicy.confirmsOnClick(rule.copy(pkg = ""), rule.pkg, true))
    }

    @Test fun qqMusicHomeDialogsFeaturesAndUnidentifiedTargetsStillNeedVerification() {
        val rule = qqMusicSplash()
        assertFalse(ActionFeedbackPolicy.confirmsOnClick(rule, rule.pkg, false))
        assertFalse(ActionFeedbackPolicy.confirmsOnClick(rule.copy(category = RuleCategory.INAPP), rule.pkg, true))
        assertFalse(ActionFeedbackPolicy.confirmsOnClick(rule.copy(category = RuleCategory.POPUP), rule.pkg, true))
        assertFalse(ActionFeedbackPolicy.confirmsOnClick(rule.copy(skipType = "feature"), rule.pkg, true))
        assertFalse(ActionFeedbackPolicy.confirmsOnClick(rule.copy(actionSelector = "[text=\"设置\"]"), rule.pkg, true))
        assertFalse(ActionFeedbackPolicy.confirmsOnClick(rule.copy(coordPoint = 0.9f to 0.1f), rule.pkg, true))
        assertFalse(ActionFeedbackPolicy.confirmsOnClick(rule.copy(position = RulePosition(left = "width/2")), rule.pkg, true))
    }

    @Test fun onlyOrdinaryClicksCanUseQqMusicClickConfirmation() {
        val rule = qqMusicSplash()
        for (kind in ActionKind.values().filter { it != ActionKind.CLICK && it != ActionKind.CLICK_CENTER }) {
            assertFalse(ActionFeedbackPolicy.confirmsOnClick(rule.copy(actionKind = kind), rule.pkg, true))
        }
    }

    @Test fun openingWechatMenusIsNotAnAdClosure() {
        assertFalse(ActionFeedbackPolicy.terminalAdStep("brand_wxmp_moment_ad_tag", false))
        assertFalse(ActionFeedbackPolicy.terminalAdStep("brand_wxmp_article_ad_tag", false))
        assertFalse(ActionFeedbackPolicy.terminalAdStep("brand_wxmp_moment_ad_close", true))
        assertTrue(ActionFeedbackPolicy.terminalAdStep("brand_wxmp_moment_ad_close", false))
        assertTrue(ActionFeedbackPolicy.terminalAdStep("brand_wxmp_moment_ad_direct_dialog", false))
        assertTrue(ActionFeedbackPolicy.terminalAdStep("brand_wxmp_article_ad_close", false))
    }

    @Test fun lateGestureCannotConsumeResetQuotaAcrossLegacyAndNativeRules() {
        val legacy = qqMusicSplash()
        val native = legacy.copy(nativeScopeId = "test-scope")
        for (rule in listOf(legacy, native)) {
            val epoch = rule.actionState.quotaEpoch
            assertTrue(ActionFeedbackPolicy.canCommitActionState(rule, true, epoch, "Splash", "Splash"))
            rule.resetActionQuota()
            assertFalse(ActionFeedbackPolicy.canCommitActionState(rule, true, epoch, "Splash", "Splash"))
            assertEquals(0, rule.actionCount)
        }
    }

    @Test fun sharedCountResetInvalidatesOtherRulesPendingCallback() {
        val first = qqMusicSplash().copy(resetMatch = "app")
        val second = first.copy(id = "shared")
        second.actionState.bindReferences(first.actionState, null)
        val epoch = first.actionState.quotaEpoch
        val countVersion = first.actionState.countResetVersion
        second.resetActionQuota()
        assertEquals(epoch, first.actionState.quotaEpoch)
        assertFalse(ActionFeedbackPolicy.canCommitActionState(first, true, epoch,
            "Splash", "Home", countVersion))
        assertEquals(0, first.actionCount)
    }

    @Test fun pageAndSessionChangesCannotUnlockNewPagePrerequisites() {
        val rule = qqMusicSplash().copy(resetMatch = "activity")
        val epoch = rule.actionState.quotaEpoch
        assertFalse(ActionFeedbackPolicy.canCommitActionState(rule, false, epoch, "Splash", "Splash"))
        assertFalse(ActionFeedbackPolicy.canCommitActionState(rule, true, epoch, "Splash", "Home"))
        assertTrue(ActionFeedbackPolicy.canCommitActionState(rule.copy(resetMatch = "app"),
            true, epoch, "Splash", "Home"))
    }

    @Test fun actionResultDoesNotNeedTreeEvidenceForTerminalClassification() {
        assertFalse(ActionFeedbackPolicy.terminalOnActionResult("brand_wxmp_article_ad_tag"))
        assertFalse(ActionFeedbackPolicy.terminalOnActionResult("brand_wxmp_moment_ad_tag"))
        assertFalse(ActionFeedbackPolicy.terminalOnActionResult("brand_wxmp_moment_ad_close"))
        assertTrue(ActionFeedbackPolicy.terminalOnActionResult("brand_wxmp_article_ad_close"))
        assertTrue(ActionFeedbackPolicy.terminalOnActionResult("brand_wxmp_moment_ad_direct_dialog"))
        assertTrue(ActionFeedbackPolicy.terminalOnActionResult("brand_cmcc_splash_skip_text"))
    }

    @Test fun gestureOnlyCommitsAfterCompletedAndOnlyOnce() {
        val result = ActionCompletion()
        var committed = 0
        result.submitted()
        result.onResult { if (it) committed++ }
        assertTrue(result.awaitingCompletion)
        assertEquals(0, committed)
        result.complete(true)
        result.complete(true)
        result.complete(false)
        assertEquals(1, committed)
    }

    @Test fun cancelledGestureCannotCommitOrUnlockNextStep() {
        val result = ActionCompletion()
        var committed = 0
        var cancelled = 0
        result.submitted()
        result.onResult { if (it) committed++ else cancelled++ }
        result.complete(false)
        result.complete(true)
        assertEquals(0, committed)
        assertEquals(1, cancelled)
    }

    @Test fun acceptedNodeLongClickCommitsOnlyAfterUpstreamWait() {
        val result = ActionCompletion()
        lateinit var finish: () -> Unit
        var committed = 0
        result.waitForNodeLongClick { delay, complete ->
            assertEquals(500L, delay)
            finish = complete
        }
        result.onResult { if (it) committed++ }
        assertTrue(result.awaitingCompletion)
        assertEquals(0, committed)
        finish()
        finish()
        assertEquals(1, committed)
    }

    @Test fun synchronousNodeResultAndEarlyCallbackAreDeliveredOnce() {
        val node = ActionCompletion()
        var committed = 0
        node.onResult { if (it) committed++ }
        assertFalse(node.awaitingCompletion)
        node.complete(true)
        assertEquals(1, committed)
        val early = ActionCompletion()
        early.submitted()
        early.complete(true)
        early.onResult { if (it) committed++ }
        assertEquals(2, committed)
    }

    @Test fun rejectedActionNeverProducesSuccess() {
        val result = ActionCompletion()
        var committed = false
        result.onResult { committed = it }
        result.complete(false)
        assertFalse(committed)
    }

    @Test fun nearbyStepsAndSeparateFeedAdsAreNotSwallowedBySplashDedup() {
        assertFalse(ActionFeedbackPolicy.duplicateSplash("popup", "wx", "wx", 500))
        assertFalse(ActionFeedbackPolicy.duplicateSplash("inapp", "wx", "wx", 500))
        assertTrue(ActionFeedbackPolicy.duplicateSplash("splash", "wx", "wx", 500))
        assertFalse(ActionFeedbackPolicy.duplicateSplash("splash", "wx", "wx", 3000))
        assertFalse(ActionFeedbackPolicy.duplicateSplash("splash", "wx", "other", 500))
    }

    private fun splash(sameWindow: Boolean = true, changed: Boolean = true,
        gone: Boolean = true, screen: Boolean = true, home: Boolean = false,
        content: Boolean = false, ad: Boolean = false, blind: Boolean = false): Boolean =
        ActionFeedbackPolicy.splashConfirmed(blind, content, ad,
            sameWindow, changed, gone, screen, home)

    @Test fun sameOwnedWindowAndGoneTargetSurviveFragmentClassNoise() {
        assertTrue(splash())
        assertFalse(splash(gone = false))
        assertFalse(splash(sameWindow = false))
    }

    @Test fun splashRequiresAdGoneAndRejectsContentAndBlindClicks() {
        assertFalse(splash(ad = true))
        assertFalse(splash(content = true))
        assertFalse(splash(blind = true))
        assertTrue(splash(sameWindow = false, home = true))
    }

    @Test fun unchangedActivityStillAcceptsOldSameSceneEvidence() {
        assertTrue(splash(changed = false, gone = false, screen = true))
        assertFalse(splash(changed = false, gone = false, screen = false))
    }
}
