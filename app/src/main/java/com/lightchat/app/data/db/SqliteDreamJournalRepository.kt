package com.lightchat.app.data.db

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteStatement
import com.lightchat.app.domain.DreamAdmissionOrigin
import com.lightchat.app.domain.DreamBranchState
import com.lightchat.app.domain.DreamJournalConsent

/**
 * Synchronous, local SQLite operations for the caller's EXISTING writer
 * transaction. Never start an independent transaction or dispatch a model
 * request here. Scope consent is intentionally internal: no UI/worker can
 * enable it until the explicit user configuration and durable budget pipeline
 * are implemented. Generic inserts, TEMP, assistant updates and import paths
 * must never invoke the ordinary-user append function.
 */
internal object SqliteDreamJournalRepository {
    private data class Meta(val consent: DreamJournalConsent, val revision: Long)

    /**
     * Trusted ordinary-user commit hook. Invoke only after the actual durable
     * USER row and owned attachment rows have been inserted in the same
     * ordinary transaction and leaf CAS succeeded, before marking successful.
     * Known policy exclusions are ordinary no-ops. An unexpected write/CAS
     * failure throws and rolls back the entire caller transaction, rather than
     * silently losing the eligible source or reporting a false draft receipt.
     */
    fun appendOrdinaryUserCommit(db: SQLiteDatabase, conversationId: String, messageId: String) {
        requireWriter(db)
        val meta = readMeta(db) ?: return
        if (!meta.consent.enabled) return // default path does not read the row body
        val read = DreamJournalNativeSql.ordinarySource(
            conversationId, messageId, meta.consent.generation, meta.revision,
        ) ?: return
        val source = query(db, read).use { rows ->
            if (rows.moveToFirst()) rows.readMessageRecord() else null
        } ?: return
        val plan = DreamJournalSql.append(
            meta.consent, meta.revision, DreamAdmissionOrigin.DURABLE_COMMIT,
            meta.consent.generation, source, allowed = true,
            // Admission is a durable receipt, not a proof for eventual send.
            branch = DreamBranchState.UNRESOLVED,
        ) ?: return
        val inserted = executeInsert(db, plan.insert)
        if (!inserted) {
            val duplicate = DreamJournalNativeSql.duplicate(plan.key)
            if (duplicate != null && query(db, duplicate).use { it.moveToFirst() }) return
            storageConflict()
        }
        if (executeChange(db, plan.advance) != 1) storageConflict()
    }

    /**
     * Entry for a future explicit user-consent action, not an app setting
     * inferred from a model or restored backup. No current caller enables it.
     * The caller owns actual transaction success/rollback and generation read.
     */
    fun changeGlobalConsentInTransaction(
        db: SQLiteDatabase, expectedGeneration: Long, expectedRevision: Long,
        enabled: Boolean, historicalBackfillAllowed: Boolean,
    ): Boolean {
        requireWriter(db)
        val change = DreamJournalSql.globalConsent(
            expectedGeneration, expectedRevision, enabled, historicalBackfillAllowed,
        ) ?: return false
        if (executeChange(db, change.advance) != 1) return false
        change.after.forEach { executeChange(db, it) }
        return true
    }

    fun changeScopeConsentInTransaction(
        db: SQLiteDatabase, expectedGeneration: Long, expectedRevision: Long,
        conversationId: String, allowNew: Boolean, allowHistory: Boolean,
    ): Boolean {
        requireWriter(db)
        val change = DreamJournalSql.scopeConsent(
            expectedGeneration, expectedRevision, conversationId, allowNew, allowHistory,
        ) ?: return false
        if (executeChange(db, change.advance) != 1) return false
        if (allowNew || allowHistory) {
            check(change.after.size == 2)
            val updated = executeChange(db, change.after[0])
            val inserted = if (executeInsert(db, change.after[1])) 1 else 0
            if (updated + inserted != 1) storageConflict()
        } else {
            check(change.after.size == 1)
            if (executeChange(db, change.after.single()) !in 0..1) storageConflict()
        }
        return true
    }

    /**
     * Called immediately before the actual OVERWRITE replacement in the same
     * existing BackupManager transaction; MERGE must not call this.
     * No API key or portable backup setting can restore dream permission.
     */
    fun resetForOverwriteInTransaction(db: SQLiteDatabase) {
        requireWriter(db)
        val meta = readMeta(db) ?: storageConflict()
        val change = DreamJournalNativeSql.overwriteReset(meta.consent.generation, meta.revision)
            ?: storageConflict()
        if (executeChange(db, change.advance) != 1) storageConflict()
        change.after.forEach { executeChange(db, it) }
    }

    private fun readMeta(db: SQLiteDatabase): Meta? = query(db, DreamJournalNativeSql.readMeta()).use { rows ->
        if (!rows.moveToFirst() || (0..4).any { rows.getType(it) != Cursor.FIELD_TYPE_INTEGER }) {
            return@use null
        }
        val enabled = rows.getLong(0)
        val generation = rows.getLong(1)
        val history = rows.getLong(2)
        val revision = rows.getLong(3)
        val cursor = rows.getLong(4)
        if (enabled !in 0L..1L || history !in 0L..1L || enabled == 0L && history != 0L ||
            generation < 0 || revision < 0 || cursor < 0
        ) return@use null
        Meta(DreamJournalConsent(enabled == 1L, generation, history == 1L), revision)
    }

    private fun requireWriter(db: SQLiteDatabase) {
        check(db.inTransaction()) { "Dream journal requires its caller's write transaction." }
    }

    private fun query(db: SQLiteDatabase, statement: DreamSqlStatement): Cursor =
        db.rawQuery(statement.sql, statement.args.map { requireNotNull(it).toString() }.toTypedArray())

    private inline fun <T> boundWrite(
        db: SQLiteDatabase, statement: DreamSqlStatement, execute: SQLiteStatement.() -> T,
    ): T = db.compileStatement(statement.sql).use { prepared ->
        for ((index, value) in statement.args.withIndex()) {
            val position = index + 1
            when (value) {
                null -> prepared.bindNull(position)
                is Long -> prepared.bindLong(position, value)
                is String -> prepared.bindString(position, value)
                else -> error("Invalid local journal SQL parameter.")
            }
        }
        execute(prepared)
    }

    private fun executeChange(db: SQLiteDatabase, statement: DreamSqlStatement): Int =
        boundWrite(db, statement) { executeUpdateDelete() }

    // executeInsert reports -1 if the INSERT ... SELECT inserted no row.
    // Both event and scope INSERTs select at most one actual owner row.
    private fun executeInsert(db: SQLiteDatabase, statement: DreamSqlStatement): Boolean =
        boundWrite(db, statement) { executeInsert() != -1L }

    private fun storageConflict(): Nothing = error("Dream journal storage changed during a transaction.")
}
