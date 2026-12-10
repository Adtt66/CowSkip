package com.sheepskip.app.priv

import android.content.Context
import android.os.Build
import android.os.Looper
import io.github.muntashirakon.adb.AdbConnection
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.interfaces.RSAPrivateCrtKey
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/** 仅连接用户已配对的 adbd；不配对、不调用 su、不启动空闲心跳。 */
object AdbConnectionClient {
    private const val MAX_TIMEOUT_MS = 30_000L
    private const val MAX_OUTPUT_BYTES = 1024 * 1024
    private val operation = ReentrantLock()
    private val current = AtomicReference<Session?>()

    fun isConnected(): Boolean = current.get()?.let {
        it.verified && !it.closed.get() && it.adb?.isConnectionEstablished == true
    } == true

    /** 先解除可用状态、关闭实际 socket，不等待执行锁或上游 close() 的无限 join。 */
    fun close() { current.getAndSet(null)?.close() }

    fun connect(context: Context, host: String, port: Int): Privilege.Result = exclusive {
        if (port !in 1..65535) return@exclusive failure("ADB 端口无效")
        // 无线调试页面与 mDNS 均提供数字地址，禁止 DNS 解析绕过连接总超时。
        val address = host.removePrefix("[").removeSuffix("]")
        if (!address.matches(Regex("[0-9.]+|[0-9a-fA-F:]+(%[a-zA-Z0-9_.-]+)?")) ||
            ('.' !in address && ':' !in address)) return@exclusive failure("请使用设备的数字 IP 地址")
        val localAddress = InetAddress.getByName(address)
        if (!localAddress.isLoopbackAddress && NetworkInterface.getByInetAddress(localAddress) == null)
            return@exclusive failure("仅允许连接本机 ADB")
        if (!AdbKey.ensure(context)) return@exclusive failure("无法读取已配对的 ADB 身份")
        val manager = AdbKey.keyManager() ?: return@exclusive failure("ADB 身份不可用")
        val alias = manager.getClientAliases("RSA", null)?.firstOrNull()
            ?: return@exclusive failure("ADB RSA 身份不可用")
        val identityKey = manager.getPrivateKey(alias) as? RSAPrivateCrtKey
            ?: return@exclusive failure("ADB RSA 私钥不可用")
        // 上游 close() 会 destroy 私钥，且 TLSContext 静态缓存首个身份。
        // 密钥归 AdbKey 管理，借给库使用但不转移销毁权，防止二次连接失效。
        val key = object : RSAPrivateCrtKey by identityKey {
            override fun destroy() = Unit
            override fun isDestroyed() = false
        }
        val certificate = manager.getCertificateChain(alias)?.firstOrNull()
            ?: return@exclusive failure("ADB 证书不可用")
        close()
        val session = Session()
        current.set(session)
        val result = bounded(session, 15_000L) {
            // 只连本机回环地址，无中继、无额外搬运线程。上游构造没有 connect timeout；
            // 回环连接不经过 Wi-Fi 路由，若期限先到，迟到的连接也立即释放，绝不安装为可用。
            val adb = AdbConnection.create("127.0.0.1", port, key, certificate, Build.VERSION.SDK_INT)
            session.adb = adb
            if (session.closed.get() || current.get() !== session) {
                session.dispose(adb)
                throw IOException("ADB 连接已取消")
            }
            if (!adb.connect(8_000, TimeUnit.MILLISECONDS, true)) throw IOException("ADB 身份认证超时")
            val identity = readShell(session, "id")
            if (!identity.ok) identity
            else if (!Regex("(^|\\s)uid=(2000|0)(\\D|$)").containsMatchIn(identity.output))
                failure("ADB 返回的不是 shell/root 身份", identity.output)
            else {
                session.verified = true
                identity
            }
        }
        if (!result.ok || session.closed.get() || current.get() !== session) {
            current.compareAndSet(session, null)
            session.close()
            if (result.ok) failure("ADB 连接已取消", result.output) else result
        } else result
    }

