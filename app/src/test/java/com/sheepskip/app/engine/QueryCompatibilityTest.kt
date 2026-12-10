package com.sheepskip.app.engine

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import li.gkd.selector.FastQuery
import li.gkd.selector.MatchOptions
import li.gkd.selector.property.CompareOperator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe

class QueryCompatibilityTest {
    private val adapter = GkdNodeAdapter()

    @Test fun startupReadsReuseOnlyTheVerifiedWindowRootFromThisPass() {
        val known = Any()
        val other = Any()
        var reads = 0
        val read = { reads++; other }
        assertSame(known, readScanWindowRoot(12, 12, known, read))
        assertEquals(0, reads)
        assertSame(other, readScanWindowRoot(13, 12, known, read))
        assertSame(other, readScanWindowRoot(12, null, known, read))
        assertSame(other, readScanWindowRoot(-1, -1, known, read))
        assertEquals(3, reads)
        assertNull(readScanWindowRoot(13, 12, known) { null })
    }

    @Test fun startupSingleWindowProofRejectsTwoApplicationWindowsInEitherOrder() {
        data class Window(val id: Int, val application: Boolean)
        val overlay = Window(9, false)
        val primary = Window(12, true)
        val second = Window(13, true)
        fun permitted(windows: List<Window>, id: Int? = 12) =
            hasSingleScanWindow(windows, id, Window::application, Window::id)
        assertTrue(permitted(listOf(overlay, primary)))
        assertFalse(permitted(listOf(primary, second, overlay)))
        assertFalse(permitted(listOf(second, primary)))
        assertFalse(permitted(listOf(overlay, second)))
        assertFalse(permitted(listOf(overlay)))
        assertFalse(permitted(listOf(primary), null))
        assertFalse(permitted(listOf(primary), -1))
    }

    @Test fun rootAndOrdinalAccessRequireWindowTreeEvenWhenNested() {
        val simple = compile("[text=\"parent=null; depth=0; index=0\"]")
        assertFalse(LocalQuerySafety.requiresFullTree(simple))
        assertTrue(LocalQuerySafety.requiresFullTree(simple, matchRoot = true))

        val rootOnly = compile("[null=parent]")
        assertTrue(rootOnly.isMatchRoot)
        assertTrue(LocalQuerySafety.requiresFullTree(rootOnly))
        for (source in listOf(
            "[text=\"target\" || null=parent]",
            "[parent=null] > [text=\"target\"]",
            "[getPrev(0).parent.depth=1]",
            "[current.index=2]"
        )) {
            assertTrue(source, LocalQuerySafety.requiresFullTree(compile(source)))
        }
    }

    @Test fun abbreviatedParentChainDoesNotInventRootDepthOrIndex() {
        val truncated = node("truncated", index = -1, count = 1, local = true, parentsComplete = false)
        val anchor = node("anchor", truncated, 0)
        val simple = compile("[text=\"anchor\"]")
        val ancestor = compile("[text=\"truncated\"] > [text=\"anchor\"]")

        assertThrows(SnapshotQueryIncomplete::class.java) { adapter.getRoot(anchor) }
        assertThrows(SnapshotQueryIncomplete::class.java) { adapter.getAttr(anchor, "depth") }
        assertThrows(SnapshotQueryIncomplete::class.java) { adapter.getAttr(truncated, "index") }
        assertThrows(SnapshotQueryIncomplete::class.java) {
            GkdMatcher.matchSelf(compile("[parent=null]"), truncated)
        }
        assertFalse(LocalQuerySafety.requiresFullTree(simple, node = anchor))
        assertTrue(LocalQuerySafety.requiresFullTree(ancestor, node = anchor))
        assertSame(anchor, GkdMatcher.matchSelf(simple, anchor))
    }

    @Test fun sparseChildSlotsDoNotMoveKnownSiblingsOrPretendToBeNull() {
        val parent = node("parent", count = 5, local = true, childrenComplete = false)
        val anchor = node("anchor", parent, 0)
        val sibling = node("sibling", parent, 2)
        val unrelated = node("unrelated", parent, 4)

        assertSame(parent, adapter.getParent(sibling))
        assertEquals(5, adapter.getChildCount(parent))
        assertEquals(2, adapter.getAttr(sibling, "index"))
        assertSame(unrelated, adapter.getChild(parent, 4))
        assertSame(sibling, adapter.getInvoke(parent, "getChild", listOf(2)))
        assertThrows(SnapshotQueryIncomplete::class.java) { adapter.getChild(parent, 1) }
        assertNull(adapter.getChild(parent, 5))
        assertNull(anchor.nextSibling())
        assertNull(sibling.prevSibling())

        assertSame(anchor, GkdMatcher.matchSelf(compile("[text=\"sibling\"] -2 [text=\"anchor\"]"), anchor))
        assertNull(GkdMatcher.matchSelf(compile("[text=\"sibling\"] < [text=\"anchor\"]"), anchor))
        for (source in listOf(
            "[text=\"sibling\"] - [text=\"anchor\"]",
            "[getChild(1)=null]"
        )) {
            assertThrows(source, SnapshotQueryIncomplete::class.java) {
                GkdMatcher.matchSelf(compile(source), if (source.startsWith("[getChild")) parent else anchor)
            }
        }
    }

