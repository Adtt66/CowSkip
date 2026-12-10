package com.sheepskip.app.engine

import com.sheepskip.app.engine.GlobalSplashPolicy.Evidence
import org.junit.Assert.*
import org.junit.Test

class GlobalSplashPolicyTest {
    private val screen = GlobalSplashPolicy.Box(0, 0, 1080, 2400)
    private fun broadRules(): List<Rule> = GkdNativeLoader.load(
        java.io.File("src/main/assets/gkd.json5").readText()).global.filter(GlobalSplashPolicy::guardsBroadTarget)

    @Test fun broadCornerGeometryUsesStrictPixelAndPositionBoundaries() {
        fun allowed(box: GlobalSplashPolicy.Box) = GlobalSplashPolicy.broadGeometryRejection(1080, 2400, box) == null
        assertTrue(allowed(GlobalSplashPolicy.Box(920, 70, 1040, 130)))
        assertTrue(allowed(GlobalSplashPolicy.Box(30, 2100, 160, 2180)))
        assertTrue(allowed(GlobalSplashPolicy.Box(10, 10, 549, 334))) // width539, height324
        assertFalse(allowed(GlobalSplashPolicy.Box(10, 10, 550, 334))) // width540
        assertFalse(allowed(GlobalSplashPolicy.Box(10, 10, 100, 335))) // height325
        assertFalse(allowed(GlobalSplashPolicy.Box(10, 10, 29, 29)))
        assertTrue(allowed(GlobalSplashPolicy.Box(10, 10, 30, 29)))
        for (cx in listOf(432, 540, 648)) {
            assertFalse(allowed(GlobalSplashPolicy.Box(cx - 40, 100, cx + 40, 160)))
        }
        assertTrue(allowed(GlobalSplashPolicy.Box(391, 100, 471, 160))) // cx431
        assertTrue(allowed(GlobalSplashPolicy.Box(609, 100, 689, 160))) // cx649
        for (cy in listOf(720, 900, 1200)) {
            assertFalse(allowed(GlobalSplashPolicy.Box(900, cy - 30, 1000, cy + 30)))
        }
        assertTrue(allowed(GlobalSplashPolicy.Box(900, 689, 1000, 749))) // cy719
        assertTrue(allowed(GlobalSplashPolicy.Box(900, 1171, 1000, 1231))) // cy1201
        assertFalse(allowed(GlobalSplashPolicy.Box(-1, 50, 99, 100)))
        assertFalse(allowed(GlobalSplashPolicy.Box(1000, 50, 1100, 100)))
        assertFalse(allowed(GlobalSplashPolicy.Box(0, 0, 0, 0)))
        assertNotNull(GlobalSplashPolicy.broadGeometryRejection(0, 2400, screen))
        assertNotNull(GlobalSplashPolicy.broadGeometryRejection(1080, 0, screen))
        assertNotNull(GlobalSplashPolicy.broadGeometryRejection(1080, 2400, null))
    }

    @Test fun builtinOnlyBroadBranchesAreGuardedAcrossReloadAndCustomLabels() {
        val loaded = GkdNativeLoader.load(java.io.File("src/main/assets/gkd.json5").readText())
        val broad = loaded.global.filter(GlobalSplashPolicy::guardsBroadTarget)
        assertEquals(setOf("gkd:global:0:0:0", "gkd:global:0:0:2"), broad.map { it.id }.toSet())
        assertTrue(loaded.byApp.values.flatten().none(GlobalSplashPolicy::guardsBroadTarget))
        assertFalse(GlobalSplashPolicy.guardsBroadTarget(broad.first().copy(nativeSubscriptionId = 123L).apply { isGlobal = true }))
        assertFalse(GlobalSplashPolicy.guardsBroadTarget(broad.first().copy(groupKey = 1).apply { isGlobal = true }))
        assertFalse(GlobalSplashPolicy.guardsBroadTarget(broad.first().copy(key = 1).apply { isGlobal = true }))
        assertFalse(GlobalSplashPolicy.guardsBroadTarget(broad.first().copy().apply { isGlobal = false }))
        val exact = loaded.global.first { it.isUnifiedGlobalSplash && !GlobalSplashPolicy.guardsBroadTarget(it) }
        assertNull(GlobalSplashPolicy.broadTargetRejection(exact, 1080, 2400, screen,
            "跳过休息", null, null))
        val bytes = java.io.ByteArrayOutputStream()
        val write = RuleCache::class.java.getDeclaredMethod("writeRuleList", java.io.DataOutputStream::class.java, List::class.java)
            .apply { isAccessible = true }
        val read = RuleCache::class.java.getDeclaredMethod("readRuleList", java.io.DataInputStream::class.java)
            .apply { isAccessible = true }
        java.io.DataOutputStream(bytes).use { write.invoke(RuleCache, it, broad) }
        @Suppress("UNCHECKED_CAST")
        val restored = java.io.DataInputStream(java.io.ByteArrayInputStream(bytes.toByteArray())).use {
            read.invoke(RuleCache, it) as List<Rule>
        }
        assertTrue(restored.all(GlobalSplashPolicy::guardsBroadTarget))
        assertTrue(GlobalSplashPolicy.guardsBroadTarget(broad.first().copy(
            id = "${broad.first().id}:label:0", matchSelector = "[text=\"跳过网易广告\"]").apply { isGlobal = true }))
    }

