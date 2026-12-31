package com.lightchat.app.ui.chat

import com.lightchat.app.domain.ContextBudget
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.SearchSettings
import com.lightchat.app.network.ChatEvent
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.DispatchPermit
import com.lightchat.app.network.ModelClientRouter
import com.lightchat.app.network.WireMessage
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

/** Actual scoped production request and four real wire builders, no provider outside localhost. */
class SessionRequestScopeTest {
    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient
    private val fixedHeaders = linkedMapOf(
        "X-Session-Id" to "ordinary-fixed-session",
        "x-OPENCODE-session" to "ordinary-fixed-opencode",
        "X-User-Custom" to "preserve-me",
    )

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

    private class Owner {
        val session = TemporaryChatSession()
        val target = session.open("temp-exclusive-uuid", 1L)
        val user = MessageNode("u", target.id, null, Role.USER, content = "current-temp-question")
        val assistant = MessageNode("a", target.id, "u", Role.ASSISTANT, status = MessageStatus.STREAMING)
        init {
            check(session.append(target, user))
            check(session.append(target, assistant))
        }
        val run: RunIdentity = requireNotNull(session.beginRun(target, assistant.id))
        val permit: DispatchPermit = requireNotNull(session.dispatchPermit(run))
    }

    private fun request(protocol: ApiProtocol, messages: List<WireMessage> = listOf(WireMessage("user", "current-temp-question"))): ChatRequest {
        val model = when (protocol) {
            ApiProtocol.OPENAI_CHAT_COMPLETIONS, ApiProtocol.OPENAI_RESPONSES -> "m"
            ApiProtocol.ANTHROPIC_MESSAGES -> "claude-sonnet-4-5"
            ApiProtocol.GEMINI_GENERATE_CONTENT -> "gemini-2.0-flash"
        }
        return ChatRequest(
            profile = ApiProfile(
                protocol = protocol,
                baseUrl = server.url(if (protocol == ApiProtocol.GEMINI_GENERATE_CONTENT)
                    "/inference/go/v1beta" else "/inference/go/v1").toString(),
                apiKey = "fixture-only",
                hasApiKey = true,
                allowInsecureHttp = true,
                timeoutSeconds = 5,
                customHeaders = fixedHeaders,
            ),
            modelId = model,
            messages = messages,
            conversationId = "ordinary-id",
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

    private fun tempWire(protocol: ApiProtocol) = runBlocking {
        val owner = Owner()
        val path = requireNotNull(owner.session.read(owner.target)).path
        val context = ContextBudget.buildContext(path, maxInputTokens = 5000)
        val original = request(protocol, context.messages)
        val scoped = scopedChatRequest(original, owner.target, owner.permit)
        server.enqueue(complete(protocol))
        val events = withTimeout(10_000) { ModelClientRouter(http).streamChat(scoped).toList() }
        assertTrue("actual $protocol completed", events.any { it is ChatEvent.Finish })
        val recorded = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals(owner.target.id, recorded.getHeader("x-session-id"))
        assertEquals(owner.target.id, recorded.getHeader("x-opencode-session"))
        assertEquals("preserve-me", recorded.getHeader("X-User-Custom"))
        // Authentication formatting remains the provider's own implementation.
        val auth = when (protocol) {
            ApiProtocol.OPENAI_CHAT_COMPLETIONS, ApiProtocol.OPENAI_RESPONSES -> recorded.getHeader("Authorization")
            ApiProtocol.ANTHROPIC_MESSAGES -> recorded.getHeader("x-api-key")
            ApiProtocol.GEMINI_GENERATE_CONTENT -> recorded.getHeader("x-goog-api-key")
        }
        assertTrue(auth?.contains("fixture-only") == true)
        val body = recorded.body.readUtf8()
        assertTrue(body.contains("current-temp-question"))
        assertFalse(body.contains("ordinary-fixed-session"))
        assertFalse(body.contains("ordinary-fixed-opencode"))
        assertEquals(fixedHeaders, original.profile.customHeaders)
    }

    @Test fun temporaryOpenAiChatUsesIsolatedProviderSession() = tempWire(ApiProtocol.OPENAI_CHAT_COMPLETIONS)
    @Test fun temporaryResponsesUsesIsolatedProviderSession() = tempWire(ApiProtocol.OPENAI_RESPONSES)
    @Test fun temporaryAnthropicUsesIsolatedProviderSession() = tempWire(ApiProtocol.ANTHROPIC_MESSAGES)
    @Test fun temporaryGeminiUsesIsolatedProviderSession() = tempWire(ApiProtocol.GEMINI_GENERATE_CONTENT)

    @Test fun ordinaryWirePreservesExplicitSessionOverridesAndCustomHeaders() = runBlocking {
        val protocol = ApiProtocol.OPENAI_CHAT_COMPLETIONS
        val original = request(protocol)
        server.enqueue(complete(protocol))
        val events = withTimeout(10_000) {
            ModelClientRouter(http).streamChat(scopedChatRequest(original, ChatTarget.Persisted("ordinary-id"), null)).toList()
        }
        assertTrue(events.any { it is ChatEvent.Finish })
        val seen = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("ordinary-fixed-session", seen.getHeader("x-session-id"))
        assertEquals("ordinary-fixed-opencode", seen.getHeader("x-opencode-session"))
        assertEquals("preserve-me", seen.getHeader("x-user-custom"))
    }

    @Test fun coldModelFlowPreparedBeforeTempCloseCannotEnqueueAfterClose() = runBlocking {
        val owner = Owner()
        val protocol = ApiProtocol.OPENAI_CHAT_COMPLETIONS
        server.enqueue(complete(protocol))
        val scoped = scopedChatRequest(request(protocol), owner.target, owner.permit)
        val cold = ModelClientRouter(http).streamChat(scoped)
        assertTrue(owner.session.close(owner.target))
        val events = withTimeout(10_000) { cold.toList() }
        assertEquals(0, server.requestCount)
        assertFalse(events.contains(ChatEvent.RequestStarted))
        assertTrue(owner.permit.revoked)
        assertNull(owner.session.read(owner.target))
    }

    @Test fun backgroundRevokesAlreadyCapturedPermitAndForegroundDoesNotReviveSearch() = runBlocking {
        val owner = Owner()
        val settings = SearchSettings(
            adapter = SearchAdapter.SEARXNG, endpoint = server.url("/search").toString(),
            endpointValid = true, allowInsecureHttp = true, timeoutSeconds = 5,
        )
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"results":[]}"""))
        assertEquals(owner.run, owner.session.setForeground(owner.target, false))
        owner.session.setForeground(owner.target, true)
        val result = runCatching { withTimeout(10_000) { SearchClient(http).search(settings, null, "temp", owner.permit) } }
        assertEquals(0, server.requestCount)
        val error = result.exceptionOrNull()
        assertTrue(error is CancellationException && error !is TimeoutCancellationException)
    }

    @Test fun stopAndFinishRevokeOnlyOldRunPermitWhileNewRunOwnsNewOne() {
        val owner = Owner()
        assertTrue(owner.session.stop(owner.run))
        assertTrue(owner.permit.revoked)
        val cancelled = owner.assistant.copy(content = "partial", status = MessageStatus.CANCELLED)
        assertTrue(owner.session.finish(owner.run, cancelled))
        assertEquals(cancelled, owner.session.read(owner.target)?.path?.last())
        val second = owner.assistant.copy(id = "b")
        assertTrue(owner.session.append(owner.target, second))
        val next = requireNotNull(owner.session.beginRun(owner.target, second.id))
        val permit = requireNotNull(owner.session.dispatchPermit(next))
        assertFalse(permit.revoked)
        assertFalse(owner.session.release(owner.run))
        assertFalse(permit.revoked)
        assertTrue(owner.session.finish(next, second.copy(status = MessageStatus.COMPLETED)))
        assertTrue(permit.revoked)
    }

    @Test fun replacingTemporaryOwnerRevokesCapturedPermitEvenForReusedTextualId() {
        val owner = Owner()
        val next = owner.session.open(owner.target.id, 100L)
        assertNotEquals(owner.target, next)
        assertTrue(owner.permit.revoked)
        assertNull(owner.session.dispatchPermit(owner.run))
        assertTrue(requireNotNull(owner.session.read(next)).messages.isEmpty())
    }
}
