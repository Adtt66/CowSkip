package com.sheepskip.app.priv

import android.content.Context
import android.content.Intent
import android.provider.Settings

/** 与 Shizuku 相同的无线调试定位参数；厂商不支持时仍可进入开发者选项。 */
object WirelessDebuggingSettings {
    fun intent(): Intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        .putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

    fun open(context: Context): Boolean {
        return try {
            context.startActivity(intent())
            true
        } catch (_: android.content.ActivityNotFoundException) {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
        } catch (_: SecurityException) {
            false
        }
    }
}
