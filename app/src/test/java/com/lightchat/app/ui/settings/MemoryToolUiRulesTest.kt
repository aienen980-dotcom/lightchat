package com.lightchat.app.ui.settings

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.Conversation
import com.lightchat.app.model.ModelInfo
import com.lightchat.app.model.SearchMode
import com.lightchat.app.ui.chat.ChatTarget
import com.lightchat.app.ui.chat.ChatUiState
import com.lightchat.app.ui.chat.ConversationRunPhase
import com.lightchat.app.ui.chat.ConversationRunState
import com.lightchat.app.ui.chat.RunIdentity
import org.junit.Assert.*
import org.junit.Test

class MemoryToolUiRulesTest {
    private val target = ChatTarget.Persisted("conv")
    private val profile = ApiProfile(id="profile",name="Synthetic",baseUrl="https://example.invalid/v1",updatedAt=1)
    private fun model(tools: Boolean?) = ModelInfo("profile","model",capabilitiesJson=tools?.let { """{"tools":$it}""" })
    private fun ordinary(tools: Boolean?=true) = ChatUiState(
        loaded=true,draftToken="draft",activeTarget=target,conversation=Conversation(target.id,"Local",1,1),
        profiles=listOf(profile),modelsByProfile=mapOf(profile.id to listOf(model(tools))),
        selectedProfileId=profile.id,selectedModelId="model",searchMode=SearchMode.OFF,
    )
    private fun present(state:ChatUiState, configured:Boolean=false, read:Boolean=true,
        local:Boolean=true, recipient:Boolean=true, saving:Boolean=false,
        scope:MemoryToolSheetScope=requireNotNull(MemoryToolUiRules.capture(state))) =
        MemoryToolUiRules.present(scope,state,configured,read,local,recipient,saving)

