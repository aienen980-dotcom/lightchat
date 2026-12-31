# Known Issues and Verification Gaps

## 0.4.13-rc13

- Official Genshin results use a fixed public listing for the chosen locale. Each listing covers up to 30 recent posts. Only explicitly versioned entries qualify. A publisher outage, a different domain filter, a recent or older version or a change to the feed format may yield no matching official result. Do not infer that no announcement exists.
- For relevant Genshin queries the selected official list is an additional recipient of a fixed request. No search string or credentials are sent to that host. Page excerpts are still opt-in. A source may provide article text in its original response. This can legitimately result in zero extra web requests and a positive excerpt count. A partial excerpt may omit key details or times in images.
- Read-by-ID only uses sources retained in this turn. Rechecking cannot recover articles behind logins, large or JavaScript-only pages, sites disallowing excerpts, or links skipped by the direct connection policy. Never interpret a failed read as confirmation of a fact.
- Publication dates can remain unknown. When constrained by date, a result with insufficient evidence is excluded after the available verification budget. Updated times and retrieved times are separate. See RC13-VALIDATION.zh.md for the validation environment.

## 0.4.13-rc12

- Aggregate search is opt-in. The upper bound of 30 applies to retained search results, before the remaining conversation context is checked. Different indexes may cover the same document. News coverage and freshness can vary. Undated items are excluded by date constraints.
- One slow service can be skipped after another produces usable results. If all available responses are empty and some services failed, the tool reports an incomplete search. Anonymous limits still apply. Enabling additional services discloses the query to each.
- Direct page reading is off by default. Proxy routes, private DNS answers, pages over 384 KiB, URLs with parameters, redirects, unsupported charsets, bot checks and JavaScript-only pages may yield no excerpt. HTML extraction and visibility checks are heuristic. Only read sources you have permission to access.
- Extra recipient permissions are device-local. Re-enter the trusted SearXNG address and re-enable the optional permissions after an overwrite restore. A previously stored search key is removed on saving a keyless provider.
- See RC12-VALIDATION.zh.md for the verified scope. Actual device performance, proxy/VPN behavior and paid model tool invocation remain unverified.

## 0.4.13-rc11

- Turning off web search stops waiting, signals cancellation for active HTTP calls and blocks additional requests under the revoked permit. A remote service may already have received the original query. A reply that requires the revoked search can end with a permission notice.
- Updating the search route or fixed query parameters during an active turn requires a new turn to use the updated destination. The guard uses the normalized endpoint, so changing the order of static parameters can also require a retry.
- Tested cancellation with an unresponsive loopback server. Physical device testing and live paid search are still pending. See RC11-VALIDATION.zh.md.

## 0.4.13-rc10

- Search can still yield few matches or none, especially for new releases. Requiring the requested year, subject and quoted phrases reduces unrelated matches but can also exclude relevant pages whose excerpts omit them. The client cannot prove whether an upstream index contains a missing page.
- Context fitting uses estimated tokens. Shortening applies to new web results only. A latest message, previous required tool exchanges, reasoning or images may already exceed a small context window. The client then preserves the request boundary and reports a context error.
- Source lists intentionally share an ID for matching localized articles. The visible card keeps one URL. Historical messages and imported backups retain the legacy appendix syntax. Existing records have no separate provenance field. Citation checks are heuristic and do not establish factual accuracy.
- Legacy search URLs containing recognized credential parameters must be edited before use or backup. This update does not rewrite previous backups or securely erase an old preferences file. If a key was entered in a URL or sent to the wrong service, revoke it at the provider and replace it.
- No physical-device testing or paid DeepSeek requests were performed. See RC10-VALIDATION.zh.md.

## 0.4.13-rc9

