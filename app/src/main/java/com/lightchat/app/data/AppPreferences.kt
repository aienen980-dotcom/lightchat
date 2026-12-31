package com.lightchat.app.data

import android.content.Context
import com.lightchat.app.model.AggregateOptions
import com.lightchat.app.model.GenerationParams
import com.lightchat.app.model.MemoryBudget
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.SearchMode
import com.lightchat.app.model.ThemeMode
import com.lightchat.app.model.ThinkingLevel
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale

/**
 * Raw, non-secret preference values used by backup export and rollback.
 * API-key ciphertext is included only so an interrupted restore can put back
 * exactly what the user had before; it is never exported.
 */
data class PreferencesSnapshot(
    val themeMode: String?,
    val defaultProfileId: String?,
    val lastConversationId: String?,
    val searchAdapter: String?,
    val searchEndpoint: String?,
    val searchAllowInsecureHttp: Boolean,
    val searchMaxResults: Int?,
    val searchTimeoutSeconds: Int?,
    val searchEncryptedApiKey: String?,
    val searchModes: Map<String, String>,
    val thinkingLevels: Map<String, String>,
    val generationParams: Map<String, String> = emptyMap(),
    val memoryBudgets: Map<String, MemoryBudget> = emptyMap(),
    /** The authenticated, origin-bound credential; rollback only, never exported. */
    val searchBoundEncryptedApiKey: String? = null,
    val aggregate: AggregateOptions = AggregateOptions(),
) {
    override fun toString(): String = "PreferencesSnapshot(redacted)"
}

/** One coherent search configuration, including only encrypted credential material. */
internal data class SearchPreferenceState(
    val adapter: String?,
    val endpoint: String?,
    val allowInsecureHttp: Boolean?,
    val maxResults: Int?,
    val timeoutSeconds: Int?,
    val legacyEncryptedApiKey: String?,
    val boundEncryptedApiKey: String?,
    val aggregate: AggregateOptions = AggregateOptions(),
) {
    override fun toString(): String = "SearchPreferenceState(redacted)"
}

/**
 * Non-sensitive app preferences and encrypted search credentials.
 * Plaintext API keys never live here.
 */
internal enum class GenerationWriteResult { SAVED, FAILED_RESTORED, UNCONFIRMED }

