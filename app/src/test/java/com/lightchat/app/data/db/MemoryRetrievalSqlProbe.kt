package com.lightchat.app.data.db

import com.lightchat.app.domain.MemoryPolicy
import com.lightchat.app.domain.MemoryRetrieval
import com.lightchat.app.domain.MemoryScopeRef
import com.lightchat.app.model.MemoryItem
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemoryStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/**
 * Test-only bridge: Python uses actual schema and production candidate query,
 * not a handwritten imitation. The same Kotlin ranking can check full-fixture
 * versus SQL-prefiltered candidates. No Android runtime is involved.
 */
object MemoryRetrievalSqlProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        for (line in generateSequence(::readlnOrNull)) {
            val req = Json.parseToJsonElement(line).jsonObject
            val op = req.getValue("op").jsonPrimitive.content
            if (op == "quit") return
            val result = when (op) {
                "schema" -> strings(LightChatSchema.CREATE_STATEMENTS)
                "normalize" -> strings(req.getValue("contents").jsonArray.map {
                    MemoryPolicy.normalizeForSearch(it.jsonPrimitive.content)
                })
                "terms" -> strings(MemoryRetrieval.queryTerms(req.getValue("query").jsonPrimitive.content).sorted())
                "query" -> {
                    val statement = MemoryRetrievalQuery.candidates(
                        scopes(req), req.getValue("now").jsonPrimitive.long,
                        MemoryRetrieval.queryTerms(req.getValue("query").jsonPrimitive.content),
                    )
                    if (statement == null) JsonNull else buildJsonObject {
                        put("sql", statement.sql)
                        put("args", strings(statement.args))
                    }
                }
                "select" -> strings(MemoryRetrieval.select(
                    scopes = scopes(req),
                    memories = req.getValue("rows").jsonArray.map { element ->
                        val row = element.jsonObject
                        MemoryItem(
                            id = row.getValue("id").jsonPrimitive.content,
                            scope = MemoryScope.valueOf(row.getValue("scope_type").jsonPrimitive.content),
                            scopeId = row.getValue("scope_id").jsonPrimitive.content,
                            content = row.getValue("content").jsonPrimitive.content,
                            importance = row.getValue("importance").jsonPrimitive.int,
                            updatedAt = row.getValue("updated_at").jsonPrimitive.long,
                            status = MemoryStatus.valueOf(row.getValue("status").jsonPrimitive.content),
                            validUntil = row["valid_until"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.long,
                            pinned = row.getValue("pinned").jsonPrimitive.int != 0,
                        )
                    },
                    query = req.getValue("query").jsonPrimitive.content,
                    now = req.getValue("now").jsonPrimitive.long,
                    maxItems = 60,
                    maxTokens = 12000,
                ).map { it.id })
                else -> error("Unknown retrieval probe operation")
            }
            println(result.toString())
            System.out.flush()
        }
    }

    private fun scopes(req: JsonObject): List<MemoryScopeRef> =
        req.getValue("scopes").jsonArray.map {
            val obj = it.jsonObject
            MemoryScopeRef(MemoryScope.valueOf(obj.getValue("type").jsonPrimitive.content),
                obj.getValue("id").jsonPrimitive.content)
        }

    private fun strings(values: List<String>): JsonArray = JsonArray(values.map { JsonPrimitive(it) })
}
