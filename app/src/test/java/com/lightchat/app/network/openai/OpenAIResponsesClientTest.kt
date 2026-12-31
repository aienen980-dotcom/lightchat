package com.lightchat.app.network.openai

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ModelCapabilities
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.TokenUsage
import com.lightchat.app.model.ThinkingLevel
import com.lightchat.app.model.toJson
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end network tests against a local MockWebServer for the OpenAI Responses client.
 * The real OkHttp client, okhttp-sse event source and socket timeouts are exercised; only
 * the server is fake.
 */
class OpenAIResponsesClientTest {

    private lateinit var server: MockWebServer
    private lateinit var baseClient: OkHttpClient
    private lateinit var client: OpenAIResponsesClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        baseClient = OkHttpClient()
        client = OpenAIResponsesClient(baseClient)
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
        id = "profile-responses",
        name = "Responses Test",
        protocol = ApiProtocol.OPENAI_RESPONSES,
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
        requestTrace: RequestTrace? = null,
    ) = ChatRequest(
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

    private fun sseResponse(body: String, chunked: Boolean = false): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "text/event-stream; charset=utf-8")
            .apply {
                if (chunked) setChunkedBody(body, 1) else setBody(body)
            }

    private fun jsonResponse(body: String, status: Int = 200): MockResponse =
        MockResponse()
            .setResponseCode(status)
            .setHeader("Content-Type", "application/json; charset=utf-8")
            .setBody(body)

    private fun minimalResponsesSse(text: String): String = listOf(
        """data: {"type":"response.output_text.delta","delta":"$text"}""",
        """data: {"type":"response.completed","response":{"status":"completed"}}""",
    ).joinToString("\n\n") + "\n\n"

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

    private fun singleError(events: List<ChatEvent>): ChatEvent.Error {
        assertEquals("Expected exactly one terminal error", 1, events.size)
        return events.single() as ChatEvent.Error
    }

    private fun expectListModelsFailure(apiProfile: ApiProfile): ModelClientException = runBlocking {
        try {
            withTimeout(15_000) { client.listModels(apiProfile) }
            throw AssertionError("Expected ModelClientException")
        } catch (failure: ModelClientException) {
            failure
        }
    }

    private fun takeRequest(): RecordedRequest =
        server.takeRequest(5, TimeUnit.SECONDS) ?: throw AssertionError("Expected an HTTP request")

    private fun RecordedRequest.valuesFor(name: String): List<String> =
        (0 until headers.size)
            .filter { headers.name(it).equals(name, ignoreCase = true) }
            .map { headers.value(it) }

    private fun RecordedRequest.authorizationValues(): List<String> = valuesFor("Authorization")

    private data class HttpErrorCase(
        val status: Int,
        val body: String,
        val kind: ChatErrorKind,
        val retryable: Boolean,
    )

    @Test
    fun streamsTextAndReasoningWithoutDuplicatingCompletedOutputAndSendsExpectedRequest() {
        val body = listOf(
            """data: {"type":"response.created","response":{"id":"r1","status":"in_progress"}}""",
            """data: {"type":"response.reasoning_summary_text.delta","delta":"think "}""",
            """data: {"type":"response.reasoning_text.delta","delta":"more"}""",
            """data: {"type":"response.output_text.delta","delta":"Hel"}""",
            """data: {"type":"response.output_text.delta","delta":"lo"}""",
            """data: {"type":"response.output_text.done","text":"Hello"}""",
            """data: {"type":"response.content_part.done","part":{"type":"output_text","text":"Hello"}}""",
            """data: {"type":"response.completed","response":{"id":"r1","status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"Hello"}]}],"usage":{"input_tokens":3,"output_tokens":4,"total_tokens":7,"output_tokens_details":{"reasoning_tokens":2}}}}""",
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
        assertEquals("/v1/responses", recorded.path)
        assertEquals(listOf("Bearer sk-test-secret-123456"), recorded.authorizationValues())
        assertEquals("text/event-stream", recorded.getHeader("Accept"))
        assertTrue(recorded.getHeader("Content-Type").orEmpty().startsWith("application/json"))

        val payload = Json.parseToJsonElement(recorded.body.readUtf8()) as JsonObject
        assertEquals("m1", payload.jsonStringOrNull("model"))
        assertEquals("true", payload["stream"].toString())
        assertEquals("false", payload["store"].toString())
        assertNull(payload["instructions"])
        assertNull(payload["messages"])
        assertNull(payload["temperature"])
        assertNull(payload["max_output_tokens"])
        assertNull(payload["max_tokens"])
        val input = payload["input"] as JsonArray
        assertEquals(1, input.size)
        val entry = input.single() as JsonObject
        assertEquals("user", entry.jsonStringOrNull("role"))
        assertEquals("hi", entry.jsonStringOrNull("content"))
    }

    @Test
    fun extractsSystemMessagesIntoInstructionsAndSendsOptionalParameters() {
        server.enqueue(sseResponse(minimalResponsesSse("ok")))
        val events = collect(
            request(
                temperature = 0.25,
                maxOutputTokens = 128,
                messages = listOf(
                    WireMessage("system", "be brief"),
                    WireMessage("system", "   "),
                    WireMessage("system", "cite sources"),
                    WireMessage("user", "hello"),
                    WireMessage("assistant", "hi there"),
                    WireMessage("user", "question"),
                ),
            )
        )
        assertEquals(started(ChatEvent.TextDelta("ok"), ChatEvent.Finish("stop")), events)

        val payload = Json.parseToJsonElement(takeRequest().body.readUtf8()) as JsonObject
        assertEquals("be brief\ncite sources", payload.jsonStringOrNull("instructions"))
        assertEquals("0.25", payload["temperature"].toString())
        assertEquals("128", payload["max_output_tokens"].toString())
        assertEquals("false", payload["store"].toString())
        assertNull(payload["max_tokens"])
        val input = payload["input"] as JsonArray
        assertEquals(3, input.size)
        assertEquals(
            listOf("user", "assistant", "user"),
            input.map { (it as JsonObject).jsonStringOrNull("role") },
        )
        assertEquals(
            listOf("hello", "hi there", "question"),
            input.map { (it as JsonObject).jsonStringOrNull("content") },
        )
    }

    @Test
    fun httpErrorsEmitExactlyOneTerminalErrorWithMappedKindAndRedaction() {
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
            if (case.status == 401) {
                assertTrue(error.detail.orEmpty().contains("[redacted]"))
            }
            takeRequest()
        }
    }

    @Test
    fun customAuthorizationSecretIsRedactedAndPreservedWhenNoApiKey() {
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
        assertEquals(listOf("Token custom-secret"), takeRequest().authorizationValues())
    }

    @Test
    fun responseFailedAndErrorEventsEmitSanitizedTerminalErrors() {
        server.enqueue(
            sseResponse(
                """data: {"type":"response.failed","response":{"id":"r1","status":"failed","error":{"code":"server_error","message":"Upstream failed with sk-test-secret-123456"}}}""" +
                    "\n\n"
            )
        )
        val failed = assertStartedThenError(collect(request()))
        assertEquals(ChatErrorKind.SERVER, failed.kind)
        assertTrue(failed.retryable)
        assertNull(failed.httpCode)
        assertFalse(failed.detail.orEmpty().contains("sk-test-secret-123456"))
        assertTrue(failed.detail.orEmpty().contains("[redacted]"))
        takeRequest()

        server.enqueue(
            sseResponse(
                """data: {"type":"error","code":"invalid_api_key","message":"Incorrect API key provided: sk-test-secret-123456"}""" +
                    "\n\n"
            )
        )
        val errorEvent = assertStartedThenError(collect(request()))
        assertEquals(ChatErrorKind.AUTH, errorEvent.kind)
        assertFalse(errorEvent.retryable)
        assertFalse(errorEvent.detail.orEmpty().contains("sk-test-secret-123456"))
        assertTrue(errorEvent.detail.orEmpty().contains("[redacted]"))
        takeRequest()
    }

    @Test
    fun refusalDeltaYieldsSanitizedErrorAndNoText() {
        val body = listOf(
            """data: {"type":"response.refusal.delta","delta":"I cannot help with that"}""",
            """data: {"type":"response.completed","response":{"status":"completed"}}""",
        ).joinToString("\n\n") + "\n\n"
        server.enqueue(sseResponse(body))

        val events = collect(request())

        assertEquals(
            started(
                ChatEvent.Error(
                    kind = ChatErrorKind.UNKNOWN,
                    detail = "The model refused to answer the request",
                    retryable = false,
                )
            ),
            events,
        )
        takeRequest()
    }

    @Test
    fun finishMappingCoversIncompleteMaxTokensContentFilterAndUnknownReason() {
        val maxTokensBody = listOf(
            """data: {"type":"response.output_text.delta","delta":"part"}""",
            """data: {"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"usage":{"input_tokens":5,"output_tokens":6,"total_tokens":11,"output_tokens_details":{"reasoning_tokens":1}}}}""",
        ).joinToString("\n\n") + "\n\n"
        server.enqueue(sseResponse(maxTokensBody))
        assertEquals(
            started(
                ChatEvent.TextDelta("part"),
                ChatEvent.UsageUpdated(TokenUsage(5, 6, 11, 1)),
                ChatEvent.Finish("length"),
            ),
            collect(request()),
        )
        takeRequest()

        val contentFilterBody = listOf(
            """data: {"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"content_filter"}}}""",
        ).joinToString("\n\n") + "\n\n"
        server.enqueue(sseResponse(contentFilterBody))
        assertEquals(
            started(ChatEvent.Finish("content_filter")),
            collect(request()),
        )
        takeRequest()

        val unknownBody = listOf(
            """data: {"type":"response.output_text.delta","delta":"x"}""",
            """data: {"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"other"}}}""",
        ).joinToString("\n\n") + "\n\n"
        server.enqueue(sseResponse(unknownBody))
        assertEquals(
            started(ChatEvent.TextDelta("x"), ChatEvent.Finish("incomplete")),
            collect(request()),
        )
        takeRequest()
    }

    @Test
    fun eofWithoutCompletionPreservesTextAndReturnsInterruption() {
        server.enqueue(
            sseResponse("""data: {"type":"response.output_text.delta","delta":"partial"}""" + "\n\n")
        )
        assertEquals(
            started(ChatEvent.TextDelta("partial"), ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true)),
            collect(request()),
        )
        takeRequest()

        server.enqueue(sseResponse(""))
        val events = collect(request())
        val error = assertStartedThenError(events)
        assertEquals(ChatErrorKind.UNKNOWN, error.kind)
        assertEquals("The server returned an empty or unreadable response", error.detail)
        assertFalse(error.retryable)
        takeRequest()
    }

    @Test
    fun chunkedCrlfResponsesStreamWithMultibyteTextIsReassembled() {
        val body = listOf(
            """data: {"type":"response.output_text.delta","delta":"你好"}""",
            """data: {"type":"response.completed","response":{"status":"completed"}}""",
        ).joinToString("\r\n\r\n") + "\r\n\r\n"
        server.enqueue(sseResponse(body, chunked = true))

        assertEquals(
            started(ChatEvent.TextDelta("你好"), ChatEvent.Finish("stop")),
            collect(request()),
        )
        takeRequest()
    }

    @Test
    fun nonSseJsonSuccessFallsBackToNonStreamingResponsesParser() {
        server.enqueue(
            jsonResponse(
                """{"id":"resp_1","status":"completed","output":[{"type":"reasoning","summary":[{"type":"summary_text","text":"why"}]},{"type":"message","role":"assistant","content":[{"type":"output_text","text":"plain answer"}]}],"usage":{"input_tokens":1,"output_tokens":2,"total_tokens":3,"output_tokens_details":{"reasoning_tokens":0}}}"""
            )
        )
        assertEquals(
            started(
                ChatEvent.ReasoningDelta("why"),
                ChatEvent.TextDelta("plain answer"),
                ChatEvent.UsageUpdated(TokenUsage(1, 2, 3, 0)),
                ChatEvent.Finish("stop"),
            ),
            collect(request()),
        )
        takeRequest()

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/plain")
                .setBody("not json")
        )
        val unreadable = assertStartedThenError(collect(request()))
        assertEquals(ChatErrorKind.UNKNOWN, unreadable.kind)
        assertEquals("The server returned an unreadable response", unreadable.detail)
        assertFalse(unreadable.retryable)
        takeRequest()
    }

    @Test
    fun authAndCustomHeadersCannotOverrideProtocolHeaders() {
        server.enqueue(sseResponse(minimalResponsesSse("ok")))
        val apiProfile = profile(
            apiKey = "sk-real-key-999",
            headers = mapOf(
                "authorization" to "Bearer custom-should-not-win",
                "content-type" to "text/plain",
                "ACCEPT" to "application/json",
                "X-Trace" to "  trace-1  ",
            ),
        )

        assertEquals(
            started(ChatEvent.TextDelta("ok"), ChatEvent.Finish("stop")),
            collect(request(apiProfile)),
        )

        val recorded = takeRequest()
        assertEquals(listOf("Bearer sk-real-key-999"), recorded.authorizationValues())
        assertEquals(listOf("text/event-stream"), recorded.valuesFor("Accept"))
        val contentTypes = recorded.valuesFor("Content-Type")
        assertTrue(contentTypes.isNotEmpty())
        assertTrue(
            "Content-Type should stay JSON: $contentTypes",
            contentTypes.all { it.startsWith("application/json") && !it.contains("text/plain") },
        )
        assertEquals("trace-1", recorded.getHeader("X-Trace"))
    }

    @Test
    fun noApiKeyOmitsGeneratedAuthorizationAndPreservesCustomAuthorization() {
        server.enqueue(sseResponse(minimalResponsesSse("ok")))
        assertEquals(
            started(ChatEvent.TextDelta("ok"), ChatEvent.Finish("stop")),
            collect(request(profile(apiKey = null))),
        )
        assertTrue(takeRequest().authorizationValues().isEmpty())

        server.enqueue(sseResponse(minimalResponsesSse("ok")))
        val customAuth = profile(
            apiKey = null,
            headers = mapOf("Authorization" to "Token custom-secret"),
        )
        assertEquals(
            started(ChatEvent.TextDelta("ok"), ChatEvent.Finish("stop")),
            collect(request(customAuth)),
        )
        assertEquals(listOf("Token custom-secret"), takeRequest().authorizationValues())
    }

    @Test
    fun invalidTemperatureAndHeadersAreSingleErrorsWithoutRequestStartedOrNetworkCall() {
        val blankName = singleError(collect(request(profile(headers = mapOf("   " to "value")))))
        assertEquals(ChatErrorKind.INVALID_REQUEST, blankName.kind)
        assertEquals("Custom header name must not be blank", blankName.detail)
        assertFalse(blankName.retryable)
        assertNull(blankName.httpCode)

        val badHeader = singleError(
            collect(request(profile(headers = mapOf("X-Bad\nHeader" to "value"))))
        )
        assertEquals(ChatErrorKind.INVALID_REQUEST, badHeader.kind)
        assertEquals("The request headers are invalid", badHeader.detail)
        assertFalse(badHeader.retryable)

        val badTemperature = singleError(collect(request(temperature = Double.NaN)))
        assertEquals(ChatErrorKind.INVALID_REQUEST, badTemperature.kind)
        assertEquals("Temperature must be a finite number", badTemperature.detail)
        assertFalse(badTemperature.retryable)

        assertEquals(0, server.requestCount)
    }

    @Test
    fun invalidOrInsecureBaseUrlEmitsSingleErrorWithoutRequestStarted() {
        val insecure = singleError(collect(request(profile(allowInsecureHttp = false))))
        assertEquals(ChatErrorKind.INVALID_REQUEST, insecure.kind)
        assertTrue(insecure.detail.orEmpty().contains("HTTPS"))
        assertNull(insecure.httpCode)
        assertFalse(insecure.retryable)

        val blank = singleError(collect(request(profile(baseUrl = "   "))))
        assertEquals(ChatErrorKind.INVALID_REQUEST, blank.kind)
        assertEquals("Base URL must not be empty", blank.detail)

        val withUserInfo = server.url("/v1")
            .newBuilder()
            .username("user")
            .password("pass")
            .build()
            .toString()
        val userInfo = singleError(collect(request(profile(baseUrl = withUserInfo))))
        assertEquals(ChatErrorKind.INVALID_REQUEST, userInfo.kind)
        assertTrue(userInfo.detail.orEmpty().contains("username or password"))

        assertEquals(0, server.requestCount)
    }

    @Test
    fun endpointUrlsAreNormalizedWithoutDuplicatingSuffix() {
        val baseUrls = listOf(
            server.url("/v1/responses").toString(),
            server.url("/v1/").toString(),
            server.url("/v1/models").toString(),
        )
        for (baseUrl in baseUrls) {
            server.enqueue(sseResponse(minimalResponsesSse("ok")))
            assertEquals(
                started(ChatEvent.TextDelta("ok"), ChatEvent.Finish("stop")),
                collect(request(profile(baseUrl = baseUrl))),
            )
            assertEquals("/v1/responses", takeRequest().path)
        }
    }

    @Test
    fun listModelsParsesEntriesWithDisplayNameFallbackAndDeduplication() {
        server.enqueue(
            jsonResponse(
                """{"object":"list","data":[{"id":"gpt-4o","object":"model","owned_by":"openai"},{"id":"deepseek-chat","display_name":"DeepSeek Chat","name":"Ignored Name","owned_by":"deepseek"},{"id":"named-model","name":"Friendly Name","owned_by":"  "},{"id":"dup","display_name":"First"},{"id":"dup","display_name":"Second"},{"id":"   "},{"no_id":true},"junk"]}"""
            )
        )
        val apiProfile = profile(
            baseUrl = server.url("/v1/responses").toString(),
            headers = mapOf(
                "Accept" to "text/plain",
                "Content-Type" to "text/plain",
                "X-Test" to "yes",
            ),
        )

        val models = runBlocking {
            withTimeout(15_000) { client.listModels(apiProfile) }
        }

        assertEquals(
            listOf(
                RemoteModel("gpt-4o", null, "openai"),
                RemoteModel("deepseek-chat", "DeepSeek Chat", "deepseek"),
                RemoteModel("named-model", "Friendly Name", null),
                RemoteModel("dup", "First", null),
            ),
            models,
        )

        val recorded = takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("/v1/models", recorded.path)
        assertEquals(listOf("application/json"), recorded.valuesFor("Accept"))
        assertTrue(recorded.valuesFor("Content-Type").none { it.contains("text/plain") })
        assertEquals(listOf("Bearer sk-test-secret-123456"), recorded.authorizationValues())
        assertEquals("yes", recorded.getHeader("X-Test"))
        assertEquals(0L, recorded.body.size)
    }

    @Test
    fun listModelsParsesOpenRouterStyleCapabilities() {
        server.enqueue(
            jsonResponse(
                """{"object":"list","data":[
                    {"id":"vision-model","owned_by":"openrouter","architecture":{"input_modalities":["text","image","file"]},"supported_parameters":["tools","reasoning"]},
                    {"id":"plain","owned_by":"openrouter"}
                ]}"""
            )
        )

        val models = runBlocking {
            withTimeout(15_000) { client.listModels(profile()) }
        }

        assertEquals(
            ModelCapabilities(
                vision = true,
                document = true,
                reasoning = true,
                tools = true,
            ).toJson(),
            models[0].capabilitiesJson,
        )
        assertNull(models[1].capabilitiesJson)
        assertEquals("/v1/models", takeRequest().path)
    }

    @Test
    fun listModelsPaginatesWithAfterCursorAndDeduplicatesAcrossPages() {
        server.enqueue(
            jsonResponse(
                """{"object":"list","data":[{"id":"m1","owned_by":"o1"},{"id":"m2"}],"has_more":true,"last_id":"m2"}"""
            )
        )
        server.enqueue(
            jsonResponse(
                """{"object":"list","data":[{"id":"m2","display_name":"M2 duplicate"},{"id":"m3","name":"Model Three"}],"has_more":false,"last_id":"m3"}"""
            )
        )

        val models = runBlocking {
            withTimeout(15_000) { client.listModels(profile()) }
        }

        assertEquals(
            listOf(
                RemoteModel("m1", null, "o1"),
                RemoteModel("m2", null, null),
                RemoteModel("m3", "Model Three", null),
            ),
            models,
        )
        assertEquals(2, server.requestCount)

        val first = takeRequest()
        assertEquals("/v1/models", first.path)
        assertEquals(listOf("Bearer sk-test-secret-123456"), first.authorizationValues())
        val second = takeRequest()
        assertEquals("/v1/models?after=m2", second.path)
        assertEquals(listOf("Bearer sk-test-secret-123456"), second.authorizationValues())
    }

    @Test
    fun listModelsStopsOnRepeatedCursor() {
        server.enqueue(
            jsonResponse("""{"data":[{"id":"m1"}],"has_more":true,"last_id":"same"}""")
        )
        server.enqueue(
            jsonResponse("""{"data":[{"id":"m2"}],"has_more":true,"last_id":"same"}""")
        )

        val models = runBlocking {
            withTimeout(15_000) { client.listModels(profile()) }
        }

        assertEquals(listOf("m1", "m2"), models.map { it.id })
        assertEquals(2, server.requestCount)
        assertEquals("/v1/models", takeRequest().path)
        assertEquals("/v1/models?after=same", takeRequest().path)
    }

    @Test
    fun listModelsStopsAtPageBound() {
        val pageCounter = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val page = pageCounter.getAndIncrement()
                return jsonResponse(
                    """{"data":[{"id":"m$page"}],"has_more":true,"last_id":"c$page"}"""
                )
            }
        }

        val models = runBlocking {
            withTimeout(30_000) { client.listModels(profile()) }
        }

        assertEquals((0 until 20).map { "m$it" }, models.map { it.id })
        assertEquals(20, server.requestCount)
        assertEquals(20, pageCounter.get())
    }

    @Test
    fun listModelsMapsHttpAndErrorPayloadsWithRedaction() {
        server.enqueue(
            jsonResponse(
                """{"error":{"message":"Incorrect API key provided: sk-test-secret-123456"}}""",
                status = 401,
            )
        )
        val httpFailure = expectListModelsFailure(profile())
        assertEquals(ChatErrorKind.AUTH, httpFailure.kind)
        assertEquals(401, httpFailure.httpCode)
        assertFalse(httpFailure.retryable)
        assertFalse(httpFailure.message.orEmpty().contains("sk-test-secret-123456"))
        assertTrue(httpFailure.detail.orEmpty().contains("[redacted]"))
        takeRequest()

        server.enqueue(
            jsonResponse("""{"error":{"message":"bad key","type":"invalid_api_key"}}""")
        )
        val payloadFailure = expectListModelsFailure(profile())
        assertEquals(ChatErrorKind.AUTH, payloadFailure.kind)
        assertNull(payloadFailure.httpCode)
        assertEquals("bad key", payloadFailure.detail)
        assertFalse(payloadFailure.retryable)
        takeRequest()

        server.enqueue(jsonResponse("<html>proxy error</html>"))
        val unreadable = expectListModelsFailure(profile())
        assertEquals(ChatErrorKind.UNKNOWN, unreadable.kind)
        assertEquals("The server returned an unreadable model list", unreadable.detail)
        assertFalse(unreadable.retryable)
        takeRequest()

        server.enqueue(jsonResponse("""{"object":"list"}"""))
        val missingData = expectListModelsFailure(profile())
        assertEquals(ChatErrorKind.UNKNOWN, missingData.kind)
        assertEquals("The server returned no model list", missingData.detail)
        assertFalse(missingData.retryable)
        takeRequest()
    }

    @Test
    fun testConnectionUsesModelsEndpointAndReportsModelCount() {
        server.enqueue(
            jsonResponse(
                """{"object":"list","data":[{"id":"gpt-4o","owned_by":"openai"},{"id":"deepseek-chat"}]}"""
            )
        )

        val result = runBlocking {
            withTimeout(15_000) { client.testConnection(profile()) }
        }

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
    }

    @Test
    fun testConnectionReportsHttpFailureWithoutLeakingKey() {
        server.enqueue(
            jsonResponse(
                """{"error":{"message":"Incorrect API key provided: sk-test-secret-123456"}}""",
                status = 401,
            )
        )

        val result = runBlocking {
            withTimeout(15_000) { client.testConnection(profile()) }
        }

        assertFalse(result.ok)
        assertTrue(result.message.contains("AUTH"))
        assertTrue(result.message.contains("401"))
        assertFalse(result.message.contains("sk-test-secret-123456"))
        assertNull(result.latencyMs)
        assertNull(result.modelCount)
        takeRequest()
    }

    @Test
    fun testConnectionReportsInvalidUrlWithoutNetworkCall() {
        val result = runBlocking {
            withTimeout(15_000) {
                client.testConnection(profile(allowInsecureHttp = false))
            }
        }

        assertFalse(result.ok)
        assertTrue(result.message.contains("INVALID_REQUEST"))
        assertTrue(result.message.contains("HTTPS"))
        assertNull(result.latencyMs)
        assertNull(result.modelCount)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun timeoutSecondsBoundsNonStreamingCalls() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val failure = try {
            runBlocking {
                withTimeout(10_000) { client.listModels(profile(timeoutSeconds = 1)) }
            }
            throw AssertionError("Expected a timeout")
        } catch (e: ModelClientException) {
            e
        }
        assertEquals(ChatErrorKind.TIMEOUT, failure.kind)
        assertTrue(failure.retryable)
    }

    @Test
    fun derivedClientsApplyTimeoutPolicyWithoutMutatingBaseClient() {
        server.enqueue(sseResponse(minimalResponsesSse("ok")))
        collect(request(profile(timeoutSeconds = 3)))
        takeRequest()

        assertEquals(0, baseClient.callTimeoutMillis)
        assertEquals(10_000, baseClient.connectTimeoutMillis)
        assertEquals(10_000, baseClient.readTimeoutMillis)
        assertEquals(10_000, baseClient.writeTimeoutMillis)
        assertNotNull(baseClient.connectionPool)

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

        val boundedBase = baseClient.newBuilder().callTimeout(30, TimeUnit.SECONDS).build()
        val streamed = OpenAIResponsesClient(boundedBase)
            .clientFor(profile(timeoutSeconds = 2), streaming = true)
        assertEquals(0, streamed.callTimeoutMillis)
        assertEquals(2_000, streamed.readTimeoutMillis)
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
            assertEquals("/v1/responses", recorded.path)
            assertEquals("Bearer sk-test-secret-123456", recorded.getHeader("Authorization"))
            assertEquals("custom-header-secret", recorded.getHeader("X-Api-Key"))
            assertEquals(0, target.requestCount)
        } finally {
            target.shutdown()
        }
    }

    @Test
    fun cancellationPropagatesAndClosesStream() {
        runBlocking {
            val firstEvent = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"f\"}\n\n"
            assertTrue(firstEvent.length < 64)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    sseResponse(firstEvent + " ".repeat(200))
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
                ChatEvent.TextDelta("f"),
                withTimeout(15_000) { received.receive() },
            )
            takeRequest()
            job.cancelAndJoin()

            val thrown = withTimeout(5_000) { completion.await() }
            assertTrue("CancellationException expected but got $thrown", thrown is CancellationException)
            assertTrue(
                "No event should be emitted after cancellation",
                received.tryReceive().isFailure,
            )
        }
    }

    @Test
    fun transportFailureMapsToNetworkError() {
        val dead = MockWebServer()
        dead.start()
        val deadBaseUrl = dead.url("/v1").toString()
        dead.shutdown()

        val events = collect(
            request(
                profile(
                    baseUrl = deadBaseUrl,
                    timeoutSeconds = 2,
                )
            )
        )
        val error = assertStartedThenError(events)
        assertEquals(ChatErrorKind.NETWORK, error.kind)
        assertTrue(error.retryable)
        assertNull(error.httpCode)
        assertFalse(error.detail.orEmpty().contains("sk-test-secret-123456"))
    }

    @Test
    fun opencodeGatewayResponsesRequestCarriesConversationSessionHeaderAndCustomHeaderWins() {
        val gatewayProfile = profile(baseUrl = server.url("/inference/go/v1").toString())
        server.enqueue(sseResponse(minimalResponsesSse("ok")))
        assertEquals(
            started(ChatEvent.TextDelta("ok"), ChatEvent.Finish("stop")),
            collect(request(gatewayProfile, conversationId = "conv-session-123")),
        )
        val gatewayRequest = takeRequest()
        assertEquals("/inference/go/v1/responses", gatewayRequest.path)
        assertEquals("conv-session-123", gatewayRequest.getHeader("x-opencode-session"))
        assertEquals("conv-session-123", gatewayRequest.getHeader("x-session-id"))

        val customProfile = profile(
            baseUrl = server.url("/zen/go/v1").toString(),
            headers = mapOf("X-OpenCode-Session" to "  custom-session  "),
        )
        server.enqueue(sseResponse(minimalResponsesSse("ok")))
        assertEquals(
            started(ChatEvent.TextDelta("ok"), ChatEvent.Finish("stop")),
            collect(request(customProfile, conversationId = "conv-ignored")),
        )
        val customRequest = takeRequest()
        assertEquals("/zen/go/v1/responses", customRequest.path)
        assertEquals("custom-session", customRequest.getHeader("x-opencode-session"))
        assertEquals("conv-ignored", customRequest.getHeader("x-session-id"))
    }

    @Test
    fun ordinaryOpenAiEndpointAndModelsListDoNotGetSessionHeader() {
        server.enqueue(sseResponse(minimalResponsesSse("ok")))
        assertEquals(
            started(ChatEvent.TextDelta("ok"), ChatEvent.Finish("stop")),
            collect(request(profile(), conversationId = "conv-session-123")),
        )
        val streamed = takeRequest()
        assertEquals("/v1/responses", streamed.path)
        assertNull(streamed.getHeader("x-opencode-session"))
        assertEquals("conv-session-123", streamed.getHeader("x-session-id"))

        server.enqueue(jsonResponse("""{"data":[{"id":"m1"}]}"""))
        val gatewayProfile = profile(baseUrl = server.url("/inference/go/v1").toString())
        val models = runBlocking {
            withTimeout(15_000) { client.listModels(gatewayProfile) }
        }
        assertEquals(listOf(RemoteModel("m1")), models)
        val modelsRequest = takeRequest()
        assertEquals("/inference/go/v1/models", modelsRequest.path)
        assertNull(modelsRequest.getHeader("x-opencode-session"))
        assertNull(modelsRequest.getHeader("x-session-id"))
    }

    @Test
    fun responsesStreamCapturesUpstreamIdentityCachedUsageAndBodyIdFallback() {
        val body = listOf(
            """data: {"type":"response.created","response":{"id":"resp_body_123456","status":"in_progress"}}""",
            """data: {"type":"response.completed","response":{"id":"resp_body_123456","status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}],"usage":{"input_tokens":8,"output_tokens":2,"total_tokens":10,"input_tokens_details":{"cached_tokens":5}}}}""",
        ).joinToString("\n\n") + "\n\n"

        server.enqueue(
            sseResponse(body)
                .addHeader("x-request-id", "req_header_123456")
                .addHeader("Server-Timing", "edge;dur=5, origin;dur=47"),
        )
        val headerTrace = RequestTrace()
        val events = collect(request(requestTrace = headerTrace))
        assertTrue(events.contains(ChatEvent.UsageUpdated(TokenUsage(8, 2, 10, null, cachedTokens = 5))))
        assertEquals("req_head", headerTrace.snapshot().responseIdPrefix)
        assertEquals(47L, headerTrace.snapshot().upstreamMs)

        server.enqueue(sseResponse(body))
        val bodyTrace = RequestTrace()
        collect(request(requestTrace = bodyTrace))
        assertEquals("resp_bod", bodyTrace.snapshot().responseIdPrefix)
    }

    @Test
    fun decoderIgnoresLifecycleAndMalformedFramesAndHandlesTerminalOnce() {
        val decoder = OpenAIResponsesStreamDecoder(listOf("sk-test-secret-123456"))
        assertEquals(ResponsesStreamStep.Ignore, decoder.handle("not json"))
        assertEquals(
            ResponsesStreamStep.Ignore,
            decoder.handle("""{"type":"response.output_text.done","text":"duplicate"}"""),
        )
        assertEquals(
            ResponsesStreamStep.Ignore,
            decoder.handle("""{"type":"response.content_part.done","part":{"type":"output_text","text":"duplicate"}}"""),
        )
        assertEquals(
            ResponsesStreamStep.Emit(listOf(ChatEvent.TextDelta("ok"))),
            decoder.handle("""{"type":"response.output_text.delta","delta":"ok"}"""),
        )
        assertEquals(
            ResponsesStreamStep.Emit(listOf(ChatEvent.TextDelta("fallback"))),
            decoder.handle("""{"delta":"fallback"}""", "response.output_text.delta"),
        )
        assertEquals(
            ResponsesStreamStep.Done(listOf(ChatEvent.Finish("stop"))),
            decoder.handle("""{"type":"response.completed","response":{"status":"completed"}}"""),
        )
        assertEquals(
            ResponsesStreamStep.Ignore,
            decoder.handle("""{"type":"response.output_text.delta","delta":"late"}"""),
        )
        assertEquals(emptyList<ChatEvent>(), decoder.eofEvents())
    }

    @Test
    fun decoderRefusalDoneEmitsSanitizedError() {
        val decoder = OpenAIResponsesStreamDecoder(emptyList())
        val step = decoder.handle("""{"type":"response.refusal.done","refusal":"no"}""")
        assertTrue(step is ResponsesStreamStep.Done)
        val error = (step as ResponsesStreamStep.Done).events.single() as ChatEvent.Error
        assertEquals(ChatErrorKind.UNKNOWN, error.kind)
        assertEquals("The model refused to answer the request", error.detail)
        assertFalse(error.retryable)
    }

    @Test
    fun thinkingLevelMapsToReasoningEffortAndAutoOmitsIt() {
        for ((level, effort) in listOf(
            ThinkingLevel.LOW to "low",
            ThinkingLevel.MEDIUM to "medium",
            ThinkingLevel.HIGH to "high",
            ThinkingLevel.POWER to "xhigh",
        )) {
            server.enqueue(sseResponse(minimalResponsesSse("ok")))
            collect(request(thinkingLevel = level))
            val body = Json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject
            assertEquals(effort, body["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)
        }
        server.enqueue(sseResponse(minimalResponsesSse("ok")))
        collect(request())
        val autoBody = Json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject
        assertFalse(autoBody.containsKey("reasoning"))
    }

    @Test
    fun payloadIncludesToolsToolChoiceAndToolHistoryItems() {
        val parameters = Json.parseToJsonElement(
            """{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}"""
        ).jsonObject
        val tool = ToolSpec(
            name = "get_weather",
            description = "Look up the weather",
            parameters = parameters,
        )
        server.enqueue(sseResponse(minimalResponsesSse("ok")))

        val events = collect(
            request(
                messages = listOf(
                    WireMessage("system", "be helpful"),
                    WireMessage("user", "weather in Paris?"),
                    WireMessage(
                        role = "assistant",
                        content = "Let me check.",
                        toolCalls = listOf(WireToolCall("call_1", "get_weather", """{"city":"Paris"}""")),
                    ),
                    WireMessage(
                        role = "tool",
                        content = """{"temp":20}""",
                        toolCallId = "call_1",
                        toolName = "get_weather",
                    ),
                    WireMessage("assistant", "It is 20C."),
                    WireMessage("user", "thanks"),
                ),
                tools = listOf(tool),
                requireToolCall = true,
            )
        )
        assertEquals(started(ChatEvent.TextDelta("ok"), ChatEvent.Finish("stop")), events)

        val payload = Json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject
        val tools = payload["tools"] as JsonArray
        assertEquals(1, tools.size)
        val toolJson = tools.single().jsonObject
        assertEquals("function", toolJson.jsonStringOrNull("type"))
        assertEquals("get_weather", toolJson.jsonStringOrNull("name"))
        assertEquals("Look up the weather", toolJson.jsonStringOrNull("description"))
        assertEquals(parameters, toolJson["parameters"])
        assertEquals("required", payload.jsonStringOrNull("tool_choice"))

        val input = payload["input"] as JsonArray
        assertEquals(6, input.size)

        val userMessage = input[0].jsonObject
        assertEquals("user", userMessage.jsonStringOrNull("role"))
        assertEquals("weather in Paris?", userMessage.jsonStringOrNull("content"))

        val functionCall = input[1].jsonObject
        assertEquals("function_call", functionCall.jsonStringOrNull("type"))
        assertEquals("call_1", functionCall.jsonStringOrNull("call_id"))
        assertEquals("get_weather", functionCall.jsonStringOrNull("name"))
        assertEquals("""{"city":"Paris"}""", functionCall.jsonStringOrNull("arguments"))

        val assistantText = input[2].jsonObject
        assertEquals("assistant", assistantText.jsonStringOrNull("role"))
        assertEquals("Let me check.", assistantText.jsonStringOrNull("content"))

        val toolOutput = input[3].jsonObject
        assertEquals("function_call_output", toolOutput.jsonStringOrNull("type"))
        assertEquals("call_1", toolOutput.jsonStringOrNull("call_id"))
        assertEquals("""{"temp":20}""", toolOutput.jsonStringOrNull("output"))

        assertEquals("assistant", input[4].jsonObject.jsonStringOrNull("role"))
        assertEquals("It is 20C.", input[4].jsonObject.jsonStringOrNull("content"))
        assertEquals("thanks", input[5].jsonObject.jsonStringOrNull("content"))
    }

    @Test
    fun toolsAreSentWithoutToolChoiceWhenNotRequired() {
        val tool = ToolSpec(
            name = "ping",
            description = "Ping",
            parameters = Json.parseToJsonElement("""{"type":"object"}""").jsonObject,
        )
        server.enqueue(sseResponse(minimalResponsesSse("ok")))
        collect(request(tools = listOf(tool)))

        val payload = Json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject
        assertEquals(1, (payload["tools"] as JsonArray).size)
        assertNull(payload["tool_choice"])
    }

    @Test
    fun streamedFunctionCallArgumentDeltasProduceOneToolCallThenFinish() {
        val body = listOf(
            """data: {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"get_weather","arguments":""}}""",
            """data: {"type":"response.function_call_arguments.delta","item_id":"fc_1","output_index":0,"delta":"{\"city\":"}""",
            """data: {"type":"response.function_call_arguments.delta","item_id":"fc_1","output_index":0,"delta":"\"Paris\"}"}""",
            """data: {"type":"response.function_call_arguments.done","item_id":"fc_1","name":"get_weather","arguments":"{\"city\":\"Paris\"}"}""",
            """data: {"type":"response.completed","response":{"id":"r1","status":"completed","usage":{"input_tokens":5,"output_tokens":3,"total_tokens":8}}}""",
        ).joinToString("\n\n") + "\n\n"
        server.enqueue(sseResponse(body))

        val events = collect(request())

        assertEquals(1, events.count { it is ChatEvent.ToolCall })
        assertEquals(
            started(
                ChatEvent.UsageUpdated(TokenUsage(5, 3, 8, null)),
                ChatEvent.ToolCall(
                    listOf(WireToolCall("call_1", "get_weather", """{"city":"Paris"}"""))
                ),
                ChatEvent.Finish("stop"),
            ),
            events,
        )
        assertTrue(events.none { it is ChatEvent.Error })
        takeRequest()
    }

    @Test
    fun decoderPrefersCompletedFunctionCallItemsOverAccumulatedDeltas() {
        val decoder = OpenAIResponsesStreamDecoder(emptyList())
        assertEquals(
            ResponsesStreamStep.Ignore,
            decoder.handle(
                """{"type":"response.output_item.added","item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"get_weather","arguments":""}}"""
            ),
        )
        assertEquals(
            ResponsesStreamStep.Ignore,
            decoder.handle(
                """{"type":"response.function_call_arguments.delta","item_id":"fc_1","delta":"{\"city\":\"partial\"}"}"""
            ),
        )
        val step = decoder.handle(
            """{"type":"response.completed","response":{"status":"completed","output":[{"type":"function_call","id":"fc_1","call_id":"call_1","name":"get_weather","arguments":"{\"city\":\"Rome\"}"}]}}"""
        )
        assertEquals(
            ResponsesStreamStep.Done(
                listOf(
                    ChatEvent.ToolCall(
                        listOf(WireToolCall("call_1", "get_weather", """{"city":"Rome"}"""))
                    ),
                    ChatEvent.Finish("stop"),
                )
            ),
            step,
        )
    }

    @Test
    fun decoderAcceptsDoneButEofAfterToolArgumentsDoneStillInterrupts() {
        val doneDecoder = OpenAIResponsesStreamDecoder(emptyList())
        doneDecoder.handle(
            """{"type":"response.output_item.added","item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"noop","arguments":""}}"""
        )
        doneDecoder.handle(
            """{"type":"response.function_call_arguments.delta","item_id":"fc_1","delta":"{}"}"""
        )
        assertEquals(
            ResponsesStreamStep.Done(
                listOf(
                    ChatEvent.ToolCall(listOf(WireToolCall("call_1", "noop", "{}"))),
                    ChatEvent.Finish(null),
                )
            ),
            doneDecoder.handle("[DONE]"),
        )
        assertEquals(ResponsesStreamStep.Ignore, doneDecoder.handle("[DONE]"))
        assertEquals(emptyList<ChatEvent>(), doneDecoder.eofEvents())

        val eofDecoder = OpenAIResponsesStreamDecoder(emptyList())
        eofDecoder.handle(
            """{"type":"response.function_call_arguments.delta","item_id":"call_2","delta":"{}"}"""
        )
        eofDecoder.handle(
            """{"type":"response.function_call_arguments.done","item_id":"call_2","name":"noop","arguments":"{}"}"""
        )
        assertEquals(
            listOf(ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true)),
            eofDecoder.eofEvents(),
        )
    }

    @Test
    fun eofDuringFunctionCallArgumentsDoesNotForwardAnyToolCall() {
        val body = listOf(
            """data: {"type":"response.output_text.delta","delta":"partial"}""",
            """data: {"type":"response.output_item.added","item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"search","arguments":""}}""",
            """data: {"type":"response.function_call_arguments.delta","item_id":"fc_1","delta":"{\"query\":"}""",
        ).joinToString("\n\n") + "\n\n"
        server.enqueue(sseResponse(body))
        assertEquals(
            started(ChatEvent.TextDelta("partial"), ChatEvent.Error(ChatErrorKind.NETWORK, detail = "The response stream ended before completion", retryable = true, interrupted = true)),
            collect(request()),
        )
        takeRequest()
    }

    @Test
    fun nonStreamingJsonFallbackParsesFunctionCallOutputItems() {
        server.enqueue(
            jsonResponse(
                """{"id":"resp_1","status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Checking"}]},{"type":"function_call","id":"fc_1","call_id":"call_1","name":"get_weather","arguments":"{\"city\":\"Paris\"}"}],"usage":{"input_tokens":1,"output_tokens":2,"total_tokens":3}}"""
            )
        )
        assertEquals(
            started(
                ChatEvent.TextDelta("Checking"),
                ChatEvent.UsageUpdated(TokenUsage(1, 2, 3, null)),
                ChatEvent.ToolCall(
                    listOf(WireToolCall("call_1", "get_weather", """{"city":"Paris"}"""))
                ),
                ChatEvent.Finish("stop"),
            ),
            collect(request()),
        )
        takeRequest()
    }
}
