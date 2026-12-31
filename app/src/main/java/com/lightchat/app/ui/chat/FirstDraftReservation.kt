package com.lightchat.app.ui.chat

/**
 * One local attempt to save an unsaved ordinary draft. Candidate UUIDs are
 * only intended row IDs; this is not a persisted conversation or a request.
 * No message text, attachment data, provider key or live UI callback is held.
 */
internal data class FirstDraftAttempt(
    val attemptId: String,
    val draftToken: String,
    val draftRevision: Long,
    val candidateConversationId: String,
    val runId: String,
    val userMessageId: String,
    val assistantMessageId: String,
) {
    init {
        require(listOf(attemptId, draftToken, candidateConversationId, runId,
            userMessageId, assistantMessageId).all { it.isNotBlank() })
        require(draftRevision >= 0L && userMessageId != assistantMessageId)
    }

    /** Caller must supply an actual successful transaction receipt. */
    fun matches(receipt: FirstDraftCommitReceipt): Boolean =
        receipt.attemptId == attemptId &&
            receipt.identity.target == ChatTarget.Persisted(candidateConversationId) &&
            receipt.identity.runId == runId &&
            receipt.userMessageId == userMessageId &&
            receipt.assistantMessageId == assistantMessageId
}

/** Opaque process-only reservation; compare by reference, never by draft text or ID alone. */
internal class FirstDraftReservation internal constructor(val attempt: FirstDraftAttempt)

/** The actual durable repository receipt will be adapted to this narrow gate. */
internal data class FirstDraftCommitReceipt(
    val attemptId: String,
    val identity: RunIdentity,
    val userMessageId: String,
    val assistantMessageId: String,
)

internal data class FirstDraftReservationState(
    val phase: ConversationRunPhase,
    val queuePosition: Int? = null,
)

internal sealed interface FirstDraftReservationDecision {
    data class Reserved(
        val reservation: FirstDraftReservation,
        val state: FirstDraftReservationState,
    ) : FirstDraftReservationDecision
    data class Rejected(val reason: RunAdmissionRejection) : FirstDraftReservationDecision
}
