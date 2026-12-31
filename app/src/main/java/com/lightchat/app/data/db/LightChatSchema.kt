package com.lightchat.app.data.db

/**
 * SQLite schema v8 for LightChat. Pure constants and DDL so schema facts can
 * be checked in host JVM tests without opening a database.
 *
 * Conventions (contract v0.1):
 * - ids are TEXT, timestamps are INTEGER epoch millis, booleans are 0/1.
 * - message trees use `parent_id` and `conversations.active_leaf_id`; the leaf
 *   deliberately has no foreign key so branch switching/regeneration never hits
 *   constraint errors.
 * - deleting a profile cascades to its models; deleting a conversation cascades
 *   to its message nodes; attachment rows reference both their conversation
 *   and message node and cascade the same way. Conversations keep their (now
 *   dangling) profile/model columns so history survives profile deletion.
 * - schema v2 adds the `attachments` table and `message_nodes.attachment_ids`
 *   (JSON array text, default `[]`); v1 databases are upgraded in place by
 *   [MIGRATION_1_2] without dropping or rewriting existing rows.
 * - schema v3 adds the long-term memory tables (`memories`, `memory_versions`,
 *   `memory_sources`, `memory_tombstones`); v2 databases gain them through
 *   [MIGRATION_2_3] without touching existing rows.
 * - schema v4 adds `memories.pinned` (0/1, default 0); v3 databases gain the
 *   column through [MIGRATION_3_4] without touching existing rows.
 * - schema v5 adds an inert, default-off dream journal and a unique message
 *   owner index through [MIGRATION_4_5]. Existing records and migrations are
 *   unchanged. No automatic source enqueue trigger or worker is installed.
 * - schema v6 adds explicit per-conversation dream consent through [MIGRATION_5_6].
 *   No scope is granted by default; all earlier statements are unchanged.
 * - v7 stores memory proposals. v8 adds local deletion scope, a durable
 *   attachment cleanup queue and browsing indexes without rewriting v7 rows.
 */
object LightChatSchema {
    const val DATABASE_NAME = "lightchat.db"
    const val DATABASE_VERSION = 8

    object ApiProfiles {
        const val TABLE = "api_profiles"
        const val ID = "id"
        const val NAME = "name"
        const val PROTOCOL = "protocol"
        const val BASE_URL = "base_url"
        const val API_KEY_CIPHERTEXT = "api_key_ciphertext"
        const val ALLOW_INSECURE_HTTP = "allow_insecure_http"
        const val CUSTOM_HEADERS = "custom_headers"
        const val DEFAULT_MODEL_ID = "default_model_id"
        const val TIMEOUT_SECONDS = "timeout_seconds"
        const val CREATED_AT = "created_at"
        const val UPDATED_AT = "updated_at"

        val ALL_COLUMNS = listOf(
            ID, NAME, PROTOCOL, BASE_URL, API_KEY_CIPHERTEXT, ALLOW_INSECURE_HTTP,
            CUSTOM_HEADERS, DEFAULT_MODEL_ID, TIMEOUT_SECONDS, CREATED_AT, UPDATED_AT,
        )
    }

    object Models {
        const val TABLE = "models"
        const val PROFILE_ID = "profile_id"
        const val MODEL_ID = "model_id"
        const val DISPLAY_NAME = "display_name"
        const val CONTEXT_WINDOW = "context_window"
        const val MAX_OUTPUT_TOKENS = "max_output_tokens"
        const val CAPABILITIES_JSON = "capabilities_json"
        const val SOURCE = "source"
        const val UPDATED_AT = "updated_at"

        val ALL_COLUMNS = listOf(
            PROFILE_ID, MODEL_ID, DISPLAY_NAME, CONTEXT_WINDOW, MAX_OUTPUT_TOKENS,
            CAPABILITIES_JSON, SOURCE, UPDATED_AT,
        )
    }

    object Conversations {
        const val TABLE = "conversations"
        const val ID = "id"
        const val TITLE = "title"
        const val CREATED_AT = "created_at"
        const val UPDATED_AT = "updated_at"
        const val ACTIVE_LEAF_ID = "active_leaf_id"
        const val PROFILE_ID = "profile_id"
        const val MODEL_ID = "model_id"

