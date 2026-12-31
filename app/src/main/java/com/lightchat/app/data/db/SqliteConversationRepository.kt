package com.lightchat.app.data.db

import android.content.ContentValues
import com.lightchat.app.data.MemoryPrivacyController
import com.lightchat.app.data.beginMemoryMutation
import com.lightchat.app.data.AttachmentStore
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteStatement
import com.lightchat.app.data.ConversationRepository
import com.lightchat.app.data.OrdinaryTurnCommitFailure
import com.lightchat.app.data.OrdinaryTurnCommitResult
import com.lightchat.app.data.OrdinaryTurnPlan
import com.lightchat.app.data.OrdinaryTurnRepository
import com.lightchat.app.data.UnsettledOrdinaryRow
import com.lightchat.app.data.db.LightChatSchema.Attachments
import com.lightchat.app.data.db.LightChatSchema.Conversations
import com.lightchat.app.data.db.LightChatSchema.MessageNodes
import com.lightchat.app.model.Attachment
import com.lightchat.app.model.Conversation
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * SQLite-backed [ConversationRepository].
 *
 * - Conversations are listed by newest `updated_at` first; writing a message or
 *   changing the active leaf/title/model bumps the conversation `updated_at`.
 * - Message rows are immutable by id: [insertMessage] inserts, [updateMessage]
 *   only updates an existing row (never silently inserts).
 * - `active_leaf_id` and `parent_id` are plain TEXT with no foreign key, so
 *   branch switching and regeneration never trip constraints.
 * - All methods run on [Dispatchers.IO].
 * - Attachments are inserted in the same transaction as their message and
 *   deleted explicitly alongside the conversation's message rows.
 */
