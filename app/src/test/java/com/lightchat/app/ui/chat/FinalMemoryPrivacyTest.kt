package com.lightchat.app.ui.chat

import com.lightchat.app.data.MemoryPrivacyController
import com.lightchat.app.data.beginMemoryMutation
import com.lightchat.app.data.MemoryPrivacyStore
import com.lightchat.app.data.MemoryRecipient
import com.lightchat.app.data.MemoryRequestGuard
import com.lightchat.app.model.*
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.WireMessage
import org.junit.Assert.*
import org.junit.Test

class FinalMemoryPrivacyTest {
    private object Store : MemoryPrivacyStore {
        override fun readGlobalEnabled() = true
        override fun readConversationEnabled(conversationId: String) = true
        override fun writeGlobalEnabled(enabled: Boolean) = true
        override fun writeConversationEnabled(conversationId: String, enabled: Boolean) = true
    }
    private val p=ApiProfile(id="p",baseUrl="https://model.example.invalid/v1")
    private val recipient=requireNotNull(MemoryRecipient.from(p,"m"))
    private val target=ChatTarget.Persisted("c")
    private val currentUser=WireMessage("user","Actual current user question")
    private val prompt=RuntimePromptContext(
        localTime="2030-01-01 UTC",modelId="m",maxInputTokens=12000,estimatedInputTokens=100,
        remainingInputTokens=11900,droppedCount=0,droppedSummary=null,memoryPrompt=null,
        searchMode=SearchMode.OFF,toolsEnabled=false,zh=false,
    )
    private fun item(id:String,body:String,sensitivity:MemorySensitivity=MemorySensitivity.NORMAL,
                     scope:MemoryScope=MemoryScope.GLOBAL,scopeId:String="",status:MemoryStatus=MemoryStatus.ACTIVE,
                     expiry:Long?=null) = MemoryItem(
        id=id, scope=scope, scopeId=scopeId, category=MemoryCategory.FACT, content=body,
        confidence=.9, importance=3, sensitivity=sensitivity,createdAt=1,updatedAt=1,status=status,validUntil=expiry,
    )
    private val ordinary=item("ordinary","safe-memory-marker")
    private val sensitive=item("sensitive","private-memory-marker",MemorySensitivity.SENSITIVE)
    private fun fit(items:List<MemoryItem>,guard:MemoryRequestGuard?):FitResult.Accepted {
        val env=RequestEnvelope(
            template=ChatRequest(profile=p,modelId="m",messages=emptyList(),conversationId="c",memoryPrivacy=guard),
            history=listOf(currentUser),prompt=prompt,rankedMemories=items,protectedToolTail=emptyList(),maxInputTokens=12000,
        )
        return FinalRequestBudget.fit(env) as FitResult.Accepted
    }
    private fun body(fit:FitResult.Accepted)=fit.request.messages.joinToString("\n"){it.content}
    private fun lease(c:MemoryPrivacyController)=requireNotNull(c.beginRead(RunIdentity(target,"r"),recipient,"d",SearchMode.OFF))

    @Test fun missingGuardCannotInjectEvenOrdinaryRankedMemory() {
        val f=fit(listOf(ordinary,sensitive),null)
        assertFalse(body(f).contains("safe-memory-marker"))
        assertFalse(body(f).contains("private-memory-marker"))
        assertTrue(f.next.rankedMemories.isEmpty())
        assertTrue(body(f).contains(currentUser.content))
    }

    @Test fun ordinaryGuardNeverLeaksSensitiveOrUnrelatedExpiredInactive() {
        val c=MemoryPrivacyController(Store)
        val guard=lease(c).requestGuard(false)
        val bad=listOf(
            item("other","foreign-marker",scope=MemoryScope.CONVERSATION,scopeId="other"),
            item("archive","archived-marker",status=MemoryStatus.ARCHIVED),
            item("old","expired-marker",expiry=1),
        )
        val f=fit(listOf(ordinary,sensitive)+bad,guard)
        assertTrue(body(f).contains("safe-memory-marker"))
        for (marker in listOf("private-memory-marker","foreign-marker","archived-marker","expired-marker"))
            assertFalse(body(f).contains(marker))
        assertEquals(listOf("ordinary"),f.next.rankedMemories.map{it.id})
        assertSame(guard,f.request.memoryPrivacy)
    }

    @Test fun exactSensitiveGrantCanBeRenderedAsDataButRevocationBeforeFirstFitRemovesMemory() {
        val c=MemoryPrivacyController(Store)
        assertTrue(c.armSensitive(target,"d",recipient,SearchMode.OFF))
        val guard=lease(c).requestGuard(true)
        val f=fit(listOf(ordinary,sensitive),guard)
        assertTrue(body(f).contains("private-memory-marker"))
        assertSame(guard,f.request.memoryPrivacy)
        c.revokeSensitive("c")
        val revoked=fit(listOf(ordinary,sensitive),guard)
        assertFalse(body(revoked).contains("private-memory-marker"))
        assertFalse(body(revoked).contains("safe-memory-marker"))
        assertTrue(revoked.next.rankedMemories.isEmpty())
        assertNull(revoked.request.memoryPrivacy)
        assertTrue(body(revoked).contains(currentUser.content))
    }

    @Test fun memoryMutationBeforeFirstFitKeepsOrdinaryUserWithoutOldMemory() {
        val c=MemoryPrivacyController(Store)
        val guard=lease(c).requestGuard(false)
        c.beginMemoryMutation().use {
            val f=fit(listOf(ordinary),guard)
            assertFalse(body(f).contains("safe-memory-marker"))
            assertNull(f.request.memoryPrivacy)
            assertTrue(body(f).contains(currentUser.content))
        }
    }
}
