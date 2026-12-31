package com.lightchat.app.data

import com.lightchat.app.model.*
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.ToolSpec
import com.lightchat.app.network.WireMessage
import com.lightchat.app.ui.chat.*
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Test

/** Tool opt-in is independent from old ordinary/sensitive read permission. */
class MemoryToolPermissionTest {
    private class Store : MemoryPrivacyStore, MemoryToolConsentStore {
        var global = true
        val reads = mutableMapOf<String, Boolean>()
        val tools = mutableMapOf<String, Boolean>()
        var epoch = 1
        var fail = false
        override fun readGlobalEnabled() = global
        override fun readConversationEnabled(conversationId: String) = reads[conversationId] ?: true
        override fun writeGlobalEnabled(enabled: Boolean): Boolean {
            if (fail) return false
            global = enabled; epoch++; return true
        }
        override fun writeConversationEnabled(conversationId: String, enabled: Boolean): Boolean {
            if (fail) return false
            reads[conversationId] = enabled; epoch++; return true
        }
        override fun readToolsEnabled(conversationId: String) = tools[conversationId] ?: false
        override fun writeToolsEnabled(conversationId: String, enabled: Boolean): Boolean {
            if (fail) return false
            tools[conversationId] = enabled; epoch++; return true
        }
        override fun readProposalConsentStamp(conversationId: String): String? =
            if (global && readConversationEnabled(conversationId) && readToolsEnabled(conversationId)) "local:$conversationId:$epoch" else null
        override fun invalidateToolConsent(): Boolean {
            if (fail) return false
            epoch++; return true
        }
    }
    private val id = RunIdentity(ChatTarget.Persisted("c"), "run-a")
    private val profile = ApiProfile(id="p", baseUrl="https://fixture.invalid/v1")
    private val recipient = requireNotNull(MemoryRecipient.from(profile, "m"))
    private fun read(c: MemoryPrivacyController, identity: RunIdentity = id) =
        c.beginRead(identity, recipient, null, SearchMode.OFF)
    private fun enabled(c: MemoryPrivacyController, conversationId: String = "c") {
        assertTrue(c.setConversationToolsEnabled(conversationId, true, SearchMode.OFF, true))
    }
    private fun access(c: MemoryPrivacyController, identity: RunIdentity = id): MemoryToolAccess {
        val a = c.beginToolAccess(read(c, identity), SearchMode.OFF, true)
        assertNotNull(a)
        return requireNotNull(a)
    }
    private fun prompt() = RuntimePromptContext("2030-01-01 UTC","m",12000,100,11900,0,null,null,
        SearchMode.OFF,false,false)
    private val tool = ToolSpec("memory_search","Query",buildJsonObject {})

    @Test fun unconfiguredToolIsDefaultOffEvenThoughOrdinaryReadStillWorks() {
        val c=MemoryPrivacyController(Store())
        assertTrue(c.globalEnabled())
        assertTrue(c.conversationEnabled("c"))
        assertFalse(c.conversationToolsEnabled("c"))
        assertNotNull(read(c))
        assertNull(c.beginToolAccess(read(c), SearchMode.OFF, true))
        assertNull(c.proposalConsentStamp("c"))
    }

    @Test fun exactDurableConversationToolToggleEnablesOnlyItsOwnRun() {
        val store=Store()
        val c=MemoryPrivacyController(store)
        enabled(c)
        assertTrue(c.conversationToolsEnabled("c"))
        assertTrue(store.tools["c"] == true)
        val a=access(c)
        assertTrue(a.isLive())
        assertTrue(a.owns(id))
        assertFalse(a.owns(RunIdentity(id.target,"run-b")))
        assertNull(c.beginToolAccess(read(c,RunIdentity(ChatTarget.Persisted("other"),"run-a")),SearchMode.OFF,true))
        assertNull(c.beginToolAccess(read(c,RunIdentity(ChatTarget.Temporary("t",1),"run-a")),SearchMode.OFF,true))
        assertEquals(c.proposalConsentStamp("c"),a.proposalConsentStamp())
    }

    @Test fun searchDoesNotBlockConsentOrOverrideUnsupportedModels() {
        val c=MemoryPrivacyController(Store())
        enabled(c)
        for (mode in listOf(SearchMode.ON,SearchMode.AUTO)) {
            assertNotNull(c.beginToolAccess(read(c),mode,true))
            assertNull(c.beginToolAccess(read(c),mode,false))
        }
        assertNull(c.beginToolAccess(read(c),SearchMode.OFF,false))
        assertNotNull(c.beginToolAccess(read(c),SearchMode.OFF,null))
        assertTrue(c.setConversationToolsEnabled("other",true,SearchMode.ON,true))
        assertFalse(c.setConversationToolsEnabled("other",true,SearchMode.OFF,false))
    }

    @Test fun persistentReadOffThenOnNeverRevivesPreviouslyAdmittedToolLease() {
        val c=MemoryPrivacyController(Store())
        enabled(c)
        val a=access(c)
        val oldStamp=a.proposalConsentStamp()
        assertNotNull(oldStamp)
        assertTrue(c.setGlobalEnabled(false))
        assertFalse(a.isLive())
        assertNull(a.proposalConsentStamp())
        assertNull(c.proposalConsentStamp("c"))
        assertTrue(c.setGlobalEnabled(true))
        assertFalse(a.isLive())
        assertNotEquals(oldStamp,access(c).proposalConsentStamp())
        assertTrue(c.setConversationEnabled("c",false))
        assertNull(c.beginToolAccess(read(c),SearchMode.OFF,true))
    }

