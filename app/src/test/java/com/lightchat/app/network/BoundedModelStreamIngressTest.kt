package com.lightchat.app.network

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** True socket/model-loopback behavior: backpressure before transport drains,
 * exact received content, cancellability and raw SSE event (not turn) bound. */
class BoundedModelStreamIngressTest {
    private lateinit var server:MockWebServer
    private lateinit var http:OkHttpClient
    private lateinit var bodyFinished:CountDownLatch

    @Before fun setUp(){
        server=MockWebServer().also{it.start()}
        bodyFinished=CountDownLatch(1)
        http=OkHttpClient.Builder().eventListener(object:EventListener(){
            override fun responseBodyEnd(call:Call,byteCount:Long){bodyFinished.countDown()}
            override fun callEnd(call:Call){bodyFinished.countDown()}
            override fun callFailed(call:Call,ioe:IOException){bodyFinished.countDown()}
        }).build()
    }
    @After fun tearDown(){
        http.dispatcher.cancelAll()
        server.shutdown()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
    private fun req(p:ApiProtocol)=ChatRequest(
        profile=ApiProfile(protocol=p,baseUrl=server.url(if(p==ApiProtocol.GEMINI_GENERATE_CONTENT)"/v1beta" else "/v1").toString(),
            apiKey="fixture-only",hasApiKey=true,allowInsecureHttp=true,timeoutSeconds=5),
        modelId=when(p){ApiProtocol.GEMINI_GENERATE_CONTENT->"gemini-2.0-flash";ApiProtocol.ANTHROPIC_MESSAGES->"claude-sonnet-4-5";else->"fixture-model"},
        messages=listOf(WireMessage("user","synthetic")),dispatchPermit=DispatchPermit(),
    )
    private fun sse(body:String)=MockResponse().setHeader("Content-Type","text/event-stream; charset=utf-8").setBody(body)
    private fun frame(raw:String)="data: $raw\n\n"
    private fun event(name:String,raw:String)="event: $name\ndata: $raw\n\n"
    private fun reasoning(p:ApiProtocol,text:String):String {
        val t=JsonPrimitive(text)
        return when(p){
            ApiProtocol.OPENAI_CHAT_COMPLETIONS -> frame("""{"choices":[{"delta":{"reasoning_content":$t}}]}""")
            ApiProtocol.OPENAI_RESPONSES -> frame("""{"type":"response.reasoning_summary_text.delta","delta":$t}""")
            ApiProtocol.ANTHROPIC_MESSAGES -> event("content_block_delta","""{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":$t}}""")
            ApiProtocol.GEMINI_GENERATE_CONTENT -> frame("""{"candidates":[{"index":0,"content":{"parts":[{"thought":true,"text":$t}]}}]}""")
        }
    }
    private fun end(p:ApiProtocol):String=when(p){
        ApiProtocol.OPENAI_CHAT_COMPLETIONS -> frame("""{"choices":[{"delta":{"content":"final"},"finish_reason":"stop"}]}""")+frame("[DONE]")
        ApiProtocol.OPENAI_RESPONSES -> frame("""{"type":"response.output_text.delta","delta":"final"}""")+frame("""{"type":"response.completed","response":{"status":"completed"}}""")
        ApiProtocol.ANTHROPIC_MESSAGES -> event("content_block_delta","""{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"final"}}""")+event("message_delta","""{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""")+event("message_stop","""{"type":"message_stop"}""")
        ApiProtocol.GEMINI_GENERATE_CONTENT -> frame("""{"candidates":[{"index":0,"content":{"parts":[{"text":"final"}]},"finishReason":"STOP"}]}""")
    }

    private fun slow(p:ApiProtocol)=runBlocking {
        val expected=(1..1200).map{"reasoning-part-$it "}
        server.enqueue(sse(expected.joinToString(""){reasoning(p,it)}+end(p)))
        val first=CompletableDeferred<Unit>()
        val release=CompletableDeferred<Unit>()
        val received=ArrayList<ChatEvent>()
        val consumer=launch {
            ModelClientRouter(http).streamChat(req(p)).collect{ e ->
                received+=e
                if(e is ChatEvent.ReasoningDelta && first.complete(Unit)) release.await()
            }
        }
        val drainedWhileBlocked:Boolean
        try {
            withTimeout(8_000){first.await()}
            // The old UNLIMITED callbackFlow lets all 1200 events drain while
            // a real consumer is stopped on its first event. A bounded lossless
            // queue must stop the decoder/reader before network completion.
            drainedWhileBlocked=withContext(Dispatchers.IO){bodyFinished.await(1500,TimeUnit.MILLISECONDS)}
        } finally {
            release.complete(Unit)
        }
        withTimeout(15_000){consumer.join()}
        assertFalse("An actually blocked consumer must exert transport backpressure",drainedWhileBlocked)
        assertEquals(expected,received.filterIsInstance<ChatEvent.ReasoningDelta>().map{it.text})
        assertEquals("final",received.filterIsInstance<ChatEvent.TextDelta>().joinToString(""){it.text})
        assertEquals(1,received.count{it is ChatEvent.Finish})
        assertTrue(received.none{it is ChatEvent.Error})
        assertEquals(1,server.requestCount)
    }
    @Test fun chatSlowConsumerBackpressuresTransportLosslessly()=slow(ApiProtocol.OPENAI_CHAT_COMPLETIONS)
    @Test fun responsesSlowConsumerBackpressuresTransportLosslessly()=slow(ApiProtocol.OPENAI_RESPONSES)
    @Test fun anthropicSlowConsumerBackpressuresTransportLosslessly()=slow(ApiProtocol.ANTHROPIC_MESSAGES)
    @Test fun geminiSlowConsumerBackpressuresTransportLosslessly()=slow(ApiProtocol.GEMINI_GENERATE_CONTENT)

    private fun oversized(p:ApiProtocol,large:String)=runBlocking {
        server.enqueue(sse(reasoning(p,"previous real reasoning")+reasoning(p,large)+end(p)))
        val events=withTimeout(15_000){ModelClientRouter(http).streamChat(req(p)).toList()}
        // The earlier accepted real content stays intact, never reconstructed
        // from an incomplete giant frame. The actual refusal is explicit.
        assertEquals(listOf("previous real reasoning"),events.filterIsInstance<ChatEvent.ReasoningDelta>().map{it.text})
        val err=events.filterIsInstance<ChatEvent.Error>().single()
        assertTrue(err.interrupted)
        assertFalse(err.retryable)
        assertTrue(events.none{it is ChatEvent.Finish})
        assertEquals(1,server.requestCount)
    }
    @Test fun chatActualOversizedRawFrameInterruptsWithPartial()=oversized(ApiProtocol.OPENAI_CHAT_COMPLETIONS,"x".repeat(520*1024))
    @Test fun responsesActualOversizedRawFrameInterruptsWithPartial()=oversized(ApiProtocol.OPENAI_RESPONSES,"x".repeat(520*1024))
    @Test fun anthropicActualOversizedRawFrameInterruptsWithPartial()=oversized(ApiProtocol.ANTHROPIC_MESSAGES,"x".repeat(520*1024))
    @Test fun geminiUtf8ByteBoundNotCharacterCount()=oversized(ApiProtocol.GEMINI_GENERATE_CONTENT,"字".repeat(180*1024))

    @Test fun rawMultipleDataLinesAndSplitCrlfKeepalivesRetainExactContent()=runBlocking {
        val p=ApiProtocol.OPENAI_CHAT_COMPLETIONS
        val body=": keepalive\r\n\r\n"+
            "data: {\"choices\":[\r\ndata: {\"delta\":{\"reasoning_content\":\"part\"}}]}\r\n\r\n"+
            ": keepalive\r\n\r\n"+end(p).replace("\n","\r\n")
        // Split CR/LF and JSON tokens over socket/Okio boundaries.
        server.enqueue(sse(body).setChunkedBody(body,3))
        val events=withTimeout(15_000){ModelClientRouter(http).streamChat(req(p)).toList()}
        assertEquals(listOf("part"),events.filterIsInstance<ChatEvent.ReasoningDelta>().map{it.text})
        assertEquals("final",events.filterIsInstance<ChatEvent.TextDelta>().single().text)
        assertTrue(events.none{it is ChatEvent.Error})
        assertEquals(1,events.count{it is ChatEvent.Finish})
    }

    @Test fun rawLimitIsPerEventNotTotalLongOutput()=runBlocking {
        val p=ApiProtocol.OPENAI_CHAT_COMPLETIONS
        val a="a".repeat(300*1024)
        val b="b".repeat(300*1024)
        server.enqueue(sse(reasoning(p,a)+": ping\n\n"+reasoning(p,b)+end(p)))
        val events=withTimeout(15_000){ModelClientRouter(http).streamChat(req(p)).toList()}
        assertEquals(listOf(a,b),events.filterIsInstance<ChatEvent.ReasoningDelta>().map{it.text})
        assertTrue(events.none{it is ChatEvent.Error})
        assertEquals(1,events.count{it is ChatEvent.Finish})
    }

    @Test fun rawMultilineCombinedEventOverLimitMustNotBeReconstructed()=runBlocking {
        val p=ApiProtocol.OPENAI_CHAT_COMPLETIONS
        // One single valid JSON SSE event made of two individually sub-limit
        // data lines. The bound must cover the entire raw event.
        val spaces=" ".repeat(270*1024)
        val big="data: {\"choices\":[${spaces}\ndata: {\"delta\":{\"reasoning_content\":\"x\"}}${spaces}]}\n\n"
        server.enqueue(sse(reasoning(p,"earlier")+big+end(p)))
        val events=withTimeout(15_000){ModelClientRouter(http).streamChat(req(p)).toList()}
        assertEquals(listOf("earlier"),events.filterIsInstance<ChatEvent.ReasoningDelta>().map{it.text})
        assertTrue(events.filterIsInstance<ChatEvent.Error>().single().interrupted)
        assertTrue(events.none{it is ChatEvent.Finish})
    }
    @Test fun cancellingBlockedConsumerUnblocksRealNetworkCallback()=runBlocking {
        val p=ApiProtocol.OPENAI_CHAT_COMPLETIONS
        server.enqueue(sse((1..2000).joinToString(""){reasoning(p,"part $it ")}+end(p)))
        val first=CompletableDeferred<Unit>()
        val never=CompletableDeferred<Unit>()
        val job=launch {
            ModelClientRouter(http).streamChat(req(p)).collect {
                if(it is ChatEvent.ReasoningDelta&&first.complete(Unit))never.await()
            }
        }
        withTimeout(8_000){first.await()}
        delay(200)
        withTimeout(5_000){job.cancelAndJoin()}
        assertTrue(withContext(Dispatchers.IO){bodyFinished.await(5,TimeUnit.SECONDS)})
        assertEquals(1,server.requestCount)
    }
}
