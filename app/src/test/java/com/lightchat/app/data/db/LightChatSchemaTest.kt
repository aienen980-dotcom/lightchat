package com.lightchat.app.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LightChatSchemaTest {

    private val allSql: String = LightChatSchema.CREATE_STATEMENTS.joinToString("\n")

    @Test
    fun `schema version is eight`() {
        assertEquals(8, LightChatSchema.DATABASE_VERSION)
        assertEquals("lightchat.db", LightChatSchema.DATABASE_NAME)
    }

    @Test
    fun `all sixteen tables are created`() {
        listOf(
            LightChatSchema.ApiProfiles.TABLE,
            LightChatSchema.Models.TABLE,
            LightChatSchema.Conversations.TABLE,
            LightChatSchema.MessageNodes.TABLE,
            LightChatSchema.Attachments.TABLE,
            LightChatSchema.Memories.TABLE,
            LightChatSchema.MemoryVersions.TABLE,
            LightChatSchema.MemorySources.TABLE,
            LightChatSchema.MemoryTombstones.TABLE,
            LightChatSchema.DreamJournalMeta.TABLE,
            LightChatSchema.DreamSourceEvents.TABLE,
            LightChatSchema.DreamTerminalBatches.TABLE,
            LightChatSchema.DreamScopeConsent.TABLE,
            MemoryProposalSql.TABLE,
            "pending_file_deletions",
            "memory_deletion_scopes",
        ).forEach { table ->
            assertTrue(
                "missing CREATE TABLE for $table",
                allSql.contains("CREATE TABLE IF NOT EXISTS $table ("),
            )
        }
    }

    @Test
    fun `all declared columns exist in their table definitions`() {
        assertColumns(LightChatSchema.ApiProfiles.TABLE, LightChatSchema.ApiProfiles.ALL_COLUMNS)
        assertColumns(LightChatSchema.Models.TABLE, LightChatSchema.Models.ALL_COLUMNS)
        assertColumns(LightChatSchema.Conversations.TABLE, LightChatSchema.Conversations.ALL_COLUMNS)
        assertColumns(LightChatSchema.MessageNodes.TABLE, LightChatSchema.MessageNodes.ALL_COLUMNS)
        assertColumns(LightChatSchema.Attachments.TABLE, LightChatSchema.Attachments.ALL_COLUMNS)
        assertColumns(LightChatSchema.Memories.TABLE, LightChatSchema.Memories.ALL_COLUMNS)
        assertColumns(LightChatSchema.MemoryVersions.TABLE, LightChatSchema.MemoryVersions.ALL_COLUMNS)
        assertColumns(LightChatSchema.MemorySources.TABLE, LightChatSchema.MemorySources.ALL_COLUMNS)
        assertColumns(LightChatSchema.MemoryTombstones.TABLE, LightChatSchema.MemoryTombstones.ALL_COLUMNS)
        assertColumns(LightChatSchema.DreamJournalMeta.TABLE, LightChatSchema.DreamJournalMeta.ALL_COLUMNS)
        assertColumns(LightChatSchema.DreamSourceEvents.TABLE, LightChatSchema.DreamSourceEvents.ALL_COLUMNS)
        assertColumns(LightChatSchema.DreamTerminalBatches.TABLE, LightChatSchema.DreamTerminalBatches.ALL_COLUMNS)
        assertColumns(LightChatSchema.DreamScopeConsent.TABLE, LightChatSchema.DreamScopeConsent.ALL_COLUMNS)
    }

    @Test
    fun `all required indexes are created on the right tables`() {
        assertIndex(LightChatSchema.INDEX_CONVERSATIONS_UPDATED_AT, LightChatSchema.Conversations.TABLE)
        assertIndex(LightChatSchema.INDEX_MODELS_PROFILE_SOURCE, LightChatSchema.Models.TABLE)
        assertIndex(LightChatSchema.INDEX_MESSAGE_NODES_CONVERSATION_ID, LightChatSchema.MessageNodes.TABLE)
        assertIndex(LightChatSchema.INDEX_MESSAGE_NODES_PARENT_ID, LightChatSchema.MessageNodes.TABLE)
        assertIndex(LightChatSchema.INDEX_MESSAGE_NODES_CONVERSATION_CREATED, LightChatSchema.MessageNodes.TABLE)
        assertIndex(LightChatSchema.INDEX_ATTACHMENTS_CONVERSATION_ID, LightChatSchema.Attachments.TABLE)
        assertIndex(LightChatSchema.INDEX_ATTACHMENTS_MESSAGE_ID, LightChatSchema.Attachments.TABLE)
        assertIndex(LightChatSchema.INDEX_MEMORIES_SCOPE_STATUS, LightChatSchema.Memories.TABLE)
        assertIndex(LightChatSchema.INDEX_MEMORIES_UPDATED_AT, LightChatSchema.Memories.TABLE)
        assertIndex(
            LightChatSchema.INDEX_MEMORY_SOURCES_CONVERSATION_ID,
            LightChatSchema.MemorySources.TABLE,
        )
        assertIndex(LightChatSchema.INDEX_DREAM_SOURCE_CONVERSATION_SEQ, LightChatSchema.DreamSourceEvents.TABLE)
        assertTrue(allSql.contains(
            "CREATE UNIQUE INDEX IF NOT EXISTS ${LightChatSchema.INDEX_MESSAGE_NODES_OWNER} " +
                "ON ${LightChatSchema.MessageNodes.TABLE} (${LightChatSchema.MessageNodes.ID}, ${LightChatSchema.MessageNodes.CONVERSATION_ID})",
        ))
    }

    @Test
    fun `cascading foreign keys include dream source message ownership`() {
        assertTrue(
            allSql.contains(
                "FOREIGN KEY (${LightChatSchema.Models.PROFILE_ID}) " +
                    "REFERENCES ${LightChatSchema.ApiProfiles.TABLE} (${LightChatSchema.ApiProfiles.ID}) " +
                    "ON DELETE CASCADE",
            ),
        )
        assertTrue(
            allSql.contains(
                "FOREIGN KEY (${LightChatSchema.MessageNodes.CONVERSATION_ID}) " +
                    "REFERENCES ${LightChatSchema.Conversations.TABLE} (${LightChatSchema.Conversations.ID}) " +
                    "ON DELETE CASCADE",
            ),
        )
        assertTrue(
            allSql.contains(
                "FOREIGN KEY (${LightChatSchema.Attachments.CONVERSATION_ID}) " +
                    "REFERENCES ${LightChatSchema.Conversations.TABLE} (${LightChatSchema.Conversations.ID}) " +
                    "ON DELETE CASCADE",
            ),
        )
        assertTrue(
            allSql.contains(
                "FOREIGN KEY (${LightChatSchema.Attachments.MESSAGE_ID}) " +
                    "REFERENCES ${LightChatSchema.MessageNodes.TABLE} (${LightChatSchema.MessageNodes.ID}) " +
                    "ON DELETE CASCADE",
            ),
        )
        assertTrue(
            allSql.contains(
                "FOREIGN KEY (${LightChatSchema.MemoryVersions.MEMORY_ID}) " +
                    "REFERENCES ${LightChatSchema.Memories.TABLE} (${LightChatSchema.Memories.ID}) " +
                    "ON DELETE CASCADE",
            ),
        )
        assertTrue(
            allSql.contains(
                "FOREIGN KEY (${LightChatSchema.MemorySources.MEMORY_ID}) " +
                    "REFERENCES ${LightChatSchema.Memories.TABLE} (${LightChatSchema.Memories.ID}) " +
                    "ON DELETE CASCADE",
            ),
        )
        assertTrue(allSql.contains(
            "FOREIGN KEY (message_id, conversation_id) REFERENCES message_nodes (id, conversation_id) ON DELETE CASCADE",
        ))
        assertTrue(allSql.contains("FOREIGN KEY (conversation_id) REFERENCES conversations (id) ON DELETE CASCADE"))
        assertTrue(allSql.contains("FOREIGN KEY (conversation_id) REFERENCES conversations(id) ON DELETE CASCADE"))
        assertEquals(9, Regex("FOREIGN KEY").findAll(allSql).count())
        assertFalse(allSql.contains("FOREIGN KEY (parent_id)"))
        assertFalse(allSql.contains("FOREIGN KEY (active_leaf_id)"))
        assertFalse(allSql.contains("FOREIGN KEY (profile_id) REFERENCES api_profiles (id) ON DELETE SET NULL"))
    }

    @Test
    fun `v7 only adds independent proposal storage and indexes`() {
        val ddl = LightChatSchema.MIGRATION_6_7
        assertEquals(3, ddl.size)
        assertTrue(ddl.first().startsWith("CREATE TABLE IF NOT EXISTS memory_proposals"))
        assertTrue(ddl.drop(1).all { it.startsWith("CREATE INDEX IF NOT EXISTS idx_memory_proposals_") })
        assertTrue(LightChatSchema.CREATE_STATEMENTS.dropLast(LightChatSchema.MIGRATION_7_8.size).takeLast(3) == ddl)
    }

    @Test
    fun `models uses a composite primary key`() {
        val modelsSql = LightChatSchema.CREATE_STATEMENTS
            .first { it.contains("CREATE TABLE IF NOT EXISTS ${LightChatSchema.Models.TABLE} ") }
        assertTrue(modelsSql.contains("PRIMARY KEY (profile_id, model_id)"))
    }

    @Test
    fun `required keys are declared not null`() {
        val profilesSql = LightChatSchema.CREATE_STATEMENTS
            .first { it.contains("CREATE TABLE IF NOT EXISTS ${LightChatSchema.ApiProfiles.TABLE} ") }
        assertTrue(profilesSql.contains("id TEXT PRIMARY KEY NOT NULL"))
        assertTrue(profilesSql.contains("api_key_ciphertext TEXT"))
        assertTrue(profilesSql.contains("default_model_id TEXT"))
    }

    private fun assertColumns(table: String, columns: List<String>) {
        val tableSql = LightChatSchema.CREATE_STATEMENTS
            .first { it.contains("CREATE TABLE IF NOT EXISTS $table ") }
        for (column in columns) {
            assertTrue(
                "column $table.$column missing from $tableSql",
                Regex("\\b${Regex.escape(column)}\\b").containsMatchIn(tableSql),
            )
        }
    }

    private fun assertIndex(indexName: String, table: String) {
        assertTrue(
            "missing index $indexName",
            allSql.contains("CREATE INDEX IF NOT EXISTS $indexName ON $table"),
        )
    }
}