    @Test fun businessLabelsCannotBypassTheGuardThroughDescriptionOrSkipId() {
        val corner = GlobalSplashPolicy.Box(920, 70, 1040, 130)
        for (rule in broadRules()) {
            for (copy in listOf("跳过休息", "跳过复习", "跳過複習", "跳转", "发送", "跳过片头", "Skip intro")) {
                assertEquals(copy, "business_copy", GlobalSplashPolicy.broadTargetRejection(
                    rule, 1080, 2400, corner, copy, null, "pkg:id/skip_button"))
                assertEquals(copy, "business_copy", GlobalSplashPolicy.broadTargetRejection(
                    rule, 1080, 2400, corner, "跳过", copy, "pkg:id/tt_splash_skip_btn"))
            }
            for (copy in listOf("跳过", "3 | 跳过", "Skip", "跳过广告")) {
                assertNull(GlobalSplashPolicy.broadTargetRejection(rule, 1080, 2400, corner, copy, null, null))
            }
            assertEquals("horizontal_center", GlobalSplashPolicy.broadTargetRejection(rule, 1080, 2400,
                GlobalSplashPolicy.Box(491, 1300, 589, 1362), "跳过", null, "pkg:id/skip_button"))
            assertNull(GlobalSplashPolicy.broadTargetRejection(rule, 1080, 2400,
                GlobalSplashPolicy.Box(491, 1300, 589, 1362), "跳过", null, "pkg:id/tt_splash_skip_btn"))
            assertNotNull(GlobalSplashPolicy.broadTargetRejection(rule, 1080, 2400,
                GlobalSplashPolicy.Box(491, 1300, 589, 1362), "跳过", null, "pkg:id/not_tt_splash_skip_btn"))
        }
    }

    @Test fun guardRunsBeforeSchedulingAndAgainOnDelayedActionDispatch() {
        val engine = java.io.File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        val execute = engine.substringAfter("private fun execute(").substringBefore("private fun ")
        val action = engine.substringAfter("private fun doAction(").substringBefore("private fun ")
        assertTrue(execute.contains("broadGlobalTargetBlocked(rule, target)"))
        assertTrue(action.contains("broadGlobalTargetBlocked(rule, target)"))
        assertTrue(execute.indexOf("broadGlobalTargetBlocked") < execute.indexOf("delayedActionStatus"))
        assertTrue(action.indexOf("broadGlobalTargetBlocked") < action.indexOf("actionWindowReady"))
    }

    @Test fun exactShortLabelsAndDescriptionsWorkWithoutAResourceId() {
        for (text in listOf("跳过", "跳过广告", "跳过 3", "3 秒 跳过", "3s 跳過", "Skip", "Skip 2s", "关闭广告")) {
            assertEquals(text, Evidence.TEXT, GlobalSplashPolicy.evidence(text, null, null))
        }
        assertEquals(Evidence.TEXT, GlobalSplashPolicy.evidence(null, "Skip", null))
    }

    @Test fun brandCountdownAllowsEitherSideAndSeparatorsButNotOtherCopy() {
        for (text in listOf("跳过 | 2", "2 ｜ 跳过", "跳過｜3秒", "3s | Skip", "Skip | 3s", "跳过广告 2秒")) {
            assertEquals(text, Evidence.TEXT, GlobalSplashPolicy.evidence(text, null, null))
        }
        for (text in listOf("跳过 |", "| 跳过", "跳过 | 2 个步骤", "2 | 跳过片头", "如何跳过广告")) {
            assertNull(text, GlobalSplashPolicy.evidence(text, null, null))
        }
        assertNull(GlobalSplashPolicy.evidence("跳过 | 2", "查看广告详情", null))
    }

