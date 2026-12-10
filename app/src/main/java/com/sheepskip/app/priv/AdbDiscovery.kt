package com.sheepskip.app.priv

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.net.NetworkInterface
import java.util.ArrayDeque

/** 仅发现本机的无线调试服务；所有状态和回调都在主线程。 */
class AdbDiscovery(
    context: Context,
    private val onError: (String) -> Unit = {},
    private val onFound: (List<Found>) -> Unit
) {
    data class Found(val type: String, val host: String, val port: Int) {
        val label: String get() = if (type == TYPE_PAIRING) "配对" else "连接"
    }

    private data class ServiceKey(val name: String, val type: String)
    private data class ResolveRequest(
        val owner: AdbDiscovery,
        val generation: Long,
        val key: ServiceKey,
        val info: NsdServiceInfo
    )

    companion object {
        const val TYPE_PAIRING = "pairing"
        const val TYPE_CONNECT = "connect"
        private const val SUFFIX_PAIRING = "_adb-tls-pairing._tcp."
        private const val SUFFIX_CONNECT = "_adb-tls-connect._tcp."

        // legacy resolveService 同时只能有一个请求，页面与服务也共用这条队列。
        private val resolverMain = Handler(Looper.getMainLooper())
        private val resolveQueue = ArrayDeque<ResolveRequest>()
        private var resolving: ResolveRequest? = null

        @Suppress("DEPRECATION")
        private fun resolveNext() {
            if (resolving != null) return
            while (resolveQueue.isNotEmpty()) {
                val request = resolveQueue.removeFirst()
                if (!request.owner.isCurrent(request)) continue
                resolving = request
                try {
                    request.owner.nsd!!.resolveService(request.info, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                            finishResolve(request, null, "解析服务失败（$errorCode）")
                        }

                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                            finishResolve(request, serviceInfo, null)
                        }
                    })
                    return
                } catch (e: RuntimeException) {
                    resolving = null
                    request.owner.report("启动服务解析失败（${e.javaClass.simpleName}）")
                }
            }
        }

        private fun finishResolve(request: ResolveRequest, info: NsdServiceInfo?, error: String?) {
            resolverMain.post {
                if (resolving !== request) return@post
                resolving = null
                if (request.owner.isCurrent(request)) {
                    if (error != null) request.owner.report(error)
                    if (info != null) request.owner.acceptResolved(request, info)
                }
                resolveNext()
            }
        }
    }

    private val nsd: NsdManager? = try {
        context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    } catch (_: RuntimeException) {
        null
    }
    private val main = Handler(Looper.getMainLooper())
    private val found = linkedMapOf<ServiceKey, Found>()
    private val announced = mutableMapOf<ServiceKey, NsdServiceInfo>()
    private val listeners = mutableListOf<NsdManager.DiscoveryListener>()
    private val reported = mutableSetOf<String>()
    private var running = false
    private var generation = 0L

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }

    private fun report(message: String) {
        if (reported.add(message)) {
            Log.w("AdbDiscovery", message)
            onError(message)
        }
    }

    private fun keyOf(info: NsdServiceInfo, type: String) = ServiceKey(info.serviceName, type)

    private fun isCurrent(request: ResolveRequest): Boolean =
        running && generation == request.generation && announced[request.key] === request.info

    private fun acceptResolved(request: ResolveRequest, info: NsdServiceInfo) {
        val address = info.host
        if (address == null || info.port !in 1..65535) {
            report("服务解析未返回有效地址或端口")
            return
        }
        // 绝不能把同一 Wi-Fi 下另一台设备的配对服务当成本机。
        val local = !address.isAnyLocalAddress && !address.isMulticastAddress &&
            (address.isLoopbackAddress || runCatching {
                NetworkInterface.getByInetAddress(address) != null
            }.getOrDefault(false))
        if (!local) {
            report("已忽略非本机的无线调试服务")
            return
        }
        val host = address.hostAddress ?: return
        found[request.key] = Found(request.key.type, host, info.port)
        publish()
    }

    private fun listener(type: String, session: Long) = object : NsdManager.DiscoveryListener {
        private fun deliver(block: () -> Unit) = onMain {
            if (running && generation == session) block()
        }

        override fun onDiscoveryStarted(serviceType: String?) {}
        override fun onDiscoveryStopped(serviceType: String?) {}
        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) = deliver {
            report("启动${if (type == TYPE_PAIRING) "配对" else "连接"}服务发现失败（$errorCode）")
        }
        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = deliver {
            report("停止服务发现失败（$errorCode）")
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) = deliver {
            val key = keyOf(serviceInfo, type)
            if (!announced.containsKey(key)) {
                announced[key] = serviceInfo
                resolveQueue.addLast(ResolveRequest(this@AdbDiscovery, session, key, serviceInfo))
                resolveNext()
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) = deliver {
            val key = keyOf(serviceInfo, type)
            announced.remove(key)
            resolveQueue.removeAll { it.owner === this@AdbDiscovery && it.key == key }
            if (found.remove(key) != null) publish()
        }
    }

    private fun publish() {
        onFound(found.values.distinct().sortedBy { it.type })
    }

    fun start() = onMain {
        if (running) return@onMain
        reported.clear()
        val manager = nsd
        if (manager == null) {
            report("系统网络服务发现不可用，请检查网络权限")
            return@onMain
        }
        running = true
        generation++
        found.clear()
        announced.clear()
        publish()
        listOf(TYPE_PAIRING to SUFFIX_PAIRING, TYPE_CONNECT to SUFFIX_CONNECT).forEach { (type, suffix) ->
            val listener = listener(type, generation)
            listeners += listener
            try {
                manager.discoverServices(suffix, NsdManager.PROTOCOL_DNS_SD, listener)
            } catch (e: RuntimeException) {
                listeners.remove(listener)
                report("启动$type 服务发现失败（${e.javaClass.simpleName}）")
            }
        }
    }

    fun stop() = onMain {
        if (!running) return@onMain
        running = false
        generation++
        resolveQueue.removeAll { it.owner === this }
        listeners.forEach { listener ->
            try {
                nsd?.stopServiceDiscovery(listener)
            } catch (e: RuntimeException) {
                report("停止服务发现失败（${e.javaClass.simpleName}）")
            }
        }
        listeners.clear()
        announced.clear()
        found.clear()
        publish()
        // 已进入系统的 legacy 解析不能取消；等它回调后再处理下一项，旧结果由 generation 丢弃。
    }
}
