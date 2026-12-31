package com.lightchat.app.data

import com.lightchat.app.model.Conversation

/** A committed ordinary turn from the real database, never a UI prediction. */
data class OrdinaryTurnReceipt(
    val attemptId: String,
    val conversation: Conversation,
    val userMessageId: String,
    val assistantMessageId: String,
    val committedAttachmentIds: List<String>,
) {
    override fun toString(): String = "OrdinaryTurnReceipt(attachmentCount=${committedAttachmentIds.size})"
}

enum class OrdinaryTurnCommitFailure { INVALID_PLAN, CONFLICT, SAVE_FAILED }

sealed interface OrdinaryTurnCommitResult {
    /**
     * Only a freshly verified successful transaction may authorize first
     * dispatch. Recovered durable rows are shown but never sent automatically.
     */
    data class Committed(val receipt: OrdinaryTurnReceipt, val newlyCommitted: Boolean) : OrdinaryTurnCommitResult
    data class Rejected(val reason: OrdinaryTurnCommitFailure) : OrdinaryTurnCommitResult
    data object Indeterminate : OrdinaryTurnCommitResult
}
