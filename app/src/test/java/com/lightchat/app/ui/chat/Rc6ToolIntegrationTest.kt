package com.lightchat.app.ui.chat

import android.os.Looper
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
class Rc6ToolIntegrationTest {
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
    private val answer = "data: {\"choices\":[{\"delta\":{\"content\":\"done\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
    private val local = """{"index":0,"id":"lookup","type":"function","function":{"name":"memory_search","arguments":"{\"query\":\"apricot\"}"}}"""
    private val external = """{"index":1,"id":"news","type":"function","function":{"name":"web_search","arguments":"{\"query\":\"Python 3.13\"}"}}"""
    private fun calls(items: String) =
        "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[" + items + "]}}]}\n\n" +
            "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"

    @Test fun mixedBatchSearchAndMemoryReachOneOrderedContinuation() = runCase(false, false)
    @Test fun greetingOffersMemoryButNeverSearchesWeb() = runCase(true, false)
    @Test fun forcedSearchFirstThenMemoryAndNoSecondForcedWebRequest() = runCase(false, true)

    @Test fun modelProposalNeedsReviewEvenWithAutomaticSearch() = runCase(false,false,proposal=true)
    @Test fun emptyBingRetriesOnlyOnceAndShowsSettingsHint() = runCase(false,false,empty=true)
    @Test fun providerCannotCopyLocalTermsToWeb() = runCase(false,false,blocked=true)

    private fun runCase(greeting: Boolean, forced: Boolean, proposal: Boolean = false,
                        empty: Boolean = false, blocked: Boolean = false) {
        val app = RuntimeEnvironment.getApplication() as LightChatApp
        val container = app.container
        val mode = if (forced) SearchMode.ON else SearchMode.AUTO
        MockWebServer().use { model -> MockWebServer().use { web ->
            model.start()
            web.start()
            runBlocking {
                val p = container.apiProfiles.saveProfile(ApiProfile(name="Loopback", baseUrl=model.url("/v1").toString(),
                    allowInsecureHttp=true, defaultModelId="synthetic",timeoutSeconds=6))
                container.preferences.defaultProfileId = p.id
                container.searchSettings.save(SearchSettingsDraft(SearchAdapter.BING,web.url("/search").toString(),allowInsecureHttp=true))
                requireNotNull(container.memories.save(MemoryItem("mem",content="apricot private-fixture")))
            }
            val vm = ChatViewModel(app,SavedStateHandle())
            try {
                vm.onForegroundChanged(true)
                awaitState(vm) { vm.state.value.loaded && vm.state.value.selectedModelId == "synthetic" }
                val token = vm.composerDraft.value.token
                assertTrue(container.memoryPrivacy.setDraftToolsEnabled(token,true,SearchMode.AUTO,null))
                vm.setSearchMode(mode)
                awaitState(vm) { vm.state.value.searchMode == mode }
                if (proposal) {
                    val request = """{"index":0,"id":"proposal","type":"function","function":{"name":"memory_propose","arguments":"{\"operation\":\"CREATE\",\"category\":\"PREFERENCE\",\"content\":\"我喜欢柠檬茶\",\"source_quote\":\"我喜欢柠檬茶\"}"}}"""
                    model.enqueue(response(calls(request)))
                } else if (empty || blocked) {
                    repeat(2) { web.enqueue(MockResponse().setBody("<rss><channel/></rss>")) }
                    val call = external.replace("index\":1","index\":0")
                    model.enqueue(response(calls(if (blocked) call.replace("Python 3.13","apricot") else call)))
                } else if (!greeting) {
                    web.enqueue(MockResponse().setBody("<rss><channel><item><title>Python 3.13</title>" +
                        "<link>https://example.org/docs</link><description>Python 3.13 public-fixture notes</description></item></channel></rss>"))
                    if (forced) {
                        model.enqueue(response(calls(external.replace("index\":1","index\":0"))))
                        model.enqueue(response(calls(local)))
                    } else model.enqueue(response(calls(local+","+external)))
                }
                model.enqueue(response(answer))
                vm.updateComposerText(when {
                    greeting -> "额，你好？"
                    proposal -> "请记住：我喜欢柠檬茶"
                    else -> "请联网查 Python 3.13，再对照我的偏好"
                },token)
                assertTrue(vm.send(token,emptyList()))
                awaitState(vm) { vm.state.value.messages.lastOrNull()?.let {
                    it.role==Role.ASSISTANT && it.status==MessageStatus.COMPLETED } == true }
                val first = requireNotNull(model.takeRequest(1,TimeUnit.SECONDS)).body.readUtf8()
                assertEquals(!forced, first.contains("\"name\":\"memory_search\""))
                assertEquals(!greeting && !proposal, first.contains("\"name\":\"web_search\""))
                assertFalse(first.contains("private-fixture"))
                if (proposal) {
                    assertTrue(first.contains("\"name\":\"memory_propose\""))
                    assertEquals(0,web.requestCount)
                    val next = requireNotNull(model.takeRequest(1,TimeUnit.SECONDS)).body.readUtf8()
                    assertTrue(next.contains("pending_review"))
                    assertEquals(1,vm.state.value.messages.last().usage?.memoryProposals)
                    runBlocking {
                        val pending = container.memoryProposals.page().items.single()
                        assertEquals("我喜欢柠檬茶",pending.content)
                        assertEquals(com.lightchat.app.data.MemoryProposalState.PENDING_REVIEW,pending.state)
                        assertEquals(listOf("mem"),container.memories.all().map { it.id })
                    }
                } else if (empty || blocked) {
                    val next = requireNotNull(model.takeRequest(1,TimeUnit.SECONDS)).body.readUtf8()
                    if (blocked) {
                        assertEquals(0,web.requestCount)
                        assertTrue(next.contains("query withheld"))
                    } else {
                        assertEquals(2,web.requestCount)
                        val q1 = web.takeRequest().requestUrl!!.queryParameter("q")
                        val q2 = web.takeRequest().requestUrl!!.queryParameter("q")
                        assertEquals("Python 3.13",q1)
                        assertEquals("Python \"3.13\"",q2)
                        assertTrue(next.contains("status: empty"))
                        assertEquals(NoticeAction.OPEN_SEARCH_SETTINGS,vm.state.value.notice?.action)
                    }
                } else if (greeting) {
                    assertEquals(0,web.requestCount)
                    assertEquals(1,model.requestCount)
                } else {
                    if (forced) {
                        assertTrue(first.contains("\"tool_choice\":\"required\""))
                        val afterWeb = requireNotNull(model.takeRequest(1,TimeUnit.SECONDS)).body.readUtf8()
                        assertTrue(afterWeb.contains("\"name\":\"memory_search\""))
                        assertFalse(afterWeb.contains("\"tool_choice\":\"required\""))
                    }
                    val next = requireNotNull(model.takeRequest(1,TimeUnit.SECONDS)).body.readUtf8()
                    assertTrue(next.contains("private-fixture"))
                    assertTrue(next.contains("public-fixture"))
                    assertEquals(1,web.requestCount)
                    val outbound = requireNotNull(web.takeRequest(1,TimeUnit.SECONDS))
                    assertEquals("Python 3.13", outbound.requestUrl?.queryParameter("q"))
                    assertFalse(outbound.path.orEmpty().contains("apricot"))
                    assertEquals(1, vm.state.value.messages.last().usage?.memoryLookups)
                }
            } finally {
                vm.onForegroundChanged(false)
                vm.viewModelScope.cancel()
            }
        } }
    }
}
