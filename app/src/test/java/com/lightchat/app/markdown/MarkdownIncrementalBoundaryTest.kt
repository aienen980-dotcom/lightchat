package com.lightchat.app.markdown

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class MarkdownIncrementalBoundaryTest {
    private fun assertAppend(before: String, suffix: String, expected: List<MarkdownBlock>) {
        val cache = MarkdownParseCache()
        cache.update(before)
        val source = before + suffix
        // independent literal expected, not just two copies of new parser
        assertEquals(expected, MarkdownParser.parse(source))
        assertEquals(expected, cache.update(source))
    }

    @Test fun delimiterThatStartsAsDividerCanFormTable() {
        assertAppend("a | b\n---", " | ---", listOf(
            MarkdownBlock.Table(listOf("a", "b"),
                listOf(TableAlignment.DEFAULT, TableAlignment.DEFAULT), emptyList())
        ))
    }

    @Test fun growingHeadingMarkerCanBecomeSingleParagraph() {
        assertAppend("hello\n#", "abc", listOf(MarkdownBlock.Paragraph("hello\n#abc")))
    }

    @Test fun growingDividerCanMergeBackIntoPreviousParagraph() {
        assertAppend("intro\n---", "a", listOf(MarkdownBlock.Paragraph("intro\n---a")))
    }

    @Test fun orderedMarkerCanBecomePlainTextAndMerge() {
        assertAppend("intro\n1.", "a", listOf(MarkdownBlock.Paragraph("intro\n1.a")))
    }

    @Test fun pendingTableRowIsAbsorbedByPreviousTable() {
        assertAppend("a | b\n--- | ---\na", " | b", listOf(
            MarkdownBlock.Table(listOf("a", "b"),
                listOf(TableAlignment.DEFAULT, TableAlignment.DEFAULT), listOf(listOf("a", "b")))
        ))
    }

    @Test fun invalidatedTableDelimiterRejoinsEarlierParagraph() {
        assertAppend("before\nA|B\n---|---", " invalid", listOf(
            MarkdownBlock.Paragraph("before\nA|B\n---|--- invalid")
        ))
    }

    @Test fun mathDelimiterTrailingTextCanBecomeParagraph() {
        assertAppend("before\n\$\$x\$\$", " tail", listOf(
            MarkdownBlock.Paragraph("before\n\$\$x\$\$ tail")
        ))
    }

    @Test fun listCanExtendAcrossPendingBlankLines() {
        assertAppend("- first\n\n", "- second", listOf(MarkdownBlock.BulletList(listOf("first", "second"))))
    }

    @Test fun changingClosingFenceLineMakesCodeOpenAgain() {
        assertAppend("```txt\nx\n```", " trailing", listOf(
            MarkdownBlock.CodeBlock("txt", "x\n``` trailing")
        ))
    }

    private fun checkEveryPrefix(document: String) {
        val cache = MarkdownParseCache()
        for (cut in 0..document.length) {
            val prefix = document.substring(0, cut)
            assertEquals("prefix $cut", MarkdownParser.parse(prefix), cache.update(prefix))
            val full = MarkdownParser.parseDocument(MarkdownParser.normalize(prefix))
            assertArrayEquals(full.blockStartLines, cache.blockStartLines())
            // After raw API added, replace full=parseDocument(prefix) and assert:
            // assertArrayEquals(full.blockStartOffsets, cache.blockStartOffsets())
        }
    }

    @Test fun everyPrefixOfMixedBoundaryDocument() {
        val text = listOf(
            "# Title", "intro", "hello `code`", "## Heading",
            "a | b", "--- | ---", "row | value",
            "tail", "after | value",
            "", "- first", "", "- second", "  continuation",
            ">", "> quote", "> - item", "> `inline`", "",
            "```kotlin", "val x = 1", "", "```", "not code",
            "~~~txt", "x | y", "~~~",
            "\\[", "x^2 + y^2", "\\]", "\$\$z\$\$", "",
            "***", "中文 😀"
        ).joinToString("\n")
        checkEveryPrefix(text)
    }

    @Test fun everyPrefixOfRawMixedLineEndings() {
        val text = "# T\r\n\rblank\rnext\n\n```kt\r\ncode\r\n\r```\r\n" +
            "a | b\r--- | ---\r\nrow | v\n\\[\r\nx\r\\]\r\n"
        checkEveryPrefix(text)
        assertEquals(MarkdownParser.parse(MarkdownParser.normalize(text)), MarkdownParser.parse(text))
    }

    @Test fun splitCrLfAcrossSeparateAppendsPreservesOffsetsAndContent() {
        val cache = MarkdownParseCache()
        val parts = listOf("# A\r", "\n", "\r", "B\r", "C\n", "\n```x\r", "\nv\n", "```")
        var source = ""
        for (part in parts) {
            source += part
            val full = MarkdownParser.parseDocument(MarkdownParser.normalize(source))
            assertEquals(MarkdownParser.parse(source), cache.update(source))
            assertArrayEquals(full.blockStartLines, cache.blockStartLines())
        }
        assertEquals(listOf(
            MarkdownBlock.Heading(1,"A"),
            MarkdownBlock.Paragraph("B\nC"),
            MarkdownBlock.CodeBlock("x","v"),
        ), cache.blocks())
        assertArrayEquals(intArrayOf(0, 2, 5), cache.blockStartLines())
        // New raw start offsets for "# A\r\n\rB\rC\n\n```x\r\nv\n```": 0, 6, 11.
        // assertArrayEquals(intArrayOf(0, 6, 11), cache.blockStartOffsets())
    }

    @Test fun deterministicRandomChunkingMatchesFullParsing() {
        val random = Random(0x4c43)
        val pieces = listOf("a", "中文", "😀", " ", "\n", "\r", "\r\n", "|", "-", "---", "#",
            "> ", "1. ", "- ", "  indent", "`", "```", "~~~", "\\[", "\\]", "\$\$", "*")
        repeat(60) {
            val text = (0 until 55).joinToString("") { pieces[random.nextInt(pieces.size)] }
            val cache = MarkdownParseCache()
            var cut = 0
            while (cut < text.length) {
                cut = minOf(text.length, cut + random.nextInt(1,10))
                val prefix = text.substring(0,cut)
                assertEquals("fixture $it, cut $cut", MarkdownParser.parse(prefix), cache.update(prefix))
                assertArrayEquals(MarkdownParser.parseDocument(MarkdownParser.normalize(prefix)).blockStartLines,
                    cache.blockStartLines())
            }
        }
    }

    @Test fun nonAppendEditAndResetDoNotReuseStaleSource() {
        val cache = MarkdownParseCache()
        cache.update("intro\n\n```txt\nx")
        val edited = "other\r\n\r\n| a |\r\n| --- |\r\n"
        assertEquals(MarkdownParser.parse(edited), cache.update(edited))
        assertFalse(cache.lastIncremental)
        assertTrue(cache.update("").isEmpty())
        assertEquals(emptyList<MarkdownBlock>(), cache.blocks())
        assertEquals(listOf(MarkdownBlock.Paragraph("fresh")), cache.update("fresh"))
    }
}
