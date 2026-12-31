package com.lightchat.app.data.db

import com.lightchat.app.data.MemoryPageCursor
import com.lightchat.app.data.MemoryPageFilter
import com.lightchat.app.data.MemoryPageOrder
import com.lightchat.app.domain.MemoryPolicy
import com.lightchat.app.model.MemoryCategory
import com.lightchat.app.model.MemoryScope
import com.lightchat.app.model.MemoryStatus
import java.util.Base64

/**
 * Test-only bridge for tools/verify_memory_page_sql.py. Emits the actual
 * production query and binding values, not a second copy of the paging SQL.
 * All transport fields that may contain data are Base64 UTF-8.
 */
object MemoryPageSqlProbe {
    private fun encode(value: String): String =
        Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))
    private fun decode(value: String): String =
        Base64.getDecoder().decode(value).toString(Charsets.UTF_8)

    @JvmStatic
    fun main(args: Array<String>) {
        for (line in generateSequence(::readlnOrNull)) {
            val fields = line.split('\t')
            when (fields[0]) {
                "QUIT" -> return
                "SCHEMA" -> println(LightChatSchema.CREATE_STATEMENTS.joinToString("\t", transform = ::encode))
                "SOURCE" -> emit(MemoryPageQuery.sources(fields.drop(1).map(::decode)))
                "MEMORY" -> {
                    val zh = fields[5] == "zh"
                    val scopeLabels = mapOf(
                        MemoryScope.GLOBAL to if (zh) "全局" else "Global",
                        MemoryScope.ASSISTANT to if (zh) "助手" else "Assistant",
                        MemoryScope.CONVERSATION to if (zh) "会话" else "Conversation",
                    )
                    val spec = MemoryPageFilter.fromLabels(
                        rawQuery = decode(fields[2]),
                        scope = fields[3].takeUnless { it == "-" }?.let(MemoryScope::valueOf),
                        status = fields[4].takeUnless { it == "-" }?.let(MemoryStatus::valueOf),
                        order = MemoryPageOrder.valueOf(fields[1]),
                        scopeLabels = scopeLabels,
                        categoryLabels = MemoryCategory.entries.associateWith {
                            MemoryPolicy.categoryLabel(it, zh)
                        },
                    )
                    val after = if (fields[7] == "-") null else MemoryPageCursor(
                        fields[7] == "1", fields[8].toLong(), decode(fields[9]),
                    )
                    emit(MemoryPageQuery.memories(spec, after, fields[6].toInt()))
                }
                else -> error("unknown probe command")
            }
            System.out.flush()
        }
    }

    private fun emit(statement: MemoryPageQuery.Statement) {
        println((listOf(statement.sql) + statement.args).joinToString("\t", transform = ::encode))
    }
}
