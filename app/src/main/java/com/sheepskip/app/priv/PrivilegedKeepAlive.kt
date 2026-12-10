package com.sheepskip.app.priv

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.sheepskip.app.*
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.util.concurrent.Executors

/** Authenticated abstract Unix socket; no exported preference files, no heartbeat. */
object PrivilegedKeepAlive {
    private val io = Executors.newSingleThreadExecutor { Thread(it, "priv-guard-client").apply { isDaemon = true } }
    @Volatile private var socket: LocalSocket? = null
    @Volatile private var output: PrintWriter? = null
    private val stopAck = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>()
    private val intentGeneration = java.util.concurrent.atomic.AtomicLong()
    @Volatile var connected = false
        private set

    fun sync(context: Context, channel: Privilege.Channel) {
        val app = context.applicationContext
        val generation = intentGeneration.get()
        io.execute {
            if (generation != intentGeneration.get()) return@execute
            if (!A11yRestore.shouldRun(app)) { stop(); return@execute }
            if (connected) { output?.println("RUN"); return@execute }
            val name = "sheepskip.guard.${android.os.Process.myUid()}"
            fun connect(): Boolean = runCatching {
                val client = LocalSocket()
                try {
                    client.soTimeout = 2_000
                    client.connect(LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT))
                    val peer = client.peerCredentials.uid
                    check(peer == 0 || peer == 2000) { "Unexpected guard UID" }
                    val out = PrintWriter(client.outputStream, true)
                    if (generation != intentGeneration.get() || !A11yRestore.shouldRun(app)) {
                        out.println("STOP")
                        client.close()
                        return false
                    }
                    out.println("RUN")
                    val reader = BufferedReader(InputStreamReader(client.inputStream))
                    check(reader.readLine() == "READY")
                    client.soTimeout = 0
                    socket = client
                    output = out
                    connected = true
                    KeepAliveDiagnostics.record(app, "priv_guard_connected", channel.name)
                    // EOF is a real process/channel death; never turn silence into a fault.
                    Thread {
                        runCatching {
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line == "STOPPED") stopAck.get()?.countDown()
                                if (line == "FRAMEWORK_DIED" || line == "FRAMEWORK_READY") {
                                    KeepAliveDiagnostics.record(app, "framework_channel", result = line)
                                    if (line == "FRAMEWORK_READY" && A11yRestore.shouldRun(app))
                                        A11yRestore.rebindAsync(app, "framework_recreated")
                                }
                            }
                        }
                        if (socket === client) { connected = false; socket = null; output = null }
                        runCatching { client.close() }
                        KeepAliveDiagnostics.record(app, "priv_guard_disconnected")
                    }.apply { this.name = "priv-guard-death"; isDaemon = true }.start()
                    true
                } catch (error: Exception) { client.close(); throw error }
            }.getOrDefault(false)
            if (connect()) return@execute
            if (channel == Privilege.Channel.NONE) return@execute
            val apk = app.applicationInfo.sourceDir.replace("'", "'\\''")
            val command = "CLASSPATH='$apk' app_process /system/bin com.sheepskip.app.priv.PrivilegedGuardMain ${app.packageName} ${android.os.Process.myUid()}"
            // The bootstrap process forks its child using ProcessBuilder and exits after READY.
            val launch = Privilege.exec(app, channel, command + " bootstrap", 8_000L)
            KeepAliveDiagnostics.record(app, "priv_guard_start", channel.name, "exit=${launch.exitCode}")
            if (launch.ok) connect()
        }
    }

    /** Called on recovery worker before disableSelf; wait briefly for remote stop acknowledgement. */
    fun stop() {
        intentGeneration.incrementAndGet()
        val ack = java.util.concurrent.CountDownLatch(1)
        stopAck.set(ack)
        val active = connected
        runCatching { output?.println("STOP") }
        if (active && android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
            ack.await(1_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
        stopAck.compareAndSet(ack, null)
        connected = false
        output = null
        runCatching { socket?.close() }
        socket = null
    }
}
