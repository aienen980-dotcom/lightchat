package com.lightchat.app.data

import com.lightchat.app.data.db.ProfileCredentialPolicy
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ApiProtocol
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.SearchMode
import com.lightchat.app.network.ChatRequest
import com.lightchat.app.network.DispatchOutcome
import com.lightchat.app.network.DispatchPermit
import com.lightchat.app.ui.chat.ChatTarget
import com.lightchat.app.ui.chat.RunIdentity
import okhttp3.HttpUrl

/** Local read preferences; one-shot grants and leases are never persisted. */
interface MemoryPrivacyStore {
    fun readGlobalEnabled(): Boolean
    fun readConversationEnabled(conversationId: String): Boolean
    fun writeGlobalEnabled(enabled: Boolean): Boolean
    fun writeConversationEnabled(conversationId: String, enabled: Boolean): Boolean
}

/** Separate durable, local-only tool consent. Older stores fail closed. */
interface MemoryToolConsentStore {
    fun readToolsEnabled(conversationId: String): Boolean
    fun writeToolsEnabled(conversationId: String, enabled: Boolean): Boolean
    fun readProposalConsentStamp(conversationId: String): String?
    fun invalidateToolConsent(): Boolean
}

/** Credential-free exact local recipient binding for a single ordinary run. */
@ConsistentCopyVisibility
data class MemoryRecipient private constructor(
    val profileId: String,
    val protocol: ApiProtocol,
    val scheme: String,
    val host: String,
    val port: Int,
    val modelId: String,
    val profileRevision: Long,
    val sensitiveEligible: Boolean,
) {
    fun originLabel(): String = HttpUrl.Builder().scheme(scheme).host(host).port(port).build().toString().removeSuffix("/")

    internal fun matchesUrl(url: HttpUrl): Boolean =
        scheme == url.scheme && host == url.host && port == url.port &&
            url.username.isEmpty() && url.password.isEmpty()

    companion object {
        fun from(profile: ApiProfile, modelId: String): MemoryRecipient? {
            if (profile.id.isBlank() || modelId.isBlank()) return null
            val binding = ProfileCredentialPolicy.binding(profile) ?: return null
            // A custom Host override may route the body to a different virtual
            // host despite the visible URL. It cannot authorize sensitive data.
            val hostOverridden = profile.customHeaders.keys.any { it.trim().equals("Host", ignoreCase = true) }
            return MemoryRecipient(
                profile.id, binding.protocol, binding.scheme, binding.host, binding.port,
                modelId, profile.updatedAt, binding.scheme == "https" && !hostOverridden,
            )
        }
    }
}

/**
 * One particular authorized read, not a global or model-controlled capability.
 * Even an issued lease becomes invalid when the user closes its read scope.
 * The stable sensitiveGranted bit is also useful for prohibiting any external
 * search for the entire authorized turn.
 */
class MemoryReadLease internal constructor(
    private val controller: MemoryPrivacyController,
    internal val conversationId: String,
    internal val runId: String,
    internal val recipient: MemoryRecipient,
    internal val globalStamp: Any,
    internal val conversationStamp: Any,
    internal val sensitiveStamp: Any,
    internal val allSensitiveStamp: Any,
    val sensitiveGranted: Boolean,
) {
    fun mayRead(): Boolean = controller.mayRead(this)
    fun maySendSensitive(): Boolean = controller.maySendSensitive(this)
    fun requestGuard(containsSensitive: Boolean): MemoryRequestGuard =
        MemoryRequestGuard(controller, this, containsSensitive)
}

/** Single-use process intent captured at actual ordinary request admission.
 * It cannot borrow a later user toggle, recipient, restored state or draft. */
internal class MemoryToolIntent internal constructor(
    internal val controller: MemoryPrivacyController,
    internal val target: ChatTarget.Persisted?,
    internal val draftToken: String?,
    internal val recipient: MemoryRecipient,
    internal val globalStamp: Any,
    internal val allToolStamp: Any,
    internal val readStamp: Any?,
    internal val toolStamp: Any?,
    internal val draftStamp: Any?,
    internal val consentStamp: String?,
) {
    internal var consumed = false // controller monitor only
}

/** Process-only grant for one exact durable ordinary run and read recipient.
 * Revocation and actual provider admission use the same controller monitor.
 */
