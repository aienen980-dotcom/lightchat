package com.lightchat.app.network

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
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
import java.util.concurrent.TimeUnit

/** Actual raw provider envelopes before a permissive JsonObject can overwrite fields. */
class MemoryRawToolFrameTest {
    private lateinit var server:MockWebServer
    private lateinit var http:OkHttpClient
    @Before fun setUp(){ server=MockWebServer().also{it.start()}; http=OkHttpClient() }
    @After fun tearDown(){http.dispatcher.cancelAll();server.shutdown();http.dispatcher.executorService.shutdown();http.connectionPool.evictAll()}

    private fun request(protocol:ApiProtocol,name:String)=ChatRequest(
        profile=ApiProfile(protocol=protocol,baseUrl=server.url(if(protocol==ApiProtocol.GEMINI_GENERATE_CONTENT)"/v1beta" else "/v1").toString(),
            apiKey="fixture-only",hasApiKey=true,allowInsecureHttp=true,timeoutSeconds=5),
        modelId=if(protocol==ApiProtocol.GEMINI_GENERATE_CONTENT)"gemini-2.0-flash" else "claude-sonnet-4-5",
        messages=listOf(WireMessage("user","synthetic")),tools=listOf(ToolSpec(name,"fixture",JsonObject(emptyMap()))),dispatchPermit=DispatchPermit(),
    )

    private fun frame(raw:String)="data: $raw\n\n"
    private fun named(type:String,raw:String)="event: $type\ndata: $raw\n\n"
    private fun gemini(name:String,args:String)=frame("""{"candidates":[{"index":0,"content":{"parts":[{"functionCall":{"name":"$name","args":$args}}]},"finishReason":"STOP"}]}""")
    private fun anthro(name:String,args:String)=named("content_block_start",
        """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"fixture-call","name":"$name","input":$args}}""")+
        named("content_block_stop","""{"type":"content_block_stop","index":0}""")+
        named("message_delta","""{"type":"message_delta","delta":{"stop_reason":"tool_use"}}""")+
        named("message_stop","""{"type":"message_stop"}""")
    private suspend fun dispatch(req:ChatRequest,body:String,type:String="text/event-stream"):List<ChatEvent>{
        server.enqueue(MockResponse().setHeader("Content-Type",type).setBody(body))
        val events=withTimeout(10_000){ModelClientRouter(http).streamChat(req).toList()}
        assertTrue(events.any{it==ChatEvent.RequestStarted})
        assertNotNull(server.takeRequest(3,TimeUnit.SECONDS))
        return events
    }
    private fun rejects(events:List<ChatEvent>){
        assertTrue("Raw malformed tool batch must cause explicit error",events.any{it is ChatEvent.Error})
        assertFalse("Never emit an accepted-looking tool call from duplicate args",events.any{it is ChatEvent.ToolCall})
    }

    @Test fun geminiDuplicateDecodedKeyRejectsWholeMemoryCall()=runBlocking {
        val req=request(ApiProtocol.GEMINI_GENERATE_CONTENT,"memory_search")
        rejects(dispatch(req,gemini("memory_search","""{"query":"first","qu\u0065ry":"second"}""")))
    }

    @Test fun anthropicDuplicateStartInputRejectsWholeMemoryCall()=runBlocking {
        val req=request(ApiProtocol.ANTHROPIC_MESSAGES,"memory_search")
        rejects(dispatch(req,anthro("memory_search","""{"query":"one","query":"two"}""")))
    }

    @Test fun anthropicJsonFallbackDuplicateProposalFieldRejects()=runBlocking {
        val req=request(ApiProtocol.ANTHROPIC_MESSAGES,"memory_propose")
        val raw="""{"type":"message","role":"assistant","content":[{"type":"tool_use","id":"fixture-call","name":"memory_propose","input":{"operation":"CREATE","category":"FACT","content":"one","source_quote":"old","source_quote":"one"}}],"stop_reason":"tool_use"}"""
        rejects(dispatch(req,raw,"application/json"))
    }

    @Test fun earlierMalformedToolFrameCannotBeHiddenByLaterValidTool()=runBlocking {
        val req=request(ApiProtocol.GEMINI_GENERATE_CONTENT,"memory_search")
        val early=frame("""{"candidates":[{"content":{"parts":[{"functionCall":{"name":"memory_search","args":{"query":"a","query":"b"}}}]}}]}""")
        rejects(dispatch(req,early+gemini("memory_search","""{"query":"later"}""")))
    }

    @Test fun validLocalMemoryAndOldWebSchemasStillDecode()=runBlocking {
        for(name in listOf("memory_search","web_search")){
            for(protocol in listOf(ApiProtocol.ANTHROPIC_MESSAGES,ApiProtocol.GEMINI_GENERATE_CONTENT)){
                val req=request(protocol,name)
                val args="""{"query":"valid"}"""
                val events=dispatch(req,if(protocol==ApiProtocol.ANTHROPIC_MESSAGES)anthro(name,args) else gemini(name,args))
                assertTrue(events.none{it is ChatEvent.Error})
                assertEquals(name,events.filterIsInstance<ChatEvent.ToolCall>().single().calls.single().name)
            }
        }
    }

    @Test fun plainTextInMemoryEnabledRequestStillStreams()=runBlocking {
        val req=request(ApiProtocol.GEMINI_GENERATE_CONTENT,"memory_search")
        val events=dispatch(req,frame("""{"candidates":[{"content":{"parts":[{"text":"synthetic answer"}]},"finishReason":"STOP"}]}"""))
        assertTrue(events.any{it is ChatEvent.TextDelta&&it.text=="synthetic answer"})
        assertTrue(events.none{it is ChatEvent.Error})
    }
}
