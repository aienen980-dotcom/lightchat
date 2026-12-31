package com.lightchat.app.network

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.ui.chat.StreamTerminalIssue
import com.lightchat.app.ui.chat.StreamTerminalPolicy
import com.lightchat.app.ui.chat.StreamTerminalDecision
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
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

/** Actual model SSE/JSON localhost responses; no real credentials or API. */
class LongModelTerminalContractTest {
    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient

    @Before fun setUp() {
        server=MockWebServer().also { it.start() }
        http=OkHttpClient()
    }
    @After fun tearDown() {
        http.dispatcher.cancelAll()
        server.shutdown()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun req(p:ApiProtocol, timeout:Int=5)=ChatRequest(
        profile=ApiProfile(protocol=p,baseUrl=server.url(if(p==ApiProtocol.GEMINI_GENERATE_CONTENT)"/v1beta" else "/v1").toString(),
            apiKey="fixture-only",hasApiKey=true,allowInsecureHttp=true,timeoutSeconds=timeout),
        modelId=when(p){
            ApiProtocol.GEMINI_GENERATE_CONTENT -> "gemini-2.0-flash"
            ApiProtocol.ANTHROPIC_MESSAGES -> "claude-sonnet-4-5"
            else -> "fixture-model"
        },messages=listOf(WireMessage("user","synthetic")),dispatchPermit=DispatchPermit(),
    )
    private fun frame(raw:String)="data: $raw\n\n"
    private fun event(name:String,raw:String)="event: $name\ndata: $raw\n\n"
    private fun reasoning(p:ApiProtocol,text:String):String {
        val content=JsonPrimitive(text)
        return when(p) {
            ApiProtocol.OPENAI_CHAT_COMPLETIONS -> frame("""{"choices":[{"delta":{"reasoning_content":$content}}]}""")
            ApiProtocol.OPENAI_RESPONSES -> frame("""{"type":"response.reasoning_summary_text.delta","delta":$content}""")
            ApiProtocol.ANTHROPIC_MESSAGES -> event("content_block_delta", """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":$content}}""")
            ApiProtocol.GEMINI_GENERATE_CONTENT -> frame("""{"candidates":[{"index":0,"content":{"parts":[{"thought":true,"text":$content}]}}]}""")
        }
    }
    private fun answer(p:ApiProtocol):String=when(p){
        ApiProtocol.OPENAI_CHAT_COMPLETIONS -> frame("""{"choices":[{"delta":{"content":"answer"}}]}""")
        ApiProtocol.OPENAI_RESPONSES -> frame("""{"type":"response.output_text.delta","delta":"answer"}""")
        ApiProtocol.ANTHROPIC_MESSAGES -> event("content_block_delta", """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"answer"}}""")
        ApiProtocol.GEMINI_GENERATE_CONTENT -> frame("""{"candidates":[{"index":0,"content":{"parts":[{"text":"answer"}]}}]}""")
    }
    private enum class Ending { LENGTH, FILTER, NORMAL, INCOMPLETE, ABORT }
    private fun end(p:ApiProtocol,kind:Ending):String=when(p){
        ApiProtocol.OPENAI_CHAT_COMPLETIONS -> frame("""{"choices":[{"delta":{},"finish_reason":"${when(kind){Ending.LENGTH->"length";Ending.FILTER->"content_filter";Ending.NORMAL->"stop";Ending.INCOMPLETE->"insufficient_system_resource";Ending.ABORT->"aborted"}}"}]}""")+frame("[DONE]")
        ApiProtocol.OPENAI_RESPONSES -> if(kind==Ending.NORMAL)frame("""{"type":"response.completed","response":{"status":"completed"}}""") else
            frame("""{"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"${when(kind){Ending.LENGTH->"max_output_tokens";Ending.FILTER->"content_filter";else->"other"}}"} }}""")
        ApiProtocol.ANTHROPIC_MESSAGES -> event("message_delta",
            """{"type":"message_delta","delta":{"stop_reason":"${when(kind){Ending.LENGTH->"max_tokens";Ending.FILTER->"refusal";Ending.NORMAL->"end_turn";Ending.INCOMPLETE->"pause_turn";Ending.ABORT->"aborted"}}"} }""")+
            event("message_stop","""{"type":"message_stop"}""")
        ApiProtocol.GEMINI_GENERATE_CONTENT -> frame("""{"candidates":[{"index":0,"finishReason":"${when(kind){Ending.LENGTH->"MAX_TOKENS";Ending.FILTER->"SAFETY";Ending.NORMAL->"STOP";Ending.INCOMPLETE->"OTHER";Ending.ABORT->"OTHER"}}"}]}""")
    }

    private suspend fun send(p:ApiProtocol,body:String,type:String="text/event-stream",timeout:Int=5):List<ChatEvent>{
        server.enqueue(MockResponse().setHeader("Content-Type",type).setBody(body))
        val events=withTimeout(10_000){ModelClientRouter(http).streamChat(req(p,timeout)).toList()}
        assertNotNull(server.takeRequest(3,TimeUnit.SECONDS))
        assertTrue(events.any { it==ChatEvent.RequestStarted })
        return events
    }

    private fun decision(events:List<ChatEvent>, stopped:Boolean=false):StreamTerminalDecision{
        val answer=events.filterIsInstance<ChatEvent.TextDelta>().joinToString(""){it.text}
        val thought=events.filterIsInstance<ChatEvent.ReasoningDelta>().joinToString(""){it.text}
        val finish=events.filterIsInstance<ChatEvent.Finish>().lastOrNull()
        return StreamTerminalPolicy.evaluate(stopped,events.filterIsInstance<ChatEvent.Error>().lastOrNull(),
            answer.isNotEmpty()||thought.isNotEmpty(),answer.isNotBlank(),finish?.reason,finish!=null)
    }
    private fun longTerminal(p:ApiProtocol,ending:Ending,issue:StreamTerminalIssue)=runBlocking {
        val parts=(1..80).map{"synthetic reason event $it\n"}
        val events=send(p,parts.joinToString(""){reasoning(p,it)}+end(p,ending))
        assertEquals(parts.joinToString(""),events.filterIsInstance<ChatEvent.ReasoningDelta>().joinToString(""){it.text})
        assertEquals(1,events.count{it is ChatEvent.Finish})
        assertEquals(1,server.requestCount)
        assertEquals(StreamTerminalDecision(MessageStatus.INTERRUPTED,issue),decision(events))
    }
    @Test fun chatLengthDuringLongReasoningIsNotSuccessful()=longTerminal(ApiProtocol.OPENAI_CHAT_COMPLETIONS,Ending.LENGTH,StreamTerminalIssue.OUTPUT_LIMIT)
    @Test fun responsesMaxOutputDuringLongReasoningIsNotSuccessful()=longTerminal(ApiProtocol.OPENAI_RESPONSES,Ending.LENGTH,StreamTerminalIssue.OUTPUT_LIMIT)
    @Test fun anthropicMaxTokensDuringLongReasoningIsNotSuccessful()=longTerminal(ApiProtocol.ANTHROPIC_MESSAGES,Ending.LENGTH,StreamTerminalIssue.OUTPUT_LIMIT)
    @Test fun geminiMaxTokensDuringLongReasoningIsNotSuccessful()=longTerminal(ApiProtocol.GEMINI_GENERATE_CONTENT,Ending.LENGTH,StreamTerminalIssue.OUTPUT_LIMIT)
    @Test fun chatContentFilterIsExplicit()=longTerminal(ApiProtocol.OPENAI_CHAT_COMPLETIONS,Ending.FILTER,StreamTerminalIssue.CONTENT_FILTERED)
    @Test fun responsesContentFilterIsExplicit()=longTerminal(ApiProtocol.OPENAI_RESPONSES,Ending.FILTER,StreamTerminalIssue.CONTENT_FILTERED)
    @Test fun anthropicRefusalIsExplicit()=longTerminal(ApiProtocol.ANTHROPIC_MESSAGES,Ending.FILTER,StreamTerminalIssue.CONTENT_FILTERED)
    @Test fun geminiSafetyStopIsExplicit()=longTerminal(ApiProtocol.GEMINI_GENERATE_CONTENT,Ending.FILTER,StreamTerminalIssue.CONTENT_FILTERED)
    @Test fun anthropicPauseTurnIsNotSuccessOrAutoResume()=longTerminal(ApiProtocol.ANTHROPIC_MESSAGES,Ending.INCOMPLETE,StreamTerminalIssue.INCOMPLETE)
    @Test fun chatAbortIsExplicitWithoutAutomaticRetry()=longTerminal(ApiProtocol.OPENAI_CHAT_COMPLETIONS,Ending.ABORT,StreamTerminalIssue.INCOMPLETE)
    @Test fun unknownResponsesIncompleteIsNeverNormalizedToStop()=runBlocking {
        val p=ApiProtocol.OPENAI_RESPONSES
        val events=send(p,answer(p)+end(p,Ending.INCOMPLETE))
        assertEquals("incomplete",events.filterIsInstance<ChatEvent.Finish>().single().reason)
        assertEquals(StreamTerminalDecision(MessageStatus.INTERRUPTED,StreamTerminalIssue.INCOMPLETE),decision(events))
    }
    @Test fun unknownResponsesJsonIncompleteAlsoNotSuccess()=runBlocking {
        val events=send(ApiProtocol.OPENAI_RESPONSES,
            """{"status":"incomplete","incomplete_details":{"reason":"other"},"output":[{"type":"message","content":[{"type":"output_text","text":"partial"}]}]}""","application/json")
        assertEquals("incomplete",events.filterIsInstance<ChatEvent.Finish>().single().reason)
        assertEquals(StreamTerminalDecision(MessageStatus.INTERRUPTED,StreamTerminalIssue.INCOMPLETE),decision(events))
    }
    @Test fun ordinaryStopWithOnlyRealReasoningDoesNotClaimFinalAnswer()=runBlocking {
        val p=ApiProtocol.OPENAI_CHAT_COMPLETIONS
        val events=send(p,reasoning(p,"real reasoning")+end(p,Ending.NORMAL))
        assertEquals(StreamTerminalDecision(MessageStatus.INTERRUPTED,StreamTerminalIssue.NO_ANSWER),decision(events))
    }
    @Test fun actualNormalFinalAnswersOnAllFourProtocolsRetainSuccess()=runBlocking {
        for(p in ApiProtocol.implementedValues) {
            val events=send(p,reasoning(p,"reason")+answer(p)+end(p,Ending.NORMAL))
            assertEquals(StreamTerminalDecision(MessageStatus.COMPLETED),decision(events))
        }
        assertEquals(4,server.requestCount)
    }
    @Test fun compatibleDoneWithoutReasonStillCompletesRealAnswer()=runBlocking {
        val p=ApiProtocol.OPENAI_CHAT_COMPLETIONS
        val events=send(p,answer(p)+frame("[DONE]"))
        assertNull(events.filterIsInstance<ChatEvent.Finish>().single().reason)
        assertEquals(StreamTerminalDecision(MessageStatus.COMPLETED),decision(events))
    }
    @Test fun truncationAfterReasoningPreservesPartialAndActualTypedError()=runBlocking {
        val p=ApiProtocol.OPENAI_CHAT_COMPLETIONS
        val events=send(p,reasoning(p,"partial"))
        assertEquals("partial",events.filterIsInstance<ChatEvent.ReasoningDelta>().single().text)
        assertTrue(events.filterIsInstance<ChatEvent.Error>().single().interrupted)
        assertEquals(MessageStatus.INTERRUPTED,decision(events).status)
        assertEquals(1,server.requestCount)
    }
    @Test fun localMissingTerminalCannotClaimSuccessAndUserStopStillWins() {
        assertEquals(StreamTerminalDecision(MessageStatus.INTERRUPTED,StreamTerminalIssue.INCOMPLETE),
            StreamTerminalPolicy.evaluate(false,null,true,true,null,false))
        assertEquals(MessageStatus.CANCELLED,StreamTerminalPolicy.evaluate(true,null,true,true,"length",true).status)
    }
    @Test fun actualConfiguredInactivityTimeoutPreservesReasoningWithoutRetry()=runBlocking {
        val p=ApiProtocol.OPENAI_CHAT_COMPLETIONS
        val first=reasoning(p,"first")
        server.dispatcher=object:Dispatcher(){
            override fun dispatch(request:RecordedRequest):MockResponse =
                MockResponse().setHeader("Content-Type","text/event-stream")
                    .setBody(first+" ".repeat(200)).throttleBody(first.toByteArray(Charsets.UTF_8).size.toLong(),2,TimeUnit.SECONDS)
        }
        val events=withTimeout(8_000){ModelClientRouter(http).streamChat(req(p,1)).toList()}
        assertEquals("first",events.filterIsInstance<ChatEvent.ReasoningDelta>().single().text)
        assertEquals(ChatErrorKind.TIMEOUT,events.filterIsInstance<ChatEvent.Error>().single().kind)
        assertTrue(decision(events).status!=MessageStatus.COMPLETED)
        assertEquals(1,server.requestCount)
    }

    @Test fun actualPublicReasoningDetailsStreamedWithoutEncryptedOrSignatures()=runBlocking {
        val p=ApiProtocol.OPENAI_CHAT_COMPLETIONS
        val raw=frame("""{"choices":[{"delta":{"reasoning_details":[{"type":"reasoning.summary","summary":"summary "},{"type":"reasoning.encrypted","data":"DO_NOT_DISPLAY"},{"type":"reasoning.text","text":"actual plain","signature":"DO_NOT_DISPLAY"},{"type":"unknown","text":"DO_NOT_DISPLAY"}]}}]}""")
        val events=send(p,raw+answer(p)+end(p,Ending.NORMAL))
        val thought=events.filterIsInstance<ChatEvent.ReasoningDelta>()
        assertEquals("summary actual plain",thought.joinToString(""){it.text})
        assertTrue(thought.all{it.openAiToolReasoning==null})
    }
    @Test fun actualPublicReasoningDetailsNonStreamingFallback()=runBlocking {
        val events=send(ApiProtocol.OPENAI_CHAT_COMPLETIONS,
            """{"choices":[{"message":{"role":"assistant","content":"answer","reasoning_details":[{"type":"reasoning.summary","summary":"only public summary"},{"type":"reasoning.encrypted","data":"hidden"}]},"finish_reason":"stop"}]}""","application/json")
        assertEquals("only public summary",events.filterIsInstance<ChatEvent.ReasoningDelta>().single().text)
        assertNull(events.filterIsInstance<ChatEvent.ReasoningDelta>().single().openAiToolReasoning)
    }
    @Test fun explicitReasoningFieldsKeepPriorityAndNeverDuplicateDetails()=runBlocking {
        val p=ApiProtocol.OPENAI_CHAT_COMPLETIONS
        val raw=frame("""{"choices":[{"delta":{"reasoning_content":"explicit","reasoning":"alias","reasoning_details":[{"type":"reasoning.text","text":"duplicate"}]}}]}""")
        val events=send(p,raw+answer(p)+end(p,Ending.NORMAL))
        val thought=events.filterIsInstance<ChatEvent.ReasoningDelta>().single()
        assertEquals("explicit",thought.text)
        assertEquals("explicit",thought.openAiToolReasoning)
    }
    @Test fun encryptedOrUnknownReasoningDetailsNeverBecomeText()=runBlocking {
        val p=ApiProtocol.OPENAI_CHAT_COMPLETIONS
        val raw=frame("""{"choices":[{"delta":{"reasoning_details":[{"type":"reasoning.encrypted","data":"hidden","text":"not public"},{"type":"unknown","summary":"not public"}]}}]}""")
        val events=send(p,raw+answer(p)+end(p,Ending.NORMAL))
        assertTrue(events.none{it is ChatEvent.ReasoningDelta})
        assertEquals(MessageStatus.COMPLETED,decision(events).status)
    }
}
