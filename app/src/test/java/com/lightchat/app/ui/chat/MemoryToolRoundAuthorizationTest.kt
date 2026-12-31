package com.lightchat.app.ui.chat

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.SearchMode
import com.lightchat.app.network.ChatErrorKind
import com.lightchat.app.network.ChatEvent
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.DispatchPermit
import com.lightchat.app.network.ModelClientRouter
import com.lightchat.app.network.WireMessage
import com.lightchat.app.network.WireToolCall
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * Actual four-provider model HTTP/SSE and actual continuation wire. Local
 * result content is deliberately a bounded synthetic tool-port fixture;
 * real retrieval and proposal storage have independent contract tests.
 */
class MemoryToolRoundAuthorizationTest {
    private lateinit var model: MockWebServer
    private lateinit var http: OkHttpClient
    private val owner = ChatTarget.Persisted("memory-fixture-conversation")
    private val targetLease = true
    private val rawQuery = """{"query":"synthetic fixture"}"""
    private val rawProposal = """{"operation":"CREATE","category":"PREFERENCE","content":"I prefer tea","source_quote":"I prefer tea"}"""
    private val searchResult = """{"status":"ok","results":[{"ref":"opaque-fixture","content":"synthetic memory result"}]}"""
    private val proposalResult = """{"status":"pending_review","receipt":"opaque-fixture"}"""

