package com.lightchat.app.data

import com.lightchat.app.model.*
import com.lightchat.app.network.*
import com.lightchat.app.ui.chat.ChatTarget
import com.lightchat.app.ui.chat.RunIdentity
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

/** A ref is usable only after its exact bound result participates in real model admission. */
class MemoryToolPublicationTest {
    private class Store:MemoryPrivacyStore,MemoryToolConsentStore {
        var enabled=false
        override fun readGlobalEnabled()=true
        override fun readConversationEnabled(conversationId:String)=true
        override fun writeGlobalEnabled(enabled:Boolean)=true
        override fun writeConversationEnabled(conversationId:String,enabled:Boolean)=true
        override fun readToolsEnabled(conversationId:String)=enabled
        override fun writeToolsEnabled(conversationId:String,enabled:Boolean):Boolean {this.enabled=enabled;return true}
        override fun readProposalConsentStamp(conversationId:String)=if(enabled) "stamp" else null
        override fun invalidateToolConsent()=true
    }
    private val row=MemoryItem(id="internal-row",content="alpha user fact",scope=MemoryScope.CONVERSATION,
        scopeId="c",version=3)
    private val source=object:MemoryToolCandidateSource {
        override suspend fun candidates(conversationId:String,now:Long,terms:Set<String>)=listOf(row)
        override suspend fun isTombstoned(content:String)=false
    }
    private val identity=RunIdentity(ChatTarget.Persisted("c"),"run")
    private val modelId="m"
    private val defaultProfile=ApiProfile(id="p",baseUrl="https://fixture.invalid/v1")
    private data class Fixture(val profile:ApiProfile,val session:MemoryToolSession,val guard:MemoryRequestGuard,
                               val result:MemoryToolOutcome,val ref:String,val permit:DispatchPermit=DispatchPermit())
    private suspend fun fixture(profile:ApiProfile=defaultProfile):Fixture {
        val controller=MemoryPrivacyController(Store())
        assertTrue(controller.setConversationToolsEnabled("c",true,SearchMode.OFF,true))
        val read=controller.beginRead(identity,MemoryRecipient.from(profile,modelId),null,SearchMode.OFF)
        val access=controller.beginToolAccess(read,SearchMode.OFF,true)
        assertNotNull(access)
        val session=MemoryToolSession(requireNotNull(access),source,
            MemoryScope.entries.associateWith { MemoryBudget(6,700) },false,{1000L})
        session.reserveAutomatic(emptyList())
        val result=session.search("alpha")
        assertTrue(result.accepted)
        val items=Json.parseToJsonElement(result.content).jsonObject["items"]!!.jsonArray
        assertEquals(1,items.size)
        val ref=items.single().jsonObject["ref"]!!.jsonPrimitive.content
        return Fixture(profile,session,session.requestGuard(false),result,ref)
    }
    private fun request(f:Fixture, callId:String="call",toolName:String="memory_search",
                        body:String=f.result.content,permit:DispatchPermit?=f.permit,
                        includeResult:Boolean=true):ChatRequest {
        val messages=if(includeResult) listOf(
            WireMessage("user","actual question"),
            WireMessage("assistant","",toolCalls=listOf(WireToolCall(callId,toolName,"""{"query":"alpha"}"""))),
            WireMessage("tool",body,toolCallId=callId,toolName=toolName),
        ) else listOf(WireMessage("user","no result in this admitted request"))
        return ChatRequest(profile=f.profile,modelId=modelId,messages=messages,conversationId="c",
            memoryPrivacy=f.guard,dispatchPermit=permit)
    }
    private fun open(f:Fixture,request:ChatRequest)=dispatchModelIfAllowed(request,f.profile.baseUrl.toHttpUrl()){ "opened" }

