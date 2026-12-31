package com.lightchat.app.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupPlannerTest {
    private fun profile(id: String) = BackupProfile(
        id = id,
        name = id,
        protocol = "OPENAI_CHAT_COMPLETIONS",
        baseUrl = "https://api.example.com/v1",
        allowInsecureHttp = false,
        customHeaders = emptyMap(),
        defaultModelId = "m1",
        timeoutSeconds = 60,
        createdAt = 1L,
        updatedAt = 2L,
    )

    private fun model(profileId: String) = BackupModel(
        profileId = profileId,
        modelId = "m1",
        displayName = null,
        contextWindow = null,
        maxOutputTokens = null,
        capabilitiesJson = null,
        source = "REMOTE",
        updatedAt = 2L,
    )

    private fun conversation(id: String) = BackupConversation(
        id = id,
        title = id,
        createdAt = 1L,
        updatedAt = 2L,
        activeLeafId = null,
        profileId = null,
        modelId = null,
    )

    private fun message(id: String, conversationId: String) = BackupMessage(
        id = id,
        conversationId = conversationId,
        parentId = null,
        role = "USER",
        content = id,
        reasoningContent = null,
        modelId = null,
        profileId = null,
        status = "COMPLETED",
        createdAt = 1L,
        updatedAt = 2L,
        usage = null,
        finishReason = null,
        errorInfo = null,
    )

    private fun memory(id: String) = BackupMemory(
        id = id,
        scope = "GLOBAL",
        scopeId = "",
        category = "FACT",
        content = "Memory $id",
        confidence = 0.8,
        importance = 3,
        sensitivity = "NORMAL",
        createdAt = 1L,
        updatedAt = 2L,
        version = 1,
        status = "ACTIVE",
    )

    private fun document(memories: List<BackupMemory> = emptyList()) = BackupDocument(
        format = BackupDocument.FORMAT,
        schemaVersion = BackupDocument.SCHEMA_VERSION,
        exportedAt = 10L,
        attachmentsIncluded = false,
        data = BackupData(
            profiles = listOf(profile("p1"), profile("p2")),
            models = listOf(model("p1"), model("p2")),
            conversations = listOf(conversation("c1"), conversation("c2")),
            messages = listOf(
                message("in-c1", "c1"),
                message("in-c2", "c2"),
                message("existing-in-c2", "c2"),
            ),
            settings = BackupSettings(
                themeMode = "SYSTEM",
                defaultProfileId = "p1",
                searchAdapter = "TAVILY",
                searchEndpoint = "https://api.tavily.com/search",
                searchAllowInsecureHttp = false,
                searchMaxResults = 5,
                searchTimeoutSeconds = 15,
                searchModes = emptyMap(),
                thinkingLevels = emptyMap(),
                lastConversationId = null,
            ),
            memories = memories,
        ),
    )

    @Test
    fun mergeSkipsExistingParentsAndReportsMessageConflicts() {
        val plan = BackupPlanner.plan(
            document = document(),
            existingProfileIds = setOf("p1"),
            existingModelKeys = setOf("p1" to "m1"),
            existingConversationIds = setOf("c1"),
            existingMessageIds = setOf("existing-in-c2"),
            mode = RestoreMode.MERGE,
        )

        assertEquals(1, plan.profilesAdded)
        assertEquals(1, plan.profilesSkipped)
        assertEquals(1, plan.modelsAdded)
        assertEquals(1, plan.modelsSkipped)
        assertEquals(1, plan.conversationsAdded)
        assertEquals(1, plan.conversationsSkipped)
        assertEquals(1, plan.messagesAdded)
        assertEquals(1, plan.messagesSkipped)
        assertEquals(listOf("existing-in-c2"), plan.messageConflicts)
        assertFalse(plan.canApply)
        assertFalse(plan.settingsReplaced)
        assertFalse(plan.destructive)
        assertTrue(plan.notes.any { it.contains("profile") })
        assertTrue(plan.notes.any { it.contains("conversation") })
        assertTrue(plan.notes.any { it.contains("message id") })
    }

    @Test
    fun mergeWithoutCollisionsCanApplyAndDoesNotReplaceSettings() {
        val plan = BackupPlanner.plan(
            document = document(),
            existingProfileIds = setOf("p1"),
            existingModelKeys = setOf("p1" to "m1"),
            existingConversationIds = setOf("c1"),
            existingMessageIds = emptySet(),
            mode = RestoreMode.MERGE,
        )

        assertEquals(2, plan.messagesAdded)
        assertTrue(plan.messageConflicts.isEmpty())
        assertTrue(plan.canApply)
        assertFalse(plan.settingsReplaced)
    }

    @Test
    fun overwriteReplacesEverythingAndIsDestructive() {
        val plan = BackupPlanner.plan(
            document = document(),
            existingProfileIds = setOf("p1"),
            existingModelKeys = setOf("p1" to "m1"),
            existingConversationIds = setOf("c1"),
            existingMessageIds = setOf("existing-in-c2"),
            mode = RestoreMode.OVERWRITE,
        )

        assertEquals(2, plan.profilesAdded)
        assertEquals(0, plan.profilesSkipped)
        assertEquals(2, plan.modelsAdded)
        assertEquals(2, plan.conversationsAdded)
        assertEquals(3, plan.messagesAdded)
        assertEquals(0, plan.messagesSkipped)
        assertTrue(plan.messageConflicts.isEmpty())
        assertTrue(plan.canApply)
        assertTrue(plan.settingsReplaced)
        assertTrue(plan.destructive)
    }

    @Test
    fun mergeSkipsExistingMemories() {
        val plan = BackupPlanner.plan(
            document = document(memories = listOf(memory("m1"), memory("m2"))),
            existingProfileIds = emptySet(),
            existingModelKeys = emptySet(),
            existingConversationIds = emptySet(),
            existingMessageIds = emptySet(),
            mode = RestoreMode.MERGE,
            existingMemoryIds = setOf("m1"),
        )

        assertEquals(1, plan.memoriesAdded)
        assertEquals(1, plan.memoriesSkipped)
        assertTrue(plan.canApply)
        assertTrue(plan.notes.any { it.contains("memory") })
    }

    @Test
    fun overwriteCountsAllMemoriesAsAdded() {
        val plan = BackupPlanner.plan(
            document = document(memories = listOf(memory("m1"), memory("m2"))),
            existingProfileIds = setOf("p1"),
            existingModelKeys = setOf("p1" to "m1"),
            existingConversationIds = setOf("c1"),
            existingMessageIds = setOf("existing-in-c2"),
            mode = RestoreMode.OVERWRITE,
            existingMemoryIds = setOf("m1"),
        )

        assertEquals(2, plan.memoriesAdded)
        assertEquals(0, plan.memoriesSkipped)
        assertTrue(plan.destructive)
    }

    @Test fun mergeChecksLocalDeletionHistoryAndExplicitOverwriteIsIndependent() {
        val old = memory("gone")
        val copy = old.copy(id = "legacy-import")
        val newer = old.copy(id = "manually-saved", createdAt = 40L, updatedAt = 41L)
        val doc = document(listOf(old, copy, newer))
        fun plan(mode: RestoreMode) = BackupPlanner.plan(doc, emptySet(), emptySet(), emptySet(), emptySet(), mode,
            deletedIds = setOf("gone"),
            deletedHashes = mapOf(com.lightchat.app.domain.MemoryPolicy.contentHash(old.content) to 30L))
        assertEquals(setOf("gone","legacy-import"), plan(RestoreMode.MERGE).protectedMemoryIds)
        assertEquals(1, plan(RestoreMode.MERGE).memoriesAdded)
        assertEquals(3, plan(RestoreMode.OVERWRITE).memoriesAdded)
    }
}
