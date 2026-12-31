#!/usr/bin/env python3
"""Static linkage check for an actual memory privacy drawer entry, not a UI runtime proof."""
import pathlib,xml.etree.ElementTree as ET,sys
root=pathlib.Path(sys.argv[1]) if len(sys.argv)>1 else pathlib.Path(__file__).resolve().parents[1]
ns='{http://schemas.android.com/apk/res/android}'
layout=ET.parse(root/'app/src/main/res/layout/activity_main.xml').getroot()
elements={x.get(ns+'id').split('/')[-1]:x for x in layout.iter() if x.get(ns+'id')}
entry=elements.get('chat_drawer_memory_privacy')
drawer=elements['chat_drawer_panel']
source=(root/'app/src/main/java/com/lightchat/app/ui/MainActivity.kt').read_text()
count=0;fail=0
def test(ok,msg):
    global count,fail
    count+=1
    if not ok: fail+=1
    print(('PASS ' if ok else 'FAIL ')+msg)
test(entry is not None and entry in list(drawer.iter()),'memory control in real drawer')
test(entry is not None and entry.get(ns+'minHeight')=='@dimen/lc_touch_target','drawer control 48dp')
test('memoryPrivacyEntry.visibility = if (state.loaded && !mode.temporary)' in source,'visible only when actual loaded non-temporary')
test('if (!latest.loaded || latest.activeTarget is ChatTarget.Temporary) return@setOnClickListener' in source,'latest loaded non-temporary action guard')
test('MemoryPrivacyDialog.show(' in source and '.container.memoryPrivacy' in source,'real shared privacy controller and dialog')
test('memoryPrivacyEntry.setOnClickListener' in source,'real button listener')
for q in ['values','values-zh-rCN']:
    strings={x.get('name') for x in ET.parse(root/'app/src/main/res'/q/'strings_chat.xml').getroot()}
    test('chat_memory_privacy' in strings,q+' localized privacy entry')
print(f'{count-fail}/{count} static linkage checks pass; {fail} fail')
if fail:sys.exit(1)