class SqliteConversationRepository(
    private val database: LightChatDatabase,
    private val privacy: MemoryPrivacyController? = null,
    store: AttachmentStore? = null,
) : OrdinaryTurnRepository {

    private val cleanup = store?.let { AttachmentCleanup(database, it) }

    override suspend fun listConversations(): List<Conversation> = withContext(Dispatchers.IO) {
        database.readableDatabase.query(
            Conversations.TABLE,
            null,
            null,
            null,
            null,
            null,
            "${Conversations.UPDATED_AT} DESC, ${Conversations.CREATED_AT} DESC, ${Conversations.ID} DESC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(RecordMapping.toConversation(cursor.readConversationRecord()))
                }
            }
        }
    }

    override suspend fun getConversation(id: String): Conversation? = withContext(Dispatchers.IO) {
        findConversation(database.readableDatabase, id)?.let { RecordMapping.toConversation(it) }
    }

    override suspend fun createConversation(
        title: String,
        profileId: String?,
        modelId: String?,
    ): Conversation = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val conversation = Conversation(
            id = UUID.randomUUID().toString(),
            title = title,
            createdAt = now,
            updatedAt = now,
            activeLeafId = null,
            profileId = Normalization.optionalId(profileId),
            modelId = Normalization.optionalId(modelId),
        )
        database.writableDatabase.insertOrThrow(
            Conversations.TABLE,
            null,
            RecordMapping.toConversationRecord(conversation).toContentValues(),
        )
        conversation
    }

    override suspend fun deleteConversation(id: String): Unit = withContext(Dispatchers.IO) {
        val db = database.writableDatabase
        val lease = privacy?.beginMemoryMutation()
        try {
            db.beginTransaction()
            try {
                removeConversationMemories(db, id)
                // Cascades also enqueue attachment paths for post-commit cleanup.
                db.delete(Conversations.TABLE, "id=?", arrayOf(id))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } finally {
            lease?.close()
        }
        cleanup?.drain()
    }

    override suspend fun renameConversation(id: String, title: String): Unit = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            put(Conversations.TITLE, title)
            put(Conversations.UPDATED_AT, System.currentTimeMillis())
        }
        database.writableDatabase.update(
            Conversations.TABLE,
            values,
            "${Conversations.ID} = ?",
            arrayOf(id),
        )
    }

    override suspend fun updateConversationModel(
        id: String,
        profileId: String?,
        modelId: String?,
    ): Unit = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            putNullable(Conversations.PROFILE_ID, Normalization.optionalId(profileId))
            putNullable(Conversations.MODEL_ID, Normalization.optionalId(modelId))
            put(Conversations.UPDATED_AT, System.currentTimeMillis())
        }
        database.writableDatabase.update(
            Conversations.TABLE,
            values,
            "${Conversations.ID} = ?",
            arrayOf(id),
        )
    }

    override suspend fun setActiveLeaf(conversationId: String, messageId: String?): Unit =
        withContext(Dispatchers.IO) {
            val values = ContentValues().apply {
                putNullable(Conversations.ACTIVE_LEAF_ID, Normalization.optionalId(messageId))
                put(Conversations.UPDATED_AT, System.currentTimeMillis())
            }
            database.writableDatabase.update(
                Conversations.TABLE,
                values,
                "${Conversations.ID} = ?",
                arrayOf(conversationId),
            )
        }

    override suspend fun messages(conversationId: String): List<MessageNode> =
        withContext(Dispatchers.IO) {
            database.readableDatabase.query(
                MessageNodes.TABLE,
                null,
                "${MessageNodes.CONVERSATION_ID} = ?",
                arrayOf(conversationId),
                null,
                null,
                "${MessageNodes.CREATED_AT} ASC, ${MessageNodes.ID} ASC",
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add(RecordMapping.toMessageNode(cursor.readMessageRecord()))
                    }
                }
            }
        }

    override suspend fun message(id: String): MessageNode? = withContext(Dispatchers.IO) {
        database.readableDatabase.query(
            MessageNodes.TABLE,
            null,
            "${MessageNodes.ID} = ?",
            arrayOf(id),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (cursor.moveToFirst()) RecordMapping.toMessageNode(cursor.readMessageRecord()) else null
        }
    }

    override suspend fun insertMessage(message: MessageNode) {
        insertMessageWithAttachments(message, emptyList())
    }

    override suspend fun insertMessageWithAttachments(
        message: MessageNode,
        attachments: List<Attachment>,
    ) = withContext(Dispatchers.IO) {
        for (attachment in attachments) {
            require(attachment.messageId == message.id) {
                "Attachment ${attachment.id} belongs to message ${attachment.messageId}, not ${message.id}"
            }
            require(attachment.conversationId == message.conversationId) {
                "Attachment ${attachment.id} belongs to conversation ${attachment.conversationId}, " +
                    "not ${message.conversationId}"
            }
        }
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            db.insertOrThrow(
                MessageNodes.TABLE,
                null,
                RecordMapping.toMessageRecord(message).toContentValues(),
            )
            for (attachment in attachments) {
                db.insertOrThrow(
                    Attachments.TABLE,
                    null,
                    RecordMapping.toAttachmentRecord(attachment).toContentValues(),
                )
            }
            val now = System.currentTimeMillis()
            bumpConversationUpdatedAt(
                db = db,
                conversationId = message.conversationId,
                timestamp = ConversationTimestamps.afterMessageWrite(now, message.updatedAt),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override suspend fun updateMessage(message: MessageNode) = withContext(Dispatchers.IO) {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            val values = RecordMapping.toMessageRecord(message).toContentValues().apply {
                // Identity columns are immutable; everything else is updated in place.
                remove(MessageNodes.ID)
                remove(MessageNodes.CONVERSATION_ID)
            }
            val updated = db.update(
                MessageNodes.TABLE,
                values,
                "${MessageNodes.ID} = ?",
                arrayOf(message.id),
            )
            if (updated > 0) {
                // Use the stored owner so a mismatched caller value cannot bump the
                // wrong conversation; fall back to the supplied id if it vanished.
                val ownerId = findMessageConversationId(db, message.id) ?: message.conversationId
                val now = System.currentTimeMillis()
                bumpConversationUpdatedAt(
                    db = db,
                    conversationId = ownerId,
                    timestamp = ConversationTimestamps.afterMessageWrite(now, message.updatedAt),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Consume the same checked statement batch that is exercised against the
     * real schema by the host SQLite fault fixtures. The ordinary and journal
     * writes here deliberately use exactly one existing SQLite writer.
     */
    override suspend fun commitOrdinaryTurn(plan: OrdinaryTurnPlan): OrdinaryTurnCommitResult =
        withContext(Dispatchers.IO) {
            val batch = try {
                OrdinaryTurnSql.batches(plan).single()
            } catch (_: IllegalArgumentException) {
                return@withContext OrdinaryTurnCommitResult.Rejected(OrdinaryTurnCommitFailure.INVALID_PLAN)
            }
            val db = try {
                database.writableDatabase
            } catch (_: Exception) {
                return@withContext OrdinaryTurnCommitResult.Indeterminate
            }
            if (db.inTransaction()) return@withContext OrdinaryTurnCommitResult.Indeterminate

            var insideReadback: OrdinaryTurnReadback? = null
            var markedSuccessful = false
            var endConfirmed = false
            var failure = OrdinaryTurnCommitFailure.SAVE_FAILED
            try {
                db.beginTransaction()
                try {
                    for (step in batch) executeOrdinaryStep(db, step)
                    insideReadback = OrdinaryTurnReceiptPolicy.inspect(plan, readTurnRows(db, plan))
                    if (insideReadback !is OrdinaryTurnReadback.Exact) throw OrdinaryStorageConflict()
                    db.setTransactionSuccessful()
                    markedSuccessful = true
                } finally {
                    db.endTransaction()
                    endConfirmed = true
                }
            } catch (_: OrdinaryStorageConflict) {
                failure = OrdinaryTurnCommitFailure.CONFLICT
            } catch (_: Exception) {
                // A failed endTransaction does not prove rollback. Never echo
                // SQL arguments, message bodies, or paths from an exception.
            }
            OrdinaryTurnReceiptPolicy.confirmedCommit(insideReadback, markedSuccessful, endConfirmed)
                ?: OrdinaryTurnReceiptPolicy.afterFailure(plan, readSettledTurn(db, plan), failure)
        }

    override suspend fun resolveOrdinaryTurn(plan: OrdinaryTurnPlan): OrdinaryTurnCommitResult =
        withContext(Dispatchers.IO) {
            val db = try {
                database.writableDatabase
            } catch (_: Exception) {
                return@withContext OrdinaryTurnCommitResult.Indeterminate
            }
            OrdinaryTurnReceiptPolicy.afterFailure(
                plan, readSettledTurn(db, plan), OrdinaryTurnCommitFailure.SAVE_FAILED,
            )
        }

    private class OrdinaryStorageConflict : IllegalStateException("Ordinary turn storage changed.")

    private fun executeOrdinaryStep(db: SQLiteDatabase, step: OrdinaryTurnSqlStep) {
        if (step.kind == OrdinaryTurnSqlKind.APPEND_ORDINARY_USER) {
            check(db.inTransaction() && step.args.size == 2 && step.sql == null)
            SqliteDreamJournalRepository.appendOrdinaryUserCommit(
                db, step.args[0] as String, step.args[1] as String,
            )
            return
        }
        db.compileStatement(requireNotNull(step.sql)).use { prepared ->
            bindOrdinaryArguments(prepared, step.args)
            val changed = when (step.kind) {
                OrdinaryTurnSqlKind.INSERT -> if (prepared.executeInsert() != -1L) 1L else 0L
                OrdinaryTurnSqlKind.UPDATE -> prepared.executeUpdateDelete().toLong()
                OrdinaryTurnSqlKind.CHECK -> prepared.simpleQueryForLong()
                OrdinaryTurnSqlKind.APPEND_ORDINARY_USER -> error("Invalid SQL step.")
            }
            if (changed != requireNotNull(step.expectedRows).toLong()) throw OrdinaryStorageConflict()
        }
    }

    private fun bindOrdinaryArguments(statement: SQLiteStatement, args: List<Any?>) {
        args.forEachIndexed { index, value ->
            val position = index + 1
            when (value) {
                null -> statement.bindNull(position)
                is Long -> statement.bindLong(position, value)
                is Int -> statement.bindLong(position, value.toLong())
                is String -> statement.bindString(position, value)
                else -> error("Invalid ordinary SQL parameter.")
            }
        }
    }

    private fun readTurnRows(db: SQLiteDatabase, plan: OrdinaryTurnPlan): OrdinaryTurnStoredRows {
        val user = plan.newUser?.let { findRawMessage(db, it.id) }
        val assistant = findRawMessage(db, plan.assistant.id)
        val related = LinkedHashMap<String, AttachmentRecord>()
        val messageIds = listOfNotNull(plan.newUser?.id, plan.assistant.id)
        for (messageId in messageIds) {
            db.query(Attachments.TABLE, null, "${Attachments.MESSAGE_ID} = ?", arrayOf(messageId),
                null, null, null).use { cursor ->
                while (cursor.moveToNext()) cursor.readAttachmentRecord().let { related[it.id] = it }
            }
        }
        // Include any candidate attachment ID now owned by a different row:
        // this is not a clean rollback and the file must not be removed.
        for (attachment in plan.attachments) {
            if (attachment.id in related) continue
            db.query(Attachments.TABLE, null, "${Attachments.ID} = ?", arrayOf(attachment.id),
                null, null, null, "1").use { cursor ->
                if (cursor.moveToFirst()) cursor.readAttachmentRecord().let { related[it.id] = it }
            }
        }
        return OrdinaryTurnStoredRows(findConversation(db, plan.conversation.id), user, assistant, related.values.toList())
    }

    private fun findRawMessage(db: SQLiteDatabase, id: String): MessageRecord? =
        db.query(MessageNodes.TABLE, null, "${MessageNodes.ID} = ?", arrayOf(id),
            null, null, null, "1").use { cursor ->
            if (cursor.moveToFirst()) cursor.readMessageRecord() else null
        }

    /** Read a consistent settled state, not uncommitted rows from a failed writer. */
    private fun readSettledTurn(db: SQLiteDatabase, plan: OrdinaryTurnPlan): OrdinaryTurnStoredRows? {
        if (db.inTransaction()) return null
        return try {
            db.beginTransactionNonExclusive()
            try {
                val rows = readTurnRows(db, plan)
                db.setTransactionSuccessful()
                rows
            } finally {
                db.endTransaction()
            }
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun finishOrdinaryTurn(message: MessageNode, onlyPending: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val parent = message.parentId ?: return@withContext false
            if (message.role != Role.ASSISTANT || message.status in listOf(MessageStatus.PENDING, MessageStatus.STREAMING)) {
                return@withContext false
            }
            val db = database.writableDatabase
            val values = RecordMapping.toMessageRecord(message).toContentValues().apply {
                // An old completion can update only its own result, never
                // ownership, parent, selected model or attachment identity.
                listOf(MessageNodes.ID, MessageNodes.CONVERSATION_ID, MessageNodes.PARENT_ID,
                    MessageNodes.ROLE, MessageNodes.CREATED_AT, MessageNodes.MODEL_ID,
                    MessageNodes.PROFILE_ID, MessageNodes.ATTACHMENT_IDS).forEach { remove(it) }
            }
            val statuses = if (onlyPending) listOf(MessageStatus.PENDING.name)
                else listOf(MessageStatus.PENDING.name, MessageStatus.STREAMING.name)
            val placeholders = statuses.joinToString(",") { "?" }
            val args = (listOf(message.id, message.conversationId, parent, Role.ASSISTANT.name) + statuses).toTypedArray()
            db.beginTransaction()
            try {
                val updated = db.update(MessageNodes.TABLE, values,
                    "${MessageNodes.ID} = ? AND ${MessageNodes.CONVERSATION_ID} = ? " +
                        "AND ${MessageNodes.PARENT_ID} = ? AND ${MessageNodes.ROLE} = ? " +
                        "AND ${MessageNodes.STATUS} IN ($placeholders)", args)
                if (updated != 1) return@withContext false
                val owner = findConversation(db, message.conversationId) ?: throw OrdinaryStorageConflict()
                bumpConversationUpdatedAt(db, owner.id, maxOf(owner.updatedAt,
                    ConversationTimestamps.afterMessageWrite(System.currentTimeMillis(), message.updatedAt)))
                // The real leaf was atomically saved with the turn. Do not
                // force a now-different branch to display this old run.
                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
        }

    override suspend fun hasAttachmentReference(localPath: String): Boolean = withContext(Dispatchers.IO) {
        database.readableDatabase.query(Attachments.TABLE, arrayOf(Attachments.ID),
            "${Attachments.LOCAL_PATH} = ?", arrayOf(localPath), null, null, null, "1").use { it.moveToFirst() }
    }

    /**
     * Exact old ordinary owner recovery after its real local writer ended.
     * A zero-row update means the old record is absent, no longer live, or
     * ownership does not match; none of those can authorize an insertion or
     * a destructive replacement. The single SQLite statement preserves all
     * previously committed answer/reasoning/usage and active branch.
     */
    internal suspend fun recoverUnsettledOrdinary(
        row: UnsettledOrdinaryRow, recoveryDetail: String,
    ): Boolean = withContext(Dispatchers.IO) {
        database.writableDatabase.compileStatement(OrdinaryRecoverySql.UPDATE).use { stmt ->
            stmt.bindLong(1, System.currentTimeMillis())
            stmt.bindString(2, recoveryDetail)
            stmt.bindString(3, row.messageId)
            stmt.bindString(4, row.conversationId)
            stmt.bindString(5, row.parentId)
            stmt.executeUpdateDelete() in 0..1
        }
    }

    override suspend fun markStaleStreamingAsInterrupted(now: Long): Int =
        withContext(Dispatchers.IO) {
            val values = ContentValues().apply {
                put(MessageNodes.STATUS, MessageStatus.INTERRUPTED.name)
                put(MessageNodes.UPDATED_AT, now)
            }
            // Only PENDING/STREAMING rows change; completed/cancelled/failed rows
            // and conversation timestamps are left untouched.
            database.writableDatabase.update(
                MessageNodes.TABLE,
                values,
                "${MessageNodes.STATUS} IN (?, ?)",
                arrayOf(MessageStatus.PENDING.name, MessageStatus.STREAMING.name),
            )
        }

    private fun findConversation(db: SQLiteDatabase, id: String): ConversationRecord? =
        db.query(
            Conversations.TABLE,
            null,
            "${Conversations.ID} = ?",
            arrayOf(id),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.readConversationRecord() else null
        }

    private fun findMessageConversationId(db: SQLiteDatabase, messageId: String): String? =
        db.query(
            MessageNodes.TABLE,
            arrayOf(MessageNodes.CONVERSATION_ID),
            "${MessageNodes.ID} = ?",
            arrayOf(messageId),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }

    private fun bumpConversationUpdatedAt(
        db: SQLiteDatabase,
        conversationId: String,
        timestamp: Long,
    ) {
        val values = ContentValues().apply { put(Conversations.UPDATED_AT, timestamp) }
        db.update(Conversations.TABLE, values, "${Conversations.ID} = ?", arrayOf(conversationId))
    }
}
