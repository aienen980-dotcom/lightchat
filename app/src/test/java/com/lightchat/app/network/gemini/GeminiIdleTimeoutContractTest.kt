package com.lightchat.app.network.gemini

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.network.ChatErrorKind
import com.lightchat.app.network.ChatEvent
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.DispatchPermit
import com.lightchat.app.network.WireMessage
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class GeminiIdleTimeoutContractTest {
    private lateinit var server:MockWebServer
    private lateinit var http:OkHttpClient
    @Before fun setUp(){server=MockWebServer().also{it.start()};http=OkHttpClient()}
    @After fun tearDown(){http.dispatcher.cancelAll();server.shutdown();http.dispatcher.executorService.shutdown();http.connectionPool.evictAll()}
    private fun request()=ChatRequest(
        profile=ApiProfile(protocol=ApiProtocol.GEMINI_GENERATE_CONTENT,baseUrl=server.url("/v1beta").toString(),
            apiKey="fixture-only",hasApiKey=true,allowInsecureHttp=true,timeoutSeconds=1),
        modelId="gemini-2.0-flash",messages=listOf(WireMessage("user","synthetic")),dispatchPermit=DispatchPermit(),
    )
    @Test fun actualSseIdleTimeoutAfterRealThinkingNotJsonFallbackOrRetry()=runBlocking {
        val first="""data: {"candidates":[{"index":0,"content":{"parts":[{"thought":true,"text":"partial thought"}]}}]}"""+"\n\n"
        server.dispatcher=object:Dispatcher(){
            override fun dispatch(request:RecordedRequest)=MockResponse().setHeader("Content-Type","text/event-stream")
                .setBody(first+" ".repeat(200)).throttleBody(first.toByteArray(Charsets.UTF_8).size.toLong(),2,TimeUnit.SECONDS)
        }
        val events=withTimeout(8_000){GeminiGenerateContentClient(http).streamChat(request()).toList()}
        assertEquals("partial thought",events.filterIsInstance<ChatEvent.ReasoningDelta>().single().text)
        assertEquals(ChatErrorKind.TIMEOUT,events.filterIsInstance<ChatEvent.Error>().single().kind)
        assertTrue(events.none{it is ChatEvent.Finish})
        assertEquals(1,server.requestCount)
    }
}
