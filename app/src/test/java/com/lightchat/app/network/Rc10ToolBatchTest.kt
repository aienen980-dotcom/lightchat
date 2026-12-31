package com.lightchat.app.network

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.ui.chat.TurnToolRouter
import java.util.concurrent.TimeUnit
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

/** Real client decoders over loopback. No memory tools are offered: web search
 * must not rely on the stricter checks of an unrelated local tool. */
class Rc10ToolBatchTest {
    private val server = MockWebServer()
    private val http = OkHttpClient()

    @Before fun start() = server.start()

    @After fun stop() {
        http.dispatcher.cancelAll()
        server.shutdown()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun dispatch(protocol: ApiProtocol, body: String, json: Boolean = false) = runBlocking {
        val gemini = protocol == ApiProtocol.GEMINI_GENERATE_CONTENT
        val request = ChatRequest(
            profile = ApiProfile(protocol = protocol, allowInsecureHttp = true, timeoutSeconds = 5,
                baseUrl = server.url(if (gemini) "/v1beta" else "/v1").toString(),
                apiKey = "fixture-only", hasApiKey = true),
            modelId = if (gemini) "gemini-2.0-flash" else "fixture",
            messages = listOf(WireMessage("user", "Search Python and Linux")),
            tools = listOf(TurnToolRouter.web), dispatchPermit = DispatchPermit(),
        )
        server.enqueue(MockResponse().setHeader("Content-Type",
            if (json) "application/json" else "text/event-stream").setBody(body))
        val events = withTimeout(10_000) { ModelClientRouter(http).streamChat(request).toList() }
        assertTrue(events.contains(ChatEvent.RequestStarted))
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        events
    }

    private fun reject(events: List<ChatEvent>) {
        assertFalse("Part of a malformed batch escaped", events.any { it is ChatEvent.ToolCall })
        assertEquals(ChatErrorKind.INVALID_REQUEST, events.filterIsInstance<ChatEvent.Error>().single().kind)
    }

    private fun frame(text: String) = "data: $text\n\n"
    private val valid = """{"index":0,"id":"one","function":{"name":"web_search","arguments":"{\"query\":\"Python\"}"}}"""
    private fun delta(calls: String) = frame("""{"choices":[{"delta":{"tool_calls":[$calls]}}]}""")
    private val done = frame("""{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""") + frame("[DONE]")

    @Test fun openAiStreamRejectsUnfinishedSiblingAtFinish() {
        val unfinished = """{"index":1,"id":"two","function":{"arguments":"{\"query\":\"Linux\"}"}}"""
        reject(dispatch(ApiProtocol.OPENAI_CHAT_COMPLETIONS, delta("$valid,$unfinished") + done))
    }

    @Test fun openAiFallbackNeverSkipsMalformedSibling() {
        val body = """{"choices":[{"message":{"tool_calls":[$valid,{"id":"two"}]},"finish_reason":"tool_calls"}]}"""
        reject(dispatch(ApiProtocol.OPENAI_CHAT_COMPLETIONS, body, json = true))
    }

    @Test fun openAiResponsesFallbackNeverSkipsEmptyFunctionCall() {
        val body = """{"status":"completed","output":[{"type":"function_call","call_id":"one","name":"web_search","arguments":"{\"query\":\"Python\"}"},{"type":"function_call"}]}"""
        reject(dispatch(ApiProtocol.OPENAI_RESPONSES, body, json = true))
    }

    @Test fun openAiStreamAcceptsLateNameAndSplitArguments() {
        val start = """{"index":1,"id":"two","function":{"arguments":"{\"query\":\"Lin"}}"""
        val end = """{"index":1,"function":{"name":"web_search","arguments":"ux\"}"}}"""
        val events = dispatch(ApiProtocol.OPENAI_CHAT_COMPLETIONS, delta("$valid,$start") + delta(end) + done)
        assertFalse(events.any { it is ChatEvent.Error })
        assertEquals(listOf(WireToolCall("one", "web_search", """{"query":"Python"}"""),
            WireToolCall("two", "web_search", """{"query":"Linux"}""")),
            events.filterIsInstance<ChatEvent.ToolCall>().single().calls)
    }

    private fun gemini(parts: String) = frame(
        """{"candidates":[{"index":0,"content":{"parts":[$parts]},"finishReason":"STOP"}]}""")

    @Test fun geminiRejectsDuplicateDecodedQueryInWebOnlyMode() {
        val parts = """{"functionCall":{"name":"web_search","args":{"query":"Python","qu\u0065ry":"Linux"}}}"""
        reject(dispatch(ApiProtocol.GEMINI_GENERATE_CONTENT, gemini(parts)))
    }

    @Test fun geminiDoesNotDiscardUnnamedCallInParallelBatch() {
        val parts = """{"functionCall":{"name":"web_search","args":{"query":"Python"}}},{"functionCall":{"args":{"query":"Linux"}}}"""
        reject(dispatch(ApiProtocol.GEMINI_GENERATE_CONTENT, gemini(parts)))
    }

    @Test fun geminiStillAcceptsValidSearchWithoutProviderId() {
        val parts = """{"functionCall":{"name":"web_search","args":{"query":"Python"}}}"""
        val events = dispatch(ApiProtocol.GEMINI_GENERATE_CONTENT, gemini(parts))
        assertFalse(events.any { it is ChatEvent.Error })
        val call = events.filterIsInstance<ChatEvent.ToolCall>().single().calls.single()
        assertEquals("web_search", call.name)
        assertTrue(call.id.isNotBlank())
        assertNull(call.providerCallId)
    }

    private val use = """{"type":"tool_use","id":"one","name":"web_search","input":{"query":"Python"}}"""
    private val duplicate = """{"type":"tool_use","id":"two","name":"web_search","input":{"query":"Python","query":"Linux"}}"""
    private val unnamed = """{"type":"tool_use","id":"two","input":{"query":"Linux"}}"""
    private fun anthropic(second: String): String {
        val blocks = listOf(use, second).mapIndexed { i, item ->
            frame("""{"type":"content_block_start","index":$i,"content_block":$item}""") +
                frame("""{"type":"content_block_stop","index":$i}""")
        }
        return blocks.joinToString("") +
            frame("""{"type":"message_delta","delta":{"stop_reason":"tool_use"}}""") +
            frame("""{"type":"message_stop"}""")
    }

    @Test fun anthropicRejectsDuplicateInputInWebOnlyMode() {
        reject(dispatch(ApiProtocol.ANTHROPIC_MESSAGES, anthropic(duplicate)))
    }

    @Test fun anthropicStreamNeverDropsUnnamedSibling() {
        reject(dispatch(ApiProtocol.ANTHROPIC_MESSAGES, anthropic(unnamed)))
    }

    @Test fun anthropicJsonFallbackRejectsBadWebSibling() {
        for (item in listOf(duplicate, unnamed)) {
            val body = """{"type":"message","role":"assistant","content":[$use,$item],"stop_reason":"tool_use"}"""
            reject(dispatch(ApiProtocol.ANTHROPIC_MESSAGES, body, json = true))
        }
    }
}
