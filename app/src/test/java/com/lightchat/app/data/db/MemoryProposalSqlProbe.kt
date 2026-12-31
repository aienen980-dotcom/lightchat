package com.lightchat.app.data.db

import com.lightchat.app.data.MemoryProposal
import com.lightchat.app.data.MemoryProposalOperation
import com.lightchat.app.data.MemoryProposalPolicy
import com.lightchat.app.data.MemoryProposalState
import com.lightchat.app.domain.DreamSourceRevision
import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemorySensitivity
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.Role
import kotlinx.serialization.json.*

/** Emits the actual v7 schema, exact historical migrations, and the production
 * proposal SQL/bindings. Host driver uses only synthetic content and :memory:. */
object MemoryProposalSqlProbe {
    private fun strings(values: List<String>) = JsonArray(values.map(::JsonPrimitive))
    private fun statement(s: ProposalSql) = buildJsonObject {
        put("sql",s.sql)
        put("args",JsonArray(s.args.map {
            when(it) {
                null -> JsonNull
                is String -> JsonPrimitive(it)
                is Int -> JsonPrimitive(it)
                is Long -> JsonPrimitive(it)
                else -> error("unsupported synthetic binding")
            }
        }))
        put("expected",s.expected?.let { JsonPrimitive(it) } ?: JsonNull)
    }
    private fun batch(list: List<ProposalSql>) = JsonArray(list.map(::statement))

    @JvmStatic fun main(args: Array<String>) {
        val user=MessageNode("u","c",null,Role.USER,"favorite tea",createdAt=1,updatedAt=2)
        val create=MemoryProposal("p",MemoryProposalOperation.CREATE,MemoryProposalState.PENDING_REVIEW,
            "c","u","favorite tea","favorite tea",MemoryCategory.FACT,10,1000)
        val update=create.copy(id="pu",operation=MemoryProposalOperation.UPDATE,targetMemoryId="m",targetVersion=1)
        val old=MemoryItem("m",scope=MemoryScope.CONVERSATION,scopeId="c",content="old fact",createdAt=1,updatedAt=2)
        val hash=requireNotNull(DreamSourceRevision.hash(user))
        fun stored(p:MemoryProposal)=StoredMemoryProposal(p,"a",hash,"fixture-consent",
            MemoryProposalPolicy.dedupKey("u",p.operation,p.content,p.targetMemoryId),
            if(p.operation==MemoryProposalOperation.UPDATE) DreamSourceRevision.framedHash(listOf("fixture target")) else null)
        println(buildJsonObject {
            put("version",LightChatSchema.DATABASE_VERSION)
            put("create",strings(LightChatSchema.CREATE_STATEMENTS))
            put("m12",strings(LightChatSchema.MIGRATION_1_2))
            put("m23",strings(LightChatSchema.MIGRATION_2_3))
            put("m34",strings(LightChatSchema.MIGRATION_3_4))
            put("m45",strings(LightChatSchema.MIGRATION_4_5))
            put("m56",strings(LightChatSchema.MIGRATION_5_6))
            put("m67",strings(LightChatSchema.MIGRATION_6_7))
            put("m78",strings(LightChatSchema.MIGRATION_7_8))
            put("steps",buildJsonObject {
                put("sourceProof",statement(MemoryProposalSql.sourceProof(user)))
                put("pathProof",statement(MemoryProposalSql.pathProof("c","u","a")))
                put("enqueueCreate",statement(MemoryProposalSql.enqueue(stored(create))))
                put("enqueueUpdate",statement(MemoryProposalSql.enqueue(stored(update))))
                put("duplicateMemory",statement(MemoryProposalSql.duplicateMemory("c","favorite tea",null)))
                put("contentTombstone",statement(MemoryProposalSql.contentTombstone("favorite tea",null)))
            })
            put("batches",buildJsonObject {
                put("approveCreate",batch(MemoryProposalSql.create(create,"created",MemorySensitivity.SENSITIVE,20)))
                put("approveUpdate",batch(MemoryProposalSql.update(update,old,MemorySensitivity.NORMAL,20)))
                put("reject",batch(listOf(MemoryProposalSql.terminal("p",MemoryProposalState.REJECTED,20))))
                put("restoreReset",batch(listOf(MemoryProposalSql.reset())))
            })
        }.toString())
    }
}
