package com.lightchat.app.ui.chat

import org.junit.Assert.*
import org.junit.Test

class ChatOptionsSaveInteractionTest {
    @Test fun saveWaitsForActualAcknowledgementAndPreventsRepeatedLaunch() {
        val ui=ChatOptionsSaveInteraction()
        assertEquals(SaveSheetEffect.WAIT,ui.begin()?.effect)
        assertTrue(ui.pending)
        assertNull(ui.begin())
    }
    @Test fun failedSaveKeepsEnteredValuesEditableAndAllowsRetry() {
        val ui=ChatOptionsSaveInteraction()
        val first=ui.begin()!!
        assertEquals(SaveSheetEffect.RETAIN_FAILURE,ui.settle(first.ticket,false,true))
        assertFalse(ui.pending)
        assertNotEquals(first.ticket,ui.begin()!!.ticket)
    }
    @Test fun confirmedCurrentSaveAloneAllowsNormalDismiss() {
        val ui=ChatOptionsSaveInteraction()
        val first=ui.begin()!!
        assertEquals(SaveSheetEffect.DISMISS_CONFIRMED,ui.settle(first.ticket,true,true))
        assertFalse(ui.pending)
    }
    @Test fun staleScopeNeverAppliesSuccessfulResultToNewSelection() {
        val ui=ChatOptionsSaveInteraction()
        val first=ui.begin()!!
        assertEquals(SaveSheetEffect.DISMISS_STALE,ui.settle(first.ticket,true,false))
        assertFalse(ui.pending)
    }
    @Test fun oldCompletionCannotDismissANewerRetry() {
        val ui=ChatOptionsSaveInteraction()
        val first=ui.begin()!!
        ui.settle(first.ticket,false,true)
        val second=ui.begin()!!
        assertEquals(SaveSheetEffect.IGNORE,ui.settle(first.ticket,true,true))
        assertTrue(ui.pending)
        assertEquals(SaveSheetEffect.DISMISS_CONFIRMED,ui.settle(second.ticket,true,true))
    }
    @Test fun activityOrSheetDismissalInvalidatesPendingCallback() {
        val ui=ChatOptionsSaveInteraction()
        val first=ui.begin()!!
        ui.closed()
        assertEquals(SaveSheetEffect.IGNORE,ui.settle(first.ticket,true,true))
        assertNull(ui.begin())
    }
}