        val ALL_COLUMNS = listOf(
            ID, TITLE, CREATED_AT, UPDATED_AT, ACTIVE_LEAF_ID, PROFILE_ID, MODEL_ID,
        )
    }

    object MessageNodes {
        const val TABLE = "message_nodes"
        const val ID = "id"
        const val CONVERSATION_ID = "conversation_id"
        const val PARENT_ID = "parent_id"
        const val ROLE = "role"
        const val CONTENT = "content"
        const val REASONING_CONTENT = "reasoning_content"
        const val MODEL_ID = "model_id"
        const val PROFILE_ID = "profile_id"
        const val STATUS = "status"
        const val CREATED_AT = "created_at"
        const val UPDATED_AT = "updated_at"
        const val USAGE_JSON = "usage_json"
        const val FINISH_REASON = "finish_reason"
        const val ERROR_INFO = "error_info"
        const val ATTACHMENT_IDS = "attachment_ids"

        val ALL_COLUMNS = listOf(
            ID, CONVERSATION_ID, PARENT_ID, ROLE, CONTENT, REASONING_CONTENT, MODEL_ID,
            PROFILE_ID, STATUS, CREATED_AT, UPDATED_AT, USAGE_JSON, FINISH_REASON, ERROR_INFO,
            ATTACHMENT_IDS,
        )
    }

    object Attachments {
        const val TABLE = "attachments"
        const val ID = "id"
        const val CONVERSATION_ID = "conversation_id"
        const val MESSAGE_ID = "message_id"
        const val DISPLAY_NAME = "display_name"
        const val MIME_TYPE = "mime_type"
        const val SIZE_BYTES = "size_bytes"
        const val LOCAL_PATH = "local_path"
        const val CREATED_AT = "created_at"

        val ALL_COLUMNS = listOf(
            ID, CONVERSATION_ID, MESSAGE_ID, DISPLAY_NAME, MIME_TYPE, SIZE_BYTES,
            LOCAL_PATH, CREATED_AT,
        )
    }

    /**
     * A long-term memory record. `scope_type`/`category`/`sensitivity`/`status`
     * hold enum names; `source_conversation_ids` and `source_message_ids` live
     * in `memory_sources`, while immutable snapshots live in `memory_versions`.
     * Tombstones are kept even after the memory row is physically removed.
     */
    object Memories {
        const val TABLE = "memories"
        const val ID = "id"
        const val SCOPE_TYPE = "scope_type"
        const val SCOPE_ID = "scope_id"
        const val CATEGORY = "category"
        const val CONTENT = "content"
        const val NORMALIZED_CONTENT = "normalized_content"
        const val CONFIDENCE = "confidence"
        const val IMPORTANCE = "importance"
        const val SENSITIVITY = "sensitivity"
        const val CREATED_AT = "created_at"
        const val UPDATED_AT = "updated_at"
        const val LAST_ACCESSED_AT = "last_accessed_at"
        const val VALID_UNTIL = "valid_until"
        const val VERSION = "version"
        const val STATUS = "status"
        const val EMBEDDING_REFERENCE = "embedding_reference"
        const val PINNED = "pinned"

        val ALL_COLUMNS = listOf(
            ID, SCOPE_TYPE, SCOPE_ID, CATEGORY, CONTENT, NORMALIZED_CONTENT,
            CONFIDENCE, IMPORTANCE, SENSITIVITY, CREATED_AT, UPDATED_AT,
            LAST_ACCESSED_AT, VALID_UNTIL, VERSION, STATUS, EMBEDDING_REFERENCE,
            PINNED,
        )
    }

    object MemoryVersions {
        const val TABLE = "memory_versions"
        const val MEMORY_ID = "memory_id"
        const val VERSION = "version"
        const val CONTENT = "content"
        const val CATEGORY = "category"
        const val STATUS = "status"
        const val CHANGED_AT = "changed_at"
        const val REASON = "reason"