internal class MemoryToolAccess internal constructor(
    internal val controller: MemoryPrivacyController,
    internal val lease: MemoryReadLease,
    internal val scopeStamp: Any,
    internal val allStamp: Any,
    internal val consentStamp: String,
) {
    internal var revoked = false // controller monitor only
    internal var admittedOwner: DispatchPermit? = null // bound only by actual Opened
    fun isLive(): Boolean = controller.mayUseTools(this)
    fun owns(identity: RunIdentity): Boolean = identity.target == ChatTarget.Persisted(lease.conversationId) &&
        identity.runId == lease.runId && isLive()
    fun revoke() = controller.revokeToolAccess(this)
    fun proposalConsentStamp(): String? = if (isLive()) consentStamp else null
    fun requestGuard(
        containsSensitive: Boolean, onAdmitted: ((ChatRequest) -> Unit)? = null,
    ): MemoryRequestGuard = MemoryRequestGuard(controller, lease, containsSensitive, this, onAdmitted)
    fun authorizeProposal(identity: RunIdentity, ownerPermit: DispatchPermit, expectedStamp: String): Boolean =
        controller.authorizeToolProposal(this, identity, ownerPermit, expectedStamp)
}

/**
 * The actual nonblocking model HTTP opener must run through [admit], not a
 * separate earlier check. No API credential, memory body or raw query here.
 */
class MemoryRequestGuard internal constructor(
    private val controller: MemoryPrivacyController,
    private val lease: MemoryReadLease,
    private val containsSensitive: Boolean,
    private val toolAccess: MemoryToolAccess? = null,
    private val onAdmitted: ((ChatRequest) -> Unit)? = null,
) {
    /** A schema-only request or a later tool-result request still needs its
     * actual live permission even with no automatic memory included. */
    val requiresAdmission: Boolean get() = toolAccess != null
    fun allowsRead(): Boolean = controller.mayRead(lease) &&
        (!containsSensitive || controller.maySendSensitive(lease)) &&
        (toolAccess == null || toolAccess.isLive())
    fun allowsSensitive(): Boolean = containsSensitive && controller.maySendSensitive(lease) &&
        (toolAccess == null || toolAccess.isLive())

    /** Exact same scope semantics as the existing automatic memory retrieval. */
    internal fun allowsScope(item: MemoryItem): Boolean = when (item.scope) {
        MemoryScope.GLOBAL -> item.scopeId.isEmpty()
        MemoryScope.CONVERSATION -> item.scopeId == lease.conversationId
        MemoryScope.ASSISTANT -> item.scopeId == lease.recipient.profileId
    }

    @Volatile internal var hasAdmitted: Boolean = false
        private set

    /** Called within the actual network admission critical section, only if
     * opened. Bind the real owner once and publish only facts from this request. */
    internal fun noteAdmitted(request: ChatRequest) {
        if (toolAccess != null) {
            val permit = request.dispatchPermit ?: return
            val previous = toolAccess.admittedOwner
            if (previous != null && previous !== permit) return
            toolAccess.admittedOwner = permit
        }
        hasAdmitted = true
        // Short in-memory publication callback only; never await a response,
        // persistence or another permission lock. A callback failure cannot
        // incorrectly publish an opaque reference to a model.
        runCatching { onAdmitted?.invoke(request) }
    }

    internal fun <T : Any> admit(
        profile: ApiProfile, modelId: String, conversationId: String?,
        actualUrl: HttpUrl, ownerPermit: DispatchPermit? = null, open: () -> T,
    ): T? = controller.admit(lease, containsSensitive, profile, modelId, conversationId, actualUrl,
        ownerPermit, toolAccess, open)
}

/**
 * Single AppContainer-owned controller. Reading, arming a one-shot grant,
 * revoking privacy settings, and the actual nonblocking HTTP admission are
 * ordered by one short monitor. Never await a network response under it.
 */
class MemoryPrivacyController(private val store: MemoryPrivacyStore) {
    private val lock = Any()
    private val toolStore = store as? MemoryToolConsentStore

    private class Scope(var enabled: Boolean, var toolsEnabled: Boolean) {
        var stamp = Any()
        var sensitiveStamp = Any()
        var toolStamp = Any()
    }

    private data class Armed(
        val conversationId: String,
        val draftToken: String,
        val recipient: MemoryRecipient,
    )

