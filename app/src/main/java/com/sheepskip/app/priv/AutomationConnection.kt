package com.sheepskip.app.priv

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Binder
import android.os.Build
import android.os.HandlerThread
import android.os.IBinder
import android.view.accessibility.AccessibilityEvent
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import priv.kit.core.Privilege as BinderPrivilege
import priv.kit.core.PrivilegeServerInfo
import priv.kit.core.binder.PrivilegeBinderWrapper
import priv.kit.input.PrivilegeInput

/** GKD 301e7e0's UiAutomation/privileged-manager bridge, without a second matching engine. */
internal class AutomationConnection(private val context: Context, val server: PrivilegeServerInfo) : AutoCloseable {
    private val callback by lazy { HandlerThread("sheep-automation-events").apply { start() } }
    private val clientType = Class.forName("android.accessibilityservice.IAccessibilityServiceClient")
    private val connectionType = Class.forName("android.app.IUiAutomationConnection")
    private val managerType = Class.forName("android.view.accessibility.IAccessibilityManager")
    private val manager = Class.forName("android.view.accessibility.IAccessibilityManager\$Stub")
        .getMethod("asInterface", IBinder::class.java).invoke(null,
            checkNotNull(PrivilegeBinderWrapper.fromSystemService(Context.ACCESSIBILITY_SERVICE)))
    private var client: Any? = null
    private var registered = false
    private var connected = false
    private var closed = false
    private val token = Binder()
    private val input by lazy {
        PrivilegeInput(checkNotNull(PrivilegeBinderWrapper.fromSystemService(Context.INPUT_SERVICE)))
    }
    private val proxy = Proxy.newProxyInstance(connectionType.classLoader, arrayOf(connectionType)) { _, method, args ->
        when (method.name) {
            "asBinder" -> token
            "toString" -> "SheepUiAutomationConnection"
            "hashCode" -> System.identityHashCode(this)
            "equals" -> args?.firstOrNull() === this
            "connect" -> {
                check(!registered) { "自动化已经连接" }
                val target = checkNotNull(args?.get(0))
                val flags = args[1] as Int
                val register = managerType.methods.single { it.name == "registerUiTestAutomationService" }
                val values = if (register.parameterCount == 5)
                    arrayOf(server.lifecycleBinder, target, createInfo(), android.os.Process.myUid() / 100000, flags)
                else arrayOf(server.lifecycleBinder, target, createInfo(), flags)
                invoke { register.invoke(manager, *values) }
                client = target
                registered = true
                null
            }
            "disconnect", "shutdown" -> { unregister(); null }
            else -> throw UnsupportedOperationException("Unsupported UiAutomation bridge operation: ${method.name}")
        }
    }
    val automation: UiAutomation = UiAutomation::class.java
        .getConstructor(android.os.Looper::class.java, connectionType)
        .newInstance(callback.looper, proxy)

    fun connect(listener: (AccessibilityEvent) -> Unit) {
        try {
            invoke { UiAutomation::class.java.getMethod("connect", Int::class.javaPrimitiveType)
                .invoke(automation, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES) }
            connected = true
            automation.setOnAccessibilityEventListener(listener)
            // GKD configures the same flags/capabilities through the registration bridge.
            check(automation.serviceInfo != null) { "自动化未获得系统连接" }
        } catch (error: Exception) { close(); throw error }
    }

    fun setEventMask(mask: Int) {
        val info = automation.serviceInfo ?: error("自动化服务已断开")
        if (info.eventTypes != mask) { info.eventTypes = mask; automation.serviceInfo = info }
    }

    /** One metadata read at start/unlock, not a foreground polling loop or a node read. */
    fun topComponent(): ComponentName? {
        val type = Class.forName("android.app.IActivityManager")
        val manager = Class.forName("android.app.IActivityManager\$Stub").getMethod("asInterface", IBinder::class.java)
            .invoke(null, checkNotNull(PrivilegeBinderWrapper.fromSystemService(Context.ACTIVITY_SERVICE)))
        val method = type.methods.first { it.name == "getTasks" && it.parameterCount == (if (Build.VERSION.SDK_INT >= 28) 1 else 2) }
        @Suppress("UNCHECKED_CAST")
        val tasks = invoke { if (method.parameterCount == 1) method.invoke(manager, 1) else method.invoke(manager, 1, 0) }
            as List<android.app.ActivityManager.RunningTaskInfo>
        return tasks.firstOrNull()?.topActivity
    }

