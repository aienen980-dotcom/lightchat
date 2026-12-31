package com.lightchat.app.domain

import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.model.MemorySource
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.Role
import org.junit.Assert.assertEquals
import org.junit.Test

/** Follow-up regression of the first actual validator candidate, not the legacy adapter. */
class DreamProposalHardeningTest {
    private val scope = MemoryScopeRef(MemoryScope.CONVERSATION, "c1")
    private val normal = "I prefer Rust"

    private fun source(id: String, text: String = normal): DreamSourceSnapshot {
        val node = MessageNode(id, "c1", null, Role.USER, text)
        return DreamSourceSnapshot(node, node, persistedAndAllowed = true, verifiedDirectNormal = true)
    }

    private fun context() = DreamValidationContext(
        batchId = "b1", conversationId = "c1", expectedGeneration = 1, currentGeneration = 1,
        sources = mapOf("s1" to source("u1"), "s2" to source("u2", "A deleted fact")),
        enabled = true, autoApply = true, completeOverlapSnapshot = true,
    )

    private fun suggestion() = DreamChangeSuggestion(
        operation = DreamOperation.CREATE, scope = scope, category = MemoryCategory.PREFERENCE,
        content = normal, confidence = 0.95, importance = 3, sensitivity = MemorySensitivity.NORMAL,
        evidenceKind = DreamEvidenceKind.DIRECT,
        evidence = listOf(DreamEvidence("s1", normal)), reason = "Candidate",
    )

    private fun batch(vararg changes: DreamChangeSuggestion) = DreamSuggestionBatch("b1", changes.toList())

    @Test fun suppressedSourceAnywhereInOfferedBatchCannotBeLaunderedViaDifferentEvidence() {
        val c = context().copy(suppressedSources = setOf(MemorySource("c1", "u2")))
        assertEquals(
            DreamValidationResult.Rejected(DreamRejection.SUPPRESSED_SOURCE),
            DreamProposalValidator.validate(batch(suggestion()), c),
        )
    }

    @Test fun evenAnEmptySuggestionBatchMustNotValidateSuppressedOfferedSource() {
        val c = context().copy(suppressedSources = setOf(MemorySource("c1", "u2")))
        assertEquals(
            DreamValidationResult.Rejected(DreamRejection.SUPPRESSED_SOURCE),
            DreamProposalValidator.validate(batch(), c),
        )
    }

    @Test fun malformedUtf16SourceIdentityCannotBeHashedLossily() {
        // UTF-8 replacement of a lone surrogate would lose revision identity.
        val malformed = source("u\uD800")
        val c = context().copy(sources = mapOf("s1" to malformed))
        assertEquals(
            DreamValidationResult.Rejected(DreamRejection.INVALID_SOURCE),
            DreamProposalValidator.validate(batch(suggestion()), c),
        )
    }

    @Test fun secondUncitedSourcePreventsAutomaticCreation() {
        val result = DreamProposalValidator.validate(batch(suggestion()), context())
            as DreamValidationResult.Accepted
        assertEquals(DreamDisposition.PENDING_REVIEW, result.changes.single().disposition)
    }

    @Test fun unquotedCredentialInSecondOfferedSourceInvalidatesWholeBatch() {
        val c = context().copy(sources = mapOf(
            "s1" to source("u1"), "s2" to source("u2", "sk-synthetic123456789012345"),
        ))
        assertEquals(
            DreamValidationResult.Rejected(DreamRejection.CREDENTIAL),
            DreamProposalValidator.validate(batch(suggestion()), c),
        )
    }

    @Test fun credentialInModelQuoteIsRejectedEvenWhenSourcesAreClean() {
        val candidate = suggestion().copy(evidence = listOf(DreamEvidence("s1", "sk-synthetic123456789012345")))
        assertEquals(
            DreamValidationResult.Rejected(DreamRejection.CREDENTIAL),
            DreamProposalValidator.validate(batch(candidate), context()),
        )
    }
}
