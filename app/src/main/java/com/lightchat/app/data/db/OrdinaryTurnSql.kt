package com.lightchat.app.data.db

import com.lightchat.app.data.OrdinaryTurnOperation
import com.lightchat.app.data.OrdinaryTurnPlan
import com.lightchat.app.data.db.LightChatSchema.Attachments
import com.lightchat.app.data.db.LightChatSchema.Conversations
import com.lightchat.app.data.db.LightChatSchema.MessageNodes
import com.lightchat.app.model.Attachment
import com.lightchat.app.model.Conversation
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role

internal enum class OrdinaryTurnSqlKind { INSERT, UPDATE, CHECK, APPEND_ORDINARY_USER }

internal data class OrdinaryTurnSqlStep(
    val label: String,
    val kind: OrdinaryTurnSqlKind,
    val sql: String?,
    val args: List<Any?>,
    val expectedRows: Int? = 1,
) {
    override fun toString(): String = "OrdinaryTurnSqlStep(label=$label, kind=$kind, expectedRows=$expectedRows)"
}

/**
 * Shared checked transaction plan for one ordinary turn. The native writer
 * must execute the sole ordered batch on the same SQLite transaction; tests
 * emit these exact statements/bindings against the actual SQLite DDL.
 */
internal object OrdinaryTurnSql {
    private fun insert(label: String, table: String, columns: List<String>, args: List<Any?>): OrdinaryTurnSqlStep {
        require(columns.size == args.size)
        return OrdinaryTurnSqlStep(label, OrdinaryTurnSqlKind.INSERT,
            "INSERT INTO $table (${columns.joinToString(", ")}) VALUES (${columns.joinToString(", ") { "?" }})",
            args)
    }

    internal fun insertConversation(row: Conversation, label: String = "insert-conversation"): OrdinaryTurnSqlStep {
        val r = RecordMapping.toConversationRecord(row)
        return insert(label, Conversations.TABLE, Conversations.ALL_COLUMNS,
            listOf(r.id, r.title, r.createdAt, r.updatedAt, r.activeLeafId, r.profileId, r.modelId))
    }

    internal fun insertMessage(row: MessageNode, label: String): OrdinaryTurnSqlStep {
        val r = RecordMapping.toMessageRecord(row)
        return insert(label, MessageNodes.TABLE, MessageNodes.ALL_COLUMNS,
            listOf(r.id, r.conversationId, r.parentId, r.role, r.content, r.reasoningContent,
                r.modelId, r.profileId, r.status, r.createdAt, r.updatedAt, r.usageJson,
                r.finishReason, r.errorInfo, r.attachmentIdsJson))
    }

    internal fun insertAttachment(row: Attachment, label: String): OrdinaryTurnSqlStep {
        val r = RecordMapping.toAttachmentRecord(row)
        return insert(label, Attachments.TABLE, Attachments.ALL_COLUMNS,
            listOf(r.id, r.conversationId, r.messageId, r.displayName, r.mimeType, r.sizeBytes, r.localPath, r.createdAt))
    }

    private fun check(label: String, sql: String, args: List<Any?>, expected: Int = 1) =
        OrdinaryTurnSqlStep(label, OrdinaryTurnSqlKind.CHECK, sql, args, expected)

    private fun storedOwner(conversationId: String, nodeId: String, user: Boolean = false) =
        check("check-parent-owner",
            "SELECT COUNT(*) FROM ${MessageNodes.TABLE} WHERE ${MessageNodes.ID} = ? " +
                "AND ${MessageNodes.CONVERSATION_ID} = ?" +
                (if (user) " AND ${MessageNodes.ROLE} = ?" else ""),
            if (user) listOf(nodeId, conversationId, Role.USER.name) else listOf(nodeId, conversationId))

