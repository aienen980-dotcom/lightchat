package com.lightchat.app.markdown

/**
 * One contiguous run of inline text with its styling.
 *
 * @property text visible characters (never empty for spans returned by
 *   [MarkdownInline.parse]).
 * @property bold whether the run is strong emphasis.
 * @property italic whether the run is emphasis.
 * @property code whether the run is an inline code span.
 * @property link a validated `http(s)` URL when the run is part of a link,
 *   otherwise `null`. Link spans never nest.
 * @property citation whether the run is an inline citation marker such as
 *   `[1]` (rendered compact and superscript-like).
 * @property math whether the run is formatted inline math from `\(...\)`
 *   or `$...$` (rendered in a distinct math style).
 */
data class InlineSpan(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val code: Boolean = false,
    val link: String? = null,
    val citation: Boolean = false,
    val math: Boolean = false,
)

/**
 * Small, dependency-free inline Markdown parser.
 *
 * Supported: backslash escapes, inline code spans (any backtick run length),
 * `*` / `_` emphasis and strong emphasis (nestable, including `***`), inline
 * links `[label](url)` with optional title, `<https://…>` autolinks, and link
 * targets validated by [MarkdownLinks]. Inline citations (`[1]`), inline math
 * (`\(...\)`, `$...$`, and same-line `\[...\]` / `$$...$$`) are recognized as
 * styled spans. Images are reduced to their alt text; raw HTML is always plain
 * text. Unclosed delimiters stay literal, which makes the parser suitable for
 * partially streamed text. It never throws.
 *
 * Parsing is linear in the input length: backtick runs, bracket pairs, paren
 * pairs and the next `>` are indexed once in a pre-scan, and emphasis matching
 * uses per-class delimiter stacks instead of rescanning the opener list. The
 * pathological inputs `[`.repeat(n), `<`.repeat(n) and mismatched emphasis no
 * longer degrade to O(n²).
 */
object MarkdownInline {

    private const val MAX_DEPTH = 12
    private const val MAX_URL_LENGTH = 2048
    private const val MAX_INLINE_MATH_LENGTH = 4000
    private const val MAX_CITATION_DIGITS = 3
    private const val ESCAPABLE = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~"

    /**
     * Parses [text] into styled spans. Adjacent spans with identical styling
     * are merged. Returns an empty list for empty input and never throws.
     */
    fun parse(text: String): List<InlineSpan> {
        if (text.isEmpty()) return emptyList()
        return try {
            parseInternal(text, inheritedLink = null, depth = 0)
        } catch (_: Exception) {
            listOf(InlineSpan(text))
        }
    }

    private sealed interface Token {
        class Text(val text: String) : Token
        class Code(val text: String) : Token
        class Citation(val text: String) : Token
        class Math(val text: String) : Token
        class Embed(val spans: List<InlineSpan>) : Token
        class Delim(
            val ch: Char,
            var count: Int,
            val originalCount: Int,
            val canOpen: Boolean,
            val canClose: Boolean,
        ) : Token
    }

    private class LinkParse(
        val labelStart: Int,
        val labelEnd: Int,
        val destination: String,
        val endExclusive: Int,
    )

    /**
     * Indexes built once per [parseInternal] call so tokenization and link
     * parsing never rescan the source:
     * - backtick run positions by run length (binary search for the first
     *   closing run at or after a position),
     * - nearest `>` at or after every index,
     * - bracket pairs (skipping escapes and code spans),
     * - paren pairs (skipping backslash escapes).
     */
    private class TextIndex(private val text: String) {
        val linkClose: IntArray
        val parenClose: IntArray
        private val nextGreater: IntArray
        private val nextDollar: IntArray
        private val nextDollarPair: IntArray
        private val nextCloseParenEscape: IntArray
        private val nextCloseBracketEscape: IntArray
        private val backtickRuns: Map<Int, List<Int>>

