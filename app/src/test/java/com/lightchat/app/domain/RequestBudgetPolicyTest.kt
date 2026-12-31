package com.lightchat.app.domain

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.ModelCapabilities
import com.lightchat.app.model.ModelInfo
import com.lightchat.app.model.toJson
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.WireMessage
import com.lightchat.app.network.anthropic.AnthropicMessagesClient
import com.lightchat.app.network.gemini.GeminiGenerateContentClient
import com.lightchat.app.network.openai.OpenAIChatCompletionsClient
import com.lightchat.app.network.openai.OpenAIResponsesClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestBudgetPolicyTest {
    private val chat = ApiProtocol.OPENAI_CHAT_COMPLETIONS
    private val anthropic = ApiProtocol.ANTHROPIC_MESSAGES
    private val gemini = ApiProtocol.GEMINI_GENERATE_CONTENT

    private fun plan(
        protocol: ApiProtocol = chat,
        total: Int? = null,
        maxOutput: Int? = null,
        manual: Int? = null,
        explicit: Int? = null,
        inputOnly: Int? = null,
        knownTotal: Int? = null,
    ): BudgetPlan = RequestBudgetPolicy.plan(
        ProviderBudgetLimits(protocol, total, maxOutput, inputOnly, knownTotal), manual, explicit,
    )

    private fun ready(result: BudgetPlan, input: Int, wire: Int?, reserved: Int?, automatic: Boolean) {
        assertEquals(BudgetPlan.Ready(input, wire, reserved, automatic), result)
    }

    @Test fun explicitOutputIsReservedExactlyAndManualInputCannotOverrideProviderWindow() {
        ready(plan(total = 4096, maxOutput = 2000, explicit = 500), 3596, 500, 500, false)
        ready(plan(total = 4096, maxOutput = 2000, explicit = 500, manual = 3000), 3000, 500, 500, false)
        ready(plan(total = 4096, maxOutput = 2000, explicit = 500, manual = 10000), 3596, 500, 500, false)
        // Explicit legal output larger than the automatic reserve remains untouched.
        ready(plan(total = 4096, maxOutput = 2000, explicit = 1500), 2596, 1500, 1500, false)
    }

    @Test fun automaticOutputWithKnownTotalWindowIsAnActualBoundedWireCap() {
        ready(plan(total = 4096), 3072, 1024, 1024, true)
        ready(plan(total = 4096, maxOutput = 512), 3584, 512, 512, true)
        ready(plan(total = 128000), 115200, 12800, 12800, true)
    }

    @Test fun outputAboveModelOrWindowCapIsClampedAndEmptyWindowIsRejected() {
        // The requested output is an upper bound: it clamps to the model's declared
        // output limit and still leaves the automatic input reserve in the window.
        ready(plan(total = 4096, maxOutput = 1000, explicit = 1001), 3096, 1000, 1000, false)
        ready(plan(total = 4096, explicit = 4096), 1024, 3072, 3072, false)
        ready(plan(total = 4096, explicit = 5000), 1024, 3072, 3072, false)
        // A new-conversation 384k default never overruns a small model.
        ready(plan(total = 128000, maxOutput = 4096, explicit = 384000), 123904, 4096, 4096, false)
        assertTrue(plan(total = 1) is BudgetPlan.Rejected)
    }

    @Test fun unknownTotalPreservesManualInputAndProviderDefault() {
        ready(plan(manual = 20000, explicit = 8000), 20000, 8000, 8000, false)
        ready(plan(), 12000, null, null, true)
        ready(plan(manual = 50000), 50000, null, null, true)
    }

    @Test fun explicitGeminiInputLimitDoesNotSubtractOutputButTotalStillBindsWhenKnown() {
        ready(plan(gemini, total = 32000, maxOutput = 8000, explicit = 4000, inputOnly = 32000),
            32000, 4000, 4000, false)
        ready(plan(gemini, total = 32000, maxOutput = 8000, inputOnly = 32000),
            32000, null, null, true)
        ready(plan(gemini, total = 32000, maxOutput = 8000, manual = 10000, inputOnly = 32000),
            10000, null, null, true)
        ready(plan(gemini, total = 30000, explicit = 4000, inputOnly = 30000, knownTotal = 32000),
            28000, 4000, 4000, false)
        // A legacy stored contextWindow alone is ambiguous; use conservative total semantics.
        ready(plan(gemini, total = 32000, explicit = 1000), 31000, 1000, 1000, false)
    }

    @Test fun modelMetadataDoesNotGuessInputOnlyFromProtocolOrAcceptNegativeLimits() {
        val legacy = ModelInfo("p", "legacy", contextWindow = 32000)
        assertNull(RequestBudgetPolicy.limits(gemini, legacy).inputOnlyLimit)
        val explicit = legacy.copy(capabilitiesJson = ModelCapabilities(
            providerInputTokenLimit = 30000, providerTotalContextTokenLimit = 32000,
        ).toJson())
        val known = RequestBudgetPolicy.limits(gemini, explicit)
        assertEquals(30000, known.inputOnlyLimit)
        assertEquals(32000, known.knownTotalLimit)
        assertNull(RequestBudgetPolicy.limits(chat, explicit).inputOnlyLimit)
        val invalid = explicit.copy(capabilitiesJson = ModelCapabilities(
            providerInputTokenLimit = -1, providerTotalContextTokenLimit = 0,
        ).toJson())
        assertNull(RequestBudgetPolicy.limits(gemini, invalid).inputOnlyLimit)
        assertNull(RequestBudgetPolicy.limits(gemini, invalid).knownTotalLimit)
    }

    @Test fun anthropicAutomaticReserveMatchesItsActualWireDefaultWhenWindowUnknown() {
        ready(plan(anthropic), 12000, null, 4096, true)
        ready(plan(anthropic, maxOutput = 1024), 12000, 1024, 1024, true)
        ready(plan(anthropic, total = 8192), 6144, 2048, 2048, true)
        ready(plan(anthropic, total = 128000), 123904, 4096, 4096, true)
    }

    private fun wireRequest(protocol: ApiProtocol, plan: BudgetPlan): ChatRequest {
        val accepted = plan as BudgetPlan.Ready
        return ChatRequest(
            profile = ApiProfile(protocol = protocol, baseUrl = "https://example.invalid/v1"),
            modelId = "m",
            messages = listOf(WireMessage("user", "hello")),
            maxOutputTokens = accepted.wireMaxOutputTokens,
            temperature = 0.25,
            topP = 0.8,
        )
    }

    @Test fun knownTotalAutomaticCapIsPresentInActualChatAndResponsesWirePayloads() {
        val http = OkHttpClient()
        val chatWire = Json.parseToJsonElement(OpenAIChatCompletionsClient(http).buildPayload(
            wireRequest(chat, plan(total = 4096)),
        )).jsonObject
        assertEquals("1024", chatWire["max_tokens"]?.jsonPrimitive?.content)
        assertEquals("0.25", chatWire["temperature"]?.jsonPrimitive?.content)
        assertEquals("0.8", chatWire["top_p"]?.jsonPrimitive?.content)
        val responses = ApiProtocol.OPENAI_RESPONSES
        val responsesWire = Json.parseToJsonElement(OpenAIResponsesClient(http).buildPayload(
            wireRequest(responses, plan(responses, total = 4096)),
        )).jsonObject
        assertEquals("1024", responsesWire["max_output_tokens"]?.jsonPrimitive?.content)
    }

    @Test fun anthropicWireReservesTheActualSelectedOutputCap() {
        val http = OkHttpClient()
        val a = Json.parseToJsonElement(AnthropicMessagesClient(http).buildPayload(
            wireRequest(anthropic, plan(anthropic, total = 8192)),
        )).jsonObject
        assertEquals("2048", a["max_tokens"]?.jsonPrimitive?.content)
    }

    @Test fun geminiWireRespectsTheActualSelectedOutputCap() {
        val g = GeminiGenerateContentClient(OkHttpClient())
        val total = Json.parseToJsonElement(g.buildPayload(wireRequest(gemini,
            plan(gemini, total = 32000),
        ))).jsonObject
        // Existing reserve formula: max(clamp(32000/4,256,4096), 32000/10) = 4096.
        assertEquals("4096", total["generationConfig"]?.jsonObject?.get("maxOutputTokens")?.jsonPrimitive?.content)
        val input = Json.parseToJsonElement(g.buildPayload(wireRequest(gemini,
            plan(gemini, total = 32000, inputOnly = 32000),
        ))).jsonObject
        assertNull(input["generationConfig"]?.jsonObject?.get("maxOutputTokens"))
        val explicit = Json.parseToJsonElement(g.buildPayload(wireRequest(gemini,
            plan(gemini, total = 32000, inputOnly = 32000, explicit = 4000),
        ))).jsonObject
        assertEquals("4000", explicit["generationConfig"]?.jsonObject?.get("maxOutputTokens")?.jsonPrimitive?.content)
    }

    @Test fun newChatWithNoMetadataNeverRequestsAnUnboundedOutput() {
        val defaults = com.lightchat.app.model.GenerationParams.newConversationDefaults()
        for (protocol in com.lightchat.app.model.ApiProtocol.entries) {
            val result = RequestBudgetPolicy.plan(ProviderBudgetLimits(protocol, null, null),
                defaults.contextLimit, defaults.maxOutputTokens) as BudgetPlan.Ready
            assertTrue(result.automaticOutput)
            assertEquals(ContextBudget.DEFAULT_MAX_INPUT_TOKENS, result.inputLimit)
            assertEquals(null, result.wireMaxOutputTokens)
        }
    }
}