    @Test fun xunleiNodeOnlyPolicyIsLimitedToItsSplashCategory() {
        val pkg = "com.xunlei.downloadprovider"
        assertFalse(XunleiSplashClick.applies(pkg, RuleCategory.SPLASH))
        assertFalse(XunleiSplashClick.applies(pkg, RuleCategory.POPUP))
        assertFalse(XunleiSplashClick.applies(pkg, RuleCategory.INAPP))
        assertFalse(XunleiSplashClick.applies("com.baidu.netdisk", RuleCategory.SPLASH))
        assertFalse(XunleiSplashClick.applies("com.douban.frodo", RuleCategory.SPLASH))
        assertEquals(setOf(ActionKind.CLICK, ActionKind.CLICK_NODE),
            ActionKind.entries.filter(XunleiSplashClick::allowsAction).toSet())
    }

    @Test fun xunleiCountdownCapsuleRequiresExactDismissalCopy() {
        for (text in listOf("5 | 跳过", "1｜跳過", " 跳过 2 ", "跳过", "Skip")) {
            assertTrue(text, XunleiSplashClick.hasSkipLabel(text, null))
        }
        assertTrue(XunleiSplashClick.hasSkipLabel("5", "跳过"))
        assertTrue(XunleiSplashClick.hasSkipLabel(null, "3 | 跳过"))
        for (text in listOf("5", "| 跳过", "5 | 跳过设置", "5 | 跳过并打开", "跳过 3 个步骤", "跳过片头", "立即查看")) {
            assertFalse(text, XunleiSplashClick.hasSkipLabel(text, null))
        }
        assertFalse(XunleiSplashClick.hasSkipLabel(null, null))
        assertFalse(XunleiSplashClick.hasSkipLabel("5 | 跳过", "查看广告详情"))
        assertFalse(XunleiSplashClick.hasSkipLabel("打开通义", "跳过"))
    }

    @Test fun netdiskIndexRequiresVerifiedMainPageAndFullIdWithDismissalCopy() {
        val pkg = NetdiskSplashTarget.PACKAGE
        assertTrue(NetdiskSplashTarget.isMainPage(pkg, "$pkg.ui.MainActivity"))
        assertTrue(NetdiskSplashTarget.isMainPage(pkg, "$pkg.ui.DefaultMainActivity"))
        assertFalse(NetdiskSplashTarget.isMainPage(pkg, null))
        assertFalse(NetdiskSplashTarget.isMainPage(pkg, "$pkg.ui.SearchActivity"))
        assertFalse(NetdiskSplashTarget.isMainPage("other.app", "$pkg.ui.MainActivity"))
        val id = NetdiskSplashTarget.VIEW_ID
        assertTrue(NetdiskSplashTarget.matchesLabel(id, "跳过 2", null))
        assertTrue(NetdiskSplashTarget.matchesLabel(id, null, "跳过广告"))
        assertFalse(NetdiskSplashTarget.matchesLabel("other.app:id/vilon_close_text", "跳过 2", null))
        assertFalse(NetdiskSplashTarget.matchesLabel("vilon_close_text", "跳过 2", null))
        assertFalse(NetdiskSplashTarget.matchesLabel(id, "2", null))
        assertFalse(NetdiskSplashTarget.matchesLabel(id, "跳过 2", "查看广告详情"))
        assertFalse(NetdiskSplashTarget.matchesLabel(id, "跳过新手引导", null))
    }

    @Test fun netdiskIndexedLeafMustReachTheSameSafeAdScopeWithinTheBound() {
        val chain = mapOf(1 to 2, 2 to 3, 3 to 4)
        assertTrue(NetdiskSplashTarget.belongsToScope(1, 4, chain::get) { true })
        assertFalse(NetdiskSplashTarget.belongsToScope(1, 4, chain::get) { it != 3 })
        assertFalse(NetdiskSplashTarget.belongsToScope(1, 0, chain::get) { true })
        assertFalse(NetdiskSplashTarget.belongsToScope(1, 4, { it }) { true })
        assertTrue(NetdiskSplashTarget.belongsToScope(1, 17, { it + 1 }) { true })
        assertFalse(NetdiskSplashTarget.belongsToScope(1, 18, { it + 1 }) { true })
    }