    @Test fun localGeneratedJsonAndFirstAdmittedSchemaWithoutResultCannotPublish() = runBlocking {
        val f=fixture()
        assertNull(f.session.resolveTarget(f.ref))
        assertTrue(f.session.bindSearchResult("call",f.result))
        assertTrue(open(f,request(f,includeResult=false)) is DispatchOutcome.Opened)
        assertTrue(f.guard.hasAdmitted)
        assertNull(f.session.resolveTarget(f.ref))
        assertTrue(open(f,request(f)) is DispatchOutcome.Opened)
        assertEquals(row.id,f.session.resolveTarget(f.ref)?.id)
    }

    @Test fun wrongToolNameWrongCallIdAndModifiedBodyNeverPublish() = runBlocking {
        val f=fixture()
        assertTrue(f.session.bindSearchResult("call",f.result))
        for(bad in listOf(request(f,callId="other"),request(f,toolName="memory_propose"),
            request(f,body=f.result.content+" "))) {
            assertTrue(open(f,bad) is DispatchOutcome.Opened)
            assertNull(f.session.resolveTarget(f.ref))
        }
        assertTrue(open(f,request(f)) is DispatchOutcome.Opened)
        assertEquals(row.id,f.session.resolveTarget(f.ref)?.id)
    }

    @Test fun forgedOutcomeWithSameJsonAndRepeatedBindingCannotPublish() = runBlocking {
        val f=fixture()
        val forged=MemoryToolOutcome(f.result.content,true)
        assertFalse(f.session.bindSearchResult("forged",forged))
        assertTrue(open(f,request(f,callId="forged")) is DispatchOutcome.Opened)
        assertNull(f.session.resolveTarget(f.ref))
        assertTrue(f.session.bindSearchResult("call",f.result))
        assertFalse(f.session.bindSearchResult("another",f.result))
        assertTrue(open(f,request(f)) is DispatchOutcome.Opened)
        assertEquals(row.id,f.session.resolveTarget(f.ref)?.id)
    }

    @Test fun pausedOrUnopenedFittedRequestCannotPublishEvenAfterPreviousAdmission() = runBlocking {
        val f=fixture()
        assertTrue(f.session.bindSearchResult("call",f.result))
        val permit=DispatchPermit()
        permit.setForegroundBeforeFirstDispatch(false)
        val exact=request(f,permit=permit)
        assertEquals(DispatchOutcome.Paused,open(f,exact))
        assertNull(f.session.resolveTarget(f.ref))
        permit.setForegroundBeforeFirstDispatch(true)
        assertEquals(DispatchOutcome.NotOpened,dispatchModelIfAllowed(exact,f.profile.baseUrl.toHttpUrl()){ null as String? })
        assertNull(f.session.resolveTarget(f.ref))
        assertTrue(open(f,exact) is DispatchOutcome.Opened)
        assertEquals(row.id,f.session.resolveTarget(f.ref)?.id)
    }

    @Test fun revokeAfterLookupPreventsOpenerAndRefEvenWithExactBoundResult() = runBlocking {
        val f=fixture()
        assertTrue(f.session.bindSearchResult("call",f.result))
        f.session.revoke()
        assertEquals(DispatchOutcome.MemoryDenied,open(f,request(f)))
        assertNull(f.session.resolveTarget(f.ref))
    }

    @Test fun exactPreviouslyAdmittedOwnerCanAuthorizeOneLocalPendingCommitBoundary() = runBlocking {
        val f=fixture()
        val stamp=requireNotNull(f.session.proposalConsentStamp())
        val permit=DispatchPermit()
        assertFalse(f.session.authorizeProposal(identity,permit,stamp))
        assertFalse(permit.hasAdmittedFirst)
        assertTrue(open(f,request(f,permit=permit,includeResult=false)) is DispatchOutcome.Opened)
        assertTrue(f.session.authorizeProposal(identity,permit,stamp))
        assertFalse(f.session.authorizeProposal(RunIdentity(identity.target,"other"),permit,stamp))
        assertFalse(f.session.authorizeProposal(identity,permit,"different"))
        permit.revoke()
        assertFalse(f.session.authorizeProposal(identity,permit,stamp))
    }