- The 30-result option is a ceiling. A single DeepSeek request can ask for 30 candidates. The model can request fewer. Bing RSS and Mwmbl can return fewer usable pages, especially for version-specific queries. Serving 30 snippets can increase model input cost and latency. Only DeepSeek requests with need_content can add separately marked body excerpts. The HTTP response limit is 1,000,000 bytes.
- Publication dates and ranking scores depend on provider metadata. Language detection from scripts and publisher, community or aggregator classifications are heuristics. URL normalization does not merge all mirrors or translations. A citation check can flag unlisted bracketed numbers but cannot validate the underlying claim.
- New source lists persist filtered public links in message text. The address may include search terms. Private chat backups and exports require care. Confirming a link delegates it to the operating system. LightChat does not retrieve that external page or control subsequent redirects.
- No live DeepSeek key or phone was used for this build. The timings in RC9-VALIDATION.zh.md cover host-side search only. No direct comparison with DeepSeek's native app was performed.

## 0.4.13-rc8

- Native ICU on the build host reproduced a pattern rejected during anonymous search initialization. The fix still needs device testing. See RC8-VALIDATION.zh.md.
- A compact acronym and name may trigger a second Mwmbl request after an empty result. The expanded spelling may identify a different subject. Confirm source titles before relying on results.

## 0.4.13-rc7

- Anonymous access has no uptime guarantee. Mwmbl limits anonymous requests by public IP. Shared networks can exhaust the allowance faster. Its index misses some recent events and Chinese terms. A Wikipedia result may describe a related topic without answering a specific question.
- Free search uses a fixed list of public services. See RC7-VALIDATION.zh.md for recipients and limitations. Anonymous search does not activate without selection. The existing search profile stores one key, and saving a different adapter drops the previous key.
- Public game schedules are unofficial and can change. BWIKI sometimes declines requests. Ticker timestamps and game snapshot age depend on a reasonably accurate local clock.
- Model-driven search still depends on provider tool support. Physical device checks remain pending. Use the settings preview to test search independently.

## 0.4.13-rc6

- Third-party models may reject or ignore tools. An enabled setting does not guarantee a call. The model may already have enough information from automatic retrieval.
- Bing RSS may return unrelated, stale or empty feeds, especially for specific releases and Chinese queries. Local filtering may also omit relevant but very short or differently worded snippets. RSS does not provide full pages. Exa requires a user-supplied key and may incur costs. No automatic third-party fallback is enabled.
- Mixed web and memory requests restrict search terms to the current user question. Rephrase with explicit public names or dates when necessary. One-shot sensitive access remains offline with respect to web search.
- UI, upgrading and live model provider compatibility still require device testing. See RC6-VALIDATION.zh.md.

## 0.4.13-rc5

- Device validation is pending for upgrading an existing installation, UI and keyboard behavior, Android Keystore, process death, device performance and live services. See RC5-VALIDATION.zh.md.
- Android debug signing is for testing. Keep the installed app if the signature differs. SQLite v8 has no automatic downgrade.
- Portable backups omit attachment files and private header values. They contain plaintext conversations and memories. Legacy deletion records without scope can conservatively skip older matching copies during merge. Overwrite replaces all local deletion history.
- Legacy custom headers migrate on access after successful encryption. Secure deletion of old backups or previously written filesystem pages is not guaranteed. The settings form has no arbitrary header editor.
- The usage view is incremental. The conversation sidebar and the active conversation can still load large histories. Full UI controller decomposition and device performance work remain open.

## Earlier versions

Last updated: 2026-12-25

## Scoped 0.4.13-rc1 long stream and lifecycle
- Previous genuine localhost Gemini idle-failure callback threw on an unreadable stripped SSE response body, reproduced with outer watchdog; actual new handler maps it without reading that body. Provider limits, filters, incompatible/absent data and network errors can still end a response. No automatic replay or claim that every online provider issue is fixed.
- Actual bounded raw frames and pending events, linked cancellation, independent checkpoint cadence, bounded previews and paging have host/localhost contracts. A previously received prefix remains available; no claims about actual Android UI latency, FPS, PSS or real screen draws. Full user device validation remains required.
- No new background service/permissions. Existing already-open ordinary stream may continue only while Android preserves its owner/process. Process/VM destruction is not a reconnect promise; interrupted durable records recover locally, no automatic network rerun. Most recent unsaved fragments may be lost on actual process death. TEMP remains RAM-only.
- Package/build evidence is actual host Android Gradle and not a device/OEM foreground or background survival test.

