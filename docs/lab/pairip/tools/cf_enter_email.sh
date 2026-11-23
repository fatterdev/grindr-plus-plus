#!/bin/bash
# Enter the lab Google account email on the GMS sign-in page.
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
R=/home/fabio/lab/pairip-195444/results
SEC=/mnt/c/Users/fabio/AppData/Local/Temp/opencode/grindr-secrets.txt
EMAIL=$(grep -m1 '^user:' "$SEC" | sed 's/^user:[[:space:]]*//' | tr -d '\r')
echo "email_len=${#EMAIL}"
timeout 20 "$ADB" connect "$S" >/dev/null 2>&1 || true
$A shell 'input tap 360 632; echo tapped_field'
sleep 3
$A shell "input text '$EMAIL'; echo typed"
sleep 3
$A shell 'input tap 590 1113; echo tapped_next'
sleep 20
$A shell 'dumpsys window 2>/dev/null | grep -E "mCurrentFocus" | head -1'
$A exec-out screencap -p > "$R/ui_after_email.png" 2>/dev/null || true
ls -l "$R/ui_after_email.png"