    @Test fun idsAreExactAndPortableAcrossPackagesButCannotOverrideConflictingCopy() {
        assertEquals(Evidence.VIEW_ID, GlobalSplashPolicy.evidence(null, null, "example.unknown:id/tt_splash_skip_btn"))
        assertEquals(Evidence.VIEW_ID, GlobalSplashPolicy.evidence("5s", null, "another.app:id/splash_skip_btn"))
        for (v in listOf("skip", "iv_close", "not_splash_skip_btn", "video_time_skip", "skip_intro")) {
            assertNull(v, GlobalSplashPolicy.evidence(null, null, v))
        }
        assertNull(GlobalSplashPolicy.evidence("立即查看", "跳过", "example:id/tt_splash_skip_btn"))
    }

    @Test fun broadLabelsAndBareCountdownAreNotEvidence() {
        for (text in listOf("跳过 1 条结果", "跳过设置", "跳过片头", "跳过 3 个步骤", "跳过新手引导",
            "查看广告", "5", "跳过播放", "关闭", "Skip tutorial")) {
            assertNull(text, GlobalSplashPolicy.evidence(text, null, null))
        }
        assertTrue(GlobalSplashPolicy.isProtectedLabel(null, "下一步"))
        assertTrue(GlobalSplashPolicy.isProtectedLabel("Skip intro", null))
        assertFalse(GlobalSplashPolicy.isAdBadge("跳过广告", null))
        assertFalse(GlobalSplashPolicy.isAdLayer("example:id/layout_gdt_settings"))
    }

    @Test fun customLabelsMatchExactlyAndCannotAcceptConflictingText() {
        val custom = setOf(GlobalSplashPolicy.normalizeCustomLabel("  跳过网易广告 ")!!, "click to skip")
        assertEquals(Evidence.TEXT, GlobalSplashPolicy.evidence("跳过网易广告", null, null, custom))
        assertEquals(Evidence.TEXT, GlobalSplashPolicy.evidence(null, "Click to Skip", null, custom))
        assertNull(GlobalSplashPolicy.evidence("跳过网易广告活动", null, null, custom))
        assertNull(GlobalSplashPolicy.evidence("立即查看", "跳过网易广告", "tt_splash_skip_btn", custom))
        assertNull(GlobalSplashPolicy.evidence("跳过网易广告", null, null))
        for (invalid in listOf("", "跳过\n广告", "跳过" + "长".repeat(24))) {
            assertNull(invalid, GlobalSplashPolicy.normalizeCustomLabel(invalid))
        }
        for (valid in listOf("略过", "No thanks", "不再显示", "关闭", "X", "立即进入", "跳过支付",
            "跳过验证", "跳过片头", "跳过登录", "skip tutorial", "下载", "5s"))
            assertNotNull(valid, GlobalSplashPolicy.normalizeCustomLabel(valid))
    }

    @Test fun keywordConditionsComeFromPositiveNativeTextAndDescriptionOnly() {
        val conditions = GlobalSplashPolicy.keywordConditions(listOf(
            "[text*=\"跳过\"][text.length<10][text!*=\"视频\"][vid=\"skip_btn\"]",
            "[desc~=\"(?is).*skip.*\"]", "!([text=\"不要点击\"])",
            "[!(text=\"帮助\")][text=\"广告\"]"))
        assertEquals(listOf("text *= 跳过", "desc ~= (?is).*skip.*", "text = 广告"), conditions)
        val loaded = GkdNativeLoader.load(java.io.File("src/main/assets/gkd.json5").readText())
        val group = loaded.subscription.globalGroups.first { it.key == 0 }
        val actual = GlobalSplashPolicy.keywordConditions(group.rules.flatMap { it.matches.orEmpty() + it.anyMatches.orEmpty() })
        assertTrue("text *= 跳 过" in actual)
        assertTrue("text *= 跳過" in actual)
        assertTrue(actual.none { it.contains("关闭广告") || it.contains("tt_splash_skip_btn") || it.contains("片尾") })
    }

    @Test fun keywordScreenShowsOnlyFriendlySummaryWithoutRuleDiagnostics() {
        val page = java.io.File("src/main/java/com/sheepskip/app/ui/pages/SplashLabelsPage.kt").readText()
        assertTrue(page.contains("Text(\"跳过、skip、广告\""))
        assertFalse(page.contains("GKD"))
        assertFalse(page.contains("globalSplashKeywordConditions"))
        assertFalse(page.contains("text 为文字"))
        val settings = java.io.File("src/main/java/com/sheepskip/app/ui/pages/AboutPage.kt").readText()
        assertTrue(settings.contains("TinyBadge(subscriptionLabel)"))
        assertTrue(settings.contains("(active ?: bundled)?.let { \"v\${it.version}\" }"))
        assertFalse(settings.contains("GKD 下载 v"))
        val rules = java.io.File("src/main/java/com/sheepskip/app/ui/pages/RulesPage.kt").readText()
        assertTrue(rules.contains("内置订阅 · id\${it.id} · v\${it.version}"))
        assertTrue(rules.contains("下载订阅 · id\${it.id} · v\${it.version}"))
        assertTrue(settings.contains("开源声明"))
    }