    fun exec(command: String, timeoutMs: Long): Privilege.Result = exclusive {
        val session = current.get()?.takeIf { isConnected() } ?: return@exclusive failure("应用内 ADB 未连接")
        if (command.isBlank() || '\u0000' in command) return@exclusive failure("ADB 命令为空或包含 NUL")
        bounded(session, timeoutMs.coerceIn(1, MAX_TIMEOUT_MS)) { readShell(session, command) }
    }

    private inline fun exclusive(block: () -> Privilege.Result): Privilege.Result {
        if (Looper.myLooper() == Looper.getMainLooper()) return failure("ADB 连接和执行必须在后台线程调用")
        if (!operation.tryLock()) return failure("ADB 正在连接或执行，请稍后重试")
        return try { block() } catch (e: Exception) {
            failure(e.message ?: e.javaClass.simpleName)
        } finally { operation.unlock() }
    }

    private fun bounded(session: Session, timeoutMs: Long, block: () -> Privilege.Result): Privilege.Result {
        val done = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        val worker = Thread.currentThread()
        val timer = Timer("adb-deadline", true)
        timer.schedule(object : TimerTask() {
            override fun run() {
                if (done.compareAndSet(false, true)) {
                    timedOut.set(true)
                    current.compareAndSet(session, null)
                    session.close()
                    // 上游 open() 无条件 wait，除真实关闭 socket 外还需唤醒可能丢通知的等待。
                    worker.interrupt()
                }
            }
        }, timeoutMs)
        return try {
            val result = try { block() } catch (e: Exception) {
                current.compareAndSet(session, null)
                session.close()
                failure(e.message ?: e.javaClass.simpleName)
            }
            if (done.compareAndSet(false, true)) result
            else failure("ADB 操作超时（${timeoutMs}ms），连接已关闭", result.output)
        } finally {
            timer.cancel()
            if (timedOut.get()) Thread.interrupted()
        }
    }

    private fun readShell(session: Session, command: String): Privilege.Result {
        val adb = session.adb ?: throw IOException("ADB 连接不可用")
        adb.open("shell,v2,raw:$command").use { stream ->
            stream.openOutputStream().apply { write(byteArrayOf(4, 0, 0, 0, 0)); flush() }
            return decodeShell(stream.openInputStream())
        }
    }

    internal fun decodeShell(input: InputStream): Privilege.Result {
        val output = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        // shell v2 独立 5 字节头；可能跨多个 ADB WRTE，绝不能按一次 read 当一帧。
        while (true) {
                val header = readExactly(input, 5)
                val kind = header[0].toInt() and 255
                val size = (1..4).fold(0L) { n, i -> n or ((header[i].toLong() and 255) shl ((i - 1) * 8)) }
                if (kind !in 1..3 || size > MAX_OUTPUT_BYTES || size < 0)
                    throw IOException("ADB shell v2 帧无效")
                if (kind == 3 && size != 1L) throw IOException("ADB shell v2 退出帧长度无效")
                if (kind != 3 && output.size().toLong() + size > MAX_OUTPUT_BYTES)
                    throw IOException("ADB 输出超过 1 MiB 上限，连接已关闭")
                val payload = readExactly(input, size.toInt())
                if (kind == 3) {
                    val exit = payload[0].toInt() and 255
                    return Privilege.Result(exit == 0, exit, output.toString("UTF-8"), Privilege.Channel.ADB,
                        if (exit == 0) null else stderr.toString("UTF-8").trim().ifEmpty { "ADB 命令退出码 $exit" })
                }
                output.write(payload)
                if (kind == 2) stderr.write(payload)
        }
    }

    private fun readExactly(input: InputStream, count: Int): ByteArray {
        val bytes = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(bytes, offset, count - offset)
            if (n < 0) throw EOFException("ADB shell 在返回完整退出帧前已断开")
            if (n > 0) offset += n
        }
        return bytes
    }

    private fun failure(error: String, output: String = "") =
        Privilege.Result(false, -1, output, Privilege.Channel.ADB, error)

    private class Session {
        val closed = AtomicBoolean(false)
        @Volatile var verified = false
        @Volatile var adb: AdbConnection? = null

        fun dispose(connection: AdbConnection) {
            Thread({ runCatching { connection.close() } }, "adb-close")
                .apply { isDaemon = true; start() }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            verified = false
            adb?.let { dispose(it) }
        }
    }
}
