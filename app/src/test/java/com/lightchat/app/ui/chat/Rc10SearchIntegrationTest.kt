package com.lightchat.app.ui.chat

import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.lightchat.app.LightChatApp
import com.lightchat.app.model.*
import com.lightchat.app.network.search.SearchSources
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Exercise parallel search through the actual request fitter, tool dispatcher,
 * OpenAI-compatible continuation and saved answer. Both servers are loopback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class Rc10SearchIntegrationTest {
    private fun awaitState(vm: ChatViewModel, ready: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(18)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(12, TimeUnit.MILLISECONDS)
            if (ready()) return
            Thread.sleep(12)
        }
        fail("Timed out at " + vm.state.value.messages.lastOrNull()?.status +
            " with notice " + vm.state.value.notice?.message)
    }

    private fun stream(delta: String, finish: String) = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody("""data: {"choices":[{"index":0,"delta":$delta,"finish_reason":"$finish"}]}""" +
            "\n\ndata: [DONE]\n\n")

    private fun exercise(
        arguments: List<String>, items: String, question: String,
    ): Pair<List<String>, SearchSources.Parsed> {
        val app = RuntimeEnvironment.getApplication() as LightChatApp
        val container = app.container
        MockWebServer().use { model -> MockWebServer().use { web ->
            model.start()
            web.start()
            runBlocking {
                val profile = container.apiProfiles.saveProfile(ApiProfile(
                    name = "Local budget test", baseUrl = model.url("/v1").toString(),
                    allowInsecureHttp = true, defaultModelId = "synthetic", timeoutSeconds = 6))
                container.preferences.defaultProfileId = profile.id
                container.searchSettings.save(SearchSettingsDraft(SearchAdapter.BING,
                    web.url("/search").toString(), maxResults = 30, allowInsecureHttp = true)).getOrThrow()
            }
            val vm = ChatViewModel(app, SavedStateHandle())
            try {
                vm.onForegroundChanged(true)
                awaitState(vm) { vm.state.value.loaded && vm.state.value.selectedModelId == "synthetic" }
                val token = vm.composerDraft.value.token
                vm.setSearchMode(SearchMode.AUTO)
                val calls = arguments.mapIndexed { index, raw ->
                    buildJsonObject {
                        put("index", index)
                        put("id", "web_$index")
                        put("type", "function")
                        put("function", buildJsonObject {
                            put("name", "web_search")
                            put("arguments", raw)
                        })
                    }
                }
                model.enqueue(stream(buildJsonObject { put("tool_calls", JsonArray(calls)) }.toString(), "tool_calls"))
                model.enqueue(stream("""{"content":"Verified [1]"}""", "stop"))
                // Every call sees all items, so the test is independent of HTTP ordering.
                repeat(arguments.size) {
                    web.enqueue(MockResponse().setBody("<rss><channel>$items</channel></rss>"))
                }
                vm.updateComposerText(question, token)
                assertTrue(vm.send(token, emptyList()))
                awaitState(vm) { vm.state.value.messages.lastOrNull()?.let {
                    it.role == Role.ASSISTANT && it.status in setOf(MessageStatus.COMPLETED, MessageStatus.FAILED)
                } == true }
                val last = vm.state.value.messages.last()
                assertEquals(arguments.size, web.requestCount)
                assertEquals(last.errorInfo ?: vm.state.value.notice?.message, MessageStatus.COMPLETED, last.status)
                assertEquals(2, model.requestCount)
                model.takeRequest()
                val payload = Json.parseToJsonElement(model.takeRequest().body.readUtf8()).jsonObject
                val tools = payload.getValue("messages").jsonArray.map { it.jsonObject }.filter {
                    it.getValue("role").jsonPrimitive.content == "tool"
                }
                assertEquals(arguments.indices.map { "web_$it" },
                    tools.map { it.getValue("tool_call_id").jsonPrimitive.content })
                return tools.map { it.getValue("content").jsonPrimitive.content } to SearchSources.parse(last.content)
            } finally {
                vm.onForegroundChanged(false)
                vm.viewModelScope.cancel()
            }
        } }
    }

    @Test fun parallelLocalesShareCitationButEachToolKeepsItsOwnEvidence() {
        val args = listOf("zh", "en").map { """{"query":"Python","language":"$it"}""" }
        val items = """
            <item><language>zh</language><title>Python 更新</title>
            <link>https://example.org/zh/news/123</link><description>Python 中文发布说明和具体改动。</description></item>
            <item><language>en</language><title>Python update</title>
            <link>https://example.org/en/news/123</link><description>Python English release notes and changes.</description></item>
        """.trimIndent()
        val (tools, answer) = exercise(args, items, "请联网搜索 Python 的中英文公告")
        assertEquals(1, answer.sources.single().number)
        assertTrue(tools.all { it.contains("[1] ") })
        assertTrue(tools[0].contains("中文发布说明"))
        assertTrue(tools[0].contains("https://example.org/zh/news/123"))
        assertTrue(tools[1].contains("English release notes"))
        assertTrue(tools[1].contains("https://example.org/en/news/123"))
        assertFalse(tools[1].contains("中文发布说明"))
    }

    @Test fun oneWideBatchReducesEvidenceBeforeRefusingToAnswerAndRetainsOnlySentIds() {
        val args = listOf("""{"query":"Python","count":30}""")
        val items = (1..30).joinToString("") { n ->
            val detail = "使用说明".repeat(170)
            val link = "https://example.org/release/$n?ref=" + "x".repeat(520)
            "<item><title>Python 公告 $n " + "应用程序".repeat(30) + "</title><link>$link</link>" +
                "<description>Python 第$n 条摘要 $detail</description></item>"
        }
        val (tools, answer) = exercise(args, items, "查找 Python 最新公告")
        val ids = Regex("""(?m)^\[(\d+)] """).findAll(tools.single()).map { it.groupValues[1].toInt() }.toList()
        assertTrue(ids.isNotEmpty())
        assertEquals(30, answer.report?.candidates)
        assertEquals(ids, answer.sources.map { it.number })
        assertEquals("1", answer.sources.first().url!!.substringBefore("?").substringAfterLast("/"))
    }

    @Test fun threeParallelEightRowChineseSearchesCanContinueWithinDefaultBudget() {
        val subjects = listOf("Alpha", "Beta", "Gamma")
        val args = subjects.map { """{"query":"$it","count":8}""" }
        val items = subjects.joinToString("") { name ->
            (1..8).joinToString("") { n ->
                val detail = "公开发布说明".repeat(112)
                "<item><title>$name 公告 $n</title><link>https://example.org/$name/$n</link>" +
                    "<description>$name 第$n 条摘要 $detail</description></item>"
            }
        }
        val (tools, answer) = exercise(args, items, "请联网搜索 Alpha Beta Gamma 的公告")
        assertTrue(answer.sources.isNotEmpty())
        val ids = mutableSetOf<Int>()
        tools.forEachIndexed { i, tool ->
            assertTrue(tool.contains("status: ok"))
            assertTrue(tool.contains(subjects[i] + " 公告"))
            Regex("""(?m)^\[(\d+)] """).findAll(tool).forEach { ids += it.groupValues[1].toInt() }
        }
        assertEquals(answer.sources.map { it.number }.toSet(), ids)
    }
}