## Scoped 0.4.12-rc1 model memory tools
- Actual model tool execution is limited to explicitly enabled ordinary conversations, exact recipient and active run; standalone web search must be OFF, TEMP excluded. The local proposal review flow does not activate background dream jobs or a general agent.
- The synthetic localhost protocol, pure authorization and actual emitted SQL host contracts do not demonstrate real service compatibility, Android SQLite fault handling, real-device consent UI, or process-death behavior. No automatic approval; the user explicitly chooses an available review action.
- Long-running stream interruptions and rendering stalls reported after this scope are separate investigation items, not claimed fixed by this memory release.

## 0.4.13-rc1 verification gaps

- Actual Android toolchain build and Gradle unit tests are recorded in the
  accompanying iteration report and validation evidence. These host-executed
  unit tests and synthetic host SQLite/loopback contracts do not execute the
  actual UI, Android SQLite runtime, Android Keystore or real services on a device.
- There is no instrumented UI test suite or verified emulator/physical-device
  pass for rotation, drawer, keyboard/IME, accessibility, theme switching,
  large fonts, process death, or migration from an existing installed database.
- Release/R8 shrinking, cold start, draw/frame time, memory PSS, weak networks,
  and Android 10 physical-device behavior are not verified. See
  PERFORMANCE_REPORT.zh.md; no device performance target is claimed passed.
- First-draft admission and checked ordinary-turn storage are real integration
  paths, but native transaction crash/recovery, attachment cleanup, and concurrent
  Activity lifecycle behavior still need device fault testing.
- Temporary chat remains text-only and separately owned in RAM. No promise of
  persistent history or restoration of a temporary conversation.

## Scoped 0.4.11-rc1 context/latency/render verification boundaries

- Save confirmation and exact generation ownership are tested with synthetic SharedPreferences failures, not real filesystem or process-death durability. No silent retry on uncertain save; user must retry the setting explicitly. Context limits are estimates constrained by actual provider metadata/reserve, not an exact tokenizer or provider guarantee.
- Stable prompt prefix and four actual localhost provider payloads preserve previous security. A reusable exact prefix does not prove a remote cache hit; observed OpenCode vs direct DeepSeek latency remains unmeasured against real services.
- Latency diagnostics separate per-attempt network and decoded events; no real HTTP provider or display panel time has been measured. Technical details show unknown rather than fabricated data. New waiting/IME/draw linkage and render projection are source/unit-test contracts, not executed instrumentation or measured FPS.
- Backup JSON schema 6 preserves optional latency attempts and prior usage; can read older 1–5 files, but old clients cannot read schema 6. SQLite v7 adds only the local model proposal review table; the portable format remains JSON schema 6. Local proposal review records are not exported and are discarded by both restores. Keep backups private and use compatible clients.

## Retained 0.4.10-rc1 security and UI changes

- Tool authorization is bound to the actual offered web_search tool and model
  terminal/round/mode. Unadvertised, malformed, duplicated/over-limit, partial,
  stopped or revoked tool batches are not external searches. Search dispatch
  checks both the run and search-specific permit and snapshots adapter, origin
  (scheme/host/effective port), and credential presence; changing the advertised
  destination prevents a late request. This is not a promise of API-provider
  model correctness or recovery of data already sent.
