package com.lightchat.app.ui.chat

import android.os.Looper
import com.lightchat.app.R
import kotlinx.serialization.json.*
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.lightchat.app.LightChatApp
import com.lightchat.app.model.*
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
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

/** Exercise the real draft admission, VM, SQL, tool guards, search port,
 * request fitting, wire payload and final persistence. Servers are loopback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Rc16ToolIntegrationTest {
    private fun awaitState(vm: ChatViewModel, condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(12)
        }
        fail("Timed out: loaded=" + vm.state.value.loaded + " notice=" + vm.state.value.notice?.message +
            " status=" + vm.state.value.messages.lastOrNull()?.status)
    }
    private fun response(body: String) = MockResponse().setHeader("Content-Type","text/event-stream").setBody(body)
    private fun textReply(text: String, reason: String = "stop", reasoning: String? = null) = response(buildString {
        fun frame(field: String, fragment: String) {
            append("data: {\"choices\":[{\"index\":0,\"delta\":{\"$field\":")
            append(JsonPrimitive(fragment))
            append("}}]}\n\n")
        }
        reasoning?.chunked(5)?.forEach { frame("reasoning_content", it) }
        text.chunked(3).forEach { frame("content", it) }
        append("data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"$reason\"}]}\n\ndata: [DONE]\n\n")
    })

    @Test fun realSearchThenMarkupRecoversOnceWithoutTools() = exercise(true, DSML_SAMPLE, "OK [1]")
    @Test fun repeatedMarkupIsExplicitFailure() = exercise(true, DSML_SAMPLE, DSML_SAMPLE)
    @Test fun noToolExchangeCannotStartFromText() = exercise(false, DSML_SAMPLE, null)
    @Test fun visibleProseAvoidsExtraModelCall() = exercise(true, "OK [1]$DSML_SAMPLE", null)
    @Test fun outputLimitIsNotRetried() = exercise(true, DSML_SAMPLE, null, "length")
    @Test fun mixedReasoningAndBodyKeepOnlyVisibleProse() = exercise(false, "OK$DSML_SAMPLE", null)

    private fun exercise(search: Boolean, reply: String, recovery: String?, finish: String = "stop") {
        val app = RuntimeEnvironment.getApplication() as LightChatApp
        val container = app.container
        MockWebServer().use { model -> MockWebServer().use { web ->
            model.start()
            web.start()
            runBlocking {
                val p = container.apiProfiles.saveProfile(ApiProfile(name="Loopback", baseUrl=model.url("/v1").toString(),
                    allowInsecureHttp=true, defaultModelId="synthetic", timeoutSeconds=6))
                container.preferences.defaultProfileId = p.id
                container.searchSettings.save(SearchSettingsDraft(SearchAdapter.BING, web.url("/search").toString(), allowInsecureHttp=true)).getOrThrow()
            }
            val vm = ChatViewModel(app,SavedStateHandle())
            try {
                vm.onForegroundChanged(true)
                awaitState(vm) { vm.state.value.loaded && vm.state.value.selectedModelId == "synthetic" }
                vm.setSearchMode(SearchMode.AUTO)
                awaitState(vm) { vm.state.value.searchMode == SearchMode.AUTO }
                val token = vm.composerDraft.value.token
                if (search) {
                    web.enqueue(MockResponse().setBody("<rss><channel><item><title>Python 3.13</title>" +
                        "<link>https://example.org/docs</link><description>Python 3.13 public-fixture notes</description></item></channel></rss>"))
                    val call = """{"index":0,"id":"news","type":"function","function":{"name":"web_search","arguments":"{\"query\":\"Python 3.13\"}"}}"""
                    model.enqueue(response("data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[$call]}}]}\n\n" +
                        "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"))
                }
                model.enqueue(textReply(reply, finish, "thinking$DSML_SAMPLE"))
                if (recovery != null) model.enqueue(textReply(recovery))
                vm.updateComposerText("请联网查 Python 3.13", token)
                assertTrue(vm.send(token, emptyList()))
                awaitState(vm) { vm.state.value.messages.lastOrNull()?.let {
                    it.role == Role.ASSISTANT && it.status in setOf(MessageStatus.COMPLETED, MessageStatus.FAILED, MessageStatus.INTERRUPTED)
                } == true }
                val last = vm.state.value.messages.last()
                val persisted = runBlocking { requireNotNull(container.conversations.message(last.id)) }
                assertEquals(last.content,persisted.content)
                assertEquals("thinking",persisted.reasoningContent)
                assertFalse(last.content.contains("DSML"))
                assertFalse(last.content.contains("NEVER_DISPATCH"))
                assertEquals(if (search) 1 else 0,web.requestCount)
                assertEquals(1 + (if (search) 1 else 0) + (if (recovery != null) 1 else 0),model.requestCount)
                if (recovery != null) {
                    repeat(2) { model.takeRequest() }
                    val raw = model.takeRequest().body.readUtf8()
                    val body = Json.parseToJsonElement(raw).jsonObject
                    assertFalse(body.containsKey("tools"))
                    assertFalse(body.containsKey("tool_choice"))
                    assertTrue(raw.contains("public-fixture"))
                    assertFalse(raw.contains("NEVER_DISPATCH"))
                }
                when {
                    finish == "length" -> assertEquals(MessageStatus.INTERRUPTED,last.status)
                    (recovery ?: reply) == DSML_SAMPLE -> {
                        assertEquals(MessageStatus.FAILED,last.status)
                        assertEquals(app.getString(R.string.chat_tool_text_without_answer), last.errorInfo)
                    }
                    else -> {
                        assertEquals(MessageStatus.COMPLETED,last.status)
                        assertTrue(last.content.startsWith("OK"))
                        if (search) assertTrue(last.content.contains("example.org/docs"))
                    }
                }
            } finally {
                vm.onForegroundChanged(false)
                vm.viewModelScope.cancel()
            }
        } }
    }
}
