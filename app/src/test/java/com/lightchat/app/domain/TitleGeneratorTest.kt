package com.lightchat.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TitleGeneratorTest {

    @Test
    fun fromFirstMessage_usesFirstNonBlankLine() {
        val result = TitleGenerator.fromFirstMessage(
            "\n\n   \n  Hello   world\tagain  \nSecond line\nThird",
            "New chat",
        )
        assertEquals("Hello world again", result)
    }

    @Test
    fun fromFirstMessage_handlesWindowsAndOldMacLineEndings() {
        assertEquals("first line", TitleGenerator.fromFirstMessage("\r\n \r\nfirst line\r\nsecond", "fb"))
        assertEquals("first line", TitleGenerator.fromFirstMessage("\r\rfirst line\rsecond", "fb"))
    }

    @Test
    fun fromFirstMessage_collapsesWhitespaceInsideTheLine() {
        assertEquals("a b c", TitleGenerator.fromFirstMessage("a  \t  b   c", "fb"))
        assertEquals("你好 世界", TitleGenerator.fromFirstMessage("你好    世界", "fb"))
    }

    @Test
    fun fromFirstMessage_blankInputReturnsFallback() {
        assertEquals("新对话", TitleGenerator.fromFirstMessage("", "新对话"))
        assertEquals("新对话", TitleGenerator.fromFirstMessage("   ", "新对话"))
        assertEquals("New chat", TitleGenerator.fromFirstMessage("\n\t\n  \r\n", "New chat"))
    }

    @Test
    fun fromFirstMessage_keepsTitlesUpToTheLimitUnchanged() {
        val exactly = "a".repeat(TitleGenerator.MAX_TITLE_CODE_POINTS)
        assertEquals(exactly, TitleGenerator.fromFirstMessage(exactly, "fb"))
    }

    @Test
    fun fromFirstMessage_truncatesLongTitlesWithEllipsis() {
        val result = TitleGenerator.fromFirstMessage("a".repeat(40), "fb")
        assertEquals("a".repeat(31) + "…", result)
        assertEquals(32, result.codePointCount(0, result.length))
        assertTrue(result.endsWith("…"))
    }

    @Test
    fun fromFirstMessage_truncatesChineseByCodePoint() {
        val result = TitleGenerator.fromFirstMessage("啊".repeat(40), "fb")
        assertEquals("啊".repeat(31) + "…", result)
        assertEquals(32, result.codePointCount(0, result.length))
    }

    @Test
    fun fromFirstMessage_neverSplitsSurrogatePairs() {
        val text = "😀".repeat(40)
        val result = TitleGenerator.fromFirstMessage(text, "fb")
        assertEquals("😀".repeat(31) + "…", result)
        assertEquals(32, result.codePointCount(0, result.length))
        assertNoLoneSurrogate(result)
    }

    @Test
    fun fromFirstMessage_keepsSurrogatePairsAtTheBoundaryIntact() {
        val text = "a" + "😀".repeat(40)
        val result = TitleGenerator.fromFirstMessage(text, "fb")
        assertEquals("a" + "😀".repeat(30) + "…", result)
        assertNoLoneSurrogate(result)
    }

    @Test
    fun fromFirstMessage_firstLineOnlyIsConsidered() {
        val result = TitleGenerator.fromFirstMessage("Title\n" + "b".repeat(100), "fb")
        assertEquals("Title", result)
    }

    @Test
    fun defaultConversationTitle_returnsChineseForChineseLocales() {
        assertEquals("新对话", defaultConversationTitle("zh"))
        assertEquals("新对话", defaultConversationTitle("zh-CN"))
        assertEquals("新对话", defaultConversationTitle("zh-Hans"))
        assertEquals("新对话", defaultConversationTitle("zh_CN"))
        assertEquals("新对话", defaultConversationTitle("ZH"))
        assertEquals("新对话", defaultConversationTitle(" zh "))
    }

    @Test
    fun defaultConversationTitle_returnsEnglishForOtherLocales() {
        assertEquals("New chat", defaultConversationTitle("en"))
        assertEquals("New chat", defaultConversationTitle("en-US"))
        assertEquals("New chat", defaultConversationTitle("ja"))
        assertEquals("New chat", defaultConversationTitle(""))
        assertEquals("New chat", defaultConversationTitle("zha"))
    }

    private fun assertNoLoneSurrogate(value: String) {
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch.isHighSurrogate()) {
                assertTrue("lone high surrogate at $i", i + 1 < value.length && value[i + 1].isLowSurrogate())
                i += 2
            } else {
                assertFalse("lone low surrogate at $i", ch.isLowSurrogate())
                i++
            }
        }
    }
}