- Global and ordinary conversation memory-read preferences are separate from
  imported backup preference snapshots. Sensitive memory is default-denied,
  even if pinned. One-shot sensitive authorization is for the exact ordinary
  target/draft and recipient profile+revision/model/protocol/normalized origin,
  requiring HTTPS, no Host override and search OFF. Revocation and memory
  mutation prevent future transport admission; requests already opened cannot
  be recalled. Ordinary permitted memory still works; the independent external
  search remains a different recipient. Real provider/account behavior and
  Android preference persistence on device are not tested.
- Restore is mutually exclusive with process-wide admitted chat/cleanup jobs.
  Existing pending/streaming imported records become INTERRUPTED, retaining
  previous contents. Restore commit or uncertain transaction invalidates old
  owners; rollback retains normal admission. Real device Android SQLite process
  death/restore and upgrade need fault testing, despite synthetic SQLite contracts.
- Chat shell typography, spacing, day/night colors, model options sheet and
  expandable technical details plus actual memory privacy drawer wire are
  implemented; source contracts and actual AAPT/compile evidence, not a
  screenshot or measured device visual result. Test narrow phone, tablet,
  multiple font scales, IME, rotation, enlarged text, dark/light on device.

## Search limits (v0.5 slice)

- Citations are conversation-global (v0.3.6), but legacy messages whose old
  numbering collides are intentionally dropped from the restored registry and
  receive a fresh number if cited again. Persisted Sources blocks omit full
  URLs, so rebuilding uses title+domain aliases; two distinct URLs sharing the
  same title and domain cannot be told apart.
- Providers that do not report cache usage show no cache percentage; the UI
  does not fabricate a 0%/100% value.
- The 5-second first-SSE failover and fast-channel probe pool from the latency
  plan are not implemented; there is no automatic multi-profile router yet.
- Web search is exposed as a `web_search` function tool (AUTO opts in, ON
  requires at least one call, OFF sends no tools). The client runs a bounded
  tool loop of up to 3 rounds and up to 3 parallel calls per round, merges and
  deduplicates results, and returns explicit metadata (`query`, `rewritten`,
  `source`, `count`, `latency_ms`, `status`). Empty/error/timeout results are
  explicit, not silent empty blocks; only an explicit supported 400/422 tool rejection with no
  output/usage and eligible non-forced search can fall back once to plain requests. There are still no quick/deep multi-query modes, no source
  cards, and no in-message clickable citations; citations are bracket numbers
  with a persistent Markdown sources appendix.
- Bing uses the public RSS results endpoint without an API key. Bing's paid
  Web Search API was retired; users with the old endpoint stored are migrated
  to the RSS endpoint on load/save.
- Search settings expose provider, endpoint, API key, the explicit HTTP opt-in,
  result count (1–8, default 5) and timeout (5–60 seconds, default 15). Invalid
  or out-of-range numeric input is rejected with a localized error rather than
  being silently coerced.
- Custom JSON adapters expect one of the common result array shapes (`results`,
  `web.results`, `data.results`, `data.web.results`, `items`); a service with a
  different schema needs an adapter implementation.
- Search endpoints over plain HTTP require the per-settings opt-in and the
  manifest allows cleartext traffic; keys and queries can be observed on the
  network in that mode.

## Thinking level limits

- The picker exposes Default, Low, Medium, High and Power per conversation.
  Default sends no explicit reasoning field. Levels map to provider-native
  fields, but a configured model may not support the selected level; the
  provider's error is shown without changing the user's choice.
- No capability probing is performed before sending a thinking level.

## Other feature limits

- Text streaming supports OpenAI Chat Completions, Responses, Anthropic
  Messages, and Gemini GenerateContent.
