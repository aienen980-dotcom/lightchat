package com.lightchat.app.domain

import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.model.MemorySource
import com.lightchat.app.model.MemoryStatus
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role

/**
 * Pure local gate for a typed dream suggestion batch. A model may suggest,
 * never grant authority. There is deliberately no storage, network, clock,
 * scheduler, or executable tool path here. Wire decoding and the final
 * transactional re-check are separate mandatory gates before feature enable.
 */
object DreamProposalValidator {
    const val SCHEMA_VERSION = 1
    const val MAX_CHANGES = 16
    const val MAX_EVIDENCE = 8
    const val MAX_REASON_CHARS = 384
    const val MAX_SOURCE_CHARS = 64 * 1024
    const val MAX_SOURCE_HANDLES = 128

    fun validate(batch: DreamSuggestionBatch, context: DreamValidationContext): DreamValidationResult {
        if (!context.enabled) return reject(DreamRejection.DISABLED)
        if (context.expectedGeneration < 0L || context.expectedGeneration != context.currentGeneration) {
            return reject(DreamRejection.STALE_GENERATION)
        }
        if (batch.schemaVersion != SCHEMA_VERSION ||
            !canonicalId(batch.batchId) || batch.batchId != context.batchId ||
            batch.changes.size > MAX_CHANGES || context.sources.size > MAX_SOURCE_HANDLES
        ) return reject(DreamRejection.INVALID_BATCH)
        if (!canonicalId(context.conversationId) ||
            context.assistantId?.let { !canonicalId(it) } == true
        ) return reject(DreamRejection.INVALID_SCOPE)

        val localScope = MemoryScopeRef(MemoryScope.CONVERSATION, context.conversationId)
        val allowedScopes = listOfNotNull(
            localScope,
            MemoryScopeRef(MemoryScope.GLOBAL),
            context.assistantId?.let { MemoryScopeRef(MemoryScope.ASSISTANT, it) },
        ).toSet()

        // Check every supplied authoritative source, not just those selected by
        // the model. Scan the full source before looking at a slice or a quote.
        for ((handle, snapshot) in context.sources) {
            if (!canonicalId(handle)) return reject(DreamRejection.INVALID_SOURCE)
            sourceError(snapshot, context.conversationId)?.let { return reject(it) }
            // Any offered source may have influenced the response, even if
            // the model omits it from evidence. Do not allow suppression to
            // be bypassed by citing a different, unsuppressed source.
            val source = MemorySource(snapshot.sent.conversationId, snapshot.sent.id)
            if (source in context.suppressedSources ||
                MemorySource(source.conversationId) in context.suppressedSources
            ) return reject(DreamRejection.SUPPRESSED_SOURCE)
        }

        val tombstones = context.tombstoneHashes + context.liveMemories.asSequence()
            .filter { it.status == MemoryStatus.DELETED }
            .map { MemoryPolicy.contentHash(it.content) }.toSet()
        val existingContent = context.liveMemories.asSequence()
            .filter { it.status != MemoryStatus.DELETED }
            .map { MemoryScopeRef(it.scope, it.scopeId) to MemoryPolicy.contentHash(it.content) }
            .toSet()
        // Without a semantic conflict proof, any ACTIVE/PENDING overlap is a
        // possible conflict. A partial retrieval snapshot is never sufficient.
        val possibleConflict = context.liveMemories.any {
            MemoryScopeRef(it.scope, it.scopeId) in allowedScopes &&
                (it.status == MemoryStatus.ACTIVE || it.status == MemoryStatus.PENDING_REVIEW)
        }

        val seenCreates = HashSet<Pair<MemoryScopeRef, String>>()
        val seenUpdates = HashSet<String>()
        val plan = ArrayList<DreamValidatedChange>(batch.changes.size)

        for (change in batch.changes) {
            if (change.scope !in allowedScopes) return reject(DreamRejection.INVALID_SCOPE)
            if (change.content.length > MemoryPolicy.MAX_CONTENT_CHARS ||
                change.reason.length > MAX_REASON_CHARS ||
                change.reason.isBlank() || !wellFormedUtf16(change.content) || !wellFormedUtf16(change.reason)
            ) return reject(DreamRejection.INVALID_FIELDS)

            val content = MemoryPolicy.normalizeContent(change.content)
            val reason = MemoryPolicy.normalizeContent(change.reason)
            if (MemoryPolicy.containsCredential(reason)) return reject(DreamRejection.CREDENTIAL)
            when (MemoryPolicy.validateDraft(
                change.scope.scope, change.scope.scopeId, content, change.importance, change.confidence,
            )) {
                null -> Unit
                MemoryValidationError.CREDENTIAL -> return reject(DreamRejection.CREDENTIAL)
                else -> return reject(DreamRejection.INVALID_FIELDS)
            }

            val contentHash = MemoryPolicy.contentHash(content)
            if (contentHash in tombstones) return reject(DreamRejection.TOMBSTONED)

            if (change.evidence.isEmpty() || change.evidence.size > MAX_EVIDENCE) {
                return reject(DreamRejection.INVALID_EVIDENCE)
            }
            val verified = ArrayList<DreamVerifiedEvidence>(change.evidence.size)
            val seenHandles = HashSet<String>()
            var directProof = false

            for (evidence in change.evidence) {
                if (evidence.quote.isBlank() || evidence.quote.length > MemoryPolicy.MAX_CONTENT_CHARS ||
                    !wellFormedUtf16(evidence.quote)
                ) return reject(DreamRejection.INVALID_EVIDENCE)
                if (MemoryPolicy.containsCredential(MemoryPolicy.normalizeContent(evidence.quote))) {
                    return reject(DreamRejection.CREDENTIAL)
                }
                if (!seenHandles.add(evidence.sourceHandle)) return reject(DreamRejection.INVALID_EVIDENCE)
                val snapshot = context.sources[evidence.sourceHandle]
                    ?: return reject(DreamRejection.INVALID_SOURCE)
                val sent = snapshot.sent
                val source = MemorySource(sent.conversationId, sent.id)
                val start = sent.content.indexOf(evidence.quote, snapshot.sliceStart)
                if (start < snapshot.sliceStart || start > snapshot.sliceEnd ||
                    evidence.quote.length > snapshot.sliceEnd - start
                ) return reject(DreamRejection.INVALID_EVIDENCE)
                val end = start + evidence.quote.length
                if (!codePointBoundary(sent.content, start) || !codePointBoundary(sent.content, end)) {
                    return reject(DreamRejection.INVALID_EVIDENCE)
                }
                val revision = DreamSourceRevision.hash(sent) ?: return reject(DreamRejection.INVALID_SOURCE)
                val bound = DreamVerifiedEvidence(source, revision, start, end)
                if (bound in verified) return reject(DreamRejection.INVALID_EVIDENCE)
                verified += bound

                // A substring of a statement can reverse its meaning. Even
                // a full quote is not proof of a fact without an independent,
                // locally-established direct-normal eligibility flag.
                if (change.evidence.size == 1 &&
                    change.evidenceKind == DreamEvidenceKind.DIRECT &&
                    snapshot.verifiedDirectNormal &&
                    snapshot.sliceStart == 0 && snapshot.sliceEnd == sent.content.length &&
                    start == 0 && end == sent.content.length &&
                    MemoryPolicy.normalizeContent(sent.content) == content
                ) directProof = true
            }

            val promoted = change.scope != localScope
            val targetMemoryId: String?
            val disposition: DreamDisposition
            when (change.operation) {
                DreamOperation.CREATE -> {
                    if (change.targetHandle != null || change.expectedVersion != null) {
                        return reject(DreamRejection.INVALID_TARGET)
                    }
                    targetMemoryId = null
                    val key = change.scope to contentHash
                    disposition = when {
                        key in existingContent || !seenCreates.add(key) -> DreamDisposition.NO_CHANGE
                        promoted -> DreamDisposition.PENDING_PROMOTION
                        context.autoApply && context.completeOverlapSnapshot && !possibleConflict &&
                            batch.changes.size == 1 && context.sources.size == 1 && directProof &&
                            change.sensitivity == MemorySensitivity.NORMAL &&
                            (change.category == MemoryCategory.FACT || change.category == MemoryCategory.PREFERENCE) ->
                            DreamDisposition.AUTO_CREATE
                        else -> DreamDisposition.PENDING_REVIEW
                    }
                }
                DreamOperation.UPDATE -> {
                    val handle = change.targetHandle ?: return reject(DreamRejection.INVALID_TARGET)
                    val expected = change.expectedVersion ?: return reject(DreamRejection.INVALID_TARGET)
                    if (promoted || expected <= 0) return reject(DreamRejection.INVALID_TARGET)
                    val offered = context.offeredTargets[handle] ?: return reject(DreamRejection.INVALID_TARGET)
                    val current = context.liveMemories.singleOrNull { it.id == offered.memoryId }
                        ?: return reject(DreamRejection.STALE_TARGET)
                    if (MemoryScopeRef(current.scope, current.scopeId) != localScope) {
                        return reject(DreamRejection.INVALID_TARGET)
                    }
                    if (offered.version != expected || current.version != expected ||
                        current.status != MemoryStatus.ACTIVE
                    ) return reject(DreamRejection.STALE_TARGET)
                    if (!seenUpdates.add(current.id)) return reject(DreamRejection.DUPLICATE_TARGET)
                    targetMemoryId = current.id
                    // Model output never overwrites an existing memory, even
                    // when its confidence is high or auto-create is enabled.
                    disposition = DreamDisposition.PENDING_REVIEW
                }
            }

            plan += DreamValidatedChange(
                operation = change.operation,
                disposition = disposition,
                scope = change.scope,
                category = change.category,
                content = content,
                confidence = change.confidence,
                importance = change.importance,
                sensitivity = change.sensitivity,
                evidenceKind = if (directProof) DreamEvidenceKind.DIRECT else DreamEvidenceKind.INFERRED,
                evidence = verified.toList(),
                reason = reason,
                targetMemoryId = targetMemoryId,
                expectedVersion = change.expectedVersion,
            )
        }
        // Return a plan only after the entire batch passed validation. No
        // partial side effects, and no raw model response or unbound IDs.
        return DreamValidationResult.Accepted(plan.toList(), batch.batchId)
    }

