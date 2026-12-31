package com.lightchat.app.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTableTest {

    private fun table(
        headers: List<String>,
        alignments: List<TableAlignment>,
        rows: List<List<String>>,
    ) = MarkdownBlock.Table(headers, alignments, rows)

    @Test
    fun parse_basicTableWithHeaderAlignmentAndBodyRows() {
        val source = """
            | Name | Score | Notes |
            | :--- | :---: | ---: |
            | Alice | 10 | **ok** |
            | Bob | 7 | `a|b` |
        """.trimIndent()
        assertEquals(
            listOf(
                table(
                    headers = listOf("Name", "Score", "Notes"),
                    alignments = listOf(
                        TableAlignment.LEFT,
                        TableAlignment.CENTER,
                        TableAlignment.RIGHT,
                    ),
                    rows = listOf(
                        listOf("Alice", "10", "**ok**"),
                        listOf("Bob", "7", "`a|b`"),
                    ),
                ),
            ),
            MarkdownParser.parse(source),
        )
    }

    @Test
    fun parse_tableWithoutOuterPipesAndEscapedPipesInCells() {
        val source = """
            a | b
            --- | ---
            1 | 2 \| 3
        """.trimIndent()
        assertEquals(
            listOf(
                table(
                    headers = listOf("a", "b"),
                    alignments = listOf(TableAlignment.DEFAULT, TableAlignment.DEFAULT),
                    rows = listOf(listOf("1", "2 | 3")),
                ),
            ),
            MarkdownParser.parse(source),
        )
    }

    @Test
    fun parse_delimiterRowAcceptsColonAlignmentsAndShortDashes() {
        val source = """
            | a | b | c | d |
            | --- | :--- | ---: | :---: |
            | 1 | 2 | 3 | 4 |
        """.trimIndent()
        assertEquals(
            listOf(
                table(
                    headers = listOf("a", "b", "c", "d"),
                    alignments = listOf(
                        TableAlignment.DEFAULT,
                        TableAlignment.LEFT,
                        TableAlignment.RIGHT,
                        TableAlignment.CENTER,
                    ),
                    rows = listOf(listOf("1", "2", "3", "4")),
                ),
            ),
            MarkdownParser.parse(source),
        )
        assertEquals(
            listOf(
                table(
                    headers = listOf("a"),
                    alignments = listOf(TableAlignment.LEFT),
                    rows = emptyList(),
                ),
            ),
            MarkdownParser.parse("| a |\n| :- |"),
        )
    }

    @Test
    fun parse_shortRowsArePaddedAndExtraCellsDropped() {
        val source = """
            | a | b |
            | --- | --- |
            | 1 |
            | 1 | 2 | 3 |
        """.trimIndent()
        assertEquals(
            listOf(
                table(
                    headers = listOf("a", "b"),
                    alignments = listOf(TableAlignment.DEFAULT, TableAlignment.DEFAULT),
                    rows = listOf(
                        listOf("1", ""),
                        listOf("1", "2"),
                    ),
                ),
            ),
            MarkdownParser.parse(source),
        )
    }

    @Test
    fun parse_tableAfterParagraphWithoutBlankLine() {
        val source = "intro\n| a | b |\n| --- | --- |\n| 1 | 2 |"
        assertEquals(
            listOf(
                MarkdownBlock.Paragraph("intro"),
                table(
                    headers = listOf("a", "b"),
                    alignments = listOf(TableAlignment.DEFAULT, TableAlignment.DEFAULT),
                    rows = listOf(listOf("1", "2")),
                ),
            ),
            MarkdownParser.parse(source),
        )
    }

    @Test
    fun parse_tableEndsAtBlankLineOrNextBlock() {
        val source = """
            | a | b |
            | --- | --- |
            | 1 | 2 |

            after
        """.trimIndent()
        assertEquals(
            listOf(
                table(
                    headers = listOf("a", "b"),
                    alignments = listOf(TableAlignment.DEFAULT, TableAlignment.DEFAULT),
                    rows = listOf(listOf("1", "2")),
                ),
                MarkdownBlock.Paragraph("after"),
            ),
            MarkdownParser.parse(source),
        )

        val followedByHeading = "| a | b |\n| --- | --- |\n| 1 | 2 |\n# Heading"
        assertEquals(
            listOf(
                table(
                    headers = listOf("a", "b"),
                    alignments = listOf(TableAlignment.DEFAULT, TableAlignment.DEFAULT),
                    rows = listOf(listOf("1", "2")),
                ),
                MarkdownBlock.Heading(1, "Heading"),
            ),
            MarkdownParser.parse(followedByHeading),
        )
    }

    @Test
    fun parse_invalidDelimiterOrColumnMismatchStaysParagraph() {
        val invalidDelimiter = "| a | b |\n| --- | not |"
        assertEquals(
            listOf(MarkdownBlock.Paragraph(invalidDelimiter)),
            MarkdownParser.parse(invalidDelimiter),
        )
        val mismatched = "| a | b |\n| --- |\n| 1 | 2 |"
        assertEquals(
            listOf(MarkdownBlock.Paragraph(mismatched)),
            MarkdownParser.parse(mismatched),
        )
        val noDelimiterPipes = "| a |\nnot delimiter"
        assertEquals(
            listOf(MarkdownBlock.Paragraph(noDelimiterPipes)),
            MarkdownParser.parse(noDelimiterPipes),
        )
        // A lone pipe line is not a table.
        assertEquals(listOf(MarkdownBlock.Paragraph("|")), MarkdownParser.parse("|"))
    }

    @Test
    fun parse_pipesInsideFencedCodeBlockAreNeverTables() {
        val source = """
            ```bash
            | a | b |
            | --- | --- |
            | 1 | 2 |
            ```
        """.trimIndent()
        assertEquals(
            listOf(
                MarkdownBlock.CodeBlock(
                    "bash",
                    "| a | b |\n| --- | --- |\n| 1 | 2 |",
                ),
            ),
            MarkdownParser.parse(source),
        )
    }

    @Test
    fun parse_tableBodyStopsBeforeFenceAndTableWorksInQuote() {
        val withFence = "| a | b |\n| --- | --- |\n| 1 | 2 |\n```kotlin\nval x = 1\n```"
        assertEquals(
            listOf(
                table(
                    headers = listOf("a", "b"),
                    alignments = listOf(TableAlignment.DEFAULT, TableAlignment.DEFAULT),
                    rows = listOf(listOf("1", "2")),
                ),
                MarkdownBlock.CodeBlock("kotlin", "val x = 1"),
            ),
            MarkdownParser.parse(withFence),
        )
        val quoted = "> | a | b |\n> | --- | --- |\n> | 1 | 2 |"
        assertEquals(
            listOf(
                MarkdownBlock.Quote(
                    listOf(
                        table(
                            headers = listOf("a", "b"),
                            alignments = listOf(TableAlignment.DEFAULT, TableAlignment.DEFAULT),
                            rows = listOf(listOf("1", "2")),
                        ),
                    ),
                ),
            ),
            MarkdownParser.parse(quoted),
        )
    }

    @Test
    fun parse_streamingIncompleteTableBecomesTableOnceDelimiterArrives() {
        assertEquals(
            listOf(MarkdownBlock.Paragraph("| a | b |")),
            MarkdownParser.parse("| a | b |"),
        )
        assertEquals(
            listOf(
                table(
                    headers = listOf("a", "b"),
                    alignments = listOf(TableAlignment.DEFAULT, TableAlignment.DEFAULT),
                    rows = emptyList(),
                ),
            ),
            MarkdownParser.parse("| a | b |\n| --- | --- |"),
        )
        assertEquals(
            listOf(
                table(
                    headers = listOf("a", "b"),
                    alignments = listOf(TableAlignment.DEFAULT, TableAlignment.DEFAULT),
                    rows = listOf(listOf("1", "")),
                ),
            ),
            MarkdownParser.parse("| a | b |\n| --- | --- |\n| 1 |"),
        )
    }

    @Test
    fun parse_tablePipeCodeSpansAndUnclosedCodeSpanAreSafe() {
        val source = "| a | b |\n| --- | --- |\n| `x|y` | `unclosed|still |"
        val blocks = MarkdownParser.parse(source)
        assertEquals(1, blocks.size)
        val parsed = blocks[0] as MarkdownBlock.Table
        assertEquals(listOf("a", "b"), parsed.headers)
        assertEquals(listOf("`x|y`", "`unclosed|still |"), parsed.rows[0])
    }

    @Test
    fun parse_cacheMatchesFullParseForEveryPrefixWithTableAndMath() {
        val document = """
            # Title

            intro

            | Name | Value |
            | :--- | ---: |
            | a | 1 |
            | b | 2 |

            after

            \[
            x^2 + y^2
            \]

            end
        """.trimIndent()
        val cache = MarkdownParseCache()
        for (end in 0..document.length) {
            val prefix = document.substring(0, end)
            assertEquals(
                "mismatch at prefix length $end",
                MarkdownParser.parse(prefix),
                cache.update(prefix),
            )
        }
    }

    @Test
    fun parse_pathologicalPipeInputsAreBoundedAndDeterministic() {
        val wideHeader = "|" + (0 until 300).joinToString("|") { "h$it" } + "|"
        val wideDelimiter = "|" + (0 until 300).joinToString("|") { "---" } + "|"
        val wideTable = MarkdownParser.parse("$wideHeader\n$wideDelimiter\n|" + (0 until 300).joinToString("|") { "v$it" } + "|")
        assertEquals(1, wideTable.size)
        val parsed = wideTable[0] as MarkdownBlock.Table
        assertEquals(300, parsed.headers.size)
        assertEquals(300, parsed.rows[0].size)

        val inputs = listOf(
            "|".repeat(10_000),
            "|".repeat(200) + "\n" + "|".repeat(200),
            "a | b\n" + "--- | ---\n" + "1 | 2\n".repeat(500),
            "| a |\n| --- |\n" + "|".repeat(1_000),
            "| a | b |\n| --- | --- |\n| " + "x".repeat(10_000) + " | 2 |",
        )
        for (input in inputs) {
            val first = MarkdownParser.parse(input)
            assertTrue(first.isNotEmpty())
            assertEquals(first, MarkdownParser.parse(input))
        }
    }
}