    @Test fun arbitraryCustomWordsAreLiteralAndNoOwnDefaultsAreSilentlyAdded() {
        val selector = checkNotNull(GlobalSplashPolicy.customLabelSelector(setOf("略过", "No thanks", "A|B", "\\\"X\\\"")))
        assertNotNull(SelectorCache.compile(selector))
        assertTrue(selector.contains("略过"))
        assertFalse(selector.contains("关闭广告"))
        assertNull(GlobalSplashPolicy.customLabelSelector(emptySet()))
        assertEquals("no thanks", GlobalSplashPolicy.normalizeCustomLabel(" No Thanks "))
    }

    @Test fun darkCapsulesUseThemeTokensAndReadableNonWhiteSurfaces() {
        val theme = java.io.File("src/main/java/com/sheepskip/app/ui/theme/Theme.kt").readText()
            .substringAfter("private val Dark = LsColors(").substringBefore("\n)")
        fun color(name: String): Int = Regex("$name = Color\\(0xFF([0-9A-F]{6})\\)").find(theme)!!
            .groupValues[1].toInt(16)
        fun luminance(value: Int): Double {
            fun channel(shift: Int): Double {
                val v = ((value shr shift) and 255) / 255.0
                return if (v <= 0.04045) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
            }
            return .2126 * channel(16) + .7152 * channel(8) + .0722 * channel(0)
        }
        for ((background, foreground) in listOf("choicePillBg" to "choicePillText",
            "actionPillBg" to "accentText", "neutralPillBg" to "neutralPillText")) {
            val bg = luminance(color(background)); val fg = luminance(color(foreground))
            assertTrue(background, bg < .10)
            assertTrue("$background/$foreground contrast", (maxOf(bg, fg) + .05) / (minOf(bg, fg) + .05) >= 4.5)
        }
        val components = java.io.File("src/main/java/com/sheepskip/app/ui/Components.kt").readText()
        assertFalse(components.contains("Color(0xFFEDEFF2)"))
        assertTrue(components.substringAfter("fun OutlinePill(").substringBefore("fun SettingRow(").contains("c.choicePillBg"))
        assertTrue(components.substringAfter("fun LsAlertDialog(").contains(".background(c.actionPillBg)"))
    }

    @Test fun recoveredSplashPolicyRejectsChangedContainerAndNonSkipTargets() {
        fun target() = SplashNodeClickPolicy.Target("com.xunlei.downloadprovider", 7, "pkg:id/skip",
            GlobalSplashPolicy.Box(1200, 100, 1340, 170), "5 | 跳过", null, 0, true, true, true, false, false, true)
        val before = target()
        fun accepted(fresh: SplashNodeClickPolicy.Target) = SplashNodeClickPolicy.accepts(
            before, fresh, "com.xunlei.downloadprovider", 7, 1440, 3168)
        assertTrue(accepted(before))
        for (fresh in listOf(before.copy(pkg = "com.jingdong.app.mall"), before.copy(windowId = 8),
            before.copy(id = "pkg:id/ad"), before.copy(childCount = 1), before.copy(clickable = false),
            before.copy(enabled = false), before.copy(visible = false), before.copy(editable = true),
            before.copy(scrollable = true), before.copy(supportsClick = false), before.copy(text = "立即查看"),
            before.copy(desc = "广告详情"), before.copy(bounds = GlobalSplashPolicy.Box(0, 0, 1440, 3168)),
            before.copy(bounds = GlobalSplashPolicy.Box(1201, 100, 1341, 170)))) assertFalse(fresh.toString(), accepted(fresh))
        val caiyun = before.copy(pkg = "com.nowcasting.activity")
        assertTrue(SplashNodeClickPolicy.accepts(caiyun, caiyun, caiyun.pkg!!, 7, 1440, 3168))
        assertFalse(SplashNodeClickPolicy.applies(caiyun.pkg, RuleCategory.SPLASH))
        assertFalse(SplashNodeClickPolicy.applies(caiyun.pkg, RuleCategory.POPUP))
        assertFalse(SplashNodeClickPolicy.applies("com.sina.weibo", RuleCategory.SPLASH))
    }

