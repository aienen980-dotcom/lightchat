package com.lightchat.app.network

import com.lightchat.app.data.MemoryPrivacyController
import com.lightchat.app.data.MemoryPrivacyStore
import com.lightchat.app.data.MemoryRecipient
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.SearchMode
import com.lightchat.app.ui.chat.ChatTarget
import com.lightchat.app.ui.chat.RunIdentity
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Actual four provider SSE entrypoints on synthetic loopback HTTP, never a real API. */
class ModelMemoryPrivacyWireTest {
    private object Store : MemoryPrivacyStore {
        override fun readGlobalEnabled() = true
        override fun readConversationEnabled(conversationId: String) = true
        override fun writeGlobalEnabled(enabled: Boolean) = true
        override fun writeConversationEnabled(conversationId: String, enabled: Boolean) = true
    }
    private val router=ModelClientRouter(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
    private fun profile(server:MockWebServer,protocol:ApiProtocol)=ApiProfile(
        id="p",protocol=protocol,baseUrl=server.url("/v1").toString(),
        apiKey="synthetic-fixture",allowInsecureHttp=true,timeoutSeconds=2,
    )
    private fun deniedReply()=MockResponse().setResponseCode(400)
        .setHeader("Content-Type","application/json").setBody("""{"error":{"message":"fixture"}}""")

    @Test fun actualFourProviderOpenersNeverStartWhenMemoryReadRevokedAfterAssembly() = runBlocking {
        for (protocol in ApiProtocol.entries) {
            MockWebServer().use { server ->
                server.start(); server.enqueue(deniedReply())
                val p=profile(server,protocol)
                val c=MemoryPrivacyController(Store)
                val recipient=requireNotNull(MemoryRecipient.from(p,"fixture-model"))
                val lease=requireNotNull(c.beginRead(RunIdentity(ChatTarget.Persisted("c"),"r"),recipient,null,SearchMode.OFF))
                val request=ChatRequest(
                    profile=p,modelId="fixture-model",messages=listOf(WireMessage("user","synthetic-memory-body")),
                    conversationId="c",memoryPrivacy=lease.requestGuard(false),
                )
                assertTrue(c.setGlobalEnabled(false))
                val events=withTimeout(5000) { router.streamChat(request).toList() }
                assertEquals(protocol.name,0,server.requestCount)
                assertFalse(protocol.name,events.any{it == ChatEvent.RequestStarted})
                assertTrue(protocol.name,events.any{it is ChatEvent.Error && !it.retryable})
            }
        }
    }

    @Test fun guardedRequestDoesNotTransferLeaseAcrossActualProviderOrigin() = runBlocking {
        MockWebServer().use { authorized ->
            MockWebServer().use { other ->
                authorized.start(); other.start(); other.enqueue(deniedReply())
                val old=profile(authorized,ApiProtocol.OPENAI_RESPONSES)
                val c=MemoryPrivacyController(Store)
                val lease=requireNotNull(c.beginRead(
                    RunIdentity(ChatTarget.Persisted("c"),"r"),
                    requireNotNull(MemoryRecipient.from(old,"fixture-model")),null,SearchMode.OFF,
                ))
                val request=ChatRequest(
                    profile=profile(other,ApiProtocol.OPENAI_RESPONSES),modelId="fixture-model",
                    messages=listOf(WireMessage("user","synthetic-memory")),conversationId="c",
                    memoryPrivacy=lease.requestGuard(false),
                )
                val events=withTimeout(5000){router.streamChat(request).toList()}
                assertEquals(0,other.requestCount)
                assertFalse(events.any{it == ChatEvent.RequestStarted})
                assertTrue(events.any{it is ChatEvent.Error})
            }
        }
    }

    @Test fun revocationAfterOneActualOpenedRequestBlocksTheNextModelRound() = runBlocking {
        MockWebServer().use { server ->
            server.start(); server.enqueue(deniedReply()); server.enqueue(deniedReply())
            val p=profile(server,ApiProtocol.OPENAI_RESPONSES)
            val c=MemoryPrivacyController(Store)
            val lease=requireNotNull(c.beginRead(
                RunIdentity(ChatTarget.Persisted("c"),"r"),
                requireNotNull(MemoryRecipient.from(p,"fixture-model")),null,SearchMode.OFF,
            ))
            val request=ChatRequest(
                profile=p,modelId="fixture-model",messages=listOf(WireMessage("user","synthetic-memory")),
                conversationId="c",memoryPrivacy=lease.requestGuard(false),
            )
            val first=withTimeout(5000){router.streamChat(request).toList()}
            assertTrue(first.any{it == ChatEvent.RequestStarted})
            assertEquals(1,server.requestCount)
            assertTrue(c.setConversationEnabled("c",false))
            val second=withTimeout(5000){router.streamChat(request).toList()}
            assertEquals(1,server.requestCount)
            assertFalse(second.any{it == ChatEvent.RequestStarted})
        }
    }

    @Test fun unrelatedOrdinaryNoMemoryGuardStillAllowsActualRequest() = runBlocking {
        MockWebServer().use { server ->
            server.start(); server.enqueue(deniedReply())
            val p=profile(server,ApiProtocol.OPENAI_CHAT_COMPLETIONS)
            val c=MemoryPrivacyController(Store)
            assertTrue(c.setGlobalEnabled(false))
            val request=ChatRequest(profile=p,modelId="fixture-model",messages=listOf(WireMessage("user","ordinary question")))
            val events=withTimeout(5000){router.streamChat(request).toList()}
            assertEquals(1,server.requestCount)
            assertTrue(events.any{it == ChatEvent.RequestStarted})
            val wire=server.takeRequest(1,TimeUnit.SECONDS)!!
            assertTrue(wire.body.readUtf8().contains("ordinary question"))
        }
    }
}
