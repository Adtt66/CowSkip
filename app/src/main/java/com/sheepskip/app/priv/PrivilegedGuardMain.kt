package com.sheepskip.app.priv

import android.content.Context
import android.database.ContentObserver
import android.net.LocalServerSocket
import android.os.*
import android.provider.Settings
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** app_process entry, only entered under an externally authorized shell/root identity. */
object PrivilegedGuardMain {
    @JvmStatic fun main(args: Array<String>) {
        if (args.size < 2 || args[0] != "com.sheepskip.app") return
        val uid = args[1].toIntOrNull() ?: return
        if (android.os.Process.myUid() !in listOf(0, 2000)) return
        if (args.getOrNull(2) == "bootstrap") {
            val cp = System.getenv("CLASSPATH") ?: return
            val child = ProcessBuilder("/system/bin/app_process", "/system/bin",
                PrivilegedGuardMain::class.java.name, args[0], args[1])
                .apply { environment()["CLASSPATH"] = cp; redirectError(java.io.File("/dev/null")) }.start()
            val reader = BufferedReader(InputStreamReader(child.inputStream))
            // Client command timeout bounds bootstrap; child has no periodic output.
            if (reader.readLine() == "READY") kotlin.system.exitProcess(0)
            kotlin.system.exitProcess(1)
        }
        val server = runCatching { LocalServerSocket("sheepskip.guard.$uid") }.getOrNull() ?: return
        @Suppress("DEPRECATION")
        Looper.prepareMainLooper()
        val threadClass = Class.forName("android.app.ActivityThread")
        val thread = threadClass.getMethod("systemMain").invoke(null)
        val context = threadClass.getMethod("getSystemContext").invoke(thread) as Context
        val handler = Handler(Looper.myLooper()!!)
        val desired = AtomicBoolean(false)
        val ownerConnected = AtomicBoolean(false)
        val ownerWriter = java.util.concurrent.atomic.AtomicReference<PrintWriter?>()
        val queued = AtomicBoolean(false)
        val restartTimes = java.util.ArrayDeque<Long>()
        fun allowRestart(): Boolean = synchronized(restartTimes) {
            val now = SystemClock.elapsedRealtime()
            while (restartTimes.isNotEmpty() && now - restartTimes.first > 60_000L) restartTimes.removeFirst()
            if (restartTimes.size >= 3) false else { restartTimes.addLast(now); true }
        }
        val component = "${args[0]}/com.google.android.accessibility.selecttospeak.SelectToSpeakService"
        val user = uid / 100000
        fun repair() {
            // While the owner lives it arbitrates user/volume-key intent and all writes.
            if (!desired.get() || ownerConnected.get()) return
            runCatching {
                val cr = context.contentResolver
                val list = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                    .orEmpty().split(':').filter { it.isNotBlank() && it != "null" }.distinct()
                if (component !in list) Settings.Secure.putString(cr,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, (list + component).joinToString(":"))
                if (Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1)
                    Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            }
        }
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                if (desired.get() && queued.compareAndSet(false, true)) handler.postDelayed({
                    queued.set(false)
                    repair()
                }, 1_000L)
            }
        }
        // SettingsProvider reads are per system context user. Non-owner profiles are rejected
        // rather than accidentally repairing user 0 from another Android user.
        if (user != 0) { server.close(); return }
        context.contentResolver.registerContentObserver(Settings.Secure.getUriFor(
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, observer)
        context.contentResolver.registerContentObserver(Settings.Secure.getUriFor(
            Settings.Secure.ACCESSIBILITY_ENABLED), false, observer)
        var frameworkBinder: IBinder? = null
        var frameworkGeneration = 0L
        fun watchFramework(attempt: Int = 0) {
            if (attempt > 5) return
            val binder = runCatching {
                Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
                    .invoke(null, "accessibility") as? IBinder
            }.getOrNull()
            if (binder == null || !binder.isBinderAlive) {
                handler.postDelayed({ watchFramework(attempt + 1) }, (1L shl attempt) * 1_000L)
                return
            }
            if (binder === frameworkBinder) return
            frameworkBinder = binder
            val generation = ++frameworkGeneration
            runCatching { binder.linkToDeath({
                handler.post {
                    if (generation != frameworkGeneration) return@post
                    frameworkBinder = null
                    ownerWriter.get()?.println("FRAMEWORK_DIED")
                    // Framework can restart without changing BOOT_COUNT or kernel uptime.
                    handler.postDelayed({ watchFramework() }, 1_000L)
                }
            }, 0) }
            if (generation > 1 && desired.get()) {
                ownerWriter.get()?.println("FRAMEWORK_READY")
                runCatching {
                    context.contentResolver.unregisterContentObserver(observer)
                    context.contentResolver.registerContentObserver(Settings.Secure.getUriFor(
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, observer)
                    context.contentResolver.registerContentObserver(Settings.Secure.getUriFor(
                        Settings.Secure.ACCESSIBILITY_ENABLED), false, observer)
                }
                repair()
                runCatching {
                    ProcessBuilder("/system/bin/am", "start-foreground-service", "--user", user.toString(),
                        "-n", "${args[0]}/.KeepAliveService").start()
                }
            }
        }
        watchFramework()
        println("READY")
        System.out.flush()
        Thread {
            while (true) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                if (client.peerCredentials.uid != uid) { client.close(); continue }
                try {
                    ownerConnected.set(true)
                    val reader = BufferedReader(InputStreamReader(client.inputStream))
                    val writer = PrintWriter(client.outputStream, true)
                    ownerWriter.set(writer)
                    while (true) {
                        when (reader.readLine() ?: break) {
                            "RUN" -> { desired.set(true); writer.println("READY") }
                            "STOP" -> { desired.set(false); writer.println("STOPPED") }
                        }
                    }
                } finally {
                    ownerWriter.set(null)
                    client.close()
                    ownerConnected.set(false)
                    if (desired.get() && allowRestart()) {
                        // One attempt per owner death, not an endless restart/heartbeat loop.
                        runCatching {
                            val process = ProcessBuilder("/system/bin/am", "start-foreground-service",
                                "--user", user.toString(), "-n", "${args[0]}/.KeepAliveService").start()
                            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroy()
                        }
                    }
                    // No owner returned: release a stale privileged guard after a finite grace period.
                    handler.postDelayed({ if (!ownerConnected.get()) {
                        desired.set(false)
                        context.contentResolver.unregisterContentObserver(observer)
                        server.close()
                        kotlin.system.exitProcess(0)
                    } }, 60_000L)
                }
            }
        }.apply { name = "priv-owner"; isDaemon = true }.start()
        Looper.loop()
    }
}