- Image attachments and EXIF orientation normalization are delivered (v0.3.0);
  TXT/MD/DOCX document attachments are wired end-to-end (v0.3.7): files are
  extracted locally to private UTF-8 text, injected as delimited untrusted
  document blocks with a shared 12k-token budget and 8k per-document excerpt,
  and image vision gating is applied only to actual image MIME types. PDFs
  are supported by a best-effort local text extractor (v0.3.8) for unencrypted
  PDFs with plain/Flate text streams and simple ToUnicode CMaps; encrypted,
  scanned/image-only, or unsupported-filter/font-encoding PDFs fail with an
  explicit message. No OCR for scans, Mermaid rendering or syntax highlighting.
- Without provider-reported usage, the displayed context estimate now charges
  document attachments from their extracted text size (same UTF-8 byte/3
  estimate and 12k/8k budget as requests) instead of counting each attachment
  as a 1,024-token image (v0.3.9). Unknown attachment metadata still uses the
  conservative image fallback.
- Streaming token usage for OpenAI-compatible servers is requested via
  `stream_options.include_usage`; if a server rejects that field the client
  retries once without it and usage falls back to local estimates.
- Web search is the only exposed tool. Manual long-term memory exists (v0.4.0:
  global/assistant/conversation scopes, version history, tombstones, retrieval
  injection and a management screen; v0.4.1 adds read-only memory usage counts
  under Settings → Usage; v0.4.3 adds pinning), but there are no embeddings or enabled automatic dreaming jobs. Dream proposal
  validation, strict JSON, reservations, source journal, default-off consent,
  additive v6 storage/read/reset and ordinary-transaction append are groundwork.
  No scheduler, model invocation, durable dream budget ledger, complete billing
  or actual background extraction is delivered. Per-message/session token counters
  and context/output caps exist; comprehensive pricing and enforcement do not.
- JSON backup/restore exists (see Backup limits below).
- No voice input/output. No assistant profiles beyond the single profile model.
- Context window / max output tokens are parsed from provider model lists when
  present. Per-model capability metadata is stored as JSON (OpenRouter-style
  capability fields on OpenAI Chat Completions / Responses model lists) and
  image input is gated per model: unknown capability allows images, while an
  explicit `vision == false` blocks attachment import and image-bearing
  send/regenerate/edit requests. A per-model image-support override is available
  in the chat options dialog. Other capabilities (tools, reasoning, and so on)
  are not yet gated; requests use the common parameters only.
- Conversation deletion removes the conversation's stored attachment files;
  backup/restore still excludes attachments.

## Backup limits

- Backups contain conversations, API profiles, models, manual long-term
  memories (including sources, version history, tombstones and pinned flag), search
  settings and display preferences, but not attachments, API keys, search
  credentials or sensitive authorization headers. Supported historical backup schemas remain importable; unpinned is the old
  default. Backups do not export the operational dream journal or grants. Overwrite
  restore resets dormant dream state to default-off; merge must not opt users in. After overwrite restore all restored profiles and the search
  provider need their keys entered again.
- The exported JSON is unencrypted and contains chat messages; it should be
  kept private.
- There is no progress/cancel flow for very large backup files yet.

## Security notes

- API keys are encrypted with Android Keystore AES-GCM and are never read back
  into the edit field or saved Bundle. Profile credentials bind to protocol and
  normalized origin. Rebinding invalidates inherited credentials/custom headers
  and the old remote model directory; unsaved connection tests cannot commit
  models to a saved profile. Store only necessary headers; do not put unrelated
  secrets in them. Native Keystore/runtime behavior remains unverified on device.
- Network errors are sanitized and truncated before display. Clients reject
  HTTPS downgrades unless the user explicitly enables insecure HTTP for that
  profile; plain HTTP can expose keys and content on the local network.
- No analytics, ads, telemetry, or hardcoded provider keys exist in this build.

## Verification commands

```bash
# Set JAVA_HOME and ANDROID_HOME to your installed toolchains first.
./gradlew :app:testDebugUnitTest :app:assembleDebug --no-daemon --max-workers=1
```

Low-memory flags are required on the current 7 GB machine; full defaults caused
host memory exhaustion in earlier builds.
