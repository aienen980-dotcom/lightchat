# LightChat Roadmap

## 0.4.13-rc6 maintenance

Separate web and memory grants, authorize mixed tool batches, show local lookup and proposal call counts, suppress unnecessary greeting searches, filter RSS evidence and offer optional Exa text search. No change to the local database version. See RC6-VALIDATION.zh.md.

## 0.4.13-rc5 maintenance

Data protection, scoped deletion, backup integrity, usage aggregation and chat feedback were updated. See RC5-VALIDATION.zh.md for the checks and pending device tests. No new agent, hosted service or scheduled memory job was introduced.

This file tracks delivery phases against `docs/SPEC.md`. A phase is only marked
done when the listed automated checks pass; device-only checks stay listed as
unverified until they are actually run on a device.

## v0.1 — Runnable text client (delivered)

Status: built and unit-tested; device UI verification pending.

- Single-activity View UI with conversation list, streaming chat, branches,
  edit/retry/regenerate, copy, and Markdown rendering.
- OpenAI-compatible Chat Completions streaming SSE client.
- API profile storage with Android Keystore AES-GCM encryption for keys.
- SQLite conversation/message persistence, interruption recovery, usage fields.
- Light/dark theme, settings, API profile editor, model fetch, connection test.
- 572 JVM tests passing (`testDebugUnitTest`); debug APK assembled and delivered
  to `/sdcard/Download/DSH-Go/`.

## v0.2 — Multi-protocol and core chat (delivered)

Status: delivered as `0.2.2`; 595 JVM tests passing, debug APK assembled.
Device UI verification remains pending.

- OpenAI Responses streaming client with `store=false`, reasoning deltas, usage.
- Anthropic Messages streaming client (text, thinking, SSE error handling,
  paginated model listing).
- Gemini GenerateContent streaming client (thought parts, finish reasons,
  blocked prompts, paginated/filtered model listing).
- Router dispatch by stored protocol and profile protocol selector.
- Error redaction and URL normalization tests for every protocol.
- Thinking level picker (Default, Low, Medium, High, Power) with per-conversation
  persistence and native protocol fields (`reasoning_effort`, Responses
  `reasoning.effort`, Anthropic `output_config.effort`, Gemini `thinkingConfig`).
- Search adapters now include DeepSeek Search and Bing (public RSS, no API
  key), alongside Tavily, Brave, SearXNG and custom JSON. See the v0.5 search
  slice below.
- AUTO search uses the active chat model to decide whether to search and to
  write the query; the local keyword heuristic is only a failure fallback.
- Model, web search and thinking level share one chat-options dialog.

## v0.3 — Multimodal and rich content (delivered as 0.3.0)

Status: delivered as `0.3.0`; 698 JVM tests passing, debug APK assembled.
Device UI verification remains pending.

- Image attachments stored privately (JPEG recompression, max 4 pending images,
  25 MB input cap, 5 MB stored cap, 2048 px max, EXIF orientation normalized),
  pending removal, persisted user image display, and image payloads for OpenAI
  Chat Completions, OpenAI Responses, Anthropic Messages and Gemini
  GenerateContent; deleting a conversation removes its stored attachment files.
- GFM tables with alignment, inline/block LaTeX through the bounded
  LatexFormatter, `[n]` citation superscripts, and search sources deduplicated
  and collapsed to title + domain.
- Context usage and per-message/session token usage (reported vs estimated),
  reasoning tool-tag sanitization, and `stream_options.include_usage` on OpenAI
  Chat Completions streaming requests with a one-time fallback when a server
  rejects the field.
- Remaining: document attachment parsing (PDF/DOCX/TXT/MD), per-model
  capability gating, document payloads, thumbnails for history, Mermaid

## v0.3.1 — Tool-calling search, runtime context, adjustable generation

Status: delivered as `0.3.1` (versionCode 6); 753 JVM tests passing.

- Web search is now exposed to the model as a real `web_search` function tool
  (OpenAI Chat Completions, OpenAI Responses, Anthropic Messages, Gemini
  GenerateContent) with a bounded tool loop (up to 3 rounds) instead of the
  previous hidden planner-only pre-fetch. ON mode requires at least one tool
  call; models/providers that reject tools fall back once to plain requests.
- A runtime system message tells the model the local time, active model id,
  input budget, how many old messages were dropped, and whether search is
  available.
- Fixed the image-context query bug where attachment ids were passed as
  message ids, which silently dropped all images from requests.
- Added per-conversation adjustable generation parameters in the chat options
  dialog: temperature (0–2), top_p (0–1), max output tokens, context limit,
  and max history messages. Values are stored with backup support; context
  usage display respects the overrides.
