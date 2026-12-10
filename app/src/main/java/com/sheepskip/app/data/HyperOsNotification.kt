package com.sheepskip.app.data

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Capability and template data; framework access stays in FluidCloudNotification. */
internal data class HyperOsNotificationSupport(
    val isXiaomiSystem: Boolean,
    val focusProtocol: Int? = null,
    val supportsIsland: Boolean? = null,
    val canShowFocus: Boolean? = null,
) {
    // An unknown probe must not disable a ROM that can consume the XA template.
    val useFocusTemplate: Boolean
        get() = isXiaomiSystem && (focusProtocol == null || focusProtocol >= 2)
    val includeIsland: Boolean
        get() = useFocusTemplate && supportsIsland != false && focusProtocol != 2
}

internal object HyperOsNotification {
    fun isXiaomiSystem(hyperOsVersion: String?, miuiVersion: String?, protocol: Int?,
        canShowFocus: Boolean?): Boolean =
        !hyperOsVersion.isNullOrBlank() || !miuiVersion.isNullOrBlank() ||
            (protocol ?: 0) > 0 || canShowFocus != null

    /** HyperOS 焦点通知 / 超级岛参数（param_v2）。 */
    fun parameters(appName: String, text: String, durationSeconds: Int, includeIsland: Boolean): String {
        val content = text.ifBlank { appName }
        val shortTitle = content.take(4)
        val picInfo = buildJsonObject {
            put("type", 1)
            put("pic", "miui.focus.pic_imageText")
        }
        return buildJsonObject {
            put("param_v2", buildJsonObject {
                // Template protocol 1 is distinct from the system OS1/OS2/OS3 probe.
                put("protocol", 1)
                put("business", "sheepskip_action_tip")
                put("timeout", maxOf(1, (durationSeconds + 59) / 60))
                put("updatable", true)
                put("islandFirstFloat", true)
                put("enableFloat", true)
                put("ticker", content.take(16))
                put("tickerPic", "miui.focus.pic_ticker")
                put("aodTitle", shortTitle)
                put("aodPic", "miui.focus.pic_aod")
                if (includeIsland) put("param_island", buildJsonObject {
                    put("islandProperty", 1)
                    put("islandTimeout", durationSeconds)
                    put("bigIslandArea", buildJsonObject {
                        put("imageTextInfoLeft", buildJsonObject {
                            put("type", 1)
                            put("picInfo", picInfo)
                            put("textInfo", buildJsonObject {
                                put("title", shortTitle)
                                put("content", content.take(4))
                                put("useHighLight", false)
                            })
                        })
                        put("textInfo", buildJsonObject {
                            put("title", content.take(4))
                            put("content", content.take(8))
                        })
                    })
                    put("smallIslandArea", buildJsonObject { put("picInfo", picInfo) })
                })
                put("baseInfo", buildJsonObject {
                    put("title", appName)
                    put("content", content.take(32))
                    put("type", 1)
                })
            })
        }.toString()
    }
}
