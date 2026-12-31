package com.lightchat.app.domain

import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemorySource
import java.security.MessageDigest
import java.util.Locale

enum class MemoryValidationError {
    EMPTY,
    TOO_LONG,
    SCOPE_ID_REQUIRED,
    SCOPE_ID_TOO_LONG,
    IMPORTANCE_OUT_OF_RANGE,
    CONFIDENCE_OUT_OF_RANGE,
    CREDENTIAL,
}

/**
 * Pure validation and normalization rules for long-term memories.
 *
 * Credentials are never auto-saved: automatic extraction (future dream jobs)
 * must gate on [containsCredential], and even manual input rejects credential
 * patterns so a pasted API key does not end up in memory and prompt context.
 */
object MemoryPolicy {
    const val MAX_CONTENT_CHARS = 4000
    const val MAX_SCOPE_ID_CHARS = 128
    const val MIN_IMPORTANCE = 1
    const val MAX_IMPORTANCE = 5

    private val privateKey = Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----")
    private val openAiKey = Regex("\\bsk-[A-Za-z0-9_-]{16,}\\b")
    private val awsKey = Regex("\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b")
    private val githubToken = Regex("\\bgh[pousr]_[A-Za-z0-9]{20,}\\b")
    private val slackToken = Regex("\\bxox[baprs]-[A-Za-z0-9-]{10,}\\b")
    private val googleKey = Regex("\\bAIza[0-9A-Za-z_-]{20,}\\b")
    private val jwt = Regex("\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\b")
    private val bearer = Regex("\\bBearer\\s+[A-Za-z0-9._-]{12,}", RegexOption.IGNORE_CASE)
    private val secretAssignment = Regex(
        "(?i)(password|passwd|pwd|密码|口令|api[_ -]?key|access[_ -]?token|secret|验证码|校验码|otp)" +
            "\\s*[:：=是为]\\s*\\S{4,}",
    )
    private val longDigits = Regex("\\d(?:[ -]?\\d){12,18}")

    /** Normalizes line endings and trims outer whitespace without changing wording. */
    fun normalizeContent(raw: String): String =
        raw.replace("\r\n", "\n").replace('\r', '\n').trim()

    /** Lowercased, whitespace-collapsed text used for duplicate/retrieval matching. */
    fun normalizeForSearch(raw: String): String =
        normalizeContent(raw).lowercase(Locale.ROOT).replace(Regex("\\s+"), " ").trim()

    /** Stable hash of normalized content used by deletion tombstones. */
    fun contentHash(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalizeForSearch(raw).toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** Returns the canonical scope id (empty for GLOBAL), or null if invalid. */
    fun normalizeScopeId(scope: MemoryScope, raw: String): String? {
        if (scope == MemoryScope.GLOBAL) return ""
        val id = raw.trim()
        if (id.isEmpty() || id.length > MAX_SCOPE_ID_CHARS) return null
        return id
    }

    fun validateDraft(
        scope: MemoryScope,
        scopeId: String,
        content: String,
        importance: Int,
        confidence: Double,
    ): MemoryValidationError? {
        val clean = normalizeContent(content)
        if (clean.isEmpty()) return MemoryValidationError.EMPTY
        if (clean.length > MAX_CONTENT_CHARS) return MemoryValidationError.TOO_LONG
        if (normalizeScopeId(scope, scopeId) == null) {
            return if (scopeId.trim().length > MAX_SCOPE_ID_CHARS) {
                MemoryValidationError.SCOPE_ID_TOO_LONG
            } else {
                MemoryValidationError.SCOPE_ID_REQUIRED
            }
        }
        if (importance !in MIN_IMPORTANCE..MAX_IMPORTANCE) {
            return MemoryValidationError.IMPORTANCE_OUT_OF_RANGE
        }
        if (!confidence.isFinite() || confidence !in 0.0..1.0) {
            return MemoryValidationError.CONFIDENCE_OUT_OF_RANGE
        }
        if (containsCredential(clean)) return MemoryValidationError.CREDENTIAL
        return null
    }

    /** True when [text] looks like it contains a password/key/token credential. */
    fun containsCredential(text: String): Boolean {
        if (privateKey.containsMatchIn(text) || jwt.containsMatchIn(text)) return true
        if (openAiKey.containsMatchIn(text) || awsKey.containsMatchIn(text)) return true
        if (githubToken.containsMatchIn(text) || slackToken.containsMatchIn(text)) return true
        if (googleKey.containsMatchIn(text) || bearer.containsMatchIn(text)) return true
        if (secretAssignment.containsMatchIn(text)) return true
        return longDigits.findAll(text).any { match ->
            val digits = match.value.count { it.isDigit() }
            digits in 13..19
        }
    }

    /** Automatic capture is only allowed for non-empty, non-credential content. */
    fun canAutoSave(text: String): Boolean {
        val clean = normalizeContent(text)
        return clean.isNotEmpty() && clean.length <= MAX_CONTENT_CHARS && !containsCredential(clean)
    }

    /** A compact single-line version safe to place into a prompt. */
    fun promptLine(content: String, maxChars: Int = 600): String =
        content.replace(Regex("[\\u0000-\\u001F\\u007F]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(maxChars)

    /** Creates a normalized copy of [draft] when its fields are valid. */
    fun sanitize(draft: MemoryItem): MemoryItem? {
        val scopeId = normalizeScopeId(draft.scope, draft.scopeId) ?: return null
        if (validateDraft(draft.scope, scopeId, draft.content, draft.importance, draft.confidence) != null) {
            return null
        }
        val cleanSources = draft.sources
            .map { MemorySource(it.conversationId.trim(), it.messageId?.trim()?.takeIf(String::isNotEmpty)) }
            .filter { it.conversationId.isNotEmpty() }
            .distinct()
        return draft.copy(
            scopeId = scopeId,
            content = normalizeContent(draft.content),
            sources = cleanSources,
            category = draft.category,
            sensitivity = draft.sensitivity,
        )
    }

    fun categoryLabel(category: MemoryCategory, zh: Boolean): String = if (zh) {
        when (category) {
            MemoryCategory.FACT -> "事实"
            MemoryCategory.PREFERENCE -> "偏好"
            MemoryCategory.PROJECT -> "项目"
            MemoryCategory.EVENT -> "事件"
            MemoryCategory.INSTRUCTION -> "要求"
            MemoryCategory.OTHER -> "其他"
        }
    } else {
        when (category) {
            MemoryCategory.FACT -> "fact"
            MemoryCategory.PREFERENCE -> "preference"
            MemoryCategory.PROJECT -> "project"
            MemoryCategory.EVENT -> "event"
            MemoryCategory.INSTRUCTION -> "instruction"
            MemoryCategory.OTHER -> "other"
        }
    }

}
