package com.lightchat.app.ui.chat

import com.lightchat.app.model.ModelInfo
import org.junit.Assert.*
import org.junit.Test

class ChatOptionsSheetRulesTest {
    private val saved = ChatTarget.Persisted("chat")
    private val temp = ChatTarget.Temporary("temp",1)
    private val models = mapOf("p" to listOf(ModelInfo("p","a"),ModelInfo("p","b")))
    private val a = ChatOptionsModelKey("p","a")
    private val b = ChatOptionsModelKey("p","b")
    private fun state(target: ChatTarget?=saved, token: String?="token", selected: String="a", loaded: Boolean=true,
        busy: Boolean=false) = ChatUiState(loaded=loaded,activeTarget=target,draftToken=token,streaming=busy,
        selectedProfileId="p",selectedModelId=selected,modelsByProfile=models)

    @Test fun exactVisibleDraftCanOpenAndRemainCurrent() {
        val snapshot=state()
        val scope=ChatOptionsSheetRules.capture(snapshot)!!
        assertTrue(ChatOptionsSheetRules.isCurrent(scope,snapshot))
        assertEquals(a,ChatOptionsSheetRules.selectedModel(snapshot))
    }

    @Test fun notLoadedOrMissingDraftTokenCannotCreateARealSheetScope() {
        assertNull(ChatOptionsSheetRules.capture(state(loaded=false)))
        assertNull(ChatOptionsSheetRules.capture(state(token=null)))
    }

    @Test fun sameNullTargetButDifferentDraftTokenInvalidatesOldSheet() {
        val scope=ChatOptionsSheetRules.capture(state(target=null,token="draft-A"))!!
        assertFalse(ChatOptionsSheetRules.isCurrent(scope,state(target=null,token="draft-B")))
    }

    @Test fun samePersistedTargetNewDraftEpochRejectsOldOptionCallbacks() {
        val scope=ChatOptionsSheetRules.capture(state(token="old"))!!
        assertFalse(ChatOptionsSheetRules.isCurrent(scope,state(token="new")))
    }

    @Test fun newBusyRunOrDifferentTargetDisablesOldSheetActions() {
        val scope=ChatOptionsSheetRules.capture(state())!!
        assertFalse(ChatOptionsSheetRules.isCurrent(scope,state(busy=true)))
        assertFalse(ChatOptionsSheetRules.isCurrent(scope,state(target=temp)))
    }

    @Test fun failedOrLateModelSelectionMustNotApplyVisionToPreviousModel() {
        val snapshot=state(selected="a")
        val scope=ChatOptionsSheetRules.capture(snapshot)!!
        assertFalse(ChatOptionsSheetRules.canApplyVision(scope,b,snapshot))
        assertTrue(ChatOptionsSheetRules.canApplyVision(scope,b,state(selected="b")))
    }

    @Test fun missingRequestedModelDoesNotBecomeAmbientVisionOverride() {
        val snapshot=state()
        val scope=ChatOptionsSheetRules.capture(snapshot)!!
        assertFalse(ChatOptionsSheetRules.canApplyVision(scope,null,snapshot))
        assertFalse(ChatOptionsSheetRules.canApplyVision(scope,ChatOptionsModelKey("p","deleted"),snapshot))
    }

    @Test fun temporaryCanSelectGenuineModelButCannotPersistCapability() {
        val snapshot=state(target=temp)
        val scope=ChatOptionsSheetRules.capture(snapshot)!!
        assertTrue(ChatOptionsSheetRules.isCurrent(scope,snapshot))
        assertFalse(ChatOptionsSheetRules.canApplyVision(scope,a,snapshot))
    }

    @Test fun sheetFitsNarrowPhoneAndCapsWideScreen() {
        assertEquals(320,ChatOptionsSheetRules.sheetWidthPx(320,560))
        assertEquals(560,ChatOptionsSheetRules.sheetWidthPx(1000,560))
    }

    @Test fun realModelIsAbsentWhenMetadataDoesNotContainIt() {
        assertNull(ChatOptionsSheetRules.selectedModel(state(selected="missing")))
    }
}
