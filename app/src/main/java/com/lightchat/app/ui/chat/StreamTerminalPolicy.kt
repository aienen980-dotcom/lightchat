package com.lightchat.app.ui.chat

import com.lightchat.app.model.MessageStatus
import com.lightchat.app.network.ChatEvent
import java.util.Locale

internal enum class StreamTerminalIssue { OUTPUT_LIMIT, CONTENT_FILTERED, INCOMPLETE, NO_ANSWER }
internal data class StreamTerminalDecision(val status: MessageStatus, val issue: StreamTerminalIssue? = null)

/** Truthful local end state, independent of elapsed generation time.
 * A provider finish reason can establish a non-successful terminal, and
 * an actual terminal notification is distinct from a nullable reason. */
internal object StreamTerminalPolicy {
    fun evaluate(
        stopped: Boolean, error: ChatEvent.Error?, hasOutput: Boolean,
        hasAnswer: Boolean, finishReason: String?, terminalObserved: Boolean,
    ): StreamTerminalDecision {
        if (stopped) return StreamTerminalDecision(MessageStatus.CANCELLED)
        if (error != null) return StreamTerminalDecision(
            if (error.interrupted) MessageStatus.INTERRUPTED else MessageStatus.FAILED,
        )
        if (!terminalObserved) return StreamTerminalDecision(
            if (hasOutput) MessageStatus.INTERRUPTED else MessageStatus.FAILED,
            StreamTerminalIssue.INCOMPLETE,
        )
        val reason = finishReason?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        // A nullable compatible DONE does not establish a final answer from
        // usage-only frames. Preserve the previous explicit empty failure.
        if (reason == null && !hasOutput) return StreamTerminalDecision(
            MessageStatus.FAILED, StreamTerminalIssue.INCOMPLETE,
        )
        val issue = when (reason) {
            "length", "max_tokens", "max_output_tokens" -> StreamTerminalIssue.OUTPUT_LIMIT
            "content_filter", "refusal", "safety", "recitation", "blocklist",
            "prohibited_content", "spii" -> StreamTerminalIssue.CONTENT_FILTERED
            // A compatible explicit DONE may carry no reason. Natural stops
            // still require no extra operation or invented follow-up.
            null, "stop", "end_turn", "stop_sequence", "completed" ->
                if (hasOutput && !hasAnswer) StreamTerminalIssue.NO_ANSWER else null
            // Includes incomplete / paused / aborted / error / unresolved
            // tool calls / unknown terminal reasons. No silent success.
            else -> StreamTerminalIssue.INCOMPLETE
        }
        return if (issue == null) StreamTerminalDecision(MessageStatus.COMPLETED)
        else StreamTerminalDecision(MessageStatus.INTERRUPTED, issue)
    }

    /** Existing callers represented a compatible terminal with a nullable
     * reason and actual body. The real VM supplies the observed event bit. */
    fun status(stopped: Boolean, error: ChatEvent.Error?, hasOutput: Boolean, finishReason: String?): MessageStatus =
        evaluate(stopped, error, hasOutput, hasOutput, finishReason, hasOutput || finishReason != null).status
}
