package com.lightchat.app.network

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ModelCapabilities
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.TokenUsage
import com.lightchat.app.model.ThinkingLevel
import com.lightchat.app.model.toJson
import com.lightchat.app.network.openai.OpenAIChatCompletionsClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * End-to-end network tests against a local MockWebServer. The real OkHttp client, the
 * okhttp-sse event source and the real socket timeouts are exercised; only the server is fake.
 */
class OpenAIChatCompletionsClientTest {

    private lateinit var server: MockWebServer
    private lateinit var baseClient: OkHttpClient
    private lateinit var client: OpenAIChatCompletionsClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        baseClient = OkHttpClient()
        client = OpenAIChatCompletionsClient(baseClient)
    }

    @After
    fun tearDown() {
        server.shutdown()
        baseClient.dispatcher.executorService.shutdown()
        baseClient.connectionPool.evictAll()
    }

    private fun profile(
        baseUrl: String? = null,
        apiKey: String? = "sk-test-secret-123456",
        allowInsecureHttp: Boolean = true,
        headers: Map<String, String> = emptyMap(),
        timeoutSeconds: Int = 10,
    ): ApiProfile = ApiProfile(
        id = "profile-1",
        name = "Test",
        protocol = ApiProtocol.OPENAI_CHAT_COMPLETIONS,
        baseUrl = baseUrl ?: server.url("/v1").toString(),
        apiKey = apiKey,
        hasApiKey = apiKey != null,
        allowInsecureHttp = allowInsecureHttp,
        customHeaders = headers,
        defaultModelId = "m1",
        timeoutSeconds = timeoutSeconds,
    )

    private fun request(
        profile: ApiProfile = profile(),
        modelId: String = "m1",
        messages: List<WireMessage> = listOf(WireMessage("user", "hi")),
        temperature: Double? = null,
        maxOutputTokens: Int? = null,
        conversationId: String? = null,
        thinkingLevel: ThinkingLevel = ThinkingLevel.AUTO,
        tools: List<ToolSpec> = emptyList(),
        requireToolCall: Boolean = false,
        trackTimings: Boolean = false,
        requestTrace: RequestTrace? = null,
    ) = ChatRequest(
        profile,
        modelId,
        messages,
        temperature,
        maxOutputTokens,
        conversationId,
        thinkingLevel,
        tools,
        requireToolCall,
        trackTimings = trackTimings,
        requestTrace = requestTrace,
    )

    private fun sseResponse(
        body: String,
        contentType: String = "text/event-stream; charset=utf-8",
        chunked: Boolean = false,
        chunkSize: Int = 1,
    ): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", contentType)
        .apply {
            if (chunked) setChunkedBody(body, chunkSize) else setBody(body)
        }

    private fun jsonResponse(body: String, status: Int = 200): MockResponse =
        MockResponse()
            .setResponseCode(status)
            .setHeader("Content-Type", "application/json; charset=utf-8")
            .setBody(body)

    private fun minimalSse(text: String): String =
        "data: {\"choices\":[{\"delta\":{\"content\":\"$text\"}}]}\n\ndata: [DONE]\n\n"

    private fun collect(request: ChatRequest): List<ChatEvent> = runBlocking {
        withTimeout(15_000) {
            client.streamChat(request).toList()
        }
    }

    private fun started(vararg events: ChatEvent): List<ChatEvent> =
        listOf(ChatEvent.RequestStarted) + events

    private fun assertStartedThenError(events: List<ChatEvent>): ChatEvent.Error {
        assertEquals("RequestStarted followed by exactly one terminal error", 2, events.size)
        assertEquals(ChatEvent.RequestStarted, events.first())
        return events.last() as ChatEvent.Error
    }

    private fun takeRequest(): RecordedRequest =
        server.takeRequest(5, TimeUnit.SECONDS) ?: throw AssertionError("Expected an HTTP request")

    private fun RecordedRequest.authorizationValues(): List<String> =
        (0 until headers.size)
            .filter { headers.name(it).equals("Authorization", ignoreCase = true) }
            .map { headers.value(it) }

    private data class HttpErrorCase(
        val status: Int,
        val body: String,
        val kind: ChatErrorKind,
        val retryable: Boolean,
    )

    @Test
    fun openCodeGatewayReceivesStableConversationSessionHeader() {
        server.enqueue(sseResponse(minimalSse("ok")))
        val gatewayProfile = profile(baseUrl = server.url("/inference/go/v1").toString())

        collect(request(profile = gatewayProfile, conversationId = "conversation-42"))

        val recorded = takeRequest()
        assertEquals("conversation-42", recorded.getHeader("x-opencode-session"))
        assertEquals("conversation-42", recorded.getHeader("x-session-id"))
    }

    @Test
    fun trackTimingsEmitsFirstChunkOnceBeforeContent() {
        server.enqueue(
            sseResponse(
                "data: {\"choices\":[{\"delta\":{\"content\":\"one\"}}]}\n\n" +
                    "data: {\"choices\":[{\"delta\":{\"content\":\"two\"}}]}\n\n" +
                    "data: [DONE]\n\n",
            ),
        )

        val events = collect(request(trackTimings = true))

        assertEquals(ChatEvent.RequestStarted, events[0])
        assertEquals(ChatEvent.FirstChunk, events[1])
        assertEquals(1, events.count { it == ChatEvent.FirstChunk })
        assertTrue(events.contains(ChatEvent.TextDelta("one")))
        assertTrue(events.contains(ChatEvent.TextDelta("two")))
    }

    @Test
    fun streamingRequestRecordsPhaseTraceOnTheClient() {
        server.enqueue(sseResponse(minimalSse("hi")))
        val trace = RequestTrace()

        collect(request(trackTimings = true, requestTrace = trace))

        val snapshot = trace.snapshot()
        assertNotNull(snapshot.connectMs)
        assertNotNull(snapshot.requestBodyMs)
        assertNotNull(snapshot.responseHeadersMs)
        assertNull(snapshot.tlsMs)
    }

    @Test
    fun customOpenCodeSessionHeaderIsPreserved() {
        server.enqueue(sseResponse(minimalSse("ok")))
        val gatewayProfile = profile(
            baseUrl = server.url("/zen/go/v1").toString(),
            headers = mapOf("X-OpenCode-Session" to "user-supplied-session"),
        )

        collect(request(profile = gatewayProfile, conversationId = "conversation-42"))

        val recorded = takeRequest()
        assertEquals("user-supplied-session", recorded.getHeader("x-opencode-session"))
        assertEquals("conversation-42", recorded.getHeader("x-session-id"))
    }

    @Test
    fun openCodeSessionHeaderIsNotSentToOrdinaryOpenAiEndpoints() {
        server.enqueue(sseResponse(minimalSse("ok")))

        collect(request(profile = profile(), conversationId = "conversation-42"))

        val recorded = takeRequest()
        assertNull(recorded.getHeader("x-opencode-session"))
        assertEquals("conversation-42", recorded.getHeader("x-session-id"))
    }

    @Test
    fun openCodeSessionHeaderRequiresNoApiKeyConfiguration() {
        server.enqueue(sseResponse(minimalSse("ok")))
        val gatewayProfile = profile(
            baseUrl = server.url("/inference/go/v1").toString(),
            apiKey = null,
        )

        collect(request(profile = gatewayProfile, conversationId = "conversation-42"))

        val recorded = takeRequest()
        assertEquals("conversation-42", recorded.getHeader("x-opencode-session"))
        assertEquals("conversation-42", recorded.getHeader("x-session-id"))
        assertNull(recorded.getHeader("Authorization"))
    }

    @Test
    fun customUniversalSessionHeaderWinsOverConversation() {
        server.enqueue(sseResponse(minimalSse("ok")))
        val customProfile = profile(headers = mapOf("X-Session-Id" to "custom-universal"))

        collect(request(profile = customProfile, conversationId = "conversation-42"))

        val recorded = takeRequest()
        assertEquals("custom-universal", recorded.getHeader("x-session-id"))
        assertNull(recorded.getHeader("x-opencode-session"))
    }

    @Test
    fun modelsListGetsNeitherSessionHeader() {
        val gatewayProfile = profile(baseUrl = server.url("/inference/go/v1").toString())
        server.enqueue(jsonResponse("""{"data":[{"id":"m1"}]}"""))

        val models = runBlocking {
            withTimeout(15_000) { client.listModels(gatewayProfile) }
        }

        assertEquals(listOf("m1"), models.map { it.id })
        val recorded = takeRequest()
        assertNull(recorded.getHeader("x-opencode-session"))
        assertNull(recorded.getHeader("x-session-id"))
    }

    @Test
    fun streamingCapturesUpstreamHeadersCachedUsageAndBodyResponseIdFallback() {
        val body = listOf(
            """data: {"id":"chatcmpl-123456789","choices":[{"delta":{"content":"ok"}}],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15,"prompt_tokens_details":{"cached_tokens":4}}}""",
            "data: [DONE]",
        ).joinToString("\n\n") + "\n\n"

        server.enqueue(
            sseResponse(body)
                .addHeader("x-request-id", "req_header_123456")
                .addHeader("Server-Timing", "edge;dur=5, origin;dur=33"),
        )
        val headerTrace = RequestTrace()
        val events = collect(request(trackTimings = true, requestTrace = headerTrace))
        assertTrue(events.contains(ChatEvent.UsageUpdated(TokenUsage(10, 5, 15, null, cachedTokens = 4))))
        assertEquals("req_head", headerTrace.snapshot().responseIdPrefix)
        assertEquals(33L, headerTrace.snapshot().upstreamMs)

        server.enqueue(sseResponse(body))
        val bodyTrace = RequestTrace()
        collect(request(trackTimings = true, requestTrace = bodyTrace))
        assertEquals("chatcmpl", bodyTrace.snapshot().responseIdPrefix)
    }

    @Test
    fun streamsReasoningTextUsageAndFinishAndSendsExpectedRequest() {
        val body = listOf(
            """data: {"id":"c1","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"think "}}]}""",
            """data: {"choices":[{"index":0,"delta":{"reasoning_content":"more"}}]}""",
            """data: {"choices":[{"index":0,"delta":{"content":"Hel"}}]}""",
            """data: {"choices":[{"index":0,"delta":{"content":"lo"},"finish_reason":"stop"}]}""",
            """data: {"choices":[],"usage":{"prompt_tokens":3,"completion_tokens":4,"total_tokens":7,"completion_tokens_details":{"reasoning_tokens":2}}}""",
            "data: [DONE]",
        ).joinToString("\n\n") + "\n\n"
        server.enqueue(sseResponse(body))

        val events = collect(request())

        assertEquals(
            started(
                ChatEvent.ReasoningDelta("think "),
                ChatEvent.ReasoningDelta("more"),
                ChatEvent.TextDelta("Hel"),
                ChatEvent.TextDelta("lo"),
                ChatEvent.UsageUpdated(TokenUsage(3, 4, 7, 2)),
                ChatEvent.Finish("stop"),
            ),
            events,
        )

        val recorded = takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/chat/completions", recorded.path)
        assertEquals("Bearer sk-test-secret-123456", recorded.getHeader("Authorization"))
        assertEquals("text/event-stream", recorded.getHeader("Accept"))
        assertTrue(recorded.getHeader("Content-Type").orEmpty().startsWith("application/json"))
        assertEquals(listOf("Bearer sk-test-secret-123456"), recorded.authorizationValues())

        val payload = Json.parseToJsonElement(recorded.body.readUtf8()) as JsonObject
        assertEquals("m1", payload.jsonStringOrNull("model"))
        assertEquals("true", payload["stream"].toString())
        assertEquals("true", (payload["stream_options"] as JsonObject)["include_usage"].toString())
        val messages = payload["messages"] as JsonArray
        assertEquals(1, messages.size)
        val message = messages.single() as JsonObject
        assertEquals("user", message.jsonStringOrNull("role"))
        assertEquals("hi", message.jsonStringOrNull("content"))
        assertNull(payload["temperature"])
        assertNull(payload["max_tokens"])
    }

    @Test
    fun retriesWithoutStreamOptionsWhenProviderRejectsIt() {
        server.enqueue(
            jsonResponse(
                """{"error":{"message":"Unknown parameter: stream_options.include_usage"}}""",
                status = 400,
            )
        )
        server.enqueue(sseResponse(minimalSse("ok")))

        val events = collect(request())

        assertEquals(started(ChatEvent.TextDelta("ok"), ChatEvent.Finish(null)), events)

        val first = Json.parseToJsonElement(takeRequest().body.readUtf8()) as JsonObject
        assertEquals("true", (first["stream_options"] as JsonObject)["include_usage"].toString())

        val second = Json.parseToJsonElement(takeRequest().body.readUtf8()) as JsonObject
        assertNull(second["stream_options"])
        assertEquals("true", second["stream"].toString())
        assertEquals("m1", second.jsonStringOrNull("model"))
    }

    @Test
    fun streamsToolCallDeltasAndSendsToolDefinitionsAndToolMessages() {
        val body = listOf(
            """data: {"choices":[{"index":0,"delta":{"role":"assistant","content":"Let me check. "}}]}""",
            """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_abc","type":"function","function":{"name":"web_search","arguments":"{\"que"}}]}}]}""",
            """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"ry\":\"deepseek\"}"}}]}}]}""",
            """data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
            "data: [DONE]",
        ).joinToString("\n\n") + "\n\n"
        server.enqueue(sseResponse(body))
        val tool = ToolSpec(
            name = "web_search",
            description = "Search the web",
            parameters = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {})
            },
        )
        val messages = listOf(
            WireMessage("user", "latest news"),
            WireMessage(
                role = "assistant",
                content = "Let me check. ",
                toolCalls = listOf(WireToolCall("call_abc", "web_search", "{\"query\":\"deepseek\"}")),
            ),
            WireMessage(
                role = "tool",
                content = "results",
                toolCallId = "call_abc",
                toolName = "web_search",
            ),
        )

        val events = collect(request(messages = messages, tools = listOf(tool), requireToolCall = true))

        assertEquals(
            started(
                ChatEvent.TextDelta("Let me check. "),
                ChatEvent.ToolCall(
                    listOf(WireToolCall("call_abc", "web_search", "{\"query\":\"deepseek\"}")),
                ),
                ChatEvent.Finish("tool_calls"),
            ),
            events,
        )

        val payload = Json.parseToJsonElement(takeRequest().body.readUtf8()) as JsonObject
        assertEquals("required", payload.jsonStringOrNull("tool_choice"))
        val tools = payload["tools"] as JsonArray
        val function = ((tools.single() as JsonObject)["function"] as JsonObject)
        assertEquals("web_search", function.jsonStringOrNull("name"))
        assertEquals("Search the web", function.jsonStringOrNull("description"))
        val wireMessages = payload["messages"] as JsonArray
        val assistant = wireMessages[1] as JsonObject
        val toolCalls = assistant["tool_calls"] as JsonArray
        val call = toolCalls.single() as JsonObject
        assertEquals("call_abc", call.jsonStringOrNull("id"))
        assertEquals(
            "web_search",
            ((call["function"] as JsonObject)).jsonStringOrNull("name"),
        )
        assertEquals(
            "{\"query\":\"deepseek\"}",
            ((call["function"] as JsonObject)).jsonStringOrNull("arguments"),
        )
        val toolMessage = wireMessages[2] as JsonObject
        assertEquals("tool", toolMessage.jsonStringOrNull("role"))
        assertEquals("call_abc", toolMessage.jsonStringOrNull("tool_call_id"))
        assertEquals("results", toolMessage.jsonStringOrNull("content"))
    }

    @Test
    fun nonStreamingFallbackParsesToolCalls() {
        server.enqueue(
            jsonResponse(
                """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function","function":{"name":"web_search","arguments":"{\"query\":\"x\"}"}}]},"finish_reason":"tool_calls"}]}"""
            )
        )

        val events = collect(request())

        assertEquals(
            started(
                ChatEvent.ToolCall(listOf(WireToolCall("call_1", "web_search", "{\"query\":\"x\"}"))),
                ChatEvent.Finish("tool_calls"),
            ),
            events,
        )
    }

    @Test
    fun requestBodyIncludesOptionalSamplingParametersAndMessageOrder() {
        server.enqueue(sseResponse(minimalSse("ok")))
        val events = collect(
            request(
                temperature = 0.25,
                maxOutputTokens = 128,
                messages = listOf(WireMessage("system", "be brief"), WireMessage("user", "hello")),
            ).copy(topP = 0.9)
        )
        assertEquals(started(ChatEvent.TextDelta("ok"), ChatEvent.Finish(null)), events)

        val recorded = takeRequest()
        val payload = Json.parseToJsonElement(recorded.body.readUtf8()) as JsonObject
        assertEquals("0.25", payload["temperature"].toString())
        assertEquals("128", payload["max_tokens"].toString())
        assertEquals("0.9", payload["top_p"].toString())
        val messages = payload["messages"] as JsonArray
        assertEquals(2, messages.size)
        assertEquals("system", (messages[0] as JsonObject).jsonStringOrNull("role"))
        assertEquals("be brief", (messages[0] as JsonObject).jsonStringOrNull("content"))
        assertEquals("user", (messages[1] as JsonObject).jsonStringOrNull("role"))
        assertEquals("hello", (messages[1] as JsonObject).jsonStringOrNull("content"))
    }

    @Test
    fun chunkedCrlfStreamWithMultibyteTextIsReassembled() {
        val body = listOf(
            """data: {"choices":[{"delta":{"content":"你好"}}]}""",
            """data: {"choices":[{"delta":{"content":"，世界"}}]}""",
            "data: [DONE]",
        ).joinToString("\r\n\r\n") + "\r\n\r\n"
        // One byte per chunk splits CRLF pairs and multi-byte UTF-8 characters.
        server.enqueue(sseResponse(body, chunked = true, chunkSize = 1))

        val events = collect(request())

        assertEquals(
            started(
                ChatEvent.TextDelta("你好"),
                ChatEvent.TextDelta("，世界"),
                ChatEvent.Finish(null),
            ),
            events,
        )
        takeRequest()
    }

    @Test
    fun eofWithoutDoneOrFinishReasonPreservesTextAndReportsInterruption() {
        server.enqueue(
            sseResponse("data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n")
        )
        assertEquals(
            started(ChatEvent.TextDelta("partial"), ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true)),
            collect(request()),
        )
        takeRequest()
    }

    @Test
    fun eofWithFinishReasonButWithoutDoneStillCompletes() {
        server.enqueue(
            sseResponse("""data: {"choices":[{"delta":{"content":"done"},"finish_reason":"stop"}]}""" + "\n\n")
        )
        assertEquals(
            started(ChatEvent.TextDelta("done"), ChatEvent.Finish("stop")),
            collect(request()),
        )
        takeRequest()
    }

    @Test
    fun eofDuringToolArgumentsDoesNotEmitAnExecutableToolCall() {
        val body = listOf(
            """data: {"choices":[{"delta":{"content":"partial"}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"web_search","arguments":"{\"query\":"}}]}}]}""",
        ).joinToString("\n\n") + "\n\n"
        server.enqueue(sseResponse(body))
        assertEquals(
            started(ChatEvent.TextDelta("partial"), ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true)),
            collect(request()),
        )
        takeRequest()
    }

    @Test
    fun emptyEventStreamEmitsSingleErrorInsteadOfFinish() {
        server.enqueue(sseResponse(""))
        val events = collect(request())
        val error = assertStartedThenError(events)
        assertEquals(ChatErrorKind.UNKNOWN, error.kind)
        assertFalse(error.retryable)
        takeRequest()
    }

    @Test
    fun nonSseJsonSuccessFallsBackToNonStreamingParser() {
        server.enqueue(
            jsonResponse(
                """{"choices":[{"index":0,"message":{"role":"assistant","reasoning_content":"why","content":"plain answer"},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":3}}"""
            )
        )
        val events = collect(request())
        assertEquals(
            started(
                ChatEvent.ReasoningDelta("why"),
                ChatEvent.TextDelta("plain answer"),
                ChatEvent.UsageUpdated(TokenUsage(1, 2, 3, null)),
                ChatEvent.Finish("stop"),
            ),
            events,
        )
        takeRequest()
    }

    @Test
    fun nonSseNonJsonSuccessEmitsSingleError() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/plain")
                .setBody("not json")
        )
        val events = collect(request())
        val error = assertStartedThenError(events)
        assertEquals(ChatErrorKind.UNKNOWN, error.kind)
        takeRequest()
    }

    @Test
    fun httpErrorsEmitExactlyOneTerminalErrorWithMappedKind() {
        val cases = listOf(
            HttpErrorCase(
                400,
                """{"error":{"message":"This model's maximum context length is 8192 tokens","code":"context_length_exceeded"}}""",
                ChatErrorKind.CONTEXT_LENGTH,
                false,
            ),
            HttpErrorCase(
                401,
                """{"error":{"message":"Incorrect API key provided: sk-test-secret-123456"}}""",
                ChatErrorKind.AUTH,
                false,
            ),
            HttpErrorCase(403, """{"error":{"message":"forbidden"}}""", ChatErrorKind.FORBIDDEN, false),
            HttpErrorCase(
                404,
                """{"error":{"message":"no such model","code":"model_not_found"}}""",
                ChatErrorKind.NOT_FOUND,
                false,
            ),
            HttpErrorCase(
                429,
                """{"error":{"message":"Rate limit reached","type":"rate_limit_error"}}""",
                ChatErrorKind.RATE_LIMIT,
                true,
            ),
            HttpErrorCase(
                500,
                """{"error":{"message":"internal error","type":"server_error"}}""",
                ChatErrorKind.SERVER,
                true,
            ),
            HttpErrorCase(503, "Service Unavailable", ChatErrorKind.SERVER, true),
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
                error.detail.orEmpty().contains("sk-test-secret-123456"),
            )
            takeRequest()
        }
    }

    @Test
    fun insecureHttpBaseUrlIsRejectedAsSingleErrorWithoutNetworkCall() {
        val events = collect(request(profile(allowInsecureHttp = false)))
        assertEquals(1, events.size)
        val error = events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.INVALID_REQUEST, error.kind)
        assertNull(error.httpCode)
        assertFalse(error.retryable)
        assertTrue(error.detail.orEmpty().contains("HTTPS"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun baseUrlWithUserInfoIsRejectedAsSingleErrorWithoutNetworkCall() {
        val withUserInfo = server.url("/v1")
            .newBuilder()
            .username("user")
            .password("pass")
            .build()
            .toString()
        val events = collect(request(profile(baseUrl = withUserInfo)))
        assertEquals(1, events.size)
        val error = events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.INVALID_REQUEST, error.kind)
        assertTrue(error.detail.orEmpty().contains("username or password"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun blankBaseUrlIsRejectedAsSingleErrorWithoutNetworkCall() {
        val events = collect(request(profile(baseUrl = "   ")))
        assertEquals(1, events.size)
        assertEquals(ChatErrorKind.INVALID_REQUEST, (events.single() as ChatEvent.Error).kind)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun blankApiKeyOmitsAuthorizationAndPreservesCustomAuthorization() {
        server.enqueue(sseResponse(minimalSse("ok")))
        val apiProfile = profile(
            apiKey = null,
            headers = mapOf("Authorization" to "Token custom-secret", "X-Trace" to "trace-1"),
        )
        assertEquals(
            started(ChatEvent.TextDelta("ok"), ChatEvent.Finish(null)),
            collect(request(apiProfile)),
        )
        val recorded = takeRequest()
        assertEquals(listOf("Token custom-secret"), recorded.authorizationValues())
        assertEquals("trace-1", recorded.getHeader("X-Trace"))
        assertEquals("text/event-stream", recorded.getHeader("Accept"))
    }

    @Test
    fun apiKeyIsAlwaysSentAsBearerAndWinsOverCustomAuthorization() {
        server.enqueue(sseResponse(minimalSse("ok")))
        val apiProfile = profile(
            apiKey = "sk-real-key-999",
            headers = mapOf("authorization" to "Bearer attacker", "X-Test" to "yes"),
        )
        collect(request(apiProfile))
        val recorded = takeRequest()
        assertEquals(listOf("Bearer sk-real-key-999"), recorded.authorizationValues())
        assertEquals("yes", recorded.getHeader("X-Test"))
    }

    @Test
    fun noApiKeyAndNoCustomAuthSendsNoAuthorizationHeader() {
        server.enqueue(sseResponse(minimalSse("ok")))
        collect(request(profile(apiKey = null)))
        val recorded = takeRequest()
        assertTrue(recorded.authorizationValues().isEmpty())
    }

    @Test
    fun apiKeyIsTrimmedBeforeBeingSent() {
        server.enqueue(sseResponse(minimalSse("ok")))
        collect(request(profile(apiKey = "  sk-trimmed-key  ")))
        val recorded = takeRequest()
        assertEquals(listOf("Bearer sk-trimmed-key"), recorded.authorizationValues())
    }

    @Test
    fun customAuthorizationSecretIsRedactedFromHttpErrors() {
        server.enqueue(
            jsonResponse("""{"error":{"message":"Rejected credential custom-secret"}}""", status = 401)
        )
        val apiProfile = profile(
            apiKey = null,
            headers = mapOf("Authorization" to "Token custom-secret"),
        )
        val events = collect(request(apiProfile))
        val error = assertStartedThenError(events)
        assertEquals(ChatErrorKind.AUTH, error.kind)
        assertFalse(error.detail.orEmpty().contains("custom-secret"))
        assertTrue(error.detail.orEmpty().contains("[redacted]"))
        takeRequest()
    }

    @Test
    fun timeoutSecondsBoundsTheRequest() {
        runBlocking {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val failure = try {
                withTimeout(10_000) { client.listModels(profile(timeoutSeconds = 1)) }
                throw AssertionError("Expected a timeout")
            } catch (e: ModelClientException) {
                e
            }
            assertEquals(ChatErrorKind.TIMEOUT, failure.kind)
            assertTrue(failure.retryable)
        }
    }

    @Test
    fun perRequestTimeoutsUseADerivedClientWithoutMutatingTheContainerClient() {
        server.enqueue(sseResponse(minimalSse("ok")))
        collect(request(profile(timeoutSeconds = 3)))
        takeRequest()

        assertEquals(0, baseClient.callTimeoutMillis)
        assertEquals(10_000, baseClient.connectTimeoutMillis)
        assertEquals(10_000, baseClient.readTimeoutMillis)
        assertEquals(10_000, baseClient.writeTimeoutMillis)
        assertNotNull(baseClient.connectionPool)
    }

    @Test
    fun streamingDerivedClientHasNoWholeCallTimeoutButRetainsIdleTimeouts() {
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

        // Even a container client with a whole-call timeout does not impose one on streams.
        val boundedBase = baseClient.newBuilder().callTimeout(30, TimeUnit.SECONDS).build()
        val streamed = OpenAIChatCompletionsClient(boundedBase)
            .clientFor(profile(timeoutSeconds = 2), streaming = true)
        assertEquals(0, streamed.callTimeoutMillis)
        assertEquals(2_000, streamed.readTimeoutMillis)
    }

    @Test
    fun longStreamOutlivingTimeoutSecondsStillFinishesWhileEventsKeepArriving() {
        val chunks = listOf("A", "B", "C", "D", "E")
        val body = buildString {
            for (text in chunks) {
                append("data: {\"choices\":[{\"delta\":{\"content\":\"")
                append(text)
                append("\"}}]}\n\n")
            }
            append("data: [DONE]\n\n")
        }
        // Each SSE event is one throttle chunk. The server emits chunks every 300 ms, so the
        // response lasts ~2 s: longer than timeoutSeconds (=1 s), while every gap (300 ms)
        // stays well below the 1 s idle read timeout. Note okhttp-sse's RealEventSource cancels
        // the call timeout once response headers arrive, so this end-to-end test documents the
        // long-stream behavior, while streamingDerivedClient... above pins callTimeout = 0.
        val eventBytes = "data: {\"choices\":[{\"delta\":{\"content\":\"A\"}}]}\n\n"
            .toByteArray(Charsets.UTF_8)
            .size
        server.enqueue(
            sseResponse(body).throttleBody(eventBytes.toLong(), 300, TimeUnit.MILLISECONDS)
        )

        val startedAt = System.nanoTime()
        val events = collect(request(profile(timeoutSeconds = 1)))
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
        assertTrue("stream should outlast timeoutSeconds, lasted ${elapsedMs}ms", elapsedMs >= 1_000L)

        assertEquals(
            started(
                ChatEvent.TextDelta("A"),
                ChatEvent.TextDelta("B"),
                ChatEvent.TextDelta("C"),
                ChatEvent.TextDelta("D"),
                ChatEvent.TextDelta("E"),
                ChatEvent.Finish(null),
            ),
            events,
        )
        takeRequest()
    }

    @Test
    fun cancellationPropagatesAndDoesNotBecomeErrorEvent() {
        runBlocking {
            // MockWebServer applies a queued response's throttleBody() settings to BOTH the
            // request-body read and the response-body write, so with the default queue a small
            // period could stall the server before it dispatched the request. Dispatch the
            // response dynamically instead: the request body is read before dispatch(), then
            // throttle 64 bytes per 30s on the 251-byte response. The first SSE event (51 bytes)
            // is flushed in the first period, and the remaining bytes keep the stream open.
            val firstEvent = "data: {\"choices\":[{\"delta\":{\"content\":\"first\"}}]}\n\n"
            assertTrue(firstEvent.length < 64)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    sseResponse(firstEvent + " ".repeat(200), contentType = "text/event-stream")
                        .throttleBody(64, 30, TimeUnit.SECONDS)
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
            assertEquals(
                ChatEvent.TextDelta("first"),
                withTimeout(15_000) { received.receive() },
            )
            takeRequest()
            job.cancelAndJoin()

            val thrown = withTimeout(5_000) { completion.await() }
            assertTrue("CancellationException expected but got $thrown", thrown is CancellationException)
            assertTrue("No event should be emitted after cancellation", received.tryReceive().isFailure)
        }
    }

    @Test
    fun testConnectionUsesModelsEndpointAndReportsModelCount() {
        runBlocking {
            server.enqueue(
                jsonResponse(
                    """{"object":"list","data":[{"id":"gpt-4o","owned_by":"openai"},{"id":"deepseek-chat"}]}"""
                )
            )
            val result = withTimeout(15_000) { client.testConnection(profile()) }
            assertTrue(result.ok)
            assertEquals(2, result.modelCount)
            assertNotNull(result.latencyMs)
            assertTrue((result.latencyMs ?: -1L) >= 0L)
            assertTrue(result.message.contains("2"))

            val recorded = takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/v1/models", recorded.path)
            assertEquals("application/json", recorded.getHeader("Accept"))
            assertEquals(listOf("Bearer sk-test-secret-123456"), recorded.authorizationValues())
            assertEquals(0L, recorded.body.size)
        }
    }

    @Test
    fun testConnectionReportsHttpFailuresWithoutLeakingKey() {
        runBlocking {
            server.enqueue(
                jsonResponse(
                    """{"error":{"message":"Incorrect API key provided: sk-test-secret-123456"}}""",
                    status = 401,
                )
            )
            val result = withTimeout(15_000) { client.testConnection(profile()) }
            assertFalse(result.ok)
            assertTrue(result.message.contains("AUTH"))
            assertTrue(result.message.contains("401"))
            assertFalse(result.message.contains("sk-test-secret-123456"))
            assertNull(result.latencyMs)
            assertNull(result.modelCount)
            takeRequest()
        }
    }

    @Test
    fun testConnectionReportsInvalidUrlWithoutNetworkCall() {
        runBlocking {
            val result = withTimeout(15_000) {
                client.testConnection(profile(allowInsecureHttp = false))
            }
            assertFalse(result.ok)
            assertTrue(result.message.contains("INVALID_REQUEST"))
            assertTrue(result.message.contains("HTTPS"))
            assertNull(result.latencyMs)
            assertNull(result.modelCount)
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun listModelsParsesValidEntriesAndSkipsMalformedOnes() {
        runBlocking {
            server.enqueue(
                jsonResponse(
                    """{"object":"list","data":[{"id":"gpt-4o","object":"model","owned_by":"openai"},{"id":"deepseek-chat","display_name":"DeepSeek Chat","owned_by":"deepseek"},{"id":"m","owned_by":"  "},{"id":"   "},{"no_id":true},"junk"]}"""
                )
            )
            val models = withTimeout(15_000) { client.listModels(profile()) }
            assertEquals(
                listOf(
                    RemoteModel("gpt-4o", null, "openai"),
                    RemoteModel("deepseek-chat", "DeepSeek Chat", "deepseek"),
                    RemoteModel("m", null, null),
                ),
                models,
            )
            val recorded = takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/v1/models", recorded.path)
            assertEquals("application/json", recorded.getHeader("Accept"))
        }
    }

    @Test
    fun listModelsParsesOpenRouterStyleCapabilitiesWithoutGuessing() {
        runBlocking {
            server.enqueue(
                jsonResponse(
                    """{"object":"list","data":[
                        {"id":"vision-model","owned_by":"openrouter","architecture":{"input_modalities":["text","image","file"]},"supported_parameters":["tools","reasoning","temperature"]},
                        {"id":"text-only","owned_by":"openrouter","architecture":{"input_modalities":["text"]},"supported_parameters":["tools"]},
                        {"id":"architecture-only","owned_by":"openrouter","architecture":{"output_modalities":["text"]}},
                        {"id":"plain","owned_by":"openrouter"}
                    ]}"""
                )
            )
            val models = withTimeout(15_000) { client.listModels(profile()) }
            assertEquals(
                ModelCapabilities(
                    vision = true,
                    document = true,
                    reasoning = true,
                    tools = true,
                ).toJson(),
                models[0].capabilitiesJson,
            )
            assertEquals(
                ModelCapabilities(
                    vision = false,
                    document = false,
                    reasoning = false,
                    tools = true,
                ).toJson(),
                models[1].capabilitiesJson,
            )
            assertNull(models[2].capabilitiesJson)
            assertNull(models[3].capabilitiesJson)
            takeRequest()
        }
    }

    @Test
    fun listModelsThrowsMappedErrorAndDoesNotLeakKey() {
        runBlocking {
            server.enqueue(
                jsonResponse(
                    """{"error":{"message":"Incorrect API key provided: sk-test-secret-123456"}}""",
                    status = 401,
                )
            )
            val failure = try {
                withTimeout(15_000) { client.listModels(profile()) }
                throw AssertionError("Expected ModelClientException")
            } catch (e: ModelClientException) {
                e
            }
            assertEquals(ChatErrorKind.AUTH, failure.kind)
            assertEquals(401, failure.httpCode)
            assertFalse(failure.retryable)
            assertFalse(failure.message.orEmpty().contains("sk-test-secret-123456"))
            assertTrue(failure.detail.orEmpty().contains("[redacted]"))
            takeRequest()
        }
    }

    @Test
    fun listModelsSurfacesErrorObjectReturnedWithHttp200() {
        runBlocking {
            server.enqueue(jsonResponse("""{"error":{"message":"bad key","type":"invalid_api_key"}}"""))
            val failure = try {
                withTimeout(15_000) { client.listModels(profile()) }
                throw AssertionError("Expected ModelClientException")
            } catch (e: ModelClientException) {
                e
            }
            assertEquals(ChatErrorKind.AUTH, failure.kind)
            assertFalse(failure.retryable)
            takeRequest()
        }
    }

    @Test
    fun listModelsRejectsUnreadableBodyAndMissingData() {
        runBlocking {
            server.enqueue(jsonResponse("<html>proxy error</html>"))
            val unreadable = try {
                withTimeout(15_000) { client.listModels(profile()) }
                throw AssertionError("Expected ModelClientException")
            } catch (e: ModelClientException) {
                e
            }
            assertEquals(ChatErrorKind.UNKNOWN, unreadable.kind)
            assertFalse(unreadable.retryable)
            takeRequest()

            server.enqueue(jsonResponse("""{"object":"list"}"""))
            val missingData = try {
                withTimeout(15_000) { client.listModels(profile()) }
                throw AssertionError("Expected ModelClientException")
            } catch (e: ModelClientException) {
                e
            }
            assertEquals(ChatErrorKind.UNKNOWN, missingData.kind)
            assertEquals("The server returned no model list", missingData.detail)
            takeRequest()
        }
    }

    @Test
    fun invalidHeadersAreReportedAsSingleErrorWithoutNetworkCall() {
        val apiProfile = profile(headers = mapOf("X-Bad\nHeader" to "value"))
        val events = collect(request(apiProfile))
        assertEquals(1, events.size)
        val error = events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.INVALID_REQUEST, error.kind)
        assertFalse(error.retryable)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun redirectsAreNotFollowedSoCredentialsAreNotForwarded() {
        val target = MockWebServer()
        target.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(307)
                    .setHeader("Location", target.url("/stolen").toString())
                    .setBody("redirect")
            )
            val apiProfile = profile(headers = mapOf("X-Api-Key" to "custom-header-secret"))
            val events = collect(request(apiProfile))
            val error = assertStartedThenError(events)
            assertEquals(ChatErrorKind.UNKNOWN, error.kind)
            assertEquals(307, error.httpCode)
            assertFalse(error.retryable)
            val recorded = takeRequest()
            assertEquals("/v1/chat/completions", recorded.path)
            assertEquals("Bearer sk-test-secret-123456", recorded.getHeader("Authorization"))
            assertEquals("custom-header-secret", recorded.getHeader("X-Api-Key"))
            assertEquals(0, target.requestCount)
        } finally {
            target.shutdown()
        }
    }

    @Test
    fun thinkingLevelMapsToReasoningEffortAndAutoOmitsIt() {
        val expected = listOf(
            ThinkingLevel.LOW to "low",
            ThinkingLevel.MEDIUM to "medium",
            ThinkingLevel.HIGH to "high",
            ThinkingLevel.POWER to "xhigh",
        )
        for ((level, effort) in expected) {
            server.enqueue(sseResponse(minimalSse("ok")))
            collect(request(thinkingLevel = level))
            val body = Json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject
            assertEquals(effort, body["reasoning_effort"]?.jsonPrimitive?.content)
        }
        server.enqueue(sseResponse(minimalSse("ok")))
        collect(request())
        val autoBody = Json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject
        assertFalse(autoBody.containsKey("reasoning_effort"))
    }
}
