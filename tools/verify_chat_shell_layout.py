#!/usr/bin/env python3
"""Static chat-shell source contract. This is NOT Android rendering or device verification."""
import pathlib,sys,xml.etree.ElementTree as ET,re,math
ROOT=pathlib.Path(sys.argv[1]) if len(sys.argv)>1 else pathlib.Path(__file__).resolve().parents[1]
RES=ROOT/'app/src/main/res'
JAVA=ROOT/'app/src/main/java/com/lightchat/app/ui/MainActivity.kt'
ANDROID='{http://schemas.android.com/apk/res/android}'
BASE_IDS={
  "activity_main.xml": [
    "chat_attach_button",
    "chat_banner",
    "chat_banner_action",
    "chat_banner_close",
    "chat_banner_text",
    "chat_composer",
    "chat_context_usage",
    "chat_conversation_list",
    "chat_drawer_close",
    "chat_drawer_empty",
    "chat_drawer_new_chat",
    "chat_drawer_overlay",
    "chat_drawer_panel",
    "chat_drawer_run_limit",
    "chat_drawer_scrim",
    "chat_drawer_settings",
    "chat_drawer_temporary_chat",
    "chat_drawer_title",
    "chat_empty_privacy_description",
    "chat_empty_state",
    "chat_empty_title",
    "chat_input",
    "chat_main",
    "chat_menu_button",
    "chat_message_list",
    "chat_model_name",
    "chat_new_button",
    "chat_model_picker",
    "chat_thinking_button",
    "chat_options_row",
    "chat_other_generation",
    "chat_pending_row",
    "chat_pending_scroll",
    "chat_root",
    "chat_send_button",
    "chat_session_usage",
    "chat_settings_button",
    "chat_starter_1",
    "chat_starter_2",
    "chat_starter_3",
    "chat_stop_button",
    "chat_temporary_end",
    "chat_temporary_panel",
    "chat_temporary_text_only",
    "chat_title",
    "chat_top_bar",
    "chat_usage_row"
  ],
  "item_message_user.xml": [
    "chat_user_actions",
    "chat_user_attachments",
    "chat_user_branch",
    "chat_user_branch_next",
    "chat_user_branch_position",
    "chat_user_branch_prev",
    "chat_user_copy",
    "chat_user_edit",
    "chat_user_status",
    "chat_user_text"
  ],
  "item_message_assistant.xml": [
    "chat_assistant_actions",
    "chat_assistant_body",
    "chat_assistant_branch",
    "chat_assistant_branch_next",
    "chat_assistant_branch_position",
    "chat_assistant_branch_prev",
    "chat_assistant_copy",
    "chat_assistant_regenerate",
    "chat_assistant_retry",
    "chat_assistant_sources",
    "chat_assistant_sources_chevron",
    "chat_assistant_sources_header",
    "chat_assistant_sources_label",
    "chat_assistant_sources_list",
    "chat_assistant_status",
    "chat_assistant_usage",
    "chat_reasoning_chevron",
    "chat_reasoning_header",
    "chat_reasoning_label",
    "chat_reasoning_text"
  ],
  "item_pending_attachment.xml": [
    "chat_pending_name",
    "chat_pending_remove",
    "chat_pending_thumb"
  ]
}
failures=[]
count=0
def check(ok,name):
    global count
    count+=1
    if not ok: failures.append(name);print('FAIL',name)
    else: print('PASS',name)
def attr(node,name,default=None): return node.get(ANDROID+name,default) if node is not None else default
def ids(root): return {attr(n,'id').split('/')[-1]:n for n in root.iter() if attr(n,'id')}
def in_tree(node,name): return node is not None and name in ids(node)
layouts={name:ET.parse(RES/'layout'/name).getroot() for name in BASE_IDS}
for file,expected in BASE_IDS.items():
    found=[attr(n,'id').split('/')[-1] for n in layouts[file].iter() if attr(n,'id')]
    check(set(expected).issubset(found),file+': required shell IDs present')
    check(len(found)==len(set(found)),file+': unique IDs')
root=layouts['activity_main.xml']; indexed=ids(root); composer=indexed['chat_composer']; card=indexed.get('chat_composer_card')
check(attr(root,'background')=='@color/lc_chat_canvas','distinct chat canvas')
check(attr(composer,'orientation')=='vertical','composer safe outer vertical container')
check(card is not None and attr(card,'background')=='@drawable/chat_bg_composer_card' and in_tree(composer,'chat_composer_card'),'rounded composer card')
check(all(in_tree(card,n) for n in ['chat_input','chat_attach_button','chat_options_row','chat_send_button','chat_stop_button','chat_pending_scroll','chat_pending_row']),'card contains all real input/attachment/model/send/stop actions')
actions=indexed.get('chat_composer_actions')
check(attr(actions,'orientation')=='horizontal' and all(in_tree(actions,n) for n in ['chat_attach_button','chat_options_row','chat_send_button','chat_stop_button']),'bottom actions single real horizontal strip')
input=indexed['chat_input']
check(attr(input,'layout_width')=='match_parent' and attr(input,'layout_weight') is None and attr(input,'background')=='@android:color/transparent','input full-width, no nested border')
check('textMultiLine' in attr(input,'inputType','') and attr(input,'maxLines')=='6' and attr(input,'importantForAutofill')=='no','real multiline input, bounded lines, privacy')
options=indexed['chat_options_row']
picker=indexed['chat_model_picker']
check(attr(picker,'minHeight')=='@dimen/lc_touch_target' and attr(picker,'layout_weight')=='1'
      and in_tree(indexed['chat_top_bar'],'chat_model_picker') and all(
      in_tree(actions,n) and all(attr(indexed[n],a)=='@dimen/lc_touch_target' for a in ('layout_width','layout_height'))
      for n in ('chat_options_row','chat_thinking_button')), 'weighted toolbar selector and two 48dp composer controls')
