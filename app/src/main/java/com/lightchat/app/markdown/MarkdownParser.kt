package com.lightchat.app.markdown

/**
 * Pure Kotlin block-level Markdown parser.
 *
 * Characteristics that matter for a streaming chat UI:
 *
 * - deterministic and allocation-light: no regex on untrusted input, no
 *   exception escapes (any failure degrades to a plain paragraph);
 * - an unclosed fenced code block is still a [MarkdownBlock.CodeBlock] that
 *   runs to the end of the input, so a code fence being streamed renders as
 *   code immediately;
 * - deterministic full parsing; the incremental cache reuses only safely
 *   bounded prefix blocks while reparsing source near an appended tail.
 *
 * Supported blocks: paragraphs (soft line breaks kept inside the paragraph),
 * ATX headings, fenced code blocks with an optional language, bullet lists,
 * ordered lists, nested blockquotes, horizontal rules, display math blocks
 * (`\[ ... \]` / `$$ ... $$`) and GFM pipe tables. Inline styling is left to
 * [MarkdownInline].
 */
object MarkdownParser {

    private const val MAX_QUOTE_DEPTH = 12

    /** Top-level blocks and absolute raw UTF-16 starts, plus actual scan and parse sizes. */
    internal class ParsedDocument(
        val blocks: List<MarkdownBlock>,
        val blockStartLines: IntArray,
        val blockStartOffsets: IntArray,
        val lineCount: Int,
        val reparsedLineCount: Int,
        val tokenizedLineCount: Int,
        val tokenizedCharCount: Int,
    )

    /** Line delimiter normalization without copying or scanning before startOffset. */
    internal class TokenizedLines(
        val lines: List<String>,
        val startOffsets: IntArray,
        val tokenizedCharCount: Int,
    )

    /**
     * Parses [source] into blocks. Returns an empty list when the source is
     * empty or only whitespace. Never throws.
     */
    fun parse(source: String): List<MarkdownBlock> {
        if (source.isEmpty()) return emptyList()
        return try {
            parseDocument(source).blocks
        } catch (_: Exception) {
            val fallback = normalize(source).trim()
            if (fallback.isEmpty()) emptyList() else listOf(MarkdownBlock.Paragraph(fallback))
        }
    }

    /** Normalizes CRLF/CR endings to LF for the plain-text fallback and differential tests. */
    internal fun normalize(source: String): String =
        source.replace("\r\n", "\n").replace('\r', '\n')

    /**
     * LF, CR and CRLF delimit logical lines. The trailing empty line, including
     * the one in an empty source, is retained just like normalize(...).split('\n').
     * Offsets and the scanned character count are in raw UTF-16 code units.
     */
    internal fun tokenizeLines(source: CharSequence, startOffset: Int): TokenizedLines {
        val end = source.length
        require(startOffset in 0..end)
        val lines = ArrayList<String>()
        val offsets = ArrayList<Int>()
        var lineStart = startOffset
        var i = startOffset
        while (i < end) {
            val ch = source[i]
            if (ch == '\r' || ch == '\n') {
                offsets.add(lineStart)
                lines.add(source.subSequence(lineStart, i).toString())
                i += if (ch == '\r' && i + 1 < end && source[i + 1] == '\n') 2 else 1
                lineStart = i
            } else {
                i++
            }
        }
        offsets.add(lineStart)
        lines.add(source.subSequence(lineStart, end).toString())
        return TokenizedLines(lines, offsets.toIntArray(), i - startOffset)
    }

    internal fun parseDocument(source: CharSequence): ParsedDocument {
        val tokenized = tokenizeLines(source, 0)
        return parseTokenized(tokenized, baseLine = 0)
    }

    /**
     * Parses from a recorded top-level block boundary. The caller has verified
     * the raw append and supplies the cached raw offset and logical line;
     * tokenize only that suffix, never the already parsed source prefix.
     */
    internal fun parseSuffix(source: CharSequence, startOffset: Int, startLine: Int): ParsedDocument {
        require(startLine >= 0)
        return parseTokenized(tokenizeLines(source, startOffset), baseLine = startLine)
    }

