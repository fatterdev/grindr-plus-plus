#!/bin/bash
# Push GSF as a system_ext priv-app (overlayfs), verify, reboot.
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
G=/home/fabio/gapps/system

timeout 20 "$ADB" connect "$S" >/dev/null 2>&1 || true
timeout 30 "$ADB" -s "$S" root || true
sleep 2
timeout 120 "$ADB" -s "$S" wait-for-device || true
echo "=== boot"
$A shell getprop sys.boot_completed | tr -d '\r'

echo "=== remount"
$A remount 2>&1 | tail -4 || true
$A shell 'mount -o remount,rw /system_ext 2>/dev/null; touch /system_ext/.gpp_rw 2>/dev/null && echo SYSTEMEXT_WRITABLE || echo SYSTEMEXT_RO; rm -f /system_ext/.gpp_rw'

if ! $A shell 'touch /system_ext/.gpp_rw 2>/dev/null && echo RW' | grep -q RW; then
  echo "FATAL: /system_ext still read-only; overlayfs not active"
  exit 1
fi

echo "=== push GSF"
$A shell 'mkdir -p /system_ext/priv-app/GoogleServicesFramework /system_ext/etc/permissions'
$A push "$G/system_ext/priv-app/GoogleServicesFramework/GoogleServicesFramework.apk" /system_ext/priv-app/GoogleServicesFramework/
$A push "$G/system_ext/etc/permissions/privapp-permissions-google-system_ext.xml" /system_ext/etc/permissions/
$A shell 'chown -R root:root /system_ext/priv-app/GoogleServicesFramework /system_ext/etc/permissions 2>/dev/null; restorecon -RF /system_ext/priv-app/GoogleServicesFramework /system_ext/etc/permissions 2>/dev/null; echo gsf_done'
$A shell 'ls -l /system_ext/priv-app/GoogleServicesFramework/ /system_ext/etc/permissions/privapp-permissions-google-system_ext.xml'

echo "=== GSF user check (must be empty)"
$A shell 'pm list packages -f | grep -i "com.google.android.gsf"'

echo "=== reboot"
$A reboot || true
echo "=== gsf phase done $(date -Is)"
