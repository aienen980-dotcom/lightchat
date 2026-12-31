# LightChat v0.1 Implementation Plan

> **For agentic workers:** implement task-by-task; use `subagent-driven-development` or work inline. Steps use checkbox syntax.

**Goal:** deliver a buildable, installable native Android chat client against an
OpenAI-compatible API, with encrypted keys, persisted branching messages, and a
tests-backed network/rendering core.

**Architecture:** single app module; manual DI; SQLiteOpenHelper repositories;
OkHttp/SSE client router; coroutine Flow events; native XML/RecyclerView UI.

**Tech Stack:** Kotlin 2.5.0, AGP 9.4.1, Gradle 9.6.0, OkHttp 5.5.1 (+SSE),
kotlinx.serialization 1.13.0, coroutines 1.11.0, AndroidX AppCompat/RecyclerView,
JUnit 4.

**Spec:** `docs/SPEC.md`; design: `docs/superpowers/specs/2026-12-24-lightchat-v0.1-design.md`.

## Global Constraints

- Android 10+ (minSdk 29), target/compile SDK 37.2, JDK 17.
- No Compose, no WebView app shell, no Room/KSP, no DI framework, no KSP/annotation processing.
- API keys: Keystore AES-GCM only; never plaintext; never logged.
- HTTPS default; HTTP only with explicit opt-in; custom auth cannot defeat configured auth.
- No fabricated features, buttons, test results, or performance numbers.
- All user-visible strings localized in English and Simplified Chinese.
- Build memory cap: keep Gradle JVM at 3 GB; use `--no-daemon` when low on RAM.

## Interfaces

- `model.Models`: `ApiProfile`, `ModelInfo`, `Conversation`, `MessageNode`,
  `MessageStatus`, `ApiProtocol`, `Role`, `TokenUsage`, `ThemeMode`.
- `network.ModelClient`: `WireMessage`, `RemoteModel`, `ConnectionTestResult`,
  `ChatRequest`, `ChatEvent`, `ChatErrorKind`, `ModelClientRouter`.
- `data.Repositories`: `ApiProfileRepository`, `ConversationRepository`.
- `data.AppPreferences`: `themeMode`, `defaultProfileId`.
- `AppContainer`: `preferences`, `apiProfiles`, `conversations`, `modelClients`.
- Agent-owned contracts: `domain.ConversationTree`, `domain.ChatContextBuilder`,
  `domain.TitleGenerator`, `markdown.MarkdownView` and parser.

## Tasks

### Task 1: Persistence and security (agent: data)

**Files:** create `data/security/*`, `data/db/*`; tests under `data/`.

- [ ] `SecretCipher` interface, `KeystoreSecretCipher`, pure payload codec with tests.
- [ ] `LightChatDatabase` v1 schema:
  `api_profiles` (id, name, protocol, base_url, api_key_ciphertext, allow_insecure_http,
  custom_headers_json, default_model_id, timeout_seconds, created_at, updated_at);
  `models` (profile_id, model_id, display_name, source, capabilities_json,
  context_window, max_output_tokens, PK(profile_id, model_id));
  `conversations` (id, title, profile_id, model_id, active_leaf_id, created_at, updated_at);
  `messages` (id, conversation_id, parent_id, role, content, reasoning_content,
  model_id, profile_id, status, created_at, updated_at, usage_json, finish_reason,
  error_info), indexes on conversation_id, parent_id, updated_at, foreign key cascade.
- [ ] `SqliteApiProfileRepository` implements encryption/decryption, list without keys,
  key-preserving update, fetched-vs-manual model replacement, delete.
- [ ] `SqliteConversationRepository` implements CRUD, active path storage,
  mark stale streaming rows INTERRUPTED, timestamps in UTC millis.
- [ ] Tests for pure codecs/parsers; database tests guarded to devices if needed.

### Task 2: OpenAI-compatible network layer (agent: network)

**Files:** `network/EndpointUrl.kt`, `network/NetworkErrorMapper.kt`,
`network/openai/OpenAIChatCompletionsClient.kt`, `network/openai/OpenAIStreamDecoder.kt`,
`network/SseLineParser.kt`, replace stubs in `network/ModelClient.kt`; tests.

- [ ] URL policy: trim trailing `/`, strip pasted `/chat/completions` or `/models`,
  reject userinfo, require https unless `allowInsecureHttp`; never double `/v1`.