class AppPreferences(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val generationLock = Any()
    private data class PreviousGeneration(val raw: String?, val known: Boolean)
    // SharedPreferences.commit can change its process-local value even if
    // disk persistence fails. Until a checked save succeeds, retain the last
    // known old value and block this conversation's new request admission.
    private val unconfirmedGeneration = HashMap<String, PreviousGeneration>()

    var themeMode: ThemeMode
        get() = runCatching {
            ThemeMode.valueOf(prefs.getString(KEY_THEME, ThemeMode.SYSTEM.name)!!)
        }.getOrDefault(ThemeMode.SYSTEM)
        set(value) {
            prefs.edit().putString(KEY_THEME, value.name).apply()
        }

    var defaultProfileId: String?
        get() = prefs.getString(KEY_DEFAULT_PROFILE, null)
        set(value) {
            prefs.edit().apply {
                if (value == null) remove(KEY_DEFAULT_PROFILE) else putString(KEY_DEFAULT_PROFILE, value)
            }.apply()
        }

    /**
     * Conversation that was on screen when the app last ran, so a cold start
     * can reopen it. Only a row id: never an API key or message content. A
     * missing or deleted id is treated as absent by the chat ViewModel.
     */
    var lastConversationId: String?
        get() = prefs.getString(KEY_LAST_CONVERSATION, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().apply {
                if (value.isNullOrBlank()) remove(KEY_LAST_CONVERSATION) else putString(KEY_LAST_CONVERSATION, value)
            }.apply()
        }

    private fun readAggregate(all: Map<String, *>) = AggregateOptions(
        all[AGGREGATE_SEARX] as? String, all[AGGREGATE_BING] == true, all[AGGREGATE_PAGES] == true,
    )

    private fun android.content.SharedPreferences.Editor.putAggregate(options: AggregateOptions) {
        putString(AGGREGATE_SEARX, options.searx)
        if (options.bing) putBoolean(AGGREGATE_BING, true) else remove(AGGREGATE_BING)
        if (options.pages) putBoolean(AGGREGATE_PAGES, true) else remove(AGGREGATE_PAGES)
    }

    /** SharedPreferences.all is one snapshot; never combine getters from different saves. */
    internal fun readSearchState(): SearchPreferenceState {
        val all = prefs.all
        return SearchPreferenceState(
            aggregate = readAggregate(all),
            adapter = all[KEY_SEARCH_ADAPTER] as? String,
            endpoint = all[KEY_SEARCH_ENDPOINT] as? String,
            allowInsecureHttp = all[KEY_SEARCH_ALLOW_INSECURE] as? Boolean,
            maxResults = all[KEY_SEARCH_MAX_RESULTS] as? Int,
            timeoutSeconds = all[KEY_SEARCH_TIMEOUT_SECONDS] as? Int,
            legacyEncryptedApiKey = all[KEY_SEARCH_API_KEY] as? String,
            boundEncryptedApiKey = all[KEY_SEARCH_BOUND_API_KEY] as? String,
        )
    }

    /** Serialize read-modify-write with other search updates and backup restore. */
    internal fun <T> updateSearchState(
        transform: (SearchPreferenceState) -> Pair<SearchPreferenceState, T>,
    ): T = synchronized(SEARCH_SETTINGS_LOCK) {
        val previous = readSearchState()
        val (next, result) = transform(previous)
        val committed = try {
            commitSearchState(next)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        if (!committed) {
            // commit() can fail to persist after updating the in-memory map.
            // Best effort restore of the complete previous configuration.
            runCatching { commitSearchState(previous) }
            throw IllegalStateException("Could not save search settings. Try again.")
        }
        result
    }

    private fun commitSearchState(state: SearchPreferenceState): Boolean {
        val editor = prefs.edit()
            .putString(KEY_SEARCH_ADAPTER, state.adapter)
            .putString(KEY_SEARCH_ENDPOINT, state.endpoint)
            .putString(KEY_SEARCH_API_KEY, state.legacyEncryptedApiKey)
            .putString(KEY_SEARCH_BOUND_API_KEY, state.boundEncryptedApiKey)
        editor.putAggregate(state.aggregate)
        state.allowInsecureHttp?.let { editor.putBoolean(KEY_SEARCH_ALLOW_INSECURE, it) }
            ?: editor.remove(KEY_SEARCH_ALLOW_INSECURE)
        state.maxResults?.let { editor.putInt(KEY_SEARCH_MAX_RESULTS, it) }
            ?: editor.remove(KEY_SEARCH_MAX_RESULTS)
        state.timeoutSeconds?.let { editor.putInt(KEY_SEARCH_TIMEOUT_SECONDS, it) }
            ?: editor.remove(KEY_SEARCH_TIMEOUT_SECONDS)
        return editor.commit()
    }

    fun searchModeForConversation(conversationId: String): SearchMode =
        runCatching {
            prefs.getString(conversationSearchModeKey(conversationId), null)
                ?.let { SearchMode.valueOf(it) }
        }.getOrNull() ?: SearchMode.AUTO

    fun setSearchModeForConversation(conversationId: String, mode: SearchMode) {
        prefs.edit().apply {
            if (mode == SearchMode.AUTO) remove(conversationSearchModeKey(conversationId))
            else putString(conversationSearchModeKey(conversationId), mode.name)
        }.apply()
    }

    fun clearSearchModeForConversation(conversationId: String) {
        prefs.edit().remove(conversationSearchModeKey(conversationId)).apply()
    }

    private fun conversationSearchModeKey(conversationId: String): String =
        "$KEY_SEARCH_MODE_PREFIX$conversationId"

    fun thinkingLevelForConversation(conversationId: String): ThinkingLevel =
        ThinkingLevel.fromStoredName(prefs.getString(conversationThinkingLevelKey(conversationId), null))

    fun setThinkingLevelForConversation(conversationId: String, level: ThinkingLevel) {
        prefs.edit().apply {
            if (level == ThinkingLevel.AUTO) {
                remove(conversationThinkingLevelKey(conversationId))
            } else {
                putString(conversationThinkingLevelKey(conversationId), level.name)
            }
        }.apply()
    }

    fun clearThinkingLevelForConversation(conversationId: String) {
        prefs.edit().remove(conversationThinkingLevelKey(conversationId)).apply()
    }

    private fun conversationThinkingLevelKey(conversationId: String): String =
        "$KEY_THINKING_LEVEL_PREFIX$conversationId"

    fun generationForConversation(conversationId: String): GenerationParams = synchronized(generationLock) {
        val unconfirmed = unconfirmedGeneration[conversationId]
        val raw = if (unconfirmed != null) unconfirmed.raw else
            runCatching { prefs.getString(conversationGenerationKey(conversationId), null) }.getOrNull()
        decodeGeneration(raw)
    }

    private fun decodeGeneration(raw: String?): GenerationParams =
        raw?.let { runCatching { json.decodeFromString<GenerationParams>(it) }.getOrNull() }
            ?: GenerationParams()

    // Retained for existing preference callers. New chat setting admission
    // must use the checked commit below, rather than infer success from apply.
    fun setGenerationForConversation(conversationId: String, params: GenerationParams) {
        synchronized(generationLock) {
            prefs.edit().apply {
                if (params.isEmpty) {
                    remove(conversationGenerationKey(conversationId))
                } else {
                    putString(conversationGenerationKey(conversationId), json.encodeToString(params))
                }
            }.apply()
        }
    }

    internal fun hasUnconfirmedGeneration(conversationId: String): Boolean =
        synchronized(generationLock) { unconfirmedGeneration.containsKey(conversationId) }

    /**
     * Called off main under the actual save/admission lease. Do not acknowledge
     * a failed commit even if its new value is visible in memory. Only a
     * successful corrective commit plus readback proves restoration.
     */
    internal fun commitGenerationForConversation(
        conversationId: String, params: GenerationParams,
    ): GenerationWriteResult = synchronized(generationLock) {
        if (conversationId.isBlank()) return@synchronized GenerationWriteResult.UNCONFIRMED
        val key = conversationGenerationKey(conversationId)
        val previous = unconfirmedGeneration[conversationId] ?: try {
            PreviousGeneration(prefs.getString(key, null), true)
        } catch (_: Exception) {
            PreviousGeneration(null, false)
        }

        val raw = try {
            if (params.isEmpty) null else json.encodeToString(params)
        } catch (_: Exception) {
            return@synchronized if (previous.known && !unconfirmedGeneration.containsKey(conversationId)) {
                GenerationWriteResult.FAILED_RESTORED
            } else {
                unconfirmedGeneration[conversationId] = previous
                GenerationWriteResult.UNCONFIRMED
            }
        }
        if (commitGenerationRaw(key, raw)) {
            unconfirmedGeneration.remove(conversationId)
            return@synchronized GenerationWriteResult.SAVED
        }
        if (previous.known && commitGenerationRaw(key, previous.raw)) {
            unconfirmedGeneration.remove(conversationId)
            return@synchronized GenerationWriteResult.FAILED_RESTORED
        }
        unconfirmedGeneration[conversationId] = previous
        GenerationWriteResult.UNCONFIRMED
    }

    private fun commitGenerationRaw(key: String, raw: String?): Boolean = try {
        prefs.edit().apply {
            if (raw == null) remove(key) else putString(key, raw)
        }.commit() && prefs.getString(key, null) == raw
    } catch (_: Exception) {
        false
    }

    fun clearGenerationForConversation(conversationId: String) {
        synchronized(generationLock) {
            prefs.edit().remove(conversationGenerationKey(conversationId)).apply()
            unconfirmedGeneration.remove(conversationId)
        }
    }

    private fun conversationGenerationKey(conversationId: String): String =
        "$KEY_GENERATION_PREFIX$conversationId"

    fun memoryBudget(scope: MemoryScope): MemoryBudget = MemoryBudget(
        maxItems = prefs.getInt(memoryBudgetKey(scope, "items"), MemoryBudget.DEFAULT_MAX_ITEMS),
        maxTokens = prefs.getInt(memoryBudgetKey(scope, "tokens"), MemoryBudget.DEFAULT_MAX_TOKENS),
    ).clamped()

    fun setMemoryBudget(scope: MemoryScope, budget: MemoryBudget) {
        val clamped = budget.clamped()
        prefs.edit().apply {
            if (clamped.maxItems == MemoryBudget.DEFAULT_MAX_ITEMS) {
                remove(memoryBudgetKey(scope, "items"))
            } else {
                putInt(memoryBudgetKey(scope, "items"), clamped.maxItems)
            }
            if (clamped.maxTokens == MemoryBudget.DEFAULT_MAX_TOKENS) {
                remove(memoryBudgetKey(scope, "tokens"))
            } else {
                putInt(memoryBudgetKey(scope, "tokens"), clamped.maxTokens)
            }
        }.apply()
    }

    fun memoryBudgets(): Map<MemoryScope, MemoryBudget> =
        MemoryScope.entries.associateWith { memoryBudget(it) }

    private fun memoryBudgetKey(scope: MemoryScope, field: String): String =
        "$KEY_MEMORY_BUDGET_PREFIX${scope.name.lowercase(Locale.ROOT)}_$field"

    /** Reads every preference this app owns, without interpreting enum names. */
    fun snapshot(): PreferencesSnapshot {
        val (all, generation) = synchronized(generationLock) {
            val values = prefs.all
            val confirmed = stringMapWithPrefix(values, KEY_GENERATION_PREFIX).toMutableMap()
            for ((id, previous) in unconfirmedGeneration) {
                // Never export the uncertain volatile value as a saved setting.
                if (previous.known && previous.raw != null) confirmed[id] = previous.raw
                else confirmed.remove(id)
            }
            values to confirmed.toMap()
        }
        return PreferencesSnapshot(
            themeMode = all[KEY_THEME] as? String,
            defaultProfileId = all[KEY_DEFAULT_PROFILE] as? String,
            lastConversationId = all[KEY_LAST_CONVERSATION] as? String,
            aggregate = readAggregate(all),
            searchAdapter = all[KEY_SEARCH_ADAPTER] as? String,
            searchEndpoint = all[KEY_SEARCH_ENDPOINT] as? String,
            searchAllowInsecureHttp = all[KEY_SEARCH_ALLOW_INSECURE] as? Boolean ?: false,
            searchMaxResults = if (all.containsKey(KEY_SEARCH_MAX_RESULTS)) {
                all[KEY_SEARCH_MAX_RESULTS] as? Int
            } else {
                null
            },
            searchTimeoutSeconds = if (all.containsKey(KEY_SEARCH_TIMEOUT_SECONDS)) {
                all[KEY_SEARCH_TIMEOUT_SECONDS] as? Int
            } else {
                null
            },
            searchEncryptedApiKey = all[KEY_SEARCH_API_KEY] as? String,
            searchBoundEncryptedApiKey = all[KEY_SEARCH_BOUND_API_KEY] as? String,
            searchModes = stringMapWithPrefix(all, KEY_SEARCH_MODE_PREFIX),
            thinkingLevels = stringMapWithPrefix(all, KEY_THINKING_LEVEL_PREFIX),
            generationParams = generation,
            memoryBudgets = MemoryScope.entries.associate { scope ->
                scope.name to MemoryBudget(
                    maxItems = all[memoryBudgetKey(scope, "items")] as? Int ?: MemoryBudget.DEFAULT_MAX_ITEMS,
                    maxTokens = all[memoryBudgetKey(scope, "tokens")] as? Int ?: MemoryBudget.DEFAULT_MAX_TOKENS,
                ).clamped()
            },
        )
    }

    /**
     * Replaces every preference owned by this class in one commit. Used by the
     * overwrite restore path and to roll back if persistence fails.
     */
    fun restoreSnapshot(snapshot: PreferencesSnapshot): Boolean = synchronized(SEARCH_SETTINGS_LOCK) {
        synchronized(generationLock) {
            val editor = prefs.edit().clear()
            snapshot.themeMode?.let { editor.putString(KEY_THEME, it) }
            snapshot.defaultProfileId?.let { editor.putString(KEY_DEFAULT_PROFILE, it) }
            snapshot.lastConversationId?.let { editor.putString(KEY_LAST_CONVERSATION, it) }
            editor.putAggregate(snapshot.aggregate)
            snapshot.searchAdapter?.let { editor.putString(KEY_SEARCH_ADAPTER, it) }
            snapshot.searchEndpoint?.let { editor.putString(KEY_SEARCH_ENDPOINT, it) }
            editor.putBoolean(KEY_SEARCH_ALLOW_INSECURE, snapshot.searchAllowInsecureHttp)
            snapshot.searchMaxResults?.let { editor.putInt(KEY_SEARCH_MAX_RESULTS, it) }
            snapshot.searchTimeoutSeconds?.let { editor.putInt(KEY_SEARCH_TIMEOUT_SECONDS, it) }
            snapshot.searchEncryptedApiKey?.let { editor.putString(KEY_SEARCH_API_KEY, it) }
            snapshot.searchBoundEncryptedApiKey?.let { editor.putString(KEY_SEARCH_BOUND_API_KEY, it) }
            for ((id, value) in snapshot.searchModes) {
                editor.putString("$KEY_SEARCH_MODE_PREFIX$id", value)
            }
            for ((id, value) in snapshot.thinkingLevels) {
                editor.putString("$KEY_THINKING_LEVEL_PREFIX$id", value)
            }
            for ((id, value) in snapshot.generationParams) {
                editor.putString("$KEY_GENERATION_PREFIX$id", value)
            }
            for ((name, budget) in snapshot.memoryBudgets) {
                val scope = MemoryScope.entries.firstOrNull { it.name == name } ?: continue
                val clamped = budget.clamped()
                if (clamped.maxItems != MemoryBudget.DEFAULT_MAX_ITEMS) {
                    editor.putInt(memoryBudgetKey(scope, "items"), clamped.maxItems)
                }
                if (clamped.maxTokens != MemoryBudget.DEFAULT_MAX_TOKENS) {
                    editor.putInt(memoryBudgetKey(scope, "tokens"), clamped.maxTokens)
                }
            }
            val saved = editor.commit()
            // An explicit restore that actually committed the entire generation
            // map can establish a new confirmed baseline; failed restores must
            // not unblock a previously uncertain setting.
            val confirmed = saved && stringMapWithPrefix(prefs.all, KEY_GENERATION_PREFIX) == snapshot.generationParams
            if (confirmed) unconfirmedGeneration.clear()
            confirmed
        }
    }

    private fun stringMapWithPrefix(all: Map<String, *>, prefix: String): Map<String, String> =
        all.entries
            .mapNotNull { (key, value) ->
                if (!key.startsWith(prefix) || key.length == prefix.length) return@mapNotNull null
                val text = value as? String ?: return@mapNotNull null
                key.removePrefix(prefix) to text
            }
            .toMap()

    private companion object {
        const val PREFS_NAME = "lightchat_prefs"
        const val KEY_THEME = "theme_mode"
        const val KEY_DEFAULT_PROFILE = "default_profile_id"
        const val KEY_LAST_CONVERSATION = "last_conversation_id"
        const val KEY_SEARCH_ADAPTER = "search_adapter"
        const val KEY_SEARCH_ENDPOINT = "search_endpoint"
        // Legacy raw-key ciphertext is kept only for re-entry/clear UX and rollback.
        const val KEY_SEARCH_API_KEY = "search_api_key_encrypted"
        // A separate slot ensures older builds cannot decrypt an envelope as a raw API key.
        const val KEY_SEARCH_BOUND_API_KEY = "search_bound_api_key_encrypted"
        val SEARCH_SETTINGS_LOCK = Any()
        const val AGGREGATE_SEARX = "aggregate_searx"
        const val AGGREGATE_BING = "aggregate_bing"
        const val AGGREGATE_PAGES = "aggregate_pages"
        const val KEY_SEARCH_ALLOW_INSECURE = "search_allow_insecure_http"
        const val KEY_SEARCH_MAX_RESULTS = "search_max_results"
        const val KEY_SEARCH_TIMEOUT_SECONDS = "search_timeout_seconds"
        const val KEY_SEARCH_MODE_PREFIX = "search_mode_"
        const val KEY_THINKING_LEVEL_PREFIX = "thinking_level_"
        const val KEY_GENERATION_PREFIX = "generation_params_"
        const val KEY_MEMORY_BUDGET_PREFIX = "memory_budget_"
        const val DEFAULT_SEARCH_MAX_RESULTS = 5
        const val DEFAULT_SEARCH_TIMEOUT_SECONDS = 15
        val json = Json { ignoreUnknownKeys = true }
    }
}
