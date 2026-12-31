package com.lightchat.app.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.SharedPreferences.Editor
import org.junit.Assert.*
import org.junit.Test

/** Fake-backed adapter test: actual main restore and isolated privacy preference files. */
class MemoryPrivacyPreferencesTest {
    private class FakeContext : ContextWrapper(null) {
        private val files=mutableMapOf<String, SharedPreferences>()
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            files.getOrPut(requireNotNull(name)) { InMemorySharedPreferences() }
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

    @Test fun privateReadPreferencesSurviveMainBackupPreferenceReplacementAndReopen() {
        val ctx=FakeContext()
        val actual=AppPreferences(ctx)
        val privacy=MemoryPrivacyController(MemoryPrivacyPreferences(ctx))
        assertTrue(privacy.setGlobalEnabled(false))
        assertTrue(privacy.setConversationEnabled("c1",false))
        assertTrue(actual.restoreSnapshot(actual.snapshot()))
        val restored=MemoryPrivacyController(MemoryPrivacyPreferences(ctx))
        assertFalse(restored.globalEnabled())
        assertFalse(restored.conversationEnabled("c1"))
        assertTrue(restored.conversationEnabled("c2"))
    }

    @Test fun toolOptInAndConsentStampPersistLocallyAndRevokeCannotResurrectAfterReopen() {
        val ctx=FakeContext()
        val first=MemoryPrivacyController(MemoryPrivacyPreferences(ctx))
        assertFalse(first.conversationToolsEnabled("conv"))
        assertTrue(first.setConversationToolsEnabled("conv",true,com.lightchat.app.model.SearchMode.OFF,true))
        val stamp=first.proposalConsentStamp("conv")
        assertNotNull(stamp)
        val reopened=MemoryPrivacyController(MemoryPrivacyPreferences(ctx))
        assertTrue(reopened.conversationToolsEnabled("conv"))
        assertEquals(stamp,reopened.proposalConsentStamp("conv"))
        assertTrue(reopened.setConversationToolsEnabled("conv",false,com.lightchat.app.model.SearchMode.OFF,true))
        val disabled=MemoryPrivacyController(MemoryPrivacyPreferences(ctx))
        assertFalse(disabled.conversationToolsEnabled("conv"))
        assertNull(disabled.proposalConsentStamp("conv"))
        assertTrue(disabled.setConversationToolsEnabled("conv",true,com.lightchat.app.model.SearchMode.OFF,true))
        val renewed=MemoryPrivacyController(MemoryPrivacyPreferences(ctx))
        assertNotNull(renewed.proposalConsentStamp("conv"))
        assertNotEquals(stamp,renewed.proposalConsentStamp("conv"))
    }

    @Test fun localToolConsentStampChangesAfterReadRevocationAndRestoreWithoutImportingGrant() {
        val ctx=FakeContext()
        val first=MemoryPrivacyController(MemoryPrivacyPreferences(ctx))
        assertTrue(first.setConversationToolsEnabled("conv",true,com.lightchat.app.model.SearchMode.OFF,true))
        val stamp=first.proposalConsentStamp("conv")
        assertNotNull(stamp)
        assertTrue(first.setConversationEnabled("conv",false))
        assertNull(MemoryPrivacyController(MemoryPrivacyPreferences(ctx)).proposalConsentStamp("conv"))
        assertTrue(first.setConversationEnabled("conv",true))
        val next=first.proposalConsentStamp("conv")
        assertNotNull(next)
        assertNotEquals(stamp,next)
        val actual=AppPreferences(ctx)
        assertTrue(actual.restoreSnapshot(actual.snapshot()))
        first.revokeAllToolSessions()
        val restarted=MemoryPrivacyController(MemoryPrivacyPreferences(ctx))
        assertTrue(restarted.conversationToolsEnabled("conv"))
        assertNotNull(restarted.proposalConsentStamp("conv"))
        assertNotEquals(next,restarted.proposalConsentStamp("conv"))
        assertFalse(restarted.conversationToolsEnabled("other"))
    }
}
