package com.sheepskip.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val event = when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON" -> "boot"
            Intent.ACTION_MY_PACKAGE_REPLACED -> "my_package_replaced"
            Intent.ACTION_USER_UNLOCKED -> "user_unlocked"
            else -> return
        }
        // BOOT_COMPLETED/MY_PACKAGE_REPLACED are FGS startup exemptions; do not defer this to a Job.
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            KeepAliveService.restoreConfigured(context)
        }
        KeepAliveDiagnostics.record(context, "system_broadcast", event)
        val pending = goAsync()
        Thread {
            try {
                val app = context.applicationContext
                if (event == "my_package_replaced") {
                    com.sheepskip.app.engine.UpdateChecker.cleanupInstalledApks(app)
                }
                if (event == "user_unlocked") A11yRestore.restoreAsync(app)
                else A11yRestore.markSystemEvent(app, event)
                BootJobService.schedule(app)
            } finally {
                pending.finish()
            }
        }.apply { name = "a11y-system-event" }.start()
    }
}