    @Test fun descendantTraversalRejectsUnknownFlattenedOffsets() {
        val root = node("root", count = 2, local = true)
        node("first", root, 0, count = 1, childrenComplete = false)
        node("second", root, 1)
        val selector = compile("[text=\"second\"] <<2 [text=\"root\"]")
        assertTrue(LocalQuerySafety.requiresFullTree(selector, node = root))
        for (fastQuery in listOf(false, true)) {
            assertThrows(SnapshotQueryIncomplete::class.java) {
                GkdMatcher.matchSelf(selector, root, fastQuery)
            }
        }
    }

    @Test fun wholeTreeKeepsRootAndDepthAndWalksKnownChildren() {
        val root = node("root", count = 2)
        val sibling = node("sibling", root, 0)
        val anchor = node("anchor", root, 1)
        assertSame(root, adapter.getRoot(anchor))
        assertEquals(1, adapter.getAttr(anchor, "depth"))
        assertEquals(listOf(root), GkdMatcher.findAll(compile("[parent=null]"), root))
        assertEquals(listOf(sibling, anchor), GkdMatcher.findAll(compile("[depth=1]"), root))
    }

    @Test fun localMissCannotProveWindowExclusionsOrContext() {
        val window = node("window", count = 2, local = true)
        val anchor = node("anchor", window, 0)
        val excluded = node("excluded", window, 1)
        val selector = compile("[text=\"excluded\"]")

        assertTrue(GkdMatcher.findAll(selector, anchor).isEmpty())
        assertEquals(listOf(excluded), GkdMatcher.findAll(selector, window))
        assertFalse(LocalQuerySafety.requiresFullTree(selector, node = anchor))
        assertTrue(LocalQuerySafety.requiresFullTree(selector, node = anchor, requiresCompleteScope = true))
        assertTrue(LocalQuerySafety.requiresFullTree(selector, requiresCompleteScope = true))
    }

    @Test fun queryDoesNotClimbOutsideAnchorScopeWithoutWindowRootSelection() {
        val window = node("window", count = 2)
        val anchor = node("anchor", window, 0, count = 1)
        val child = node("inside", anchor, 0)
        val outside = node("outside", window, 1)
        val outsideSelector = compile("[text=\"outside\"]")
        assertEquals(listOf(child), GkdMatcher.findAll(compile("[text=\"inside\"]"), anchor))
        assertTrue(GkdMatcher.findAll(outsideSelector, anchor).isEmpty())
        assertTrue(LocalQuerySafety.requiresFullTree(outsideSelector, matchRoot = true, node = anchor))
        assertEquals(listOf(outside), GkdMatcher.findAll(outsideSelector, window))
    }

    @Test fun completeSnapshotFastQueriesMatchTraversalForIdsTextAndRelations() {
        val root = node("root", count = 3)
        val ad = node("ad", root, 0, viewId = "app:id/ad")
        val button = node("Skip 5", root, 1, viewId = "app:id/skip", count = 1)
        node("nested", button, 0, viewId = "app:id/nested")
        node("Skip 2", root, 2, viewId = "app:id/other")
        for (source in listOf(
            "[text=\"Skip 5\"]", "[text^=\"Skip\"]", "[text*=\"ip\"]", "[text$=\"2\"]",
            "[id=\"app:id/skip\"]", "[vid=\"skip\"]", "[text=\"root\"]",
            "[id=\"app:id/ad\"] + [vid=\"skip\"]",
            "[text=\"nested\"] <<n [text=\"root\"]",
            "[text=\"root\"] > [text=\"Skip 5\"]",
            "([text^=\"Skip\"]) && !([id=\"app:id/other\"])",
            "[text=\"missing\"]"
        )) {
            val selector = compile(source)
            assertEquals(source, GkdMatcher.findAll(selector, root, false), GkdMatcher.findAll(selector, root, true))
            assertSame(GkdMatcher.findFirst(selector, root, false), GkdMatcher.findFirst(selector, root, true))
        }
        val sels = listOf(compile("[vid=\"skip\"]"), compile("[text=\"ad\"]"))
        val slow = SelectorMatcher.findAllBatch(sels, root, false)
        val fast = SelectorMatcher.findAllBatch(sels, root, true)
        sels.forEach { assertEquals(slow[it], fast[it]) }
        assertEquals(listOf(button), fast[sels[0]])
        assertEquals(listOf(ad), fast[sels[1]])
    }

