package com.sheepskip.app

import android.app.Service
import android.content.*
import android.os.*
import android.view.accessibility.AccessibilityManager

/** Process-level event lane, independent of the accessibility service's lifetime. */
object KeepAliveRuntime {
    private val main = Handler(Looper.getMainLooper())
    private var registered = false
    private var binding = false
    private var guard: Messenger? = null
    @Volatile var guardConnected = false
        private set
    private var lastWake = -2_000L
    private var lastServiceCheck = -2_000L
    private var lastServiceState: Pair<Boolean, Long?>? = null
    private var reconnects = 0
    private lateinit var app: Context
    private val stopAck = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>()
    private val owner = Messenger(Handler(Looper.getMainLooper()) { message ->
        if (message.what == 2 && message.sendingUid == android.os.Process.myUid()) stopAck.get()?.countDown()
        true
    })

    fun stopGuardConfirmed() {
        if (!registered) return
        val ack = java.util.concurrent.CountDownLatch(1)
        stopAck.set(ack)
        main.post {
            if (guard == null) ack.countDown()
            else runCatching { guard?.send(Message.obtain(null, 1).apply { arg1 = 0; replyTo = owner }) }
                .onFailure { ack.countDown() }
        }
        if (Looper.myLooper() != Looper.getMainLooper()) ack.await(1_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
        stopAck.compareAndSet(ack, null)
        main.post { stopGuard() }
    }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            guard = Messenger(binder)
            guardConnected = true
            reconnects = 0
            publish()
            KeepAliveDiagnostics.record(app, "guard_connected")
        }
        override fun onServiceDisconnected(name: ComponentName) {
            guard = null
            guardConnected = false
            KeepAliveDiagnostics.record(app, "guard_disconnected")
            // BIND_AUTO_CREATE owns reconnect; no second start loop.
        }
        override fun onBindingDied(name: ComponentName) {
            stopGuard()
            if (++reconnects <= 3) main.postDelayed({ syncGuard() }, reconnects * 1_000L)
        }
        override fun onNullBinding(name: ComponentName) { stopGuard() }
    }

    fun initialize(context: Context) {
        if (registered) return
        registered = true
        app = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val reason = when (intent.action) {
                    Intent.ACTION_SCREEN_ON -> "screen_on"
                    Intent.ACTION_USER_PRESENT -> "user_present"
                    Intent.ACTION_USER_UNLOCKED -> "user_unlocked"
                    else -> return
                }
                check(reason)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_USER_UNLOCKED)
        }
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(receiver, filter)
        val manager = app.getSystemService(AccessibilityManager::class.java)
        manager.addAccessibilityStateChangeListener { check("accessibility_state") }
        if (Build.VERSION.SDK_INT >= 33) {
            manager.addAccessibilityServicesStateChangeListener { check("accessibility_services") }
        }
        // Shizuku arrival is an event, not a permission polling loop.
        rikka.shizuku.Shizuku.addBinderReceivedListener {
            com.sheepskip.app.priv.Privilege.autoGrantWriteSecure(app, "channel_connected")
        }
        main.post { syncGuard() }
    }

    fun check(reason: String) {
        if (!registered) return
        val now = SystemClock.elapsedRealtime()
        if (reason.startsWith("accessibility_")) {
            val state = A11yRestore.isMainAuthorized(app) to SkipService.instance?.connectionGeneration
            if (state == lastServiceState && now - lastServiceCheck < 1_000L) return
            if (state == lastServiceState) return // ServiceInfo mask changes are not lifecycle failures.
            lastServiceState = state
            lastServiceCheck = now
        }
        if ((reason == "screen_on" || reason == "user_present") && now - lastWake < 1_000L) return
        if (reason == "screen_on" || reason == "user_present") lastWake = now
        A11yRestore.checkEvent(app, reason)
    }

    fun syncGuard() {
        if (!registered) return
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { syncGuard() }; return }
        if (!A11yRestore.shouldRun(app)) { stopGuard(); return }
        if (binding) { publish(); return }
        val intent = Intent(app, ProcessGuardService::class.java)
        // A started guard can outlive the owner's binding; platform may still stop it in background.
        runCatching { app.startService(intent) }.onFailure {
            KeepAliveDiagnostics.record(app, "guard_start", result = it.javaClass.simpleName)
        }
        binding = runCatching { app.bindService(intent,
            connection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT) }.getOrDefault(false)
        if (!binding) KeepAliveDiagnostics.record(app, "guard_bind", result = "rejected")
    }

    private fun publish() {
        runCatching {
            guard?.send(Message.obtain(null, 1).apply {
                arg1 = if (A11yRestore.shouldRun(app)) 1 else 0
                arg2 = if (app.getSharedPreferences("sheepskip_settings", Context.MODE_PRIVATE)
                        .getBoolean("foreground_service", false)) 1 else 0
                replyTo = owner
            })
        }.onFailure { KeepAliveDiagnostics.record(app, "guard_publish", result = it.javaClass.simpleName) }
    }

    private fun stopGuard() {
        if (binding) {
            runCatching { guard?.send(Message.obtain(null, 1).apply { arg1 = 0; replyTo = owner }) }
            runCatching { app.unbindService(connection) }
            runCatching { app.stopService(Intent(app, ProcessGuardService::class.java)) }
        }
        binding = false
        guard = null
        guardConnected = false
    }
}

