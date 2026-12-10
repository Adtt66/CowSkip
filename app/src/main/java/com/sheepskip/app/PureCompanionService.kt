package com.sheepskip.app

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.sheepskip.app.data.RunLog
import com.sheepskip.app.priv.AutomationRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object CompanionScopePolicy {
    fun allows(foregroundPkg: String?, pausedApps: Set<String>): Boolean =
        !foregroundPkg.isNullOrBlank() && foregroundPkg !in pausedApps
}

/** GKD-style companion: no node reads, gestures, matching or event subscriptions. */
class PureCompanionService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onServiceConnected() {
        super.onServiceConnected()
        PureCompanionController.onConnected(this)
    }
    override fun onUnbind(intent: Intent?): Boolean {
        PureCompanionController.onDisconnected(this)
        return super.onUnbind(intent)
    }
    override fun onDestroy() {
        PureCompanionController.onDisconnected(this)
        super.onDestroy()
    }
}

internal object PureCompanionController {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    @Volatile private var requested = false
    @Volatile private var instance: PureCompanionService? = null
    @Volatile var overlayAttached = false
        private set
    val bound: Boolean get() = instance != null
    private var overlay: View? = null
    private var retry: Runnable? = null
    @Volatile private var foregroundPkg: String? = null
    @Volatile private var pausedApps: Set<String> = emptySet()
    internal val foreground: String? get() = foregroundPkg
    internal val pausedForApp: Boolean get() = !CompanionScopePolicy.allows(foregroundPkg, pausedApps)

    private fun shouldRun(context: Context) = AutomationRuntime.active &&
        AutomationRuntime.isSelected(context) && !A11yRestore.isExplicitOff(context) &&
        CompanionScopePolicy.allows(foregroundPkg, pausedApps)

    fun onScopeChanged(context: Context) {
        synchronized(A11yRestore) {
            pausedApps = com.sheepskip.app.data.Settings(context).companionPausedApps()
        }
        reconcile(context)
    }

    /** Only the current automation session supplies foreground evidence. Null never restores it. */
    fun onForegroundChanged(context: Context, pkg: String?) {
        val next = pkg?.takeIf { it.isNotBlank() }
        synchronized(A11yRestore) {
            if (next == foregroundPkg) return
            foregroundPkg = next
        }
        reconcile(context)
    }

    /** Startup/window evidence can suspend immediately; restoration needs confirmed task metadata. */
    fun pauseIfSelected(context: Context, pkg: String?) {
        if (pkg != null && pkg in pausedApps) onForegroundChanged(context, pkg)
    }

    fun reconcile(context: Context) {
        scope.launch { reconcileNow(context.applicationContext) }
    }

    /** Serialize with the existing main-service settings writer; preserve every unrelated service. */
    suspend fun reconcileNow(context: Context) = withContext(Dispatchers.IO) {
        synchronized(A11yRestore) {
            val enabled = shouldRun(context)
            requested = enabled
            if (!enabled) main.post {
                if (!requested || !shouldRun(context)) instance?.disableSelf()
            }
            if (!SkipService.canWriteSecure(context)) {
                if (enabled) RunLog.w("COMPANION missing WRITE_SECURE_SETTINGS; not enabled")
                return@synchronized
            }
            runCatching {
                val cr = context.contentResolver
                val component = ComponentName(context, PureCompanionService::class.java)
                val old = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                    .orEmpty().split(':').filter { it.isNotBlank() && it != "null" }
                val others = old.filterNot { ComponentName.unflattenFromString(it) == component }
                val next = if (enabled) others + component.flattenToString() else others
                if (enabled && Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1)
                    check(Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1))
                if (next != old) {
                    check(Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next.joinToString(":")))
                    val listed = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                        .orEmpty().split(':').any { ComponentName.unflattenFromString(it) == component }
                    check(listed == enabled)
                    KeepAliveDiagnostics.record(context, "companion_request", result = if (enabled) "enable" else "disable")
                }
            }.onFailure { RunLog.w("COMPANION settings failed: ${it.javaClass.simpleName}") }
        }
    }

    fun onConnected(service: PureCompanionService) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (!requested || !shouldRun(service)) {
            service.disableSelf()
            return
        }
        instance?.takeIf { it !== service }?.let(::releaseOverlay)
        instance = service
        KeepAliveDiagnostics.record(service, "companion_bound")
        attachOverlay(service, 0)
    }

    private fun attachOverlay(service: PureCompanionService, attempt: Int) {
        if (instance !== service || !requested || !shouldRun(service) || overlay != null) return
        val view = View(service)
        try {
            val params = WindowManager.LayoutParams().apply {
                type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                alpha = 0f
                format = PixelFormat.TRANSLUCENT
                flags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                gravity = Gravity.START or Gravity.TOP
                width = 1
                height = 1
                packageName = service.packageName
            }
            service.getSystemService(WindowManager::class.java).addView(view, params)
            overlay = view
            overlayAttached = true
            KeepAliveDiagnostics.record(service, "companion_overlay", result = "attached")
        } catch (error: Exception) {
            val delays = longArrayOf(250, 750, 1500)
            if (error is WindowManager.BadTokenException && attempt < delays.size) {
                retry = Runnable { retry = null; attachOverlay(service, attempt + 1) }
                    .also { main.postDelayed(it, delays[attempt]) }
            } else RunLog.w("COMPANION overlay failed: ${error.javaClass.simpleName}")
        }
    }

    fun onDisconnected(service: PureCompanionService) {
        if (instance !== service) return
        releaseOverlay(service)
        instance = null
        KeepAliveDiagnostics.record(service, "companion_unbound")
    }

    private fun releaseOverlay(service: PureCompanionService) {
        retry?.let(main::removeCallbacks)
        retry = null
        val previous = overlay
        overlay = null
        overlayAttached = false
        if (previous != null) runCatching {
            service.getSystemService(WindowManager::class.java).removeView(previous)
        }.onFailure { RunLog.w("COMPANION overlay removal failed: ${it.javaClass.simpleName}") }
    }
}