    @Test fun disablingToolsDoesNotDisableOrdinaryReadButCannotResumeOldLease() {
        val c=MemoryPrivacyController(Store())
        enabled(c)
        val a=access(c)
        val oldStamp=a.proposalConsentStamp()
        assertTrue(c.setConversationToolsEnabled("c",false,SearchMode.ON,false))
        assertFalse(a.isLive())
        assertTrue(requireNotNull(read(c)).mayRead())
        assertNull(c.proposalConsentStamp("c"))
        enabled(c)
        assertNotEquals(oldStamp,c.proposalConsentStamp("c"))
        assertFalse(a.isLive())
        assertTrue(access(c).isLive())
    }

    @Test fun processModeRevocationAndExactCancellationAreNotReenabledByToggle() {
        val c=MemoryPrivacyController(Store())
        enabled(c)
        val a=access(c)
        c.revokeToolSessions("c")
        assertFalse(a.isLive())
        assertTrue(c.conversationToolsEnabled("c"))
        val b=access(c,RunIdentity(id.target,"run-b"))
        b.revoke()
        assertFalse(b.isLive())
        assertTrue(access(c,RunIdentity(id.target,"run-c")).isLive())
    }

    @Test fun mutationInvalidatesLiveQueryButDoesNotMakeApprovalStampUnreadable() {
        val c=MemoryPrivacyController(Store())
        enabled(c)
        val a=access(c)
        val stamp=a.proposalConsentStamp()
        c.beginMemoryMutation().use {
            assertFalse(a.isLive())
            assertNull(a.proposalConsentStamp())
            assertEquals(stamp,c.proposalConsentStamp("c"))
            assertNull(c.beginToolAccess(read(c),SearchMode.OFF,true))
        }
        assertFalse(a.isLive())
        assertTrue(access(c).isLive())
    }

    @Test fun draftOptInAdoptsOnlyExactTokenAndPersistsOnlyAfterReceiptEntry() {
        val store=Store()
        val c=MemoryPrivacyController(store)
        assertTrue(c.setDraftToolsEnabled("draft-one",true,SearchMode.OFF,null))
        assertTrue(c.draftToolsEnabled("draft-one"))
        assertFalse(c.draftToolsEnabled("other"))
        assertFalse(c.conversationToolsEnabled("c"))
        assertFalse(c.adoptDraftTools("other","c",SearchMode.OFF))
        assertFalse(c.conversationToolsEnabled("c"))
        assertTrue(c.adoptDraftTools("draft-one","c",SearchMode.OFF))
        assertFalse(c.draftToolsEnabled("draft-one"))
        assertTrue(c.conversationToolsEnabled("c"))
        assertTrue(store.tools["c"] == true)
        assertFalse(c.adoptDraftTools("draft-one","other",SearchMode.OFF))
    }

    @Test fun failedDraftPersistenceAndFailedEnableDoNotProduceLease() {
        val store=Store()
        val c=MemoryPrivacyController(store)
        assertTrue(c.setDraftToolsEnabled("draft",true,SearchMode.OFF,true))
        store.fail=true
        assertFalse(c.adoptDraftTools("draft","c",SearchMode.OFF))
        assertFalse(c.draftToolsEnabled("draft"))
        assertFalse(c.conversationToolsEnabled("c"))
        assertNull(c.beginToolAccess(read(c),SearchMode.OFF,true))
        assertFalse(c.setConversationToolsEnabled("c",true,SearchMode.OFF,true))
    }

    @Test fun restoreInvalidatesActiveLeaseAndPendingDraftAndChangesDurableStamp() {
        val c=MemoryPrivacyController(Store())
        enabled(c)
        val a=access(c)
        val stamp=a.proposalConsentStamp()
        assertTrue(c.setDraftToolsEnabled("draft",true,SearchMode.OFF,true))
        c.revokeAllToolSessions()
        assertFalse(a.isLive())
        assertFalse(c.draftToolsEnabled("draft"))
        assertNotEquals(stamp,c.proposalConsentStamp("c"))
    }

    @Test fun actualFinalFitPreservesRequiredToolGuardWithNoInjectedMemory() {
        val c=MemoryPrivacyController(Store())
        enabled(c)
        val a=access(c)
        val guard=a.requestGuard(false)
        assertTrue(guard.requiresAdmission)
        val envelope=RequestEnvelope(
            template=ChatRequest(profile=profile,modelId="m",messages=emptyList(),conversationId="c",
                tools=listOf(tool),memoryPrivacy=guard),
            history=listOf(WireMessage("user","actual question")),prompt=prompt(),rankedMemories=emptyList(),
            protectedToolTail=emptyList(),maxInputTokens=12000,
        )
        val fit=FinalRequestBudget.fit(envelope) as FitResult.Accepted
        assertSame(guard,fit.request.memoryPrivacy)
        assertSame(guard,fit.next.template.memoryPrivacy)
        a.revoke()
        val revoked=FinalRequestBudget.fit(fit.next) as FitResult.Accepted
        assertSame(guard,revoked.request.memoryPrivacy)
    }
}
