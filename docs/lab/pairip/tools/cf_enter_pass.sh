#!/bin/bash
# Enter the lab GApps account password and submit.
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
R=/home/fabio/lab/pairip-195444/results
SEC=/mnt/c/Users/fabio/AppData/Local/Temp/opencode/grindr-secrets.txt
LAST=$(grep -m1 '^lab gapps account:' "$SEC" | sed 's/^lab gapps account:[[:space:]]*//' | tr -d '\r')
PASS=$(echo "$LAST" | cut -d'/' -f2- | sed 's/^[[:space:]]*//' | tr -d '\r')
echo "pass_len=${#PASS}"
timeout 20 "$ADB" connect "$S" >/dev/null 2>&1 || true
$A shell 'input tap 360 537; echo field'
sleep 2
$A shell "input text '$PASS'; echo typed"
sleep 2
$A shell 'input tap 590 1113; echo next'
sleep 25
$A shell 'dumpsys window 2>/dev/null | grep -E "mCurrentFocus" | head -1'
$A exec-out screencap -p > "$R/ui_after_pass.png" 2>/dev/null || true
ls -l "$R/ui_after_pass.png"
