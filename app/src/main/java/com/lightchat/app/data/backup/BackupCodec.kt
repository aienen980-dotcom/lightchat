package com.lightchat.app.data.backup

import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.MemoryBudget
import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemoryStatus
import com.lightchat.app.model.ModelSource
import com.lightchat.app.model.Role
import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.SearchMode
import com.lightchat.app.model.ThemeMode
import com.lightchat.app.model.ThinkingLevel
import com.lightchat.app.network.EndpointUrl
import com.lightchat.app.network.search.SearchEndpoint
import com.lightchat.app.domain.MemoryPolicy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** A backup file is malformed, unsupported, unsafe or internally inconsistent. */
class BackupFormatException(message: String) : Exception(message)

/**
 * Pure JVM JSON codec and structural validator for schema 1 through 6 backups.
 *
 * Decoding is strict (unknown fields are rejected) so a typo or a mismatched
 * schema can never be silently imported. Validation runs before any database
 * or preference is touched.
 */
object BackupCodec {
    const val MAX_BACKUP_BYTES = 25 * 1024 * 1024
    private const val MAX_ID = 128
    private const val MAX_NAME = 200
    private const val MAX_URL = 2048
    private const val MAX_TITLE = 2000
    private const val MAX_CONTENT = 8_000_000
    private const val MAX_REASONING = 8_000_000
    private const val MAX_META = 64_000
    private const val MAX_HEADERS = 50
    private const val MAX_HEADER_NAME = 128
    private const val MAX_HEADER_VALUE = 4096
    private const val MAX_PROFILES = 500
    private const val MAX_MODELS = 5000
    private const val MAX_CONVERSATIONS = 10_000
    private const val MAX_MESSAGES = 200_000
    private const val MAX_MEMORIES = 50_000
    private const val MAX_MEMORY_SOURCES = 500_000
    private const val MAX_MEMORY_VERSIONS = 500_000
    private const val MAX_MEMORY_TOMBSTONES = 50_000

