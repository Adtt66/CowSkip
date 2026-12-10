package com.sheepskip.app.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 调试总闸的**命令行入口**。
 *
 * ```
 * adb shell am broadcast -a com.sheepskip.app.SET_DEBUG --ez on true  -p com.sheepskip.app
 * adb shell am broadcast -a com.sheepskip.app.SET_DEBUG --ez on false -p com.sheepskip.app
 * ```
 *
 * 为什么不用只靠 `settings put secure sheepskip_debug`：
 * 那条路在部分 Android 版本上，**应用自己读不回自己刚写的 Secure 自定义 key**
 * （读得到 `enabled_accessibility_services`，读不到 `sheepskip_debug`）——
 * 实测开关写进去了、应用却仍然是关的。
 *
 * 这条路走应用自己的 SharedPreferences，一定读得到。
 * `Settings.Secure` 那条路仍然保留，两条任一为真即开（见 [DebugGate.refresh]）。
 *
 * 开关状态**不随重启消失**：写在自己的 SharedPreferences 里。
 * 所以每次发版前记得用上面的命令关一次 —— 构建期还有一道断言
 * （app/build.gradle.kts 的 shippingGateCheck）会拦住「代码里忘改回来」。
 */
class DebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        /*
         * 入口校验（2026-11-22 修安全隐患 P2）：
         * receiver 是 exported=true（adb 定向广播需要），任何第三方应用都能
         * 发这条广播把调试总闸打开 —— 等于给别的应用开了一扇「放大日志、
         * 影响行为」的后门。这里只放行两类来源：
         *   - shell（uid 2000）：adb 命令行，调试入口的唯一正当来源；
         *   - 本应用自己（同 uid）。
         * 其余一律丢弃并记一条警告。
         */
        val uid = android.os.Binder.getCallingUid()
        if (uid != android.os.Process.SHELL_UID && uid != android.os.Process.myUid()) {
            android.util.Log.w(
                "SheepSkip",
                "SET_DEBUG 广播被拒绝：来源 uid=$uid 非 shell/本应用"
            )
            return
        }
        val on = intent.getBooleanExtra("on", false)
        DebugGate.setRuntime(context, on)
        // 这行用 android.util.Log 而非 RunLog：RunLog 的写入条件正是这个开关本身，
        // 开关刚打开时它还关着，用 RunLog 会「开关打开却什么都看不到」。
        Log.i(
            "SheepSkip",
            "DEBUG 总闸已${if (on) "打开" else "关闭"}（广播入口）"
        )
    }
}
