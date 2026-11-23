#!/bin/bash
# Enter the P30 Pro screen-lock PIN for the passkey unlock step.
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
R=/home/fabio/lab/pairip-195444/results
SEC=/mnt/c/Users/fabio/AppData/Local/Temp/opencode/grindr-secrets.txt
PIN=$(grep -m1 '^pin p30 pro:' "$SEC" | sed 's/^pin p30 pro:[[:space:]]*//' | tr -d '\r')
echo "pin_len=${#PIN}"
timeout 20 "$ADB" connect "$S" >/dev/null 2>&1 || true
$A shell 'input tap 360 837; echo field'
sleep 2
$A shell "input text '$PIN'; echo typed"
sleep 2
$A shell 'input tap 590 1113; echo submit'
sleep 25
$A shell 'dumpsys window 2>/dev/null | grep -E "mCurrentFocus" | head -1'
$A exec-out screencap -p > "$R/ui_after_pin.png" 2>/dev/null || true
ls -l "$R/ui_after_pin.png"
