package com.lightchat.app.data

import com.lightchat.app.domain.ContextBudget
import com.lightchat.app.domain.MemoryPolicy
import com.lightchat.app.domain.MemoryRetrieval
import com.lightchat.app.model.MemoryBudget
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.DispatchPermit
import com.lightchat.app.network.WireToolCall
import com.lightchat.app.ui.chat.RunIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.UUID

internal interface MemoryToolCandidateSource {
    suspend fun candidates(conversationId: String, now: Long, terms: Set<String>): List<MemoryItem>
    suspend fun isTombstoned(content: String): Boolean
}

internal data class MemoryToolOutcome(val content: String, val accepted: Boolean)

/** Internal application evidence, never a tool/result wire field. */
internal class MemoryToolTarget(
    val id: String, val version: Int, val scope: MemoryScope, val scopeId: String,
    val contentHash: String, val sensitivity: MemorySensitivity,
) {
    companion object {
        /** Exact stored text, not the search-normalized tombstone hash. */
        fun contentHashOf(content: String): String = MessageDigest.getInstance("SHA-256")
            .digest(content.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}

/** One bounded, non-agent lookup session attached to an actual ordinary run.
 * Automatic and active retrieval share per-domain item/token caps and a
 * conservative aggregate cap. No provider request or storage writes here. */
internal class MemoryToolSession internal constructor(
    private val access: MemoryToolAccess,
    private val source: MemoryToolCandidateSource,
    budgets: Map<MemoryScope, MemoryBudget>,
    private val zh: Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(
        access: MemoryToolAccess, repository: MemoryRepository,
        budgets: Map<MemoryScope, MemoryBudget>, zh: Boolean,
    ) : this(access, object : MemoryToolCandidateSource {
        override suspend fun candidates(conversationId: String, now: Long, terms: Set<String>) =
            repository.toolCandidates(conversationId, now, terms)
        override suspend fun isTombstoned(content: String) = repository.isTombstoned(content)
    }, budgets, zh)

    private val limits = MemoryScope.entries.associateWith { (budgets[it] ?: MemoryBudget.DEFAULT).clamped() }
    private val totalMaxTokens = limits.values.sumOf { it.maxTokens }.toLong()
    private val totalMaxItems = limits.values.sumOf { it.maxItems }
    private val mutex = Mutex() // serializes bounded suspended lookups; never held by a provider opener
    private val stateLock = Any()
    private var automaticReserved = false
    private var attempts = 0
    private var totalTokens = 0L
    private var totalItems = 0
    private val usedTokens = HashMap<MemoryScope, Long>()
    private val usedItems = HashMap<MemoryScope, Int>()
    private val seenIds = HashSet<String>()
    private val seenText = HashSet<String>()
    private data class GeneratedResult(
        val outcome: MemoryToolOutcome,
        val refs: Map<String, MemoryToolTarget>,
        var callId: String? = null,
    )
    private val generated = ArrayList<GeneratedResult>(MAX_LOOKUPS + 1)
    private val targets = HashMap<String, MemoryToolTarget>() // actual admitted result refs only

    /** Reserve the complete selected automatic block once, before dispatch.
     * A later final-fit trim only makes this conservative, never widens access. */
    fun reserveAutomatic(items: List<MemoryItem>) = synchronized(stateLock) {
        if (automaticReserved) return@synchronized
        automaticReserved = true
        if (items.isNotEmpty()) totalTokens += MemoryRetrieval.renderedHeaderCost(zh)
        for (item in items) {
            val cost = MemoryRetrieval.renderedItemCost(item, zh)
            charge(item, cost)
        }
    }

    fun isLive(): Boolean = access.isLive()
    fun owns(identity: RunIdentity): Boolean = access.owns(identity)
    fun revoke() = access.revoke()
    fun proposalConsentStamp(): String? = access.proposalConsentStamp()
    fun requestGuard(containsSensitive: Boolean): MemoryRequestGuard =
        access.requestGuard(containsSensitive, ::publishAdmittedResults)

    fun authorizeProposal(identity: RunIdentity, ownerPermit: DispatchPermit, expectedStamp: String): Boolean =
        access.authorizeProposal(identity, ownerPermit, expectedStamp)

    /** Bind only exactly the outcome object created by this session to the
     * authorized real call ID before the dispatcher adds its tool result. */
    fun bindSearchResult(callId: String, outcome: MemoryToolOutcome): Boolean {
        if (!isLive() || !outcome.accepted || callId.isBlank() || callId.length > MAX_CALL_ID_CHARS) return false
        val bound = synchronized(stateLock) {
            val batch = generated.firstOrNull { it.outcome === outcome && it.callId == null }
                ?: return@synchronized false
            batch.callId = callId
            true
        }
        return bound && isLive()
    }

    /** Runs only within the actual successful provider opener. Inspect the
     * bounded current complete tool tail, rather than searching arbitrary
     * historical/user strings. No controller re-entry, storage or suspend here. */
    private fun publishAdmittedResults(request: ChatRequest) = synchronized(stateLock) {
        val lastUser = request.messages.indexOfLast { it.role.trim().equals("user", ignoreCase = true) }
        if (lastUser < 0) return@synchronized
        var priorCalls: List<WireToolCall> = emptyList()
        for (i in lastUser + 1 until request.messages.size) {
            val message = request.messages[i]
            when (message.role.trim().lowercase()) {
                "assistant" -> priorCalls = message.toolCalls
                "tool" -> {
                    if (message.toolName != "memory_search" ||
                        priorCalls.none { it.id == message.toolCallId && it.name == "memory_search" }) continue
                    for (batch in generated) {
                        if (batch.callId != null && batch.callId == message.toolCallId &&
                            batch.outcome.content == message.content) targets.putAll(batch.refs)
                    }
                }
                else -> priorCalls = emptyList()
            }
        }
    }

    fun resolveTarget(ref: String): MemoryToolTarget? {
        if (!isLive()) return null
        val target = synchronized(stateLock) { targets[ref] }
        return target?.takeIf {
            it.scope == MemoryScope.CONVERSATION && it.scopeId == access.lease.conversationId && isLive()
        }
    }

    suspend fun search(query: String): MemoryToolOutcome = mutex.withLock {
        if (!isLive()) return@withLock outcome("permission_revoked", accepted = false)
        val terms = validatedTerms(query) ?: return@withLock outcome("invalid_query", accepted = false)
        val allowed = synchronized(stateLock) {
            if (!automaticReserved) false
            else if (attempts >= MAX_LOOKUPS) false
            else { attempts++; true }
        }
        if (!allowed) return@withLock acceptedResult("limit_reached", emptyList(), emptyMap())
        val conversationId = access.lease.conversationId
        try {
            val initialNow = now()
            val candidates = source.candidates(conversationId, initialNow, terms).take(MAX_CANDIDATES)
            if (!isLive()) return@withLock outcome("permission_revoked", accepted = false)
            val ranked = candidates.asSequence()
                .filter { eligible(it, conversationId, initialNow) }
                .map { it to MemoryRetrieval.score(it, terms) }
                .filter { it.second > 0 }
                .sortedWith(
                    compareByDescending<Pair<MemoryItem, Int>> { it.second }
                        .thenByDescending { it.first.updatedAt }.thenBy { it.first.id }
                )
                .map { it.first }.toList()
            val items = ArrayList<JsonObject>(MAX_RESULTS)
            val pendingRefs = HashMap<String, MemoryToolTarget>()
            val wrapperCost = ContextBudget.estimateTokens(resultJson("ok", emptyList())).toLong() + 1L
            var usedWrapper = false
            for (item in ranked) {
                if (items.size >= MAX_RESULTS) break
                if (!isLive()) return@withLock outcome("permission_revoked", accepted = false)
                if (!eligible(item, conversationId, now())) continue
                val normalized = MemoryPolicy.normalizeForSearch(item.content)
                val duplicate = synchronized(stateLock) { item.id in seenIds || normalized in seenText }
                if (duplicate) continue
                // The model receives a random run-local opaque handle, never
                // stored id, revision, provenance, hash, or full repository row.
                val ref = UUID.randomUUID().toString()
                val cell = buildJsonObject {
                    put("ref", ref)
                    put("scope", item.scope.name.lowercase())
                    put("category", item.category.name.lowercase())
                    put("content", item.content)
                }
                val cost = ContextBudget.estimateTokens(cell.toString()).toLong() + 1L
                val overhead = if (usedWrapper) 0L else wrapperCost
                val fits = synchronized(stateLock) {
                    canCharge(item, cost, overhead) &&
                        resultJson("ok", items + cell).toByteArray(Charsets.UTF_8).size <= MAX_RESULT_BYTES
                }
                if (!fits || source.isTombstoned(item.content)) continue
                if (!isLive()) return@withLock outcome("permission_revoked", accepted = false)
                if (!eligible(item, conversationId, now())) continue
                synchronized(stateLock) {
                    charge(item, cost)
                    if (!usedWrapper) totalTokens += wrapperCost
                    usedWrapper = true
                    pendingRefs[ref] = MemoryToolTarget(item.id,item.version,item.scope,item.scopeId,
                        MemoryToolTarget.contentHashOf(item.content),item.sensitivity)
                    items += cell
                }
            }
            if (!isLive()) outcome("permission_revoked", accepted = false)
            else acceptedResult("ok", items, pendingRefs)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            outcome("lookup_failed", accepted = false)
        }
    }

    private fun eligible(item: MemoryItem, conversationId: String, at: Long): Boolean =
        item.id.isNotBlank() && item.version > 0 && item.sensitivity == MemorySensitivity.NORMAL &&
            ((item.scope == MemoryScope.GLOBAL && item.scopeId.isEmpty()) ||
                (item.scope == MemoryScope.CONVERSATION && item.scopeId == conversationId)) &&
            item.content.length <= MemoryPolicy.MAX_CONTENT_CHARS && validUnicode(item.content) &&
            MemoryRetrieval.isActiveAt(item, at) && MemoryRetrieval.mayExport(item, allowSensitive = false)

    private fun validatedTerms(query: String): Set<String>? {
        if (query.isBlank() || query.length > MAX_QUERY_CHARS || !validUnicode(query) ||
            query.any { it.isISOControl() } || MemoryPolicy.containsCredential(MemoryPolicy.normalizeContent(query)))
            return null
        return MemoryRetrieval.queryTerms(query).takeIf { it.isNotEmpty() && it.size <= MAX_TERMS }
    }

    private fun validUnicode(text: String): Boolean {
        var index=0
        while(index<text.length) {
            val c=text[index++]
            if(c.isHighSurrogate()) {
                if(index>=text.length || !text[index++].isLowSurrogate()) return false
            } else if(c.isLowSurrogate()) return false
        }
        return true
    }

    private fun canCharge(item: MemoryItem, cost: Long, overhead: Long): Boolean {
        val budget = limits.getValue(item.scope)
        return totalItems < totalMaxItems && usedItems.getOrDefault(item.scope,0) < budget.maxItems &&
            totalTokens + cost + overhead <= totalMaxTokens &&
            usedTokens.getOrDefault(item.scope,0L) + cost <= budget.maxTokens
    }

    private fun charge(item: MemoryItem, cost: Long) {
        totalItems++
        totalTokens += cost
        usedItems[item.scope] = usedItems.getOrDefault(item.scope,0) + 1
        usedTokens[item.scope] = usedTokens.getOrDefault(item.scope,0L) + cost
        seenIds += item.id
        seenText += MemoryPolicy.normalizeForSearch(item.content)
    }

    private fun resultJson(status:String, items:List<JsonObject>) = buildJsonObject {
        put("kind","memory_search_result")
        put("status",status)
        put("items",JsonArray(items))
    }.toString()

    private fun outcome(status:String,items:List<JsonObject> = emptyList(),accepted:Boolean = true) =
        MemoryToolOutcome(resultJson(status,items),accepted)

    /** Retain at most two lookup results and one small limit response. */
    private fun acceptedResult(
        status: String, items: List<JsonObject>, refs: Map<String, MemoryToolTarget>,
    ): MemoryToolOutcome = synchronized(stateLock) {
        if (generated.size >= MAX_LOOKUPS + 1) return@synchronized outcome("limit_reached", accepted = false)
        val out = outcome(status, items)
        generated += GeneratedResult(out, refs.toMap())
        out
    }

    companion object {
        const val MAX_LOOKUPS = 2
        const val MAX_RESULTS = 3
        const val MAX_QUERY_CHARS = 256
        const val MAX_TERMS = 32
        const val MAX_CANDIDATES = 128
        const val MAX_RESULT_BYTES = 16 * 1024
        private const val MAX_CALL_ID_CHARS = 256
    }
}
