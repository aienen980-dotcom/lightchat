#!/usr/bin/env python3
"""Static native wait/IME/save/real draw linkage assertions, not a device timing claim."""
import pathlib,sys,xml.etree.ElementTree as ET
root=pathlib.Path(sys.argv[1]) if len(sys.argv)>1 else pathlib.Path(__file__).resolve().parents[1]
src=root/'app/src/main/java/com/lightchat/app'
res=root/'app/src/main/res'
ns='{http://schemas.android.com/apk/res/android}'
main=(src/'ui/MainActivity.kt').read_text()
adapter=(src/'ui/chat/ChatAdapter.kt').read_text()
render=(src/'markdown/MarkdownView.kt').read_text()
reasoning=(src/'ui/chat/ChatReasoningTextView.kt').read_text()
layout=ET.parse(res/'layout/activity_main.xml').getroot()
assistant=ET.parse(res/'layout/item_message_assistant.xml').getroot()
def byid(tree,id):
    return next((el for el in tree.iter() if el.get(ns+'id')=='@+id/'+id),None)
def section(s,start,end):
    return s[s.index(start):s.index(end,s.index(start)+len(start))]
checks=[]
def check(ok,desc):
    checks.append(bool(ok))
    print(('PASS ' if ok else 'FAIL ')+desc)
wait=byid(assistant,'chat_assistant_waiting_pill')
progress=byid(assistant,'chat_assistant_waiting_dots')
label=byid(assistant,'chat_assistant_waiting_label')
dots=(src/'ui/chat/TypingDotsView.kt').read_text()
host=section(adapter,'private fun canHostWaitingPill','override fun getItemCount')
status=section(main,'private fun renderOrdinaryRunStatus','private fun renderWaiting(')
check(wait is not None and wait.get(ns+'visibility')=='gone' and progress in list(wait.iter())
      and label in list(wait.iter()) and all(t in host for t in ('Role.ASSISTANT','content.isBlank()',
      'reasoningContent.isNullOrBlank()', 'MessageStatus.PENDING', 'MessageStatus.STREAMING'))
      and all(t in status for t in ('runUi.firstDraftPhase','chat_run_saving_first','chat_run_phase_queued','otherGeneration.visibility')),
      'real empty assistant row hosts dots and pre-row draft save and queue states have separate feedback')
check(progress is not None and progress.tag.endswith('.TypingDotsView') and progress.get(ns+'layout_width')=='32dp'
      and progress.get(ns+'layout_height')=='20dp' and progress.get(ns+'importantForAccessibility')=='no'
      and label.tag=='TextView' and 'holder.waitingLabel.text = ' in adapter
      and byid(layout,'chat_other_generation').get(ns+'accessibilityLiveRegion')=='polite',
      'bounded decorative dots, readable elapsed label and accessible phase feedback')
render_wait=section(main,'private fun renderWaiting(','private fun usageOwner')
check('waitingMotion.present(state, projection)' in render_wait and all(s in render_wait for s in
      ['ChatWaitPhase.SAVING','ChatWaitPhase.QUEUED','ChatWaitPhase.PREPARING','ChatWaitPhase.SEARCHING','ChatWaitPhase.FIRST_RESPONSE'])
      and 'renderWaiting(state, runUi)' in main,'real authoritative waiting phases are rendered')
check(all(t in dots for t in ('ValueAnimator.areAnimatorsEnabled()', '!isShown', 'windowVisibility != VISIBLE',
      'onVisibilityChanged(changedView: View', 'onDetachedFromWindow()', 'animator?.cancel()'))
      and 'Lifecycle.State.STARTED' in render_wait and '!drawerOpen' in render_wait
      and 'adapter.setWaiting(null, null)' in section(main,'override fun onStop()','override fun onWindowFocusChanged'),
      'reduced motion, parent visibility and lifecycle stop native waiting animation')
send=section(main,'private fun sendCurrentInput()','private fun showKeyboard()')
check(send.index('val accepted = viewModel.send(')<send.index('if (!accepted) return')<send.index('composerCollapse.acknowledged')<send.index('hideKeyboard()')
      and 'renderWaiting(viewModel.state.value)' in send and 'input.setText(' not in send,
      'only actually accepted synchronous send hides IME; no draft clearing and waiting starts immediately')