    private fun parseTokenized(
        tokenized: TokenizedLines,
        baseLine: Int,
        tokenizedLineCount: Int = tokenized.lines.size,
        tokenizedCharCount: Int = tokenized.tokenizedCharCount,
    ): ParsedDocument {
        val starts = ArrayList<Int>()
        val blocks = parseBlocks(tokenized.lines, depth = 0, starts = starts, baseLine = baseLine)
        val offsets = IntArray(starts.size) { index -> tokenized.startOffsets[starts[index] - baseLine] }
        return ParsedDocument(
            blocks,
            starts.toIntArray(),
            offsets,
            baseLine + tokenized.lines.size,
            tokenized.lines.size,
            tokenizedLineCount,
            tokenizedCharCount,
        )
    }

    private fun parseBlocks(
        lines: List<String>,
        depth: Int,
        starts: MutableList<Int>?,
        baseLine: Int,
    ): List<MarkdownBlock> {
        val blocks = ArrayList<MarkdownBlock>()
        val paragraph = ArrayList<String>()
        var paragraphStart = -1

        fun flushParagraph() {
            if (paragraph.isEmpty()) return
            val text = paragraph.joinToString("\n").trim()
            val start = paragraphStart
            paragraph.clear()
            paragraphStart = -1
            if (text.isNotEmpty()) {
                blocks.add(MarkdownBlock.Paragraph(text))
                starts?.add(baseLine + start)
            }
        }

        var i = 0
        while (i < lines.size) {
            val line = lines[i]

            if (line.isBlank()) {
                flushParagraph()
                i++
                continue
            }

            val fence = parseFenceOpen(line)
            if (fence != null) {
                flushParagraph()
                val blockStart = i
                val codeLines = ArrayList<String>()
                i++
                while (i < lines.size && !isClosingFence(lines[i], fence)) {
                    codeLines.add(lines[i])
                    i++
                }
                val closed = i < lines.size
                if (closed) i++ // consume the closing fence
                // The newline that terminates the block is not part of the
                // code: for a closed fence it is the line break before the
                // closing fence (already excluded by split); for an unclosed
                // fence at EOF it is a trailing newline in the source. At most
                // that one line ending is stripped, so an intentional trailing
                // blank line inside the block survives.
                val raw = codeLines.joinToString("\n")
                val code = if (closed) raw else raw.removeSuffix("\n")
                blocks.add(MarkdownBlock.CodeBlock(fence.language, code))
                starts?.add(baseLine + blockStart)
                continue
            }

            val math = parseMathBlock(lines, i)
            if (math != null) {
                flushParagraph()
                blocks.add(math.block)
                starts?.add(baseLine + i)
                i = math.nextIndex
                continue
            }

            val heading = parseHeading(line)
            if (heading != null) {
                flushParagraph()
                blocks.add(heading)
                starts?.add(baseLine + i)
                i++
                continue
            }

            if (isHorizontalRule(line)) {
                flushParagraph()
                blocks.add(MarkdownBlock.Divider)
                starts?.add(baseLine + i)
                i++
                continue
            }

            val quoteContent = parseQuoteLine(line)
            if (quoteContent != null && depth < MAX_QUOTE_DEPTH) {
                flushParagraph()
                val blockStart = i
                val inner = ArrayList<String>()
                while (i < lines.size) {
                    val content = parseQuoteLine(lines[i]) ?: break
                    inner.add(content)
                    i++
                }
                blocks.add(
                    MarkdownBlock.Quote(
                        parseBlocks(inner, depth + 1, starts = null, baseLine = 0),
                    ),
                )
                starts?.add(baseLine + blockStart)
                continue
            }

            if (parseBulletMarker(line) != null) {
                flushParagraph()
                val blockStart = i
                val result = parseList(lines, i, ordered = false)
                blocks.add(result.first)
                starts?.add(baseLine + blockStart)
                i = result.second
                continue
            }

            if (parseOrderedMarker(line) != null) {
                flushParagraph()
                val blockStart = i
                val result = parseList(lines, i, ordered = true)
                blocks.add(result.first)
                starts?.add(baseLine + blockStart)
                i = result.second
                continue
            }

            val table = parseTableAt(lines, i)
            if (table != null) {
                flushParagraph()
                blocks.add(table.block)
                starts?.add(baseLine + i)
                i = table.nextIndex
                continue
            }

            if (paragraph.isEmpty()) paragraphStart = i
            paragraph.add(line.trim())
            i++
        }
        flushParagraph()
        return blocks
    }

