package com.lightchat.app.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownRichInlineTest {

    private fun span(
        text: String,
        bold: Boolean = false,
        italic: Boolean = false,
        code: Boolean = false,
        link: String? = null,
        citation: Boolean = false,
        math: Boolean = false,
    ) = InlineSpan(
        text,
        bold = bold,
        italic = italic,
        code = code,
        link = link,
        citation = citation,
        math = math,
    )

    private fun plain(text: String) = listOf(span(text))

    // ----- citations -----

    @Test
    fun parse_adjacentCitationsBecomeSeparateStyledSpans() {
        assertEquals(
            listOf(
                span("See "),
                span("[1]", citation = true),
                span("[2]", citation = true),
                span(" and "),
                span("[10]", citation = true),
                span("."),
            ),
            MarkdownInline.parse("See [1][2] and [10]."),
        )
    }

    @Test
    fun parse_citationInsideEmphasisKeepsEmphasisFlag() {
        assertEquals(
            listOf(span("[1]", bold = true, citation = true)),
            MarkdownInline.parse("**[1]**"),
        )
    }

    @Test
    fun parse_citationInsideLinkLabelKeepsLink() {
        assertEquals(
            listOf(
                span("see ", link = "https://e.com"),
                span("[1]", link = "https://e.com", citation = true),
            ),
            MarkdownInline.parse("[see [1]](https://e.com)"),
        )
    }

    @Test
    fun parse_linkTakesPrecedenceOverCitation() {
        assertEquals(
            listOf(span("1", link = "https://e.com")),
            MarkdownInline.parse("[1](https://e.com)"),
        )
    }

    @Test
    fun parse_codeAndNonCitationBracketsStayLiteral() {
        assertEquals(
            listOf(span("[1]", code = true), span(" and [a] [1234] [1, 2]")),
            MarkdownInline.parse("`[1]` and [a] [1234] [1, 2]"),
        )
    }

    // ----- inline math -----

    @Test
    fun parse_inlineParenAndDollarDelimitersProduceMathSpans() {
        assertEquals(
            listOf(
                span("Energy "),
                span("E = mc\u00B2", math = true),
                span("."),
            ),
            MarkdownInline.parse("Energy \\(E = mc^2\\)."),
        )
        assertEquals(
            listOf(
                span("Value "),
                span("\u03B1 + \u03B2", math = true),
                span("."),
            ),
            MarkdownInline.parse("Value \$\\alpha + \\beta\$."),
        )
    }

    @Test
    fun parse_inlineDisplayDelimitersInsideParagraph() {
        assertEquals(
            listOf(span("Area "), span("x\u00B2", math = true), span(".")),
            MarkdownInline.parse("Area \$\$x^2\$\$."),
        )
        assertEquals(
            listOf(span("Equation "), span("x\u00B2", math = true), span(".")),
            MarkdownInline.parse("Equation \\[x^2\\]."),
        )
    }

    @Test
    fun parse_mathContentDoesNotReceiveInlineMarkup() {
        assertEquals(
            listOf(span("a*b*c", math = true)),
            MarkdownInline.parse("\$a*b*c\$"),
        )
        assertEquals(
            listOf(span("[1]", math = true)),
            MarkdownInline.parse("\$[1]\$"),
        )
    }

    @Test
    fun parse_currencyAndMalformedDollarsStayLiteral() {
        assertEquals(plain("\$5 and \$10"), MarkdownInline.parse("\$5 and \$10"))
        assertEquals(plain("\$x"), MarkdownInline.parse("\$x"))
        assertEquals(plain("\$a\nb\$"), MarkdownInline.parse("\$a\nb\$"))
        assertEquals(plain("\$x\$"), MarkdownInline.parse("\\\$x\\\$"))
    }

    @Test
    fun parse_inlineMathIsDeterministicAndNeverThrowsOnPathologicalInput() {
        val inputs = listOf(
            "\$".repeat(20_000),
            "\$\$".repeat(5_000),
            "\\(x^2".repeat(2_000),
            "\\[".repeat(2_000),
            "\$x\$".repeat(2_000),
            "\\(\$".repeat(2_000),
            "\\".repeat(2_000) + "\$",
        )
        for (input in inputs) {
            val first = MarkdownInline.parse(input)
            val second = MarkdownInline.parse(input)
            assertEquals(first, second)
            assertFalse(first.isEmpty())
        }
        val citations = MarkdownInline.parse("[1]".repeat(100))
        assertEquals(100, citations.count { it.citation })
        assertTrue(citations.all { it.text == "[1]" })
    }
}
