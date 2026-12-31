package com.lightchat.app.data.backup

import com.lightchat.app.data.db.LightChatSchema
import java.io.Closeable
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** Host integration, not an Android SQLiteDatabase test. Driver accepts only a :memory: SQLite
 * fixture. It runs while the actual production writer lease is held, with the actual app DDL. */
object RestoreAdmissionSqlProbe {
    private class Engine(path: String) : Closeable {
        private val process = ProcessBuilder("python3", "-u", path).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        private val input = process.outputStream.bufferedWriter()
        private val out = process.inputStream.bufferedReader()
        fun ask(vararg parts: String): String {
            input.write(parts.joinToString("\t")); input.newLine(); input.flush()
            return checkNotNull(out.readLine()) { "host SQLite fixture stopped" }
        }
        fun ok(vararg parts: String) = check(ask(*parts) == "OK")
        override fun close() { input.close(); out.close(); if (process.isAlive) process.destroy() }
    }

    @JvmStatic fun main(args: Array<String>) = runBlocking {
        require(args.size == 1)
        for (mode in listOf("OVERWRITE", "MERGE", "ROLLBACK", "UNCERTAIN")) {
            Engine(args[0]).use { db ->
                for (sql in LightChatSchema.CREATE_STATEMENTS) {
                    db.ok("DDL", Base64.getEncoder().encodeToString(sql.toByteArray(Charsets.UTF_8)))
                }
                db.ok("SEED")
                val gate = RestoreAdmissionGate()
                val old = RestoreChatWork(gate, this) {}
                val wait = CompletableDeferred<Unit>()
                val job = checkNotNull(old.start { launch(start = CoroutineStart.UNDISPATCHED) {
                    wait.await(); db.ok("FINAL_OLD")
                } })
                var prematureDbActions = 0
                check(runCatching { gate.restoreExclusively({}) { prematureDbActions++ } }.exceptionOrNull() is BackupBusyException)
                check(prematureDbActions == 0 && db.ask("CONTENT", "local-row") == "streaming")
                wait.complete(Unit); job.join()
                var revoked = 0
                val marker = IllegalStateException("synthetic transaction outcome")
                val result = runCatching {
                    gate.restoreExclusively({
                        // Still under the exclusive lease even after SQL commit.
                        check(old.launch { error("old VM crossed grant invalidation") } == null)
                        revoked++
                    }) { invalidate ->
                        db.ok("BEGIN")
                        check(old.launch { db.ok("FINAL_OLD") } == null)
                        if (mode != "MERGE") db.ok("CLEAR")
                        val conversation = if (mode == "MERGE") "imported" else "local"
                        db.ok("CONVERSATION", conversation)
                        for ((id, raw) in listOf(
                            (if (mode == "MERGE") "merged" else "local-row") to "STREAMING",
                            "pending-row" to "PENDING", "done-row" to "COMPLETED",
                            "cancelled-row" to "CANCELLED", "failed-row" to "FAILED",
                        )) db.ok("IMPORT", conversation, id, RestoreAdmissionGate.importedStatus(raw))
                        if (mode == "ROLLBACK") { db.ok("ROLLBACK"); throw marker }
                        db.ok("COMMIT"); invalidate()
                        if (mode == "UNCERTAIN") throw marker
                    }
                }
                check(result.exceptionOrNull() === if (mode == "ROLLBACK" || mode == "UNCERTAIN") marker else null)
                if (mode == "ROLLBACK") {
                    check(revoked == 0 && db.ask("CONTENT","local-row") == "old-final")
                    check(db.ask("CONTENT","pending-row") == "ABSENT")
                    checkNotNull(old.launch { db.ok("FINAL_OLD") }).join()
                } else {
                    check(revoked == 1)
                    check(old.launch { db.ok("FINAL_OLD") } == null)
                    val id = if (mode == "MERGE") "merged" else "local-row"
                    check(db.ask("ROW",id) == "INTERRUPTED|partial|reason|{\"outputTokens\":7}")
                    check(db.ask("STATUS","pending-row") == "INTERRUPTED")
                    check(db.ask("STATUS","done-row") == "COMPLETED")
                    check(db.ask("STATUS","cancelled-row") == "CANCELLED")
                    check(db.ask("STATUS","failed-row") == "FAILED")
                    if (mode == "MERGE") check(db.ask("CONTENT","local-row") == "old-final")
                    checkNotNull(RestoreChatWork(gate,this) {}.launch { db.ok("CHECK_FKS") }).join()
                }
                println("PASS " + mode + " (actual admission/fence and synthetic SQLite v" + LightChatSchema.DATABASE_VERSION + ")")
            }
        }
    }
}
