package com.sheepskip.app

import com.sheepskip.app.priv.AdbConnectionClient
import com.sheepskip.app.priv.Privilege
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AdbShellResultTest {
    @Test
    fun oneByteReadsPreserveUtf8AcrossFramesAndSeparateStderr() {
        val stdout = "开始\n".toByteArray(Charsets.UTF_8)
        val stderr = "警告\n".toByteArray(Charsets.UTF_8)
        val bytes = frame(1, stdout.copyOfRange(0, 1)) + frame(1, stdout.copyOfRange(1, stdout.size)) +
            frame(2, stderr.copyOfRange(0, 2)) + frame(2, stderr.copyOfRange(2, stderr.size)) +
            frame(1, "结束".toByteArray(Charsets.UTF_8)) + frame(3, byteArrayOf(3))
        val input = object : ByteArrayInputStream(bytes) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                super.read(buffer, offset, minOf(length, 1))
        }
        val result = AdbConnectionClient.decodeShell(input)
        assertFalse(result.ok)
        assertEquals(3, result.exitCode)
        assertEquals("开始\n警告\n结束", result.output)
        assertEquals("警告", result.error)
        assertEquals(Privilege.Channel.ADB, result.channel)
    }

    @Test
    fun aospOneByteZeroExitSucceedsEvenWithStderr() {
        val result = decode(frame(2, "提示".toByteArray(Charsets.UTF_8)) + frame(3, byteArrayOf(0)))
        assertTrue(result.ok)
        assertEquals(0, result.exitCode)
        assertEquals("提示", result.output)
        assertNull(result.error)
    }

    @Test
    fun nonzeroExitWithoutStderrKeepsUnsignedStatusAndDiagnostic() {
        val result = decode(frame(3, byteArrayOf(-1)))
        assertFalse(result.ok)
        assertEquals(255, result.exitCode)
        assertEquals("", result.output)
        assertEquals("ADB 命令退出码 255", result.error)
    }

    @Test
    fun truncatedHeadersAndPayloadsThrowEof() {
        listOf(header(1, 1).copyOf(4), header(1, 2) + byteArrayOf(65), header(3, 1)).forEach {
            assertThrows(EOFException::class.java) { decode(it) }
        }
    }

    @Test
    fun missingExitCannotBecomeSuccessfulResult() {
        listOf(byteArrayOf(), frame(1, "done".toByteArray())).forEach {
            assertThrows(EOFException::class.java) { decode(it) }
        }
    }

    @Test
    fun invalidKindsAndExitLengthsAreRejected() {
        listOf(header(0, 0), header(4, 0), header(255, 0), header(3, 0), header(3, 2)).forEach {
            assertEquals(IOException::class.java, assertThrows(IOException::class.java) { decode(it) }.javaClass)
        }
    }

    @Test
    fun oversizedAndUnsignedPayloadLengthsAreRejectedBeforeReadingPayload() {
        listOf(header(1, 1_048_577), header(2, -1)).forEach {
            assertEquals(IOException::class.java, assertThrows(IOException::class.java) { decode(it) }.javaClass)
        }
    }

    @Test
    fun combinedStdoutAndStderrCannotExceedOutputLimit() {
        val bytes = frame(1, ByteArray(1_048_576)) + header(2, 1)
        assertEquals(IOException::class.java, assertThrows(IOException::class.java) { decode(bytes) }.javaClass)
    }

    private fun decode(bytes: ByteArray) = AdbConnectionClient.decodeShell(ByteArrayInputStream(bytes))
    private fun frame(kind: Int, payload: ByteArray) = header(kind, payload.size) + payload
    private fun header(kind: Int, length: Int) = ByteBuffer.allocate(5)
        .order(ByteOrder.LITTLE_ENDIAN).put(kind.toByte()).putInt(length).array()
}
