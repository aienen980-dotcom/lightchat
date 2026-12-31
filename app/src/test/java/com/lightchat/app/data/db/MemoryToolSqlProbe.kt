package com.lightchat.app.data.db

import com.lightchat.app.domain.MemoryPolicy
import com.lightchat.app.domain.MemoryRetrieval
import kotlinx.serialization.json.*

/** Test-only actual SQL bridge into an isolated host SQLite fixture. */
object MemoryToolSqlProbe {
    @JvmStatic fun main(args:Array<String>) {
        fun strings(list:List<String>)=JsonArray(list.map { JsonPrimitive(it) })
        fun statement(s:MemoryRetrievalQuery.Statement?):JsonElement = if(s==null) JsonNull else
            buildJsonObject { put("sql",s.sql);put("args",strings(s.args)) }
        for(line in generateSequence(::readlnOrNull)) {
            val request=Json.parseToJsonElement(line).jsonObject
            val op=request.getValue("op").jsonPrimitive.content
            if(op=="quit") return
            val result=when(op) {
                "schema" -> strings(LightChatSchema.CREATE_STATEMENTS)
                "normalize" -> strings(request.getValue("contents").jsonArray.map { MemoryPolicy.normalizeForSearch(it.jsonPrimitive.content) })
                "hash" -> strings(request.getValue("contents").jsonArray.map { MemoryPolicy.contentHash(it.jsonPrimitive.content) })
                "query" -> statement(MemoryToolRetrievalQuery.candidates(
                    request.getValue("conversation").jsonPrimitive.content,
                    request.getValue("now").jsonPrimitive.long,
                    MemoryRetrieval.queryTerms(request.getValue("query").jsonPrimitive.content),
                ))
                "tombstones" -> statement(MemoryToolRetrievalQuery.tombstones(
                    request.getValue("hashes").jsonArray.map { it.jsonPrimitive.content }.toSet(),
                ))
                else -> error("unknown operation")
            }
            println(result)
            System.out.flush()
        }
    }
}
