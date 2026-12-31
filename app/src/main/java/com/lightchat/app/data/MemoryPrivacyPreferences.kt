package com.lightchat.app.data

import android.content.Context
import java.util.UUID

/** Local privacy switches and revocable proposal-consent stamps are outside
 * portable backup preferences. Tool consent defaults OFF; no draft intent,
 * live lease, secret or memory body is persisted. */
class MemoryPrivacyPreferences(context: Context) : MemoryPrivacyStore, MemoryToolConsentStore {
    private val preferences =
        context.applicationContext.getSharedPreferences("lightchat_memory_privacy", Context.MODE_PRIVATE)

    override fun readGlobalEnabled(): Boolean = read("global_read_enabled", true)
    override fun readConversationEnabled(conversationId: String): Boolean =
        conversationId.isNotBlank() && read("conversation_read_$conversationId", true)

    override fun writeGlobalEnabled(enabled: Boolean): Boolean =
        writeFlag("global_read_enabled", "global_consent_epoch", enabled, true)

    override fun writeConversationEnabled(conversationId: String, enabled: Boolean): Boolean =
        conversationId.isNotBlank() &&
            writeFlag("conversation_read_$conversationId", "conversation_read_epoch_$conversationId", enabled, true)

    override fun readToolsEnabled(conversationId: String): Boolean =
        conversationId.isNotBlank() && read("conversation_tools_$conversationId", false)

    override fun writeToolsEnabled(conversationId: String, enabled: Boolean): Boolean {
        if (conversationId.isBlank()) return false
        val key = "conversation_tools_$conversationId"
        val stamp = "conversation_tool_epoch_$conversationId"
        val readStamp = "conversation_read_epoch_$conversationId"
        val editor = preferences.edit().putBoolean(key, enabled)
        // Initialize missing legacy epochs in the same durable commit that
        // enables a conversation. Rotating actual permissions makes an older
        // proposed change stale even after OFF -> ON or process restart.
        if (epoch("global_consent_epoch") == null) editor.putString("global_consent_epoch", randomEpoch())
        if (epoch(readStamp) == null) editor.putString(readStamp, randomEpoch())
        if (epoch(stamp) == null || read(key, false) != enabled) editor.putString(stamp, randomEpoch())
        return editor.commit()
    }

    override fun readProposalConsentStamp(conversationId: String): String? {
        if (!readGlobalEnabled() || !readConversationEnabled(conversationId) ||
            !readToolsEnabled(conversationId)) return null
        val global = epoch("global_consent_epoch") ?: return null
        val read = epoch("conversation_read_epoch_$conversationId") ?: return null
        val tools = epoch("conversation_tool_epoch_$conversationId") ?: return null
        return "$global.$read.$tools"
    }

    override fun invalidateToolConsent(): Boolean = preferences.edit()
        .putString("global_consent_epoch", randomEpoch()).commit()

    private fun writeFlag(key: String, stamp: String, enabled: Boolean, default: Boolean): Boolean {
        val editor = preferences.edit().putBoolean(key, enabled)
        if (epoch(stamp) == null || read(key, default) != enabled) editor.putString(stamp, randomEpoch())
        return editor.commit()
    }

    private fun epoch(key: String): String? = runCatching {
        preferences.getString(key, null)?.takeIf {
            it.length == 36 && UUID.fromString(it).toString() == it
        }
    }.getOrNull()

    private fun randomEpoch() = UUID.randomUUID().toString()

    private fun read(key: String, default: Boolean): Boolean = runCatching {
        preferences.getBoolean(key, default)
    }.getOrDefault(false)
}