    @Test fun fastQueryCandidatesExcludeSelfAndDeduplicateTheUnion() {
        val root = node("Skip", count = 2, viewId = "app:id/skip")
        val first = node("Skip", root, 0, viewId = "app:id/skip")
        val second = node("Skip now", root, 1, viewId = "app:id/skip")
        val queries = listOf(FastQuery.Id("app:id/skip"), FastQuery.Vid("skip"),
            FastQuery.Text("Skip", CompareOperator.Start), FastQuery.Id("app:id/skip"))
        assertEquals(listOf(first, second), adapter.getFastQueryDescendants(root, queries).toList())
        assertEquals(listOf(root, first, second), GkdMatcher.findAll(compile("[vid=\"skip\"]"), root, true))
    }

    @Test fun matchOptionsEnableOnlyTheRequestedSystemCandidateQuery() {
        val rootInfo = unusedInfo()
        val childInfo = unusedInfo()
        val root = node("root", count = 1, info = rootInfo)
        val child = node("Skip", root, 0, info = childInfo, viewId = "app:id/skip")
        val calls = arrayListOf<FastQuery>()
        val queryingAdapter = GkdNodeAdapter { source, query ->
            assertSame(rootInfo, source)
            calls.add(query)
            listOf(rootInfo, childInfo, childInfo)
        }
        val text = compile("[text=\"Skip\"]")
        assertEquals(listOf(child), queryingAdapter.querySelectorAll(root, text, MatchOptions(fastQuery = false)))
        assertTrue(calls.isEmpty())
        assertEquals(listOf(child), queryingAdapter.querySelectorAll(root, text, MatchOptions(fastQuery = true)))
        assertEquals(listOf(FastQuery.Text("Skip", CompareOperator.Equal)), calls)
        for (selector in listOf(compile("[id=\"app:id/skip\"]"), compile("[vid=\"skip\"]"))) {
            assertEquals(listOf(child), queryingAdapter.querySelectorAll(root, selector, MatchOptions(fastQuery = true)))
        }
        assertTrue(calls.any { it is FastQuery.Id })
        assertTrue(calls.any { it is FastQuery.Vid })
    }

    @Test fun snapshotIndexCompletesSystemMissesAndRejectsDescriptionOnlyFalsePositives() {
        val sourceInfo = unusedInfo()
        val descriptionInfo = unusedInfo()
        val root = node("root", count = 2, info = sourceInfo)
        val target = node("Skip", root, 0)
        node("different", root, 1, desc = "Skip", info = descriptionInfo)
        val queryingAdapter = GkdNodeAdapter { _, _ -> listOf(descriptionInfo) }
        val selector = compile("[text=\"Skip\"]")
        assertEquals(listOf(target), queryingAdapter.querySelectorAll(root, selector, MatchOptions(fastQuery = true)))
    }

    @Test fun unknownSystemCandidatesAndSystemFailuresRequireFreshSnapshot() {
        val root = node("root", info = unusedInfo())
        val selector = compile("[text=\"Skip\"]")
        val unknown = GkdNodeAdapter { _, _ -> listOf(unusedInfo()) }
        assertThrows(SnapshotQueryIncomplete::class.java) {
            unknown.querySelectorAll(root, selector, MatchOptions(fastQuery = true))
        }
        val failed = GkdNodeAdapter { _, _ -> throw IllegalStateException("system unavailable") }
        assertThrows(SnapshotQueryIncomplete::class.java) {
            failed.querySelectorAll(root, selector, MatchOptions(fastQuery = true))
        }
    }

    @Test fun matcherRetriesSnapshotTraversalWhenSystemQueryCannotRun() {
        // Android 本地存根的系统查询抛错；matcher 必须同快照回退，不能丢掉已知命中。
        val root = node("root", count = 1, info = unusedInfo())
        val target = node("Skip", root, 0)
        val selector = compile("[text=\"Skip\"]")
        assertEquals(listOf(target), GkdMatcher.findAll(selector, root, fastQuery = true))
        assertEquals(listOf(target), GkdMatcher.findAll(selector, root, fastQuery = false))
        assertTrue(GkdMatcher.findAll(compile("[text=\"excluded\"]"), root,
            fastQuery = true, requiresCompleteScope = true).isEmpty())
    }

