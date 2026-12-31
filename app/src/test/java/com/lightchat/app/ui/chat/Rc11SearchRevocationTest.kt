package com.lightchat.app.ui.chat

import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.SearchSettings
import com.lightchat.app.network.DispatchPermit
import com.lightchat.app.network.search.SearchClient
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test

class Rc11SearchRevocationTest {
    @Test fun sameHostCannotSwitchTheTenantOrRouteMidTurn() {
        val offered = SearchSettings(SearchAdapter.SEARXNG, "https://gateway.test/first?tenant=a")
        val grant = requireNotNull(SearchDestinationGrant.capture(offered))
        assertTrue(grant.permits(offered.copy(maxResults = 4, timeoutSeconds = 25)))
        assertFalse(grant.permits(offered.copy(endpoint = "https://gateway.test/second?tenant=a")))
        assertFalse(grant.permits(offered.copy(endpoint = "https://gateway.test/first?tenant=b")))
    }

    @Test fun turningSearchOffCancelsAllItsSocketsWithoutCancellingOtherOwners() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            repeat(3) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)) }
            val settings = SearchSettings(SearchAdapter.SEARXNG, server.url("/search").toString(),
                allowInsecureHttp = true, timeoutSeconds = 60)
            val cancelled = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            val http = OkHttpClient.Builder().eventListener(object : EventListener() {
                override fun canceled(call: Call) {
                    cancelled.add(call.request().url.queryParameter("q").orEmpty())
                }
            }).build()
            val client = SearchClient(http)
            val owner = DispatchPermit()
            val web = DispatchPermit()
            val other = DispatchPermit()
            fun start(q: String, permit: DispatchPermit) = async(Dispatchers.Default) {
                client.search(settings, null, q, owner, permit)
            }
            val one = start("one", web)
            val two = start("two", web)
            val three = start("other", other)
            try {
                repeat(3) { assertNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
                web.revoke()
                web.revoke()
                val returned = withTimeoutOrNull(2000) { joinAll(one, two); true } ?: false
                assertTrue("Revoked searches were still waiting for a response", returned)
                assertEquals(setOf("one", "two"), cancelled.toSet())
                assertTrue(one.isCancelled && two.isCancelled)
                assertFalse(owner.revoked)
                assertTrue(three.isActive)
                assertEquals(3, server.requestCount)
            } finally {
                listOf(one,two,three).forEach { it.cancelAndJoin() }
                http.dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        }
    }
}
