package com.lightchat.app.ui.chat

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.Conversation
import com.lightchat.app.model.GenerationParams
import com.lightchat.app.model.ModelInfo
import org.junit.Assert.*
import org.junit.Test

class GenerationSaveGateTest {
    private val a=ChatTarget.Persisted("a")
    private val b=ChatTarget.Persisted("b")
    private val model=ChatOptionsModelKey("p","m")
    private val params=GenerationParams(contextLimit=1_000_000)
    private fun state(target: ChatTarget?=a, token:String="draft-1", modelId:String="m", busy:Boolean=false) =
        ChatUiState(loaded=true,draftToken=token,activeTarget=target,
            conversation=(target as? ChatTarget.Persisted)?.let{Conversation(it.id,it.id,0,0)},
            profiles=listOf(ApiProfile(id="p")), selectedProfileId="p",selectedModelId=modelId,
            modelsByProfile=mapOf("p" to listOf(ModelInfo("p","m"),ModelInfo("p","other"))),
            streaming=busy)
    private fun begin(gate:GenerationSaveGate,state:ChatUiState=state())=
        requireNotNull(gate.begin(requireNotNull(ChatOptionsSheetRules.capture(state)),
            ChatOptionsSheetRules.selectedModel(state),params,state))

    @Test fun saveSynchronouslyBlocksSubmissionUntilConfirmedFinish() {
        val gate=GenerationSaveGate()
        val ticket=begin(gate)
        assertTrue(gate.pending)
        assertNull(gate.begin(ticket.scope,model,params,state()))
        assertTrue(gate.canCommit(ticket,state()))
        assertEquals(params,ticket.params)
        assertTrue(gate.finish(ticket))
        assertFalse(gate.pending)
    }

    @Test fun switchToDifferentPersistedConversationCannotCommitToNewOwner() {
        val gate=GenerationSaveGate()
        val ticket=begin(gate)
        assertFalse(gate.canCommit(ticket,state(b,token="new-owner")))
    }

    @Test fun sameConversationButNewComposerTokenCannotApplyStaleSheet() {
        val gate=GenerationSaveGate()
        val ticket=begin(gate)
        assertFalse(gate.canCommit(ticket,state(token="new-draft")))
    }

    @Test fun firstDraftCannotWriteSettingsToNewlyBornConversation() {
        val gate=GenerationSaveGate()
        val ticket=begin(gate,state(null))
        assertFalse(gate.canCommit(ticket,state(a,token="after-first-send")))
    }

    @Test fun newNullDraftIsNotThePreviousDraft() {
        val gate=GenerationSaveGate()
        val ticket=begin(gate,state(null))
        assertFalse(gate.canCommit(ticket,state(null,token="fresh")))
    }

    @Test fun changedModelCannotCommitStaleGenerationSettings() {
        val gate=GenerationSaveGate()
        val ticket=begin(gate)
        assertFalse(gate.canCommit(ticket,state(modelId="other")))
    }

    @Test fun queuedOrRunningTurnInvalidatesPendingUncommittedSave() {
        val gate=GenerationSaveGate()
        val ticket=begin(gate)
        assertFalse(gate.canCommit(ticket,state(busy=true)))
    }

    @Test fun lateOldTicketCannotReleaseNewerSave() {
        val gate=GenerationSaveGate()
        val old=begin(gate)
        assertTrue(gate.finish(old))
        val newer=begin(gate,state(b,token="newer"))
        assertFalse(gate.finish(old))
        assertTrue(gate.pending)
        assertFalse(gate.canCommit(old,state(b,token="newer")))
        assertTrue(gate.finish(newer))
    }

    @Test fun temporarySettingsAreExactEpochAndDraftOwned() {
        val gate=GenerationSaveGate()
        val temp=ChatTarget.Temporary("temp",1)
        val ticket=begin(gate,state(temp))
        assertTrue(gate.canCommit(ticket,state(temp)))
        assertFalse(gate.canCommit(ticket,state(ChatTarget.Temporary("temp",2))))
        assertFalse(gate.canCommit(ticket,state(temp,token="another")))
    }

    @Test fun initialBusyOrWrongModelScopeCannotStartSave() {
        val gate=GenerationSaveGate()
        val owner=state()
        val scope=requireNotNull(ChatOptionsSheetRules.capture(owner))
        assertNull(gate.begin(scope,ChatOptionsModelKey("p","other"),params,owner))
        assertNull(gate.begin(scope,model,params,state(busy=true)))
        assertNull(gate.begin(scope,model,params,state(b)))
    }
}
