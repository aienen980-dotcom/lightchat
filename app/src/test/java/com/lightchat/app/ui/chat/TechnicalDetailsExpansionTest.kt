package com.lightchat.app.ui.chat

import org.junit.Assert.*
import org.junit.Test

class TechnicalDetailsExpansionTest {
    private val ordinary=ChatTarget.Persisted("a")
    private val a=MessageHolderKey(ordinary,"message")
    private val b=MessageHolderKey(ChatTarget.Persisted("b"),"message")
    private val temporary=MessageHolderKey(ChatTarget.Temporary("temp",1),"message")
    private val recreatedTemporary=MessageHolderKey(ChatTarget.Temporary("temp",2),"message")

    @Test fun availableUsageStartsCollapsedButOffersARealToggle() {
        val state=TechnicalDetailsExpansion<MessageHolderKey>()
        assertEquals(TechnicalDetailsVisibility(true,false),state.present(a,true))
    }

    @Test fun noUsageHidesBothDetailsAndToggle() {
        val state=TechnicalDetailsExpansion<MessageHolderKey>()
        assertEquals(TechnicalDetailsVisibility(false,false),state.present(a,false))
        assertFalse(state.toggle(a,false))
    }

    @Test fun explicitToggleShowsFullDetailAndSecondTapCollapses() {
        val state=TechnicalDetailsExpansion<MessageHolderKey>()
        assertTrue(state.toggle(a,true))
        assertEquals(TechnicalDetailsVisibility(true,true),state.present(a,true))
        assertFalse(state.toggle(a,true))
        assertEquals(TechnicalDetailsVisibility(true,false),state.present(a,true))
    }

    @Test fun identicalMessageIdsAcrossOwnersNeverShareChoices() {
        val state=TechnicalDetailsExpansion<MessageHolderKey>()
        state.toggle(a,true)
        assertTrue(state.present(a,true).expanded)
        assertFalse(state.present(b,true).expanded)
        assertFalse(state.present(temporary,true).expanded)
    }

    @Test fun temporaryEpochAndPrivateResetDiscardExpansion() {
        val state=TechnicalDetailsExpansion<MessageHolderKey>()
        state.toggle(temporary,true)
        assertFalse(state.present(recreatedTemporary,true).expanded)
        state.clear()
        assertFalse(state.present(temporary,true).expanded)
    }

    @Test fun expansionMemoryIsBoundedWithoutRetainingContent() {
        val state=TechnicalDetailsExpansion<MessageHolderKey>(maxExpanded=1)
        state.toggle(a,true);state.toggle(b,true)
        assertFalse(state.present(a,true).expanded)
        assertTrue(state.present(b,true).expanded)
    }

    @Test fun absentDataNeverShowsOldExpansion() {
        val state=TechnicalDetailsExpansion<MessageHolderKey>()
        state.toggle(a,true)
        assertEquals(TechnicalDetailsVisibility(false,false),state.present(a,false))
    }
}
