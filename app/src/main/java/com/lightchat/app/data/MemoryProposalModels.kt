package com.lightchat.app.data

import com.lightchat.app.domain.DreamSourceRevision
import com.lightchat.app.domain.MemoryPolicy
import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import com.lightchat.app.ui.chat.ChatTarget
import com.lightchat.app.ui.chat.RunIdentity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal enum class MemoryProposalOperation { CREATE, UPDATE }
internal enum class MemoryProposalState { PENDING_REVIEW, APPROVED, REJECTED, STALE }
internal enum class MemoryProposalReviewResult {
    APPLIED, REJECTED, STALE, ALREADY_REVIEWED, NOT_FOUND, BUSY, FAILED, DENIED,
}

/** Exact bounded model input; no asserted scope, source ID, sensitivity or confidence. */
@ConsistentCopyVisibility
internal data class MemoryProposalRequest private constructor(
    val operation: MemoryProposalOperation,
    val category: MemoryCategory,
    val content: String,
    val sourceQuote: String,
    val targetRef: String?,
) {
    override fun toString(): String = "MemoryProposalRequest(redacted)"

    companion object {
        const val MAX_CHARS = 800
        const val MAX_JSON_CHARS = 12 * 1024
        private val refPattern = Regex("[A-Za-z0-9_-]{1,128}")

        fun parse(argumentsJson: String): MemoryProposalRequest? = runCatching {
            require(argumentsJson.length in 2..MAX_JSON_CHARS)
            val fields = FlatStringObject(argumentsJson).parse()
            val op = MemoryProposalOperation.valueOf(requireNotNull(fields["operation"]))
            val keys = setOf("operation", "category", "content", "source_quote")
            require(fields.keys == (if (op == MemoryProposalOperation.UPDATE) keys + "target_ref" else keys))
            val raw = requireNotNull(fields["content"])
            val quote = requireNotNull(fields["source_quote"])
            require(validText(raw) && validText(quote))
            val content = MemoryPolicy.normalizeContent(raw)
            require(content == MemoryPolicy.normalizeContent(quote) && MemoryPolicy.canAutoSave(content))
            val reference = fields["target_ref"]
            if (reference != null) require(refPattern.matches(reference))
            MemoryProposalRequest(op, MemoryCategory.valueOf(requireNotNull(fields["category"])),
                content, quote, reference)
        }.getOrNull()

        internal fun validText(text: String): Boolean =
            text.length in 1..MAX_CHARS && text.isNotBlank() &&
                DreamSourceRevision.wellFormedUtf16(text) &&
                text.none { it.isISOControl() && it != '\n' && it != '\r' && it != '\t' }
    }

    /**
     * Bounded flat-strings-only JSON grammar; decode escaped names BEFORE
     * duplicate checking. Ordinary JSON tree parsing alone collapses duplicate
     * member names. No numbers, arrays, objects, nulls or coercion.
     */
    private class FlatStringObject(private val text: String) {
        private var position = 0
        private fun whitespace() {
            while (position < text.length && text[position] in charArrayOf(' ', '\t', '\r', '\n')) position++
        }
        private fun take(ch: Char): Boolean {
            whitespace()
            if (position == text.length || text[position] != ch) return false
            position++
            return true
        }
        private fun quoted(): String {
            whitespace()
            val start = position
            require(position < text.length && text[position++] == '"')
            while (position < text.length) {
                val ch = text[position++]
                when {
                    ch == '"' -> {
                        val item = Json.parseToJsonElement(text.substring(start, position)) as JsonPrimitive
                        require(item.isString && DreamSourceRevision.wellFormedUtf16(item.content))
                        return item.content
                    }
                    ch == '\\' -> {
                        require(position < text.length)
                        val escape = text[position++]
                        if (escape == 'u') {
                            require(position + 4 <= text.length)
                            repeat(4) { require(text[position++] in "0123456789abcdefABCDEF") }
                        } else require(escape in "\"\\/bfnrt")
                    }
                    ch.code < 0x20 -> error("Invalid string")
                }
            }
            error("Unterminated string")
        }
        fun parse(): Map<String, String> {
            require(take('{'))
            val out = LinkedHashMap<String, String>()
            require(!take('}'))
            while (true) {
                val key = quoted()
                require(out.size < 5 && key !in out && take(':'))
                out[key] = quoted()
                if (take('}')) break
                require(take(','))
            }
            whitespace()
            require(position == text.length)
            return out
        }
    }
}

/** Created by the ordinary VM solely from a new USER in a confirmed real
 * SEND/EDIT receipt. Never offered for regenerate/history/import/TEMP. The
 * actual SQLite row and current path are rechecked at enqueue AND review. */
