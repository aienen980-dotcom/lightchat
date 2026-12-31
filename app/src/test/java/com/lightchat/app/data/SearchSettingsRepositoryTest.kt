package com.lightchat.app.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.SharedPreferences.Editor
import com.lightchat.app.data.security.SecretCipher
import com.lightchat.app.data.security.SecretCipherException
import com.lightchat.app.data.security.SecretDecryptionException
import com.lightchat.app.data.security.SecretEncryptionException
import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.SearchMode
import com.lightchat.app.model.SearchSettings
import com.lightchat.app.model.SearchSettingsDraft
import com.lightchat.app.model.ThinkingLevel
import java.util.Base64
import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Repository tests run on the plain JVM: [FakeContext] supplies an in-memory
 * [SharedPreferences], so no Android runtime, Robolectric or Keystore is needed.
 */
class SearchSettingsRepositoryTest {

    private class FakeContext(
        private val preferences: SharedPreferences,
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = preferences
    }

    private class InMemorySharedPreferences : SharedPreferences {
        val values: MutableMap<String, Any> = mutableMapOf()
        var applyFailure: RuntimeException? = null
        val committedSnapshots = mutableListOf<Map<String, Any>>()
        private val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()

        override fun getAll(): MutableMap<String, *> = HashMap(values)

        override fun getString(key: String?, defValue: String?): String? =
            if (values.containsKey(key)) values[key] as? String else defValue

        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
            if (!values.containsKey(key)) return defValues
            @Suppress("UNCHECKED_CAST")
            return (values[key] as? Set<String>)?.toMutableSet() ?: defValues
        }

        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue

        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            values[key] as? Boolean ?: defValue

        override fun contains(key: String?): Boolean = values.containsKey(key)

