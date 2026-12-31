package com.lightchat.app.data.db

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.Attachment
import com.lightchat.app.model.Conversation
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.ModelInfo
import com.lightchat.app.model.ModelSource
import com.lightchat.app.model.RequestLatency
import com.lightchat.app.model.Role
import com.lightchat.app.model.TokenUsage
import com.lightchat.app.network.RemoteModel
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Pure-JVM data mapping and codecs shared by the SQLite repositories.
 *
 * This file deliberately has no Android imports so mapping, JSON handling and
 * merge rules can be unit tested on a host JVM.
 */

/** JSON codecs for the JSON columns (`custom_headers`, `usage_json`). */
object JsonCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    /**
     * Encodes custom headers as a JSON object. Blank names are dropped and the
     * keys are sorted so unchanged headers produce byte-identical output.
     */
    fun encodeHeaders(headers: Map<String, String>): String {
        val encoded = buildJsonObject {
            headers.entries
                .filter { it.key.isNotBlank() }
                .sortedBy { it.key }
                .forEach { (name, value) -> put(name, value) }
        }
        return json.encodeToString(JsonElement.serializer(), encoded)
    }

    /**
     * Decodes the `custom_headers` column into a map.
     *
     * Tolerant by design: NULL/blank, malformed JSON, non-object JSON, nested
     * objects/arrays and JSON nulls are ignored instead of throwing. Primitive
     * numbers/booleans are coerced with their literal text, because headers are
     * stored as strings anyway. Blank header names are dropped.
     */
    fun decodeHeaders(encoded: String?): Map<String, String> {
        val obj = parseObject(encoded) ?: return emptyMap()
        val headers = LinkedHashMap<String, String>()
        for ((name, value) in obj) {
            if (name.isBlank()) continue
            if (value is JsonNull || value !is JsonPrimitive) continue
            headers[name] = value.content
        }
        return headers
    }

    /**
     * Encodes token usage with camelCase keys. A null usage, or one with every
     * counter missing, is stored as SQL NULL.
     */
    fun encodeUsage(usage: TokenUsage?): String? {
        if (usage == null) return null
        if (
            usage.promptTokens == null &&
            usage.completionTokens == null &&
            usage.totalTokens == null &&
            usage.reasoningTokens == null &&
            usage.firstSseMs == null &&
            usage.firstTokenMs == null &&
            usage.renderLatencyMs == null &&
            usage.dnsMs == null &&
            usage.connectMs == null &&
            usage.tlsMs == null &&
            usage.requestBodyMs == null &&
            usage.responseHeadersMs == null &&
            usage.toolsEnabled == null &&
            usage.searchAttempted == null &&
            usage.memoryLookups == null && usage.memoryProposals == null &&
            usage.hasImages == null &&
            usage.protocol == null &&
            usage.cachedTokens == null &&
            usage.channel == null &&
            usage.sessionFingerprint == null &&
            usage.responseIdPrefix == null &&
            usage.upstreamMs == null &&
            usage.estimatedPromptTokens == null &&
            usage.promptDeltaTokens == null &&
            usage.promptDeltaPercent == null &&
            usage.latency?.valid() != true
        ) {
            return null
        }
        val encoded = buildJsonObject {
            usage.promptTokens?.let { put("promptTokens", it) }
            usage.completionTokens?.let { put("completionTokens", it) }
            usage.totalTokens?.let { put("totalTokens", it) }
            usage.reasoningTokens?.let { put("reasoningTokens", it) }
            usage.firstSseMs?.let { put("firstSseMs", it) }
            usage.firstTokenMs?.let { put("firstTokenMs", it) }
            usage.renderLatencyMs?.let { put("renderLatencyMs", it) }
            usage.dnsMs?.let { put("dnsMs", it) }
            usage.connectMs?.let { put("connectMs", it) }
            usage.tlsMs?.let { put("tlsMs", it) }
            usage.requestBodyMs?.let { put("requestBodyMs", it) }
            usage.responseHeadersMs?.let { put("responseHeadersMs", it) }
            usage.toolsEnabled?.let { put("toolsEnabled", it) }
            usage.searchAttempted?.let { put("searchAttempted", it) }
            usage.memoryLookups?.let { put("memoryLookups", it) }
            usage.memoryProposals?.let { put("memoryProposals", it) }
            usage.hasImages?.let { put("hasImages", it) }
            usage.protocol?.let { put("protocol", it) }
            usage.cachedTokens?.let { put("cachedTokens", it) }
            usage.channel?.let { put("channel", it) }
            usage.sessionFingerprint?.let { put("sessionFingerprint", it) }
            usage.responseIdPrefix?.let { put("responseIdPrefix", it) }
            usage.upstreamMs?.let { put("upstreamMs", it) }
            usage.estimatedPromptTokens?.let { put("estimatedPromptTokens", it) }
            usage.promptDeltaTokens?.let { put("promptDeltaTokens", it) }
            usage.promptDeltaPercent?.let { put("promptDeltaPercent", it) }
            usage.latency?.takeIf { it.valid() }?.let { put("latency", json.encodeToJsonElement(RequestLatency.serializer(), it)) }
        }
        return json.encodeToString(JsonElement.serializer(), encoded)
    }

    /**
     * Decodes token usage. Accepts both camelCase keys written by [encodeUsage]
     * and snake_case keys (`prompt_tokens` ...) in case another writer produced
     * the column. Malformed JSON or an object without any known counter yields
     * null; unknown keys are ignored.
     */
    fun decodeUsage(encoded: String?): TokenUsage? {
        val obj = parseObject(encoded) ?: return null
        val usage = TokenUsage(
            promptTokens = obj.intValue("promptTokens", "prompt_tokens"),
            completionTokens = obj.intValue("completionTokens", "completion_tokens"),
            totalTokens = obj.intValue("totalTokens", "total_tokens"),
            reasoningTokens = obj.intValue("reasoningTokens", "reasoning_tokens"),
            firstSseMs = obj.longValue("firstSseMs", "first_sse_ms"),
            firstTokenMs = obj.longValue("firstTokenMs", "first_token_ms"),
            renderLatencyMs = obj.longValue("renderLatencyMs", "render_latency_ms"),
            dnsMs = obj.longValue("dnsMs", "dns_ms"),
            connectMs = obj.longValue("connectMs", "connect_ms"),
            tlsMs = obj.longValue("tlsMs", "tls_ms"),
            requestBodyMs = obj.longValue("requestBodyMs", "request_body_ms"),
            responseHeadersMs = obj.longValue("responseHeadersMs", "response_headers_ms"),
            toolsEnabled = obj.booleanValue("toolsEnabled", "tools_enabled"),
            searchAttempted = obj.booleanValue("searchAttempted", "search_attempted"),
            memoryLookups = obj.intValue("memoryLookups")?.takeIf { it in 0..2 },
            memoryProposals = obj.intValue("memoryProposals")?.takeIf { it in 0..1 },
            hasImages = obj.booleanValue("hasImages", "has_images"),
            protocol = obj.stringValue("protocol"),
            cachedTokens = obj.intValue("cachedTokens", "cached_tokens"),
            channel = obj.stringValue("channel"),
            sessionFingerprint = obj.stringValue("sessionFingerprint", "session_fingerprint"),
            responseIdPrefix = obj.stringValue("responseIdPrefix", "response_id_prefix"),
            upstreamMs = obj.longValue("upstreamMs", "upstream_ms"),
            estimatedPromptTokens = obj.intValue("estimatedPromptTokens", "estimated_prompt_tokens"),
            promptDeltaTokens = obj.intValue("promptDeltaTokens", "prompt_delta_tokens"),
            promptDeltaPercent = obj.doubleValue("promptDeltaPercent", "prompt_delta_percent"),
            latency = obj["latency"]?.let { raw ->
                runCatching { json.decodeFromJsonElement(RequestLatency.serializer(), raw) }.getOrNull()
                    ?.takeIf { it.valid() }
            },
        )
        if (
            usage.promptTokens == null &&
            usage.completionTokens == null &&
            usage.totalTokens == null &&
            usage.reasoningTokens == null &&
            usage.firstSseMs == null &&
            usage.firstTokenMs == null &&
            usage.renderLatencyMs == null &&
            usage.dnsMs == null &&
            usage.connectMs == null &&
            usage.tlsMs == null &&
            usage.requestBodyMs == null &&
            usage.responseHeadersMs == null &&
            usage.toolsEnabled == null &&
            usage.searchAttempted == null &&
            usage.memoryLookups == null && usage.memoryProposals == null &&
            usage.hasImages == null &&
            usage.protocol == null &&
            usage.cachedTokens == null &&
            usage.channel == null &&
            usage.sessionFingerprint == null &&
            usage.responseIdPrefix == null &&
            usage.upstreamMs == null &&
            usage.estimatedPromptTokens == null &&
            usage.promptDeltaTokens == null &&
            usage.promptDeltaPercent == null &&
            usage.latency?.valid() != true
        ) {
            return null
        }
        return usage
    }

    /**
     * Encodes the ordered attachment ids of a message as a JSON array of
     * strings. Blank ids are dropped and duplicates collapsed so the stored
     * value is deterministic; an empty list is stored as `[]`.
     */
    fun encodeAttachmentIds(ids: List<String>): String {
        val clean = ids.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        val array = buildJsonArray {
            clean.forEach { add(JsonPrimitive(it)) }
        }
        return json.encodeToString(JsonElement.serializer(), array)
    }

    /**
     * Decodes the `attachment_ids` JSON column. Tolerant like the other JSON
     * columns: NULL/blank, malformed JSON and non-array values yield an empty
     * list; non-string elements are skipped and blank/duplicate ids dropped.
     */
    fun decodeAttachmentIds(encoded: String?): List<String> {
        if (encoded.isNullOrBlank()) return emptyList()
        val array = try {
            json.decodeFromString(JsonElement.serializer(), encoded) as? JsonArray
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        } ?: return emptyList()
        return array.asSequence()
            .filterIsInstance<JsonPrimitive>()
            .filter { it.isString }
            .map { it.content.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
    }

    private fun parseObject(encoded: String?): JsonObject? {
        if (encoded.isNullOrBlank()) return null
        return try {
            json.decodeFromString(JsonElement.serializer(), encoded) as? JsonObject
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun JsonObject.intValue(vararg keys: String): Int? {
        for (key in keys) {
            val primitive = this[key] as? JsonPrimitive ?: continue
            if (primitive is JsonNull) continue
            primitive.content.toIntOrNull()?.let { return it }
        }
        return null
    }

    private fun JsonObject.longValue(vararg keys: String): Long? {
        for (key in keys) {
            val primitive = this[key] as? JsonPrimitive ?: continue
            if (primitive is JsonNull) continue
            primitive.content.toLongOrNull()?.let { return it }
        }
        return null
    }

    private fun JsonObject.booleanValue(vararg keys: String): Boolean? {
        for (key in keys) {
            val primitive = this[key] as? JsonPrimitive ?: continue
            if (primitive is JsonNull) continue
            when (primitive.content) {
                "true" -> return true
                "false" -> return false
            }
        }
        return null
    }

    private fun JsonObject.stringValue(vararg keys: String): String? {
        for (key in keys) {
            val primitive = this[key] as? JsonPrimitive ?: continue
            if (primitive is JsonNull) continue
            return primitive.content
        }
        return null
    }

    private fun JsonObject.doubleValue(vararg keys: String): Double? {
        for (key in keys) {
            val primitive = this[key] as? JsonPrimitive ?: continue
            if (primitive is JsonNull) continue
            primitive.content.toDoubleOrNull()?.let { return it }
        }
        return null
    }
}

/** Raw `api_profiles` row. [apiKeyCiphertext] is the only representation of the key. */
data class ApiProfileRecord(
    val id: String,
    val name: String,
    val protocol: String,
    val baseUrl: String,
    val apiKeyCiphertext: String? = null,
    val allowInsecureHttp: Boolean = false,
    val customHeadersJson: String = "{}",
    val defaultModelId: String? = null,
    val timeoutSeconds: Int = 60,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

/** Raw `models` row. [source] is a [ModelSource] name. */
data class ModelRecord(
    val profileId: String,
    val modelId: String,
    val displayName: String? = null,
    val contextWindow: Int? = null,
    val maxOutputTokens: Int? = null,
    val capabilitiesJson: String? = null,
    val source: String = ModelSource.MANUAL.name,
    val updatedAt: Long = 0L,
)

/** Raw `conversations` row. */
data class ConversationRecord(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val activeLeafId: String? = null,
    val profileId: String? = null,
    val modelId: String? = null,
)

/** Raw `message_nodes` row. [role]/[status] are enum names; [usageJson] is a JSON object or NULL. */
data class MessageRecord(
    val id: String,
    val conversationId: String,
    val role: String,
    val content: String,
    val status: String,
    val createdAt: Long,
    val updatedAt: Long,
    val parentId: String? = null,
    val reasoningContent: String? = null,
    val modelId: String? = null,
    val profileId: String? = null,
    val usageJson: String? = null,
    val finishReason: String? = null,
    val errorInfo: String? = null,
    val attachmentIdsJson: String = "[]",
)

/** Raw `attachments` row: image metadata only, never image bytes. */
data class AttachmentRecord(
    val id: String,
    val conversationId: String,
    val messageId: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val localPath: String,
    val createdAt: Long,
)

/** Normalisation rules for values crossing the storage boundary. */
object Normalization {
    /** Trims an optional identifier and turns blank into null. */
    fun optionalId(value: String?): String? = value?.trim()?.takeIf { it.isNotEmpty() }

    /** Model identifiers are stored trimmed; blank ids are never persisted. */
    fun modelId(value: String?): String? = value?.trim()?.takeIf { it.isNotEmpty() }

    /** Display names keep their text, but blank names are stored as NULL. */
    fun displayName(value: String?): String? = value?.takeIf { it.isNotBlank() }
}

/** Row <-> domain mapping. Unknown stored enum names fall back to safe values. */
object RecordMapping {
    /**
     * Maps a profile row to the domain type. [apiKey] must be supplied only by
     * the network-facing path after decryption; metadata reads leave it null.
     * `hasApiKey` reflects whether ciphertext is actually stored.
     */
    fun toApiProfile(record: ApiProfileRecord, apiKey: String? = null): ApiProfile {
        val hasApiKey = !record.apiKeyCiphertext.isNullOrBlank()
        return ApiProfile(
            id = record.id,
            name = record.name,
            protocol = ApiProtocol.fromStoredName(record.protocol),
            baseUrl = record.baseUrl,
            apiKey = if (hasApiKey) apiKey else null,
            hasApiKey = hasApiKey,
            allowInsecureHttp = record.allowInsecureHttp,
            customHeaders = JsonCodec.decodeHeaders(record.customHeadersJson),
            defaultModelId = Normalization.modelId(record.defaultModelId),
            timeoutSeconds = record.timeoutSeconds,
            createdAt = record.createdAt,
            updatedAt = record.updatedAt,
        )
    }

    /** Builds the row to persist for a profile. Caller supplies the resolved ciphertext and timestamps. */
    fun toApiProfileRecord(
        profile: ApiProfile,
        id: String,
        apiKeyCiphertext: String?,
        createdAt: Long,
        updatedAt: Long,
    ): ApiProfileRecord = ApiProfileRecord(
        id = id,
        name = profile.name,
        protocol = profile.protocol.name,
        baseUrl = profile.baseUrl,
        apiKeyCiphertext = apiKeyCiphertext?.takeIf { it.isNotBlank() },
        allowInsecureHttp = profile.allowInsecureHttp,
        customHeadersJson = JsonCodec.encodeHeaders(profile.customHeaders),
        defaultModelId = Normalization.modelId(profile.defaultModelId),
        timeoutSeconds = profile.timeoutSeconds,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    fun toModelInfo(record: ModelRecord): ModelInfo = ModelInfo(
        profileId = record.profileId,
        modelId = record.modelId,
        displayName = record.displayName,
        source = ModelSource.entries.firstOrNull { it.name == record.source } ?: ModelSource.MANUAL,
        capabilitiesJson = record.capabilitiesJson,
        contextWindow = record.contextWindow,
        maxOutputTokens = record.maxOutputTokens,
    )

    /** Builds the row to persist for a saved (manual or fetched) model. */
    fun toModelRecord(model: ModelInfo, now: Long): ModelRecord = ModelRecord(
        profileId = model.profileId.trim(),
        modelId = model.modelId.trim(),
        displayName = Normalization.displayName(model.displayName),
        contextWindow = model.contextWindow,
        maxOutputTokens = model.maxOutputTokens,
        capabilitiesJson = model.capabilitiesJson?.takeIf { it.isNotBlank() },
        source = model.source.name,
        updatedAt = now,
    )

    fun toConversation(record: ConversationRecord): Conversation = Conversation(
        id = record.id,
        title = record.title,
        createdAt = record.createdAt,
        updatedAt = record.updatedAt,
        activeLeafId = record.activeLeafId,
        profileId = record.profileId,
        modelId = record.modelId,
    )

    fun toConversationRecord(conversation: Conversation): ConversationRecord = ConversationRecord(
        id = conversation.id,
        title = conversation.title,
        createdAt = conversation.createdAt,
        updatedAt = conversation.updatedAt,
        activeLeafId = conversation.activeLeafId,
        profileId = conversation.profileId,
        modelId = conversation.modelId,
    )

    /**
     * Maps a message row. Unknown roles fall back to USER; unknown statuses fall
     * back to INTERRUPTED so a future/unknown partial row is never presented as
     * a completed answer. A malformed usage JSON becomes null.
     */
    fun toMessageNode(record: MessageRecord): MessageNode = MessageNode(
        id = record.id,
        conversationId = record.conversationId,
        parentId = record.parentId,
        role = Role.entries.firstOrNull { it.name == record.role } ?: Role.USER,
        content = record.content,
        reasoningContent = record.reasoningContent,
        modelId = record.modelId,
        profileId = record.profileId,
        status = MessageStatus.entries.firstOrNull { it.name == record.status }
            ?: MessageStatus.INTERRUPTED,
        createdAt = record.createdAt,
        updatedAt = record.updatedAt,
        usage = JsonCodec.decodeUsage(record.usageJson),
        finishReason = record.finishReason,
        errorInfo = record.errorInfo,
        attachmentIds = JsonCodec.decodeAttachmentIds(record.attachmentIdsJson),
    )

    fun toMessageRecord(message: MessageNode): MessageRecord = MessageRecord(
        id = message.id,
        conversationId = message.conversationId,
        role = message.role.name,
        content = message.content,
        status = message.status.name,
        createdAt = message.createdAt,
        updatedAt = message.updatedAt,
        parentId = message.parentId,
        reasoningContent = message.reasoningContent,
        modelId = message.modelId,
        profileId = message.profileId,
        usageJson = JsonCodec.encodeUsage(message.usage),
        finishReason = message.finishReason,
        errorInfo = message.errorInfo,
        attachmentIdsJson = JsonCodec.encodeAttachmentIds(message.attachmentIds),
    )

    fun toAttachment(record: AttachmentRecord): Attachment = Attachment(
        id = record.id,
        conversationId = record.conversationId,
        messageId = record.messageId,
        displayName = record.displayName,
        mimeType = record.mimeType,
        sizeBytes = record.sizeBytes,
        localPath = record.localPath,
        createdAt = record.createdAt,
    )

    fun toAttachmentRecord(attachment: Attachment): AttachmentRecord = AttachmentRecord(
        id = attachment.id,
        conversationId = attachment.conversationId,
        messageId = attachment.messageId,
        displayName = attachment.displayName,
        mimeType = attachment.mimeType,
        sizeBytes = attachment.sizeBytes,
        localPath = attachment.localPath,
        createdAt = attachment.createdAt,
    )
}

/**
 * Decides what happens to the stored API-key ciphertext on save.
 *
 * Rules (contract v0.1):
 * - a non-null `newApiKey` replaces the stored key (it also wins over
 *   `clearApiKey`, so a key supplied by the caller is never silently dropped);
 *   callers translate a blank input field into `null` themselves;
 * - otherwise `clearApiKey` removes the stored key;
 * - otherwise the existing ciphertext is kept. `null` means "unchanged".
 *
 * `encrypt` is injected so this can be unit tested without the Keystore.
 */
object ApiKeyPolicy {
    fun resolveCiphertext(
        existingCiphertext: String?,
        newApiKey: String?,
        clearApiKey: Boolean,
        encrypt: (String) -> String,
    ): String? = when {
        newApiKey != null -> encrypt(newApiKey)
        clearApiKey -> null
        else -> existingCiphertext?.takeIf { it.isNotBlank() }
    }
}

/**
 * Rules for the `models` table.
 *
 * - A profile's non-blank default model id is mirrored as a MANUAL row when no
 *   row exists for that (profile, model) yet (an existing REMOTE row is kept).
 * - `saveFetchedModels` deletes only REMOTE rows and inserts deduplicated remote
 *   models; ids that already have a MANUAL row are skipped so the manual row is
 *   preserved untouched.
 */
object ModelMerge {
    /** The MANUAL row that should exist for a profile's default model, or null when blank. */
    fun manualDefaultRecord(profileId: String, defaultModelId: String?, now: Long): ModelRecord? {
        val modelId = Normalization.modelId(defaultModelId) ?: return null
        return ModelRecord(
            profileId = profileId,
            modelId = modelId,
            displayName = null,
            contextWindow = null,
            maxOutputTokens = null,
            capabilitiesJson = null,
            source = ModelSource.MANUAL.name,
            updatedAt = now,
        )
    }

    /**
     * Collapses duplicate remote model ids while keeping first-seen order.
     * Blank ids are dropped and ids are trimmed. For duplicates, the first
     * non-blank display name wins.
     */
    fun dedupeRemote(models: List<RemoteModel>): List<RemoteModel> {
        val collapsed = LinkedHashMap<String, RemoteModel>()
        for (model in models) {
            val id = model.id.trim()
            if (id.isEmpty()) continue
            val displayName = Normalization.displayName(model.displayName)
            val previous = collapsed[id]
            collapsed[id] = if (previous == null) {
                model.copy(
                    id = id,
                    displayName = displayName,
                    capabilitiesJson = model.capabilitiesJson?.takeIf { it.isNotBlank() },
                )
            } else {
                previous.copy(
                    displayName = previous.displayName ?: displayName,
                    contextWindow = previous.contextWindow ?: model.contextWindow,
                    maxOutputTokens = previous.maxOutputTokens ?: model.maxOutputTokens,
                    capabilitiesJson = previous.capabilitiesJson
                        ?: model.capabilitiesJson?.takeIf { it.isNotBlank() },
                )
            }
        }
        return collapsed.values.toList()
    }

    /**
     * Rows to insert for fetched models: REMOTE rows for the deduplicated list,
     * minus ids that already have a MANUAL row ([manualModelIds]).
     */
    fun remoteRecords(
        profileId: String,
        models: List<RemoteModel>,
        now: Long,
        manualModelIds: Set<String>,
    ): List<ModelRecord> = dedupeRemote(models)
        .asSequence()
        .filter { it.id !in manualModelIds }
        .map { model ->
            ModelRecord(
                profileId = profileId,
                modelId = model.id,
                displayName = model.displayName,
                contextWindow = model.contextWindow,
                maxOutputTokens = model.maxOutputTokens,
                capabilitiesJson = model.capabilitiesJson?.takeIf { it.isNotBlank() },
                source = ModelSource.REMOTE.name,
                updatedAt = now,
            )
        }
        .toList()
}

/**
 * Conversation timestamp rules. Writing a message bumps the owning
 * conversation's `updated_at`; the bump never goes backwards relative to the
 * message's own updated timestamp.
 */
object ConversationTimestamps {
    fun afterMessageWrite(now: Long, messageUpdatedAt: Long): Long = maxOf(now, messageUpdatedAt)
}