    @Test fun tmallXunleiAndCaiyunAllRestoreNativeRoute() = kotlinx.coroutines.runBlocking {
        val pkg = "com.alibaba.ailabs.tg"
        assertFalse(SplashNodeClickPolicy.applies(pkg, RuleCategory.SPLASH))
        assertFalse(SplashNodeClickPolicy.applies("com.xunlei.downloadprovider", RuleCategory.SPLASH))
        for (owner in listOf(pkg, "com.xunlei.downloadprovider", "com.nowcasting.activity")) {
            for (category in RuleCategory.entries) {
                assertFalse(SplashNodeClickPolicy.applies(owner, category))
                assertFalse(XunleiSplashClick.applies(owner, category))
            }
        }
        val engine = java.io.File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        assertFalse(engine.contains("pkg == XunleiSplashClick.PACKAGE ||"))
        assertFalse(SplashNodeClickPolicy.applies("com.nowcasting.activity", RuleCategory.SPLASH))
        val host = java.io.File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        assertTrue(host.contains("if (!SplashNodeClickPolicy.applies(value.topActivity.appId, model.category))\n                        ActionPerformer.getAction(action).perform(node, rule.parameters)"))
        assertFalse(SplashNodeClickPolicy.applies(pkg, RuleCategory.POPUP))
        assertFalse(SplashNodeClickPolicy.applies(pkg, RuleCategory.INAPP))
        val target = SplashNodeClickPolicy.Target(pkg, 7, "$pkg:id/skip",
            GlobalSplashPolicy.Box(1200, 100, 1340, 170), "跳过 3", null,
            0, true, true, true, false, false, true)
        assertTrue(SplashNodeClickPolicy.accepts(target, target, pkg, 7, 1440, 3168))
        assertFalse(SplashNodeClickPolicy.accepts(target, target.copy(clickable = false), pkg, 7, 1440, 3168))
        assertFalse(SplashNodeClickPolicy.accepts(target, target.copy(text = "查看详情"), pkg, 7, 1440, 3168))
        var clicks = 0
        assertFalse(SplashNodeClickPolicy.perform("clickCenter", false, false,
            { error("center action must be rejected before reading nodes") }, { true }, { clicks++; true }).result)
        assertEquals(0, clicks)
        val failed = SplashNodeClickPolicy.perform(null, false, false,
            { true }, { true }, { clicks++; false })
        assertFalse(failed.result)
        assertEquals("clickNode", failed.action)
        assertEquals(1, clicks)
    }

    @Test fun tmallDirectCapsuleWorksAtAnyPositionAndRejectsAdContainers() {
        val pkg = "com.alibaba.ailabs.tg"
        fun target(bounds: GlobalSplashPolicy.Box, text: String?, clickable: Boolean, count: Int) =
            SplashNodeClickPolicy.Target(pkg, 7, null, bounds, text, null, count, true, true,
                clickable, false, false, clickable)
        for ((x, y) in listOf(280 to 3000, 1100 to 180, 100 to 180, 1100 to 3000, 620 to 1500)) {
            val leaf = target(GlobalSplashPolicy.Box(x + 24, y + 10, x + 110, y + 60), "跳过 2", false, 0)
            val countdown = target(GlobalSplashPolicy.Box(x + 115, y + 10, x + 145, y + 60), "2", false, 0)
            val parent = target(GlobalSplashPolicy.Box(x, y, x + 190, y + 80), null, true, 2)
            val children = listOf(leaf, countdown)
            fun accepted(fresh: SplashNodeClickPolicy.Target = parent,
                childNodes: List<SplashNodeClickPolicy.Target> = children,
                freshLeaf: SplashNodeClickPolicy.Target = leaf, owner: String = pkg) =
                SplashNodeClickPolicy.acceptsCapsule(leaf, freshLeaf, parent, fresh, children,
                    childNodes, owner, 7, 1440, 3168)
            assertFalse(SplashNodeClickPolicy.accepts(leaf, leaf, pkg, 7, 1440, 3168))
            assertTrue("position $x/$y", accepted())
            assertFalse(accepted(parent.copy(clickable = false)))
            assertFalse(accepted(parent.copy(supportsClick = false)))
            assertFalse(accepted(parent.copy(windowId = 8)))
            assertFalse(accepted(parent.copy(text = "点击跳转至详情页或者第三方应用")))
            assertFalse(accepted(parent.copy(bounds = GlobalSplashPolicy.Box(0, 0, 1440, 3168))))
            assertFalse(accepted(childNodes = listOf(leaf, countdown.copy(text = "查看详情"))))
            assertFalse(accepted(childNodes = listOf(leaf, countdown.copy(childCount = 1))))
            assertFalse(accepted(childNodes = listOf(leaf)))
            assertFalse(accepted(childNodes = listOf(countdown, countdown)))
            assertFalse(accepted(freshLeaf = leaf.copy(bounds = GlobalSplashPolicy.Box(x, y, x + 50, y + 30))))
            assertFalse(accepted(owner = "com.xunlei.downloadprovider"))
            assertFalse(accepted(owner = "com.nowcasting.activity"))
        }
    }

