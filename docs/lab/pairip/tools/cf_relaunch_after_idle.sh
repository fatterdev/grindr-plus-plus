#!/bin/bash
# Relaunch the existing Cuttlefish instance after a WSL shutdown.
# Recreates the host bridges before assembly so ril_* is derived correctly.
set -u
export ANDROID_ADB_SERVER_PORT=5045
CF=/home/fabio/cf-host
cd "$CF" || exit 1
export HOME="$CF"

echo "=== stop leftovers $(date -Is)"
pkill -9 -f qemu-system-aarch64 2>/dev/null || true
pkill -9 -f run_cvd 2>/dev/null || true
pkill -9 -f cvd_internal_start 2>/dev/null || true
pkill -9 -f launch_cvd 2>/dev/null || true
sleep 2

echo "=== bridges"
ip link add name cvd-mbr-01 type bridge 2>/dev/null || true
ip addr add 10.0.2.2/24 brd 10.0.2.255 dev cvd-mbr-01 2>/dev/null || true
ip link set cvd-mbr-01 up
ip link add name cvd-ebr type bridge 2>/dev/null || true
ip addr add 192.168.98.1/24 brd 192.168.98.255 dev cvd-ebr 2>/dev/null || true
ip link set cvd-ebr up
ip addr show cvd-mbr-01 | grep inet

echo "=== nat"
sysctl -w net.ipv4.ip_forward=1 >/dev/null
iptables -t nat -C POSTROUTING -s 10.0.2.0/24 -o eth1 -j MASQUERADE 2>/dev/null || \
  iptables -t nat -A POSTROUTING -s 10.0.2.0/24 -o eth1 -j MASQUERADE
iptables -t nat -C POSTROUTING -s 192.168.98.0/24 -o eth1 -j MASQUERADE 2>/dev/null || \
  iptables -t nat -A POSTROUTING -s 192.168.98.0/24 -o eth1 -j MASQUERADE

echo "=== adb server"
setsid nohup /home/fabio/cf-host/bin/adb -L tcp:5045 server nodaemon >/tmp/adb45srv.log 2>&1 &
sleep 2

echo "=== launch resume $(date -Is)"
setsid nohup nice -n 19 ./bin/launch_cvd --daemon \
  --cpus=2 --memory_mb=4096 \
  --gpu_mode=guest_swiftshader \
  --enable_audio=false --vhost_net=false \
  --start_webrtc=false --report_anonymous_usage_stats=n \
  > "$CF/launch.log" 2>&1 &
echo "launcher pid $!"

for i in $(seq 1 90); do
  if [ -d /sys/class/net/cvd-mtap-01 ] && [ -d /sys/class/net/cvd-etap-01 ]; then
    ip link set cvd-mtap-01 master cvd-mbr-01 2>/dev/null || true
    ip link set cvd-etap-01 master cvd-ebr 2>/dev/null || true
    ip link set cvd-mtap-01 up
    ip link set cvd-etap-01 up
    echo "taps attached at t=${i}s"
    break
  fi
  sleep 2
done

echo "=== ril config"
grep -E "ril_" /home/fabio/cf-host/cuttlefish/instances/cvd-1/cuttlefish_config.json 2>/dev/null || true
echo "=== done $(date -Is)"