- Model lists now parse context window / max output tokens when providers
  report them (OpenAI-compatible, Responses, Anthropic, Gemini).
  rendering, syntax highlighting, table horizontal scroll, incremental parsing
  and caches. No base64 blobs in SQLite.

## v0.3.2 — Per-model capability metadata and image input gating

Status: delivered as `0.3.2` (versionCode 7); 778 JVM tests passing.

- Added nullable `ModelCapabilities` metadata (vision, document, reasoning,
  search, tools, streaming, embedding; `null` = unknown) stored as JSON in the
  existing `models.capabilities_json` column, with safe fallback to all-unknown
  for missing, blank or malformed JSON. No schema migration was added.
- OpenAI Chat Completions and OpenAI Responses model lists parse OpenRouter-style
  capability fields when present (`architecture.input_modalities` for
  image/file; `supported_parameters` for tools/reasoning). Other protocols are
  unchanged; absent fields stay unknown rather than defaulting to false.
- `ModelMerge` keeps the first non-blank `capabilitiesJson` for duplicate remote
  ids, and fetched remote rows now persist it to the models table.
- Image input is gated per model: an explicit `vision == false` blocks importing
  attachments and blocks send, regenerate and edit-resend when the pending or
  historical context contains images, before messages are created or requests
  are consumed. Unknown capability stays permissive.
- The chat-options model picker marks models without image support and offers a
  "Current model supports image input" checkbox; a change is saved with the
  dialog's Save action by updating only that model's `vision` field while
  preserving other capabilities, source and columns.
- Web search tool results now start with an explicit metadata header
  (`Query`, `rewritten`, `source`, `count`, `latency_ms`, `status`), with
  distinct `ok` / `empty` / `error` / `timeout` statuses. Empty results and
  failures are never injected as silent empty blocks; the model can tell
  "nothing found" from "search failed" and retry with another query.
- One tool round may issue up to three `web_search` calls in parallel (extra
  calls get an explicit client-side limit error); results from all calls are
  merged and deduplicated, and the existing three-round cap still applies.
- Per-message usage records now also store client-measured first-SSE-byte,
  first-token, and render latency plus request flags (tools enabled, search
  attempted, images present, protocol). The message footer shows these metrics
  on a separate line so they survive missing or estimated provider usage.
- Search timeout errors map to an explicit timeout kind and message.
- Device UI verification has not been performed for this change.

## v0.3.3 — Latency guard for long conversations

Status: delivered as `0.3.3` (versionCode 8); 779 JVM tests passing.

- The automatic input budget is now capped at 32,000 tokens (still reserving
  output room for declared model windows), so a long conversation does not
  resend an entire large model window by default. An explicit per-conversation
  context limit still overrides the cap, and the context usage display reflects
  the capped budget.
- The chat options dialog hint now states the automatic cap.
- Evidence note (user measurement, 2026-12-24): with the same ~26k-token
  conversation and `deepseek-v4.1-flash`, DeepSeek official API took 2.63s to
  first byte / 3.63s to first token while OpenCode API took 64.46s to both.
  The cap was not active at 26k, and first-byte == first-token means the delay
  is in the OpenCode channel/upstream rather than client parsing or trimming.
- Device UI verification has not been performed for this change.

## v0.3.4 — Request phase timing

Status: delivered as `0.3.4` (versionCode 9); 783 JVM tests passing.

- Each streaming turn now records the first HTTP call's DNS, TCP connect, TLS
  handshake and request body upload durations, plus the cumulative time from
  dispatch to the first response header. Values are written to `TokenUsage`
  and shown in the message footer next to first SSE / first token / render.
- Only the first call of the turn is measured, so retries and later tool
  rounds do not overwrite the original connection timing. Pooled connections
  leave DNS/connect/TLS as null.
- This is diagnostic only: it identifies whether a long wait happens before
  response headers or between headers and the first SSE event.
- Device UI verification has not been performed for this change.

## v0.3.5 — Remove automatic 32k context cap

Status: delivered as `0.3.5` (versionCode 10); 783 JVM tests passing.

- Removed `AUTO_INPUT_CAP_TOKENS` and `autoInputBudgetTokens()`. Without an
  explicit per-conversation context limit, the input budget again follows the
  model's declared context window minus output reserve (or the 12k default for
  models without a declared window).
- Rationale: the user clarified that the 4.19M "input" in the screenshot is the
  cumulative session total, not one request. The current reply showed 160,093
  input tokens with 6.51s first byte/first token, while an earlier 26k OpenCode
  request took 64.46s. Prompt length alone therefore did not explain the 64s
  stall, and the 32k automatic cap risked trimming useful history.
