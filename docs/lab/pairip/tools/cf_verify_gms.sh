#!/bin/bash
# After the GMS reboot: verify GMS + legacy gservices authority, then test
# the Play Store and the stock app's license bind.
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
T=/home/fabio/lab/pairip-195444/tools
R=/home/fabio/lab/pairip-195444/results
OUT="$R/gms_verify_$(date +%Y%m%d_%H%M%S).log"
{
  echo "=== wait transport $(date -Is)"
  bash "$T/cf_wait.sh"
  echo "=== wait boot $(date -Is)"
  bash "$T/cf_wait_boot.sh"
  timeout 30 "$ADB" -s "$S" root || true
  sleep 2
  timeout 120 "$ADB" -s "$S" wait-for-device || true
  echo "=== GMS package"
  $A shell 'pm path com.google.android.gms'
  $A shell 'dumpsys package com.google.android.gms | grep -E "codePath=|versionCode=|sharedUser=|User 0:" | head -6'
  echo "=== gservices authority"
  $A shell 'pm dump com.google.android.gms 2>/dev/null | grep -B2 -A3 "com.google.android.gsf.gservices" | head -20'
  echo "=== Play Store start"
  $A logcat -c 2>/dev/null || true
  $A shell am force-stop com.android.vending
  timeout 180 $A shell am start -W -n com.android.vending/com.android.vending.AssetBrowserActivity 2>&1 | tail -6
  sleep 25
  $A shell pidof com.android.vending || echo VENDING_NOTRUNNING
  echo "=== vending log"
  $A logcat -d 2>/dev/null | grep -iE "vending|Finsky|GmsCore|gsf|AndroidRuntime" | tail -40
  echo "=== Grindr license test"
  $A logcat -c 2>/dev/null || true
  $A shell am force-stop com.grindrapp.android
  timeout 300 $A shell am start -W -n com.grindrapp.android/.HomeActivityOriginal 2>&1 | tail -6
  sleep 50
  echo "=== grindr pid"
  $A shell pidof com.grindrapp.android || echo GRINDR_NOTRUNNING
  echo "=== license log"
  $A logcat -d 2>/dev/null | grep -iE "LicenseClient|licensing|vending|AndroidRuntime|pairip" | tail -50
  echo "=== done $(date -Is)"
} 2>&1 | tee "$OUT"
