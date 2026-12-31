package com.lightchat.app.ui.chat

import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.lightchat.app.LightChatApp
import com.lightchat.app.R
import com.lightchat.app.model.*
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class Rc15DiagnosticsIntegrationTest {
    private fun awaitState(vm: ChatViewModel, ready: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(18)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(12, TimeUnit.MILLISECONDS)
            if (ready()) return
            Thread.sleep(12)
        }
        fail("Timed out at " + vm.state.value.messages.lastOrNull()?.status)
    }

    private fun reply(delta: String, reason: String) = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody("""data: {"choices":[{"index":0,"delta":$delta,"finish_reason":"$reason"}]}""" +
            "\n\ndata: [DONE]\n\n")

    private fun exercise(userText: String, aggregate: Boolean, mode: SearchMode) {
        val app = RuntimeEnvironment.getApplication() as LightChatApp
        val container = app.container
        MockWebServer().use { model -> MockWebServer().use { index ->
            model.start()
            index.start()
            runBlocking {
                val profile = container.apiProfiles.saveProfile(ApiProfile(
                    name = "Local diagnostics", baseUrl = model.url("/v1").toString(),
                    allowInsecureHttp = true, defaultModelId = "synthetic", timeoutSeconds = 6))
                container.preferences.defaultProfileId = profile.id
                container.searchSettings.save(if (aggregate) SearchSettingsDraft(
                    SearchAdapter.AGGREGATE, SearchAdapter.AGGREGATE.defaultEndpoint,
                    aggregate = AggregateOptions(pages = false),
                ) else SearchSettingsDraft(SearchAdapter.BING,
                    index.url("/search").toString(), allowInsecureHttp = true)).getOrThrow()
            }
            val vm = ChatViewModel(app, SavedStateHandle())
            try {
                vm.onForegroundChanged(true)
                awaitState(vm) { vm.state.value.loaded && vm.state.value.selectedModelId == "synthetic" }
                vm.setSearchMode(mode)
                awaitState(vm) { vm.state.value.searchMode == mode }
                val token = vm.composerDraft.value.token
                // Even a provider that requests an index search must not cause
                // a rejected pasted link to fall back to the configured index.
                val args = if (aggregate) """{"query":"summary","read_link":true}""" else """{"query":"Aster"}"""
                val call = buildJsonObject {
                    put("index", 0)
                    put("id", "web_0")
                    put("type", "function")
                    put("function", buildJsonObject {
                        put("name", "web_search")
                        put("arguments", args)
                    })
                }
                model.enqueue(reply(buildJsonObject { put("tool_calls", JsonArray(listOf(call))) }.toString(), "tool_calls"))
                model.enqueue(reply("""{"content":"No page available."}""", "stop"))
                index.enqueue(MockResponse().setBody("<rss><channel></channel></rss>"))
                vm.updateComposerText(userText, token)
                assertTrue(vm.send(token, emptyList()))
                awaitState(vm) { vm.state.value.messages.lastOrNull()?.let {
                    it.role == Role.ASSISTANT && it.status in setOf(MessageStatus.COMPLETED, MessageStatus.FAILED)
                } == true }
                val last = vm.state.value.messages.last()
                assertEquals(0, index.requestCount)
                assertEquals(false, last.usage?.searchAttempted)
                if (mode == SearchMode.ON) {
                    assertEquals(1, model.requestCount)
                    assertEquals(MessageStatus.FAILED, last.status)
                    assertEquals(vm.state.value.notice?.message, last.errorInfo)
                } else {
                    assertEquals(2, model.requestCount)
                    assertEquals(MessageStatus.COMPLETED, last.status)
                }
                if (aggregate) {
                    assertEquals(app.getString(R.string.aggregate_disabled), vm.state.value.notice?.message)
                    assertEquals(NoticeAction.OPEN_SEARCH_SETTINGS, vm.state.value.notice?.action)
                } else {
                    assertEquals(app.getString(R.string.aggregate_link_provider), last.errorInfo)
                }
            } finally {
                vm.onForegroundChanged(false)
                vm.viewModelScope.cancel()
            }
        } }
    }

    @Test fun requiredLinkDisabledStopsLocallyWithoutPretendingToHaveSearched() =
        exercise("打开 https://example.org/models/aster", true, SearchMode.ON)

    @Test fun optionalLinkMayExplainTheKnownSettingWithoutClaimingNetworkAccess() =
        exercise("Open https://example.org/models/aster", true, SearchMode.AUTO)

    @Test fun malformedExplicitLinkNeverFallsBackToAnIndex() =
        exercise("打开 http://example.org/models/aster?ref=test", false, SearchMode.ON)
}
