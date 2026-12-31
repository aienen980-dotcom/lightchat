package com.lightchat.app.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.SharedPreferences.Editor
import com.lightchat.app.model.GenerationParams
import org.junit.Assert.*
import org.junit.Test

/**
 * Actual AppPreferences with a deterministic SharedPreferences boundary.
 * apply changes memory without a durability receipt; a failed commit may
 * still change visible memory. Only a successful commit records durable data.
 */
class GenerationPreferencesSnapshotTest {
    private class FakeContext(private val store: SharedPreferences) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = store
    }
    private class Store : SharedPreferences {
        val values=mutableMapOf<String,Any>()
        val durable=mutableMapOf<String,Any>()
        val commitResults=ArrayDeque<Boolean>()
        val throwsBeforeCommit=mutableSetOf<Int>()
        var commits=0
        var applies=0
        override fun getAll(): MutableMap<String,*> = HashMap(values)
        override fun getString(k:String?, d:String?):String? = if(values.containsKey(k)) values[k] as? String else d
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(k:String?, d:MutableSet<String>?):MutableSet<String>?=(values[k] as? Set<String>)?.toMutableSet()?:d
        override fun getInt(k:String?, d:Int)=values[k] as? Int ?:d
        override fun getLong(k:String?, d:Long)=values[k] as? Long ?:d
        override fun getFloat(k:String?, d:Float)=values[k] as? Float ?:d
        override fun getBoolean(k:String?, d:Boolean)=values[k] as? Boolean ?:d
        override fun contains(k:String?)=values.containsKey(k)
        override fun edit():Editor=Edit(this,values.toMutableMap())
        override fun registerOnSharedPreferenceChangeListener(listener:SharedPreferences.OnSharedPreferenceChangeListener?)=Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener:SharedPreferences.OnSharedPreferenceChangeListener?)=Unit
        fun finishPreviousApply() { durable.clear(); durable.putAll(values); applies=0; commits=0 }
    }
    private class Edit(private val store:Store,private val pending:MutableMap<String,Any>):Editor {
        override fun putString(k:String?, v:String?):Editor { if(v==null) pending.remove(k) else pending[k!!]=v;return this }
        override fun putStringSet(k:String?, v:MutableSet<String>?):Editor { if(v==null) pending.remove(k) else pending[k!!]=v.toSet();return this }
        override fun putInt(k:String?,v:Int):Editor { pending[k!!]=v;return this }
        override fun putLong(k:String?,v:Long):Editor { pending[k!!]=v;return this }
        override fun putFloat(k:String?,v:Float):Editor { pending[k!!]=v;return this }
        override fun putBoolean(k:String?,v:Boolean):Editor { pending[k!!]=v;return this }
        override fun remove(k:String?):Editor { pending.remove(k);return this }
        override fun clear():Editor { pending.clear();return this }
        private fun publish(){store.values.clear();store.values.putAll(pending)}
        override fun apply(){store.applies++;publish()}
        override fun commit():Boolean {
            store.commits++
            if(store.commits in store.throwsBeforeCommit) throw IllegalStateException("synthetic write failure")
            publish()
            val saved=if(store.commitResults.isEmpty()) true else store.commitResults.removeFirst()
            if(saved){store.durable.clear();store.durable.putAll(pending)}
            return saved
        }
    }
    private val old=GenerationParams(contextLimit=12000,temperature=0.2)
    private val updated=GenerationParams(contextLimit=1_000_000,temperature=0.4)
    private fun fixture():Pair<AppPreferences,Store> {
        val store=Store()
        val prefs=AppPreferences(FakeContext(store))
        prefs.setGenerationForConversation("a",old)
        store.finishPreviousApply()
        return prefs to store
    }

    @Test fun unconfirmedMemoryValueIsNeverExportedAsSavedGenerationSetting() {
        val (prefs,store)=fixture()
        val previous=prefs.snapshot()
        store.commitResults.add(false)
        store.throwsBeforeCommit.add(2)
        val result=prefs.commitGenerationForConversation("a",updated)
        // Before rollback, SharedPreferences memory already contained the requested value.
        // A thrown rollback prevents us from proving what durable contents remain.
        assertEquals(previous.generationParams,prefs.snapshot().generationParams)
        assertEquals(GenerationWriteResult.UNCONFIRMED,result)
        assertTrue(prefs.hasUnconfirmedGeneration("a"))
        assertEquals(old,prefs.generationForConversation("a"))
    }

    @Test fun onlySuccessfulFullSnapshotRestoreCanClearUnconfirmedGenerationGuard() {
        val (prefs,store)=fixture()
        val previous=prefs.snapshot()
        store.commitResults.add(false)
        store.throwsBeforeCommit.add(2)
        val result=prefs.commitGenerationForConversation("a",updated)
        assertEquals(GenerationWriteResult.UNCONFIRMED,result)
        assertTrue(prefs.hasUnconfirmedGeneration("a"))
        store.commitResults.add(false)
        assertFalse(prefs.restoreSnapshot(previous))
        assertTrue(prefs.hasUnconfirmedGeneration("a"))
        assertTrue(prefs.restoreSnapshot(previous))
        assertFalse(prefs.hasUnconfirmedGeneration("a"))
        assertEquals(old,prefs.generationForConversation("a"))
        assertEquals(previous.generationParams,prefs.snapshot().generationParams)
    }
}
