package com.lightchat.app.ui.chat

import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.SearchSettings
import com.lightchat.app.network.DispatchPermit
import com.lightchat.app.network.search.SearchClient
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class SearchDestinationGrantTest {
    private lateinit var offered: MockWebServer
    private lateinit var changed: MockWebServer
    private lateinit var http: OkHttpClient
    @Before fun setUp() {
        offered=MockWebServer().also { it.start() }
        changed=MockWebServer().also { it.start() }
        http=OkHttpClient()
    }
    @After fun tearDown() {
        http.dispatcher.cancelAll()
        offered.shutdown()
        changed.shutdown()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
    private fun settings(server: MockWebServer=offered, adapter: SearchAdapter=SearchAdapter.SEARXNG,
        hasKey: Boolean=false)=SearchSettings(adapter=adapter,endpoint=server.url("/search").toString(),
        hasApiKey=hasKey,allowInsecureHttp=true,timeoutSeconds=5)
    private suspend fun execute(grant: SearchDestinationGrant, actual: SearchSettings, server: MockWebServer) {
        if(grant.permits(actual)) {
            server.enqueue(MockResponse().setHeader("Content-Type","application/json")
                .setBody("""{"results":[{"title":"Fixture","url":"https://example.com/fixture","content":"local"}]}"""))
            withTimeout(10_000){ SearchClient(http).search(actual,null,"private synthetic query",DispatchPermit()) }
        }
    }
    @Test fun mwmblOnlyGrantCannotExpandToOtherSourcesDespiteSharedWebEndpoint() {
        val only = SearchSettings(SearchAdapter.MWMBL, SearchAdapter.MWMBL.defaultEndpoint)
        val multi = only.copy(adapter = SearchAdapter.FREE)
        val grant = requireNotNull(SearchDestinationGrant.capture(only))
        assertTrue(grant.permits(only))
        assertFalse(grant.permits(multi))
        assertFalse(grant.permits(only.copy(endpoint = only.endpoint + "extra")))
        assertFalse(requireNotNull(SearchDestinationGrant.capture(multi)).permits(only))
    }
    @Test fun changedSearchOriginDoesNotReceivePreviousRoundsQuery()=runBlocking {
        val grant=requireNotNull(SearchDestinationGrant.capture(settings()))
        execute(grant,settings(changed),changed)
        assertEquals(0,changed.requestCount)
        assertEquals(0,offered.requestCount)
    }
    @Test fun changedAdapterAtSameOriginDoesNotReceivePreviousRoundsQuery()=runBlocking {
        val grant=requireNotNull(SearchDestinationGrant.capture(settings()))
        execute(grant,settings(adapter=SearchAdapter.CUSTOM_JSON),offered)
        assertEquals(0,offered.requestCount)
    }
    @Test fun removedOptionalCredentialDoesNotSilentlyAuthorizeDifferentSearchConfig()=runBlocking {
        val grant=requireNotNull(SearchDestinationGrant.capture(settings(hasKey=true)))
        execute(grant,settings(),offered)
        assertEquals(0,offered.requestCount)
    }
    @Test fun sameAdvertisedDestinationRemainsUsable()=runBlocking {
        val grant=requireNotNull(SearchDestinationGrant.capture(settings()))
        execute(grant,settings().copy(maxResults=3),offered)
        assertEquals(1,offered.requestCount)
    }
}
