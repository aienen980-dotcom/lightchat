package com.lightchat.app.data.backup

import android.content.Context
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.lightchat.app.data.AppPreferences
import com.lightchat.app.data.PreferencesSnapshot
import com.lightchat.app.data.db.ConversationRecord
import com.lightchat.app.data.db.JsonCodec
import com.lightchat.app.data.db.LightChatDatabase
import com.lightchat.app.data.db.SqliteDreamJournalRepository
import com.lightchat.app.data.db.LightChatSchema.ApiProfiles
import com.lightchat.app.data.db.LightChatSchema.Conversations
import com.lightchat.app.data.db.LightChatSchema.Memories
import com.lightchat.app.data.db.LightChatSchema.MemorySources
import com.lightchat.app.data.db.LightChatSchema.MemoryTombstones
import com.lightchat.app.data.db.LightChatSchema.MemoryVersions
import com.lightchat.app.data.db.LightChatSchema.MessageNodes
import com.lightchat.app.data.db.LightChatSchema.Models
import com.lightchat.app.data.db.MessageRecord
import com.lightchat.app.data.db.ModelRecord
import com.lightchat.app.data.db.ApiProfileRecord
import com.lightchat.app.data.db.readApiProfileRecord
import com.lightchat.app.data.db.readConversationRecord
import com.lightchat.app.data.db.readMessageRecord
import com.lightchat.app.data.db.readModelRecord
import com.lightchat.app.data.db.toContentValues
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.MemoryBudget
import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemoryStatus
import com.lightchat.app.model.Role
import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.SearchMode
import com.lightchat.app.model.ThemeMode
import com.lightchat.app.model.ThinkingLevel
import com.lightchat.app.network.search.SearchEndpoint
import com.lightchat.app.domain.MemoryPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class BackupRestoreException(message: String, cause: Throwable? = null) : Exception(message, cause)

class BackupReopenRequired(cause: Throwable) : Exception("Reopen the app and verify restored data before retrying.", cause)

class BackupConflictException(val conflicts: List<String>) :
    Exception("Some restored messages already exist. Choose overwrite or use another backup.")

/**
 * Exports schema 6 backup documents and restores schema 1 through 6 files.
 *
 * - API keys and search credentials are never read for export and never
 *   present in the JSON. On overwrite, keys are cleared for every restored
 *   profile so the user must enter them again;
 *   the search key is also cleared because the provider settings are replaced.
 *   Sensitive custom headers (Authorization, API-key and token headers) are
 *   omitted from exported profiles for the same reason.
 * - Database replacement and overwrite-preference replacement run together;
 *   if either fails the transaction is rolled back and the old preferences are
 *   put back before the error is reported.
 */
