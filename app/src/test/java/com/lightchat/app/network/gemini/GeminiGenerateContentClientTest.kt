package com.lightchat.app.network.gemini

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.ModelInfo
import com.lightchat.app.model.capabilities
import com.lightchat.app.model.TokenUsage
import com.lightchat.app.model.ThinkingLevel
import com.lightchat.app.network.ChatErrorKind
import com.lightchat.app.network.ChatEvent
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.ModelClientException
import com.lightchat.app.network.RequestTrace
import com.lightchat.app.network.ToolSpec
import com.lightchat.app.network.WireMessage
import com.lightchat.app.network.WireToolCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class GeminiGenerateContentClientTest {
    private lateinit var server: MockWebServer
    private lateinit var baseClient: OkHttpClient
    private lateinit var client: GeminiGenerateContentClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        baseClient = OkHttpClient()
        client = GeminiGenerateContentClient(baseClient)
    }

    @After
    fun tearDown() {
        server.shutdown()
        baseClient.dispatcher.executorService.shutdown()
        baseClient.connectionPool.evictAll()
    }

    private fun profile(
        baseUrl: String? = null,
        apiKey: String? = "AIza-test-secret-123456",
        allowInsecureHttp: Boolean = true,
        headers: Map<String, String> = emptyMap(),
        timeoutSeconds: Int = 10,
    ): ApiProfile = ApiProfile(
        id = "profile-gemini",
        name = "Gemini Test",
        protocol = ApiProtocol.GEMINI_GENERATE_CONTENT,
        baseUrl = baseUrl ?: server.url("/v1beta").toString(),
        apiKey = apiKey,
        hasApiKey = apiKey != null,
        allowInsecureHttp = allowInsecureHttp,
        customHeaders = headers,
        defaultModelId = "gemini-2.0-flash",
        timeoutSeconds = timeoutSeconds,
    )

    private fun request(
        profile: ApiProfile = profile(),
        modelId: String = "gemini-2.0-flash",
        messages: List<WireMessage> = listOf(WireMessage("user", "hello")),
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

    private fun sseResponse(body: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "text/event-stream; charset=utf-8")
        .setBody(body)

    private fun jsonResponse(body: String, status: Int = 200): MockResponse = MockResponse()
        .setResponseCode(status)
        .setHeader("Content-Type", "application/json; charset=utf-8")
        .setBody(body)

    private fun sseBody(vararg frames: String): String = frames.joinToString("\n\n") + "\n\n"

    private fun data(json: String): String = "data: $json"

    private fun started(vararg events: ChatEvent): List<ChatEvent> = buildList {
        add(ChatEvent.RequestStarted)
        addAll(events)
    }

    private fun assertStartedThenError(events: List<ChatEvent>): ChatEvent.Error {
        assertEquals("Expected [RequestStarted, Error] but got $events", 2, events.size)
        assertEquals(ChatEvent.RequestStarted, events[0])
        return events[1] as ChatEvent.Error
    }

    private fun RecordedRequest.headerValues(name: String): List<String> =
        (0 until headers.size)
            .filter { headers.name(it).equals(name, ignoreCase = true) }
            .map { headers.value(it) }

    @Test
    fun streamsThoughtTextUsageAndFinishWithExpectedRequest() = runTest {
        server.enqueue(
            sseResponse(
                sseBody(
                    data("""{"candidates":[{"index":0,"content":{"role":"model","parts":[{"text":"think ","thought":true,"thoughtSignature":"sig-abc"}]}}]}"""),
                    data("""{"candidates":[{"index":0,"content":{"role":"model","parts":[{"text":"Hel"}]}}]}"""),
                    data("""{"candidates":[{"index":0,"content":{"role":"model","parts":[{"text":"lo"}]}}]}"""),
                    data("""{"candidates":[{"index":0,"content":{"role":"model","parts":[{"text":""}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":6,"totalTokenCount":13,"thoughtsTokenCount":2}}"""),
                ),
            ),
        )
        val events = collect(request())
        assertEquals(
            started(
                ChatEvent.ReasoningDelta("think "),
                ChatEvent.TextDelta("Hel"),
                ChatEvent.TextDelta("lo"),
                ChatEvent.UsageUpdated(TokenUsage(5, 6, 13, 2)),
                ChatEvent.Finish("stop"),
            ),
            events,
        )
        val recorded = takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals(
            "/v1beta/models/gemini-2.0-flash:streamGenerateContent?alt=sse",
            recorded.path,
        )
        assertEquals("AIza-test-secret-123456", recorded.getHeader("x-goog-api-key"))
        assertEquals("text/event-stream", recorded.getHeader("Accept"))
        assertTrue(recorded.getHeader("Content-Type")!!.startsWith("application/json"))
        assertNull(recorded.getHeader("Authorization"))
        assertFalse(recorded.path!!.contains("AIza-test-secret-123456"))
        assertFalse(recorded.path!!.contains("key="))
        val payload = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        val contents = payload["contents"]!!.jsonArray
        assertEquals(1, contents.size)
        val content = contents[0].jsonObject
        assertEquals("user", content["role"]!!.jsonPrimitive.content)
        assertEquals(
            "hello",
            content["parts"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content,
        )
        assertNull(payload["systemInstruction"])
        assertNull(payload["generationConfig"])
    }

    @Test
    fun requestBodyMapsRolesMergesConsecutiveMessagesAndExtractsSystemAndConfig() = runTest {
        server.enqueue(
            sseResponse(
                sseBody(
                    data("""{"candidates":[{"index":0,"content":{"parts":[{"text":"ok"}]},"finishReason":"STOP"}]}"""),
                ),
            ),
        )
        val messages = listOf(
            WireMessage("system", "be brief"),
            WireMessage("system", "   "),
            WireMessage("system", "no markdown"),
            WireMessage("user", "one"),
            WireMessage("user", "two"),
            WireMessage("assistant", "a1"),
            WireMessage("model", "a2"),
            WireMessage("user", "three"),
            WireMessage("system", "extra rule"),
        )
        val events = collect(request(messages = messages, temperature = 0.25, maxOutputTokens = 128))
        assertEquals(ChatEvent.Finish("stop"), events.last())
        val recorded = takeRequest()
        val payload = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        val contents = payload["contents"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("user", "model", "user"), contents.map { it["role"]!!.jsonPrimitive.content })
        assertEquals(
            listOf("one", "two"),
            contents[0]["parts"]!!.jsonArray.map { it.jsonObject["text"]!!.jsonPrimitive.content },
        )
        assertEquals(
            listOf("a1", "a2"),
            contents[1]["parts"]!!.jsonArray.map { it.jsonObject["text"]!!.jsonPrimitive.content },
        )
        assertEquals(
            listOf("three"),
            contents[2]["parts"]!!.jsonArray.map { it.jsonObject["text"]!!.jsonPrimitive.content },
        )
        val systemParts = payload["systemInstruction"]!!.jsonObject["parts"]!!.jsonArray
            .map { it.jsonObject["text"]!!.jsonPrimitive.content }
        assertEquals(listOf("be brief", "no markdown", "extra rule"), systemParts)
        val config = payload["generationConfig"]!!.jsonObject
        assertEquals(0.25, config["temperature"]!!.jsonPrimitive.content.toDouble(), 0.0)
        assertEquals(128, config["maxOutputTokens"]!!.jsonPrimitive.content.toInt())
        assertNull(payload["stream"])
    }

    @Test
    fun blockedPromptProducesSanitizedInvalidRequestWithoutFinish() = runTest {
        val secret = "AIza-block-secret-123456"
        server.enqueue(
            sseResponse(
                sseBody(
                    data("""{"promptFeedback":{"blockReason":"SAFETY","blockReasonMessage":"Rejected for $secret"}}"""),
                ),
            ),
        )
        val events = collect(request(profile = profile(apiKey = secret)))
        val error = assertStartedThenError(events)
        assertEquals(ChatErrorKind.INVALID_REQUEST, error.kind)
        assertFalse(error.retryable)
        assertNull(error.httpCode)
        assertTrue(error.detail!!.contains("SAFETY"))
        assertTrue(error.detail!!.contains("[redacted]"))
        assertFalse(error.detail!!.contains(secret))
        assertTrue(events.none { it is ChatEvent.Finish })
    }

    @Test
    fun sseErrorPayloadMapsAndRedactsSecrets() = runTest {
        val secret = "AIza-nested-secret-123456"
        server.enqueue(
            sseResponse(
                sseBody(
                    data("""{"error":{"code":500,"message":"Internal failure for $secret","status":"INTERNAL"}}"""),
                ),
            ),
        )
        val events = collect(request(profile = profile(apiKey = secret)))
        val error = assertStartedThenError(events)
        assertEquals(ChatErrorKind.SERVER, error.kind)
        assertEquals(500, error.httpCode)
        assertTrue(error.retryable)
        assertTrue(error.detail!!.contains("[redacted]"))
        assertFalse(error.detail!!.contains(secret))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun httpErrorIsMappedThroughNetworkErrorMapper() = runTest {
        val secret = "AIza-http-secret-123456"
        server.enqueue(
            jsonResponse(
                """{"error":{"code":401,"message":"API key not valid: $secret","status":"UNAUTHENTICATED"}}""",
                status = 401,
            ),
        )
        val events = collect(request(profile = profile(apiKey = secret)))
        val error = assertStartedThenError(events)
        assertEquals(ChatErrorKind.AUTH, error.kind)
        assertEquals(401, error.httpCode)
        assertFalse(error.retryable)
        assertTrue(error.detail!!.contains("[redacted]"))
        assertFalse(error.detail!!.contains(secret))
    }

    @Test
    fun eofWithoutFinishReasonPreservesTextAndUsageThenInterrupts() = runTest {
        server.enqueue(
            sseResponse(
                sseBody(
                    data("""{"candidates":[{"index":0,"content":{"parts":[{"text":"partial"}]}}],"usageMetadata":{"promptTokenCount":2,"candidatesTokenCount":3}}"""),
                ),
            ),
        )
        val events = collect(request())
        assertEquals(
            started(
                ChatEvent.TextDelta("partial"),
                ChatEvent.UsageUpdated(TokenUsage(2, 3, 5, null)),
                ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true),
            ),
            events,
        )
    }

    @Test
    fun listModelsPaginatesFiltersDeduplicatesAndNeverPutsKeyInUrl() = runTest {
        server.enqueue(
            jsonResponse(
                """{"models":[{"name":"models/gemini-2.5-pro","displayName":"Gemini 2.5 Pro","supportedGenerationMethods":["generateContent","countTokens"]},{"name":"models/text-embedding-004","displayName":"Embedding","supportedGenerationMethods":["embedContent"]},{"name":"models/gemini-2.0-flash","supportedGenerationMethods":["generateContent"]}],"nextPageToken":"page-2"}""",
            ),
        )
        server.enqueue(
            jsonResponse(
                """{"models":[{"name":"models/gemini-2.0-flash","displayName":"Duplicate"},{"name":"models/gemini-2.0-flash-lite","displayName":"Lite","supportedGenerationMethods":["generateContent"]},{"name":"models/other","supportedGenerationMethods":["countTokens"]}],"nextPageToken":""}""",
            ),
        )
        val models = runNetworkResult { client.listModels(profile()) }
        assertEquals(
            listOf("gemini-2.5-pro", "gemini-2.0-flash", "gemini-2.0-flash-lite"),
            models.map { it.id },
        )
        assertEquals("Gemini 2.5 Pro", models[0].displayName)
        assertNull(models[1].displayName)
        assertEquals("Lite", models[2].displayName)
        val first = takeRequest()
        assertEquals("GET", first.method)
        assertEquals("/v1beta/models?pageSize=1000", first.path)
        assertEquals("AIza-test-secret-123456", first.getHeader("x-goog-api-key"))
        assertEquals("application/json", first.getHeader("Accept"))
        assertFalse(first.path!!.contains("key="))
        val second = takeRequest()
        assertEquals("/v1beta/models?pageSize=1000&pageToken=page-2", second.path)
        assertNull(second.getHeader("Authorization"))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun listModelsPreservesExplicitInputOnlyProvenanceDistinctFromLegacyContextWindow() = runTest {
        server.enqueue(jsonResponse(
            """{"models":[{"name":"models/input-only","inputTokenLimit":32000,"outputTokenLimit":8000},{"name":"models/both","inputTokenLimit":30000,"contextWindow":32000,"outputTokenLimit":4000},{"name":"models/legacy","contextWindow":24000,"maxOutputTokens":2000}]}""",
        ))
        val models = runNetworkResult { client.listModels(profile()) }
        assertEquals(listOf("input-only", "both", "legacy"), models.map { it.id })
        fun metadata(index: Int) = ModelInfo("p", models[index].id,
            capabilitiesJson = models[index].capabilitiesJson).capabilities()
        assertEquals(32000, models[0].contextWindow)
        assertEquals(8000, models[0].maxOutputTokens)
        assertEquals(32000, metadata(0).providerInputTokenLimit)
        assertNull(metadata(0).providerTotalContextTokenLimit)
        assertEquals(30000, models[1].contextWindow)
        assertEquals(30000, metadata(1).providerInputTokenLimit)
        assertEquals(32000, metadata(1).providerTotalContextTokenLimit)
        assertEquals(24000, models[2].contextWindow)
        assertNull(metadata(2).providerInputTokenLimit)
        assertNull(metadata(2).providerTotalContextTokenLimit)
        takeRequest()
    }

    @Test
    fun listModelsStopsOnRepeatedPageToken() = runTest {
        repeat(2) {
            server.enqueue(
                jsonResponse("""{"models":[{"name":"models/gemini-2.0-flash"}],"nextPageToken":"same"}"""),
            )
        }
        val models = runNetworkResult { client.listModels(profile()) }
        assertEquals(listOf("gemini-2.0-flash"), models.map { it.id })
        assertEquals(2, server.requestCount)
    }

    @Test
    fun listModelsStopsAfterTenPages() = runTest {
        repeat(12) { index ->
            server.enqueue(
                jsonResponse("""{"models":[{"name":"models/m$index"}],"nextPageToken":"token-$index"}"""),
            )
        }
        val models = runNetworkResult { client.listModels(profile()) }
        assertEquals(10, server.requestCount)
        assertEquals((0 until 10).map { "m$it" }, models.map { it.id })
    }

    @Test
    fun listModelsHttpErrorThrowsMappedExceptionWithoutSecret() = runTest {
        val secret = "AIza-list-secret-123456"
        server.enqueue(
            jsonResponse(
                """{"error":{"code":403,"message":"Forbidden for $secret","status":"PERMISSION_DENIED"}}""",
                status = 403,
            ),
        )
        val failure = runNetworkResult {
            try {
                client.listModels(profile(apiKey = secret))
                throw AssertionError("Expected ModelClientException")
            } catch (failure: ModelClientException) {
                failure
            }
        }
        assertEquals(ChatErrorKind.FORBIDDEN, failure.kind)
        assertEquals(403, failure.httpCode)
        assertFalse(failure.retryable)
        assertFalse(failure.message.orEmpty().contains(secret))
        assertTrue(failure.message.orEmpty().contains("[redacted]"))
    }

    @Test
    fun testConnectionReportsModelCountAndLatency() = runTest {
        server.enqueue(
            jsonResponse(
                """{"models":[{"name":"models/a","supportedGenerationMethods":["generateContent"]},{"name":"models/b","supportedGenerationMethods":["generateContent"]}]}""",
            ),
        )
        val result = runNetworkResult { client.testConnection(profile()) }
        assertTrue(result.ok)
        assertEquals(2, result.modelCount)
        assertTrue(result.message.contains("2 model"))
        assertNotNull(result.latencyMs)
        assertTrue(result.latencyMs!! >= 0)
    }

    @Test
    fun testConnectionReportsHttpFailureWithoutLeakingKey() = runTest {
        val secret = "AIza-connection-secret-123456"
        server.enqueue(
            jsonResponse(
                """{"error":{"code":401,"message":"API key not valid: $secret","status":"UNAUTHENTICATED"}}""",
                status = 401,
            ),
        )
        val result = runNetworkResult { client.testConnection(profile(apiKey = secret)) }
        assertFalse(result.ok)
        assertTrue(result.message.contains("AUTH"))
        assertFalse(result.message.contains(secret))
    }

    @Test
    fun customHeadersCannotOverrideAuthOrProtocolHeaders() = runTest {
        val headers = mapOf(
            "x-goog-api-key" to "custom-key",
            "Authorization" to "Bearer custom-auth",
            "Content-Type" to "text/plain",
            "Accept" to "text/plain",
            "X-Custom-Trace" to "trace-1",
        )
        server.enqueue(
            sseResponse(
                sseBody(data("""{"candidates":[{"index":0,"finishReason":"STOP"}]}""")),
            ),
        )
        collect(request(profile = profile(headers = headers)))
        val recorded = takeRequest()
        assertEquals("AIza-test-secret-123456", recorded.getHeader("x-goog-api-key"))
        assertNull(recorded.getHeader("Authorization"))
        assertTrue(recorded.getHeader("Content-Type")!!.startsWith("application/json"))
        assertEquals("text/event-stream", recorded.getHeader("Accept"))
        assertEquals("trace-1", recorded.getHeader("X-Custom-Trace"))
    }

    @Test
    fun noApiKeyOmitsGoogleHeaderButKeepsCustomGatewayHeaders() = runTest {
        val headers = mapOf(
            "Authorization" to "Bearer gateway-token",
            "x-goog-api-key" to "should-not-pass",
        )
        server.enqueue(
            sseResponse(
                sseBody(data("""{"candidates":[{"index":0,"finishReason":"STOP"}]}""")),
            ),
        )
        collect(request(profile = profile(apiKey = null, headers = headers)))
        val recorded = takeRequest()
        assertNull(recorded.getHeader("x-goog-api-key"))
        assertEquals("Bearer gateway-token", recorded.getHeader("Authorization"))
    }

    @Test
    fun invalidBaseUrlEmitsSingleSanitizedErrorWithoutNetworkCall() = runTest {
        val events = collect(
            request(
                profile = profile(
                    baseUrl = "http://generativelanguage.googleapis.com",
                    allowInsecureHttp = false,
                ),
            ),
        )
        assertEquals(1, events.size)
        val error = events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.INVALID_REQUEST, error.kind)
        assertFalse(error.retryable)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun invalidCustomHeaderEmitsErrorBeforeRequestStarted() = runTest {
        val events = collect(request(profile = profile(headers = mapOf("" to "x"))))
        assertEquals(1, events.size)
        val error = events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.INVALID_REQUEST, error.kind)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun nonFiniteTemperatureIsRejectedAsSingleErrorWithoutNetworkCall() = runTest {
        val events = collect(request(temperature = Double.NaN))
        assertEquals(1, events.size)
        val error = events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.INVALID_REQUEST, error.kind)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun derivedClientDisablesRedirectsAppliesTimeoutsAndLeavesBaseUntouched() {
        val streaming = client.clientFor(profile(timeoutSeconds = 7), streaming = true)
        assertEquals(0, streaming.callTimeoutMillis)
        assertEquals(7_000, streaming.connectTimeoutMillis)
        assertEquals(7_000, streaming.readTimeoutMillis)
        assertEquals(7_000, streaming.writeTimeoutMillis)
        assertFalse(streaming.followRedirects)
        assertFalse(streaming.followSslRedirects)
        val models = client.clientFor(profile(timeoutSeconds = 7), streaming = false)
        assertEquals(7_000, models.callTimeoutMillis)
        assertEquals(0, baseClient.callTimeoutMillis)
        assertEquals(10_000, baseClient.connectTimeoutMillis)
        assertTrue(baseClient.followRedirects)
    }

    @Test
    fun openCodeGatewayGetsSessionHeaderOnStreamOnly() = runTest {
        val gatewayProfile = profile(baseUrl = server.url("/inference/go").toString())
        server.enqueue(
            sseResponse(
                sseBody(data("""{"candidates":[{"index":0,"finishReason":"STOP"}]}""")),
            ),
        )
        collect(request(profile = gatewayProfile, conversationId = "conv-123"))
        val streamRequest = takeRequest()
        assertEquals("conv-123", streamRequest.getHeader("x-opencode-session"))
        assertEquals("conv-123", streamRequest.getHeader("x-session-id"))
        assertEquals(
            "/inference/go/v1beta/models/gemini-2.0-flash:streamGenerateContent?alt=sse",
            streamRequest.path,
        )

        server.enqueue(jsonResponse("""{"models":[{"name":"models/a"}]}"""))
        runNetworkResult { client.listModels(gatewayProfile) }
        val modelsRequest = takeRequest()
        assertNull(modelsRequest.getHeader("x-opencode-session"))
        assertNull(modelsRequest.getHeader("x-session-id"))
    }

    @Test
    fun nonGatewayStreamOmitsSessionHeaderAndCustomSessionWins() = runTest {
        server.enqueue(
            sseResponse(
                sseBody(data("""{"candidates":[{"index":0,"finishReason":"STOP"}]}""")),
            ),
        )
        collect(request(profile = profile(), conversationId = "conv-123"))
        val ordinary = takeRequest()
        assertNull(ordinary.getHeader("x-opencode-session"))
        assertEquals("conv-123", ordinary.getHeader("x-session-id"))

        val customProfile = profile(
            baseUrl = server.url("/zen/go").toString(),
            headers = mapOf("x-opencode-session" to "custom-session"),
        )
        server.enqueue(
            sseResponse(
                sseBody(data("""{"candidates":[{"index":0,"finishReason":"STOP"}]}""")),
            ),
        )
        collect(request(profile = customProfile, conversationId = "conv-123"))
        val custom = takeRequest()
        assertEquals("custom-session", custom.getHeader("x-opencode-session"))
        assertEquals("conv-123", custom.getHeader("x-session-id"))
    }

    @Test
    fun streamingCapturesUpstreamHeadersCachedUsageAndBodyResponseIdFallback() = runTest {
        val body = sseBody(
            data(
                """{"responseId":"gemini-resp-123456","candidates":[{"index":0,"content":{"parts":[{"text":"ok"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":2,"totalTokenCount":7,"cachedContentTokenCount":3}}""",
            ),
        )

        server.enqueue(
            sseResponse(body)
                .addHeader("x-request-id", "req_header_123456")
                .addHeader("Server-Timing", "edge;dur=5, origin;dur=39"),
        )
        val headerTrace = RequestTrace()
        val events = collect(request(requestTrace = headerTrace))
        assertTrue(events.contains(ChatEvent.UsageUpdated(TokenUsage(5, 2, 7, null, cachedTokens = 3))))
        assertEquals("req_head", headerTrace.snapshot().responseIdPrefix)
        assertEquals(39L, headerTrace.snapshot().upstreamMs)

        server.enqueue(sseResponse(body))
        val bodyTrace = RequestTrace()
        collect(request(requestTrace = bodyTrace))
        assertEquals("gemini-r", bodyTrace.snapshot().responseIdPrefix)
    }

    @Test
    fun thinkingLevelUsesNativeGeminiConfigAndAutoOmitsIt() = runTest {
        val response = sseBody(
            data("""{"candidates":[{"index":0,"finishReason":"STOP"}]}"""),
        )
        server.enqueue(sseResponse(response))
        collect(request(modelId = "gemini-3-pro-preview", thinkingLevel = ThinkingLevel.HIGH))
        var config = Json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject
            .getValue("generationConfig").jsonObject
        assertEquals("high", config.getValue("thinkingConfig").jsonObject["thinkingLevel"]?.jsonPrimitive?.content)

        server.enqueue(sseResponse(response))
        collect(request(modelId = "gemini-2.5-pro", thinkingLevel = ThinkingLevel.POWER))
        config = Json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject
            .getValue("generationConfig").jsonObject
        assertEquals("24576", config.getValue("thinkingConfig").jsonObject["thinkingBudget"]?.jsonPrimitive?.content)

        server.enqueue(sseResponse(response))
        collect(request(modelId = "gemini-3-pro-preview", thinkingLevel = ThinkingLevel.AUTO))
        val autoBody = Json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject
        assertNull(autoBody["generationConfig"])
    }

    @Test
    fun requestPayloadMapsToolsFunctionCallsAndFunctionResponses() = runTest {
        server.enqueue(
            sseResponse(
                sseBody(data("""{"candidates":[{"index":0,"finishReason":"STOP"}]}""")),
            ),
        )
        val schema = buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    put("city", buildJsonObject { put("type", "string") })
                },
            )
        }
        val messages = listOf(
            WireMessage("user", "weather?"),
            WireMessage(
                "assistant",
                "checking",
                toolCalls = listOf(
                    WireToolCall("call_0", "get_weather", """{"city":"Paris"}"""),
                    WireToolCall("call_1", "get_time", "not json"),
                ),
            ),
            WireMessage("tool", """{"temp":20}""", toolCallId = "call_0"),
            WireMessage("tool", "plain text", toolCallId = "call_1", toolName = "get_time"),
            WireMessage("assistant", "done"),
            WireMessage("user", "thanks"),
        )
        val events = collect(
            request(
                messages = messages,
                tools = listOf(ToolSpec("get_weather", "Weather lookup", schema)),
                requireToolCall = true,
            )
        )
        assertEquals(started(ChatEvent.Finish("stop")), events)

        val payload = Json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject
        val declarations = payload["tools"]!!
            .jsonArray
            .single()
            .jsonObject["functionDeclarations"]!!
            .jsonArray
        assertEquals(1, declarations.size)
        val declaration = declarations.single().jsonObject
        assertEquals("get_weather", declaration["name"]!!.jsonPrimitive.content)
        assertEquals("Weather lookup", declaration["description"]!!.jsonPrimitive.content)
        assertEquals(schema, declaration["parameters"]!!.jsonObject)
        val callingConfig = payload["toolConfig"]!!
            .jsonObject["functionCallingConfig"]!!
            .jsonObject
        assertEquals("ANY", callingConfig["mode"]!!.jsonPrimitive.content)

        val contents = payload["contents"]!!.jsonArray.map { it.jsonObject }
        assertEquals(
            listOf("user", "model", "user", "model", "user"),
            contents.map { it["role"]!!.jsonPrimitive.content },
        )

        val modelParts = contents[1]["parts"]!!.jsonArray.map { it.jsonObject }
        assertEquals(
            listOf("text", "functionCall", "functionCall"),
            modelParts.map { part -> if (part.containsKey("text")) "text" else "functionCall" },
        )
        assertEquals("checking", modelParts[0]["text"]!!.jsonPrimitive.content)
        val weatherCall = modelParts[1]["functionCall"]!!.jsonObject
        assertEquals("get_weather", weatherCall["name"]!!.jsonPrimitive.content)
        assertEquals(
            buildJsonObject { put("city", "Paris") },
            weatherCall["args"]!!.jsonObject,
        )
        val timeCall = modelParts[2]["functionCall"]!!.jsonObject
        assertEquals("get_time", timeCall["name"]!!.jsonPrimitive.content)
        assertEquals(buildJsonObject { }, timeCall["args"]!!.jsonObject)

        val responseParts = contents[2]["parts"]!!.jsonArray.map { it.jsonObject }
        assertEquals(2, responseParts.size)
        val weatherResponse = responseParts[0]["functionResponse"]!!.jsonObject
        assertEquals("get_weather", weatherResponse["name"]!!.jsonPrimitive.content)
        assertEquals(
            buildJsonObject { put("temp", 20) },
            weatherResponse["response"]!!.jsonObject,
        )
        val timeResponse = responseParts[1]["functionResponse"]!!.jsonObject
        assertEquals("get_time", timeResponse["name"]!!.jsonPrimitive.content)
        assertEquals(
            buildJsonObject { put("content", "plain text") },
            timeResponse["response"]!!.jsonObject,
        )

        assertEquals(
            "done",
            contents[3]["parts"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "thanks",
            contents[4]["parts"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun toolConfigIsOmittedUnlessRequiredAndToolsAreOmittedWhenEmpty() = runTest {
        server.enqueue(
            sseResponse(
                sseBody(data("""{"candidates":[{"index":0,"finishReason":"STOP"}]}""")),
            ),
        )
        collect(request(tools = listOf(ToolSpec("noop", "No-op", buildJsonObject { }))))
        var payload = Json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject
        assertTrue(payload.containsKey("tools"))
        assertNull(payload["toolConfig"])

        server.enqueue(
            sseResponse(
                sseBody(data("""{"candidates":[{"index":0,"finishReason":"STOP"}]}""")),
            ),
        )
        collect(request(requireToolCall = true))
        payload = Json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject
        assertNull(payload["tools"])
        assertNull(payload["toolConfig"])
    }

    @Test
    fun streamedFunctionCallsEmitOneToolCallWithStableIdsBeforeFinish() = runTest {
        server.enqueue(
            sseResponse(
                sseBody(
                    data("""{"candidates":[{"index":0,"content":{"role":"model","parts":[{"text":"Checking."}]}}]}"""),
                    data("""{"candidates":[{"index":0,"content":{"role":"model","parts":[{"functionCall":{"name":"get_weather","args":{"city":"Paris"}}}]}}]}"""),
                    data("""{"candidates":[{"index":0,"content":{"role":"model","parts":[{"functionCall":{"name":"get_time","args":{}}}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":6,"totalTokenCount":11}}"""),
                ),
            ),
        )
        val events = collect(request())
        assertEquals(
            started(
                ChatEvent.TextDelta("Checking."),
                ChatEvent.ToolCall(
                    listOf(
                        WireToolCall("call_0", "get_weather", """{"city":"Paris"}"""),
                        WireToolCall("call_1", "get_time", "{}"),
                    )
                ),
                ChatEvent.UsageUpdated(TokenUsage(5, 6, 11, null)),
                ChatEvent.Finish("stop"),
            ),
            events,
        )
        takeRequest()
    }

    @Test
    fun functionCallOnlyEofWithoutFinishReasonDoesNotForwardToolCall() = runTest {
        server.enqueue(
            sseResponse(
                sseBody(
                    data("""{"candidates":[{"index":0,"content":{"role":"model","parts":[{"functionCall":{"name":"ping","args":{"host":"example.com"}}}]}}]}"""),
                ),
            ),
        )
        val events = collect(request())
        assertEquals(
            started(ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true)),
            events,
        )
        takeRequest()
    }

    @Test
    fun singleChunkFunctionCallWithFinishReasonEmitsToolCallBeforeFinish() = runTest {
        server.enqueue(
            sseResponse(
                sseBody(
                    data("""{"candidates":[{"index":0,"content":{"role":"model","parts":[{"functionCall":{"name":"ping","args":{}}}]},"finishReason":"STOP"}]}"""),
                ),
            ),
        )
        val events = collect(request())
        assertEquals(
            started(
                ChatEvent.ToolCall(listOf(WireToolCall("call_0", "ping", "{}"))),
                ChatEvent.Finish("stop"),
            ),
            events,
        )
        takeRequest()
    }

    @Test
    fun nonStreamingBodyDecodesFunctionCallBeforeFinish() {
        val decoder = GeminiStreamDecoder(emptyList())
        val step = decoder.handle(
            """{"candidates":[{"index":0,"content":{"role":"model","parts":[{"functionCall":{"name":"ping","args":{"host":"example.com"}}}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":3,"candidatesTokenCount":4,"totalTokenCount":7}}""",
        )
        val events = (step as GeminiStreamStep.Done).events
        assertEquals(
            listOf(
                ChatEvent.ToolCall(
                    listOf(WireToolCall("call_0", "ping", """{"host":"example.com"}"""))
                ),
                ChatEvent.UsageUpdated(TokenUsage(3, 4, 7, null)),
                ChatEvent.Finish("stop"),
            ),
            events,
        )
    }
}