        val ALL_COLUMNS = listOf(
            MEMORY_ID, VERSION, CONTENT, CATEGORY, STATUS, CHANGED_AT, REASON,
        )
    }

    object MemorySources {
        const val TABLE = "memory_sources"
        const val MEMORY_ID = "memory_id"
        const val CONVERSATION_ID = "conversation_id"
        const val MESSAGE_ID = "message_id"

        val ALL_COLUMNS = listOf(MEMORY_ID, CONVERSATION_ID, MESSAGE_ID)
    }

    object MemoryTombstones {
        const val TABLE = "memory_tombstones"
        const val MEMORY_ID = "memory_id"
        const val CONTENT_HASH = "content_hash"
        const val DELETED_AT = "deleted_at"

        val ALL_COLUMNS = listOf(MEMORY_ID, CONTENT_HASH, DELETED_AT)
    }

    /** Operational metadata only, not a model configuration or a running job. */
    object DreamJournalMeta {
        const val TABLE = "dream_journal_meta"
        const val SINGLETON_ID = "singleton_id"
        const val ENABLED = "enabled"
        const val GENERATION = "generation"
        const val HISTORICAL_BACKFILL_ALLOWED = "historical_backfill_allowed"
        const val REVISION = "revision"
        const val CURSOR = "cursor"
        const val ACTIVE_BATCH_JSON = "active_batch_json"
        val ALL_COLUMNS = listOf(
            SINGLETON_ID, ENABLED, GENERATION, HISTORICAL_BACKFILL_ALLOWED,
            REVISION, CURSOR, ACTIVE_BATCH_JSON,
        )
    }

    /** Monotonic opaque provenance; raw source text remains in message_nodes. */
    object DreamSourceEvents {
        const val TABLE = "dream_source_events"
        const val SEQUENCE = "sequence"
        const val MESSAGE_ID = "message_id"
        const val CONVERSATION_ID = "conversation_id"
        const val REVISION_HASH = "revision_hash"
        const val GENERATION = "generation"
        const val ORIGIN = "origin"
        val ALL_COLUMNS = listOf(SEQUENCE, MESSAGE_ID, CONVERSATION_ID, REVISION_HASH, GENERATION, ORIGIN)
    }

    /** Terminal fingerprint remains when the original source is deleted. */
    object DreamTerminalBatches {
        const val TABLE = "dream_terminal_batches"
        const val FINGERPRINT = "fingerprint"
        const val GENERATION = "generation"
        const val LAST_SEQUENCE = "last_sequence"
        const val OUTCOME = "outcome"
        val ALL_COLUMNS = listOf(FINGERPRINT, GENERATION, LAST_SEQUENCE, OUTCOME)
    }

    /** An absent row denies both new source admission and historical backfill. */
    object DreamScopeConsent {
        const val TABLE = "dream_scope_consent"
        const val CONVERSATION_ID = "conversation_id"
        const val ALLOW_NEW = "allow_new"
        const val ALLOW_HISTORY = "allow_history"
        const val UPDATED_GENERATION = "updated_generation"
        val ALL_COLUMNS = listOf(CONVERSATION_ID, ALLOW_NEW, ALLOW_HISTORY, UPDATED_GENERATION)
    }

    const val INDEX_MESSAGE_NODES_OWNER = "idx_message_nodes_owner"
    const val INDEX_DREAM_SOURCE_CONVERSATION_SEQ = "idx_dream_source_conversation_seq"
    const val INDEX_CONVERSATIONS_UPDATED_AT = "idx_conversations_updated_at"
    const val INDEX_MODELS_PROFILE_SOURCE = "idx_models_profile_source"
    const val INDEX_MESSAGE_NODES_CONVERSATION_ID = "idx_message_nodes_conversation_id"
    const val INDEX_MESSAGE_NODES_PARENT_ID = "idx_message_nodes_parent_id"
    const val INDEX_MESSAGE_NODES_CONVERSATION_CREATED = "idx_message_nodes_conversation_created"
    const val INDEX_ATTACHMENTS_CONVERSATION_ID = "idx_attachments_conversation_id"
    const val INDEX_ATTACHMENTS_MESSAGE_ID = "idx_attachments_message_id"
    const val INDEX_MEMORIES_SCOPE_STATUS = "idx_memories_scope_status"
    const val INDEX_MEMORIES_UPDATED_AT = "idx_memories_updated_at"
    const val INDEX_MEMORY_SOURCES_CONVERSATION_ID = "idx_memory_sources_conversation_id"