    @Test fun trimmedWindowKeepsPositiveHitsButStrictScopeAndLocalTreeStayIncomplete() {
        for (local in listOf(false, true)) {
            val root = node("root", count = 2, local = local)
            val button = node("Skip", root, 0)
            node("branch", root, 1, count = 1, childrenComplete = false)
            for (fastQuery in listOf(false, true)) {
                val positive = compile("[text=\"Skip\"]")
                if (local) {
                    assertThrows(SnapshotQueryIncomplete::class.java) { GkdMatcher.findAll(positive, root, fastQuery) }
                    assertThrows(SnapshotQueryIncomplete::class.java) {
                        GkdMatcher.findAllBatch(listOf(positive), root, fastQuery)
                    }
                } else {
                    assertEquals(listOf(button), GkdMatcher.findAll(positive, root, fastQuery))
                    assertEquals(listOf(button), GkdMatcher.findAllBatch(listOf(positive), root, fastQuery)[positive])
                }
                for (source in listOf("[text=\"Skip\"]", "[text=\"excluded\"]")) {
                    assertThrows(SnapshotQueryIncomplete::class.java) {
                        GkdMatcher.findAll(compile(source), root, fastQuery, requiresCompleteScope = true)
                    }
                }
                assertThrows(SnapshotQueryIncomplete::class.java) {
                    GkdMatcher.findAll(compile("!([text=\"excluded\"])"), root, fastQuery)
                }
                assertThrows(SnapshotQueryIncomplete::class.java) {
                    GkdMatcher.matchSelf(compile("[text=\"excluded\"] <<n [text=\"root\"]"), root, fastQuery)
                }
            }
        }
        val local = node("anchor", local = true)
        for (fastQuery in listOf(false, true)) {
            assertTrue(GkdMatcher.findAll(compile("[text=\"excluded\"]"), local, fastQuery).isEmpty())
            assertThrows(SnapshotQueryIncomplete::class.java) {
                SelectorMatcher.findAll(compile("[text=\"excluded\"]"), local, fastQuery, requiresCompleteScope = true)
            }
        }
    }

    @Test fun negatedUnknownRelationshipsRemainIncompleteInBothQueryModes() {
        val parent = node("parent", count = 2, local = true, childrenComplete = false)
        val target = node("Skip", parent, 0)
        for (fastQuery in listOf(false, true)) {
            for (source in listOf(
                "!([text=\"excluded\"] - [text=\"Skip\"])",
                "[getChild(1)=null]", "!([text=\"excluded\"] <<n [text=\"parent\"])"
            )) {
                assertThrows(source, SnapshotQueryIncomplete::class.java) {
                    GkdMatcher.matchSelf(compile(source), if (source.contains("Skip")) target else parent, fastQuery)
                }
            }
        }
    }

    @Test fun eastmoneySplashSelectsOnlyTheActualButtonBesideTheVisibleAd() {
        val pkg = "com.eastmoney.android.berlin"
        val loaded = GkdRuleDocument.load(GkdRuleDocument.parse(java.io.File("src/main/assets/rules_brand.json").readText()), RuleSource.GKD)
        val model = loaded.models.single { it.pkg == pkg }
        val rule = GkdRuleDocument.parse(model.nativeRuleJson!!)
        assertEquals(RuleCategory.SPLASH, model.category)
        assertEquals("click", rule.getValue("action").jsonPrimitive.content)
        assertEquals("$pkg.activity.MainActivity", rule.getValue("activityIds").jsonArray.single().jsonPrimitive.content)
        assertEquals("5000", rule.getValue("matchTime").jsonPrimitive.content)
        assertEquals("1", rule.getValue("actionMaximum").jsonPrimitive.content)
        assertNull(rule["position"])
        val selector = compile(model.matchSelector)

        fun matches(
            label: String,
            id: String = "$pkg:id/btn_skip",
            visible: Boolean = true,
            clickable: Boolean = true,
            adVisible: Boolean = true,
            adSibling: Boolean = true,
        ): Boolean {
            val root = node("root", count = if (adSibling) 2 else 1)
            if (adSibling) {
                root.children.add(NodeSnap(root, 0, "android.widget.ImageView", null, "$pkg:id/adv_img", null,
                    false, false, false, false, true, false, false, adVisible, unusedBounds, null))
            }
            val button = NodeSnap(root, if (adSibling) 1 else 0, "android.widget.Button", label, id, null,
                clickable, false, false, false, true, false, false, visible, unusedBounds, null)
            root.children.add(button)
            return GkdMatcher.matchSelf(selector, button) === button
        }

        assertTrue(matches("跳过"))
        assertTrue(matches("跳过1"))
        assertFalse(matches("跳过片头"))
        assertFalse(matches("立即开户", id = "$pkg:id/btn_jump_ad_page"))
        assertFalse(matches("跳过1", id = "other.app:id/btn_skip"))
        assertFalse(matches("跳过1", visible = false))
        assertFalse(matches("跳过1", clickable = false))
        assertFalse(matches("跳过1", adVisible = false))
        assertFalse(matches("跳过1", adSibling = false))
    }

