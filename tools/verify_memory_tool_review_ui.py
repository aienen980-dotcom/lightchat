#!/usr/bin/env python3
"""Static native model-memory consent and proposal-review linkage; no device or provider claim."""
import pathlib,sys,xml.etree.ElementTree as ET
root=pathlib.Path(sys.argv[1]) if len(sys.argv)>1 else pathlib.Path(__file__).resolve().parents[1]
src=root/'app/src/main/java/com/lightchat/app'
res=root/'app/src/main/res'
ns='{http://schemas.android.com/apk/res/android}'
dialog=(src/'ui/settings/MemoryPrivacyDialog.kt').read_text()
rules=(src/'ui/settings/MemoryToolUiRules.kt').read_text()
review=(src/'ui/settings/MemoryProposalReviewDialog.kt').read_text()
review_rules=(src/'ui/settings/MemoryProposalReviewRules.kt').read_text()
main=(src/'ui/MainActivity.kt').read_text()
memory=(src/'ui/settings/MemoryActivity.kt').read_text()
layout=ET.parse(res/'layout/activity_memory.xml').getroot()
checks=[]
def check(ok,desc):
    checks.append(bool(ok))
    print(('PASS ' if ok else 'FAIL ')+desc)
def strings(qual,file):
    return {x.get('name'):x.text for x in ET.parse(res/qual/file).getroot() if x.get('name')}
check(all(x in dialog for x in ['privacy.setGlobalEnabled(enabled)','privacy.setConversationEnabled(conversation.id, enabled)',
    'privacy.armSensitive(','privacy.revokeSensitive(conversation.id)']),
    'original automatic read and sensitive one-shot controls still use actual controller')
check('privacy.conversationToolsEnabled(target.id)' in dialog and 'privacy.draftToolsEnabled(scope.draftToken)' in dialog and
      'tools.isChecked = toolUi?.configured == true' in dialog,
    'checkbox projects confirmed local conversation/draft setting, not tool advertisement')
check('MemoryToolUiRules.sameVisibleScope' in dialog and 'MemoryToolUiRules.capture(initial)' in dialog and
      'latest.activeTarget is ChatTarget.Temporary' not in rules and 'state.activeTarget is ChatTarget.Temporary' in rules,
    'initial ordinary scope and latest scope guards')
check('SEARCH_NOT_OFF' not in rules and 'state.searchMode != SearchMode.OFF' in dialog and
      all(x in rules for x in ['support == false','support == null',
    'OrdinaryRunScreenRules.present(latest).composerBusy','latest.generationSaving','!globalRead || !localRead','recipient(latest) == null']) and
      'setSearchMode(' not in dialog and 'setSearchMode(' not in rules,
    'search/read/model compatibility and busy gating without silently changing search')
check('toolsConfirmation(latest(), saving) == expected' in dialog and 'expected.recipient.originLabel()' in dialog and
      'toolsConfirmation(current, false) != expected' in dialog and 'R.string.memory_tools_confirm_title' in dialog,
    'explicit user confirmation binds and rechecks actual recipient/model/scope')
check('privacy.setConversationToolsEnabled(' in dialog and 'privacy.setDraftToolsEnabled(' in dialog and
      'if (scope.target is ChatTarget.Persisted) withContext(Dispatchers.IO)' in dialog and
      'scope.draftToken, enabled, current.searchMode' in dialog,
    'actual persisted IO vs exact-token draft toggle')
check('configured && !saving' in rules and 'retryDisable.setOnClickListener' in dialog and
      'recordOffReceipt(target.id, result)' in dialog and 'needsOffRetry' in dialog and
      'tools.isEnabled = toolUi != null && !retryOff' in dialog,
    'busy permission narrowing, failed OFF retry and no false persistent success')
check('states = viewModel.state' in main and 'distinctUntilChanged().collect' in dialog and
      'refreshJob?.cancel()' in dialog and 'dialog.setOnDismissListener' in dialog,
    'live scoped dialog refresh observes only permission facts and cancels on dismiss')