    private var global = runCatching { store.readGlobalEnabled() }.getOrDefault(false)
    private var globalStamp = Any()
    private var allSensitiveStamp = Any()
    private var allToolStamp = Any()
    private var toolDraftToken: String? = null
    private var toolDraftStamp = Any()
    private val scopes = HashMap<String, Scope>()
    private var armed: Armed? = null
    private var mutationCount = 0

    private fun scope(id: String): Scope = scopes.getOrPut(id) {
        Scope(
            runCatching { store.readConversationEnabled(id) }.getOrDefault(false),
            runCatching { toolStore?.readToolsEnabled(id) == true }.getOrDefault(false),
        )
    }

    fun globalEnabled(): Boolean = synchronized(lock) { global }
    fun conversationEnabled(conversationId: String): Boolean = synchronized(lock) {
        conversationId.isNotBlank() && scope(conversationId).enabled
    }

    /**
     * Closing access is effective immediately even if the device cannot save
     * the preference. The caller must report persistence failure; a failed
     * enable must never widen runtime permission.
     */
    fun setGlobalEnabled(enabled: Boolean): Boolean = synchronized(lock) {
        if (!enabled) {
            global = false
            globalStamp = Any()
            armed = null
            toolDraftToken = null
            toolDraftStamp = Any()
        }
        val saved = runCatching { store.writeGlobalEnabled(enabled) }.getOrDefault(false)
        if (enabled && saved && !global) {
            global = true
            globalStamp = Any()
        }
        saved
    }

    fun setConversationEnabled(conversationId: String, enabled: Boolean): Boolean = synchronized(lock) {
        if (conversationId.isBlank()) return@synchronized false
        val state = scope(conversationId)
        if (!enabled) {
            state.enabled = false
            state.stamp = Any()
            if (armed?.conversationId == conversationId) armed = null
        }
        val saved = runCatching { store.writeConversationEnabled(conversationId, enabled) }.getOrDefault(false)
        if (enabled && saved && !state.enabled) {
            state.enabled = true
            state.stamp = Any()
        }
        saved
    }

    /** Configured local setting, distinct from live read/search/recipient permission. */
    fun conversationToolsEnabled(conversationId: String): Boolean = synchronized(lock) {
        conversationId.isNotBlank() && scope(conversationId).toolsEnabled
    }

    fun draftToolsEnabled(draftToken: String): Boolean = synchronized(lock) {
        draftToken.isNotBlank() && toolDraftToken == draftToken
    }

    /** Explicit user toggle only. A failed OFF is still effective for this
     * process; a failed ON never grants access. No model can invoke this API. */
    fun setConversationToolsEnabled(
        conversationId: String, enabled: Boolean, searchMode: SearchMode, supportsTools: Boolean?,
    ): Boolean = synchronized(lock) {
        if (conversationId.isBlank()) return@synchronized false
        val state = scope(conversationId)
        if (!enabled) {
            state.toolsEnabled = false
            state.toolStamp = Any()
        } else if (!global || !state.enabled || mutationCount != 0 ||
            supportsTools == false || toolStore == null
        ) return@synchronized false
        val saved = runCatching { toolStore?.writeToolsEnabled(conversationId, enabled) == true }.getOrDefault(false)
        if (!enabled) return@synchronized saved
        if (!saved || runCatching { toolStore?.readProposalConsentStamp(conversationId) }.getOrNull().isNullOrBlank()) {
            state.toolsEnabled = false
            state.toolStamp = Any()
            return@synchronized false
        }
        if (!state.toolsEnabled) state.toolStamp = Any()
        state.toolsEnabled = true
        true
    }

    /** Unsaved ordinary draft choice is process-only, not a grant to any run. */
    fun setDraftToolsEnabled(
        draftToken: String, enabled: Boolean, searchMode: SearchMode, supportsTools: Boolean?,
    ): Boolean = synchronized(lock) {
        if (draftToken.isBlank()) return@synchronized false
        if (!enabled) {
            if (toolDraftToken == draftToken) clearDraftToolsLocked()
            return@synchronized toolDraftToken == null
        }
        if (!global || mutationCount != 0 || toolStore == null ||
            supportsTools == false
        ) return@synchronized false
        if (toolDraftToken != draftToken) toolDraftStamp = Any()
        toolDraftToken = draftToken
        true
    }