        override fun edit(): Editor = InMemoryEditor(this, values.toMutableMap())

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) {
            if (listener != null) listeners.add(listener)
        }

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) {
            listeners.remove(listener)
        }
    }

    private class InMemoryEditor(
        private val preferences: InMemorySharedPreferences,
        private val pending: MutableMap<String, Any>,
    ) : Editor {
        override fun putString(key: String?, value: String?): Editor {
            if (value == null) pending.remove(key) else pending[key!!] = value
            return this
        }

        override fun putStringSet(key: String?, values: MutableSet<String>?): Editor {
            if (values == null) pending.remove(key) else pending[key!!] = values.toSet()
            return this
        }

        override fun putInt(key: String?, value: Int): Editor {
            pending[key!!] = value
            return this
        }

        override fun putLong(key: String?, value: Long): Editor {
            pending[key!!] = value
            return this
        }

        override fun putFloat(key: String?, value: Float): Editor {
            pending[key!!] = value
            return this
        }

        override fun putBoolean(key: String?, value: Boolean): Editor {
            pending[key!!] = value
            return this
        }

        override fun remove(key: String?): Editor {
            pending.remove(key)
            return this
        }

        override fun clear(): Editor {
            pending.clear()
            return this
        }

        override fun commit(): Boolean {
            preferences.applyFailure?.let { throw it }
            // The editor works on a snapshot of all keys, so replacing the
            // backing map applies puts, removes and clear() in one step.
            preferences.values.clear()
            preferences.values.putAll(pending)
            preferences.committedSnapshots += HashMap(preferences.values)
            return true
        }

        override fun apply() {
            commit()
        }
    }

    /**
     * Reversible fake cipher. The output never contains the plaintext verbatim,
     * and malformed/tampered blobs raise [SecretDecryptionException] like the
     * real GCM cipher does.
     */
    private class FakeSecretCipher : SecretCipher {
        var encryptCalls = 0
        var encryptFailure: SecretCipherException? = null
        var decryptFailure: SecretCipherException? = null
        var onDecrypt: (() -> Unit)? = null

        override fun encrypt(plaintext: String): String {
            encryptCalls++
            encryptFailure?.let { throw it }
            val nonce = encryptCalls.toString().padStart(4, '0')
            return PREFIX + Base64.getEncoder()
                .encodeToString((nonce + plaintext).toByteArray(Charsets.UTF_8))
        }

        override fun decrypt(payload: String): String {
            decryptFailure?.let { throw it }
            onDecrypt?.invoke()
            if (!payload.startsWith(PREFIX)) {
                throw SecretDecryptionException("Unrecognized fake payload")
            }
            val decoded = try {
                Base64.getDecoder().decode(payload.removePrefix(PREFIX))
            } catch (e: IllegalArgumentException) {
                throw SecretDecryptionException("Malformed fake payload", e)
            }
            val text = decoded.toString(Charsets.UTF_8)
            if (text.length < NONCE_LENGTH) throw SecretDecryptionException("Truncated fake payload")
            return text.substring(NONCE_LENGTH)
        }

        private companion object {
            const val PREFIX = "fake-v1:"
            const val NONCE_LENGTH = 4
        }
    }

    private class Fixture(val cipher: FakeSecretCipher = FakeSecretCipher()) {
        val preferences = InMemorySharedPreferences()
        val repository = SearchSettingsRepository(AppPreferences(FakeContext(preferences)), cipher)

        fun newRepository(customCipher: SecretCipher = cipher): SearchSettingsRepository =
            SearchSettingsRepository(AppPreferences(FakeContext(preferences)), customCipher)

        fun newPreferences(): AppPreferences = AppPreferences(FakeContext(preferences))
    }

    private fun draft(
        adapter: SearchAdapter = SearchAdapter.SEARXNG,
        endpoint: String = adapter.defaultEndpoint.ifBlank { "https://search.example.com/json" },
        apiKey: String? = null,
        clearApiKey: Boolean = false,
        allowInsecureHttp: Boolean = false,
        maxResults: Int = 5,
        timeoutSeconds: Int = 15,
    ) = SearchSettingsDraft(
        adapter = adapter,
        endpoint = endpoint,
        apiKey = apiKey,
        clearApiKey = clearApiKey,
        allowInsecureHttp = allowInsecureHttp,
        maxResults = maxResults,
        timeoutSeconds = timeoutSeconds,
    )

    private fun assertSaveRejected(
        fixture: Fixture,
        draft: SearchSettingsDraft,
        messagePart: String,
        expectedType: Class<out Throwable> = IllegalArgumentException::class.java,
    ) {
        val failure = runBlocking { fixture.repository.save(draft) }.exceptionOrNull()
        assertNotNull("Expected save to fail", failure)
        assertTrue(
            "Expected ${expectedType.simpleName} but was $failure",
            expectedType.isInstance(failure),
        )
        assertTrue(
            "Expected '$messagePart' in '${failure!!.message}'",
            failure.message.orEmpty().contains(messagePart),
        )
        assertTrue("Rejected save must not write preferences", fixture.preferences.values.isEmpty())
    }

    @Test
    fun loadReturnsSafeDefaultsWhenNothingIsStored() {
        val fixture = Fixture()

        val settings = runBlocking { fixture.repository.load() }

        assertEquals(SearchAdapter.TAVILY, settings.adapter)
        assertEquals("https://api.tavily.com/search", settings.endpoint)
        assertFalse(settings.hasApiKey)
        assertFalse(settings.apiKeyUnreadable)
        assertTrue(settings.endpointValid)
        assertFalse(settings.allowInsecureHttp)
        assertEquals(5, settings.maxResults)
        assertEquals(15, settings.timeoutSeconds)
        assertFalse(settings.isConfigured)
        assertNull(runBlocking { fixture.repository.loadForRequest().apiKey })
        assertEquals(0, fixture.cipher.encryptCalls)
        assertTrue(fixture.preferences.values.isEmpty())
    }

    @Test
    fun saveEncryptsTheKeyAndPersistsNormalizedSettings() {
        val fixture = Fixture()

        val saved = runBlocking {
            fixture.repository.save(
                draft(
                    adapter = SearchAdapter.TAVILY,
                    endpoint = "  https://api.tavily.com/search  ",
                    apiKey = "  tvly-secret-abc  ",
                    maxResults = 3,
                    timeoutSeconds = 20,
                )
            )
        }.getOrThrow()

        assertEquals(SearchAdapter.TAVILY, saved.adapter)
        assertEquals("https://api.tavily.com/search", saved.endpoint)
        assertTrue(saved.hasApiKey)
        assertFalse(saved.apiKeyUnreadable)
        assertTrue(saved.endpointValid)
        assertFalse(saved.allowInsecureHttp)
        assertEquals(3, saved.maxResults)
        assertEquals(20, saved.timeoutSeconds)
        assertTrue(saved.isConfigured)
        assertFalse("Settings must not carry the plaintext key", saved.toString().contains("tvly-secret-abc"))

        val storedBlob = fixture.preferences.values["search_bound_api_key_encrypted"] as String
        assertNotEquals("tvly-secret-abc", storedBlob)
        assertFalse(storedBlob.contains("tvly-secret-abc"))
        assertNull("Older builds must not see the new bound credential", fixture.preferences.values["search_api_key_encrypted"])
        assertEquals("TAVILY", fixture.preferences.values["search_adapter"])
        assertEquals("https://api.tavily.com/search", fixture.preferences.values["search_endpoint"])
        assertEquals(false, fixture.preferences.values["search_allow_insecure_http"])
        assertEquals(3, fixture.preferences.values["search_max_results"])
        assertEquals(20, fixture.preferences.values["search_timeout_seconds"])
        assertEquals(1, fixture.cipher.encryptCalls)

        // A fresh repository over the same storage decrypts the persisted key.
        val reloaded = fixture.newRepository()
        val loaded = runBlocking { reloaded.load() }
        assertEquals(SearchAdapter.TAVILY, loaded.adapter)
        assertTrue(loaded.hasApiKey)
        assertFalse(loaded.apiKeyUnreadable)
        assertTrue(loaded.isConfigured)
        assertEquals(3, loaded.maxResults)
        assertEquals("tvly-secret-abc", runBlocking { reloaded.loadForRequest().apiKey })
    }

    @Test
    fun unreadableCiphertextIsReportedWithoutCrashing() {
        val fixture = Fixture()
        runBlocking { fixture.repository.save(draft(SearchAdapter.SEARXNG, apiKey = "sx-secret")) }.getOrThrow()

        val brokenCipher = FakeSecretCipher().apply {
            decryptFailure = SecretDecryptionException("tampered")
        }
        val repo = fixture.newRepository(brokenCipher)

        val settings = runBlocking { repo.load() }
        assertFalse(settings.hasApiKey)
        assertTrue(settings.apiKeyUnreadable)
        assertTrue(settings.endpointValid)
        assertTrue("SearXNG needs no key, so it stays configured", settings.isConfigured)
        assertNull(runBlocking { repo.loadForRequest().apiKey })

        // Ciphertext that decrypts to blank is also treated as unreadable.
        fixture.preferences.values["search_bound_api_key_encrypted"] = fixture.cipher.encrypt("   ")
        val blank = runBlocking { fixture.repository.load() }
        assertFalse(blank.hasApiKey)
        assertTrue(blank.apiKeyUnreadable)
        assertNull(runBlocking { fixture.repository.loadForRequest().apiKey })
    }

    @Test
    fun saveRequiresKeyForAdaptersThatNeedOne() {
        val fixture = Fixture()

        val failure = runBlocking {
            fixture.repository.save(draft(SearchAdapter.TAVILY))
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertEquals("Tavily requires an API key.", failure!!.message)
        assertTrue(fixture.preferences.values.isEmpty())
        assertEquals(0, fixture.cipher.encryptCalls)
    }

    @Test
    fun rejectedSaveLeavesExistingPreferencesUnchanged() {
        val fixture = Fixture()
        runBlocking {
            fixture.repository.save(draft(SearchAdapter.TAVILY, apiKey = "tvly-key-1"))
        }.getOrThrow()
        val before = fixture.preferences.values.toMap()

        val failure = runBlocking {
            fixture.repository.save(
                draft(
                    SearchAdapter.TAVILY,
                    endpoint = "https://api.tavily.com/other",
                    clearApiKey = true,
                    maxResults = 8,
                )
            )
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertEquals("Tavily requires an API key.", failure!!.message)
        assertEquals(before, fixture.preferences.values)
        assertEquals("tvly-key-1", runBlocking { fixture.repository.loadForRequest().apiKey })
    }

    @Test
    fun blankOrMissingKeyKeepsTheStoredKeyForTheSameAdapter() {
        val fixture = Fixture()
        runBlocking {
            fixture.repository.save(draft(SearchAdapter.TAVILY, apiKey = "tvly-keep"))
        }.getOrThrow()

        val blank = runBlocking {
            fixture.repository.save(draft(SearchAdapter.TAVILY, apiKey = "   ", maxResults = 7))
        }.getOrThrow()
        assertEquals(7, blank.maxResults)
        assertTrue(blank.hasApiKey)
        assertEquals(1, fixture.cipher.encryptCalls)

        val missing = runBlocking {
            fixture.repository.save(draft(SearchAdapter.TAVILY, apiKey = null))
        }.getOrThrow()
        assertTrue(missing.hasApiKey)
        assertEquals(1, fixture.cipher.encryptCalls)

        assertEquals("tvly-keep", runBlocking { fixture.repository.loadForRequest().apiKey })
    }

    @Test
    fun changingRequiredKeyOriginsWithoutANewKeyRejectsWithoutAnyChanges() {
        val changedOrigins = listOf(
            "https://another.example.com/search",
            "https://api.tavily.com:8443/search",
            "http://api.tavily.com/search",
        )
        for (endpoint in changedOrigins) {
            val fixture = Fixture()
            runBlocking {
                fixture.repository.save(draft(SearchAdapter.TAVILY, apiKey = "synthetic-old-key"))
            }.getOrThrow()
            val before = fixture.preferences.values.toMap()
            val commitCount = fixture.preferences.committedSnapshots.size
            val failure = runBlocking {
                fixture.repository.save(
                    draft(SearchAdapter.TAVILY, endpoint = endpoint, allowInsecureHttp = true),
                )
            }
            assertTrue("Origin change must require a new key: $endpoint", failure.isFailure)
            assertEquals(before, fixture.preferences.values)
            assertEquals(commitCount, fixture.preferences.committedSnapshots.size)
            assertEquals("synthetic-old-key", runBlocking { fixture.repository.loadForRequest().apiKey })
        }
    }

    @Test
    fun changingOptionalKeyOriginWithoutANewKeyDropsThePreviousCredential() {
        val fixture = Fixture()
        runBlocking {
            fixture.repository.save(
                draft(SearchAdapter.SEARXNG, endpoint = "https://one.example/search", apiKey = "synthetic-old-key"),
            )
        }.getOrThrow()
        val saved = runBlocking {
            fixture.repository.save(draft(SearchAdapter.SEARXNG, endpoint = "https://two.example/search"))
        }.getOrThrow()
        assertTrue(saved.isConfigured)
        assertFalse(saved.hasApiKey)
        assertNull(runBlocking { fixture.repository.loadForRequest().apiKey })
    }

    @Test
    fun canonicalSameOriginPathQueryAndDefaultPortChangesKeepTheCredential() {
        val fixture = Fixture()
        runBlocking {
            fixture.repository.save(
                draft(SearchAdapter.TAVILY, endpoint = "https://api.tavily.com/search", apiKey = "synthetic-old-key"),
            )
        }.getOrThrow()
        val saved = runBlocking {
            fixture.repository.save(
                draft(SearchAdapter.TAVILY, endpoint = "https://API.TAVILY.COM:443/other?format=json"),
            )
        }.getOrThrow()
        assertTrue(saved.hasApiKey)
        assertEquals("synthetic-old-key", runBlocking { fixture.repository.loadForRequest().apiKey })
        assertEquals(1, fixture.cipher.encryptCalls)
    }

    @Test
    fun storedEndpointChangedOutsideRepositoryDoesNotReleaseTheOldCredential() {
        val fixture = Fixture()
        runBlocking {
            fixture.repository.save(draft(SearchAdapter.TAVILY, apiKey = "synthetic-old-key"))
        }.getOrThrow()
        fixture.preferences.values["search_endpoint"] = "https://another.example.com/search"
        val settings = runBlocking { fixture.repository.load() }
        assertFalse(settings.hasApiKey)
        assertFalse(settings.isConfigured)
        assertTrue(settings.apiKeyUnreadable)
        assertNull(runBlocking { fixture.repository.loadForRequest().apiKey })
    }

    @Test
    fun legacyUnboundCredentialIsNeverAssumedToBelongToCurrentOrigin() {
        val fixture = Fixture()
        fixture.preferences.values["search_adapter"] = "TAVILY"
        fixture.preferences.values["search_endpoint"] = "https://another.example.com/search"
        fixture.preferences.values["search_api_key_encrypted"] = fixture.cipher.encrypt("synthetic-legacy-key")
        val loaded = runBlocking { fixture.repository.load() }
        assertFalse(loaded.hasApiKey)
        assertTrue(loaded.apiKeyUnreadable)
        assertFalse(loaded.isConfigured)
        assertNull(runBlocking { fixture.repository.loadForRequest().apiKey })
    }

    @Test
    fun explicitlyReenteringLegacyCredentialCreatesBoundKeyAndRemovesLegacyCiphertext() {
        val fixture = Fixture()
        fixture.preferences.values["search_adapter"] = "TAVILY"
        fixture.preferences.values["search_endpoint"] = "https://api.tavily.com/search"
        fixture.preferences.values["search_api_key_encrypted"] = fixture.cipher.encrypt("synthetic-legacy-key")

        val saved = runBlocking {
            fixture.repository.save(draft(SearchAdapter.TAVILY, apiKey = "synthetic-new-key"))
        }.getOrThrow()

        assertTrue(saved.isConfigured)
        assertFalse(saved.apiKeyUnreadable)
        assertNull(fixture.preferences.values["search_api_key_encrypted"])
        assertNotNull(fixture.preferences.values["search_bound_api_key_encrypted"])
        assertEquals("synthetic-new-key", runBlocking { fixture.repository.loadForRequest().apiKey })
    }

    @Test
    fun savePublishesAWholeSettingsAndCredentialSnapshotInOneCommit() {
        val fixture = Fixture()
        runBlocking {
            fixture.repository.save(
                draft(SearchAdapter.TAVILY, endpoint = "https://one.example/search", apiKey = "synthetic-old-key"),
            )
        }.getOrThrow()
        fixture.preferences.committedSnapshots.clear()

        val saved = runBlocking {
            fixture.repository.save(
                draft(SearchAdapter.TAVILY, endpoint = "https://two.example/search", apiKey = "synthetic-new-key"),
            )
        }.getOrThrow()

        assertEquals("https://two.example/search", saved.endpoint)
        assertEquals("synthetic-new-key", runBlocking { fixture.repository.loadForRequest().apiKey })
        assertEquals(1, fixture.preferences.committedSnapshots.size)
        assertEquals(fixture.preferences.values, fixture.preferences.committedSnapshots.single())
    }

    @Test
    fun loadUsesOneSnapshotEvenIfAnotherSaveOccursDuringDecryption() {
        val fixture = Fixture()
        runBlocking {
            fixture.repository.save(
                draft(SearchAdapter.TAVILY, endpoint = "https://one.example/search", apiKey = "synthetic-old-key",
                    maxResults = 1, timeoutSeconds = 5),
            )
        }.getOrThrow()
        val before = fixture.preferences.values.toMap()
        runBlocking {
            fixture.repository.save(
                draft(SearchAdapter.TAVILY, endpoint = "https://two.example/search", apiKey = "synthetic-new-key",
                    maxResults = 8, timeoutSeconds = 60),
            )
        }.getOrThrow()
        val after = fixture.preferences.values.toMap()
        fixture.preferences.values.clear()
        fixture.preferences.values.putAll(before)
        fixture.cipher.onDecrypt = {
            fixture.preferences.values.clear()
            fixture.preferences.values.putAll(after)
        }

        val loaded = runBlocking { fixture.repository.load() }
        assertEquals("https://one.example/search", loaded.endpoint)
        assertEquals(1, loaded.maxResults)
        assertEquals(5, loaded.timeoutSeconds)
        assertTrue(loaded.hasApiKey)
        fixture.cipher.onDecrypt = null
        assertEquals("https://two.example/search", runBlocking { fixture.repository.load() }.endpoint)
    }

    @Test
    fun requestSnapshotNeverCombinesOldEndpointWithNewCredential() {
        val fixture = Fixture()
        val firstDraft = draft(SearchAdapter.TAVILY, endpoint = "https://one.example/search",
            apiKey = "synthetic-old-key", maxResults = 1, timeoutSeconds = 5)
        val secondDraft = draft(SearchAdapter.TAVILY, endpoint = "https://two.example/search",
            apiKey = "synthetic-new-key", maxResults = 8, timeoutSeconds = 60)
        runBlocking { fixture.repository.save(firstDraft) }.getOrThrow()
        val old = fixture.preferences.values.toMap()
        runBlocking { fixture.repository.save(secondDraft) }.getOrThrow()
        val newer = fixture.preferences.values.toMap()
        fixture.preferences.values.clear()
        fixture.preferences.values.putAll(old)
        fixture.cipher.onDecrypt = {
            fixture.preferences.values.clear()
            fixture.preferences.values.putAll(newer)
        }
        val request = runBlocking { fixture.repository.loadForRequest() }
        assertEquals("https://one.example/search", request.settings.endpoint)
        assertEquals(1, request.settings.maxResults)
        assertEquals(5, request.settings.timeoutSeconds)
        assertEquals("synthetic-old-key", request.apiKey)
        fixture.cipher.onDecrypt = null

        val current = runBlocking { fixture.repository.loadForRequest() }
        assertEquals("https://two.example/search", current.settings.endpoint)
        assertEquals("synthetic-new-key", current.apiKey)
        assertFalse(request.toString().contains("synthetic-old-key"))
        assertFalse(firstDraft.toString().contains("synthetic-old-key"))
    }

    @Test
    fun backupRollbackSnapshotCanRestoreExactBoundCredentialButOverwriteCanClearIt() {
        val fixture = Fixture()
        runBlocking { fixture.repository.save(draft(SearchAdapter.TAVILY, apiKey = "synthetic-old-key")) }.getOrThrow()
        val preferences = fixture.newPreferences()
        val original = preferences.snapshot()
        val boundCiphertext = requireNotNull(original.searchBoundEncryptedApiKey)
        assertFalse(original.toString().contains(boundCiphertext))
        assertNull(original.searchEncryptedApiKey)

        // Backup overwrite explicitly sets both encrypted credential slots to null.
        assertTrue(preferences.restoreSnapshot(
            original.copy(
                searchAdapter = SearchAdapter.SEARXNG.name,
                searchEndpoint = SearchAdapter.SEARXNG.defaultEndpoint,
                searchEncryptedApiKey = null,
                searchBoundEncryptedApiKey = null,
            ),
        ))
        val overwritten = runBlocking { fixture.repository.loadForRequest() }
        assertEquals(SearchAdapter.SEARXNG, overwritten.settings.adapter)
        assertNull(overwritten.apiKey)
        assertFalse(overwritten.settings.apiKeyUnreadable)

        assertTrue(preferences.restoreSnapshot(original))
        val restored = runBlocking { fixture.repository.loadForRequest() }
        assertEquals(SearchAdapter.TAVILY, restored.settings.adapter)
        assertEquals("synthetic-old-key", restored.apiKey)
        assertEquals(boundCiphertext, preferences.snapshot().searchBoundEncryptedApiKey)
    }

    @Test
    fun aNewKeyReplacesTheStoredKey() {
        val fixture = Fixture()
        runBlocking {
            fixture.repository.save(draft(SearchAdapter.TAVILY, apiKey = "tvly-first"))
        }.getOrThrow()
        val firstBlob = fixture.preferences.values["search_bound_api_key_encrypted"]

        runBlocking {
            fixture.repository.save(draft(SearchAdapter.TAVILY, apiKey = "tvly-second"))
        }.getOrThrow()

        val secondBlob = fixture.preferences.values["search_bound_api_key_encrypted"]
        assertNotEquals(firstBlob, secondBlob)
        assertEquals(2, fixture.cipher.encryptCalls)
        assertEquals("tvly-second", runBlocking { fixture.repository.loadForRequest().apiKey })
    }

    @Test
    fun switchingAdapterNeverCarriesTheOldKeyToAnotherProvider() {
        val fixture = Fixture()
        runBlocking {
            fixture.repository.save(draft(SearchAdapter.TAVILY, apiKey = "tvly-old"))
        }.getOrThrow()

        val switched = runBlocking {
            fixture.repository.save(draft(SearchAdapter.SEARXNG))
        }.getOrThrow()

        assertEquals(SearchAdapter.SEARXNG, switched.adapter)
        assertFalse(switched.hasApiKey)
        assertTrue(switched.isConfigured)
        assertNull(fixture.preferences.values["search_api_key_encrypted"])
        assertNull(fixture.preferences.values["search_bound_api_key_encrypted"])
        assertNull(runBlocking { fixture.repository.loadForRequest().apiKey })
        val loaded = runBlocking { fixture.repository.load() }
        assertEquals(SearchAdapter.SEARXNG, loaded.adapter)
        assertFalse(loaded.hasApiKey)

        // Switching to another key-requiring adapter without typing a key fails atomically.
        val second = Fixture()
        runBlocking {
            second.repository.save(draft(SearchAdapter.TAVILY, apiKey = "tvly-keep"))
        }.getOrThrow()
        val before = second.preferences.values.toMap()
        val failure = runBlocking {
            second.repository.save(draft(SearchAdapter.BRAVE))
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals("Brave Search requires an API key.", failure!!.message)
        assertEquals(before, second.preferences.values)
    }

    @Test
    fun clearApiKeyRemovesOnlyTheStoredCredential() {
        val fixture = Fixture()
        runBlocking {
            fixture.repository.save(
                draft(
                    SearchAdapter.TAVILY,
                    apiKey = "tvly-key",
                    maxResults = 4,
                    timeoutSeconds = 30,
                )
            )
        }.getOrThrow()
        val before = fixture.preferences.values.toMap()

        val cleared = runBlocking { fixture.repository.clearApiKey() }

        assertTrue(cleared.isSuccess)
        assertNull(fixture.preferences.values["search_api_key_encrypted"])
        assertNull(fixture.preferences.values["search_bound_api_key_encrypted"])
        assertEquals(before["search_adapter"], fixture.preferences.values["search_adapter"])
        assertEquals(before["search_endpoint"], fixture.preferences.values["search_endpoint"])
        assertEquals(before["search_max_results"], fixture.preferences.values["search_max_results"])
        assertEquals(before["search_timeout_seconds"], fixture.preferences.values["search_timeout_seconds"])

        val loaded = runBlocking { fixture.repository.load() }
        assertFalse(loaded.hasApiKey)
        assertFalse(loaded.apiKeyUnreadable)
        assertFalse("Tavily needs a key", loaded.isConfigured)
        assertNull(runBlocking { fixture.repository.loadForRequest().apiKey })
        assertTrue("clearApiKey is idempotent", runBlocking { fixture.repository.clearApiKey() }.isSuccess)
    }

    @Test
    fun loadForRequestHandlesMissingBlankMalformedAndValidBoundValues() {
        val fixture = Fixture()

        assertNull(runBlocking { fixture.repository.loadForRequest().apiKey })

        fixture.preferences.values["search_adapter"] = "SEARXNG"
        fixture.preferences.values["search_endpoint"] = SearchAdapter.SEARXNG.defaultEndpoint
        fixture.preferences.values["search_bound_api_key_encrypted"] = fixture.cipher.encrypt("  ")
        assertNull(runBlocking { fixture.repository.loadForRequest().apiKey })

        fixture.preferences.values["search_bound_api_key_encrypted"] = "   "
        assertNull(runBlocking { fixture.repository.loadForRequest().apiKey })

        fixture.preferences.values["search_bound_api_key_encrypted"] = fixture.cipher.encrypt(
            """{"version":1,"synthetic-secret":"not a valid envelope"}""",
        )
        val invalid = runBlocking { fixture.repository.loadForRequest() }
        assertTrue(invalid.settings.apiKeyUnreadable)
        assertNull(invalid.apiKey)

        runBlocking { fixture.repository.save(draft(SearchAdapter.SEARXNG, apiKey = "sx-secret")) }.getOrThrow()
        assertEquals("sx-secret", runBlocking { fixture.repository.loadForRequest().apiKey })
    }

    @Test
    fun httpEndpointRequiresExplicitPermissionOnSaveAndLoad() {
        val fixture = Fixture()

        assertSaveRejected(
            fixture,
            draft(SearchAdapter.SEARXNG, endpoint = "http://localhost:8080/search"),
            "Plain HTTP search endpoints require explicit permission.",
        )

        val allowed = runBlocking {
            fixture.repository.save(
                draft(
                    SearchAdapter.SEARXNG,
                    endpoint = " http://localhost:8080/search ",
                    allowInsecureHttp = true,
                )
            )
        }.getOrThrow()

        assertEquals("http://localhost:8080/search", allowed.endpoint)
        assertTrue(allowed.allowInsecureHttp)
        assertTrue(allowed.endpointValid)
        assertTrue(allowed.isConfigured)
        assertEquals(true, fixture.preferences.values["search_allow_insecure_http"])

        val loaded = runBlocking { fixture.repository.load() }
        assertTrue(loaded.allowInsecureHttp)
        assertTrue(loaded.endpointValid)
        assertTrue(loaded.isConfigured)

        // The same stored endpoint becomes invalid when the permission flag is off.
        fixture.preferences.values["search_allow_insecure_http"] = false
        val denied = runBlocking { fixture.repository.load() }
        assertFalse(denied.allowInsecureHttp)
        assertFalse(denied.endpointValid)
        assertFalse(denied.isConfigured)
    }

    @Test
    fun invalidDraftsAreRejectedWithoutWritingPreferences() {
        assertSaveRejected(Fixture(), draft(SearchAdapter.SEARXNG, endpoint = ""), "required")
        assertSaveRejected(
            Fixture(),
            draft(SearchAdapter.SEARXNG, endpoint = "ftp://example.com/search"),
            "valid URL",
        )
        assertSaveRejected(
            Fixture(),
            draft(SearchAdapter.SEARXNG, endpoint = "https://user:pass@example.com/search"),
            "embedded credentials",
        )
        assertSaveRejected(
            Fixture(),
            draft(SearchAdapter.SEARXNG, endpoint = "https://example.com/search#frag"),
            "fragment",
        )
        assertSaveRejected(
            Fixture(),
            draft(SearchAdapter.SEARXNG, endpoint = "https://example.com/a b"),
            "spaces or control characters",
        )
        assertSaveRejected(
            Fixture(),
            draft(SearchAdapter.SEARXNG, endpoint = "https://example.com/" + "a".repeat(2050)),
            "too long",
        )
        assertSaveRejected(Fixture(), draft(maxResults = 0), "between 1 and 8")
        assertSaveRejected(Fixture(), draft(maxResults = 9), "between 1 and 8")
        assertSaveRejected(Fixture(), draft(timeoutSeconds = 4), "between 5 and 60")
        assertSaveRejected(Fixture(), draft(timeoutSeconds = 61), "between 5 and 60")

        val whitespaceKey = Fixture()
        assertSaveRejected(
            whitespaceKey,
            draft(SearchAdapter.SEARXNG, apiKey = "has space"),
            "must not contain spaces",
        )
        assertEquals(0, whitespaceKey.cipher.encryptCalls)

        val controlKey = Fixture()
        assertSaveRejected(
            controlKey,
            draft(SearchAdapter.SEARXNG, apiKey = "bad\u0001key"),
            "invalid characters",
        )
        assertEquals(0, controlKey.cipher.encryptCalls)

        val longKey = Fixture()
        assertSaveRejected(
            longKey,
            draft(SearchAdapter.SEARXNG, apiKey = "k".repeat(4097)),
            "API key is too long.",
        )
        assertEquals(0, longKey.cipher.encryptCalls)
    }

    @Test
    fun boundaryValuesAreAccepted() {
        val fixture = Fixture()
        val longEndpoint = "https://example.com/" + "a".repeat(2028)
        assertEquals(2048, longEndpoint.length)

        val first = runBlocking {
            fixture.repository.save(
                draft(
                    SearchAdapter.SEARXNG,
                    endpoint = longEndpoint,
                    apiKey = "k".repeat(4096),
                    maxResults = 1,
                    timeoutSeconds = 5,
                )
            )
        }.getOrThrow()
        assertTrue(first.hasApiKey)
        assertEquals(1, first.maxResults)
        assertEquals(5, first.timeoutSeconds)
        assertEquals(longEndpoint, first.endpoint)

        val second = runBlocking {
            fixture.repository.save(
                draft(
                    SearchAdapter.CUSTOM_JSON,
                    endpoint = "https://search.example.com/json",
                    maxResults = 8,
                    timeoutSeconds = 60,
                )
            )
        }.getOrThrow()
        assertEquals(8, second.maxResults)
        assertEquals(60, second.timeoutSeconds)
        assertFalse("Adapter switch drops the previous provider's key", second.hasApiKey)
        assertTrue(second.isConfigured)
        assertEquals("CUSTOM_JSON", fixture.preferences.values["search_adapter"])
    }

    @Test
    fun loadClampsStoredNumbersAndFallsBackForUnknownOrMissingValues() {
        val fixture = Fixture()
        fixture.preferences.values["search_adapter"] = "UNKNOWN"
        fixture.preferences.values["search_endpoint"] = "http://legacy.example.com/search"
        fixture.preferences.values["search_allow_insecure_http"] = false
        fixture.preferences.values["search_max_results"] = 99
        fixture.preferences.values["search_timeout_seconds"] = -3

        val loaded = runBlocking { fixture.repository.load() }

        assertEquals(SearchAdapter.TAVILY, loaded.adapter)
        assertEquals("http://legacy.example.com/search", loaded.endpoint)
        assertFalse(loaded.endpointValid)
        assertFalse(loaded.isConfigured)
        assertEquals(8, loaded.maxResults)
        assertEquals(5, loaded.timeoutSeconds)

        val second = Fixture()
        second.preferences.values["search_adapter"] = "SEARXNG"
        second.preferences.values["search_max_results"] = 0
        second.preferences.values["search_timeout_seconds"] = 100

        val fallback = runBlocking { second.repository.load() }
        assertEquals(SearchAdapter.SEARXNG, fallback.adapter)
        assertEquals("https://searx.be/search", fallback.endpoint)
        assertTrue(fallback.endpointValid)
        assertTrue(fallback.isConfigured)
        assertEquals(1, fallback.maxResults)
        assertEquals(60, fallback.timeoutSeconds)

        val third = Fixture()
        third.preferences.values["search_endpoint"] = "   "
        val blank = runBlocking { third.repository.load() }
        assertFalse(blank.endpointValid)
        assertFalse(blank.isConfigured)
    }

    @Test
    fun anonymousModeNeverReusesOrAcceptsCredentialsOrOverrides() = runBlocking {
        val repo = Fixture().repository
        repo.save(draft(SearchAdapter.TAVILY, apiKey = "sample-only")).getOrThrow()
        for (adapter in listOf(SearchAdapter.FREE, SearchAdapter.MWMBL)) {
            assertTrue(repo.save(draft(adapter, apiKey = "ignored")).isFailure)
            assertTrue(repo.save(draft(adapter, allowInsecureHttp = true)).isFailure)
            assertTrue(repo.save(draft(adapter, endpoint = "https://other.test/")).isFailure)
            val saved = repo.save(draft(adapter)).getOrThrow()
            assertTrue(saved.isConfigured)
            assertFalse(saved.hasApiKey)
            assertEquals(saved, repo.loadForRequest().settings)
            assertNull(repo.loadForRequest().apiKey)
            assertFalse(saved.copy(endpoint = adapter.defaultEndpoint + "?q=other").isConfigured)
        }
    }

    @Test
    fun bingIsFreeAndMigratesRetiredWebIqEndpoint() {
        val fixture = Fixture()
        fixture.preferences.values["search_adapter"] = "BING"
        fixture.preferences.values["search_endpoint"] = "https://api.microsoft.ai/v3/search/web"

        val loaded = runBlocking { fixture.repository.load() }

        assertEquals(SearchAdapter.BING, loaded.adapter)
        assertEquals("https://www.bing.com/search", loaded.endpoint)
        assertFalse(SearchAdapter.BING.requiresKey)
        assertFalse(loaded.hasApiKey)
        assertTrue(loaded.endpointValid)
        assertTrue(loaded.isConfigured)
        assertNull(runBlocking { fixture.repository.loadForRequest().apiKey })

        val saved = runBlocking { fixture.repository.save(draft(SearchAdapter.BING)) }.getOrThrow()
        assertEquals("https://www.bing.com/search", saved.endpoint)
        assertTrue(saved.isConfigured)
        assertEquals(0, fixture.cipher.encryptCalls)
    }

    @Test
    fun encryptionFailureFailsSaveWithoutWritingPreferences() {
        val fixture = Fixture()
        fixture.cipher.encryptFailure = SecretEncryptionException("keystore unavailable")

        val failure = runBlocking {
            fixture.repository.save(draft(SearchAdapter.TAVILY, apiKey = "tvly-secret"))
        }.exceptionOrNull()

        assertNotNull(failure)
        assertTrue("Expected IllegalStateException but was $failure", failure is IllegalStateException)
        assertEquals("Could not securely store the API key. Try again.", failure!!.message)
        assertFalse(failure.message.orEmpty().contains("tvly-secret"))
        assertTrue(fixture.preferences.values.isEmpty())
    }

    @Test
    fun clearApiKeyFailureBecomesResultFailureAndKeepsStoredKey() {
        val fixture = Fixture()
        runBlocking {
            fixture.repository.save(draft(SearchAdapter.TAVILY, apiKey = "tvly-secret"))
        }.getOrThrow()
        fixture.preferences.applyFailure = RuntimeException("disk full")

        val result = runBlocking { fixture.repository.clearApiKey() }

        assertTrue(result.isFailure)
        assertEquals("Could not save search settings. Try again.", result.exceptionOrNull()!!.message)
        assertEquals("tvly-secret", runBlocking { fixture.repository.loadForRequest().apiKey })
    }

    @Test
    fun cancellationIsPropagatedInsteadOfBeingWrappedAsFailure() {
        val fixture = Fixture()
        runBlocking {
            fixture.repository.save(draft(SearchAdapter.TAVILY, apiKey = "tvly-secret"))
        }.getOrThrow()
        fixture.preferences.applyFailure = CancellationException("cancelled-clear")

        assertThrows(CancellationException::class.java) {
            runBlocking { fixture.repository.clearApiKey() }
        }
        assertEquals("tvly-secret", runBlocking { fixture.repository.loadForRequest().apiKey })

        val saveFixture = Fixture()
        saveFixture.preferences.applyFailure = CancellationException("cancelled-save")
        assertThrows(CancellationException::class.java) {
            runBlocking { saveFixture.repository.save(draft(SearchAdapter.SEARXNG)) }
        }
        assertTrue(saveFixture.preferences.values.isEmpty())
    }

    @Test
    fun adaptersWithoutKeyRequirementSaveAndStayConfigured() {
        val fixture = Fixture()

        val searx = runBlocking { fixture.repository.save(draft(SearchAdapter.SEARXNG)) }.getOrThrow()
        assertFalse(searx.hasApiKey)
        assertTrue(searx.endpointValid)
        assertTrue(searx.isConfigured)
        assertEquals("SEARXNG", fixture.preferences.values["search_adapter"])

        val custom = runBlocking {
            fixture.repository.save(
                draft(SearchAdapter.CUSTOM_JSON, endpoint = "https://search.example.com/json")
            )
        }.getOrThrow()
        assertEquals(SearchAdapter.CUSTOM_JSON, custom.adapter)
        assertFalse(custom.hasApiKey)
        assertTrue(custom.isConfigured)
        assertEquals("CUSTOM_JSON", fixture.preferences.values["search_adapter"])
    }

    @Test
    fun clearApiKeyFlagWinsOverANewlyTypedKey() {
        val fixture = Fixture()
        runBlocking {
            fixture.repository.save(draft(SearchAdapter.SEARXNG, apiKey = "old-key"))
        }.getOrThrow()

        val saved = runBlocking {
            fixture.repository.save(
                draft(SearchAdapter.SEARXNG, apiKey = "new-key", clearApiKey = true)
            )
        }.getOrThrow()

        assertFalse(saved.hasApiKey)
        assertNull(fixture.preferences.values["search_api_key_encrypted"])
        assertNull(fixture.preferences.values["search_bound_api_key_encrypted"])
        assertEquals(1, fixture.cipher.encryptCalls)
    }

    @Test
    fun conversationSearchModeIsStoredPerConversation() {
        val fixture = Fixture()
        val preferences = fixture.newPreferences()

        assertEquals(SearchMode.AUTO, preferences.searchModeForConversation("conv-1"))
        preferences.setSearchModeForConversation("conv-1", SearchMode.ON)
        assertEquals(SearchMode.ON, preferences.searchModeForConversation("conv-1"))
        assertEquals(SearchMode.AUTO, preferences.searchModeForConversation("conv-2"))
        assertEquals("ON", fixture.preferences.values["search_mode_conv-1"])

        preferences.setSearchModeForConversation("conv-1", SearchMode.AUTO)
        assertFalse(fixture.preferences.values.containsKey("search_mode_conv-1"))

        preferences.setSearchModeForConversation("conv-1", SearchMode.OFF)
        assertEquals(SearchMode.OFF, preferences.searchModeForConversation("conv-1"))
        preferences.clearSearchModeForConversation("conv-1")
        assertFalse(fixture.preferences.values.containsKey("search_mode_conv-1"))
        assertEquals(SearchMode.AUTO, preferences.searchModeForConversation("conv-1"))
    }

    @Test
    fun conversationThinkingLevelIsStoredPerConversation() {
        val fixture = Fixture()
        val preferences = fixture.newPreferences()

        assertEquals(ThinkingLevel.AUTO, preferences.thinkingLevelForConversation("conv-1"))
        preferences.setThinkingLevelForConversation("conv-1", ThinkingLevel.MEDIUM)
        assertEquals(ThinkingLevel.MEDIUM, preferences.thinkingLevelForConversation("conv-1"))
        assertEquals(ThinkingLevel.AUTO, preferences.thinkingLevelForConversation("conv-2"))
        assertEquals("MEDIUM", fixture.preferences.values["thinking_level_conv-1"])

        preferences.setThinkingLevelForConversation("conv-1", ThinkingLevel.AUTO)
        assertFalse(fixture.preferences.values.containsKey("thinking_level_conv-1"))

        preferences.setThinkingLevelForConversation("conv-1", ThinkingLevel.POWER)
        assertEquals(ThinkingLevel.POWER, preferences.thinkingLevelForConversation("conv-1"))
        preferences.clearThinkingLevelForConversation("conv-1")
        assertFalse(fixture.preferences.values.containsKey("thinking_level_conv-1"))
        assertEquals(ThinkingLevel.AUTO, preferences.thinkingLevelForConversation("conv-1"))
    }
}
