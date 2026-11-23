#!/bin/bash
# After moving Phonesky to a priv-app: verify privileges, unlock, start it.
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
T=/home/fabio/lab/pairip-195444/tools
R=/home/fabio/lab/pairip-195444/results
OUT="$R/vending_priv_$(date +%Y%m%d_%H%M%S).log"
{
  echo "=== wait $(date -Is)"
  bash "$T/cf_wait.sh"
  bash "$T/cf_wait_boot.sh"
  timeout 30 "$ADB" -s "$S" root || true
  sleep 2
  timeout 120 "$ADB" -s "$S" wait-for-device || true
  echo "=== vending package"
  $A shell 'pm path com.android.vending'
  $A shell 'dumpsys package com.android.vending | grep -E "codePath=|pkgFlags=|privatePkgFlags=|MANAGE_USERS|READ_GSERVICES|User 0:" | head -12'
  echo "=== unlock"
  $A shell 'wm dismiss-keyguard 2>&1; input keyevent 82; input swipe 360 1000 360 300; echo unlocked'
  sleep 3
  echo "=== start Play Store"
  $A logcat -c 2>/dev/null || true
  $A shell am force-stop com.android.vending
  timeout 180 $A shell am start -W -n com.android.vending/com.android.vending.AssetBrowserActivity 2>&1 | tail -6
  sleep 25
  echo "=== pid"
  $A shell pidof com.android.vending || echo VENDING_NOTRUNNING
  echo "=== crash"
  $A logcat -d 2>/dev/null | grep -iE "AndroidRuntime|Finsky|Permission Denial|MANAGE_USERS" | tail -25
  echo "=== screenshot"
  $A exec-out screencap -p > "$R/ui_vending.png" 2>/dev/null || true
  ls -l "$R/ui_vending.png" 2>/dev/null
  echo "=== done $(date -Is)"
} 2>&1 | tee "$OUT"
