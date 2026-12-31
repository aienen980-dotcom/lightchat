package com.lightchat.app.network

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class RequestTraceTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `records first request phases`() {
        server.enqueue(MockResponse().setBody("ok"))
        val trace = RequestTrace()
        val client = OkHttpClient().withRequestTrace(trace)
        try {
            val request = Request.Builder()
                .url(server.url("/v1"))
                .post("hi".toRequestBody("text/plain".toMediaType()))
                .build()
            client.newCall(request).execute().use { assert(it.isSuccessful) }
            val snapshot = trace.snapshot()
            assertNotNull(snapshot.dnsMs)
            assertNotNull(snapshot.connectMs)
            assertNotNull(snapshot.requestBodyMs)
            assertNotNull(snapshot.responseHeadersMs)
            assertNull(snapshot.tlsMs)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `later calls do not overwrite the first call phases`() {
        server.enqueue(MockResponse().setBody("one"))
        server.enqueue(MockResponse().setBody("two"))
        val trace = RequestTrace()
        val client = OkHttpClient().withRequestTrace(trace)
        try {
            fun call(): Request = Request.Builder().url(server.url("/v1")).build()
            client.newCall(call()).execute().use { assert(it.isSuccessful) }
            val first = trace.snapshot()
            client.newCall(call()).execute().use { assert(it.isSuccessful) }
            assertEquals(first, trace.snapshot())
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `unused trace is empty`() {
        assertEquals(RequestTrace.Snapshot(), RequestTrace().snapshot())
    }

    private fun response(vararg headers: Pair<String, String>): Response {
        val builder = Response.Builder()
            .request(Request.Builder().url("https://example.test/").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
        for ((name, value) in headers) builder.addHeader(name, value)
        return builder.build()
    }

    @Test
    fun `captures response id prefix and upstream ms from first response`() {
        val trace = RequestTrace()
        trace.noteResponse(
            response(
                "x-request-id" to "req_header_123456",
                "Server-Timing" to "edge;dur=10, origin;dur=42.4",
                "openai-processing-ms" to "999",
            ),
        )
        trace.noteResponse(response("x-request-id" to "req_second_9999", "Server-Timing" to "total;dur=999"))
        val snapshot = trace.snapshot()
        assertEquals("req_head", snapshot.responseIdPrefix)
        assertEquals(42L, snapshot.upstreamMs)
    }

    @Test
    fun `falls back through response id header names in order`() {
        val trace = RequestTrace()
        trace.noteResponse(response("request-id" to "body_req_12345"))
        assertEquals("body_req", trace.snapshot().responseIdPrefix)

        val openai = RequestTrace()
        openai.noteResponse(response("openai-request-id" to "oa_req_123456"))
        assertEquals("oa_req_1", openai.snapshot().responseIdPrefix)

        val amazon = RequestTrace()
        amazon.noteResponse(response("x-amzn-requestid" to "amzn_req_123456"))
        assertEquals("amzn_req", amazon.snapshot().responseIdPrefix)
    }

    @Test
    fun `upstream ms falls back to timing headers`() {
        val envoy = RequestTrace()
        envoy.noteResponse(response("Server-Timing" to "bad;dur=none", "x-envoy-upstream-service-time" to "321"))
        assertEquals(321L, envoy.snapshot().upstreamMs)

        val openai = RequestTrace()
        openai.noteResponse(response("openai-processing-ms" to "87"))
        assertEquals(87L, openai.snapshot().upstreamMs)

        val processing = RequestTrace()
        processing.noteResponse(response("x-processing-ms" to "54"))
        assertEquals(54L, processing.snapshot().upstreamMs)

        val invalid = RequestTrace()
        invalid.noteResponse(response("x-processing-ms" to "oops"))
        assertNull(invalid.snapshot().upstreamMs)
    }

    @Test
    fun `body response id is used only when no header id was captured`() {
        val trace = RequestTrace()
        trace.noteResponse(response())
        trace.noteResponseId("resp_abcdefghijkl")
        trace.noteResponseId("resp_second_ignored")
        assertEquals("resp_abc", trace.snapshot().responseIdPrefix)
    }

    @Test
    fun `blank body response id does not consume the slot`() {
        val trace = RequestTrace()
        trace.noteResponseId("   ")
        trace.noteResponseId("gemini-123456789")
        assertEquals("gemini-1", trace.snapshot().responseIdPrefix)
    }

    @Test
    fun `header response id wins over a later body id`() {
        val trace = RequestTrace()
        trace.noteResponse(response("x-request-id" to "request-header-123"))
        trace.noteResponseId("resp_body_123456")
        assertEquals("request-", trace.snapshot().responseIdPrefix)
    }

    @Test
    fun `body id is ignored once a body id was already recorded`() {
        val trace = RequestTrace()
        trace.noteResponseId("first-body-id-123")
        trace.noteResponseId("second-body-id-456")
        assertEquals("first-bo", trace.snapshot().responseIdPrefix)
    }
}
