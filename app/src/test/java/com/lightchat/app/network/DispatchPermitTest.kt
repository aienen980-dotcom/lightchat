package com.lightchat.app.network

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.SearchSettings
import com.lightchat.app.network.search.SearchClient
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** All requests go through actual ModelClientRouter/providers and local MockWebServer. */
class DispatchPermitTest {
    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
        http = OkHttpClient()
    }

    @After fun tearDown() {
        http.dispatcher.cancelAll()
        server.shutdown()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun request(protocol: ApiProtocol, permit: DispatchPermit?): ChatRequest {
        val model = when (protocol) {
            ApiProtocol.OPENAI_CHAT_COMPLETIONS, ApiProtocol.OPENAI_RESPONSES -> "test-m1"
            ApiProtocol.ANTHROPIC_MESSAGES -> "claude-sonnet-4-5"
            ApiProtocol.GEMINI_GENERATE_CONTENT -> "gemini-2.0-flash"
        }
        return ChatRequest(
            profile = ApiProfile(
                protocol = protocol,
                baseUrl = server.url(if (protocol == ApiProtocol.GEMINI_GENERATE_CONTENT) "/v1beta" else "/v1").toString(),
                apiKey = "fixture-only",
                hasApiKey = true,
                allowInsecureHttp = true,
                timeoutSeconds = 5,
            ),
            modelId = model,
            messages = listOf(WireMessage("user", "temporary-sentinel")),
            dispatchPermit = permit,
        )
    }

    private fun complete(protocol: ApiProtocol): MockResponse {
        val body = when (protocol) {
            ApiProtocol.OPENAI_CHAT_COMPLETIONS ->
                "data: " + """{"choices":[{"delta":{"content":"reply"}}]}""" + "\n\ndata: [DONE]\n\n"
            ApiProtocol.OPENAI_RESPONSES ->
                "data: " + """{"type":"response.completed","response":{"status":"completed"}}""" + "\n\n"
            ApiProtocol.ANTHROPIC_MESSAGES ->
                "event: message_stop\ndata: " + """{"type":"message_stop"}""" + "\n\n"
            ApiProtocol.GEMINI_GENERATE_CONTENT ->
                "data: " + """{"candidates":[{"index":0,"content":{"parts":[{"text":"reply"}]},"finishReason":"STOP"}]}""" + "\n\n"
        }
        return MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)
    }

    private fun rejectsOptions(): MockResponse = MockResponse().setResponseCode(400)
        .setHeader("Content-Type", "application/json")
        .setBody("""{"error":{"message":"Unknown parameter: stream_options.include_usage"}}""")

    private fun revokedColdFlow(protocol: ApiProtocol) = runBlocking {
        // Give the old, broken client a finite valid response: no false RED by
        // timing out waiting for an unqueued server response.
        server.enqueue(complete(protocol))
        val permit = DispatchPermit()
        val cold = ModelClientRouter(http).streamChat(request(protocol, permit))
        permit.revoke()
        val events = withTimeout(10_000) { cold.toList() }
        assertEquals("revoked cold flow must not contact the server", 0, server.requestCount)
        assertFalse("no RequestStarted for an unsent request", events.contains(ChatEvent.RequestStarted))
    }

    @Test fun revokedColdOpenAiChatDoesNotEnqueue() = revokedColdFlow(ApiProtocol.OPENAI_CHAT_COMPLETIONS)
    @Test fun revokedColdResponsesDoesNotEnqueue() = revokedColdFlow(ApiProtocol.OPENAI_RESPONSES)
    @Test fun revokedColdAnthropicDoesNotEnqueue() = revokedColdFlow(ApiProtocol.ANTHROPIC_MESSAGES)
    @Test fun revokedColdGeminiDoesNotEnqueue() = revokedColdFlow(ApiProtocol.GEMINI_GENERATE_CONTENT)

    @Test fun openAiCompatibilityRetryCannotEnqueueAfterRevocation() = runBlocking {
        val protocol = ApiProtocol.OPENAI_CHAT_COMPLETIONS
        server.enqueue(rejectsOptions())
        server.enqueue(complete(protocol))
        val permit = DispatchPermit()
        // Deterministic boundary: revoke synchronously when the actual first
        // HTTP response returns, before SSE onFailure dispatches its retry.
        val routedClient = http.newBuilder().addInterceptor { chain ->
            chain.proceed(chain.request()).also { response ->
                if (response.code == 400) permit.revoke()
            }
        }.build()
        val events = withTimeout(10_000) {
            ModelClientRouter(routedClient).streamChat(request(protocol, permit)).toList()
        }
        assertTrue(permit.revoked)
        assertEquals("only the legitimately dispatched first HTTP request is allowed", 1, server.requestCount)
        assertEquals(1, events.count { it == ChatEvent.RequestStarted })
        assertFalse(events.any { it is ChatEvent.TextDelta })
    }

    private fun settings() = SearchSettings(
        adapter = SearchAdapter.SEARXNG,
        endpoint = server.url("/search").toString(),
        endpointValid = true,
        hasApiKey = false,
        allowInsecureHttp = true,
        timeoutSeconds = 5,
    )

    @Test fun revokedSearchDoesNotEnqueueOrMasqueradeAsCompletedEmptyResults() = runBlocking {
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{"results":[{"title":"R","url":"https://example.com/r","content":"c"}]}"""))
        val permit = DispatchPermit().apply { revoke() }
        val result = runCatching {
            withTimeout(10_000) { SearchClient(http).search(settings(), null, "temporary-sentinel", permit) }
        }
        assertEquals(0, server.requestCount)
        val error = result.exceptionOrNull()
        assertTrue("revoked search must terminate as cancellation, not timeout or fake empty success",
            error is CancellationException && error !is TimeoutCancellationException)
    }

    @Test fun activePermitsAndOrdinaryNullPermitsKeepAllFourRealProtocolsWorking() = runBlocking {
        val router = ModelClientRouter(http)
        for (protocol in ApiProtocol.entries) {
            for (permit in listOf(null, DispatchPermit())) {
                server.enqueue(complete(protocol))
                val events = withTimeout(10_000) { router.streamChat(request(protocol, permit)).toList() }
                assertEquals(1, events.count { it == ChatEvent.RequestStarted })
                assertTrue("valid terminal for $protocol", events.any { it is ChatEvent.Finish })
                assertFalse(events.any { it is ChatEvent.Error })
            }
        }
        assertEquals(8, server.requestCount)
    }

    @Test fun activePermitPreservesOpenAiCompatibilityRetryAndSearch() = runBlocking {
        val protocol = ApiProtocol.OPENAI_CHAT_COMPLETIONS
        val permit = DispatchPermit()
        server.enqueue(rejectsOptions())
        server.enqueue(complete(protocol))
        val events = withTimeout(10_000) {
            ModelClientRouter(http).streamChat(request(protocol, permit)).toList()
        }
        assertEquals(1, events.count { it == ChatEvent.RequestStarted })
        assertTrue(events.any { it is ChatEvent.Finish })
        assertEquals(2, server.requestCount)
        val initial = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        val retried = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertTrue(initial.body.readUtf8().contains("stream_options"))
        assertFalse(retried.body.readUtf8().contains("stream_options"))
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{"results":[{"title":"R","url":"https://example.com/r","content":"c"}]}"""))
        val search = withTimeout(10_000) { SearchClient(http).search(settings(), null, "test", permit) }
        assertEquals("R", search.single().title)
        assertEquals(3, server.requestCount)
    }
}
