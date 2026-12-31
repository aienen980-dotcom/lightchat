package com.lightchat.app.ui.chat

import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.SearchSettings
import com.lightchat.app.network.search.SearchEndpoint
import okhttp3.HttpUrl

/**
 * Snapshot of the non-secret recipient actually authorized when web search
 * was offered. The tool round may never select a newly configured service.
 */
internal class SearchDestinationGrant private constructor(
    private val adapter: SearchAdapter,
    private val aggregate: com.lightchat.app.model.AggregateOptions,
    // Gateways may route separate recipients by path or query on the same host.
    private val endpoint: HttpUrl,
    private val hadCredential: Boolean,
) {
    fun permits(actual: SearchSettings?): Boolean {
        if (actual == null || !actual.isConfigured || actual.apiKeyUnreadable ||
            actual.adapter != adapter || actual.aggregate != aggregate || actual.hasApiKey != hadCredential
        ) return false
        val url = SearchEndpoint.validOrNull(actual.endpoint, actual.allowInsecureHttp) ?: return false
        return url == endpoint
    }

    override fun toString(): String = "SearchDestinationGrant(redacted)"

    companion object {
        fun capture(settings: SearchSettings?): SearchDestinationGrant? {
            if (settings == null || !settings.isConfigured || settings.apiKeyUnreadable) return null
            val url = SearchEndpoint.validOrNull(settings.endpoint, settings.allowInsecureHttp) ?: return null
            return SearchDestinationGrant(settings.adapter, settings.aggregate, url, settings.hasApiKey)
        }
    }
}
