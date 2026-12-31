# LightChat v0.1 implementation contracts

This file freezes the interfaces between parallel workstreams. Do not rename
public entry points or move files across ownership boundaries without telling
the lead. Do not run Gradle while agents are working; the lead builds after
integration to avoid concurrent builds exhausting the machine.

## Project facts

- Working copy: `/root/workspace/LightChat`
- Package: `com.lightchat.app`; minSdk 29; target/compile 37.2; Java/Kotlin 17.
- UI is classic Android View/XML + RecyclerView + coroutines/StateFlow.
  No Compose, no Room, no Hilt, no Material Components dependency.
- Theme: `Theme.LightChat`, AppCompat DayNight. Shared colors are `@color/lc_*`
  (`lc_bg`, `lc_surface`, `lc_surface_raised`, `lc_bubble_user`, `lc_code_bg`,
  `lc_text`, `lc_text_secondary`, `lc_accent`, `lc_control`, `lc_on_control`,
  `lc_border`, `lc_danger`, `lc_success`, `lc_scrim`, `lc_ripple`, `lc_selected`).
- Shared widgets: `Widget.LightChat.IconButton`, `PrimaryButton`,
  `SecondaryButton`, `TextButton`, `TextInput`; drawables `bg_button_primary`,
  `bg_button_secondary`, `bg_input`, `bg_dialog`. Reuse instead of hard-coded
  colors. For missing icons add small vector drawables with your area prefix.
- Shared strings: `common_back`, `common_cancel`, `common_save`, `common_delete`,
  `common_ok`, `common_rename`, `common_copy`, `common_retry`, `common_close`,
  `common_loading`, `common_today`, `app_name`.
- UI copy must exist in `res/values/strings_*.xml` and `res/values-zh-rCN/strings_*.xml`.
  Keep resource names unique to your area (prefix `chat_`, `settings_`, `markdown_`).
- Use Application context outside short-lived view code. Never log API keys or
  request bodies containing keys.

## Data layer — owned by data agent

Files: `data/db/**`, `data/security/**`, top-level `data/Sqlite*.kt`, tests under
`test/java/.../data/**`. Do not edit `Repositories.kt` signatures.

Classes the container imports (exact constructors):
- `com.lightchat.app.data.db.LightChatDatabase(context: Context)`
- `com.lightchat.app.data.db.SqliteApiProfileRepository(context, database, cipher)`
- `com.lightchat.app.data.db.SqliteConversationRepository(database)`
- `com.lightchat.app.data.security.KeystoreSecretCipher(context)`

v1 SQLite schema (keep ids as TEXT, timestamps as INTEGER millis, booleans 0/1):
- `api_profiles`: id PK, name, protocol, base_url, api_key_ciphertext nullable,
  allow_insecure_http, custom_headers (JSON object), default_model_id nullable,
  timeout_seconds, created_at, updated_at
- `models`: profile_id, model_id, display_name nullable, context_window nullable,
  max_output_tokens nullable, capabilities_json nullable, source, updated_at;
  composite PK (profile_id, model_id)
- `conversations`: id PK, title, created_at, updated_at, active_leaf_id nullable,
  profile_id nullable, model_id nullable
- `message_nodes`: id PK, conversation_id, parent_id nullable, role, content,
  reasoning_content nullable, model_id nullable, profile_id nullable, status,
  created_at, updated_at, usage_json nullable, finish_reason nullable,
  error_info nullable; index on conversation_id

Repository semantics:
- Encrypt API keys with an Android Keystore AES-GCM key; no plaintext key in DB,
  SharedPreferences, logs, or backups. `getProfile` returns `apiKey=null` and the
  truthful `hasApiKey`; `getProfileForNetwork` decrypts. `saveProfile`: blank id
  generates UUID; `newApiKey != null` replaces ciphertext; `clearApiKey` removes;
  otherwise keep existing. If profile.defaultModelId is nonblank, upsert it as a
  MANUAL model when no row exists. `deleteProfile` removes its models; do not
  necessarily delete conversations (keep their columns; UI handles missing).
- `saveFetchedModels` replaces REMOTE rows for that profile only, preserving
  MANUAL rows; source string uses `ModelSource.name`. Duplicate remote ids
  collapse.
- Conversation list is newest `updated_at` first. createConversation generates
  UUID, timestamps now, title as supplied. Inserts/updates update conversation
  updated_at. Message updates only UPDATE (insertMessage is separate).
  `markStaleStreamingAsInterrupted` changes only PENDING/STREAMING rows.
  Active leaf foreign id stays TEXT (no FK that breaks branch switching).
- DAO methods run on Dispatchers.IO internally; repository suspend functions may
  be called from Main. Use `SupportSQLiteOpenHelper` or `SQLiteOpenHelper`.
