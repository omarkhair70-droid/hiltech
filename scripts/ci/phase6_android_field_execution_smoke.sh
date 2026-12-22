#!/usr/bin/env bash
set -euo pipefail

PKG=com.hiltech.android
ACTIVITY="$PKG/.AssignedWorkEvidenceActivity"
REPORT_DIR=build/reports/phase6-slice02
APK="$(find apps/androidApp/build/outputs/apk/debug -name '*-debug.apk' | head -n 1)"
test -n "$APK"
mkdir -p "$REPORT_DIR"
display_size="$(adb shell wm size | tr -d '\r' | awk -F': ' 'NF == 2 { size = $2 } END { print size }')"
[[ "$display_size" =~ ^([1-9][0-9]*)x([1-9][0-9]*)$ ]]
display_width="${BASH_REMATCH[1]}"
display_height="${BASH_REMATCH[2]}"

if [[ "${1:-}" == "--cycle-connectivity" ]]; then
  # This option operates on an isolated emulator and restores its radio settings.
  test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
  wifi_before="$(adb shell settings get global wifi_on | tr -d '\r')"
  mobile_before="$(adb shell settings get global mobile_data | tr -d '\r')"
  [[ "$wifi_before" =~ ^[01]$ && "$mobile_before" =~ ^[01]$ ]]
fi

adb install -r "$APK" >/dev/null
adb shell pm clear "$PKG" >/dev/null

if [[ "${1:-}" == "--cycle-connectivity" ]]; then
  wait_for_radios () {
    local expected_wifi="$1" expected_mobile="$2" current_wifi current_mobile attempt
    for attempt in {1..15}; do
      current_wifi="$(adb shell settings get global wifi_on | tr -d '\r')"
      current_mobile="$(adb shell settings get global mobile_data | tr -d '\r')"
      if [[ "$current_wifi" == "$expected_wifi" && "$current_mobile" == "$expected_mobile" ]]; then
        return 0
      fi
      sleep 1
    done
    echo "The emulator did not reach the requested Wi-Fi and mobile data state."
    return 1
  }
  restore_radios () {
    case "$wifi_before" in 0) adb shell svc wifi disable ;; 1) adb shell svc wifi enable ;; esac
    case "$mobile_before" in 0) adb shell svc data disable ;; 1) adb shell svc data enable ;; esac
  }
  trap restore_radios EXIT
  adb shell svc wifi disable
  adb shell svc data disable
  wait_for_radios 0 0
fi

dump_ui () {
  adb shell uiautomator dump /sdcard/hiltech-phase6-field.xml >/dev/null
  adb shell cat /sdcard/hiltech-phase6-field.xml | tr -d '\r'
}

scroll_field_page () {
  local center="$((display_width / 2))"
  adb shell input swipe "$center" "$((display_height * 80 / 100))" "$center" "$((display_height * 30 / 100))" 300 >/dev/null
}

scroll_until_text () {
  local target="$1"
  local started
  started="$(date +%s)"
  while true; do
    local xml
    xml="$(dump_ui || true)"
    if [[ "$xml" == *"$target"* ]]; then
      return 0
    fi
    if [ $(($(date +%s) - started)) -gt 40 ]; then
      echo "Missing native UI marker: $target"
      echo "$xml"
      adb logcat -d -t 400 | grep -iE "FATAL EXCEPTION|hiltech|field command" || true
      exit 1
    fi
    scroll_field_page
    sleep 1
  done
}

tap_visible_text () {
  local target="$1"
  local xml
  xml="$(dump_ui)"
  local coords
  coords="$(printf '%s' "$xml" | python3 -c '
import re,sys,xml.etree.ElementTree as ET
target=sys.argv[1]
root=ET.fromstring(sys.stdin.read())
for node in root.iter():
    if target in node.attrib.get("text","") or target in node.attrib.get("content-desc",""):
        b=node.attrib.get("bounds","")
        m=re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]",b)
        if m:
            x1,y1,x2,y2=map(int,m.groups())
            print((x1+x2)//2, (y1+y2)//2)
            sys.exit(0)
sys.exit("Target not clickable/visible: "+target)
' "$target")"
  read -r x y <<< "$coords"
  adb shell input tap "$x" "$y"
}

# The integrated Shell now renders Field/Today as an actor-scoped workspace.
# Explicitly click the existing workspace and WorkOrder card, never bypass
# the application's permission / source checks to expose the action.
open_field_workorder () {
  local target started xml coords
  for target in "شغلي اليوم" "WO-2026-010"; do
    started="$(date +%s)"
    while true; do
      xml="$(dump_ui || true)"
      coords="$(printf '%s' "$xml" | python3 scripts/ci/android_uiautomator_clickable_center.py "$target" 2>/dev/null || true)"
      if [ -n "$coords" ]; then
        adb shell input tap $coords >/dev/null
        sleep 2
        break
      fi
      if [ $(($(date +%s) - started)) -ge 45 ]; then
        echo "Missing clickable Field workspace/WorkOrder: $target"
        echo "$xml"
        exit 1
      fi
      scroll_field_page || true
      sleep 1
    done
  done
}

adb shell am force-stop "$PKG"
adb shell am start -W -n "$ACTIVITY" --es mode field-command-start >/tmp/hiltech-phase6-field-start.txt
open_field_workorder
scroll_until_text "حفظ بدء العمل"
tap_visible_text "حفظ بدء العمل"
scroll_until_text "محفوظة على الجهاز بانتظار تأكيد الخادم."
adb exec-out screencap -p > "$REPORT_DIR/android-field-command-local-pending.png"
test -s "$REPORT_DIR/android-field-command-local-pending.png"

# Force-stop destroys all in-memory Compose state. The actual Room queue is reopened.
adb shell am force-stop "$PKG"
adb shell am start -W -n "$ACTIVITY" --es mode field-command-persisted >/tmp/hiltech-phase6-field-restart.txt
open_field_workorder
scroll_until_text "محفوظة على الجهاز بانتظار تأكيد الخادم."
if [[ "$(dump_ui)" == *"حفظ بدء العمل"* ]]; then
  echo "An unresolved command must hide the duplicate Start action."
  exit 1
fi
adb exec-out screencap -p > "$REPORT_DIR/android-field-command-process-restart.png"
test -s "$REPORT_DIR/android-field-command-process-restart.png"

if [[ "${1:-}" == "--cycle-connectivity" ]]; then
  restore_radios
  wait_for_radios "$wifi_before" "$mobile_before"
  trap - EXIT
  scroll_until_text "محفوظة على الجهاز بانتظار تأكيد الخادم."
  echo "HILTECH_FIELD_RADIO_CYCLE_PASS pending_intent_preserved=PASS"
fi

echo "HILTECH_PHASE6_SLICE02_NATIVE_INTENT_PASS queued=PASS room_process_restart=PASS duplicate_button_absent=PASS server_ack_not_faked=PASS"
