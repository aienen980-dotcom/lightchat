package com.lightchat.app.ui.chat

import com.lightchat.app.model.MessageStatus
import com.lightchat.app.network.ChatErrorKind
import com.lightchat.app.network.ChatEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamTerminalPolicyTest {
    @Test fun typedInterruptionIsInterruptedWithOrWithoutVisibleContent() {
        val interrupted = ChatEvent.Error(
            kind = ChatErrorKind.NETWORK,
            detail = "The response stream ended before completion",
            retryable = true,
            interrupted = true,
        )
        // A tools-only truncated stream has no visible text or reasoning.
        for (hasOutput in listOf(false, true)) {
            assertEquals(
                MessageStatus.INTERRUPTED,
                StreamTerminalPolicy.status(false, interrupted, hasOutput, null),
            )
        }
    }

    @Test fun ordinaryErrorsRemainFailedEvenWithPartialContent() {
        for (error in listOf(
            ChatEvent.Error(ChatErrorKind.NETWORK, retryable = true),
            ChatEvent.Error(ChatErrorKind.TIMEOUT, retryable = true),
            ChatEvent.Error(ChatErrorKind.AUTH),
        )) {
            assertEquals(MessageStatus.FAILED, StreamTerminalPolicy.status(false, error, true, null))
        }
    }

    @Test fun userStopWinsOverTypedInterruption() {
        val interrupted = ChatEvent.Error(ChatErrorKind.NETWORK, retryable = true, interrupted = true)
        assertEquals(MessageStatus.CANCELLED, StreamTerminalPolicy.status(true, interrupted, true, null))
    }

    @Test fun successfulAndEmptyUnterminatedTurnsRetainTheirOldStatus() {
        assertEquals(MessageStatus.COMPLETED, StreamTerminalPolicy.status(false, null, true, null))
        assertEquals(MessageStatus.COMPLETED, StreamTerminalPolicy.status(false, null, false, "stop"))
        assertEquals(MessageStatus.FAILED, StreamTerminalPolicy.status(false, null, false, null))
    }
}
