#!/bin/bash
# Clean stop of every Cuttlefish process/instance, then a detached fresh launch.
# Run as root in WSL (the launcher needs root for TAP devices).
# Lab-only: never touches the physical phone (only the :6520 transport).
set -u
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb

echo "=== stop watchers $(date -Is)"
pkill -f 'cf_wait_boot.sh' 2>/dev/null || true
pkill -f 'cf_wait.sh' 2>/dev/null || true
pkill -f 'logcat -d' 2>/dev/null || true
sleep 1

echo "=== stop cf processes"
pkill -9 -f '/home/fabio/cf-host/bin/' 2>/dev/null || true
pkill -9 -f 'launch_cvd' 2>/dev/null || true
pkill -9 -f 'assemble_cvd' 2>/dev/null || true
pkill -9 -f 'run_cvd' 2>/dev/null || true
pkill -9 -f 'qemu-system-aarch64' 2>/dev/null || true
sleep 2

echo "=== remove instance state"
rm -rf /home/fabio/cf-host/cuttlefish
rm -rf /tmp/cf_avd_0 /tmp/cf_env_0

echo "=== restart adb server on 5045"
setsid nohup "$ADB" -L tcp:5045 server nodaemon >/tmp/adb45srv.log 2>&1 &
sleep 2

echo "=== launch fresh (detached, no timeout)"
cd /home/fabio/cf-host || exit 1
export HOME=/home/fabio/cf-host
mkdir -p /home/fabio/lab/pairip-195444/results
LOG=/home/fabio/lab/pairip-195444/results/launch_fresh_$(date +%Y%m%d_%H%M%S).log
setsid nohup nice -n 19 ./bin/launch_cvd --noresume \
  --cpus=2 --memory_mb=4096 \
  --gpu_mode=guest_swiftshader \
  --enable_audio=false --vhost_net=false \
  --start_webrtc=false --report_anonymous_usage_stats=n \
  >"$LOG" 2>&1 &
echo "launch pid $! log $LOG"
