package com.lightchat.app.data

import com.lightchat.app.data.security.SecretCipher
import com.lightchat.app.data.security.SecretCipherException
import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.AggregateOptions
import com.lightchat.app.model.SearchSettings
import com.lightchat.app.model.SearchSettingsDraft
import com.lightchat.app.network.search.SearchEndpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl

/**
 * One immutable request configuration. It is intentionally not UI state or a
 * data class whose generated toString would expose the plaintext credential.
 */
internal class SearchRequestSettings(
    val settings: SearchSettings,
    val apiKey: String?,
) {
    override fun toString(): String = "SearchRequestSettings(redacted)"
}

/**
 * Stores search settings with an authenticated origin-bound credential.
 * Pre-binding legacy ciphertext is not trusted for any destination: the old
 * implementation allowed endpoints to change without re-entering the key.
 */
class SearchSettingsRepository(
    private val preferences: AppPreferences,
    private val cipher: SecretCipher,
) {
    suspend fun load(): SearchSettings = withContext(Dispatchers.IO) {
        loadBlocking(preferences.readSearchState()).settings
    }

    /** Obtain settings and their matching credential in a single storage snapshot. */
    internal suspend fun loadForRequest(): SearchRequestSettings = withContext(Dispatchers.IO) {
        loadBlocking(preferences.readSearchState())
    }

    /** Removes both credential slots; provider/endpoint choices stay in place. */
    suspend fun clearApiKey(): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            preferences.updateSearchState { previous ->
                previous.copy(legacyEncryptedApiKey = null, boundEncryptedApiKey = null) to Unit
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun save(draft: SearchSettingsDraft): Result<SearchSettings> = withContext(Dispatchers.IO) {
        try {
            Result.success(saveBlocking(draft))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun loadBlocking(raw: SearchPreferenceState): SearchRequestSettings {
        val adapter = SearchAdapter.fromStored(raw.adapter)
        val endpoint = migrateLegacyEndpoint(adapter, raw.endpoint) ?: adapter.defaultEndpoint
        val allowInsecure = raw.allowInsecureHttp ?: false
        val url = SearchEndpoint.validOrNull(endpoint, allowInsecure)
            ?.takeIf { adapter.acceptsEndpoint(endpoint, allowInsecure) }
        val key = if (url != null && !adapter.fixedAnonymous && raw.adapter == adapter.name) {
            decryptBound(raw.boundEncryptedApiKey, adapter, url)
        } else {
            null
        }
        val hasStoredCredential = !raw.legacyEncryptedApiKey.isNullOrBlank() ||
            !raw.boundEncryptedApiKey.isNullOrBlank()
        return SearchRequestSettings(
            settings = SearchSettings(
                aggregate = if (adapter == SearchAdapter.AGGREGATE) raw.aggregate.copy(
                    searx = raw.aggregate.searx?.let(SearchEndpoint::aggregateEndpoint),
                ) else AggregateOptions(),
                adapter = adapter,
                endpoint = endpoint,
                hasApiKey = key != null,
                apiKeyUnreadable = hasStoredCredential && key == null,
                endpointValid = url != null,
                allowInsecureHttp = allowInsecure,
                maxResults = (raw.maxResults ?: DEFAULT_RESULTS).coerceIn(MIN_RESULTS, adapter.resultLimit),
                timeoutSeconds = (raw.timeoutSeconds ?: DEFAULT_TIMEOUT_SECONDS)
                    .coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS),
            ),
            apiKey = key,
        )
    }

    private fun saveBlocking(draft: SearchSettingsDraft): SearchSettings {
        require(draft.adapter == SearchAdapter.AGGREGATE || draft.aggregate == AggregateOptions())
        draft.aggregate.searx?.let { require(SearchEndpoint.aggregateEndpoint(it) == it) }
        val endpoint = SearchEndpoint.normalize(
            migrateLegacyEndpoint(draft.adapter, draft.endpoint) ?: draft.endpoint,
            draft.allowInsecureHttp,
        )
        require(draft.adapter.acceptsEndpoint(endpoint, draft.allowInsecureHttp))
        require(!draft.adapter.fixedAnonymous || draft.apiKey.isNullOrBlank())
        val url = checkNotNull(SearchEndpoint.validOrNull(endpoint, draft.allowInsecureHttp))
        require(draft.maxResults in MIN_RESULTS..draft.adapter.resultLimit) {
            "Result count must be between $MIN_RESULTS and ${draft.adapter.resultLimit}."
        }
        require(draft.timeoutSeconds in MIN_TIMEOUT_SECONDS..MAX_TIMEOUT_SECONDS) {
            "Timeout must be between $MIN_TIMEOUT_SECONDS and $MAX_TIMEOUT_SECONDS seconds."
        }

        return preferences.updateSearchState { previous ->
            val previousAdapter = SearchAdapter.fromStored(previous.adapter)
            val previousEndpoint = migrateLegacyEndpoint(previousAdapter, previous.endpoint)
                ?: previousAdapter.defaultEndpoint
            val sameBinding = previous.adapter == draft.adapter.name && SearchEndpoint.sameOrigin(
                previousEndpoint, previous.allowInsecureHttp ?: false, endpoint, draft.allowInsecureHttp,
            )
            var boundKey = previous.boundEncryptedApiKey.takeIf { sameBinding }
            var legacyKey = previous.legacyEncryptedApiKey.takeIf { sameBinding }
            if (draft.clearApiKey || draft.adapter.fixedAnonymous) {
                boundKey = null
                legacyKey = null
            } else {
                val typedKey = draft.apiKey?.trim().orEmpty()
                if (typedKey.isNotEmpty()) {
                    require(typedKey.length <= MAX_KEY_LENGTH) { "API key is too long." }
                    require(typedKey.none { it.isISOControl() }) { "API key contains invalid characters." }
                    require(typedKey.none { it.isWhitespace() }) { "API key must not contain spaces." }
                    boundKey = encryptBound(draft.adapter, url, typedKey)
                    legacyKey = null
                }
            }

            // Only a decryptable envelope with the exact destination identity
            // can authorize a request; never treat the legacy ciphertext as a key.
            val usable = decryptBound(boundKey, draft.adapter, url) != null
            require(!draft.adapter.requiresKey || usable) {
                "${draft.adapter.label} requires an API key."
            }
            val next = SearchPreferenceState(
                adapter = draft.adapter.name,
                endpoint = endpoint,
                allowInsecureHttp = draft.allowInsecureHttp,
                aggregate = draft.aggregate,
                maxResults = draft.maxResults,
                timeoutSeconds = draft.timeoutSeconds,
                legacyEncryptedApiKey = legacyKey,
                boundEncryptedApiKey = boundKey,
            )
            next to SearchSettings(
                adapter = draft.adapter,
                endpoint = endpoint,
                hasApiKey = usable,
                apiKeyUnreadable = (!boundKey.isNullOrBlank() || !legacyKey.isNullOrBlank()) && !usable,
                endpointValid = true,
                allowInsecureHttp = draft.allowInsecureHttp,
                aggregate = draft.aggregate,
                maxResults = draft.maxResults,
                timeoutSeconds = draft.timeoutSeconds,
            )
        }
    }

    private fun encryptBound(adapter: SearchAdapter, url: HttpUrl, key: String): String = try {
        cipher.encrypt(
            json.encodeToString(
                BoundSearchCredential(
                    version = BOUND_FORMAT,
                    adapter = adapter.name,
                    scheme = url.scheme,
                    host = url.host,
                    port = url.port,
                    apiKey = key,
                ),
            ),
        )
    } catch (_: SecretCipherException) {
        // Never attach a cause whose diagnostic might expose credential material.
        throw IllegalStateException("Could not securely store the API key. Try again.")
    }

    private fun decryptBound(blob: String?, adapter: SearchAdapter, url: HttpUrl): String? {
        if (blob.isNullOrBlank()) return null
        return try {
            val plaintext = cipher.decrypt(blob)
            if (plaintext.length > MAX_ENVELOPE_CHARS) return null
            val envelope = json.decodeFromString<BoundSearchCredential>(plaintext)
            if (envelope.version != BOUND_FORMAT ||
                envelope.adapter != adapter.name ||
                envelope.scheme != url.scheme ||
                envelope.host != url.host ||
                envelope.port != url.port
            ) {
                null
            } else {
                envelope.apiKey.takeIf { value ->
                    value.isNotBlank() && value.length <= MAX_KEY_LENGTH &&
                        value.none { it.isWhitespace() || it.isISOControl() }
                }
            }
        } catch (_: SecretCipherException) {
            null
        } catch (_: SerializationException) {
            // Parser diagnostics may contain the decrypted plaintext.
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** This envelope is wholly encrypted with the existing authenticated SecretCipher. */
    @Serializable
    private class BoundSearchCredential(
        val version: Int,
        val adapter: String,
        val scheme: String,
        val host: String,
        val port: Int,
        val apiKey: String,
    ) {
        override fun toString(): String = "BoundSearchCredential(redacted)"
    }

    companion object {
        const val MIN_RESULTS = 1
        const val MAX_RESULTS = 8
        const val MIN_TIMEOUT_SECONDS = 5
        const val MAX_TIMEOUT_SECONDS = 60
        private const val DEFAULT_RESULTS = 5
        private const val DEFAULT_TIMEOUT_SECONDS = 15
        private const val MAX_KEY_LENGTH = 4096
        private const val MAX_ENVELOPE_CHARS = MAX_KEY_LENGTH * 6 + 1024
        private const val BOUND_FORMAT = 1
        private val json = Json { ignoreUnknownKeys = false }
        private val LEGACY_BING_ENDPOINTS = setOf(
            "https://api.microsoft.ai/v3/search/web",
            "https://api.microsoftol.com/v3/search/web",
        )

        /** Old Web IQ endpoints require a paid key and are no longer used by the free Bing adapter. */
        private fun migrateLegacyEndpoint(adapter: SearchAdapter, endpoint: String?): String? {
            if (endpoint.isNullOrBlank()) return endpoint
            if (adapter != SearchAdapter.BING) return endpoint
            return endpoint.trim().trimEnd('/').takeIf { it !in LEGACY_BING_ENDPOINTS } ?: adapter.defaultEndpoint
        }
    }
}
