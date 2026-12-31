package com.lightchat.app.data.db

import android.database.sqlite.SQLiteDatabase
import com.lightchat.app.data.AttachmentRepository
import com.lightchat.app.data.db.LightChatSchema.Attachments
import com.lightchat.app.model.Attachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** SQLite-backed [AttachmentRepository]. All methods run on [Dispatchers.IO]. */
class SqliteAttachmentRepository(
    private val database: LightChatDatabase,
) : AttachmentRepository {

    override suspend fun saveAttachments(attachments: List<Attachment>) {
        if (attachments.isEmpty()) return
        withContext(Dispatchers.IO) {
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                for (attachment in attachments) {
                    db.insertOrThrow(
                        Attachments.TABLE,
                        null,
                        RecordMapping.toAttachmentRecord(attachment).toContentValues(),
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    override suspend fun attachmentsForConversation(conversationId: String): List<Attachment> =
        withContext(Dispatchers.IO) {
            query(
                db = database.readableDatabase,
                selection = "${Attachments.CONVERSATION_ID} = ?",
                args = arrayOf(conversationId),
            )
        }

    override suspend fun attachmentsForMessages(messageIds: Collection<String>): List<Attachment> =
        withContext(Dispatchers.IO) {
            val ids = messageIds.distinct()
            if (ids.isEmpty()) return@withContext emptyList()
            val db = database.readableDatabase
            // Stay below SQLite's bound-argument limit for long conversations.
            ids.chunked(500).flatMap { chunk ->
                val placeholders = chunk.joinToString(",") { "?" }
                query(
                    db = db,
                    selection = "${Attachments.MESSAGE_ID} IN ($placeholders)",
                    args = chunk.toTypedArray(),
                )
            }.sortedWith(compareBy({ it.createdAt }, { it.id }))
        }

    override suspend fun deleteAttachment(id: String): Unit = withContext(Dispatchers.IO) {
        database.writableDatabase.delete(
            Attachments.TABLE,
            "${Attachments.ID} = ?",
            arrayOf(id),
        )
    }

    override suspend fun deleteAttachmentsForConversation(conversationId: String): Unit =
        withContext(Dispatchers.IO) {
            database.writableDatabase.delete(
                Attachments.TABLE,
                "${Attachments.CONVERSATION_ID} = ?",
                arrayOf(conversationId),
            )
        }

    private fun query(
        db: SQLiteDatabase,
        selection: String,
        args: Array<String>,
    ): List<Attachment> = db.query(
        Attachments.TABLE,
        null,
        selection,
        args,
        null,
        null,
        "${Attachments.CREATED_AT} ASC, ${Attachments.ID} ASC",
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add(RecordMapping.toAttachment(cursor.readAttachmentRecord()))
            }
        }
    }
}
