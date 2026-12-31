package com.lightchat.app.ui.chat

import org.junit.Assert.*
import org.junit.Test

class FirstPresentationObservationsTest {
    private val a=MessageHolderKey(ChatTarget.Persisted("a"),"m")
    private val valid=PresentationEvidence(true,true,true,true,true)
    @Test fun realReasoningAndAnswerHaveIndependentFirstBind() {
        val tracker=FirstPresentationObservations()
        assertTrue(tracker.record(a,PresentationKind.REASONING,PresentationStage.BIND,valid))
        assertTrue(tracker.record(a,PresentationKind.ANSWER,PresentationStage.BIND,valid))
        assertFalse(tracker.record(a,PresentationKind.REASONING,PresentationStage.BIND,valid))
    }
    @Test fun actualDrawObservationIsDistinctFromBinding() {
        val tracker=FirstPresentationObservations()
        assertTrue(tracker.record(a,PresentationKind.ANSWER,PresentationStage.BIND,valid))
        assertFalse(tracker.reported(a,PresentationKind.ANSWER,PresentationStage.DRAW))
        assertTrue(tracker.record(a,PresentationKind.ANSWER,PresentationStage.DRAW,valid))
        assertFalse(tracker.record(a,PresentationKind.ANSWER,PresentationStage.DRAW,valid))
    }
    @Test fun offscreenPrefetchDoesNotConsumeVisibleMetricAndActualLaterBindingCanWin() {
        val tracker=FirstPresentationObservations()
        assertFalse(tracker.record(a,PresentationKind.ANSWER,PresentationStage.BIND,valid.copy(visible=false)))
        assertTrue(tracker.record(a,PresentationKind.ANSWER,PresentationStage.BIND,valid))
    }
    @Test fun staleRowAndRecycledHolderNeverConsumeObservation() {
        val tracker=FirstPresentationObservations()
        assertFalse(tracker.record(a,PresentationKind.ANSWER,PresentationStage.BIND,valid.copy(rowCurrent=false)))
        assertFalse(tracker.record(a,PresentationKind.ANSWER,PresentationStage.BIND,valid.copy(holderCurrent=false)))
        assertTrue(tracker.record(a,PresentationKind.ANSWER,PresentationStage.BIND,valid))
    }
    @Test fun endedStreamAndEmptyBodyDoNotProduceTiming() {
        val tracker=FirstPresentationObservations()
        assertFalse(tracker.record(a,PresentationKind.ANSWER,PresentationStage.BIND,valid.copy(streaming=false)))
        assertFalse(tracker.record(a,PresentationKind.ANSWER,PresentationStage.BIND,valid.copy(hasContent=false)))
    }
    @Test fun tempEpochAndMessageOwnerIndependentAndClearable() {
        val tracker=FirstPresentationObservations()
        assertTrue(tracker.record(a,PresentationKind.ANSWER,PresentationStage.BIND,valid))
        val temp=MessageHolderKey(ChatTarget.Temporary("a",1),"m")
        assertTrue(tracker.record(temp,PresentationKind.ANSWER,PresentationStage.BIND,valid))
        assertTrue(tracker.record(MessageHolderKey(ChatTarget.Temporary("a",2),"m"),PresentationKind.ANSWER,PresentationStage.BIND,valid))
        tracker.clear()
        assertTrue(tracker.record(a,PresentationKind.ANSWER,PresentationStage.BIND,valid))
    }
}
