package com.lightchat.app.data

import com.lightchat.app.model.Attachment
import com.lightchat.app.model.Conversation
import com.lightchat.app.model.MessageNode

enum class OrdinaryTurnOperation { SEND, EDIT_AND_RESEND, REGENERATE }

/**
 * One ordinary user-initiated turn to be saved. An unsaved conversation is
 * only a candidate until the complete transaction commits. Existing snapshots
 * supply the expected active leaf and exact source of an edit or regeneration.
 * IDs are generated once for this attempt, before any mutation.
 */
data class OrdinaryTurnPlan(
    val attemptId: String,
    val operation: OrdinaryTurnOperation,
    val conversation: Conversation,
    val createsConversation: Boolean,
    val newUser: MessageNode?,
    val assistant: MessageNode,
    val attachments: List<Attachment>,
    val now: Long,
    val source: MessageNode? = null,
    val sourceAttachments: List<Attachment> = emptyList(),
) {
    override fun toString(): String =
        "OrdinaryTurnPlan(operation=$operation, createsConversation=$createsConversation, attachmentCount=${attachments.size})"
}
