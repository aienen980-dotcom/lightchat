package com.lightchat.app.ui.chat

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Turns model-emitted pseudo-tool XML inside reasoning text into short,
 * human-readable status parts. It never executes anything and is display-only:
 * the persisted message content/reasoning is untouched.
 *
 * Recognized shapes (case-insensitive):
 *  - `<tool name="search|fetch">...</tool>` (also `invoke`, `tool_call`,
 *    `function_call` with a search/fetch-ish name attribute)
 *  - `<search>...</search>`, `<web_search>...</web_search>`,
 *    `<fetch>...</fetch>`, `<browse>...</browse>`
 *
 * Unknown tags, malformed blocks at rest, and ordinary prose (including math
 * such as `a < b`) are left untouched. While [parse] runs with
 * `streaming = true`, a recognized block that has not closed yet is replaced
 * with a pending tool part (and a partial tag prefix at the very end is
 * stripped), so raw tags never flash in the reasoning panel.
 */
internal object ReasoningSanitizer {

    enum class Kind { SEARCH, FETCH, OTHER }

    sealed interface Part {
        data class Text(val text: String) : Part
        data class Tool(
            val kind: Kind,
            val target: String? = null,
            val pending: Boolean = false,
        ) : Part
    }

    private const val MAX_TARGET_CHARS = 80

    private val DIRECT_TAGS = mapOf(
        "search" to Kind.SEARCH,
        "web_search" to Kind.SEARCH,
        "websearch" to Kind.SEARCH,
        "web-search" to Kind.SEARCH,
        "fetch" to Kind.FETCH,
        "browse" to Kind.FETCH,
    )
    private val CONTAINER_TAGS = setOf("tool", "invoke", "tool_call", "function_call")
    private val ALL_TAGS: Set<String> = DIRECT_TAGS.keys + CONTAINER_TAGS

    private val FETCH_HINTS = listOf(
        "fetch", "browse", "open_url", "openurl", "open_page", "openpage",
        "read_page", "readpage", "read_url", "readurl", "get_url", "geturl",
        "visit", "http",
    )
    private val SEARCH_TAG_NAMES = listOf("query", "q", "search_query", "keywords", "keyword")
    private val FETCH_TAG_NAMES = listOf("url", "uri", "link", "href", "endpoint")

