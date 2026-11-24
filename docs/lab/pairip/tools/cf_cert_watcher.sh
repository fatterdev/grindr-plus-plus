#!/bin/bash
# Periodic Play-certification watcher for the PairIP 195444 gate.
# Every ~25 min: test the license, inspect the Play page, and if the app
# becomes installable from Play, install it (creates the license record),
# downgrade back to 195444 and retest. Stops as soon as the license passes.
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
R=/home/fabio/lab/pairip-195444/results
APK=/home/fabio/lab/pairip-195444/apk195444
UI="$R/ui_watch.xml"
LOG="$R/cert_watcher_$(date +%Y%m%d_%H%M%S).log"
echo "log=$LOG"
exec > >(tee -a "$LOG") 2>&1

license_test() {
  $A shell 'am force-stop com.grindrapp.android' >/dev/null 2>&1 || true
  $A logcat -c 2>/dev/null || true
  timeout 120 "$ADB" -s "$S" shell am start -W -n com.grindrapp.android/.HomeActivityOriginal >/dev/null 2>&1 || true
  sleep 50
  local pid succ
  pid=$($A shell pidof com.grindrapp.android 2>/dev/null | tr -d '\r')
  succ=$($A shell 'logcat -d 2>/dev/null | grep -c "License check succeeded"' | tr -d '\r')
  echo "license pid=[$pid] success_lines=[$succ]"
  if [ -n "$pid" ] && [ "${succ:-0}" != "0" ]; then return 0; fi
  return 1
}

echo "=== watcher start $(date -Is)"
$A shell 'pm clear com.android.vending' 2>&1 | tail -1
sleep 5
for i in $(seq 1 12); do
  echo "=== iter $i $(date -Is)"
  if $A shell 'pm path com.grindrapp.android' 2>/dev/null | grep -q package; then
    if license_test; then echo "GATE_OPEN $(date -Is)"; exit 0; fi
  else
    echo "stock app not installed"
  fi

  $A shell 'am start -a android.intent.action.VIEW -d "market://details?id=com.grindrapp.android" >/dev/null 2>&1' || true
  sleep 15
  $A shell 'uiautomator dump /data/local/tmp/ui.xml >/dev/null 2>&1' || true
  $A pull /data/local/tmp/ui.xml "$UI" >/dev/null 2>&1 || true

  if grep -q "isn't compatible" "$UI" 2>/dev/null; then
    echo "play=INCOMPATIBLE"
  elif grep -q 'text="Install"' "$UI" 2>/dev/null; then
    echo "play=INSTALLABLE"
    COORD=$(python3 - "$UI" <<'PY'
import re, sys
try:
    x = open(sys.argv[1], encoding='utf-8', errors='ignore').read()
except Exception:
    raise SystemExit(0)
for m in re.finditer(r'<node[^>]*text="Install"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', x):
    a, b, c, d = map(int, m.groups())
    print((a + c) // 2, (b + d) // 2)
    break
PY
)
    if [ -n "${COORD:-}" ]; then
      echo "tap install at $COORD"
      $A shell "input tap $COORD" || true
      for j in $(seq 1 60); do
        sleep 30
        V=$($A shell 'dumpsys package com.grindrapp.android 2>/dev/null | grep -m1 versionName' | tr -d '\r')
        echo "install wait $j: $V"
        case "$V" in
          *195444*) ;;
          *versionName*) break ;;
        esac
      done
      $A shell 'am force-stop com.grindrapp.android' >/dev/null 2>&1 || true
      echo "=== downgrade to 195444 $(date -Is)"
      timeout 1800 $A install-multiple -r -d -i com.android.vending --user 0 \
        "$APK/base.apk" "$APK/split_config.arm64_v8a.apk" \
        "$APK/split_config.it.apk" "$APK/split_config.xxhdpi.apk" 2>&1 | tail -2
      if license_test; then echo "GATE_OPEN $(date -Is)"; exit 0; fi
    fi
  elif grep -q 'text="Uninstall"' "$UI" 2>/dev/null; then
    echo "play=INSTALLED -> pm uninstall for a clean Play install"
    $A shell 'pm uninstall com.grindrapp.android' 2>&1 | tail -1
  else
    echo "play=UNKNOWN"
  fi
  sleep 1500
done
echo "=== watcher end $(date -Is)"
