package com.lightchat.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReasoningSanitizerTest {

    private fun label(tool: ReasoningSanitizer.Part.Tool): String = when (tool.kind) {
        ReasoningSanitizer.Kind.SEARCH -> when {
            tool.pending -> "搜索中"
            tool.target != null -> "已搜索：${tool.target}"
            else -> "已搜索"
        }
        ReasoningSanitizer.Kind.FETCH -> when {
            tool.pending -> "读取页面中"
            tool.target != null -> "读取页面：${tool.target}"
            else -> "读取页面"
        }
        ReasoningSanitizer.Kind.OTHER -> if (tool.pending) "调用工具中" else "已调用工具"
    }

    private fun render(raw: String, streaming: Boolean = false): String =
        ReasoningSanitizer.render(ReasoningSanitizer.parse(raw, streaming), ::label)

    @Test fun `search tool tag becomes a short summary with target`() {
        val raw = "Need current data. <tool name=\"search\"><query>DeepSeek V4.1 Flash 1214 的AA指数</query></tool> Then answer."
        val parts = ReasoningSanitizer.parse(raw)
        assertEquals(3, parts.size)
        val tool = parts[1] as ReasoningSanitizer.Part.Tool
        assertEquals(ReasoningSanitizer.Kind.SEARCH, tool.kind)
        assertEquals("DeepSeek V4.1 Flash 1214 的AA指数", tool.target)
        assertFalse(tool.pending)
        assertEquals(
            "Need current data.\n已搜索：DeepSeek V4.1 Flash 1214 的AA指数\nThen answer.",
            ReasoningSanitizer.render(parts, ::label),
        )
        assertFalse(render(raw).contains("<tool"))
        assertFalse(render(raw).contains("<query>"))
    }

    @Test fun `fetch tool tag summarized without dumping url markup`() {
        val raw = "<tool name=\"fetch\"><url>https://openrouter.ai/models/deepseek-v4.1-flash</url></tool>"
        val rendered = render(raw)
        assertEquals("读取页面：https://openrouter.ai/models/deepseek-v4.1-flash", rendered)
        assertFalse(rendered.contains("<"))
        assertFalse(rendered.contains("</"))
    }

    @Test fun `multiple blocks and surrounding prose stay in order`() {
        val raw = "First.\n<tool name=\"search\"><query>alpha</query></tool>\nMiddle.\n" +
            "<tool name=\"fetch\"><url>example.com/page</url></tool>\nLast."
        val parts = ReasoningSanitizer.parse(raw)
        assertEquals(5, parts.size)
        assertEquals("First.\n已搜索：alpha\nMiddle.\n读取页面：example.com/page\nLast.", ReasoningSanitizer.render(parts, ::label))
    }

    @Test fun `multiline and pretty printed tool blocks use DOTALL`() {
        val raw = "Look:\n<tool name=\"search\">\n  <query>\n    Kotlin 2.2 release notes\n  </query>\n</tool>\nDone."
        val rendered = render(raw)
        assertTrue(rendered.contains("已搜索：Kotlin 2.2 release notes"))
        assertFalse(rendered.contains("<query>"))
        assertFalse(rendered.contains("</tool>"))
    }

    @Test fun `alternate direct tags and JSON wrapped tools are recognized`() {
        assertEquals("已搜索：weather today", render("<web_search>weather today</web_search>"))
        assertEquals("读取页面：https://example.com", render("<fetch><url>https://example.com</url></fetch>"))
        val json = "<tool>{ \"name\": \"search\", \"arguments\": {\"query\": \"rust async\"} }</tool>"
        val parts = ReasoningSanitizer.parse(json)
        val tool = parts.single() as ReasoningSanitizer.Part.Tool
        assertEquals(ReasoningSanitizer.Kind.SEARCH, tool.kind)
        assertEquals("rust async", tool.target)
    }

    @Test fun `streaming hides partial opening and unclosed tool blocks`() {
        val partialTag = "Let me check <tool name=\"sea"
        assertEquals("Let me check\n搜索中", render(partialTag, streaming = true))
        assertFalse(render(partialTag, streaming = true).contains("<"))

        val unclosed = "Let me search. <tool name=\"search\"><query>DeepSeek V4.1 Flash</query>"
        assertEquals("Let me search.\n搜索中", render(unclosed, streaming = true))
        assertFalse(render(unclosed, streaming = true).contains("query"))

        val partialClosing = "Done <tool name=\"fetch\"><url>example.com</url></tool"
        assertFalse(render(partialClosing, streaming = true).contains("<"))
    }

    @Test fun `malformed blocks at rest are preserved and do not swallow prose`() {
        val malformed = "Normal prose with <tool name=\"search\">unclosed text and then <b>bold</b>."
        assertEquals(malformed, render(malformed, streaming = false))
        assertTrue(render(malformed).contains("unclosed text"))
        assertTrue(render(malformed).contains("then <b>bold</b>."))

        val unknown = "Compute <calculator>2+2</calculator> then explain."
        assertEquals(unknown, render(unknown))
    }

    @Test fun `plain prose and math are preserved byte for byte`() {
        val prose = "  If a < b and c > d, keep the text  exactly.\n\t< 3 but > 1. "
        assertEquals(prose, render(prose))
        assertEquals(prose, render(prose, streaming = true))

        val angleAtEnd = "Check x <"
        assertEquals(angleAtEnd, render(angleAtEnd, streaming = true))
        val lessWord = "Compare x <y and z > 2"
        assertEquals(lessWord, render(lessWord, streaming = true))
    }

    @Test fun `unknown container tool becomes generic label with no target dumped`() {
        val raw = "<tool name=\"calculator\">{\"expr\":\"2+2\"}</tool>"
        val tool = ReasoningSanitizer.parse(raw).single() as ReasoningSanitizer.Part.Tool
        assertEquals(ReasoningSanitizer.Kind.OTHER, tool.kind)
        assertEquals(null, tool.target)
        assertEquals("已调用工具", render(raw))
    }
}
