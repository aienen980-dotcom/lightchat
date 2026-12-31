package com.lightchat.app.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownBlockMathTest {

    @Test
    fun parse_bracketAndDollarDisplayMathBlocks() {
        assertEquals(
            listOf(MarkdownBlock.MathBlock("x^2")),
            MarkdownParser.parse("\\[x^2\\]"),
        )
        assertEquals(
            listOf(MarkdownBlock.MathBlock("x^2")),
            MarkdownParser.parse("\\[\nx^2\n\\]"),
        )
        assertEquals(
            listOf(MarkdownBlock.MathBlock("x + y")),
            MarkdownParser.parse("\$\$\nx + y\n\$\$"),
        )
        assertEquals(
            listOf(MarkdownBlock.MathBlock("\\frac{1}{2}")),
            MarkdownParser.parse("\$\$\\frac{1}{2}\$\$"),
        )
    }

    @Test
    fun parse_displayMathContentKeepsInternalLinesAndStripsIndentation() {
        assertEquals(
            listOf(MarkdownBlock.MathBlock("a &= 1 \\\\\nb &= 2")),
            MarkdownParser.parse("  \\[\n    a &= 1 \\\\\n    b &= 2\n  \\]"),
        )
    }

    @Test
    fun parse_unclosedMathRunsToEndOfInputForStreaming() {
        assertEquals(
            listOf(MarkdownBlock.MathBlock("")),
            MarkdownParser.parse("\\["),
        )
        assertEquals(
            listOf(MarkdownBlock.MathBlock("x")),
            MarkdownParser.parse("\\[\nx"),
        )
        assertEquals(
            listOf(MarkdownBlock.MathBlock("x^2")),
            MarkdownParser.parse("\\[\nx^2"),
        )
        assertEquals(
            listOf(MarkdownBlock.MathBlock("x + y")),
            MarkdownParser.parse("\$\$\nx + y"),
        )
        assertEquals(
            listOf(MarkdownBlock.MathBlock("")),
            MarkdownParser.parse("\$\$\n\$\$"),
        )
    }

    @Test
    fun parse_mathBlockInterruptsParagraphAndResumesAfterClosing() {
        assertEquals(
            listOf(
                MarkdownBlock.Paragraph("before"),
                MarkdownBlock.MathBlock("x^2"),
                MarkdownBlock.Paragraph("after"),
            ),
            MarkdownParser.parse("before\n\\[x^2\\]\nafter"),
        )
        assertEquals(
            listOf(
                MarkdownBlock.Paragraph("before"),
                MarkdownBlock.MathBlock("a\nb"),
                MarkdownBlock.Heading(2, "After"),
            ),
            MarkdownParser.parse("before\n\$\$\na\nb\n\$\$\n## After"),
        )
    }

    @Test
    fun parse_inlineFormAmbiguousLineStaysParagraphForInlineParser() {
        assertEquals(
            listOf(MarkdownBlock.Paragraph("\\[x\\] and y")),
            MarkdownParser.parse("\\[x\\] and y"),
        )
        assertEquals(
            listOf(MarkdownBlock.Paragraph("value \$\$x^2\$\$ here")),
            MarkdownParser.parse("value \$\$x^2\$\$ here"),
        )
        assertEquals(
            listOf(
                MarkdownBlock.Paragraph("value \\[x^2\\] here"),
                MarkdownBlock.Paragraph("next"),
            ),
            MarkdownParser.parse("value \\[x^2\\] here\n\nnext"),
        )
    }

    @Test
    fun parse_mathInsideCodeFenceAndBlockquote() {
        val fenced = "```\n\\[x^2\\]\n```"
        assertEquals(
            listOf(MarkdownBlock.CodeBlock("", "\\[x^2\\]")),
            MarkdownParser.parse(fenced),
        )
        assertEquals(
            listOf(
                MarkdownBlock.Quote(listOf(MarkdownBlock.MathBlock("x^2"))),
            ),
            MarkdownParser.parse("> \\[x^2\\]"),
        )
        assertEquals(
            listOf(
                MarkdownBlock.Quote(
                    listOf(
                        MarkdownBlock.Paragraph("q"),
                        MarkdownBlock.MathBlock("a=b"),
                    ),
                ),
            ),
            MarkdownParser.parse("> q\n> \$\$\n> a=b\n> \$\$"),
        )
    }

    @Test
    fun parse_deeplyIndentedMathIsParagraphAndNeverThrows() {
        assertEquals(
            listOf(MarkdownBlock.Paragraph("    \\[x\\]".trim())),
            MarkdownParser.parse("    \\[x\\]"),
        )
        val inputs = listOf(
            "\\[",
            "\\[\n",
            "\$\$",
            "\$\$\n",
            "\\[" + "x".repeat(10_000),
            "\\[\n" + "x\n".repeat(2000),
        )
        for (input in inputs) {
            val blocks = MarkdownParser.parse(input)
            assertTrue(blocks.isNotEmpty())
            assertEquals(blocks, MarkdownParser.parse(input))
        }
    }
}