- The chat options hint now says automatic uses the model context window minus
  output reserve; an explicit context limit still overrides it.
- Device UI verification has not been performed for this change.

## v0.3.6 — Global citations, context fallback, route metrics

Status: delivered as `0.3.6` (versionCode 11); 831 JVM tests passing.

- Search citations now use one conversation-global `CitationRegistry`:
  `toolResult` and the final Sources appendix share the same monotonic IDs,
  one source keeps one number across turns, and www/non-www variants share a
  number. Persisted appendix blocks (title + domain, no URL) are restored by
  alias; ambiguous legacy numbers are dropped rather than guessed.
- A finished answer strips every trailing Sources block and appends one fresh
  block, fixing duplicated Sources sections. `SearchSources.parse` merges all
  trailing blocks and dedupes entries for display.
- Context trimming now attaches a capped extractive digest of omitted recent
  messages (never presenting it as full history) and tells the model the
  remaining input budget plus the degradation order: omit oldest first,
  truncated digest, then truncate further. The runtime block reports when
  nothing has been trimmed.
- New latency/usage fields: cached tokens (parsed by all four protocols),
  channel label, hashed session fingerprint, response ID prefix and
  Server-Timing/upstream ms, plus client-estimated prompt tokens compared
  with provider-reported input (delta shown, large deviations flagged).
- Chat requests carry a stable `x-session-id` (and `x-opencode-session` for
  OpenCode gateways) equal to the conversation UUID, unless the profile
  supplies a custom value; session/route stability helps gateway caching.
- Not yet implemented: the multi-channel probe pool and automatic 5-second
  first-SSE failover. The client currently sends one chat request per turn
  through the selected profile and has no automatic channel router.
- Device UI verification has not been performed for this change.

## v0.3.7 — Document attachments (TXT/MD/DOCX)

Status: delivered as `0.3.7` (versionCode 12); 843 JVM tests passing.

- Attachments are no longer image-only. `AttachmentStore.inspect` classifies a
  picked URI as image or document (`DocumentKind`), and `import` stores local
  UTF-8 extracted text in the private `attachments` directory. TXT, Markdown
  and DOCX extract locally via `DocumentTextExtractor`; PDF is recognized but
  rejected with an explicit unsupported hint (no PDF parser yet). Scanned or
  empty documents, encrypted/corrupt DOCX and size-limit failures each map to
  their own user-visible message.
- Document text is injected into the user message as untrusted reference data
  delimited by `<文档 …>` blocks (header explains it is local extraction).
  Documents share a 12k-token cap and single-document 8k excerpt cap inside the
  normal input budget, divided across the path; long documents are excerpted
  around query keywords with explicit "节选" markers. Documents count toward
  context budget separately from images (images still 1,024 tokens each).
- Image vision gating and image-base64 loading now check attachment MIME type
  instead of treating every attachment ID as an image, so text documents work
  with non-vision models and image sends remain blocked as before. Pending
  attachment chips show image thumbnails or a document icon/name/size/approx
  token count; remove and size hints support up to four files.
- Document extraction failures keep the selected file out of pending state;
  message deletion/conversation deletion clean up stored document files through
  the existing attachment cleanup path. Backup/restore still excludes files.
- Not covered in v0.3.7 (PDF extraction was added in v0.3.8): OCR for scanned
  files, per-message document preview/citation UI, and accurate client-side
  context estimation of document
  attachments before provider usage arrives (documents still count as image
  token estimates in the pre-usage context gauge). Device UI verification has
  not been performed.

## v0.3.8 — PDF text extraction

Status: delivered as `0.3.8` (versionCode 13); 851 JVM tests passing.

- Added a dependency-free best-effort PDF text extractor
  (`PdfTextExtractor`). It parses uncompressed or Flate content streams,
  literal/hex strings, `Tj`/`TJ` text operators and simple ToUnicode CMaps
  (`beginbfchar`/`beginbfrange`), and emits text or one of the existing
  explicit errors (`CORRUPT`, `ENCRYPTED`, `SCANNED_NO_TEXT`, `TOO_LARGE`).
- PDFs now flow through the same attachment path as TXT/MD/DOCX documents:
  extracted text is stored privately as `.doctext`, subject to the shared
  document token budget and context limits, and image vision gating still
  applies only to actual image MIME types.
- Encrypted PDFs, image-only/scanned PDFs, non-PDF files and PDFs using
  unsupported stream filters or font encodings fail with clear messages;
  no OCR is performed. Text extraction is best-effort rather than a full
  PDF viewer/parser.