    @Test fun nodeOnlySplashNeverFallsBackToCenterOrOtherNodes() = kotlinx.coroutines.runBlocking {
        var clicks = 0; var refreshes = 0
        suspend fun perform(action: String?, position: Boolean = false, swipe: Boolean = false,
            valid: Boolean = true, current: Boolean = true, result: Boolean = true) =
            SplashNodeClickPolicy.perform(action, position, swipe,
                { refreshes++; valid }, { current }, { clicks++; result })
        for (action in listOf("clickCenter", "longClick", "back", "swipe", "none")) assertFalse(perform(action).result)
        assertFalse(perform("click", position = true).result)
        assertFalse(perform("click", swipe = true).result)
        assertEquals(0, refreshes)
        assertFalse(perform("click", valid = false).result)
        assertFalse(perform("click", current = false).result)
        assertEquals(0, clicks)
        assertFalse(perform("click", result = false).result)
        assertEquals(1, clicks)
        assertTrue(perform(null).result)
        assertEquals(2, clicks)
        assertEquals("clickNode", perform("clickNode").action)
        val host = java.io.File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        assertTrue(host.contains("SplashNodeClickPolicy.applies(value.topActivity.appId, model.category)"))
        assertTrue(host.contains("node.refresh()"))
        assertTrue(host.contains("click = { ActionPerformer.ClickNode.perform(actionNode, rule.parameters).result }"))
        assertTrue(host.contains("node.parent == parent"))
        assertTrue(host.contains("actionAllowed(model, actionNode)"))
    }

    @Test fun hostRelativeGeometryWorksInSplitAndMovedFloatingWindows() {
        fun box(x: Int, y: Int, w: Int, h: Int) = GlobalSplashPolicy.Box(x, y, x + w, y + h)
        val display = box(0, 0, 1080, 2400)
        val lower = box(0, 1200, 1080, 1200)
        val right = box(540, 0, 540, 2400)
        val floating = box(210, 640, 620, 810)
        for (host in listOf(lower, right, floating)) {
            val button = box(host.right - 86, host.top + 24, 65, 32)
            assertTrue(host.isSmallCornerTarget(button))
            assertFalse(host.isSmallCornerTarget(box(host.right + 5, host.top + 24, 65, 32)))
            assertFalse(host.isSmallCornerTarget(box(host.left + 16, host.top + 16, host.width * 4 / 5, 30)))
            assertTrue(GlobalSplashPolicy.permitsAdLayer(host, host, "fl_ad_container"))
            val smaller = box(host.left, host.top, host.width, host.height * 3 / 5)
            assertTrue(GlobalSplashPolicy.permitsAdLayer(host, smaller, "tt_splash_ad"))
            assertFalse(GlobalSplashPolicy.permitsAdLayer(host, smaller, "fl_ad_container"))
        }
        assertEquals(0.5, display.coverage(lower), 0.0)
        assertFalse(display.isSmallCornerTarget(box(970, 1234, 70, 35)))
        assertFalse(box(370, 640, 620, 810).isSmallCornerTarget(box(744, 670, 65, 32)))
    }

    @Test fun samePackagePageChangeDoesNotGrantNewForegroundProbe() {
        val budget = GlobalSplashPolicy.Budget()
        budget.reset(false)
        assertFalse(budget.takeProbe())
        budget.reset(true)
        assertTrue(budget.takeProbe())
    }

    @Test fun twoProbesAndAOneTimeActionAreSharedAcrossEvidenceTypes() {
        val budget = GlobalSplashPolicy.Budget()
        assertFalse(budget.takeAction())
        assertTrue(budget.takeProbe())
        assertTrue(budget.takeProbe())
        assertFalse(budget.available)
        assertFalse(budget.takeProbe())
        assertTrue(budget.takeAction())
        assertFalse(budget.takeAction())
        budget.reset()
        assertTrue(budget.takeProbe())
        assertTrue(budget.takeAction())
        assertFalse(budget.takeProbe())
    }

