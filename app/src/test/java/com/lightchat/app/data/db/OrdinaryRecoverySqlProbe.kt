package com.lightchat.app.data.db

import java.util.Base64

/** Host SQLite probe. Baseline adapter uses its actual broad update shape:
 * SqliteConversationRepository.markStaleStreamingAsInterrupted writes
 * status/updated_at WHERE status IN(PENDING, STREAMING), no owner predicate.
 * Candidate emits the actual narrow production SQL. */
object OrdinaryRecoverySqlProbe {
    @JvmStatic fun main(args: Array<String>) {
        fun line(s: String) = println(Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8)))
        LightChatSchema.CREATE_STATEMENTS.forEach(::line)
        line("SQL_START")
        line(OrdinaryRecoverySql.UPDATE)
    }
}
