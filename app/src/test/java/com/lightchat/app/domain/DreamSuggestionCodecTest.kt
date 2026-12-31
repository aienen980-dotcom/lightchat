package com.lightchat.app.domain

import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemorySource
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DreamSuggestionCodecTest {
    private val sourceText = "I prefer Rust"
    private val scope = MemoryScopeRef(MemoryScope.CONVERSATION, "c1")
    private val fakeKey = "sk-synthetic123456789012345"

    private fun context(): DreamValidationContext {
        val user = MessageNode("u1", "c1", null, Role.USER, sourceText, updatedAt = 1L)
        return DreamValidationContext(
            batchId = "b1", conversationId = "c1", assistantId = "a1",
            expectedGeneration = 1, currentGeneration = 1,
            sources = mapOf("s1" to DreamSourceSnapshot(user, user, persistedAndAllowed = true)),
            enabled = true,
        )
    }

    private fun change(
        contentLiteral: String = "\"I prefer Rust\"",
        reasonLiteral: String = "\"Candidate\"",
        scopeType: String = "CONVERSATION",
        scopeRef: String = "target",
        operation: String = "CREATE",
        target: String = "null",
        version: String = "null",
        sourceHandle: String = "s1",
    ): String = """{"operation":"$operation","scope":{"type":"$scopeType","ref":"$scopeRef"},"category":"PREFERENCE","content":$contentLiteral,"confidence":0.95,"importance":3,"sensitivity":"NORMAL","evidence_kind":"DIRECT","sources":[{"id":"$sourceHandle","quote":"I prefer Rust"}],"reason":$reasonLiteral,"target_id":$target,"expected_version":$version}"""

    private fun batch(changes: String = change()): String =
        """{"schema_version":1,"batch_id":"b1","changes":[$changes]}"""

    private fun targetContext(handle: String = "m1") = context().copy(
        offeredTargets = mapOf(handle to DreamOfferedTarget("actual-memory", 2)),
        liveMemories = listOf(MemoryItem("actual-memory", MemoryScope.CONVERSATION, "c1", content = "Earlier", version = 2)),
    )

    private fun decode(raw: String, c: DreamValidationContext = context()) =
        DreamSuggestionCodec.decodeAndValidate(raw.toByteArray(Charsets.UTF_8), c)

    private fun reject(raw: String, c: DreamValidationContext = context()) =
        rejectBytes(raw.toByteArray(Charsets.UTF_8), c)

    private fun rejectBytes(raw: ByteArray, c: DreamValidationContext = context()) {
        val result = DreamSuggestionCodec.decodeAndValidate(raw, c)
        assertTrue("Expected rejection but got $result", result is DreamValidationResult.Rejected)
        assertFalse(result.toString().contains(fakeKey))
    }

    private fun accept(raw: String, c: DreamValidationContext = context()): List<DreamValidatedChange> {
        val result = decode(raw, c)
        assertTrue("Expected accepted, got $result", result is DreamValidationResult.Accepted)
        return (result as DreamValidationResult.Accepted).changes
    }

    @Test fun validExactSchemaDecodesToRealTypedPlan() {
        val item = accept(" \t\n" + batch() + "\r\n ").single()
        assertEquals(scope, item.scope)
        assertEquals(sourceText, item.content)
        assertEquals(DreamDisposition.PENDING_REVIEW, item.disposition)
        assertEquals(MemorySource("c1", "u1"), item.evidence.single().source)
        assertEquals(0.95, item.confidence, 0.0)
        assertEquals(3, item.importance)
        assertEquals(emptyList<DreamValidatedChange>(), accept(batch("")))
    }

    @Test fun validUnicodeEscapesAndStrictNumberExponentRemainSupported() {
        val raw = batch(change(reasonLiteral = "\"说明\\uD83D\\uDE00 \\\"quoted\\\"\""))
            .replace("\"confidence\":0.95", "\"confidence\":9.5e-1")
        val item = accept(raw).single()
        assertEquals("说明😀 \"quoted\"", item.reason)
        assertEquals(0.95, item.confidence, 0.0)
    }

    @Test fun explicitScopeAliasesMapOnlyToLocalScopesAndUpdatesResolveOfferedHandle() {
        val global = accept(batch(change(scopeType = "GLOBAL", scopeRef = "global"))).single()
        assertEquals(MemoryScopeRef(MemoryScope.GLOBAL), global.scope)
        assertEquals(DreamDisposition.PENDING_PROMOTION, global.disposition)
        val assistant = accept(batch(change(scopeType = "ASSISTANT", scopeRef = "assistant"))).single()
        assertEquals(MemoryScopeRef(MemoryScope.ASSISTANT, "a1"), assistant.scope)
        assertEquals(DreamDisposition.PENDING_PROMOTION, assistant.disposition)
        val update = accept(batch(change(operation = "UPDATE", target = "\"m1\"", version = "2")), targetContext()).single()
        assertEquals("actual-memory", update.targetMemoryId)
        assertEquals(2, update.expectedVersion)
        assertEquals(DreamDisposition.PENDING_REVIEW, update.disposition)
    }

    @Test fun duplicateTopLevelKeysRejectEvenIfLastValueMatches() {
        reject(batch().replace("\"batch_id\":\"b1\"", "\"batch_id\":\"wrong\",\"batch_id\":\"b1\""))
        reject(batch().replace("\"schema_version\":1", "\"schema_version\":2,\"schema_version\":1"))
    }

    @Test fun escapedDuplicateKeysAreSameDecodedIdentity() {
        reject(batch().replace("\"batch_id\":\"b1\"", "\"batch_\\u0069d\":\"wrong\",\"batch_id\":\"b1\""))
        reject(batch().replace("\"content\":\"I prefer Rust\"", "\"co\\u006etent\":\"bad\",\"content\":\"I prefer Rust\""))
    }

    @Test fun nestedDuplicateScopeAndEvidenceKeysAreRejected() {
        reject(batch().replace("\"ref\":\"target\"", "\"ref\":\"foreign\",\"ref\":\"target\""))
        reject(batch().replace("\"id\":\"s1\"", "\"id\":\"fake\",\"id\":\"s1\""))
    }

    @Test fun unknownRootChangeScopeAndEvidenceFieldsAreRejected() {
        reject(batch().replace("\"schema_version\":1", "\"schema_version\":1,\"extra\":true"))
        reject(batch().replace("\"reason\":\"Candidate\"", "\"reason\":\"Candidate\",\"execute_tool\":\"no\""))
        reject(batch().replace("\"ref\":\"target\"", "\"ref\":\"target\",\"scope_id\":\"c1\""))
        reject(batch().replace("\"quote\":\"I prefer Rust\"", "\"quote\":\"I prefer Rust\",\"extra\":1"))
    }

    @Test fun everyRequiredFieldIncludingExplicitNullTargetFieldsMustExist() {
        reject(batch().replace(",\"target_id\":null", ""))
        reject(batch().replace(",\"expected_version\":null", ""))
        reject(batch().replace(",\"reason\":\"Candidate\"", ""))
        reject(batch().replace("\"schema_version\":1,", ""))
        reject("""{"schema_version":1,"batch_id":"b1"}""")
    }

    @Test fun numericStringsAndNonStringContentAreNotCoerced() {
        reject(batch().replace("\"schema_version\":1", "\"schema_version\":\"1\""))
        reject(batch().replace("\"confidence\":0.95", "\"confidence\":\"0.95\""))
        reject(batch().replace("\"importance\":3", "\"importance\":\"3\""))
        reject(batch(change(contentLiteral = "true")))
        reject(batch(change(reasonLiteral = "null")))
        reject(batch(change(operation = "UPDATE", target = "\"m1\"", version = "\"2\"")), targetContext())
    }

    @Test fun confidenceOutsideExactRangeCannotBeRoundedIntoIt() {
        reject(batch().replace("\"confidence\":0.95", "\"confidence\":1.00000000000000000001"))
        reject(batch().replace("\"confidence\":0.95", "\"confidence\":-1e-400"))
        reject(batch().replace("\"confidence\":0.95", "\"confidence\":1e309"))
        reject(batch().replace("\"confidence\":0.95", "\"confidence\":NaN"))
    }

    @Test fun nonJsonNumericGrammarIsRejected() {
        reject(batch().replace("\"importance\":3", "\"importance\":03"))
        reject(batch().replace("\"importance\":3", "\"importance\":+3"))
        reject(batch().replace("\"confidence\":0.95", "\"confidence\":.95"))
        reject(batch().replace("\"confidence\":0.95", "\"confidence\":0."))
    }

    @Test fun unknownOperationEnumAndInvalidStructureAreRejected() {
        reject(batch(change(operation = "DELETE")))
        reject(batch(change(operation = "create")))
        reject(batch().replace("\"category\":\"PREFERENCE\"", "\"category\":\"anything\""))
        reject(batch().replace("\"sensitivity\":\"NORMAL\"", "\"sensitivity\":\"unknown\""))
        reject(batch().replace("\"evidence_kind\":\"DIRECT\"", "\"evidence_kind\":\"CONFIRMED\""))
        reject("""{"schema_version":1,"batch_id":"b1","changes":{}}""")
        reject(batch().replace("\"schema_version\":1", "\"schema_version\":2"))
    }

    @Test fun noCodeFencesTrailingTextBOMCommentsOrTrailingCommas() {
        val raw = batch()
        reject("Here is the result: $raw")
        reject("```json\n$raw\n```")
        reject("$raw trailing")
        reject("\uFEFF$raw")
        reject(raw.replace("\"changes\":[", "/* comment */\"changes\":["))
        reject(raw.dropLast(1) + ",}")
        reject(raw.replace("\"batch_id\"", "batch_id"))
    }

    @Test fun actualByteLimitAppliesEvenToWhitespaceOnlyPadding() {
        reject(" ".repeat(65_536) + batch())
    }

    @Test fun utf8ByteLimitIsNotUtf16CharacterCount() {
        val raw = batch(List(8) { change(contentLiteral = "\"" + "字".repeat(3000) + "\"") }.joinToString(","))
        val bytes = raw.toByteArray(Charsets.UTF_8)
        assertTrue(raw.length < 65_536)
        assertTrue(bytes.size > 65_536)
        rejectBytes(bytes)
    }

    @Test fun excessNestingRejectedBeforeADeepTreeCanBeTrusted() {
        val nested = "[".repeat(24) + "0" + "]".repeat(24)
        reject(batch().replace("\"schema_version\":1", "\"schema_version\":1,\"extra\":$nested"))
    }

    @Test fun actualMalformedUtf8BytesAreRejectedWithoutReplacement() {
        val prefix = batch().replace("Candidate", "AAA")
        val bytes = prefix.toByteArray(Charsets.UTF_8)
        val start = prefix.indexOf("AAA")
        bytes[start] = 0xC3.toByte()
        bytes[start + 1] = 0x28
        rejectBytes(bytes)
    }

    @Test fun malformedEscapedUnicodeAndRawControlCharactersReject() {
        reject(batch(change(reasonLiteral = "\"\\uD800\"")))
        reject(batch().replace("\"schema_version\":1", "\"schema_version\":1,\"extra\":\"\\uD800\""))
        reject(batch(change(reasonLiteral = "\"raw\u0001control\"")))
    }

    @Test fun realLocalScopeIdsAreNotWireReferences() {
        reject(batch(change(scopeRef = "c1")))
        reject(batch(change(scopeType = "ASSISTANT", scopeRef = "a1")))
        reject(batch(change(scopeType = "CONVERSATION", scopeRef = "assistant")))
        reject(batch(change(scopeType = "GLOBAL", scopeRef = "")))
    }

    @Test fun rawIdsCannotBecomeOpaqueHandlesEvenIfLocalCatalogWasMisconfigured() {
        val source = context().sources.getValue("s1")
        reject(batch(change(sourceHandle = "u1")), context().copy(sources = mapOf("u1" to source)))
        reject(batch(change(sourceHandle = "s01")), context().copy(sources = mapOf("s01" to source)))
        val rawUpdate = batch(change(operation = "UPDATE", target = "\"actual-memory\"", version = "2"))
        reject(rawUpdate, targetContext("actual-memory"))
    }

    @Test fun actualTypedSourceVersionConsentAndTombstoneGateStillRuns() {
        reject(batch(change(sourceHandle = "s2")))
        reject(batch(change(operation = "UPDATE", target = "\"m1\"", version = "1")), targetContext())
        reject(batch(), context().copy(enabled = false))
        reject(batch(), context().copy(currentGeneration = 2))
        reject(batch(), context().copy(batchId = "different"))
        reject(batch(), context().copy(suppressedSources = setOf(MemorySource("c1", "u1"))))
    }

    @Test fun modelTextCredentialAndParsingErrorsNeverEchoOriginal() {
        reject(batch(change(reasonLiteral = "\"$fakeKey\"")))
        reject(batch().replace("\"schema_version\":1", "\"schema_version\":1,\"$fakeKey\":true"))
        reject("$fakeKey not JSON")
        val result = decode("$fakeKey not JSON")
        assertEquals(DreamValidationResult.Rejected(DreamRejection.INVALID_BATCH), result)
        assertFalse(result.toString().contains(fakeKey))
    }

    @Test fun countLimitsCannotBeBypassedByLargeArrays() {
        reject(batch(List(17) { change() }.joinToString(",")))
        val nineSources = List(9) { """{"id":"s1","quote":"I prefer Rust"}""" }.joinToString(",")
        reject(batch(change().replace("""{"id":"s1","quote":"I prefer Rust"}""", nineSources)))
    }

    @Test fun disabledOrRevokedContextShortCircuitsEvenMalformedResponse() {
        assertEquals(DreamValidationResult.Rejected(DreamRejection.DISABLED), decode("not JSON", context().copy(enabled = false)))
        assertEquals(DreamValidationResult.Rejected(DreamRejection.STALE_GENERATION), decode("not JSON", context().copy(currentGeneration = 2)))
    }
}