    private fun clearDraftToolsLocked() {
        toolDraftToken = null
        toolDraftStamp = Any()
    }

    fun clearDraftTools(draftToken: String) = synchronized(lock) {
        if (toolDraftToken == draftToken) clearDraftToolsLocked()
    }

    /** Caller: actual new conversation's accepted durable USER receipt only.
     * Consume the exact draft choice once; failed local persistence denies tools. */
    fun adoptDraftTools(draftToken: String, conversationId: String, searchMode: SearchMode): Boolean =
        synchronized(lock) {
            if (draftToken.isBlank() || toolDraftToken != draftToken || conversationId.isBlank()) return@synchronized false
            clearDraftToolsLocked()
            setConversationToolsEnabled(conversationId, true, searchMode, null)
        }

    /** Capture only at the trusted admission of a new ordinary request.
     * Saved and unsaved draft intents are deliberately different identities. */
    internal fun captureToolIntent(
        target: ChatTarget?, draftToken: String?, searchMode: SearchMode,
        supportsTools: Boolean?, recipient: MemoryRecipient?,
    ): MemoryToolIntent? = synchronized(lock) {
        captureToolIntentLocked(target, draftToken, searchMode, supportsTools, recipient)
    }

    private fun captureToolIntentLocked(
        target: ChatTarget?, draftToken: String?, searchMode: SearchMode,
        supportsTools: Boolean?, recipient: MemoryRecipient?,
    ): MemoryToolIntent? {
        if (recipient == null || !global || mutationCount != 0 || toolStore == null ||
            supportsTools == false) return null
        if (target is ChatTarget.Persisted) {
            val stamp = proposalConsentStampLocked(target.id) ?: return null
            val scope = scope(target.id)
            return MemoryToolIntent(this, target, draftToken, recipient, globalStamp, allToolStamp,
                scope.stamp, scope.toolStamp, null, stamp)
        }
        if (target != null || draftToken.isNullOrBlank() || draftToken != toolDraftToken) return null
        return MemoryToolIntent(this, null, draftToken, recipient, globalStamp, allToolStamp,
            null, null, toolDraftStamp, null)
    }

    private fun intentCurrentLocked(intent: MemoryToolIntent): Boolean {
        if (intent.controller !== this || intent.consumed || !global || mutationCount != 0 ||
            intent.globalStamp !== globalStamp || intent.allToolStamp !== allToolStamp) return false
        val target = intent.target
        if (target == null) return intent.draftToken != null && intent.draftToken == toolDraftToken &&
            intent.draftStamp === toolDraftStamp
        val state = scope(target.id)
        return state.stamp === intent.readStamp && state.toolStamp === intent.toolStamp &&
            proposalConsentStampLocked(target.id) == intent.consentStamp
    }

    /** Convert the exact original draft intent only after its real accepted
     * durable USER receipt and successful local preference write. */
    internal fun adoptDraftTools(
        intent: MemoryToolIntent?, draftToken: String, conversationId: String, searchMode: SearchMode,
    ): MemoryToolIntent? = synchronized(lock) {
        if (intent == null || intent.target != null || intent.draftToken != draftToken ||
            conversationId.isBlank() || !intentCurrentLocked(intent)) return@synchronized null
        intent.consumed = true
        if (!adoptDraftTools(draftToken, conversationId, searchMode)) return@synchronized null
        captureToolIntentLocked(ChatTarget.Persisted(conversationId), draftToken, searchMode, null, intent.recipient)
    }

    /** Persisted consent is independently checked at user proposal approval.
     * It intentionally remains readable during the approval's own mutation. */
    fun proposalConsentStamp(conversationId: String): String? = synchronized(lock) {
        proposalConsentStampLocked(conversationId)
    }

    private fun proposalConsentStampLocked(conversationId: String): String? {
        if (!global || conversationId.isBlank()) return null
        val state = scope(conversationId)
        if (!state.enabled || !state.toolsEnabled) return null
        return runCatching { toolStore?.readProposalConsentStamp(conversationId) }
            .getOrNull()?.takeIf { it.isNotBlank() }
    }

