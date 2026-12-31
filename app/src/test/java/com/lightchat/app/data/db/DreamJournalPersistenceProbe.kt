package com.lightchat.app.data.db

import com.lightchat.app.domain.DreamAdmissionOrigin
import com.lightchat.app.domain.DreamBranchState
import com.lightchat.app.domain.DreamJournalConsent
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Emits actual compiled production SQL with synthetic bind values, not a hand-written candidate SQL fixture. */
object DreamJournalPersistenceProbe {
    @JvmStatic fun main(args: Array<String>) {
        val source = MessageRecord("u", "c1", "USER", "  Source fact café  \n", "COMPLETED", 20, 21)
        val consent = DreamJournalConsent(enabled = true, generation = 5, historicalBackfillAllowed = true)
        fun append(
            row: MessageRecord = source,
            origin: DreamAdmissionOrigin = DreamAdmissionOrigin.DURABLE_COMMIT,
            current: DreamJournalConsent = consent,
            rev: Long = 7,
            observed: Long? = 5,
            allowed: Boolean = true,
            branch: DreamBranchState = DreamBranchState.ACTIVE,
        ) = DreamJournalSql.append(current, rev, origin, observed, row, allowed, branch)
        val normal = append()
        println(buildJsonObject {
            put("version", LightChatSchema.DATABASE_VERSION)
            put("create", strings(LightChatSchema.CREATE_STATEMENTS))
            put("m12", strings(LightChatSchema.MIGRATION_1_2))
            put("m23", strings(LightChatSchema.MIGRATION_2_3))
            put("m34", strings(LightChatSchema.MIGRATION_3_4))
            put("m45", strings(LightChatSchema.MIGRATION_4_5))
            put("m56", strings(migrationFiveSix()))
            put("globalEnable", change(DreamJournalSql.globalConsent(0, 0, true, false)))
            put("enableHistory", change(DreamJournalSql.globalConsent(2, 2, true, true)))
            put("scopeNew", change(DreamJournalSql.scopeConsent(1, 1, "c1", true, false)))
            put("scopeHistory", change(DreamJournalSql.scopeConsent(3, 3, "c1", true, true)))
            put("scopeHistoryDenied", change(DreamJournalSql.scopeConsent(1, 1, "c1", true, true)))
            put("scopeMissing", change(DreamJournalSql.scopeConsent(2, 2, "does-not-exist", true, false)))
            put("revokeHistory", change(DreamJournalSql.globalConsent(4, 4, true, false)))
            put("off", change(DreamJournalSql.globalConsent(5, 5, false, false)))
            put("reenable", change(DreamJournalSql.globalConsent(6, 6, true, false)))
            put("scopeRevoke", change(DreamJournalSql.scopeConsent(5, 7, "c1", false, false)))
            put("invalidEnableHistory", change(DreamJournalSql.globalConsent(5, 7, false, true)))
            put("overflowGlobal", change(DreamJournalSql.globalConsent(Long.MAX_VALUE, 7, true, false)))
            put("overflowScope", change(DreamJournalSql.scopeConsent(5, Long.MAX_VALUE, "c1", true, false)))
            put("normal", plan(normal))
            put("duplicate", plan(append(rev = 8)))
            put("edited", plan(append(source.copy(content = "New revision", updatedAt = 22), rev = 8)))
            put("historical", plan(append(origin = DreamAdmissionOrigin.HISTORICAL_BACKFILL)))
            put("unresolvedNew", plan(append(branch = DreamBranchState.UNRESOLVED)))
            put("inactive", plan(append(branch = DreamBranchState.INACTIVE)))
            put("unresolvedHistory", plan(append(origin = DreamAdmissionOrigin.HISTORICAL_BACKFILL, branch = DreamBranchState.UNRESOLVED)))
            put("historyNotAllowed", plan(append(origin = DreamAdmissionOrigin.HISTORICAL_BACKFILL, current = consent.copy(historicalBackfillAllowed = false))))
            put("assistant", plan(append(source.copy(role = "ASSISTANT"))))
            put("unknownRole", plan(append(source.copy(role = "FUTURE_ROLE"))))
            put("pending", plan(append(source.copy(status = "PENDING"))))
            put("attachment", plan(append(source.copy(attachmentIdsJson = "[\"att\"]"))))
            put("corruptAttachments", plan(append(source.copy(attachmentIdsJson = "not-json"))))
            put("credential", plan(append(source.copy(content = "api_key = sk-abcdefghijklmnopqrstuvwxyz1234567890"))))
            put("badUtf16", plan(append(source.copy(content = "bad" + '\uD800'))))
            put("blank", plan(append(source.copy(content = "  "))))
            put("offPlan", plan(append(current = consent.copy(enabled = false))))
            put("noScope", plan(append(allowed = false)))
            put("staleGeneration", plan(append(observed = 4)))
            put("restore", plan(append(origin = DreamAdmissionOrigin.RESTORE)))
            put("temporary", plan(append(origin = DreamAdmissionOrigin.TEMPORARY)))
            put("revisionOverflow", plan(append(rev = Long.MAX_VALUE)))
            put("wrongOwner", plan(append(source.copy(conversationId = "c2"))))
        }.toString())
    }

    private fun strings(xs: List<String>) = JsonArray(xs.map { JsonPrimitive(it) })
    private fun statement(s: DreamSqlStatement) = buildJsonObject {
        put("sql", s.sql)
        put("args", JsonArray(s.args.map {
            when (it) {
                null -> JsonNull
                is Number -> JsonPrimitive(it)
                is String -> JsonPrimitive(it)
                else -> error("unexpected synthetic bind type")
            }
        }))
    }
    private fun change(c: DreamSqlConsentChange?) = c?.let { buildJsonObject {
        put("advance", statement(it.advance))
        put("after", JsonArray(it.after.map(::statement)))
    } } ?: JsonNull
    private fun plan(p: DreamSqlAppend?) = p?.let { buildJsonObject {
        put("insert", statement(it.insert))
        put("advance", statement(it.advance))
    } } ?: JsonNull
}
