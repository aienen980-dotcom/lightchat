package com.lightchat.app.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Single SQLite entry point for LightChat (schema v8, see [LightChatSchema]).
 *
 * Foreign keys are enabled so deleting a conversation removes its message nodes
 * and attachments, and deleting a profile removes its models. WAL is enabled so
 * the UI can read history while a streaming response is being checkpointed.
 * Both repositories share one instance (see AppContainer).
 *
 * Upgrades are always in place and never destructive: v1 installs gain the new
 * attachment column/table through [LightChatSchema.MIGRATION_1_2], and v2
 * installs gain the memory tables through [LightChatSchema.MIGRATION_2_3];
 * v3 installs gain `memories.pinned` through [LightChatSchema.MIGRATION_3_4],
 * and v4 installs gain the inert default-off journal through
 * [LightChatSchema.MIGRATION_4_5], and v5 installs gain scope consent via
 * [LightChatSchema.MIGRATION_5_6]. v7 stores proposals and v8 adds a deletion
 * queue, scope metadata and indexes. No worker or source trigger is registered.
 */
class LightChatDatabase(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    LightChatSchema.DATABASE_NAME,
    null,
    LightChatSchema.DATABASE_VERSION,
) {
    init {
        // Must be set before the first getWritableDatabase()/getReadableDatabase().
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        // onConfigure runs outside the version-change transaction, which is the
        // only place setForeignKeyConstraintsEnabled is allowed.
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        for (statement in LightChatSchema.CREATE_STATEMENTS) {
            db.execSQL(statement)
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion >= newVersion) return
        if (newVersion > LightChatSchema.DATABASE_VERSION) {
            throw IllegalStateException(
                "No database migration is defined from version $oldVersion to $newVersion",
            )
        }
        if (oldVersion < 2) {
            for (statement in LightChatSchema.MIGRATION_1_2) {
                db.execSQL(statement)
            }
        }
        if (oldVersion < 3) {
            for (statement in LightChatSchema.MIGRATION_2_3) {
                db.execSQL(statement)
            }
        }
        if (oldVersion < 4) {
            for (statement in LightChatSchema.MIGRATION_3_4) {
                db.execSQL(statement)
            }
        }
        if (oldVersion < 5 && newVersion >= 5) {
            for (statement in LightChatSchema.MIGRATION_4_5) {
                db.execSQL(statement)
            }
        }
        if (oldVersion < 6 && newVersion >= 6) {
            for (statement in LightChatSchema.MIGRATION_5_6) {
                db.execSQL(statement)
            }
        }
        if (oldVersion < 7 && newVersion >= 7) {
            for (statement in LightChatSchema.MIGRATION_6_7) {
                db.execSQL(statement)
            }
        }
        if (oldVersion < 8 && newVersion >= 8) {
            for (statement in LightChatSchema.MIGRATION_7_8) db.execSQL(statement)
        }
    }
}
