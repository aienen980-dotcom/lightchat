package com.lightchat.app.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LatexFormatterTest {

    // ----- delimiters -----

    @Test
    fun format_stripsDisplayAndInlineDelimiters() {
        assertEquals("x\u00B2", LatexFormatter.format("\\[x^2\\]"))
        assertEquals("x\u00B2", LatexFormatter.format("\$\$x^2\$\$"))
        assertEquals("\u03B1", LatexFormatter.formatInline("\\(\\alpha\\)"))
        assertEquals("x\u00B2", LatexFormatter.formatInline("\$x^2\$"))
        assertEquals("x", LatexFormatter.format("   \\[ x \\]  "))
    }

    @Test
    fun format_stripsMalformedUnclosedWrappersToo() {
        assertEquals("x\u00B2", LatexFormatter.format("\\[x^2"))
        assertEquals("x\u00B2", LatexFormatter.format("x^2\\]"))
        assertEquals("x\u00B2", LatexFormatter.format("\$\$x^2"))
        assertEquals("x\u00B2", LatexFormatter.formatInline("\\(x^2"))
    }

    // ----- fractions, roots, scripts -----

    @Test
    fun format_fractionsHandleSimpleAndComplexOperands() {
        assertEquals("1/2", LatexFormatter.format("\\frac{1}{2}"))
        assertEquals("(x+1)/2", LatexFormatter.format("\\frac{x+1}{2}"))
        assertEquals("1/(x+1)", LatexFormatter.format("\\frac{1}{x+1}"))
        assertEquals("(a+b)/(c-d)", LatexFormatter.format("\\frac{a+b}{c-d}"))
        assertEquals("(1/2)/3", LatexFormatter.format("\\frac{\\frac{1}{2}}{3}"))
        assertEquals("a/b", LatexFormatter.format("\\dfrac{a}{b}"))
        assertEquals("a/b", LatexFormatter.format("\\tfrac{a}{b}"))
    }

    @Test
    fun format_squareRootsAndIndexedRoots() {
        assertEquals("\u221A3", LatexFormatter.format("\\sqrt{3}"))
        assertEquals("\u221A(x+1)", LatexFormatter.format("\\sqrt{x+1}"))
        assertEquals("\u221Bx", LatexFormatter.format("\\sqrt[3]{x}"))
        assertEquals("\u221Cx", LatexFormatter.format("\\sqrt[4]{x}"))
        assertEquals("\u207F\u221Ax", LatexFormatter.format("\\sqrt[n]{x}"))
    }

    @Test
    fun format_superscriptsAndSubscripts() {
        assertEquals("x\u00B2 + y\u00B9\u2070", LatexFormatter.format("x^2 + y^{10}"))
        assertEquals("x\u207B\u00B9", LatexFormatter.format("x^{-1}"))
        assertEquals("x\u1D43\u207A\u1D47", LatexFormatter.format("x^{a+b}"))
        assertEquals("x^q", LatexFormatter.format("x^{q}"))
        assertEquals("x\u2081 + y\u2082", LatexFormatter.format("x_1 + y_{2}"))
        assertEquals("\u222B\u2080\u00B9 x\u00B2 dx", LatexFormatter.format("\\int_0^1 x^2 dx"))
        assertEquals("\u2211\u1D62\u208C\u2081\u207F i", LatexFormatter.format("\\sum_{i=1}^{n} i"))
    }

    // ----- symbols, functions, text -----

    @Test
    fun format_greekLettersAndCommonOperators() {
        assertEquals(
            "\u03B1 \u00D7 \u03B2 \u2264 \u03B3 \u2265 \u03B4 \u2260 \u03B5",
            LatexFormatter.format(
                "\\alpha \\times \\beta \\le \\gamma \\ge \\delta \\ne \\varepsilon",
            ),
        )
        assertEquals(
            "\u0393 \u0394 \u0398 \u039B \u03A9 \u03C0",
            LatexFormatter.format("\\Gamma \\Delta \\Theta \\Lambda \\Omega \\pi"),
        )
        assertEquals(
            "\u2211 \u220F \u221E \u00B1 \u2248 \u2192 \u2208 \u2205",
            LatexFormatter.format("\\sum \\prod \\infty \\pm \\approx \\to \\in \\emptyset"),
        )
    }

    @Test
    fun format_functionsTextAndDelimiters() {
        assertEquals("sin x + ln(x)", LatexFormatter.format("\\sin x + \\ln(x)"))
        assertEquals("for all x", LatexFormatter.format("\\text{for all }x"))
        assertEquals("hello world", LatexFormatter.format("\\text{hello world}"))
        assertEquals("(a/b)", LatexFormatter.format("\\left(\\frac{a}{b}\\right)"))
        assertEquals("\u211D\u207F", LatexFormatter.format("\\mathbb{R}^n"))
    }

    @Test
    fun format_decorationsAndLogicalCommands() {
        assertTrue(LatexFormatter.format("\\overline{AB}").startsWith("AB"))
        assertEquals("x\u0302", LatexFormatter.format("\\hat{x}"))
        assertEquals("\u00AC x", LatexFormatter.format("\\not x"))
        assertEquals("C(n, k)", LatexFormatter.format("\\binom{n}{k}"))
    }

    // ----- unknown and malformed input -----

    @Test
    fun format_unknownCommandsRemainReadableWithoutBackslashes() {
        assertEquals("unknown(x) + mystery", LatexFormatter.format("\\unknown{x} + \\mystery"))
        assertEquals("totallyUnknownCommand", LatexFormatter.format("\\totallyUnknownCommand"))
    }

    @Test
    fun format_malformedInputNeverThrowsAndStaysReadable() {
        val inputs = listOf(
            "",
            "   ",
            "\\",
            "\\frac{1}",
            "\\frac{}{2}",
            "\\frac{1}{2",
            "\\sqrt{",
            "\\sqrt[",
            "x^",
            "x_",
            "{unclosed",
            "}stray{",
            "\\unknown{",
            "\\left(",
            "\\right)",
            "\\begin{aligned} x &= 1 \\\\ y &= 2 \\end{aligned}",
            "{".repeat(1000) + "x" + "}".repeat(1000),
            "\\frac{".repeat(200) + "x" + "}{2}".repeat(200),
        )
        for (input in inputs) {
            val output = LatexFormatter.format(input)
            assertFalse("unknown command leak for ${input.take(20)}", output.contains("\\unknown"))
            assertFalse("wrapper leak for ${input.take(20)}", output.contains("\\["))
            assertFalse("wrapper leak for ${input.take(20)}", output.contains("\\("))
        }
        assertTrue(LatexFormatter.format("{".repeat(1000) + "x" + "}".repeat(1000)).contains("x"))
        assertEquals("1", LatexFormatter.format("\\frac{1}"))
        assertEquals("x\u00B2", LatexFormatter.format("x^{2}"))
        assertEquals("\u221A", LatexFormatter.format("\\sqrt{"))
    }

    @Test
    fun format_oversizedInputFallsBackToStrippedSource() {
        val huge = "a".repeat(25_000)
        val output = LatexFormatter.format("\\[$huge\\]")
        assertEquals(huge, output)
        assertFalse(output.contains("\\["))
    }

    @Test
    fun format_deepOptionalBracketNestingIsBounded() {
        val depth = 1_000
        val input = "\\sqrt[".repeat(depth) + "x" + "]{2}".repeat(depth)
        val output = LatexFormatter.format(input)
        assertTrue(output.isNotEmpty())
        assertTrue(output.contains("x"))
    }
}
