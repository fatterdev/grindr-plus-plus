#!/bin/bash
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
timeout 20 "$ADB" connect "$S" >/dev/null 2>&1 || true
echo "=== android id"
$A shell 'settings get secure android_id'
echo "=== fingerprint"
$A shell 'getprop ro.build.fingerprint; getprop ro.product.model; getprop ro.product.device'
echo "=== gsf checkin state"
$A shell 'dumpsys package com.google.android.gsf | grep -iE "android_id|checkin" | head -5'
echo "=== play protect"
$A shell 'dumpsys package com.google.android.gms | grep -iE "uncertified|certified" | head -5'