    private class FenceOpen(val language: String, val marker: Char, val length: Int)

    private fun parseFenceOpen(line: String): FenceOpen? {
        val indent = indentation(line)
        if (indent.columns > 3) return null
        val start = indent.index
        val char = line.getOrNull(start) ?: return null
        if (char != '`' && char != '~') return null
        var end = start
        while (end < line.length && line[end] == char) end++
        val length = end - start
        if (length < 3) return null
        val info = line.substring(end).trim()
        if (char == '`' && info.indexOf('`') >= 0) return null
        val language = info.substringBefore(' ').substringBefore('\t').trim()
        return FenceOpen(language, char, length)
    }

    private fun isClosingFence(line: String, fence: FenceOpen): Boolean {
        val indent = indentation(line)
        if (indent.columns > 3) return false
        val start = indent.index
        if (line.getOrNull(start) != fence.marker) return false
        var end = start
        while (end < line.length && line[end] == fence.marker) end++
        if (end - start < fence.length) return false
        for (index in end until line.length) {
            if (line[index] != ' ' && line[index] != '\t') return false
        }
        return true
    }

    private fun parseHeading(line: String): MarkdownBlock.Heading? {
        val indent = indentation(line)
        if (indent.columns > 3) return null
        val start = indent.index
        var hashes = 0
        while (start + hashes < line.length && line[start + hashes] == '#') hashes++
        if (hashes == 0 || hashes > 6) return null
        val afterHashes = start + hashes
        if (afterHashes < line.length && line[afterHashes] != ' ' && line[afterHashes] != '\t') return null
        var text = line.substring(afterHashes).trim()

        // Optional closing sequence of '#' characters, only when preceded by
        // whitespace (so "C#" stays intact).
        if (text.isNotEmpty()) {
            var trailing = text.length
            while (trailing > 0 && text[trailing - 1] == '#') trailing--
            if (trailing < text.length) {
                if (trailing == 0) {
                    text = ""
                } else if (text[trailing - 1].isWhitespace()) {
                    text = text.substring(0, trailing).trim()
                }
            }
        }
        return MarkdownBlock.Heading(hashes, text)
    }

    private fun isHorizontalRule(line: String): Boolean {
        val indent = indentation(line)
        if (indent.columns > 3) return false
        var marker: Char? = null
        var count = 0
        var index = indent.index
        while (index < line.length) {
            val ch = line[index]
            if (ch == ' ' || ch == '\t') {
                index++
                continue
            }
            if (marker == null) {
                if (ch != '-' && ch != '*' && ch != '_') return false
                marker = ch
            } else if (ch != marker) {
                return false
            }
            count++
            index++
        }
        return count >= 3
    }

    private fun parseQuoteLine(line: String): String? {
        val indent = indentation(line)
        if (indent.columns > 3) return null
        val start = indent.index
        if (start >= line.length || line[start] != '>') return null
        var contentStart = start + 1
        if (contentStart < line.length && (line[contentStart] == ' ' || line[contentStart] == '\t')) {
            contentStart++
        }
        return line.substring(contentStart)
    }

    private class ListMarker(val text: String)

    private fun parseBulletMarker(line: String): ListMarker? {
        val indent = indentation(line)
        if (indent.columns > 3) return null
        val start = indent.index
        if (start >= line.length) return null
        val marker = line[start]
        if (marker != '-' && marker != '*' && marker != '+') return null
        val after = start + 1
        if (after == line.length) return ListMarker("")
        if (line[after] != ' ' && line[after] != '\t') return null
        return ListMarker(line.substring(after + 1).trim())
    }

    private fun parseOrderedMarker(line: String): ListMarker? {
        val indent = indentation(line)
        if (indent.columns > 3) return null
        val start = indent.index
        var index = start
        while (index < line.length && line[index] in '0'..'9' && index - start < 9) index++
        val digits = index - start
        if (digits == 0 || index >= line.length) return null
        val delimiter = line[index]
        if (delimiter != '.' && delimiter != ')') return null
        val after = index + 1
        if (after == line.length) return ListMarker("")
        if (line[after] != ' ' && line[after] != '\t') return null
        return ListMarker(line.substring(after + 1).trim())
    }

