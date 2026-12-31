package com.lightchat.app.data.backup

import com.lightchat.app.model.RequestLatency
import com.lightchat.app.model.TokenUsage
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The portable LightChat backup document.
 *
 * Schema 1 predates long-term memories and has no memory fields. Schema 2
 * adds manual memories (with source links and version history) and memory
 * tombstones while staying readable from schema 1 files. Schema 3 adds the
 * optional memory `pinned` flag (older files default to unpinned). Schema 4
 * adds per-scope memory retrieval budgets in settings (older files default to
 * 6 items / 700 tokens per scope). Schema 5 preserves the optional usage
 * measurements already stored with each chat message, including estimates
 * and timings when server token counts are unavailable. Schema 6 adds optional,
 * bounded per-attempt and presentation timing. Secrets are deliberately
 * not part of this schema: there is no API key, search credential, Keystore
 * blob, attachment body or authentication token field anywhere.
 */
@Serializable
data class BackupDocument(
    @SerialName("format") val format: String,
    @SerialName("schema_version") val schemaVersion: Int,
    @SerialName("exported_at") val exportedAt: Long,
    @SerialName("attachments_included") val attachmentsIncluded: Boolean,
    @SerialName("data") val data: BackupData,
) {
    companion object {
        const val FORMAT = "lightchat-backup"
        const val SCHEMA_VERSION = 6
    }
}

@Serializable
data class BackupData(
    @SerialName("profiles") val profiles: List<BackupProfile>,
    @SerialName("models") val models: List<BackupModel>,
    @SerialName("conversations") val conversations: List<BackupConversation>,
    @SerialName("messages") val messages: List<BackupMessage>,
    @SerialName("settings") val settings: BackupSettings,
    @SerialName("memories") val memories: List<BackupMemory> = emptyList(),
    @SerialName("memory_tombstones") val memoryTombstones: List<BackupMemoryTombstone> = emptyList(),
)

@Serializable
data class BackupProfile(
    @SerialName("id") val id: String,
    @SerialName("name") val name: String,
    @SerialName("protocol") val protocol: String,
    @SerialName("base_url") val baseUrl: String,
    @SerialName("allow_insecure_http") val allowInsecureHttp: Boolean,
    @SerialName("custom_headers") val customHeaders: Map<String, String>,
    @SerialName("default_model_id") val defaultModelId: String?,
    @SerialName("timeout_seconds") val timeoutSeconds: Int,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("updated_at") val updatedAt: Long,
)

@Serializable
data class BackupModel(
    @SerialName("profile_id") val profileId: String,
    @SerialName("model_id") val modelId: String,
    @SerialName("display_name") val displayName: String?,
    @SerialName("context_window") val contextWindow: Int?,
    @SerialName("max_output_tokens") val maxOutputTokens: Int?,
    @SerialName("capabilities_json") val capabilitiesJson: String?,
    @SerialName("source") val source: String,
    @SerialName("updated_at") val updatedAt: Long,
)

@Serializable
data class BackupConversation(
    @SerialName("id") val id: String,
    @SerialName("title") val title: String,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("updated_at") val updatedAt: Long,
    @SerialName("active_leaf_id") val activeLeafId: String?,
    @SerialName("profile_id") val profileId: String?,
    @SerialName("model_id") val modelId: String?,
)

@Serializable
data class BackupMessage(
    @SerialName("id") val id: String,
    @SerialName("conversation_id") val conversationId: String,
    @SerialName("parent_id") val parentId: String?,
    @SerialName("role") val role: String,
    @SerialName("content") val content: String,
    @SerialName("reasoning_content") val reasoningContent: String?,
    @SerialName("model_id") val modelId: String?,
    @SerialName("profile_id") val profileId: String?,
    @SerialName("status") val status: String,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("updated_at") val updatedAt: Long,
    @SerialName("usage") val usage: BackupUsage? = null,
    @SerialName("finish_reason") val finishReason: String?,
    @SerialName("error_info") val errorInfo: String?,
)

