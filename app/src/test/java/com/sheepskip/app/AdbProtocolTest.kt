package com.sheepskip.app

import com.sheepskip.app.priv.AdbKey
import com.sheepskip.app.priv.AdbPairingPacket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey

class AdbProtocolTest {
    @Test
    fun packetHeaderUsesAospVersionTypeAndBigEndianLength() {
        val header = AdbPairingPacket.header(1, 8208)
        assertArrayEquals(byteArrayOf(1, 1, 0, 0, 0x20, 0x10), header)
        AdbPairingPacket.checkHeader(header, 1, 8208)
    }

    @Test
    fun packetRejectsWrongVersionTypeAndPayloadLengthBeforeAllocation() {
        val malformed = listOf(
            byteArrayOf(2, 0, 0, 0, 0, 32),
            byteArrayOf(1, 1, 0, 0, 0, 32),
            byteArrayOf(1, 0, -1, -1, -1, -1),
            byteArrayOf(1, 0, 0x7f, -1, -1, -1),
            byteArrayOf(1, 0, 0, 0, 0, 31),
            byteArrayOf(1, 0)
        )
        malformed.forEach { bytes ->
            assertThrows(IllegalArgumentException::class.java) {
                AdbPairingPacket.checkHeader(bytes, 0, 32)
            }
        }
    }

    @Test
    fun peerInfoRequires8192BytesGuidTypeAndTerminatedNonemptyGuid() {
        val peer = ByteArray(8192)
        peer[0] = 1
        "adb-test-device".toByteArray().copyInto(peer, 1)
        AdbPairingPacket.checkPeerInfo(peer)
        assertThrows(IllegalArgumentException::class.java) { AdbPairingPacket.checkPeerInfo(peer.copyOf(8191)) }
        assertThrows(IllegalArgumentException::class.java) {
            AdbPairingPacket.checkPeerInfo(peer.copyOf().also { it[0] = 0 })
        }
        assertThrows(IllegalArgumentException::class.java) {
            AdbPairingPacket.checkPeerInfo(ByteArray(8192).also { it[0] = 1 })
        }
        assertThrows(IllegalArgumentException::class.java) {
            AdbPairingPacket.checkPeerInfo(ByteArray(8192) { 65 }.also { it[0] = 1 })
        }
    }

    @Test
    fun rsaPublicKeyMatchesAndroid524ByteLittleEndianStructure() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val key = pair.public as RSAPublicKey
        val encoded = AdbKey.encodePublicKey(key)
        assertEquals(524, encoded.size)
        val buffer = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(64, buffer.int)
        val inverse = BigInteger.valueOf(buffer.int.toLong() and 0xffffffffL)
        val modulus = BigInteger(1, ByteArray(256).also { buffer.get(it) }.reversedArray())
        val rr = BigInteger(1, ByteArray(256).also { buffer.get(it) }.reversedArray())
        assertEquals(key.modulus, modulus)
        val radix = BigInteger.ONE.shiftLeft(32)
        assertEquals(radix.subtract(BigInteger.ONE), modulus.multiply(inverse).mod(radix))
        assertEquals(BigInteger.ONE.shiftLeft(4096).mod(modulus), rr)
        assertEquals(65537, buffer.int)
        assertEquals(0, buffer.remaining())
    }
}