    @Test fun reportedChildCountAndCompletenessDistinguishEmptyWindowFromAnIncompleteRead() {
        assertTrue(node("empty", count = 0).isConfirmedEmptyWindow())
        assertFalse(node("missing-child", count = 1, childrenComplete = false).isConfirmedEmptyWindow())
        assertFalse(node("unknown", count = -1, childrenComplete = false).isConfirmedEmptyWindow())
        assertFalse(node("incomplete-zero", count = 0, childrenComplete = false).isConfirmedEmptyWindow())
        val populated = node("populated", count = 1)
        node("child", populated)
        assertFalse(populated.isConfirmedEmptyWindow())
    }

    @Test fun firstQueryStopsBeforeUnknownLaterDescendantAndRootOnlyNeverTraverses() {
        val root = node("root", count = 2)
        val first = node("target", root, 0)
        node("later", root, 1, count = -1, local = true, childrenComplete = false)
        assertSame(first, GkdMatcher.findFirst(compile("[text=\"target\"]"), root))
        assertNull(GkdMatcher.findFirst(compile("[parent=null][text=\"missing\"]"), root))
        assertThrows(SnapshotQueryIncomplete::class.java) {
            GkdMatcher.findAll(compile("[text=\"target\"]"), root)
        }
    }

    @Test fun nativeTreeUsesOnlyFirstTargetAndWindowWideExclusionButBrandKeepsLocalFilter() {
        val root = node("root", count = 3)
        val first = node("target", root, 0)
        val second = node("target", root, 1)
        node("excluded", root, 2)
        val native = Rule(id = "native", source = RuleSource.GKD, category = RuleCategory.INAPP,
            pkg = "test.app", matchSelector = "[text=\"target\"]", nativeScopeId = "test-scope")
            .also { it.compile() }
        assertEquals(listOf(first), native.matchingTreeTargets(listOf(first, second)) { GkdMatcher.findAll(it, root) })
        val excludedNative = native.copy(id = "excluded-native", excludeSelector = "[text=\"excluded\"]")
            .also { it.compile() }
        assertTrue(excludedNative.matchingTreeTargets(listOf(first, second)) { GkdMatcher.findAll(it, root) }.isEmpty())
        val legacy = excludedNative.copy(id = "legacy", nativeScopeId = null).also { it.compile() }
        assertEquals(listOf(first, second), legacy.matchingTreeTargets(listOf(first, second)) { GkdMatcher.findAll(it, root) })
    }

    private fun compile(source: String): Selector = checkNotNull(SelectorCache.compile(source)) { source }

    private fun node(
        text: String,
        parent: NodeSnap? = null,
        index: Int = 0,
        count: Int = 0,
        local: Boolean = parent?.isLocalSnapshot ?: false,
        parentsComplete: Boolean = parent?.parentChainComplete ?: true,
        childrenComplete: Boolean = true,
        viewId: String? = null,
        desc: String? = null,
        info: AccessibilityNodeInfo? = null
    ): NodeSnap = NodeSnap(
        parent, index, "android.view.View", text, viewId, desc,
        false, false, false, false, true, false, false, true,
        unusedBounds, info, count
    ).also {
        it.isLocalSnapshot = local
        it.parentChainComplete = parentsComplete
        it.childrenComplete = childrenComplete
        parent?.children?.add(it)
    }

    private companion object {
        private val unsafe: Unsafe by lazy {
            val field = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
            field.get(null) as Unsafe
        }

        // Android 的本地测试存根不执行构造器；结构测试不读取真实边界或调用系统节点方法。
        val unusedBounds: Rect by lazy { unsafe.allocateInstance(Rect::class.java) as Rect }
        fun unusedInfo(): AccessibilityNodeInfo =
            unsafe.allocateInstance(AccessibilityNodeInfo::class.java) as AccessibilityNodeInfo
    }
}
