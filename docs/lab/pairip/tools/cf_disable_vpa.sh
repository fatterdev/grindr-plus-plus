#!/bin/bash
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
R=/home/fabio/lab/pairip-195444/results
timeout 20 "$ADB" connect "$S" >/dev/null 2>&1 || true
echo "=== crash"
$A shell 'logcat -d -b crash 2>/dev/null | grep -E "FATAL|Process:|Caused by|at com.google.android.finsky" | tail -25'
echo "=== disable VpaService"
$A shell 'pm disable-user --user 0 com.android.vending/com.google.android.finsky.setup.VpaService 2>&1 | tail -2'
echo "=== restart Play Store"
$A shell 'am force-stop com.android.vending; sleep 1; am start -n com.android.vending/com.android.vending.AssetBrowserActivity >/dev/null 2>&1; echo started'
sleep 25
$A shell 'dumpsys window 2>/dev/null | grep -E "mCurrentFocus" | head -1'
$A shell 'pidof com.android.vending || echo notrunning'
$A exec-out screencap -p > "$R/ui_play_vpa.png" 2>/dev/null || true
ls -l "$R/ui_play_vpa.png"