        init {
            val n = text.length

            val runs = HashMap<Int, ArrayList<Int>>()
            var i = 0
            while (i < n) {
                if (text[i] == '`') {
                    val run = runLength(text, i, '`')
                    runs.getOrPut(run) { ArrayList() }.add(i)
                    i += run
                } else {
                    i++
                }
            }
            backtickRuns = runs

            nextGreater = IntArray(n)
            var next = -1
            for (j in n - 1 downTo 0) {
                if (text[j] == '>') next = j
                nextGreater[j] = next
            }

            nextDollar = IntArray(n + 1) { -1 }
            nextDollarPair = IntArray(n + 1) { -1 }
            nextCloseParenEscape = IntArray(n + 1) { -1 }
            nextCloseBracketEscape = IntArray(n + 1) { -1 }
            var dollar = -1
            var dollarPair = -1
            var closeParen = -1
            var closeBracket = -1
            for (j in n - 1 downTo 0) {
                if (text[j] == '$') dollar = j
                if (text[j] == '$' && j + 1 < n && text[j + 1] == '$') dollarPair = j
                if (text[j] == '\\' && j + 1 < n && text[j + 1] == ')') closeParen = j
                if (text[j] == '\\' && j + 1 < n && text[j + 1] == ']') closeBracket = j
                nextDollar[j] = dollar
                nextDollarPair[j] = dollarPair
                nextCloseParenEscape[j] = closeParen
                nextCloseBracketEscape[j] = closeBracket
            }

            linkClose = IntArray(n) { -1 }
            val stack = ArrayList<Int>()
            i = 0
            while (i < n) {
                val c = text[i]
                if (c == '\\') {
                    i += 2
                } else if (c == '`') {
                    val run = runLength(text, i, '`')
                    val close = findBacktickCloseAt(i + run, run)
                    i = if (close >= 0) close + run else i + run
                } else {
                    if (c == '[') {
                        stack.add(i)
                    } else if (c == ']' && stack.isNotEmpty()) {
                        val open = stack.removeAt(stack.size - 1)
                        linkClose[open] = i
                    }
                    i++
                }
            }

            parenClose = IntArray(n) { -1 }
            stack.clear()
            i = 0
            while (i < n) {
                val c = text[i]
                if (c == '\\') {
                    i += 2
                } else {
                    if (c == '(') {
                        stack.add(i)
                    } else if (c == ')' && stack.isNotEmpty()) {
                        val open = stack.removeAt(stack.size - 1)
                        parenClose[open] = i
                    }
                    i++
                }
            }
        }

        fun nextGreaterThan(from: Int): Int {
            var index = from
            if (index < 0) index = 0
            if (index >= nextGreater.size) return -1
            return nextGreater[index]
        }

        fun nextDollarAt(from: Int): Int {
            if (from < 0 || from >= nextDollar.size - 1) return -1
            return nextDollar[from]
        }

        fun nextDollarPairAt(from: Int): Int {
            if (from < 0 || from >= nextDollarPair.size - 1) return -1
            return nextDollarPair[from]
        }

        fun nextCloseParenEscapeAt(from: Int): Int {
            if (from < 0 || from >= nextCloseParenEscape.size - 1) return -1
            return nextCloseParenEscape[from]
        }

        fun nextCloseBracketEscapeAt(from: Int): Int {
            if (from < 0 || from >= nextCloseBracketEscape.size - 1) return -1
            return nextCloseBracketEscape[from]
        }

        fun findBacktickCloseAt(from: Int, length: Int): Int {
            val list = backtickRuns[length] ?: return -1
            var low = 0
            var high = list.size
            while (low < high) {
                val mid = (low + high) ushr 1
                if (list[mid] < from) low = mid + 1 else high = mid
            }
            return if (low < list.size) list[low] else -1
        }
    }

    private class SpanAccumulator(private val out: MutableList<InlineSpan>) {
        private val text = StringBuilder()
        private var bold = false
        private var italic = false
        private var code = false
        private var link: String? = null
        private var citation = false
        private var math = false
        private var active = false

        fun append(
            value: String,
            bold: Boolean,
            italic: Boolean,
            code: Boolean,
            link: String?,
            citation: Boolean = false,
            math: Boolean = false,
        ) {
            if (value.isEmpty()) return
            val merge = active &&
                !citation && !math && !this.citation && !this.math &&
                this.bold == bold && this.italic == italic &&
                this.code == code && this.link == link
            if (merge) {
                text.append(value)
            } else {
                flush()
                this.bold = bold
                this.italic = italic
                this.code = code
                this.link = link
                this.citation = citation
                this.math = math
                active = true
                text.append(value)
            }
        }

