package com.lightchat.app.ui.chat

import com.lightchat.app.domain.BudgetPlan
import com.lightchat.app.domain.ContextBudget
import com.lightchat.app.domain.RequestBudgetPolicy
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.GenerationParams
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.ModelCapabilities
import com.lightchat.app.model.ModelInfo
import com.lightchat.app.model.Role
import com.lightchat.app.model.SearchMode
import com.lightchat.app.model.TokenUsage
import com.lightchat.app.model.toJson
import com.lightchat.app.network.ChatEvent
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.ModelClientRouter
import com.lightchat.app.network.WireMessage
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class ContextBudgetPresentationTest {
    private val chat=ApiProtocol.OPENAI_CHAT_COMPLETIONS
    private val gemini=ApiProtocol.GEMINI_GENERATE_CONTENT
    private val unknown=ModelInfo("p","m")
    private val manual=GenerationParams(contextLimit=1_000_000)

    @Test fun unknownWindowUsesAutomatic12000UntilManualMillion() {
        val before=ContextBudgetPresentationPolicy.plan(chat,unknown,GenerationParams())
        val after=ContextBudgetPresentationPolicy.plan(chat,unknown,manual)
        assertEquals(12000,before.limitTokens)
        assertTrue(before.defaultLimit)
        assertEquals(1_000_000,after.limitTokens)
        assertFalse(after.defaultLimit)
        assertEquals(1_000_000,after.requestedInputLimit)
    }

    @Test fun knownTotalCapAndActualOutputReserveWinsOverRequestedMillion() {
        val model=unknown.copy(contextWindow=128000)
        val display=ContextBudgetPresentationPolicy.plan(chat,model,manual)
        assertEquals(115200,display.limitTokens)
        assertEquals(1_000_000,display.requestedInputLimit)
        assertEquals(128000,display.providerTotalLimit)
        assertEquals(12800,display.reservedOutputTokens)
    }

    @Test fun explicitOutputReserveChangesEffectiveInputLimitNotProviderWindow() {
        val model=unknown.copy(contextWindow=128000)
        val display=ContextBudgetPresentationPolicy.plan(chat,model,manual.copy(maxOutputTokens=4000))
        assertEquals(124000,display.limitTokens)
        assertEquals(128000,display.providerTotalLimit)
        assertEquals(4000,display.reservedOutputTokens)
    }

    @Test fun geminiIndependentProviderInputCapNotTotalIsAuthoritative() {
        val model=unknown.copy(contextWindow=900000,maxOutputTokens=16000,
            capabilitiesJson=ModelCapabilities(providerInputTokenLimit=900000).toJson())
        val d=ContextBudgetPresentationPolicy.plan(gemini,model,manual.copy(maxOutputTokens=10000))
        assertEquals(900000,d.limitTokens)
        assertEquals(900000,d.providerInputLimit)
        assertNull(d.providerTotalLimit)
        assertEquals(10000,d.reservedOutputTokens)
    }

    @Test fun outputAboveModelLimitIsClampedToDeclaredCap() {
        val d=ContextBudgetPresentationPolicy.plan(chat,unknown.copy(contextWindow=4096,maxOutputTokens=800),
            manual.copy(maxOutputTokens=900))
        assertNull(d.budgetProblem)
        assertEquals(3296,d.limitTokens)
        assertEquals(800,d.reservedOutputTokens)
    }

    private fun node(id:String,parent:String?,role:Role,content:String,usage:TokenUsage?=null)=
        MessageNode(id=id,conversationId="same",parentId=parent,role=role,content=content,usage=usage)

    @Test fun nextHistoryEstimateAndPreviousReportedPromptAreDistinct() {
        val path=listOf(node("u",null,Role.USER,"abcd".repeat(20)),
            node("a","u",Role.ASSISTANT,"efgh".repeat(30),TokenUsage(promptTokens=3)))
        val model=unknown.copy(contextWindow=128000)
        val presentation=ContextBudgetPresentationPolicy.plan(chat,model,manual)
        val tracker=ChatUsageTracker()
        val usage=tracker.contextUsage(path,path,path,"a",model,nextBudget=presentation)
        assertEquals(115200,usage.limitTokens)
        assertEquals(50,usage.usedTokens)
        assertTrue(usage.estimated)
        assertEquals(3,usage.lastReportedPromptTokens)
    }

    @Test fun changingCapOnSameModelAndHistoryUpdatesActualDenominatorNotHistoricalUsage() {
        val path=listOf(node("u",null,Role.USER,"abcd"),node("a","u",Role.ASSISTANT,"efgh",
            TokenUsage(promptTokens=19)))
        val tracker=ChatUsageTracker()
        val before=tracker.contextUsage(path,path,path,"a",unknown,
            nextBudget=ContextBudgetPresentationPolicy.plan(chat,unknown,GenerationParams()))
        val after=tracker.contextUsage(path,path,path,"a",unknown,
            nextBudget=ContextBudgetPresentationPolicy.plan(chat,unknown,manual))
        assertEquals(12000,before.limitTokens)
        assertEquals(1_000_000,after.limitTokens)
        assertEquals(2,before.usedTokens)
        assertEquals(2,after.usedTokens)
        assertEquals(19,before.lastReportedPromptTokens)
        assertEquals(19,after.lastReportedPromptTokens)
    }

    @Test fun actualSameConversationNextRequestCanRetainHistoricalTextBeyondOldAutoCap() = runBlocking {
        val server=MockWebServer().also{it.start()}
        val http=OkHttpClient()
        try {
            val earlier="retained older user text "+("abcd".repeat(7000))
            val other="middle assistant text "+("efgh".repeat(5000))
            val path=listOf(
                node("u0",null,Role.USER,earlier),
                node("a0","u0",Role.ASSISTANT,other),
                node("u1","a0",Role.USER,"more recent user"),
                node("a1","u1",Role.ASSISTANT,"more recent assistant",TokenUsage(promptTokens=11200)),
                node("u2","a1",Role.USER,"current request"),
            )
            suspend fun recorded(params:GenerationParams):List<String> {
                val plan=RequestBudgetPolicy.plan(RequestBudgetPolicy.limits(chat,unknown),params.contextLimit,params.maxOutputTokens)
                    as BudgetPlan.Ready
                val context=ContextBudget.buildContext(path,maxInputTokens=plan.inputLimit)
                val req=ChatRequest(
                    profile=ApiProfile(protocol=chat,baseUrl=server.url("/v1").toString(),apiKey="fixture-only",
                        hasApiKey=true,allowInsecureHttp=true,timeoutSeconds=5),
                    modelId="m",messages=emptyList(),conversationId="same",maxOutputTokens=plan.wireMaxOutputTokens,
                )
                val prompt=RuntimePromptContext("synthetic", "m",plan.inputLimit,context.estimatedTokens,
                    context.remainingTokens,context.droppedCount,context.droppedSummary,null,SearchMode.OFF,false,false)
                val fit=FinalRequestBudget.fit(RequestEnvelope(req,context.messages,prompt,
                    emptyList<MemoryItem>(),emptyList<WireMessage>(),plan.inputLimit))
                assertTrue(fit is FitResult.Accepted)
                server.enqueue(MockResponse().setHeader("Content-Type","text/event-stream").setBody(
                    """data: {"choices":[{"delta":{"content":"reply"},"finish_reason":"stop"}]}"""+"\n\ndata: [DONE]\n\n"))
                val events=withTimeout(10000) { FinalRequestBudget.streamIfFit(fit,ModelClientRouter(http)::streamChat).toList() }
                assertTrue(events.any{it is ChatEvent.Finish})
                val obj=Json.parseToJsonElement(server.takeRequest().body.readUtf8()) as JsonObject
                return (obj["messages"] as JsonArray).mapNotNull{((it as? JsonObject)?.get("content") as? JsonPrimitive)?.content}
            }
            assertFalse(recorded(GenerationParams()).contains(earlier))
            assertTrue(recorded(manual).contains(earlier))
            assertEquals(2,server.requestCount)
        } finally {
            http.dispatcher.cancelAll();server.shutdown()
            http.dispatcher.executorService.shutdown();http.connectionPool.evictAll()
        }
    }
}
