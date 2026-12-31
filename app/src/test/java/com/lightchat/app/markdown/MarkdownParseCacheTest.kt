package com.lightchat.app.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownParseCacheTest {

    @Test
    fun update_matchesFullParseForEveryPrefixOfAMixedDocument() {
        val document = """
            # Title

            Intro **bold** with `code`.

            > quoted line
            > second line

            - one
            - two

            ```kotlin
            val x = 1
            val y = 2
            ```

            Closing paragraph.
        """.trimIndent()
        val cache = MarkdownParseCache()
        for (end in 0..document.length) {
            val prefix = document.substring(0, end)
            val expected = MarkdownParser.parse(prefix)
            val actual = cache.update(prefix)
            assertEquals("mismatch at prefix length $end", expected, actual)
        }
    }

    @Test
    fun update_matchesFullParseForEveryPrefixWithCrlfLineEndings() {
        val document = "# T\r\n\r\npara one\r\n\r\n```\r\ncode\r\n\r\n```\r\n"
        val cache = MarkdownParseCache()
        for (end in 0..document.length) {
            val prefix = document.substring(0, end)
            assertEquals(
                "mismatch at crlf prefix length $end",
                MarkdownParser.parse(prefix),
                cache.update(prefix),
            )
        }
    }

    @Test
    fun update_reusesEarlierBlockInstancesWhileStreamingTheTail() {
        val cache = MarkdownParseCache()
        val first = cache.update("intro\n\n```kotlin\nval a = 1")
        assertEquals(2, first.size)
        val headingInstance = first[0]
        val partialCodeBlock = first[1]

        val second = cache.update("intro\n\n```kotlin\nval a = 1\nval b = 2")
        assertTrue(cache.lastIncremental)
        assertEquals(first.size, second.size)
        assertSame("stable paragraph instance should be reused", headingInstance, second[0])
        assertEquals(first[1], partialCodeBlock)
        assertEquals(
            listOf(
                MarkdownBlock.Paragraph("intro"),
                MarkdownBlock.CodeBlock("kotlin", "val a = 1\nval b = 2"),
            ),
            second,
        )
        assertEquals(3, cache.lastReparsedLineCount)
    }

    @Test
    fun update_appendingABlockKeepsStableEarlierInstances() {
        val cache = MarkdownParseCache()
        val first = cache.update("one\n\ntwo")
        val second = cache.update("one\n\ntwo\n\nthree")
        assertTrue(cache.lastIncremental)
        assertEquals(3, second.size)
        assertSame(first[0], second[0])
        // The previous tail block is re-parsed with the new suffix; the view
        // layer still skips rebinding it because the value is equal.
        assertEquals(first[1], second[1])
        assertEquals(MarkdownBlock.Paragraph("three"), second[2])
    }

    @Test
    fun update_unchangedSourceReturnsCachedBlocksWithoutParsing() {
        val cache = MarkdownParseCache()
        val first = cache.update("# T\n\nbody")
        val second = cache.update("# T\n\nbody")
        assertEquals(first, second)
        assertSame(first, second)
        assertFalse(cache.lastIncremental)
        assertEquals(0, cache.lastReparsedLineCount)
    }

    @Test
    fun update_nonAppendEditFallsBackToFullParse() {
        val cache = MarkdownParseCache()
        cache.update("alpha\n\nbeta")
        val edited = cache.update("alphx\n\nbeta changed\n\nnew")
        assertFalse(cache.lastIncremental)
        assertEquals(MarkdownParser.parse("alphx\n\nbeta changed\n\nnew"), edited)
    }

    @Test
    fun update_emptySourceResetsCache() {
        val cache = MarkdownParseCache()
        cache.update("# Title\n\nbody")
        assertTrue(cache.update("").isEmpty())
        assertEquals(0, cache.blockStartLines().size)
        val again = cache.update("fresh")
        assertEquals(listOf(MarkdownBlock.Paragraph("fresh")), again)
        assertFalse(cache.lastIncremental)
    }

    @Test
    fun blockStartLinesTrackTopLevelBlockStarts() {
        val document = "one\n\ntwo\n\n- a\n- b\n\n```\nx\n```\n\n---"
        val parsed = MarkdownParser.parseDocument(MarkdownParser.normalize(document))
        assertEquals(
            listOf(
                MarkdownBlock.Paragraph("one"),
                MarkdownBlock.Paragraph("two"),
                MarkdownBlock.BulletList(listOf("a", "b")),
                MarkdownBlock.CodeBlock("", "x"),
                MarkdownBlock.Divider,
            ),
            parsed.blocks,
        )
        assertEquals(listOf(0, 2, 4, 7, 11).toList(), parsed.blockStartLines.toList())
    }
}
