#!/usr/bin/env python3
"""Static native linkage only; not a device performance or rendering measurement."""
from pathlib import Path
import re
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[1]
base = root / "app/src/main"
java = base / "java/com/lightchat/app/ui"
adapter = (java / "chat/ChatAdapter.kt").read_text()
preview = (java / "chat/ReasoningPreviewSession.kt").read_text()
answer = (java / "chat/AnswerRenderSession.kt").read_text()
reader = (java / "chat/ChatReceivedTextReader.kt").read_text()
main = (java / "MainActivity.kt").read_text()
vm = (java / "chat/ChatViewModel.kt").read_text()
layout = ET.parse(base / "res/layout/item_message_assistant.xml").getroot()
ns = "{http://schemas.android.com/apk/res/android}"
ids = {element.get(ns + "id", "").split("/")[-1]: element for element in layout.iter() if element.get(ns + "id")}
checks = []
def check(label, result):
    checks.append(bool(result))
    print(("PASS " if result else "FAIL ") + label)

check("native assistant body and real reasoning view preserved",
      ids["chat_assistant_body"].tag.endswith("MarkdownView") and
      ids["chat_reasoning_text"].tag.endswith("ChatReasoningTextView"))
check("all four initially hidden actual preview labels and full-reader controls",
      all(ids[key].get(ns + "visibility") == "gone" for key in (
          "chat_reasoning_preview_notice", "chat_reasoning_full",
          "chat_answer_preview_notice", "chat_answer_full")))
check("reader buttons use existing accessible touch target style",
      all(ids[key].get("style") == "@style/Widget.LightChat.TextButton" for key in (
          "chat_reasoning_full", "chat_answer_full")))
check("no full-growing reasoning LRU; bound per holder with recycle/owner cleanup",
      "ReasoningCacheKey" not in adapter and "reasoningCache" not in adapter and
      "val reasoningPreview = ReasoningPreviewSession()" in adapter and
      "holder.reasoningPreview.clear()" in adapter and "holder.answerRender.clear()" in adapter)
check("actual VM proof carried into exact typed message and raw-length check",
      "liveReasoningPlainLength = state.liveReasoningPlainLength" in main and
      "ReasoningPlainHint(MessageHolderKey(target, streamingMessageId), liveReasoningPlainLength)" in adapter and
      "hint?.owner == owner && hint.receivedChars == raw.length" in preview and
      "liveReasoningPlainLength" in vm)
check("real selection hold and append/native bounded replacement, no fabricated reasoning",
      "holdSelection = holder.reasoningText.hasSelection()" in adapter and
      "holder.reasoningText.append(change.suffix)" in adapter and
      "holder.reasoningText.text = preview.text" in adapter and
      "message.reasoningContent.orEmpty()" in adapter)
check("reasoning initially folded, active through whitespace, with explicit per-message choice",
      "explicit ?: false" in preview and "row.streaming && row.message.content.isBlank()" in adapter and
      "ReasoningDisclosureRules.hasReasoning(row.message.reasoningContent.orEmpty())" in adapter and
      "ReasoningDisclosureRules.expanded(reasoningChoices[row.key], row.streaming, row.message.content)" in adapter)
check("structured fragments use existing actual sanitizer and bounded input",
      "MAX_STRUCTURED_REASONING_INPUT_CHARS = 4096" in preview and
      "ReasoningSanitizer.parse(window.source, window.sanitizeStreaming)" in preview and
      "ReasoningDisplayLabels.tool(context, tool, fragment)" in adapter)
check("ordinary answer and source report linked to the same window; giant inline input bounded",
      "MAX_INLINE_ANSWER_CHARS = 32_768" in answer and "SearchSources.parse(raw)" in answer and
      "boundedTextPrefix(raw, MAX_INLINE_ANSWER_CHARS)" in answer and
      "holder.answerRender.update(row.key, message.content)" in adapter and
      "holder.body.setOwnedMarkdown(ticket.markdownOwner, answer.markdown, streaming = row.streaming && !answer.limited)" in adapter and
      "bindSources(holder, answer, row.key, ticket, context)" in adapter and
      "val sources = answer.sources" in adapter and "SearchSourceLinks.render(context, answer)" in adapter and
      "answer.report" in adapter and "boundedTextPrefix(parsed.body, MAX_INLINE_ANSWER_CHARS)" in answer)
