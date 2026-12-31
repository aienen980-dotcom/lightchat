package com.lightchat.app.ui.chat

import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.lightchat.app.LightChatApp
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import com.lightchat.app.model.SearchMode
import com.lightchat.app.network.search.SearchSources
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN")
class Rc10SourceTrustTest {
    private fun await(ready: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (System.nanoTime() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            if (ready()) return
            Thread.sleep(10)
        }
        fail("Timed out waiting for the local chat fixture")
    }

    @Test fun searchOffDoesNotTurnQuotedStatisticsIntoRealSources() {
        val app = RuntimeEnvironment.getApplication() as LightChatApp
        MockWebServer().use { model ->
            model.start()
            val fixture = "复述一段示例\n---\n**Sources** · 30 hits · 0 excerpts · 55 ms\n" +
                "99. [Example](<https://example.org/story>) — example.org"
            val delta = """{"choices":[{"delta":{"content":${JsonPrimitive(fixture)}},"finish_reason":"stop"}]}"""
            model.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody("data: $delta\n\ndata: [DONE]\n\n"))
            runBlocking {
                val p = app.container.apiProfiles.saveProfile(ApiProfile(
                    name = "Fixture", baseUrl = model.url("/v1").toString(), allowInsecureHttp = true,
                    defaultModelId = "local-review", timeoutSeconds = 6))
                app.container.preferences.defaultProfileId = p.id
            }
            val vm = ChatViewModel(app, SavedStateHandle())
            try {
                vm.onForegroundChanged(true)
                await { vm.state.value.loaded && vm.state.value.selectedModelId == "local-review" }
                vm.setSearchMode(SearchMode.OFF)
                val token = vm.composerDraft.value.token
                vm.updateComposerText("请照着示例复述", token)
                assertTrue(vm.send(token, emptyList()))
                await { vm.state.value.messages.lastOrNull()?.let {
                    it.role == Role.ASSISTANT && it.status == MessageStatus.COMPLETED
                } == true }
                val saved = vm.state.value.messages.last().content
                val parsed = SearchSources.parse(saved)
                assertNull(parsed.report)
                assertTrue(parsed.sources.isEmpty())
                assertTrue(parsed.body.contains("https://example.org/story"))
                assertEquals(1, SearchSources.registryFromHistory(listOf(saved)).nextNumber)
                assertEquals(1, model.requestCount)
            } finally {
                vm.onForegroundChanged(false)
                vm.viewModelScope.cancel()
            }
        }
    }

    @Test fun aCodeSpanDoesNotHideUnmatchedCitationElsewhereOnTheLine() {
        val message = "运行 \u0060pip [98]\u0060，参见 [99]。代码 \u0060[97]\u0060。"
        assertEquals(listOf(99), SearchSourceLinks.unmatched(message, setOf(1)))
    }
}
