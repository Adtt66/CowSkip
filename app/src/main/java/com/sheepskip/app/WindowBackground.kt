package com.sheepskip.app

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import com.sheepskip.app.data.Settings

/**
 * 窗口背景色跟着应用内的深浅色设置走。
 *
 * 为什么要管这个：
 * 主题里 `android:windowBackground` 是固定的浅灰 `#F6F7F9`，而应用内容在深色模式下
 * 背景是 `#0F1113`（接近纯黑）。从后台切回时，窗口先显示浅灰，Compose 首帧再把深色
 * 背景盖上去 —— 中间那一帧看起来就是**黑屏**（2026-11-16 用户反馈「后台切到牛跳跳
 * 有概率黑屏」）。
 *
 * 这里在 setContent 之前把窗口背景改成当前主题的背景色，跳变就没了。
 * 用应用内设置而不是系统深浅色：应用允许单独选浅色/深色，跟系统不一定一致。
 */
fun Activity.applyWindowBackground(settings: Settings) {
    val dark = when (settings.themeMode) {
        "dark" -> true
        "light" -> false
        else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }
    val color = if (dark) Color.parseColor("#0F1113") else Color.parseColor("#F6F7F9")
    runCatching { window.setBackgroundDrawable(ColorDrawable(color)) }
}
