package com.lightchat.app.domain

import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemorySensitivity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Bounded, fail-closed wire boundary for the inactive pure dream proposal flow.
 * Decode actual UTF-8 bytes rather than accepting a lossy replacement string.
 * Ordinary tree parsing alone can collapse duplicate keys or accept/coerce
 * non-JSON primitive syntax, so check the grammar and decoded key uniqueness
 * before passing a small valid tree to the existing typed validator.
 *
 * Only a proposed, locally validated plan can emerge. There is no persistence,
 * scheduling, network request, tool execution, or model-defined authority here.
 */
object DreamSuggestionCodec {
    const val MAX_JSON_BYTES = 64 * 1024
    const val MAX_JSON_DEPTH = 8
    private const val MAX_NUMBER_CHARS = 64
    private const val MAX_OPAQUE_HANDLE_NUMBER = 128

    private val rootKeys = setOf("schema_version", "batch_id", "changes")
    private val changeKeys = setOf(
        "operation", "scope", "category", "content", "confidence", "importance",
        "sensitivity", "evidence_kind", "sources", "reason", "target_id", "expected_version",
    )
    private val scopeKeys = setOf("type", "ref")
    private val sourceKeys = setOf("id", "quote")
    private val integerPattern = Regex("-?(?:0|[1-9][0-9]*)")

