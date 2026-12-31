package com.lightchat.app.ui.settings

import com.lightchat.app.data.db.ProfileCredentialBindingException
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.network.openai.OpenAIChatCompletionsClient
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/** Actual ModelClient request path, two explicit loopback endpoints, synthetic markers only. */
class ProfileCredentialLoopbackTest {
    private val oldKey = "synthetic-loopback-key-A"
    private val replacement = "synthetic-loopback-key-B"
    private val oldHeader = "synthetic-loopback-header-A"
    private val client = OpenAIChatCompletionsClient(OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .writeTimeout(3, TimeUnit.SECONDS)
        .callTimeout(4, TimeUnit.SECONDS).build())

    private fun localServer() = MockWebServer().apply {
        start(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0)
        enqueue(MockResponse().setResponseCode(200).setBody("""{"data":[{"id":"synthetic-model"}]}"""))
    }
    private fun endpoint(server: MockWebServer) = "http://127.0.0.1:${server.port}/v1"
    private fun metadata(server: MockWebServer) = ApiProfile(
        id="synthetic-profile", name="Synthetic", baseUrl=endpoint(server), hasApiKey=true,
        allowInsecureHttp=true, timeoutSeconds=3,
        customHeaders=mapOf("X-Synthetic-Old-Auth" to oldHeader), createdAt=1,updatedAt=1,
    )
    private fun input(url: String, key: String="", clear: Boolean=false) =
        ProfileFormInput(name="Synthetic", baseUrl=url, allowInsecureHttp=true, apiKey=key,clearSavedKey=clear)
    private suspend fun testConnection(saved: ApiProfile, form: ProfileFormInput) {
        val effective=ProfileNetworkResolver.resolve(saved,form,readMetadata={saved},readNetwork={saved.copy(apiKey=oldKey)})
        val models=withTimeout(5_000){client.listModels(effective)}
        assertEquals(1,models.size)
    }

    @Test(timeout=15_000)
    fun changedPortWithoutReplacementMakesNoRequest() = runBlocking {
        localServer().use { origin ->
            localServer().use { target ->
                var blocked=false
                try { testConnection(metadata(origin),input(endpoint(target))) }
                catch (_:ProfileCredentialBindingException){ blocked=true }
                assertEquals("Changed origin must receive zero HTTP requests",0,target.requestCount)
                assertEquals(0,origin.requestCount)
                assertTrue(blocked)
            }
        }
    }

    @Test(timeout=15_000)
    fun changedPortWithExplicitReplacementUsesOnlyNewAuthentication() = runBlocking {
        localServer().use { origin ->
            localServer().use { target ->
                testConnection(metadata(origin),input(endpoint(target),key=replacement))
                val request=target.takeRequest(2,TimeUnit.SECONDS) ?: error("Expected one local request")
                assertEquals("Bearer "+replacement,request.getHeader("Authorization"))
                assertNull("Old custom auth is not forwarded",request.getHeader("X-Synthetic-Old-Auth"))
                assertEquals(1,target.requestCount)
                assertEquals(0,origin.requestCount)
            }
        }
    }

    @Test(timeout=15_000)
    fun sameOriginSavedAuthenticationStillWorks() = runBlocking {
        localServer().use { origin ->
            testConnection(metadata(origin),input(endpoint(origin)))
            val request=origin.takeRequest(2,TimeUnit.SECONDS) ?: error("Expected one local request")
            assertEquals("Bearer "+oldKey,request.getHeader("Authorization"))
            assertEquals(oldHeader,request.getHeader("X-Synthetic-Old-Auth"))
            assertEquals(1,origin.requestCount)
        }
    }
}
