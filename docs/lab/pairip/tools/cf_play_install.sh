#!/bin/bash
# Remove the sideloaded stock app, open the Play page, capture the button.
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
R=/home/fabio/lab/pairip-195444/results
timeout 20 "$ADB" connect "$S" >/dev/null 2>&1 || true
echo "=== uninstall"
$A shell 'pm uninstall com.grindrapp.android 2>&1 | tail -1'
$A shell 'pm list packages | grep grindr || echo removed'
echo "=== open page"
$A shell 'am start -a android.intent.action.VIEW -d "market://details?id=com.grindrapp.android" >/dev/null 2>&1; echo opened'
sleep 20
$A shell 'dumpsys window 2>/dev/null | grep -E "mCurrentFocus" | head -1'
$A exec-out screencap -p > "$R/ui_play_install.png" 2>/dev/null || true
ls -l "$R/ui_play_install.png"
