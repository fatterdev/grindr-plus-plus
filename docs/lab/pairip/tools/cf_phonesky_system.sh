#!/bin/bash
# Move Phonesky from a user app to a system_ext priv-app with the GApps
# privileged-permission allowlist, then remove the user install and reboot.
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
$A remount 2>&1 | tail -2 || true
$A shell 'touch /system_ext/.gpp_rw 2>/dev/null && echo RW || echo RO; rm -f /system_ext/.gpp_rw'

SRC=$($A shell pm path com.android.vending | tr -d '\r' | sed 's/^package://')
echo "src=$SRC"
if [ -z "$SRC" ]; then echo "FATAL: vending path empty"; exit 1; fi

echo "=== copy to system_ext (local, may take minutes)"
$A shell "mkdir -p /system_ext/priv-app/Phonesky && cp '$SRC' /system_ext/priv-app/Phonesky/Phonesky.apk && echo copied"
$A shell 'ls -l /system_ext/priv-app/Phonesky/'

echo "=== allowlist"
$A push "$G/product/etc/permissions/privapp-permissions-google-product.xml" /system_ext/etc/permissions/
$A shell 'chown -R root:root /system_ext/priv-app/Phonesky /system_ext/etc/permissions/privapp-permissions-google-product.xml; chmod 644 /system_ext/priv-app/Phonesky/Phonesky.apk; restorecon -RF /system_ext/priv-app/Phonesky /system_ext/etc/permissions 2>/dev/null; echo perms_done'

echo "=== remove user install"
$A shell 'pm uninstall com.android.vending 2>&1 | tail -2'
$A shell 'pm list packages | grep vending || echo vending_removed'

echo "=== reboot"
$A reboot || true
echo "=== done $(date -Is)"