- Register no custom Application; `LightChatApp` is already the app class.
- Write JVM tests for pure mapping/key/KDF logic that do not require Android;
  instrumented repository/cipher tests may live in `src/androidTest` (not run on
  this host unless an emulator exists). At minimum provide pure unit tests for
  JSON mapping/custom-header serialization and source merging.

## Network layer — owned by network agent

Files: `network/**` except update the stub in `network/ModelClient.kt`; tests
under `test/java/.../network/**`. Keep public types in ModelClient.kt unchanged.

`ModelClientRouter(httpClient: OkHttpClient)`:
- `testConnection(profile)` → `ConnectionTestResult`. Validate URL and issue a
  real GET models request; measure latency, report model count. Never log keys.
- `listModels(profile)` → models from OpenID-compatible `GET /models`; throw
  `ModelClientException` with `ChatErrorKind`, http code, detail, retryable.
- `streamChat(request)` returns a cold Flow that uses OpenAI Chat Completions
  `POST /chat/completions` with `stream=true`. Emit RequestStarted, parse
  `data:` SSE lines including CRLF and chunk boundaries, `[DONE]`, deltas
  (`content` string or array of text parts), `reasoning_content`/`reasoning`,
  finish_reason, optional usage (prompt/completion/total/reasoning tokens).
  Emit exactly one terminal Finish or Error for request failures; coroutine
  cancellation must propagate rather than be converted into Error. Non-2xx
  responses become Error with mapped kind and a bounded detail (never include
  auth headers). Malformed SSE chunks are skipped safely; malformed complete
  responses produce an Error rather than crashing.
- URL policy: http/https only; require https unless `allowInsecureHttp`; reject
  missing host, credentials in URL, whitespace/control chars. Join base path
  with `/models` or `/chat/completions` without doubling slashes. Reject a base
  URL that already ends in `/chat/completions`? Normalize trailing slash only;
  document assumptions.
- Auth: `Authorization: Bearer <apiKey>` when key nonblank. Add custom headers
  after JSON headers, but never allow custom headers to override
  `Authorization` (or if API key blank, allow custom Authorization? Keep simple:
  custom Authorization is allowed only when apiKey is blank). Content-Type
  application/json. Respect profile.timeoutSeconds via a derived OkHttp client
  sharing the pool (do not mutate the container client).
- WireMessage maps role/content. temperature/maxOutputTokens -> optional
  temperature and max_tokens.
- Add MockWebServer unit tests for auth header, normal SSE deltas, split chunks,
  DONE, reasoning, usage, HTTP 401/429/500 error mapping, invalid URL, no-key
  request, and cancellation. ModelClientException message should be safe.

## Domain + Markdown — owned by domain/markdown agent

Files: `domain/**`, `markdown/**`, tests under `test/java/.../domain/**` and
`test/java/.../markdown/**`; sanitized Markdown string resources under
`res/values/strings_markdown.xml` and `zh-rCN`.

Domain helpers (used by ChatViewModel):
- `data class ChatContext(val messages: List<com.lightchat.app.network.WireMessage>, val droppedCount: Int)`
- `object ConversationTree`:
  - `fun activePath(nodes: List<MessageNode>, activeLeafId: String?): List<MessageNode>`
    root→leaf, with cycle/missing-parent protection; empty when leaf missing.
    If activeLeafId is null, use the newest node (createdAt, then id) as leaf.
  - `fun siblings(nodes, parentId: String?, nodeId: String): List<MessageNode>`
    same parent and same role, ordered createdAt then id.
  - `fun deepestDescendant(nodes, nodeId: String): MessageNode` newest descendant
    (including node itself) for branch switching.
- `object ContextBudget`:
  - `fun estimateTokens(text: String): Int`: deterministic heuristic (CJK chars
    ~1 token, other UTF-8 chars ~4 chars/token, whitespace collapsed). 
  - `fun buildContext(path: List<MessageNode>, maxInputTokens: Int = 12000): ChatContext`
    keeps only USER (PENDING/COMPLETED) and ASSISTANT (COMPLETED) messages with
    nonblank content, skips FAILED/CANCELLED/INTERRUPTED assistant content, drops
    oldest turns to fit, always retains the newest message, returns droppedCount.
    Trimming is turn-aware: after the budget window is chosen, leading ASSISTANT
    messages are dropped (and counted) until the first kept message is USER, so
    the result never starts with an orphaned assistant turn unless the newest
    message itself is an assistant message (then it is kept alone). The budget
    counts message content only; chat-template framing tokens are not included.
  - Convert to WireMessage(role=user/assistant, content). No system prompt in v0.1.
