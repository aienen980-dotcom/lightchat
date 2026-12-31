package com.lightchat.app.network.gemini

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.network.ChatEvent
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.DispatchPermit
import com.lightchat.app.network.ToolSpec
import com.lightchat.app.network.WireMessage
import com.lightchat.app.network.WireToolCall
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

class GeminiMemoryToolIdentityTest {
    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient

    @Before fun setUp() { server=MockWebServer().also { it.start() }; http=OkHttpClient() }
    @After fun tearDown() { http.dispatcher.cancelAll(); server.shutdown(); http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll() }

    private fun request() = ChatRequest(
        profile=ApiProfile(protocol=ApiProtocol.GEMINI_GENERATE_CONTENT,baseUrl=server.url("/v1beta").toString(),
            apiKey="fixture-only",hasApiKey=true,allowInsecureHttp=true,timeoutSeconds=5),
        modelId="gemini-2.0-flash",messages=listOf(WireMessage("user","synthetic")),
        tools=listOf(ToolSpec("memory_search","Search local memory",Json.parseToJsonElement(
            """{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}"""
        ) as JsonObject)),dispatchPermit=DispatchPermit(),
    )

    private fun part(id:String?):String = """{"functionCall":{"name":"memory_search","args":{"query":"synthetic"}${if(id==null) "" else ",\"id\":${JsonPrimitive(id)}"}}}"""
    private fun body(vararg ids:String?) = "data: " + """{"candidates":[{"index":0,"content":{"parts":[${ids.joinToString(","){part(it)}}]},"finishReason":"STOP"}]}""" + "\n\n"
    private fun answer() = """data: {"candidates":[{"index":0,"content":{"parts":[{"text":"answer"}]},"finishReason":"STOP"}]}"""+"\n\n"
    private suspend fun dispatch(req:ChatRequest,response:String):Pair<List<WireToolCall>,JsonObject> {
        server.enqueue(MockResponse().setHeader("Content-Type","text/event-stream").setBody(response))
        val events=withTimeout(10_000){GeminiGenerateContentClient(http).streamChat(req).toList()}
        assertTrue(events.any{it==ChatEvent.RequestStarted})
        assertTrue(events.none{it is ChatEvent.Error})
        assertTrue(events.any{it is ChatEvent.Finish})
        val wire=requireNotNull(server.takeRequest(3,TimeUnit.SECONDS))
        return events.filterIsInstance<ChatEvent.ToolCall>().flatMap{it.calls} to
            Json.parseToJsonElement(wire.body.readUtf8()).jsonObject
    }
    private fun append(req:ChatRequest,calls:List<WireToolCall>)=req.copy(messages=req.messages+
        WireMessage("assistant","",toolCalls=calls)+calls.map {
            WireMessage("tool","""{"status":"ok","results":[]}""",toolCallId=it.id,toolName=it.name)
        })
    private fun wireParts(obj:JsonObject,key:String)=obj["contents"]!!.jsonArray.flatMap{
        it.jsonObject["parts"]!!.jsonArray.mapNotNull { part -> part.jsonObject[key] as? JsonObject }
    }

    @Test fun realProviderIdMirroredInBothCallAndResponse()=runBlocking {
        val req=request()
        val (calls,_)=dispatch(req,body("provider-id-1"))
        assertEquals("provider-id-1",calls.single().id)
        val (_,wire)=dispatch(append(req,calls),answer())
        assertEquals("provider-id-1",wireParts(wire,"functionCall").single()["id"]?.jsonPrimitive?.content)
        assertEquals("provider-id-1",wireParts(wire,"functionResponse").single()["id"]?.jsonPrimitive?.content)
        assertEquals(2,server.requestCount)
    }

    @Test fun omittedIdAcrossTwoRoundsIsUniqueAndNeverSentAsProviderId()=runBlocking {
        val req=request()
        val (first,_)=dispatch(req,body(null))
        val secondReq=append(req,first)
        val (second,wire)=dispatch(secondReq,body(null))
        assertNotEquals(first.single().id,second.single().id)
        assertNull(wireParts(wire,"functionCall").single()["id"])
        assertNull(wireParts(wire,"functionResponse").single()["id"])
        val (_,third)=dispatch(append(secondReq,second),answer())
        assertEquals(2,wireParts(third,"functionCall").size)
        assertEquals(2,wireParts(third,"functionResponse").size)
        assertTrue(wireParts(third,"functionCall").all{it["id"]==null})
        assertTrue(wireParts(third,"functionResponse").all{it["id"]==null})
        assertEquals(3,server.requestCount)
    }

    @Test fun synthesizedIdAvoidsExplicitIdInSameBatch()=runBlocking {
        val (calls,_)=dispatch(request(),body("call_1",null))
        assertEquals(2,calls.map{it.id}.toSet().size)
        assertEquals("call_1",calls.first().id)
    }

    @Test fun actualDuplicateProviderIdStaysDuplicateForAuthorizationToReject()=runBlocking {
        val req=request()
        val (first,_)=dispatch(req,body("provider-repeat"))
        val (second,_)=dispatch(append(req,first),body("provider-repeat"))
        assertEquals(first.single().id,second.single().id)
    }
}