    private val REGEX_OPTIONS = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    private val NAME_ATTR = Regex(
        """\b(?:name|tool_name|tool)\s*=\s*(?:"([^"]*)"|'([^']*)'|([A-Za-z0-9_.:-]+))""",
        RegexOption.IGNORE_CASE,
    )
    private val PARTIAL_NAME_ATTR = Regex(
        """\b(?:name|tool_name|tool)\s*=\s*["']?([A-Za-z0-9_.:-]*)""",
        RegexOption.IGNORE_CASE,
    )
    private val JSON_NAME = Regex(
        "\"name\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"",
        RegexOption.IGNORE_CASE,
    )
    private val FIRST_TAG = Regex("""<([A-Za-z_][A-Za-z0-9_-]*)\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val XML_TAG = Regex("""<[A-Za-z/!][^>]*>""")
    private val WHITESPACE = Regex("""\s+""")
    private val QUERY_TAG_ANY = Regex(
        """<(?:query|q|search_query|keywords)\b[^>]*>.*?</(?:query|q|search_query|keywords)\s*>""",
        REGEX_OPTIONS,
    )
    private val URL_TAG_ANY = Regex(
        """<(?:url|uri|link|href|endpoint)\b[^>]*>.*?</(?:url|uri|link|href|endpoint)\s*>""",
        REGEX_OPTIONS,
    )
    private val closingTagRegexes = ConcurrentHashMap<String, Regex>()
    private val tagContentRegexes = ConcurrentHashMap<String, Regex>()
    private val parameterRegexes = ConcurrentHashMap<List<String>, Regex>()
    private val jsonFieldRegexes = ConcurrentHashMap<String, Regex>()

    private data class OpeningTag(
        val tagName: String,
        val kind: Kind,
        val selfClosing: Boolean,
        val end: Int,
    )

    private data class PartialTag(val pendingKind: Kind?)

    /** Parses reasoning text into plain-text and summarized-tool parts. */
    fun parse(raw: String, streaming: Boolean = false): List<Part> {
        if (raw.isEmpty()) return emptyList()
        val parts = ArrayList<Part>()
        var textStart = 0
        var index = 0
        while (index < raw.length) {
            val lt = raw.indexOf('<', index)
            if (lt < 0) break
            val open = parseOpeningTag(raw, lt)
            if (open == null) {
                if (streaming) {
                    val partial = parsePartialTail(raw, lt)
                    if (partial != null) {
                        appendText(parts, raw, textStart, lt)
                        partial.pendingKind?.let { parts.add(Part.Tool(it, pending = true)) }
                        textStart = raw.length
                        break
                    }
                }
                index = lt + 1
                continue
            }
            if (open.selfClosing) {
                appendText(parts, raw, textStart, lt)
                parts.add(Part.Tool(open.kind, pending = false))
                textStart = open.end
                index = open.end
                continue
            }
            val close = findClosingTag(raw, open.end, open.tagName)
            if (close != null) {
                appendText(parts, raw, textStart, lt)
                val inner = raw.substring(open.end, close.first)
                val kind = if (open.kind == Kind.OTHER) {
                    inferKindFromInner(inner) ?: Kind.OTHER
                } else {
                    open.kind
                }
                parts.add(Part.Tool(kind, target = extractTarget(kind, inner), pending = false))
                textStart = close.last + 1
                index = textStart
                continue
            }
            if (streaming) {
                // Recognized opening tag without its closing tag yet: keep the
                // content hidden behind a pending status instead of raw XML.
                appendText(parts, raw, textStart, lt)
                parts.add(Part.Tool(open.kind, pending = true))
                textStart = raw.length
                break
            }
            // Malformed at rest: leave the raw block as ordinary text so prose
            // is never swallowed; continue scanning after the opening tag.
            index = open.end
        }
        appendText(parts, raw, textStart, raw.length)
        return parts
    }

    /**
     * Joins parts for display. Tool parts use [toolLabel]; plain prose is
     * preserved exactly when no tool parts exist. Tool summaries sit on their
     * own lines when adjacent text is not already separated by a newline.
     */
    fun render(parts: List<Part>, toolLabel: (Part.Tool) -> String): String {
        if (parts.isEmpty()) return ""
        if (parts.none { it is Part.Tool }) {
            return parts.filterIsInstance<Part.Text>().joinToString("") { it.text }
        }
        val out = StringBuilder()
        var previousWasTool = false
        for (part in parts) {
            when (part) {
                is Part.Text -> {
                    if (part.text.isEmpty()) continue
                    var text = part.text
                    if (previousWasTool) {
                        text = text.trimStart(' ', '\t')
                        if (text.isEmpty()) continue
                        if (!text.startsWith("\n")) out.append('\n')
                    }
                    out.append(text)
                    previousWasTool = false
                }
                is Part.Tool -> {
                    while (out.isNotEmpty() && (out.last() == ' ' || out.last() == '\t')) {
                        out.setLength(out.length - 1)
                    }
                    if (out.isNotEmpty() && !out.endsWith("\n")) out.append('\n')
                    out.append(toolLabel(part))
                    previousWasTool = true
                }
            }
        }
        return out.toString().trim()
    }

    private fun appendText(parts: MutableList<Part>, raw: String, from: Int, to: Int) {
        if (to <= from) return
        val text = raw.substring(from, to)
        if (text.isEmpty()) return
        val last = parts.lastOrNull()
        if (last is Part.Text) {
            parts[parts.lastIndex] = Part.Text(last.text + text)
        } else {
            parts.add(Part.Text(text))
        }
    }

    private fun parseOpeningTag(raw: String, start: Int): OpeningTag? {
        if (start + 1 >= raw.length || raw[start] != '<') return null
        var p = start + 1
        if (!raw[p].isLetter()) return null
        val nameStart = p
        while (p < raw.length && isTagNameChar(raw[p])) p++
        val tagName = raw.substring(nameStart, p).lowercase(Locale.ROOT)
        if (tagName !in ALL_TAGS) return null
        if (p >= raw.length) return null
        if (raw[p] != '>' && raw[p] != '/' && !raw[p].isWhitespace()) return null
        val gt = raw.indexOf('>', p)
        if (gt < 0) return null
        val attrs = raw.substring(p, gt)
        val selfClosing = attrs.trimEnd().endsWith("/")
        return OpeningTag(
            tagName = tagName,
            kind = kindFor(tagName, attrs),
            selfClosing = selfClosing,
            end = gt + 1,
        )
    }

    private fun parsePartialTail(raw: String, start: Int): PartialTag? {
        if (start + 1 >= raw.length) return null
        var p = start + 1
        val closing = raw[p] == '/'
        if (closing) p++
        if (p >= raw.length || !raw[p].isLetter()) return null
        val nameStart = p
        while (p < raw.length && isTagNameChar(raw[p])) p++
        val name = raw.substring(nameStart, p).lowercase(Locale.ROOT)
        // A completed tag with attributes/prose is not a partial tag prefix.
        if (raw.indexOf('>', p) >= 0) return null
        if (closing) {
            return if (name in ALL_TAGS || ALL_TAGS.any { it.startsWith(name) }) {
                PartialTag(null)
            } else {
                null
            }
        }
        return when {
            name in ALL_TAGS -> PartialTag(kindFor(name, raw.substring(p)))
            name.isNotEmpty() && ALL_TAGS.any { it.startsWith(name) } -> PartialTag(null)
            else -> null
        }
    }

    private fun findClosingTag(raw: String, from: Int, tagName: String): IntRange? {
        val regex = closingTagRegexes.getOrPut(tagName) {
            Regex("</" + Regex.escape(tagName) + "\\s*>", RegexOption.IGNORE_CASE)
        }
        return regex.find(raw, from)?.range
    }

    private fun kindFor(tagName: String, attrs: String): Kind {
        DIRECT_TAGS[tagName]?.let { return it }
        val attrName = NAME_ATTR.find(attrs)?.groupValues?.let { values ->
            values.drop(1).firstOrNull { it.isNotEmpty() }
        }
        if (attrName == null) {
            // Streaming can stop in the middle of the name attribute
            // (`<tool name="sea`), before its closing quote arrives.
            val partial = PARTIAL_NAME_ATTR.find(attrs)?.groupValues?.get(1).orEmpty()
            if (partial.isNotEmpty()) {
                val lower = partial.lowercase(Locale.ROOT)
                if ("search".startsWith(lower)) return Kind.SEARCH
                if (FETCH_HINTS.any { it.startsWith(lower) }) return Kind.FETCH
            }
        }
        return classifyHint(attrName ?: attrs)
    }

    private fun classifyHint(value: String): Kind {
        val lower = value.lowercase(Locale.ROOT)
        if (lower.contains("search")) return Kind.SEARCH
        if (FETCH_HINTS.any { lower.contains(it) }) return Kind.FETCH
        return Kind.OTHER
    }

    private fun inferKindFromInner(inner: String): Kind? {
        val jsonName = JSON_NAME.find(inner)?.groupValues?.get(1)?.let(::unescapeJson)
        if (!jsonName.isNullOrBlank()) {
            val kind = classifyHint(jsonName)
            if (kind != Kind.OTHER) return kind
        }
        val firstTag = FIRST_TAG.find(inner)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
        if (firstTag != null) DIRECT_TAGS[firstTag]?.let { return it }
        if (QUERY_TAG_ANY.containsMatchIn(inner)) return Kind.SEARCH
        if (URL_TAG_ANY.containsMatchIn(inner)) return Kind.FETCH
        return null
    }

    private fun extractTarget(kind: Kind, inner: String): String? {
        val candidate = when (kind) {
            Kind.SEARCH -> firstTagContent(inner, SEARCH_TAG_NAMES)
                ?: parameterContent(inner, SEARCH_TAG_NAMES)
                ?: jsonField(inner, SEARCH_TAG_NAMES)
                ?: plainInner(inner)
            Kind.FETCH -> firstTagContent(inner, FETCH_TAG_NAMES)
                ?: parameterContent(inner, FETCH_TAG_NAMES)
                ?: jsonField(inner, FETCH_TAG_NAMES)
                ?: plainInner(inner)
            Kind.OTHER -> null
        }
        return sanitizeTarget(candidate)
    }

    private fun firstTagContent(inner: String, names: List<String>): String? {
        for (name in names) {
            val regex = tagContentRegexes.getOrPut(name) {
                val escaped = Regex.escape(name)
                Regex("<$escaped\\b[^>]*>(.*?)</$escaped\\s*>", REGEX_OPTIONS)
            }
            val match = regex.find(inner)
            if (match != null) return match.groupValues[1].trim()
        }
        return null
    }

    private fun parameterContent(inner: String, names: List<String>): String? {
        val regex = parameterRegexes.getOrPut(names) {
            val alternatives = names.joinToString("|") { Regex.escape(it) }
            Regex(
                "<parameter\\b[^>]*\\bname\\s*=\\s*[\"'](?:$alternatives)[\"'][^>]*>(.*?)</parameter\\s*>",
                REGEX_OPTIONS,
            )
        }
        val match = regex.find(inner)
        return match?.groupValues?.get(1)?.trim()
    }

    private fun jsonField(inner: String, names: List<String>): String? {
        for (name in names) {
            val regex = jsonFieldRegexes.getOrPut(name) {
                Regex(
                    "\"${Regex.escape(name)}\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"",
                    RegexOption.IGNORE_CASE,
                )
            }
            val match = regex.find(inner)
            if (match != null) return unescapeJson(match.groupValues[1])
        }
        return null
    }

    private fun plainInner(inner: String): String? {
        val trimmed = inner.trim()
        if (trimmed.isEmpty()) return null
        // Raw markup/JSON is not useful "target" text and may contain nested
        // parameters we did not understand; fall back to a generic summary.
        if (trimmed.any { it == '<' || it == '>' || it == '{' || it == '}' }) return null
        return trimmed
    }

    private fun sanitizeTarget(value: String?): String? {
        if (value == null) return null
        val decoded = decodeEntities(value)
        val noTags = XML_TAG.replace(decoded, " ")
        val cleaned = WHITESPACE.replace(noTags, " ").trim().trim('"', '\'', '`')
        if (cleaned.isEmpty()) return null
        return if (cleaned.length > MAX_TARGET_CHARS) {
            cleaned.take(MAX_TARGET_CHARS).trimEnd() + "…"
        } else {
            cleaned
        }
    }

    private fun decodeEntities(value: String): String = value
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")

    private fun unescapeJson(value: String): String = value
        .replace("\\\"", "\"")
        .replace("\\n", " ")
        .replace("\\t", " ")
        .replace("\\/", "/")
        .replace("\\\\", "\\")

    private fun isTagNameChar(c: Char): Boolean =
        c.isLetterOrDigit() || c == '_' || c == '-'
}
