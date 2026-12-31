package com.lightchat.app.data.db

import android.database.sqlite.SQLiteException
import com.lightchat.app.data.AttachmentStore

/** IO thread only. A failed unlink or process death leaves work for the next pass.
 * The path is never accepted from an imported document. It must resolve under
 * the app attachment directory and have zero remaining SQLite references.
 */
internal class AttachmentCleanup(
    private val database: LightChatDatabase,
    private val store: AttachmentStore,
) {
    fun drain() {
        try {
            val db = database.writableDatabase
            check(!db.inTransaction())
            var last = -1L
            while (true) {
                val batch = db.rawQuery(
                    "SELECT rowid,local_path FROM pending_file_deletions WHERE rowid>? ORDER BY rowid LIMIT 32",
                    arrayOf(last.toString()),
                ).use { cursor ->
                    buildList { while (cursor.moveToNext()) add(cursor.getLong(0) to cursor.getString(1)) }
                }
                if (batch.isEmpty()) return
                db.beginTransactionNonExclusive()
                try {
                    for ((id, path) in batch) {
                        val queued = db.rawQuery(
                            "SELECT 1 FROM pending_file_deletions WHERE rowid=? AND local_path=?",
                            arrayOf(id.toString(), path),
                        ).use { it.moveToFirst() }
                        if (!queued) continue
                        val inUse = db.rawQuery("SELECT 1 FROM attachments WHERE local_path=? LIMIT 1",
                            arrayOf(path)).use { it.moveToFirst() }
                        // A later removal of the final reference queues the path again.
                        if (inUse || store.deleteIfPresent(path)) {
                            db.delete("pending_file_deletions", "rowid=?", arrayOf(id.toString()))
                        }
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                last = batch.last().first
            }
        } catch (_: SQLiteException) {
            // The chat deletion is already committed. Retry durable entries on startup.
        }
    }
}
