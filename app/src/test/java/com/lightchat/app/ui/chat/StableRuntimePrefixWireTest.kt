package com.lightchat.app.ui.chat

import com.lightchat.app.data.MemoryPrivacyController
import com.lightchat.app.data.MemoryPrivacyStore
import com.lightchat.app.data.MemoryRecipient
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.SearchMode
import com.lightchat.app.network.ChatEvent
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.ModelClientRouter
import com.lightchat.app.network.ToolSpec
import com.lightchat.app.network.WireMessage
import com.lightchat.app.network.WireImage
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Actual provider HTTP serialization on loopback, with synthetic input only. */
class StableRuntimePrefixWireTest {
    private object Store : MemoryPrivacyStore {
        override fun readGlobalEnabled() = true
        override fun readConversationEnabled(conversationId: String) = true
        override fun writeGlobalEnabled(enabled: Boolean) = true
        override fun writeConversationEnabled(conversationId: String, enabled: Boolean) = true
    }
    private val model = "fixture-model"
    private val persona = WireMessage("system", "Real configured persona.")
    private val common = listOf(
        WireMessage("user", "Historic A " + "alpha ".repeat(320)),
        WireMessage("assistant", "Historic B " + "beta ".repeat(320)),
        WireMessage("user", "Historic C " + "gamma ".repeat(320)),
        WireMessage("assistant", "Historic D " + "delta ".repeat(320)),
    )
    private val question1 = WireMessage("user", "FIRST_ACTUAL_QUESTION")
    private val answer1 = WireMessage("assistant", "FIRST_ACTUAL_ANSWER")
    private val question2 = WireMessage("user", "SECOND_ACTUAL_QUESTION",
        images = listOf(WireImage("image/png", "aW1hZ2U=")))
    private val tool = ToolSpec("web_search", "Search", buildJsonObject { put("type", "object") })
    private val context = RuntimePromptContext(
        localTime = "2030-01-01 12:00 UTC", modelId = model, maxInputTokens = 32000,
        estimatedInputTokens = 7111, remainingInputTokens = 24889,
        droppedCount = 1, droppedSummary = "FIRST_UNTRUSTED_DIGEST",
        memoryPrompt = "FIRST_UNTRUSTED_MEMORY", searchMode = SearchMode.AUTO,
        toolsEnabled = true, zh = false, outputLimitTokens = 1000,
    )
    private fun reply() = MockResponse().setResponseCode(400)
        .setHeader("Content-Type", "application/json")
        .setBody("""{"error":{"message":"synthetic fixture stop"}}""")

