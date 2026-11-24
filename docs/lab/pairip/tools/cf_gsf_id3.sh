#!/bin/bash
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
timeout 20 "$ADB" connect "$S" >/dev/null 2>&1 || true
echo "=== gms gservices db"
$A shell 'sqlite3 /data/data/com.google.android.gms/databases/gservices.db ".tables" 2>&1 | head -5'
$A shell 'sqlite3 /data/data/com.google.android.gms/databases/gservices.db "select name,value from main where name like \"%id%\" or name like \"%checkin%\" or name like \"%android%\";" 2>&1 | head -20'
echo "=== settings ids"
$A shell 'settings list secure | grep -iE "android_id|gsf|google" | head -10'
$A shell 'settings list global | grep -iE "device_provisioned|device_name" | head -5'
