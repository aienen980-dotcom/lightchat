package com.lightchat.app.network.anthropic

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.TokenUsage
import com.lightchat.app.model.ThinkingLevel
import com.lightchat.app.network.ChatErrorKind
import com.lightchat.app.network.ChatEvent
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.ModelClientException
import com.lightchat.app.network.RemoteModel
import com.lightchat.app.network.RequestTrace
import com.lightchat.app.network.ToolSpec
import com.lightchat.app.network.WireMessage
import com.lightchat.app.network.WireToolCall
import com.lightchat.app.network.jsonStringOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class AnthropicMessagesClientTest {
    private data class HttpErrorCase(
        val status: Int,
        val body: String,
        val kind: ChatErrorKind,
        val retryable: Boolean,
    )

    private lateinit var server: MockWebServer
    private lateinit var baseClient: OkHttpClient
    private lateinit var client: AnthropicMessagesClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        baseClient = OkHttpClient()
        client = AnthropicMessagesClient(baseClient)
    }

    @After
    fun tearDown() {
        server.shutdown()
        baseClient.dispatcher.executorService.shutdown()
        baseClient.connectionPool.evictAll()
    }

    private fun profile(
        baseUrl: String? = null,
        apiKey: String? = "sk-ant-test-secret-123",
        allowInsecureHttp: Boolean = true,
        headers: Map<String, String> = emptyMap(),
        timeoutSeconds: Int = 10,
    ): ApiProfile = ApiProfile(
        id = "profile-anthropic",
        name = "Anthropic Test",
        protocol = ApiProtocol.ANTHROPIC_MESSAGES,
        baseUrl = baseUrl ?: server.url("/v1").toString(),
        apiKey = apiKey,
        hasApiKey = apiKey != null,
        allowInsecureHttp = allowInsecureHttp,
        customHeaders = headers,
        defaultModelId = "claude-test",
        timeoutSeconds = timeoutSeconds,
    )

    private fun request(
        profile: ApiProfile = profile(),
        modelId: String = "claude-sonnet-4-5",
        messages: List<WireMessage> = listOf(WireMessage("user", "hi")),
        temperature: Double? = null,
        maxOutputTokens: Int? = null,
        conversationId: String? = null,
        thinkingLevel: ThinkingLevel = ThinkingLevel.AUTO,
        tools: List<ToolSpec> = emptyList(),
        requireToolCall: Boolean = false,
        requestTrace: RequestTrace? = null,
    ): ChatRequest = ChatRequest(
        profile = profile,
        modelId = modelId,
        messages = messages,
        temperature = temperature,
        maxOutputTokens = maxOutputTokens,
        conversationId = conversationId,
        thinkingLevel = thinkingLevel,
        tools = tools,
        requireToolCall = requireToolCall,
        requestTrace = requestTrace,
    )

    private suspend fun <T> runNetworkResult(block: suspend () -> T): T =
        withContext(Dispatchers.Default) {
            withTimeout(20_000) { block() }
        }

    private suspend fun collect(request: ChatRequest): List<ChatEvent> =
        runNetworkResult { client.streamChat(request).toList() }

    private suspend fun takeRequest(): RecordedRequest =
        server.takeRequest(5, TimeUnit.SECONDS)
            ?: throw AssertionError("No request was recorded by MockWebServer")

    private suspend fun expectedFailure(block: suspend () -> Unit): ModelClientException =
        runNetworkResult {
            try {
                block()
                throw AssertionError("Expected ModelClientException")
            } catch (failure: ModelClientException) {
                failure
            }
        }

    private fun event(name: String, data: String): String = "event: $name\ndata: $data"

    private fun sseBody(vararg events: String): String =
        events.joinToString("\n\n") + "\n\n"

    private fun minimalSse(text: String): String = sseBody(
        "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"$text\"}}",
        "data: {\"type\":\"message_stop\"}",
    )

    private fun sseResponse(
        body: String,
        contentType: String = "text/event-stream; charset=utf-8",
    ): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", contentType)
        .setBody(body)

    private fun jsonResponse(
        body: String,
        status: Int = 200,
        contentType: String = "application/json",
    ): MockResponse = MockResponse()
        .setResponseCode(status)
        .setHeader("Content-Type", contentType)
        .setBody(body)

    private fun started(vararg events: ChatEvent): List<ChatEvent> = buildList {
        add(ChatEvent.RequestStarted)
        addAll(events)
    }

    private fun assertStartedThenError(events: List<ChatEvent>): ChatEvent.Error {
        assertEquals("Expected exactly [RequestStarted, Error] but got $events", 2, events.size)
        assertEquals(ChatEvent.RequestStarted, events[0])
        return events[1] as ChatEvent.Error
    }

    private fun RecordedRequest.headerValues(name: String): List<String> =
        (0 until headers.size)
            .filter { headers.name(it).equals(name, ignoreCase = true) }
            .map { headers.value(it) }

    @Test
    fun streamsThinkingTextUsageAndFinishWithExpectedRequest() = runTest {
        val body = sseBody(
            event("ping", """{"type":"ping"}"""),
            event(
                "message_start",
                """{"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant","model":"claude-sonnet-4-5","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":12,"output_tokens":1}}}""",
            ),
            event(
                "content_block_start",
                """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""",
            ),
            event(
                "content_block_delta",
                """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"plan "}}""",
            ),
            event(
                "content_block_delta",
                """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"more"}}""",
            ),
            event(
                "content_block_delta",
                """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"sig-abc"}}""",
            ),
            event("content_block_stop", """{"type":"content_block_stop","index":0}"""),
            event(
                "content_block_start",
                """{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
            ),
            event(
                "content_block_delta",
                """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"Hel"}}""",
            ),
            event(
                "content_block_delta",
                """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"lo"}}""",
            ),
            event("content_block_stop", """{"type":"content_block_stop","index":1}"""),
            event(
                "message_delta",
                """{"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":8}}""",
            ),
            event("message_stop", """{"type":"message_stop"}"""),
        )
        server.enqueue(sseResponse(body))
        val events = collect(request())
        assertEquals(
            started(
                ChatEvent.ReasoningDelta("plan "),
                ChatEvent.ReasoningDelta("more"),
                ChatEvent.TextDelta("Hel"),
                ChatEvent.TextDelta("lo"),
                ChatEvent.UsageUpdated(TokenUsage(12, 8, 20, null)),
                ChatEvent.Finish("stop"),
            ),
            events,
        )
        val recorded = takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/messages", recorded.path)
        assertEquals("sk-ant-test-secret-123", recorded.getHeader("x-api-key"))
        assertEquals("2023-06-01", recorded.getHeader("anthropic-version"))
        assertEquals("text/event-stream", recorded.getHeader("Accept"))
        assertTrue(recorded.getHeader("Content-Type").orEmpty().startsWith("application/json"))
        assertTrue(recorded.headerValues("Authorization").isEmpty())
        assertEquals(listOf("sk-ant-test-secret-123"), recorded.headerValues("x-api-key"))
        assertFalse(recorded.path.orEmpty().contains("sk-ant"))

        val payload = Json.parseToJsonElement(recorded.body.readUtf8()) as JsonObject
        assertEquals("claude-sonnet-4-5", payload.jsonStringOrNull("model"))
        assertEquals("4096", payload["max_tokens"].toString())
        assertEquals("true", payload["stream"].toString())
        assertNull(payload["temperature"])
        assertNull(payload["system"])
        val messages = payload["messages"] as JsonArray
        assertEquals(1, messages.size)
        val message = messages.single() as JsonObject
        assertEquals("user", message.jsonStringOrNull("role"))
        assertEquals("hi", message.jsonStringOrNull("content"))
        assertNull(payload["choices"])
    }

    @Test
    fun requestBodyExtractsSystemSkipsUnsupportedRolesAndIncludesOptionalParams() = runTest {
        val body = sseBody(
            event("message_start", """{"type":"message_start","message":{"usage":{"input_tokens":1}}}"""),
            event(
                "content_block_delta",
                """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}""",
            ),
            event("message_stop", """{"type":"message_stop"}"""),
        )
        server.enqueue(sseResponse(body))
        val messages = listOf(
            WireMessage("system", "be brief"),
            WireMessage("system", "   "),
            WireMessage("system", "second rule"),
            WireMessage("user", "hello"),
            WireMessage("assistant", "hi there"),
            WireMessage("developer", "ignored"),
            WireMessage("USER", "again"),
            WireMessage(" assistant ", "trimmed role"),
        )
        val events = collect(
            request(
                messages = messages,
                temperature = 0.25,
                maxOutputTokens = 128,
            )
        )
        assertEquals(
            started(
                ChatEvent.TextDelta("ok"),
                ChatEvent.UsageUpdated(TokenUsage(1, null, 1, null)),
                ChatEvent.Finish(null),
            ),
            events,
        )
        val recorded = takeRequest()
        assertEquals("/v1/messages", recorded.path)
        val payload = Json.parseToJsonElement(recorded.body.readUtf8()) as JsonObject
        assertEquals("128", payload["max_tokens"].toString())
        assertEquals("true", payload["stream"].toString())
        assertEquals("0.25", payload["temperature"].toString())
        assertEquals("be brief\n\nsecond rule", payload.jsonStringOrNull("system"))
        assertNull(payload["top_p"])
        assertNull(payload["stop"])
        assertNull(payload["stream_options"])
        assertNull(payload["tools"])
        assertNull(payload["max_completion_tokens"])
        assertNull(payload["n"])
        val sentMessages = payload["messages"] as JsonArray
        assertEquals(4, sentMessages.size)
        val roles = sentMessages.map { (it as JsonObject).jsonStringOrNull("role") }
        assertEquals(listOf("user", "assistant", "user", "assistant"), roles)
        val contents = sentMessages.map { (it as JsonObject).jsonStringOrNull("content") }
        assertEquals(listOf("hello", "hi there", "again", "trimmed role"), contents)
    }

    @Test
    fun urlNormalizationVariantsResolveToV1Messages() = runTest {
        val cases = listOf(
            "/" to "/v1/messages",
            "/v1" to "/v1/messages",
            "/v1/" to "/v1/messages",
            "/v1/messages" to "/v1/messages",
            "/v1/messages/" to "/v1/messages",
            "/v1/models" to "/v1/messages",
            "/proxy/anthropic" to "/proxy/anthropic/v1/messages",
            "/proxy/anthropic/v1/" to "/proxy/anthropic/v1/messages",
            "/proxy/anthropic/v1/messages" to "/proxy/anthropic/v1/messages",
            "/gateway/v1/models" to "/gateway/v1/messages",
        )
        for ((basePath, expectedPath) in cases) {
            server.enqueue(sseResponse(minimalSse("ok")))
            val events = collect(request(profile(baseUrl = server.url(basePath).toString())))
            assertEquals(
                "base $basePath events",
                started(ChatEvent.TextDelta("ok"), ChatEvent.Finish(null)),
                events,
            )
            val recorded = takeRequest()
            assertEquals("base $basePath path", expectedPath, recorded.path)
            assertFalse("base $basePath leaked key", recorded.path.orEmpty().contains("sk-ant"))
        }
    }

    @Test
    fun modelsUrlNormalizationVariantsResolveToV1Models() = runTest {
        val cases = listOf(
            "/" to "/v1/models?limit=1000",
            "/v1" to "/v1/models?limit=1000",
            "/v1/messages" to "/v1/models?limit=1000",
            "/v1/models" to "/v1/models?limit=1000",
            "/proxy/anthropic/v1/messages" to "/proxy/anthropic/v1/models?limit=1000",
        )
        for ((basePath, expectedPath) in cases) {
            server.enqueue(jsonResponse("""{"data":[{"id":"m1"}],"has_more":false}"""))
            val models = runNetworkResult {
                client.listModels(profile(baseUrl = server.url(basePath).toString()))
            }
            assertEquals("base $basePath models", listOf(RemoteModel("m1", null, null)), models)
            assertEquals("base $basePath path", expectedPath, takeRequest().path)
        }
    }

    @Test
    fun listModelsPaginatesParsesDedupesAndSendsRequiredHeaders() = runTest {
        server.enqueue(
            jsonResponse(
                """{"data":[{"type":"model","id":"claude-a","display_name":"Claude A"},{"id":"claude-b"},{"id":"   "},{"no_id":true},"junk"],"has_more":true,"first_id":"claude-a","last_id":"claude-b"}""",
            )
        )
        server.enqueue(
            jsonResponse(
                """{"data":[{"id":"claude-b","display_name":"Duplicate B"},{"id":"claude-c","display_name":"  Claude C  "}],"has_more":false,"first_id":"claude-b","last_id":"claude-c"}""",
            )
        )
        val models = runNetworkResult {
            client.listModels(profile(baseUrl = server.url("/v1/messages").toString()))
        }
        assertEquals(
            listOf(
                RemoteModel("claude-a", "Claude A", null),
                RemoteModel("claude-b", null, null),
                RemoteModel("claude-c", "Claude C", null),
            ),
            models,
        )
        val first = takeRequest()
        assertEquals("GET", first.method)
        assertEquals("/v1/models?limit=1000", first.path)
        assertEquals("sk-ant-test-secret-123", first.getHeader("x-api-key"))
        assertEquals("2023-06-01", first.getHeader("anthropic-version"))
        assertEquals("application/json", first.getHeader("Accept"))
        assertEquals("application/json", first.getHeader("Content-Type"))
        assertEquals(0L, first.body.size)
        val second = takeRequest()
        assertEquals("GET", second.method)
        assertEquals("/v1/models?limit=1000&after_id=claude-b", second.path)
        assertEquals("sk-ant-test-secret-123", second.getHeader("x-api-key"))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun listModelsStopsWhenCursorRepeats() = runTest {
        server.enqueue(jsonResponse("""{"data":[{"id":"m1"}],"has_more":true,"last_id":"cursor-1"}"""))
        server.enqueue(jsonResponse("""{"data":[{"id":"m2"}],"has_more":true,"last_id":"cursor-1"}"""))
        server.enqueue(jsonResponse("""{"data":[{"id":"m3"}],"has_more":false,"last_id":"cursor-2"}"""))
        val models = runNetworkResult { client.listModels(profile()) }
        assertEquals(listOf(RemoteModel("m1", null, null), RemoteModel("m2", null, null)), models)
        assertEquals(2, server.requestCount)
        assertEquals("/v1/models?limit=1000", takeRequest().path)
        assertEquals("/v1/models?limit=1000&after_id=cursor-1", takeRequest().path)
    }

    @Test
    fun listModelsStopsAfterMaximumPages() = runTest {
        for (index in 0 until 25) {
            server.enqueue(
                jsonResponse("""{"data":[{"id":"model-$index"}],"has_more":true,"last_id":"cursor-$index"}""")
            )
        }
        val models = runNetworkResult { client.listModels(profile()) }
        assertEquals(20, models.size)
        assertEquals("model-0", models.first().id)
        assertEquals("model-19", models.last().id)
        assertEquals(20, server.requestCount)
        for (index in 0 until 20) {
            val expectedPath = if (index == 0) {
                "/v1/models?limit=1000"
            } else {
                "/v1/models?limit=1000&after_id=cursor-${index - 1}"
            }
            assertEquals("page $index", expectedPath, takeRequest().path)
        }
    }

    @Test
    fun httpErrorsEmitExactlyOneTerminalErrorWithMappedKindAndRedactedDetails() = runTest {
        val cases = listOf(
            HttpErrorCase(
                400,
                """{"type":"error","error":{"type":"invalid_request_error","message":"prompt is too long: 210000 tokens > 200000 maximum"}}""",
                ChatErrorKind.CONTEXT_LENGTH,
                false,
            ),
            HttpErrorCase(
                401,
                """{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key: sk-ant-test-secret-123"}}""",
                ChatErrorKind.AUTH,
                false,
            ),
            HttpErrorCase(
                403,
                """{"type":"error","error":{"type":"permission_error","message":"forbidden"}}""",
                ChatErrorKind.FORBIDDEN,
                false,
            ),
            HttpErrorCase(
                404,
                """{"type":"error","error":{"type":"not_found_error","message":"model not found"}}""",
                ChatErrorKind.NOT_FOUND,
                false,
            ),
            HttpErrorCase(
                429,
                """{"type":"error","error":{"type":"rate_limit_error","message":"rate limit exceeded"}}""",
                ChatErrorKind.RATE_LIMIT,
                true,
            ),
            HttpErrorCase(
                500,
                """{"type":"error","error":{"type":"api_error","message":"internal server error"}}""",
                ChatErrorKind.SERVER,
                true,
            ),
            HttpErrorCase(
                529,
                """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}""",
                ChatErrorKind.SERVER,
                true,
            ),
        )
        for (case in cases) {
            server.enqueue(jsonResponse(case.body, status = case.status))
            val events = collect(request())
            val error = assertStartedThenError(events)
            assertEquals("HTTP ${case.status} kind", case.kind, error.kind)
            assertEquals("HTTP ${case.status} code", case.status, error.httpCode)
            assertEquals("HTTP ${case.status} retryable", case.retryable, error.retryable)
            assertFalse(
                "HTTP ${case.status} detail leaked key",
                error.detail.orEmpty().contains("sk-ant-test-secret-123"),
            )
            takeRequest()
        }
    }

    @Test
    fun errorEventIsSanitizedAndTerminal() = runTest {
        val body = sseBody(
            event(
                "message_start",
                """{"type":"message_start","message":{"usage":{"input_tokens":5}}}""",
            ),
            event(
                "content_block_delta",
                """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"partial"}}""",
            ),
            event(
                "error",
                """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded while using sk-ant-test-secret-123"}}""",
            ),
            event("message_stop", """{"type":"message_stop"}"""),
        )
        server.enqueue(sseResponse(body))
        val events = collect(request())
        assertEquals(3, events.size)
        assertEquals(ChatEvent.RequestStarted, events[0])
        assertEquals(ChatEvent.TextDelta("partial"), events[1])
        val error = events[2] as ChatEvent.Error
        assertEquals(ChatErrorKind.SERVER, error.kind)
        assertEquals("Overloaded while using [redacted]", error.detail)
        assertNull(error.httpCode)
        assertTrue(error.retryable)
        assertFalse(error.detail.orEmpty().contains("sk-ant-test-secret-123"))
        takeRequest()
    }

    @Test
    fun emptyAndPingOnlyEventStreamsEmitSingleError() = runTest {
        val bodies = listOf("", sseBody(event("ping", """{"type":"ping"}""")))
        for (body in bodies) {
            server.enqueue(sseResponse(body))
            val events = collect(request())
            val error = assertStartedThenError(events)
            assertEquals(ChatErrorKind.UNKNOWN, error.kind)
            assertEquals("The server returned an empty or unreadable response", error.detail)
            assertFalse(error.retryable)
            assertNull(error.httpCode)
            takeRequest()
        }
    }

    @Test
    fun eofWithoutMessageStopOrStopReasonPreservesPartialTextAndKnownUsage() = runTest {
        val body = sseBody(
            event(
                "message_start",
                """{"type":"message_start","message":{"usage":{"input_tokens":3}}}""",
            ),
            event(
                "content_block_delta",
                """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"partial"}}""",
            ),
        )
        server.enqueue(sseResponse(body))
        val events = collect(request())
        assertEquals(
            started(
                ChatEvent.TextDelta("partial"),
                ChatEvent.UsageUpdated(TokenUsage(3, null, 3, null)),
                ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true),
            ),
            events,
        )
        takeRequest()
    }

    @Test
    fun eventFieldTypeIsUsedWhenJsonTypeIsMissing() = runTest {
        val body = sseBody(
            "event: message_start\ndata: {\"message\":{\"usage\":{\"input_tokens\":2}}}",
            "event: content_block_delta\ndata: {\"delta\":{\"type\":\"text_delta\",\"text\":\"from-event\"}}",
            "event: message_stop\ndata: {}",
        )
        server.enqueue(sseResponse(body))
        val events = collect(request())
        assertEquals(
            started(
                ChatEvent.TextDelta("from-event"),
                ChatEvent.UsageUpdated(TokenUsage(2, null, 2, null)),
                ChatEvent.Finish(null),
            ),
            events,
        )
        takeRequest()
    }

    @Test
    fun chunkedCrlfStreamWithMultibyteTextIsReassembled() = runTest {
        val body = sseBody(
            event(
                "content_block_delta",
                """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"你好"}}""",
            ),
            event(
                "content_block_delta",
                """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"，世界"}}""",
            ),
            event("message_stop", """{"type":"message_stop"}"""),
        ).replace("\n", "\r\n")
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                .setChunkedBody(body, 1)
        )
        val events = collect(request())
        assertEquals(
            started(
                ChatEvent.TextDelta("你好"),
                ChatEvent.ReasoningDelta("，世界"),
                ChatEvent.Finish(null),
            ),
            events,
        )
        takeRequest()
    }

    @Test
    fun nonSseJsonSuccessFallsBackToNonStreamingParser() = runTest {
        server.enqueue(
            jsonResponse(
                """{"id":"msg_1","type":"message","role":"assistant","content":[{"type":"thinking","thinking":"why"},{"type":"text","text":"plain answer"}],"model":"claude-sonnet-4-5","stop_reason":"max_tokens","stop_sequence":null,"usage":{"input_tokens":4,"output_tokens":6}}""",
            )
        )
        val events = collect(request())
        assertEquals(
            started(
                ChatEvent.ReasoningDelta("why"),
                ChatEvent.TextDelta("plain answer"),
                ChatEvent.UsageUpdated(TokenUsage(4, 6, 10, null)),
                ChatEvent.Finish("length"),
            ),
            events,
        )
        takeRequest()
    }

    @Test
    fun nonSseNonJsonSuccessEmitsSingleError() = runTest {
        server.enqueue(jsonResponse("not json", contentType = "text/plain"))
        val events = collect(request())
        val error = assertStartedThenError(events)
        assertEquals(ChatErrorKind.UNKNOWN, error.kind)
        assertEquals("The server returned an unreadable response", error.detail)
        assertFalse(error.retryable)
        takeRequest()
    }

    @Test
    fun customHeadersCannotOverrideAuthOrProtocolHeaders() = runTest {
        server.enqueue(sseResponse(minimalSse("ok")))
        val headers = mapOf(
            "x-api-key" to "attacker-key",
            "X-Api-Key" to "another-attacker-key",
            "Authorization" to "Bearer attacker",
            "content-type" to "text/plain",
            "Accept" to "application/xml",
            "Anthropic-Version" to "1999-01-01",
            "anthropic-beta" to "interleaved-thinking-2025-05-14",
            "X-Trace" to "trace-1",
        )
        val events = collect(
            request(profile(apiKey = "sk-ant-real-key-999", headers = headers))
        )
        assertEquals(
            started(ChatEvent.TextDelta("ok"), ChatEvent.Finish(null)),
            events,
        )
        val recorded = takeRequest()
        assertEquals(listOf("sk-ant-real-key-999"), recorded.headerValues("x-api-key"))
        assertTrue(recorded.headerValues("Authorization").isEmpty())
        assertTrue(recorded.getHeader("Content-Type").orEmpty().startsWith("application/json"))
        assertEquals("text/event-stream", recorded.getHeader("Accept"))
        assertEquals("2023-06-01", recorded.getHeader("anthropic-version"))
        assertEquals("interleaved-thinking-2025-05-14", recorded.getHeader("anthropic-beta"))
        assertEquals("trace-1", recorded.getHeader("X-Trace"))
    }

    @Test
    fun blankApiKeyOmitsXApiKeyAndPreservesCustomAuthHeaders() = runTest {
        server.enqueue(sseResponse(minimalSse("ok")))
        val headers = mapOf(
            "x-api-key" to "custom-key",
            "Authorization" to "Token custom-secret",
            "X-Trace" to "trace-1",
        )
        val events = collect(request(profile(apiKey = null, headers = headers)))
        assertEquals(
            started(ChatEvent.TextDelta("ok"), ChatEvent.Finish(null)),
            events,
        )
        val recorded = takeRequest()
        assertEquals(listOf("custom-key"), recorded.headerValues("x-api-key"))
        assertEquals(listOf("Token custom-secret"), recorded.headerValues("Authorization"))
        assertEquals("trace-1", recorded.getHeader("X-Trace"))
        assertEquals("2023-06-01", recorded.getHeader("anthropic-version"))
    }

    @Test
    fun apiKeyIsTrimmedBeforeBeingSent() = runTest {
        server.enqueue(sseResponse(minimalSse("ok")))
        collect(request(profile(apiKey = "  sk-ant-trimmed-key  ")))
        val recorded = takeRequest()
        assertEquals(listOf("sk-ant-trimmed-key"), recorded.headerValues("x-api-key"))
    }

    @Test
    fun openCodeSessionHeaderIsAddedOnlyToStreamingMessagesRequests() = runTest {
        val gatewayBase = server.url("/inference/go").toString()
        server.enqueue(sseResponse(minimalSse("ok")))
        val gatewayEvents = collect(
            request(
                profile = profile(baseUrl = gatewayBase),
                conversationId = "conversation-123",
            )
        )
        assertEquals(
            started(ChatEvent.TextDelta("ok"), ChatEvent.Finish(null)),
            gatewayEvents,
        )
        val first = takeRequest()
        assertEquals("/inference/go/v1/messages", first.path)
        assertEquals("conversation-123", first.getHeader("x-opencode-session"))
        assertEquals("conversation-123", first.getHeader("x-session-id"))

        server.enqueue(sseResponse(minimalSse("ok")))
        collect(
            request(
                profile = profile(
                    baseUrl = gatewayBase,
                    headers = mapOf("x-opencode-session" to "custom-session"),
                ),
                conversationId = "conversation-123",
            )
        )
        val custom = takeRequest()
        assertEquals("custom-session", custom.getHeader("x-opencode-session"))
        assertEquals("conversation-123", custom.getHeader("x-session-id"))

        server.enqueue(sseResponse(minimalSse("ok")))
        collect(request(profile = profile(baseUrl = server.url("/v1").toString())))
        val noConversation = takeRequest()
        assertNull(noConversation.getHeader("x-opencode-session"))
        assertNull(noConversation.getHeader("x-session-id"))

        server.enqueue(sseResponse(minimalSse("ok")))
        collect(
            request(
                profile = profile(baseUrl = server.url("/v1").toString()),
                conversationId = "conv-ordinary",
            )
        )
        val ordinary = takeRequest()
        assertNull(ordinary.getHeader("x-opencode-session"))
        assertEquals("conv-ordinary", ordinary.getHeader("x-session-id"))

        server.enqueue(sseResponse(minimalSse("ok")))
        collect(
            request(
                profile = profile(baseUrl = gatewayBase),
                conversationId = "conversation-456",
            )
        )
        val later = takeRequest()
        assertEquals("conversation-456", later.getHeader("x-opencode-session"))
        assertEquals("conversation-456", later.getHeader("x-session-id"))

        server.enqueue(jsonResponse("""{"data":[{"id":"m1"}],"has_more":false}"""))
        val models = runNetworkResult { client.listModels(profile(baseUrl = gatewayBase)) }
        assertEquals(listOf(RemoteModel("m1", null, null)), models)
        val modelsRequest = takeRequest()
        assertEquals("/inference/go/v1/models?limit=1000", modelsRequest.path)
        assertNull(modelsRequest.getHeader("x-opencode-session"))
        assertNull(modelsRequest.getHeader("x-session-id"))
    }

    @Test
    fun streamingCapturesUpstreamHeadersCachedUsageAndBodyResponseIdFallback() = runTest {
        val body = sseBody(
            event(
                "message_start",
                """{"type":"message_start","message":{"id":"msg_anthropic_123456","type":"message","role":"assistant","content":[],"usage":{"input_tokens":10,"output_tokens":1,"cache_read_input_tokens":6}}}""",
            ),
            event(
                "content_block_delta",
                """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}""",
            ),
            event("message_stop", """{"type":"message_stop"}"""),
        )

        server.enqueue(
            sseResponse(body)
                .addHeader("x-request-id", "req_header_123456")
                .addHeader("Server-Timing", "edge;dur=5, origin;dur=47"),
        )
        val headerTrace = RequestTrace()
        val events = collect(request(requestTrace = headerTrace))
        assertTrue(events.contains(ChatEvent.UsageUpdated(TokenUsage(10, 1, 11, null, cachedTokens = 6))))
        assertEquals("req_head", headerTrace.snapshot().responseIdPrefix)
        assertEquals(47L, headerTrace.snapshot().upstreamMs)

        server.enqueue(sseResponse(body))
        val bodyTrace = RequestTrace()
        collect(request(requestTrace = bodyTrace))
        assertEquals("msg_anth", bodyTrace.snapshot().responseIdPrefix)
    }

    @Test
    fun invalidBaseUrlOrInsecureHttpIsRejectedAsSingleErrorWithoutNetworkCall() = runTest {
        val insecureEvents = collect(request(profile(allowInsecureHttp = false)))
        assertEquals(1, insecureEvents.size)
        val insecureError = insecureEvents.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.INVALID_REQUEST, insecureError.kind)
        assertNull(insecureError.httpCode)
        assertFalse(insecureError.retryable)
        assertTrue(insecureError.detail.orEmpty().contains("HTTPS"))

        val withUserInfo = server.url("/v1").newBuilder()
            .username("user")
            .password("pass")
            .build()
            .toString()
        val userInfoEvents = collect(request(profile(baseUrl = withUserInfo)))
        assertEquals(1, userInfoEvents.size)
        val userInfoError = userInfoEvents.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.INVALID_REQUEST, userInfoError.kind)
        assertTrue(userInfoError.detail.orEmpty().contains("username or password"))

        val blankEvents = collect(request(profile(baseUrl = "   ")))
        assertEquals(1, blankEvents.size)
        val blankError = blankEvents.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.INVALID_REQUEST, blankError.kind)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun invalidCustomHeaderIsReportedAsSingleErrorWithoutNetworkCall() = runTest {
        val events = collect(request(profile(headers = mapOf("X-Bad\nHeader" to "value"))))
        assertEquals(1, events.size)
        val error = events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.INVALID_REQUEST, error.kind)
        assertEquals("The request headers are invalid", error.detail)
        assertFalse(error.retryable)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun nonFiniteTemperatureIsRejectedAsSingleErrorWithoutNetworkCall() = runTest {
        val events = collect(request(temperature = Double.NaN))
        assertEquals(1, events.size)
        val error = events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.INVALID_REQUEST, error.kind)
        assertEquals("Temperature must be a finite number", error.detail)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun perRequestTimeoutsUseADerivedClientWithoutMutatingBaseAndDisableRedirects() {
        assertEquals(0, baseClient.callTimeoutMillis)
        assertEquals(10_000, baseClient.connectTimeoutMillis)
        assertEquals(10_000, baseClient.readTimeoutMillis)
        assertEquals(10_000, baseClient.writeTimeoutMillis)

        val streaming = client.clientFor(profile(timeoutSeconds = 7), streaming = true)
        assertEquals(0, streaming.callTimeoutMillis)
        assertEquals(7_000, streaming.connectTimeoutMillis)
        assertEquals(7_000, streaming.readTimeoutMillis)
        assertEquals(7_000, streaming.writeTimeoutMillis)
        assertFalse(streaming.followRedirects)
        assertFalse(streaming.followSslRedirects)

        val models = client.clientFor(profile(timeoutSeconds = 7), streaming = false)
        assertEquals(7_000, models.callTimeoutMillis)
        assertEquals(7_000, models.connectTimeoutMillis)
        assertEquals(7_000, models.readTimeoutMillis)
        assertEquals(7_000, models.writeTimeoutMillis)
        assertFalse(models.followRedirects)
        assertFalse(models.followSslRedirects)

        assertEquals(0, baseClient.callTimeoutMillis)
        assertEquals(10_000, baseClient.connectTimeoutMillis)
        assertEquals(10_000, baseClient.readTimeoutMillis)
        assertEquals(10_000, baseClient.writeTimeoutMillis)

        val boundedBase = baseClient.newBuilder().callTimeout(30, TimeUnit.SECONDS).build()
        val streamed = AnthropicMessagesClient(boundedBase)
            .clientFor(profile(timeoutSeconds = 2), streaming = true)
        assertEquals(0, streamed.callTimeoutMillis)
        assertEquals(2_000, streamed.readTimeoutMillis)
    }

    @Test
    fun timeoutSecondsBoundsTheModelsRequest() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val failure = expectedFailure { client.listModels(profile(timeoutSeconds = 1)) }
        assertEquals(ChatErrorKind.TIMEOUT, failure.kind)
        assertTrue(failure.retryable)
    }

    @Test
    fun testConnectionUsesModelsEndpointAndReportsModelCount() = runTest {
        server.enqueue(
            jsonResponse(
                """{"data":[{"id":"claude-a","display_name":"Claude A"},{"id":"claude-b"}],"has_more":false}""",
            )
        )
        val result = runNetworkResult {
            client.testConnection(profile(baseUrl = server.url("/v1/messages").toString()))
        }
        assertTrue(result.ok)
        assertEquals("Connected · 2 model(s) available", result.message)
        assertEquals(2, result.modelCount)
        assertTrue((result.latencyMs ?: -1L) >= 0L)
        val recorded = takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("/v1/models?limit=1000", recorded.path)
        assertEquals("sk-ant-test-secret-123", recorded.getHeader("x-api-key"))
        assertEquals("2023-06-01", recorded.getHeader("anthropic-version"))
    }

    @Test
    fun testConnectionReportsHttpFailuresWithoutLeakingKey() = runTest {
        server.enqueue(
            jsonResponse(
                """{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key: sk-ant-test-secret-123"}}""",
                status = 401,
            )
        )
        val result = runNetworkResult { client.testConnection(profile()) }
        assertFalse(result.ok)
        assertTrue(result.message.contains("AUTH"))
        assertTrue(result.message.contains("401"))
        assertTrue(result.message.contains("[redacted]"))
        assertFalse(result.message.contains("sk-ant-test-secret-123"))
        assertNull(result.latencyMs)
        assertNull(result.modelCount)
        takeRequest()
    }

    @Test
    fun testConnectionReportsInvalidBaseUrlWithoutNetworkCall() = runTest {
        val result = runNetworkResult {
            client.testConnection(profile(allowInsecureHttp = false))
        }
        assertFalse(result.ok)
        assertTrue(result.message.contains("INVALID_REQUEST"))
        assertTrue(result.message.contains("HTTPS"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun listModelsSurfacesErrorObjectAndRejectsUnreadableOrMissingData() = runTest {
        server.enqueue(
            jsonResponse(
                """{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key"}}""",
            )
        )
        val authFailure = expectedFailure { client.listModels(profile()) }
        assertEquals(ChatErrorKind.AUTH, authFailure.kind)
        assertFalse(authFailure.retryable)
        takeRequest()

        server.enqueue(jsonResponse("<html>proxy error</html>"))
        val unreadable = expectedFailure { client.listModels(profile()) }
        assertEquals(ChatErrorKind.UNKNOWN, unreadable.kind)
        assertEquals("The server returned an unreadable model list", unreadable.detail)
        assertFalse(unreadable.retryable)
        takeRequest()

        server.enqueue(jsonResponse("""{"has_more":false}"""))
        val missing = expectedFailure { client.listModels(profile()) }
        assertEquals(ChatErrorKind.UNKNOWN, missing.kind)
        assertEquals("The server returned no model list", missing.detail)
        assertFalse(missing.retryable)
        takeRequest()
    }

    @Test
    fun redirectsAreNotFollowedSoCredentialsAreNotForwarded() = runTest {
        val target = MockWebServer()
        target.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(307)
                    .setHeader("Location", target.url("/stolen").toString())
                    .setBody("redirect"),
            )
            val events = collect(
                request(profile(headers = mapOf("X-Trace" to "trace-1")))
            )
            val error = assertStartedThenError(events)
            assertEquals(ChatErrorKind.UNKNOWN, error.kind)
            assertEquals(307, error.httpCode)
            assertFalse(error.retryable)
            val recorded = takeRequest()
            assertEquals("/v1/messages", recorded.path)
            assertEquals("sk-ant-test-secret-123", recorded.getHeader("x-api-key"))
            assertEquals(0, target.requestCount)
        } finally {
            target.shutdown()
        }
    }

    @Test
    fun cancellationPropagatesAndDoesNotBecomeErrorEvent() = runTest {
        runNetworkResult {
            val firstEvent = "data: {\"type\":\"content_block_start\",\"content_block\":{\"type\":\"text\",\"text\":\"first\"}}\n\n"
            assertTrue(firstEvent.toByteArray(Charsets.UTF_8).size < 256)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    sseResponse(firstEvent + " ".repeat(1024))
                        .throttleBody(256, 30, TimeUnit.SECONDS)
            }
            val received = Channel<ChatEvent>(Channel.UNLIMITED)
            val completion = CompletableDeferred<Throwable?>()
            val job = launch(Dispatchers.Default) {
                try {
                    client.streamChat(request()).collect { event -> received.send(event) }
                    completion.complete(null)
                } catch (failure: Throwable) {
                    completion.complete(failure)
                }
            }
            assertEquals(ChatEvent.RequestStarted, withTimeout(15_000) { received.receive() })
            assertEquals(ChatEvent.TextDelta("first"), withTimeout(15_000) { received.receive() })
            takeRequest()
            job.cancelAndJoin()
            val thrown = withTimeout(5_000) { completion.await() }
            assertTrue("CancellationException expected but got $thrown", thrown is CancellationException)
            assertTrue("No event should be emitted after cancellation", received.tryReceive().isFailure)
        }
    }

    @Test
    fun thinkingLevelMapsToOutputConfigEffortAndAutoOmitsIt() = runTest {
        for ((level, effort) in listOf(
            ThinkingLevel.LOW to "low",
            ThinkingLevel.MEDIUM to "medium",
            ThinkingLevel.HIGH to "high",
            ThinkingLevel.POWER to "max",
        )) {
            server.enqueue(sseResponse(minimalSse("ok")))
            collect(request(thinkingLevel = level))
            val body = Json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject
            assertEquals(effort, body["output_config"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)
        }
        server.enqueue(sseResponse(minimalSse("ok")))
        collect(request())
        val autoBody = Json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject
        assertFalse(autoBody.containsKey("output_config"))
    }

    @Test
    fun requestPayloadMapsToolsToolUseBlocksAndGroupedToolResults() = runTest {
        server.enqueue(sseResponse(minimalSse("ok")))
        val weatherSchema = buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    put("city", buildJsonObject { put("type", "string") })
                },
            )
            put("required", Json.parseToJsonElement("""["city"]"""))
        }
        val messages = listOf(
            WireMessage("user", "weather in Paris?"),
            WireMessage(
                "assistant",
                "checking",
                toolCalls = listOf(
                    WireToolCall("toolu_1", "get_weather", """{"city":"Paris"}"""),
                    WireToolCall("toolu_2", "get_time", "not valid json"),
                ),
            ),
            WireMessage("tool", """{"temp":20}""", toolCallId = "toolu_1", toolName = "get_weather"),
            WireMessage("tool", "sunny", toolCallId = "toolu_2", toolName = "get_time"),
            WireMessage(
                "assistant",
                "",
                toolCalls = listOf(WireToolCall("toolu_3", "finish", "")),
            ),
            WireMessage("tool", "done", toolCallId = "toolu_3", toolName = "finish"),
        )
        val events = collect(
            request(
                messages = messages,
                tools = listOf(
                    ToolSpec("get_weather", "Look up the weather", weatherSchema),
                    ToolSpec("get_time", "Current time", buildJsonObject { put("type", "object") }),
                    ToolSpec("finish", "Finish", buildJsonObject { put("type", "object") }),
                ),
                requireToolCall = true,
            )
        )
        assertEquals(started(ChatEvent.TextDelta("ok"), ChatEvent.Finish(null)), events)

        val payload = Json.parseToJsonElement(takeRequest().body.readUtf8()) as JsonObject
        val tools = payload["tools"] as JsonArray
        assertEquals(3, tools.size)
        val weatherTool = tools[0] as JsonObject
        assertEquals("get_weather", weatherTool.jsonStringOrNull("name"))
        assertEquals("Look up the weather", weatherTool.jsonStringOrNull("description"))
        assertEquals(weatherSchema, weatherTool["input_schema"])
        assertEquals(buildJsonObject { put("type", "any") }, payload["tool_choice"])

        val sent = payload["messages"] as JsonArray
        assertEquals(5, sent.size)
        assertEquals(
            listOf("user", "assistant", "user", "assistant", "user"),
            sent.map { (it as JsonObject).jsonStringOrNull("role") },
        )
        val assistant = sent[1] as JsonObject
        val assistantBlocks = assistant["content"] as JsonArray
        assertEquals(3, assistantBlocks.size)
        assertEquals("text", (assistantBlocks[0] as JsonObject).jsonStringOrNull("type"))
        assertEquals("checking", (assistantBlocks[0] as JsonObject).jsonStringOrNull("text"))
        val toolUse1 = assistantBlocks[1] as JsonObject
        assertEquals("tool_use", toolUse1.jsonStringOrNull("type"))
        assertEquals("toolu_1", toolUse1.jsonStringOrNull("id"))
        assertEquals("get_weather", toolUse1.jsonStringOrNull("name"))
        assertEquals(buildJsonObject { put("city", "Paris") }, toolUse1["input"])
        val toolUse2 = assistantBlocks[2] as JsonObject
        assertEquals("toolu_2", toolUse2.jsonStringOrNull("id"))
        assertEquals("get_time", toolUse2.jsonStringOrNull("name"))
        assertEquals(buildJsonObject { }, toolUse2["input"])

        val toolResults = sent[2] as JsonObject
        val resultBlocks = toolResults["content"] as JsonArray
        assertEquals(2, resultBlocks.size)
        assertEquals("tool_result", (resultBlocks[0] as JsonObject).jsonStringOrNull("type"))
        assertEquals("toolu_1", (resultBlocks[0] as JsonObject).jsonStringOrNull("tool_use_id"))
        assertEquals("""{"temp":20}""", (resultBlocks[0] as JsonObject).jsonStringOrNull("content"))
        assertEquals("toolu_2", (resultBlocks[1] as JsonObject).jsonStringOrNull("tool_use_id"))
        assertEquals("sunny", (resultBlocks[1] as JsonObject).jsonStringOrNull("content"))

        val toolOnlyAssistant = sent[3] as JsonObject
        val toolOnlyBlocks = toolOnlyAssistant["content"] as JsonArray
        assertEquals(1, toolOnlyBlocks.size)
        assertEquals("tool_use", (toolOnlyBlocks[0] as JsonObject).jsonStringOrNull("type"))
        assertEquals("toolu_3", (toolOnlyBlocks[0] as JsonObject).jsonStringOrNull("id"))
        assertEquals(buildJsonObject { }, (toolOnlyBlocks[0] as JsonObject)["input"])
    }

    @Test
    fun toolChoiceIsOmittedUnlessRequiredAndToolsAreOmittedWhenEmpty() = runTest {
        val tools = listOf(
            ToolSpec("noop", "No-op", buildJsonObject { put("type", "object") })
        )
        server.enqueue(sseResponse(minimalSse("ok")))
        collect(request(tools = tools))
        var payload = Json.parseToJsonElement(takeRequest().body.readUtf8()) as JsonObject
        assertTrue(payload.containsKey("tools"))
        assertNull(payload["tool_choice"])

        server.enqueue(sseResponse(minimalSse("ok")))
        collect(request(requireToolCall = true))
        payload = Json.parseToJsonElement(takeRequest().body.readUtf8()) as JsonObject
        assertNull(payload["tools"])
        assertNull(payload["tool_choice"])
    }

    @Test
    fun streamedToolUseBlocksEmitSingleToolCallBeforeUsageAndFinish() = runTest {
        val body = sseBody(
            event(
                "message_start",
                """{"type":"message_start","message":{"usage":{"input_tokens":7}}}""",
            ),
            event(
                "content_block_start",
                """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
            ),
            event(
                "content_block_delta",
                """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Checking. "}}""",
            ),
            event("content_block_stop", """{"type":"content_block_stop","index":0}"""),
            event(
                "content_block_start",
                """{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_abc","name":"get_weather","input":{}}}""",
            ),
            event(
                "content_block_delta",
                """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"city\":"}}""",
            ),
            event(
                "content_block_delta",
                """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"\"Paris\"}"}}""",
            ),
            event("content_block_stop", """{"type":"content_block_stop","index":1}"""),
            event(
                "content_block_start",
                """{"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"toolu_def","name":"get_time","input":{}}}""",
            ),
            event("content_block_stop", """{"type":"content_block_stop","index":2}"""),
            event(
                "message_delta",
                """{"type":"message_delta","delta":{"stop_reason":"tool_use","stop_sequence":null},"usage":{"output_tokens":9}}""",
            ),
            event("message_stop", """{"type":"message_stop"}"""),
        )
        server.enqueue(sseResponse(body))
        val events = collect(request())
        assertEquals(
            started(
                ChatEvent.TextDelta("Checking. "),
                ChatEvent.ToolCall(
                    listOf(
                        WireToolCall("toolu_abc", "get_weather", """{"city":"Paris"}"""),
                        WireToolCall("toolu_def", "get_time", "{}"),
                    )
                ),
                ChatEvent.UsageUpdated(TokenUsage(7, 9, 16, null)),
                ChatEvent.Finish("tool_use"),
            ),
            events,
        )
        takeRequest()
    }

    @Test
    fun toolOnlyResponseEndingBeforeMessageStopOrStopReasonIsInterrupted() = runTest {
        val body = sseBody(
            event(
                "content_block_start",
                """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_only","name":"ping","input":{"host":"example.com"}}}""",
            ),
            event("content_block_stop", """{"type":"content_block_stop","index":0}"""),
        )
        server.enqueue(sseResponse(body))
        val events = collect(request())
        assertEquals(
            started(ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true)),
            events,
        )
        takeRequest()
    }

    @Test
    fun eofDuringToolInputDeltasDoesNotForwardAnyToolCall() = runTest {
        val body = sseBody(
            event(
                "content_block_start",
                """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_1","name":"ping","input":{}}}""",
            ),
            event(
                "content_block_delta",
                """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"host\":"}}""",
            ),
        )
        server.enqueue(sseResponse(body))
        assertEquals(started(ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true)), collect(request()))
        takeRequest()
    }

    @Test
    fun nonSseJsonFallbackParsesToolUseBlocks() = runTest {
        server.enqueue(
            jsonResponse(
                """{"id":"msg_tool","type":"message","role":"assistant","content":[{"type":"text","text":"let me see"},{"type":"tool_use","id":"toolu_1","name":"get_weather","input":{"city":"Paris"}}],"stop_reason":"tool_use","usage":{"input_tokens":4,"output_tokens":6}}""",
            )
        )
        val events = collect(request())
        assertEquals(
            started(
                ChatEvent.TextDelta("let me see"),
                ChatEvent.ToolCall(
                    listOf(WireToolCall("toolu_1", "get_weather", """{"city":"Paris"}"""))
                ),
                ChatEvent.UsageUpdated(TokenUsage(4, 6, 10, null)),
                ChatEvent.Finish("tool_use"),
            ),
            events,
        )
        takeRequest()
    }
}