- [ ] Required headers: `Content-Type: application/json`, `Accept: text/event-stream`,
  auth `Authorization: Bearer <key>` set last; custom headers merge cannot override auth.
- [ ] Chat payload: model, messages, stream=true, optional temperature/max tokens.
- [ ] Streaming via okhttp-sse callbackFlow; parse `choices[0].delta.content`,
  `reasoning_content`/`reasoning`, `usage`, `finish_reason`, `[DONE]`, `error`.
- [ ] Non-streaming parser exists for unit tests / fallback; connection test GET `/models`.
- [ ] Map 401/403/404/429/5xx, timeouts, SSL/DNS, context-length errors into
  `ChatErrorKind`; never emit keys; sanitize/truncate server detail.
- [ ] Tests with JUnit + a local JVM HTTP test server (or MockWebServer if resolvable).

### Task 3: Domain and Markdown (agent: domain)

**Files:** `domain/*`, `markdown/*`; tests.

- [ ] `ConversationTree.activePath`, `siblings`, `parentOf` with cycle guard.
- [ ] `ChatContextBuilder.build`: active path, system message if nonblank, user messages,
  only completed assistant answers with nonblank content; skip error placeholders.
- [ ] `TitleGenerator.fromFirstUserMessage`: collapse whitespace, max ~36 code points,
  stable fallback empty string.
- [ ] Markdown block parser: paragraphs, headings, fenced code (unclosed fence),
  bullet/ordered lists, quotes, horizontal rules, inline bold/italic/inline code/links.
- [ ] `MarkdownView` native renderer exposing `setMarkdown(text)` and code copy callback;
  no network or JS.
- [ ] Unit tests for tree/context/title/Markdown parser.

### Task 4: Chat UI and ViewModel (agent: chat-ui)

**Files:** `ui/MainActivity.kt`, `ui/chat/*`, layouts/resources prefixed `chat_*`; strings in `strings_chat.xml`.

- [ ] Warm DayNight theme resources; edge-to-edge; drawer overlay; top bar; model chip;
  RecyclerView messages; composer; empty state; model picker; history actions.
- [ ] `ChatViewModel`: load history/profiles/models; new chat; switch conversation;
  send with streaming batching and checkpoints; stop; regenerate; retry? (only real ones);
  mark stale streaming on init; reload on resume.
- [ ] Per-conversation job map, switch does not cancel; cap concurrency at 3; slot queue or disable send with message.
- [ ] Item adapter payload updates partial assistant; MarkdownView; long-press copy;
  regenerate action on last assistant; error row; no placeholder icons.
- [ ] Do not modify settings files owned by other agent.

### Task 5: Settings UI (agent: settings-ui)

**Files:** `ui/settings/*`, layouts/resources prefixed `settings_*`; strings in `strings_settings.xml`.

- [ ] API profiles list, default badge, add/edit/delete, empty state.
- [ ] Profile edit: name, protocol (only implemented entries), base URL, API key
  (existing key left blank keeps it), allow HTTP checkbox, headers JSON validation,
  timeout, fetch models, manual model ID, default model, test connection, save errors.
- [ ] Theme selection (system/light/dark) updates prefs + AppCompatDelegate.
- [ ] About: version, MIT, local data note.

### Task 6: Integration, verification, docs (lead)

- [ ] Integrate `AppContainer`; manifest/resources/icon; resolve compile errors.
- [ ] `./gradlew :app:testDebugUnitTest :app:assembleDebug` low-memory flags.
- [ ] Test report counts; APK copied to deliverable folder; README with build/run/limits.
- [ ] Honest report: device/instrumentation not run; no real API keys tested.

## Review Focus

- Missing or malformed URL pasted with `/v1/chat/completions`: endpoint must not double suffix.
- SSE splits JSON across `data:` events or CRLF: decoder must not lose text.
- Custom header `authorization` must not replace configured auth silently.
- Cancel/stop mid-stream must cancel HTTP call, persist partial text, never mark completed.
- Switching conversation while streaming must not misroute events or duplicate nodes.
- Unconfigured app must guide to settings and never crash sending.
- Regenerate must create sibling branch under the same parent, not duplicate user message.
- Long Markdown/streaming updates must not crash on unclosed code fence or links.
