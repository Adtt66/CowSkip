package com.sheepskip.app.engine

import li.gkd.selector.FastQuery
import li.gkd.selector.MatchOptions
import li.gkd.selector.SelectorCompileResult
import li.gkd.selector.property.CompareOperator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveQueryCompatibilityTest {
    private class Node(
        val key: String,
        var text: String? = null,
        var id: String? = null,
        var desc: String? = null,
        var pkg: String = "app",
        var window: Int = 7,
        var cls: String = "android.view.View",
        var rect: IntArray = intArrayOf(0, 0, 80, 80),
        var clickable: Boolean = true,
        var enabled: Boolean = true,
        var checked: Boolean = false,
    ) {
        var parent: Node? = null
        val children = arrayListOf<Node?>()
        fun add(child: Node): Node = child.also { children.add(it); it.parent = this }
    }

    private class Backend : LiveNodeBackend<Node> {
        var childReads = 0
        var parentReads = 0
        var boundsReads = 0
        override fun bounds(node: Node): IntArray = node.rect.copyOf().also { boundsReads++ }
        val queries = arrayListOf<FastQuery>()
        val attributes = hashMapOf<Pair<String, String>, Int>()
        var indexed: ((Node, FastQuery) -> List<Node>)? = null
        override fun key(node: Node): Any = node.key
        override fun packageName(node: Node): String = node.pkg
        override fun windowId(node: Node): Int = node.window
        override fun parent(node: Node): Node? = node.parent.also { parentReads++ }
        override fun childCount(node: Node): Int = node.children.size
        override fun child(node: Node, index: Int): Node? = node.children[index].also { childReads++ }
        override fun attribute(node: Node, name: String): Any? {
            val key = node.key to name
            attributes[key] = (attributes[key] ?: 0) + 1
            return when (name) {
                "name" -> node.cls
                "text" -> node.text
                "id" -> node.id
                "vid" -> node.id?.substringAfterLast('/')
                "desc" -> node.desc
                "clickable" -> node.clickable
                "enabled" -> node.enabled
                "checked" -> node.checked
                "visibleToUser" -> true
                "width", "height" -> 80
                "left", "top" -> 0
                "right", "bottom" -> 80
                "focusable", "editable", "checkable", "longClickable" -> false
                else -> null
            }
        }
        override fun query(node: Node, query: FastQuery): List<Node> {
            queries.add(query)
            indexed?.let { return it(node, query) }
            fun descendants(parent: Node): List<Node> = parent.children.filterNotNull()
                .flatMap { listOf(it) + descendants(it) }
            return (listOf(node) + descendants(node)).filter { candidate ->
                when (query) {
                    is FastQuery.Id -> candidate.id == query.value
                    is FastQuery.Vid -> candidate.id == "${node.pkg}:id/${query.value}"
                    is FastQuery.Text -> candidate.text?.contains(query.value, true) == true ||
                        candidate.desc?.contains(query.value, true) == true
                }
            }
        }
    }

    private fun compile(raw: String): Selector = when (val result = Selector.compile(raw)) {
        is SelectorCompileResult.Success -> result.value
        is SelectorCompileResult.Failure -> error(result.error.message)
    }

    private fun adapter(root: Node, backend: Backend = Backend()) =
        OwnedLiveNodeAdapter(root, backend, "app", 7)

    private fun rule(
        selector: String = "[text=\"Skip\"]",
        fast: Boolean = true,
        contexts: List<String> = emptyList(),
        any: List<String> = emptyList(),
        excluded: List<String> = emptyList(),
        targetExcluded: String? = null,
        action: String? = null,
        matchRoot: Boolean? = null,
    ) = Rule(
        id = "live-test", source = RuleSource.USER, category = RuleCategory.POPUP,
        matchSelector = selector, fastQuery = fast, contextSelectors = contexts,
        anyContextSelectors = any, excludeAllMatches = excluded,
        excludeSelector = targetExcluded, actionSelector = action, matchRoot = matchRoot,
    )

    @Test fun bundledGlobalSplashFindsCountedSkipWithoutAnAdLayerAndHonorsExclusions() {
        val pkg = "com.chinamobile.mcloud"
        val loaded = GkdNativeLoader.load(java.io.File("src/main/assets/gkd.json5").readText())
        assertTrue(loaded.byApp[pkg].orEmpty().none { it.category == RuleCategory.SPLASH })
        val variants = loaded.global.filter { it.category == RuleCategory.SPLASH && it.key == 0 }
        assertTrue(variants.isNotEmpty())
        fun hits(label: String, excluded: String? = null): Boolean {
            val root = Node("root", pkg = pkg, clickable = false)
            root.add(Node("wrapper", pkg = pkg, clickable = false))
                .add(Node("skip", text = label, pkg = pkg))
            excluded?.let { root.add(Node("excluded", text = it, pkg = pkg)) }
            return variants.any { rule ->
                queryLiveRuleTargets(rule, OwnedLiveNodeAdapter(root, Backend(), pkg, 7)).targets.isNotEmpty()
            }
        }
        for (text in listOf("跳过", "跳过 | 2", "2｜跳过", "跳过 2", "2 秒 跳过")) {
            assertTrue(text, hits(text))
        }
        for (excluded in listOf("历史记录", "隐私设置", "选择兴趣", "阅读并同意")) {
            assertFalse(excluded, hits("跳过 | 2", excluded))
        }
        assertFalse(hits("跳过片头"))
        assertFalse(hits("查看详情"))
    }

    @Test fun customLabelsRunThroughNativeCatalogMatcherWithLiteralTextAndExclusions() {
        val pkg = "com.chinamobile.mcloud"
        val loaded = GkdNativeLoader.load(java.io.File("src/main/assets/gkd.json5").readText())
        fun resolved(labels: Set<String>) = GkdExecutionCatalog(listOf(loaded.subscription),
            loaded.byApp.values.flatten() + loaded.global, li.gkd.app.rule.RuleRuntime(now = { 10000L }),
            { null }, { _, _ -> true }, customSplashLabels = labels).definitions.globalRules
            .first { it.g.group.key == 0 }
        fun hit(label: String?, desc: String? = null, excluded: String? = null,
            labels: Set<String> = setOf("略过", "No thanks", "A|B", "X")): Boolean {
            val rule = resolved(labels)
            val root = Node("root", pkg = pkg, clickable = false)
            val target = root.add(Node("target", text = label, desc = desc, pkg = pkg))
            excluded?.let { root.add(Node("excluded", text = it, pkg = pkg)) }
            val live = OwnedLiveNodeAdapter(root, Backend(), pkg, 7)
            return li.gkd.app.matching.query.matchRuleSelectors(rule, live.root, { live.root },
                { node, selector -> live.findAll(selector, rule.matchOptions.fastQuery).firstOrNull() })?.source === target
        }
        assertTrue(hit("略过"))
        assertTrue(hit(null, "NO THANKS"))
        assertTrue(hit("A|B"))
        assertTrue(hit("X"))
        assertFalse(hit("A"))
        assertTrue(hit("略过详情"))
        assertTrue(hit("3 秒后关闭广告", labels = setOf("关闭")))
        assertTrue(hit(null, "点击立即进入首页", labels = setOf("立即进入")))
        assertTrue(hit("立即进入\n首页", labels = setOf("立即进入")))
        assertTrue(hit("请点 A|B 继续", labels = setOf("A|B")))
        assertTrue(hit("显示 a.*b 按钮", labels = setOf("a.*b")))
        assertFalse(hit("显示 axxxb 按钮", labels = setOf("a.*b")))
        assertFalse(hit("关闭广告", labels = setOf("立即进入")))
        assertFalse(hit("3 秒后关闭广告", excluded = "阅读并同意", labels = setOf("关闭")))
        assertFalse(hit("略过", labels = emptySet()))
        assertFalse(hit("关闭广告", labels = emptySet()))
        assertFalse(hit("略过", excluded = "阅读并同意"))
    }

    @Test fun wechatSupplementSkipRequiresAdEvidenceAndRejectsReimbursementContent() {
        val pkg = "com.tencent.mm"
        val brand = GkdRuleDocument.load(GkdRuleDocument.parse(
            java.io.File("src/main/assets/rules_brand.json").readText()), RuleSource.GKD)
        val graph = GkdExecutionCatalog(emptyList(), emptyList(), li.gkd.app.rule.RuleRuntime(now = { 10000L }),
            { null }, { _, _ -> true }, nativeDocuments = listOf(brand))
        val rules = graph.definitions.appIdToRules.getValue(pkg).filter {
            graph.identities[it]?.id in setOf("brand_wx_appbrand_skip", "brand_wxmp_skip")
        }
        assertEquals(2, rules.size)
        fun hit(rule: li.gkd.app.rule.ResolvedRule, labels: List<String>): Boolean {
            val root = Node("root", pkg = pkg, clickable = false)
            labels.forEachIndexed { index, label -> root.add(Node("n$index", text = label, pkg = pkg)) }
            val live = OwnedLiveNodeAdapter(root, Backend(), pkg, 7)
            return li.gkd.app.matching.query.matchRuleSelectors(rule, live.root, { live.root },
                { _, selector -> live.findAll(selector, rule.matchOptions.fastQuery).firstOrNull() }) != null
        }
        for (rule in rules) {
            assertFalse(hit(rule, listOf("买药报销", "以下为历史费用", "合计", "跳过", "去报销")))
            assertFalse(hit(rule, listOf("首页", "跳过")))
            assertFalse(hit(rule, listOf("广告", "跳过", "去报销")))
            assertFalse(hit(rule, listOf("广告", "跳过", "微信支付交易账单")))
            assertTrue(hit(rule, listOf("广告", "跳过")))
            assertTrue(hit(rule, listOf("廣告", "跳过")))
            assertFalse(hit(rule, listOf("广告", "查看详情")))
        }
    }

    @Test fun wechatOriginalViewerAcceptsNonzeroSizesWithoutMatchingSendToggle() {
        val pkg = "com.tencent.mm"
        val rules = BuiltinFeatureRules.load(java.io.File("src/main/assets/rules_features.json5").readText())
            .getValue(pkg).filter { it.groupKey == 9 }
        assertEquals(listOf("9:0:0", "9:0:1", "9:1:0").map { "gkd:$pkg:$it" }, rules.map { it.id })
        assertTrue(rules.all { it.groupName == "功能类-自动查看原图" && it.defaultEnabled == null &&
            it.nativeActionMaximum == null && it.activityIds == listOf(".ui.chatting.gallery.ImageGalleryUI", ".ui.LauncherUI") })
        fun hits(text: String, vid: String, cls: String = "android.widget.Button", indexMiss: Boolean = false): List<Rule> {
            val root = Node("root", pkg = pkg)
            repeat(40) { root.add(Node("unrelated$it", pkg = pkg)) }
            val target = root.add(Node("target", text = text, id = "$pkg:id/$vid", pkg = pkg, cls = cls))
            val backend = Backend().apply {
                if (indexMiss) indexed = { _, key ->
                    if (key is FastQuery.Vid && key.value == vid) listOf(target) else emptyList()
                }
            }
            val hits = rules.filter { queryLiveRuleTargets(it, OwnedLiveNodeAdapter(root, backend, pkg, 7)).targets.isNotEmpty() }
            assertEquals("原图候选查空时也不遍历聊天正文", 0, backend.childReads)
            return hits
        }
        for (size in listOf("10K", "120K", "1MB")) {
            assertTrue(hits("查看原图 $size", "cnb").isNotEmpty())
            assertEquals(listOf(rules[1]), hits("查看原图 $size", "cnb", indexMiss = true))
        }
        assertEquals(listOf(rules[2]), hits("原图 120K", "cnb", "android.view.View"))
        for (text in listOf("查看原图 0K", "查看原图 0.0 KB", "原图 0K")) {
            assertTrue(text, hits(text, "cnb").isEmpty())
        }
        assertTrue(hits("原图", "km9").isEmpty())
        assertEquals(listOf(rules[2]), hits("原图 120K", "changed_id", "android.widget.TextView"))
        assertTrue(hits("查看原图 120K", "changed_id", "android.widget.TextView").isNotEmpty())
        assertTrue(hits("查看详情", "cnb").isEmpty())
    }

    @Test fun wechatSendOriginalMatchesCurrentToolbar() {
        val pkg = "com.tencent.mm"
        val rules = BuiltinFeatureRules.load(java.io.File("src/main/assets/rules_features.json5").readText())
            .getValue(pkg).filter { it.groupKey == 7 }
        val root = Node("root", pkg = pkg)
        val send = root.add(Node("send", pkg = pkg, cls = "android.widget.Button", text = "发送(1)"))
        val bar = root.add(Node("bar", pkg = pkg, id = "$pkg:id/km6"))
        val toggle = bar.add(Node("toggle", pkg = pkg, id = "$pkg:id/km5", cls = "android.widget.ImageView",
            desc = "未选中,原图,复选框"))
        bar.add(Node("label", pkg = pkg, id = "$pkg:id/km9", cls = "android.widget.TextView", text = "原图"))
        val photo = root.add(Node("photo", pkg = pkg, desc = "未选中,图片,复选框"))
        fun hits() = rules.flatMap { queryLiveRuleTargets(it, OwnedLiveNodeAdapter(root, Backend(), pkg, 7)).targets }
        assertTrue(hits().any { it.source === toggle })
        assertTrue(hits().none { it.source === photo })
        toggle.desc = "已选中,原图,复选框"
        assertTrue(hits().isEmpty())
        toggle.desc = "未选中,原图,复选框"
        send.text = "发送"; send.enabled = false
        assertTrue(hits().none { it.source === toggle })
        send.text = "发送(0)"
        assertTrue(hits().none { it.source === toggle })
        send.text = "发送（2）"; send.enabled = true
        assertTrue(hits().any { it.source === toggle })
        root.children.remove(send)
        assertTrue("没有发送按钮时不勾选原图", hits().none { it.source === toggle })
    }

    @Test fun coolapkFeedbackUsesOnlyTheMatchedClickableRowAfterItsPrerequisite() {
        val pkg = "com.coolapk.market"
        val activity = "$pkg.view.feed.FeedDetailActivityV8"
        val raw = java.io.File("src/main/assets/gkd.json5").readText()
        val rules = GkdNativeLoader.load(raw).byApp.getValue(pkg)
        val first = rules.single { it.id == "gkd:$pkg:0:0:0" }
        val row = rules.single { it.id == "gkd:$pkg:0:1:0" }
        val label = rules.single { it.id == "gkd:$pkg:0:1:1" }
        val next = rules.single { it.id == "gkd:$pkg:0:2:0" }
        assertEquals(ActionKind.CLICK_NODE, row.actionKind)
        assertEquals(ActionKind.CLICK, first.actionKind)
        assertEquals(ActionKind.CLICK, label.actionKind)
        assertEquals(ActionKind.CLICK, next.actionKind)
        assertEquals(listOf(0, 2), row.preKeys)
        assertTrue(row.sharesActionStateWith(label))
        row.compile()
        assertTrue(InappLiveQueryPolicy.supports(row))
        assertTrue(NativeRuleRuntime.appActivityEligible(pkg, activity, row.activityIds, row.excludeActivityIds))
        // 2026-12-02 用户定板「走第一条」对齐 GKD：activityId 为 null 时不做页面判定（放行），
        // 对应 GKD AppRule.matchActivity 的 `activityId ?: return true`。
        assertTrue(NativeRuleRuntime.appActivityEligible(pkg, null, row.activityIds, row.excludeActivityIds))
        assertFalse(NativeRuleRuntime.appActivityEligible(pkg, "$pkg.view.photo.PhotoViewV16Activity",
            row.activityIds, row.excludeActivityIds))
        assertFalse(NativeRuleRuntime.prerequisiteReady(row, null, rules))
        assertTrue(NativeRuleRuntime.prerequisiteReady(row, first, rules))
        assertFalse(NativeRuleRuntime.prerequisiteReady(row,
            GkdNativeLoader.load(raw).byApp.getValue(pkg).single { it.id == first.id }, rules))

        val root = Node("root", pkg = pkg, clickable = false)
        root.add(Node("other", text = "投诉", pkg = pkg))
        val feedbackRow = root.add(Node("row", pkg = pkg))
        val text = feedbackRow.add(Node("label", text = "不感兴趣", pkg = pkg, clickable = false))
        fun targets() = queryLiveRuleTargets(row, OwnedLiveNodeAdapter(root, Backend(), pkg, 7),
            preserveLegacyTargets = false).targets.map { it.source }
        assertEquals(listOf(feedbackRow), targets())
        feedbackRow.clickable = false
        assertTrue(targets().isEmpty())
        feedbackRow.clickable = true
        text.text = "减少推荐"
        assertTrue(targets().isEmpty())
    }

    @Test fun coolapkFeedbackAdaptationDoesNotPromoteOtherSourcesOrChangedSelectors() {
        val base = """{id:667,name:'test',version:645,apps:[{id:'com.coolapk.market',groups:[
            {key:0,name:'分段广告-信息流广告',rules:[{key:0,matches:'[vid="close_view"]'},
                {key:1,preKeys:[0,2],anyMatches:['@[clickable=true] >(1,2) [text="不感兴趣"][visibleToUser=true]',
                    '[text="不感兴趣"][clickable=true][visibleToUser=true]']}]}]}]}"""
        fun action(raw: String) = GkdNativeLoader.load(raw).byApp.values.single().first { it.key == 1 }.actionKind
        assertEquals(ActionKind.CLICK_NODE, action(base))
        assertEquals(ActionKind.CLICK, action(base.replace("id:667", "id:666")))
        assertEquals(ActionKind.CLICK, action(base.replace("com.coolapk.market", "other.app")))
        assertEquals(ActionKind.CLICK, action(base.replace("preKeys:[0,2]", "preKeys:[2]")))
        assertEquals(ActionKind.CLICK, action(base.replace("text=\"不感兴趣\"", "text=\"投诉\"")))
    }

    @Test fun inappBatchKeepsMixedCandidateOrderAndRejectsUnsupportedMembers() {
        val brand = rule().copy(id = "brand_article", category = RuleCategory.INAPP,
            skipType = "segment_ad", actionKind = ActionKind.CLICK_CENTER).apply { compile() }
        val native = brand.copy(id = "gkd:article", nativeScopeId = "test", fastQuery = false,
            actionKind = ActionKind.CLICK).apply { compile() }
        assertTrue(InappLiveQueryPolicy.supportsBatch(listOf(brand, native)))
        for (unsupported in listOf(
            brand.copy(category = RuleCategory.SPLASH), brand.copy(actionKind = ActionKind.SWIPE_LEFT),
            brand.copy(actionSelector = "[text=\"Close\"]"), brand.copy(clickTimes = 2),
            brand.copy(id = "user:test"), brand.copy(fastQuery = false),
            brand.copy(matchRoot = true), brand.copy(skipType = "feature"),
            brand.copy(position = RulePosition(top = "height/2"))
        )) {
            unsupported.compile()
            assertFalse(InappLiveQueryPolicy.supportsBatch(listOf(brand, unsupported, native)))
        }
        assertFalse(InappLiveQueryPolicy.supportsBatch(emptyList()))
    }

    @Test fun legacyLiveQueryPreservesAllTargetsAndTargetSpecificExclusion() {
        val root = Node("root")
        val first = root.add(Node("first", "广告", "app:id/blocked"))
        val second = root.add(Node("second", "广告", "app:id/allowed"))
        val legacy = rule(selector = "[text=\"广告\"]", targetExcluded = "[vid=\"blocked\"]")
        val result = queryLiveRuleTargets(legacy, adapter(root), preserveLegacyTargets = true)
        assertEquals(listOf(second), result.targets.map { it.source })
        val both = queryLiveRuleTargets(rule(selector = "[text=\"广告\"]"), adapter(root), true)
        assertEquals(listOf(first, second), both.targets.map { it.source })
    }

    @Test fun sparseEvidenceIndicesDoNotReadPrecedingBodySiblings() {
        val root = Node("root")
        repeat(2_000) { root.add(Node("body$it", "正文$it")) }
        val ad = root.add(Node("ad", "广告"))
        val backend = Backend().also { it.indexed = { _, _ -> listOf(ad) } }
        val live = adapter(root, backend)
        val result = queryLiveRuleTargets(rule(selector = "[text=\"广告\"]"), live, true)
        val target = result.targets.single()
        assertEquals(-1, live.evidenceIndex(target, requireExact = false))
        assertEquals(0, live.evidenceIndex(live.root, requireExact = false))
        live.ensureConsistent()
        assertEquals(0, backend.childReads)
        assertEquals(2_000, live.evidenceIndex(target, requireExact = true))
        assertEquals(2_001, backend.childReads)
    }

    @Test fun articleFastQueryDoesNotVisitLongBodyOnHitOrConfirmedMiss() {
        val root = Node("root")
        repeat(2_000) { root.add(Node("body$it", "正文$it")) }
        val ad = root.add(Node("ad", "广告"))
        for (found in listOf(true, false)) {
            val backend = Backend().also { it.indexed = { _, _ -> if (found) listOf(ad) else emptyList() } }
            val result = queryLiveRuleTargets(rule(selector = "[text=\"广告\"][visibleToUser=true]"),
                adapter(root, backend), preserveLegacyTargets = true)
            assertEquals(if (found) listOf(ad) else emptyList<Node>(), result.targets.map { it.source })
            assertEquals(0, backend.childReads)
            assertEquals(1, backend.queries.size)
            assertFalse(backend.attributes.keys.any { it.first.startsWith("body") })
        }
    }

    @Test fun legacyReadFailureAndUnknownExclusionCannotBecomeConfirmedMiss() {
        val root = Node("root")
        val ad = root.add(Node("ad", "广告"))
        val backend = Backend().also { it.indexed = { _, query ->
            if (query.value == "Blocked") error("unavailable") else listOf(ad)
        } }
        assertThrows(SnapshotQueryIncomplete::class.java) {
            queryLiveRuleTargets(rule(selector = "[text=\"广告\"]", excluded = listOf("[text=\"Blocked\"]")),
                adapter(root, backend), preserveLegacyTargets = true)
        }
    }

    @Test fun incompleteRuleLeavesASeparateCandidateQueryableOnTheSameRoot() {
        val root = Node("root")
        val first = root.add(Node("first", "First"))
        val second = root.add(Node("second", "Second"))
        val rules = listOf(
            rule(selector = "[text=\"First\"]", excluded = listOf("[text=\"Blocked\"]")),
            rule(selector = "[text=\"Second\"]"),
            rule(selector = "[text=\"Absent\"]"),
        )
        for (preserveLegacyTargets in listOf(false, true)) {
            val backend = Backend().apply { indexed = { _, query ->
                when (query.value) {
                    "First" -> listOf(first)
                    "Second" -> listOf(second)
                    "Blocked" -> error("exclusion unreadable")
                    else -> emptyList()
                }
            } }
            val completed = rules.map { candidate ->
                val live = adapter(root, backend)
                live.captureRuleRead {
                    val result = queryLiveRuleTargets(candidate, live, preserveLegacyTargets)
                    live.ensureConsistent()
                    result.takeIf { it.targets.isNotEmpty() }
                }
            }
            assertEquals(listOf(LiveRuleReadOutcome.INCOMPLETE, LiveRuleReadOutcome.MATCHED,
                LiveRuleReadOutcome.NO_MATCH), completed.map { liveRuleReadOutcome(it) })
            assertTrue(completed[0].exceptionOrNull() is SnapshotQueryIncomplete)
            assertEquals(listOf(second), completed[1].getOrThrow()!!.targets.map { it.source })
            assertNull(completed[2].getOrThrow())
            assertEquals(listOf("First", "Blocked", "Second", "Absent"), backend.queries.map { it.value })
        }
    }

    @Test fun changedRootCannotBeClassifiedAsOnlyOneIncompleteRule() {
        val root = Node("root")
        val backend = Backend().apply { indexed = { _, _ ->
            root.window = 8
            error("window changed")
        } }
        val live = adapter(root, backend)
        assertThrows(SnapshotQueryIncomplete::class.java) {
            live.captureRuleRead { queryLiveRuleTargets(rule(), live) }
        }
        assertEquals(1, backend.queries.size)
    }

    @Test fun indexedCandidateDoesNotReadAnyChildrenOrCreateSnapshotFirst() {
        val root = Node("root")
        repeat(200) { root.add(Node("unused$it")) }
        val button = root.add(Node("skip", "Skip"))
        val backend = Backend().also { it.indexed = { _, _ -> listOf(button) } }
        val hits = adapter(root, backend).findAll(compile("[text=\"Skip\"]"), true)
        assertEquals(listOf("skip"), hits.map { it.source.key })
        assertEquals(0, backend.childReads)
        assertEquals(listOf(FastQuery.Text("Skip", CompareOperator.Equal)), backend.queries)
    }

    @Test fun slowQueriesUseDepthFirstOrderAndNeverCallSystemIndex() {
        val root = Node("root")
        val first = root.add(Node("first", "Skip"))
        first.add(Node("nested", "Skip"))
        root.add(Node("last", "Skip"))
        val backend = Backend().also { it.indexed = { _, _ -> error("不得调用系统索引") } }
        assertEquals(listOf("first", "nested", "last"),
            adapter(root, backend).findAll(compile("[text=\"Skip\"]"), false).map { it.source.key })
        assertTrue(backend.queries.isEmpty())
    }

    @Test fun fastQueriesKeepSystemOrderAndDeduplicateEqualLogicalCopies() {
        val root = Node("root", "Skip")
        val first = root.add(Node("first", "Skip"))
        val last = root.add(Node("last", "Skip"))
        val copy = Node("last", "Skip").also { it.parent = root }
        val backend = Backend().also { it.indexed = { _, _ -> listOf(root, last, copy, first) } }
        val live = adapter(root, backend)
        val selector = compile("[text=\"Skip\"]")
        assertEquals(listOf("root", "last", "first"), live.findAll(selector, true).map { it.source.key })
        assertEquals(listOf("last", "first"), live.querySelectorAll(live.root, selector,
            MatchOptions(fastQuery = true)).map { it.source.key })
    }

    @Test fun descriptionOnlySystemHitsCannotSatisfyTextSelector() {
        val root = Node("root")
        root.add(Node("description", "Other", desc = "Skip"))
        val button = root.add(Node("skip", "Skip"))
        val backend = Backend()
        assertEquals(listOf(button), adapter(root, backend).findAll(compile("[text=\"Skip\"]"), true).map { it.source })
        assertEquals(0, backend.childReads)
    }

    @Test fun candidateRejectedByOneQueryMayMatchAnotherQueryInTheUnion() {
        val root = Node("root")
        val candidate = root.add(Node("candidate", "Continue", "app:id/close", "Skip"))
        val backend = Backend().also { it.indexed = { _, _ -> listOf(candidate) } }
        val live = adapter(root, backend)
        assertEquals(listOf(candidate), live.getFastQueryDescendants(live.root, listOf(
            FastQuery.Text("Skip", CompareOperator.Equal), FastQuery.Vid("close")
        )).map { it.source }.toList())
    }

    @Test fun idsVidsAndTextOperatorsStillValidateAllConditions() {
        val root = Node("root")
        val button = root.add(Node("skip", "Skip 5", "app:id/skip"))
        root.add(Node("wrong", "Wait", "app:id/wait"))
        for (source in listOf("[id=\"app:id/skip\"]", "[vid=\"skip\"]", "[text^=\"Skip\"]",
            "[text*=\"ip\"]", "[text$=\"5\"]", "[vid=\"skip\"][clickable=true][width<100]")) {
            assertEquals(source, listOf(button), adapter(root).findAll(compile(source), true).map { it.source })
        }
    }

    private fun netdiskRules(): List<Rule> = listOf(
        "brand_netdisk_ad_skip" to "[vid=\"fl_ad_container\"] > [text*=\"跳过\"]",
        "brand_netdisk_skip_text" to "[text*=\"跳过\"][clickable=true][width<500][height<300]",
    ).map { (id, selector) -> Rule(id = id, source = RuleSource.GKD,
        category = RuleCategory.SPLASH, pkg = "com.baidu.netdisk", matchSelector = selector,
        groupName = "全屏品牌广告", skipType = "splash", fastQuery = false) }

    @Test fun netdiskCandidatesShareOneTextIndexWhileOriginalSelectorsVerifyDirectParent() {
        val pkg = "com.baidu.netdisk"
        val root = Node("root", pkg = pkg)
        val panel = root.add(Node("panel", id = "$pkg:id/fl_ad_container", pkg = pkg))
        val direct = panel.add(Node("direct", "跳过 2", pkg = pkg))
        val nested = panel.add(Node("intermediate", pkg = pkg)).add(Node("nested", "跳过 3", pkg = pkg))
        root.add(Node("description-only", desc = "跳过 4", pkg = pkg))
        val backend = Backend()
        val live = OwnedLiveNodeAdapter(root, backend, pkg, 7)
        val rules = netdiskRules()
        val hits = rules.map { queryLiveRuleTargets(it, live, preserveLegacyTargets = true,
            fastQuery = true).targets.map { target -> target.source } }
        assertEquals(listOf(direct), hits[0])
        assertEquals(listOf(direct, nested), hits[1])
        assertEquals(1, backend.queries.size)
        assertTrue(backend.queries.single() is FastQuery.Text)
        assertEquals("跳过", backend.queries.single().value)
        assertEquals(0, backend.childReads)
        assertTrue(rules.all { !it.fastQuery && it.actionCount == 0 })
    }

    @Test fun netdiskIndexCannotTurnOtherParentsOrUnclickableTargetsIntoTheSameRule() {
        val pkg = "com.baidu.netdisk"
        val root = Node("root", pkg = pkg)
        val unrelated = root.add(Node("other", id = "$pkg:id/content", pkg = pkg))
        val button = unrelated.add(Node("button", "跳过 2", pkg = pkg))
        val rules = netdiskRules()
        fun matches(rule: Rule) = queryLiveRuleTargets(rule, OwnedLiveNodeAdapter(root, Backend(), pkg, 7),
            preserveLegacyTargets = true, fastQuery = true).targets.map { it.source }
        assertTrue(matches(rules[0]).isEmpty())
        assertEquals(listOf(button), matches(rules[1]))
        button.clickable = false
        assertTrue(matches(rules[1]).isEmpty())
    }

    @Test fun netdiskIndexRefusesForeignOrDetachedNodesAndPropagatesReadFailures() {
        val pkg = "com.baidu.netdisk"
        for (mutate in listOf<(Node) -> Unit>({ it.pkg = "other.app" }, { it.window = 8 }, { it.parent = null })) {
            val root = Node("root", pkg = pkg)
            val child = root.add(Node("child", "跳过 2", pkg = pkg))
            mutate(child)
            val backend = Backend().apply { indexed = { _, _ -> listOf(child) } }
            assertThrows(SnapshotQueryIncomplete::class.java) {
                queryLiveRuleTargets(netdiskRules()[1], OwnedLiveNodeAdapter(root, backend, pkg, 7),
                    preserveLegacyTargets = true, fastQuery = true)
            }
        }
        val backend = Backend().apply { indexed = { _, _ -> error("unavailable") } }
        assertThrows(SnapshotQueryIncomplete::class.java) {
            queryLiveRuleTargets(netdiskRules()[0], OwnedLiveNodeAdapter(Node("root", pkg = pkg), backend, pkg, 7),
                preserveLegacyTargets = true, fastQuery = true)
        }
    }

    @Test fun parentChildrenSiblingAndContextFunctionsResolveAgainstOwnedLiveTree() {
        val root = Node("root", "root")
        root.add(Node("ad", "Ad"))
        val button = root.add(Node("skip", "Skip"))
        button.add(Node("nested", "nested"))
        for (source in listOf(
            "[text=\"root\"] > [text=\"Skip\"]",
            "[text=\"Ad\"] + [text=\"Skip\"]",
            "[text=\"Skip\"][parent.getChild(0).text=\"Ad\"]",
            "[text=\"Skip\"][index=1][depth=1]",
            "[text=\"nested\"] <<n [text=\"root\"]"
        )) {
            val slow = adapter(root).findAll(compile(source), false).map { it.source.key }
            assertEquals(source, slow, adapter(root).findAll(compile(source), true).map { it.source.key })
            assertFalse(source, slow.isEmpty())
        }
    }

    @Test fun nullableChildSlotAndBrokenParentChainAreIncompleteInsteadOfMisses() {
        val root = Node("root")
        root.children.add(null)
        assertThrows(SnapshotQueryIncomplete::class.java) {
            adapter(root).findAll(compile("[text=\"missing\"]"), false)
        }
        val detached = Node("detached", "Skip")
        val backend = Backend().also { it.indexed = { _, _ -> listOf(detached) } }
        assertThrows(SnapshotQueryIncomplete::class.java) {
            adapter(Node("valid-root"), backend).findAll(compile("[text=\"Skip\"]"), true)
        }
    }

    @Test fun foreignWindowPackageSiblingRootAndParentCycleCannotEscapeQueryOwnership() {
        for (mutate in listOf<(Node) -> Unit>(
            { it.window = 8 }, { it.pkg = "foreign" },
            { it.parent = Node("other-root") }, { it.parent = it }
        )) {
            val root = Node("root")
            val candidate = root.add(Node("candidate", "Skip"))
            mutate(candidate)
            val backend = Backend().also { it.indexed = { _, _ -> listOf(candidate) } }
            assertThrows(SnapshotQueryIncomplete::class.java) {
                adapter(root, backend).findAll(compile("[text=\"Skip\"]"), true)
            }
        }
    }

    @Test fun sourceMustBeConfirmedWindowRootAndSystemFailureStaysIncomplete() {
        val outer = Node("outer")
        val subtree = outer.add(Node("subtree"))
        assertThrows(SnapshotQueryIncomplete::class.java) { adapter(subtree) }
        val backend = Backend().also { it.indexed = { _, _ -> error("binder 查询失败") } }
        assertThrows(SnapshotQueryIncomplete::class.java) {
            adapter(outer, backend).findAll(compile("[text=\"Skip\"]"), true)
        }
    }

    @Test fun propertyReadsRemainFrozenThroughoutTheSameQuerySession() {
        val root = Node("root")
        val button = root.add(Node("skip", "Skip"))
        val backend = Backend()
        val live = adapter(root, backend)
        val wrapped = live.findAll(compile("[text=\"Skip\"]"), true).single()
        button.text = "Changed"
        assertEquals("Skip", live.getAttr(wrapped, "text"))
        assertEquals("Skip", live.getAttr(wrapped, "text"))
        assertEquals(1, backend.attributes["skip" to "text"])
    }

    @Test fun boundsReadTogetherRemainConsistentAcrossSelectorsAndExport() {
        val root = Node("root")
        val button = root.add(Node("skip", "Skip", rect = intArrayOf(10, 20, 90, 100)))
        val backend = Backend()
        val live = adapter(root, backend)
        val wrapped = live.findAll(compile("[text=\"Skip\"][width=80]"), true).single()
        button.rect = intArrayOf(30, 40, 150, 180)
        assertEquals(10, live.getAttr(wrapped, "left"))
        assertEquals(90, live.getAttr(wrapped, "right"))
        assertEquals(80, live.getAttr(wrapped, "height"))
        assertEquals(1, backend.boundsReads)
    }

    @Test fun wholeRuleContextsExclusionsAndActionSelectorShareOneWindowDomain() {
        val root = Node("root")
        val panel = root.add(Node("panel", "Ad"))
        val trigger = panel.add(Node("trigger", "Skip"))
        val close = root.add(Node("close", "Close"))
        root.add(Node("any", "Allowed"))
        val rule = rule(contexts = listOf("[text=\"Ad\"]"), any = listOf("[text=\"Absent\"]", "[text=\"Allowed\"]"),
            excluded = listOf("[text=\"Blocked\"]"), action = "[text=\"Close\"]", matchRoot = true)
        val result = queryLiveRuleTargets(rule, adapter(root))
        assertEquals(listOf(trigger), result.matched.map { it.source })
        assertEquals(listOf(close), result.targets.map { it.source })
        assertTrue(result.actionSelectorResolved)
        root.add(Node("blocked", "Blocked"))
        assertTrue(queryLiveRuleTargets(rule, adapter(root)).targets.isEmpty())
    }

    @Test fun missingAnyOrRequiredContextAndTargetExclusionPreventDispatch() {
        val root = Node("root")
        root.add(Node("skip", "Skip"))
        for (rule in listOf(rule(contexts = listOf("[text=\"Ad\"]")),
            rule(any = listOf("[text=\"Allowed\"]")), rule(targetExcluded = "[text=\"Skip\"]"))) {
            assertTrue(queryLiveRuleTargets(rule, adapter(root)).targets.isEmpty())
        }
    }

    @Test fun nativeExcludeHitAnywhereInWindowRejectsAndPrimarySelectsOnlyFirst() {
        val root = Node("root")
        val first = root.add(Node("first", "Skip"))
        root.add(Node("second", "Skip"))
        root.add(Node("excluded", "Blocked"))
        assertEquals(listOf(first), queryLiveRuleTargets(rule(), adapter(root)).targets.map { it.source })
        assertTrue(queryLiveRuleTargets(rule(targetExcluded = "[text=\"Blocked\"]"), adapter(root)).targets.isEmpty())
    }

    @Test fun missingActionNeverFallsBackToTriggerAndInvalidActionIsIncomplete() {
        val root = Node("root")
        root.add(Node("skip", "Skip"))
        assertTrue(queryLiveRuleTargets(rule(action = "[text=\"Close\"]"), adapter(root)).targets.isEmpty())
        assertThrows(SnapshotQueryIncomplete::class.java) {
            queryLiveRuleTargets(rule(action = "[text="), adapter(root))
        }
    }

    @Test fun unknownExclusionAndNegatedDescendantCannotBecomeSuccessfulAbsence() {
        val root = Node("root")
        root.add(Node("skip", "Skip"))
        root.children.add(null)
        assertThrows(SnapshotQueryIncomplete::class.java) {
            queryLiveRuleTargets(rule(fast = false, excluded = listOf("[text=\"Blocked\"]")), adapter(root))
        }
        assertThrows(SnapshotQueryIncomplete::class.java) {
            adapter(root).findAll(compile("!([text=\"Blocked\"] <<n [parent=null])"), false)
        }
    }

    @Test fun firstResultQueryDoesNotRunLaterSystemQueries() {
        val root = Node("root")
        val first = root.add(Node("first", "Skip", "app:id/close"))
        val backend = Backend().also { it.indexed = { _, query ->
            if (query is FastQuery.Id) error("不应执行后续索引")
            listOf(first)
        } }
        val live = adapter(root, backend)
        assertSame(first, live.getFastQueryDescendants(live.root, listOf(
            FastQuery.Text("Skip", CompareOperator.Equal), FastQuery.Id("app:id/close")
        )).first().source)
        assertEquals(1, backend.queries.size)
        assertEquals(0, backend.childReads)
    }

    @Test fun detachedOrReparentedCandidateCannotPassFinalConsistencyCheck() {
        val root = Node("root")
        val button = root.add(Node("skip", "Skip"))
        val live = adapter(root)
        live.findAll(compile("[text=\"Skip\"]"), true)
        button.parent = Node("different-root")
        assertThrows(SnapshotQueryIncomplete::class.java) { live.ensureConsistent() }
    }

    @Test fun missingSiblingSlotAndWrongChildBacklinkCannotProveRelations() {
        val root = Node("root")
        root.children.add(null)
        val button = root.add(Node("skip", "Skip"))
        assertThrows(SnapshotQueryIncomplete::class.java) {
            adapter(root).findAll(compile("[text=\"Ad\"] + [text=\"Skip\"]"), true)
        }
        root.children[0] = Node("ad", "Ad").also { it.parent = button }
        assertThrows(SnapshotQueryIncomplete::class.java) {
            adapter(root).findAll(compile("[text=\"Skip\"][index=1]"), true)
        }
    }

    @Test fun nodeBudgetExhaustionCannotBecomeWindowMiss() {
        val root = Node("root")
        root.add(Node("first", "Skip"))
        root.add(Node("second", "Skip"))
        val live = OwnedLiveNodeAdapter(root, Backend(), "app", 7, nodeLimit = 2)
        assertThrows(SnapshotQueryIncomplete::class.java) {
            live.findAll(compile("[text=\"Skip\"]"), true)
        }
    }

    @Test fun qqOriginalSelectorsUseVerifiedToolbarStateInsteadOfImageCheckboxes() {
        val pkg = "com.tencent.mobileqq"
        val loaded = GkdNativeLoader.load(java.io.File("src/main/assets/rules_features.json5").readText())
        val rules = loaded.byApp.getValue(pkg).associateBy { it.key }
        val root = Node("root", pkg = pkg, clickable = false)
        val toolbar = root.add(Node("toolbar", pkg = pkg, cls = "android.view.ViewGroup", clickable = false))
        val original = toolbar.add(Node("original", pkg = pkg, cls = "android.widget.CheckBox"))
        toolbar.add(Node("label", text = "原图", pkg = pkg, cls = "android.widget.TextView"))
        val send = toolbar.add(Node("send", text = "发送", pkg = pkg, cls = "android.widget.Button", enabled = false))
        fun hit(key: Int): List<Node> = queryLiveRuleTargets(rules.getValue(key),
            OwnedLiveNodeAdapter(root, Backend(), pkg, 7)).targets.map { it.source }
        assertTrue(hit(0).isEmpty())
        assertEquals(listOf(original), hit(1))
        send.text = "发送(1)"; send.enabled = true
        assertEquals(listOf(original), hit(0))
        assertEquals(listOf(original), hit(2))
        assertTrue(hit(1).isEmpty())
        original.checked = true
        assertTrue(hit(0).isEmpty())
        assertTrue(hit(2).isEmpty())
        send.text = "发送"; send.enabled = false
        assertEquals(listOf(original), hit(1))
    }

    @Test fun rootOnlySelectorAndMatchRootFlagDoNotInventOrRestrictChildDomains() {
        val root = Node("root")
        val button = root.add(Node("skip", "Skip"))
        assertEquals(listOf(button), queryLiveRuleTargets(rule(matchRoot = true), adapter(root)).targets.map { it.source })
        val live = adapter(root)
        assertSame(live.root, live.findAll(compile("[parent=null]"), true).single())
        assertNull(live.getParent(live.root))
    }
}
