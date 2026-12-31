package com.lightchat.app.data.db

import com.lightchat.app.data.OrdinaryTurnOperation
import com.lightchat.app.data.OrdinaryTurnPlan
import com.lightchat.app.model.Attachment
import com.lightchat.app.model.Conversation
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.MessageStatus
import com.lightchat.app.model.Role
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Test-only emission of current actual Kotlin schema and ordinary turn SQL.
 * All IDs/content/paths are synthetic; no Android SDK runtime or user DB used.
 */
object OrdinaryTurnSqlProbe {
    private data class Scenario(val seed:List<OrdinaryTurnSqlStep>,val turn:OrdinaryTurnPlan)

    private fun conversation(id:String,leaf:String?=null)=Conversation(id,"title-$id",1,2,leaf,"profile","model")
    private fun user(c:String,id:String,parent:String?,ids:List<String> = emptyList()) =
        MessageNode(id,c,parent,Role.USER,"text-$id",createdAt=10,updatedAt=11,attachmentIds=ids)
    private fun assistant(c:String,id:String,parent:String?,pending:Boolean=false)=MessageNode(
        id,c,parent,Role.ASSISTANT,if(pending) "" else "reply-$id",
        modelId="model",profileId="profile",status=if(pending) MessageStatus.PENDING else MessageStatus.COMPLETED,
        createdAt=12,updatedAt=13)
    private fun attachment(c:String,u:String,id:String,path:String="private-$id")=
        Attachment(id,c,u,"$id.jpg","image/jpeg",10,path,14)

    private fun newTurn(withAttachments:Boolean):Scenario {
        val c=conversation("new-c")
        val rows=if(withAttachments)listOf(attachment(c.id,"new-u","att-a"),attachment(c.id,"new-u","att-b")) else emptyList()
        val u=user(c.id,"new-u",null,rows.map{it.id})
        val a=assistant(c.id,"new-a",u.id,true)
        return Scenario(emptyList(),OrdinaryTurnPlan("attempt-new",OrdinaryTurnOperation.SEND,c,true,u,a,rows,100))
    }

    private fun existing(withEmptyLeaf:Boolean=false):Scenario {
        val c=conversation("existing-c",if(withEmptyLeaf)null else "old-a")
        val seed=buildList {
            add(OrdinaryTurnSql.insertConversation(c,"seed-conversation"))
            if(!withEmptyLeaf){
                add(OrdinaryTurnSql.insertMessage(user(c.id,"old-u",null),"seed-user"))
                add(OrdinaryTurnSql.insertMessage(assistant(c.id,"old-a","old-u"),"seed-assistant"))
                add(OrdinaryTurnSql.insertMessage(assistant(c.id,"other-a","old-u"),"seed-other"))
            }
        }
        val row=attachment(c.id,"new-u","att-a")
        val u=user(c.id,"new-u",c.activeLeafId,listOf(row.id))
        return Scenario(seed,OrdinaryTurnPlan("attempt-existing",OrdinaryTurnOperation.SEND,c,false,u,
            assistant(c.id,"new-a",u.id,true),listOf(row),100))
    }

    private fun edit():Scenario {
        val c=conversation("edit-c","old-a")
        val other=conversation("other-c")
        val oldRow=attachment(c.id,"old-u","old-att","shared-private")
        val oldUser=user(c.id,"old-u",null,listOf(oldRow.id))
        val seed=listOf(OrdinaryTurnSql.insertConversation(c,"seed-conversation"),
            OrdinaryTurnSql.insertConversation(other,"seed-other"),
            OrdinaryTurnSql.insertMessage(oldUser,"seed-user"),
            OrdinaryTurnSql.insertAttachment(oldRow,"seed-attachment"),
            OrdinaryTurnSql.insertMessage(assistant(c.id,"old-a",oldUser.id),"seed-assistant"))
        val newRow=oldRow.copy(id="new-att",messageId="new-u",createdAt=100)
        val u=user(c.id,"new-u",oldUser.parentId,listOf(newRow.id))
        return Scenario(seed,OrdinaryTurnPlan("attempt-edit",OrdinaryTurnOperation.EDIT_AND_RESEND,c,
            false,u,assistant(c.id,"new-a",u.id,true),listOf(newRow),100,oldUser,listOf(oldRow)))
    }

    private fun regenerate():Scenario {
        val c=conversation("regen-c","old-a")
        val u=user(c.id,"old-u",null)
        val old=assistant(c.id,"old-a",u.id)
        val seed=listOf(OrdinaryTurnSql.insertConversation(c,"seed-conversation"),
            OrdinaryTurnSql.insertMessage(u,"seed-user"),OrdinaryTurnSql.insertMessage(old,"seed-assistant"))
        return Scenario(seed,OrdinaryTurnPlan("attempt-regen",OrdinaryTurnOperation.REGENERATE,c,
            false,null,assistant(c.id,"new-a",u.id,true),emptyList(),100,old))
    }

    @JvmStatic fun main(args:Array<String>) {
        println(buildJsonObject {
            put("schemaVersion",LightChatSchema.DATABASE_VERSION)
            put("ddl",JsonArray(LightChatSchema.CREATE_STATEMENTS.map{JsonPrimitive(it)}))
            for((name, scenario) in listOf("new" to newTurn(true),"textOnly" to newTurn(false),
                "existing" to existing(),"existingEmpty" to existing(true),"edit" to edit(),"regen" to regenerate())) {
                put(name,buildJsonObject{
                    put("seed",JsonArray(scenario.seed.map(::step)))
                    put("batches",JsonArray(OrdinaryTurnSql.batches(scenario.turn).map{batch->JsonArray(batch.map(::step))}))
                })
            }
        }.toString())
    }

    private fun step(s:OrdinaryTurnSqlStep)=buildJsonObject {
        put("label",s.label)
        put("kind",s.kind.name)
        put("sql",s.sql?.let(::JsonPrimitive) ?: JsonNull)
        put("expectedRows",s.expectedRows?.let(::JsonPrimitive) ?: JsonNull)
        put("args",JsonArray(s.args.map{v->when(v){
            null->JsonNull
            is Number->JsonPrimitive(v)
            is String->JsonPrimitive(v)
            else->error("unexpected synthetic binding")
        }}))
    }
}
