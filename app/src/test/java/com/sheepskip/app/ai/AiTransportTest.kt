package com.sheepskip.app.ai

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlinx.coroutines.*

/** Real loopback HTTP with the production OkHttp client; no external model or credential. */
class AiTransportTest {
    private val json = """{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}"""

    private class Server : AutoCloseable {
        val executor = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = this@Server.executor
            start()
        }
        val url get() = "http://127.0.0.1:${server.address.port}"
        fun route(path: String, handler: (HttpExchange) -> Unit) { server.createContext(path, handler) }
        override fun close() { server.stop(0); executor.shutdownNow() }
    }

    private fun HttpExchange.send(text: String, type: String = "application/json", status: Int = 200) {
        responseHeaders.set("Content-Type", type)
        val bytes = text.encodeToByteArray()
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
        close()
    }

    private fun request(server: Server, path: String = "/ai", body: String = "{}") =
        AiTextRequest(server.url + path, AiTextProtocol.ChatCompletions, body, mapOf("Authorization" to "Bearer TEST_SECRET"))

    @Test fun jsonSuccessAndClientShutdownReleasesJob() = runBlocking {
        Server().use { server ->
            server.route("/ai") { exchange ->
                assertEquals("Bearer TEST_SECRET", exchange.requestHeaders.getFirst("Authorization"))
                assertEquals("{}", exchange.requestBody.reader().readText())
                exchange.send(json)
            }
            val client = createAiClient()
            val clientJob = client.coroutineContext[Job]!!
            try { assertEquals(AiReply("ok"), AiTransport(client).post(request(server))) }
            finally { client.close() }
            withTimeout(5000) { clientJob.join() }
            assertTrue(clientJob.isCompleted)
        }
    }

    @Test fun redirectNeverReachesCredentialTarget() = runBlocking {
        Server().use { source -> Server().use { target ->
            val hits = AtomicInteger()
            target.route("/target") { hits.incrementAndGet(); it.send(json) }
            source.route("/ai") { exchange ->
                exchange.responseHeaders.set("Location", target.url + "/target")
                exchange.send("TEST_SECRET", status = 307)
            }
            createAiClient().use { client ->
                val failure = assertFailsWith<AiHttpFailure> { AiTransport(client).post(request(source)) }
                assertEquals(307, failure.status)
                assertFalse(failure.toString().contains("TEST_SECRET"))
                assertEquals(0, hits.get())
            }
        } }
    }

    @Test fun responseAndOutputAndRequestLimits() = runBlocking {
        Server().use { server ->
            val hits = AtomicInteger()
            server.route("/ai") { hits.incrementAndGet(); it.send(json) }
            createAiClient().use { client ->
                assertFailsWith<AiProtocolFailure> { AiTransport(client, AiResponseLimits(bodyBytes = 4)).post(request(server)) }
                assertFailsWith<AiProtocolFailure> { AiTransport(client, AiResponseLimits(outputChars = 1)).post(request(server)) }
                assertFailsWith<IllegalArgumentException> { AiTransport(client, AiResponseLimits(requestBytes = 1)).post(request(server)) }
                assertEquals(2, hits.get())
            }
        }
    }

    @Test fun httpErrorDoesNotReadOrEchoProviderSecrets() = runBlocking {
        Server().use { server ->
            server.route("/ai") { it.send("TEST_SECRET prompt", status = 401) }
            createAiClient().use { client ->
                val error = assertFailsWith<AiHttpFailure> { AiTransport(client).post(request(server)) }
                assertEquals(401, error.status)
                assertNull(error.cause)
                assertFalse(error.toString().contains("TEST_SECRET"))
            }
        }
    }

    @Test fun fragmentedSseStopsAtDoneWhileServerStaysOpen() = runBlocking {
        Server().use { server ->
            val release = CountDownLatch(1)
            server.route("/ai") { exchange ->
                exchange.responseHeaders.set("Content-Type", "text/event-stream; charset=UTF-8")
                exchange.sendResponseHeaders(200, 0)
                try {
                    val text = "data: {\"choices\":[{\"delta\":{\"content\":\"关闭\"},\"finish_reason\":\"stop\"}]}\r\n\r\ndata: [DONE]\r\n\r\n"
                    for (byte in text.encodeToByteArray()) { exchange.responseBody.write(byte.toInt()); exchange.responseBody.flush() }
                    release.await(5, TimeUnit.SECONDS)
                } finally { exchange.close() }
            }
            try {
                createAiClient().use { client ->
                    assertEquals(AiReply("关闭"), withTimeout(3000) { AiTransport(client).post(request(server)) })
                }
            } finally { release.countDown() }
        }
    }

    @Test fun idleDeadlineAndCancellationDoNotBlockQueue() = runBlocking {
        Server().use { server ->
            var entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            server.route("/stall") { exchange ->
                exchange.responseHeaders.set("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.write(": ping\n\n".encodeToByteArray())
                exchange.responseBody.flush()
                entered.complete(Unit)
                try { release.await(10, TimeUnit.SECONDS) } finally { exchange.close() }
            }
            server.route("/ai") { it.send(json) }
            try {
                createAiClient().use { client ->
                    assertFailsWith<TimeoutCancellationException> {
                        AiTransport(client, AiResponseLimits(idleMillis = 100, deadlineMillis = 2000)).post(request(server, "/stall"))
                    }
                    assertFailsWith<TimeoutCancellationException> {
                        AiTransport(client, AiResponseLimits(idleMillis = 2000, deadlineMillis = 100)).post(request(server, "/stall"))
                    }
                    entered = CompletableDeferred()
                    val queue = AiRequestQueue(this, process = AiTransport(client)::post)
                    try {
                        val stalled = queue.submit(request(server, "/stall"))
                        val next = queue.submit(request(server))
                        entered.await()
                        yield()
                        stalled.cancel()
                        assertEquals(AiReply("ok"), withTimeout(3000) { next.await() })
                    } finally { queue.close() }
                }
            } finally { release.countDown() }
        }
    }

    @Test fun disconnectedResponseDoesNotBlockFollowingRequest() = runBlocking {
        Server().use { server ->
            server.route("/broken") { exchange ->
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, 1000)
                try { exchange.responseBody.write("{\"choices\":".encodeToByteArray()) }
                finally { exchange.close() }
            }
            server.route("/ai") { it.send(json) }
            createAiClient().use { client ->
                val queue = AiRequestQueue(this, process = AiTransport(client, AiResponseLimits(deadlineMillis = 2000))::post)
                try {
                    val broken = queue.submit(request(server, "/broken"))
                    val next = queue.submit(request(server))
                    assertFailsWith<Exception> { withTimeout(3000) { broken.await() } }
                    assertEquals(AiReply("ok"), withTimeout(3000) { next.await() })
                } finally { queue.close() }
            }
        }
    }

    @Test fun callerOwnedHeadersAreFrozenAndRedirectClientIsRejected() {
        val headers = mutableMapOf("Authorization" to "Bearer original")
        val request = AiTextRequest("https://example.com/ai", AiTextProtocol.ChatCompletions, "{}", headers)
        headers["Authorization"] = "changed"
        assertEquals("Bearer original", request.headers["Authorization"])
        io.ktor.client.HttpClient(io.ktor.client.engine.okhttp.OkHttp).use { client ->
            assertFailsWith<IllegalArgumentException> { AiTransport(client) }
        }
    }

    @Test fun unsafeEndpointsAndInjectedHeadersRejected() {
        fun req(endpoint: String = "https://example.com/ai", headers: Map<String, String> = emptyMap()) =
            AiTextRequest(endpoint, AiTextProtocol.ChatCompletions, "{}", headers)
        for (url in listOf("http://example.com/ai", "https://user:pass@example.com/ai", "https://example.com/#secret")) {
            assertFailsWith<IllegalArgumentException> { req(url) }
        }
        for (headers in listOf(mapOf("Host" to "other"), mapOf("X-Test" to "value\r\nAuthorization: secret"),
            mapOf("Authorization" to "one", "authorization" to "two"))) {
            assertFailsWith<IllegalArgumentException> { req(headers = headers) }
        }
    }
}