check(all(in_tree(picker,n) and attr(indexed[n],'singleLine')=='true' and attr(indexed[n],'ellipsize')=='end'
          for n in ('chat_title','chat_model_name')), 'long titles and model names ellipsize independently')
top_actions = ['chat_menu_button','chat_new_button','chat_settings_button']
check(all(attr(indexed[n],'background')=='@drawable/chat_bg_toolbar_action' and
          indexed[n].get('style')=='@style/Widget.LightChat.IconButton' and attr(indexed[n],'contentDescription')
          for n in top_actions),'all toolbar actions retain standard target size and accessible names')
press = ET.parse(RES/'drawable/chat_bg_toolbar_action.xml').getroot()
check(press.tag=='ripple' and len(press)==1 and attr(press[0],'id')=='@android:id/mask' and
      attr(press[0].find('shape'),'shape')=='oval','toolbar shows round feedback only on interaction')
check(attr(picker,'layout_marginStart')=='@dimen/lc_touch_target' and
      attr(indexed['chat_menu_button'],'layout_marginEnd')==attr(indexed['chat_settings_button'],'layout_marginStart')=='@dimen/lc_toolbar_action_gap',
      'balance start and end action widths around the title')
check(in_tree(indexed['chat_empty_state'],'chat_welcome_glyph') and attr(indexed['chat_empty_title'],'text')=='@string/chat_welcome_title','independent welcome without removing starter actions')
check(all(in_tree(indexed['chat_empty_state'],n) for n in ['chat_starter_1','chat_starter_2','chat_starter_3','chat_empty_privacy_description']),'starter/privacy content preserved')
for n in ['chat_attach_button','chat_send_button','chat_stop_button']:
    check(attr(indexed[n],'layout_width')=='@dimen/lc_touch_target' and attr(indexed[n],'layout_height')=='@dimen/lc_touch_target',n+' explicit 48dp touch size')
check(attr(ids(layouts['item_pending_attachment.xml'])['chat_pending_remove'],'layout_width')=='@dimen/lc_touch_target' and attr(ids(layouts['item_pending_attachment.xml'])['chat_pending_remove'],'layout_height')=='@dimen/lc_touch_target','pending removal 48dp')
user=ids(layouts['item_message_user.xml'])['chat_user_text']
check(attr(user,'textSize')=='16sp' and attr(user,'textIsSelectable')=='true','comfortable and selectable user text')
check(attr(ids(layouts['item_message_assistant.xml'])['chat_assistant_body'],'layout_width')=='match_parent','native assistant markdown body preserved')
for name in ['chat_bg_composer_card','chat_bg_model_pill','chat_bg_round_control','ic_chat_welcome']:
    path=RES/'drawable'/(name+'.xml')
    check(path.exists() and ET.parse(path).getroot() is not None,name+' valid native drawable')
def colors(qualifier):
    return {x.get('name'):x.text.strip() for x in ET.parse(RES/qualifier/'colors.xml').getroot() if x.tag=='color'}
for qualifier in ['values','values-night']:
    palette=colors(qualifier);keys=['lc_chat_canvas','lc_chat_card','lc_chat_subtle','lc_chat_outline']
    check(all(k in palette for k in keys),qualifier+' chat palette parity')
    def linear(x): return x/12.92 if x<=0.04045 else ((x+0.055)/1.055)**2.4
    def luminance(hexstr):
        xs=[int(hexstr[i:i+2],16)/255 for i in (1,3,5)]
        return sum(v*linear(x) for v,x in zip([.2126,.7152,.0722],xs))
    def ratio(a,b):
        a,b=sorted([luminance(a),luminance(b)]);return (b+.05)/(a+.05)
    for surface in ['lc_chat_canvas','lc_chat_card','lc_chat_subtle']:
        for fg in ['lc_text','lc_text_secondary','lc_control']:
            check(surface in palette and fg in palette and ratio(palette[surface],palette[fg])>=4.5,
                qualifier+': '+fg+' on '+surface+' >=4.5')
for qualifier in ['values','values-zh-rCN']:
    strings={x.get('name'):x.text for x in ET.parse(RES/qualifier/'strings_chat.xml').getroot() if x.tag=='string'}
    check(all(strings.get(k) for k in ['chat_welcome_title','chat_options_summary','chat_thinking_button_cd','chat_model_select']),qualifier+' new text localized')
source=JAVA.read_text()
check('R.string.chat_welcome_title' in source and 'R.string.chat_temporary_title' in source,'actual welcome and temp mode branch')
check(all(s in source for s in ('modelName.text = model','state.selectedModelLabel','modelPicker.isEnabled = optionsRow.isEnabled',
    'if (optionsRow.isEnabled) optionsRow.performClick()', 'optionsRow.contentDescription = chatOptionsSummary(state, name)',
    'val name = state.selectedModelLabel', 'R.string.chat_search_live_sources, state.liveSourceCount, name',
    'R.string.chat_options_summary', 'searchModeLabel(state.searchMode)', 'thinkingButton.contentDescription',
    'R.string.chat_thinking_button_cd')), 'real model switching plus model, search and reasoning accessible labels')
check('WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()' in source and 'maxOf(bars.bottom, ime.bottom)' in source,'preserve real window/IME union')
print(f'Static XML/source assertions: {count-len(failures)}/{count} pass; {len(failures)} fail.')
if failures: sys.exit(1)
