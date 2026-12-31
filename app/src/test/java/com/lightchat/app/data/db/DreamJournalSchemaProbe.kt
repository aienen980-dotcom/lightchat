package com.lightchat.app.data.db

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Test-only emission of actual current Kotlin DDL and all migration statements. */
object DreamJournalSchemaProbe {
    @JvmStatic fun main(args: Array<String>) {
        println(buildJsonObject {
            put("version", LightChatSchema.DATABASE_VERSION)
            put("create", strings(LightChatSchema.CREATE_STATEMENTS))
            put("m12", strings(LightChatSchema.MIGRATION_1_2))
            put("m23", strings(LightChatSchema.MIGRATION_2_3))
            put("m34", strings(LightChatSchema.MIGRATION_3_4))
            put("m45", strings(LightChatSchema.MIGRATION_4_5))
            put("m56", strings(LightChatSchema.MIGRATION_5_6))
        }.toString())
    }
    private fun strings(values: List<String>) = JsonArray(values.map { JsonPrimitive(it) })
}
