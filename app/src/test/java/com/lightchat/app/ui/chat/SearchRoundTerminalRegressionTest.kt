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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** An actual partial terminal may look like stop after normalization; never authorize it. */
class SearchRoundTerminalRegressionTest {
    private lateinit var model: MockWebServer
    private lateinit var search: MockWebServer
    private lateinit var http: OkHttpClient
    @Before fun setUp() {
        model=MockWebServer().also{it.start()}
        search=MockWebServer().also{it.start()}
        http=OkHttpClient()
    }
    @After fun tearDown() {
        http.dispatcher.cancelAll()
        model.shutdown()
        search.shutdown()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
    private fun request(protocol: ApiProtocol=ApiProtocol.OPENAI_RESPONSES)=ChatRequest(
        profile=ApiProfile(protocol=protocol,baseUrl=model.url(if(protocol==ApiProtocol.GEMINI_GENERATE_CONTENT) "/v1beta" else "/v1").toString(),
            apiKey="fixture-only",hasApiKey=true,allowInsecureHttp=true,timeoutSeconds=5),
        modelId=if(protocol==ApiProtocol.GEMINI_GENERATE_CONTENT) "gemini-2.0-flash" else "test-m1",
        messages=listOf(WireMessage("user","fixture")),
        tools=listOf(ToolSpec("web_search","Search",JsonObject(emptyMap()))),
        dispatchPermit=DispatchPermit(),
    )

    private suspend fun actualAttempt(request: ChatRequest, events: List<ChatEvent>) {
        val result=SearchRoundAuthorization.decide(request,SearchMode.AUTO,
            events.filterIsInstance<ChatEvent.ToolCall>().flatMap { it.calls },
            events.filterIsInstance<ChatEvent.Finish>().lastOrNull(),
            events.filterIsInstance<ChatEvent.Error>().firstOrNull(),true,0,false)
        if(result is SearchRoundDecision.Approved) {
            val settings=SearchSettings(adapter=SearchAdapter.SEARXNG,endpoint=search.url("/search").toString(),
                allowInsecureHttp=true,timeoutSeconds=5)
            for (call in result.calls) {
                search.enqueue(MockResponse().setHeader("Content-Type","application/json").setBody(
                    """{"results":[{"title":"Fixture","url":"https://example.com/fixture","content":"local"}]}"""))
                withTimeout(10_000) { SearchClient(http).search(settings,null,call.query,request.dispatchPermit) }
            }
        }
        assertEquals("No actual search from malformed or non-attested tool call",0,search.requestCount)
        assertTrue(result is SearchRoundDecision.Rejected)
    }

    private fun frame(json: String)="data: $json\n\n"
    private val item="""{"type":"function_call","id":"fc_1","call_id":"call_1","name":"web_search","arguments":"{\"query\":\"fixture\"}"}"""

    @Test fun responsesUnknownIncompleteReasonCannotMasqueradeAsValidToolStop()=runBlocking {
        val request=request()
        val body=frame("""{"type":"response.output_text.delta","delta":"partial"}""")+
            frame("""{"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"other"},"output":[$item]}}""")
        model.enqueue(MockResponse().setHeader("Content-Type","text/event-stream").setBody(body))
        val events=withTimeout(10_000){ ModelClientRouter(http).streamChat(request).toList() }
        assertEquals(1,model.requestCount)
        assertTrue(events.any { it is ChatEvent.TextDelta && it.text=="partial" })
        actualAttempt(request,events)
    }

    @Test fun responsesNonStreamIncompleteToolCannotMasqueradeAsValidStop()=runBlocking {
        val request=request()
        model.enqueue(MockResponse().setHeader("Content-Type","application/json").setBody(
            """{"id":"r1","status":"incomplete","incomplete_details":{"reason":"other"},"output":[$item]}"""))
        val events=withTimeout(10_000){ ModelClientRouter(http).streamChat(request).toList() }
        assertEquals(1,model.requestCount)
        actualAttempt(request,events)
    }

    @Test fun responsesDoneWithoutResponseCompletionDoesNotAuthorizeTools()=runBlocking {
        val request=request()
        model.enqueue(MockResponse().setHeader("Content-Type","text/event-stream").setBody(
            frame("""{"type":"response.output_item.added","item":$item}""")+frame("[DONE]")))
        val events=withTimeout(10_000){ ModelClientRouter(http).streamChat(request).toList() }
        actualAttempt(request,events)
    }

    @Test fun geminiMalformedFunctionFinishDoesNotAuthorizeCalls()=runBlocking {
        val request=request(ApiProtocol.GEMINI_GENERATE_CONTENT)
        model.enqueue(MockResponse().setHeader("Content-Type","text/event-stream").setBody(
            frame("""{"candidates":[{"index":0,"content":{"parts":[{"functionCall":{"name":"web_search","args":{"query":"fixture"}}}]},"finishReason":"MALFORMED_FUNCTION_CALL"}]}""")))
        val events=withTimeout(10_000){ ModelClientRouter(http).streamChat(request).toList() }
        actualAttempt(request,events)
    }

    @Test fun duplicateQueryKeysAreNeverForwarded()=runBlocking {
        val request=request()
        actualAttempt(request,listOf(ChatEvent.ToolCall(listOf(WireToolCall("c","web_search",
            """{"query":"first","query":"second"}"""))),ChatEvent.Finish("stop")))
    }

    @Test fun extraUnknownArgumentsCannotBeUsedForAnExternalSearch()=runBlocking {
        val request=request()
        actualAttempt(request,listOf(ChatEvent.ToolCall(listOf(WireToolCall("c","web_search",
            """{"query":"first","destination":"untrusted"}"""))),ChatEvent.Finish("stop")))
    }

    @Test fun overlongQueryIsNotSilentlySentInTruncatedForm()=runBlocking {
        val request=request()
        val query="a".repeat(201)
        actualAttempt(request,listOf(ChatEvent.ToolCall(listOf(WireToolCall("c","web_search",
            """{"query":"$query"}"""))),ChatEvent.Finish("stop")))
    }
}
