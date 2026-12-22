#!/usr/bin/env bash
set -euo pipefail

package=com.hiltech.android
report_dir=build/reports/phase5-asset-android
apk="$(find apps/androidApp/build/outputs/apk/debug -name '*-debug.apk' -print -quit)"
test -n "$apk"
mkdir -p "$report_dir"
adb install -r "$apk" >/dev/null
adb shell am start -W -n "$package/.AssetLookupEvidenceActivity"

dump_ui() {
  adb shell uiautomator dump /sdcard/hiltech-phase5-asset.xml >/dev/null
  adb shell cat /sdcard/hiltech-phase5-asset.xml | tr -d '\r'
}

report_failure() {
  local status=$?
  trap - ERR
  printf 'Asset lookup smoke failed with exit %s; capturing the current synthetic UI.\n' "$status" >&2
  dump_ui > "$report_dir/android-asset-lookup-failure.xml" || true
  cat "$report_dir/android-asset-lookup-failure.xml" >&2 || true
  adb exec-out screencap -p > "$report_dir/android-asset-lookup-failure.png" || true
  exit "$status"
}
trap report_failure ERR

wait_for_text() {
  local expected="$1" xml
  for ((attempt=0; attempt<15; attempt++)); do
    xml="$(dump_ui || true)"
    if [[ "$xml" == *"$expected"* ]]; then
      printf '%s' "$xml"
      return 0
    fi
    sleep 1
  done
  printf 'Expected text missing: %s\n%s\n' "$expected" "$xml" >&2
  return 1
}

submit_tag() {
  local position x y entered
  position="$(wait_for_text 'Scan or enter opaque tag code' | python3 -c '
import re
import sys
from xml.etree import ElementTree as ET

field = next(node for node in ET.fromstring(sys.stdin.read()).iter("node") if node.attrib.get("class") == "android.widget.EditText")
x1, y1, x2, y2 = map(int, re.findall(r"\d+", field.attrib["bounds"]))
print((x1+x2)//2, (y1+y2)//2)
')"
  read -r x y <<< "$position"
  adb shell input tap "$x" "$y"
  for ((attempt=0; attempt<3; attempt++)); do
    adb shell input keycombination KEYCODE_CTRL_LEFT KEYCODE_A
    adb shell input text "$1"
    entered="$(dump_ui || true)"
    if [[ "$entered" == *"text=\"$1\""* ]]; then
      adb shell input keyevent KEYCODE_ENTER
      return
    fi
  done
  printf 'Asset tag field did not contain the complete synthetic code.\n%s\n' "$entered" >&2
  return 1
}

submit_tag synthetic-current-tag
current="$(wait_for_text 'SYNTH-PASSPORT')"
# The shell starts in Arabic. UIAutomator only reports the visible viewport.
# Keep the original assertions and inspect the remainder of this same lookup.
for ((page=0; page<4; page++)); do
  if [[ "$current" == *'Calibration certificate on file'* ]]; then break; fi
  adb shell input swipe 540 1700 540 980 300
  sleep 1
  current+="$(dump_ui)"
done
[[ "$current" == *'SYNTH-ASSET-BIN'* &&
  ( "$current" == *'انتهت صلاحية المعايرة المطلوبة'* || "$current" == *'Required calibration has expired'* ) &&
  "$current" == *'Maintenance in progress'* && "$current" == *'Calibration certificate on file'* &&
  "$current" != *'Replace primary tag'* && "$current" != *'Acquisition'* ]]
adb exec-out screencap -p > "$report_dir/android-current-asset.png"
# Restore the input field before testing that a retired code clears the result.
for ((back=0; back<page; back++)); do
  adb shell input swipe 540 980 540 1700 300
  sleep 1
done
submit_tag synthetic-retired-tag
unavailable="$(wait_for_text 'Asset tag unavailable.')"
[[ "$unavailable" != *'SYNTH-PASSPORT'* ]]
adb exec-out screencap -p > "$report_dir/android-tag-unavailable.png"
echo 'HILTECH_PHASE5_ASSET_ANDROID_PASS synthetic=true scanner_enter=PASS passport=PASS availability=PASS unavailable=PASS previous_result_cleared=PASS'
