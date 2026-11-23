#!/bin/bash
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
timeout 20 "$ADB" connect "$S" >/dev/null 2>&1 || true
echo "=== id"
$A shell 'id'
echo "=== gsf data"
$A shell 'ls -la /data/data/com.google.android.gsf/ 2>&1 | head -15'
$A shell 'ls -la /data/data/com.google.android.gsf/databases/ 2>&1 | head -10'
$A shell 'ls -la /data/data/com.google.android.gsf/shared_prefs/ 2>&1 | head -15'
echo "=== find db"
$A shell 'find /data -name "gservices.db" 2>/dev/null | head -5'
echo "=== checkin logs"
$A shell 'logcat -d 2>/dev/null | grep -iE "checkin|gsf.*id|android_id" | tail -15'
