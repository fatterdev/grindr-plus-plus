#!/bin/bash
# Install GMS (from the GApps APEX payload) as a system_ext priv-app.
# The APK is streamed to /data/local/tmp, then copied locally to /system_ext
# (avoids the slow adb push into the /mnt/scratch overlay).
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
A="$ADB -s $S"
GMS=/mnt/gmsapex/priv-app/PrebuiltGmsCoreVic@361800000/PrebuiltGmsCoreVic.apk
ALLOW=/mnt/gmsapex/etc/permissions/privapp_allowlist_com.google.android.gmssystem.xml
SYSCFG=/mnt/gmsapex/etc/sysconfig/preinstalled_packages_com.google.android.gmssystem.xml

timeout 20 "$ADB" connect "$S" >/dev/null 2>&1 || true
timeout 30 "$ADB" -s "$S" root || true
sleep 2
timeout 120 "$ADB" -s "$S" wait-for-device || true
echo "=== boot"
$A shell getprop sys.boot_completed | tr -d '\r'
$A remount 2>&1 | tail -3 || true
$A shell 'touch /system_ext/.gpp_rw 2>/dev/null && echo RW || echo RO; rm -f /system_ext/.gpp_rw'

echo "=== stream GMS to /data/local/tmp"
timeout 2400 $A push "$GMS" /data/local/tmp/gms.apk
$A shell 'ls -l /data/local/tmp/gms.apk'

echo "=== copy into system_ext"
$A shell 'mkdir -p /system_ext/priv-app/GmsCore /system_ext/etc/permissions /system_ext/etc/sysconfig'
$A shell 'cp /data/local/tmp/gms.apk /system_ext/priv-app/GmsCore/PrebuiltGmsCoreVic.apk && echo copied'
$A push "$ALLOW" /system_ext/etc/permissions/privapp-permissions-google-gms.xml
$A push "$SYSCFG" /system_ext/etc/sysconfig/preinstalled-packages-google-gms.xml
$A shell 'chown -R root:root /system_ext/priv-app/GmsCore /system_ext/etc/permissions/privapp-permissions-google-gms.xml /system_ext/etc/sysconfig/preinstalled-packages-google-gms.xml; chmod 644 /system_ext/priv-app/GmsCore/PrebuiltGmsCoreVic.apk; restorecon -RF /system_ext/priv-app/GmsCore /system_ext/etc/permissions /system_ext/etc/sysconfig 2>/dev/null; echo perms_done'
$A shell 'ls -l /system_ext/priv-app/GmsCore/'
$A shell 'rm -f /data/local/tmp/gms.apk; df -h /mnt/scratch | tail -1'

echo "=== reboot"
$A reboot || true
echo "=== gms phase done $(date -Is)"