    suspend fun tap(x: Float, y: Float, duration: Long) { input.tap(x, y, durationMillis = duration) }
    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, duration: Long) {
        input.swipe(x1, y1, x2, y2, duration)
    }
    suspend fun back() { input.keyEvent(android.view.KeyEvent.KEYCODE_BACK) }

    private fun createInfo(): AccessibilityServiceInfo {
        val resolved = ResolveInfo().apply {
            serviceInfo = context.packageManager.getServiceInfo(ComponentName(context,
                "com.google.android.accessibility.selecttospeak.SelectToSpeakService"), PackageManager.GET_META_DATA)
        }
        val raw = AccessibilityServiceInfo::class.java
            .getConstructor(ResolveInfo::class.java, Context::class.java).newInstance(resolved, context)
        return AccessibilityServiceInfo().apply {
            eventTypes = 0 // Do not query/action until the session owns execution and screen state is reconciled.
            feedbackType = raw.feedbackType
            flags = raw.flags or AccessibilityServiceInfo::class.java.getField("FLAG_FORCE_DIRECT_BOOT_AWARE").getInt(null)
            notificationTimeout = raw.notificationTimeout
            AccessibilityServiceInfo::class.java.getMethod("setCapabilities", Int::class.javaPrimitiveType)
                .invoke(this, raw.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES.inv())
            if (Build.VERSION.SDK_INT >= 34) AccessibilityServiceInfo::class.java
                .getMethod("setAccessibilityTool", Boolean::class.javaPrimitiveType).invoke(this, true)
        }
    }

    private fun unregister() {
        val old = client ?: return
        client = null
        if (!registered) return
        registered = false
        if (server.lifecycleBinder.isBinderAlive) invoke {
            managerType.getMethod("unregisterUiTestAutomationService", clientType).invoke(manager, old)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { automation.setOnAccessibilityEventListener(null) }
        runCatching { if (connected) UiAutomation::class.java.getMethod("disconnect").invoke(automation) }
        runCatching { unregister() }
        // connect can fail before disconnect enters its finally block (upstream GKD also closes this thread).
        if (Build.VERSION.SDK_INT >= 28) runCatching {
            UiAutomation::class.java.getDeclaredField("mRemoteCallbackThread").apply { isAccessible = true }
                .let { field -> (field.get(automation) as? HandlerThread)?.quitSafely(); field.set(automation, null) }
        }
        connected = false
        callback.quitSafely()
    }

    companion object {
        private fun <T> invoke(block: () -> T): T = try { block() }
        catch (error: InvocationTargetException) { throw (error.targetException as? Exception ?: error) }

        fun enableHiddenApiAccess() {
            if (Build.VERSION.SDK_INT >= 28)
                // priv-core/priv-input also resolve ActivityManager and InputManager hidden AIDL stubs.
                // Match GKD's process-local exemption; this does not grant any Android permission.
                org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions("L")
        }

        /** Only on explicit start: don't replace another app's UiAutomation owner. */
        fun isOccupied(): Boolean {
            val binder = checkNotNull(PrivilegeBinderWrapper.fromSystemService(Context.ACCESSIBILITY_SERVICE))
            val pipe = android.os.ParcelFileDescriptor.createPipe()
            val output = java.util.concurrent.FutureTask {
                android.os.ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).bufferedReader().use { it.readText() }
            }
            Thread(output, "automation-occupancy").apply { isDaemon = true; start() }
            pipe[1].use { binder.dump(it.fileDescriptor, emptyArray()) }
            val dump = output.get(5, java.util.concurrent.TimeUnit.SECONDS)
            return Regex("\\bUi Automation\\[").containsMatchIn(dump) ||
                Regex("User state\\[attributes:\\{([\\s\\S]*?)services:\\{").findAll(dump).any {
                    "currentUser=true" in it.groupValues[1] && Regex("\\bService\\[").containsMatchIn(it.groupValues[1])
                }
        }
    }
}
