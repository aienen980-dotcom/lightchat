package com.lightchat.app.model

/** Wire adapter used by the local search client. Stored by enum name. */
enum class SearchAdapter(
    val label: String,
    val defaultEndpoint: String,
    val requiresKey: Boolean,
) {
    AGGREGATE(
        label = "Aggregate search",
        defaultEndpoint = "https://api.mwmbl.org/api/v2/search/",
        requiresKey = false,
    ),
    FREE(
        label = "Free search",
        defaultEndpoint = "https://api.mwmbl.org/api/v2/search/",
        requiresKey = false,
    ),
    MWMBL(
        label = "Mwmbl",
        defaultEndpoint = FREE.defaultEndpoint,
        requiresKey = false,
    ),
    TAVILY(
        label = "Tavily",
        defaultEndpoint = "https://api.tavily.com/search",
        requiresKey = true,
    ),
    BRAVE(
        label = "Brave Search",
        defaultEndpoint = "https://api.search.brave.com/res/v1/web/search",
        requiresKey = true,
    ),
    DEEPSEEK(
        label = "DeepSeek Search",
        defaultEndpoint = "https://api.deepseek.com/v1/tools/search",
        requiresKey = true,
    ),
    BING(
        label = "Bing (RSS)",
        defaultEndpoint = "https://www.bing.com/search",
        requiresKey = false,
    ),
    SEARXNG(
        label = "SearXNG",
        defaultEndpoint = "https://searx.be/search",
        requiresKey = false,
    ),
    EXA(
        label = "Exa",
        defaultEndpoint = "https://api.exa.ai/search",
        requiresKey = true,
    ),
    CUSTOM_JSON(
        label = "Custom JSON",
        defaultEndpoint = "",
        requiresKey = false,
    ),
    ;

    // The anonymous modes have different recipient sets. Never infer
    // multi-source consent from a matching endpoint or an old Bing setting.
    val resultLimit: Int get() = if (this == DEEPSEEK || this == BING || fixedAnonymous) 30 else 8
    val fixedAnonymous: Boolean get() = this == FREE || this == MWMBL || this == AGGREGATE

    fun acceptsEndpoint(endpoint: String, allowHttp: Boolean): Boolean =
        !fixedAnonymous || (!allowHttp && endpoint == defaultEndpoint)

    companion object {
        fun fromStored(value: String?): SearchAdapter =
            entries.firstOrNull { it.name == value } ?: TAVILY
    }
}

/** How a conversation uses web search. Stored by enum name. */
enum class SearchMode(val label: String) {
    AUTO("Auto"),
    ON("Always on"),
    OFF("Off"),
}

/**
 * Effective search settings. [hasApiKey] only says whether an encrypted key is
 * stored; the key itself is deliberately not carried in the UI state.
 */
data class SearchSettings(
    val adapter: SearchAdapter = SearchAdapter.TAVILY,
    val endpoint: String = SearchAdapter.TAVILY.defaultEndpoint,
    val hasApiKey: Boolean = false,
    val apiKeyUnreadable: Boolean = false,
    val endpointValid: Boolean = true,
    val allowInsecureHttp: Boolean = false,
    val maxResults: Int = 5,
    val timeoutSeconds: Int = 15,
    val aggregate: AggregateOptions = AggregateOptions(),
) {
    val isConfigured: Boolean
        get() = endpoint.isNotBlank() && endpointValid && adapter.acceptsEndpoint(endpoint, allowInsecureHttp) &&
            (!adapter.requiresKey || hasApiKey) && (!adapter.fixedAnonymous || !hasApiKey)
}

/** A blank key can be reused only for the same adapter and endpoint origin. */
data class SearchSettingsDraft(
    val adapter: SearchAdapter,
    val endpoint: String,
    val apiKey: String? = null,
    val clearApiKey: Boolean = false,
    val allowInsecureHttp: Boolean = false,
    val maxResults: Int = 5,
    val timeoutSeconds: Int = 15,
    val aggregate: AggregateOptions = AggregateOptions(),
) {
    // Drafts can hold plaintext credentials while the form is being saved.
    override fun toString(): String = "SearchSettingsDraft(redacted)"
}

/** Explicit local grants. Not transferred with backup data. */
data class AggregateOptions(
    val searx: String? = null,
    val bing: Boolean = false,
    val pages: Boolean = false,
) {
    override fun toString() = "AggregateOptions(redacted)"
}

data class SearchResult(
    val title: String,
    val url: String,
    val snippet: String,
    val publishedAt: String? = null,
    val language: String? = null,
    val score: Double? = null,
    val authority: Int? = null,
    val bodyExcerpt: String? = null,
    val updatedAt: String? = null,
    // Local-only contiguous article text. Clear before returning results.
    val sourceExcerpt: String? = null,
    val excerptFromFeed: Boolean = false,
)

enum class SearchErrorKind {
    NOT_CONFIGURED,
    INVALID_ENDPOINT,
    UNAUTHORIZED,
    INSUFFICIENT_BALANCE,
    RATE_LIMITED,
    NETWORK,
    TIMEOUT,
    BAD_RESPONSE,
    RESPONSE_TOO_LARGE,
    LOCAL_COMPATIBILITY,
}

data class SearchChannel(
    val name: String,
    val kept: Int,
    val error: SearchErrorKind? = null,
    val cutoff: Boolean = false,
    val httpCode: Int? = null,
) {
    fun wire() = name + "=" + when {
        cutoff -> "skipped_slow"
        error != null -> error.name.lowercase() + (httpCode?.let { "(http_$it)" } ?: "")
        kept == 0 -> "empty"
        else -> "ok($kept)"
    }
}

class SearchException(
    message: String,
    val kind: SearchErrorKind,
    val channels: List<SearchChannel> = emptyList(),
    val httpCode: Int? = null,
    val retryAfterPresent: Boolean = false,
) : Exception(message)