    private val CREATE_ATTACHMENTS_TABLE = """
        CREATE TABLE IF NOT EXISTS attachments (
            id TEXT PRIMARY KEY NOT NULL,
            conversation_id TEXT NOT NULL,
            message_id TEXT NOT NULL,
            display_name TEXT NOT NULL,
            mime_type TEXT NOT NULL,
            size_bytes INTEGER NOT NULL,
            local_path TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            FOREIGN KEY (conversation_id) REFERENCES conversations (id) ON DELETE CASCADE,
            FOREIGN KEY (message_id) REFERENCES message_nodes (id) ON DELETE CASCADE
        )
    """.trimIndent()

    private val ATTACHMENT_INDEX_STATEMENTS = listOf(
        "CREATE INDEX IF NOT EXISTS $INDEX_ATTACHMENTS_CONVERSATION_ID " +
            "ON ${Attachments.TABLE} (${Attachments.CONVERSATION_ID})",
        "CREATE INDEX IF NOT EXISTS $INDEX_ATTACHMENTS_MESSAGE_ID " +
            "ON ${Attachments.TABLE} (${Attachments.MESSAGE_ID})",
    )

    private val CREATE_MEMORIES_TABLE = """
        CREATE TABLE IF NOT EXISTS memories (
            id TEXT PRIMARY KEY NOT NULL,
            scope_type TEXT NOT NULL,
            scope_id TEXT NOT NULL DEFAULT '',
            category TEXT NOT NULL,
            content TEXT NOT NULL,
            normalized_content TEXT NOT NULL,
            confidence REAL NOT NULL DEFAULT 0.8,
            importance INTEGER NOT NULL DEFAULT 3,
            sensitivity TEXT NOT NULL DEFAULT 'NORMAL',
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            last_accessed_at INTEGER,
            valid_until INTEGER,
            version INTEGER NOT NULL DEFAULT 1,
            status TEXT NOT NULL DEFAULT 'ACTIVE',
            embedding_reference TEXT,
            pinned INTEGER NOT NULL DEFAULT 0
        )
    """.trimIndent()

    /** Exact v3 memories table used by [MIGRATION_2_3]; v4 adds `pinned` separately. */
    private val CREATE_MEMORIES_TABLE_V3 = """
        CREATE TABLE IF NOT EXISTS memories (
            id TEXT PRIMARY KEY NOT NULL,
            scope_type TEXT NOT NULL,
            scope_id TEXT NOT NULL DEFAULT '',
            category TEXT NOT NULL,
            content TEXT NOT NULL,
            normalized_content TEXT NOT NULL,
            confidence REAL NOT NULL DEFAULT 0.8,
            importance INTEGER NOT NULL DEFAULT 3,
            sensitivity TEXT NOT NULL DEFAULT 'NORMAL',
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            last_accessed_at INTEGER,
            valid_until INTEGER,
            version INTEGER NOT NULL DEFAULT 1,
            status TEXT NOT NULL DEFAULT 'ACTIVE',
            embedding_reference TEXT
        )
    """.trimIndent()

    private val CREATE_MEMORY_VERSIONS_TABLE = """
        CREATE TABLE IF NOT EXISTS memory_versions (
            memory_id TEXT NOT NULL,
            version INTEGER NOT NULL,
            content TEXT NOT NULL,
            category TEXT NOT NULL,
            status TEXT NOT NULL,
            changed_at INTEGER NOT NULL,
            reason TEXT,
            PRIMARY KEY (memory_id, version),
            FOREIGN KEY (memory_id) REFERENCES memories (id) ON DELETE CASCADE
        )
    """.trimIndent()

