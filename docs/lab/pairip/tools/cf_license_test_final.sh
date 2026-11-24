#!/bin/bash
# Test the stock app's license check with the Play Store priv-app running and
# no account signed in. Captures the exact LicenseClient outcome.
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
R=/home/fabio/lab/pairip-195444/results
timeout 20 "$ADB" connect "$S" >/dev/null 2>&1 || true
echo "=== force-stop + start $(date -Is)"
$A shell 'am force-stop com.grindrapp.android'
$A logcat -c 2>/dev/null || true
$A shell 'svc power stayon true; input keyevent 224' 2>/dev/null || true
timeout 300 $A shell am start -W -n com.grindrapp.android/.HomeActivityOriginal 2>&1 | tail -5
for i in 1 2 3 4 5 6; do
  sleep 15
  echo "--- t=$((i*15))s pid=$($A shell pidof com.grindrapp.android | tr -d '\r')"
  $A shell 'logcat -d 2>/dev/null | grep -iE "LicenseClient|License check|licensing service|LicenseCheckException|paywall" | tail -8'
done
echo "=== final pid"
$A shell pidof com.grindrapp.android || echo NOTRUNNING
echo "=== full license log"
$A shell 'logcat -d 2>/dev/null | grep -iE "LicenseClient|licensing|LicenseCheck|paywall|AndroidRuntime" | tail -40'
echo "=== done $(date -Is)"
