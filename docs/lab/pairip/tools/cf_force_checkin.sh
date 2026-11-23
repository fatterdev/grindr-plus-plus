#!/bin/bash
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
timeout 20 "$ADB" connect "$S" >/dev/null 2>&1 || true
echo "=== gsf services"
$A shell 'dumpsys package com.google.android.gsf 2>/dev/null | grep -iE "Service|checkin" | grep -iE "checkin|gtalk|Service" | head -20'
echo "=== gms checkin"
$A shell 'dumpsys package com.google.android.gms 2>/dev/null | grep -iE "checkin" | head -10'
echo "=== start gsf checkin"
$A shell 'am startservice -n com.google.android.gsf/.checkin.CheckinService 2>&1 | tail -3'
echo "=== start gms checkin"
$A shell 'am startservice -n com.google.android.gms/.checkin.CheckinService 2>&1 | tail -3'
