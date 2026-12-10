package com.sheepskip.app.priv

import android.content.Context
import android.util.AtomicFile
import android.util.Base64
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.util.Date
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager

/** 持久化的 ADB RSA 身份；私钥必须可供独立 Conscrypt 使用，不能是 AndroidKeyStore 的不透明句柄。 */
object AdbKey {
    private const val ALIAS = "sheepskip_adb_rsa"
    @Volatile private var identity: Pair<PrivateKey, X509Certificate>? = null

    @Synchronized
    fun ensure(context: Context): Boolean = try {
        if (identity == null) {
            val file = File(context.noBackupFilesDir, "adb_identity.p12")
            val atomic = AtomicFile(file)
            // 文件权限来自应用私有目录；口令仅满足 PKCS12 格式要求，不作为额外保密层。
            val password = "sheepskip-local-adb".toCharArray()
            try {
                val store = KeyStore.getInstance("PKCS12")
                if (file.exists() || File(file.path + ".bak").exists()) {
                    atomic.openRead().use { store.load(it, password) }
                } else {
                    store.load(null, password)
                    val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
                    val name = X500Name("CN=SheepSkip")
                    val now = System.currentTimeMillis()
                    val cert = JcaX509CertificateConverter().getCertificate(
                        JcaX509v3CertificateBuilder(
                            name, BigInteger(160, SecureRandom()).setBit(159),
                            Date(now - 86_400_000L), Date(now + 315_360_000_000L), name, keys.public
                        ).build(JcaContentSignerBuilder("SHA256withRSA").build(keys.private))
                    )
                    store.setKeyEntry(ALIAS, keys.private, password, arrayOf(cert))
                    val output = atomic.startWrite()
                    try {
                        store.store(output, password)
                        atomic.finishWrite(output)
                    } catch (e: Exception) {
                        atomic.failWrite(output)
                        throw e
                    }
                }
                val key = store.getKey(ALIAS, password) as RSAPrivateCrtKey
                val cert = store.getCertificate(ALIAS) as X509Certificate
                val publicKey = cert.publicKey as RSAPublicKey
                require(key.modulus == publicKey.modulus && publicKey.modulus.bitLength() == 2048)
                require(publicKey.publicExponent == BigInteger.valueOf(65537))
                identity = key to cert
            } finally {
                password.fill('\u0000')
            }
        }
        true
    } catch (e: Exception) {
        android.util.Log.w("AdbKey", "Cannot initialize local ADB identity", e)
        false
    }

    /** ADB 的 524 字节 RSA 公钥结构，不是 X.509 SubjectPublicKeyInfo。 */
    internal fun encodePublicKey(key: RSAPublicKey): ByteArray {
        require(key.modulus.bitLength() == 2048 && key.publicExponent == BigInteger.valueOf(65537))
        fun littleEndian(value: BigInteger): ByteArray = value.toByteArray().reversedArray().copyOf(256)
        val radix = BigInteger.ONE.shiftLeft(32)
        return ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(64)
            .putInt(radix.subtract(key.modulus.mod(radix).modInverse(radix)).toInt())
            .put(littleEndian(key.modulus))
            .put(littleEndian(BigInteger.ONE.shiftLeft(4096).mod(key.modulus)))
            .putInt(key.publicExponent.toInt()).array()
    }

    fun publicKeyBase64(): String? = identity?.let {
        Base64.encodeToString(encodePublicKey(it.second.publicKey as RSAPublicKey), Base64.NO_WRAP)
    }

    fun fingerprint(): String? = identity?.let {
        MessageDigest.getInstance("MD5").digest(encodePublicKey(it.second.publicKey as RSAPublicKey))
            .joinToString(":") { byte -> "%02X".format(byte.toInt() and 0xff) }
    }

    internal fun privateKey(): PrivateKey? = identity?.first
    internal fun certificate(): X509Certificate? = identity?.second

    internal fun keyManager(): X509ExtendedKeyManager? = identity?.let { (key, cert) ->
        object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) =
                if (keyType == "RSA") arrayOf(ALIAS) else null
            override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) =
                if (types?.contains("RSA") == true) ALIAS else null
            override fun chooseEngineClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) =
                if (types?.contains("RSA") == true) ALIAS else null
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
            override fun getCertificateChain(alias: String?) = if (alias == ALIAS) arrayOf(cert) else null
            override fun getPrivateKey(alias: String?) = if (alias == ALIAS) key else null
        }
    }
}
