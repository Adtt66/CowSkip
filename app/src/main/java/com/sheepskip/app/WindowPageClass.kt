package com.sheepskip.app

/**
 * 窗口状态事件的类名能不能当作「当前页面」。
 *
 * GKD v1.13.2 只把清单里登记的 Activity 当页面（ActivityLookup.isActivity），弹窗类名不改当前页面。
 * 牛跳跳保留两类历史放宽：未登记的插件页 / 小程序容器（微信 AppBrandPluginUI 不在清单里），
 * 以及 SDK 动态声明的广告 Activity（倍孜 BeiZiNewInterstitialActivity）。
 *
 * 2026-12-01 朋友圈实测：第一条广告关闭后，微信弹出 `com.tencent.mm.ui.widget.dialog.f4`。
 * 它在包内且含 `.ui.`，被旧放宽当成新页面，朋友圈规则全部 activity_mismatch 17 秒，
 * 第二条广告看见了也不处理。未登记、路径在 dialog/widget 下、名字又不是 Activity/UI 的类，
 * 一律不算页面，沿用上一个真实页面。
 */
internal object WindowPageClass {
    fun isPage(pkg: String, cls: String, declared: Boolean): Boolean {
        if (cls.startsWith("android.") || cls.startsWith("com.android.internal.")) return false
        if (declared) return true
        val simple = cls.substringAfterLast('.')
        val pageName = simple.endsWith("Activity") || simple.endsWith("UI") || simple.endsWith("Ui")
        val segments = cls.substringBeforeLast('.', "").split('.')
        if (!pageName && ("dialog" in segments || "widget" in segments)) return false
        return (cls.startsWith("$pkg.") &&
            (pageName || cls.contains(".ui.") || cls.contains("appbrand"))) ||
            (cls.endsWith("Activity") && !cls.contains("ActivityView"))
    }
}
