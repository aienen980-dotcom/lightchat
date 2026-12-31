package com.lightchat.app.network

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.network.openai.OpenAIChatCompletionsClient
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
import java.util.concurrent.TimeUnit.MILLISECONDS

/** Actual, local-only provider streaming and HTTP timings. Reflect only the new
 * diagnostics API so the identical fixture can also run on the unmodified 0.4.10. */
class RequestLatencyRegressionTest {
    private lateinit var server: MockWebServer
    private lateinit var base: OkHttpClient
    private lateinit var client: OpenAIChatCompletionsClient

    @Before fun setup() {
        server = MockWebServer(); server.start()
        base = OkHttpClient(); client = OpenAIChatCompletionsClient(base)
    }
    @After fun cleanup() {
        server.shutdown(); base.dispatcher.executorService.shutdown(); base.connectionPool.evictAll()
    }

    private fun req(trace: RequestTrace, messages: List<WireMessage> = listOf(WireMessage("user","test"))) =
        ChatRequest(
            profile = ApiProfile(id="fixture", name="fixture", protocol=ApiProtocol.OPENAI_CHAT_COMPLETIONS,
                baseUrl=server.url("/v1").toString(), apiKey="fixture-only", hasApiKey=true,
                allowInsecureHttp=true, defaultModelId="m", timeoutSeconds=5),
            modelId="m", messages=messages, requestTrace=trace, trackTimings=true,
        )
    private fun frame(json: String) = ("data: " + json).padEnd(126, ' ') + "\n\n"
    private fun response(text: String, id: String) = MockResponse()
        .setHeader("Content-Type","text/event-stream").setHeader("x-request-id",id).setBody(text)
    private fun answer(id:String) = response("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n",id)
    private fun run(r: ChatRequest) = runBlocking { withTimeout(8000) { client.streamChat(r).toList() } }

    private fun field(obj: Any, name: String): Any? {
        val method = obj.javaClass.methods.singleOrNull { it.name == "get" + name.replaceFirstChar(Char::uppercaseChar) && it.parameterCount == 0 }
        assertNotNull("measured field: $name",method)
        return method!!.invoke(obj)
    }
    private fun diagnostics(trace: RequestTrace): Any {
        val method = trace.javaClass.methods.singleOrNull { it.name == "diagnostics" && it.parameterCount == 0 }
        assertNotNull("turn diagnostics missing", method)
        return requireNotNull(method!!.invoke(trace))
    }
    private fun attempts(trace: RequestTrace): List<*> = field(diagnostics(trace),"attempts") as List<*>
    private fun ms(attempt: Any, label: String): Long = requireNotNull(field(attempt,label) as? Long)

    @Test fun delayedHeaderEndNotWaitingStart() {
        server.enqueue(answer("delayed-headers").setHeadersDelay(400,MILLISECONDS))
        val trace = RequestTrace()
        assertTrue(run(req(trace)).contains(ChatEvent.TextDelta("ok")))
        assertTrue("header wait is before actual arrival: " + trace.snapshot().responseHeadersMs,
            requireNotNull(trace.snapshot().responseHeadersMs) >= 300)
    }

    @Test fun usageCompatibilityRetryDoesNotMixHeaderWithAnswer() {
        server.enqueue(MockResponse().setResponseCode(400).setHeader("Content-Type","application/json")
            .setHeader("x-request-id","reject-123").setBody("""{"error":{"message":"Unknown parameter: stream_options.include_usage"}}"""))
        server.enqueue(answer("success-456"))
        val trace = RequestTrace()
        val events = run(req(trace))
        assertTrue(events.contains(ChatEvent.TextDelta("ok")))
        assertEquals(2, server.requestCount)
        assertEquals("success-", trace.snapshot().responseIdPrefix)
        val attempts = attempts(trace)
        assertEquals(2, attempts.size)
        val rejected = requireNotNull(attempts[0]); val accepted = requireNotNull(attempts[1])
        assertNull(field(rejected,"firstAnswerMs"))
        assertNotNull(field(accepted,"firstAnswerMs"))
        assertEquals("USAGE_COMPATIBILITY",field(accepted,"kind").toString())
    }

    @Test fun metadataReasoningAndAnswerHaveSeparateMeasuredEvents() {
        val chunks = frame("""{"choices":[{"delta":{"role":"assistant"}}]}""") +
            frame("""{"choices":[{"delta":{"reasoning_content":"thinking"}}]}""") +
            frame("""{"choices":[{"delta":{"content":"answer"}}]}""") + "data: [DONE]\n\n"
        server.enqueue(response(chunks,"phases-123").setHeadersDelay(200,MILLISECONDS)
            .setBodyDelay(200,MILLISECONDS).throttleBody(128,200,MILLISECONDS))
        val trace = RequestTrace()
        val events = run(req(trace))
        assertEquals(1, events.count { it == ChatEvent.FirstChunk })
        assertTrue(events.contains(ChatEvent.ReasoningDelta("thinking")))
        assertTrue(events.contains(ChatEvent.TextDelta("answer")))
        val a = requireNotNull(attempts(trace).single())
        val header = ms(a,"responseHeadersMs")
        val data = ms(a,"firstDataMs")
        val reasoning = ms(a,"firstReasoningMs")
        val answer = ms(a,"firstAnswerMs")
        assertTrue("header=$header firstData=$data",data-header >= 100)
        assertTrue("data=$data reasoning=$reasoning",reasoning-data >= 100)
        assertTrue("reasoning=$reasoning answer=$answer",answer-reasoning >= 100)
        assertNotNull(field(a,"serializeMs"))
        assertNotNull(field(a,"enqueueAfterSerializeMs"))
        assertNull(field(diagnostics(trace),"answerBindMs"))
    }

    @Test fun distinctActualToolContinuationRequestsRetainTheirOwnHeaders() {
        // Model tool request plus synthetic local search result, no outside network.
        server.enqueue(response(
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call","type":"function","function":{"name":"web_search","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}""" + "\n\ndata: [DONE]\n\n",
            "roundone-123",
        ))
        server.enqueue(answer("roundtwo-456"))
        val trace = RequestTrace()
        val first = run(req(trace))
        assertTrue(first.any { it is ChatEvent.ToolCall })
        val second = run(req(trace,listOf(WireMessage("user","test"),WireMessage("assistant", "",
            toolCalls=listOf(WireToolCall("call","web_search","{}"))), WireMessage("tool","synthetic",toolCallId="call",toolName="web_search"))))
        assertTrue(second.contains(ChatEvent.TextDelta("ok")))
        assertEquals("roundtwo",trace.snapshot().responseIdPrefix)
        val attempts = attempts(trace)
        assertEquals(2, attempts.size)
        assertNull(field(requireNotNull(attempts[0]),"firstAnswerMs"))
        assertNotNull(field(requireNotNull(attempts[1]),"firstAnswerMs"))
    }
}
