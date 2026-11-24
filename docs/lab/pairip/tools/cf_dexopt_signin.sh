#!/bin/bash
# Boot the 8-vCPU guest, precompile GMS/Play Store, then retry Sign in.
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
T=/home/fabio/lab/pairip-195444/tools
R=/home/fabio/lab/pairip-195444/results
OUT="$R/dexopt_signin_$(date +%Y%m%d_%H%M%S).log"
{
  echo "=== wait $(date -Is)"
  bash "$T/cf_wait.sh"
  bash "$T/cf_wait_boot.sh"
  timeout 30 "$ADB" -s "$S" root || true
  sleep 2
  timeout 120 "$ADB" -s "$S" wait-for-device || true
  echo "=== data space"
  $A shell 'df -h /data | tail -1'
  echo "=== compile GMS $(date -Is)"
  timeout 3600 $A shell 'pm compile -m speed-profile -f com.google.android.gms' 2>&1 | tail -3
  echo "=== compile vending $(date -Is)"
  timeout 3600 $A shell 'pm compile -m speed-profile -f com.android.vending' 2>&1 | tail -3
  echo "=== compile gsf $(date -Is)"
  timeout 1800 $A shell 'pm compile -m speed-profile -f com.google.android.gsf' 2>&1 | tail -3
  echo "=== dexopt state"
  $A shell 'dumpsys package com.google.android.gms | grep -A2 "Dexopt state" | head -6'
  echo "=== net"
  $A shell 'ping -c1 -W3 8.8.8.8 2>&1 | tail -1; ping -c1 -W3 accounts.google.com 2>&1 | tail -1'
  echo "=== start Play Store $(date -Is)"
  $A shell 'svc power stayon true; input keyevent 224; sleep 1; wm dismiss-keyguard 2>/dev/null; echo on'
  $A shell 'am start -n com.android.vending/com.android.vending.AssetBrowserActivity >/dev/null 2>&1; echo started'
  sleep 25
  $A shell 'dumpsys window 2>/dev/null | grep -E "mCurrentFocus" | head -1'
  $A exec-out screencap -p > "$R/ui_8cpu_1.png" 2>/dev/null || true
  echo "=== tap sign in"
  $A shell 'input tap 360 909; echo tapped'
  sleep 45
  $A shell 'dumpsys window 2>/dev/null | grep -E "mCurrentFocus" | head -1'
  $A exec-out screencap -p > "$R/ui_8cpu_2.png" 2>/dev/null || true
  echo "=== done $(date -Is)"
} 2>&1 | tee "$OUT"
