package com.lightchat.app.network

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.network.openai.OpenAIChatCompletionsClient
import com.lightchat.app.ui.chat.FinalRequestBudget
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Actual model wire. Only explicit synthetic reasoning_content can be replayed,
 * never a display alias or invented text. */
class OpenAiToolReasoningContinuationTest {
    private lateinit var model:MockWebServer
    private lateinit var http:OkHttpClient
    @Before fun setUp() { model=MockWebServer().also{it.start()}; http=OkHttpClient() }
    @After fun tearDown() { http.dispatcher.cancelAll(); model.shutdown(); http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll() }

    private fun request()=ChatRequest(
        profile=ApiProfile(protocol=ApiProtocol.OPENAI_CHAT_COMPLETIONS,baseUrl=model.url("/v1").toString(),
            apiKey="fixture-only",hasApiKey=true,allowInsecureHttp=true,timeoutSeconds=5),
        modelId="fixture-model",messages=listOf(WireMessage("user","synthetic")),
        tools=listOf(ToolSpec("memory_search","local query",Json.parseToJsonElement(
            """{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}"""
        ) as JsonObject)),dispatchPermit=DispatchPermit(),
    )
    private fun frame(raw:String)="data: $raw\n\n"
    private val toolDelta=frame("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"fixture-call","function":{"name":"memory_search","arguments":"{\"query\":\"fictional\"}"}}]}}]}""")
    private val terminal=frame("""{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""")+frame("[DONE]")
    private val answer=frame("""{"choices":[{"delta":{"content":"answer"},"finish_reason":"stop"}]}""")+frame("[DONE]")
    private suspend fun dispatch(req:ChatRequest, response:String, type:String="text/event-stream"):Pair<List<ChatEvent>,JsonObject> {
        model.enqueue(MockResponse().setHeader("Content-Type",type).setBody(response))
        val events=withTimeout(10_000){OpenAIChatCompletionsClient(http).streamChat(req).toList()}
        assertTrue(events.none{it is ChatEvent.Error})
        val captured=requireNotNull(model.takeRequest(3,TimeUnit.SECONDS))
        return events to Json.parseToJsonElement(captured.body.readUtf8()).jsonObject
    }

    private fun continuation(req:ChatRequest,events:List<ChatEvent>):ChatRequest {
        val calls=events.filterIsInstance<ChatEvent.ToolCall>().flatMap{it.calls}
        assertEquals(1,calls.size)
        assertTrue(events.any{it is ChatEvent.Finish && it.reason=="tool_calls"})
        val exact=events.filterIsInstance<ChatEvent.ReasoningDelta>()
            .mapNotNull{it.openAiToolReasoning}.joinToString("").takeIf{it.isNotEmpty()}
        return req.copy(messages=req.messages+
            WireMessage("assistant","",toolCalls=calls,openAiToolReasoning=exact)+
            WireMessage("tool","""{"status":"ok","results":[]}""",toolCallId=calls.single().id,toolName=calls.single().name))
    }
    private fun assistantTool(wire:JsonObject)=wire["messages"]!!.jsonArray.map{it.jsonObject}
        .single{it["tool_calls"]!=null}

    @Test fun exactActualStreamFragmentsMakeSameToolContinuationWire()=runBlocking {
        val req=request()
        val body=frame("""{"choices":[{"delta":{"reasoning_content":" alpha "}}]}""")+
            frame("""{"choices":[{"delta":{"reasoning_content":"\nbeta","reasoning":"a display alias must not be appended"}}]}""")+
            toolDelta+terminal
        val (events,_)=dispatch(req,body)
        assertEquals(" alpha \nbeta",events.filterIsInstance<ChatEvent.ReasoningDelta>().joinToString(""){it.text})
        val next=continuation(req,events)
        val (_,wire)=dispatch(next,answer)
        assertEquals(" alpha \nbeta",assistantTool(wire)["reasoning_content"]?.jsonPrimitive?.content)
        assertEquals(2,model.requestCount)
    }

    @Test fun actualNonStreamingFallbackPreservesExplicitField()=runBlocking {
        val req=request()
        val raw="""{"choices":[{"message":{"role":"assistant","content":null,"reasoning_content":"exact fixture","tool_calls":[{"id":"fixture-call","type":"function","function":{"name":"memory_search","arguments":"{\"query\":\"fictional\"}"}}]},"finish_reason":"tool_calls"}]}"""
        val (events,_)=dispatch(req,raw,"application/json")
        assertEquals("exact fixture",events.filterIsInstance<ChatEvent.ReasoningDelta>().single().text)
        val (_,wire)=dispatch(continuation(req,events),answer)
        assertEquals("exact fixture",assistantTool(wire)["reasoning_content"]?.jsonPrimitive?.content)
    }

    @Test fun aliasOnlyIsVisibleButNeverFabricatedAsReasoningContent()=runBlocking {
        val req=request()
        val (events,_)=dispatch(req,frame("""{"choices":[{"delta":{"reasoning":"visible alias"}}]}""")+toolDelta+terminal)
        assertEquals("visible alias",events.filterIsInstance<ChatEvent.ReasoningDelta>().single().text)
        val (_,wire)=dispatch(continuation(req,events),answer)
        assertNull(assistantTool(wire)["reasoning_content"])
    }

    @Test fun noProviderReasoningNeverSendsEmptyOrInventedField()=runBlocking {
        val req=request()
        val (events,_)=dispatch(req,toolDelta+terminal)
        assertTrue(events.none{it is ChatEvent.ReasoningDelta})
        val (_,wire)=dispatch(continuation(req,events),answer)
        assertNull(assistantTool(wire)["reasoning_content"])
    }

    @Test fun ordinaryAssistantHistoryNeverSerializesContinuationOnlyField()=runBlocking {
        val req=request()
        val (_,wire)=dispatch(req.copy(messages=listOf(WireMessage("user","old"),
            WireMessage("assistant","old answer",openAiToolReasoning="MUST_NOT_SEND_THIS"),
            WireMessage("user","latest"))),answer)
        assertFalse(wire.toString().contains("MUST_NOT_SEND_THIS"))
        assertFalse(wire.toString().contains("reasoning_content"))
    }

    @Test fun finalBudgetCountsExactProviderContinuationText() {
        val req=request()
        val tail=WireMessage("assistant","",toolCalls=listOf(WireToolCall("id","memory_search","{}")))
        val plain=req.copy(messages=req.messages+tail)
        val withReason=req.copy(messages=req.messages+tail.copy(openAiToolReasoning="synthetic reasoning ".repeat(200)))
        assertTrue(FinalRequestBudget.estimateRequestTokens(withReason)>FinalRequestBudget.estimateRequestTokens(plain))
    }
}
