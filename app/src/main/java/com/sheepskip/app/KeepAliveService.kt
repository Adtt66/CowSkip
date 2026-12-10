package com.sheepskip.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.sheepskip.app.data.RunLog

/**
 * 常驻通知的前台服务，用来把进程钉在「前台服务」这一档优先级上。
 *
 * 为什么需要它：无障碍服务本身是系统绑定的，理论上不会被普通清理杀掉，
 * 但 ColorOS / 澎湃OS 这类 ROM 的后台清理会按「进程优先级」整片回收，
 * 无障碍绑定也会跟着断。前台服务是应用能给到自己的最高一档，配合常驻通知，
 * 被清理的概率明显下降 —— 李跳跳的「常驻通知栏」、GKD 的同名选项都是这个思路。
 *
 * 代价也说清楚：通知栏会一直有一条（优先级压到最低、静默、不响不亮），
 * 且会多占一点电。默认关闭，由「前台服务」开关控制。
 */
class KeepAliveService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFY_ID, buildNotification())
        if (A11yRestore.isExplicitOff(this)) { stopSelf(); return START_NOT_STICKY }
        // A privileged recovery entry must still reconcile when persistent notification is off.
        A11yRestore.checkEvent(this, "foreground_service")
        if (!getSharedPreferences("sheepskip_settings", MODE_PRIVATE)
                .getBoolean("foreground_service", false) && !com.sheepskip.app.priv.AutomationRuntime.isSelected(this)) {
            stopSelf(); return START_NOT_STICKY
        }
        running = true
        synchronized(readyWaiters) {
            readyWaiters.toList().also { readyWaiters.clear() }
                .forEach { if (it.isActive) it.resumeWith(Result.success(Unit)) }
        }
        KeepAliveRuntime.syncGuard()
        KeepAliveDiagnostics.record(this, "fgs_started")
        RunLog.i("FGS keepalive foreground")
        // 系统允许重建时恢复服务；不对通知清除做自动重发。
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        KeepAliveDiagnostics.record(this, "fgs_destroyed")
        RunLog.i("FGS keepalive destroyed")
        super.onDestroy()
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sheep)
            .setContentTitle("牛跳跳正在守护")
            .setContentText(if (com.sheepskip.app.priv.AutomationRuntime.isSelected(this))
                "自动化运行中 · 保持后台事件连接" else "常驻通知可降低被系统清理的概率")
            .setOngoing(true)
            .setSilent(true)
            // 压到最低优先级：不响、不亮、不顶到通知栏顶部
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "后台守护",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "保持牛跳跳在后台运行，避免被系统清理"
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
        }
        nm.createNotificationChannel(ch)
    }

    companion object {
        @Volatile var running = false
            private set
        private val readyWaiters = mutableListOf<kotlinx.coroutines.CancellableContinuation<Unit>>()
        internal fun whenReady(waiter: kotlinx.coroutines.CancellableContinuation<Unit>) {
            synchronized(readyWaiters) {
                if (running) { waiter.resumeWith(Result.success(Unit)); return }
                readyWaiters.add(waiter)
            }
            waiter.invokeOnCancellation { synchronized(readyWaiters) { readyWaiters.remove(waiter) } }
        }
        fun restoreConfigured(context: Context) {
            val configured = context.getSharedPreferences("sheepskip_settings", Context.MODE_PRIVATE)
                .getBoolean("foreground_service", false)
            sync(context, (configured || com.sheepskip.app.priv.AutomationRuntime.isSelected(context)) &&
                !A11yRestore.isExplicitOff(context))
        }
        private const val CHANNEL_ID = "sheepskip_keepalive"
        private const val NOTIFY_ID = 1001

        /** 按开关启停。只在设置变化或回到前台时调用，避免反复启动。 */
        fun sync(context: Context, enabled: Boolean) {
            val i = Intent(context, KeepAliveService::class.java)
            try {
                val automation = com.sheepskip.app.priv.AutomationRuntime.isSelected(context) &&
                    (com.sheepskip.app.priv.AutomationRuntime.active || com.sheepskip.app.priv.AutomationRuntime.status.value.busy)
                if ((enabled || automation) && !A11yRestore.isExplicitOff(context)) {
                    if (running && !KeepAliveDiagnostics.processName(context).endsWith(":guard")) return
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(i)
                    } else {
                        context.startService(i)
                    }
                } else {
                    context.stopService(i)
                }
            } catch (e: Exception) {
                RunLog.w("FGS keepalive sync failed enabled=$enabled", e)
            }
        }
    }
}
