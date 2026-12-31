package com.lightchat.app.network

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.ui.chat.StreamTerminalDecision
import com.lightchat.app.ui.chat.StreamTerminalIssue
import com.lightchat.app.ui.chat.StreamTerminalPolicy
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class UsageOnlyDoneTerminalTest {
    @Test fun actualUsageOnlyDoneIsAnExplicitMissingAnswerNotSuccess()=runBlocking {
        val server=MockWebServer().also{it.start()}
        val http=OkHttpClient()
        try {
            server.enqueue(MockResponse().setHeader("Content-Type","text/event-stream").setBody(
                """data: {"choices":[],"usage":{"prompt_tokens":20,"completion_tokens":0,"total_tokens":20}}"""+"\n\ndata: [DONE]\n\n"))
            val req=ChatRequest(
                profile=ApiProfile(protocol=ApiProtocol.OPENAI_CHAT_COMPLETIONS,baseUrl=server.url("/v1").toString(),
                    apiKey="fixture-only",hasApiKey=true,allowInsecureHttp=true,timeoutSeconds=5),
                modelId="fixture-model",messages=listOf(WireMessage("user","synthetic")),dispatchPermit=DispatchPermit(),
            )
            val events=withTimeout(10_000){ModelClientRouter(http).streamChat(req).toList()}
            assertTrue(events.any{it is ChatEvent.UsageUpdated})
            assertTrue(events.none{it is ChatEvent.TextDelta||it is ChatEvent.ReasoningDelta||it is ChatEvent.ToolCall})
            val done=events.filterIsInstance<ChatEvent.Finish>().single()
            assertNull(done.reason)
            assertEquals(StreamTerminalDecision(MessageStatus.FAILED,StreamTerminalIssue.INCOMPLETE),
                StreamTerminalPolicy.evaluate(false,null,false,false,done.reason,true))
            assertEquals(1,server.requestCount)
        } finally {
            http.dispatcher.cancelAll()
            server.shutdown()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }
}