    private fun sourceCheck(source: MessageNode): OrdinaryTurnSqlStep {
        val r = RecordMapping.toMessageRecord(source)
        return check("check-source-revision",
            "SELECT COUNT(*) FROM ${MessageNodes.TABLE} WHERE ${MessageNodes.ID} = ? " +
                "AND ${MessageNodes.CONVERSATION_ID} = ? AND ${MessageNodes.PARENT_ID} IS ? " +
                "AND ${MessageNodes.ROLE} = ? AND ${MessageNodes.STATUS} = ? " +
                "AND ${MessageNodes.CONTENT} = ? AND ${MessageNodes.UPDATED_AT} = ? " +
                "AND ${MessageNodes.ATTACHMENT_IDS} = ?",
            listOf(r.id, r.conversationId, r.parentId, r.role, r.status, r.content, r.updatedAt, r.attachmentIdsJson))
    }

    private fun attachmentSourceCheck(row: Attachment): OrdinaryTurnSqlStep =
        check("check-source-attachment",
            "SELECT COUNT(*) FROM ${Attachments.TABLE} WHERE ${Attachments.ID} = ? " +
                "AND ${Attachments.CONVERSATION_ID} = ? AND ${Attachments.MESSAGE_ID} = ? " +
                "AND ${Attachments.DISPLAY_NAME} = ? AND ${Attachments.MIME_TYPE} = ? " +
                "AND ${Attachments.SIZE_BYTES} = ? AND ${Attachments.LOCAL_PATH} = ? " +
                "AND ${Attachments.CREATED_AT} = ?",
            listOf(row.id, row.conversationId, row.messageId, row.displayName, row.mimeType,
                row.sizeBytes, row.localPath, row.createdAt))

    private fun checkedLeaf(plan: OrdinaryTurnPlan): OrdinaryTurnSqlStep {
        val timestamp = ConversationTimestamps.afterMessageWrite(plan.now,
            maxOf(plan.assistant.updatedAt, plan.newUser?.updatedAt ?: plan.assistant.updatedAt))
        return OrdinaryTurnSqlStep("set-assistant-leaf", OrdinaryTurnSqlKind.UPDATE,
            "UPDATE ${Conversations.TABLE} SET ${Conversations.ACTIVE_LEAF_ID} = ?, " +
                "${Conversations.UPDATED_AT} = MAX(${Conversations.UPDATED_AT}, ?) " +
                "WHERE ${Conversations.ID} = ? AND ${Conversations.ACTIVE_LEAF_ID} IS ?",
            listOf(plan.assistant.id, timestamp, plan.conversation.id, plan.conversation.activeLeafId))
    }

