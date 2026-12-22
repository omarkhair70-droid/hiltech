#!/usr/bin/env bash
set -euo pipefail

package=com.hiltech.android
report_dir=build/reports/phase5-asset-android
mkdir -p "$report_dir"
adb shell am force-stop "$package"
adb shell am start -W -n "$package/.WarehouseQuickScanEvidenceActivity"

dump_ui() {
  adb shell uiautomator dump /sdcard/hiltech-phase5-quick-scan.xml >/dev/null
  adb shell cat /sdcard/hiltech-phase5-quick-scan.xml | tr -d '\r'
}
position_input() {
  python3 -c '
import re, sys
from xml.etree import ElementTree as ET
root=ET.fromstring(sys.stdin.read())
# Match the complete field label, never the explanatory text above it.
label=sys.argv[1]
parent={c:p for p in root.iter() for c in p}
for n in root.iter("node"):
    if label not in (n.get("text"),n.get("hint"),n.get("content-desc")): continue
    field=n
    while field is not None and field.get("class")!="android.widget.EditText":
        field=parent.get(field)
    # A detached label may be a sibling of the edit control.
    if field is None:
        field=n
    if field.get("enabled")!="true": continue
    x1,y1,x2,y2=map(int,re.findall(r"\d+",field.get("bounds")))
    if x2>x1 and y2>y1:
        print((x1+x2)//2,(y1+y2)//2)
        sys.exit(0)
sys.exit(1)
' "$1"
}
position_clickable_exact() {
  python3 -c '
import re, sys
from xml.etree import ElementTree as ET
root=ET.fromstring(sys.stdin.read())
parent={child:p for p in root.iter() for child in p}
for node in root.iter("node"):
    if node.attrib.get("text")==sys.argv[1] and node.attrib.get("enabled")=="true":
        current=node
        while current is not None:
            if current.attrib.get("clickable")=="true" and current.attrib.get("enabled")=="true":
                x1,y1,x2,y2=map(int,re.findall(r"\d+",current.attrib["bounds"]))
                print((x1+x2)//2,(y1+y2)//2)
                sys.exit(0)
            current=parent.get(current)
sys.exit(1)
' "$1"
}
wait_for_text() {
  local expected="$1" xml
  for ((attempt=0; attempt<20; attempt++)); do
    xml="$(dump_ui || true)"
    if [[ "$xml" == *"$expected"* ]]; then printf '%s' "$xml"; return 0; fi
    # Compose semantics expose only the visible part of the long native
    # Warehouse workspace. Keep verifying actual result text while traversing
    # the viewport; a synthetic receipt alone is not sufficient evidence.
    adb shell input swipe 540 1840 540 1080 280 >/dev/null
    sleep 1
  done
  printf 'Missing evidence: %s\n%s\n' "$expected" "$xml" >&2
  return 1
}
fill_input() {
  local expected="$1" value="$2" xy x y xml ime
  for ((attempt=0; attempt<20; attempt++)); do
    xml="$(dump_ui || true)"
    xy="$(printf '%s' "$xml" | position_input "$expected" 2>/dev/null || true)"
    if [[ -n "$xy" ]]; then
      read -r x y <<< "$xy"
      adb shell input tap "$x" "$y"
      sleep 1
      adb shell input text "$value"
      xml="$(dump_ui)"
      if [[ "$xml" != *"text=\"$value\""* ]]; then
        printf 'Input did not receive the exact expected value: %s\n' "$expected" >&2
        return 1
      fi
      # On a hardware-keyboard emulator BACK exits the activity if the IME is hidden.
      ime="$(adb shell dumpsys input_method)"
      if [[ "$ime" == *'mInputShown=true'* || "$ime" == *'mIsInputViewShown=true'* ]]; then
        adb shell input keyevent KEYCODE_BACK
        sleep 1
      fi
      return 0
    fi
    adb shell input swipe 500 1700 500 650 300
    sleep 1
  done
  printf 'Missing field: %s\n%s\n' "$expected" "$xml" >&2
  return 1
}
tap_exact() {
  local expected="$1" xy x y xml
  for ((attempt=0; attempt<20; attempt++)); do
    xml="$(dump_ui || true)"
    xy="$(printf '%s' "$xml" | position_clickable_exact "$expected" 2>/dev/null || true)"
    if [[ -n "$xy" ]]; then
      read -r x y <<< "$xy"
      adb shell input tap "$x" "$y"
      sleep 1
      return 0
    fi
    adb shell input swipe 500 1700 500 650 300
    sleep 1
  done
  printf 'Missing control: %s\n%s\n' "$expected" "$xml" >&2
  return 1
}

wait_for_text 'SYNTH-QUICK-SCAN-READY' >/dev/null
fill_input 'AssetTag / كود الأصل' 'synthetic-current-tag'
tap_exact 'حل AssetTag / Resolve AssetTag'
wait_for_text 'SYNTH-QUICK-SCAN-TAG-RECEIPT' >/dev/null
wait_for_text 'SYNTH-PASSPORT' >/dev/null
wait_for_text 'Asset canonical · 11111111-2222-4333-8444-555555555555' >/dev/null
adb exec-out screencap -p > "$report_dir/android-quick-scan-tag.png"

fill_input 'Asset search / بحث الأصل' 'SYNTH-PASSPORT'
tap_exact 'بحث Asset / Search Asset'
wait_for_text 'SYNTH-QUICK-SCAN-ASSET-SEARCH-RECEIPT' >/dev/null
wait_for_text 'Scan/search canonical match · PASS' >/dev/null
adb exec-out screencap -p > "$report_dir/android-quick-scan-asset-match.png"

fill_input 'Stock code / part number' 'SYNTH-PART-01'
tap_exact 'بحث Stock / Search Stock'
wait_for_text 'SYNTH-QUICK-SCAN-STOCK-SEARCH-RECEIPT' >/dev/null
wait_for_text 'SYNTH-STOCK-01' >/dev/null
wait_for_text 'Supplier barcode mapping · unavailable' >/dev/null
adb exec-out screencap -p > "$report_dir/android-quick-scan-stock.png"

test -s "$report_dir/android-quick-scan-tag.png"
test -s "$report_dir/android-quick-scan-asset-match.png"
test -s "$report_dir/android-quick-scan-stock.png"
echo 'HILTECH_PHASE5_ANDROID_QUICK_SCAN_PASS synthetic=true asset_tag=PASS same_object=PASS stock_code_part=PASS no_barcode_invention=PASS'
