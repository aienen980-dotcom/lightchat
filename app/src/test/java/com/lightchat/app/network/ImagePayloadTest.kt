package com.lightchat.app.network

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.network.anthropic.AnthropicMessagesClient
import com.lightchat.app.network.gemini.GeminiGenerateContentClient
import com.lightchat.app.network.openai.OpenAIChatCompletionsClient
import com.lightchat.app.network.openai.OpenAIResponsesClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Verifies that all four protocol builders serialize image attachments using
 * each provider's documented multimodal content shape, while keeping plain
 * text messages on the legacy string-content shape.
 */
class ImagePayloadTest {

    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient

    private val image = WireImage("image/jpeg", "QUJD")

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        http = OkHttpClient()
    }

    @After
    fun tearDown() {
        server.shutdown()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun profile(protocol: ApiProtocol, path: String): ApiProfile = ApiProfile(
        id = "p",
        name = "Test",
        protocol = protocol,
        baseUrl = server.url(path).toString(),
        apiKey = "test-key",
        hasApiKey = true,
        allowInsecureHttp = true,
        defaultModelId = "m",
        timeoutSeconds = 10,
    )

    private fun sse(body: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "text/event-stream; charset=utf-8")
        .setBody(body)

    private fun requestFor(protocol: ApiProtocol, path: String, messages: List<WireMessage>): ChatRequest =
        ChatRequest(
            profile = profile(protocol, path),
            modelId = "m",
            messages = messages,
        )

    private fun takeBody(): JsonObject = Json.parseToJsonElement(
        server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8(),
    ).jsonObject

    private fun collect(flow: Flow<ChatEvent>) = runBlocking {
        withTimeout(15_000) { flow.toList() }
    }

    @Test
    fun `chat completions sends text and image_url parts and skips empty text`() {
        val client = OpenAIChatCompletionsClient(http)
        server.enqueue(sse("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n"))
        collect(
            client.streamChat(requestFor(
                ApiProtocol.OPENAI_CHAT_COMPLETIONS,
                "/v1",
                listOf(
                    WireMessage("system", "be brief", images = listOf(image)),
                    WireMessage("user", "describe", images = listOf(image)),
                    WireMessage("assistant", "sure"),
                    WireMessage("user", "", images = listOf(image)),
                ),
            )),
        )
        val messages = takeBody()["messages"]!!.jsonArray
        assertEquals("be brief", messages[0].jsonObject["content"]!!.jsonPrimitive.content)

        val firstUser = messages[1].jsonObject["content"]!!.jsonArray
        assertEquals(2, firstUser.size)
        assertEquals("text", firstUser[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("describe", firstUser[0].jsonObject["text"]!!.jsonPrimitive.content)
        val imagePart = firstUser[1].jsonObject
        assertEquals("image_url", imagePart["type"]!!.jsonPrimitive.content)
        assertEquals(
            "data:image/jpeg;base64,QUJD",
            imagePart["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content,
        )

        assertEquals("sure", messages[2].jsonObject["content"]!!.jsonPrimitive.content)

        val imageOnly = messages[3].jsonObject["content"]!!.jsonArray
        assertEquals(1, imageOnly.size)
        assertEquals("image_url", imageOnly[0].jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `responses sends input_text and input_image content parts`() {
        val client = OpenAIResponsesClient(http)
        server.enqueue(
            sse(
                "data: {\"type\":\"response.output_text.delta\",\"delta\":\"ok\"}\n\n" +
                    "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n",
            ),
        )
        collect(
            client.streamChat(requestFor(
                ApiProtocol.OPENAI_RESPONSES,
                "/v1",
                listOf(
                    WireMessage("system", "be brief"),
                    WireMessage("user", "describe", images = listOf(image)),
                ),
            )),
        )
        val body = takeBody()
        assertEquals("be brief", body["instructions"]!!.jsonPrimitive.content)
        val input = body["input"]!!.jsonArray
        val user = input[0].jsonObject
        assertEquals("user", user["role"]!!.jsonPrimitive.content)
        val parts = user["content"]!!.jsonArray
        assertEquals("input_text", parts[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("describe", parts[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("input_image", parts[1].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(
            "data:image/jpeg;base64,QUJD",
            parts[1].jsonObject["image_url"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `anthropic sends text and base64 image blocks`() {
        val client = AnthropicMessagesClient(http)
        val sse = "event: content_block_delta\n" +
            "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n" +
            "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n"
        server.enqueue(sse(sse))
        collect(
            client.streamChat(requestFor(
                ApiProtocol.ANTHROPIC_MESSAGES,
                "/v1",
                listOf(
                    WireMessage("system", "be brief"),
                    WireMessage("user", "describe", images = listOf(image)),
                ),
            )),
        )
        val body = takeBody()
        assertEquals("be brief", body["system"]!!.jsonPrimitive.content)
        val content = body["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray
        assertEquals("text", content[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("describe", content[0].jsonObject["text"]!!.jsonPrimitive.content)
        val imageBlock = content[1].jsonObject
        assertEquals("image", imageBlock["type"]!!.jsonPrimitive.content)
        val source = imageBlock["source"]!!.jsonObject
        assertEquals("base64", source["type"]!!.jsonPrimitive.content)
        assertEquals("image/jpeg", source["media_type"]!!.jsonPrimitive.content)
        assertEquals("QUJD", source["data"]!!.jsonPrimitive.content)
    }

    @Test
    fun `gemini sends inlineData parts and keeps system text only`() {
        val client = GeminiGenerateContentClient(http)
        val sse = "data: {\"candidates\":[{\"index\":0,\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}]}\n\n"
        server.enqueue(sse(sse))
        collect(
            client.streamChat(requestFor(
                ApiProtocol.GEMINI_GENERATE_CONTENT,
                "/v1beta",
                listOf(
                    WireMessage("system", "be brief", images = listOf(image)),
                    WireMessage("user", "describe", images = listOf(image)),
                    WireMessage("assistant", "ok"),
                    WireMessage("user", "", images = listOf(image)),
                ),
            )),
        )
        val body = takeBody()
        val systemParts = body["systemInstruction"]!!.jsonObject["parts"]!!.jsonArray
        assertEquals(1, systemParts.size)
        assertEquals("be brief", systemParts[0].jsonObject["text"]!!.jsonPrimitive.content)

        val contents = body["contents"]!!.jsonArray
        val firstParts = contents[0].jsonObject["parts"]!!.jsonArray
        assertEquals("describe", firstParts[0].jsonObject["text"]!!.jsonPrimitive.content)
        val inline = firstParts[1].jsonObject["inlineData"]!!.jsonObject
        assertEquals("image/jpeg", inline["mimeType"]!!.jsonPrimitive.content)
        assertEquals("QUJD", inline["data"]!!.jsonPrimitive.content)

        val imageOnlyParts = contents[2].jsonObject["parts"]!!.jsonArray
        assertEquals(1, imageOnlyParts.size)
        assertTrue(imageOnlyParts[0].jsonObject.containsKey("inlineData"))
        assertFalse(imageOnlyParts[0].jsonObject.containsKey("text"))
    }
}
