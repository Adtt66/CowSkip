package com.sheepskip.app.ai

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job

/** Explicit operation-session ownership, no Application startup, heartbeat or credential persistence. */
class AiSession(scope: CoroutineScope) : AutoCloseable {
    private val owner = requireNotNull(scope.coroutineContext[Job]) { "AI session requires a lifecycle Job" }
    private val client = createAiClient()
    val queue = AiRequestQueue(scope, process = AiTransport(client)::post)
    private val completion = owner.invokeOnCompletion { queue.close(); client.close() }

    override fun close() {
        completion.dispose()
        queue.close()
        client.close()
    }
}

/** Isolated credential-bearing pool, never used for rule subscription/version downloads. */
fun createAiClient() = HttpClient(OkHttp) {
    followRedirects = false
    engine {
        clientCacheSize = 0
        config {
            followRedirects(false)
            followSslRedirects(false)
            retryOnConnectionFailure(false)
        }
    }
}
