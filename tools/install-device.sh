#!/bin/bash
# Idempotent device-side setup for the TS500 pen (plan §4 + key companion).
# Safe to re-run. Touches only: /system/usr/keylayout/adc*_keys.kl,
# /system/etc/init/veyra.rc, /data/local/tmp/veyra, /data/adb/service.d/veyra.sh,
# appops/home/appops.
set -e
D=${1:-192.168.31.8:5555}
PKG=com.veyra.pen
DIR=/data/local/tmp/veyra
cd "$(dirname "$0")/.."

A() { adb -s "$D" shell "$@"; }

# adb does forward the remote exit status, but a trailing pipe (grep/tr) or an
# "a && b && echo ok || install" chain hides it, and with set -e the wrong
# command decides whether the script dies. Probe with an output marker so
# idempotency checks never depend on exit codes.
installed() { [ "$(A "$1 && echo VEYRA_YES" 2>/dev/null | grep -c VEYRA_YES)" != 0 ]; }

[ -f build/keyd/veyra-keys.jar ] || ./tools/build-keys.sh

A "mkdir -p $DIR"
adb -s "$D" push build/keyd/veyra-keys.jar $DIR/veyra-keys.jar >/dev/null
for f in keyd-loop.sh keyd-ctl.sh; do
  adb -s "$D" push tools/$f $DIR/$f >/dev/null
  A "chmod 0755 $DIR/$f"
done

echo "== keylayout (WAKE on main/menu keys)"
A "mount -o remount,rw /system"
for f in adc-keys.kl adc_keys.kl; do
  if installed "grep -q 'key 242  HOME  WAKE' /system/usr/keylayout/$f"; then
    echo "  $f already patched"
  else
    adb -s "$D" push tools/adc-keys.kl /system/usr/keylayout/$f >/dev/null
    A "chmod 0644 /system/usr/keylayout/$f"
    echo "  $f written"
  fi
done

echo "== init service for the key companion (boot-time, supervised by init)"
if installed "test -f /system/etc/init/veyra.rc && cmp -s $DIR/veyra.rc /system/etc/init/veyra.rc"; then
  echo "  veyra.rc already installed"
else
  adb -s "$D" push tools/veyra.rc $DIR/veyra.rc >/dev/null
  A "cp $DIR/veyra.rc /system/etc/init/veyra.rc"
  A "chmod 0644 /system/etc/init/veyra.rc"
  echo "  veyra.rc written"
fi

echo "== boot script (mic path + key companion fallback)"
A "mkdir -p /data/adb/service.d"
adb -s "$D" push tools/service.d-veyra.sh /data/adb/service.d/veyra.sh >/dev/null
A "chmod 0750 /data/adb/service.d/veyra.sh"

echo "== permissions / home"
A "appops set $PKG RECORD_AUDIO allow"
# deviceidle whitelist is the battery-opt exemption on 8.1 (no such appop)
A "dumpsys deviceidle whitelist +$PKG" >/dev/null
A "cmd package set-home-activity $PKG/.MainActivity"

echo "== start the companion now (no reboot needed)"
A "$DIR/keyd-ctl.sh start"
A "tinymix 1 1"
A "tinymix | grep -E 'MIC|Playback'" || echo "  tinymix: no MIC/Playback control (ok)"
A "ps -A | grep -E 'KeyDaemon|keyd-loop' | grep -v grep" \
  || echo "  (ps -A hides argv - the keyd-ctl.sh status above is the truth)"
echo "== launcher"
A "pm list packages | grep -c com.ts500.launcher || echo 'com.ts500.launcher: not installed (ok)'"
echo "done"
