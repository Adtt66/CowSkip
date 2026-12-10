package com.sheepskip.app.ai

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AiRuleAssistantTest {
    private val source = """{"appId":"app.test","nodes":[
      {"id":0,"pid":-1,"attr":{"name":"Root","childCount":2,"index":0}},
      {"id":5,"pid":0,"attr":{"name":"Button","text":"跳过","childCount":0,"index":0}},
      {"id":9,"pid":0,"attr":{"name":"Button","text":"业务","childCount":0,"index":1}}
    ]}"""
    private val candidate = """{"id":"app.test","groups":[{"key":0,"name":"开屏广告","enable":true,"rules":[{"matches":"[text=\"跳过\"]"}]}]}"""

    @Test fun importedTreeKeepsIdsAndTargetsRealSelectedNode() {
        val snapshot = AiSnapshot.parse(source)
        val evidence = reviewAiCandidate(snapshot, setOf(5), candidate).single()
        assertEquals(5, evidence.target)
        assertTrue(evidence.selected)
        assertFalse(evidence.incomplete)
        assertEquals(false, admitAiCandidate(candidate, snapshot.appId).groups.single().enable)
    }

    @Test fun hitOutsideSelectionIsNotSelected() {
        val evidence = reviewAiCandidate(AiSnapshot.parse(source), setOf(9), candidate).single()
        assertEquals(5, evidence.target)
        assertFalse(evidence.selected)
    }

    @Test fun missingChildNeverCountsAsCompleteTreeEvidence() {
        val snapshot = AiSnapshot.parse(source.replace("\"childCount\":2", "\"childCount\":3"))
        assertTrue(reviewAiCandidate(snapshot, setOf(5), candidate).single().incomplete)
    }

    @Test fun malformedTopologyAndMissingCaptureAttributesRejected() {
        listOf(source.replace("\"id\":5", "\"id\":0"),
            source.replace("\"pid\":0", "\"pid\":-1"),
            source.replace("\"index\":1", "\"other\":1"),
            source.replace("\"pid\":0", "\"pid\":9")).forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { AiSnapshot.parse(bad) }
        }
    }

    @Test fun packageGlobalDuplicateAndUnknownActionAreRejected() {
        listOf(candidate.replace("app.test", "other.app"),
            candidate.replace("\"groups\":", "\"globalGroups\":[{}],\"groups\":"),
            candidate.replace("\"rules\":[", "\"scopeKeys\":[99],\"rules\":["),
            candidate.replace("\"matches\":", "\"action\":\"shell\",\"matches\":"),
            candidate.replace("\"matches\":", "\"preKeys\":[999],\"matches\":")).forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { admitAiCandidate(bad, "app.test") }
        }
    }

    @Test fun exclusionSelectorChecksFullOriginalTree() {
        val excluded = candidate.replace("\"matches\":", "\"excludeMatches\":\"[text=\\\"业务\\\"]\",\"matches\":")
        assertNull(reviewAiCandidate(AiSnapshot.parse(source), setOf(5), excluded).single().target)
    }

    @Test fun threeProtocolsSendFrozenSnapshotAndCorrectCredentials() {
        val snapshot = AiSnapshot.parse(source)
        AiTextProtocol.entries.forEach { protocol ->
            val request = buildAiRuleRequest(AiProviderSettings("https://example.test/api", "test-model", protocol),
                "secret-for-test", "只跳广告", snapshot, setOf(5))
            assertEquals(protocol, request.protocol)
            val json = Json.parseToJsonElement(request.body).jsonObject
            assertEquals("test-model", json.getValue("model").jsonPrimitive.content)
            assertTrue(request.body.contains("selectedIds"))
            assertTrue(request.body.contains("业务"))
            assertFalse(request.body.contains("secret-for-test"))
            assertEquals("secret-for-test", if (protocol == AiTextProtocol.Anthropic)
                request.headers["x-api-key"] else request.headers["Authorization"]?.removePrefix("Bearer "))
            assertFalse(Json.encodeToString(AiProviderSettings.serializer(), AiProviderSettings("https://example.test", "model", protocol)).contains("secret-for-test"))
        }
    }

    @Test fun productionSessionRequestReturnsCandidateForOriginalTreeReview() = kotlinx.coroutines.runBlocking {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val requests = java.util.concurrent.atomic.AtomicInteger()
        server.createContext("/model") { exchange ->
            requests.incrementAndGet()
            val received = exchange.requestBody.use { it.readBytes().decodeToString() }
            assertTrue(received.contains("selectedIds"))
            val response = buildJsonObject {
                putJsonArray("choices") { add(buildJsonObject {
                    putJsonObject("message") { put("content", candidate) }; put("finish_reason", "stop")
                }) }
            }.toString().encodeToByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }; exchange.close()
        }
        server.start()
        try {
            val snapshot = AiSnapshot.parse(source)
            val request = buildAiRuleRequest(AiProviderSettings("http://127.0.0.1:${server.address.port}/model", "test"),
                "", "跳过广告", snapshot, setOf(5))
            AiSession(this).use { session ->
                assertEquals(0, requests.get())
                val reply = session.queue.submit(request).await()
                assertFalse(reply.truncated || reply.interrupted)
                assertTrue(reviewAiCandidate(snapshot, setOf(5), reply.content).single().selected)
                assertEquals(1, requests.get())
            }
        } finally { server.stop(0) }
    }

    @Test fun generationRequiresValidSelectionAndEndpoint() {
        val snapshot = AiSnapshot.parse(source)
        assertThrows(IllegalArgumentException::class.java) {
            buildAiRuleRequest(AiProviderSettings("http://example.test", "test"), "", "目标", snapshot, setOf(5))
        }
        assertThrows(IllegalArgumentException::class.java) {
            buildAiRuleRequest(AiProviderSettings("https://example.test", "test"), "", "目标", snapshot, setOf(99))
        }
        assertThrows(IllegalArgumentException::class.java) { reviewAiCandidate(snapshot, emptySet(), candidate) }
    }
}
