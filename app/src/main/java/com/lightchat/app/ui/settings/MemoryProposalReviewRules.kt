package com.lightchat.app.ui.settings

import com.lightchat.app.data.MemoryProposal
import com.lightchat.app.data.MemoryProposalOperation
import com.lightchat.app.data.MemoryProposalPage
import com.lightchat.app.data.MemoryProposalPolicy
import com.lightchat.app.data.MemoryProposalReviewResult
import com.lightchat.app.data.MemoryProposalState
import com.lightchat.app.model.MemorySensitivity

internal enum class ProposalReviewAction { APPROVE, REJECT }
internal data class ProposalReviewActions(
    val approve: Boolean, val reject: Boolean,
    val sensitivityChoices: List<MemorySensitivity> = emptyList(), val defaultSensitivity: MemorySensitivity? = null,
)
internal data class ProposalReviewTicket(
    val id: String, val generation: Long, val sequence: Long,
    val action: ProposalReviewAction, val sensitivity: MemorySensitivity?,
)

/** Local display/confirmation rules. The repository remains the final authority
 * for source proof, version, consent, scope, and transactional approval. */
internal object MemoryProposalReviewRules {
    fun actions(item: MemoryProposal, now: Long): ProposalReviewActions {
        if (item.state != MemoryProposalState.PENDING_REVIEW ||
            !MemoryProposalPolicy.activeAt(item.createdAt, item.expiresAt, now)) {
            return ProposalReviewActions(false, false)
        }
        val validTarget = when (item.operation) {
            MemoryProposalOperation.CREATE -> item.targetMemoryId == null && item.targetVersion == null
            MemoryProposalOperation.UPDATE -> !item.targetMemoryId.isNullOrBlank() &&
                (item.targetVersion ?: 0) > 0 && !item.targetContent.isNullOrBlank()
        }
        val validEvidence = item.conversationId.isNotBlank() && item.sourceMessageId.isNotBlank() &&
            item.content.isNotBlank() && item.sourceQuote.isNotBlank()
        if (!validTarget || !validEvidence) return ProposalReviewActions(false, true)
        val choices = MemorySensitivity.entries.filter { it.ordinal >= item.minimumSensitivity.ordinal }
        val default = when (item.operation) {
            MemoryProposalOperation.CREATE -> MemorySensitivity.SENSITIVE
            MemoryProposalOperation.UPDATE -> item.minimumSensitivity
        }
        return ProposalReviewActions(true, true, choices, default)
    }
}

/** No optimistic approval: only a matching real repository acknowledgement
 * settles a review, and the visible state is refreshed from storage afterward. */
internal class MemoryProposalReviewUiSession {
    private var generation = 0L
    private var sequence = 0L
    private var dismissed = false
    private var loading = false
    private var pending: ProposalReviewTicket? = null
    val reviewing: Boolean get() = pending != null
    var page: MemoryProposalPage? = null
        private set

    fun beginLoad(): Long? {
        if (dismissed || reviewing) return null
        loading = true
        page = null
        return ++generation
    }

    fun acceptLoad(ticket: Long, value: MemoryProposalPage): Boolean {
        if (dismissed || !loading || ticket != generation) return false
        loading = false
        page = value
        return true
    }

    fun beginReview(
        item: MemoryProposal, action: ProposalReviewAction, sensitivity: MemorySensitivity?, now: Long,
    ): ProposalReviewTicket? {
        if (dismissed || loading || reviewing) return null
        val shown = page?.takeUnless { it.busy || it.failed } ?: return null
        if (shown.items.none { it == item }) return null
        val actions = MemoryProposalReviewRules.actions(item, now)
        when (action) {
            ProposalReviewAction.APPROVE -> if (!actions.approve || sensitivity !in actions.sensitivityChoices) return null
            ProposalReviewAction.REJECT -> if (!actions.reject || sensitivity != null) return null
        }
        return ProposalReviewTicket(item.id, generation, ++sequence, action, sensitivity).also { pending = it }
    }

    fun completeReview(ticket: ProposalReviewTicket, result: MemoryProposalReviewResult): MemoryProposalReviewResult? {
        if (dismissed || pending != ticket || ticket.generation != generation) return null
        pending = null
        page = null
        generation++
        return result
    }

    fun closed() {
        dismissed = true
        loading = false
        pending = null
        page = null
        generation++
    }
}