    private val CREATE_MEMORY_SOURCES_TABLE = """
        CREATE TABLE IF NOT EXISTS memory_sources (
            memory_id TEXT NOT NULL,
            conversation_id TEXT NOT NULL,
            message_id TEXT NOT NULL DEFAULT '',
            PRIMARY KEY (memory_id, conversation_id, message_id),
            FOREIGN KEY (memory_id) REFERENCES memories (id) ON DELETE CASCADE
        )
    """.trimIndent()

    private val CREATE_MEMORY_TOMBSTONES_TABLE = """
        CREATE TABLE IF NOT EXISTS memory_tombstones (
            memory_id TEXT PRIMARY KEY NOT NULL,
            content_hash TEXT NOT NULL,
            deleted_at INTEGER NOT NULL
        )
    """.trimIndent()

    private val MEMORY_INDEX_STATEMENTS = listOf(
        "CREATE INDEX IF NOT EXISTS $INDEX_MEMORIES_SCOPE_STATUS " +
            "ON ${Memories.TABLE} (${Memories.SCOPE_TYPE}, ${Memories.SCOPE_ID}, ${Memories.STATUS})",
        "CREATE INDEX IF NOT EXISTS $INDEX_MEMORIES_UPDATED_AT " +
            "ON ${Memories.TABLE} (${Memories.UPDATED_AT} DESC)",
        "CREATE INDEX IF NOT EXISTS $INDEX_MEMORY_SOURCES_CONVERSATION_ID " +
            "ON ${MemorySources.TABLE} (${MemorySources.CONVERSATION_ID})",
    )

    private val CREATE_DREAM_JOURNAL_META_TABLE = """
        CREATE TABLE IF NOT EXISTS dream_journal_meta (
            singleton_id INTEGER PRIMARY KEY NOT NULL CHECK (singleton_id = 1),
            enabled INTEGER NOT NULL DEFAULT 0 CHECK (typeof(enabled) = 'integer' AND enabled IN (0, 1)),
            generation INTEGER NOT NULL DEFAULT 0 CHECK (typeof(generation) = 'integer' AND generation >= 0),
            historical_backfill_allowed INTEGER NOT NULL DEFAULT 0
                CHECK (typeof(historical_backfill_allowed) = 'integer' AND historical_backfill_allowed IN (0, 1)),
            revision INTEGER NOT NULL DEFAULT 0 CHECK (typeof(revision) = 'integer' AND revision >= 0),
            cursor INTEGER NOT NULL DEFAULT 0 CHECK (typeof(cursor) = 'integer' AND cursor >= 0),
            active_batch_json TEXT
                CHECK (active_batch_json IS NULL OR
                    (typeof(active_batch_json) = 'text' AND length(active_batch_json) BETWEEN 2 AND 65536)),
            CHECK (historical_backfill_allowed = 0 OR enabled = 1)
        )
    """.trimIndent()

    private val CREATE_DREAM_SOURCE_EVENTS_TABLE = """
        CREATE TABLE IF NOT EXISTS dream_source_events (
            sequence INTEGER PRIMARY KEY AUTOINCREMENT CHECK (sequence > 0),
            message_id TEXT NOT NULL CHECK (length(message_id) BETWEEN 1 AND 128),
            conversation_id TEXT NOT NULL CHECK (length(conversation_id) BETWEEN 1 AND 128),
            revision_hash TEXT NOT NULL CHECK (
                length(revision_hash) = 64 AND revision_hash NOT GLOB '*[^0-9a-f]*'
            ),
            generation INTEGER NOT NULL CHECK (typeof(generation) = 'integer' AND generation >= 0),
            origin TEXT NOT NULL CHECK (origin IN ('DURABLE_COMMIT', 'HISTORICAL_BACKFILL')),
            UNIQUE (message_id, revision_hash),
            FOREIGN KEY (message_id, conversation_id) REFERENCES message_nodes (id, conversation_id) ON DELETE CASCADE
        )
    """.trimIndent()

