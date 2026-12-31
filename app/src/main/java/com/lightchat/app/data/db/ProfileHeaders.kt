package com.lightchat.app.data.db

import com.lightchat.app.data.backup.BackupRedaction
import com.lightchat.app.data.security.SecretCipher
import com.lightchat.app.data.security.SecretDecryptionException

/** Only header names and public routing metadata are visible to the UI. In
 * particular, Host must remain detectable by the sensitive-memory gate.
 * A versioned envelope is distinguishable from old JSON map rows.
 */
internal object ProfileHeaders {
    private const val PREFIX = "lc-headers-v1:"

    fun mask(values: Map<String, String>) = values.mapValues { (key, value) ->
        if (BackupRedaction.portable(key, value)) value else ""
    }

    fun metadata(raw: String): Map<String, String> = if (raw.startsWith(PREFIX)) {
        mask(JsonCodec.decodeHeaders(raw.removePrefix(PREFIX).substringBefore('\n')))
    } else mask(JsonCodec.decodeHeaders(raw))

    fun protect(values: Map<String, String>, cipher: SecretCipher): String {
        val json = JsonCodec.encodeHeaders(values)
        if (values.all { (name, value) -> BackupRedaction.portable(name, value) }) return json
        return PREFIX + JsonCodec.encodeHeaders(mask(values)) + "\n" + cipher.encrypt(json)
    }

    fun network(raw: String, cipher: SecretCipher): Map<String, String> {
        if (!raw.startsWith(PREFIX)) return JsonCodec.decodeHeaders(raw)
        val result = JsonCodec.decodeHeaders(cipher.decrypt(raw.substringAfter('\n', "")))
        if (result.isEmpty() || mask(result) != metadata(raw)) {
            throw SecretDecryptionException("Stored header metadata is inconsistent.")
        }
        return result
    }

    fun needsProtection(raw: String): Boolean = !raw.startsWith(PREFIX) &&
        JsonCodec.decodeHeaders(raw).any { (key, value) -> !BackupRedaction.portable(key, value) }
}