- Validation: `851` JVM tests (0 failures / 0 errors / 0 skipped);
  `assembleDebug` succeeded.
- Delivered: `/sdcard/Download/DSH-Go/LightChat-v0.3.8-debug.apk`
  (14,258,531 bytes, SHA-256
  `32883939b2a6d20b41fd14d3161cbe86d0c7787b50ad3d13e6beafdd9ba63a0b`).
- Device UI verification has not been performed.

## v0.3.9 — Accurate document context estimate

Status: delivered as `0.3.9` (versionCode 14); 856 JVM tests passing.

- Fixed the displayed context estimate (used before provider usage arrives or
  when a provider never reports prompt tokens): document attachments are now
  sized from their extracted text file with the same UTF-8 bytes/3 heuristic
  and shared 12,000/8,000-token document budget as the request builder, rather
  than being charged 1,024 tokens each like images.
- Added `AttachmentContextMetrics` (per-conversation stored attachment
  accounting) and wired it through `ChatUsageMath.estimateContextTokens` and
  `ChatUsageTracker` caching; `ChatViewModel` refreshes it on load, send, edit,
  delete and new conversation. Messages with unknown attachment metadata keep
  the conservative image fallback; document rows whose text file is missing
  contribute no tokens, matching the builder.
- Validation: `856` JVM tests (0 failures / 0 errors / 0 skipped);
  `assembleDebug` succeeded. Device UI verification has not been performed.
- Delivered: `/sdcard/Download/DSH-Go/LightChat-v0.3.9-debug.apk`
  (14,273,155 bytes, SHA-256
  `1749ea46e657c5bd09d009fe3de18c395547c538479a71eaec35314350fc7944`).

## v0.3.10 — Search result count and timeout controls

Status: delivered as `0.3.10` (versionCode 15); 858 JVM tests passing.

- Search settings now expose the previously hidden validated controls for
  results per search (1–8, default 5) and search timeout (5–60 seconds,
  default 15). Values load from the stored settings and are validated before
  saving; malformed or out-of-range input shows a localized error and focuses
  the offending field.
- Validation: `858` JVM tests (0 failures / 0 errors / 0 skipped);
  `assembleDebug` succeeded. Device UI verification has not been performed.
- Delivered: `/sdcard/Download/DSH-Go/LightChat-v0.3.10-debug.apk`
  (14,278,835 bytes, SHA-256
  `5e77b6f982fe2a0bf2f6850f8216f03e4ddc465ba6293b0d855e13686e4014ca`).
  Merged manifest confirms versionCode 15 / versionName 0.3.10.

## v0.3.11 — Selectable assistant/user text

Status: delivered as `0.3.11` (versionCode 16); 858 JVM tests passing.

- User feedback: assistant output could not be partially selected/copied.
  Markdown paragraphs, headings, lists, table cells, math blocks, and the
  reasoning panel now enable `textIsSelectable`; paragraph/list/table holders
  always install a movement method (`ArrowKeyMovementMethod` without links,
  `LinkMovementMethod` when links exist) so selection is not disabled after
  binding, and user bubbles are selectable as well. Whole-message copy buttons
  remain unchanged.
- Validation: `858` JVM tests (0 failures / 0 errors / 0 skipped);
  `assembleDebug` succeeded. Device UI selection behavior has not been
  manually verified yet.
- Delivered: `/sdcard/Download/DSH-Go/LightChat-v0.3.11-debug.apk`
  (14,279,227 bytes, SHA-256
  `a7e1b7a864eb4516106ecd7b3250c5a781045e23808062329653d00ed9664542`).
  Merged manifest confirms versionCode 16 / versionName 0.3.11.

## v0.3.12 — Usage statistics screen

Status: delivered as `0.3.12` (versionCode 17); 862 JVM tests passing.

- Added a read-only Usage statistics screen under Settings → Usage. It scans
  saved completed assistant replies (including non-active branches) and shows
  request count, provider-reported vs estimated-only input, provider input,
  output/reasoning/total tokens, cached tokens and cache hit rate, average/max
  time to first token, average first byte (SSE), average token-to-screen
  render, and per-model totals.
- Provider-reported token counts and client estimates remain separate; the
  cache denominator follows each protocol (Anthropic prompt + cached reads,
  others prompt tokens). The screen does not estimate cost or pricing yet.
- Validation: `862` JVM tests (0 failures / 0 errors / 0 skipped);
  `assembleDebug` succeeded. Device UI verification has not been performed.