class BackupManager(
    context: Context,
    private val database: LightChatDatabase,
    private val preferences: AppPreferences,
    private val restoreAdmission: RestoreAdmissionGate,
    private val invalidateMemoryGrants: () -> Unit,
) {
    private val cleanup = com.lightchat.app.data.db.AttachmentCleanup(
        database, com.lightchat.app.data.AttachmentStore(context.applicationContext),
    )

    suspend fun exportJson(): String = withContext(Dispatchers.IO) {
        BackupCodec.encode(exportDocument())
    }

    suspend fun exportDocument(): BackupDocument = withContext(Dispatchers.IO) {
        // Keep related tables on a single WAL snapshot. Encode outside the
        // transaction so the writer is released before formatting a large JSON file.
        val db = database.readableDatabase
        db.beginTransactionNonExclusive()
        try {
            val document = buildDocument(db)
            db.setTransactionSuccessful()
            document
        } finally {
            db.endTransaction()
        }
    }

    suspend fun prepareDocument(text: String): BackupDocument = withContext(Dispatchers.IO) {
        BackupCodec.decode(text)
    }

    suspend fun plan(document: BackupDocument, mode: RestoreMode): RestorePlan =
        withContext(Dispatchers.IO) {
            BackupCodec.validate(document)
            val db = database.readableDatabase
            planFor(db, document, mode, existingState(db))
        }

    suspend fun restore(document: BackupDocument, mode: RestoreMode): RestorePlan =
        withContext(Dispatchers.IO) {
            // Taking the writer lease is authoritative. A successful preview is not a reservation.
            restoreAdmission.restoreExclusively(invalidateMemoryGrants) { invalidate ->
                restoreAdmitted(document, mode, invalidate).also {
                    if (mode == RestoreMode.OVERWRITE) cleanup.drain()
                }
            }
        }

    private fun restoreAdmitted(document: BackupDocument, mode: RestoreMode, invalidate: () -> Unit): RestorePlan {
        BackupCodec.validate(document)
        val db = database.writableDatabase
        val oldPrefs = if (mode == RestoreMode.OVERWRITE) preferences.snapshot() else null
        var prefsChanged = false
        var committed = false
        db.beginTransaction()
        return try {
            val existing = existingState(db)
            val plan = planFor(db, document, mode, existing)
            if (!plan.canApply) throw BackupConflictException(plan.messageConflicts)
            applyPlan(db, document, mode, existing, plan)

            if (mode == RestoreMode.OVERWRITE) {
                prefsChanged = true
                if (!preferences.restoreSnapshot(settingsSnapshot(document.data.settings))) {
                    throw BackupRestoreException("Could not save restored preferences.")
                }
            }
            db.setTransactionSuccessful()
            committed = true
            plan
        } catch (t: Throwable) {
            if (!rollbackPreferences(oldPrefs, prefsChanged)) {
                invalidate()
                throw BackupReopenRequired(t)
            }
            when (t) {
                is CancellationException -> throw t
                is BackupRestoreException -> throw t
                is BackupConflictException -> throw t
                else -> throw BackupRestoreException(
                    "Restore failed; no changes were kept. ${t.message ?: "Storage error."}",
                    t,
                )
            }
        } finally {
            try {
                db.endTransaction()
                if (committed) invalidate()
            } catch (t: Throwable) {
                // Even if the storage engine cannot tell whether COMMIT landed,
                // don't let an older ViewModel submit work against the recovered IDs.
                invalidate()
                if (!committed) rollbackPreferences(oldPrefs, prefsChanged)
                throw BackupReopenRequired(t)
            }
        }
    }

    private fun rollbackPreferences(oldPrefs: PreferencesSnapshot?, prefsChanged: Boolean): Boolean =
        oldPrefs == null || !prefsChanged || runCatching { preferences.restoreSnapshot(oldPrefs) }.getOrDefault(false)

    private fun applyPlan(
        db: SQLiteDatabase,
        document: BackupDocument,
        mode: RestoreMode,
        existing: ExistingState,
        plan: RestorePlan,
    ) {
        val data = document.data
        // Pending model proposals are local consent-bound review records,
        // never portable. Both restore modes discard them in this same
        // transaction before restored message/target IDs can be reused.
        db.execSQL(com.lightchat.app.data.db.MemoryProposalSql.reset().sql)
        val profilesToAdd = when (mode) {
            RestoreMode.OVERWRITE -> data.profiles
            RestoreMode.MERGE -> data.profiles.filter { it.id !in existing.profileIds }
        }
        val addedProfileIds = profilesToAdd.map { it.id }.toSet()
        val modelsToAdd = when (mode) {
            RestoreMode.OVERWRITE -> data.models
            RestoreMode.MERGE -> data.models.filter {
                it.profileId in addedProfileIds && (it.profileId to it.modelId) !in existing.modelKeys
            }
        }
        val conversationsToAdd = when (mode) {
            RestoreMode.OVERWRITE -> data.conversations
            RestoreMode.MERGE -> data.conversations.filter { it.id !in existing.conversationIds }
        }
        val addedConversationIds = conversationsToAdd.map { it.id }.toSet()
        val messagesToAdd = when (mode) {
            RestoreMode.OVERWRITE -> data.messages
            RestoreMode.MERGE -> data.messages.filter {
                it.conversationId in addedConversationIds && it.id !in existing.messageIds
            }
        }
        val memoriesToAdd = data.memories.filter { item ->
            item.id !in plan.protectedMemoryIds && item.id !in plan.missingSourceMemoryIds &&
                (mode == RestoreMode.OVERWRITE || item.id !in existing.memoryIds)
        }

        if (mode == RestoreMode.OVERWRITE) {
            // Revoke local dream consent and reset pending source metadata
            // BEFORE history replacement, in this same restore transaction.
            // A failed import rolls these changes back as well. MERGE never
            // invokes the reset; restored rows are not ordinary user commits.
            SqliteDreamJournalRepository.resetForOverwriteInTransaction(db)
            db.delete(MessageNodes.TABLE, null, null)
            db.delete(Conversations.TABLE, null, null)
            db.delete(Models.TABLE, null, null)
            db.delete(ApiProfiles.TABLE, null, null)
            db.delete(MemorySources.TABLE, null, null)
            db.delete(MemoryVersions.TABLE, null, null)
            db.delete(Memories.TABLE, null, null)
            db.delete(MemoryTombstones.TABLE, null, null)
        }

        for (profile in profilesToAdd) {
            val record = ApiProfileRecord(
                id = profile.id,
                name = profile.name,
                protocol = profile.protocol,
                baseUrl = profile.baseUrl,
                apiKeyCiphertext = null,
                allowInsecureHttp = profile.allowInsecureHttp,
                customHeadersJson = JsonCodec.encodeHeaders(BackupRedaction.exportableHeaders(profile.customHeaders)),
                defaultModelId = profile.defaultModelId,
                timeoutSeconds = profile.timeoutSeconds,
                createdAt = profile.createdAt,
                updatedAt = profile.updatedAt,
            )
            db.insertOrThrow(ApiProfiles.TABLE, null, record.toContentValues())
        }
        for (model in modelsToAdd) {
            val record = ModelRecord(
                profileId = model.profileId,
                modelId = model.modelId,
                displayName = model.displayName,
                contextWindow = model.contextWindow,
                maxOutputTokens = model.maxOutputTokens,
                capabilitiesJson = model.capabilitiesJson,
                source = model.source,
                updatedAt = model.updatedAt,
            )
            db.insertOrThrow(Models.TABLE, null, record.toContentValues())
        }
        for (conversation in conversationsToAdd) {
            val record = ConversationRecord(
                id = conversation.id,
                title = conversation.title,
                createdAt = conversation.createdAt,
                updatedAt = conversation.updatedAt,
                activeLeafId = conversation.activeLeafId,
                profileId = conversation.profileId,
                modelId = conversation.modelId,
            )
            db.insertOrThrow(Conversations.TABLE, null, record.toContentValues())
        }
        for (message in messagesToAdd) {
            val usage = message.usage?.toTokenUsage()
            val record = MessageRecord(
                id = message.id,
                conversationId = message.conversationId,
                role = Role.valueOf(message.role).name,
                content = message.content,
                status = RestoreAdmissionGate.importedStatus(MessageStatus.valueOf(message.status).name),
                createdAt = message.createdAt,
                updatedAt = message.updatedAt,
                parentId = message.parentId,
                reasoningContent = message.reasoningContent,
                modelId = message.modelId,
                profileId = message.profileId,
                usageJson = JsonCodec.encodeUsage(usage),
                finishReason = message.finishReason,
                errorInfo = message.errorInfo,
            )
            db.insertOrThrow(MessageNodes.TABLE, null, record.toContentValues())
        }
        for (memory in memoriesToAdd) {
            val values = ContentValues().apply {
                put(Memories.ID, memory.id)
                put(Memories.SCOPE_TYPE, MemoryScope.valueOf(memory.scope).name)
                put(Memories.SCOPE_ID, memory.scopeId)
                put(Memories.CATEGORY, MemoryCategory.valueOf(memory.category).name)
                put(Memories.CONTENT, memory.content)
                put(Memories.NORMALIZED_CONTENT, MemoryPolicy.normalizeForSearch(memory.content))
                put(Memories.CONFIDENCE, memory.confidence)
                put(Memories.IMPORTANCE, memory.importance)
                put(Memories.SENSITIVITY, MemorySensitivity.valueOf(memory.sensitivity).name)
                put(Memories.CREATED_AT, memory.createdAt)
                put(Memories.UPDATED_AT, memory.updatedAt)
                if (memory.lastAccessedAt == null) {
                    putNull(Memories.LAST_ACCESSED_AT)
                } else {
                    put(Memories.LAST_ACCESSED_AT, memory.lastAccessedAt)
                }
                if (memory.validUntil == null) {
                    putNull(Memories.VALID_UNTIL)
                } else {
                    put(Memories.VALID_UNTIL, memory.validUntil)
                }
                put(Memories.VERSION, memory.version)
                put(Memories.STATUS, MemoryStatus.valueOf(memory.status).name)
                put(Memories.PINNED, if (memory.pinned) 1 else 0)
                if (memory.embeddingReference == null) {
                    putNull(Memories.EMBEDDING_REFERENCE)
                } else {
                    put(Memories.EMBEDDING_REFERENCE, memory.embeddingReference)
                }
            }
            db.insertOrThrow(Memories.TABLE, null, values)
            for (source in memory.sources) {
                val sourceValues = ContentValues().apply {
                    put(MemorySources.MEMORY_ID, memory.id)
                    put(MemorySources.CONVERSATION_ID, source.conversationId)
                    put(MemorySources.MESSAGE_ID, source.messageId ?: "")
                }
                db.insertOrThrow(MemorySources.TABLE, null, sourceValues)
            }
            for (version in memory.versions) {
                val versionValues = ContentValues().apply {
                    put(MemoryVersions.MEMORY_ID, memory.id)
                    put(MemoryVersions.VERSION, version.version)
                    put(MemoryVersions.CONTENT, version.content)
                    put(MemoryVersions.CATEGORY, MemoryCategory.valueOf(version.category).name)
                    put(MemoryVersions.STATUS, MemoryStatus.valueOf(version.status).name)
                    put(MemoryVersions.CHANGED_AT, version.changedAt)
                    if (version.reason == null) {
                        putNull(MemoryVersions.REASON)
                    } else {
                        put(MemoryVersions.REASON, version.reason)
                    }
                }
                db.insertOrThrow(MemoryVersions.TABLE, null, versionValues)
            }
        }
        for (tombstone in data.memoryTombstones) {
            // A merge never lets incoming deletions suppress a currently live local record.
            if (mode == RestoreMode.MERGE && tombstone.memoryId in existing.memoryIds) continue
            val values = ContentValues().apply {
                put(MemoryTombstones.MEMORY_ID, tombstone.memoryId)
                put(MemoryTombstones.CONTENT_HASH, tombstone.contentHash)
                put(MemoryTombstones.DELETED_AT, tombstone.deletedAt)
            }
            if (mode == RestoreMode.OVERWRITE) {
                db.insertOrThrow(MemoryTombstones.TABLE, null, values)
            } else {
                db.insertWithOnConflict(
                    MemoryTombstones.TABLE,
                    null,
                    values,
                    SQLiteDatabase.CONFLICT_IGNORE,
                )
            }
        }
    }

    private fun buildDocument(db: SQLiteDatabase): BackupDocument {
        val profileRecords = db.query(
            ApiProfiles.TABLE,
            null,
            null,
            null,
            null,
            null,
            "${ApiProfiles.CREATED_AT} ASC, ${ApiProfiles.ID} ASC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.readApiProfileRecord())
            }
        }
        val modelRecords = db.query(
            Models.TABLE,
            null,
            null,
            null,
            null,
            null,
            "${Models.PROFILE_ID} ASC, ${Models.MODEL_ID} ASC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.readModelRecord())
            }
        }
        val conversationRecords = db.query(
            Conversations.TABLE,
            null,
            null,
            null,
            null,
            null,
            "${Conversations.CREATED_AT} ASC, ${Conversations.ID} ASC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.readConversationRecord())
            }
        }
        val messageRecords = db.query(
            MessageNodes.TABLE,
            null,
            null,
            null,
            null,
            null,
            "${MessageNodes.CONVERSATION_ID} ASC, ${MessageNodes.CREATED_AT} ASC, ${MessageNodes.ID} ASC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.readMessageRecord())
            }
        }
        val memorySources = HashMap<String, MutableList<BackupMemorySource>>()
        db.query(
            MemorySources.TABLE,
            arrayOf(
                MemorySources.MEMORY_ID,
                MemorySources.CONVERSATION_ID,
                MemorySources.MESSAGE_ID,
            ),
            // Old releases could leave dangling source links. Export the memory
            // without those links. Never reinterpret them as belonging to another chat.
            """EXISTS (SELECT 1 FROM conversations c WHERE c.id=memory_sources.conversation_id)
               AND (memory_sources.message_id='' OR EXISTS (SELECT 1 FROM message_nodes n
               WHERE n.id=memory_sources.message_id AND n.conversation_id=memory_sources.conversation_id))""",
            null,
            null,
            null,
            "${MemorySources.MEMORY_ID} ASC, ${MemorySources.CONVERSATION_ID} ASC, ${MemorySources.MESSAGE_ID} ASC",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val memoryId = cursor.getString(0)
                val rawMessageId = cursor.getString(2)
                memorySources.getOrPut(memoryId) { ArrayList() }.add(
                    BackupMemorySource(
                        conversationId = cursor.getString(1),
                        messageId = rawMessageId.takeIf { it.isNotEmpty() },
                    ),
                )
            }
        }
        val memoryVersions = HashMap<String, MutableList<BackupMemoryVersion>>()
        db.query(
            MemoryVersions.TABLE,
            arrayOf(
                MemoryVersions.MEMORY_ID,
                MemoryVersions.VERSION,
                MemoryVersions.CONTENT,
                MemoryVersions.CATEGORY,
                MemoryVersions.STATUS,
                MemoryVersions.CHANGED_AT,
                MemoryVersions.REASON,
            ),
            null,
            null,
            null,
            null,
            "${MemoryVersions.MEMORY_ID} ASC, ${MemoryVersions.VERSION} ASC",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val memoryId = cursor.getString(0)
                memoryVersions.getOrPut(memoryId) { ArrayList() }.add(
                    BackupMemoryVersion(
                        version = cursor.getInt(1),
                        content = cursor.getString(2),
                        category = cursor.getString(3),
                        status = cursor.getString(4),
                        changedAt = cursor.getLong(5),
                        reason = if (cursor.isNull(6)) null else cursor.getString(6),
                    ),
                )
            }
        }
        val memories = db.query(
            Memories.TABLE,
            Memories.ALL_COLUMNS.toTypedArray(),
            null,
            null,
            null,
            null,
            "${Memories.UPDATED_AT} ASC, ${Memories.ID} ASC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getString(cursor.getColumnIndexOrThrow(Memories.ID))
                    add(
                        BackupMemory(
                            id = id,
                            scope = cursor.getString(cursor.getColumnIndexOrThrow(Memories.SCOPE_TYPE)),
                            scopeId = cursor.getString(cursor.getColumnIndexOrThrow(Memories.SCOPE_ID)),
                            category = cursor.getString(cursor.getColumnIndexOrThrow(Memories.CATEGORY)),
                            content = cursor.getString(cursor.getColumnIndexOrThrow(Memories.CONTENT)),
                            confidence = cursor.getDouble(cursor.getColumnIndexOrThrow(Memories.CONFIDENCE)),
                            importance = cursor.getInt(cursor.getColumnIndexOrThrow(Memories.IMPORTANCE)),
                            sensitivity = cursor.getString(cursor.getColumnIndexOrThrow(Memories.SENSITIVITY)),
                            createdAt = cursor.getLong(cursor.getColumnIndexOrThrow(Memories.CREATED_AT)),
                            updatedAt = cursor.getLong(cursor.getColumnIndexOrThrow(Memories.UPDATED_AT)),
                            lastAccessedAt = cursor.getColumnIndexOrThrow(Memories.LAST_ACCESSED_AT).let { index ->
                                if (cursor.isNull(index)) null else cursor.getLong(index)
                            },
                            validUntil = cursor.getColumnIndexOrThrow(Memories.VALID_UNTIL).let { index ->
                                if (cursor.isNull(index)) null else cursor.getLong(index)
                            },
                            version = cursor.getInt(cursor.getColumnIndexOrThrow(Memories.VERSION)),
                            status = cursor.getString(cursor.getColumnIndexOrThrow(Memories.STATUS)),
                            pinned = cursor.getInt(cursor.getColumnIndexOrThrow(Memories.PINNED)) != 0,
                            embeddingReference = cursor.getColumnIndexOrThrow(Memories.EMBEDDING_REFERENCE)
                                .let { index -> if (cursor.isNull(index)) null else cursor.getString(index) },
                            sources = memorySources[id].orEmpty(),
                            versions = memoryVersions[id].orEmpty(),
                        ),
                    )
                }
            }
        }
        val memoryTombstones = db.query(
            MemoryTombstones.TABLE,
            MemoryTombstones.ALL_COLUMNS.toTypedArray(),
            null,
            null,
            null,
            null,
            "${MemoryTombstones.MEMORY_ID} ASC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        BackupMemoryTombstone(
                            memoryId = cursor.getString(cursor.getColumnIndexOrThrow(MemoryTombstones.MEMORY_ID)),
                            contentHash = cursor.getString(cursor.getColumnIndexOrThrow(MemoryTombstones.CONTENT_HASH)),
                            deletedAt = cursor.getLong(cursor.getColumnIndexOrThrow(MemoryTombstones.DELETED_AT)),
                        ),
                    )
                }
            }
        }

        val profileIds = profileRecords.map { it.id }.toSet()
        val conversationIds = conversationRecords.map { it.id }.toSet()
        val raw = preferences.snapshot()
        val adapter = SearchAdapter.fromStored(raw.searchAdapter)
        val endpoint = SearchEndpoint.validOrNull(
            raw.searchEndpoint ?: adapter.defaultEndpoint,
            raw.searchAllowInsecureHttp,
        ) ?: throw BackupFormatException(
            "The saved search endpoint is invalid. Fix it in Search settings before exporting.",
        )
        val normalizedEndpoint = SearchEndpoint.normalize(
            raw.searchEndpoint ?: adapter.defaultEndpoint,
            raw.searchAllowInsecureHttp,
        )
        if (!adapter.acceptsEndpoint(normalizedEndpoint, raw.searchAllowInsecureHttp)) {
            throw BackupFormatException("Fix the anonymous search destination before exporting.")
        }
        val searchModes = raw.searchModes.filter { (id, value) ->
            id in conversationIds && SearchMode.entries.any { it.name == value }
        }
        val thinkingLevels = raw.thinkingLevels.filter { (id, value) ->
            id in conversationIds && ThinkingLevel.entries.any { it.name == value }
        }

        return BackupDocument(
            format = BackupDocument.FORMAT,
            schemaVersion = BackupDocument.SCHEMA_VERSION,
            exportedAt = System.currentTimeMillis(),
            attachmentsIncluded = false,
            data = BackupData(
                profiles = profileRecords.map {
                    BackupProfile(
                        id = it.id,
                        name = it.name,
                        protocol = it.protocol,
                        baseUrl = it.baseUrl,
                        allowInsecureHttp = it.allowInsecureHttp,
                        customHeaders = BackupRedaction.exportableHeaders(
                            com.lightchat.app.data.db.ProfileHeaders.metadata(it.customHeadersJson),
                        ),
                        defaultModelId = it.defaultModelId,
                        timeoutSeconds = it.timeoutSeconds,
                        createdAt = it.createdAt,
                        updatedAt = it.updatedAt,
                    )
                },
                models = modelRecords.map {
                    BackupModel(
                        profileId = it.profileId,
                        modelId = it.modelId,
                        displayName = it.displayName,
                        contextWindow = it.contextWindow,
                        maxOutputTokens = it.maxOutputTokens,
                        capabilitiesJson = it.capabilitiesJson,
                        source = it.source,
                        updatedAt = it.updatedAt,
                    )
                },
                conversations = conversationRecords.map {
                    BackupConversation(
                        id = it.id,
                        title = it.title,
                        createdAt = it.createdAt,
                        updatedAt = it.updatedAt,
                        activeLeafId = it.activeLeafId,
                        profileId = it.profileId,
                        modelId = it.modelId,
                    )
                },
                messages = messageRecords.map {
                    BackupMessage(
                        id = it.id,
                        conversationId = it.conversationId,
                        parentId = it.parentId,
                        role = it.role,
                        content = it.content,
                        reasoningContent = it.reasoningContent,
                        modelId = it.modelId,
                        profileId = it.profileId,
                        status = it.status,
                        createdAt = it.createdAt,
                        updatedAt = it.updatedAt,
                        usage = JsonCodec.decodeUsage(it.usageJson)?.let { usage ->
                            BackupUsage.fromTokenUsage(usage)
                        },
                        finishReason = it.finishReason,
                        errorInfo = it.errorInfo,
                    )
                },
                settings = BackupSettings(
                    themeMode = ThemeMode.entries.firstOrNull { it.name == raw.themeMode }?.name ?: ThemeMode.SYSTEM.name,
                    defaultProfileId = raw.defaultProfileId?.takeIf { it in profileIds },
                    searchAdapter = adapter.name,
                    searchEndpoint = normalizedEndpoint,
                    searchAllowInsecureHttp = raw.searchAllowInsecureHttp,
                    searchMaxResults = searchMaxResults(raw),
                    searchTimeoutSeconds = searchTimeoutSeconds(raw),
                    searchModes = searchModes,
                    thinkingLevels = thinkingLevels,
                    lastConversationId = raw.lastConversationId?.takeIf { it in conversationIds },
                    generationParams = raw.generationParams.filterKeys { it in conversationIds },
                    memoryBudgets = raw.memoryBudgets
                        .filterKeys { name -> MemoryScope.entries.any { it.name == name } }
                        .mapValues { (_, budget) ->
                            BackupMemoryBudget(budget.maxItems, budget.maxTokens)
                        },
                ),
                memories = memories,
                memoryTombstones = memoryTombstones,
            ),
        )
    }

    private fun settingsSnapshot(settings: BackupSettings): PreferencesSnapshot {
        val checkedTheme = ThemeMode.entries.firstOrNull { it.name == settings.themeMode } ?: ThemeMode.SYSTEM
        return PreferencesSnapshot(
            themeMode = checkedTheme.name,
            defaultProfileId = settings.defaultProfileId,
            lastConversationId = settings.lastConversationId,
            searchAdapter = settings.searchAdapter,
            searchEndpoint = settings.searchEndpoint,
            searchAllowInsecureHttp = settings.searchAllowInsecureHttp,
            searchMaxResults = settings.searchMaxResults,
            searchTimeoutSeconds = settings.searchTimeoutSeconds,
            searchEncryptedApiKey = null,
            searchBoundEncryptedApiKey = null,
            searchModes = settings.searchModes,
            thinkingLevels = settings.thinkingLevels,
            generationParams = settings.generationParams,
            memoryBudgets = settings.memoryBudgets.mapNotNull { (name, budget) ->
                if (MemoryScope.entries.none { it.name == name }) return@mapNotNull null
                name to MemoryBudget(budget.maxItems, budget.maxTokens).clamped()
            }.toMap(),
        )
    }

    private fun searchMaxResults(raw: PreferencesSnapshot): Int =
        (raw.searchMaxResults ?: DEFAULT_SEARCH_MAX_RESULTS).coerceIn(1, SearchAdapter.fromStored(raw.searchAdapter).resultLimit)

    private fun searchTimeoutSeconds(raw: PreferencesSnapshot): Int =
        (raw.searchTimeoutSeconds ?: DEFAULT_SEARCH_TIMEOUT_SECONDS).coerceIn(5, 60)

    private fun readModelKeys(db: SQLiteDatabase): Set<Pair<String, String>> =
        db.query(
            Models.TABLE,
            arrayOf(Models.PROFILE_ID, Models.MODEL_ID),
            null,
            null,
            null,
            null,
            null,
        ).use { cursor ->
            buildSet {
                while (cursor.moveToNext()) add(cursor.getString(0) to cursor.getString(1))
            }
        }

    private fun readIds(db: SQLiteDatabase, table: String): Set<String> =
        db.query(table, arrayOf("id"), null, null, null, null, null).use { cursor ->
            buildSet {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }
        }

    private fun existingState(db: SQLiteDatabase) = ExistingState(
        profileIds = readIds(db, ApiProfiles.TABLE),
        modelKeys = readModelKeys(db),
        conversationIds = readIds(db, Conversations.TABLE),
        messageOwners = db.rawQuery("SELECT id,conversation_id FROM message_nodes", null).use { c ->
            buildMap { while (c.moveToNext()) put(c.getString(0), c.getString(1)) }
        },
        memoryIds = readIds(db, Memories.TABLE),
    )

    private fun planFor(
        db: SQLiteDatabase, document: BackupDocument, mode: RestoreMode, existing: ExistingState,
    ): RestorePlan {
        val ids = hashSetOf<String>()
        val hashes = hashMapOf<String, Long>()
        val scoped = hashMapOf<Triple<String, String, String>, Long>()
        if (mode == RestoreMode.MERGE && document.data.memories.isNotEmpty()) {
            db.rawQuery("""SELECT t.memory_id,t.content_hash,t.deleted_at,s.scope_type,s.scope_id
                FROM memory_tombstones t LEFT JOIN memory_deletion_scopes s ON t.memory_id=s.memory_id""",
                null).use { c ->
                while (c.moveToNext()) {
                    ids.add(c.getString(0))
                    val hash = c.getString(1)
                    if (c.isNull(3)) {
                        hashes[hash] = maxOf(hashes[hash] ?: 0L, c.getLong(2))
                    } else {
                        val key = Triple(c.getString(3), c.getString(4), hash)
                        scoped[key] = maxOf(scoped[key] ?: 0L, c.getLong(2))
                    }
                }
            }
        }
        return BackupPlanner.plan(document, existing.profileIds, existing.modelKeys, existing.conversationIds,
            existing.messageIds, mode, existing.memoryIds, ids, hashes, scoped, existing.messageOwners)
    }

    private data class ExistingState(
        val profileIds: Set<String>,
        val modelKeys: Set<Pair<String, String>>,
        val conversationIds: Set<String>,
        val messageOwners: Map<String, String>,
        val memoryIds: Set<String>,
    ) {
        val messageIds get() = messageOwners.keys
    }

    private companion object {
        const val DEFAULT_SEARCH_MAX_RESULTS = 5
        const val DEFAULT_SEARCH_TIMEOUT_SECONDS = 15
    }
}
