package com.lightchat.app.network

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.LatencyAttemptKind
import com.lightchat.app.network.anthropic.AnthropicMessagesClient
import com.lightchat.app.network.gemini.GeminiGenerateContentClient
import com.lightchat.app.network.openai.OpenAIResponsesClient
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class RequestLatencyContractTest {
    @Test fun headerIsUnknownUntilActualEndCallback() {
        // Exercise the real listener with a controlled sequence of callbacks.
        // No network request opened in this low-level phase-boundary test.
        val trace = RequestTrace()
        val client = OkHttpClient()
        val request = Request.Builder().url("http://127.0.0.1:1/").build()
        val call = client.newCall(request)
        val listener = trace.listener()
        listener.callStart(call)
        listener.responseHeadersStart(call)
        assertNull(trace.snapshot().responseHeadersMs)
        listener.responseHeadersEnd(call, Response.Builder().request(request)
            .protocol(Protocol.HTTP_1_1).code(200).message("OK").build())
        assertNotNull(trace.snapshot().responseHeadersMs)
    }

    @Test fun merelySerializedOrPausedWorkIsNotAnActualAttempt() {
        val root = RequestTrace()
        val refused = root.forAttempt()
        refused.noteSerialized()
        assertTrue(root.diagnostics().attempts.isEmpty())
        assertNull(root.snapshot().responseHeadersMs)
        assertNull(root.diagnostics().turnFirstAnswerMs)
    }

    @Test fun exactPresentationRequiresCorrespondingDecodedText() {
        val root = RequestTrace()
        root.markPrepared(); root.markReady()
        val child = root.forAttempt()
        child.noteSerialized(); child.noteEnqueue()
        val call = OkHttpClient().newCall(Request.Builder().url("http://127.0.0.1:1/").build())
        child.listener().callStart(call)
        root.notePresentation(answer = false, drawn = false)
        assertNull(root.diagnostics().reasoningBindMs)
        child.noteData()
        child.noteEvent(ChatEvent.ReasoningDelta("reason"))
        root.notePresentation(answer = false, drawn = false)
        assertNotNull(root.diagnostics().reasoningBindMs)
        assertNull(root.diagnostics().reasoningDrawMs)
        root.notePresentation(answer = true, drawn = true)
        assertNull(root.diagnostics().answerDrawMs)
        child.noteEvent(ChatEvent.TextDelta("answer"))
        root.notePresentation(answer = true, drawn = false)
        root.notePresentation(answer = true, drawn = true)
        val d = root.diagnostics()
        assertNotNull(d.answerBindMs); assertNotNull(d.answerDrawMs)
        assertTrue(d.valid())
        assertTrue(requireNotNull(d.answerDrawMs) >= requireNotNull(d.answerBindMs))
        val report = root.report()
        assertEquals(report.details.attempts.single().firstAnswerMs, report.legacy.firstAnswerMs)
        root.nextAttempt(LatencyAttemptKind.SEARCH_FOLLOWUP)
        val followup = root.forAttempt()
        val later = OkHttpClient().newCall(Request.Builder().url("http://127.0.0.1:1/").build())
        followup.listener().callStart(later)
        assertEquals(LatencyAttemptKind.SEARCH_FOLLOWUP,root.diagnostics().attempts.last().kind)
        assertNull(root.snapshot().firstAnswerMs)
    }

    @Test fun perAttemptCollectionIsBoundedWithoutReusingHeaderFromOmittedCall() {
        val root = RequestTrace()
        val client = OkHttpClient()
        repeat(14) {
            val child = root.forAttempt()
            val call = client.newCall(Request.Builder().url("http://127.0.0.1:1/").build())
            child.listener().callStart(call)
            child.noteResponseId("synthetic")
        }
        assertEquals(12, root.diagnostics().attempts.size)
        assertEquals(2, root.diagnostics().omittedAttempts)
        assertNull(root.snapshot().responseIdPrefix)
    }

    @Test fun otherThreeActualProvidersRecordDecodedReasoningAndAnswer() {
        val cases = listOf(
            ApiProtocol.OPENAI_RESPONSES to listOf(
                """data: {"type":"response.reasoning_summary_text.delta","delta":"reason"}""",
                """data: {"type":"response.output_text.delta","delta":"answer"}""",
                """data: {"type":"response.completed","response":{"id":"reply","status":"completed","output":[]}}""",
            ),
            ApiProtocol.ANTHROPIC_MESSAGES to listOf(
                """data: {"type":"message_start","message":{"usage":{"input_tokens":1}}}""",
                """data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"reason"}}""",
                """data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"answer"}}""",
                """data: {"type":"message_stop"}""",
            ),
            ApiProtocol.GEMINI_GENERATE_CONTENT to listOf(
                """data: {"candidates":[{"content":{"parts":[{"text":"reason","thought":true}]}}]}""",
                """data: {"candidates":[{"content":{"parts":[{"text":"answer"}]},"finishReason":"STOP"}]}""",
            ),
        )
        for ((protocol, frames) in cases) {
            val server = MockWebServer(); server.start()
            val base = OkHttpClient()
            try {
                server.enqueue(MockResponse().setHeader("Content-Type","text/event-stream")
                    .setBody(frames.joinToString("\n\n") + "\n\n"))
                val trace = RequestTrace()
                val request = ChatRequest(ApiProfile(id="fixture",name="fixture",protocol=protocol,
                    baseUrl=server.url("/v1").toString(),apiKey="fixture-only",hasApiKey=true,
                    allowInsecureHttp=true,defaultModelId="m",timeoutSeconds=5),
                    "m",listOf(WireMessage("user","test")),requestTrace=trace,trackTimings=true)
                val flow = when (protocol) {
                    ApiProtocol.OPENAI_RESPONSES -> OpenAIResponsesClient(base).streamChat(request)
                    ApiProtocol.ANTHROPIC_MESSAGES -> AnthropicMessagesClient(base).streamChat(request)
                    ApiProtocol.GEMINI_GENERATE_CONTENT -> GeminiGenerateContentClient(base).streamChat(request)
                    else -> error("unexpected test protocol")
                }
                val events = runBlocking { withTimeout(8000) { flow.toList() } }
                assertTrue("$protocol reasoning $events",events.contains(ChatEvent.ReasoningDelta("reason")))
                assertTrue("$protocol answer $events",events.contains(ChatEvent.TextDelta("answer")))
                val attempt = trace.diagnostics().attempts.single()
                assertEquals(LatencyAttemptKind.INITIAL, attempt.kind)
                assertEquals(200, attempt.statusCode)
                assertNotNull(attempt.responseHeadersMs); assertNotNull(attempt.firstDataMs)
                assertNotNull(attempt.firstReasoningMs); assertNotNull(attempt.firstAnswerMs)
                assertNotNull(attempt.serializeMs)
            } finally {
                server.shutdown(); base.dispatcher.executorService.shutdown(); base.connectionPool.evictAll()
            }
        }
    }
}