    private fun role(element: JsonElement) = (element as? JsonObject)?.get("role")?.jsonPrimitive?.content
    private fun system(payload: JsonObject, protocol: ApiProtocol): String = when (protocol) {
        ApiProtocol.OPENAI_CHAT_COMPLETIONS -> payload["messages"]!!.jsonArray
            .filter { role(it) == "system" }.joinToString("\n") { it.toString() }
        ApiProtocol.OPENAI_RESPONSES -> payload["instructions"].toString()
        ApiProtocol.ANTHROPIC_MESSAGES -> payload["system"].toString()
        ApiProtocol.GEMINI_GENERATE_CONTENT -> payload["systemInstruction"].toString()
    }
    private fun messages(payload: JsonObject, protocol: ApiProtocol): List<JsonElement> =
        when (protocol) {
            ApiProtocol.OPENAI_CHAT_COMPLETIONS -> payload["messages"]!!.jsonArray.filter { role(it) != "system" }
            ApiProtocol.OPENAI_RESPONSES -> payload["input"]!!.jsonArray
            ApiProtocol.ANTHROPIC_MESSAGES -> payload["messages"]!!.jsonArray
            ApiProtocol.GEMINI_GENERATE_CONTENT -> payload["contents"]!!.jsonArray
        }
    private fun texts(element: JsonElement): List<String> = when (element) {
        is JsonPrimitive -> listOf(element.content)
        is JsonArray -> element.flatMap(::texts)
        is JsonObject -> listOfNotNull((element["text"] as? JsonPrimitive)?.content) +
            listOfNotNull(element["content"], element["parts"]).flatMap(::texts)
        else -> emptyList()
    }
    private fun background(parts: List<JsonElement>): JsonObject = parts.flatMap(::texts)
        .mapNotNull { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
        .single { (it["kind"] as? JsonPrimitive)?.content == "lightchat_client_background_data" }

    private fun checkProtocol(protocol: ApiProtocol) = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(reply()); server.enqueue(reply())
            val profile = ApiProfile(id = "fixture", protocol = protocol, baseUrl = server.url("/v1").toString(),
                apiKey = "synthetic-only", allowInsecureHttp = true, timeoutSeconds = 2)
            val recipient = requireNotNull(MemoryRecipient.from(profile, model))
            val privacy = MemoryPrivacyController(Store)
            val router = ModelClientRouter(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
            suspend fun send(history: List<WireMessage>, facts: RuntimePromptContext, id: String): JsonObject {
                val lease = requireNotNull(privacy.beginRead(RunIdentity(ChatTarget.Persisted("fixture-conv"), id),
                    recipient, null, SearchMode.AUTO))
                val guard = lease.requestGuard(false)
                val raw = ChatRequest(profile = profile, modelId = model, messages = history,
                    conversationId = "fixture-conv", tools = listOf(tool), memoryPrivacy = guard,
                    maxOutputTokens = 1000)
                val assembled = RuntimePromptAssembly.attach(raw, facts)
                assertSame(guard, assembled.memoryPrivacy)
                val events = withTimeout(5000) { router.streamChat(assembled).toList() }
                assertTrue(events.any { it == ChatEvent.RequestStarted })
                val body = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS)).body.readUtf8()
                return Json.parseToJsonElement(body).jsonObject
            }
            val first = send(listOf(persona) + common + question1, context, "run1")
            val newer = context.copy(localTime = "2030-01-01 12:01 UTC", estimatedInputTokens = 9222,
                remainingInputTokens = 22778, droppedCount = 4, droppedSummary = "SECOND_UNTRUSTED_DIGEST",
                memoryPrompt = "SECOND_UNTRUSTED_MEMORY")
            val second = send(listOf(persona) + common + listOf(question1, answer1, question2), newer, "run2")
            assertEquals(2, server.requestCount)
            assertEquals(protocol.name, system(first, protocol), system(second, protocol))
            val a = messages(first, protocol)
            val b = messages(second, protocol)
            // Real serialized objects for each unchanged earlier turn, in exact order.
            assertEquals(protocol.name, common.map { it.content }, a.take(4).flatMap(::texts))
            assertEquals(protocol.name, common.map { it.content }, b.take(4).flatMap(::texts))
            val oldPrefix = a.take(4).joinToString(separator = "\n") { it.toString() }.toByteArray(Charsets.UTF_8)
            val newPrefix = b.take(4).joinToString(separator = "\n") { it.toString() }.toByteArray(Charsets.UTF_8)
            assertTrue(protocol.name, oldPrefix.size > 1000)
            assertArrayEquals(protocol.name, oldPrefix, newPrefix)
            assertTrue(a.last().toString().contains(question1.content))
            assertTrue(b.last().toString().contains(question2.content))
            assertTrue(b.last().toString().contains("aW1hZ2U="))
            assertEquals(listOf(question1.content, answer1.content), b.drop(4).take(2).flatMap(::texts))
            val firstData = background(a)
            val secondData = background(b)
            assertEquals(context.localTime, firstData["local_time"]?.jsonPrimitive?.content)
            assertEquals(newer.localTime, secondData["local_time"]?.jsonPrimitive?.content)
            assertEquals("FIRST_UNTRUSTED_MEMORY", firstData["retrieved_memory"]?.jsonPrimitive?.content)
            assertEquals("SECOND_UNTRUSTED_MEMORY", secondData["retrieved_memory"]?.jsonPrimitive?.content)
            assertEquals("SECOND_UNTRUSTED_DIGEST", secondData["omitted_history_excerpt"]?.jsonPrimitive?.content)
            assertEquals("4", secondData["omitted_history_count"]?.jsonPrimitive?.content)
            assertEquals("available", secondData["web_search_status"]?.jsonPrimitive?.content)
            assertFalse(system(first, protocol).contains("UNTRUSTED"))
            assertFalse(system(second, protocol).contains("UNTRUSTED"))
            assertEquals(first["tools"], second["tools"])
            assertTrue(first["tools"]!!.jsonArray.isNotEmpty())
        }
    }

    @Test fun chatCompletionsRealWirePrefix() = checkProtocol(ApiProtocol.OPENAI_CHAT_COMPLETIONS)
    @Test fun responsesRealWirePrefix() = checkProtocol(ApiProtocol.OPENAI_RESPONSES)
    @Test fun anthropicRealWirePrefix() = checkProtocol(ApiProtocol.ANTHROPIC_MESSAGES)
    @Test fun geminiRealWirePrefix() = checkProtocol(ApiProtocol.GEMINI_GENERATE_CONTENT)
}
