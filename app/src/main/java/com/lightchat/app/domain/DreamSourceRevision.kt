package com.lightchat.app.domain

import com.lightchat.app.model.MessageNode
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Shared exact textual user-source revision identity for journal keys and
 * verified evidence. Never normalize the actual raw text for revision
 * identity. Parent absence and a present parent are distinctly framed.
 * Version 2 is intentionally introduced before any durable dream data exists.
 */
internal object DreamSourceRevision {
    fun canHash(message: MessageNode): Boolean =
        listOfNotNull(message.id, message.conversationId, message.parentId, message.content)
            .all(::wellFormedUtf16)

    fun hash(message: MessageNode): String? {
        if (!canHash(message)) return null
        return framedHash(listOf(
            "dream-source-v2",
            message.id, message.conversationId,
            if (message.parentId == null) "absent-parent" else "present-parent",
            message.parentId.orEmpty(),
            message.role.name, message.status.name,
            message.createdAt.toString(), message.updatedAt.toString(), message.content,
        ))
    }

    /** Deterministic length-prefixed UTF-8 hash; callers supply well-formed fields. */
    fun framedHash(fields: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (field in fields) {
            val bytes = field.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
            digest.update(bytes)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun wellFormedUtf16(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            val ch = value[i++]
            if (Character.isHighSurrogate(ch)) {
                if (i >= value.length || !Character.isLowSurrogate(value[i++])) return false
            } else if (Character.isLowSurrogate(ch)) return false
        }
        return true
    }
}