    private val CREATE_DREAM_TERMINAL_BATCHES_TABLE = """
        CREATE TABLE IF NOT EXISTS dream_terminal_batches (
            fingerprint TEXT PRIMARY KEY NOT NULL CHECK (
                length(fingerprint) = 64 AND fingerprint NOT GLOB '*[^0-9a-f]*'
            ),
            generation INTEGER NOT NULL CHECK (typeof(generation) = 'integer' AND generation >= 0),
            last_sequence INTEGER NOT NULL CHECK (typeof(last_sequence) = 'integer' AND last_sequence > 0),
            outcome TEXT NOT NULL CHECK (outcome IN ('COMMITTED', 'DISCARDED'))
        )
    """.trimIndent()

    /**
     * Add only the dormant dream journal tables/indices and a default-OFF
     * singleton. Existing message IDs are already unique, so the composite
     * parent unique index is additive and permits real owner-aware FK checks.
     * No triggers: real source admission must be explicit in a later durable
     * user-write transaction, never in generic SQL inserts/backup restore.
     */
    val MIGRATION_4_5: List<String> = listOf(
        "CREATE UNIQUE INDEX IF NOT EXISTS $INDEX_MESSAGE_NODES_OWNER " +
            "ON ${MessageNodes.TABLE} (${MessageNodes.ID}, ${MessageNodes.CONVERSATION_ID})",
        CREATE_DREAM_JOURNAL_META_TABLE,
        "INSERT OR IGNORE INTO ${DreamJournalMeta.TABLE} (${DreamJournalMeta.SINGLETON_ID}) VALUES (1)",
        CREATE_DREAM_SOURCE_EVENTS_TABLE,
        "CREATE INDEX IF NOT EXISTS $INDEX_DREAM_SOURCE_CONVERSATION_SEQ " +
            "ON ${DreamSourceEvents.TABLE} (${DreamSourceEvents.CONVERSATION_ID}, ${DreamSourceEvents.SEQUENCE})",
        CREATE_DREAM_TERMINAL_BATCHES_TABLE,
    )

