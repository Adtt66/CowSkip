package com.sheepskip.app.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.Layout
import android.text.style.AlignmentSpan
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.sheepskip.app.MainActivity
import com.sheepskip.app.R

/**
 * HyperOS 使用焦点通知/超级岛；其余系统使用 ProgressStyle + promoted ongoing，8 秒撤回。
 */
object FluidCloudNotification {
    internal const val ID = 2780
    internal const val CHANNEL = "sheepskip_fluid_cloud"
    internal const val DURATION_MS = 8_000L
    private val mainHandler = Handler(Looper.getMainLooper())
    private var dismiss: Runnable? = null
    private val notificationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var generation = 0L

    // Immutable ROM properties are cached; focus permission is read afresh off the main thread.
    private val xiaomiRom by lazy {
        HyperOsNotification.isXiaomiSystem(systemProperty("ro.mi.os.version.name"),
            systemProperty("ro.miui.ui.version.name"), null, null)
    }

    private fun systemProperty(key: String): String? = runCatching {
        (Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            .invoke(null, key) as? String)?.takeIf { it.isNotBlank() }
    }.getOrNull()

    internal fun readSystemSupport(context: Context): HyperOsNotificationSupport {
        val protocol = runCatching {
            Settings.System.getString(context.contentResolver, "notification_focus_protocol")?.toIntOrNull()
        }.getOrNull()?.takeIf { it > 0 }
        val xiaomi = xiaomiRom || (protocol ?: 0) > 0
        // Never call a vendor ContentProvider on non-Xiaomi systems.
        val focus = if (xiaomi) runCatching {
            val result = context.contentResolver.call(Uri.parse("content://miui.statusbar.notification.public"),
                "canShowFocus", null, Bundle().apply { putString("package", context.packageName) })
            if (result?.containsKey("canShowFocus") == true) result.getBoolean("canShowFocus") else null
        }.getOrNull() else null
        val island = if (xiaomi) systemProperty("persist.sys.feature.island")?.let {
            when (it.lowercase()) {
                "1", "true", "y", "yes", "on" -> true
                "0", "false", "n", "no", "off" -> false
                else -> null
            }
        } else null
        return HyperOsNotificationSupport(xiaomi, protocol, island, focus)
    }

    private val supportsLiveUpdate by lazy {
        Build.VERSION.SDK_INT >= 36 && runCatching {
            Notification.Builder::class.java.getMethod("setRequestPromotedOngoing", Boolean::class.javaPrimitiveType)
        }.isSuccess
    }

    /** null 表示系统通知开关已就绪；是否展示为岛仍由系统决定。 */
    suspend fun permissionHint(context: Context): String? = withContext(Dispatchers.IO) {
        readPermissionHint(context)
    }

