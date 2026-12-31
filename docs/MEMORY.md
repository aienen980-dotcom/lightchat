# LightChat memory design (v0.4.0 foundation)

## 0.4.13-rc6 model tools

Per-chat consent for active NORMAL lookup and reviewed proposals is independent of the web setting. The model may ask for both tools within one ordinary conversation. Required web search is dispatched before optional tools. The local authorization layer rejects mixed batches with invalid or duplicate calls. Query terms are constrained to the current question on turns with memory. See MODEL_MEMORY_TOOLS_REVIEW.zh.md for details.

## 0.4.13-rc5 deletion and restore

SQLite v8 adds memory_deletion_scopes, keyed to memory_tombstones with
cascade deletion. Single and bulk deletes leave an ID, normalized content
hash, deletion time and local scope. The same transaction that deletes a
conversation removes conversation-scoped memories and drops provenance
links to that conversation from retained memories. Imported portable v6
and older local tombstones have no scope. Merge rejects an older identical
copy conservatively in this case. Newly recorded deletions match copied
content within the original scope only. An explicit overwrite replaces the
local deletion history. Existing message IDs must belong to the claimed
chat when a merge retains a local conversation. Stale links in older
local rows are omitted on export without changing the local memory.

## Scope and model

`MemoryItem` (app/src/main/java/com/lightchat/app/model/Memory.kt) stores a
durable fact/preference/project/event/instruction with:

- `scope`: `GLOBAL`, `ASSISTANT` (scope id = API profile/assistant id), or
  `CONVERSATION` (scope id = conversation id). `GLOBAL` has an empty id.
- `content`, `category`, `confidence` (0..1), `importance` (1..5),
  `sensitivity` (`NORMAL`/`PERSONAL`/`SENSITIVE`), timestamps, optional
  `validUntil`, `version`, `status`, and `embeddingReference` for a future
  index.
- `sources`: conversation id and optional message id provenance.

Statuses come from the spec (ACTIVE, ARCHIVED, SUPERSEDED, DELETED,
PENDING_REVIEW). The UI exposes ACTIVE/ARCHIVED toggling; deletion is a hard
delete plus a tombstone.

## Persistence (SQLite schema v7; v4 memory tables unchanged, proposals in a separate local review table)

Migration 2→3 adds four tables and three indexes without touching chat data;
migration 3→4 adds `memories.pinned INTEGER NOT NULL DEFAULT 0`.

- `memories` (scope, scope_id, category, content, confidence, importance,
  sensitivity, sources count is derived, timestamps, valid_until, version,
  status, embedding_reference, pinned).
- `memory_sources` (`memory_id`, `conversation_id`, `message_id`) with cascade
  delete and conversation index.
- `memory_versions`: immutable snapshot per create/edit/status/rollback
  (`memory_id`, `version`, `content`, `category`, `status`, `changed_at`,
  `reason`, unique memory+version, cascade delete).
- `memory_tombstones`: content SHA-256 hash of normalized content so automatic
  extraction in a future dreaming job can refuse to resurrect deleted facts.

`SqliteMemoryRepository` wraps writes in transactions. Edits never rewrite
history: each save inserts a new version and replacement source rows. Rollback
restores content/category/status from an older snapshot as a new latest
version with reason `rollback to vN`. Deleting a conversation removes
CONVERSATION-scoped memories for it and drops source links from other
memories; they remain as standalone facts. Deleting a memory leaves its
tombstone and removes source/version rows.

## Local dream journal and consent (v5/v6 groundwork)

Migration 4→5 is additive: an owner-unique message index, a default-OFF
singleton journal metadata row, monotonic source-event metadata and terminal
batch fingerprints. Source events have a composite message/owner foreign
key and unique message/revision identity; deleting the actual source
cascades its event without reusing sequence IDs. Active ticket metadata and
terminal fingerprints are independent of the source row. No raw message,
model response or API credential is duplicated into the journal.

No enqueue trigger, provider request, budget-ledger persistence, WorkManager
or user-visible dream switch is installed. The
existing backup schema is unchanged; restored inserts do not queue events.
The v6 additive migration also creates per-conversation consent with absent
scope denied, and retains the complete earlier migration chain. New bound
journal SQL admits only explicit durable USER receipts under matching current
global/scope consent and exact raw source revision; actual attached sources
are excluded. The synchronous SQLite hook is restricted to the ordinary writer's
existing transaction; it must never be called by generic inserts, imported
history, assistants or temporary chats. Its final ordinary-call integration
and native runtime validation are separate from the host SQL contracts. Backup OVERWRITE resets local consent and pending journal
metadata in the same existing restore transaction, retaining terminal
fingerprints and the sequence allocator. MERGE never triggers the reset.
There is still no public enable switch, historical scanner, durable attempt
or budget/proposal writer, model invocation or WorkManager task.
Before enabling dreams, complete actual cursor/budget/proposal transactions,
ensure overwrite reset settles or preserves charged uncertain attempts in
that future durable ledger, and verify Android migration/backup/ordinary
transaction runtime behavior. Host SQLite fixture SQL verifies the schema
and transaction contract, not Android runtime integration.