    @Test fun defaultOffOnOrdinarySavedConversationShowsRealOptInNotAdvertisement() {
        val ui=present(ordinary())
        assertTrue(ui.visible)
        assertFalse(ui.configured)
        assertTrue(ui.canEnable)
        assertFalse(ui.canDisable)
        assertEquals(MemoryToolUiStatus.READY,ui.status)
    }
    @Test fun newDraftCanChooseButItsOpaqueTokenCannotBeReusedByAnotherDraft() {
        val initial=ordinary().copy(activeTarget=null,conversation=null)
        val scope=MemoryToolUiRules.capture(initial)!!
        assertTrue(present(initial,scope=scope).canEnable)
        val changed=initial.copy(draftToken="new-draft")
        val stale=present(changed,configured=true,scope=scope)
        assertFalse(stale.canEnable)
        assertFalse(stale.canDisable)
        assertFalse(stale.visible)
    }
    @Test fun temporaryOrUnloadedNeverShowsToolControlEvenSameRawId() {
        val scope=MemoryToolUiRules.capture(ordinary())!!
        val temp=ordinary().copy(activeTarget=ChatTarget.Temporary(target.id,7))
        assertNull(MemoryToolUiRules.capture(temp))
        assertFalse(present(temp,configured=true,scope=scope).visible)
        assertNull(MemoryToolUiRules.capture(ordinary().copy(loaded=false)))
    }
    @Test fun searchOnAndAutoAllowConsentWithoutChangingSearch() {
        for(mode in listOf(SearchMode.ON,SearchMode.AUTO)) {
            val state=ordinary().copy(searchMode=mode)
            val ui=present(state)
            assertTrue(ui.visible)
            assertTrue(ui.canEnable)
            assertEquals(MemoryToolUiStatus.READY,ui.status)
            assertEquals(mode,state.searchMode)
            val configured=present(state,configured=true)
            assertTrue(configured.configured)
            assertTrue(configured.canDisable)
        }
    }
    @Test fun existingConfiguredPermissionCanBeClosedEvenWhenSharedReadDisabled() {
        val state=ordinary()
        for(ui in listOf(present(state,configured=true,read=false),present(state,configured=true,local=false))) {
            assertTrue(ui.configured)
            assertFalse(ui.canEnable)
            assertTrue(ui.canDisable)
            assertEquals(MemoryToolUiStatus.READ_DISABLED,ui.status)
        }
    }
    @Test fun actualExplicitToolsFalseIsHardUnavailableButCanStillDisable() {
        val state=ordinary(false)
        val ui=present(state,configured=true)
        assertTrue(ui.visible)
        assertFalse(ui.canEnable)
        assertTrue(ui.canDisable)
        assertEquals(MemoryToolUiStatus.MODEL_UNSUPPORTED,ui.status)
        assertNull(MemoryToolUiRules.confirmation(MemoryToolUiRules.capture(state)!!,state,false,true,true,true))
    }
    @Test fun actualUnknownCapabilityIsNotFalseAndMustBePresentedAsUnknownTrial() {
        val state=ordinary(null)
        val ui=present(state)
        assertTrue(ui.canEnable)
        assertEquals(MemoryToolUiStatus.UNKNOWN_SUPPORT,ui.status)
        val confirm=MemoryToolUiRules.confirmation(MemoryToolUiRules.capture(state)!!,state,false,true,true,true)
        assertNotNull(confirm)
        assertNull(confirm!!.toolsAdvertisedSupport)
    }
    @Test fun actualNoSelectedModelOrUnusableRecipientCannotAuthorizeARequest() {
        val state=ordinary().copy(selectedModelId=null)
        assertEquals(MemoryToolUiStatus.MODEL_MISSING,present(state).status)
        assertFalse(present(state).canEnable)
        val blocked=present(ordinary(),recipient=false)
        assertFalse(blocked.canEnable)
        assertEquals(MemoryToolUiStatus.RECIPIENT_UNAVAILABLE,blocked.status)
    }
    @Test fun busyOrdinaryRunOrPendingSaveCanOnlyNarrowPermission() {
        val identity=RunIdentity(target,"run")
        val busy=ordinary().copy(streaming=true,activeRunIdentity=identity,
            ordinaryRunStates=listOf(ConversationRunState(identity,ConversationRunPhase.RUNNING)),ordinaryActiveCount=1)
        assertEquals(MemoryToolUiStatus.WAIT_UNTIL_IDLE,present(busy).status)
        assertFalse(present(busy).canEnable)
        assertTrue(present(busy,configured=true).canDisable)
        assertFalse(present(ordinary().copy(generationSaving=true)).canEnable)
        assertFalse(present(ordinary(),saving=true).canEnable)
    }
    @Test fun otherOrdinaryRunDoesNotBlockTheActualIdleCurrentConversation() {
        val identity=RunIdentity(ChatTarget.Persisted("other"),"other-run")
        val state=ordinary().copy(ordinaryRunStates=listOf(ConversationRunState(identity,ConversationRunPhase.RUNNING)),ordinaryActiveCount=1)
        assertTrue(present(state).canEnable)
    }
    @Test fun persistedTokenRotationCannotWidenButStillAllowsSameConversationRevoke() {
        val original=ordinary()
        val scope=MemoryToolUiRules.capture(original)!!
        val rotated=original.copy(draftToken="new")
        val ui=present(rotated,configured=true,scope=scope)
        assertTrue(ui.visible)
        assertTrue(ui.canDisable)
        assertFalse(ui.canEnable)
        assertNull(MemoryToolUiRules.confirmation(scope,rotated,false,true,true,true))
    }
    @Test fun enableConfirmationBindsExactActualModelRecipientAndProfileRevision() {
        val state=ordinary()
        val scope=MemoryToolUiRules.capture(state)!!
        val expected=MemoryToolUiRules.confirmation(scope,state,false,true,true,true)
        assertNotNull(expected)
        assertEquals("https://example.invalid",expected!!.recipient.originLabel())
        assertEquals("model",expected.recipient.modelId)
        val rebinding=state.copy(profiles=listOf(profile.copy(baseUrl="https://other.invalid/v1",updatedAt=2)))
        val changed=MemoryToolUiRules.confirmation(scope,rebinding,false,true,true,true)
        assertNotNull(changed)
        assertNotEquals(expected,changed)
        assertEquals(expected, MemoryToolUiRules.confirmation(scope,state.copy(searchMode=SearchMode.ON),false,true,true,true))
    }
    @Test fun differentPersistedConversationDoesNotUseStaleToggleEntry() {
        val scope=MemoryToolUiRules.capture(ordinary())!!
        val other=ordinary().copy(activeTarget=ChatTarget.Persisted("other"),conversation=Conversation("other","Other",1,1))
        val ui=present(other,configured=true,scope=scope)
        assertFalse(ui.visible)
        assertFalse(ui.canDisable)
        assertFalse(ui.canEnable)
    }
    @Test fun contradictoryConversationAndTargetSnapshotIsNotACapturableScope() {
        assertNull(MemoryToolUiRules.capture(ordinary().copy(conversation=Conversation("other","Other",1,1))))
        assertNull(MemoryToolUiRules.capture(ordinary().copy(activeTarget=null)))
    }
}