    @Before fun setUp() {
        model = MockWebServer().also { it.start() }
        http = OkHttpClient()
    }
    @After fun tearDown() {
        http.dispatcher.cancelAll()
        model.shutdown()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun request(policy: MemoryToolRoundAuthorization, protocol: ApiProtocol,
                        mode: SearchMode = SearchMode.OFF, capability: Boolean? = true,
                        lease: Boolean = targetLease, source: Boolean = true) = ChatRequest(
        profile = ApiProfile(
            protocol = protocol,
            baseUrl = model.url(if (protocol == ApiProtocol.GEMINI_GENERATE_CONTENT) "/v1beta" else "/v1").toString(),
            apiKey = "fixture-only", hasApiKey = true, allowInsecureHttp = true, timeoutSeconds = 5,
        ),
        modelId = when (protocol) {
            ApiProtocol.ANTHROPIC_MESSAGES -> "claude-sonnet-4-5"
            ApiProtocol.GEMINI_GENERATE_CONTENT -> "gemini-2.0-flash"
            else -> "test-m1"
        },
        conversationId = owner.id,
        messages = listOf(WireMessage("user", "I prefer tea")),
        tools = policy.offered(owner, mode, capability, lease, source),
        dispatchPermit = DispatchPermit(),
    )

    private fun frame(data: String) = "data: $data\n\n"
    private fun event(type: String, data: String) = "event: $type\ndata: $data\n\n"

    private fun toolBody(protocol: ApiProtocol, call: WireToolCall, validTerminal: Boolean = true,
                         truncate: Boolean = false): String {
        val encoded = JsonPrimitive(call.arguments).toString()
        val id = JsonPrimitive(call.id).toString()
        val name = JsonPrimitive(call.name).toString()
        return when (protocol) {
            ApiProtocol.OPENAI_CHAT_COMPLETIONS -> {
                val begin = frame("""{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":$id,"type":"function","function":{"name":$name,"arguments":$encoded}}]}}]}""")
                if (truncate) begin else begin + frame(
                    """{"choices":[{"index":0,"delta":{},"finish_reason":"${if (validTerminal) "tool_calls" else "length"}"}]}"""
                ) + frame("[DONE]")
            }
            ApiProtocol.OPENAI_RESPONSES -> {
                val item = """{"type":"function_call","id":"fc_fixture","call_id":$id,"name":$name,"arguments":$encoded}"""
                val begin = frame("""{"type":"response.output_item.added","item":$item}""")
                if (truncate) begin else begin + frame(if (validTerminal) {
                    """{"type":"response.completed","response":{"status":"completed","output":[$item]}}"""
                } else {
                    """{"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"output":[$item]}}"""
                })
            }
            ApiProtocol.ANTHROPIC_MESSAGES -> {
                val begin = event("content_block_start",
                    """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":$id,"name":$name,"input":${call.arguments}}}""")
                if (truncate) begin else begin +
                    event("content_block_stop", """{"type":"content_block_stop","index":0}""") +
                    event("message_delta", """{"type":"message_delta","delta":{"stop_reason":"${if (validTerminal) "tool_use" else "max_tokens"}"}}""") +
                    event("message_stop", """{"type":"message_stop"}""")
            }
            ApiProtocol.GEMINI_GENERATE_CONTENT -> {
                val part = """{"functionCall":{"id":$id,"name":$name,"args":${call.arguments}}}"""
                if (truncate) frame("""{"candidates":[{"index":0,"content":{"parts":[$part]}}]}""") else
                    frame("""{"candidates":[{"index":0,"content":{"parts":[$part]},"finishReason":"${if (validTerminal) "STOP" else "MAX_TOKENS"}"}]}""")
            }
        }
    }

    private fun answer(protocol: ApiProtocol): String = when (protocol) {
        ApiProtocol.OPENAI_CHAT_COMPLETIONS -> frame("""{"choices":[{"delta":{"content":"answer"},"finish_reason":"stop"}]}""") + frame("[DONE]")
        ApiProtocol.OPENAI_RESPONSES -> frame("""{"type":"response.output_text.delta","delta":"answer"}""") +
            frame("""{"type":"response.completed","response":{"status":"completed"}}""")
        ApiProtocol.ANTHROPIC_MESSAGES -> event("content_block_delta",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"answer"}}""") +
            event("message_delta", """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""") +
            event("message_stop", """{"type":"message_stop"}""")
        ApiProtocol.GEMINI_GENERATE_CONTENT -> frame("""{"candidates":[{"index":0,"content":{"parts":[{"text":"answer"}]},"finishReason":"STOP"}]}""")
    }

    private suspend fun modelRound(request: ChatRequest, data: String): Pair<List<ChatEvent>, JsonObject> {
        model.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(data))
        val events = withTimeout(10_000) { ModelClientRouter(http).streamChat(request).toList() }
        assertTrue(events.any { it == ChatEvent.RequestStarted })
        val captured = requireNotNull(model.takeRequest(3, TimeUnit.SECONDS))
        return events to (Json.parseToJsonElement(captured.body.readUtf8()) as JsonObject)
    }

    private fun decide(policy: MemoryToolRoundAuthorization, request: ChatRequest,
                       events: List<ChatEvent>, mode: SearchMode = SearchMode.OFF,
                       capability: Boolean? = true, lease: Boolean = true, ownerAllowed: Boolean = true,
                       malformed: Boolean = false, source: Boolean = true) = policy.decide(
        request, owner, mode, capability, lease, source,
        events.filterIsInstance<ChatEvent.ToolCall>().flatMap { it.calls },
        events.filterIsInstance<ChatEvent.Finish>().lastOrNull(),
        events.filterIsInstance<ChatEvent.Error>().firstOrNull(), ownerAllowed, malformed,
        // Validate the exact synthetic proposal payload at the local port.
        // The real strict parser and transaction are tested separately.
        { it == rawProposal },
    )

    private fun positive(protocol: ApiProtocol, proposal: Boolean) = runBlocking {
        val policy = MemoryToolRoundAuthorization()
        val request = request(policy, protocol)
        val spec = if (proposal) "memory_propose" else "memory_search"
        val call = WireToolCall("fixture-call", spec, if (proposal) rawProposal else rawQuery)
        val (events, wire) = modelRound(request, toolBody(protocol, call))
        val decision = decide(policy, request, events)
        val approved = decision as? MemoryToolRoundDecision.Approved
        if (approved != null) {
            val outcome = if (proposal) proposalResult else searchResult
            val next = policy.continuation(request, approved, "", listOf(outcome), true)
            if (next != null) {
                val actual = next.copy(tools = policy.offered(owner, SearchMode.OFF, true, true, true))
                val (followup, second) = modelRound(actual, answer(protocol))
                assertTrue(followup.any { it is ChatEvent.TextDelta && it.text == "answer" })
                val serialized = second.toString()
                assertTrue("Result must travel at a protocol's tool position", serialized.contains(
                    when (protocol) {
                        ApiProtocol.OPENAI_CHAT_COMPLETIONS -> "\"role\":\"tool\""
                        ApiProtocol.OPENAI_RESPONSES -> "function_call_output"
                        ApiProtocol.ANTHROPIC_MESSAGES -> "tool_result"
                        ApiProtocol.GEMINI_GENERATE_CONTENT -> "functionResponse"
                    }
                ))
                assertTrue(serialized.contains(if (proposal) "pending_review" else "synthetic memory result"))
                assertTrue(serialized.contains(spec))
                assertTrue(actual.messages.last().role == "tool")
                assertEquals(actual.messages[actual.messages.lastIndex-1].toolCalls.single().id, actual.messages.last().toolCallId)
            }
        }
        assertEquals("A legal tool exchange must make the actual second HTTP request", 2, model.requestCount)
        assertTrue(wire.toString().contains(spec))
        assertTrue(approved != null)
    }

    @Test fun chatMemoryQueryActualSecondWire() = positive(ApiProtocol.OPENAI_CHAT_COMPLETIONS, false)
    @Test fun responsesMemoryQueryActualSecondWire() = positive(ApiProtocol.OPENAI_RESPONSES, false)
    @Test fun anthropicMemoryQueryActualSecondWire() = positive(ApiProtocol.ANTHROPIC_MESSAGES, false)
    @Test fun geminiMemoryQueryActualSecondWire() = positive(ApiProtocol.GEMINI_GENERATE_CONTENT, false)
    @Test fun chatMemoryProposalActualSecondWire() = positive(ApiProtocol.OPENAI_CHAT_COMPLETIONS, true)
    @Test fun responsesMemoryProposalActualSecondWire() = positive(ApiProtocol.OPENAI_RESPONSES, true)
    @Test fun anthropicMemoryProposalActualSecondWire() = positive(ApiProtocol.ANTHROPIC_MESSAGES, true)
    @Test fun geminiMemoryProposalActualSecondWire() = positive(ApiProtocol.GEMINI_GENERATE_CONTENT, true)

    @Test fun onlyExplicitLiveOrdinaryGetsToolsIndependentOfSearch() {
        val policy = MemoryToolRoundAuthorization()
        assertTrue(policy.offered(owner, SearchMode.OFF, true, false, true).isEmpty())
        assertTrue(policy.offered(owner, SearchMode.AUTO, true, true, true).size == 2)
        assertTrue(policy.offered(owner, SearchMode.ON, true, true, true).size == 2)
        assertTrue(policy.offered(owner, SearchMode.OFF, false, true, true).isEmpty())
        assertTrue(policy.offered(ChatTarget.Temporary("tmp", 1), SearchMode.OFF, true, true, true).isEmpty())
        assertEquals(setOf("memory_search","memory_propose"),
            policy.offered(owner, SearchMode.OFF, null, true, true).map { it.name }.toSet())
    }

    @Test fun noFreshUserSourceNeverAdvertisesProposal() {
        assertEquals(listOf("memory_search"),
            MemoryToolRoundAuthorization().offered(owner, SearchMode.OFF, true, true, false).map { it.name })
    }

    private suspend fun positiveRound(policy: MemoryToolRoundAuthorization, req: ChatRequest, call: WireToolCall) =
        decide(policy, req, modelRound(req, toolBody(req.profile.protocol, call)).first)

    @Test fun twoReadsAndOneProposalAcrossSeparateRoundsOnly() = runBlocking {
        val policy = MemoryToolRoundAuthorization()
        val request = request(policy, ApiProtocol.OPENAI_CHAT_COMPLETIONS)
        val first = positiveRound(policy, request, WireToolCall("id-1","memory_search", rawQuery))
        assertTrue(first is MemoryToolRoundDecision.Approved)
        val second = positiveRound(policy, request.copy(tools=policy.offered(owner,SearchMode.OFF,true,true,true)),
            WireToolCall("id-2","memory_search", rawQuery))
        assertTrue(second is MemoryToolRoundDecision.Approved)
        assertEquals(listOf("memory_propose"),policy.offered(owner,SearchMode.OFF,true,true,true).map { it.name })
        val thirdReq = request.copy(tools=policy.offered(owner,SearchMode.OFF,true,true,true))
        val third = positiveRound(policy, thirdReq, WireToolCall("id-3","memory_propose",rawProposal))
        assertTrue(third is MemoryToolRoundDecision.Approved)
        assertTrue(policy.offered(owner,SearchMode.OFF,true,true,true).isEmpty())
        assertTrue(positiveRound(policy, thirdReq, WireToolCall("id-4","memory_propose",rawProposal))
            is MemoryToolRoundDecision.Rejected)
    }

    @Test fun duplicateAcrossRoundsRejected() = runBlocking {
        val policy = MemoryToolRoundAuthorization()
        val req = request(policy, ApiProtocol.OPENAI_CHAT_COMPLETIONS)
        val call = WireToolCall("repeated","memory_search",rawQuery)
        assertTrue(positiveRound(policy,req,call) is MemoryToolRoundDecision.Approved)
        assertTrue(positiveRound(policy,req,call) is MemoryToolRoundDecision.Rejected)
    }

    @Test fun revokedLateResultCannotBecomeContinuation() = runBlocking {
        val policy = MemoryToolRoundAuthorization()
        val req = request(policy, ApiProtocol.OPENAI_CHAT_COMPLETIONS)
        val approved = positiveRound(policy,req,WireToolCall("id-1","memory_search",rawQuery))
        assertTrue(approved is MemoryToolRoundDecision.Approved)
        req.dispatchPermit!!.revoke()
        assertNull(policy.continuation(req,approved as MemoryToolRoundDecision.Approved,"",listOf(searchResult),true))
        assertEquals(1,model.requestCount)
    }

    @Test fun mixedMalformedUnadvertisedAndRequiredWebOnlyNeverApprove() = runBlocking {
        val policy = MemoryToolRoundAuthorization()
        val req = request(policy, ApiProtocol.OPENAI_CHAT_COMPLETIONS)
        val (events,_) = modelRound(req,toolBody(req.profile.protocol,WireToolCall("id","memory_search",rawQuery)))
        assertTrue(decide(policy,req.copy(tools=emptyList()),events) is MemoryToolRoundDecision.Rejected)
        assertTrue(decide(policy,req.copy(requireToolCall=true),events,mode=SearchMode.ON) is MemoryToolRoundDecision.Rejected)
        assertTrue(decide(policy,req,events,lease=false) is MemoryToolRoundDecision.Rejected)
        assertTrue(decide(policy,req,events,capability=false) is MemoryToolRoundDecision.Rejected)
        assertTrue(decide(policy,req,events,ownerAllowed=false) is MemoryToolRoundDecision.Rejected)
        assertTrue(decide(policy,req,events,malformed=true) is MemoryToolRoundDecision.Rejected)
        assertTrue(decide(policy,req.copy(conversationId="another"),events) is MemoryToolRoundDecision.Rejected)
        val unauthorized=events.map { if(it is ChatEvent.ToolCall) ChatEvent.ToolCall(it.calls+WireToolCall("bad","web_search",rawQuery)) else it }
        assertTrue(decide(policy,req,unauthorized) is MemoryToolRoundDecision.Rejected)
        assertEquals(1,model.requestCount)
    }

    @Test fun wrongShapeAndDuplicateKeysRejectWholeBatch() = runBlocking {
        val policy = MemoryToolRoundAuthorization()
        val req = request(policy,ApiProtocol.OPENAI_CHAT_COMPLETIONS)
        for (args in listOf("""{"query":12}""","""{"query":"a","query":"b"}""","""{"query":"x","extra":"x"}""","""{"query":""}""")) {
            val (events,_) = modelRound(req,toolBody(req.profile.protocol,WireToolCall("id","memory_search",args)))
            assertTrue(decide(policy,req,events) is MemoryToolRoundDecision.Rejected)
        }
    }

    @Test fun fourProtocolPartialOrWrongTerminalNeverApprove() = runBlocking {
        for (protocol in ApiProtocol.entries) {
            val policy = MemoryToolRoundAuthorization()
            val req = request(policy,protocol)
            val call=WireToolCall("id","memory_search",rawQuery)
            for (truncate in listOf(false,true)) {
                val (events,_) = modelRound(req,toolBody(protocol,call,false,truncate))
                val outcome=decide(policy,req,events)
                // A transport interruption that suppressed all partial calls
                // may be Rejected or Complete; never authorizes local access.
                assertFalse(outcome is MemoryToolRoundDecision.Approved)
                assertTrue(events.any { it is ChatEvent.Error || it is ChatEvent.Finish })
            }
        }
    }

    @Test fun plainAnswerDoesNotRequireMemoryToolCall() = runBlocking {
        val policy=MemoryToolRoundAuthorization()
        val req=request(policy,ApiProtocol.OPENAI_CHAT_COMPLETIONS)
        val (events,_)=modelRound(req,answer(req.profile.protocol))
        assertTrue(decide(policy,req,events) is MemoryToolRoundDecision.Complete)
    }

    @Test fun allProtocolsCanRequestMemoryWhileWebIsAlsoAdvertised() = runBlocking {
        for (protocol in ApiProtocol.entries) {
            val router = TurnToolRouter()
            val policy = MemoryToolRoundAuthorization()
            val base = request(policy,protocol,mode=SearchMode.AUTO)
            val req = base.copy(tools=router.offered(true,false,base.tools))
            val (events, first) = modelRound(req,toolBody(protocol,WireToolCall("m","memory_search",rawQuery)))
            for (key in listOf("memory_search","memory_propose","web_search")) assertTrue(first.toString().contains(key))
            val decision = router.decide(req,SearchMode.AUTO,events.filterIsInstance<ChatEvent.ToolCall>().flatMap { it.calls },
                events.filterIsInstance<ChatEvent.Finish>().last(),true,false,true,false) {
                decide(policy,req,events,mode=SearchMode.AUTO)
            }
            val approved=decision as TurnDecision.Approved
            val next=requireNotNull(router.continuation(approved,"",null,listOf(searchResult),emptyList(),true))
            assertNull(router.continuation(approved,"",null,listOf(searchResult),emptyList(),true))
            val (response,second)=modelRound(next,answer(protocol))
            assertTrue(second.toString().contains("synthetic memory result"))
            assertTrue(response.any { it is ChatEvent.TextDelta && it.text=="answer" })
        }
    }

    @Test fun malformedMixedCallsNeverReachEitherPort() {
        val policy = MemoryToolRoundAuthorization()
        val router = TurnToolRouter()
        val base = request(policy, ApiProtocol.OPENAI_CHAT_COMPLETIONS, mode=SearchMode.AUTO)
        val req = base.copy(tools=router.offered(true,false,base.tools))
        val local=WireToolCall("m","memory_search",rawQuery)
        val external=WireToolCall("e","web_search",rawQuery)
        val batches=listOf(listOf(local,external.copy(id="m")),
            listOf(local,external.copy(arguments="""{"query":"a","query":"b"}""")),
            listOf(local,external.copy(name="invented")),listOf(local,external,external,local))
        for (bad in batches) {
            val result=router.decide(req,SearchMode.AUTO,bad,ChatEvent.Finish("tool_calls"),true,false,true,false) {
                error("Malformed batch reached local authorization")
            }
            assertTrue(result is TurnDecision.Rejected)
        }
        for (bad in listOf(false to true,true to false)) {
            val result=router.decide(req,SearchMode.AUTO,listOf(local,external),ChatEvent.Finish("tool_calls"),
                bad.first,false,bad.second,false) { error("Revoked") }
            assertTrue(result is TurnDecision.Rejected)
        }
    }
}
