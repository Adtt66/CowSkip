package com.sheepskip.app.ai

import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout

/** Endpoint is explicit; protocol URL construction and provider settings belong to the caller. */
class AiTextRequest(
    val endpoint: String,
    val protocol: AiTextProtocol,
    val body: String,
    headers: Map<String, String>,
) {
    val headers: Map<String, String> = headers.toMap()
    val byteSize: Long = body.encodeToByteArray().size.toLong() +
        endpoint.encodeToByteArray().size + this.headers.entries.sumOf {
            it.key.encodeToByteArray().size.toLong() + it.value.encodeToByteArray().size
        }

    init {
        val url = Url(endpoint)
        require(url.user.isNullOrEmpty() && url.password.isNullOrEmpty() && url.fragment.isEmpty()) {
            "AI endpoint must not contain credentials or fragment"
        }
        require(url.protocol == URLProtocol.HTTPS ||
            (url.protocol == URLProtocol.HTTP && url.host.lowercase() in setOf("127.0.0.1", "localhost", "::1", "[::1]"))) {
            "AI endpoint requires HTTPS (HTTP is allowed only for loopback)"
        }
        require(this.headers.keys.map { it.lowercase() }.distinct().size == this.headers.size) {
            "Duplicate AI request header"
        }
        this.headers.forEach { (name, value) ->
            require(name.isNotEmpty() && name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "!#$%&'*+-.^_`|~" }) {
                "Invalid AI request header name"
            }
            require(value.none { it == '\r' || it == '\n' || it == '\u0000' }) { "Invalid AI request header value" }
            require(name.lowercase() !in setOf("host", "content-length", "transfer-encoding", "connection", "content-type")) {
                "Reserved AI request header"
            }
        }
    }
}

/** No retries: one admitted task makes at most one HTTP request. */
class AiTransport(
    private val client: HttpClient,
    private val limits: AiResponseLimits = AiResponseLimits(),
) {
    init {
        require(client.pluginOrNull(HttpRedirect) == null) { "AI client must disable redirects" }
    }

    suspend fun post(request: AiTextRequest): AiReply = withTimeout(limits.deadlineMillis) {
        require(request.byteSize <= limits.requestBytes) { "AI request exceeds size limit" }
        client.preparePost(request.endpoint) {
            expectSuccess = false
            request.headers.forEach { (name, value) -> headers[name] = value }
            contentType(ContentType.Application.Json)
            setBody(request.body)
        }.execute { response ->
            val channel = response.bodyAsChannel()
            try {
                // Never expose an error body: some providers echo prompts or credentials.
                if (!response.status.isSuccess()) throw AiHttpFailure(response.status.value)
                val stream = response.contentType()?.withoutParameters() == ContentType.Text.EventStream
                if (stream) {
                    if (request.protocol != AiTextProtocol.ChatCompletions) {
                        throw AiProtocolFailure("Streaming is supported only for Chat Completions")
                    }
                    val framer = AiSseFramer(limits)
                    readChunks(channel, framer::feed)
                    framer.finish()
                } else {
                    val out = ByteArrayOutputStream()
                    readChunks(channel) { bytes, count -> out.write(bytes, 0, count); true }
                    val text = try {
                        out.toByteArray().decodeToString(throwOnInvalidSequence = true)
                    } catch (_: CharacterCodingException) {
                        throw AiProtocolFailure("Invalid AI response UTF-8")
                    }
                    AiResponseDecoder.parse(text, request.protocol, limits.outputChars)
                }
            } finally {
                channel.cancel(null)
            }
        }
    }

    private suspend fun readChunks(channel: ByteReadChannel, consume: (ByteArray, Int) -> Boolean) {
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val size = withTimeout(limits.idleMillis) { channel.readAvailable(buffer) }
            if (size < 0) return
            total += size
            if (total > limits.bodyBytes) throw AiProtocolFailure("AI response exceeds size limit")
            if (!consume(buffer, size)) return
        }
    }
}
