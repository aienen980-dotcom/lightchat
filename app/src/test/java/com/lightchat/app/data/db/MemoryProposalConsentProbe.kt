package com.lightchat.app.data.db

import com.lightchat.app.data.*
import com.lightchat.app.domain.DreamSourceRevision
import com.lightchat.app.model.*
import kotlinx.serialization.json.*
import java.io.Closeable

/** Actual SQLite transaction + production Kotlin approval-order fence; fake
 * consent epochs deliberately change before or after the authorization point.
 * No Android SQLiteDatabase runtime, real settings, messages or provider calls. */
object MemoryProposalConsentProbe {
    private class Engine(path: String) : Closeable {
        private val process=ProcessBuilder("python3","-u",path).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        private val input=process.outputStream.bufferedWriter()
        private val output=process.inputStream.bufferedReader()
        fun ask(s: ProposalSql, scalar: Boolean=false):JsonPrimitive {
            input.write(buildJsonObject {
                put("sql",s.sql)
                put("args",JsonArray(s.args.map {
                    when(it) {
                        null -> JsonNull
                        is String -> JsonPrimitive(it)
                        is Int -> JsonPrimitive(it)
                        is Long -> JsonPrimitive(it)
                        else -> error("fixture binding")
                    }
                }))
                put("scalar",scalar)
            }.toString())
            input.newLine();input.flush()
            return Json.parseToJsonElement(requireNotNull(output.readLine())) as JsonPrimitive
        }
        fun exec(s:ProposalSql) {
            val changed=ask(s).int
            check(s.expected==null||s.expected==changed) { "fixture checked CAS changed" }
        }
        fun sql(raw:String)=exec(ProposalSql(raw))
        fun count(table:String)=ask(ProposalSql("SELECT count(*) FROM "+table),true).int
        fun text(raw:String)=ask(ProposalSql(raw),true).content
        override fun close(){input.close(); output.close(); if(process.isAlive)process.destroy()}
    }

    @JvmStatic fun main(args:Array<String>) {
        require(args.size==1)
        for(revokeFirst in listOf(true,false)) Engine(args[0]).use { db ->
            LightChatSchema.CREATE_STATEMENTS.forEach { db.sql(it) }
            db.sql("INSERT INTO conversations(id,title,created_at,updated_at,active_leaf_id) VALUES ('c','fixture',1,2,'a')")
            db.sql("INSERT INTO message_nodes(id,conversation_id,role,content,status,created_at,updated_at) VALUES ('u','c','USER','favorite tea','COMPLETED',1,2)")
            db.sql("INSERT INTO message_nodes(id,conversation_id,parent_id,role,content,status,created_at,updated_at) VALUES ('a','c','u','ASSISTANT','','COMPLETED',2,3)")
            val p=MemoryProposal("p",MemoryProposalOperation.CREATE,MemoryProposalState.PENDING_REVIEW,
                "c","u","favorite tea","favorite tea",MemoryCategory.FACT,10,1000)
            val source=MessageNode("u","c",null,Role.USER,"favorite tea",createdAt=1,updatedAt=2)
            val stamp="local-epoch-one"
            val row=StoredMemoryProposal(p,"a",requireNotNull(DreamSourceRevision.hash(source)),stamp,
                MemoryProposalPolicy.dedupKey("u",p.operation,p.content,null))
            db.exec(MemoryProposalSql.enqueue(row))
            var current: String? = stamp
            var marked=false
            db.sql("BEGIN IMMEDIATE")
            val authorized=MemoryProposalPolicy.stageAuthorizedApproval(
                stamp,{current},
                stage={
                    MemoryProposalSql.create(p,"m",MemorySensitivity.SENSITIVE,20).forEach(db::exec)
                    if(revokeFirst)current=null
                },
                markSuccessful={marked=true},
            )
            check(authorized==marked && authorized!=revokeFirst)
            if(revokeFirst) {
                db.sql("ROLLBACK")
                db.sql("BEGIN IMMEDIATE")
                db.exec(MemoryProposalSql.terminal("p",MemoryProposalState.STALE,21))
                db.sql("COMMIT")
                check(db.count("memories")==0 && db.count("memory_versions")==0 && db.count("memory_sources")==0)
                check(db.text("SELECT state FROM memory_proposals WHERE id='p'")=="STALE")
                check(db.text("SELECT source_quote FROM memory_proposals WHERE id='p'")=="")
                current="different-reenabled-epoch"
                check(!MemoryProposalPolicy.sameConsent(stamp,current))
                println("PASS revoke-first: actual rollback, terminal stale, re-enable cannot revive")
            } else {
                // Explicit user's final authorization already won; a later
                // change does not undo that authorized transaction.
                current=null
                db.sql("COMMIT")
                check(db.count("memories")==1 && db.count("memory_versions")==1 && db.count("memory_sources")==1)
                check(db.text("SELECT state FROM memory_proposals WHERE id='p'")=="APPROVED")
                check(!MemoryProposalPolicy.sameConsent(stamp,current))
                println("PASS approval-first: exact approved atomics; later OFF cannot authorize old pending")
            }
        }
    }
}