    private fun readPermissionHint(context: Context): String? {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return "请允许通知权限"
        if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) {
            return "请开启「流体云上岛」通知类别"
        }
        val system = readSystemSupport(context)
        if (system.isXiaomiSystem) {
            return if (system.canShowFocus == false)
                "系统未允许本应用显示焦点通知/超级岛，请检查应用通知设置" else null
        }
        val canPromote = if (supportsLiveUpdate) runCatching {
            NotificationManager::class.java.getMethod("canPostPromotedNotifications")
                .invoke(context.getSystemService(NotificationManager::class.java)) as Boolean
        }.getOrNull() else null
        return if (canPromote == false) "请开启系统「实时更新/流体云」权限" else null
    }

    fun openSettings(context: Context): Boolean {
        val actions = if (xiaomiRom || !NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            listOf(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        } else listOf("android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS", Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        for (action in actions) {
            if (runCatching {
                context.startActivity(Intent(action).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess) return true
        }
        return false
    }

    fun show(context: Context, text: String) {
        val app = context.applicationContext
        notificationScope.launch {
            val requestGeneration = ++generation
            val system = withContext(Dispatchers.IO) { readSystemSupport(app) }
            if (requestGeneration != generation) return@launch
            // 动作回调排队后用户可能关闭开关；派发前再读持久化值。
            if (!app.getSharedPreferences("sheepskip_settings", Context.MODE_PRIVATE)
                    .getBoolean("fluid_cloud_enabled", false)) return@launch
            try {
                val manager = NotificationManagerCompat.from(app)
                if (!manager.areNotificationsEnabled()) return@launch
                ensureChannel(app)
                if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return@launch
                val notification = buildNotification(app, text, system)
                @android.annotation.SuppressLint("MissingPermission")
                manager.notify(ID, notification)
                dismiss?.let(mainHandler::removeCallbacks)
                dismiss = Runnable { manager.cancel(ID); dismiss = null }.also {
                    mainHandler.postDelayed(it, DURATION_MS)
                }
                RunLog.event("feedback.fluid_cloud", "posted" to true,
                    "liveUpdateApi" to supportsLiveUpdate,
                    "xiaomiSystem" to system.isXiaomiSystem, "focusProtocol" to system.focusProtocol,
                    "supportsIsland" to system.supportsIsland, "canShowFocus" to system.canShowFocus,
                    "focusTemplate" to notification.extras.containsKey("miui.focus.param"),
                    "islandTemplate" to (system.useFocusTemplate && system.includeIsland))
            } catch (error: Exception) {
                RunLog.w("FLUID-CLOUD ${error.javaClass.simpleName}: ${error.message}")
            }
        }
    }

    fun cancel(context: Context) {
        val app = context.applicationContext
        notificationScope.launch {
            ++generation // Discard a pending capability query when disabled/disconnected.
            dismiss?.let(mainHandler::removeCallbacks)
            dismiss = null
            runCatching { NotificationManagerCompat.from(app).cancel(ID) }
        }
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "流体云上岛", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "开屏广告跳过后的实时提示"
                setSound(null, null)
                enableVibration(false)
            }
        )
    }

    internal fun buildNotification(context: Context, text: String,
        system: HyperOsNotificationSupport): Notification {
        // 保留原生实时通知模板，正文用段落样式声明左对齐，展开后同样生效。
        val body = SpannableString(text).apply {
            setSpan(AlignmentSpan.Standard(Layout.Alignment.ALIGN_NORMAL), 0, length,
                Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        }
        val intent = PendingIntent.getActivity(context, ID, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        if (!system.useFocusTemplate && supportsLiveUpdate) {
            runCatching {
                val builder = Notification.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.ic_sheep)
                    .setContentTitle(context.getString(R.string.app_name))
                    .setContentText(body)
                    .setContentIntent(intent)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setCategory(Notification.CATEGORY_STATUS)
                    .setColorized(false)
                    .setTimeoutAfter(DURATION_MS)
                val styleClass = Class.forName("android.app.Notification\$ProgressStyle")
                val style = styleClass.getDeclaredConstructor().newInstance()
                styleClass.getMethod("setStyledByProgress", Boolean::class.javaPrimitiveType).invoke(style, true)
                styleClass.getMethod("setProgress", Int::class.javaPrimitiveType).invoke(style, 50)
                val segmentClass = Class.forName("android.app.Notification\$ProgressStyle\$Segment")
                val segment = segmentClass.getConstructor(Int::class.javaPrimitiveType).newInstance(100)
                styleClass.getMethod("addProgressSegment", segmentClass).invoke(style, segment)
                runCatching {
                    styleClass.getMethod("setProgressTrackerIcon", Icon::class.java)
                        .invoke(style, Icon.createWithResource(context, R.drawable.ic_sheep))
                }
                builder.setStyle(style as Notification.Style).setCategory(Notification.CATEGORY_PROGRESS)
                Notification.Builder::class.java.getMethod("setRequestPromotedOngoing", Boolean::class.javaPrimitiveType)
                    .invoke(builder, true)
                runCatching {
                    Notification.Builder::class.java.getMethod("setShortCriticalText", String::class.java)
                        .invoke(builder, text.take(6))
                }
                return builder.build().apply { extras.putBoolean("android.requestPromotedOngoing", true) }
            }.onFailure { RunLog.w("FLUID-CLOUD Live Update fallback: ${it.javaClass.simpleName}") }
        }
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_sheep)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(body)
            .setContentIntent(intent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setTimeoutAfter(DURATION_MS)
            .build().apply {
                if (system.useFocusTemplate) attachHyperOsExtras(context, this, text, system.includeIsland)
            }
    }

    private fun attachHyperOsExtras(context: Context, notification: Notification, text: String,
        includeIsland: Boolean) {
        runCatching {
            val icon = Icon.createWithResource(context, R.drawable.ic_sheep)
            val pics = Bundle().apply {
                putParcelable("miui.focus.pic_imageText", icon)
                putParcelable("miui.focus.pic_ticker", icon)
                putParcelable("miui.focus.pic_aod", icon)
            }
            val parameters = HyperOsNotification.parameters(context.getString(R.string.app_name), text,
                (DURATION_MS / 1000L).toInt(), includeIsland)
            notification.extras.putBundle("miui.focus.pics", pics)
            notification.extras.putString("miui.focus.param", parameters)
        }.onFailure { RunLog.w("FLUID-CLOUD HyperOS fallback: ${it.javaClass.simpleName}") }
    }
}
