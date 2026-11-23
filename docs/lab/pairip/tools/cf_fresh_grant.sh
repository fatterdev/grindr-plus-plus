#!/bin/bash
# After the GApps reboot: reinstall the stock app so CHECK_LICENSE is granted,
# then start it and capture the licensing bind outcome.
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
APK=/home/fabio/lab/pairip-195444/apk195444

timeout 20 "$ADB" connect "$S" >/dev/null 2>&1 || true
timeout 30 "$ADB" -s "$S" root || true
sleep 2
timeout 120 "$ADB" -s "$S" wait-for-device || true
echo "=== boot"
$A shell getprop sys.boot_completed | tr -d '\r'
$A shell 'service check package' | tr -d '\r'

echo "=== packages before"
$A shell 'pm list packages | grep -E "vending|gsf|grindrapp"'

echo "=== reinstall stock (installer spoof)"
timeout 1800 $A install-multiple -r -i com.android.vending --user 0 \
  "$APK/base.apk" "$APK/split_config.arm64_v8a.apk" \
  "$APK/split_config.it.apk" "$APK/split_config.xxhdpi.apk" 2>&1 | tail -3

echo "=== CHECK_LICENSE"
$A shell 'dumpsys package com.grindrapp.android | grep -iE "CHECK_LICENSE|installerPackageName" | head -6'
$A shell 'dumpsys package com.android.vending | grep -B1 -A6 "LicensingService" | head -20'

echo "=== start app"
$A logcat -c 2>/dev/null || true
$A shell am force-stop com.grindrapp.android
timeout 300 $A shell am start -W -n com.grindrapp.android/.HomeActivityOriginal 2>&1 | tail -6
sleep 30

echo "=== pid"
$A shell pidof com.grindrapp.android || echo notrunning

echo "=== license log"
$A logcat -d 2>/dev/null | grep -iE "LicenseClient|licensing|vending|GmsCore|GooglePlayServices|AndroidRuntime" | tail -60

echo "=== crash buffer"
$A logcat -d -b crash 2>/dev/null | tail -40

echo "=== done $(date -Is)"
