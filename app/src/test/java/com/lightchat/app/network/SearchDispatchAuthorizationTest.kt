package com.lightchat.app.network

import com.lightchat.app.model.SearchAdapter
import com.lightchat.app.model.SearchSettings
import com.lightchat.app.network.search.SearchClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** An exact run permit and a revocable search-only permit must both admit actual enqueue. */
class SearchDispatchAuthorizationTest {
    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient

    @Before fun setUp() {
        server=MockWebServer().also { it.start() }
        http=OkHttpClient()
    }
    @After fun tearDown() {
        http.dispatcher.cancelAll()
        server.shutdown()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun enqueue() = server.enqueue(MockResponse().setHeader("Content-Type","application/json")
        .setBody("""{"results":[{"title":"Fixture","url":"https://example.com/fixture","content":"local"}]}"""))
    private fun settings()=SearchSettings(adapter=SearchAdapter.SEARXNG,endpoint=server.url("/search").toString(),
        allowInsecureHttp=true,timeoutSeconds=5)
    private suspend fun perform(owner: DispatchPermit?, search: DispatchPermit?) =
        withTimeout(10_000) { SearchClient(http).search(settings(),null,"fixture",owner,search) }

    @Test fun revokedSearchPermissionCannotEnqueueOrMarkParentAdmitted() = runBlocking {
        val parent=DispatchPermit()
        val child=DispatchPermit().also { it.revoke() }
        enqueue()
        val outcome=runCatching { perform(parent,child) }
        assertEquals(0,server.requestCount)
        assertFalse(parent.hasAdmittedFirst)
        assertFalse(child.hasAdmittedFirst)
        assertTrue(outcome.exceptionOrNull() is CancellationException)
    }

    @Test fun revokedRunCannotSearchEvenIfSearchPermissionIsActive() = runBlocking {
        val parent=DispatchPermit().also { it.revoke() }
        val child=DispatchPermit()
        enqueue()
        val outcome=runCatching { perform(parent,child) }
        assertEquals(0,server.requestCount)
        assertFalse(child.hasAdmittedFirst)
        assertTrue(outcome.exceptionOrNull() is CancellationException)
    }

    @Test fun actualSearchMarksBothPermitAdmissions() = runBlocking {
        val parent=DispatchPermit()
        val child=DispatchPermit()
        enqueue()
        assertEquals("Fixture",perform(parent,child).single().title)
        assertEquals(1,server.requestCount)
        assertTrue(parent.hasAdmittedFirst)
        assertTrue(child.hasAdmittedFirst)
    }

    @Test fun alreadyAdmittedSearchCanBeDisabledWithoutReopeningLater() = runBlocking {
        val parent=DispatchPermit()
        val child=DispatchPermit()
        enqueue()
        enqueue()
        assertEquals("Fixture",perform(parent,child).single().title)
        child.revoke()
        val outcome=runCatching { perform(parent,child) }
        assertEquals(1,server.requestCount)
        assertTrue(outcome.exceptionOrNull() is CancellationException)
    }

    @Test fun pausedOwnerDoesNotConsumeSearchAdmission() = runBlocking {
        val parent=DispatchPermit().also { it.setForegroundBeforeFirstDispatch(false) }
        val child=DispatchPermit()
        enqueue()
        val outcome=runCatching { perform(parent,child) }
        assertEquals(0,server.requestCount)
        assertFalse(child.hasAdmittedFirst)
        assertTrue(outcome.exceptionOrNull() is DispatchPausedException)
    }

    @Test fun ordinaryExistingNoSearchPermitPathRetainsBehavior() = runBlocking {
        enqueue()
        assertEquals("Fixture",perform(DispatchPermit(),null).single().title)
        assertEquals(1,server.requestCount)
    }
}
