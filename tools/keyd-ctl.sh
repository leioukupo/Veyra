#!/system/bin/sh
# Start/stop/status for the Veyra key companion.
# Preferred owner is init (/system/etc/init/veyra.rc, service "veyra_keyd");
# without that file it falls back to a detached shell loop + pidfile.
DIR=/data/local/tmp/veyra
PID=$DIR/keyd.pid
SVC=veyra_keyd
INIT=$(getprop init.svc.$SVC)
case "$1" in
  start)
    if [ -n "$INIT" ]; then
      setprop ctl.start $SVC
    else
      [ -f $PID ] && kill $(cat $PID) 2>/dev/null
      pkill -f '[K]eyDaemon' 2>/dev/null
      sleep 1
      setsid $DIR/keyd-loop.sh >/dev/null 2>&1 &
    fi
    sleep 2
    ;;
  stop)
    [ -n "$INIT" ] && setprop ctl.stop $SVC
    [ -f $PID ] && kill $(cat $PID) 2>/dev/null
    pkill -f '[K]eyDaemon' 2>/dev/null
    ;;
esac
echo "init.svc.$SVC=${INIT:-<undefined>}"
if [ -f $PID ] && kill -0 $(cat $PID) 2>/dev/null; then
  echo "keyd: running (loop pid $(cat $PID))"
else
  echo "keyd: loop not running"
fi
pgrep -f '[K]eyDaemon' | tr '\n' ' ' | sed 's/^/daemon pids: /'
echo
tail -3 $DIR/keyd.log 2>/dev/null
