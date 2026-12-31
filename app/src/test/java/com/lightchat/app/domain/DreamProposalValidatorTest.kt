package com.lightchat.app.domain

import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.model.MemorySource
import com.lightchat.app.model.MemoryStatus
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DreamProposalValidatorTest {
    private val sourceText = "I prefer Rust"
    private val scope = MemoryScopeRef(MemoryScope.CONVERSATION, "c1")
    private val global = MemoryScopeRef(MemoryScope.GLOBAL)
    private val assistant = MemoryScopeRef(MemoryScope.ASSISTANT, "a1")
    private val ref = MemorySource("c1", "u1")
    private val key = "sk-" + "synthetic123456789012345"

    private fun message(text: String = sourceText) = MessageNode(
        id = "u1", conversationId = "c1", parentId = null,
        role = Role.USER, content = text, status = MessageStatus.COMPLETED,
        updatedAt = 200L,
    )

    private fun source(node: MessageNode = message()) = DreamSourceSnapshot(
        sent = node, live = node, persistedAndAllowed = true, verifiedDirectNormal = true,
    )

    private fun context(snapshot: DreamSourceSnapshot = source()) = DreamValidationContext(
        batchId = "b1", conversationId = "c1", assistantId = "a1",
        expectedGeneration = 3, currentGeneration = 3,
        sources = mapOf("s1" to snapshot),
        enabled = true, completeOverlapSnapshot = true,
    )

    private fun create(text: String = sourceText) = DreamChangeSuggestion(
        operation = DreamOperation.CREATE, scope = scope,
        category = MemoryCategory.PREFERENCE, content = text,
        confidence = 0.95, importance = 3, sensitivity = MemorySensitivity.NORMAL,
        evidenceKind = DreamEvidenceKind.DIRECT,
        evidence = listOf(DreamEvidence("s1", sourceText)),
        reason = "Proposed preference",
    )

    private fun batch(vararg changes: DreamChangeSuggestion) =
        DreamSuggestionBatch("b1", changes.toList())

    private fun existing(text: String = "I prefer Python", memoryScope: MemoryScopeRef = scope) = MemoryItem(
        id = "actual-memory", scope = memoryScope.scope, scopeId = memoryScope.scopeId,
        content = text, version = 2, status = MemoryStatus.ACTIVE,
    )

    private fun update() = create().copy(
        operation = DreamOperation.UPDATE, targetHandle = "m1", expectedVersion = 2,
    )

    private fun targetContext(item: MemoryItem = existing()) = context().copy(
        autoApply = true, liveMemories = listOf(item),
        offeredTargets = mapOf("m1" to DreamOfferedTarget("actual-memory", 2)),
    )

    private fun rejected(reason: DreamRejection, b: DreamSuggestionBatch, c: DreamValidationContext = context()) {
        assertEquals(DreamValidationResult.Rejected(reason), DreamProposalValidator.validate(b, c))
    }

    private fun accepted(b: DreamSuggestionBatch, c: DreamValidationContext = context()): List<DreamValidatedChange> {
        val result = DreamProposalValidator.validate(b, c)
        assertTrue("Expected accepted, got $result", result is DreamValidationResult.Accepted)
        return (result as DreamValidationResult.Accepted).changes
    }

    @Test fun defaultIsOffAndRevocationRejectsTheWholeBatch() {
        rejected(DreamRejection.DISABLED, batch(create()), context().copy(enabled = false, autoApply = true))
    }

    @Test fun changedGenerationCannotAcceptLateResult() {
        rejected(DreamRejection.STALE_GENERATION, batch(create()), context().copy(currentGeneration = 4))
    }

    @Test fun incorrectBatchIdentitySchemaAndBoundsAreRejected() {
        rejected(DreamRejection.INVALID_BATCH, batch(create()).copy(batchId = "other"))
        rejected(DreamRejection.INVALID_BATCH, batch(create()).copy(schemaVersion = 2))
        rejected(DreamRejection.INVALID_BATCH, DreamSuggestionBatch("b1", List(17) { create() }))
    }

    @Test fun authorizedEmptyBatchHasNoChanges() {
        assertEquals(emptyList<DreamValidatedChange>(), accepted(batch()))
    }

    @Test fun legalCreateDefaultsToReviewWithRealBoundEvidence() {
        val item = accepted(batch(create())).single()
        assertEquals(DreamDisposition.PENDING_REVIEW, item.disposition)
        assertEquals(scope, item.scope)
        assertEquals(sourceText, item.content)
        val evidence = item.evidence.single()
        assertEquals(ref, evidence.source)
        assertEquals(0, evidence.startOffset)
        assertEquals(sourceText.length, evidence.endOffset)
        assertTrue(evidence.revisionHash.matches(Regex("[0-9a-f]{64}")))
        val differentRaw = message("  $sourceText ")
        val second = accepted(batch(create()), context(source(differentRaw))).single().evidence.single()
        assertNotEquals(evidence.revisionHash, second.revisionHash)
        assertEquals(2, second.startOffset)
    }

    @Test fun nonexistentUnapprovedOrForeignSourceCannotBeAccepted() {
        rejected(DreamRejection.INVALID_SOURCE, batch(create().copy(evidence = listOf(DreamEvidence("invented", sourceText)))))
        rejected(DreamRejection.INVALID_SOURCE, batch(create()), context(source().copy(live = null)))
        rejected(DreamRejection.INVALID_SOURCE, batch(create()), context(source().copy(persistedAndAllowed = false)))
        rejected(DreamRejection.INVALID_SOURCE, batch(create()), context(source(message().copy(conversationId = "c2"))))
    }

    @Test fun onlyCurrentCompletedUserRevisionCanBeEvidence() {
        rejected(DreamRejection.INVALID_SOURCE, batch(create()), context(source(message().copy(role = Role.ASSISTANT))))
        rejected(DreamRejection.INVALID_SOURCE, batch(create()), context(source(message().copy(status = MessageStatus.PENDING))))
        // Same timestamp but different raw revision, still has the offered quote.
        rejected(DreamRejection.INVALID_SOURCE, batch(create()), context(source().copy(live = message("$sourceText sometimes"))))
    }

    @Test fun exactQuoteMustBeInsideActuallyOfferedSlice() {
        val m = message("prefix $sourceText suffix")
        val exact = source(m).copy(sliceStart = 7, sliceEnd = 7 + sourceText.length)
        val item = accepted(batch(create()), context(exact)).single()
        assertEquals(7, item.evidence.single().startOffset)
        assertEquals(7 + sourceText.length, item.evidence.single().endOffset)
        rejected(DreamRejection.INVALID_EVIDENCE, batch(create().copy(evidence = listOf(DreamEvidence("s1", "prefix")))), context(exact))
        rejected(DreamRejection.INVALID_EVIDENCE, batch(create().copy(evidence = listOf(DreamEvidence("s1", "I prefer Kotlin")))), context(exact))
    }

    @Test fun noMissingOrRepeatedEvidenceAndNoInvalidSlice() {
        rejected(DreamRejection.INVALID_EVIDENCE, batch(create().copy(evidence = emptyList())))
        rejected(DreamRejection.INVALID_EVIDENCE, batch(create().copy(evidence = List(2) { DreamEvidence("s1", sourceText) })))
        rejected(DreamRejection.INVALID_SOURCE, batch(create()), context(source().copy(sliceEnd = 1000)))
        val emoji = source(message("a😀$sourceText"))
        rejected(DreamRejection.INVALID_SOURCE, batch(create()), context(emoji.copy(sliceStart = 2)))
    }

    @Test fun malformedFieldsUseExistingMemoryPolicyAndReasonLimits() {
        rejected(DreamRejection.INVALID_FIELDS, batch(create().copy(confidence = Double.NaN)))
        rejected(DreamRejection.INVALID_FIELDS, batch(create().copy(content = "x".repeat(4001))))
        rejected(DreamRejection.INVALID_FIELDS, batch(create().copy(importance = 6)))
        rejected(DreamRejection.INVALID_FIELDS, batch(create().copy(reason = "")))
        rejected(DreamRejection.INVALID_FIELDS, batch(create().copy(reason = "x".repeat(385))))
    }

    @Test fun credentialInContentReasonOrEntireUnsentSourceIsRejected() {
        rejected(DreamRejection.CREDENTIAL, batch(create(key)))
        rejected(DreamRejection.CREDENTIAL, batch(create().copy(reason = "Reason: $key")))
        val m = message("$sourceText\n$key")
        rejected(DreamRejection.CREDENTIAL, batch(create()), context(source(m).copy(sliceEnd = sourceText.length)))
    }

    @Test fun noRawCredentialThroughErrorsOrDebugStrings() {
        val bad = create().copy(reason = key, evidence = listOf(DreamEvidence("s1", key)))
        val b = batch(bad)
        val c = context(source(message(key)))
        val result = DreamProposalValidator.validate(b, c)
        assertEquals(DreamValidationResult.Rejected(DreamRejection.CREDENTIAL), result)
        listOf(bad, bad.evidence.single(), b, c, c.sources.getValue("s1"), result).forEach {
            assertFalse(it.toString().contains(key))
        }
    }

    @Test fun foreignScopeAndNoncanonicalGlobalAreRejected() {
        rejected(DreamRejection.INVALID_SCOPE, batch(create().copy(scope = MemoryScopeRef(MemoryScope.CONVERSATION, "c2"))))
        rejected(DreamRejection.INVALID_SCOPE, batch(create().copy(scope = MemoryScopeRef(MemoryScope.ASSISTANT, "a2"))))
        rejected(DreamRejection.INVALID_SCOPE, batch(create().copy(scope = MemoryScopeRef(MemoryScope.GLOBAL, "arbitrary"))))
    }

    @Test fun knownPromotionsAlwaysRequireReviewEvenWithAutoApply() {
        listOf(global, assistant).forEach { broader ->
            val item = accepted(batch(create().copy(scope = broader)), context().copy(autoApply = true)).single()
            assertEquals(DreamDisposition.PENDING_PROMOTION, item.disposition)
            assertEquals(broader, item.scope)
        }
    }

    @Test fun autoCreateRequiresExplicitConsentAndCompleteLocalProof() {
        val auto = context().copy(autoApply = true)
        assertEquals(DreamDisposition.AUTO_CREATE, accepted(batch(create()), auto).single().disposition)
        assertEquals(DreamDisposition.PENDING_REVIEW, accepted(batch(create()), auto.copy(completeOverlapSnapshot = false)).single().disposition)
        assertEquals(DreamDisposition.PENDING_REVIEW, accepted(batch(create()), context(source().copy(verifiedDirectNormal = false)).copy(autoApply = true)).single().disposition)
    }

    @Test fun inferenceOrSubstringCannotBecomeConfirmedDirectFact() {
        val auto = context().copy(autoApply = true)
        val inferred = accepted(batch(create("User prefers Rust")), auto).single()
        assertEquals(DreamDisposition.PENDING_REVIEW, inferred.disposition)
        assertEquals(DreamEvidenceKind.INFERRED, inferred.evidenceKind)
        val m = message("Someone said \"$sourceText\", but I disagree.")
        val fragment = accepted(batch(create()), context(source(m)).copy(autoApply = true)).single()
        assertEquals(DreamDisposition.PENDING_REVIEW, fragment.disposition)
        assertEquals(DreamEvidenceKind.INFERRED, fragment.evidenceKind)
        val explicitlyInferred = accepted(batch(create().copy(evidenceKind = DreamEvidenceKind.INFERRED)), auto).single()
        assertEquals(DreamDisposition.PENDING_REVIEW, explicitlyInferred.disposition)
    }

    @Test fun sensitiveOrInstructionCandidateNeverAutoCreates() {
        val auto = context().copy(autoApply = true)
        listOf(MemorySensitivity.PERSONAL, MemorySensitivity.SENSITIVE).forEach {
            assertEquals(DreamDisposition.PENDING_REVIEW, accepted(batch(create().copy(sensitivity = it)), auto).single().disposition)
        }
        assertEquals(DreamDisposition.PENDING_REVIEW, accepted(batch(create().copy(category = MemoryCategory.INSTRUCTION)), auto).single().disposition)
    }

    @Test fun unresolvedPotentialConflictBlocksAutomaticCreation() {
        val auto = context().copy(autoApply = true)
        listOf(scope, assistant, global).forEach { overlap ->
            val c = auto.copy(liveMemories = listOf(existing(memoryScope = overlap)))
            assertEquals(DreamDisposition.PENDING_REVIEW, accepted(batch(create()), c).single().disposition)
        }
        val pending = auto.copy(liveMemories = listOf(existing().copy(status = MemoryStatus.PENDING_REVIEW)))
        assertEquals(DreamDisposition.PENDING_REVIEW, accepted(batch(create()), pending).single().disposition)
        val multiple = accepted(batch(create(), create("Paraphrase")), auto)
        assertTrue(multiple.all { it.disposition == DreamDisposition.PENDING_REVIEW })
    }

    @Test fun equalNormalizedSameScopeMemoryOrDuplicateProposalIsNoChange() {
        val duplicate = existing("  I  PREFER RUST ")
        assertEquals(DreamDisposition.NO_CHANGE, accepted(batch(create()), context().copy(liveMemories = listOf(duplicate))).single().disposition)
        val repeated = accepted(batch(create(), create(" I   prefer Rust ")))
        assertEquals(listOf(DreamDisposition.PENDING_REVIEW, DreamDisposition.NO_CHANGE), repeated.map { it.disposition })
    }

    @Test fun normalizedTombstoneIsGlobalAndSameSourceSuppressionBlocksParaphrase() {
        val deletedHash = MemoryPolicy.contentHash("  I  PREFER RUST ")
        val tombstoned = context().copy(tombstoneHashes = setOf(deletedHash))
        rejected(DreamRejection.TOMBSTONED, batch(create()), tombstoned)
        rejected(DreamRejection.TOMBSTONED, batch(create().copy(scope = global)), tombstoned)
        rejected(DreamRejection.SUPPRESSED_SOURCE, batch(create("New paraphrase")), context().copy(suppressedSources = setOf(ref)))
        rejected(DreamRejection.SUPPRESSED_SOURCE, batch(create()), context().copy(suppressedSources = setOf(MemorySource("c1"))))
    }

    @Test fun deletedMemoryCannotBeRevivedEvenIfSeparateTombstoneSnapshotMissing() {
        val deleted = existing(sourceText, global).copy(status = MemoryStatus.DELETED)
        rejected(DreamRejection.TOMBSTONED, batch(create()), context().copy(liveMemories = listOf(deleted)))
    }

    @Test fun validUpdateRequiresReviewAndResolvesOpaqueTargetToRealId() {
        val item = accepted(batch(update()), targetContext()).single()
        assertEquals(DreamDisposition.PENDING_REVIEW, item.disposition)
        assertEquals("actual-memory", item.targetMemoryId)
        assertEquals(2, item.expectedVersion)
    }

    @Test fun createCannotSetTargetAndUnknownOrForeignUpdateCannotWrite() {
        rejected(DreamRejection.INVALID_TARGET, batch(create().copy(targetHandle = "m1", expectedVersion = 2)), targetContext())
        rejected(DreamRejection.INVALID_TARGET, batch(update().copy(targetHandle = "actual-memory")), targetContext())
        rejected(DreamRejection.INVALID_TARGET, batch(update()), targetContext(existing(memoryScope = MemoryScopeRef(MemoryScope.CONVERSATION, "c2"))))
    }

    @Test fun staleVersionArchivedTargetAndDuplicateUpdatesCannotOverwrite() {
        rejected(DreamRejection.STALE_TARGET, batch(update().copy(expectedVersion = 1)), targetContext())
        rejected(DreamRejection.STALE_TARGET, batch(update()), targetContext(existing().copy(version = 3)))
        rejected(DreamRejection.STALE_TARGET, batch(update()), targetContext(existing().copy(status = MemoryStatus.ARCHIVED)))
        rejected(DreamRejection.DUPLICATE_TARGET, batch(update(), update().copy(content = "New preference")), targetContext())
    }

    @Test fun updatesCannotChangeScopeAndCannotReintroduceTombstone() {
        rejected(DreamRejection.INVALID_TARGET, batch(update().copy(scope = global)), targetContext())
        rejected(DreamRejection.TOMBSTONED, batch(update()), targetContext().copy(tombstoneHashes = setOf(MemoryPolicy.contentHash(sourceText))))
    }

    @Test fun invalidSecondSuggestionRejectsEntireBatchWithoutPartialPlan() {
        rejected(DreamRejection.INVALID_EVIDENCE, batch(create(), create("Other").copy(evidence = emptyList())))
    }
}
