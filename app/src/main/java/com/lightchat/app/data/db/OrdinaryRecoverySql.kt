package com.lightchat.app.data.db

/** Recovery after an actual ordinary owner's terminal writer has exited.
 * Update only the exact previously owned live assistant. Keep already
 * committed content, reasoning, usage, finish fields and active branch. */
internal object OrdinaryRecoverySql {
    val UPDATE = """
        UPDATE message_nodes SET status='INTERRUPTED', updated_at=MAX(updated_at,?),
            error_info=CASE WHEN error_info IS NULL OR error_info='' THEN ? ELSE error_info END
        WHERE id=? AND conversation_id=? AND parent_id=? AND role='ASSISTANT'
            AND status IN ('PENDING','STREAMING')
    """.trimIndent()
}
