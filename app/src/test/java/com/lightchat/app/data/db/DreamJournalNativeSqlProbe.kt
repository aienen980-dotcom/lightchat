package com.lightchat.app.data.db

import com.lightchat.app.domain.DreamAdmissionOrigin
import com.lightchat.app.domain.DreamBranchState
import com.lightchat.app.domain.DreamJournalConsent
import com.lightchat.app.domain.DreamSourceKey
import com.lightchat.app.domain.DreamSourceRevision
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.Role
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Synthetic actual emitted read/reset SQL. No Android repository or user database is executed here. */
object DreamJournalNativeSqlProbe {
    @JvmStatic fun main(args: Array<String>) {
        val node = MessageNode("u", "c1", null, Role.USER, "  Source fact café  \n", createdAt = 20, updatedAt = 21)
        val key = DreamSourceKey(node.id, node.conversationId, requireNotNull(DreamSourceRevision.hash(node)))
        val next = MessageRecord("new", "c1", "USER", "New authorized source", "COMPLETED", 30, 30)
        val nextAppend = DreamJournalSql.append(
            DreamJournalConsent(enabled = true, generation = 8), 10, DreamAdmissionOrigin.DURABLE_COMMIT,
            8, next, true, DreamBranchState.ACTIVE,
        )
        println(buildJsonObject {
            put("version", LightChatSchema.DATABASE_VERSION)
            put("create", JsonArray(LightChatSchema.CREATE_STATEMENTS.map { JsonPrimitive(it) }))
            put("readMeta", stmt(DreamJournalNativeSql.readMeta()))
            put("ordinary", stmt(DreamJournalNativeSql.ordinarySource("c1", "u", 5, 7)))
            put("wrongOwner", stmt(DreamJournalNativeSql.ordinarySource("c2", "u", 5, 7)))
            put("staleEpoch", stmt(DreamJournalNativeSql.ordinarySource("c1", "u", 4, 7)))
            put("staleRevision", stmt(DreamJournalNativeSql.ordinarySource("c1", "u", 5, 6)))
            put("invalidId", stmt(DreamJournalNativeSql.ordinarySource(" ", "u", 5, 7)))
            put("overflowRead", stmt(DreamJournalNativeSql.ordinarySource("c1", "u", 5, Long.MAX_VALUE)))
            put("duplicate", stmt(DreamJournalNativeSql.duplicate(key)))
            put("duplicateWrongOwner", stmt(DreamJournalNativeSql.duplicate(key.copy(conversationId = "c2"))))
            put("duplicateChangedHash", stmt(DreamJournalNativeSql.duplicate(key.copy(revisionHash = "a".repeat(64)))))
            put("duplicateInvalidHash", stmt(DreamJournalNativeSql.duplicate(key.copy(revisionHash = "bad"))))
            put("reset", change(DreamJournalNativeSql.overwriteReset(5, 7)))
            put("staleReset", change(DreamJournalNativeSql.overwriteReset(4, 7)))
            put("overflowReset", change(DreamJournalNativeSql.overwriteReset(Long.MAX_VALUE, 7)))
            put("reenable", change(DreamJournalSql.globalConsent(6, 8, true, false)))
            put("grant", change(DreamJournalSql.scopeConsent(7, 9, "c1", true, false)))
            put("newAppend", nextAppend?.let { buildJsonObject {
                put("insert", stmt(it.insert))
                put("advance", stmt(it.advance))
            } } ?: JsonNull)
        }.toString())
    }

    private fun stmt(s: DreamSqlStatement?) = s?.let { buildJsonObject {
        put("sql", it.sql)
        put("args", JsonArray(it.args.map { v ->
            when (v) {
                null -> JsonNull
                is Number -> JsonPrimitive(v)
                is String -> JsonPrimitive(v)
                else -> error("unexpected synthetic bind type")
            }
        }))
    } } ?: JsonNull
    private fun change(c: DreamSqlConsentChange?) = c?.let { buildJsonObject {
        put("advance", stmt(it.advance))
        put("after", JsonArray(it.after.map(::stmt)))
    } } ?: JsonNull
}
