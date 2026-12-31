package com.lightchat.app.data.db

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteConstraintException
import com.lightchat.app.data.*
import com.lightchat.app.data.backup.RestoreAdmissionGate
import com.lightchat.app.domain.MemoryPolicy
import com.lightchat.app.model.*
import com.lightchat.app.network.DispatchPermit
import com.lightchat.app.ui.chat.ChatTarget
import com.lightchat.app.ui.chat.RunIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Independent local review ledger, never part of retrieved memories or backups.
 * Both operations acquire the application restore lease and perform all
 * row/branch/revision checks and mutations inside a SQLite writer transaction.
 * No model-facing result claims a successful receipt unless endTransaction
 * actually returned. No controller monitor is held across SQLite I/O.
 */
internal class SqliteMemoryProposalRepository(
    private val database: LightChatDatabase,
    private val privacy: MemoryPrivacyController,
    private val restoreAdmission: RestoreAdmissionGate,
) : MemoryProposalRepository {
    private val denied = MemoryProposalToolResult.Denied

    override suspend fun enqueue(
        identity: RunIdentity, session: MemoryToolSession, ownerPermit: DispatchPermit,
        source: MemoryProposalSource, request: MemoryProposalRequest, updateTarget: MemoryToolTarget?,
    ): MemoryProposalToolResult = guarded<MemoryProposalToolResult>(denied, MemoryProposalToolResult.Unconfirmed) {
        val conversationId = (identity.target as? ChatTarget.Persisted)?.id ?: return@guarded denied
        if (source.identity != identity || !session.owns(identity) ||
            ownerPermit.revoked || !ownerPermit.hasAdmittedFirst) return@guarded denied
        val stamp = session.proposalConsentStamp()?.takeIf { it.length in 1..512 } ?: return@guarded denied

        // Never trust the model's ref, nor a target handed in without the
        // session's proof of disclosure for this exact authorized run.
        val target = if (request.operation == MemoryProposalOperation.UPDATE) {
            val ref = request.targetRef ?: return@guarded denied
            val actual = session.resolveTarget(ref) ?: return@guarded denied
            if (actual != updateTarget || actual.scope != MemoryScope.CONVERSATION ||
                actual.scopeId != conversationId || actual.sensitivity != MemorySensitivity.NORMAL
            ) return@guarded denied
            actual
        } else {
            if (request.targetRef != null || updateTarget != null) return@guarded denied
            null
        }

        val db = database.writableDatabase
        val context = currentCoroutineContext()
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        var queued = false
        db.beginTransaction()
        try {
            if (now < 0 || now > Long.MAX_VALUE - MemoryProposalPolicy.TTL_MS ||
                session.proposalConsentStamp() != stamp || privacy.proposalConsentStamp(conversationId) != stamp ||
                ownerPermit.revoked ||
                scalar(db,MemoryProposalSql.pendingCount()) >= MemoryProposalPolicy.MAX_PENDING ||
                scalar(db,MemoryProposalSql.storedCount()) >= MemoryProposalPolicy.MAX_STORED
            ) return@guarded denied

            val assistant = message(db,identity.runId)?.takeIf {
                it.conversationId == conversationId && it.role == Role.ASSISTANT &&
                    it.parentId == source.messageId && it.status in setOf(MessageStatus.PENDING,MessageStatus.STREAMING)
            } ?: return@guarded denied
            val p = MemoryProposal(
                id=id, operation=request.operation, state=MemoryProposalState.PENDING_REVIEW,
                conversationId=conversationId, sourceMessageId=source.messageId,
                sourceQuote=request.sourceQuote, content=request.content, category=request.category,
                createdAt=now, expiresAt=now+MemoryProposalPolicy.TTL_MS,
                targetMemoryId=target?.id, targetVersion=target?.version,
                sourceProfileId=assistant.profileId, sourceModelId=assistant.modelId,
                minimumSensitivity=target?.sensitivity ?: MemorySensitivity.NORMAL,
            )
            val row = StoredMemoryProposal(p,identity.runId,source.revisionHash,stamp,
                MemoryProposalPolicy.dedupKey(source.messageId,request.operation,request.content,target?.id),
                target?.contentHash)
            if (eligible(db,row,now) == null ||
                scalar(db,MemoryProposalSql.duplicatePending(conversationId,p.content)) != 0L
            ) return@guarded denied
            try {
                execute(db,MemoryProposalSql.enqueue(row))
            } catch (_: SQLiteConstraintException) {
                // Exact duplicate run/source key (or otherwise invalid
                // state) is a definite no-receipt; finally rolls back.
                return@guarded denied
            }
            context.ensureActive()
            // Ordered with both privacy revocation and the exact already-
            // admitted run's stop permit (privacy -> permit, no storage IO
            // inside either monitor). False rolls back the pending insert.
            if (!session.authorizeProposal(identity,ownerPermit,stamp)) return@guarded denied
            db.setTransactionSuccessful()
            queued = true
        } finally {
            db.endTransaction()
        }
        // Receipt is derived from the actually committed random proposal key,
        // not a raw memory/user/message identifier nor model-supplied text.
        if (queued) MemoryProposalToolResult.Pending(MemoryProposalPolicy.receipt(id)) else denied
    }

    override suspend fun page(after: MemoryProposalCursor?, size: Int): MemoryProposalPage =
        guarded(MemoryProposalPage(busy=true),MemoryProposalPage(failed=true)) {
            if (after != null && (after.createdAt < 0 || !MemoryProposalSource.validId(after.id))) {
                return@guarded MemoryProposalPage(failed=true)
            }
            val max = size.coerceIn(1,50)
            val db = database.writableDatabase
            val now = System.currentTimeMillis()
            db.beginTransaction()
            try {
                val scanned = query(db,MemoryProposalSql.page(after,max+1)).use { cursor ->
                    buildList { while(cursor.moveToNext()) add(cursor.stored()) }
                }
                val items = scanned.take(max).map { row ->
                    val p = row.view
                    if (p.state != MemoryProposalState.PENDING_REVIEW) p else {
                        val allowed = eligible(db,row,now)
                        if (allowed == null) {
                            execute(db,MemoryProposalSql.terminal(p.id,MemoryProposalState.STALE,now.coerceAtLeast(0)))
                            p.copy(state=MemoryProposalState.STALE, reviewedAt=now.coerceAtLeast(0),
                                content="",sourceQuote="",targetContent=null)
                        } else p.copy(targetContent=allowed.target?.content)
                    }
                }
                val last = items.lastOrNull()
                val next = if (scanned.size>max && last!=null) MemoryProposalCursor(last.createdAt,last.id) else null
                db.setTransactionSuccessful()
                MemoryProposalPage(items,next)
            } finally {
                db.endTransaction()
            }
        }

    override suspend fun approve(id: String, sensitivity: MemorySensitivity): MemoryProposalReviewResult =
        guarded(MemoryProposalReviewResult.BUSY,MemoryProposalReviewResult.FAILED) {
            if (!MemoryProposalSource.validId(id)) return@guarded MemoryProposalReviewResult.NOT_FOUND
            val db = database.writableDatabase
            val before = read(db,id) ?: return@guarded MemoryProposalReviewResult.NOT_FOUND
            if (before.view.state != MemoryProposalState.PENDING_REVIEW) return@guarded MemoryProposalReviewResult.ALREADY_REVIEWED
            // Just like a manual memory edit, prepared live disclosures are
            // invalidated before altering retrieval-visible memory. Mutation
            // lease and restore lease are lifetimes, not held monitors.
            val mutation = privacy.beginMemoryMutation()
            val context = currentCoroutineContext()
            try {
                db.beginTransaction()
                val result = try {
                    val row = read(db,id) ?: return@guarded MemoryProposalReviewResult.NOT_FOUND
                    val p = row.view
                    if (p.state != MemoryProposalState.PENDING_REVIEW) return@guarded MemoryProposalReviewResult.ALREADY_REVIEWED
                    val now = System.currentTimeMillis()
                    val allowed = eligible(db,row,now)
                    if (allowed == null) {
                        execute(db,MemoryProposalSql.terminal(id,MemoryProposalState.STALE,now.coerceAtLeast(0)))
                        db.setTransactionSuccessful()
                        return@guarded MemoryProposalReviewResult.STALE
                    }
                    if (sensitivity.ordinal < p.minimumSensitivity.ordinal) return@guarded MemoryProposalReviewResult.DENIED
                    val plan = if (p.operation == MemoryProposalOperation.CREATE) {
                        MemoryProposalSql.create(p,UUID.randomUUID().toString(),sensitivity,now)
                    } else {
                        MemoryProposalSql.update(p,requireNotNull(allowed.target),sensitivity,now)
                    }
                    // Revocation while preparing any earlier SQL step must
                    // roll back memory, version, provenance and state together.
                    val authorized = MemoryProposalPolicy.stageAuthorizedApproval(
                        row.consentStamp, { privacy.proposalConsentStamp(p.conversationId) },
                        stage = { plan.forEach { execute(db,it) }; context.ensureActive() },
                        markSuccessful = { db.setTransactionSuccessful() },
                    )
                    if (authorized) MemoryProposalReviewResult.APPLIED else MemoryProposalReviewResult.STALE
                } finally {
                    db.endTransaction()
                }
                // When the final check detects revocation after staged writes,
                // the first transaction rolled everything back. Persist the
                // terminal stale state separately (without touching memories).
                if (result == MemoryProposalReviewResult.STALE) {
                    db.beginTransaction()
                    try {
                        val current = read(db,id)
                        if (current?.view?.state == MemoryProposalState.PENDING_REVIEW) {
                            execute(db,MemoryProposalSql.terminal(id,MemoryProposalState.STALE,System.currentTimeMillis().coerceAtLeast(0)))
                        }
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }
                result
            } finally {
                mutation.close()
            }
        }

    override suspend fun reject(id: String): MemoryProposalReviewResult =
        guarded(MemoryProposalReviewResult.BUSY,MemoryProposalReviewResult.FAILED) {
            if (!MemoryProposalSource.validId(id)) return@guarded MemoryProposalReviewResult.NOT_FOUND
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                val row = read(db,id) ?: return@guarded MemoryProposalReviewResult.NOT_FOUND
                if (row.view.state != MemoryProposalState.PENDING_REVIEW) return@guarded MemoryProposalReviewResult.ALREADY_REVIEWED
                execute(db,MemoryProposalSql.terminal(id,MemoryProposalState.REJECTED,System.currentTimeMillis().coerceAtLeast(0)))
                db.setTransactionSuccessful()
                MemoryProposalReviewResult.REJECTED
            } finally {
                db.endTransaction()
            }
        }

    private data class Eligible(val target: MemoryItem?)

    /** Re-run pure evidence, scope, version, expiry, sensitivity, credential,
     * duplicate and tombstone checks in the writer transaction on review. */
    private fun eligible(db: SQLiteDatabase, row: StoredMemoryProposal, now: Long): Eligible? {
        val p = row.view
        if (p.state != MemoryProposalState.PENDING_REVIEW || !MemoryProposalPolicy.activeAt(p.createdAt,p.expiresAt,now) ||
            row.consentStamp.isBlank() || privacy.proposalConsentStamp(p.conversationId)!=row.consentStamp
        ) return null
        val identity = RunIdentity(ChatTarget.Persisted(p.conversationId),row.runId)
        val user = message(db,p.sourceMessageId) ?: return null
        if (!MemoryProposalPolicy.validatesSource(identity,p.sourceMessageId,row.sourceHash,user,p.content,p.sourceQuote) ||
            scalar(db,MemoryProposalSql.sourceProof(user))!=1L ||
            scalar(db,MemoryProposalSql.pathProof(p.conversationId,p.sourceMessageId,row.runId))!=1L
        ) return null
        val assistant = message(db,row.runId) ?: return null
        if (assistant.role != Role.ASSISTANT || assistant.conversationId != p.conversationId ||
            assistant.parentId != p.sourceMessageId || assistant.profileId != p.sourceProfileId ||
            assistant.modelId != p.sourceModelId) return null

        val target = if (p.operation == MemoryProposalOperation.UPDATE) {
            val old = p.targetMemoryId?.let { memory(db,it) } ?: return null
            if (old.scope != MemoryScope.CONVERSATION || old.scopeId != p.conversationId ||
                old.status != MemoryStatus.ACTIVE || old.version != p.targetVersion ||
                old.version !in 1 until Int.MAX_VALUE || old.sensitivity != p.minimumSensitivity ||
                old.sensitivity != MemorySensitivity.NORMAL ||
                (old.validUntil?.let { it<=now }==true) ||
                MemoryToolTarget.contentHashOf(old.content)!=row.targetHash ||
                MemoryPolicy.containsCredential(old.content) ||
                (MemoryPolicy.normalizeForSearch(old.content)==MemoryPolicy.normalizeForSearch(p.content) &&
                    old.category == p.category)
            ) return null
            old
        } else {
            if (p.targetMemoryId!=null || p.targetVersion!=null || row.targetHash!=null ||
                p.minimumSensitivity!=MemorySensitivity.NORMAL) return null
            null
        }

        if (scalar(db,MemoryProposalSql.duplicateMemory(p.conversationId,p.content,target?.id))!=0L ||
            scalar(db,MemoryProposalSql.contentTombstone(p.content,target?.id))!=0L) return null
        return Eligible(target)
    }

    private suspend fun <T> guarded(busy: T, failed: T, block: suspend () -> T): T =
        withContext(Dispatchers.IO) {
            val owner = restoreAdmission.beginRun(restoreAdmission.currentEpoch()) ?: return@withContext busy
            try { block() } catch (ce: CancellationException) { throw ce } catch (_: Exception) { failed }
            finally { restoreAdmission.endRun(owner) }
        }

    private fun read(db: SQLiteDatabase,id:String): StoredMemoryProposal? =
        query(db,MemoryProposalSql.read(id)).use { if(it.moveToFirst()) it.stored() else null }
    private fun message(db:SQLiteDatabase,id:String):MessageNode? =
        query(db,MemoryProposalSql.sourceRow(id)).use { if (it.moveToFirst()) RecordMapping.toMessageNode(it.readMessageRecord()) else null }

    private fun memory(db:SQLiteDatabase,id:String):MemoryItem? =
        query(db,MemoryProposalSql.target(id)).use { c ->
            if (!c.moveToFirst()) return@use null
            MemoryItem(id=c.str("id"),scope=MemoryScope.valueOf(c.str("scope_type")),scopeId=c.str("scope_id"),
                category=MemoryCategory.valueOf(c.str("category")),content=c.str("content"),
                sensitivity=MemorySensitivity.valueOf(c.str("sensitivity")),version=c.int("version"),
                status=MemoryStatus.valueOf(c.str("status")),validUntil=c.nullLong("valid_until"))
        }

    private fun Cursor.stored():StoredMemoryProposal = StoredMemoryProposal(
        MemoryProposal(id=str("id"),operation=MemoryProposalOperation.valueOf(str("operation")),
            state=MemoryProposalState.valueOf(str("state")),conversationId=str("conversation_id"),
            sourceMessageId=str("source_message_id"),sourceQuote=str("source_quote"),content=str("content"),
            category=MemoryCategory.valueOf(str("category")),createdAt=long("created_at"),expiresAt=long("expires_at"),
            reviewedAt=nullLong("reviewed_at"),targetMemoryId=nullString("target_memory_id"),
            targetVersion=nullInt("target_version"),sourceProfileId=nullString("source_profile_id"),
            sourceModelId=nullString("source_model_id"),minimumSensitivity=MemorySensitivity.valueOf(str("minimum_sensitivity"))),
        runId=str("run_id"),sourceHash=str("source_hash"),consentStamp=str("consent_stamp"),
        proposalKey=str("proposal_key"),targetHash=nullString("target_hash"))

    private fun Cursor.str(c:String):String = getString(getColumnIndexOrThrow(c))
    private fun Cursor.nullString(c:String):String? = getColumnIndexOrThrow(c).let { if(isNull(it)) null else getString(it) }
    private fun Cursor.long(c:String):Long = getLong(getColumnIndexOrThrow(c))
    private fun Cursor.nullLong(c:String):Long? = getColumnIndexOrThrow(c).let { if(isNull(it)) null else getLong(it) }
    private fun Cursor.int(c:String):Int = getInt(getColumnIndexOrThrow(c))
    private fun Cursor.nullInt(c:String):Int? = getColumnIndexOrThrow(c).let { if(isNull(it)) null else getInt(it) }

    private fun query(db: SQLiteDatabase,stmt:ProposalSql): Cursor =
        db.rawQuery(stmt.sql,stmt.args.map { requireNotNull(it).toString() }.toTypedArray())

    private inline fun <T> statement(db:SQLiteDatabase,stmt:ProposalSql,run:android.database.sqlite.SQLiteStatement.()->T):T =
        db.compileStatement(stmt.sql).use { compiled ->
            stmt.args.forEachIndexed { i,value ->
                when(value) {
                    null -> compiled.bindNull(i+1)
                    is String -> compiled.bindString(i+1,value)
                    is Int -> compiled.bindLong(i+1,value.toLong())
                    is Long -> compiled.bindLong(i+1,value)
                    else -> error("Invalid local proposal parameter")
                }
            }
            compiled.run()
        }

    private fun scalar(db:SQLiteDatabase,stmt:ProposalSql):Long =
        statement(db,stmt){simpleQueryForLong()}

    private fun execute(db:SQLiteDatabase,stmt:ProposalSql) {
        val changed = statement(db,stmt){
            if (stmt.sql.trimStart().startsWith("INSERT ",ignoreCase=true)) {
                if (executeInsert()==-1L) 0 else 1
            } else executeUpdateDelete()
        }
        check(stmt.expected==null || stmt.expected==changed) { "Local proposal state changed" }
    }
}
