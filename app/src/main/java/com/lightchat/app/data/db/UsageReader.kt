package com.lightchat.app.data.db

import com.lightchat.app.domain.MemoryUsageSummary
import com.lightchat.app.domain.UsageAccumulator
import com.lightchat.app.domain.UsageStatistics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** One cursor over small usage records and one aggregate. Never fetch message bodies,
 * reasoning text, saved memory contents or a list of conversation IDs for statistics.
 */
internal class UsageReader(private val database: LightChatDatabase) {
    suspend fun load(): Pair<UsageStatistics, MemoryUsageSummary> = withContext(Dispatchers.IO) {
        val db = database.readableDatabase
        val totals = UsageAccumulator()
        db.rawQuery(
            """SELECT model_id, usage_json FROM message_nodes
               WHERE role='ASSISTANT' AND status='COMPLETED' AND usage_json IS NOT NULL""",
            null,
        ).use { rows ->
            while (rows.moveToNext()) {
                ensureActive()
                val usage = JsonCodec.decodeUsage(rows.getString(1)) ?: continue
                totals.add(rows.getString(0), usage)
            }
        }
        ensureActive()
        val memory = db.rawQuery(
            """SELECT COUNT(*),
                SUM(status='ACTIVE'), SUM(status='ARCHIVED'), SUM(status='SUPERSEDED'), SUM(status='PENDING_REVIEW'),
                SUM(scope_type='GLOBAL'), SUM(scope_type='ASSISTANT'), SUM(scope_type='CONVERSATION'),
                SUM(sensitivity='NORMAL'), SUM(sensitivity='PERSONAL'), SUM(sensitivity='SENSITIVE'),
                SUM(EXISTS(SELECT 1 FROM memory_sources s WHERE s.memory_id=m.id)),
                COUNT(last_accessed_at), MAX(last_accessed_at), SUM(MAX(version,0))
               FROM memories m""", null,
        ).use { c ->
            check(c.moveToFirst())
            MemoryUsageSummary(
                total = c.getInt(0), active = c.getInt(1), archived = c.getInt(2),
                superseded = c.getInt(3), pendingReview = c.getInt(4), global = c.getInt(5),
                assistant = c.getInt(6), conversation = c.getInt(7), normalSensitivity = c.getInt(8),
                personal = c.getInt(9), sensitive = c.getInt(10), withSources = c.getInt(11),
                retrieved = c.getInt(12), lastRetrievedAt = if (c.isNull(13)) null else c.getLong(13),
                totalVersions = c.getInt(14),
            )
        }
        totals.build() to memory
    }
}
