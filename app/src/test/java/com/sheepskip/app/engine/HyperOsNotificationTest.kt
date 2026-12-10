package com.sheepskip.app.engine

import com.sheepskip.app.data.HyperOsNotification
import com.sheepskip.app.data.HyperOsNotificationSupport
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class HyperOsNotificationTest {
    @Test fun systemDetectionUsesRomCapabilitiesRatherThanPhoneBrandOrAndroidVersion() {
        assertTrue(HyperOsNotification.isXiaomiSystem("OS3.0", null, null, null))
        assertTrue(HyperOsNotification.isXiaomiSystem(null, "V14", null, null))
        assertTrue(HyperOsNotification.isXiaomiSystem(null, null, 3, null))
        assertTrue(HyperOsNotification.isXiaomiSystem(null, null, null, false))
        assertFalse(HyperOsNotification.isXiaomiSystem(null, null, 0, null))
    }

    @Test fun os3AndNewerUseIslandWhileOs2UsesFocusAndOs1FallsBack() {
        for (version in listOf(3, 4)) {
            val support = HyperOsNotificationSupport(true, version, true, true)
            assertTrue(support.useFocusTemplate)
            assertTrue(support.includeIsland)
        }
        val os2 = HyperOsNotificationSupport(true, 2, true, true)
        assertTrue(os2.useFocusTemplate)
        assertFalse(os2.includeIsland)
        assertFalse(HyperOsNotificationSupport(true, 1).useFocusTemplate)
        assertFalse(HyperOsNotificationSupport(false, 3, true).useFocusTemplate)
    }

    @Test fun unsupportedDeviceAndUnknownProbesRemainDifferent() {
        assertFalse(HyperOsNotificationSupport(true, 3, false).includeIsland)
        // Hidden API failure must not be mistaken for a negative feature value.
        assertTrue(HyperOsNotificationSupport(true, 3, null).includeIsland)
        assertTrue(HyperOsNotificationSupport(true).includeIsland)
        // A denied permission is diagnostic, not an excuse to suppress ordinary notifications.
        assertTrue(HyperOsNotificationSupport(true, 3, true, false).useFocusTemplate)
    }

    private fun parameters(text: String = "翻篇吧", island: Boolean = true) = Json.parseToJsonElement(
        HyperOsNotification.parameters("牛跳跳", text, 8, island)).jsonObject["param_v2"]!!.jsonObject

    @Test fun islandAndFocusTimeoutsUseTheirOwnUnitsAndTemplateProtocolIsNotOsVersion() {
        val p = parameters()
        assertEquals(1, p["protocol"]!!.jsonPrimitive.int)
        assertEquals(1, p["timeout"]!!.jsonPrimitive.int)
        assertEquals(8, p["param_island"]!!.jsonObject["islandTimeout"]!!.jsonPrimitive.int)
        assertEquals("sheepskip_action_tip", p["business"]!!.jsonPrimitive.content)
        assertTrue(p["param_island"]!!.jsonObject.containsKey("bigIslandArea"))
        assertTrue(p["param_island"]!!.jsonObject.containsKey("smallIslandArea"))
    }

    @Test fun os2RetainsTickerButDoesNotClaimAnIsland() {
        val p = parameters(island = false)
        assertFalse(p.containsKey("param_island"))
        assertEquals("翻篇吧", p["ticker"]!!.jsonPrimitive.content)
        assertEquals("miui.focus.pic_ticker", p["tickerPic"]!!.jsonPrimitive.content)
    }

    @Test fun userTextIsEscapedBoundedAndEveryImageReferenceMatchesItsBundleKey() {
        val text = "提示\"\n\\".repeat(400)
        val p = parameters(text)
        assertTrue(p["ticker"]!!.jsonPrimitive.content.length <= 16)
        assertTrue(p["baseInfo"]!!.jsonObject["content"]!!.jsonPrimitive.content.length <= 32)
        val encoded = HyperOsNotification.parameters("牛跳跳", text, 8, true)
        assertTrue(encoded.toByteArray(Charsets.UTF_8).size < 3072)
        val area = p["param_island"]!!.jsonObject
        val picture = area["smallIslandArea"]!!.jsonObject["picInfo"]!!.jsonObject
        assertEquals("miui.focus.pic_imageText", picture["pic"]!!.jsonPrimitive.content)
        assertEquals("miui.focus.pic_aod", p["aodPic"]!!.jsonPrimitive.content)
        assertEquals("牛跳跳", parameters("")["ticker"]!!.jsonPrimitive.content)
    }
}
