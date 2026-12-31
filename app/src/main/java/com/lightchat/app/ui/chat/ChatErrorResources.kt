package com.lightchat.app.ui.chat

import android.content.Context
import androidx.annotation.StringRes
import com.lightchat.app.R
import com.lightchat.app.network.ChatErrorKind

/**
 * Maps network error kinds to localized chat strings. Kept separate from the
 * ViewModel so the mapping can be unit tested against plain resource ids.
 */
object ChatErrorResources {

    const val MAX_DETAIL_LENGTH = 400

    @StringRes
    fun messageRes(kind: ChatErrorKind): Int = when (kind) {
        ChatErrorKind.AUTH -> R.string.chat_error_auth
        ChatErrorKind.FORBIDDEN -> R.string.chat_error_forbidden
        ChatErrorKind.NOT_FOUND -> R.string.chat_error_not_found
        ChatErrorKind.RATE_LIMIT -> R.string.chat_error_rate_limit
        ChatErrorKind.SERVER -> R.string.chat_error_server
        ChatErrorKind.TIMEOUT -> R.string.chat_error_timeout
        ChatErrorKind.NETWORK -> R.string.chat_error_network
        ChatErrorKind.INVALID_REQUEST -> R.string.chat_error_invalid_request
        ChatErrorKind.CONTEXT_LENGTH -> R.string.chat_error_context_length
        ChatErrorKind.UNSUPPORTED_PROTOCOL -> R.string.chat_error_unsupported_protocol
        ChatErrorKind.UNKNOWN -> R.string.chat_error_unknown
    }

    /** Human-readable one-tap-error text. Keeps detail lines bounded so banners stay usable. */
    fun describe(context: Context, kind: ChatErrorKind, detail: String? = null): String {
        if (detail == com.lightchat.app.network.MODEL_STREAM_FRAME_LIMIT_DETAIL) {
            return context.getString(R.string.chat_stream_frame_limit)
        }
        if (detail == com.lightchat.app.network.MEMORY_PRIVACY_DENIED_DETAIL) {
            return context.getString(R.string.chat_memory_privacy_dispatch_denied)
        }
        val base = context.getString(messageRes(kind))
        val trimmed = detail?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_DETAIL_LENGTH)
        return if (trimmed == null) {
            base
        } else {
            context.getString(R.string.chat_error_with_detail, base, trimmed)
        }
    }
}