        fun flush() {
            if (active && text.isNotEmpty()) {
                out.add(
                    InlineSpan(
                        text.toString(),
                        bold = bold,
                        italic = italic,
                        code = code,
                        link = link,
                        citation = citation,
                        math = math,
                    ),
                )
            }
            text.setLength(0)
            active = false
        }
    }

    private fun parseInternal(text: String, inheritedLink: String?, depth: Int): List<InlineSpan> {
        if (text.isEmpty()) return emptyList()
        val insideLink = inheritedLink != null
        val index = TextIndex(text)
        val tokens = tokenize(text, insideLink, depth, index)
        val tokenCount = tokens.size
        val boldDiff = IntArray(tokenCount + 1)
        val italicDiff = IntArray(tokenCount + 1)
        resolveEmphasis(tokens, boldDiff, italicDiff)

        val result = ArrayList<InlineSpan>(tokenCount)
        val accumulator = SpanAccumulator(result)
        var boldDepth = 0
        var italicDepth = 0
        for (i in 0 until tokenCount) {
            boldDepth += boldDiff[i]
            italicDepth += italicDiff[i]
            val bold = boldDepth > 0
            val italic = italicDepth > 0
            when (val token = tokens[i]) {
                is Token.Text -> accumulator.append(token.text, bold, italic, false, inheritedLink)
                is Token.Code -> accumulator.append(token.text, bold, italic, true, inheritedLink)
                is Token.Citation -> accumulator.append(
                    token.text,
                    bold,
                    italic,
                    false,
                    inheritedLink,
                    citation = true,
                )
                is Token.Math -> accumulator.append(
                    token.text,
                    bold,
                    italic,
                    false,
                    inheritedLink,
                    math = true,
                )
                is Token.Embed -> {
                    for (span in token.spans) {
                        accumulator.append(
                            span.text,
                            span.bold || bold,
                            span.italic || italic,
                            span.code,
                            span.link ?: inheritedLink,
                            citation = span.citation,
                            math = span.math,
                        )
                    }
                }
                is Token.Delim -> {
                    if (token.count > 0) {
                        accumulator.append(token.ch.toString().repeat(token.count), bold, italic, false, inheritedLink)
                    }
                }
            }
        }
        accumulator.flush()
        return result
    }