    /** Immediate local/test helper. Actual queued ordinary runs always use
     * the captured-intent overload, never take a fresh permission here. */
    internal fun beginToolAccess(
        lease: MemoryReadLease?, searchMode: SearchMode, supportsTools: Boolean?,
    ): MemoryToolAccess? = synchronized(lock) {
        if (lease == null) return@synchronized null
        val intent = captureToolIntentLocked(ChatTarget.Persisted(lease.conversationId), null,
            searchMode, supportsTools, lease.recipient)
        beginToolAccess(lease, searchMode, supportsTools, intent)
    }

    internal fun beginToolAccess(
        lease: MemoryReadLease?, searchMode: SearchMode, supportsTools: Boolean?,
        intent: MemoryToolIntent?,
    ): MemoryToolAccess? = synchronized(lock) {
        if (intent == null || intent.controller !== this) return@synchronized null
        val current = intentCurrentLocked(intent)
        intent.consumed = true // one attempt only, even if recipient/owner disagrees
        if (!current || lease == null || supportsTools == false ||
            intent.target != ChatTarget.Persisted(lease.conversationId) ||
            intent.recipient != lease.recipient || !mayReadLocked(lease)) return@synchronized null
        val stamp = proposalConsentStampLocked(lease.conversationId) ?: return@synchronized null
        if (stamp != intent.consentStamp) return@synchronized null
        MemoryToolAccess(this, lease, scope(lease.conversationId).toolStamp, allToolStamp, stamp)
    }

    private fun toolsLocked(access: MemoryToolAccess): Boolean =
        access.controller === this && !access.revoked && access.admittedOwner?.revoked != true &&
            access.allStamp === allToolStamp &&
            access.scopeStamp === scope(access.lease.conversationId).toolStamp &&
            mayReadLocked(access.lease) &&
            proposalConsentStampLocked(access.lease.conversationId) == access.consentStamp

    internal fun mayUseTools(access: MemoryToolAccess): Boolean = synchronized(lock) { toolsLocked(access) }

    internal fun revokeToolAccess(access: MemoryToolAccess) = synchronized(lock) {
        access.revoked = true
    }

    /** Last local authorization boundary before committing a pending proposal.
     * Same real previously admitted owner, same consent, privacy -> run permit
     * lock order. No storage work or provider opener under either monitor. */
    internal fun authorizeToolProposal(
        access: MemoryToolAccess, identity: RunIdentity, ownerPermit: DispatchPermit, expectedStamp: String,
    ): Boolean = synchronized(lock) {
        if (!toolsLocked(access) || access.consentStamp != expectedStamp ||
            identity.target != ChatTarget.Persisted(access.lease.conversationId) ||
            identity.runId != access.lease.runId || access.admittedOwner !== ownerPermit ||
            !ownerPermit.hasAdmittedFirst) return@synchronized false
        ownerPermit.admit { Unit } is DispatchOutcome.Opened
    }

    /** Explicit owner revocation: do not revive this run if
     * mode returns OFF; configured preference can apply to a new valid run. */
    fun revokeToolSessions(conversationId: String) = synchronized(lock) {
        if (conversationId.isNotBlank()) scope(conversationId).toolStamp = Any()
    }

    /** Restore invalidates all live grants and durable proposal consent epoch;
     * local configured switches are never imported from a portable backup. */
    fun revokeAllToolSessions() = synchronized(lock) {
        allToolStamp = Any()
        clearDraftToolsLocked()
        runCatching { toolStore?.invalidateToolConsent() }
        Unit
    }

    /** Called solely by a visible user confirmation; never a tool or a model. */
    fun armSensitive(
        target: ChatTarget, draftToken: String, recipient: MemoryRecipient, searchMode: SearchMode,
    ): Boolean = synchronized(lock) {
        val persisted = target as? ChatTarget.Persisted ?: return@synchronized false
        if (!grantAllowed(persisted.id, draftToken, recipient, searchMode)) return@synchronized false
        armed = Armed(persisted.id, draftToken, recipient)
        true
    }

    fun isArmed(
        target: ChatTarget, draftToken: String, recipient: MemoryRecipient, searchMode: SearchMode,
    ): Boolean = synchronized(lock) {
        val persisted = target as? ChatTarget.Persisted ?: return@synchronized false
        grantAllowed(persisted.id, draftToken, recipient, searchMode) &&
            armed == Armed(persisted.id, draftToken, recipient)
    }

