package com.lightchat.app.data.backup

import java.util.Locale

/** Unknown headers may be credentials even if their names look harmless.
 * Only narrowly typed, public routing/version metadata can travel in JSON.
 */
object BackupRedaction {
    private val safeValues = mapOf(
        "anthropic-version" to Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"),
        "x-client-version" to Regex("[0-9]{1,6}([.][0-9]{1,6}){1,3}"),
        "x-routing-region" to Regex("[a-z]{2,4}(-[a-z]{2,10}){1,2}-[0-9]{1,2}"),
    )

    fun isSensitiveHeader(name: String): Boolean = name.trim().lowercase(Locale.ROOT) !in safeValues

    fun portable(name: String, value: String): Boolean =
        safeValues[name.lowercase(Locale.ROOT)]?.matches(value) == true

    fun exportableHeaders(headers: Map<String, String>): Map<String, String> =
        headers.filter { (name, value) -> portable(name, value) }
}
