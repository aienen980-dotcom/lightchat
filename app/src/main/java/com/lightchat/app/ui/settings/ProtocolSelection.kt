package com.lightchat.app.ui.settings

import com.lightchat.app.model.ApiProtocol

/**
 * Pure selection rules for the protocol row in the profile editor.
 *
 * Options always come from [ApiProtocol.implementedValues], so flipping an
 * [ApiProtocol.implemented] flag is the only change needed to offer a protocol.
 * Stored or restored names that are no longer available fall back to the first
 * implemented protocol (or OpenAI Chat Completions if none is flagged).
 */
object ProtocolSelection {

    val options: List<ApiProtocol>
        get() = ApiProtocol.implementedValues

    fun resolve(
        savedName: String?,
        options: List<ApiProtocol> = ApiProtocol.implementedValues,
    ): ApiProtocol = options.firstOrNull { it.name == savedName } ?: fallback(options)

    fun resolveStored(
        stored: ApiProtocol,
        options: List<ApiProtocol> = ApiProtocol.implementedValues,
    ): ApiProtocol = stored.takeIf { it in options } ?: fallback(options)

    fun fallback(options: List<ApiProtocol>): ApiProtocol =
        options.firstOrNull() ?: ApiProtocol.OPENAI_CHAT_COMPLETIONS

    fun canChoose(options: List<ApiProtocol> = ApiProtocol.implementedValues): Boolean =
        options.size > 1

    fun labels(options: List<ApiProtocol> = ApiProtocol.implementedValues): Array<String> =
        options.map { it.displayName }.toTypedArray()

    fun checkedIndex(options: List<ApiProtocol>, selected: ApiProtocol): Int =
        options.indexOf(selected)
}
