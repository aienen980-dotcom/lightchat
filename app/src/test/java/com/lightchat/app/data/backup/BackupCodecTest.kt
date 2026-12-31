package com.lightchat.app.data.backup

import com.lightchat.app.data.db.JsonCodec
import com.lightchat.app.model.TokenUsage
import com.lightchat.app.model.RequestLatency
import com.lightchat.app.model.LatencyAttempt
import com.lightchat.app.model.LatencyAttemptKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BackupCodecTest {
    private fun profile(
        id: String = "p1",
        protocol: String = "OPENAI_CHAT_COMPLETIONS",
        baseUrl: String = "https://api.example.com/v1",
        insecure: Boolean = false,
    ) = BackupProfile(
        id = id,
        name = "Test profile",
        protocol = protocol,
        baseUrl = baseUrl,
        allowInsecureHttp = insecure,
        customHeaders = mapOf("X-Client-Version" to "1.0"),
        defaultModelId = "m1",
        timeoutSeconds = 60,
        createdAt = 100L,
        updatedAt = 101L,
    )

    private fun model(profileId: String = "p1", modelId: String = "m1") = BackupModel(
        profileId = profileId,
        modelId = modelId,
        displayName = "Model",
        contextWindow = 128_000,
        maxOutputTokens = 8_192,
        capabilitiesJson = null,
        source = "REMOTE",
        updatedAt = 101L,
    )

    private fun conversation(
        id: String = "c1",
        leaf: String? = "a1",
    ) = BackupConversation(
        id = id,
        title = "Test conversation",
        createdAt = 100L,
        updatedAt = 102L,
        activeLeafId = leaf,
        profileId = "p1",
        modelId = "m1",
    )

    private fun message(
        id: String,
        conversationId: String = "c1",
        parentId: String? = null,
        role: String = "USER",
        content: String = "hello",
    ) = BackupMessage(
        id = id,
        conversationId = conversationId,
        parentId = parentId,
        role = role,
        content = content,
        reasoningContent = "thinking",
        modelId = "m1",
        profileId = "p1",
        status = "COMPLETED",
        createdAt = 100L,
        updatedAt = 101L,
        usage = BackupUsage(1, 2, 3, null),
        finishReason = "stop",
        errorInfo = null,
    )

    private fun document(
        profiles: List<BackupProfile> = listOf(profile()),
        models: List<BackupModel> = listOf(model()),
        conversations: List<BackupConversation> = listOf(conversation()),
        messages: List<BackupMessage> = listOf(message("a1", parentId = null, role = "ASSISTANT")),
        settings: BackupSettings = BackupSettings(
            themeMode = "SYSTEM",
            defaultProfileId = "p1",
            searchAdapter = "TAVILY",
            searchEndpoint = "https://api.tavily.com/search",
            searchAllowInsecureHttp = false,
            searchMaxResults = 5,
            searchTimeoutSeconds = 15,
            searchModes = mapOf("c1" to "ON"),
            thinkingLevels = mapOf("c1" to "HIGH"),
            lastConversationId = "c1",
        ),
        memories: List<BackupMemory> = emptyList(),
        memoryTombstones: List<BackupMemoryTombstone> = emptyList(),
    ) = BackupDocument(
        format = BackupDocument.FORMAT,
        schemaVersion = BackupDocument.SCHEMA_VERSION,
        exportedAt = 1_000L,
        attachmentsIncluded = false,
        data = BackupData(
            profiles = profiles,
            models = models,
            conversations = conversations,
            messages = messages,
            settings = settings,
            memories = memories,
            memoryTombstones = memoryTombstones,
        ),
    )

    private fun memory(
        id: String = "mem1",
        scope: String = "GLOBAL",
        scopeId: String = "",
        content: String = "The user prefers short answers.",
        pinned: Boolean = false,
    ) = BackupMemory(
        id = id,
        scope = scope,
        scopeId = scopeId,
        category = "PREFERENCE",
        content = content,
        confidence = 0.8,
        importance = 3,
        sensitivity = "NORMAL",
        createdAt = 200L,
        updatedAt = 202L,
        lastAccessedAt = 203L,
        validUntil = null,
        version = 2,
        status = "ACTIVE",
        embeddingReference = null,
        sources = listOf(
            BackupMemorySource(conversationId = "c1", messageId = "a1"),
            BackupMemorySource(conversationId = "c1", messageId = null),
        ),
        versions = listOf(
            BackupMemoryVersion(
                version = 1,
                content = "The user prefers short answers.",
                category = "PREFERENCE",
                status = "ACTIVE",
                changedAt = 200L,
                reason = null,
            ),
            BackupMemoryVersion(
                version = 2,
                content = content,
                category = "PREFERENCE",
                status = "ACTIVE",
                changedAt = 202L,
                reason = "edited",
            ),
        ),
        pinned = pinned,
    )

    private fun tombstone(id: String = "mem-deleted") = BackupMemoryTombstone(
        memoryId = id,
        contentHash = "a".repeat(64),
        deletedAt = 300L,
    )

    private fun invalid(document: BackupDocument, expected: String) {
        try {
            BackupCodec.validate(document)
            fail("Expected invalid backup: $expected")
        } catch (e: BackupFormatException) {
            assertFalse(e.message.isNullOrBlank())
        }
    }

    @Test
    fun roundTripKeepsDataAndOmitsCredentials() {
        val original = document()
        val encoded = BackupCodec.encode(original)
        val decoded = BackupCodec.decode(encoded)

        assertEquals(original, decoded)
        assertFalse(encoded.contains("api_key"))
        assertFalse(encoded.contains("ciphertext"))
        assertFalse(encoded.contains("searchEncryptedApiKey"))
        assertFalse(encoded.contains("password"))
    }

    // Use the actual wire shape rather than deriving the expected JSON from
    // the BackupUsage serializer: the original four-counter format is valid
    // and expanded usage is allowed even without any reported token count.
    private fun wireUsage(usageJson: String?, schemaVersion: Int): String {
        val root = Json.parseToJsonElement(BackupCodec.encode(document())).jsonObject
        val data = root.getValue("data").jsonObject
        val message = data.getValue("messages").jsonArray.single().jsonObject
        val withUsage = if (usageJson == null) message - "usage"
        else message + ("usage" to Json.parseToJsonElement(usageJson))
        val messages = JsonArray(listOf(JsonObject(withUsage)))
        val replaced = JsonObject(data + ("messages" to messages))
        return JsonObject(root + mapOf("schema_version" to JsonPrimitive(schemaVersion), "data" to replaced)).toString()
    }

    @Test
    fun missingAndLegacyUsageRemainsReadable() {
        assertNull(BackupCodec.decode(wireUsage("null", 4)).data.messages.single().usage)
        assertNull(BackupCodec.decode(wireUsage(null, 4)).data.messages.single().usage)
        val legacy = """{"prompt_tokens":10,"completion_tokens":0,"total_tokens":null,"reasoning_tokens":null}"""
        for (version in 1..4) {
            val decoded = BackupCodec.decode(wireUsage(legacy, version))
            assertEquals(BackupUsage(10, 0, null, null), decoded.data.messages.single().usage)
        }
    }

    @Test
    fun estimateOnlyAndLatencyOnlyUsageCanBeImportedAndReExported() {
        // Allow the old counters to be absent, as well as explicitly null.
        for ((metric, expected) in mapOf("estimated_prompt_tokens" to 123, "first_token_ms" to 0)) {
            val raw = """{"$metric":$expected}"""
            val doc = BackupCodec.decode(wireUsage(raw, BackupDocument.SCHEMA_VERSION))
            val usage = Json.parseToJsonElement(BackupCodec.encode(doc)).jsonObject
                .getValue("data").jsonObject.getValue("messages").jsonArray.single().jsonObject
                .getValue("usage").jsonObject
            assertEquals(JsonPrimitive(expected), usage.getValue(metric))
            assertEquals(JsonNull, usage.getValue("prompt_tokens"))
            assertEquals(JsonNull, usage.getValue("completion_tokens"))
            assertEquals(JsonNull, usage.getValue("total_tokens"))
            assertEquals(JsonNull, usage.getValue("reasoning_tokens"))
        }
    }

    @Test
    fun rejectsNegativeCountAndTimeButAllowsSignedEstimateError() {
        val counts = """"prompt_tokens":null,"completion_tokens":null,"total_tokens":null,"reasoning_tokens":null"""
        for (metric in listOf("estimated_prompt_tokens", "cached_tokens", "first_sse_ms", "first_token_ms",
            "render_latency_ms", "dns_ms", "connect_ms", "tls_ms", "request_body_ms", "response_headers_ms",
            "upstream_ms")) {
            try {
                BackupCodec.decode(wireUsage("""{$counts,"$metric":-1}""", BackupDocument.SCHEMA_VERSION))
                fail("Negative $metric must not be restored")
            } catch (expected: BackupFormatException) {
                assertTrue(expected.message.orEmpty().contains("negative", ignoreCase = true))
            }
        }
        val raw = """{$counts,"prompt_delta_tokens":-9,"prompt_delta_percent":-18.0}"""
        val doc = BackupCodec.decode(wireUsage(raw, BackupDocument.SCHEMA_VERSION))
        val usage = Json.parseToJsonElement(BackupCodec.encode(doc)).jsonObject.getValue("data").jsonObject
            .getValue("messages").jsonArray.single().jsonObject.getValue("usage").jsonObject
        assertEquals(JsonPrimitive(-9), usage.getValue("prompt_delta_tokens"))
        assertEquals(JsonPrimitive(-18.0), usage.getValue("prompt_delta_percent"))
    }

    @Test
    fun legacyFourCountersAndAllOptionalMetricsRetainTheirExactWireValues() {
        val raw = """{
            "prompt_tokens":100,"completion_tokens":15,"total_tokens":115,"reasoning_tokens":5,
            "first_sse_ms":20,"first_token_ms":35,"render_latency_ms":4,"dns_ms":2,"connect_ms":3,
            "tls_ms":7,"request_body_ms":8,"response_headers_ms":18,"tools_enabled":false,
            "search_attempted":true,"has_images":false,"protocol":"OPENAI_CHAT_COMPLETIONS",
            "cached_tokens":0,"channel":"Test profile","session_fingerprint":"a1b2c3d4",
            "response_id_prefix":"resp_123","upstream_ms":10,"estimated_prompt_tokens":90,
            "prompt_delta_tokens":-10,"prompt_delta_percent":-10.0
        }"""
        val doc = BackupCodec.decode(wireUsage(raw, BackupDocument.SCHEMA_VERSION))
        val usage = Json.parseToJsonElement(BackupCodec.encode(doc)).jsonObject.getValue("data").jsonObject
            .getValue("messages").jsonArray.single().jsonObject.getValue("usage")
        assertEquals(Json.parseToJsonElement(raw), usage)
    }

    @Test
    fun storedUsageRoundTripsThroughSameMappingsAsBackupManager() {
        val samples = listOf(
            null,
            TokenUsage(estimatedPromptTokens = 123),
            TokenUsage(firstTokenMs = 0L),
            TokenUsage(searchAttempted = false),
            TokenUsage(latency = RequestLatency(
                prepareMs = 0L, queueMs = 20L, turnFirstReasoningMs = 100L, turnFirstAnswerMs = 130L,
                reasoningBindMs = 12L, answerDrawMs = 16L,
                attempts = listOf(
                    LatencyAttempt(LatencyAttemptKind.INITIAL, callAtMs = 25L, responseHeadersMs = 15L, statusCode = 400),
                    LatencyAttempt(LatencyAttemptKind.USAGE_COMPATIBILITY, callAtMs = 45L, serializeMs = 1L,
                        responseHeadersMs = 25L, firstDataMs = 40L, firstReasoningMs = 55L,
                        firstAnswerMs = 85L, statusCode = 200),
                ),
            )) ,
            TokenUsage(
                promptTokens = 100, completionTokens = 15, totalTokens = 115, reasoningTokens = 5,
                firstSseMs = 20L, firstTokenMs = 35L, renderLatencyMs = 4L, dnsMs = 2L,
                connectMs = 3L, tlsMs = 7L, requestBodyMs = 8L, responseHeadersMs = 18L,
                toolsEnabled = false, searchAttempted = true, hasImages = false,
                protocol = "OPENAI_CHAT_COMPLETIONS", cachedTokens = 0, channel = "Test profile",
                sessionFingerprint = "a1b2c3d4", responseIdPrefix = "resp_123", upstreamMs = 10L,
                estimatedPromptTokens = 90, promptDeltaTokens = -10, promptDeltaPercent = -10.0,
            ),
        )
        for (sample in samples) {
            val stored = JsonCodec.encodeUsage(sample)
            val usage = JsonCodec.decodeUsage(stored)?.let { BackupUsage.fromTokenUsage(it) }
            val doc = document(messages = listOf(message("a1").copy(usage = usage)))
            val restored = BackupCodec.decode(BackupCodec.encode(doc)).data.messages.single()
                .usage?.toTokenUsage()
            assertEquals(sample, JsonCodec.decodeUsage(JsonCodec.encodeUsage(restored)))
        }
    }

    @Test
    fun preciseDiagnosticsRequireSchemaSixAndOldWireFormatsKeepUnknown() {
        for (schema in 1..6) {
            val decoded = BackupCodec.decode(wireUsage("""{"prompt_tokens":7,"completion_tokens":null,"total_tokens":null,"reasoning_tokens":null}""", schema))
            assertEquals(schema, decoded.schemaVersion)
            val usage = decoded.data.messages.single().usage!!
            assertEquals(7,usage.promptTokens)
            assertNull(usage.latency)
        }
        val precise = document(messages = listOf(message("a1").copy(
            usage = BackupUsage(latency = RequestLatency(prepareMs = 0L)))))
        assertEquals(6,BackupCodec.decode(BackupCodec.encode(precise)).schemaVersion)
        invalid(precise.copy(schemaVersion = 5), "schema 6")
    }

    @Test
    fun invalidPreciseDiagnosticsAreRejectedWithoutLeakingOtherData() {
        for (latency in listOf(
            RequestLatency(), RequestLatency(prepareMs = -1),
            RequestLatency(attempts = List(13) { LatencyAttempt(LatencyAttemptKind.INITIAL, callAtMs = 0) }),
            RequestLatency(attempts = listOf(LatencyAttempt(LatencyAttemptKind.INITIAL, callAtMs = 0, statusCode = 999))),
            RequestLatency(attempts = listOf(LatencyAttempt(LatencyAttemptKind.INITIAL, callAtMs = 0,
                responseHeadersMs = 100, firstDataMs = 20))),
        )) {
            invalid(document(messages = listOf(message("a1").copy(usage = BackupUsage(latency = latency)))), "invalid latency")
        }
        val old = JsonCodec.decodeUsage("""{"promptTokens":7,"latency":{"prepareMs":-1}}""")
        assertEquals(TokenUsage(promptTokens = 7),old)
    }

    @Test
    fun emptyUsageAndNonFiniteEstimateErrorAreRejected() {
        invalid(document(messages = listOf(message("a1").copy(usage = BackupUsage()))), "empty usage")
        for (value in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            val usage = BackupUsage(promptDeltaPercent = value)
            invalid(document(messages = listOf(message("a1").copy(usage = usage))), "non-finite estimate error")
        }
    }

    @Test
    fun decodingRejectsUnknownMembersAndWrongFormat() {
        val encoded = BackupCodec.encode(document())
        try {
            BackupCodec.decode(encoded.replaceFirst("{", "{\"api_key\":\"secret\","))
            fail("Unknown field should be rejected")
        } catch (e: BackupFormatException) {
            assertFalse(e.message.isNullOrBlank())
        }
        invalid(document().copy(format = "other"), "format")
        invalid(document().copy(schemaVersion = BackupDocument.SCHEMA_VERSION + 1), "newer version")
        invalid(document().copy(schemaVersion = 0), "schema")
        invalid(document().copy(attachmentsIncluded = true), "attachments")
    }

    @Test
    fun validationRejectsDanglingReferencesAndDuplicates() {
        invalid(document(models = listOf(model(profileId = "missing"))), "profile")
        invalid(document(profiles = listOf(profile(), profile())), "Duplicate profile")
        invalid(
            document(messages = listOf(
                message("u1"),
                message("u1", role = "ASSISTANT"),
            )),
            "Duplicate message",
        )
        invalid(
            document(conversations = listOf(conversation(leaf = "missing"))),
            "leaf",
        )
        invalid(
            document(messages = listOf(message("u1", conversationId = "missing"))),
            "conversation",
        )
        invalid(
            document(messages = listOf(message("a1", parentId = "missing"))),
            "parent",
        )
        invalid(
            document(messages = listOf(message("a1", parentId = "a1"))),
            "own parent",
        )
    }

    @Test
    fun validationRejectsParentCyclesAndCrossConversationLinks() {
        val first = message("a1", parentId = "b1")
        val second = message("b1", parentId = "a1", role = "ASSISTANT")
        invalid(document(messages = listOf(first, second)), "cycle")

        invalid(
            document(
                conversations = listOf(conversation("c1"), conversation("c2", leaf = null)),
                messages = listOf(message("a1", conversationId = "c1", parentId = "b1")),
            ),
            "missing parent",
        )
    }

    @Test
    fun anonymousProviderBackupCannotChangeDestinationsOrEnableHttp() {
        for (name in listOf("FREE", "MWMBL")) {
            val settings = document().data.settings.copy(searchAdapter = name,
                searchAllowInsecureHttp = false, searchEndpoint = "https://api.mwmbl.org/api/v2/search/")
            val doc = document(settings = settings)
            assertEquals(doc, BackupCodec.decode(BackupCodec.encode(doc)))
            invalid(document(settings = settings.copy(searchEndpoint = "https://other.test/")), "anonymous search")
            invalid(document(settings = settings.copy(searchAllowInsecureHttp = true)), "anonymous search")
        }
    }

    @Test
    fun validationEnforcesUrlPolicyAndSettingsReferences() {
        invalid(
            document(profiles = listOf(profile(baseUrl = "http://api.example.com/v1", insecure = false))),
            "Base URL",
        )
        invalid(
            document(settings = document().data.settings.copy(searchEndpoint = "javascript:alert(1)")),
            "search endpoint",
        )
        invalid(
            document(settings = document().data.settings.copy(defaultProfileId = "gone")),
            "Default profile",
        )
        invalid(
            document(settings = document().data.settings.copy(searchModes = mapOf("gone" to "ON"))),
            "Search mode",
        )
        invalid(
            document(settings = document().data.settings.copy(lastConversationId = "gone")),
            "Last conversation",
        )
        invalid(
            document(settings = document().data.settings.copy(searchMaxResults = 9)),
            "result count",
        )
    }

    @Test
    fun allImplementedProtocolsAndThinkingLevelsRoundTrip() {
        val profiles = listOf(
            profile("p1", protocol = "OPENAI_CHAT_COMPLETIONS"),
            profile("p2", protocol = "OPENAI_RESPONSES"),
            profile("p3", protocol = "ANTHROPIC_MESSAGES"),
            profile("p4", protocol = "GEMINI_GENERATE_CONTENT"),
        )
        val models = profiles.map { model(it.id, "m1") }
        val doc = document(
            profiles = profiles,
            models = models,
            settings = document().data.settings.copy(
                defaultProfileId = "p1",
                searchAdapter = "SEARXNG",
                searchEndpoint = "https://searx.be/search",
                thinkingLevels = mapOf(
                    "c1" to "AUTO",
                    "c2" to "POWER",
                ),
            ),
            conversations = listOf(conversation("c1"), conversation("c2", leaf = null)),
        )
        assertEquals(doc, BackupCodec.decode(BackupCodec.encode(doc)))
    }

    @Test
    fun roundTripKeepsMemoriesSourcesVersionsAndTombstones() {
        val doc = document(
            memories = listOf(memory(pinned = true), memory("mem2", scope = "CONVERSATION", scopeId = "c1")),
            memoryTombstones = listOf(tombstone()),
        )
        val decoded = BackupCodec.decode(BackupCodec.encode(doc))
        assertEquals(doc, decoded)
        assertEquals(6, decoded.schemaVersion)
        assertEquals(2, decoded.data.memories.size)
        assertTrue(decoded.data.memories[0].pinned)
        assertFalse(decoded.data.memories[1].pinned)
        assertEquals(2, decoded.data.memories[0].sources.size)
        assertEquals(2, decoded.data.memories[0].versions.size)
        assertEquals(1, decoded.data.memoryTombstones.size)
    }

    @Test
    fun decodesSchemaOneWithoutMemoryFields() {
        val encoded = BackupCodec.encode(document(memories = listOf(memory())))
        val root = Json.parseToJsonElement(encoded).jsonObject
        val data = root.getValue("data").jsonObject
        val oldData = JsonObject(data - "memories" - "memory_tombstones")
        val oldRoot = JsonObject(
            root + mapOf(
                "schema_version" to JsonPrimitive(1),
                "data" to oldData,
            ),
        )
        val decoded = BackupCodec.decode(oldRoot.toString())
        assertEquals(1, decoded.schemaVersion)
        assertTrue(decoded.data.memories.isEmpty())
        assertTrue(decoded.data.memoryTombstones.isEmpty())
    }

    @Test
    fun decodesSchemaTwoMemoriesAsUnpinned() {
        val encoded = BackupCodec.encode(document(memories = listOf(memory(pinned = true))))
        val root = Json.parseToJsonElement(encoded).jsonObject
        val data = root.getValue("data").jsonObject
        val memories = data.getValue("memories").jsonArray.map { item ->
            val obj = item.jsonObject
            JsonObject(obj - "pinned")
        }
        val oldData = JsonObject(data + ("memories" to JsonArray(memories)))
        val oldRoot = JsonObject(
            root + mapOf(
                "schema_version" to JsonPrimitive(2),
                "data" to oldData,
            ),
        )
        val decoded = BackupCodec.decode(oldRoot.toString())
        assertEquals(2, decoded.schemaVersion)
        assertFalse(decoded.data.memories.single().pinned)
    }

    @Test
    fun roundTripKeepsMemoryBudgetsAndValidatesRanges() {
        val budgets = mapOf(
            "GLOBAL" to BackupMemoryBudget(maxItems = 2, maxTokens = 200),
            "CONVERSATION" to BackupMemoryBudget(maxItems = 5, maxTokens = 1200),
        )
        val doc = document(settings = document().data.settings.copy(memoryBudgets = budgets))
        val decoded = BackupCodec.decode(BackupCodec.encode(doc))
        assertEquals(doc, decoded)
        assertEquals(budgets, decoded.data.settings.memoryBudgets)
        invalid(
            document(settings = document().data.settings.copy(memoryBudgets = mapOf("BAD" to BackupMemoryBudget(2, 200)))),
            "memory budget scope",
        )
        invalid(
            document(settings = document().data.settings.copy(memoryBudgets = mapOf("GLOBAL" to BackupMemoryBudget(0, 200)))),
            "item budget",
        )
        invalid(
            document(settings = document().data.settings.copy(memoryBudgets = mapOf("GLOBAL" to BackupMemoryBudget(2, 99)))),
            "token budget",
        )
    }

    @Test
    fun decodesSchemaThreeWithoutMemoryBudgetsAsEmpty() {
        val encoded = BackupCodec.encode(
            document(settings = document().data.settings.copy(
                memoryBudgets = mapOf("GLOBAL" to BackupMemoryBudget(2, 200)),
            )),
        )
        val root = Json.parseToJsonElement(encoded).jsonObject
        val data = root.getValue("data").jsonObject
        val settings = data.getValue("settings").jsonObject
        val oldData = JsonObject(
            data + ("settings" to JsonObject(settings - "memory_budgets")),
        )
        val oldRoot = JsonObject(
            root + mapOf(
                "schema_version" to JsonPrimitive(3),
                "data" to oldData,
            ),
        )
        val decoded = BackupCodec.decode(oldRoot.toString())
        assertEquals(3, decoded.schemaVersion)
        assertTrue(decoded.data.settings.memoryBudgets.isEmpty())
    }

    private fun assertRejectedWithoutCredentialLeak(block: () -> Unit, secret: String) {
        try {
            block()
            fail("A memory containing credentials must be rejected")
        } catch (expected: BackupFormatException) {
            assertTrue("Expected a safe credential rejection",
                expected.message.orEmpty().contains("credential", ignoreCase = true))
            assertFalse("Error must never contain the credential", expected.message.orEmpty().contains(secret))
        }
    }

    @Test
    fun rejectsCredentialInCurrentMemoryEvenWhenItsHistoryIsSafe() {
        val secret = "sk-" + "syntheticexampleabc123456789"
        val unsafe = memory().copy(content = "My API key is $secret")
        val doc = document(memories = listOf(unsafe))
        assertRejectedWithoutCredentialLeak({ BackupCodec.validate(doc) }, secret)
    }

    @Test
    fun rejectsCredentialInAnyHistoricalVersionEvenWhenCurrentMemoryIsSafe() {
        val secret = "syntheticexampleabc123456789"
        val safe = memory()
        val past = safe.versions.first().copy(content = "password: $secret", status = "ARCHIVED")
        val unsafe = safe.copy(versions = listOf(past) + safe.versions.drop(1))
        val doc = document(memories = listOf(unsafe))
        assertRejectedWithoutCredentialLeak({ BackupCodec.validate(doc) }, secret)
    }

    @Test
    fun malformedBackupJsonNeverEchoesSensitiveInputInParseError() {
        val secret = "sk-" + "syntheticexampleabc123456789"
        val encoded = BackupCodec.encode(document())
        val malformed = encoded.replaceFirst("{", "{\"$secret\":true,")
        try {
            BackupCodec.decode(malformed)
            fail("Unknown backup member must be rejected")
        } catch (expected: BackupFormatException) {
            assertFalse("Parser diagnostic must not echo the credential",
                expected.message.orEmpty().contains(secret))
        }
    }

    @Test
    fun validationRejectsMalformedMemoriesAndTombstones() {
        invalid(document(memories = listOf(memory(scope = "GLOBAL", scopeId = "c1"))), "scope id")
        invalid(document(memories = listOf(memory(scope = "CONVERSATION", scopeId = ""))), "scope id")
        invalid(document(memories = listOf(memory().copy(category = "UNKNOWN"))), "category")
        invalid(document(memories = listOf(memory().copy(status = "UNKNOWN"))), "status")
        invalid(document(memories = listOf(memory().copy(confidence = 1.5))), "confidence")
        invalid(document(memories = listOf(memory().copy(importance = 6))), "importance")
        invalid(document(memories = listOf(memory().copy(content = " "))), "memory content")
        invalid(document(memories = listOf(memory().copy(version = 0))), "version")
        invalid(
            document(memories = listOf(memory(), memory())),
            "Duplicate memory id",
        )
        invalid(
            document(
                memories = listOf(
                    memory().copy(
                        sources = listOf(
                            BackupMemorySource("c1", "a1"),
                            BackupMemorySource("c1", "a1"),
                        ),
                    ),
                ),
            ),
            "duplicate source",
        )
        invalid(
            document(
                memories = listOf(
                    memory().copy(
                        versions = listOf(
                            BackupMemoryVersion(1, "x", "FACT", "ACTIVE", 1L),
                            BackupMemoryVersion(1, "y", "FACT", "ACTIVE", 2L),
                        ),
                    ),
                ),
            ),
            "duplicate stored version",
        )
        invalid(
            document(memories = listOf(memory().copy(versions = listOf(
                BackupMemoryVersion(1, "x", "UNKNOWN", "ACTIVE", 1L),
            )))),
            "category",
        )
        invalid(document(memoryTombstones = listOf(tombstone().copy(contentHash = "xyz"))), "hash")
        invalid(
            document(memoryTombstones = listOf(tombstone(), tombstone())),
            "Duplicate memory tombstone",
        )
    }

    @Test fun validatesScopeProvenanceAndGenerationReferences() {
        invalid(document(memories = listOf(memory(scope = "CONVERSATION", scopeId = "missing"))), "scope")
        invalid(document(memories = listOf(memory().copy(sources = listOf(BackupMemorySource("c1","missing"))))), "source")
        invalid(document(conversations = listOf(conversation(), conversation("c2", leaf = null)),
            memories = listOf(memory().copy(sources = listOf(BackupMemorySource("c2", "a1"))))), "source")
        for ((id, value) in listOf("missing" to "{}", "c1" to "{", "c1" to """{"maxMessages":0}""",
            "c1" to """{"temperature":2.1}""", "c1" to """{"topP":-1}""")) {
            invalid(document(settings = document().data.settings.copy(generationParams = mapOf(id to value))), "generation")
        }
    }
}
