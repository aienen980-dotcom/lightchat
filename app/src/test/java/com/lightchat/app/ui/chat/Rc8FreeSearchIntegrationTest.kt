package com.lightchat.app.ui.chat

import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.lightchat.app.LightChatApp
import com.lightchat.app.model.*
import com.lightchat.app.network.search.SearchClient
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Exercise a reasoning-only first response followed by a streamed web tool.
 * Only loopback traffic. The real production query, parsing and guard paths run. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class Rc8FreeSearchIntegrationTest {
    private fun awaitState(vm: ChatViewModel, ready: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(18)
        while (System.nanoTime() < end) {
            // The production per-IP gate suspends on the Main dispatcher.
            // Advance Robolectric time too, or a delayed retry never resumes.
            shadowOf(Looper.getMainLooper()).idleFor(12, TimeUnit.MILLISECONDS)
            if (ready()) return
            Thread.sleep(12)
        }
        fail("Status " + vm.state.value.messages.lastOrNull()?.status + " notice " + vm.state.value.notice?.message)
    }

    private fun stream(vararg payload: String) = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(payload.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n")

    @Test fun reasoningSearchAndContinuationWithCompactProductName() = exercise(SearchAdapter.FREE)
    @Test fun reasoningSearchAndContinuationWhenProviderReturnsNoResults() = exercise(SearchAdapter.MWMBL, true)

    @Test fun wideSearchSendsAllThirtyInOneRoundAndKeepsTheLastCitation() =
        exercise(SearchAdapter.FREE, wide = true)

    private fun exercise(adapter: SearchAdapter, empty: Boolean = false, wide: Boolean = false) {
        val app = RuntimeEnvironment.getApplication() as LightChatApp
        val container = app.container
        val modelId = "deepseek-v4.1-flash"
        MockWebServer().use { model -> MockWebServer().use { web ->
            model.start()
            web.start()
            val sent = CopyOnWriteArrayList<Request>()
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                sent += chain.request()
                chain.proceed(chain.request().newBuilder().url(web.url("/test")).build())
            }.build()
            runBlocking {
                val profile = container.apiProfiles.saveProfile(ApiProfile(
                    name = "Local stream test", baseUrl = model.url("/v1").toString(),
                    allowInsecureHttp = true, defaultModelId = modelId, timeoutSeconds = 6))
                container.preferences.defaultProfileId = profile.id
                container.searchSettings.save(SearchSettingsDraft(adapter, adapter.defaultEndpoint, maxResults = if (wide) 30 else 5)).getOrThrow()
            }
            val vm = ChatViewModel(app, SavedStateHandle())
            try {
                ChatViewModel::class.java.getDeclaredField("searchClient").apply {
                    isAccessible = true
                    set(vm, SearchClient(http))
                }
                vm.onForegroundChanged(true)
                awaitState(vm) { vm.state.value.loaded && vm.state.value.selectedModelId == modelId }
                val token = vm.composerDraft.value.token
                vm.setSearchMode(SearchMode.AUTO)
                model.enqueue(stream(
                    """{"choices":[{"delta":{"reasoning_content":"test-reasoning"},"finish_reason":null}]}""",
                    """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"search_1","type":"function","function":{"name":"web_search","arguments":"{\"query\":\"GPT"}}]}}]}""",
                    """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"Astra\"}"}}]},"finish_reason":"tool_calls"}]}""",
                ))
                if (wide) {
                    val hits = (1..30).joinToString(",") {
                        """{"title":"GPTAstra test $it","url":"https://example.test/item/$it","content":"GPTAstra public-search-fixture number $it with product description."}"""
                    }
                    web.enqueue(MockResponse().setBody("""{"query":"GPTAstra","results":[$hits]}"""))
                } else web.enqueue(MockResponse().setBody("""{"query":"GPTAstra","results":[]}"""))
                val row = if (empty) "" else """{"title":"GPT Astra description","url":"https://example.test/entry","content":"GPT Astra public-search-fixture article."}"""
                web.enqueue(MockResponse().setBody("""{"query":"GPT Astra","results":[$row]}"""))
                val citation = if (wide) " [30]" else ""
                model.enqueue(stream("""{"choices":[{"delta":{"content":"test-final$citation"},"finish_reason":"stop"}]}"""))
                vm.updateComposerText("你试试搜索GPTAstra", token)
                assertTrue(vm.send(token, emptyList()))
                awaitState(vm) { vm.state.value.messages.lastOrNull()?.let {
                    it.role == Role.ASSISTANT && it.status in setOf(MessageStatus.COMPLETED, MessageStatus.FAILED)
                } == true }
                val last = vm.state.value.messages.last()
                assertEquals(vm.state.value.notice?.message, MessageStatus.COMPLETED, last.status)
                assertEquals(if (wide) listOf("GPTAstra") else listOf("GPTAstra", "GPT Astra"), sent.map { it.url.queryParameter("q") })
                assertTrue(sent.all { it.url.host == "api.mwmbl.org" && it.header("Authorization") == null })
                assertEquals(2, model.requestCount)
                model.takeRequest()
                val body = Json.parseToJsonElement(model.takeRequest().body.readUtf8()).jsonObject
                val messages = body.getValue("messages").jsonArray
                val tool = messages.last().jsonObject
                val assistant = messages[messages.lastIndex - 1].jsonObject
                assertEquals("test-reasoning", assistant.getValue("reasoning_content").jsonPrimitive.content)
                assertEquals("tool", tool.getValue("role").jsonPrimitive.content)
                assertEquals("search_1", tool.getValue("tool_call_id").jsonPrimitive.content)
                val content = tool.getValue("content").jsonPrimitive.content
                if (wide) {
                    val parsed = com.lightchat.app.network.search.SearchSources.parse(last.content)
                    assertEquals(30, parsed.sources.size)
                    assertEquals(30, parsed.report?.candidates)
                    assertEquals(30, parsed.sources.last().number)
                    assertTrue(parsed.body.endsWith("[30]"))
                    assertTrue(content.contains("[30] " + parsed.sources.last().title))
                    val window = AnswerRenderSession().update(
                        MessageHolderKey(ChatTarget.Persisted("test"), last.id), last.content)
                    val shown = SearchSourceLinks.render(app, window) { false } as android.text.Spanned
                    val links = shown.getSpans(0, shown.length, android.text.style.ClickableSpan::class.java)
                    assertEquals(30, links.size)
                    assertTrue(shown.toString().contains("30. " + parsed.sources.last().title))
                } else assertTrue(content.contains("rewritten: \"GPT Astra\""))
                assertTrue(content.contains(if (empty) "status: empty" else "public-search-fixture"))
                assertEquals(if (wide) 1 else 2, web.requestCount)
            } finally {
                vm.onForegroundChanged(false)
                vm.viewModelScope.cancel()
                http.dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        } }
    }
}
