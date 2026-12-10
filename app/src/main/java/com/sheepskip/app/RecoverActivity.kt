package com.sheepskip.app

import android.app.Activity
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Bundle

/**
 * 应急恢复入口，没有界面。
 *
 * 起因：2026-11-08 早先那版「后台隐藏」用 `setComponentEnabledSetting` 禁用了
 * MainActivity，结果桌面入口消失；而 ColorOS 禁止 shell 执行 `pm enable`
 * （SecurityException），adb 也救不回来。组件状态只有应用自己有权改，
 * 所以留这么一个能被 `am start` 拉起的组件，把 MainActivity 重新启用。
 *
 * 保留它是有意的：以后再出现同类"把自己锁在门外"的情况，还能用
 * `adb shell am start -n com.sheepskip.app/.RecoverActivity` 救回来。
 */
class RecoverActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            packageManager.setComponentEnabledSetting(
                ComponentName(this, MainActivity::class.java),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
        } catch (_: Exception) {
            // 恢复失败也没别的办法了，至少不要崩
        }
        finish()
    }
}