- `object TitleGenerator { fun fromFirstMessage(text: String, fallback: String): String }`:
  first nonblank line, whitespace collapsed, max ~32 code points with ellipsis;
  fallback when blank.
- `fun defaultConversationTitle(localeLanguage: String = Locale.getDefault().language): String`
  returns "新对话" for zh else "New chat".
- Tests for tree cycles, sibling order, descendants, budget estimates/dropping.

Markdown parser:
- `sealed interface MarkdownBlock` with Paragraph, Heading(level, text),
  CodeBlock(language, code), BulletList(items), OrderedList(items), Quote(blocks),
  Divider. `MarkdownParser.parse(source: String): List<MarkdownBlock>` supports
  ATX headings, fenced ```/~~~ blocks (unclosed fence treated as code while
  streaming), bullet/numbered lists, blockquotes, horizontal rules, paragraphs.
  Code block content is the lines between fences joined with `\n`: a closed
  fence keeps trailing blank lines inside the block (the line break before the
  closing fence is not content), an empty closed block yields `""`, and an
  unclosed fence at EOF strips at most one trailing line ending from the source.
  Parser never throws.
- `MarkdownView(context, attrs=null): LinearLayout` (or FrameLayout) has
  `fun setMarkdown(text: String)` and `fun setMarkdown(text: String, streaming: Boolean)`.
  Renders natively: TextViews with Spannable inline bold/italic/code/links,
  code blocks in monospace horizontally scrollable with language label + copy
  action, block spacing, quote accent. Copy uses ClipboardManager and a short
  Toast (strings `markdown_copy`, `markdown_copied`). Links open only http/https;
  failed/unsafe intents are ignored. Handle empty/null cleanly. No third-party
  markdown library. Keep rendering reusable for Chat message items.
  Streaming updates are incremental: parsed block boundaries, inline spans and
  View holders are cached, unchanged leading blocks are reused without rebinding
  or rebuilding child Views, and only the trailing changed block is rebound.
- Add pure JVM parser tests; no Android-dependent test for MarkdownView needed.

## Chat UI — owned by chat agent

Files: `ui/MainActivity.kt`, `ui/chat/**`, `res/layout/activity_main.xml`,
`res/layout/item_message*.xml`, `res/layout/item_conversation.xml`,
`res/layout/dialog_*.xml` (chat-owned), chat drawables, strings_chat en/zh.
Do not edit settings files. SettingsActivity lives in `ui.settings`.

MainActivity: AppCompatActivity, sets content view and hosts ChatViewModel.
Use `(application as LightChatApp).container`; no DI framework. Layout includes
top bar (drawer menu, title, new chat, settings), model selector row, message
RecyclerView, empty state, composer (EditText + send/stop). History drawer can
be a custom overlay panel with scrim + RecyclerView (no drawerlayout dep):
tap scrim/menu toggles; wide left panel ≤ 320dp; header + new chat + list +
settings footer. Conversation rows show title and time (use common_today), tap
to load, long-press for rename/delete dialogs. New chat action resets to a fresh
unsaved conversation and closes drawer.

ChatViewModel (AndroidViewModel, constructor Application):
- StateFlow snapshot containing: active conversation (nullable draft), active
  path nodes, conversations list, profiles/models for selector, current
  profileId/modelId, streaming flag, current streaming text/reasoning (or read
  from nodes), transient message/error. Expose `refresh()`, `newConversation()`,
  `openConversation(id)`, `renameConversation(id,title)`, `deleteConversation(id)`,
  `selectModel(profileId, modelId)`, `send(text)`, `stop()`,
  `regenerate(messageId)`, `editUserMessage(messageId, newText)`,
  `switchBranch(messageId, siblingId)`, `dismissMessage()`.
- On init call `markStaleStreamingAsInterrupted`; load profile/model choice:
  active conversation override, else prefs.defaultProfileId, else first profile
  and its default/first model. If no profile/model, send opens a clear
  "configure model" message and Settings button.
- First send in a draft lazily creates the conversation (title generated from
  first message), inserts user node PENDING→COMPLETED, sets active leaf, then
  creates assistant node STREAMING and starts a coroutine collecting
  `container.modelClients.streamChat`. Insert/update DB and state as deltas
  arrive; throttle DB writes (about 250ms) but always persist final/cancelled/
  failed state. Collect only the active path context via ContextBudget.
  On Finish mark COMPLETED; on ChatEvent.Error mark FAILED + errorInfo; on
  cancellation mark CANCELLED; unexpected exceptions mark FAILED with a safe
  message. Only one stream at a time; stop cancels the job. Do not auto-retry.
  Never lose partial text on stop/error.
- Regenerate: create a sibling assistant under the same parent as the selected
  assistant message, active leaf = new node, stream again. Edit user message:
  create sibling user node under the original parent (edited content), set leaf
  to it, and generate a new assistant reply. Branch switch: set active leaf to
  deepestDescendant of selected sibling and reload path. Long streams survive
  activity recreation (VM-owned; MainActivity only observes/recycles).
- Model picker lists models from `listModels` across all profiles (if none but a
  profile has defaultModelId, offer it and persist a MANUAL model). Selecting
  updates selected profile/model and, if a persisted conversation exists, calls
  updateConversationModel; saves prefs.defaultProfileId. Show a helpful dialog
  when no models exist with a Settings action.
- Rendering: user bubble aligned right warm `lc_bubble_user`; assistant left
  plain on background. Assistant reasoning (when present) in collapsible
  secondary block. Markdown for assistant text via MarkdownView. Show status for
  streaming (stop button + cursor/indicator), cancelled ("已取消"/"Cancelled"),
  interrupted, failed with errorInfo and retry. Under messages offer copy,
  regenerate (assistant), edit (user); branch arrows when siblings exist.
  Copy uses clipboard + Toast. Empty chat shows app name, one-line privacy/local
  note, and 3 tappable starter prompts that put text into composer. Use
  RecyclerView adapter with stable ids and diff-free simple updates; scroll to
  bottom on new message/delta unless user scrolled up. Keep update list during
  streaming responsive.
- Compose/edit dialogs use AppCompat AlertDialog with shared styles. All copy in
  strings_chat.* en + zh-rCN. Do not add unsupported feature buttons (search,
  images, voice). Text contrast and 48dp touch targets; system bar insets handled
  (fitsSystemWindows or ViewCompat listener).
- No Gradle builds while parallel agents work.

## Settings UI — owned by settings agent

Files: `ui/settings/**`, `res/layout/activity_settings.xml`,
`res/layout/activity_profile_edit.xml`, `res/layout/item_profile.xml`,
`res/layout/dialog_*.xml` (settings-owned), settings icons, strings_settings en/zh.

SettingsActivity:
- AppCompatActivity with back button, scrollable sections in CardGroup-like
  rounded containers (use shape drawables/colors or shared bg_input). Sections:
  Appearance (System/Light/Dark single-choice dialog; save `ThemeMode` via
  `container.preferences.themeMode = ...`; apply
  `AppCompatDelegate.setDefaultNightMode` and recreate if needed).
  API profiles: list with name, protocol, base URL, masked key status, default
  model; tap opens ProfileEditActivity; delete button with confirmation; note
  that keys are encrypted and backup disabled. Add API button opens a new
  ProfileEditActivity. Empty state explains adding an OpenAI-compatible endpoint.
  About/privacy section: local-first description, version name (BuildConfig),
  no telemetry. Do not add fake backup/export controls.
- Refresh list in onResume; use a RecyclerView or rebuilt LinearLayout.

ProfileEditActivity (extras `EXTRA_PROFILE_ID` optional):
- Fields: name, base URL, API key (password input; existing: hint
  "已保存，留空保持不变"/"Saved; leave blank to keep", never prefill), checkbox
  clear saved key, protocol selector (only implemented protocols; v0.1 has one,
  show read-only or dropdown with implemented), default model id, allow
  insecure HTTP checkbox with warning text. On save validate nonblank name and
  http/https URL; HTTP requires allowInsecureHttp checked. Build ApiProfile
  preserving id/createdAt/hasApiKey when editing. Call repo.saveProfile(profile,
  newApiKey = entered.ifBlank { null }, clearApiKey = clearChecked &&
  entered.isBlank()). If blank API key on new profile is allowed (warning shown),
  test connection will fail clearly. Save and finish on success; show inline
  error on failure.
- Buttons: Save; Test connection; Fetch models. For existing saved profile,
  test uses `getProfileForNetwork` overlaid with nonblank typed key/URL/headers,
  shows loading and result (latency/model count). Fetch models requires a saved
  profile; call modelClients.listModels and repo.saveFetchedModels; if default
  model blank and results nonempty, set first id via saveProfile; report count
  / mapped error. Never disable Save just to force a connection test. If editing
  has unsaved fields, either save first or test a temporary profile with the
  entered values and a blank id (network only). Capture exceptions safely.
- Strings_settings for all labels/errors en + zh-rCN. Handle IME insets so Save
  remains reachable. 48dp touch targets. No Gradle builds while parallel agents
  work.

## Lead integration
- After all agents finish: compile, fix interface mismatches, run unit tests,
  assemble APK, inspect lint/crash risks, update README/phase notes, deliver.
