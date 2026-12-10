package com.sheepskip.app.ai

import kotlin.test.*
import kotlinx.serialization.json.*

/** Wire framing and completion evidence, not model quality. */
class AiResponseDecoderTest {
    private fun delta(text: String, reason: String? = null) = buildJsonObject {
        putJsonArray("choices") { add(buildJsonObject {
            putJsonObject("delta") { put("content", text) }
            put("finish_reason", reason?.let(::JsonPrimitive) ?: JsonNull)
        }) }
    }.toString()

    @Test fun utf8BomAndCrLfSplitAtEveryByte() {
        val bytes = ("\uFEFF: heartbeat\r\ndata: ${delta("关闭广告", "stop")}\r\n\r\ndata: [DONE]\r\n\r\n").encodeToByteArray()
        val parser = AiSseFramer()
        for (byte in bytes) parser.feed(byteArrayOf(byte))
        assertEquals(AiReply("关闭广告"), parser.finish())
    }

    @Test fun multilineDataAndEofFinishReason() {
        val parser = AiSseFramer()
        parser.feed("data: {\rdata: \"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}".encodeToByteArray())
        assertEquals(AiReply("ok"), parser.finish())
    }

    @Test fun doneCannotHideTruncationOrMissingFinish() {
        fun reply(reason: String?) = AiSseFramer().apply {
            feed("data: ${delta("partial", reason)}\n\ndata: [DONE]\n\ndata: invalid\n\n".encodeToByteArray())
        }.finish()
        assertTrue(reply(null).interrupted)
        assertEquals(AiReply("partial", truncated = true), reply("length"))
        assertTrue(reply("content_filter").interrupted)
    }

    @Test fun invalidUtf8AndProviderErrorsDoNotEchoSource() {
        val parser = AiSseFramer()
        parser.feed("data: ".encodeToByteArray())
        parser.feed(byteArrayOf(0xe4.toByte()))
        assertFailsWith<AiProtocolFailure> { parser.finish() }
        for (source in listOf("data: SECRET\n\n", "event: error\ndata: SECRET\n\n", "data: {\"error\":\"SECRET\"}\n\n")) {
            val error = assertFailsWith<AiProtocolFailure> { AiSseFramer().feed(source.encodeToByteArray()) }
            assertFalse(error.toString().contains("SECRET"))
            assertNull(error.cause)
        }
    }

    @Test fun allStreamBudgetsAreEnforced() {
        val wire = "data: ${delta("abcd")}\n\n"
        assertFailsWith<AiProtocolFailure> { AiSseFramer(AiResponseLimits(bodyBytes = 2)).feed(wire.encodeToByteArray()) }
        assertFailsWith<AiProtocolFailure> { AiSseFramer(AiResponseLimits(lineBytes = 2)).feed(wire.encodeToByteArray()) }
        assertFailsWith<AiProtocolFailure> { AiSseFramer(AiResponseLimits(eventChars = 2)).feed(wire.encodeToByteArray()) }
        assertFailsWith<AiProtocolFailure> { AiSseFramer(AiResponseLimits(outputChars = 2)).feed(wire.encodeToByteArray()) }
        assertFailsWith<AiProtocolFailure> { AiSseFramer(AiResponseLimits(events = 1)).feed((wire + wire).encodeToByteArray()) }
    }

    @Test fun jsonProtocolsRecognizeTextAndTruncation() {
        assertEquals(AiReply("hello"), AiResponseDecoder.parse(
            """{"choices":[{"message":{"content":"hello"},"finish_reason":"stop"}]}""", AiTextProtocol.ChatCompletions))
        assertEquals(AiReply("half", truncated = true), AiResponseDecoder.parse(
            """{"content":[{"type":"thinking","text":"ignore"},{"type":"text","text":"half"}],"stop_reason":"max_tokens"}""", AiTextProtocol.Anthropic))
        assertEquals(AiReply("ok"), AiResponseDecoder.parse(
            """{"output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}],"status":"completed"}""", AiTextProtocol.Responses))
        assertTrue(AiResponseDecoder.parse("""{"output_text":"half","status":"incomplete","incomplete_details":{"reason":"max_output_tokens"}}""", AiTextProtocol.Responses).truncated)
        assertTrue(AiResponseDecoder.parse("""{"output_text":"half","status":"failed"}""", AiTextProtocol.Responses).interrupted)
    }

    @Test fun jsonOutputLimitMalformedAndMissingText() {
        assertFailsWith<AiProtocolFailure> { AiResponseDecoder.parse("SECRET", AiTextProtocol.Responses) }
        assertFailsWith<AiProtocolFailure> { AiResponseDecoder.parse("""{"output_text":"123","status":"completed"}""", AiTextProtocol.Responses, 2) }
        assertFailsWith<AiProtocolFailure> { AiResponseDecoder.parse("""{"status":"completed"}""", AiTextProtocol.Responses) }
    }
}
