#!/bin/bash
# Idempotent installer: PassNAT frpc tunnel + always-on TCP adb on the TS500 pen.
# Safe to re-run. Touches only: /data/local/tmp/veyra/{frpc,frpc.toml,frpc-loop.sh,
# frpc-ctl.sh,frpc.rc,frpc.log*,frpc.toml.bak}, /system/etc/init/frpc.rc and
# /data/data/com.veyra.pen/files/frp (the Web <-> root config bridge).
set -e
D=${1:-192.168.31.8:5555}
DIR=/data/local/tmp/veyra
PKG=com.veyra.pen
APP_FRP=/data/data/com.veyra.pen/files/frp
FRP_VERSION=${FRP_VERSION:-0.71.1}
# pinned: frpc 0.71.1 linux/arm64 (the pen runs arm64-v8a)
FRP_SHA256_ARM64=651de3428bdc7f37b4bad76ed3236b221939a989c433cd7daee79d2817519f8b
cd "$(dirname "$0")/.."

A() { adb -s "$D" shell "$@" | tr -d '\r'; }

ABI=$(A getprop ro.product.cpu.abi)
case "$ABI" in
  arm64-v8a) ARCH=arm64; SHA=$FRP_SHA256_ARM64 ;;
  armeabi-v7a) ARCH=arm; SHA= ;;
  *) echo "unsupported abi: $ABI (add a FRP arch mapping)" >&2; exit 1 ;;
esac
echo "== abi=$ABI -> frp $FRP_VERSION linux_$ARCH"

CACHE=build/frpc
BIN=$CACHE/frpc-$FRP_VERSION-linux-$ARCH
TAR=$CACHE/frp_${FRP_VERSION}_linux_$ARCH.tar.gz
SRC=$CACHE/frp_${FRP_VERSION}_linux_$ARCH
if [ -f "$BIN" ] && [ -n "$SHA" ] && ! echo "$SHA  $BIN" | sha256sum -c --status -; then
  echo "  cached binary mismatch, refetching"; rm -f "$BIN"
fi
if [ ! -f "$BIN" ]; then
  mkdir -p "$CACHE"
  if [ ! -f "$SRC/frpc" ] && [ ! -f "$TAR" ]; then
    echo "== download frp $FRP_VERSION linux_$ARCH"
    curl -sSL --retry 3 --retry-delay 3 -o "$TAR" \
      "https://github.com/fatedier/frp/releases/download/v$FRP_VERSION/frp_${FRP_VERSION}_linux_$ARCH.tar.gz"
  fi
  [ -f "$SRC/frpc" ] || { echo "== unpack $TAR"; tar xzf "$TAR" -C "$CACHE"; }
  mv "$SRC/frpc" "$BIN"
  rm -rf "$SRC" "$TAR"
  [ -n "$SHA" ] && echo "$SHA  $BIN" | sha256sum -c -
fi

echo "== push frpc ($(du -h "$BIN" | cut -f1), Wi-Fi adb - may take a moment)"
A "mkdir -p $DIR"
DEV_SHA=$(A "sha256sum $DIR/frpc 2>/dev/null" | cut -d' ' -f1)
if [ -n "$SHA" ] && [ "$DEV_SHA" = "$SHA" ]; then
  echo "  frpc already current"
else
  adb -s "$D" push "$BIN" $DIR/frpc >/dev/null
fi
A "chmod 0755 $DIR/frpc"

for f in frpc-loop.sh frpc-ctl.sh; do
  adb -s "$D" push tools/$f $DIR/$f >/dev/null
  A "chmod 0755 $DIR/$f"
done

echo "== tunnel config"
adb -s "$D" push tools/frpc.toml $DIR/frpc.toml.incoming >/dev/null
A "chmod 0600 $DIR/frpc.toml.incoming"
if A "$DIR/frpc verify -c $DIR/frpc.toml.incoming && echo SAME_OK" | grep -q SAME_OK; then
  if A "cmp -s $DIR/frpc.toml.incoming $DIR/frpc.toml && echo SAME" | grep -q SAME; then
    echo "  frpc.toml already current"
  else
    A "cp $DIR/frpc.toml $DIR/frpc.toml.bak 2>/dev/null"
    A "mv $DIR/frpc.toml.incoming $DIR/frpc.toml"
    A "chmod 0600 $DIR/frpc.toml"
    echo "  frpc.toml updated (old kept as frpc.toml.bak) - tunnel restarts below"
  fi
  A "rm -f $DIR/frpc.toml.incoming"
else
  A "rm -f $DIR/frpc.toml.incoming"
  echo "  ERROR: frpc verify rejected tools/frpc.toml - live config untouched" >&2
  exit 1
fi

echo "== Web <-> root bridge dir ($APP_FRP)"
A "mkdir -p $APP_FRP"
APP_UID=$(A "stat -c %u /data/data/$PKG 2>/dev/null" | tr -dc '0-9')
if [ -n "$APP_UID" ] && [ "$APP_UID" != "0" ]; then
  A "chown $APP_UID:$APP_UID $APP_FRP"
  echo "  owner uid=$APP_UID (the app writes the pending config there)"
else
  echo "  WARN: $PKG not installed yet - the app must create/own this dir itself"
fi
A "chmod 0771 $APP_FRP"
A "restorecon -R /data/data/$PKG/files 2>/dev/null"
A "ls -ld $APP_FRP"

echo "== init service (/system/etc/init/frpc.rc)"
A "mount -o remount,rw /system"
adb -s "$D" push tools/frpc.rc $DIR/frpc.rc >/dev/null
# A() ends in a pipe, so test the output instead of the exit status.
if A "cmp -s $DIR/frpc.rc /system/etc/init/frpc.rc && echo SAME" | grep -q SAME; then
  echo "  frpc.rc already installed"
else
  A "cp $DIR/frpc.rc /system/etc/init/frpc.rc"
  A "chmod 0644 /system/etc/init/frpc.rc"
  echo "  frpc.rc written (init reads it at next boot)"
fi

echo "== tcp adb (5555) must stay open"
A "setprop persist.adb.tcp.port 5555"
A "setprop service.adb.tcp.port 5555"
A "netstat -tln | grep ':5555 ' | grep LISTEN" | grep -q LISTEN \
  || { echo "  5555 not listening -> restart adbd"; A "setprop ctl.restart adbd"; sleep 3; }

echo "== start now (init picks it up itself after a reboot)"
A "setprop ctl.start veyra_frp" 2>/dev/null || true
sleep 2
A "getprop init.svc.veyra_frp" | grep -q running \
  && echo "  started as init service" \
  || { echo "  init does not know the new service yet (rc files are only read at boot) -> detached start"; \
       A "$DIR/frpc-ctl.sh start" >/dev/null; }

echo "== status"
A "$DIR/frpc-ctl.sh"
A "cat /data/local/tmp/veyra/frpc.log | grep -E 'config applied|start proxy success' | tail -4"
A "grep -o 'localPort *= *[0-9]*' $DIR/frpc.toml" | sed 's/^/  proxy localPort: /'
A "ls -l $APP_FRP 2>/dev/null"
