package com.sheepskip.app.data

import android.content.SharedPreferences
import com.sheepskip.app.engine.SkipType
import org.junit.Assert.*
import org.junit.Test

class SettingsSwitchTest {
    @Test fun companionPausePersistsIndependentlyOfRulesAndWhitelist() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        settings.setAppEnabled(APP, true)
        settings.setGroupEnabled(APP, GROUP, false)
        val before = prefs.all
        assertTrue(settings.companionPausedApps().isEmpty())
        assertTrue(settings.setCompanionPaused(APP, true))
        assertTrue(APP in Settings(prefs, SELF).companionPausedApps())
        assertEquals(before, prefs.all.filterKeys { it != "companion_paused_apps" })
        assertTrue(settings.setCompanionPaused(APP, true))
        assertTrue(settings.setCompanionPaused(APP, false))
        assertTrue(Settings(prefs, SELF).companionPausedApps().isEmpty())
        assertFalse(settings.setCompanionPaused(" ", true))
        assertEquals(before, prefs.all.filterKeys { it != "companion_paused_apps" })
    }

    @Test fun newlyAvailableOrdinaryAppDefaultsToGlobalWithoutWritingAWhitelistOrEnableOverride() {
        val pkg = "com.tencent.djcity"
        var installed = false
        val prefs = preferences()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false },
            hasGlobalSplash = { installed }, defaultSystemWhitelisted = { false })
        val before = prefs.all
        assertFalse(settings.isWhitelisted(pkg))
        assertFalse(settings.isAppEnabled(pkg))
        installed = true
        assertFalse(settings.isWhitelisted(pkg))
        assertTrue(settings.isAppEnabled(pkg))
        assertTrue(settings.isGlobalSplashEnabled(pkg))
        assertNull(settings.appEnabledOverride(pkg))
        assertEquals(before, prefs.all)
    }

    @Test fun listFilterAndSortChoicesCommitImmediatelyAndRestoreWithNoRuleChanges() {
        val prefs = preferences()
        val ui = Settings(prefs, SELF)
        ui.setTypeEnabled(APP, "feature", true)
        ui.setGroupEnabled(APP, GROUP, false)
        val before = prefs.all
        assertEquals("NAME", ui.appsSortOrder)
        assertTrue(ui.appsShowSystem)
        assertTrue(ui.appsShowUser)
        ui.appsSortOrder = "RECENT_INSTALL"
        ui.appsShowSystem = false
        ui.appsShowUser = true
        val restored = Settings(prefs, SELF)
        assertEquals("RECENT_INSTALL", restored.appsSortOrder)
        assertFalse(restored.appsShowSystem)
        assertTrue(restored.appsShowUser)
        assertEquals(before, prefs.all.filterKeys { it !in setOf("apps_sort_order", "apps_show_system", "apps_show_user") })
        restored.appsSortOrder = "ENABLED_FIRST"
        restored.appsShowUser = false
        assertEquals("ENABLED_FIRST", ui.appsSortOrder)
        assertFalse(ui.appsShowUser)
        prefs.edit().putString("apps_sort_order", "future_invalid").commit()
        assertEquals("NAME", Settings(prefs, SELF).appsSortOrder)
    }

    @Test fun dedicatedSplashDoesNotDisableGlobalFallbackAndManualOffPersists() {
        val prefs = preferences()
        val pkg = "com.douban.frodo"
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { true }, hasGlobalSplash = { true })
        assertTrue(settings.isAppEnabled(pkg))
        assertTrue(settings.isTypeEnabled(pkg, "splash"))
        assertTrue(settings.isGlobalSplashEnabled(pkg))
        settings.setGlobalSplashEnabledFromAppDetail(pkg, false)
        assertFalse(settings.isGlobalSplashEnabled(pkg))
        assertTrue(settings.isTypeEnabled(pkg, "splash"))
        assertFalse(Settings(prefs, SELF, hasDedicatedSplash = { true }, hasGlobalSplash = { true })
            .isGlobalSplashEnabled(pkg))
        settings.setGlobalSplashEnabledFromAppDetail(pkg, true)
        settings.setTypeEnabledFromAppDetail(pkg, "splash", false)
        assertTrue(settings.isGlobalSplashEnabled(pkg))
        assertFalse(settings.isTypeEnabled(pkg, "splash"))
    }

    @Test fun subscriptionDefaultOffCanBeExplicitlyEnabledWithoutChangingDedicatedOrOtherChoices() {
        val prefs = preferences()
        val pkg = "com.tencent.mobileqq"
        val type = Settings.GLOBAL_SPLASH_TYPE
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { true },
            hasGlobalSplash = { false }, hasGlobalSplashCandidate = { true })
        settings.setGlobalSplashEnabledFromAppDetail(OTHER, false)
        assertFalse(settings.isGlobalSplashEnabled(pkg))
        assertTrue(settings.isTypeEnabled(pkg, "splash"))
        assertTrue(settings.explicitGlobalSplashApps().isEmpty())
        settings.setGlobalSplashEnabledFromAppDetail(pkg, true)
        assertTrue(settings.isGlobalSplashEnabled(pkg))
        assertEquals(setOf(pkg), settings.explicitGlobalSplashApps())
        val reloaded = Settings(prefs, SELF, hasDedicatedSplash = { true },
            hasGlobalSplash = { false }, hasGlobalSplashCandidate = { true })
        assertTrue(reloaded.isGlobalSplashEnabled(pkg))
        assertEquals(false, reloaded.typeEnabledOverride(OTHER, type))
        reloaded.setGlobalSplashEnabledFromAppDetail(pkg, false)
        assertFalse(reloaded.isGlobalSplashEnabled(pkg))
        assertTrue(reloaded.isTypeEnabled(pkg, "splash"))
        assertTrue(reloaded.explicitGlobalSplashApps().isEmpty())
    }

    @Test fun explicitGlobalCanEnableAnAppWithoutDedicatedRulesDespiteSubscriptionDefaultOff() {
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { false },
            hasGlobalSplash = { false }, hasGlobalSplashCandidate = { true })
        assertFalse(settings.isAppEnabled(OTHER))
        settings.setGlobalSplashEnabledFromAppDetail(OTHER, true)
        assertTrue(settings.isAppEnabled(OTHER))
        assertTrue(settings.isGlobalSplashEnabled(OTHER))
        settings.setAppEnabled(OTHER, false)
        assertFalse(settings.isGlobalSplashEnabled(OTHER))
        assertEquals(setOf(OTHER), settings.explicitGlobalSplashApps())
    }

    @Test fun fluidCloudPreferencePersistsAndDoesNotChangeOtherSettings() {
        val prefs = preferences()
        val ui = Settings(prefs, SELF)
        val service = Settings(prefs, SELF)
        assertFalse(ui.fluidCloudEnabled)
        ui.toastEnabled = false
        ui.recordEnabled = false
        ui.themeMode = "dark"
        val before = prefs.all
        val revision = service.revision.intValue
        ui.fluidCloudEnabled = true
        assertTrue(service.fluidCloudEnabled)
        assertTrue(service.revision.intValue > revision)
        assertEquals(before, prefs.all.filterKeys { it != "fluid_cloud_enabled" })
        val disk = preferences().apply {
            edit().putBoolean("fluid_cloud_enabled", prefs.getBoolean("fluid_cloud_enabled", false)).commit()
        }
        assertTrue(Settings(disk, SELF).fluidCloudEnabled)
        assertTrue(Settings(prefs, SELF).fluidCloudEnabled)
        ui.fluidCloudEnabled = false
        assertFalse(service.fluidCloudEnabled)
        assertFalse(Settings(prefs, SELF).fluidCloudEnabled)
        assertFalse(ui.toastEnabled)
        assertFalse(ui.recordEnabled)
        assertEquals("dark", ui.themeMode)
    }

    @Test fun builtInDefaultDisabledTypesStayOffUntilUserTurnsThemOn() {
        val prefs = preferences()
        val pkg = "com.tencent.workbuddy.app"
        val type = Settings.GLOBAL_SPLASH_TYPE
        assertTrue("$pkg|$type" in Settings.DEFAULT_DISABLED_TYPES)
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })

        // 未显式选择：该类按内置默认关闭，总闸也跟着关，不给任何路径绕过。
        assertTrue(settings.isTypeDefaultDisabled(pkg, type))
        assertEquals(false, settings.typeEnabledOverride(pkg, type))
        assertFalse(settings.isGlobalSplashEnabled(pkg))
        assertFalse(settings.isAppEnabled(pkg))

        // 名单外的应用保持原有默认，不受牵连。
        assertFalse(settings.isTypeDefaultDisabled(OTHER, type))
        assertTrue(settings.isGlobalSplashEnabled(OTHER))
        assertTrue(settings.isAppEnabled(OTHER))

        // 用户主动开启 = 显式选择，优先于内置默认。
        settings.setGlobalSplashEnabledFromAppDetail(pkg, true)
        assertFalse(settings.isTypeDefaultDisabled(pkg, type))
        assertTrue(settings.isGlobalSplashEnabled(pkg))
        assertTrue(settings.isAppEnabled(pkg))

        // 再关闭写的是显式关闭，不会退化成「默认未启用」。
        settings.setGlobalSplashEnabledFromAppDetail(pkg, false)
        assertFalse(settings.isTypeDefaultDisabled(pkg, type))
        assertFalse(settings.isGlobalSplashEnabled(pkg))
    }

    @Test fun builtInDefaultDisabledSplashPairsAlsoCoverDedicatedCategory() {
        val prefs = preferences()
        val pkg = "com.wpengapp.lightstart"
        assertTrue("$pkg|${SkipType.SPLASH.key}" in Settings.DEFAULT_DISABLED_TYPES)
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { true })

        assertTrue(settings.isTypeDefaultDisabled(pkg, SkipType.SPLASH.key))
        assertFalse(settings.isTypeEnabled(pkg, SkipType.SPLASH.key))
        assertFalse(settings.isAppEnabled(pkg))

        settings.setTypeEnabledFromAppDetail(pkg, SkipType.SPLASH.key, true)
        assertTrue(settings.isTypeEnabled(pkg, SkipType.SPLASH.key))
        assertTrue(settings.isAppEnabled(pkg))
    }

    @Test fun builtInDefaultDisabledAppsStayOffUntilUserTurnsThemOn() {
        val prefs = preferences()
        val pkg = "li.songe.gkd"
        assertTrue(pkg in Settings.DEFAULT_DISABLED_APPS)
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { it == APP })

        // 未显式覆盖：总闸、全局兜底、小程序兜底一起关，但不动存储里的用户选择。
        assertTrue(settings.isDefaultDisabled(pkg))
        assertNull(settings.appEnabledOverride(pkg))
        assertFalse(settings.isAppEnabled(pkg))
        assertFalse(settings.isGlobalSplashEnabled(pkg))
        assertFalse(settings.canUseMiniProgramFallback(pkg))
        // 名单外应用不受影响。
        assertFalse(settings.isDefaultDisabled(APP))
        assertTrue(settings.isAppEnabled(APP))
        assertFalse(settings.isAppEnabled(OTHER))

        // 详情页打开总闸 = 显式开启，优先于默认名单。
        settings.setAppEnabled(pkg, true)
        assertEquals(true, settings.appEnabledOverride(pkg))
        assertTrue(settings.isAppEnabled(pkg))
        // 恢复默认回到未启用。
        settings.resetAppToDefault(pkg)
        assertNull(settings.appEnabledOverride(pkg))
        assertFalse(settings.isAppEnabled(pkg))

        // 主动开启任意类别也要把默认未启用的应用带起来，且要写成显式开启。
        settings.setTypeEnabledFromAppDetail(pkg, SkipType.SPLASH.key, true)
        assertEquals(true, settings.appEnabledOverride(pkg))
        assertTrue(settings.isAppEnabled(pkg))
        // 关掉唯一类别后覆盖被移除，重新回到默认未启用。
        settings.setTypeEnabledFromAppDetail(pkg, SkipType.SPLASH.key, false)
        assertNull(settings.appEnabledOverride(pkg))
        assertFalse(settings.isAppEnabled(pkg))
    }

    @Test fun runningServiceSeesSwitchChangesMadeByAnotherSettingsInstance() {
        val prefs = preferences()
        val ui = Settings(prefs, SELF, hasDedicatedSplash = { false }, subscribedTypeDefault = { null })
        val service = Settings(prefs, SELF, hasDedicatedSplash = { false }, subscribedTypeDefault = { null })
        val type = SkipType.FEATURE.key
        val rule = com.sheepskip.app.engine.Rule(
            id = "gkd:$APP:1:0:0",
            source = com.sheepskip.app.engine.RuleSource.GKD,
            category = com.sheepskip.app.engine.RuleCategory.INAPP,
            pkg = APP,
            matchSelector = "[text=\"test\"]",
            skipType = type,
            groupName = GROUP,
            defaultEnabled = false,
        )
        fun assertChange(expected: Boolean, change: () -> Unit) {
            val previous = service.revision.intValue
            change()
            assertEquals(expected, service.isRuleGroupEnabled(APP, rule))
            assertTrue(service.revision.intValue > previous)
        }

        // Warm both type caches before the UI touches a default-off app.
        assertNull(service.typeEnabledOverride(APP, type))
        assertFalse(service.isRuleGroupEnabled(APP, rule))
        assertChange(true) {
            ui.setGroupEnabled(APP, GROUP, true)
            ui.setTypeEnabled(APP, type, true)
            ui.setAppEnabled(APP, true)
        }
        assertChange(false) { ui.setTypeEnabled(APP, type, false) }
        assertChange(true) { ui.setTypeEnabled(APP, type, true) }
        assertChange(false) { ui.setGroupEnabled(APP, GROUP, false) }
        assertChange(true) { ui.setGroupEnabled(APP, GROUP, true) }
        assertChange(false) { ui.setAppEnabled(APP, false) }
        assertChange(true) { ui.setAppEnabled(APP, true) }
    }

    @Test fun defaultDedicatedSplashAndGlobalFallbackAreIndependent() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { it == APP })
        assertTrue(settings.isAppEnabled(APP))
        assertFalse(settings.isAppEnabled(OTHER))
        assertNull(settings.appEnabledOverride(OTHER))
        assertFalse(settings.isTypeEnabled(OTHER, SkipType.SPLASH.key))
        assertFalse(settings.canUseBrandFallback(OTHER))
        assertFalse(settings.canUseBrandFallback(SELF))
        assertNull(settings.appEnabledOverride(OTHER))

        settings.setTextFallbackExcluded(OTHER, true)
        assertFalse(settings.canUseBrandFallback(OTHER))
        settings.setTextFallbackExcluded(OTHER, false)
        settings.fallbackEnabled = false
        assertFalse(settings.canUseBrandFallback(OTHER))
        assertTrue(settings.isAppEnabled(APP))
        settings.fallbackEnabled = true

        settings.setAppEnabled(OTHER, true)
        assertTrue(settings.isAppEnabled(OTHER))
        settings.setAllApps(listOf(APP, OTHER), false)
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.canUseBrandFallback(APP))
        assertFalse(settings.canUseBrandFallback(OTHER))
        assertEquals(false, settings.appEnabledOverride(OTHER))
    }

    @Test fun teenOnlyAppsInheritTeenDefaultWithoutEnablingUnrelatedAppsOrCategories() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false },
            hasDedicatedTeen = { it == APP }, subscribedTypeDefault = { false })
        assertEquals(setOf(SkipType.SPLASH.key, SkipType.TEEN.key), Settings.DEFAULT_ON_TYPES)
        assertTrue(settings.isAppEnabled(APP))
        assertTrue(settings.isTypeEnabled(APP, SkipType.TEEN.key))
        assertNull(settings.appEnabledOverride(APP))
        assertNull(settings.typeEnabledOverride(APP, SkipType.TEEN.key))
        assertFalse(settings.isAppEnabled(OTHER))
        for (type in listOf(SkipType.UPDATE, SkipType.FEATURE, SkipType.FULL_AD, SkipType.PERMISSION)) {
            assertFalse(type.key, settings.isTypeEnabled(APP, type.key))
        }
        assertTrue(settings.enabledTypeKeys().isEmpty())
        assertFalse(settings.isAppEnabled(SELF))
    }

    @Test fun teenDefaultKeepsExplicitAppCategoryAndGroupDisablesAcrossMigration() {
        val prefs = preferences()
        val group = "青少年模式-提示弹窗"
        prefs.edit()
            .putInt("types_default_v", 4)
            .putBoolean("app_$OTHER", false)
            .putStringSet("disabled_types", mutableSetOf("$APP|teen"))
            .putStringSet("enabled_types", mutableSetOf("$APP|feature"))
            .putStringSet("disabled_groups_$APP", mutableSetOf(group))
            .commit()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false },
            hasDedicatedTeen = { true }, subscribedTypeDefault = { false })
        assertEquals(Settings.TYPE_DEFAULT_VERSION, prefs.getInt("types_default_v", 0))
        assertFalse(settings.isTypeEnabled(APP, SkipType.TEEN.key))
        assertTrue(settings.isTypeEnabled(APP, SkipType.FEATURE.key))
        assertFalse(settings.isAppEnabled(OTHER))
        assertEquals(setOf("$APP|teen"), settings.disabledTypeKeys())
        assertEquals(setOf(group), settings.disabledGroups(APP))
        assertEquals(false, settings.appEnabledOverride(OTHER))
        assertEquals(setOf("$APP|feature"), settings.enabledTypeKeys())
    }

    @Test fun teenRulesUseTheCategoryDefaultButKeepExplicitSubscriptionAndGroupDisables() {
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { false },
            hasDedicatedTeen = { it == APP }, subscribedTypeDefault = { false })
        val rule = com.sheepskip.app.engine.Rule(
            id = "gkd:$APP:1:0:0", source = com.sheepskip.app.engine.RuleSource.GKD,
            category = com.sheepskip.app.engine.RuleCategory.INAPP, pkg = APP,
            matchSelector = "[text=\"我知道了\"]", skipType = SkipType.TEEN.key,
            groupName = "青少年模式-提示弹窗",
        )
        assertTrue(settings.isRuleGroupEnabled(APP, rule))
        assertFalse(settings.isRuleGroupEnabled(APP, rule.copy(defaultEnabled = false)))
        settings.setGroupEnabled(APP, rule.groupName, false)
        assertFalse(settings.isRuleGroupEnabled(APP, rule))
        settings.setGroupEnabled(APP, rule.groupName, true)
        settings.setTypeEnabled(APP, SkipType.TEEN.key, false)
        assertFalse(settings.isRuleGroupEnabled(APP, rule))
        settings.resetTypesToDefault()
        assertTrue(settings.isTypeEnabled(APP, SkipType.TEEN.key))
        settings.setAppEnabled(APP, false)
        assertFalse(settings.isRuleGroupEnabled(APP, rule))
    }

    @Test fun unifiedGlobalSplashEnablesOrdinaryAppsWithoutWritingAppPreferences() {
        val prefs = preferences()
        val commits = prefs.commits
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { it == APP })
        assertTrue(settings.fallbackEnabled)
        assertTrue(settings.isAppEnabled(APP))
        assertTrue(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertTrue(settings.canUseBrandFallback(APP))
        assertFalse(settings.isAppEnabled(OTHER))
        assertFalse(settings.canUseBrandFallback(OTHER))
        assertFalse(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(prefs.contains("app_$APP"))
        assertTrue(settings.enabledTypeKeys().isEmpty())
        assertEquals(commits, prefs.commits)

        settings.fallbackEnabled = false
        assertFalse(settings.isAppEnabled(APP))
        settings.fallbackEnabled = true
        settings.setAppEnabled(APP, false)
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.canUseBrandFallback(APP))
        val reloaded = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        assertEquals(false, reloaded.appEnabledOverride(APP))
        assertFalse(reloaded.isAppEnabled(APP))
    }

    @Test fun unifiedScopeCannotBeExpandedByExplicitApplicationOrUpdateSwitches() {
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { it == APP })
        settings.setAppEnabled(OTHER, true)
        settings.setTypeEnabled(OTHER, SkipType.UPDATE.key, true)
        settings.setTypeEnabled(OTHER, SkipType.SPLASH.key, true)
        assertTrue(settings.isAppEnabled(OTHER))
        assertFalse(settings.canUseBrandFallback(OTHER))

        settings.setTextFallbackExcluded(APP, true)
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.canUseBrandFallback(APP))
        settings.setTextFallbackExcluded(APP, false)
        settings.setTypeEnabled(APP, SkipType.SPLASH.key, false)
        assertTrue(settings.isAppEnabled(APP))
        assertTrue(settings.canUseBrandFallback(APP))
        settings.setGlobalSplashEnabledFromAppDetail(APP, false)
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.canUseBrandFallback(APP))
    }

    @Test fun unifiedGlobalSplashUsesTheSameMasterAndGroupGatesButDedicatedRulesStayIndependent() {
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { it == APP }, hasGlobalSplash = { true })
        val global = com.sheepskip.app.engine.GkdNativeLoader.load("""
            {id:1,name:'测试',version:1,globalGroups:[
                {key:0,name:'开屏广告-全局',rules:[{matches:'[text="跳过"]'}]}]}
        """.trimIndent()).global.single()
        val dedicated = global.copy(pkg = APP, nativeScopeId = null)
        assertTrue(settings.isRuleGroupEnabled(OTHER, global))
        settings.fallbackEnabled = false
        assertFalse(settings.isRuleGroupEnabled(OTHER, global))
        assertTrue(settings.isRuleGroupEnabled(APP, dedicated))
        settings.fallbackEnabled = true
        settings.setGroupEnabled(OTHER, global.groupName, false)
        assertFalse(settings.isRuleGroupEnabled(OTHER, global))
        settings.setGroupEnabled(OTHER, global.groupName, true)
        settings.setTypeEnabled(OTHER, SkipType.SPLASH.key, false)
        assertTrue(settings.isRuleGroupEnabled(OTHER, global))
        settings.setGlobalSplashEnabledFromAppDetail(OTHER, false)
        assertFalse(settings.isRuleGroupEnabled(OTHER, global))
        assertTrue(settings.isRuleGroupEnabled(APP, dedicated))
        settings.setGlobalSplashEnabledFromAppDetail(OTHER, true)
        settings.setAppEnabled(OTHER, false)
        assertFalse(settings.isRuleGroupEnabled(OTHER, global))
    }

    @Test fun resettingAnAppToDefaultOnlyRemovesItsMasterOverrideAndTouchedFlag() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        settings.setTypeEnabled(APP, SkipType.UPDATE.key, true)
        settings.setGroupEnabled(APP, GROUP, false)
        settings.setAppEnabled(APP, false)
        val types = settings.enabledTypeKeys()
        val groups = settings.disabledGroups(APP)
        val revision = settings.revision.intValue
        settings.resetAppToDefault(APP)
        assertNull(settings.appEnabledOverride(APP))
        assertFalse(settings.isAppTouched(APP))
        assertTrue(settings.isAppEnabled(APP))
        assertEquals(types, settings.enabledTypeKeys())
        assertEquals(groups, settings.disabledGroups(APP))
        assertEquals(revision + 1, settings.revision.intValue)
    }

    @Test fun miniProgramFallbackRetainsItsOwnAuthorizationOutsideGlobalScope() {
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { false })
        assertFalse(settings.canUseBrandFallback(APP))
        assertTrue(settings.canUseMiniProgramFallback(APP))
        settings.setTextFallbackExcluded(APP, true)
        assertFalse(settings.canUseMiniProgramFallback(APP))
        settings.setTextFallbackExcluded(APP, false)
        settings.setAppEnabled(APP, false)
        assertFalse(settings.canUseMiniProgramFallback(APP))
        settings.resetAppToDefault(APP)
        settings.setTypeEnabled(APP, SkipType.SPLASH.key, false)
        assertFalse(settings.canUseMiniProgramFallback(APP))
        settings.setTypeEnabled(APP, SkipType.SPLASH.key, true)
        settings.fallbackEnabled = false
        assertFalse(settings.canUseMiniProgramFallback(APP))
    }

    @Test fun closingTheLastAvailableGlobalGroupReturnsAnUntouchedAppToOff() {
        val prefs = preferences()
        val group = "开屏广告-全局"
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { pkg ->
            pkg == APP && group !in prefs.getStringSet("disabled_groups_$pkg", mutableSetOf<String>()).orEmpty()
        })
        assertTrue(settings.isAppEnabled(APP))
        settings.setGroupEnabled(APP, group, false)
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.canUseBrandFallback(APP))
        assertNull(settings.appEnabledOverride(APP))
        settings.setGroupEnabled(APP, group, true)
        assertTrue(settings.isAppEnabled(APP))
        assertTrue(settings.canUseBrandFallback(APP))
        assertNull(settings.appEnabledOverride(APP))
    }

    @Test fun unifiedGlobalSplashPreservesBrandAndFeatureOnlyExplicitChoices() {
        val prefs = preferences()
        prefs.edit().putStringSet("brand_adapt_off_v2", mutableSetOf(APP))
            .putBoolean("app_$OTHER", false).commit()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.canUseBrandFallback(APP))
        assertFalse(settings.isAppEnabled(OTHER))
        assertEquals(false, settings.appEnabledOverride(OTHER))
        settings.setTypeEnabledFromAppDetail(APP, SkipType.UPDATE.key, true)
        assertTrue(settings.isAppEnabled(APP))
        assertTrue(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(settings.canUseBrandFallback(APP))
        assertEquals(setOf(APP), settings.brandAdaptOffSet())
    }

    @Test fun resetAppMasterRestoresGlobalDefaultWithoutChangingOtherChoices() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        settings.setTypeEnabled(APP, SkipType.FEATURE.key, true)
        settings.setGroupEnabled(APP, GROUP, false)
        settings.setAppEnabled(APP, false)
        val off = settings.disabledGroups(APP)
        val on = settings.enabledTypeKeys()
        settings.resetAppToDefault(APP)
        assertNull(settings.appEnabledOverride(APP))
        assertFalse(settings.isAppTouched(APP))
        assertTrue(settings.isAppEnabled(APP))
        assertEquals(off, settings.disabledGroups(APP))
        assertEquals(on, settings.enabledTypeKeys())
        assertTrue(settings.canUseMiniProgramFallback(APP))
        assertFalse(Settings(preferences(), SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { false })
            .canUseBrandFallback("com.tencent.mm"))
    }

    @Test fun customSplashLabelsPersistAcrossSettingsAndClearWithoutChangingFallbackSwitch() {
        val prefs = preferences()
        val ui = Settings(prefs, SELF)
        val service = Settings(prefs, SELF)
        assertTrue(ui.setCustomSplashLabels(listOf(" 跳过网易广告 ", "跳过网易广告", "Skip", "CLICK TO SKIP")))
        assertEquals(setOf("跳过网易广告", "skip", "click to skip"), service.customSplashLabels())
        assertFalse(ui.setCustomSplashLabels(listOf("换\n行")))
        assertEquals(3, service.customSplashLabels().size)
        assertTrue(ui.setCustomSplashLabels(listOf("立即进入", "跳过支付", "下载", "5s")))
        assertEquals(setOf("立即进入", "跳过支付", "下载", "5s"), Settings(prefs, SELF).customSplashLabels())
        assertTrue(ui.setCustomSplashLabels(listOf("略过", "No thanks", "X")))
        assertEquals(setOf("略过", "no thanks", "x"), service.customSplashLabels())
        assertFalse(ui.setCustomSplashLabels((1..31).map { "跳过第${it}号广告" }))
        assertTrue(ui.setCustomSplashLabels(emptyList()))
        assertTrue(service.customSplashLabels().isEmpty())
        assertTrue(service.fallbackEnabled)
    }

    @Test fun explicitGlobalSplashOffIsNotBypassedByDedicatedSplashOrFullAdType() {
        val settings = Settings(preferences(), SELF, hasGlobalSplash = { true })
        settings.setTypeEnabled(OTHER, SkipType.FULL_AD.key, true)
        settings.setGlobalSplashEnabledFromAppDetail(OTHER, false)
        assertFalse(settings.canUseBrandFallback(OTHER))
        assertTrue(settings.isTypeEnabled(OTHER, SkipType.SPLASH.key))
        assertTrue(settings.isTypeEnabled(OTHER, SkipType.FULL_AD.key))
        settings.setTypeEnabled(OTHER, SkipType.SPLASH.key, false)
        settings.setGlobalSplashEnabledFromAppDetail(OTHER, true)
        assertTrue(settings.canUseBrandFallback(OTHER))
        assertFalse(settings.isTypeEnabled(OTHER, SkipType.SPLASH.key))
        assertTrue(settings.isTypeEnabled(OTHER, SkipType.FULL_AD.key))
    }

    @Test fun savedCategoriesOpenAnUntouchedAppWithoutChangingItsMasterPreference() {
        val prefs = preferences()
        val ui = Settings(prefs, SELF, hasDedicatedSplash = { false })
        val service = Settings(prefs, SELF, hasDedicatedSplash = { false })
        assertFalse(service.isAppEnabled(APP))

        ui.setTypeEnabledBulk(setOf("$APP|feature", "$APP|update"), disabled = false)
        assertNull(service.appEnabledOverride(APP))
        assertTrue(service.isAppEnabled(APP))
        assertTrue(service.isTypeEnabled(APP, SkipType.FEATURE.key))
        assertFalse(service.isAppEnabled(OTHER))

        ui.setTypeEnabledFromAppDetail(APP, SkipType.FEATURE.key, false)
        assertTrue(service.isAppEnabled(APP))
        ui.setTypeEnabledFromAppDetail(APP, SkipType.UPDATE.key, false)
        assertFalse(service.isAppEnabled(APP))
        assertNull(service.appEnabledOverride(APP))
    }

    @Test fun explicitPauseWinsOverStoredTypesUntilUserTurnsOnAnAppCategory() {
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { false })
        settings.setAppEnabled(APP, false)
        settings.setTypeEnabledBulk(setOf("$APP|feature"), disabled = false)
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.canUseBrandFallback(APP))

        settings.setTypeEnabledFromAppDetail(APP, SkipType.FEATURE.key, true)
        assertNull(settings.appEnabledOverride(APP))
        assertTrue(settings.isTypeEnabled(APP, SkipType.FEATURE.key))
        settings.setTypeEnabledFromAppDetail(APP, SkipType.FEATURE.key, false)
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.canUseBrandFallback(APP))
    }

    @Test fun turningOffTheLastCategoryKeepsFallbackIndependentAndCanReopenDefaultSplash() {
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { it == APP })
        assertTrue(settings.isAppEnabled(APP))
        assertTrue(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        settings.setTypeEnabledFromAppDetail(APP, SkipType.SPLASH.key, false)
        assertFalse(settings.isAppEnabled(APP))
        assertNull(settings.appEnabledOverride(APP))

        settings.setAppEnabled(APP, true)
        settings.setTypeEnabledFromAppDetail(APP, SkipType.FEATURE.key, true)
        settings.setTypeEnabledFromAppDetail(APP, SkipType.FEATURE.key, false)
        assertFalse(settings.isAppEnabled(APP))
        assertNull(settings.appEnabledOverride(APP))
        settings.setTypeEnabledFromAppDetail(APP, SkipType.SPLASH.key, true)
        assertTrue(settings.isAppEnabled(APP))
        assertTrue(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
    }

    @Test fun appPausePreservesCategoryAndLegacyGroupChoices() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        settings.setTypeEnabled(APP, SkipType.UPDATE.key, true)
        settings.setTypeEnabled(APP, SkipType.SPLASH.key, false)
        settings.setGroupEnabled(APP, GROUP, false)
        val on = settings.enabledTypeKeys()
        val off = settings.disabledTypeKeys()

        settings.setAppEnabled(APP, false)
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(settings.isTypeEnabled(APP, ""))
        assertFalse(settings.isBrandAdapt(APP))
        assertEquals(on, settings.enabledTypeKeys())
        assertEquals(off, settings.disabledTypeKeys())
        assertEquals(setOf(GROUP), settings.disabledGroups(APP))

        settings.setAppEnabled(APP, true)
        assertTrue(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.REVIEW.key))
        assertTrue(settings.isBrandAdapt(APP))
        assertEquals(on, settings.enabledTypeKeys())
        assertEquals(off, settings.disabledTypeKeys())
        assertEquals(setOf(GROUP), prefs.getStringSet("disabled_groups_$APP", null))
        assertTrue(settings.disabledGroups(OTHER).isEmpty())
    }

    @Test fun batchPausePreservesCategoryChoicesAndPerAppDefaults() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        val quark = "com.quark.browser"
        settings.setTypeEnabled(APP, SkipType.FEATURE.key, true)
        settings.setTypeEnabled(APP, SkipType.SPLASH.key, false)
        settings.setGroupEnabled(APP, GROUP, false)
        val on = settings.enabledTypeKeys()
        val off = settings.disabledTypeKeys()
        val types = SkipType.entries.map { it.key }

        settings.setAllAppsAndTypes(listOf(APP, quark), types, false)
        assertFalse(settings.isTypeEnabled(APP, SkipType.FEATURE.key))
        assertFalse(settings.isTypeEnabled(quark, SkipType.LOCAL_AD.key))
        assertFalse(settings.isBrandAdapt(APP))
        assertTrue(settings.isBrandAdapt(OTHER))
        assertEquals(on, settings.enabledTypeKeys())
        assertEquals(off, settings.disabledTypeKeys())

        settings.setAllAppsAndTypes(listOf(APP, quark), types, true)
        assertTrue(settings.isTypeEnabled(APP, SkipType.FEATURE.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.PERMISSION.key))
        assertTrue(settings.isTypeEnabled(quark, SkipType.LOCAL_AD.key))
        assertEquals(on, settings.enabledTypeKeys())
        assertEquals(off, settings.disabledTypeKeys())
        assertEquals(setOf(GROUP), settings.disabledGroups(APP))
    }

    @Test fun reopeningRestoresOnlyThatAppsLegacyPausedTypesInOneCommit() {
        val prefs = preferences()
        prefs.edit()
            .putBoolean("app_$APP", false)
            .putStringSet("paused_types", mutableSetOf("$APP|update", "$APP|popup", "$OTHER|feature"))
            .putStringSet("disabled_types", mutableSetOf("$APP|splash"))
            .commit()
        val settings = Settings(prefs, SELF)
        assertFalse(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        val commits = prefs.commits
        val revision = settings.revision.intValue

        settings.setAppEnabled(APP, true)

        assertEquals(commits + 1, prefs.commits)
        assertEquals(revision + 1, settings.revision.intValue)
        assertTrue(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertTrue(settings.isTypeEnabled(APP, SkipType.FULL_AD.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertEquals(setOf("$OTHER|feature"), prefs.getStringSet("paused_types", null))
        assertTrue(settings.isAppTouched(APP))
    }

    @Test fun batchReopeningRestoresLegacyPausedTypesForEveryTargetOnly() {
        val prefs = preferences()
        prefs.edit()
            .putBoolean("app_$APP", false)
            .putBoolean("app_$OTHER", false)
            .putStringSet("paused_types", mutableSetOf("$APP|update", "$OTHER|feature", "untouched.app|review"))
            .commit()
        val settings = Settings(prefs, SELF)
        val commits = prefs.commits

        settings.setAllAppsAndTypes(listOf(APP, OTHER), listOf(SkipType.SPLASH.key), true)

        assertEquals(commits + 1, prefs.commits)
        assertTrue(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertTrue(settings.isTypeEnabled(OTHER, SkipType.FEATURE.key))
        assertEquals(setOf("untouched.app|review"), prefs.getStringSet("paused_types", null))
    }

    @Test fun brandRulesRemainGloballyDefaultOnWithoutPerAppAuthorization() {
        val prefs = preferences()
        prefs.edit()
            .putStringSet("brand_adapt_on", mutableSetOf())
            .putStringSet("brand_adapt_off_v2", mutableSetOf(APP))
            .commit()
        val settings = Settings(prefs, SELF)
        assertTrue(settings.isBrandAdapt(APP))
        assertTrue(settings.isBrandAdapt(OTHER))
        assertFalse(settings.isBrandAdapt(""))
        assertFalse(settings.isBrandAdapt(SELF))

        settings.setAppEnabled(APP, false)
        assertFalse(settings.isBrandAdapt(APP))
        assertTrue(settings.isBrandAdapt(OTHER))
        settings.setAppEnabled(APP, true)
        assertTrue(settings.isBrandAdapt(APP))
    }

    @Test fun globalCategoryEnableCannotBypassApplicationPause() {
        val settings = Settings(preferences(), SELF)
        settings.setTypeGlobal(SkipType.UPDATE.key, true)
        assertTrue(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        settings.setAppEnabled(APP, false)
        assertFalse(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        settings.setAppEnabled(APP, true)
        assertTrue(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
    }

    @Test fun emptyBatchDoesNotWriteOrBumpRevision() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        val commits = prefs.commits
        val revision = settings.revision.intValue
        settings.setAllAppsAndTypes(emptyList(), SkipType.entries.map { it.key }, true)
        assertEquals(commits, prefs.commits)
        assertEquals(revision, settings.revision.intValue)
    }

    @Test fun selfRemainsDisabledEvenWhenItsStoredGateIsEnabled() {
        val settings = Settings(preferences(), SELF)
        settings.setAppEnabled(SELF, true)
        assertFalse(settings.isAppEnabled(SELF))
        assertFalse(settings.isTypeEnabled(SELF, SkipType.SPLASH.key))
        assertFalse(settings.isBrandAdapt(SELF))
    }

    @Test fun explicitLocalOffWinsOverGlobalAndSubscribedDefaults() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF) { true }
        settings.setTypeGlobal(SkipType.UPDATE.key, true)
        assertTrue(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        settings.setTypeEnabled(APP, SkipType.UPDATE.key, false)
        assertEquals(false, settings.typeEnabledOverride(APP, SkipType.UPDATE.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertTrue(settings.isTypeEnabled(OTHER, SkipType.UPDATE.key))
        settings.setAppEnabled(APP, false)
        settings.setAppEnabled(APP, true)
        assertFalse(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertTrue("$APP|update" in settings.disabledTypeKeys())
        assertFalse("$APP|update" in settings.enabledTypeKeys())
    }

    @Test fun explicitChoicesSurviveSubscriptionDefaultFlipsAndReload() {
        val prefs = preferences()
        val defaults = mutableMapOf("update" to true, "feature" to false)
        val settings = Settings(prefs, SELF) { defaults[it] }
        settings.setTypeEnabled(APP, SkipType.UPDATE.key, true)
        settings.setTypeEnabled(APP, SkipType.FEATURE.key, false)
        assertTrue("$APP|update" in settings.enabledTypeKeys())
        assertTrue("$APP|feature" in settings.disabledTypeKeys())

        defaults["update"] = false
        defaults["feature"] = true
        val reloaded = Settings(prefs, SELF) { defaults[it] }
        assertTrue(reloaded.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(reloaded.isTypeEnabled(APP, SkipType.FEATURE.key))
        assertFalse(reloaded.isTypeEnabled(OTHER, SkipType.UPDATE.key))
        assertTrue(reloaded.isTypeEnabled(OTHER, SkipType.FEATURE.key))
        reloaded.setAppEnabled(APP, false)
        assertEquals(true, reloaded.typeEnabledOverride(APP, SkipType.UPDATE.key))
        assertEquals(false, reloaded.typeEnabledOverride(APP, SkipType.FEATURE.key))
        reloaded.setAppEnabled(APP, true)
        assertTrue(reloaded.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(reloaded.isTypeEnabled(APP, SkipType.FEATURE.key))
    }

    @Test fun defaultVersionMigrationKeepsExistingExplicitChoices() {
        val prefs = preferences()
        prefs.edit()
            .putInt("types_default_v", Settings.TYPE_DEFAULT_VERSION - 1)
            .putStringSet("enabled_types", mutableSetOf("$APP|feature"))
            .putStringSet("disabled_types", mutableSetOf("$APP|splash"))
            .commit()
        val settings = Settings(prefs, SELF) { null }
        assertTrue(settings.isTypeEnabled(APP, SkipType.FEATURE.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertEquals(Settings.TYPE_DEFAULT_VERSION, prefs.getInt("types_default_v", 0))
    }

    @Test fun explicitChangeWhilePausedOverridesLegacySavedChoice() {
        val prefs = preferences()
        prefs.edit()
            .putBoolean("app_$APP", false)
            .putStringSet("paused_types", mutableSetOf("$APP|popup", "$OTHER|update"))
            .commit()
        val settings = Settings(prefs, SELF) { null }
        settings.setTypeEnabled(APP, SkipType.FULL_AD.key, false)
        assertEquals(setOf("$OTHER|update"), prefs.getStringSet("paused_types", null))
        settings.setAppEnabled(APP, true)
        assertFalse(settings.isTypeEnabled(APP, SkipType.FULL_AD.key))
        assertEquals(false, settings.typeEnabledOverride(APP, SkipType.FULL_AD.key))
    }

    @Test fun ambiguousExistingDisableWinsOverLegacyPausedEnable() {
        val prefs = preferences()
        prefs.edit()
            .putBoolean("app_$APP", false)
            .putStringSet("paused_types", mutableSetOf("$APP|update"))
            .putStringSet("disabled_types", mutableSetOf("$APP|update", "$APP|splash"))
            .commit()
        val settings = Settings(prefs, SELF) { null }
        settings.setAppEnabled(APP, true)
        assertFalse(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertTrue(prefs.getStringSet("paused_types", null).orEmpty().isEmpty())
        assertFalse("$APP|update" in settings.enabledTypeKeys())
    }

    @Test fun groupDefaultsAndExplicitChoicesPersistPerAppAcrossPause() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF) { null }
        assertNull(settings.groupEnabledOverride(APP, GROUP))
        assertFalse(settings.isGroupEnabled(APP, GROUP, false))
        assertTrue(settings.isGroupEnabled(APP, GROUP, true))
        settings.setGroupEnabled(APP, GROUP, true)
        assertEquals(true, settings.groupEnabledOverride(APP, GROUP))
        assertTrue(settings.isGroupEnabled(APP, GROUP, false))
        assertEquals(setOf(GROUP), prefs.getStringSet("enabled_groups_$APP", null))
        assertTrue(settings.disabledGroups(APP).isEmpty())
        assertFalse(settings.isGroupEnabled(OTHER, GROUP, false))

        settings.setAppEnabled(APP, false)
        assertFalse(settings.isGroupEnabled(APP, GROUP, false))
        assertEquals(true, settings.groupEnabledOverride(APP, GROUP))
        assertEquals(setOf(GROUP), prefs.getStringSet("enabled_groups_$APP", null))
        settings.setAppEnabled(APP, true)
        assertTrue(Settings(prefs, SELF).isGroupEnabled(APP, GROUP, false))
        settings.setGroupEnabled(APP, GROUP, false)
        assertEquals(false, settings.groupEnabledOverride(APP, GROUP))
        assertFalse(settings.isGroupEnabled(APP, GROUP, true))
        assertEquals(setOf(GROUP), prefs.getStringSet("disabled_groups_$APP", null))
        assertTrue(prefs.getStringSet("enabled_groups_$APP", null).orEmpty().isEmpty())
    }

    @Test fun ruleGroupAdmissionRespectsAppAndCategoryBeforeGroupDefaults() {
        val settings = Settings(preferences(), SELF) { null }
        val type = SkipType.FEATURE.key
        val rule = com.sheepskip.app.engine.Rule(
            id = "gkd:$APP:1:0:0",
            source = com.sheepskip.app.engine.RuleSource.GKD,
            category = com.sheepskip.app.engine.RuleCategory.INAPP,
            pkg = APP,
            matchSelector = "[text=\"test\"]",
            skipType = type,
            groupName = GROUP,
            defaultEnabled = false,
        )
        assertFalse(settings.isRuleGroupEnabled(APP, rule))
        settings.setGroupEnabled(APP, GROUP, true)
        assertTrue(settings.isRuleGroupEnabled(APP, rule))
        settings.setTypeEnabled(APP, type, false)
        assertFalse(settings.isRuleGroupEnabled(APP, rule))
        settings.setTypeEnabled(APP, type, true)
        assertTrue(settings.isRuleGroupEnabled(APP, rule))
        settings.setGroupEnabled(APP, GROUP, false)
        assertFalse(settings.isRuleGroupEnabled(APP, rule))
        settings.setGroupEnabled(APP, GROUP, true)
        settings.setAppEnabled(APP, false)
        assertFalse(settings.isRuleGroupEnabled(APP, rule))
    }

    @Test fun legacyGroupDisableRemainsAnExplicitOverride() {
        val prefs = preferences()
        prefs.edit().putStringSet("disabled_groups_$APP", mutableSetOf(GROUP)).commit()
        val settings = Settings(prefs, SELF)
        assertEquals(false, settings.groupEnabledOverride(APP, GROUP))
        assertFalse(settings.isGroupEnabled(APP, GROUP, true))
        settings.setAppEnabled(APP, false)
        settings.setAppEnabled(APP, true)
        assertEquals(setOf(GROUP), settings.disabledGroups(APP))
        assertNull(settings.groupEnabledOverride(OTHER, GROUP))
        settings.setGroupEnabled(APP, GROUP, true)
        assertEquals(true, settings.groupEnabledOverride(APP, GROUP))
        assertTrue(settings.disabledGroups(APP).isEmpty())
    }

    @Test fun importedExplicitTypesRemainMutuallyExclusiveRegardlessOfDefaults() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF) { true }
        settings.setTypeEnabledBulk(setOf("$APP|splash", "$APP|feature"), disabled = false)
        assertEquals(true, settings.typeEnabledOverride(APP, SkipType.SPLASH.key))
        assertEquals(true, settings.typeEnabledOverride(APP, SkipType.FEATURE.key))
        settings.setTypeEnabledBulk(setOf("$APP|splash", "$APP|feature"), disabled = true)
        assertEquals(false, settings.typeEnabledOverride(APP, SkipType.SPLASH.key))
        assertEquals(false, settings.typeEnabledOverride(APP, SkipType.FEATURE.key))
        assertTrue(settings.enabledTypeKeys().isEmpty())
        assertEquals(setOf("$APP|splash", "$APP|feature"), settings.disabledTypeKeys())
    }

    @Test fun legacyTypeAliasesKeepExplicitChoicesAndOffWinsConflicts() {
        val prefs = preferences()
        prefs.edit()
            .putStringSet("enabled_types", mutableSetOf("$APP|gesture", "$APP|popup"))
            .putStringSet("disabled_types", mutableSetOf("$APP|full_ad", "$APP|countdown"))
            .commit()
        val settings = Settings(prefs, SELF) { null }
        assertEquals(true, settings.typeEnabledOverride(APP, SkipType.FEATURE.key))
        assertEquals(false, settings.typeEnabledOverride(APP, SkipType.FULL_AD.key))
        assertEquals(false, settings.typeEnabledOverride(APP, SkipType.SPLASH.key))
        assertTrue(settings.isTypeEnabled(APP, SkipType.FEATURE.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.FULL_AD.key))
        settings.setTypeEnabled(APP, SkipType.FULL_AD.key, true)
        assertEquals(true, settings.typeEnabledOverride(APP, "popup"))
        assertFalse("$APP|full_ad" in settings.disabledTypeKeys())
    }

    @Test fun resettingTypesClearsPausedChoicesWithoutChangingAppOrGroups() {
        val prefs = preferences()
        prefs.edit()
            .putBoolean("app_$APP", false)
            .putStringSet("enabled_types", mutableSetOf("$APP|feature"))
            .putStringSet("disabled_types", mutableSetOf("$APP|splash"))
            .putStringSet("paused_types", mutableSetOf("$APP|update"))
            .putStringSet("disabled_groups_$APP", mutableSetOf(GROUP))
            .commit()
        val settings = Settings(prefs, SELF) { null }
        val commits = prefs.commits
        val revision = settings.revision.intValue

        settings.resetTypesToDefault()

        assertEquals(commits + 1, prefs.commits)
        assertEquals(revision + 1, settings.revision.intValue)
        assertTrue(settings.enabledTypeKeys().isEmpty())
        assertTrue(settings.disabledTypeKeys().isEmpty())
        assertFalse(prefs.contains("paused_types"))
        assertFalse(settings.isAppEnabled(APP))
        assertEquals(setOf(GROUP), settings.disabledGroups(APP))
        settings.setAppEnabled(APP, true)
        assertTrue(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.FEATURE.key))
    }

    @Test fun resettingOnlyEnabledTypesAlsoClearsPausedChoicesAndKeepsDisables() {
        val prefs = preferences()
        prefs.edit()
            .putStringSet("enabled_types", mutableSetOf("$APP|feature"))
            .putStringSet("disabled_types", mutableSetOf("$APP|splash"))
            .putStringSet("paused_types", mutableSetOf("$APP|update"))
            .commit()
        val settings = Settings(prefs, SELF) { null }
        val revision = settings.revision.intValue

        settings.resetTypesToDefault(bumpRevision = false, clearDisabled = false)

        assertEquals(revision, settings.revision.intValue)
        val reloaded = Settings(prefs, SELF) { null }
        assertTrue(reloaded.enabledTypeKeys().isEmpty())
        assertEquals(setOf("$APP|splash"), reloaded.disabledTypeKeys())
        assertFalse(prefs.contains("paused_types"))
        reloaded.setAppEnabled(APP, true)
        assertFalse(reloaded.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertFalse(reloaded.isTypeEnabled(APP, SkipType.UPDATE.key))
    }

    @Test fun explicitGroupOffWinsConflictingStoredOnUntilUserEnablesIt() {
        val prefs = preferences()
        prefs.edit()
            .putStringSet("enabled_groups_$APP", mutableSetOf(GROUP))
            .putStringSet("disabled_groups_$APP", mutableSetOf(GROUP))
            .commit()
        val settings = Settings(prefs, SELF) { null }
        assertEquals(false, settings.groupEnabledOverride(APP, GROUP))
        assertFalse(settings.isGroupEnabled(APP, GROUP, true))
        settings.setAppEnabled(APP, false)
        settings.setAppEnabled(APP, true)
        assertEquals(false, settings.groupEnabledOverride(APP, GROUP))
        settings.setGroupEnabled(APP, GROUP, true)
        assertTrue(settings.isGroupEnabled(APP, GROUP, false))
        assertTrue(settings.disabledGroups(APP).isEmpty())
        assertEquals(setOf(GROUP), prefs.getStringSet("enabled_groups_$APP", null))
        settings.setGroupEnabled(APP, GROUP, false)
        assertFalse(settings.isGroupEnabled(APP, GROUP, true))
        assertTrue(prefs.getStringSet("enabled_groups_$APP", null).orEmpty().isEmpty())
    }

    @Test fun oldDedicatedSplashDisableDoesNotDisableGlobalSplashOrRewriteStoredChoices() {
        val prefs = preferences()
        prefs.edit().putStringSet("disabled_types", mutableSetOf("$APP|splash"))
            .putBoolean("app_$OTHER", false).commit()
        val commits = prefs.commits
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { true }, hasGlobalSplash = { true })
        assertTrue(settings.isGlobalSplashEnabled(APP))
        assertTrue(settings.isAppEnabled(APP))
        assertFalse(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertFalse(settings.isGlobalSplashEnabled(OTHER))
        assertEquals(setOf("$APP|splash"), settings.disabledTypeKeys())
        assertTrue(settings.enabledTypeKeys().isEmpty())
        assertEquals(commits, prefs.commits)
    }

    @Test fun globalSplashChoiceSurvivesPauseAndReloadWithoutEnablingOtherCategories() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        settings.setGlobalSplashEnabledFromAppDetail(APP, true)
        val on = settings.enabledTypeKeys()
        assertEquals(setOf("$APP|${Settings.GLOBAL_SPLASH_TYPE}"), on)
        settings.setAppEnabled(APP, false)
        assertFalse(settings.isGlobalSplashEnabled(APP))
        assertEquals(true, settings.typeEnabledOverride(APP, Settings.GLOBAL_SPLASH_TYPE))
        assertEquals(on, settings.enabledTypeKeys())
        val reloaded = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        assertFalse(reloaded.isGlobalSplashEnabled(APP))
        reloaded.setAppEnabled(APP, true)
        assertTrue(reloaded.isGlobalSplashEnabled(APP))
        assertFalse(reloaded.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(reloaded.isTypeEnabled(APP, SkipType.PERMISSION.key))
        reloaded.setGlobalSplashEnabledFromAppDetail(APP, false)
        assertFalse(settings.isGlobalSplashEnabled(APP))
        assertFalse(settings.isAppEnabled(APP))
        assertEquals(false, Settings(prefs, SELF, hasGlobalSplash = { true })
            .typeEnabledOverride(APP, Settings.GLOBAL_SPLASH_TYPE))
    }

    @Test fun enablingAnotherCategoryResumesGlobalSplashWithoutPermanentlyChangingItsChoice() {
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        settings.setAppEnabled(APP, false)
        assertFalse(settings.isGlobalSplashEnabled(APP))
        assertNull(settings.typeEnabledOverride(APP, Settings.GLOBAL_SPLASH_TYPE))
        settings.setTypeEnabledFromAppDetail(APP, SkipType.FEATURE.key, true)
        assertTrue(settings.isGlobalSplashEnabled(APP))
        assertTrue(settings.isTypeEnabled(APP, SkipType.FEATURE.key))
        assertNull(settings.typeEnabledOverride(APP, Settings.GLOBAL_SPLASH_TYPE))
        assertFalse(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.PERMISSION.key))
    }

    @Test fun explicitlyEnablingGlobalSplashResumesOnlyItsAppAndClearsOnlyItsLegacyExclusions() {
        val prefs = preferences()
        prefs.edit().putBoolean("app_$APP", false)
            .putBoolean("app_$OTHER", false)
            .putStringSet("disabled_types", mutableSetOf("$APP|splash", "$APP|global_splash"))
            .putStringSet("text_fallback_excluded", mutableSetOf(APP, OTHER))
            .putStringSet("brand_adapt_off_v2", mutableSetOf(APP, OTHER))
            .putStringSet("disabled_groups_$APP", mutableSetOf(GROUP))
            .commit()
        val ui = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        val service = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        assertFalse(service.isGlobalSplashEnabled(APP))
        val revision = service.revision.intValue
        val commits = prefs.commits
        ui.setGlobalSplashEnabledFromAppDetail(APP, true)
        assertEquals(commits + 1, prefs.commits)
        assertEquals(revision + 1, service.revision.intValue)
        assertNull(service.appEnabledOverride(APP))
        assertTrue(service.isAppEnabled(APP))
        assertTrue(service.isGlobalSplashEnabled(APP))
        assertFalse(service.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertFalse(service.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(service.isTypeEnabled(APP, SkipType.PERMISSION.key))
        assertEquals(setOf(OTHER), service.textFallbackExcluded())
        assertEquals(setOf(OTHER), service.brandAdaptOffSet())
        assertEquals(setOf(GROUP), service.disabledGroups(APP))
        assertEquals(false, service.appEnabledOverride(OTHER))
        assertFalse(service.isGlobalSplashEnabled(OTHER))
    }

    @Test fun explicitGlobalSplashOnCannotExpandNativeScopeOrEnableDisabledGroupsOrMaster() {
        val prefs = preferences()
        val group = "开屏广告-全局"
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { pkg ->
            pkg == APP && group !in prefs.getStringSet("disabled_groups_$pkg", mutableSetOf<String>()).orEmpty()
        })
        settings.setGlobalSplashEnabledFromAppDetail(OTHER, true)
        assertFalse(settings.isGlobalSplashEnabled(OTHER))
        assertFalse(settings.isAppEnabled(OTHER))
        settings.setGroupEnabled(APP, group, false)
        settings.setGlobalSplashEnabledFromAppDetail(APP, true)
        assertFalse(settings.isGlobalSplashEnabled(APP))
        assertEquals(setOf(group), settings.disabledGroups(APP))
        settings.setGroupEnabled(APP, group, true)
        settings.fallbackEnabled = false
        settings.setGlobalSplashEnabledFromAppDetail(APP, true)
        assertFalse(settings.isGlobalSplashEnabled(APP))
        assertFalse(settings.isAppEnabled(APP))
        settings.fallbackEnabled = true
        assertTrue(settings.isGlobalSplashEnabled(APP))
    }

    @Test fun importedGlobalSplashChoiceDoesNotResumePausedAppOrClearLegacyExclusions() {
        val prefs = preferences()
        prefs.edit().putBoolean("app_$APP", false)
            .putStringSet("text_fallback_excluded", mutableSetOf(APP))
            .putStringSet("brand_adapt_off_v2", mutableSetOf(APP)).commit()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        settings.setTypeEnabledBulk(setOf("$APP|global_splash"), disabled = false)
        assertEquals(true, settings.typeEnabledOverride(APP, Settings.GLOBAL_SPLASH_TYPE))
        assertFalse(settings.isGlobalSplashEnabled(APP))
        assertEquals(false, settings.appEnabledOverride(APP))
        assertEquals(setOf(APP), settings.textFallbackExcluded())
        assertEquals(setOf(APP), settings.brandAdaptOffSet())
    }

    @Test fun defaultSystemWhitelistIsDerivedReadOnlyAndCanBeRemovedAcrossSettingsAndReload() {
        val prefs = preferences()
        val commits = prefs.commits
        val ui = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true },
            defaultSystemWhitelisted = { it == APP })
        val service = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true },
            defaultSystemWhitelisted = { it == APP })
        assertTrue(service.isWhitelisted(APP))
        assertFalse(service.isWhitelisted(OTHER))
        assertFalse(service.isAppEnabled(APP))
        assertFalse(service.isGlobalSplashEnabled(APP))
        assertFalse(prefs.contains("whitelist_pkgs"))
        assertFalse(prefs.contains("system_whitelist_excluded"))
        assertEquals(commits, prefs.commits)
        val revision = service.revision.intValue
        ui.setWhitelisted(APP, false)
        assertEquals(revision + 1, service.revision.intValue)
        assertFalse(service.isWhitelisted(APP))
        assertTrue(service.isAppEnabled(APP))
        assertTrue(service.isGlobalSplashEnabled(APP))
        assertEquals(setOf(APP), prefs.getStringSet("system_whitelist_excluded", null))
        val reloaded = Settings(prefs, SELF, defaultSystemWhitelisted = { it == APP })
        assertFalse(reloaded.isWhitelisted(APP))
        ui.setWhitelisted(APP, true)
        assertTrue(service.isWhitelisted(APP))
        assertFalse(service.isAppEnabled(APP))
        assertTrue(prefs.getStringSet("system_whitelist_excluded", null).orEmpty().isEmpty())
    }

    @Test fun manualWhitelistWinsStoredSystemExclusionAndIsNeverAutomaticallyRemoved() {
        val prefs = preferences()
        val camera = "com.oplus.camera"
        val wechat = "com.tencent.mm"
        prefs.edit().putStringSet("whitelist_pkgs", mutableSetOf(APP, camera, wechat))
            .putStringSet("system_whitelist_excluded", mutableSetOf(APP))
            .putBoolean("app_$APP", true).commit()
        val commits = prefs.commits
        val settings = Settings(prefs, SELF, hasGlobalSplash = { true }, defaultSystemWhitelisted = { false })
        assertTrue(settings.isWhitelisted(APP))
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertFalse(settings.isGlobalSplashEnabled(APP))
        assertTrue(settings.isWhitelisted(camera))
        assertTrue(settings.isWhitelisted(wechat))
        settings.setGlobalSplashEnabledFromAppDetail(APP, true)
        assertTrue(settings.isWhitelisted(APP))
        assertFalse(settings.isGlobalSplashEnabled(APP))
        assertEquals(setOf(APP, camera, wechat), settings.whitelist())
        assertEquals(commits + 1, prefs.commits)
        settings.setWhitelisted(APP, false)
        assertFalse(settings.isWhitelisted(APP))
        assertTrue(settings.isAppEnabled(APP))
        assertEquals(setOf(camera, wechat), settings.whitelist())
    }

    @Test fun batchAppToggleInvalidatesWarmServiceCachesWithoutChangingGroupOrTypeChoices() {
        val prefs = preferences()
        val ui = Settings(prefs, SELF)
        val service = Settings(prefs, SELF)
        ui.setTypeEnabled(APP, SkipType.UPDATE.key, true)
        ui.setGroupEnabled(APP, GROUP, false)
        assertTrue(service.isAppEnabled(APP))
        assertTrue(service.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(service.isWhitelisted(APP))
        val types = service.enabledTypeKeys()
        val groups = service.disabledGroups(APP)
        val before = service.revision.intValue
        ui.setAllAppsAndTypes(listOf(APP, OTHER), SkipType.entries.map { it.key }, false)
        assertTrue(service.revision.intValue > before)
        assertFalse(service.isAppEnabled(APP))
        assertFalse(service.isTypeEnabled(APP, SkipType.UPDATE.key))
        val pausedRevision = service.revision.intValue
        ui.setAllAppsAndTypes(listOf(APP, OTHER), SkipType.entries.map { it.key }, true)
        assertTrue(service.revision.intValue > pausedRevision)
        assertTrue(service.isAppEnabled(APP))
        assertTrue(service.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertEquals(types, service.enabledTypeKeys())
        assertEquals(groups, service.disabledGroups(APP))
        assertFalse(service.isGroupEnabled(APP, GROUP))
    }

    @Test fun originalImagePersistedGroupChoicesWorkInFreshNativeCatalogWithoutRetoggling() {
        val pkg = "com.tencent.mm"
        val group = "功能类-自动查看原图"
        val prefs = preferences()
        // Seed persisted preferences directly, as after an APK replacement; no UI setters.
        prefs.edit().putBoolean("app_$pkg", true)
            .putStringSet("enabled_types", mutableSetOf("$pkg|feature"))
            .putStringSet("enabled_groups_$pkg", mutableSetOf(group))
            .putStringSet("disabled_groups_$pkg", mutableSetOf("功能类-自动[选中]发送原图")).commit()
        val before = prefs.all
        val settings = Settings(prefs, SELF)
        val loaded = com.sheepskip.app.engine.GkdNativeLoader.load(java.io.File("src/main/assets/rules_features.json5").readText())
        val catalog = com.sheepskip.app.engine.GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            li.gkd.app.rule.RuleRuntime(now = { 10000L }), { null }, { app, rule -> settings.isRuleGroupEnabled(app, rule) })
        val snapshot = li.gkd.app.matching.ForegroundRuleSnapshot(li.gkd.app.rule.TopActivity(pkg,
            "$pkg.ui.chatting.gallery.ImageGalleryUI"), false, catalog.summary(pkg))
        assertEquals(2, snapshot.currentRules.size)
        assertTrue(snapshot.currentRules.all { catalog.identities[it]?.groupName == group })
        assertTrue(snapshot.currentRules.all { it.status == li.gkd.app.rule.RuleStatus.Ready })
        assertEquals(before, prefs.all)
    }

    @Test fun rulesBecomingReadyRecomputesDefaultAppEligibilityWithoutTogglingPreferences() {
        var ready = false
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { ready }, hasGlobalSplash = { false })
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.isWhitelisted(APP))
        settings.enabledTypeKeys(); settings.disabledTypeKeys()
        val revision = settings.revision.intValue
        ready = true
        assertEquals(revision, settings.revision.intValue)
        assertTrue(settings.isAppEnabled(APP))
        assertTrue(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertNull(settings.appEnabledOverride(APP))
    }

    @Test fun requestedGlobalSplashDefaultsKeepDedicatedRulesAndAllowManualOverride() {
        val packages = listOf("com.tencent.wework", "com.alibaba.android.rimet", "com.ss.android.lark",
            "com.ss.android.auto", "io.github.hexue3.oupao", "com.lianjia.beike", "com.wzwh.bzpaipan",
            "com.taobao.idlefish", "com.mymoney", "hk.alipay.wallet", "com.lab.tag",
            "com.fenbi.megrez.parent", "com.ss.android.ugc.aweme.lite", "com.ss.android.ugc.aweme",
            "com.ss.android.ugc.aweme.mobile", "com.unionpay", "li.songe.gkdx", "custom.GKD.variant")
        for (pkg in packages) {
            val prefs = preferences()
            val settings = Settings(prefs, SELF, hasDedicatedSplash = { true }, hasGlobalSplash = { true })
            assertTrue(pkg, settings.isTypeDefaultDisabled(pkg, Settings.GLOBAL_SPLASH_TYPE))
            assertFalse(pkg, settings.isGlobalSplashEnabled(pkg))
            assertTrue(pkg, settings.isAppEnabled(pkg))
            assertTrue(pkg, settings.isTypeEnabled(pkg, SkipType.SPLASH.key))
            settings.setGlobalSplashEnabledFromAppDetail(pkg, true)
            assertTrue(pkg, settings.isGlobalSplashEnabled(pkg))
            assertFalse(pkg, settings.isTypeDefaultDisabled(pkg, Settings.GLOBAL_SPLASH_TYPE))
            assertTrue(pkg, Settings(prefs, SELF, hasDedicatedSplash = { true }, hasGlobalSplash = { true })
                .isGlobalSplashEnabled(pkg))
            settings.setGlobalSplashEnabledFromAppDetail(pkg, false)
            assertFalse(pkg, settings.isGlobalSplashEnabled(pkg))
        }
    }

    @Test fun gkdGlobalDefaultDoesNotLeaveAnEmptyAppEnabledOrChangeExistingExplicitChoice() {
        val prefs = preferences()
        val pkg = "org.example.gkd.plus"
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        assertFalse(settings.isAppEnabled(pkg))
        assertFalse(settings.isGlobalSplashEnabled(pkg))
        settings.setAppEnabled(pkg, true)
        assertFalse(settings.isGlobalSplashEnabled(pkg))
        settings.setGlobalSplashEnabledFromAppDetail(pkg, true)
        assertTrue(settings.isGlobalSplashEnabled(pkg))
        assertTrue(Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
            .isGlobalSplashEnabled(pkg))
        assertTrue(settings.isGlobalSplashEnabled("org.example.ordinary"))
    }

    private fun preferences(): MemoryPreferences = MemoryPreferences().apply {
        val editor = edit()
        listOf(
            "run_log_default_off_v1", "groups_scoped_v1", "brand_adapt_v5",
            "brand_adapt_on_v1", "brand_adapt_v2", "brand_adapt_v3",
            "big_category_off_v1", "groups_reset_v2", "brand_adapt_rev3",
            "brand_pos_enable_rev1", "fallback_on_rev1", "self_whitelisted_v1",
            "whitelist_no_wechat_v1", "whitelist_no_camera_v1"
        ).forEach { editor.putBoolean(it, true) }
        (5..13).forEach { editor.putBoolean("brand_pos_rev$it", true) }
        editor.putInt("types_default_v", Settings.TYPE_DEFAULT_VERSION).commit()
    }

    private class MemoryPreferences : SharedPreferences {
        private val values = mutableMapOf<String?, Any>()
        var commits = 0
            private set

        override fun getAll(): MutableMap<String?, *> = HashMap(values)
        override fun getString(key: String?, defValue: String?): String? = values[key] as String? ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as Set<String>?)?.toMutableSet() ?: defValues?.toMutableSet()
        override fun getInt(key: String?, defValue: Int): Int = values[key] as Int? ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as Long? ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as Float? ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as Boolean? ?: defValue
        override fun contains(key: String?): Boolean = key in values
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = mutableMapOf<String?, Any?>()
            private var cleared = false
            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { updates[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { updates[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { updates[key] = value }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { updates[key] = value }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { updates[key] = value }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { updates[key] = value }
            override fun remove(key: String?): SharedPreferences.Editor = apply { updates[key] = null }
            override fun clear(): SharedPreferences.Editor = apply { cleared = true }
            override fun commit(): Boolean {
                if (cleared) values.clear()
                updates.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
                commits++
                return true
            }
            override fun apply() { commit() }
        }
    }

    companion object {
        private const val APP = "test.settings.app"
        private const val OTHER = "other.settings.app"
        private const val SELF = "com.sheepskip.app"
        private const val GROUP = "更新提示-以后再说"
    }
}