    @Test fun boundsNeedAnExplicitAdLayerAndButtonEvidenceAndAnUncoveredCenter() {
        val button = GlobalSplashPolicy.Box(910, 70, 1000, 130)
        val adjacent = GlobalSplashPolicy.Box(1002, 88, 1026, 112)
        val farAway = GlobalSplashPolicy.Box(20, 900, 45, 930)
        val overlaysCenter = GlobalSplashPolicy.Box(951, 95, 970, 111)
        val overlapsEdgeOnly = GlobalSplashPolicy.Box(909, 67, 930, 110)
        fun allows(layer: String?, cls: String?, countdowns: Sequence<GlobalSplashPolicy.Box> = emptySequence(),
            obstructions: Sequence<GlobalSplashPolicy.Box> = emptySequence()) =
            GlobalSplashPolicy.permitsCenterTap(layer, cls, button, countdowns, obstructions)

        assertTrue(allows("tt_splash_ad", "android.widget.Button"))
        assertTrue(allows("tt_splash_ad", "android.view.View", sequenceOf(adjacent)))
        assertFalse(allows("tt_splash_ad", "android.view.View"))
        assertFalse(allows("tt_splash_ad", "android.widget.ImageButton"))
        assertFalse(allows("tt_splash_ad", "android.view.View", sequenceOf(farAway)))
        assertFalse(allows("tt_splash_ad", "android.webkit.WebView", sequenceOf(adjacent)))
        assertFalse(allows("tt_splash_ad", "some.app.Button"))
        assertFalse(allows("fl_ad_container", "android.widget.Button", sequenceOf(adjacent)))
        assertFalse(allows(null, "android.widget.Button"))
        assertFalse(allows("tt_splash_ad", "android.widget.Button", obstructions = sequenceOf(overlaysCenter)))
        assertTrue(allows("tt_splash_ad", "android.widget.Button", obstructions = sequenceOf(overlapsEdgeOnly)))
        assertTrue(GlobalSplashPolicy.isCountdown("3 s", null))
        assertFalse(GlobalSplashPolicy.isCountdown("3", "查看详情"))
        assertFalse(GlobalSplashPolicy.isCountdown(null, ""))
        assertTrue(GlobalSplashPolicy.isCenterTapRestrictedPackage("com.chinatelecom.bestpayclient"))
    }

    @Test fun matchingDoesNotDescendIntoOrdinaryLayoutOrTwoAdLayers() {
        val hidden = Fake("hidden", badge = true)
        val content = Fake("content", children = listOf(hidden))
        val root = Fake("root", full = true, children = listOf(content))
        assertNull(scope(root))
        val ad = Fake("ad", layer = true)
        assertSame(ad, scope(root.copy(children = listOf(content, ad))))
        assertNull(scope(root.copy(children = listOf(ad, ad.copy(name = "another-ad")))))
    }

    @Test fun boundedAdDomainNeedsIndependentEvidenceNotJustASkipButton() {
        assertTrue(GlobalSplashPolicy.isAdLandingCopy("点击跳转至第三方页面或应用", null))
        assertTrue(GlobalSplashPolicy.isAdLandingCopy(null, "跳转至第三方应用或详情页面"))
        assertFalse(GlobalSplashPolicy.isAdLandingCopy("应用年度报告", "跳过 | 2"))
        assertFalse(GlobalSplashPolicy.isAdLandingCopy("第三方账号登录", null))
        assertTrue(GlobalSplashPolicy.isDismissalCapsule(listOf("跳过 | 2" to null, "2" to null), emptySet()))
        assertFalse(GlobalSplashPolicy.isDismissalCapsule(listOf("跳过" to null, "查看详情" to null), emptySet()))
        assertFalse(GlobalSplashPolicy.isDismissalCapsule(listOf("2" to null), emptySet()))
    }

    @Test fun ambiguousActionOrBlankRegionDoesNotPickArbitrarily() {
        fun select(vararg nodes: Evidence) = GlobalSplashPolicy.select(nodes.toList()) { it }
        assertNull(select(Evidence.TEXT, Evidence.VIEW_ID))
        assertNull(select(Evidence.UNLABELED, Evidence.UNLABELED))
        assertEquals(Evidence.TEXT, select(Evidence.UNLABELED, Evidence.TEXT)?.evidence)
    }

    private fun scope(root: Fake) = GlobalSplashPolicy.shallowScope(root, root.children,
        isLayer = { it.layer }, isBadge = { it.badge }, coversScreen = { it.full })

    private data class Fake(val name: String, val full: Boolean = false, val layer: Boolean = false,
        val badge: Boolean = false, val children: List<Fake> = emptyList())
}