    /**
     * Local explicit consent only. Never populate grants from existing history
     * or portable backups. The global singleton remains default OFF.
     */
    val MIGRATION_5_6: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS dream_scope_consent (
            conversation_id TEXT PRIMARY KEY NOT NULL CHECK (length(conversation_id) BETWEEN 1 AND 128),
            allow_new INTEGER NOT NULL DEFAULT 0 CHECK (typeof(allow_new) = 'integer' AND allow_new IN (0, 1)),
            allow_history INTEGER NOT NULL DEFAULT 0 CHECK (typeof(allow_history) = 'integer' AND allow_history IN (0, 1)),
            updated_generation INTEGER NOT NULL CHECK (typeof(updated_generation) = 'integer' AND updated_generation >= 0),
            FOREIGN KEY (conversation_id) REFERENCES conversations (id) ON DELETE CASCADE
        )
        """.trimIndent(),
    )

    /**
     * V7 is local, portable-backup-excluded pending user review only. It
     * does not introduce an automatic memory writer, source event or worker.
     * Terminal items keep state/metadata but no duplicate quoted user text.
     */
    val MIGRATION_6_7: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS memory_proposals (
            id TEXT PRIMARY KEY NOT NULL CHECK (length(id) BETWEEN 1 AND 128),
            conversation_id TEXT NOT NULL CHECK (length(conversation_id) BETWEEN 1 AND 128),
            run_id TEXT NOT NULL CHECK (length(run_id) BETWEEN 1 AND 128),
            source_message_id TEXT NOT NULL CHECK (length(source_message_id) BETWEEN 1 AND 128),
            source_hash TEXT NOT NULL CHECK (length(source_hash) = 64 AND source_hash NOT GLOB '*[^0-9a-f]*'),
            consent_stamp TEXT NOT NULL CHECK (length(consent_stamp) <= 512),
            operation TEXT NOT NULL CHECK (operation IN ('CREATE', 'UPDATE')),
            category TEXT NOT NULL CHECK (category IN ('FACT','PREFERENCE','PROJECT','EVENT','INSTRUCTION','OTHER')),
            content TEXT NOT NULL CHECK (length(content) <= 800),
            source_quote TEXT NOT NULL CHECK (length(source_quote) <= 800),
            normalized_content TEXT NOT NULL,
            proposal_key TEXT NOT NULL CHECK (length(proposal_key) = 64 AND proposal_key NOT GLOB '*[^0-9a-f]*'),
            target_memory_id TEXT,
            target_version INTEGER,
            target_hash TEXT,
            minimum_sensitivity TEXT NOT NULL CHECK (minimum_sensitivity IN ('NORMAL','PERSONAL','SENSITIVE')),
            source_profile_id TEXT,
            source_model_id TEXT,
            state TEXT NOT NULL CHECK (state IN ('PENDING_REVIEW','APPROVED','REJECTED','STALE')),
            created_at INTEGER NOT NULL CHECK (typeof(created_at)='integer' AND created_at >= 0),
            expires_at INTEGER NOT NULL CHECK (typeof(expires_at)='integer' AND expires_at > created_at),
            reviewed_at INTEGER,
            UNIQUE(conversation_id, run_id),
            UNIQUE(conversation_id, proposal_key),
            FOREIGN KEY (conversation_id) REFERENCES conversations(id) ON DELETE CASCADE,
            CHECK ((operation='CREATE' AND target_memory_id IS NULL AND target_version IS NULL AND target_hash IS NULL)
                OR (operation='UPDATE' AND target_memory_id IS NOT NULL AND length(target_memory_id) BETWEEN 1 AND 128
                    AND typeof(target_version)='integer' AND target_version BETWEEN 1 AND 2147483646
                    AND target_hash IS NOT NULL AND length(target_hash)=64 AND target_hash NOT GLOB '*[^0-9a-f]*')),
            CHECK ((state='PENDING_REVIEW' AND reviewed_at IS NULL AND length(content)>0
                        AND length(source_quote)>0 AND length(normalized_content)>0 AND length(consent_stamp)>0)
                OR (state!='PENDING_REVIEW' AND typeof(reviewed_at)='integer'
                        AND content='' AND source_quote='' AND normalized_content='' AND consent_stamp=''))
        )
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS idx_memory_proposals_page ON memory_proposals (created_at DESC, id DESC)",
        "CREATE INDEX IF NOT EXISTS idx_memory_proposals_pending ON memory_proposals (state, conversation_id, normalized_content)",
    )

    // The trigger participates in the same transaction as a row deletion,
    // including FK cascades during restore. Files are removed only after commit.
    val MIGRATION_7_8 = listOf(
        """CREATE TABLE IF NOT EXISTS memory_deletion_scopes (
            memory_id TEXT PRIMARY KEY NOT NULL REFERENCES memory_tombstones(memory_id) ON DELETE CASCADE,
            scope_type TEXT NOT NULL,
            scope_id TEXT NOT NULL
        )""".trimIndent(),
        "CREATE TABLE IF NOT EXISTS pending_file_deletions (local_path TEXT PRIMARY KEY NOT NULL)",
        "CREATE INDEX IF NOT EXISTS idx_attachment_path ON attachments(local_path)",
        "CREATE INDEX IF NOT EXISTS idx_memory_browser ON memories(pinned DESC, updated_at DESC, id ASC)",
        "CREATE INDEX IF NOT EXISTS idx_memory_browser_oldest ON memories(pinned DESC, updated_at ASC, id ASC)",
        """CREATE TRIGGER IF NOT EXISTS queue_attachment_cleanup AFTER DELETE ON attachments
            BEGIN
                INSERT OR IGNORE INTO pending_file_deletions(local_path) VALUES(OLD.local_path);
            END""".trimIndent(),
    )

    val CREATE_STATEMENTS: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS api_profiles (
            id TEXT PRIMARY KEY NOT NULL,
            name TEXT NOT NULL,
            protocol TEXT NOT NULL,
            base_url TEXT NOT NULL,
            api_key_ciphertext TEXT,
            allow_insecure_http INTEGER NOT NULL DEFAULT 0,
            custom_headers TEXT NOT NULL DEFAULT '{}',
            default_model_id TEXT,
            timeout_seconds INTEGER NOT NULL DEFAULT 60,
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS models (
            profile_id TEXT NOT NULL,
            model_id TEXT NOT NULL,
            display_name TEXT,
            context_window INTEGER,
            max_output_tokens INTEGER,
            capabilities_json TEXT,
            source TEXT NOT NULL,
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (profile_id, model_id),
            FOREIGN KEY (profile_id) REFERENCES api_profiles (id) ON DELETE CASCADE
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS conversations (
            id TEXT PRIMARY KEY NOT NULL,
            title TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            active_leaf_id TEXT,
            profile_id TEXT,
            model_id TEXT
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS message_nodes (
            id TEXT PRIMARY KEY NOT NULL,
            conversation_id TEXT NOT NULL,
            parent_id TEXT,
            role TEXT NOT NULL,
            content TEXT NOT NULL,
            reasoning_content TEXT,
            model_id TEXT,
            profile_id TEXT,
            status TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            usage_json TEXT,
            finish_reason TEXT,
            error_info TEXT,
            attachment_ids TEXT NOT NULL DEFAULT '[]',
            FOREIGN KEY (conversation_id) REFERENCES conversations (id) ON DELETE CASCADE
        )
        """.trimIndent(),
        CREATE_ATTACHMENTS_TABLE,
        CREATE_MEMORIES_TABLE,
        CREATE_MEMORY_VERSIONS_TABLE,
        CREATE_MEMORY_SOURCES_TABLE,
        CREATE_MEMORY_TOMBSTONES_TABLE,
        "CREATE INDEX IF NOT EXISTS $INDEX_CONVERSATIONS_UPDATED_AT " +
            "ON ${Conversations.TABLE} (${Conversations.UPDATED_AT} DESC)",
        "CREATE INDEX IF NOT EXISTS $INDEX_MODELS_PROFILE_SOURCE " +
            "ON ${Models.TABLE} (${Models.PROFILE_ID}, ${Models.SOURCE})",
        "CREATE INDEX IF NOT EXISTS $INDEX_MESSAGE_NODES_CONVERSATION_ID " +
            "ON ${MessageNodes.TABLE} (${MessageNodes.CONVERSATION_ID})",
        "CREATE INDEX IF NOT EXISTS $INDEX_MESSAGE_NODES_PARENT_ID " +
            "ON ${MessageNodes.TABLE} (${MessageNodes.PARENT_ID})",
        "CREATE INDEX IF NOT EXISTS $INDEX_MESSAGE_NODES_CONVERSATION_CREATED " +
            "ON ${MessageNodes.TABLE} (${MessageNodes.CONVERSATION_ID}, ${MessageNodes.CREATED_AT})",
    ) + ATTACHMENT_INDEX_STATEMENTS + MEMORY_INDEX_STATEMENTS + MIGRATION_4_5 + MIGRATION_5_6 + MIGRATION_6_7 + MIGRATION_7_8

    /**
     * Statements upgrading a version 1 database in place. Existing message
     * rows pick up the empty JSON array default; no table is dropped.
     */
    val MIGRATION_1_2: List<String> = listOf(
        "ALTER TABLE ${MessageNodes.TABLE} ADD COLUMN ${MessageNodes.ATTACHMENT_IDS} " +
            "TEXT NOT NULL DEFAULT '[]'",
        CREATE_ATTACHMENTS_TABLE,
    ) + ATTACHMENT_INDEX_STATEMENTS

    /**
     * Statements upgrading a version 2 database in place. Only new memory
     * tables/indexes are added; no existing row, column or index is changed.
     */
    val MIGRATION_2_3: List<String> = listOf(
        CREATE_MEMORIES_TABLE_V3,
        CREATE_MEMORY_VERSIONS_TABLE,
        CREATE_MEMORY_SOURCES_TABLE,
        CREATE_MEMORY_TOMBSTONES_TABLE,
    ) + MEMORY_INDEX_STATEMENTS

    /**
     * Statements upgrading a version 3 database in place. Existing memories
     * default to unpinned; no row is rewritten or dropped.
     */
    val MIGRATION_3_4: List<String> = listOf(
        "ALTER TABLE ${Memories.TABLE} ADD COLUMN ${Memories.PINNED} INTEGER NOT NULL DEFAULT 0",
    )
}