/**
 * The first four counters are the legacy backup contract. Every other
 * measurement is optional and omitted when unknown to avoid inflating large
 * backups with nulls. A measured zero (or false flag) is not unknown.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class BackupUsage(
    @SerialName("prompt_tokens") val promptTokens: Int? = null,
    @SerialName("completion_tokens") val completionTokens: Int? = null,
    @SerialName("total_tokens") val totalTokens: Int? = null,
    @SerialName("reasoning_tokens") val reasoningTokens: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("first_sse_ms") val firstSseMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("first_token_ms") val firstTokenMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("render_latency_ms") val renderLatencyMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("dns_ms") val dnsMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("connect_ms") val connectMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("tls_ms") val tlsMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("request_body_ms") val requestBodyMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("response_headers_ms") val responseHeadersMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("tools_enabled") val toolsEnabled: Boolean? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("search_attempted") val searchAttempted: Boolean? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("has_images") val hasImages: Boolean? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("protocol") val protocol: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("cached_tokens") val cachedTokens: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("channel") val channel: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("session_fingerprint") val sessionFingerprint: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("response_id_prefix") val responseIdPrefix: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("upstream_ms") val upstreamMs: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("estimated_prompt_tokens") val estimatedPromptTokens: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("prompt_delta_tokens") val promptDeltaTokens: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("prompt_delta_percent") val promptDeltaPercent: Double? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("latency") val latency: RequestLatency? = null,
) {
    /** Restore the exact measurements without substituting estimates for actual counts. */
    internal fun toTokenUsage(): TokenUsage = TokenUsage(
        promptTokens = promptTokens,
        completionTokens = completionTokens,
        totalTokens = totalTokens,
        reasoningTokens = reasoningTokens,
        firstSseMs = firstSseMs,
        firstTokenMs = firstTokenMs,
        renderLatencyMs = renderLatencyMs,
        dnsMs = dnsMs,
        connectMs = connectMs,
        tlsMs = tlsMs,
        requestBodyMs = requestBodyMs,
        responseHeadersMs = responseHeadersMs,
        toolsEnabled = toolsEnabled,
        searchAttempted = searchAttempted,
        hasImages = hasImages,
        protocol = protocol,
        cachedTokens = cachedTokens,
        channel = channel,
        sessionFingerprint = sessionFingerprint,
        responseIdPrefix = responseIdPrefix,
        upstreamMs = upstreamMs,
        estimatedPromptTokens = estimatedPromptTokens,
        promptDeltaTokens = promptDeltaTokens,
        promptDeltaPercent = promptDeltaPercent,
        latency = latency,
    )

    companion object {
        /** Export the same usage value as the local usage_json column stores. */
        internal fun fromTokenUsage(usage: TokenUsage): BackupUsage = BackupUsage(
            promptTokens = usage.promptTokens,
            completionTokens = usage.completionTokens,
            totalTokens = usage.totalTokens,
            reasoningTokens = usage.reasoningTokens,
            firstSseMs = usage.firstSseMs,
            firstTokenMs = usage.firstTokenMs,
            renderLatencyMs = usage.renderLatencyMs,
            dnsMs = usage.dnsMs,
            connectMs = usage.connectMs,
            tlsMs = usage.tlsMs,
            requestBodyMs = usage.requestBodyMs,
            responseHeadersMs = usage.responseHeadersMs,
            toolsEnabled = usage.toolsEnabled,
            searchAttempted = usage.searchAttempted,
            hasImages = usage.hasImages,
            protocol = usage.protocol,
            cachedTokens = usage.cachedTokens,
            channel = usage.channel,
            sessionFingerprint = usage.sessionFingerprint,
            responseIdPrefix = usage.responseIdPrefix,
            upstreamMs = usage.upstreamMs,
            estimatedPromptTokens = usage.estimatedPromptTokens,
            promptDeltaTokens = usage.promptDeltaTokens,
            promptDeltaPercent = usage.promptDeltaPercent,
            latency = usage.latency,
        )
    }
}

@Serializable
data class BackupSettings(
    @SerialName("theme_mode") val themeMode: String,
    @SerialName("default_profile_id") val defaultProfileId: String?,
    @SerialName("search_adapter") val searchAdapter: String,
    @SerialName("search_endpoint") val searchEndpoint: String,
    @SerialName("search_allow_insecure_http") val searchAllowInsecureHttp: Boolean,
    @SerialName("search_max_results") val searchMaxResults: Int,
    @SerialName("search_timeout_seconds") val searchTimeoutSeconds: Int,
    @SerialName("search_modes") val searchModes: Map<String, String>,
    @SerialName("thinking_levels") val thinkingLevels: Map<String, String>,
    @SerialName("last_conversation_id") val lastConversationId: String?,
    @SerialName("generation_params") val generationParams: Map<String, String> = emptyMap(),
    @SerialName("memory_budgets") val memoryBudgets: Map<String, BackupMemoryBudget> = emptyMap(),
)

@Serializable
data class BackupMemoryBudget(
    @SerialName("max_items") val maxItems: Int,
    @SerialName("max_tokens") val maxTokens: Int,
)

/** One long-term memory, including its provenance links and stored versions. */
@Serializable
data class BackupMemory(
    @SerialName("id") val id: String,
    @SerialName("scope") val scope: String,
    @SerialName("scope_id") val scopeId: String,
    @SerialName("category") val category: String,
    @SerialName("content") val content: String,
    @SerialName("confidence") val confidence: Double,
    @SerialName("importance") val importance: Int,
    @SerialName("sensitivity") val sensitivity: String,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("updated_at") val updatedAt: Long,
    @SerialName("last_accessed_at") val lastAccessedAt: Long? = null,
    @SerialName("valid_until") val validUntil: Long? = null,
    @SerialName("version") val version: Int,
    @SerialName("status") val status: String,
    @SerialName("embedding_reference") val embeddingReference: String? = null,
    @SerialName("sources") val sources: List<BackupMemorySource> = emptyList(),
    @SerialName("versions") val versions: List<BackupMemoryVersion> = emptyList(),
    @SerialName("pinned") val pinned: Boolean = false,
)

@Serializable
data class BackupMemorySource(
    @SerialName("conversation_id") val conversationId: String,
    @SerialName("message_id") val messageId: String? = null,
)

@Serializable
data class BackupMemoryVersion(
    @SerialName("version") val version: Int,
    @SerialName("content") val content: String,
    @SerialName("category") val category: String,
    @SerialName("status") val status: String,
    @SerialName("changed_at") val changedAt: Long,
    @SerialName("reason") val reason: String? = null,
)

@Serializable
data class BackupMemoryTombstone(
    @SerialName("memory_id") val memoryId: String,
    @SerialName("content_hash") val contentHash: String,
    @SerialName("deleted_at") val deletedAt: Long,
)
