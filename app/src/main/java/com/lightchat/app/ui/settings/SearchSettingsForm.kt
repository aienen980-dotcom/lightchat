package com.lightchat.app.ui.settings

import com.lightchat.app.data.SearchSettingsRepository

/**
 * Parses the optional numeric search fields on the settings screen. Out-of-range
 * or malformed input returns null so the screen can show a localized error
 * instead of persisting a coerced value.
 */
internal object SearchSettingsForm {
    fun parseResults(raw: String, max: Int = SearchSettingsRepository.MAX_RESULTS): Int? {
        val value = raw.trim().toIntOrNull() ?: return null
        return value.takeIf {
            it in SearchSettingsRepository.MIN_RESULTS..max
        }
    }

    fun parseTimeout(raw: String): Int? {
        val value = raw.trim().toIntOrNull() ?: return null
        return value.takeIf {
            it in SearchSettingsRepository.MIN_TIMEOUT_SECONDS..SearchSettingsRepository.MAX_TIMEOUT_SECONDS
        }
    }
}