entry=next((x for x in layout.iter() if x.get(ns+'id')=='@+id/memoryProposals'),None)
check(entry is not None and entry.get(ns+'minHeight')=='@dimen/lc_touch_target' and
      'R.id.memoryProposals' in memory and 'MemoryProposalReviewDialog.show(' in memory and
      'container.memoryProposals' in memory and 'onApplied = { browser.refresh() }' in memory,
    'real 48dp separate proposal entry in memory manager; actual applied memory refresh')
check('openProposals = {' in main and 'visible.loaded && visible.activeTarget !is ChatTarget.Temporary' in main and
      '.container.memoryProposals' in main and 'openProposals?.let' in dialog,
    'real proposal entry from normal memory privacy dialog, never TEMP')
check('ListView(host)' in review and ': BaseAdapter()' in review and 'repository.page(after, size = 50)' in review and
      'session.acceptLoad(ticket, page)' in review and 'page.busy ->' in review and 'page.failed ->' in review,
    'bounded native recycled list and real busy/failed/page-generation handling')
check('items.boundItem(rowView)' in review and 'page.items.getOrNull(position) == bound' in review and
      'shown.items.none { it == item }' in review_rules and 'pending != ticket' in review_rules,
    'exact bound item and review ticket prevent stale/double approval')
check(all(x in review for x in ['item.sourceMessageId','item.sourceQuote','item.receipt','item.targetMemoryId',
    'item.targetVersion','item.targetContent','item.conversationId','R.string.memory_proposal_terminal_body']) and
      'if (item.state == MemoryProposalState.PENDING_REVIEW)' in review,
    'actual source quotation, opaque receipt, conversation scope, target/version, terminal body suppression')
check('MemoryProposalPolicy.activeAt(' in review_rules and 'MemoryProposalState.PENDING_REVIEW' in review_rules and
      'item.targetContent.isNullOrBlank()' in review_rules and 'item.minimumSensitivity.ordinal' in review_rules,
    'only valid pending proposals can approve; no target/sensitivity downgrade')
check('R.string.memory_proposal_confirm_approve' in review and 'R.string.memory_proposal_confirm_reject' in review and
      'actions.sensitivityChoices' in review and 'session.beginReview(item, action, sensitivity' in review and
      'repository.approve(ticket.id, requireNotNull(ticket.sensitivity))' in review and 'repository.reject(ticket.id)' in review,
    'actual user confirmation selects classification and calls distinct repository actions')
check('session.completeReview(ticket, result)' in review and 'if (settled == MemoryProposalReviewResult.APPLIED) onApplied()' in review and
      'MemoryProposalReviewResult.STALE -> R.string.memory_proposal_result_stale' in review and
      'MemoryProposalReviewResult.ALREADY_REVIEWED' in review and 'MemoryProposalReviewResult.BUSY' in review and
      'MemoryProposalReviewResult.FAILED' in review and 'MemoryProposalReviewResult.DENIED' in review and
      'MemoryStatus.ACTIVE' not in review and 'repo.save(' not in review,
    'only actual transaction result reports approval; no direct ACTIVE/manual save, precise errors and reload')
for q in ['values','values-zh-rCN']:
    t=strings(q,'strings_memory_tools.xml')
    p=strings(q,'strings_memory_proposals.xml')
    text=t['memory_tools_explanation']
    check(all(k in t for k in ['memory_tools_status_unknown','memory_tools_confirm_message','memory_tools_disable_failed',
        'memory_tools_draft_on']) and all(part in text for part in ['NORMAL','PERSONAL','SENSITIVE']) and
        all(k in p for k in ['memory_proposal_pending','memory_proposal_stale','memory_proposal_receipt','memory_proposal_sensitivity',
        'memory_proposal_result_applied','memory_proposal_result_failed']),q+' truthful scope/classification/unknown support/review result labels')
    all_names=[]
    for file in (res/q).glob('strings*.xml'):
        all_names.extend(x.get('name') for x in ET.parse(file).getroot() if x.get('name'))
    check(len(all_names)==len(set(all_names)),q+' unique actual string resource names')
print(f'{sum(checks)}/{len(checks)} actual native memory tool/review linkage checks pass; {len(checks)-sum(checks)} fail')
if not all(checks):sys.exit(1)
