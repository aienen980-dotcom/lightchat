package com.lightchat.app.ui.chat

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.SearchMode
import com.lightchat.app.model.SearchSettings
import com.lightchat.app.network.ChatEvent
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.DispatchPermit
import com.lightchat.app.network.ModelClientRouter
import com.lightchat.app.network.ToolSpec
import com.lightchat.app.network.WireMessage
import com.lightchat.app.network.WireToolCall
import com.lightchat.app.network.search.SearchClient
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Both model SSE and the independent search service are actual loopback HTTP. */
class SearchRoundAuthorizationTest {
    private lateinit var model: MockWebServer
    private lateinit var search: MockWebServer
    private lateinit var http: OkHttpClient
    private val spec = ToolSpec("web_search", "Search", Json.parseToJsonElement(
        """{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}"""
    ) as JsonObject)

    @Before fun setUp() {
        model = MockWebServer().also { it.start() }
        search = MockWebServer().also { it.start() }
        http = OkHttpClient()
    }

    @After fun tearDown() {
        http.dispatcher.cancelAll()
        model.shutdown()
        search.shutdown()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun request(protocol: ApiProtocol, advertised: Boolean, forced: Boolean = false) = ChatRequest(
        profile = ApiProfile(
            protocol = protocol,
            baseUrl = model.url(if (protocol == ApiProtocol.GEMINI_GENERATE_CONTENT) "/v1beta" else "/v1").toString(),
            apiKey = "fixture-only",
            hasApiKey = true,
            allowInsecureHttp = true,
            timeoutSeconds = 5,
        ),
        modelId = when(protocol) {
            ApiProtocol.ANTHROPIC_MESSAGES -> "claude-sonnet-4-5"
            ApiProtocol.GEMINI_GENERATE_CONTENT -> "gemini-2.0-flash"
            else -> "test-m1"
        },
        messages = listOf(WireMessage("user", "news about synthetic fixture")),
        tools = if (advertised) listOf(spec) else emptyList(),
        requireToolCall = forced,
        dispatchPermit = DispatchPermit(),
    )

    private fun frame(data: String) = "data: $data\n\n"
    private fun event(type: String, data: String) = "event: $type\ndata: $data\n\n"

    private fun toolBody(protocol: ApiProtocol, validTerminal: Boolean, truncate: Boolean = false): String =
        when (protocol) {
            ApiProtocol.OPENAI_CHAT_COMPLETIONS -> {
                val args = """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"web_search","arguments":"{\"query\":\"synthetic fixture\"}"}}]}}]}"""
                val reason = if(validTerminal) "tool_calls" else "length"
                frame(args) + if (truncate) "" else frame(
                    """{"choices":[{"index":0,"delta":{},"finish_reason":"$reason"}]}"""
                ) + frame("[DONE]")
            }
            ApiProtocol.OPENAI_RESPONSES -> {
                val item = """{"type":"function_call","id":"fc_1","call_id":"call_1","name":"web_search","arguments":"{\"query\":\"synthetic fixture\"}"}"""
                val added = frame("""{"type":"response.output_item.added","item":$item}""")
                if(truncate) added else {
                    val terminal = if (validTerminal) {
                        """{"type":"response.completed","response":{"status":"completed","output":[$item]}}"""
                    } else {
                        """{"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"output":[$item]}}"""
                    }
                    added + frame(terminal)
                }
            }
            ApiProtocol.ANTHROPIC_MESSAGES -> {
                val start = event("content_block_start",
                    """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_1","name":"web_search","input":{"query":"synthetic fixture"}}}""")
                val reason = if (validTerminal) "tool_use" else "max_tokens"
                if(truncate) start else start +
                    event("content_block_stop", """{"type":"content_block_stop","index":0}""") +
                    event("message_delta", """{"type":"message_delta","delta":{"stop_reason":"$reason"}}""") +
                    event("message_stop", """{"type":"message_stop"}""")
            }
            ApiProtocol.GEMINI_GENERATE_CONTENT -> {
                val part = """{"functionCall":{"id":"call_1","name":"web_search","args":{"query":"synthetic fixture"}}}"""
                if(truncate) frame("""{"candidates":[{"index":0,"content":{"parts":[$part]}}]}""")
                else {
                    val reason = if(validTerminal) "STOP" else "MAX_TOKENS"
                    frame("""{"candidates":[{"index":0,"content":{"parts":[$part]},"finishReason":"$reason"}]}""")
                }
            }
        }

    private fun plainBody(protocol: ApiProtocol): String = when(protocol) {
        ApiProtocol.OPENAI_CHAT_COMPLETIONS ->
            frame("""{"choices":[{"delta":{"content":"partial/answer"},"finish_reason":"stop"}]}""") + frame("[DONE]")
        ApiProtocol.OPENAI_RESPONSES ->
            frame("""{"type":"response.output_text.delta","delta":"partial/answer"}""") +
                frame("""{"type":"response.completed","response":{"status":"completed"}}""")
        ApiProtocol.ANTHROPIC_MESSAGES ->
            event("content_block_delta", """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"partial/answer"}}""") +
                event("message_delta", """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""") +
                event("message_stop", """{"type":"message_stop"}""")
        ApiProtocol.GEMINI_GENERATE_CONTENT ->
            frame("""{"candidates":[{"index":0,"content":{"parts":[{"text":"partial/answer"}]},"finishReason":"STOP"}]}""")
    }

    private suspend fun collect(request: ChatRequest, body: String): List<ChatEvent> {
        model.enqueue(MockResponse().setHeader("Content-Type","text/event-stream").setBody(body))
        val events = withTimeout(10_000) { ModelClientRouter(http).streamChat(request).toList() }
        assertEquals(1, model.requestCount)
        assertTrue(events.any { it == ChatEvent.RequestStarted })
        val wire = model.takeRequest(3, TimeUnit.SECONDS) ?: error("No model request")
        val obj = Json.parseToJsonElement(wire.body.readUtf8()) as JsonObject
        assertEquals(request.tools.isNotEmpty(), obj.containsKey("tools"))
        return events
    }

    private suspend fun execute(decision: SearchRoundDecision, permit: DispatchPermit?): Int {
        val approved = decision as? SearchRoundDecision.Approved ?: return 0
        val settings = SearchSettings(adapter=SearchAdapter.SEARXNG, endpoint=search.url("/search").toString(),
            allowInsecureHttp=true, timeoutSeconds=5)
        for (call in approved.calls) {
            search.enqueue(MockResponse().setHeader("Content-Type","application/json")
                .setBody("""{"results":[{"title":"Fixture","url":"https://example.com/fixture","content":"local result"}]}"""))
            val rows = withTimeout(10_000) { SearchClient(http).search(settings,null,call.query,permit) }
            assertEquals("Fixture",rows.single().title)
        }
        return approved.calls.size
    }

    private fun decide(request: ChatRequest, events: List<ChatEvent>, mode: SearchMode, rounds: Int = 0,
        attempted: Boolean = false, ownerAllowed: Boolean = true): SearchRoundDecision =
        SearchRoundAuthorization.decide(request,mode,events.filterIsInstance<ChatEvent.ToolCall>().flatMap { it.calls },
            events.filterIsInstance<ChatEvent.Finish>().lastOrNull(),
            events.filterIsInstance<ChatEvent.Error>().firstOrNull(),ownerAllowed,rounds,attempted)

    private fun unauthorized(protocol: ApiProtocol, mode: SearchMode = SearchMode.AUTO, advertised: Boolean = false,
        rounds: Int = 0, validTerminal: Boolean = true) = runBlocking {
        val request = request(protocol,advertised)
        val events = collect(request,toolBody(protocol,validTerminal))
        assertTrue("Fixture must deliver a real model tool event",events.any { it is ChatEvent.ToolCall })
        val outcome = decide(request,events,mode,rounds)
        // Execute the approved calls through the actual separate HTTP endpoint.
        execute(outcome,request.dispatchPermit)
        assertEquals("Unauthorized/invalid tool must never contact search",0,search.requestCount)
        assertTrue("Must not misreport successful completion",outcome is SearchRoundDecision.Rejected)
    }

    @Test fun chatCannotSearchWhenNotAdvertised() = unauthorized(ApiProtocol.OPENAI_CHAT_COMPLETIONS)
    @Test fun responsesCannotSearchWhenNotAdvertised() = unauthorized(ApiProtocol.OPENAI_RESPONSES)
    @Test fun anthropicCannotSearchWhenNotAdvertised() = unauthorized(ApiProtocol.ANTHROPIC_MESSAGES)
    @Test fun geminiCannotSearchWhenNotAdvertised() = unauthorized(ApiProtocol.GEMINI_GENERATE_CONTENT)
    @Test fun offCannotSearchEvenIfPreviouslyAdvertised() = unauthorized(ApiProtocol.OPENAI_CHAT_COMPLETIONS, SearchMode.OFF, true)
    @Test fun exhaustedRoundCannotExecuteOrPretendSuccess() = unauthorized(ApiProtocol.OPENAI_CHAT_COMPLETIONS, rounds=3)
    @Test fun chatLengthToolIsNotAuthorized() = unauthorized(ApiProtocol.OPENAI_CHAT_COMPLETIONS, advertised=true,validTerminal=false)
    @Test fun responsesIncompleteToolIsNotAuthorized() = unauthorized(ApiProtocol.OPENAI_RESPONSES, advertised=true,validTerminal=false)
    @Test fun anthropicMaxTokensToolIsNotAuthorized() = unauthorized(ApiProtocol.ANTHROPIC_MESSAGES, advertised=true,validTerminal=false)
    @Test fun geminiMaxTokensToolIsNotAuthorized() = unauthorized(ApiProtocol.GEMINI_GENERATE_CONTENT, advertised=true,validTerminal=false)

    private fun authorized(protocol: ApiProtocol) = runBlocking {
        val request = request(protocol,true,true)
        val events = collect(request,toolBody(protocol,true))
        assertTrue(events.any { it is ChatEvent.Finish })
        val outcome = decide(request,events,SearchMode.ON)
        assertEquals(1,execute(outcome,request.dispatchPermit))
        assertEquals(1,search.requestCount)
    }
    @Test fun normalChatToolUsesActualSearch() = authorized(ApiProtocol.OPENAI_CHAT_COMPLETIONS)
    @Test fun normalResponsesToolUsesActualSearch() = authorized(ApiProtocol.OPENAI_RESPONSES)
    @Test fun normalAnthropicToolUsesActualSearch() = authorized(ApiProtocol.ANTHROPIC_MESSAGES)
    @Test fun normalGeminiToolUsesActualSearch() = authorized(ApiProtocol.GEMINI_GENERATE_CONTENT)

    @Test fun forcedSearchCannotPretendPureTextWasSearched() = runBlocking {
        val request = request(ApiProtocol.OPENAI_CHAT_COMPLETIONS,true,true)
        val events = collect(request,plainBody(request.profile.protocol))
        assertTrue(events.any { it is ChatEvent.TextDelta && it.text=="partial/answer" })
        assertTrue(decide(request,events,SearchMode.ON) is SearchRoundDecision.Rejected)
        assertEquals(0,search.requestCount)
    }

    @Test fun forcedAfterAnActualSearchMayAnswerNormally() = runBlocking {
        val request = request(ApiProtocol.OPENAI_CHAT_COMPLETIONS,false)
        val events = collect(request,plainBody(request.profile.protocol))
        assertEquals(SearchRoundDecision.Complete,decide(request,events,SearchMode.ON,rounds=1,attempted=true))
        assertEquals(0,search.requestCount)
    }

    @Test fun plainAutoMayAnswerWithoutSearching() = runBlocking {
        val request = request(ApiProtocol.OPENAI_CHAT_COMPLETIONS,false)
        val events = collect(request,plainBody(request.profile.protocol))
        assertEquals(SearchRoundDecision.Complete,decide(request,events,SearchMode.AUTO))
        assertEquals(0,search.requestCount)
    }

    @Test fun abruptToolEofNeverSearches() = runBlocking {
        val request = request(ApiProtocol.OPENAI_CHAT_COMPLETIONS,true)
        val events = collect(request,toolBody(request.profile.protocol,true,truncate=true))
        assertTrue(events.any { it is ChatEvent.Error })
        assertTrue(decide(request,events,SearchMode.AUTO) is SearchRoundDecision.Rejected)
        assertEquals(0,search.requestCount)
    }

    @Test fun lateOwnerDenialNeverSearches() = runBlocking {
        val request = request(ApiProtocol.OPENAI_CHAT_COMPLETIONS,true)
        val events = collect(request,toolBody(request.profile.protocol,true))
        request.dispatchPermit?.revoke()
        assertTrue(decide(request,events,SearchMode.AUTO,ownerAllowed=false) is SearchRoundDecision.Rejected)
        assertEquals(0,search.requestCount)
    }

    private fun invalidArgsOrCalls(calls: List<WireToolCall>) = runBlocking {
        val request = request(ApiProtocol.OPENAI_CHAT_COMPLETIONS,true)
        val result = SearchRoundAuthorization.decide(request,SearchMode.AUTO,calls,ChatEvent.Finish("tool_calls"),
            null,true,0,false)
        execute(result,request.dispatchPermit)
        assertEquals(0,search.requestCount)
        assertTrue(result is SearchRoundDecision.Rejected)
    }
    private fun call(id: String = "call_1", args: String = """{"query":"fixture"}""", name: String = "web_search") =
        WireToolCall(id,name,args)

    @Test fun duplicateToolIdsAreNotTwoSearches() = invalidArgsOrCalls(listOf(call(),call()))
    @Test fun tooManyCallsAreNotPartiallyDispatched() = invalidArgsOrCalls((0..3).map { call("call_$it") })
    @Test fun numericQueryIsNotAString() = invalidArgsOrCalls(listOf(call(args="""{"query":123}""")))
    @Test fun malformedQueryCannotExecuteOtherCallsInBatch() = invalidArgsOrCalls(listOf(call(),call("call_2","{")))
    @Test fun wrongToolNameCannotExecuteOtherCallsInBatch() = invalidArgsOrCalls(listOf(call(),call("call_2",name="unknown")))
}
