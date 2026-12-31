package com.lightchat.app.data

import com.lightchat.app.domain.ContextBudget
import com.lightchat.app.model.*
import com.lightchat.app.network.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import com.lightchat.app.ui.chat.ChatTarget
import com.lightchat.app.ui.chat.RunIdentity
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class MemoryToolSessionTest {
    private class Store : MemoryPrivacyStore, MemoryToolConsentStore {
        private val on=mutableSetOf<String>()
        override fun readGlobalEnabled()=true
        override fun readConversationEnabled(conversationId:String)=true
        override fun writeGlobalEnabled(enabled:Boolean)=true
        override fun writeConversationEnabled(conversationId:String,enabled:Boolean)=true
        override fun readToolsEnabled(conversationId:String)=conversationId in on
        override fun writeToolsEnabled(conversationId:String,enabled:Boolean):Boolean {
            if(enabled) on+=conversationId else on-=conversationId
            return true
        }
        override fun readProposalConsentStamp(conversationId:String)=if(conversationId in on) "local-consent:$conversationId" else null
        override fun invalidateToolConsent()=true
    }
    private class Source(var rows:List<MemoryItem>):MemoryToolCandidateSource {
        var calls=0
        var lastConversation:String?=null
        var lastTerms:Set<String> = emptySet()
        var onRead:(()->Unit)?=null
        val tombstones=mutableSetOf<String>()
        override suspend fun candidates(conversationId:String,now:Long,terms:Set<String>):List<MemoryItem> {
            calls++; lastConversation=conversationId; lastTerms=terms
            onRead?.invoke()
            return rows
        }
        override suspend fun isTombstoned(content:String)=content in tombstones
    }
    private val now=1000L
    private val profile=ApiProfile(id="p",baseUrl="https://fixture.invalid/v1")
    private val recipient=requireNotNull(MemoryRecipient.from(profile,"m"))
    private val conversation=ChatTarget.Persisted("c")
    private val id=RunIdentity(conversation,"run-id")
    private val defaults=MemoryScope.entries.associateWith { MemoryBudget(6,700) }
    private fun memory(id:String,text:String,scope:MemoryScope=MemoryScope.GLOBAL,scopeId:String="",
                       sensitivity:MemorySensitivity=MemorySensitivity.NORMAL, status:MemoryStatus=MemoryStatus.ACTIVE,
                       expiry:Long?=null,pinned:Boolean=false,importance:Int=3,version:Int=7)=
        MemoryItem(id=id,content=text,scope=scope,scopeId=scopeId,sensitivity=sensitivity,status=status,
            validUntil=expiry,pinned=pinned,importance=importance,version=version,updatedAt=10)
    private data class Fixture(val controller:MemoryPrivacyController,val access:MemoryToolAccess,
                               val source:Source,val session:MemoryToolSession)
    private fun fixture(rows:List<MemoryItem>,budgets:Map<MemoryScope,MemoryBudget> = defaults,
                        identity:RunIdentity=id,auto:List<MemoryItem> = emptyList()):Fixture {
        val c=MemoryPrivacyController(Store())
        assertTrue(c.setConversationToolsEnabled("c",true,SearchMode.OFF,true))
        val lease=c.beginRead(identity,recipient,null,SearchMode.OFF)
        val access=c.beginToolAccess(lease,SearchMode.OFF,true)
        assertNotNull(access)
        val source=Source(rows)
        val session=MemoryToolSession(requireNotNull(access),source,budgets,false,{now})
        session.reserveAutomatic(auto)
        return Fixture(c,access,source,session)
    }
    private fun json(out:MemoryToolOutcome)=Json.parseToJsonElement(out.content).jsonObject
    private fun entries(out:MemoryToolOutcome)=json(out).getValue("items").jsonArray.map { it.jsonObject }
    private fun content(item:JsonObject)=item.getValue("content").jsonPrimitive.content
    private fun ref(item:JsonObject)=item.getValue("ref").jsonPrimitive.content

    /** The actual guarded opener, not just generated local content, publishes refs. */
    private fun publish(f:Fixture, out:MemoryToolOutcome) {
        assertTrue(f.session.bindSearchResult("call",out))
        val request=ChatRequest(profile=profile,modelId="m",conversationId="c",
            memoryPrivacy=f.session.requestGuard(false),dispatchPermit=DispatchPermit(),
            messages=listOf(WireMessage("user","actual question"),
                WireMessage("assistant","",toolCalls=listOf(WireToolCall("call","memory_search","{}"))),
                WireMessage("tool",out.content,toolCallId="call",toolName="memory_search")))
        assertTrue(dispatchModelIfAllowed(request,profile.baseUrl.toHttpUrl()){ "opened" } is DispatchOutcome.Opened)
    }

    @Test fun boundedLookupReturnsOnlyMatchingNormalCurrentAndGlobalWithoutIdentifiers() = runBlocking {
        val global=memory("RAW_GLOBAL_ID","alpha global")
        val local=memory("RAW_LOCAL_ID","alpha local",MemoryScope.CONVERSATION,"c")
        val deleted=memory("deleted","alpha tombstone")
        val f=fixture(listOf(
            memory("credential","alpha password: supersecret123",importance=5),
            memory("personal","alpha private personal",sensitivity=MemorySensitivity.PERSONAL,importance=5),
            memory("sensitive","alpha hidden sensitive",sensitivity=MemorySensitivity.SENSITIVE,importance=5),
            memory("foreign","alpha foreign",MemoryScope.CONVERSATION,"other",importance=5),
            memory("assistant","alpha hidden assistant",MemoryScope.ASSISTANT,"p",importance=5),
            memory("invalid-global","alpha malformed",scopeId="c",importance=5),
            memory("archived","alpha archived",status=MemoryStatus.ARCHIVED,importance=5),
            memory("expired","alpha expired",expiry=now,importance=5),
            memory("deletedstate","alpha deleted",status=MemoryStatus.DELETED,importance=5),
            memory("pinned-miss","beta irrelevant",pinned=true,importance=5),
            memory("badversion","alpha corrupt",version=0,importance=5),
            deleted,global,local,
        ))
        f.source.tombstones+=deleted.content
        val out=f.session.search("alpha")
        assertTrue(out.accepted)
        assertEquals(setOf(global.content,local.content),entries(out).map(::content).toSet())
        assertEquals("c",f.source.lastConversation)
        assertEquals(setOf("alpha"),f.source.lastTerms)
        assertFalse(out.content.contains("RAW_GLOBAL_ID"))
        assertFalse(out.content.contains("RAW_LOCAL_ID"))
        val localRef=ref(entries(out).single { content(it)==local.content })
        assertNull(f.session.resolveTarget(localRef))
        publish(f,out)
        val target=f.session.resolveTarget(localRef)
        assertNotNull(target)
        assertEquals(local.id,target!!.id)
        assertEquals(local.version,target.version)
        assertEquals(local.scopeId,target.scopeId)
        assertEquals(MemoryToolTarget.contentHashOf(local.content),target.contentHash)
        assertNull(f.session.resolveTarget(ref(entries(out).single { content(it)==global.content })))
        assertNull(f.session.resolveTarget(local.id))
        assertTrue(f.session.owns(id))
        assertFalse(f.session.owns(RunIdentity(conversation,"other")))
        assertNotNull(f.session.proposalConsentStamp())
    }

    @Test fun actualRefsAreUniqueOpaqueRunBoundAndRevokeInvalidatesThem() = runBlocking {
        val item=memory("internal","alpha result",MemoryScope.CONVERSATION,"c")
        val first=fixture(listOf(item))
        val second=fixture(listOf(item),identity=RunIdentity(conversation,"different-run"))
        val firstOut=first.session.search("alpha")
        val secondOut=second.session.search("alpha")
        val a=entries(firstOut)
        val b=entries(secondOut)
        assertEquals(1,a.size)
        assertEquals(1,b.size)
        val r1=ref(a.single());val r2=ref(b.single())
        assertNotEquals(r1,r2)
        assertNotEquals(item.id,r1)
        assertNull(first.session.resolveTarget(r1))
        assertNull(second.session.resolveTarget(r2))
        publish(first,firstOut)
        publish(second,secondOut)
        assertNull(second.session.resolveTarget(r1))
        assertNull(first.session.resolveTarget(r2))
        assertNotNull(first.session.resolveTarget(r1))
        first.session.revoke()
        assertNull(first.session.resolveTarget(r1))
        assertNull(first.session.proposalConsentStamp())
    }

    @Test fun eachCallReturnsAtMostThreeAndAtMostTwoCallsMayTouchRepository() = runBlocking {
        val rows=(0..12).map { memory("id-$it","alpha item $it") }
        val f=fixture(rows,budgets=MemoryScope.entries.associateWith { MemoryBudget(20,4000) })
        val a=entries(f.session.search("alpha"))
        val b=entries(f.session.search("alpha"))
        val c=entries(f.session.search("alpha"))
        assertEquals(3,a.size)
        assertEquals(3,b.size)
        assertTrue(a.map(::content).toSet().intersect(b.map(::content).toSet()).isEmpty())
        assertTrue(c.isEmpty())
        assertEquals(2,f.source.calls)
    }

    @Test fun emptyMalformedSecretOrOverlargeQueriesNeverReadRepository() = runBlocking {
        val f=fixture(emptyList())
        for(q in listOf("", " ", "\u0000alpha", "x".repeat(257),
            (0..32).joinToString(" ") {"term$it"}, "password: abcdefgh123")) {
            val out=f.session.search(q)
            assertFalse(out.accepted)
            assertTrue(entries(out).isEmpty())
        }
        assertEquals(0,f.source.calls)
    }

    @Test fun autoInjectionAndLookupSharePerScopeCountAndExcludeAlreadySentContent() = runBlocking {
        val auto=memory("auto","alpha automatic",MemoryScope.CONVERSATION,"c")
        val next=memory("other-local","alpha local next",MemoryScope.CONVERSATION,"c")
        val duplicate=memory("dup","ALPHA AUTOMATIC")
        val global=memory("other-global","alpha global")
        val f=fixture(listOf(auto,next,duplicate,global),auto=listOf(auto),
            budgets=MemoryScope.entries.associateWith { MemoryBudget(1,500) })
        val result=entries(f.session.search("alpha"))
        assertEquals(listOf(global.content),result.map(::content))
    }

    @Test fun renderedJsonCostsRespectTokenCapAndSkipOversizeEvenIfPinned() = runBlocking {
        val huge=memory("huge","alpha "+"z".repeat(1400),pinned=true,importance=5)
        val small=memory("small","alpha compact")
        val f=fixture(listOf(huge,small),budgets=MemoryScope.entries.associateWith { MemoryBudget(3,100) })
        val out=f.session.search("alpha")
        val items=entries(out)
        assertEquals(listOf(small.content),items.map(::content))
        assertTrue(ContextBudget.estimateTokens(items.single().toString())<=100)
        assertTrue(ContextBudget.estimateTokens(out.content)<=300)
        assertTrue(out.content.toByteArray(Charsets.UTF_8).size<=16*1024)
    }

    @Test fun revocationDuringCandidateIoCannotReturnStaleDataEvenToAuthorizedModel() = runBlocking {
        val f=fixture(listOf(memory("local","alpha secret marker",MemoryScope.CONVERSATION,"c")))
        f.source.onRead={f.access.revoke()}
        val out=f.session.search("alpha")
        assertFalse(out.accepted)
        assertTrue(entries(out).isEmpty())
        assertFalse(out.content.contains("secret marker"))
        assertFalse(f.session.isLive())
    }

    @Test fun contentMutationDuringCandidateIoInvalidatesEvenAlreadyFetchedRows() = runBlocking {
        val f=fixture(listOf(memory("local","alpha stale marker",MemoryScope.CONVERSATION,"c")))
        f.source.onRead={f.controller.beginMemoryMutation().close()}
        val out=f.session.search("alpha")
        assertFalse(out.accepted)
        assertTrue(entries(out).isEmpty())
        assertFalse(out.content.contains("stale marker"))
    }
}
