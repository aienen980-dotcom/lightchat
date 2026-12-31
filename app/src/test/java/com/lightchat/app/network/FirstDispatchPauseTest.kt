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
class FirstDispatchPauseTest {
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
            messages = listOf(WireMessage("user", "ordinary-queued-sentinel")),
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


    private fun pausedColdFlow(protocol: ApiProtocol) = runBlocking {
        server.enqueue(complete(protocol))
        // A second finite response prevents a broken old implementation hanging
        // if it reaches both collects instead of the intended typed denial.
        server.enqueue(complete(protocol))
        val permit = DispatchPermit()
        val cold = ModelClientRouter(http).streamChat(request(protocol, permit))
        permit.setForegroundBeforeFirstDispatch(false)
        val paused = withTimeout(10_000) { cold.toList() }
        assertEquals("pause must not have admitted even one request", 0, server.requestCount)
        assertEquals(listOf(ChatEvent.DispatchPaused), paused)
        permit.setForegroundBeforeFirstDispatch(true)
        val completed = withTimeout(10_000) { cold.toList() }
        assertEquals(1, server.requestCount)
        assertEquals(1, completed.count { it == ChatEvent.RequestStarted })
        assertTrue(completed.any { it is ChatEvent.Finish })
        assertFalse(completed.any { it is ChatEvent.Error || it == ChatEvent.DispatchPaused })
    }

    @Test fun openAiChatPausedFirstFlowResumesOnlyOnceActuallySent() = pausedColdFlow(ApiProtocol.OPENAI_CHAT_COMPLETIONS)
    @Test fun responsesPausedFirstFlowResumesOnlyOnceActuallySent() = pausedColdFlow(ApiProtocol.OPENAI_RESPONSES)
    @Test fun anthropicPausedFirstFlowResumesOnlyOnceActuallySent() = pausedColdFlow(ApiProtocol.ANTHROPIC_MESSAGES)
    @Test fun geminiPausedFirstFlowResumesOnlyOnceActuallySent() = pausedColdFlow(ApiProtocol.GEMINI_GENERATE_CONTENT)

    @Test fun backgroundAfterActualFirstDispatchDoesNotPauseActiveOrdinaryFollowup() = runBlocking {
        val protocol = ApiProtocol.OPENAI_CHAT_COMPLETIONS
        val permit = DispatchPermit()
        val router = ModelClientRouter(http)
        server.enqueue(complete(protocol))
        server.enqueue(complete(protocol))
        val first = withTimeout(10_000) { router.streamChat(request(protocol,permit)).toList() }
        assertTrue(first.any { it is ChatEvent.Finish })
        permit.setForegroundBeforeFirstDispatch(false)
        val followup = withTimeout(10_000) { router.streamChat(request(protocol,permit)).toList() }
        assertEquals(2,server.requestCount)
        assertEquals(1,followup.count { it == ChatEvent.RequestStarted })
        assertTrue(followup.any { it is ChatEvent.Finish })
        assertFalse(followup.contains(ChatEvent.DispatchPaused))
    }

    @Test fun backgroundAfterFirstAdmitDoesNotSuppressExistingOpenAiCompatibilityRetry() = runBlocking {
        val protocol = ApiProtocol.OPENAI_CHAT_COMPLETIONS
        server.enqueue(rejectsOptions())
        server.enqueue(complete(protocol))
        val permit = DispatchPermit()
        val routed = http.newBuilder().addInterceptor { chain ->
            chain.proceed(chain.request()).also { response ->
                if (response.code == 400) permit.setForegroundBeforeFirstDispatch(false)
            }
        }.build()
        val events = withTimeout(10_000) { ModelClientRouter(routed).streamChat(request(protocol,permit)).toList() }
        assertEquals(2,server.requestCount)
        assertEquals(1,events.count { it == ChatEvent.RequestStarted })
        assertTrue(events.any { it is ChatEvent.Finish })
        assertFalse(events.contains(ChatEvent.DispatchPaused))
    }

    @Test fun pausedThenRevokedOwnerCannotResume() = runBlocking {
        val protocol=ApiProtocol.OPENAI_CHAT_COMPLETIONS
        server.enqueue(complete(protocol))
        val permit=DispatchPermit()
        permit.setForegroundBeforeFirstDispatch(false)
        permit.revoke()
        permit.setForegroundBeforeFirstDispatch(true)
        val events=withTimeout(10_000) { ModelClientRouter(http).streamChat(request(protocol,permit)).toList() }
        assertEquals(0,server.requestCount)
        assertTrue(events.isEmpty())
    }

    private fun settings() = SearchSettings(
        adapter = SearchAdapter.SEARXNG,
        endpoint = server.url("/search").toString(),
        endpointValid = true,
        hasApiKey = false,
        allowInsecureHttp = true,
        timeoutSeconds = 5,
    )


    @Test fun searchPausedFirstAdmissionIsTypedAndDoesNotEnqueueUntilResumed() = runBlocking {
        server.enqueue(MockResponse().setHeader("Content-Type","application/json")
            .setBody("""{"results":[{"title":"R","url":"https://example.com/r","content":"c"}]}"""))
        server.enqueue(MockResponse().setHeader("Content-Type","application/json")
            .setBody("""{"results":[{"title":"R","url":"https://example.com/r","content":"c"}]}"""))
        val permit=DispatchPermit()
        permit.setForegroundBeforeFirstDispatch(false)
        val result=runCatching {
            withTimeout(10_000) { SearchClient(http).search(settings(),null,"queued",permit) }
        }
        assertEquals(0,server.requestCount)
        assertTrue(result.exceptionOrNull() is DispatchPausedException)
        permit.setForegroundBeforeFirstDispatch(true)
        val rows=withTimeout(10_000) { SearchClient(http).search(settings(),null,"queued",permit) }
        assertEquals("R",rows.single().title)
        assertEquals(1,server.requestCount)
    }

    @Test fun realAuthAndRateLimitAfterAdmissionRemainErrorsNotSafePause() = runBlocking {
        val protocol=ApiProtocol.OPENAI_CHAT_COMPLETIONS
        for ((status,kind) in listOf(401 to ChatErrorKind.AUTH,429 to ChatErrorKind.RATE_LIMIT)) {
            server.enqueue(MockResponse().setResponseCode(status).setHeader("Content-Type","application/json")
                .setBody("""{"error":{"message":"server rejected"}}"""))
            val permit=DispatchPermit()
            val routed=http.newBuilder().addInterceptor { chain ->
                chain.proceed(chain.request()).also { permit.setForegroundBeforeFirstDispatch(false) }
            }.build()
            val events=withTimeout(10_000) { ModelClientRouter(routed).streamChat(request(protocol,permit)).toList() }
            assertEquals(kind,events.filterIsInstance<ChatEvent.Error>().single().kind)
            assertFalse(events.contains(ChatEvent.DispatchPaused))
            assertEquals(1,events.count { it==ChatEvent.RequestStarted })
        }
        assertEquals(2,server.requestCount)
    }
}
