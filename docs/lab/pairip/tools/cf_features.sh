#!/bin/bash
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
timeout 20 "$ADB" connect "$S" >/dev/null 2>&1 || true
echo "=== device features"
$A shell 'pm list features 2>/dev/null | grep -iE "camera|microphone|telephony|bluetooth|location|gps|vulkan|opengl" | head -20'
echo "=== all features count"
$A shell 'pm list features 2>/dev/null | wc -l'
