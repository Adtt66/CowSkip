package com.sheepskip.app.ai

import java.io.ByteArrayOutputStream
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*

/** Text protocols only; streaming is currently supported for Chat Completions. */
enum class AiTextProtocol { ChatCompletions, Responses, Anthropic }

data class AiReply(val content: String, val truncated: Boolean = false, val interrupted: Boolean = false)

class AiProtocolFailure(message: String) : Exception(message)
class AiHttpFailure(val status: Int) : Exception("AI HTTP $status")

data class AiResponseLimits(
    val requestBytes: Int = 2 * 1024 * 1024,
    val bodyBytes: Int = 4 * 1024 * 1024,
    val lineBytes: Int = 64 * 1024,
    val eventChars: Int = 256 * 1024,
    val outputChars: Int = 1024 * 1024,
    val events: Int = 20_000,
    val deadlineMillis: Long = 120_000,
    val idleMillis: Long = 30_000,
) {
    init {
        require(listOf(requestBytes, bodyBytes, lineBytes, eventChars, outputChars, events).all { it > 0 })
        require(deadlineMillis > 0 && idleMillis > 0)
    }
}

private fun requireAi(value: Boolean, message: String) {
    if (!value) throw AiProtocolFailure(message)
}

private fun aiObject(text: String): JsonObject = try {
    Json.parseToJsonElement(text) as? JsonObject ?: throw AiProtocolFailure("Invalid AI response object")
} catch (_: SerializationException) {
    // Decoder exceptions can include the source (prompt, page text or credentials).
    throw AiProtocolFailure("Invalid AI response JSON")
}

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull

object AiResponseDecoder {
    fun blocks(element: JsonElement?): String = when (element) {
        is JsonPrimitive -> if (element.isString) element.content else ""
        is JsonArray -> element.mapNotNull { part ->
            val block = part as? JsonObject ?: return@mapNotNull null
            if (block.string("type") in setOf("text", "output_text")) block.string("text") else null
        }.joinToString("")
        else -> ""
    }

    fun parse(body: String, protocol: AiTextProtocol, maxChars: Int = 1024 * 1024): AiReply {
        val root = aiObject(body)
        requireAi(root["error"] == null || root["error"] == JsonNull, "AI service returned an error")
        val choice = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
        val content = when (protocol) {
            AiTextProtocol.ChatCompletions -> blocks((choice?.get("message") as? JsonObject)?.get("content"))
            AiTextProtocol.Anthropic -> blocks(root["content"])
            AiTextProtocol.Responses -> (root["output"] as? JsonArray).orEmpty().mapNotNull { item ->
                val message = item as? JsonObject ?: return@mapNotNull null
                if (message.string("type") == "message") blocks(message["content"]) else null
            }.joinToString("").ifEmpty { blocks(root["output_text"]) }
        }
        requireAi(content.length <= maxChars, "AI output exceeds size limit")
        val truncated = when (protocol) {
            AiTextProtocol.ChatCompletions -> choice?.string("finish_reason") == "length"
            AiTextProtocol.Anthropic -> root.string("stop_reason") in setOf("max_tokens", "model_context_window_exceeded")
            AiTextProtocol.Responses -> root.string("status") == "incomplete" &&
                (root["incomplete_details"] as? JsonObject)?.string("reason") == "max_output_tokens"
        }
        val interrupted = when (protocol) {
            AiTextProtocol.ChatCompletions -> choice?.string("finish_reason") != "stop" && !truncated
            AiTextProtocol.Anthropic -> root.string("stop_reason") !in setOf("end_turn", "stop_sequence") && !truncated
            AiTextProtocol.Responses -> root.string("status") != "completed" && !truncated
        }
        requireAi(content.isNotBlank() || truncated || interrupted, "AI response has no text content")
        return AiReply(content, truncated, interrupted)
    }
}

/** 有界增量 SSE 分帧。 */
class AiSseFramer(private val limits: AiResponseLimits = AiResponseLimits()) {
    private val line = ByteArrayOutputStream()
    private val data = StringBuilder()
    private val content = StringBuilder()
    private var afterCr = false
    private var firstLine = true
    private var event = ""
    private var events = 0
    private var totalBytes = 0L
    private var reason: String? = null
    private var done = false

    fun feed(bytes: ByteArray, count: Int = bytes.size): Boolean {
        require(count in 0..bytes.size)
        if (done) return false
        totalBytes += count
        requireAi(totalBytes <= limits.bodyBytes, "AI response exceeds size limit")
        for (index in 0 until count) {
            val byte = bytes[index].toInt() and 0xff
            if (byte == 10 && afterCr) { afterCr = false; continue }
            afterCr = false
            if (byte == 10 || byte == 13) {
                dispatchLine()
                afterCr = byte == 13
                if (done) return false
            } else {
                requireAi(line.size() < limits.lineBytes, "AI SSE line exceeds size limit")
                line.write(byte)
            }
        }
        return true
    }

    private fun dispatchLine() {
        val decoded = try {
            line.toByteArray().decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw AiProtocolFailure("Invalid AI response UTF-8")
        }
        val text = if (firstLine) decoded.removePrefix("\uFEFF") else decoded
        firstLine = false
        line.reset()
        if (text.isEmpty()) { dispatchEvent(); return }
        if (text.startsWith(':')) return
        val name = text.substringBefore(':')
        val value = text.substringAfter(':', "").removePrefix(" ")
        when (name) {
            "event" -> event = value
            "data" -> {
                requireAi(data.length.toLong() + value.length + 1 <= limits.eventChars, "AI SSE event exceeds size limit")
                if (data.isNotEmpty()) data.append('\n')
                data.append(value)
            }
        }
    }

    private fun dispatchEvent() {
        requireAi(event != "error", "AI service returned a stream error")
        event = ""
        if (data.isEmpty()) return
        requireAi(++events <= limits.events, "AI SSE event count exceeds limit")
        val payload = data.toString()
        data.clear()
        if (payload.trim() == "[DONE]") { done = true; return }
        val chunk = aiObject(payload)
        requireAi(chunk["error"] == null || chunk["error"] == JsonNull, "AI service returned a stream error")
        val choice = (chunk["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return
        val text = AiResponseDecoder.blocks((choice["delta"] as? JsonObject)?.get("content"))
        requireAi(content.length.toLong() + text.length <= limits.outputChars, "AI output exceeds size limit")
        content.append(text)
        reason = choice.string("finish_reason") ?: reason
    }

    fun finish(): AiReply {
        if (!done) {
            if (line.size() > 0) dispatchLine()
            dispatchEvent()
        }
        // DONE alone does not prove a complete model response; a terminal reason is required.
        return AiReply(content.toString(), reason == "length", reason != "stop" && reason != "length")
    }
}
