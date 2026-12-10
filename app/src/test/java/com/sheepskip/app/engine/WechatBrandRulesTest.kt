package com.sheepskip.app.engine

import android.graphics.Rect
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import sun.misc.Unsafe

class WechatBrandRulesTest {
    private val models = GkdRuleDocument.load(GkdRuleDocument.parse(File("src/main/assets/rules_brand.json").readText()), RuleSource.GKD)
        .models.filter { it.pkg == "com.tencent.mm" }.associateBy { it.id }
    private val rules = models.mapValues { GkdRuleDocument.parse(it.value.nativeRuleJson!!) }

    @Test fun momentsTwoStepPathDoesNotRequireAnIntermediateCloseOrReasonTitle() {
        val tag = rule("brand_wxmp_moment_ad_tag")
        val direct = rule("brand_wxmp_moment_ad_direct")
        assertEquals(listOf("广告"), targets(tag, "广告"))
        assertEquals(listOf("直接关闭"), targets(direct, "直接关闭"))
        assertTrue(direct.contextSelectors.isEmpty())
        assertNull(rules.getValue(direct.id)["p"])
        assertNull(rules.getValue(direct.id)["preKeys"])
        assertEquals(snsActivities, activities("brand_wxmp_moment_ad_tag"))
        assertEquals(snsActivities, activities("brand_wxmp_moment_ad_direct"))
    }

    @Test fun momentsThreeStepPathKeepsTheExactIntermediateAndFinalLabels() {
        val close = rule("brand_wxmp_moment_ad_close")
        val direct = rule("brand_wxmp_moment_ad_direct")
        assertEquals(listOf("关闭该广告"), targets(close, "关闭该广告"))
        assertTrue(targets(close, "关闭广告", "关闭该广告的原因").isEmpty())
        assertEquals(listOf("直接关闭"), targets(direct, "关闭该广告的原因", "直接关闭"))
        assertTrue(targets(direct, "确认", "直接关闭后返回").isEmpty())
        assertEquals(snsActivities, activities("brand_wxmp_moment_ad_close"))
    }

    @Test fun observedDialogRequiresBothItsOwnContainerAndVisibleReasonContext() {
        val id = "brand_wxmp_moment_ad_direct_dialog"
        val dialog = rule(id)
        assertEquals(listOf(".ui.widget.dialog.f4"), activities(id))
        assertEquals(listOf("直接关闭"), targets(dialog, "关闭该广告的原因", "直接关闭"))
        assertTrue(targets(dialog, "直接关闭").isEmpty())
        assertTrue(targets(dialog, "其它关闭原因", "直接关闭").isEmpty())
        assertTrue(targets(dialog, "关闭该广告的原因", "确认").isEmpty())
        assertTrue(targets(dialog, "关闭该广告的原因", "直接关闭", hidden = "关闭该广告的原因").isEmpty())
        assertTrue(targets(dialog, "关闭该广告的原因", "直接关闭", hidden = "直接关闭").isEmpty())
        assertEquals(ActionKind.CLICK_CENTER, dialog.actionKind)
        assertEquals(4, dialog.actionMax)
    }

    @Test fun articleUsesOnlyItsObservedWebContainersAndExactCloseLabel() {
        val tag = rule("brand_wxmp_article_ad_tag")
        val close = rule("brand_wxmp_article_ad_close")
        val disinterest = rule("brand_wxmp_article_ad_disinterest")
        val articleRules = listOf(tag.id, close.id, disinterest.id)
        for (id in articleRules) {
            assertEquals(listOf(
                ".plugin.brandservice.ui.timeline.preload.ui.TmplWebViewMMUI",
                ".plugin.brandservice.ui.timeline.preload.ui.TmplWebView"
            ), activities(id))
            assertEquals("4", rules.getValue(id).getValue("actionMaximum").jsonPrimitive.content)
            assertEquals("分段广告-公众号评论广告", models.getValue(id).groupName)
            assertNull(rules.getValue(id)["gn"])
        }
        assertEquals(23501, rules.getValue(tag.id).getValue("key").jsonPrimitive.content.toInt())
        assertEquals(listOf(23501), rules.getValue(disinterest.id).getValue("preKeys").jsonArray.map { it.jsonPrimitive.content.toInt() })
        assertEquals(listOf("广告"), targets(tag, "广告"))
        assertEquals(listOf("关闭此广告"), targets(close, "关闭此广告"))
        assertTrue(targets(close, "关闭该广告", "关闭广告", "关闭此广告的原因").isEmpty())
        assertEquals(listOf("我不感兴趣"), targets(disinterest, "我不感兴趣"))
        assertTrue(targets(disinterest, "我不感兴趣的文章", "不感兴趣").isEmpty())
    }

    private fun activities(id: String) = models.getValue(id).activityIds.orEmpty()

    private fun rule(id: String): Rule = models.getValue(id).apply { compile(); assertTrue(id, valid) }

    private fun targets(rule: Rule, vararg labels: String, hidden: String? = null): List<String> {
        val root = node(null, count = labels.size)
        labels.forEachIndexed { index, text -> root.children.add(node(text, root, index, text != hidden)) }
        val candidates = GkdMatcher.findAll(checkNotNull(rule.compiled), root)
        return rule.matchingTreeTargets(candidates) { GkdMatcher.findAll(it, root) }.mapNotNull { it.text }
    }

    private fun node(text: String?, parent: NodeSnap? = null, index: Int = 0, visible: Boolean = true, count: Int = 0) = NodeSnap(
        parent, index, "android.widget.TextView", text, null, null,
        false, false, false, false, true, false, false, visible, unusedBounds, null, count
    )

    private companion object {
        val snsActivities = listOf(".plugin.sns.ui.SnsTimeLineUI", ".plugin.sns.ui.improve.ImproveSnsTimelineUI")
        val unusedBounds: Rect by lazy {
            val field = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
            (field.get(null) as Unsafe).allocateInstance(Rect::class.java) as Rect
        }
    }
}
