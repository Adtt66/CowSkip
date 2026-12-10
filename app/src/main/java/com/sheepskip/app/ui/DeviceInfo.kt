package com.sheepskip.app.ui

import android.content.Context
import android.os.Build
import android.util.DisplayMetrics
import kotlin.math.roundToInt

data class DeviceInfo(
    /** 原始型号代号，如 PJD110 */
    val model: String,
    /** 给人看的显示名，如「一加 12 · PJD110」；拿不到市场名时等于 model */
    val label: String,
    val osVersion: String,
    val resolution: String,
    val dpi: Int,
    val refreshHz: Int
)

object Device {

    /** 读取系统属性 (隐藏 API, 失败返回 null) */
    private fun prop(key: String): String? = try {
        val clazz = Class.forName("android.os.SystemProperties")
        val get = clazz.getMethod("get", String::class.java)
        val v = get.invoke(null, key) as? String
        v?.takeIf { it.isNotBlank() && it != "unknown" }
    } catch (_: Throwable) {
        null
    }

    fun read(context: Context): DeviceInfo {
        val metrics: DisplayMetrics = context.resources.displayMetrics
        val w = metrics.widthPixels
        val h = metrics.heightPixels
        val refresh = try {
            (context.display?.refreshRate ?: 60f).roundToInt()
        } catch (_: Throwable) {
            60
        }
        val os = prop("ro.build.version.oplusrom")
            ?: prop("ro.build.oplusrom")
            ?: prop("ro.build.version.opporom")
            ?: prop("ro.build.version.emui")
            ?: "Android ${Build.VERSION.RELEASE}"
        val model = Build.MODEL?.takeIf { it.isNotBlank() } ?: Build.DEVICE ?: "本机"
        /*
         * ColorOS 自带市场名属性（ro.vendor.oplus.market.name，如「一加 12」）。
         * 型号代号（PJD110）对用户没有意义，前面补上市场名才好认。
         * 拿不到就退回纯型号，不硬编码机型表 —— 表会过时，属性不会。
         */
        val market = prop("ro.vendor.oplus.market.name")
            ?: prop("ro.product.marketname")
            ?: prop("ro.product.odm.marketname")
        val label = if (market != null && market != model) "$market · $model" else model
        return DeviceInfo(
            model = model,
            label = label,
            osVersion = os,
            resolution = "${w}×${h}",
            dpi = metrics.densityDpi,
            refreshHz = refresh
        )
    }
}