check("explicit limitation and full reader are real exact owner actions",
      all(x in adapter for x in ("chat_reasoning_preview_leading", "chat_reasoning_preview_latest",
          "chat_reasoning_preview_held", "chat_answer_preview_limited", "answer.receivedChars",
          "callbacks.onReadReceivedText(row.target, message, reasoning = true)",
          "callbacks.onReadReceivedText(row.target, message, reasoning = false)")) and
      "val live = currentMessage(target, message.id) ?: return" in main and
      "val raw = if (reasoning) live.reasoningContent.orEmpty() else live.content" in main)
check("full display preparation is off UI thread, real display sanitizer, no raw fallback",
      "Dispatchers.Default.limitedParallelism(1)" in reader and "withContext(READER_WORKER)" in reader and
      "ReasoningSanitizer.parse(raw, streaming = live || terminalIncomplete)" in reader and
      "ReasoningTextPages(display)" in reader and
      "ReasoningDisplayLabels.tool(host, tool, terminalIncomplete)" in reader)
check("only a bounded page enters native widget; user can copy page or eligible full snapshot",
      "REASONING_PAGE_CHARS = 8192" in preview and "REASONING_WHOLE_COPY_CHARS = 128_000" in preview and
      "val page = snapshotPages.page(index) ?: return" in reader and "text.text = page" in reader and
      "pages?.page(pageIndex)?.let(copyText)" in reader and "pages?.wholeCopy()?.let(copyText)" in reader)
check("no giant clipboard write, actual failure and TEMP sensitive flag retained",
      "live.content.length > REASONING_WHOLE_COPY_CHARS" in main and
      "text.length > REASONING_WHOLE_COPY_CHARS" in main and
      "ClipDescription.EXTRA_IS_SENSITIVE" in main and "clipboard.setPrimaryClip(clip)" in main and
      "chat_received_copy_failed" in main and
      "setTextIsSelectable(owner.target !is ChatTarget.Temporary)" in reader)
check("reader invalidated on rendered target/message change, background, destroy, no saved state",
      "reader.owner.target != state.activeTarget" in main and
      "state.messages.none { it.id == reader.owner.messageId }" in main and
      "ownerCurrent = { currentMessage(owner.target, owner.messageId) != null }" in main and
      "override fun onStop(owner: LifecycleOwner) = close()" in reader and
      "override fun onDestroy(owner: LifecycleOwner) = close()" in reader and
      "job?.cancel()" in reader and "pages = null" in reader and "text.text = \"\"" in reader and
      "setSaveFromParentEnabled(false)" in reader and "ChatLifecyclePolicy.onStop(isChangingConfigurations)" in main)
check("actual interrupted/failed/cancelled partial, no false completion or persistence claim",
      "ReasoningDisclosureRules.terminalPartial(" in adapter and
      all(x in preview for x in ("MessageStatus.INTERRUPTED", "MessageStatus.FAILED", "MessageStatus.CANCELLED")) and
      "chat_status_with_partial" in adapter)
keys_by_locale = []
for locale in ("values", "values-zh-rCN"):
    file = base / "res" / locale / "strings_received_viewer.xml"
    items = {el.get("name"): el.text or "" for el in ET.parse(file).getroot().findall("string")}
    keys_by_locale.append(items)
    refs = set(re.findall(r"R\.string\.(chat_received_[a-z_]+|chat_reasoning_preview_[a-z]+|chat_answer_preview_limited|chat_status_with_partial|chat_reasoning_full|chat_answer_full|chat_reasoning_tool_fragment)", adapter + reader + main + (java/"chat/ReasoningDisplayLabels.kt").read_text()))
    refs |= {"chat_reasoning_full", "chat_answer_full"}
    check(locale + " complete localized real controls/counts",
          refs <= items.keys() and all("%1$d" in items[key] for key in (
              "chat_reasoning_preview_leading", "chat_reasoning_preview_latest", "chat_reasoning_preview_held",
              "chat_answer_preview_limited", "chat_received_page")) and
          "%2$d" in items["chat_received_page"] and "%1$s" in items["chat_status_with_partial"])
check("language resource names and placeholders match",
      keys_by_locale[0].keys() == keys_by_locale[1].keys() and
      all(re.findall(r"%[1-9]\$[ds]", keys_by_locale[0][k]) ==
          re.findall(r"%[1-9]\$[ds]", keys_by_locale[1][k]) for k in keys_by_locale[0]))

print(f"{sum(checks)}/{len(checks)} actual native received text linkage checks pass; {len(checks)-sum(checks)} fail")
raise SystemExit(0 if all(checks) else 1)

