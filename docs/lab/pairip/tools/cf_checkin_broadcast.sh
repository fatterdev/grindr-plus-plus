#!/bin/bash
# Trigger the GMS network checkin and re-check the Play page.
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
R=/home/fabio/lab/pairip-195444/results
timeout 20 "$ADB" connect "$S" >/dev/null 2>&1 || true
$A shell 'am broadcast -a com.google.android.gms.checkin.CHECKIN_NETWORK 2>&1 | tail -2'
$A shell 'am broadcast -a com.google.android.checkin.CHECKIN_COMPLETE 2>&1 | tail -2'
sleep 30
echo "=== checkin log"
$A shell 'logcat -d 2>/dev/null | grep -iE "checkin|Checkin" | tail -15'
echo "=== reopen page"
$A shell 'am start -a android.intent.action.VIEW -d "market://details?id=com.grindrapp.android" >/dev/null 2>&1; echo opened'
sleep 20
$A exec-out screencap -p > "$R/ui_after_checkin.png" 2>/dev/null || true
ls -l "$R/ui_after_checkin.png"