internal class MemoryProposalSource private constructor(
    val identity: RunIdentity,
    val messageId: String,
    val revisionHash: String,
) {
    override fun toString() = "MemoryProposalSource(redacted)"

    companion object {
        const val MAX_SOURCE_CHARS = 20_000

        fun fromCommittedUser(identity: RunIdentity, user: MessageNode): MemoryProposalSource? {
            val target = identity.target as? ChatTarget.Persisted ?: return null
            if (!validId(target.id) || !validId(identity.runId) || !validId(user.id) ||
                user.id == identity.runId || user.conversationId != target.id ||
                user.role != Role.USER || user.status != MessageStatus.COMPLETED ||
                user.content.length !in 1..MAX_SOURCE_CHARS || user.content.isBlank() ||
                user.attachmentIds.isNotEmpty() || MemoryPolicy.containsCredential(user.content)
            ) return null
            val hash = DreamSourceRevision.hash(user) ?: return null
            return MemoryProposalSource(identity, user.id, hash)
        }

        internal fun validId(id: String): Boolean = id.length in 1..128 && id == id.trim() &&
            id.none(Char::isISOControl) && DreamSourceRevision.wellFormedUtf16(id)
    }
}

/** Pure exact evidence rules reused at admission and user approval. */
internal object MemoryProposalPolicy {
    const val TTL_MS = 7L * 24L * 60L * 60L * 1000L
    const val MAX_PENDING = 128
    const val MAX_STORED = 2048

    fun validatesSource(
        identity: RunIdentity, sourceId: String, sourceHash: String,
        message: MessageNode, content: String, quote: String,
    ): Boolean {
        val candidate = MemoryProposalSource.fromCommittedUser(identity, message) ?: return false
        return candidate.messageId == sourceId && candidate.revisionHash == sourceHash &&
            MemoryProposalRequest.validText(quote) && MemoryProposalRequest.validText(content) &&
            content == MemoryPolicy.normalizeContent(quote) &&
            MemoryPolicy.canAutoSave(content) && message.content.contains(quote)
    }

    fun dedupKey(sourceId: String, operation: MemoryProposalOperation, content: String, targetId: String?): String =
        DreamSourceRevision.framedHash(listOf("model-memory-proposal-v1", sourceId, operation.name,
            MemoryPolicy.contentHash(content), targetId.orEmpty()))

    /** Public opaque receipt, deterministically linked to this local random id without exposing it. */
    fun receipt(id: String): String = "p_" + MemoryPolicy.contentHash(id).take(24)

    /** A stamp from a revoked local grant can never be made current by
     * re-enabling it. Actual stamp reads share the privacy controller monitor. */
    fun sameConsent(expected: String, current: String?): Boolean =
        expected.isNotBlank() && expected == current

    /**
     * Run only in an explicitly user-approved writer transaction. Stage the
     * complete atomic memory/version/source/status plan, then order its final
     * local authorization against revocation. The caller rolls back when false.
     * A later revocation does not retrospectively undo an already authorized
     * user commit; no monitor spans storage I/O.
     */
    fun stageAuthorizedApproval(
        expected: String,
        current: () -> String?,
        stage: () -> Unit,
        markSuccessful: () -> Unit,
    ): Boolean {
        stage()
        if (!sameConsent(expected,current())) return false
        markSuccessful()
        return true
    }

    fun activeAt(createdAt: Long, expiresAt: Long, now: Long): Boolean =
        createdAt >= 0 && expiresAt > createdAt && now in createdAt until expiresAt
}

/** Local review screen value; a terminal item has its duplicate raw text erased. */
internal data class MemoryProposal(
    val id: String,
    val operation: MemoryProposalOperation,
    val state: MemoryProposalState,
    val conversationId: String,
    val sourceMessageId: String,
    val sourceQuote: String,
    val content: String,
    val category: MemoryCategory,
    val createdAt: Long,
    val expiresAt: Long,
    val reviewedAt: Long? = null,
    val targetMemoryId: String? = null,
    val targetVersion: Int? = null,
    val targetContent: String? = null,
    val sourceProfileId: String? = null,
    val sourceModelId: String? = null,
    val minimumSensitivity: MemorySensitivity = MemorySensitivity.NORMAL,
) {
    val receipt: String = MemoryProposalPolicy.receipt(id)
    override fun toString() = "MemoryProposal(state=$state, operation=$operation, redacted)"
}

internal data class MemoryProposalCursor(val createdAt: Long, val id: String)
internal data class MemoryProposalPage(
    val items: List<MemoryProposal> = emptyList(),
    val next: MemoryProposalCursor? = null,
    val busy: Boolean = false,
    val failed: Boolean = false,
)

internal sealed interface MemoryProposalToolResult {
    data class Pending(val receipt: String) : MemoryProposalToolResult
    data object Denied : MemoryProposalToolResult
    /** An interrupted/failed storage outcome is not a claimed pending receipt. */
    data object Unconfirmed : MemoryProposalToolResult

    /** A committed local receipt says pending human review, never "remembered". */
    fun wireContent(): String = buildJsonObject {
        put("status", when (this@MemoryProposalToolResult) {
            is Pending -> "pending_review"
            Denied -> "denied"
            Unconfirmed -> "unconfirmed"
        })
        put("stored_as_memory", false)
        if (this@MemoryProposalToolResult is Pending) put("receipt", this@MemoryProposalToolResult.receipt)
    }.toString()
}
