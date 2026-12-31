# LightChat v0.1 — Design

Status: accepted under the user's full delegation ("全权给你，自己计划开发").
Source requirements: `docs/SPEC.md`.

## Intent

Ship the first installable, real Android client for LightChat: a native, local-first
chat assistant that talks to a user-supplied OpenAI-compatible endpoint. v0.1 is the
thin vertical slice that later phases build on; no button or protocol option may
pretend a feature exists.

## Scope (v0.1)

- Single `:app` module, Kotlin, minSdk 29, target/compile SDK 37.2, Java 17.
- Native Views + XML, RecyclerView, AppCompat DayNight; no Compose, no WebView shell.
- Manual dependency container (`LightChatApp` / `AppContainer`), no DI framework.
- SQLiteOpenHelper schema v1 for `api_profiles`, `models`, `conversations`, `messages`
  (future tables added by migrations). Message tree uses `parent_id` plus
  `conversations.active_leaf_id`; sibling branches are retained.
- API keys encrypted with Android Keystore AES-256-GCM and stored as versioned
  Base64 payloads; keys never enter SharedPreferences, logs, or backups.
- OkHttp + okhttp-sse streaming for OpenAI Chat Completions / OpenAI-compatible
  endpoints; test connection and `GET /models`; manual model IDs; URL validation
  (HTTPS by default, HTTP only with explicit opt-in); custom headers cannot
  silently override authentication.
- Chat screen: history drawer, new chat, model picker, streaming Markdown, stop,
  regenerate, copy, rename/delete conversations, auto local title.
- Settings: API profiles CRUD, default profile, connection test, model fetch,
  light/dark/system theme. Localized English and Simplified Chinese.
- Unit tests for protocol payloads/SSE/error mapping/URL policy, message tree,
  context building, and Markdown parsing. No unverified performance claims.

## Explicit non-goals for v0.1

Anthropic, Gemini, OpenAI Responses, assistants, memory/dreaming, search,
multimodal attachments, usage analytics, backup/restore, multi-model comparison,
LaTeX/Mermaid. These are later phases; reserved protocol enum values are hidden.

## Architecture

```
ui/          Activities, adapters, ChatViewModel, settings screens
domain/      pure Kotlin: message path, context builder, title
network/     ModelClient router, OpenAI adapter, SSE decoder, URL policy, errors
data/        SQLiteOpenHelper + repositories, Keystore cipher, preferences
markdown/    incremental-friendly block parser + native View renderer
model/       shared immutable domain records
```

UI never opens sockets. `ChatViewModel` owns a coroutine job per conversation;
the network layer emits `ChatEvent`; streaming text is batched (~32–50 ms) for UI
and persisted at checkpoints plus on finish/cancel/error. A process kill leaves
partial text and the next launch converts stale `PENDING`/`STREAMING` rows to
`INTERRUPTED`.

Request assembly includes only the active message path, a system prompt when
present, and completed assistant responses. Failed/empty assistant placeholders
are not replayed. Context-window budgeting and usage accounting are deferred.

## Security and privacy

- Permissions: `INTERNET`, `ACCESS_NETWORK_STATE` only.
- Cloud backup and device transfer disabled for all app domains.
- No ads, telemetry, accounts, or developer backend.
- Server error bodies are truncated/sanitized and never include request headers.
- The database stores ciphertext only for API keys; no key in logs or crash text.

## Visual direction

Claude-inspired warm paper palette, not a copy of Claude branding:

| Token | Light | Dark |
|---|---|---|
| background | #FAF9F5 | #222220 |
| surface | #F2F0EA | #2C2B28 |
| text primary | #262521 | #EEECE6 |
| text secondary | #77736B | #AAA69D |
| accent | #B9785B | #D39A7E |
| border | #E5E1D9 | #3B3934 |

System fonts, no bottom navigation, user messages in a quiet rounded container,
assistant responses as body text, 48 dp touch targets, edge-to-edge inset handling,
and reduced motion respected where practical.

## Acceptance for v0.1

1. Project builds `assembleDebug` and all JVM unit tests pass.
2. Installing the APK opens the chat screen; an API profile can be created, tested,
   its models fetched or entered manually, and saved.
3. A message streams from a configured endpoint, stop cancels the HTTP call and
   preserves partial text, reopening the app shows history.
4. API keys are not visible in DB/prefs/logs; DB migration creates v1 schema.
5. Clearly disclose that no real-device instrumentation or real API call was run
   in this headless environment.

## Later phases

Phase 2 adds Anthropic Messages, OpenAI Responses, Gemini, full parameter UI,
multi-conversation concurrency limits, edit/branch switching, and multi-model
comparison. Phase 3 adds rich rendering and attachments. Phases 4–7 add memory,
dreaming, search, usage/backup, and performance/security polish as specified.
