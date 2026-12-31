package com.lightchat.app.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM checks over the v1 -> v2 migration plan. The SQL itself is executed
 * by [LightChatDatabase.onUpgrade]; these tests guard the non-destructive
 * contract and that every v2 addition has a migration counterpart.
 */
class LightChatMigrationTest {

    private val migrationSql = LightChatSchema.MIGRATION_1_2.joinToString("\n")
    private val migration23Sql = LightChatSchema.MIGRATION_2_3.joinToString("\n")
    private val migration34Sql = LightChatSchema.MIGRATION_3_4.joinToString("\n")

    @Test
    fun `migration adds attachment ids column with empty array default`() {
        assertTrue(
            migrationSql.contains(
                "ALTER TABLE message_nodes ADD COLUMN attachment_ids TEXT NOT NULL DEFAULT '[]'",
            ),
        )
    }

    @Test
    fun `migration creates attachments table and its indexes`() {
        assertTrue(
            migrationSql.contains("CREATE TABLE IF NOT EXISTS attachments ("),
        )
        assertTrue(
            migrationSql.contains(
                "CREATE INDEX IF NOT EXISTS ${LightChatSchema.INDEX_ATTACHMENTS_CONVERSATION_ID} " +
                    "ON attachments (conversation_id)",
            ),
        )
        assertTrue(
            migrationSql.contains(
                "CREATE INDEX IF NOT EXISTS ${LightChatSchema.INDEX_ATTACHMENTS_MESSAGE_ID} " +
                    "ON attachments (message_id)",
            ),
        )
    }

    @Test
    fun `migration is non destructive`() {
        val statements = LightChatSchema.MIGRATION_1_2.map { it.uppercase() }
        assertFalse(statements.any { it.contains("DROP ") })
        assertFalse(statements.any { it.trim().startsWith("DELETE") || it.contains("DELETE FROM") })
        assertFalse(statements.any { it.contains("TRUNCATE ") })
        // Existing tables are never recreated and rows are never rewritten.
        assertEquals(4, LightChatSchema.MIGRATION_1_2.size)
        assertTrue(statements[0].startsWith("ALTER TABLE MESSAGE_NODES ADD COLUMN"))
    }

    @Test
    fun `attachments table cascades from both conversation and message`() {
        val tableSql = LightChatSchema.MIGRATION_1_2
            .first { it.contains("CREATE TABLE IF NOT EXISTS attachments ") }
        assertTrue(
            tableSql.contains(
                "FOREIGN KEY (conversation_id) REFERENCES conversations (id) ON DELETE CASCADE",
            ),
        )
        assertTrue(
            tableSql.contains(
                "FOREIGN KEY (message_id) REFERENCES message_nodes (id) ON DELETE CASCADE",
            ),
        )
    }

    @Test
    fun `message nodes v2 create DDL includes attachment ids`() {
        val createSql = LightChatSchema.CREATE_STATEMENTS
            .first { it.contains("CREATE TABLE IF NOT EXISTS message_nodes ") }
        assertTrue(createSql.contains("attachment_ids TEXT NOT NULL DEFAULT '[]'"))
    }

    @Test
    fun `migration 2 to 3 adds only memory tables and indexes`() {
        listOf("memories", "memory_versions", "memory_sources", "memory_tombstones").forEach { table ->
            assertTrue(
                "missing memory table $table",
                migration23Sql.contains("CREATE TABLE IF NOT EXISTS $table ("),
            )
        }
        assertTrue(
            migration23Sql.contains(
                "CREATE INDEX IF NOT EXISTS ${LightChatSchema.INDEX_MEMORIES_SCOPE_STATUS} " +
                    "ON memories (scope_type, scope_id, status)",
            ),
        )
        assertTrue(
            migration23Sql.contains(
                "CREATE INDEX IF NOT EXISTS ${LightChatSchema.INDEX_MEMORY_SOURCES_CONVERSATION_ID} " +
                    "ON memory_sources (conversation_id)",
            ),
        )
        val statements = LightChatSchema.MIGRATION_2_3.map { it.uppercase() }
        assertFalse(statements.any { it.contains("DROP ") })
        assertFalse(statements.any { it.contains("DELETE FROM") })
        assertFalse(statements.any { it.contains("ALTER TABLE") })
        assertEquals(7, LightChatSchema.MIGRATION_2_3.size)
    }

    @Test
    fun `migration 3 to 4 adds pinned column with default and touches nothing else`() {
        assertEquals(1, LightChatSchema.MIGRATION_3_4.size)
        assertTrue(
            migration34Sql.contains(
                "ALTER TABLE ${LightChatSchema.Memories.TABLE} ADD COLUMN " +
                    "${LightChatSchema.Memories.PINNED} INTEGER NOT NULL DEFAULT 0",
            ),
        )
        val upper = migration34Sql.uppercase()
        assertFalse(upper.contains("DROP "))
        assertFalse(upper.contains("DELETE FROM"))
        assertFalse(upper.contains("UPDATE "))
    }

    @Test
    fun `memories v4 fresh create includes pinned while v3 migration DDL stays exact`() {
        val createSql = LightChatSchema.CREATE_STATEMENTS
            .first { it.contains("CREATE TABLE IF NOT EXISTS memories ") }
        assertTrue(createSql.contains("pinned INTEGER NOT NULL DEFAULT 0"))
        val v3Sql = LightChatSchema.MIGRATION_2_3
            .first { it.contains("CREATE TABLE IF NOT EXISTS memories ") }
        assertFalse(v3Sql.contains("pinned"))
    }
}
