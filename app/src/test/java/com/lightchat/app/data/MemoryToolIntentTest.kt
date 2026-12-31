package com.lightchat.app.data

import com.lightchat.app.model.*
import com.lightchat.app.ui.chat.ChatTarget
import com.lightchat.app.ui.chat.RunIdentity
import org.junit.Assert.*
import org.junit.Test

/** Real admitted-run capture may not borrow a later permission or survive ABA. */
class MemoryToolIntentTest {
    private class Store:MemoryPrivacyStore,MemoryToolConsentStore {
        var global=true
        val reads=mutableMapOf<String,Boolean>()
        val tools=mutableMapOf<String,Boolean>()
        var epoch=0
        override fun readGlobalEnabled()=global
        override fun readConversationEnabled(conversationId:String)=reads[conversationId] ?: true
        override fun writeGlobalEnabled(enabled:Boolean):Boolean { global=enabled;epoch++;return true }
        override fun writeConversationEnabled(conversationId:String,enabled:Boolean):Boolean { reads[conversationId]=enabled;epoch++;return true }
        override fun readToolsEnabled(conversationId:String)=tools[conversationId] ?: false
        override fun writeToolsEnabled(conversationId:String,enabled:Boolean):Boolean { tools[conversationId]=enabled;epoch++;return true }
        override fun readProposalConsentStamp(conversationId:String)=if(global && readConversationEnabled(conversationId) && readToolsEnabled(conversationId)) "$conversationId:$epoch" else null
        override fun invalidateToolConsent():Boolean { epoch++;return true }
    }
    private val p=ApiProfile(id="p",baseUrl="https://fixture.invalid/v1")
    private val recipient=requireNotNull(MemoryRecipient.from(p,"m"))
    private val other=requireNotNull(MemoryRecipient.from(p.copy(id="other"),"m"))
    private val target=ChatTarget.Persisted("c")
    private val id=RunIdentity(target,"run")
    private fun enabled(c:MemoryPrivacyController, enabled:Boolean=true, conv:String="c") {
        assertTrue(c.setConversationToolsEnabled(conv,enabled,SearchMode.OFF,true))
    }
    private fun read(c:MemoryPrivacyController,r:MemoryRecipient=recipient,i:RunIdentity=id)=
        c.beginRead(i,r,null,SearchMode.OFF)
    private fun capture(c:MemoryPrivacyController,r:MemoryRecipient=recipient):MemoryToolIntent? =
        c.captureToolIntent(target,"token",SearchMode.OFF,true,r)
    private fun begin(c:MemoryPrivacyController,i:MemoryToolIntent?,r:MemoryRecipient=recipient, run:RunIdentity=id)=
        c.beginToolAccess(read(c,r,run),SearchMode.OFF,true,i)

    @Test fun permissionAtAdmissionIsRequiredEvenIfEnabledLater() {
        val c=MemoryPrivacyController(Store())
        val no=capture(c)
        assertNull(no)
        enabled(c)
        assertNull(begin(c,no))
    }
    @Test fun toggleOffThenOnDoesNotReauthorizePreviouslyCapturedQueuedRun() {
        val c=MemoryPrivacyController(Store());enabled(c)
        val i=capture(c);assertNotNull(i)
        enabled(c,false);enabled(c)
        assertNull(begin(c,i))
    }
    @Test fun sameConversationButDifferentActualModelRecipientIsNotAuthorized() {
        val c=MemoryPrivacyController(Store());enabled(c)
        val i=capture(c);assertNotNull(i)
        assertNull(begin(c,i,other))
    }
    @Test fun anotherPersistentConversationCannotBorrowCapturedPermission() {
        val c=MemoryPrivacyController(Store());enabled(c);enabled(c,conv="different")
        val i=capture(c);assertNotNull(i)
        assertNull(begin(c,i,run=RunIdentity(ChatTarget.Persisted("different"),"other-run")))
    }
    @Test fun capturedIntentIsSingleUseEvenIfOtherRunHasSameConversationRecipient() {
        val c=MemoryPrivacyController(Store());enabled(c)
        val i=capture(c);assertNotNull(i)
        val first=begin(c,i);assertNotNull(first)
        assertTrue(first!!.owns(id))
        assertNull(begin(c,i,run=RunIdentity(target,"run2")))
    }
    @Test fun mutationRestoreAndSearchRevocationInvalidateCapturedBeforeActualRead() {
        for (invalidate in listOf<(MemoryPrivacyController)->Unit>(
            { it.beginMemoryMutation().close() },{it.revokeAllToolSessions()},{it.revokeToolSessions("c")},
        )) {
            val c=MemoryPrivacyController(Store());enabled(c)
            val i=capture(c);assertNotNull(i)
            invalidate(c)
            assertNull(begin(c,i))
        }
    }
    @Test fun draftChoiceCannotBeCapturedLateOrReusedAfterOffOnForSameToken() {
        val c=MemoryPrivacyController(Store())
        val none=c.captureToolIntent(null,"draft",SearchMode.OFF,true,recipient)
        assertNull(none)
        assertTrue(c.setDraftToolsEnabled("draft",true,SearchMode.OFF,true))
        assertNull(c.adoptDraftTools(none,"draft","c",SearchMode.OFF))
        val original=c.captureToolIntent(null,"draft",SearchMode.OFF,true,recipient)
        assertNotNull(original)
        assertTrue(c.setDraftToolsEnabled("draft",false,SearchMode.OFF,true))
        assertTrue(c.setDraftToolsEnabled("draft",true,SearchMode.OFF,true))
        assertNull(c.adoptDraftTools(original,"draft","c",SearchMode.OFF))
    }
    @Test fun exactDraftReceiptAdoptsBoundIntentThenItIsAlsoSingleUse() {
        val c=MemoryPrivacyController(Store())
        assertTrue(c.setDraftToolsEnabled("draft",true,SearchMode.OFF,true))
        val i=c.captureToolIntent(null,"draft",SearchMode.OFF,true,recipient)
        assertNotNull(i)
        assertNull(c.adoptDraftTools(i,"other","c",SearchMode.OFF))
        val adopted=c.adoptDraftTools(i,"draft","c",SearchMode.OFF)
        assertNotNull(adopted)
        assertFalse(c.draftToolsEnabled("draft"))
        assertTrue(c.conversationToolsEnabled("c"))
        assertNotNull(begin(c,adopted))
        assertNull(begin(c,adopted))
    }
    @Test fun unchangedExactSavedAdmissionCanStartToolAccess() {
        val c=MemoryPrivacyController(Store());enabled(c)
        val i=capture(c);assertNotNull(i)
        assertNotNull(begin(c,i))
    }
}