    private fun parseList(lines: List<String>, start: Int, ordered: Boolean): Pair<MarkdownBlock, Int> {
        val items = ArrayList<String>()
        val current = ArrayList<String>()

        fun flushItem() {
            if (current.isNotEmpty()) {
                items.add(current.joinToString("\n").trim())
                current.clear()
            }
        }

        var i = start
        while (i < lines.size) {
            val line = lines[i]

            if (line.isBlank()) {
                var j = i
                while (j < lines.size && lines[j].isBlank()) j++
                if (j < lines.size) {
                    val next = if (ordered) parseOrderedMarker(lines[j]) else parseBulletMarker(lines[j])
                    if (next != null) {
                        i = j
                        continue
                    }
                }
                break
            }

            val marker = if (ordered) parseOrderedMarker(line) else parseBulletMarker(line)
            if (marker != null) {
                flushItem()
                current.add(marker.text)
                i++
                continue
            }

            if (indentation(line).columns >= 2) {
                // Continuation or lazily nested content belongs to the item.
                current.add(line.trim())
                i++
                continue
            }

            break
        }
        flushItem()

        val block: MarkdownBlock = if (ordered) {
            MarkdownBlock.OrderedList(items)
        } else {
            MarkdownBlock.BulletList(items)
        }
        return block to i
    }

    // ----- display math blocks -----

    private class MathParse(val block: MarkdownBlock.MathBlock, val nextIndex: Int)

    /**
     * Parses a `\[ ... \]` or `$$ ... $$` display math block starting at
     * [start]. A same-line form only counts when its closing delimiter ends
     * the line; an unclosed opener runs to the end of input so a streaming
     * equation renders as math immediately.
     */
    private fun parseMathBlock(lines: List<String>, start: Int): MathParse? {
        val line = lines[start]
        val indent = indentation(line)
        if (indent.columns > 3) return null
        val content = line.substring(indent.index)
        val opener: String
        val closer: String
        when {
            content.startsWith("$$") -> {
                opener = "$$"
                closer = "$$"
            }
            content.startsWith("\\[") -> {
                opener = "\\["
                closer = "\\]"
            }
            else -> return null
        }
        val contentStart = opener.length
        val sameLineClose = content.indexOf(closer, contentStart)
        if (sameLineClose >= 0) {
            val trailing = content.substring(sameLineClose + closer.length).trim()
            if (trailing.isNotEmpty()) return null
            val tex = content.substring(contentStart, sameLineClose).trim()
            return MathParse(MarkdownBlock.MathBlock(tex), start + 1)
        }

        val body = ArrayList<String>()
        val first = content.substring(contentStart).trim()
        if (first.isNotEmpty()) body.add(first)
        var i = start + 1
        while (i < lines.size) {
            val current = lines[i]
            val closeAt = current.indexOf(closer)
            if (closeAt >= 0) {
                val after = current.substring(closeAt + closer.length).trim()
                if (after.isEmpty()) {
                    val before = current.substring(0, closeAt).trim()
                    if (before.isNotEmpty()) body.add(before)
                    i++
                    return MathParse(MarkdownBlock.MathBlock(body.joinToString("\n").trim()), i)
                }
            }
            body.add(current.trim())
            i++
        }
        return MathParse(MarkdownBlock.MathBlock(body.joinToString("\n").trim()), i)
    }

    // ----- GFM pipe tables -----

    private class TableParse(val block: MarkdownBlock.Table, val nextIndex: Int)

    private fun parseTableAt(lines: List<String>, start: Int): TableParse? {
        if (start + 1 >= lines.size) return null
        val headerLine = lines[start]
        val delimiterLine = lines[start + 1]
        if (indentation(headerLine).columns > 3) return null
        if (indentation(delimiterLine).columns > 3) return null
        if (headerLine.indexOf('|') < 0 || delimiterLine.indexOf('|') < 0) return null
        val headers = splitTableRow(headerLine) ?: return null
        if (headers.isEmpty()) return null
        val delimiterCells = splitTableRow(delimiterLine) ?: return null
        val alignments = parseTableAlignments(delimiterCells, headers.size) ?: return null

        val rows = ArrayList<List<String>>()
        var i = start + 2
        while (i < lines.size) {
            val line = lines[i]
            if (line.isBlank()) break
            if (isTableBlockStarter(line)) break
            val cells = splitTableRow(line) ?: break
            val normalized = ArrayList<String>(headers.size)
            for (column in headers.indices) {
                normalized.add(cells.getOrElse(column) { "" })
            }
            rows.add(normalized)
            i++
        }
        return TableParse(MarkdownBlock.Table(headers, alignments, rows), i)
    }