    private fun reject(reason: DreamRejection) = DreamValidationResult.Rejected(reason)

    private fun canonicalId(value: String): Boolean =
        value.isNotBlank() && value.length <= MemoryPolicy.MAX_SCOPE_ID_CHARS &&
            value == value.trim() && wellFormedUtf16(value)

    private fun sourceError(snapshot: DreamSourceSnapshot, conversationId: String): DreamRejection? {
        val sent = snapshot.sent
        if (!snapshot.persistedAndAllowed || snapshot.live != sent ||
            sent.conversationId != conversationId || !canonicalId(sent.id) ||
            sent.role != Role.USER || sent.status != MessageStatus.COMPLETED ||
            sent.content.isBlank() || sent.content.length > MAX_SOURCE_CHARS ||
            !DreamSourceRevision.canHash(sent) ||
            snapshot.sliceStart < 0 || snapshot.sliceEnd > sent.content.length ||
            snapshot.sliceStart >= snapshot.sliceEnd ||
            !codePointBoundary(sent.content, snapshot.sliceStart) ||
            !codePointBoundary(sent.content, snapshot.sliceEnd)
        ) return DreamRejection.INVALID_SOURCE
        if (MemoryPolicy.containsCredential(MemoryPolicy.normalizeContent(sent.content))) {
            return DreamRejection.CREDENTIAL
        }
        return null
    }

    private fun codePointBoundary(value: String, offset: Int): Boolean =
        offset in 0..value.length &&
            (offset == 0 || offset == value.length ||
                !Character.isHighSurrogate(value[offset - 1]) || !Character.isLowSurrogate(value[offset]))

    private fun wellFormedUtf16(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            val ch = value[i++]
            if (Character.isHighSurrogate(ch)) {
                if (i >= value.length || !Character.isLowSurrogate(value[i++])) return false
            } else if (Character.isLowSurrogate(ch)) return false
        }
        return true
    }

}