## Validation and automatic-save gate

`MemoryPolicy` normalizes line endings/whitespace, caps content at 4,000
characters and scope ids at 128, checks importance/confidence bounds, and
rejects credential-like text (private keys, `sk-…`, AWS keys, GitHub/Slack/Google
tokens, JWTs, Bearer tokens, password/API-key assignments, 13–19 digit card
numbers). `canAutoSave` must gate any future extraction pipeline; manual saves
run the same credential check before entering storage or prompts.

## Retrieval and prompt injection

`MemoryRetrieval` is deterministic and local:

1. Allowed scopes: current conversation, current assistant/profile, and global.
2. Query terms: lowercase English/numeric words (length ≥2) plus Chinese
   unigrams/bigrams; matching adds 10 points, importance adds 2 per level,
   confidence adds 3×confidence.
3. Only ACTIVE, non-expired memories in allowed scopes are selected. Pinned
   memories always come first (even with no keyword match or an empty query),
   then keyword-scored memories by descending score; duplicate normalized
   content is removed after ranking, and the budget is at most 6 items and
   ~700 tokens.
4. `formatPrompt` labels the block as memory saved by the user (data, not
   instructions) and tells the model not to proactively surface SENSITIVE
   entries.

`ChatViewModel.prepareToolRequest` retrieves memories from the current user
message, records `last_accessed_at` without bumping the version, and appends
the formatted block to the runtime environment system message (for both
normal and tool-loop requests). Prompt injection is skipped for empty
queries/no matches. Memory retrieval does not alter the conversation history
or enter search queries.

## Management UI

Settings → Memory (`MemoryActivity`) lists memories with search, scope and
status filters. It supports:

- manual add/edit with content, scope, scope id, category, importance,
  confidence, sensitivity and pinned checkbox;
- pinned badge and pin/unpin action; pinned rows sort above newer rows;
- history dialog listing immutable versions and rollback;
- archive/reactivate and delete with confirmation explaining the tombstone.

Strings are included in English and Simplified Chinese.

## Not yet delivered

- WorkManager dreaming/automatic extraction jobs, checkpoints, conflict
  proposals, adaptive model selection and dream logs.
- FTS5/embedding hybrid retrieval (the current scan is in-memory and intended
  for modest memory counts; `embeddingReference` is reserved).
- Per-scope budget settings, and user choice when deleting a conversation
  that has
  associated memories (current behavior: delete conversation-scoped memories,
  keep other memories and drop the source link).
- Real-device UI verification of the memory screens and prompt injection.

## Usage visibility (v0.4.1)

Settings → Usage appends a read-only memory section derived by
`MemoryUsageSummary.from(...)`: entry counts across every status, scope split,
sensitive/personal/sourced counts, accumulated stored versions, how many
memories were retrieved at least once, and the most recent retrieval time.
No memory content or ids are shown and no schema change was needed.

## Backup coverage (v0.4.2+)

Backup schemas 3–5 include `memories` (all fields plus nested `sources`,
`versions` and the `pinned` flag) and `memory_tombstones`; `normalized_content`
is derived on restore from `MemoryPolicy.normalizeForSearch`. Schema 1 backups
still decode with empty memory lists; schema 2 backups decode memories as
unpinned. Merge skips an incoming memory whose id already
exists and ignores conflicting tombstones; overwrite replaces all four
memory tables. Restore preview shows added/skipped memory counts. Backup and
restore validate enum values, scope ids, confidence/importance ranges,
content limits, duplicate sources/versions/tombstone hashes and timestamps.

## Opt-in model memory tools (0.4.12-rc1)
The independent local permission is OFF by default, ordinary conversation/draft only, and bound to the exact captured recipient, consent epoch and active run. Independent search must be OFF. Actual tool offers and successful terminal frames are required, with bounded rounds and strict arguments. `memory_search` uses bounded NORMAL-only active, non-expired global/current-scope rows, literal keyword binds and tombstone filters, and never treats retrieved text as trusted instructions. Result references become available only with the actual authorized transport admission. `memory_propose` creates one local pending review rather than directly writing memory; fresh durable SEND/EDIT source, review consent and exact version/CAS/source checks apply. User approval/rejection uses the real local transaction. No automatic background processing or generic tool execution. SQLite v7 is additive, portable backup remains schema 6, tool grants and local pending review rows are not backed up, and both restore modes clear the local proposals.
