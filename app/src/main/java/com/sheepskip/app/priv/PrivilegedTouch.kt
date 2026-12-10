package com.sheepskip.app.priv

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.sheepskip.app.engine.checkGkdActionGuard
import com.sheepskip.app.data.RunLog
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import priv.kit.core.Privilege as BinderPrivilege
import priv.kit.core.PrivilegeServerInfo
import priv.kit.core.binder.PrivilegeBinderWrapper
import priv.kit.input.PrivilegeInput

/** Privileged input only. It never registers UiAutomation or reads a window/node. */
internal object PrivilegedTouch {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startLock = Mutex()
    private var initialized = false
    @Volatile private var enabled = true
    @Volatile private var generation = 0L
    @Volatile private var ready: Transport? = null
    private class Transport(val server: PrivilegeServerInfo, val input: PrivilegeInput)
    val available: Boolean get() = enabled && ready?.server?.lifecycleBinder?.isBinderAlive == true

    @Synchronized fun initialize() {
        if (initialized || Build.VERSION.SDK_INT < 26) return
        initialized = true
        scope.launch {
            AutomationConnection.enableHiddenApiAccess()
            BinderPrivilege.serverState.collect { server -> refresh(server) }
        }
    }

    @Synchronized private fun refresh(server: PrivilegeServerInfo?) {
        ready = null
        if (server != null && enabled) runCatching {
            if (BinderPrivilege.checkServerPermission("android.permission.INJECT_EVENTS") == PackageManager.PERMISSION_GRANTED) {
                val input = PrivilegeInput(checkNotNull(PrivilegeBinderWrapper.fromSystemService(Context.INPUT_SERVICE)))
                if (enabled && runCatching { BinderPrivilege.getServerInfo() }.getOrNull()?.lifecycleBinder === server.lifecycleBinder)
                    ready = Transport(server, input)
            }
        }.onFailure { RunLog.w("PRIV_TOUCH permission unavailable: ${it.javaClass.simpleName}") }
    }

    /** Lifecycle/channel event only. No input, permission popup, polling or root discovery. */
    fun prepare(context: Context, channel: Privilege.Channel) {
        if (Build.VERSION.SDK_INT < 26 || channel == Privilege.Channel.NONE) return
        initialize()
        enabled = true
        val ticket = generation
        scope.launch {
            startLock.withLock {
                if (!enabled || ticket != generation || available) return@withLock
                runCatching {
                    AutomationConnection.enableHiddenApiAccess()
                    BinderPrivilege.connectReadyServer()
                    if (runCatching { BinderPrivilege.getServerInfo() }.getOrNull() == null) {
                        val result = Privilege.exec(context, channel, BinderPrivilege.nativeStarterCommand, 15_000L)
                        check(result.ok) { "privileged_input_start_failed" }
                        withTimeout(8_000L) { BinderPrivilege.serverState.first { it != null } }
                    }
                    if (enabled && ticket == generation) refresh(BinderPrivilege.getServerInfo())
                }.onFailure { RunLog.w("PRIV_TOUCH start failed: ${it.javaClass.simpleName}") }
            }
        }
    }

    @Synchronized fun stop() {
        enabled = false
        generation++
        ready = null
    }

    // null: nothing attempted, ordinary accessibility may handle it. false: never replay input.
    private suspend fun inject(action: String, block: suspend (PrivilegeInput) -> Unit): Boolean? {
        val owner = ready?.takeIf { enabled && it.server.lifecycleBinder.isBinderAlive } ?: return null
        val permitted = runCatching {
            BinderPrivilege.checkServerPermission("android.permission.INJECT_EVENTS") == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!permitted) { if (ready === owner) ready = null; return null }
        checkGkdActionGuard()
        return try {
            withContext(NonCancellable) {
                checkGkdActionGuard()
                if (!enabled || ready !== owner) throw CancellationException("privileged_input_owner_changed")
                block(owner.input)
            }
            RunLog.event("input.privileged", "action" to action, "success" to true)
            true
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (ready === owner) ready = null
            RunLog.event("input.privileged", "action" to action, "success" to false)
            RunLog.w("PRIV_TOUCH input failed: ${error.javaClass.simpleName}")
            false
        }
    }

    suspend fun tap(x: Float, y: Float, duration: Long): Boolean? = inject("tap") { it.tap(x, y, durationMillis = duration) }
    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, duration: Long): Boolean? =
        inject("swipe") { it.swipe(x1, y1, x2, y2, duration) }
    suspend fun back(): Boolean? = inject("back") { it.keyEvent(android.view.KeyEvent.KEYCODE_BACK) }
}