    @Test fun revokedToolAndUnadmittedOwnerCannotAuthorizeProposal() = runBlocking {
        val f=fixture()
        val stamp=requireNotNull(f.session.proposalConsentStamp())
        val permit=DispatchPermit()
        assertFalse(f.session.authorizeProposal(identity,permit,stamp))
        assertFalse(permit.hasAdmittedFirst)
        assertTrue(open(f,request(f,permit=permit,includeResult=false)) is DispatchOutcome.Opened)
        f.session.revoke()
        assertFalse(f.session.authorizeProposal(identity,permit,stamp))
    }

    @Test fun missingOwnerPermitNeverAdmitsModelToolSchemaOrAnyResult() = runBlocking {
        val f=fixture()
        assertTrue(f.session.bindSearchResult("call",f.result))
        assertEquals(DispatchOutcome.MemoryDenied,open(f,request(f,permit=null,includeResult=false)))
        assertEquals(DispatchOutcome.MemoryDenied,open(f,request(f,permit=null)))
        assertNull(f.session.resolveTarget(f.ref))
        assertFalse(f.guard.hasAdmitted)
    }

    @Test fun anotherPreviouslyAdmittedPermitCannotBorrowThisRunOrCommitProposal() = runBlocking {
        val f=fixture()
        assertTrue(f.session.bindSearchResult("call",f.result))
        val stamp=requireNotNull(f.session.proposalConsentStamp())
        assertTrue(open(f,request(f,includeResult=false)) is DispatchOutcome.Opened)
        val foreign=DispatchPermit()
        assertTrue(dispatchIfAllowed(foreign) { "other owner" } is DispatchOutcome.Opened)
        assertTrue(foreign.hasAdmittedFirst)
        assertEquals(DispatchOutcome.MemoryDenied,open(f,request(f,permit=foreign)))
        assertFalse(f.session.authorizeProposal(identity,foreign,stamp))
        assertNull(f.session.resolveTarget(f.ref))
        assertTrue(open(f,request(f)) is DispatchOutcome.Opened)
        assertEquals(row.id,f.session.resolveTarget(f.ref)?.id)
        assertTrue(f.session.authorizeProposal(identity,f.permit,stamp))
    }

    private fun actualWire(protocol:ApiProtocol)=runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(400)
                .setHeader("Content-Type","application/json")
                .setBody("""{"error":{"message":"fixture stop"}}"""))
            val profile=ApiProfile(id="p",protocol=protocol,baseUrl=server.url("/v1").toString(),
                apiKey="synthetic-only",allowInsecureHttp=true,timeoutSeconds=2)
            val f=fixture(profile)
            assertTrue(f.session.bindSearchResult("call",f.result))
            assertNull(f.session.resolveTarget(f.ref))
            val router=ModelClientRouter(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
            val events=withTimeout(5000) { router.streamChat(request(f)).toList() }
            assertTrue(events.any { it == ChatEvent.RequestStarted })
            assertEquals(1,server.requestCount)
            assertEquals(row.id,f.session.resolveTarget(f.ref)?.id)
        }
    }
    @Test fun actualChatCompletionsAdmissionPublishesExactBoundResult()=actualWire(ApiProtocol.OPENAI_CHAT_COMPLETIONS)
    @Test fun actualResponsesAdmissionPublishesExactBoundResult()=actualWire(ApiProtocol.OPENAI_RESPONSES)
    @Test fun actualAnthropicAdmissionPublishesExactBoundResult()=actualWire(ApiProtocol.ANTHROPIC_MESSAGES)
    @Test fun actualGeminiAdmissionPublishesExactBoundResult()=actualWire(ApiProtocol.GEMINI_GENERATE_CONTENT)
}
