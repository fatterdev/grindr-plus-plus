#!/bin/bash
# Fresh-userdata GApps install for the PairIP 195444 lab (Cuttlefish arm64).
# Order matters: GSF as SYSTEM only (never user+system), Play Store as user app,
# then the stock app with installer spoof, then reboot.
# Lab-only: targets the :6520 transport exclusively.
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
G=/home/fabio/gapps/system
APK=/home/fabio/lab/pairip-195444/apk195444

timeout 20 "$ADB" connect "$S" >/dev/null 2>&1 || true
timeout 30 "$ADB" -s "$S" root || true
sleep 2
timeout 120 "$ADB" -s "$S" wait-for-device || true
echo "=== boot"
$A shell getprop sys.boot_completed | tr -d '\r'
$A shell id | tr -d '\r'

echo "=== remount"
$A remount 2>&1 | tail -5 || true
$A shell 'mount -o remount,rw /system_ext 2>/dev/null; mount -o remount,rw /product 2>/dev/null; echo remounted'

echo "=== GSF system only"
$A shell 'mkdir -p /system_ext/priv-app/GoogleServicesFramework /system_ext/etc/permissions; rm -rf /system_ext/priv-app/GoogleServicesFramework/*'
$A push "$G/system_ext/priv-app/GoogleServicesFramework/GoogleServicesFramework.apk" /system_ext/priv-app/GoogleServicesFramework/
$A push "$G/system_ext/etc/permissions/privapp-permissions-google-system_ext.xml" /system_ext/etc/permissions/
$A shell 'chown -R root:root /system_ext/priv-app/GoogleServicesFramework /system_ext/etc/permissions 2>/dev/null; restorecon -RF /system_ext/priv-app/GoogleServicesFramework /system_ext/etc/permissions 2>/dev/null; echo gsf_done'
$A shell 'ls -l /system_ext/priv-app/GoogleServicesFramework/ /system_ext/etc/permissions/privapp-permissions-google-system_ext.xml'

echo "=== Play Store (user app)"
timeout 1800 $A install -r "$G/product/priv-app/Phonesky/Phonesky.apk" 2>&1 | tail -3

echo "=== stock app (installer spoof)"
timeout 1800 $A install-multiple -r -i com.android.vending --user 0 \
  "$APK/base.apk" "$APK/split_config.arm64_v8a.apk" \
  "$APK/split_config.it.apk" "$APK/split_config.xxhdpi.apk" 2>&1 | tail -3

echo "=== state"
$A shell 'pm list packages | grep -E "vending|gsf|grindrapp"'
$A shell 'dumpsys package com.grindrapp.android | grep -iE "CHECK_LICENSE|installerPackageName|firstInstallTime" | head -8'
$A shell 'dumpsys package com.android.vending | grep -B1 -A6 "LicensingService" | head -20'

echo "=== reboot"
$A reboot || true
echo "=== install phase done $(date -Is)"
