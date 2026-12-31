package com.lightchat.app.ui.chat

import org.junit.Assert.*
import org.junit.Test

class ChatScreenModeTest {
    private val ordinary = ChatTarget.Persisted("ordinary")
    private val other = ChatTarget.Persisted("other")
    private val tmp = ChatTarget.Temporary("temp", 4)
    private val nextTmp = ChatTarget.Temporary("temp", 5)

    @Test fun loadedOrdinaryDraftOffersRealEntryWithoutPrivateUi() {
        val mode = ChatScreenRules.present(true,false,null,null,true)
        assertFalse(mode.temporary)
        assertTrue(mode.showTemporaryEntry)
        assertTrue(mode.enableTemporaryEntry)
        assertTrue(mode.showAttachments)
        assertTrue(mode.allowHistoryManagement)
    }

    @Test fun ordinaryBusyKeepsEntryDisabled() {
        val mode=ChatScreenRules.present(true,true,ordinary,RunIdentity(ordinary,"r"),true)
        assertTrue(mode.showTemporaryEntry)
        assertFalse(mode.enableTemporaryEntry)
        assertFalse(mode.otherChatGenerating)
        assertTrue(mode.allowHistoryManagement)
    }

    @Test fun unloadedScreenDoesNotOfferEntry() {
        val mode=ChatScreenRules.present(false,false,null,null,true)
        assertFalse(mode.showTemporaryEntry)
        assertFalse(mode.enableTemporaryEntry)
        assertFalse(mode.temporary)
    }

    @Test fun typedTemporaryOwnerHasRealModeAndTextOnlyCapability() {
        val mode=ChatScreenRules.present(true,false,tmp,null,false)
        assertTrue(mode.temporary)
        assertFalse(mode.showTemporaryEntry)
        assertFalse(mode.enableTemporaryEntry)
        assertFalse(mode.showAttachments)
        assertFalse(mode.allowHistoryManagement)
        assertFalse(mode.otherChatGenerating)
    }

    @Test fun activeTemporaryRunDoesNotMasqueradeAsOrdinary() {
        val mode=ChatScreenRules.present(true,true,tmp,RunIdentity(tmp,"r"),false)
        assertTrue(mode.temporary)
        assertFalse(mode.showTemporaryEntry)
        assertFalse(mode.enableTemporaryEntry)
        assertFalse(mode.showAttachments)
        assertFalse(mode.allowHistoryManagement)
    }

    @Test fun shownAndAuthoritativeTempBothPreventSavedStateEvenDuringTransition() {
        assertTrue(ChatScreenRules.canSaveActivity(null,ordinary))
        assertTrue(ChatScreenRules.canSaveActivity(ordinary,ordinary))
        assertFalse(ChatScreenRules.canSaveActivity(ordinary,tmp))
        assertFalse(ChatScreenRules.canSaveActivity(tmp,ordinary))
        assertFalse(ChatScreenRules.canSaveActivity(tmp,tmp))
    }

    @Test fun adapterResetOnlyOnTransitionsInvolvingDistinctPrivateOwner() {
        assertFalse(ChatScreenRules.resetPrivateAdapter(null,ordinary))
        assertFalse(ChatScreenRules.resetPrivateAdapter(ordinary,other))
        assertFalse(ChatScreenRules.resetPrivateAdapter(tmp,tmp))
        assertTrue(ChatScreenRules.resetPrivateAdapter(null,tmp))
        assertTrue(ChatScreenRules.resetPrivateAdapter(ordinary,tmp))
        assertTrue(ChatScreenRules.resetPrivateAdapter(tmp,ordinary))
        assertTrue(ChatScreenRules.resetPrivateAdapter(tmp,nextTmp))
    }

    @Test fun exitConfirmationCannotCloseReenteredOwner() {
        assertTrue(ChatScreenRules.confirmedExit(tmp,tmp))
        assertFalse(ChatScreenRules.confirmedExit(tmp,nextTmp))
        assertFalse(ChatScreenRules.confirmedExit(tmp,ordinary))
        assertFalse(ChatScreenRules.confirmedExit(tmp,null))
    }

    @Test fun staleStopCannotCancelNewRunOnSameChat() {
        val a=RunIdentity(ordinary,"a")
        val b=RunIdentity(ordinary,"b")
        assertNull(ChatScreenRules.stopScope(ordinary,a,true,ordinary,b,true))
    }

    @Test fun staleStopCannotTargetNewTemporaryGenerationOrChangedSelection() {
        val a=RunIdentity(tmp,"a")
        val b=RunIdentity(nextTmp,"b")
        assertNull(ChatScreenRules.stopScope(tmp,a,true,nextTmp,b,true))
        assertNull(ChatScreenRules.stopScope(tmp,a,true,ordinary,RunIdentity(ordinary,"x"),true))
    }

    @Test fun ordinaryGlobalBusyDisclosesOtherChatAndStopsOnlyItsActualRun() {
        val run=RunIdentity(ordinary,"run")
        val mode=ChatScreenRules.present(true,true,other,run,true)
        assertTrue(mode.otherChatGenerating)
        assertEquals(StopScope(other,run),ChatScreenRules.stopScope(other,run,true,other,run,true))
    }

    @Test fun currentPreparationCanStopButAnOlderSnapshotCannotStopItsRegisteredRun() {
        assertEquals(StopScope(tmp,null),ChatScreenRules.stopScope(tmp,null,true,tmp,null,true))
        assertNull(ChatScreenRules.stopScope(tmp,null,true,tmp,RunIdentity(tmp,"new"),true))
        assertNull(ChatScreenRules.stopScope(tmp,null,true,tmp,null,false))
    }

    @Test fun composerActionsRequireRenderedAndLatestTokenAndNoNull() {
        assertTrue(ChatScreenRules.acceptsComposerToken("scope","scope"))
        assertFalse(ChatScreenRules.acceptsComposerToken("old","new"))
        assertFalse(ChatScreenRules.acceptsComposerToken(null,"new"))
    }
}