    private fun parseTableAlignments(
        cells: List<String>,
        expectedColumns: Int,
    ): List<TableAlignment>? {
        if (expectedColumns == 0 || cells.size != expectedColumns) return null
        val alignments = ArrayList<TableAlignment>(expectedColumns)
        for (cell in cells) {
            if (cell.isEmpty()) return null
            var start = 0
            var end = cell.length
            var alignedLeft = false
            var alignedRight = false
            if (cell[start] == ':') {
                alignedLeft = true
                start++
            }
            if (end - 1 >= start && cell[end - 1] == ':') {
                alignedRight = true
                end--
            }
            if (end <= start) return null
            for (index in start until end) {
                if (cell[index] != '-') return null
            }
            alignments.add(
                when {
                    alignedLeft && alignedRight -> TableAlignment.CENTER
                    alignedRight -> TableAlignment.RIGHT
                    alignedLeft -> TableAlignment.LEFT
                    else -> TableAlignment.DEFAULT
                },
            )
        }
        return alignments
    }

    /**
     * Splits a table row on unescaped pipes outside inline code spans.
     * Leading/trailing pipes are optional; `\|` becomes a literal `|` and
     * backticks protect pipes inside a cell. Returns `null` when the line has
     * no unescaped pipe at all.
     */
    private fun splitTableRow(line: String): List<String>? {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return null
        var index = 0
        var sawSeparator = false
        var lastCharWasSeparator = false
        if (trimmed[0] == '|') {
            sawSeparator = true
            index = 1
            lastCharWasSeparator = index == trimmed.length
        }
        val cells = ArrayList<String>()
        val current = StringBuilder()
        var inCode = false
        var codeRun = 0
        val n = trimmed.length
        while (index < n) {
            val c = trimmed[index]
            if (c == '\\' && index + 1 < n) {
                val next = trimmed[index + 1]
                if (next == '|') {
                    current.append('|')
                    index += 2
                    lastCharWasSeparator = false
                    continue
                }
                current.append(c).append(next)
                index += 2
                lastCharWasSeparator = false
                continue
            }
            if (c == '`') {
                val run = runLength(trimmed, index, '`')
                if (!inCode) {
                    inCode = true
                    codeRun = run
                } else if (run == codeRun) {
                    inCode = false
                    codeRun = 0
                }
                current.append(trimmed, index, index + run)
                index += run
                lastCharWasSeparator = false
                continue
            }
            if (c == '|' && !inCode) {
                cells.add(current.toString().trim())
                current.setLength(0)
                sawSeparator = true
                lastCharWasSeparator = true
                index++
                continue
            }
            current.append(c)
            index++
            lastCharWasSeparator = false
        }
        if (!sawSeparator) return null
        if (!lastCharWasSeparator) {
            cells.add(current.toString().trim())
        } else if (cells.isEmpty()) {
            cells.add("")
        }
        return cells
    }

    private fun isTableBlockStarter(line: String): Boolean {
        if (parseFenceOpen(line) != null) return true
        if (parseHeading(line) != null) return true
        if (isHorizontalRule(line)) return true
        if (parseQuoteLine(line) != null) return true
        if (parseBulletMarker(line) != null) return true
        if (parseOrderedMarker(line) != null) return true
        val indent = indentation(line)
        if (indent.columns <= 3) {
            val content = line.substring(indent.index)
            if (content.startsWith("\\[") || content.startsWith("$$")) return true
        }
        return false
    }

    private fun runLength(text: String, start: Int, ch: Char): Int {
        var end = start
        while (end < text.length && text[end] == ch) end++
        return end - start
    }

    private class Indentation(val columns: Int, val index: Int)

    private fun indentation(line: String): Indentation {
        var columns = 0
        var index = 0
        while (index < line.length && (line[index] == ' ' || line[index] == '\t')) {
            columns += if (line[index] == '\t') 4 - (columns % 4) else 1
            index++
        }
        return Indentation(columns, index)
    }
}