- Delivered: `/sdcard/Download/DSH-Go/LightChat-v0.3.12-debug.apk`
  (14,339,328 bytes, SHA-256
  `11b26e84a4e3fd6b755fe8b2f036704fa4e8ddf3def184249d28136924320753`).
  Merged manifest confirms versionCode 17 / versionName 0.3.12.

## v0.4 — Memory and dreaming

Status: `v0.4.0` (versionCode 18) delivered the manual-memory foundation,
`v0.4.1` (versionCode 19) adds read-only memory usage visibility,
`v0.4.2` (versionCode 20) includes memories in JSON backups, and `v0.4.3`
(versionCode 21) adds memory pinning; 889 JVM tests pass. Dreaming and
retrieval indexing remain.

- Delivered slice: Global/assistant/conversation-scoped memories with
  provenance, immutable version history, rollback, tombstones and source
  cleanup on conversation deletion; schema migration 2→3 is lossless.
- Credential-safe validation (`MemoryPolicy`) and deterministic local
  retrieval scoped to global + current profile + current conversation, injected
  as untrusted data into the runtime environment message (max 6 items/~700
  tokens). No embeddings yet.
- Settings → Memory management screen with search, scope/status filters,
  add/edit, history rollback, archive/reactivate and delete confirmation.
- Delivered in v0.4.1: Settings → Usage now includes a read-only long-term
  memory section (entry/status counts, scope split, sensitivity and sourced
  counts, saved-version total, items retrieved at least once, last retrieval
  time). It reads saved memories with no schema change.
- Delivered in v0.4.2: JSON backup schema 2 exports and restores manual
  memories with scope/category/status, sources, full stored version history
  and deletion tombstones. Schema 1 files still import (empty memories). Merge
  keeps existing memory ids; overwrite replaces all memory tables. The restore
  preview reports added/skipped memory counts.
- Delivered in v0.4.3: SQLite schema v4 adds `memories.pinned` (default 0,
  lossless 3→4 migration) and backup schema 3 carries the flag (schema 1/2
  files default to unpinned). Pinned memories sort first and are always
  eligible for retrieval injection within allowed scopes/status/token budget,
  even when the current query has no keyword match. The memory screen shows a
  pinned badge, adds pin/unpin actions, and the editor exposes a pin checkbox.
- Remaining: WorkManager dreaming job with budgets, pause rules, conflicts,
  validation, transactions and logs; never auto-save credentials. FTS5 or
  embedding retrieval and per-scope budgets.

## v0.5 — Search and assistants

- Delivered slice: independent search adapters (Tavily, Brave, DeepSeek Search,
  Bing RSS, SearXNG, custom JSON), per-conversation AUTO/ON/OFF mode (new
  chats default AUTO), encrypted write-only API keys, cancellable search with
  timeouts and response caps, untrusted reference data kept inside the user
  turn, truthful failure banners, citation numbers plus a persistent sources
  appendix, and Chinese / English settings copy.
- Thinking levels (Default/Low/Medium/High/Power) are delivered per
  conversation; Default sends no explicit field, and providers that do not
  support a level may reject it with their normal API error.
- Remaining: provider-native tool calling, source cards, quick/deep modes, query/page
  concurrency, cache and multi-result synthesis.
- Never leak memory/keys into search queries.
- Multiple assistants, per-assistant defaults and parameter overrides.

## v0.6 — Statistics, import/export

- Usage records with input/output/reasoning tokens, latency, TTFT, estimated
  cost and user-editable pricing rules; budgets and warnings.
- Delivered slice: versioned JSON backup (`format=lightchat-backup`,
  `schema_version=5`) with conversations, API profiles, models, manual
  memories (sources, version history, tombstones, pinned flag and per-scope
  budgets), search settings, theme preferences and all stored usage metrics.
  Reported counters, estimates and timings remain distinct; unknowns stay null.
  `schema_version=1–4` files remain importable. API keys,
  search keys and sensitive authorization headers are excluded and must be
  re-entered after restore.
  Export writes through a user-selected document URI; import reads a selected
  JSON document, validates schema and integrity, detects ID conflicts, previews
  before restore, and supports merge or confirmed overwrite in a transaction
  with rollback. Backup UI documents that the file is unencrypted and contains
  chat content. Attachments are not included yet.
- Delivered slice (v0.3.12): read-only token/latency/TTFT/cache statistics by
  model from saved assistant usage records, with provider-report vs estimate
  separation.
- Remaining: cost/pricing rules, budgets and warnings, large import
  progress/cancel, attachment inclusion.

## v0.7 — Polish and release

- Accessibility, large-font, RTL, 120 Hz motion checks; performance profiling
  and stress fixtures; localization audit; README, third-party notices, privacy
  and protocol documentation; release APK.
