package com.lightchat.app.data.db

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import com.lightchat.app.data.MemoryPage
import com.lightchat.app.data.MemoryPageCursor
import com.lightchat.app.data.MemoryPageFilter
import com.lightchat.app.data.MemoryRepository
import com.lightchat.app.data.MemoryPrivacyController
import com.lightchat.app.data.beginMemoryMutation
import com.lightchat.app.data.db.LightChatSchema.Memories
import com.lightchat.app.data.db.LightChatSchema.MemorySources
import com.lightchat.app.data.db.LightChatSchema.MemoryTombstones
import com.lightchat.app.data.db.LightChatSchema.MemoryVersions
import com.lightchat.app.domain.MemoryPolicy
import com.lightchat.app.domain.MemoryScopeRef
import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.model.MemorySource
import com.lightchat.app.model.MemoryStatus
import com.lightchat.app.model.MemoryVersion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * SQLite-backed memory repository. Every mutating path is transactional and
 * leaves an immutable [MemoryVersion] snapshot. Rows are validated through
 * [MemoryPolicy] before writing; invalid drafts are ignored (null/false).
 */
class SqliteMemoryRepository(
    private val database: LightChatDatabase,
    private val privacy: MemoryPrivacyController? = null,
) : MemoryRepository {
    /** Exclude prepared memory disclosure while storage changes; never hold
     *  the controller lock across DB IO or change the actual storage result. */
    private inline fun <T> mutateMemory(block: () -> T): T {
        val lease = privacy?.beginMemoryMutation()
        return try { block() } finally { lease?.close() }
    }


    override suspend fun all(): List<MemoryItem> = withContext(Dispatchers.IO) {
        val db = database.readableDatabase
        val sources = HashMap<String, MutableList<MemorySource>>()
        db.query(
            MemorySources.TABLE,
            MemorySources.ALL_COLUMNS.toTypedArray(),
            null,
            null,
            null,
            null,
            "${MemorySources.CONVERSATION_ID}, ${MemorySources.MESSAGE_ID}",
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.string(MemorySources.MEMORY_ID)
                sources.getOrPut(id) { ArrayList() } += MemorySource(
                    conversationId = c.string(MemorySources.CONVERSATION_ID),
                    messageId = c.string(MemorySources.MESSAGE_ID).ifEmpty { null },
                )
            }
        }
        val out = ArrayList<MemoryItem>()
        db.query(
            Memories.TABLE,
            Memories.ALL_COLUMNS.toTypedArray(),
            null,
            null,
            null,
            null,
            "${Memories.UPDATED_AT} DESC, ${Memories.ID}",
        ).use { c ->
            while (c.moveToNext()) {
                val item = c.readMemory()
                out += if (sources[item.id]?.isNotEmpty() == true) {
                    item.copy(sources = sources[item.id].orEmpty().toList())
                } else {
                    item
                }
            }
        }
        out
    }

    override suspend fun retrievalCandidates(
        scopes: List<MemoryScopeRef>,
        now: Long,
        terms: Set<String>,
    ): List<MemoryItem> = cancellablePageQuery { signal ->
        val statement = MemoryRetrievalQuery.candidates(scopes, now, terms)
            ?: return@cancellablePageQuery emptyList()
        val db = database.readableDatabase
        signal.throwIfCanceled()
        db.rawQuery(statement.sql, statement.args.toTypedArray(), signal).use { c ->
            buildList {
                while (c.moveToNext()) {
                    signal.throwIfCanceled()
                    // Prompt selection uses no provenance; leave sources empty
                    // rather than reading all MemorySources for every send.
                    // An unknown old/corrupt sensitivity is not NORMAL data.
                    val storedSensitivity = c.string(Memories.SENSITIVITY)
                    if (MemorySensitivity.entries.none { it.name == storedSensitivity }) continue
                    add(c.readMemory())
                }
            }
        }
    }

    override suspend fun toolCandidates(
        conversationId: String, now: Long, terms: Set<String>,
    ): List<MemoryItem> = cancellablePageQuery { signal ->
        val statement = MemoryToolRetrievalQuery.candidates(conversationId, now, terms)
            ?: return@cancellablePageQuery emptyList()
        val db = database.readableDatabase
        signal.throwIfCanceled()
        val rows = db.rawQuery(statement.sql, statement.args.toTypedArray(), signal).use { c ->
            buildList {
                while (c.moveToNext()) {
                    signal.throwIfCanceled()
                    if (c.string(Memories.SENSITIVITY) == MemorySensitivity.NORMAL.name) add(c.readMemory())
                }
            }
        }
        if (rows.isEmpty()) return@cancellablePageQuery emptyList()
        val hashes = rows.associate { it.id to MemoryPolicy.contentHash(it.content) }
        val tombstones = MemoryToolRetrievalQuery.tombstones(hashes.values.toSet())
            ?: return@cancellablePageQuery emptyList()
        signal.throwIfCanceled()
        val hidden = db.rawQuery(tombstones.sql, tombstones.args.toTypedArray(), signal).use { c ->
            buildSet {
                while (c.moveToNext()) {
                    signal.throwIfCanceled()
                    add(c.string(MemoryTombstones.CONTENT_HASH))
                }
            }
        }
        // The caller also rechecks the permission/mutation epoch after this
        // query; concurrent content/delete/restore cannot leak stale rows.
        rows.filter { hashes[it.id] !in hidden }
    }

    override suspend fun page(
        filter: MemoryPageFilter,
        after: MemoryPageCursor?,
        size: Int,
    ): MemoryPage = cancellablePageQuery { signal ->
        val db = database.readableDatabase
        signal.throwIfCanceled()
        val statement = MemoryPageQuery.memories(filter, after, size)
        val scanned = db.rawQuery(statement.sql, statement.args.toTypedArray(), signal).use { c ->
            buildList {
                while (c.moveToNext()) {
                    signal.throwIfCanceled()
                    add(c.readMemory())
                }
            }
        }
        val page = MemoryPage.fromScanned(scanned, size)
        if (page.items.isEmpty()) return@cancellablePageQuery page
        val sourceQuery = MemoryPageQuery.sources(page.items.map { it.id })
        val sources = HashMap<String, MutableList<MemorySource>>()
        db.rawQuery(sourceQuery.sql, sourceQuery.args.toTypedArray(), signal).use { c ->
            while (c.moveToNext()) {
                signal.throwIfCanceled()
                val id = c.string(MemorySources.MEMORY_ID)
                sources.getOrPut(id) { ArrayList() } += MemorySource(
                    conversationId = c.string(MemorySources.CONVERSATION_ID),
                    messageId = c.string(MemorySources.MESSAGE_ID).ifEmpty { null },
                )
            }
        }
        signal.throwIfCanceled()
        page.copy(items = page.items.map { it.copy(sources = sources[it.id].orEmpty().toList()) })
    }

    /** Cancellation reaches SQLite even while an IO worker is blocked in its cursor. */
    private suspend fun <T> cancellablePageQuery(block: (CancellationSignal) -> T): T =
        withContext(Dispatchers.IO) {
            suspendCancellableCoroutine { continuation ->
                val signal = CancellationSignal()
                continuation.invokeOnCancellation { signal.cancel() }
                try {
                    signal.throwIfCanceled()
                    continuation.resume(block(signal))
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                }
            }
        }

    override suspend fun get(id: String): MemoryItem? = withContext(Dispatchers.IO) {
        findItem(database.readableDatabase, id)
    }

    override suspend fun save(draft: MemoryItem, reason: String?): MemoryItem? =
        withContext(Dispatchers.IO) {
            mutateMemory {
                val clean = MemoryPolicy.sanitize(draft) ?: return@withContext null
                val db = database.writableDatabase
                val now = System.currentTimeMillis()
                val id = clean.id.ifBlank { UUID.randomUUID().toString() }
                db.beginTransaction()
                try {
                    val existing = findItem(db, id)
                    // A delayed edit must not recreate a record deleted since the editor opened.
                    if (existing == null && db.rawQuery("SELECT 1 FROM memory_tombstones WHERE memory_id=?",
                            arrayOf(id)).use { it.moveToFirst() }) return@withContext null
                    val createdAt = existing?.createdAt ?: clean.createdAt.takeIf { it > 0L } ?: now
                    val version = (existing?.version ?: 0) + 1
                    val item = clean.copy(
                        id = id,
                        createdAt = createdAt,
                        updatedAt = now,
                        version = version,
                        lastAccessedAt = existing?.lastAccessedAt ?: clean.lastAccessedAt,
                    )
                    val values = item.toValues()
                    if (existing == null) {
                        db.insertOrThrow(Memories.TABLE, null, values)
                    } else {
                        val updated = db.update(Memories.TABLE, values, "${Memories.ID} = ?", arrayOf(id))
                        if (updated != 1) throw IllegalStateException("memory vanished during update")
                    }
                    db.delete(MemorySources.TABLE, "${MemorySources.MEMORY_ID} = ?", arrayOf(id))
                    for (source in item.sources.distinct()) {
                        db.insertOrThrow(
                            MemorySources.TABLE,
                            null,
                            ContentValues().apply {
                                put(MemorySources.MEMORY_ID, id)
                                put(MemorySources.CONVERSATION_ID, source.conversationId)
                                put(MemorySources.MESSAGE_ID, source.messageId.orEmpty())
                            },
                        )
                    }
                    insertVersion(db, item, reason, now)
                    db.setTransactionSuccessful()
                    item.copy(sources = item.sources.distinct())
                } catch (_: Throwable) {
                    null
                } finally {
                    db.endTransaction()
                }
            }
        }

    override suspend fun setStatus(id: String, status: MemoryStatus, reason: String?): Boolean =
        withContext(Dispatchers.IO) {
            mutateMemory {
                if (status == MemoryStatus.DELETED) {
                    return@withContext deleteInternal(id)
                }
                val db = database.writableDatabase
                db.beginTransaction()
                try {
                    val existing = findItem(db, id) ?: return@withContext false
                    val now = System.currentTimeMillis()
                    val item = existing.copy(
                        status = status,
                        updatedAt = now,
                        version = existing.version + 1,
                    )
                    val updated = db.update(
                        Memories.TABLE,
                        ContentValues().apply {
                            put(Memories.STATUS, item.status.name)
                            put(Memories.UPDATED_AT, now)
                            put(Memories.VERSION, item.version)
                        },
                        "${Memories.ID} = ?",
                        arrayOf(id),
                    )
                    insertVersion(db, item, reason, now)
                    db.setTransactionSuccessful()
                    updated == 1
                } catch (_: Throwable) {
                    false
                } finally {
                    db.endTransaction()
                }
            }
        }

    override suspend fun setPinned(id: String, pinned: Boolean): Boolean = withContext(Dispatchers.IO) {
        try {
            val db = database.writableDatabase
            db.update(
                Memories.TABLE,
                ContentValues().apply {
                    put(Memories.PINNED, if (pinned) 1 else 0)
                    put(Memories.UPDATED_AT, System.currentTimeMillis())
                },
                "${Memories.ID} = ?",
                arrayOf(id),
            ) == 1
        } catch (_: Throwable) {
            false
        }
    }

    override suspend fun delete(id: String): Boolean = withContext(Dispatchers.IO) {
        mutateMemory {
            deleteInternal(id)
        }
    }

    private fun deleteInternal(id: String): Boolean {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            val existing = findItem(db, id) ?: return false
            db.delete(MemorySources.TABLE, "${MemorySources.MEMORY_ID} = ?", arrayOf(id))
            db.delete(MemoryVersions.TABLE, "${MemoryVersions.MEMORY_ID} = ?", arrayOf(id))
            db.delete(Memories.TABLE, "${Memories.ID} = ?", arrayOf(id))
            recordDeletion(db, id, existing.content, existing.scope.name, existing.scopeId, System.currentTimeMillis())
            db.setTransactionSuccessful()
            return true
        } catch (_: Throwable) {
            return false
        } finally {
            db.endTransaction()
        }
    }

    override suspend fun rollback(id: String, version: Int): MemoryItem? = withContext(Dispatchers.IO) {
        mutateMemory {
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                val current = findItem(db, id) ?: return@withContext null
                val target = db.query(
                    MemoryVersions.TABLE,
                    MemoryVersions.ALL_COLUMNS.toTypedArray(),
                    "${MemoryVersions.MEMORY_ID} = ? AND ${MemoryVersions.VERSION} = ?",
                    arrayOf(id, version.toString()),
                    null,
                    null,
                    null,
                ).use { c -> if (c.moveToFirst()) c.readVersion() else null } ?: return@withContext null
                val now = System.currentTimeMillis()
                val item = current.copy(
                    content = target.content,
                    category = target.category,
                    status = target.status,
                    updatedAt = now,
                    version = current.version + 1,
                )
                val updated = db.update(
                    Memories.TABLE,
                    ContentValues().apply {
                        put(Memories.CONTENT, item.content)
                        put(Memories.NORMALIZED_CONTENT, MemoryPolicy.normalizeForSearch(item.content))
                        put(Memories.CATEGORY, item.category.name)
                        put(Memories.STATUS, item.status.name)
                        put(Memories.UPDATED_AT, now)
                        put(Memories.VERSION, item.version)
                    },
                    "${Memories.ID} = ?",
                    arrayOf(id),
                )
                insertVersion(db, item, "rollback to v$version", now)
                db.setTransactionSuccessful()
                if (updated == 1) item else null
            } catch (_: Throwable) {
                null
            } finally {
                db.endTransaction()
            }
        }
    }

    override suspend fun versions(id: String): List<MemoryVersion> = withContext(Dispatchers.IO) {
        database.readableDatabase.query(
            MemoryVersions.TABLE,
            MemoryVersions.ALL_COLUMNS.toTypedArray(),
            "${MemoryVersions.MEMORY_ID} = ?",
            arrayOf(id),
            null,
            null,
            "${MemoryVersions.VERSION} DESC",
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(c.readVersion())
            }
        }
    }

    override suspend fun isTombstoned(content: String): Boolean = withContext(Dispatchers.IO) {
        val hash = MemoryPolicy.contentHash(content)
        database.readableDatabase.query(
            MemoryTombstones.TABLE,
            arrayOf(MemoryTombstones.MEMORY_ID),
            "${MemoryTombstones.CONTENT_HASH} = ?",
            arrayOf(hash),
            null,
            null,
            null,
            "1",
        ).use { it.moveToFirst() }
    }

    override suspend fun recordAccess(ids: Collection<String>, now: Long) {
        if (ids.isEmpty()) return
        withContext(Dispatchers.IO) {
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                for (id in ids.distinct()) {
                    db.update(
                        Memories.TABLE,
                        ContentValues().apply { put(Memories.LAST_ACCESSED_AT, now) },
                        "${Memories.ID} = ?",
                        arrayOf(id),
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    override suspend fun onConversationDeleted(conversationId: String) = withContext(Dispatchers.IO) {
        mutateMemory {
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                removeConversationMemories(db, conversationId)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    override suspend fun deleteAll() = withContext(Dispatchers.IO) {
        mutateMemory {
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                // A user clearing memories must not have then-pending
                // model suggestions resurrect any formerly erased content.
                db.execSQL(MemoryProposalSql.reset().sql)
                recordDeletions(db, null, null)
                db.delete(MemorySources.TABLE, null, null)
                db.delete(MemoryVersions.TABLE, null, null)
                db.delete(Memories.TABLE, null, null)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    private fun findItem(db: SQLiteDatabase, id: String): MemoryItem? {
        val item = db.query(
            Memories.TABLE,
            Memories.ALL_COLUMNS.toTypedArray(),
            "${Memories.ID} = ?",
            arrayOf(id),
            null,
            null,
            null,
            "1",
        ).use { c -> if (c.moveToFirst()) c.readMemory() else null } ?: return null
        val sources = db.query(
            MemorySources.TABLE,
            MemorySources.ALL_COLUMNS.toTypedArray(),
            "${MemorySources.MEMORY_ID} = ?",
            arrayOf(id),
            null,
            null,
            "${MemorySources.CONVERSATION_ID}, ${MemorySources.MESSAGE_ID}",
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        MemorySource(
                            conversationId = c.string(MemorySources.CONVERSATION_ID),
                            messageId = c.string(MemorySources.MESSAGE_ID).ifEmpty { null },
                        ),
                    )
                }
            }
        }
        return item.copy(sources = sources)
    }

    private fun insertVersion(db: SQLiteDatabase, item: MemoryItem, reason: String?, now: Long) {
        db.insertOrThrow(
            MemoryVersions.TABLE,
            null,
            ContentValues().apply {
                put(MemoryVersions.MEMORY_ID, item.id)
                put(MemoryVersions.VERSION, item.version)
                put(MemoryVersions.CONTENT, item.content)
                put(MemoryVersions.CATEGORY, item.category.name)
                put(MemoryVersions.STATUS, item.status.name)
                put(MemoryVersions.CHANGED_AT, now)
                put(MemoryVersions.REASON, reason)
            },
        )
    }

    private fun MemoryItem.toValues(): ContentValues = ContentValues().apply {
        put(Memories.ID, id)
        put(Memories.SCOPE_TYPE, scope.name)
        put(Memories.SCOPE_ID, scopeId)
        put(Memories.CATEGORY, category.name)
        put(Memories.CONTENT, content)
        put(Memories.NORMALIZED_CONTENT, MemoryPolicy.normalizeForSearch(content))
        put(Memories.CONFIDENCE, confidence)
        put(Memories.IMPORTANCE, importance)
        put(Memories.SENSITIVITY, sensitivity.name)
        put(Memories.CREATED_AT, createdAt)
        put(Memories.UPDATED_AT, updatedAt)
        if (lastAccessedAt == null) putNull(Memories.LAST_ACCESSED_AT) else put(Memories.LAST_ACCESSED_AT, lastAccessedAt)
        if (validUntil == null) putNull(Memories.VALID_UNTIL) else put(Memories.VALID_UNTIL, validUntil)
        put(Memories.VERSION, version)
        put(Memories.STATUS, status.name)
        put(Memories.EMBEDDING_REFERENCE, embeddingReference)
        put(Memories.PINNED, if (pinned) 1 else 0)
    }

    private fun Cursor.string(column: String): String = getString(getColumnIndexOrThrow(column))

    private fun Cursor.longValue(column: String): Long = getLong(getColumnIndexOrThrow(column))

    private fun Cursor.intValue(column: String): Int = getInt(getColumnIndexOrThrow(column))

    private fun Cursor.nullableLong(column: String): Long? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getLong(index)
    }

    private fun Cursor.nullableString(column: String): String? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getString(index)
    }

    private fun Cursor.readMemory(): MemoryItem = MemoryItem(
        id = string(Memories.ID),
        scope = enumOr(MemoryScope.GLOBAL, string(Memories.SCOPE_TYPE)),
        scopeId = string(Memories.SCOPE_ID),
        category = enumOr(MemoryCategory.FACT, string(Memories.CATEGORY)),
        content = string(Memories.CONTENT),
        confidence = getDouble(getColumnIndexOrThrow(Memories.CONFIDENCE)),
        importance = intValue(Memories.IMPORTANCE),
        sensitivity = enumOr(MemorySensitivity.NORMAL, string(Memories.SENSITIVITY)),
        createdAt = longValue(Memories.CREATED_AT),
        updatedAt = longValue(Memories.UPDATED_AT),
        lastAccessedAt = nullableLong(Memories.LAST_ACCESSED_AT),
        validUntil = nullableLong(Memories.VALID_UNTIL),
        version = intValue(Memories.VERSION),
        status = enumOr(MemoryStatus.ACTIVE, string(Memories.STATUS)),
        embeddingReference = nullableString(Memories.EMBEDDING_REFERENCE),
        pinned = intValue(Memories.PINNED) != 0,
    )

    private fun Cursor.readVersion(): MemoryVersion = MemoryVersion(
        memoryId = string(MemoryVersions.MEMORY_ID),
        version = intValue(MemoryVersions.VERSION),
        content = string(MemoryVersions.CONTENT),
        category = enumOr(MemoryCategory.FACT, string(MemoryVersions.CATEGORY)),
        status = enumOr(MemoryStatus.ACTIVE, string(MemoryVersions.STATUS)),
        changedAt = longValue(MemoryVersions.CHANGED_AT),
        reason = nullableString(MemoryVersions.REASON),
    )

    private inline fun <reified T : Enum<T>> enumOr(fallback: T, name: String): T =
        enumValues<T>().firstOrNull { it.name == name } ?: fallback
}

/** Must be called inside the same transaction as conversation removal. */
internal fun removeConversationMemories(db: SQLiteDatabase, conversationId: String) {
    check(db.inTransaction())
    val args = arrayOf(MemoryScope.CONVERSATION.name, conversationId)
    val scope = "scope_type=? AND scope_id=?"
    recordDeletions(db, scope, args)
    // Foreign keys remove versions and sources for these memories. Other
    // scopes retain their content and lose only the link to this conversation.
    db.delete(Memories.TABLE, scope, args)
    db.delete(MemorySources.TABLE, "conversation_id=?", arrayOf(conversationId))
}

private fun recordDeletions(db: SQLiteDatabase, where: String?, args: Array<String>?) {
    val now = System.currentTimeMillis()
    val columns = arrayOf(Memories.ID, Memories.CONTENT, Memories.SCOPE_TYPE, Memories.SCOPE_ID)
    db.query(Memories.TABLE, columns, where, args, null, null, null).use { c ->
        while (c.moveToNext()) {
            recordDeletion(db, c.getString(0), c.getString(1), c.getString(2), c.getString(3), now)
        }
    }
}

private fun recordDeletion(db: SQLiteDatabase, id: String, content: String, scope: String, scopeId: String, now: Long) {
    check(db.inTransaction())
    db.execSQL("INSERT OR REPLACE INTO memory_tombstones(memory_id,content_hash,deleted_at) VALUES(?,?,?)",
        arrayOf<Any>(id, MemoryPolicy.contentHash(content), now))
    db.execSQL("INSERT OR REPLACE INTO memory_deletion_scopes(memory_id,scope_type,scope_id) VALUES(?,?,?)",
        arrayOf(id, scope, scopeId))
}