check('sendButton.setOnClickListener { sendCurrentInput() }' in main and 'EditorInfo.IME_ACTION_SEND' in main
      and 'currentState.generationSaving || latest.generationSaving' in send,'button and IME same owner-aware admission with save gate')
collapse=section(main,'private fun renderComposerCollapse','private fun renderPendingAttachments')
check('composerCollapse.compact(state, viewModel.composerDraft.value)' in collapse and 'input.maxLines = lines' in collapse
      and 'composerCollapse.userFocused()' in main and 'stillDisplayed = renderedComposerToken == token' in send,
      'compact only exact current draft, real revision/owner controller, focus expands')
stop=section(main,'stopButton.setOnClickListener','attachButton.setOnClickListener')
check(stop.index('OrdinaryRunScreenRules.stopScope')<stop.index('waitingMotion.stopped')<stop.index('renderWaiting(viewModel.state.value)')
      and 'viewModel.cancelFirstDraft' in stop and 'viewModel.stop(scope.target, scope.run)' in stop,
      'exact visible stop suppresses waiting without affecting other run')
check('ChatRowProjection.update(rows, target, messages, branchInfo, streamingMessageId, busy)' in adapter and
      all(s in adapter for s in ['notifyItemRangeChanged(change.start, change.count)','notifyItemRangeInserted(change.start, change.count)','ChatRowChange.Reset -> notifyDataSetChanged()']),
      'actual adapter consumes precise row projection')
check(render.count('MarkdownBlockReuse.retainedPrefixLength(')==2 and
      'reuseGrowingTail = streaming && update.incremental && !update.resetViews' in render and
      'if (update.resetViews) clearBoundViews()' in render and
      'holders[index].bind(blocks[index], wantCursor, reuseGrowingTail)' in render,
      'actual top-level and nested quote holder reuse, owner clear and full mutable-tail bind')
check(byid(assistant,'chat_reasoning_text').tag=='com.lightchat.app.ui.chat.ChatReasoningTextView' and
      'super.onDraw(canvas)\n        onPresentationDraw?.invoke()' in reasoning and
      'super.dispatchDraw(canvas)\n        onPresentationDraw?.invoke()' in render,
      'real reasoning draw and body draw traversal; never a pre-draw timing claim')
check(all(s in adapter for s in ['holder.presentationRevision === revision','rows.getOrNull(holder.bindingAdapterPosition) == row',
      'view.isAttachedToWindow && view.isShown','view.getGlobalVisibleRect(Rect())','callbacks.canObservePresentation',
      'observe(PresentationStage.BIND)','observe(PresentationStage.DRAW)']) and
      all(s in section(main,'override fun canObservePresentation','private fun showEditMessageDialog') for s in
      ['drawerOverlay.visibility == View.VISIBLE','Lifecycle.State.RESUMED','latest.activeTarget != target',
       'latest.streamingMessageId != message.id','RunStopControl.CANCELLING','viewModel.onLatencyPresentation(message.id, target, answer, drawn)']),
      'actual exact holder row revision, visible scope, different first bind/draw hooks')
check('view.alpha = 0.85f' in adapter and 'setDuration(120L)' in adapter and
      'observe(PresentationStage.BIND) && ValueAnimator.areAnimatorsEnabled()' in adapter and
      'stopPresentationMotion(holder.body)' in adapter and 'holder.body.onPresentationDraw = null' in adapter,
      'no artificial writing delay, short legible first bind fade and owner/detach cleanup')
check('ChatUsageFormatting.hasMessageUsage(message.usage)' in adapter and
      'if (usageUi.expanded) ChatUsageFormatting.formatMessageUsage' in adapter,
      'folded technical data avoids building unused per-token formatter output')
for q in ['values','values-zh-rCN']:
    strings=ET.parse(res/q/'strings_chat.xml').getroot()
    keys=[el.get('name') for el in strings]
    check(all(keys.count(k)==1 for k in ['chat_wait_preparing','chat_wait_first_response','chat_wait_searching','chat_generation_saving','chat_generation_save_failed','chat_next_context_usage']),
          q+' waiting/save/context localized once')
print(f'{sum(checks)}/{len(checks)} actual native source linkage checks pass; {len(checks)-sum(checks)} fail')
if not all(checks):sys.exit(1)
