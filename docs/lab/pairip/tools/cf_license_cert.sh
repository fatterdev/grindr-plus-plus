#!/bin/bash
# Wait for the certification propagation, reinstall 195444, retest license.
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
APK=/home/fabio/lab/pairip-195444/apk195444
R=/home/fabio/lab/pairip-195444/results
OUT="$R/license_cert_$(date +%Y%m%d_%H%M%S).log"
{
  timeout 20 "$ADB" connect "$S" >/dev/null 2>&1 || true
  echo "=== wait 300s for certification $(date -Is)"
  sleep 300
  echo "=== certification log"
  $A shell 'logcat -d 2>/dev/null | grep -iE "uncertified|certified|device certification" | tail -15'
  echo "=== reinstall 195444"
  timeout 1800 $A install-multiple -r -i com.android.vending --user 0 \
    "$APK/base.apk" "$APK/split_config.arm64_v8a.apk" \
    "$APK/split_config.it.apk" "$APK/split_config.xxhdpi.apk" 2>&1 | tail -3
  $A shell 'dumpsys package com.grindrapp.android | grep -E "versionCode|installerPackageName|CHECK_LICENSE" | head -4'
  echo "=== start + license $(date -Is)"
  $A shell 'am force-stop com.grindrapp.android'
  $A logcat -c 2>/dev/null || true
  $A shell 'svc power stayon true; input keyevent 224' 2>/dev/null || true
  timeout 300 $A shell am start -W -n com.grindrapp.android/.HomeActivityOriginal 2>&1 | tail -4
  for i in 1 2 3 4; do
    sleep 15
    echo "--- t=$((i*15))s pid=$($A shell pidof com.grindrapp.android | tr -d '\r')"
    $A shell 'logcat -d 2>/dev/null | grep -iE "LicenseClient|License check|LicenseActivity" | tail -5'
  done
  echo "=== final"
  $A shell 'pidof com.grindrapp.android || echo NOTRUNNING'
  $A shell 'logcat -d 2>/dev/null | grep -iE "LicenseClient|licensing|LicenseCheck|LicenseActivity" | tail -20'
  echo "=== done $(date -Is)"
} 2>&1 | tee "$OUT"
