package com.lightchat.app.ui.chat

import com.lightchat.app.network.DispatchPermit
import com.lightchat.app.network.DispatchOutcome
import org.junit.Assert.*
import org.junit.Test

class ChatLifecyclePolicyTest {
    @Test fun rotationStopsNewOrdinaryAdmissionWithoutRevokingAlreadyOpenedOrTemp() {
        val ordinaryWaiting=DispatchPermit()
        val ordinaryOpened=DispatchPermit()
        assertTrue(ordinaryOpened.admit { "opened" } is DispatchOutcome.Opened)
        var tempRevoked=false
        val registry=ConversationRunRegistry<Unit>(initialLimit=1)
        val first=RunIdentity(ChatTarget.Persisted("a"),"a")
        val next=RunIdentity(ChatTarget.Persisted("b"),"b")
        registry.submit(first,Unit); registry.submit(next,Unit)
        ChatLifecyclePolicy.onStop(true) { foreground,retainTemporary ->
            ordinaryWaiting.setForegroundBeforeFirstDispatch(foreground)
            ordinaryOpened.setForegroundBeforeFirstDispatch(foreground)
            registry.setDispatchEnabled(foreground)
            if (!retainTemporary) tempRevoked=true
        }
        assertEquals(DispatchOutcome.Paused,ordinaryWaiting.admit {"never before actual foreground"})
        assertTrue(ordinaryOpened.admit {"existing"} is DispatchOutcome.Opened)
        assertFalse(tempRevoked); assertTrue(registry.acceptsEvents(first))
        assertTrue(registry.complete(first).started.isEmpty())
        assertEquals(listOf(ConversationRunWork(next,Unit)),registry.setDispatchEnabled(true))
        ordinaryWaiting.setForegroundBeforeFirstDispatch(true)
        assertTrue(ordinaryWaiting.admit {"first"} is DispatchOutcome.Opened)
    }

    @Test fun trueBackgroundPausesNotOpenedAndRevokesTempButKeepsOpenedOrdinary() {
        val waiting=DispatchPermit(); val opened=DispatchPermit()
        opened.admit {"initial"}; var temporaryRetained=true
        ChatLifecyclePolicy.onStop(false) { foreground,retainTemporary ->
            temporaryRetained=retainTemporary
            waiting.setForegroundBeforeFirstDispatch(foreground)
            opened.setForegroundBeforeFirstDispatch(foreground)
        }
        assertFalse(temporaryRetained)
        assertEquals(DispatchOutcome.Paused,waiting.admit {"no"})
        assertTrue(opened.admit {"already opened"} is DispatchOutcome.Opened)
    }

    @Test fun scopeCancellationIsNotAnExplicitUserStop() {
        assertEquals(OrdinaryEndCause.INTERRUPTED,ChatLifecyclePolicy.ordinaryEnd(true,false))
    }

    @Test fun explicitStopWinsAndNaturalCompletionIsNotInterruption() {
        assertEquals(OrdinaryEndCause.USER_STOP,ChatLifecyclePolicy.ordinaryEnd(true,true))
        assertEquals(OrdinaryEndCause.NATURAL,ChatLifecyclePolicy.ordinaryEnd(false,false))
    }
}