    private fun grantAllowed(id: String, token: String, recipient: MemoryRecipient, searchMode: SearchMode): Boolean =
        id.isNotBlank() && token.isNotBlank() && global && mutationCount == 0 && scope(id).enabled &&
            recipient.sensitiveEligible && searchMode == SearchMode.OFF

    fun revokeSensitive(conversationId: String) = synchronized(lock) {
        if (conversationId.isNotBlank()) scope(conversationId).sensitiveStamp = Any()
        if (armed?.conversationId == conversationId) armed = null
    }

    fun revokeAllSensitive() = synchronized(lock) {
        allSensitiveStamp = Any()
        armed = null
    }

    /**
     * Called only AFTER the actual ordinary commit/receipt and before any read.
     * A normal send may consume exactly its own armed grant; edit/regenerate,
     * temporary targets, other conversation/model/origin/revision/draft cannot
     * receive it. A same-conversation send with changed recipient consumes the
     * attempted grant without authorizing sensitive data.
     */
    fun beginRead(
        identity: RunIdentity, recipient: MemoryRecipient?, ordinarySendDraftToken: String?, searchMode: SearchMode,
    ): MemoryReadLease? = synchronized(lock) {
        val target = identity.target as? ChatTarget.Persisted ?: return@synchronized null
        val pending = armed
        val attempted = ordinarySendDraftToken != null && pending?.conversationId == target.id
        if (attempted) armed = null
        if (recipient == null || target.id.isBlank() || identity.runId.isBlank() || !global || mutationCount != 0) return@synchronized null
        val state = scope(target.id)
        if (!state.enabled) return@synchronized null
        val granted = attempted && grantAllowed(target.id, requireNotNull(ordinarySendDraftToken), recipient, searchMode) &&
            pending == Armed(target.id, ordinarySendDraftToken, recipient)
        MemoryReadLease(
            this, target.id, identity.runId, recipient, globalStamp, state.stamp,
            state.sensitiveStamp, allSensitiveStamp, granted,
        )
    }

    /**
     * Invalidate already prepared snapshots BEFORE a local content/scope/status
     * mutation, and keep further reads/admissions excluded until it settles.
     * There is intentionally no controller lock held while SQLite runs.
     */
    internal fun beginMutation(): AutoCloseable = synchronized(lock) {
        mutationCount++
        globalStamp = Any()
        armed = null
        var closed = false
        AutoCloseable {
            synchronized(lock) {
                if (!closed) {
                    closed = true
                    mutationCount--
                    globalStamp = Any()
                }
            }
        }
    }

    private fun mayReadLocked(lease: MemoryReadLease): Boolean =
        global && mutationCount == 0 && lease.globalStamp === globalStamp &&
            scope(lease.conversationId).let { it.enabled && lease.conversationStamp === it.stamp }

    private fun sensitiveLocked(lease: MemoryReadLease): Boolean =
        mayReadLocked(lease) && lease.sensitiveGranted &&
            lease.sensitiveStamp === scope(lease.conversationId).sensitiveStamp &&
            lease.allSensitiveStamp === allSensitiveStamp

    internal fun mayRead(lease: MemoryReadLease): Boolean = synchronized(lock) { mayReadLocked(lease) }
    internal fun maySendSensitive(lease: MemoryReadLease): Boolean = synchronized(lock) { sensitiveLocked(lease) }

    internal fun <T : Any> admit(
        lease: MemoryReadLease, containsSensitive: Boolean, profile: ApiProfile, modelId: String,
        conversationId: String?, actualUrl: HttpUrl, ownerPermit: DispatchPermit?,
        toolAccess: MemoryToolAccess?, open: () -> T,
    ): T? = synchronized(lock) {
        if (!mayReadLocked(lease) || (containsSensitive && !sensitiveLocked(lease)) ||
            (toolAccess != null && (toolAccess.lease !== lease || !toolsLocked(toolAccess) ||
                ownerPermit == null || (toolAccess.admittedOwner != null && toolAccess.admittedOwner !== ownerPermit))) ||
            conversationId != lease.conversationId || MemoryRecipient.from(profile, modelId) != lease.recipient ||
            !lease.recipient.matchesUrl(actualUrl)
        ) return@synchronized null
        open()
    }
}


/** Used by actual memory-content mutations, never by access-time/pin updates. */
internal fun MemoryPrivacyController.beginMemoryMutation(): AutoCloseable = beginMutation()
