package com.sheepskip.app.priv

import android.os.Build
import com.sheepskip.app.data.RunLog
import io.github.muntashirakon.crypto.spake2.Spake2Context
import io.github.muntashirakon.crypto.spake2.Spake2Role
import org.conscrypt.Conscrypt
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Timer
import java.util.TimerTask
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** AOSP 配对：TLS 1.3 exporter 绑定 SPAKE2，再交换 AES-128-GCM 保护的 PeerInfo。 */
object AdbPairing {
    sealed class Result {
        object Success : Result()
        data class Failed(val reason: String) : Result()
    }

    private val lock = Any()
    private var active: Socket? = null

    fun cancel() {
        val socket = synchronized(lock) { active }
        runCatching { socket?.close() }
    }

    fun pair(host: String, port: Int, code: String): Result {
        if (code.length != 6 || code.any { it !in '0'..'9' }) return Result.Failed("配对码是六位数字")
        if (host.isBlank() || port !in 1..65535) return Result.Failed("配对地址或端口无效")
        RunLog.i("PAIR start $host:$port sdk=${Build.VERSION.SDK_INT}")
        val keyManager = AdbKey.keyManager() ?: return Result.Failed("本机密钥还没生成")
        val publicKey = AdbKey.publicKeyBase64() ?: return Result.Failed("本机密钥不可用")
        val raw = Socket()
        synchronized(lock) {
            if (Thread.currentThread().isInterrupted) {
                raw.close()
                return Result.Failed("配对已取消")
            }
            if (active != null) {
                raw.close()
                return Result.Failed("已有配对正在进行")
            }
            active = raw
        }
        val secrets = mutableListOf<ByteArray>()
        fun keep(bytes: ByteArray): ByteArray = bytes.also { secrets.add(it) }
        var spake: Spake2Context? = null
        var ownsSpake = false
        var tls: SSLSocket? = null
        val deadline = Timer("adb-pair-deadline", true)
        return try {
            // 总期限也覆盖慢速分片读取和阻塞写入，不能只依赖逐次读取超时。
            deadline.schedule(object : TimerTask() {
                override fun run() { runCatching { raw.close() } }
            }, 30_000L)
            raw.connect(InetSocketAddress(host, port), 5_000)
            RunLog.i("PAIR tcp ok")
            raw.soTimeout = 15_000
            raw.tcpNoDelay = true
            // 自签设备证书不走 CA 验证；对端身份由配对码和 TLS exporter 共同认证。
            val trust = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            })
            val context = SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider())
            context.init(arrayOf(keyManager), trust, SecureRandom())
            val socket = context.socketFactory.createSocket(raw, host, port, true) as SSLSocket
            tls = socket
            socket.enabledProtocols = arrayOf("TLSv1.3")
            socket.soTimeout = 15_000
            socket.startHandshake()
            RunLog.i("PAIR tls ok ${socket.session?.cipherSuite}")
            val exporter = keep(Conscrypt.exportKeyingMaterial(socket, "adb-label\u0000", null, 64)
                ?: throw IOException("TLS 密钥导出失败"))
            RunLog.i("PAIR exporter ok len=${exporter.size}")
            val password = keep(keep(code.toByteArray(Charsets.UTF_8)) + exporter)
            val auth = Spake2Context(
                Spake2Role.Alice, "adb pair client\u0000".toByteArray(), "adb pair server\u0000".toByteArray()
            )
            spake = auth
            ownsSpake = true
            val input = DataInputStream(socket.inputStream)
            val output = DataOutputStream(socket.outputStream)
            fun send(type: Int, payload: ByteArray) {
                output.write(AdbPairingPacket.header(type, payload.size))
                output.write(payload)
                output.flush()
            }
            fun receive(type: Int, size: Int): ByteArray {
                val header = ByteArray(6).also { input.readFully(it) }
                AdbPairingPacket.checkHeader(header, type, size)
                return keep(ByteArray(size)).also { input.readFully(it) }
            }
            // 上游 2.2.1 JNI 在 generate/process 失败时自行 free；失败后不可再碰该句柄。
            ownsSpake = false
            val message = auth.generateMessage(password)
            ownsSpake = true
            send(0, keep(message))
            RunLog.i("PAIR spake2 sent, waiting peer")
            val peerMessage = receive(0, 32)
            RunLog.i("PAIR spake2 recv")
            ownsSpake = false
            val material = auth.processMessage(peerMessage)
            ownsSpake = true
            keep(material)
            // RFC 5869 HKDF-SHA256，与 AOSP pairing_auth/aes_128_gcm.cpp 一致。
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
            val extracted = keep(mac.doFinal(material))
            mac.init(SecretKeySpec(extracted, "HmacSHA256"))
            val expanded = keep(mac.doFinal("adb pairing_auth aes-128-gcm key".toByteArray() + byteArrayOf(1)))
            val aesKey = keep(expanded.copyOf(16))
            fun crypt(mode: Int, bytes: ByteArray): ByteArray {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                // 两个方向的首包计数器各自从 0 开始，12 字节 nonce 均为零，无 AAD。
                cipher.init(mode, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, ByteArray(12)))
                return keep(cipher.doFinal(bytes))
            }
            val peerInfo = keep(ByteArray(8192))
            val encodedKey = "$publicKey SheepSkip@android\u0000".toByteArray(Charsets.UTF_8)
            encodedKey.copyInto(peerInfo, 1)
            send(1, crypt(Cipher.ENCRYPT_MODE, peerInfo))
            RunLog.i("PAIR peerinfo sent")
            val peer = crypt(Cipher.DECRYPT_MODE, receive(1, 8208))
            AdbPairingPacket.checkPeerInfo(peer)
            RunLog.i("PAIR peerinfo verified")
            Result.Success
        } catch (_: javax.crypto.AEADBadTagException) {
            RunLog.i("PAIR fail AEADBadTag（配对码不匹配）")
            Result.Failed("配对码错误或配对会话已失效")
        } catch (_: java.net.SocketTimeoutException) {
            RunLog.i("PAIR fail SocketTimeout")
            Result.Failed("配对连接超时，请重新打开系统配对码窗口")
        } catch (e: IOException) {
            RunLog.i("PAIR fail ${e.javaClass.simpleName}: ${e.message}")
            Result.Failed("配对连接中断（${e.javaClass.simpleName}），请重新打开系统配对码窗口")
        } catch (e: Exception) {
            RunLog.i("PAIR fail ${e.javaClass.simpleName}: ${e.message}")
            Result.Failed("配对握手失败，请检查配对码与配对端口")
        } catch (_: LinkageError) {
            RunLog.i("PAIR fail LinkageError")
            Result.Failed("本机加密组件不可用")
        } finally {
            deadline.cancel()
            secrets.forEach { it.fill(0) }
            if (ownsSpake) spake?.let { auth ->
                ownsSpake = false
                runCatching { auth.myMsg.fill(0) }
                runCatching { auth.destroy() }
            }
            runCatching { raw.close() }
            runCatching { tls?.close() }
            synchronized(lock) { if (active === raw) active = null }
        }
    }
}

/** 纯协议边界，便于 JVM 测试；长度在分配负载之前验证。 */
internal object AdbPairingPacket {
    fun header(type: Int, size: Int): ByteArray = ByteBuffer.allocate(6)
        .put(1.toByte()).put(type.toByte()).putInt(size).array()

    fun checkHeader(bytes: ByteArray, type: Int, size: Int) {
        require(bytes.size == 6) { "配对包头长度错误" }
        val header = ByteBuffer.wrap(bytes)
        require(header.get().toInt() == 1 && header.get().toInt() == type && header.int == size) {
            "配对包版本、类型或长度错误"
        }
    }

    fun checkPeerInfo(bytes: ByteArray) {
        require(bytes.size == 8192 && bytes[0].toInt() == 1) { "设备身份类型错误" }
        val end = (1 until bytes.size).firstOrNull { bytes[it] == 0.toByte() }
            ?: throw IllegalArgumentException("设备 GUID 未终止")
        require(end > 1 && (1 until end).all { bytes[it].toInt() in 33..126 }) { "设备 GUID 无效" }
    }
}