    private val json = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
        explicitNulls = true
        prettyPrint = true
    }

    /** Serializes a previously validated document as pretty-printed UTF-8 JSON. */
    fun encode(document: BackupDocument): String {
        validate(document)
        val publicData = document.data.copy(profiles = document.data.profiles.map { profile ->
            profile.copy(customHeaders = BackupRedaction.exportableHeaders(profile.customHeaders))
        })
        val text = json.encodeToString(BackupDocument.serializer(), document.copy(data = publicData))
        checkByteSize(text)
        return text
    }

    /** Decodes and validates a backup. Never mutates external state. */
    fun decode(text: String): BackupDocument {
        checkByteSize(text)
        val document = try {
            json.decodeFromString(BackupDocument.serializer(), text)
        } catch (_: SerializationException) {
            // Parser diagnostics can include arbitrary field names and raw
            // JSON fragments, including secrets from imported backup files.
            throw BackupFormatException("Not a valid LightChat backup: invalid or malformed JSON.")
        } catch (_: IllegalArgumentException) {
            throw BackupFormatException("Not a valid LightChat backup: invalid or malformed JSON.")
        }
        validate(document)
        return document
    }

    /** Validates all limits, enum names, URL policies and referential integrity. */
    fun validate(document: BackupDocument) {
        if (document.format != BackupDocument.FORMAT) {
            fail("This file is not a LightChat backup (format marker is missing or wrong).")
        }
        if (document.schemaVersion > BackupDocument.SCHEMA_VERSION) {
            fail("This backup was created by a newer version of LightChat.")
        }
        if (document.schemaVersion < 1) {
            fail("Unsupported backup schema version ${document.schemaVersion}.")
        }
        requireTimestamp("exported_at", document.exportedAt)
        if (document.attachmentsIncluded) {
            fail("This version cannot restore a backup that includes attachments.")
        }
        val data = document.data

        checkCount("profiles", data.profiles.size, MAX_PROFILES)
        checkCount("models", data.models.size, MAX_MODELS)
        checkCount("conversations", data.conversations.size, MAX_CONVERSATIONS)
        checkCount("messages", data.messages.size, MAX_MESSAGES)

        val profileIds = HashSet<String>()
        for (profile in data.profiles) {
            checkId("profile id", profile.id, MAX_ID)
            if (!profileIds.add(profile.id)) fail("Duplicate profile id '${profile.id}'.")
            checkText("profile name", profile.name, MAX_NAME, allowBlank = false)
            val protocol = ApiProtocol.entries.firstOrNull { it.name == profile.protocol }
            if (protocol == null || !protocol.implemented) {
                fail("Profile '${profile.id}' uses an unsupported protocol '${profile.protocol}'.")
            }
            checkText("profile URL", profile.baseUrl, MAX_URL, allowBlank = false)
            try {
                EndpointUrl.parseBaseUrl(profile.baseUrl, profile.allowInsecureHttp)
            } catch (e: Exception) {
                fail("Profile '${profile.id}' has an invalid Base URL: ${e.message}")
            }
            if (profile.timeoutSeconds !in 1..600) {
                fail("Profile '${profile.id}' has an out-of-range timeout.")
            }
            if (profile.customHeaders.size > MAX_HEADERS) {
                fail("Profile '${profile.id}' has too many custom headers.")
            }
            for ((key, value) in profile.customHeaders) {
                checkHeaderName(profile.id, key)
                if (value.length > MAX_HEADER_VALUE || value.any { it.isISOControl() || it == '\r' || it == '\n' }) {
                    fail("Profile '${profile.id}' has an invalid value for custom header '$key'.")
                }
            }
            profile.defaultModelId?.let { checkOptionalId("default model id", it) }
            requireTimestamp("profile created_at", profile.createdAt)
            requireTimestamp("profile updated_at", profile.updatedAt)
        }

        val modelKeys = HashSet<Pair<String, String>>()
        for (model in data.models) {
            checkId("model profile id", model.profileId, MAX_ID)
            if (model.profileId !in profileIds) {
                fail("Model '${model.modelId}' refers to missing profile '${model.profileId}'.")
            }
            checkId("model id", model.modelId, MAX_ID)
            if (!modelKeys.add(model.profileId to model.modelId)) {
                fail("Duplicate model '${model.modelId}' for profile '${model.profileId}'.")
            }
            model.displayName?.let { checkText("model display name", it, MAX_NAME) }
            model.contextWindow?.let { if (it <= 0) fail("Model '${model.modelId}' has an invalid context window.") }
            model.maxOutputTokens?.let { if (it <= 0) fail("Model '${model.modelId}' has invalid output limits.") }
            model.capabilitiesJson?.let { checkText("model capabilities", it, MAX_META) }
            if (ModelSource.entries.none { it.name == model.source }) {
                fail("Model '${model.modelId}' has unknown source '${model.source}'.")
            }
            requireTimestamp("model updated_at", model.updatedAt)
        }

        val conversationIds = HashSet<String>()
        for (conversation in data.conversations) {
            checkId("conversation id", conversation.id, MAX_ID)
            if (!conversationIds.add(conversation.id)) {
                fail("Duplicate conversation id '${conversation.id}'.")
            }
            checkText("conversation title", conversation.title, MAX_TITLE)
            conversation.profileId?.let { checkOptionalId("conversation profile id", it) }
            conversation.modelId?.let { checkOptionalId("conversation model id", it) }
            conversation.activeLeafId?.let { checkOptionalId("active leaf id", it) }
            requireTimestamp("conversation created_at", conversation.createdAt)
            requireTimestamp("conversation updated_at", conversation.updatedAt)
        }

        val messagesById = HashMap<String, BackupMessage>()
        for (message in data.messages) {
            checkId("message id", message.id, MAX_ID)
            if (messagesById.put(message.id, message) != null) {
                fail("Duplicate message id '${message.id}'.")
            }
            checkId("message conversation id", message.conversationId, MAX_ID)
            if (message.conversationId !in conversationIds) {
                fail("Message '${message.id}' refers to missing conversation '${message.conversationId}'.")
            }
            message.parentId?.let { checkOptionalId("message parent id", it) }
            if (Role.entries.none { it.name == message.role }) {
                fail("Message '${message.id}' has unknown role '${message.role}'.")
            }
            if (MessageStatus.entries.none { it.name == message.status }) {
                fail("Message '${message.id}' has unknown status '${message.status}'.")
            }
            checkText("message content", message.content, MAX_CONTENT)
            message.reasoningContent?.let { checkText("message reasoning", it, MAX_REASONING) }
            message.modelId?.let { checkOptionalId("message model id", it) }
            message.profileId?.let { checkOptionalId("message profile id", it) }
            message.finishReason?.let { checkText("finish reason", it, MAX_NAME) }
            message.errorInfo?.let { checkText("error info", it, MAX_META) }
            message.usage?.let {
                if (document.schemaVersion < 6 && it.latency != null) {
                    fail("Precise latency diagnostics require backup schema 6.")
                }
                validateUsage(message.id, it)
            }
            requireTimestamp("message created_at", message.createdAt)
            requireTimestamp("message updated_at", message.updatedAt)
        }

        for (message in data.messages) {
            val parentId = message.parentId ?: continue
            val parent = messagesById[parentId]
                ?: fail("Message '${message.id}' refers to missing parent '$parentId'.")
            if (parent.conversationId != message.conversationId) {
                fail("Message '${message.id}' has a parent in another conversation.")
            }
            if (parentId == message.id) fail("Message '${message.id}' is its own parent.")
        }
        checkParentCycles(messagesById)

        for (conversation in data.conversations) {
            val leaf = conversation.activeLeafId ?: continue
            val message = messagesById[leaf]
                ?: fail("Conversation '${conversation.id}' has a missing active leaf '$leaf'.")
            if (message.conversationId != conversation.id) {
                fail("Conversation '${conversation.id}' has an active leaf from another conversation.")
            }
        }

        validateSettings(data.settings, profileIds, conversationIds)
        validateMemories(data.memories, data.memoryTombstones)
        for (memory in data.memories) {
            if (memory.scope == MemoryScope.CONVERSATION.name && memory.scopeId !in conversationIds) {
                fail("Memory scope refers to a missing conversation.")
            }
            for (source in memory.sources) {
                if (source.conversationId !in conversationIds || (source.messageId != null &&
                    messagesById[source.messageId]?.conversationId != source.conversationId)) {
                    fail("Memory source does not match the referenced conversation and message.")
                }
            }
        }
    }

    private fun validateUsage(messageId: String, usage: BackupUsage) {
        if (usage == BackupUsage()) fail("Message '$messageId' has usage without any measurements.")
        val counts = listOfNotNull(
            usage.promptTokens,
            usage.completionTokens,
            usage.totalTokens,
            usage.reasoningTokens,
            usage.cachedTokens,
            usage.estimatedPromptTokens,
        )
        if (counts.any { it < 0 }) fail("Message '$messageId' has negative token usage.")
        val times = listOfNotNull(
            usage.firstSseMs,
            usage.firstTokenMs,
            usage.renderLatencyMs,
            usage.dnsMs,
            usage.connectMs,
            usage.tlsMs,
            usage.requestBodyMs,
            usage.responseHeadersMs,
            usage.upstreamMs,
        )
        if (times.any { it < 0L }) fail("Message '$messageId' has negative timing measurements.")
        if (usage.latency?.valid() == false) fail("Backup contains invalid latency diagnostics.")
        // Estimate minus provider count is inherently signed; only the
        // floating-point representation must be finite.
        if (usage.promptDeltaPercent?.isFinite() == false) {
            fail("Message '$messageId' has non-finite estimate error.")
        }
        usage.protocol?.let { checkText("usage protocol", it, MAX_NAME) }
        usage.channel?.let { checkText("usage channel", it, MAX_NAME) }
        usage.sessionFingerprint?.let { checkText("usage session fingerprint", it, MAX_NAME) }
        usage.responseIdPrefix?.let { checkText("usage response id prefix", it, MAX_NAME) }
    }

    /** Import and export must enforce the same credential gate as manual memory writes. */
    private fun validateMemoryContent(label: String, content: String) {
        checkText(label, content, MemoryPolicy.MAX_CONTENT_CHARS, allowBlank = false)
        if (MemoryPolicy.containsCredential(MemoryPolicy.normalizeContent(content))) {
            // Deliberately exclude the content, id and any matching value from
            // diagnostics: a rejected backup must not leak that credential.
            fail("Backup $label contains a possible credential. Remove it before using this backup.")
        }
    }

    private fun validateMemories(
        memories: List<BackupMemory>,
        tombstones: List<BackupMemoryTombstone>,
    ) {
        checkCount("memories", memories.size, MAX_MEMORIES)
        val memoryIds = HashSet<String>()
        var sourceCount = 0
        var versionCount = 0
        for (memory in memories) {
            checkId("memory id", memory.id, MAX_ID)
            if (!memoryIds.add(memory.id)) fail("Duplicate memory id '${memory.id}'.")
            val scope = MemoryScope.entries.firstOrNull { it.name == memory.scope }
                ?: fail("Memory '${memory.id}' has unknown scope '${memory.scope}'.")
            if (scope == MemoryScope.GLOBAL) {
                if (memory.scopeId.isNotEmpty()) {
                    fail("Global memory '${memory.id}' must not have a scope id.")
                }
            } else {
                checkId("memory scope id", memory.scopeId, MemoryPolicy.MAX_SCOPE_ID_CHARS)
            }
            if (MemoryCategory.entries.none { it.name == memory.category }) {
                fail("Memory '${memory.id}' has unknown category '${memory.category}'.")
            }
            if (MemorySensitivity.entries.none { it.name == memory.sensitivity }) {
                fail("Memory '${memory.id}' has unknown sensitivity '${memory.sensitivity}'.")
            }
            if (MemoryStatus.entries.none { it.name == memory.status }) {
                fail("Memory '${memory.id}' has unknown status '${memory.status}'.")
            }
            validateMemoryContent("memory content", memory.content)
            if (!memory.confidence.isFinite() || memory.confidence !in 0.0..1.0) {
                fail("Memory '${memory.id}' has an out-of-range confidence.")
            }
            if (memory.importance !in MemoryPolicy.MIN_IMPORTANCE..MemoryPolicy.MAX_IMPORTANCE) {
                fail("Memory '${memory.id}' has an out-of-range importance.")
            }
            if (memory.version < 1) fail("Memory '${memory.id}' has an invalid version.")
            requireTimestamp("memory created_at", memory.createdAt)
            requireTimestamp("memory updated_at", memory.updatedAt)
            memory.lastAccessedAt?.let { requireTimestamp("memory last_accessed_at", it) }
            memory.validUntil?.let { requireTimestamp("memory valid_until", it) }
            memory.embeddingReference?.let {
                checkText("memory embedding reference", it, MAX_META, allowBlank = false)
            }

            sourceCount += memory.sources.size
            if (sourceCount > MAX_MEMORY_SOURCES) {
                fail("Too many memory sources in the backup (limit $MAX_MEMORY_SOURCES).")
            }
            val sourceKeys = HashSet<Pair<String, String?>>()
            for (source in memory.sources) {
                checkId("memory source conversation id", source.conversationId, MAX_ID)
                source.messageId?.let { checkId("memory source message id", it, MAX_ID) }
                if (!sourceKeys.add(source.conversationId to source.messageId)) {
                    fail("Memory '${memory.id}' has a duplicate source.")
                }
            }

            versionCount += memory.versions.size
            if (versionCount > MAX_MEMORY_VERSIONS) {
                fail("Too many memory versions in the backup (limit $MAX_MEMORY_VERSIONS).")
            }
            val versionNumbers = HashSet<Int>()
            for (version in memory.versions) {
                if (version.version < 1) {
                    fail("Memory '${memory.id}' has an invalid stored version.")
                }
                if (!versionNumbers.add(version.version)) {
                    fail("Memory '${memory.id}' has duplicate stored version ${version.version}.")
                }
                if (MemoryCategory.entries.none { it.name == version.category }) {
                    fail("Memory '${memory.id}' version ${version.version} has an unknown category.")
                }
                if (MemoryStatus.entries.none { it.name == version.status }) {
                    fail("Memory '${memory.id}' version ${version.version} has an unknown status.")
                }
                validateMemoryContent("memory version content", version.content)
                requireTimestamp("memory version changed_at", version.changedAt)
                version.reason?.let { checkText("memory version reason", it, MAX_META) }
            }
        }

        checkCount("memory tombstones", tombstones.size, MAX_MEMORY_TOMBSTONES)
        val tombstoneIds = HashSet<String>()
        for (tombstone in tombstones) {
            checkId("tombstone memory id", tombstone.memoryId, MAX_ID)
            if (!tombstoneIds.add(tombstone.memoryId)) {
                fail("Duplicate memory tombstone '${tombstone.memoryId}'.")
            }
            if (tombstone.contentHash.length != 64 || tombstone.contentHash.any { it !in "0123456789abcdef" }) {
                fail("Memory tombstone '${tombstone.memoryId}' has an invalid content hash.")
            }
            requireTimestamp("memory tombstone deleted_at", tombstone.deletedAt)
        }
    }

    private fun validateSettings(
        settings: BackupSettings,
        profileIds: Set<String>,
        conversationIds: Set<String>,
    ) {
        if (ThemeMode.entries.none { it.name == settings.themeMode }) {
            fail("Unknown theme mode '${settings.themeMode}'.")
        }
        settings.defaultProfileId?.let {
            checkOptionalId("default profile id", it)
            if (it !in profileIds) fail("Default profile '$it' is not included in this backup.")
        }
        if (SearchAdapter.entries.none { it.name == settings.searchAdapter }) {
            fail("Unknown search adapter '${settings.searchAdapter}'.")
        }
        if (!SearchAdapter.fromStored(settings.searchAdapter).acceptsEndpoint(
                settings.searchEndpoint, settings.searchAllowInsecureHttp,
            )
        ) fail("Invalid anonymous search destination.")
        checkText("search endpoint", settings.searchEndpoint, MAX_URL, allowBlank = false)
        try {
            SearchEndpoint.normalize(settings.searchEndpoint, settings.searchAllowInsecureHttp)
        } catch (e: IllegalArgumentException) {
            fail("Invalid search endpoint: ${e.message}")
        }
        if (settings.searchMaxResults !in 1..SearchAdapter.fromStored(settings.searchAdapter).resultLimit) fail("Search result count is out of range.")
        if (settings.searchTimeoutSeconds !in 5..60) fail("Search timeout is out of range.")
        for ((scope, budget) in settings.memoryBudgets) {
            if (MemoryScope.entries.none { it.name == scope }) {
                fail("Unknown memory budget scope '$scope'.")
            }
            if (budget.maxItems !in MemoryBudget.MIN_ITEMS..MemoryBudget.MAX_ITEMS) {
                fail("Memory item budget is out of range.")
            }
            if (budget.maxTokens !in MemoryBudget.MIN_TOKENS..MemoryBudget.MAX_TOKENS) {
                fail("Memory token budget is out of range.")
            }
        }
        for ((conversationId, mode) in settings.searchModes) {
            checkId("search mode conversation id", conversationId, MAX_ID)
            if (conversationId !in conversationIds) {
                fail("Search mode refers to missing conversation '$conversationId'.")
            }
            if (SearchMode.entries.none { it.name == mode }) fail("Unknown search mode '$mode'.")
        }
        for ((id, encoded) in settings.generationParams) {
            if (id !in conversationIds || encoded.length > 4096) fail("Invalid conversation generation settings.")
            val params = try {
                json.decodeFromString(com.lightchat.app.model.GenerationParams.serializer(), encoded)
            } catch (_: IllegalArgumentException) {
                fail("Invalid conversation generation settings.")
            }
            if (params.temperature?.let { it !in 0.0..2.0 } == true ||
                params.topP?.let { it !in 0.0..1.0 } == true ||
                listOfNotNull(params.maxOutputTokens, params.contextLimit, params.maxMessages).any { it <= 0 }) {
                fail("Generation settings are outside the supported range.")
            }
        }
        for ((conversationId, level) in settings.thinkingLevels) {
            checkId("thinking level conversation id", conversationId, MAX_ID)
            if (conversationId !in conversationIds) {
                fail("Thinking level refers to missing conversation '$conversationId'.")
            }
            if (ThinkingLevel.entries.none { it.name == level }) fail("Unknown thinking level '$level'.")
        }
        settings.lastConversationId?.let {
            checkOptionalId("last conversation id", it)
            if (it !in conversationIds) {
                fail("Last conversation '$it' is not included in this backup.")
            }
        }
    }

    private fun checkParentCycles(messagesById: Map<String, BackupMessage>) {
        val state = HashMap<String, Int>()
        for (id in messagesById.keys) {
            if (state[id] == 2) continue
            val trail = ArrayList<String>()
            var current: String? = id
            while (current != null) {
                when (state[current]) {
                    1 -> fail("Message parent links contain a cycle at '$current'.")
                    2 -> break
                    else -> {
                        state[current] = 1
                        trail.add(current)
                        current = messagesById.getValue(current).parentId
                    }
                }
            }
            for (visited in trail) state[visited] = 2
        }
    }

    private fun checkCount(label: String, value: Int, max: Int) {
        if (value > max) fail("Too many $label in the backup (limit $max).")
    }

    private fun checkId(label: String, value: String, max: Int) {
        if (value.isBlank() || value != value.trim() || value.length > max || value.any { it.isISOControl() }) {
            fail("Invalid $label.")
        }
    }

    private fun checkOptionalId(label: String, value: String) {
        if (value.isEmpty()) fail("Invalid $label.")
        checkId(label, value, MAX_ID)
    }

    private fun checkText(label: String, value: String, max: Int, allowBlank: Boolean = true) {
        if (!allowBlank && value.isBlank()) fail("$label must not be blank.")
        if (value.length > max) fail("$label is too long.")
        if (value.any { it == '\u0000' }) fail("$label contains an invalid character.")
    }

    private fun checkHeaderName(profileId: String, name: String) {
        if (
            name.isBlank() ||
            name.length > MAX_HEADER_NAME ||
            name.any { it.isWhitespace() || it.isISOControl() || it == ':' }
        ) {
            fail("Profile '$profileId' has an invalid custom header name.")
        }
    }

    private fun requireTimestamp(label: String, value: Long) {
        if (value < 0L) fail("$label must not be negative.")
    }

    private fun checkByteSize(text: String) {
        if (text.toByteArray(Charsets.UTF_8).size > MAX_BACKUP_BYTES) {
            fail("The backup file is larger than ${MAX_BACKUP_BYTES / (1024 * 1024)} MB.")
        }
    }

    private fun fail(message: String): Nothing = throw BackupFormatException(message)
}