    private fun tokenize(text: String, insideLink: Boolean, depth: Int, index: TextIndex): List<Token> {
        val tokens = ArrayList<Token>()
        val literal = StringBuilder()
        fun flushLiteral() {
            if (literal.isNotEmpty()) {
                tokens.add(Token.Text(literal.toString()))
                literal.setLength(0)
            }
        }

        val n = text.length
        var i = 0
        while (i < n) {
            val c = text[i]
            when {
                c == '\\' && i + 1 < n && (text[i + 1] == '(' || text[i + 1] == '[') -> {
                    val closing = if (text[i + 1] == '(') {
                        index.nextCloseParenEscapeAt(i + 2)
                    } else {
                        index.nextCloseBracketEscapeAt(i + 2)
                    }
                    val raw = if (
                        closing >= 0 &&
                        closing - (i + 2) in 1..MAX_INLINE_MATH_LENGTH
                    ) {
                        text.substring(i + 2, closing)
                    } else {
                        null
                    }
                    if (raw != null && raw.isNotBlank()) {
                        val formatted = LatexFormatter.formatInline(raw)
                        if (formatted.isNotEmpty()) {
                            flushLiteral()
                            tokens.add(Token.Math(formatted))
                            i = closing + 2
                        } else {
                            literal.append(text, i, i + 2)
                            i += 2
                        }
                    } else if (i + 1 < n && isEscapable(text[i + 1])) {
                        literal.append(text[i + 1])
                        i += 2
                    } else {
                        literal.append('\\')
                        i++
                    }
                }
                c == '$' -> {
                    val parsed = parseDollarMath(text, i, index)
                    if (parsed != null) {
                        flushLiteral()
                        tokens.add(Token.Math(parsed.first))
                        i = parsed.second
                    } else {
                        literal.append('$')
                        i++
                    }
                }
                c == '\\' -> {
                    if (i + 1 < n && isEscapable(text[i + 1])) {
                        literal.append(text[i + 1])
                        i += 2
                    } else {
                        literal.append('\\')
                        i++
                    }
                }
                c == '`' -> {
                    val run = runLength(text, i, '`')
                    val close = index.findBacktickCloseAt(i + run, run)
                    if (close >= 0) {
                        val content = normalizeCodeSpan(text.substring(i + run, close))
                        if (content.isNotEmpty()) {
                            flushLiteral()
                            tokens.add(Token.Code(content))
                        }
                        i = close + run
                    } else {
                        literal.append(text, i, i + run)
                        i += run
                    }
                }
                c == '!' && i + 1 < n && text[i + 1] == '[' && depth < MAX_DEPTH -> {
                    val parsed = parseLinkAt(text, i + 1, index)
                    if (parsed != null) {
                        flushLiteral()
                        val label = text.substring(parsed.labelStart, parsed.labelEnd)
                        val inner = if (depth + 1 >= MAX_DEPTH) {
                            listOf(InlineSpan(label))
                        } else {
                            parseInternal(label, inheritedLink = null, depth = depth + 1)
                        }
                        tokens.add(Token.Embed(inner))
                        i = parsed.endExclusive
                    } else {
                        literal.append('!')
                        i++
                    }
                }
                c == '[' && !insideLink && depth < MAX_DEPTH -> {
                    val parsed = parseLinkAt(text, i, index)
                    if (parsed != null) {
                        flushLiteral()
                        val label = text.substring(parsed.labelStart, parsed.labelEnd)
                        val safe = MarkdownLinks.normalizeHttpUrl(parsed.destination)
                        val inner = if (depth + 1 >= MAX_DEPTH) {
                            listOf(InlineSpan(label, link = safe))
                        } else {
                            parseInternal(label, inheritedLink = safe, depth = depth + 1)
                        }
                        tokens.add(Token.Embed(inner))
                        i = parsed.endExclusive
                    } else {
                        val citeEnd = citationEnd(text, i)
                        if (citeEnd > 0) {
                            flushLiteral()
                            tokens.add(Token.Citation(text.substring(i, citeEnd)))
                            i = citeEnd
                        } else {
                            literal.append('[')
                            i++
                        }
                    }
                }
                c == '[' -> {
                    val citeEnd = citationEnd(text, i)
                    if (citeEnd > 0) {
                        flushLiteral()
                        tokens.add(Token.Citation(text.substring(i, citeEnd)))
                        i = citeEnd
                    } else {
                        literal.append('[')
                        i++
                    }
                }
                c == '<' && !insideLink -> {
                    val close = index.nextGreaterThan(i + 1)
                    val candidateLength = if (close > i + 1) close - i - 1 else 0
                    val safe = if (candidateLength in 1..MAX_URL_LENGTH) {
                        val candidate = text.substring(i + 1, close)
                        if (
                            startsWithHttpScheme(candidate) &&
                            candidate.none { it.isWhitespace() }
                        ) {
                            MarkdownLinks.normalizeHttpUrl(candidate)
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                    if (safe != null) {
                        flushLiteral()
                        val candidate = text.substring(i + 1, close)
                        tokens.add(Token.Embed(listOf(InlineSpan(candidate, link = safe))))
                        i = close + 1
                    } else {
                        literal.append('<')
                        i++
                    }
                }
                c == '*' || c == '_' -> {
                    val run = runLength(text, i, c)
                    val before = if (i > 0) text[i - 1] else null
                    val after = if (i + run < n) text[i + run] else null
                    val canOpen = after != null && !after.isWhitespace() &&
                        (c != '_' || before == null || !before.isLetterOrDigit())
                    val canClose = before != null && !before.isWhitespace() &&
                        (c != '_' || after == null || !after.isLetterOrDigit())
                    if (canOpen || canClose) {
                        flushLiteral()
                        tokens.add(Token.Delim(c, run, run, canOpen, canClose))
                    } else {
                        literal.append(text, i, i + run)
                    }
                    i += run
                }
                else -> {
                    literal.append(c)
                    i++
                }
            }
        }
        flushLiteral()
        return tokens
    }

    /**
     * Pairs `*` / `_` delimiter runs in linear amortized time.
     *
     * A closer only needs the rightmost still-open delimiter of each of six
     * classes: `canClose` of the original opener (true/false) ×
     * `originalCount % 3`. Rule-of-three eligibility depends solely on those
     * class bits, so each class keeps its own opener stack; stale entries are
     * popped lazily and each opener is pushed and removed at most once.
     */
    private fun resolveEmphasis(tokens: List<Token>, boldDiff: IntArray, italicDiff: IntArray) {
        val openers = ArrayList<Int>()
        val active = BooleanArray(tokens.size)
        val starStacks = Array(6) { ArrayList<Int>() }
        val underscoreStacks = Array(6) { ArrayList<Int>() }

        fun stacksFor(ch: Char): Array<ArrayList<Int>> = if (ch == '*') starStacks else underscoreStacks

        fun classOf(delim: Token.Delim): Int = (if (delim.canClose) 3 else 0) + (delim.originalCount % 3)

        fun clean(stacks: Array<ArrayList<Int>>) {
            for (classIndex in 0 until 6) {
                val stack = stacks[classIndex]
                while (stack.isNotEmpty()) {
                    val tokenIndex = stack[stack.size - 1]
                    val delimiter = tokens[tokenIndex] as Token.Delim
                    if (!active[tokenIndex] || delimiter.count <= 0) {
                        stack.removeAt(stack.size - 1)
                    } else {
                        break
                    }
                }
            }
        }

        fun allowed(closer: Token.Delim, openerClass: Int): Boolean {
            val openerCanClose = openerClass >= 3
            if (!openerCanClose && !closer.canOpen) return true
            val openerMod = openerClass % 3
            val closerMod = closer.originalCount % 3
            val totalMod = (openerMod + closerMod) % 3
            if (totalMod != 0) return true
            return openerMod == 0 && closerMod == 0
        }

        for (i in tokens.indices) {
            val closer = tokens[i] as? Token.Delim ?: continue
            if (closer.canClose && closer.count > 0) {
                val closerStacks = stacksFor(closer.ch)
                while (closer.count > 0) {
                    clean(closerStacks)
                    var chosen = -1
                    for (classIndex in 0 until 6) {
                        val stack = closerStacks[classIndex]
                        if (stack.isEmpty()) continue
                        val candidate = stack[stack.size - 1]
                        if (candidate <= chosen) continue
                        if (!allowed(closer, classIndex)) continue
                        chosen = candidate
                    }
                    if (chosen < 0) break
                    val opener = tokens[chosen] as Token.Delim
                    val use = if (opener.count >= 2 && closer.count >= 2) 2 else 1
                    val diff = if (use == 2) boldDiff else italicDiff
                    diff[chosen + 1] += 1
                    diff[i] -= 1
                    opener.count -= use
                    closer.count -= use
                    // Any opener after the matched pair can no longer pair with
                    // a later closer without crossing this emphasis run.
                    while (openers.isNotEmpty() && openers[openers.size - 1] != chosen) {
                        val removed = openers.removeAt(openers.size - 1)
                        active[removed] = false
                    }
                    if (opener.count <= 0) {
                        if (openers.isNotEmpty() && openers[openers.size - 1] == chosen) {
                            openers.removeAt(openers.size - 1)
                        }
                        active[chosen] = false
                    }
                }
            }
            if (closer.canOpen && closer.count > 0) {
                openers.add(i)
                active[i] = true
                stacksFor(closer.ch)[classOf(closer)].add(i)
            }
        }
    }

    private fun runLength(text: String, start: Int, ch: Char): Int {
        var end = start
        while (end < text.length && text[end] == ch) end++
        return end - start
    }

    private fun startsWithHttpScheme(candidate: String): Boolean =
        candidate.startsWith("http://", ignoreCase = true) ||
            candidate.startsWith("https://", ignoreCase = true)

    private fun normalizeCodeSpan(raw: String): String {
        var value = raw
        if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            value = value.replace('\n', ' ').replace('\r', ' ')
        }
        if (value.length >= 2 && value.first() == ' ' && value.last() == ' ' && value.any { it != ' ' }) {
            value = value.substring(1, value.length - 1)
        }
        return value
    }

    /**
     * Returns the exclusive end of a citation marker (`[1]`) starting at
     * [start], or `-1` when there is none. Markers are limited to
     * [MAX_CITATION_DIGITS] digits so arbitrary bracket prose stays literal.
     */
    private fun citationEnd(text: String, start: Int): Int {
        val n = text.length
        if (start >= n || text[start] != '[') return -1
        var index = start + 1
        var digits = 0
        while (index < n && text[index] in '0'..'9' && digits < MAX_CITATION_DIGITS) {
            index++
            digits++
        }
        if (digits == 0 || digits > MAX_CITATION_DIGITS) return -1
        if (index < n && text[index] in '0'..'9') return -1
        if (index >= n || text[index] != ']') return -1
        return index + 1
    }

    /**
     * Parses `$...$` or `$$...$$` math at [start]. Currency-style `$5 and $10`
     * is rejected by the whitespace/digit guards. Returns the formatted text
     * and the exclusive end offset, or `null` when this is not math.
     */
    private fun parseDollarMath(
        text: String,
        start: Int,
        index: TextIndex,
    ): Pair<String, Int>? {
        val n = text.length
        if (start + 1 >= n) return null
        if (text[start + 1] == '$') {
            val close = index.nextDollarPairAt(start + 2)
            val length = close - start - 2
            if (close < 0 || length <= 0 || length > MAX_INLINE_MATH_LENGTH) return null
            val raw = text.substring(start + 2, close)
            if (raw.isBlank()) return null
            val formatted = LatexFormatter.formatInline(raw)
            if (formatted.isEmpty()) return null
            return formatted to (close + 2)
        }
        val first = text[start + 1]
        if (first.isWhitespace() || first == '$') return null
        val close = index.nextDollarAt(start + 1)
        if (close < 0) return null
        val length = close - start - 1
        if (length <= 0 || length > MAX_INLINE_MATH_LENGTH) return null
        val raw = text.substring(start + 1, close)
        if (raw.any { it == '\n' || it == '\r' }) return null
        if (raw.first().isWhitespace() || raw.last().isWhitespace()) return null
        var trailingBackslashes = 0
        var cursor = raw.length - 1
        while (cursor >= 0 && raw[cursor] == '\\') {
            trailingBackslashes++
            cursor--
        }
        if (trailingBackslashes % 2 == 1) return null
        if (close + 1 < n && text[close + 1].isDigit()) return null
        val formatted = LatexFormatter.formatInline(raw)
        if (formatted.isEmpty()) return null
        return formatted to (close + 1)
    }

    private fun parseLinkAt(text: String, open: Int, index: TextIndex): LinkParse? {
        val n = text.length
        if (open >= n || text[open] != '[') return null

        val labelEnd = index.linkClose[open]
        if (labelEnd < 0) return null
        if (labelEnd + 1 >= n || text[labelEnd + 1] != '(') return null

        val close = index.parenClose[labelEnd + 1]
        if (close < 0) return null
        val rawDestination = text.substring(labelEnd + 2, close).trim()
        return LinkParse(open + 1, labelEnd, parseDestination(rawDestination), close + 1)
    }

    private fun parseDestination(raw: String): String {
        if (raw.isEmpty()) return ""
        if (raw.startsWith("<")) {
            val end = raw.indexOf('>')
            if (end > 0) return unescape(raw.substring(1, end).trim())
        }
        var cut = raw.length
        for (index in raw.indices) {
            if (raw[index].isWhitespace()) {
                cut = index
                break
            }
        }
        return unescape(raw.substring(0, cut).trim())
    }

    private fun unescape(value: String): String {
        if (value.indexOf('\\') < 0) return value
        val builder = StringBuilder(value.length)
        var i = 0
        val n = value.length
        while (i < n) {
            val c = value[i]
            if (c == '\\' && i + 1 < n && isEscapable(value[i + 1])) {
                builder.append(value[i + 1])
                i += 2
            } else {
                builder.append(c)
                i++
            }
        }
        return builder.toString()
    }

    private fun isEscapable(c: Char): Boolean = c.code < 128 && ESCAPABLE.indexOf(c) >= 0
}
