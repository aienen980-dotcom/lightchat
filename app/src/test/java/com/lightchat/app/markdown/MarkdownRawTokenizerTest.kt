package com.lightchat.app.markdown

import org.junit.Assert.*
import org.junit.Test

class MarkdownRawTokenizerTest {

    /** Records actual access to a CharSequence prefix the suffix parser must never touch. */
    private class ObservedSource(private val backing: String, private val tailStart: Int) : CharSequence {
        override val length: Int get() = backing.length
        var prefixReads = 0
        var prefixMaterializedChars = 0
        var wholeSourceMaterializations = 0
        var charReads = 0
        var substringChars = 0

        override fun get(index: Int): Char {
            if (index < tailStart) prefixReads++
            charReads++
            return backing[index]
        }

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
            if (startIndex < tailStart) {
                prefixMaterializedChars += minOf(endIndex, tailStart) - startIndex
            }
            substringChars += endIndex - startIndex
            return backing.subSequence(startIndex, endIndex)
        }

        override fun toString(): String {
            wholeSourceMaterializations++
            return backing
        }
    }

    @Test fun rawTokenizerLineContentsMatchLegacyNormalizationAndSplit() {
        val samples = listOf(
            "", "\r", "\n", "\r\n", "\r\n\r", "\n\r", "\r\r\n", "\r\n\r\n",
            "a\r\nb\rc\n", "a \r \n\r\n", "中文😀\r\n", "x\u2028y", "one\n\n\n",
            "```txt\r\nx\r\n\r\n```\r",
        )
        for (sample in samples) {
            val tokenized = MarkdownParser.tokenizeLines(sample, 0)
            assertEquals(MarkdownParser.normalize(sample).split('\n'), tokenized.lines)
            assertEquals(tokenized.lines.size, tokenized.startOffsets.size)
            assertEquals(sample.length, tokenized.tokenizedCharCount)
            for (index in tokenized.lines.indices) {
                val offset = tokenized.startOffsets[index]
                val line = tokenized.lines[index]
                assertEquals(line, sample.substring(offset, offset + line.length))
                if (index > 0) assertTrue(offset > tokenized.startOffsets[index - 1])
            }
        }
    }

    @Test fun suffixTokenizerDoesNotReadOrMaterializeImmutablePrefix() {
        val prefix = (0 until 5000).joinToString("") { "paragraph $it\n\n" }
        val tail = "```txt\nline 1\nline 2\n```"
        val source = prefix + tail
        val observed = ObservedSource(source, prefix.length)
        val parsed = MarkdownParser.parseSuffix(observed, prefix.length, 10_000)
        assertEquals(listOf(MarkdownBlock.CodeBlock("txt", "line 1\nline 2")), parsed.blocks)
        assertArrayEquals(intArrayOf(10_000), parsed.blockStartLines)
        assertArrayEquals(intArrayOf(prefix.length), parsed.blockStartOffsets)
        assertEquals("suffix must not read immutable prefix", 0, observed.prefixReads)
        assertEquals("suffix must not copy immutable prefix", 0, observed.prefixMaterializedChars)
        assertEquals("suffix must not materialize whole source", 0, observed.wholeSourceMaterializations)
        assertEquals(4, parsed.tokenizedLineCount)
        assertEquals(tail.length, parsed.tokenizedCharCount)
        assertTrue(observed.charReads <= tail.length * 2)
        assertTrue(observed.substringChars <= tail.length)
    }

    @Test fun longClosedPrefixStreamsOnlyLastCodeBlockLines() {
        val prefix = (0 until 5000).joinToString("") { "paragraph $it\n\n" }
        val cache = MarkdownParseCache()
        var tail = "```kt\nline"
        val first = cache.update(prefix + tail)
        val stable = first.first()
        repeat(32) { step ->
            tail += if (step % 8 == 0) "\nline" else "x"
            val current = cache.update(prefix + tail)
            assertTrue(cache.lastIncremental)
            assertSame(stable, current.first())
            assertEquals(tail.length, cache.lastTokenizedCharCount)
            assertTrue(cache.lastTokenizedLineCount < 100)
            assertTrue(cache.lastReparsedLineCount < 100)
            if (step % 8 == 0) assertEquals(MarkdownParser.parse(prefix + tail), current)
        }
    }

    @Test fun rawBlockOffsetsMatchEveryPrefixIncludingSplitCrLf() {
        val text = "# A\r\n\rB\rC\n\n```x\r\nv\n```"
        val cache = MarkdownParseCache()
        for (cut in 0..text.length) {
            val prefix = text.substring(0, cut)
            val full = MarkdownParser.parseDocument(prefix)
            assertEquals(MarkdownParser.parse(prefix), cache.update(prefix))
            assertArrayEquals(full.blockStartLines, cache.blockStartLines())
            assertArrayEquals(full.blockStartOffsets, cache.blockStartOffsets())
        }
        assertArrayEquals(intArrayOf(0, 2, 5), cache.blockStartLines())
        assertArrayEquals(intArrayOf(0, 6, 11), cache.blockStartOffsets())
    }

    @Test fun tableBoundaryReparseDoesNotMaterializeEarlierClosedParagraphs() {
        val prefix = (0 until 100).joinToString("") { "stable $it\r\n\r\n" }
        val cache = MarkdownParseCache()
        val before = cache.update(prefix + "a | b\n---")
        val afterSource = prefix + "a | b\n--- | ---"
        val after = cache.update(afterSource)
        assertEquals(MarkdownParser.parse(afterSource), after)
        assertSame(before.first(), after.first())
        assertEquals("a | b\n--- | ---".length, cache.lastTokenizedCharCount)
        assertEquals(2, cache.lastTokenizedLineCount)
        assertEquals(prefix.length, cache.blockStartOffsets().last())
    }

    @Test fun nonAppendLineEndingEditFallsBackAndIdenticalRawSnapshotDoesNoWork() {
        val cache = MarkdownParseCache()
        cache.update("one\r\n\r\n# Title")
        val edited = "one\n\n# Title"
        val current = cache.update(edited)
        assertFalse(cache.lastIncremental)
        assertEquals(edited.length, cache.lastTokenizedCharCount)
        assertEquals(listOf(MarkdownBlock.Paragraph("one"), MarkdownBlock.Heading(1, "Title")), current)
        assertArrayEquals(intArrayOf(0, 5), cache.blockStartOffsets())
        assertSame(current, cache.update(edited))
        assertFalse(cache.lastIncremental)
        assertEquals(0, cache.lastTokenizedCharCount)
        assertEquals(0, cache.lastTokenizedLineCount)
    }
}