    fun decodeAndValidate(rawUtf8: ByteArray, context: DreamValidationContext): DreamValidationResult {
        if (!context.enabled) return DreamValidationResult.Rejected(DreamRejection.DISABLED)
        if (context.expectedGeneration < 0L || context.expectedGeneration != context.currentGeneration) {
            return DreamValidationResult.Rejected(DreamRejection.STALE_GENERATION)
        }
        if (rawUtf8.isEmpty() || rawUtf8.size > MAX_JSON_BYTES) return invalidResult()

        return try {
            val text = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(rawUtf8)).toString()
            SyntaxGate(text).check()
            val root = Json.parseToJsonElement(text).exactObject(rootKeys)
            val changes = root["changes"].boundedArray(0, DreamProposalValidator.MAX_CHANGES)
                .map { decodeChange(it, context) }
            val typed = DreamSuggestionBatch(
                batchId = root["batch_id"].strictString(),
                changes = changes,
                schemaVersion = root["schema_version"].strictInt(),
            )
            DreamProposalValidator.validate(typed, context)
        } catch (_: CharacterCodingException) {
            invalidResult()
        } catch (_: IllegalArgumentException) {
            // Includes normal serialization/number/enum failures. Do not
            // expose parser messages, offsets, keys, raw payload or stack.
            invalidResult()
        }
    }

    private fun decodeChange(element: JsonElement, context: DreamValidationContext): DreamChangeSuggestion {
        val obj = element.exactObject(changeKeys)
        val scope = obj["scope"].exactObject(scopeKeys)
        val scopeType = MemoryScope.valueOf(scope["type"].strictString())
        val scopeRef = scope["ref"].strictString()
        // Wire references are symbolic, never the application's raw IDs.
        val scopeId = when (scopeType) {
            MemoryScope.CONVERSATION -> {
                if (scopeRef != "target") invalid()
                context.conversationId
            }
            MemoryScope.ASSISTANT -> {
                if (scopeRef != "assistant") invalid()
                context.assistantId ?: invalid()
            }
            MemoryScope.GLOBAL -> {
                if (scopeRef != "global") invalid()
                ""
            }
        }

        val evidence = obj["sources"].boundedArray(1, DreamProposalValidator.MAX_EVIDENCE).map {
            val source = it.exactObject(sourceKeys)
            DreamEvidence(
                sourceHandle = opaqueHandle(source["id"].strictString(), 's'),
                quote = source["quote"].strictString(),
            )
        }
        // All keys must exist, including explicit JSON nulls for CREATE.
        val target = if (obj["target_id"] == JsonNull) null else opaqueHandle(obj["target_id"].strictString(), 'm')
        val version = if (obj["expected_version"] == JsonNull) null else obj["expected_version"].strictInt()
        return DreamChangeSuggestion(
            operation = DreamOperation.valueOf(obj["operation"].strictString()),
            scope = MemoryScopeRef(scopeType, scopeId),
            category = MemoryCategory.valueOf(obj["category"].strictString()),
            content = obj["content"].strictString(),
            confidence = obj["confidence"].strictConfidence(),
            importance = obj["importance"].strictInt(),
            sensitivity = MemorySensitivity.valueOf(obj["sensitivity"].strictString()),
            evidenceKind = DreamEvidenceKind.valueOf(obj["evidence_kind"].strictString()),
            evidence = evidence,
            reason = obj["reason"].strictString(),
            targetHandle = target,
            expectedVersion = version,
        )
    }

    private fun JsonElement?.exactObject(keys: Set<String>): JsonObject {
        val obj = this as? JsonObject ?: invalid()
        if (obj.keys != keys) invalid()
        return obj
    }

    private fun JsonElement?.boundedArray(min: Int, max: Int): JsonArray {
        val array = this as? JsonArray ?: invalid()
        if (array.size !in min..max) invalid()
        return array
    }

    private fun JsonElement?.strictString(): String {
        val primitive = this as? JsonPrimitive ?: invalid()
        if (!primitive.isString) invalid()
        return primitive.content
    }

    private fun JsonElement?.numberText(): String {
        val primitive = this as? JsonPrimitive ?: invalid()
        if (primitive == JsonNull || primitive.isString) invalid()
        return primitive.content
    }

    private fun JsonElement?.strictInt(): Int {
        val number = numberText()
        if (!integerPattern.matches(number)) invalid()
        return number.toIntOrNull() ?: invalid()
    }

    private fun JsonElement?.strictConfidence(): Double {
        val number = numberText()
        // Bound exponent magnitude before exact decimal arithmetic. A
        // confidence must be representable as a finite nonnegative Double;
        // a positive value may not silently underflow to zero.
        val exponentAt = number.indexOfFirst { it == 'e' || it == 'E' }
        if (exponentAt >= 0) {
            val exponent = number.substring(exponentAt + 1).toIntOrNull() ?: invalid()
            if (exponent !in -308..308) invalid()
        }
        val exact = number.toBigDecimalOrNull() ?: invalid()
        if (exact < BigDecimal.ZERO || exact > BigDecimal.ONE) invalid()
        val value = exact.toDouble()
        if (!value.isFinite() || (exact.signum() > 0 && value == 0.0)) invalid()
        return value
    }

    private fun opaqueHandle(value: String, prefix: Char): String {
        if (value.length !in 2..4 || value[0] != prefix || value[1] !in '1'..'9' ||
            !value.substring(1).all { it in '0'..'9' }
        ) invalid()
        val index = value.substring(1).toIntOrNull() ?: invalid()
        if (index !in 1..MAX_OPAQUE_HANDLE_NUMBER) invalid()
        return value
    }

    /**
     * The same strict raw grammar and decoded duplicate-key detector is also
     * useful for provider memory-tool envelopes, which are more deeply nested
     * than the dream payload. This does not decode or run any dream operation.
     */
    internal fun validProviderToolEnvelope(text: String): Boolean {
        if (text.isEmpty() || text.length > 2 * 1024 * 1024) return false
        return try {
            SyntaxGate(text, maxDepth = 32).check()
            true
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private fun invalidResult() = DreamValidationResult.Rejected(DreamRejection.INVALID_BATCH)
    private fun invalid(): Nothing = throw IllegalArgumentException("Invalid structured dream response")

    /**
     * Preflight JSON grammar scanner. Container recursion is bounded before
     * recursion, total text by the caller's byte limit. Keys are decoded using
     * JSON escape rules before comparison, so escaped spellings cannot hide
     * duplicates. The real JSON library constructs the eventual tree.
     */
    private class SyntaxGate(
        private val text: String,
        private val maxDepth: Int = MAX_JSON_DEPTH,
    ) {
        private var pos = 0

        fun check() {
            value(0)
            whitespace()
            if (pos != text.length) invalid()
        }

        private fun peek(): Char = if (pos < text.length) text[pos] else '\u0000'
        private fun take(ch: Char): Boolean {
            if (pos >= text.length || text[pos] != ch) return false
            pos++
            return true
        }
        private fun expect(ch: Char) {
            if (!take(ch)) invalid()
        }
        private fun whitespace() {
            while (pos < text.length && (text[pos] == ' ' || text[pos] == '\t' ||
                    text[pos] == '\r' || text[pos] == '\n')) pos++
        }

        private fun value(depth: Int) {
            whitespace()
            when (peek()) {
                '{' -> obj(depth + 1)
                '[' -> array(depth + 1)
                '"' -> string()
                't' -> literal("true")
                'f' -> literal("false")
                'n' -> literal("null")
                '-', in '0'..'9' -> number()
                else -> invalid()
            }
        }

        private fun obj(depth: Int) {
            if (depth > maxDepth) invalid()
            expect('{')
            whitespace()
            if (take('}')) return
            val names = HashSet<String>()
            while (true) {
                whitespace()
                val name = string()
                if (!names.add(name)) invalid()
                whitespace()
                expect(':')
                value(depth)
                whitespace()
                if (take('}')) return
                expect(',')
            }
        }

        private fun array(depth: Int) {
            if (depth > maxDepth) invalid()
            expect('[')
            whitespace()
            if (take(']')) return
            while (true) {
                value(depth)
                whitespace()
                if (take(']')) return
                expect(',')
            }
        }

        private fun literal(expected: String) {
            if (!text.startsWith(expected, pos)) invalid()
            pos += expected.length
        }

        private fun string(): String {
            expect('"')
            val decoded = StringBuilder()
            while (pos < text.length) {
                when (val ch = text[pos++]) {
                    '"' -> return decoded.toString().also { if (!wellFormedUtf16(it)) invalid() }
                    '\\' -> decoded.append(escape())
                    in '\u0000'..'\u001f' -> invalid()
                    else -> decoded.append(ch)
                }
            }
            invalid()
        }

        private fun escape(): Char {
            if (pos >= text.length) invalid()
            return when (val ch = text[pos++]) {
                '"', '\\', '/' -> ch
                'b' -> '\b'
                'f' -> '\u000c'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    var code = 0
                    repeat(4) {
                        if (pos >= text.length) invalid()
                        val digit = when (val hex = text[pos++]) {
                            in '0'..'9' -> hex - '0'
                            in 'a'..'f' -> hex - 'a' + 10
                            in 'A'..'F' -> hex - 'A' + 10
                            else -> invalid()
                        }
                        code = code * 16 + digit
                    }
                    code.toChar()
                }
                else -> invalid()
            }
        }

        private fun number() {
            val start = pos
            take('-')
            if (take('0')) {
                if (peek() in '0'..'9') invalid()
            } else {
                if (peek() !in '1'..'9') invalid()
                digits()
            }
            if (take('.')) digits()
            if (take('e') || take('E')) {
                if (!take('+')) take('-')
                digits()
            }
            if (pos - start > MAX_NUMBER_CHARS) invalid()
        }

        private fun digits() {
            if (peek() !in '0'..'9') invalid()
            while (peek() in '0'..'9') pos++
        }

        private fun wellFormedUtf16(value: String): Boolean {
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
}
