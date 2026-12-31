#!/usr/bin/env python3
"""Static bottom-sheet and detail-disclosure source contract; no visual/device claim."""
import pathlib,sys,xml.etree.ElementTree as ET
root=pathlib.Path(sys.argv[1]) if len(sys.argv)>1 else pathlib.Path(__file__).resolve().parents[1]
res=root/'app/src/main/res'
src=root/'app/src/main/java/com/lightchat/app/ui'
ns='{http://schemas.android.com/apk/res/android}'
main=(src/'MainActivity.kt').read_text()
adapter=(src/'chat/ChatAdapter.kt').read_text()
failures=[]; count=0
def check(ok,description):
    global count
    count+=1
    if not ok: failures.append(description)
    print(('PASS ' if ok else 'FAIL ')+description)
def ids(path):
    return {x.get(ns+'id').split('/')[-1]:x for x in ET.parse(path).getroot().iter() if x.get(ns+'id')}
sheet=res/'drawable/chat_bg_model_sheet.xml'
check(sheet.exists() and any(x.get(ns+'topLeftRadius')=='28dp' and x.get(ns+'topRightRadius')=='28dp' for x in ET.parse(sheet).getroot().iter()),'native sheet top corner radius 28dp')
check('Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL' in main and 'ChatOptionsSheetRules.sheetWidthPx' in main and 'SOFT_INPUT_ADJUST_RESIZE' in main,'actual bottom-aligned capped resizable dialog')
check('R.drawable.chat_bg_model_sheet' in main and 'R.style.ThemeOverlay_LightChat_ModelSheet' in main,'actual native sheet visual style')
check('R.drawable.chat_model_check_selector' in main and 'setCompoundDrawablesRelativeWithIntrinsicBounds' in main and 'minHeight = dp(48)' in main,'actual 48dp native choice row with check indicator')
check('viewModel.selectModel(' in main and 'viewModel.setSearchMode(' in main and 'viewModel.setThinkingLevel(' in main,'existing real model/search/thinking actions remain')
check(all(x in main for x in ['viewModel.saveGenerationParams(scope, intended, params, ::settle)','setSavePending(true)','SaveSheetEffect.DISMISS_CONFIRMED','SaveSheetEffect.RETAIN_FAILURE','viewModel.setSelectedModelVision','R.string.chat_open_settings','openSettings()']),'real generation save acknowledgement, vision/configure controls remain')
check('ChatOptionsSheetRules.isCurrent(' in main and 'ChatOptionsSheetRules.canApplyVision(' in main,'sheet uses actual owner/model selection guard')
m=ids(res/'layout/activity_main.xml')
check('chat_usage_toggle' in m and 'chat_usage_details' in m,'conversation usage has real expandable structure')
check('chat_usage_details' in m and m['chat_usage_details'].get(ns+'visibility')=='gone','conversation details hidden by default')
check('chat_context_usage' in m and 'chat_session_usage' in m,'existing full context/session labels retained')
check('conversationDetails.present(' in main and 'conversationDetails.toggle(' in main and 'ChatUsageFormatting.formatContextUsage(' in main and 'ChatUsageFormatting.formatSessionUsage(' in main,'conversation exact formatting and real disclosure')
assistant=ids(res/'layout/item_message_assistant.xml')
check('chat_assistant_details_toggle' in assistant and 'chat_assistant_usage' in assistant,'message usage toggle and exact existing usage text')
check(assistant['chat_assistant_usage'].get(ns+'visibility')=='gone','message raw usage hidden initially')
check('usageDetailsChoices.present(' in adapter and 'usageDetailsChoices.toggle(' in adapter and 'usageDetailsChoices.clear()' in adapter and 'ChatUsageFormatting.formatMessageUsage(' in adapter,'owner-bound usage toggles and exact existing formatter')
for qualifier in ['values','values-zh-rCN']:
    keys={x.get('name') for x in ET.parse(res/qualifier/'strings_chat.xml').getroot() if x.tag=='string'}
    check(set(['chat_usage_details_show','chat_usage_details_hide','chat_conversation_details_show','chat_conversation_details_hide','chat_model_selection_pending','chat_sheet_instant_choices']).issubset(keys),qualifier+' sheet and disclosure labels localized')
print(f'Static sheet/details assertions: {count-len(failures)}/{count} pass; {len(failures)} fail.')
if failures: sys.exit(1)
