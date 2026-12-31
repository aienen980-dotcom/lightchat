package com.lightchat.app.data.db

import com.lightchat.app.data.OrdinaryTurnCommitFailure
import com.lightchat.app.data.OrdinaryTurnCommitResult
import com.lightchat.app.data.OrdinaryTurnPlan
import com.lightchat.app.data.OrdinaryTurnReceipt
import java.util.Collections

/** Actual raw storage projections, not display-normalized message values. */
internal data class OrdinaryTurnStoredRows(
    val conversation: ConversationRecord?,
    val newUser: MessageRecord?,
    val assistant: MessageRecord?,
    val relatedAttachments: List<AttachmentRecord>,
) {
    override fun toString(): String =
        "OrdinaryTurnStoredRows(conversationPresent=${conversation != null}, userPresent=${newUser != null}, " +
            "assistantPresent=${assistant != null}, attachmentCount=${relatedAttachments.size})"
}

internal sealed interface OrdinaryTurnReadback {
    data class Exact(val receipt: OrdinaryTurnReceipt) : OrdinaryTurnReadback
    data object Absent : OrdinaryTurnReadback
    data object Unknown : OrdinaryTurnReadback
}

/** Read exact raw storage identity. Never treat a normalized display fallback as durable proof. */
internal object OrdinaryTurnReceiptPolicy {
    fun inspect(plan: OrdinaryTurnPlan, rows: OrdinaryTurnStoredRows): OrdinaryTurnReadback {
        val c = rows.conversation
        val plannedUser = plan.newUser
        val plannedAssistant = plan.assistant
        if (rows.newUser == null && rows.assistant == null && rows.relatedAttachments.isEmpty()) {
            // A missing attempted row does not prove rollback if a candidate
            // conversation somehow exists or a leaf points to a missing new node.
            if ((plan.createsConversation && c != null) ||
                (c != null && c.id != plan.conversation.id) ||
                c?.activeLeafId == plannedAssistant.id ||
                (plannedUser != null && c?.activeLeafId == plannedUser.id)
            ) return OrdinaryTurnReadback.Unknown
            return OrdinaryTurnReadback.Absent
        }
        if (c == null || c.id != plan.conversation.id || c.activeLeafId != plannedAssistant.id ||
            c.updatedAt < maxOf(plan.now, plannedAssistant.updatedAt, plannedUser?.updatedAt ?: plannedAssistant.updatedAt)
        ) return OrdinaryTurnReadback.Unknown
        if (plan.createsConversation) {
            val expected = RecordMapping.toConversationRecord(plan.conversation)
            if (c.createdAt != expected.createdAt || c.title != expected.title ||
                c.profileId != expected.profileId || c.modelId != expected.modelId
            ) return OrdinaryTurnReadback.Unknown
        }
        if (rows.assistant != RecordMapping.toMessageRecord(plannedAssistant) ||
            rows.newUser != plannedUser?.let(RecordMapping::toMessageRecord)
        ) return OrdinaryTurnReadback.Unknown
        val expectedAttachments = plan.attachments.map(RecordMapping::toAttachmentRecord)
        if (rows.relatedAttachments.size != expectedAttachments.size ||
            rows.relatedAttachments.toSet() != expectedAttachments.toSet()
        ) return OrdinaryTurnReadback.Unknown
        val userId = plannedUser?.id ?: plannedAssistant.parentId ?: return OrdinaryTurnReadback.Unknown
        return OrdinaryTurnReadback.Exact(OrdinaryTurnReceipt(
            plan.attemptId, RecordMapping.toConversation(c), userId, plannedAssistant.id,
            Collections.unmodifiableList(ArrayList(plan.attachments.map { it.id })),
        ))
    }

    /** Must be called only after the writer marked success AND endTransaction returned normally. */
    fun confirmedCommit(
        insideReadback: OrdinaryTurnReadback?, markedSuccessful: Boolean, endConfirmed: Boolean,
    ): OrdinaryTurnCommitResult.Committed? =
        if (markedSuccessful && endConfirmed && insideReadback is OrdinaryTurnReadback.Exact)
            OrdinaryTurnCommitResult.Committed(insideReadback.receipt, true)
        else null

    /** Unknown storage outcomes never authorize dispatch; verified older rows are recovered only. */
    fun afterFailure(
        plan: OrdinaryTurnPlan, rows: OrdinaryTurnStoredRows?, reason: OrdinaryTurnCommitFailure,
    ): OrdinaryTurnCommitResult = when (val readback = rows?.let { inspect(plan, it) }) {
        is OrdinaryTurnReadback.Exact -> OrdinaryTurnCommitResult.Committed(readback.receipt, false)
        OrdinaryTurnReadback.Absent -> OrdinaryTurnCommitResult.Rejected(reason)
        OrdinaryTurnReadback.Unknown, null -> OrdinaryTurnCommitResult.Indeterminate
    }
}