    /**
     * Validate the ordinary-only structural contract before assembling writes.
     * SQL guards below also check the actual stored revision/owner inside the
     * transaction, since a captured UI snapshot by itself is not authority.
     */
    private fun validate(plan: OrdinaryTurnPlan) {
        val id = plan.conversation.id
        val a = plan.assistant
        val u = plan.newUser
        val source = plan.source
        require(plan.attemptId.isNotBlank() && id.isNotBlank() && a.id.isNotBlank())
        require(a.conversationId == id && a.role == Role.ASSISTANT && a.status == MessageStatus.PENDING)
        require(a.content.isEmpty() && a.reasoningContent == null && a.usage == null &&
            a.finishReason == null && a.errorInfo == null && a.attachmentIds.isEmpty())
        require(!a.modelId.isNullOrBlank() && !a.profileId.isNullOrBlank())
        if (plan.createsConversation) {
            require(plan.operation == OrdinaryTurnOperation.SEND && plan.conversation.activeLeafId == null)
        }
        if (u != null) {
            require(u.id.isNotBlank() && u.id != a.id && u.id != u.parentId && u.parentId != a.id)
            require(u.conversationId == id && u.role == Role.USER && u.status == MessageStatus.COMPLETED)
            require(a.parentId == u.id && (u.content.isNotBlank() || plan.attachments.isNotEmpty()))
            val ids = plan.attachments.map { it.id }
            require(ids == u.attachmentIds && ids.toSet().size == ids.size && ids.none { it.isBlank() })
            require(plan.attachments.all {
                it.conversationId == id && it.messageId == u.id && it.localPath.isNotBlank() && it.sizeBytes >= 0L
            })
        } else {
            require(plan.attachments.isEmpty())
        }
        when (plan.operation) {
            OrdinaryTurnOperation.SEND -> {
                require(source == null && plan.sourceAttachments.isEmpty() && u != null)
                require(u.parentId == plan.conversation.activeLeafId)
            }
            OrdinaryTurnOperation.EDIT_AND_RESEND -> {
                require(!plan.createsConversation && u != null && source != null)
                require(source.conversationId == id && source.role == Role.USER &&
                    source.id != u.id && source.id != a.id && u.parentId == source.parentId)
                val oldRows = plan.sourceAttachments
                val oldIds = oldRows.map { it.id }
                require(oldIds.toSet().size == oldIds.size && oldIds.toSet() == source.attachmentIds.toSet())
                require(oldRows.all { it.conversationId == id && it.messageId == source.id })
                require(plan.attachments.size == oldRows.size &&
                    plan.attachments.none { it.id in oldIds })
                require(plan.attachments.zip(oldRows).all { (fresh, old) ->
                    fresh.displayName == old.displayName && fresh.mimeType == old.mimeType &&
                        fresh.sizeBytes == old.sizeBytes && fresh.localPath == old.localPath
                })
            }
            OrdinaryTurnOperation.REGENERATE -> {
                require(!plan.createsConversation && u == null && source != null && plan.sourceAttachments.isEmpty())
                require(source.conversationId == id && source.role == Role.ASSISTANT &&
                    source.id != a.id && source.parentId != null && a.parentId == source.parentId)
            }
        }
    }

    fun batches(plan: OrdinaryTurnPlan): List<List<OrdinaryTurnSqlStep>> {
        validate(plan)
        val id = plan.conversation.id
        val expectedLeaf = plan.conversation.activeLeafId
        val user = plan.newUser
        val source = plan.source
        return listOf(buildList {
            if (plan.createsConversation) {
                add(insertConversation(plan.conversation))
            } else {
                add(check("check-expected-leaf",
                    "SELECT COUNT(*) FROM ${Conversations.TABLE} WHERE ${Conversations.ID} = ? " +
                        "AND ${Conversations.ACTIVE_LEAF_ID} IS ?", listOf(id, expectedLeaf)))
                expectedLeaf?.let { add(storedOwner(id, it)) }
            }
            if (source != null) {
                add(sourceCheck(source))
                source.parentId?.let { add(storedOwner(id, it, user = plan.operation == OrdinaryTurnOperation.REGENERATE)) }
                if (plan.operation == OrdinaryTurnOperation.EDIT_AND_RESEND) {
                    add(check("check-source-attachment-count",
                        "SELECT COUNT(*) FROM ${Attachments.TABLE} WHERE ${Attachments.MESSAGE_ID} = ?",
                        listOf(source.id), plan.sourceAttachments.size))
                    plan.sourceAttachments.forEach { add(attachmentSourceCheck(it)) }
                }
            }
            if (user != null) {
                add(insertMessage(user, "insert-user"))
                plan.attachments.forEachIndexed { index, row -> add(insertAttachment(row, "insert-attachment-$index")) }
            }
            add(insertMessage(plan.assistant, "insert-assistant"))
            // Null-safe compare-and-set, exactly one changed row required.
            // Never publish an empty conversation or an unreachable partial turn.
            add(checkedLeaf(plan))
            // Only this explicit ordinary USER write can append a source.
            // The native consumer invokes the trusted synchronous journal
            // appender with the same writer, before setTransactionSuccessful.
            if (user != null) add(OrdinaryTurnSqlStep("append-ordinary-user",
                OrdinaryTurnSqlKind.APPEND_ORDINARY_USER, null, listOf(id, user.id), expectedRows = null))
        })
    }
}
