package com.lightchat.app.data.backup

import com.lightchat.app.domain.MemoryPolicy

/** How a validated backup should be combined with the current database. */
enum class RestoreMode { MERGE, OVERWRITE }

/**
 * What a restore will touch. Built without touching the database so the UI can
 * present an accurate preview before asking for confirmation.
 */
data class RestorePlan(
    val mode: RestoreMode,
    val profilesAdded: Int,
    val profilesSkipped: Int,
    val modelsAdded: Int,
    val modelsSkipped: Int,
    val conversationsAdded: Int,
    val conversationsSkipped: Int,
    val messagesAdded: Int,
    val messagesSkipped: Int,
    val memoriesAdded: Int,
    val memoriesSkipped: Int,
    val messageConflicts: List<String>,
    val settingsReplaced: Boolean,
    val destructive: Boolean,
    val canApply: Boolean,
    val notes: List<String>,
    /** Exactly the records excluded for deletion history, for preview and commit. */
    val protectedMemoryIds: Set<String> = emptySet(),
    val missingSourceMemoryIds: Set<String> = emptySet(),
)

/**
 * Pure JVM conflict planner.
 *
 * MERGE treats an existing profile/conversation as a unit: nothing inside a
 * skipped parent is merged into an existing row. Overwrite replaces all
 * backup-owned rows and settings. API keys are never part of this plan; the
 * Android restore layer clears every restored profile's API key; keys for
 * untouched profiles are preserved in merge mode.
 */
object BackupPlanner {
    fun plan(
        document: BackupDocument,
        existingProfileIds: Set<String>,
        existingModelKeys: Set<Pair<String, String>>,
        existingConversationIds: Set<String>,
        existingMessageIds: Set<String>,
        mode: RestoreMode,
        existingMemoryIds: Set<String> = emptySet(),
        deletedIds: Set<String> = emptySet(),
        deletedHashes: Map<String, Long> = emptyMap(),
        scopedDeletions: Map<Triple<String, String, String>, Long> = emptyMap(),
        existingMessageOwners: Map<String, String> = emptyMap(),
    ): RestorePlan {
        val data = document.data
        // v7 and portable schema 6 tombstones lack scope. Only those use a
        // conservative content match. Scoped local deletions stay in their scope.
        val incomingDeleted = data.memoryTombstones.mapTo(hashSetOf()) { it.memoryId }
        fun deletedCopy(item: BackupMemory): Boolean {
            if (item.id in deletedIds) return true
            if (deletedHashes.isEmpty() && scopedDeletions.isEmpty()) return false
            val hash = MemoryPolicy.contentHash(item.content)
            val local = scopedDeletions[Triple(item.scope, item.scopeId, hash)] ?: -1L
            return maxOf(local, deletedHashes[hash] ?: -1L) >= item.createdAt
        }
        val protected = data.memories.filter { item ->
            item.id in incomingDeleted ||
                (mode == RestoreMode.MERGE && item.id !in existingMemoryIds && deletedCopy(item))
        }.mapTo(hashSetOf()) { it.id }
        if (mode == RestoreMode.OVERWRITE) {
            return RestorePlan(
                mode = mode,
                profilesAdded = data.profiles.size,
                profilesSkipped = 0,
                modelsAdded = data.models.size,
                modelsSkipped = 0,
                conversationsAdded = data.conversations.size,
                conversationsSkipped = 0,
                messagesAdded = data.messages.size,
                messagesSkipped = 0,
                memoriesAdded = data.memories.size - protected.size,
                memoriesSkipped = protected.size,
                protectedMemoryIds = protected,
                messageConflicts = emptyList(),
                settingsReplaced = true,
                destructive = true,
                canApply = true,
                notes = listOf(
                    "Existing profiles, models, conversations, messages, memories, memory tombstones and display/search preferences will be replaced.",
                    "API keys are not in the backup. Restored profiles and the search provider need their keys entered again.",
                ),
            )
        }

        val skippedProfiles = data.profiles.filter { it.id in existingProfileIds }.map { it.id }.toSet()
        val profilesAdded = data.profiles.size - skippedProfiles.size

        val skippedModels = data.models.filter { model ->
            model.profileId in skippedProfiles ||
                (model.profileId to model.modelId) in existingModelKeys
        }
        val modelsAdded = data.models.size - skippedModels.size

        val skippedConversations = data.conversations
            .filter { it.id in existingConversationIds }
            .map { it.id }
            .toSet()
        val conversationsAdded = data.conversations.size - skippedConversations.size

        val insertedMessages = data.messages.filter { it.conversationId !in skippedConversations }
        val conflicts = insertedMessages
            .filter { it.id in existingMessageIds }
            .map { it.id }
        val messagesAdded = insertedMessages.size - conflicts.size
        val messagesSkipped = data.messages.size - insertedMessages.size

        // Existing conversations are retained wholesale. A message from the
        // skipped backup branch may be absent or owned by a different local chat.
        val missingSources = data.memories.filter { item ->
            item.id !in existingMemoryIds && item.id !in protected && item.sources.any { source ->
                source.conversationId in skippedConversations && source.messageId != null &&
                    existingMessageOwners[source.messageId] != source.conversationId
            }
        }.mapTo(hashSetOf()) { it.id }
        val skippedMemories = data.memories.filter {
            it.id in existingMemoryIds || it.id in protected || it.id in missingSources
        }
        val memoriesAdded = data.memories.size - skippedMemories.size

        val notes = buildList {
            if (skippedProfiles.isNotEmpty()) add("${skippedProfiles.size} existing profile(s) and their models will be kept unchanged.")
            if (skippedConversations.isNotEmpty()) add("${skippedConversations.size} existing conversation(s) will be kept unchanged.")
            if (skippedMemories.isNotEmpty()) add("${skippedMemories.size} memory record(s) skipped due to existing IDs, missing sources or deletion history.")
            if (conflicts.isNotEmpty()) add("${conflicts.size} incoming message id(s) already exist in other conversations; merge would overwrite them, so choose overwrite or create a fresh backup.")
            add("Display and search preferences stay unchanged in merge mode. API keys are not imported.")
        }

        return RestorePlan(
            mode = mode,
            profilesAdded = profilesAdded,
            profilesSkipped = skippedProfiles.size,
            modelsAdded = modelsAdded,
            modelsSkipped = skippedModels.size,
            conversationsAdded = conversationsAdded,
            conversationsSkipped = skippedConversations.size,
            messagesAdded = messagesAdded,
            messagesSkipped = messagesSkipped,
            memoriesAdded = memoriesAdded,
            memoriesSkipped = skippedMemories.size,
            protectedMemoryIds = protected,
            missingSourceMemoryIds = missingSources,
            messageConflicts = conflicts,
            settingsReplaced = false,
            destructive = false,
            canApply = conflicts.isEmpty(),
            notes = notes,
        )
    }
}