/** No rule repository, preferences writes, timers or node queries in this process. */
class ProcessGuardService : Service() {
    private var owner: IBinder? = null
    private var desired = false
    private var foreground = false
    private val handler = Handler(Looper.getMainLooper())
    private val restartTimes = java.util.ArrayDeque<Long>()
    private val death = IBinder.DeathRecipient {
        handler.post {
            KeepAliveDiagnostics.record(this, "owner_died", result = "desired=$desired")
            owner = null
            if (!desired) return@post
            val now = SystemClock.elapsedRealtime()
            while (restartTimes.isNotEmpty() && now - restartTimes.first > 60_000L) restartTimes.removeFirst()
            if (restartTimes.size >= 3) {
                KeepAliveDiagnostics.record(this, "owner_restart", result = "crash_loop_blocked")
                return@post
            }
            restartTimes.addLast(now)
            if (foreground) runCatching {
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(Intent(this, KeepAliveService::class.java))
                else startService(Intent(this, KeepAliveService::class.java))
            }.onFailure { KeepAliveDiagnostics.record(this, "owner_restart", result = it.javaClass.simpleName) }
            else runCatching {
                // This may be rejected by modern background policy; retain the real result.
                startService(Intent(this, RecoveryEntryService::class.java))
            }.onFailure { KeepAliveDiagnostics.record(this, "owner_restart", result = it.javaClass.simpleName) }
        }
    }
    private val messenger = Messenger(Handler(Looper.getMainLooper(), object : Handler.Callback {
        override fun handleMessage(message: Message): Boolean {
            if (message.what != 1 || message.sendingUid != android.os.Process.myUid()) return true
            desired = message.arg1 == 1
            foreground = message.arg2 == 1
            if (!desired) runCatching { message.replyTo?.send(Message.obtain(null, 2)) }
            val next = message.replyTo?.binder
            if (next !== owner) {
                runCatching { owner?.unlinkToDeath(death, 0) }
                owner = next
                runCatching { next?.linkToDeath(death, 0) }
            }
            return true
        }
    }))
    override fun onCreate() {
        super.onCreate()
        KeepAliveDiagnostics.record(this, "guard_created")
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY
    override fun onBind(intent: Intent?): IBinder = messenger.binder
    override fun onDestroy() {
        desired = false
        runCatching { owner?.unlinkToDeath(death, 0) }
        KeepAliveDiagnostics.record(this, "guard_destroyed")
        super.onDestroy()
    }
}

class RecoveryEntryService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        A11yRestore.checkEvent(this, "guard_restart")
        stopSelf(startId)
        return START_NOT_STICKY
    }
}
