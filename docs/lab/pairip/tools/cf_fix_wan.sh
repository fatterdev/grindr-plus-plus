#!/bin/bash
set -u
WAN=$(ip route get 8.8.8.8 | awk '{for(i=1;i<=NF;i++) if($i=="dev") {print $(i+1); exit}}')
echo "WAN=$WAN"
[ -n "$WAN" ] || exit 1
iptables -t nat -C POSTROUTING -s 10.0.2.0/24 -o "$WAN" -j MASQUERADE 2>/dev/null || \
  iptables -t nat -A POSTROUTING -s 10.0.2.0/24 -o "$WAN" -j MASQUERADE
iptables -t nat -C POSTROUTING -s 192.168.98.0/24 -o "$WAN" -j MASQUERADE 2>/dev/null || \
  iptables -t nat -A POSTROUTING -s 192.168.98.0/24 -o "$WAN" -j MASQUERADE
iptables -C FORWARD -i cvd-mbr-01 -o "$WAN" -j ACCEPT 2>/dev/null || \
  iptables -A FORWARD -i cvd-mbr-01 -o "$WAN" -j ACCEPT
iptables -C FORWARD -i "$WAN" -o cvd-mbr-01 -m state --state RELATED,ESTABLISHED -j ACCEPT 2>/dev/null || \
  iptables -A FORWARD -i "$WAN" -o cvd-mbr-01 -m state --state RELATED,ESTABLISHED -j ACCEPT
echo "=== rules"
iptables -t nat -S POSTROUTING | grep -E "10.0.2|192.168.98"
iptables -S FORWARD | grep -E "cvd-mbr|cvd-ebr"
export ANDROID_ADB_SERVER_PORT=5045
ADB=/home/fabio/cf-host/bin/adb
S=127.0.0.1:6520
timeout 20 "$ADB" connect "$S" >/dev/null 2>&1 || true
echo "=== guest tests"
timeout 40 "$ADB" -s "$S" shell 'ping -c1 -W3 8.8.8.8 2>&1 | tail -2; ping -c1 -W3 play.google.com 2>&1 | tail -2'
