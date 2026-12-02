#!/system/bin/sh
# Start/stop/status for the PassNAT tunnel (init service "veyra_frp").
DIR=/data/local/tmp/veyra
PID=$DIR/frpc.pid
SVC=veyra_frp
INIT=$(getprop init.svc.$SVC)
case "$1" in
  start)
    if [ -n "$INIT" ]; then
      setprop ctl.start $SVC
    else
      [ -f $PID ] && kill $(cat $PID) 2>/dev/null
      pkill -f '[f]rpc -c' 2>/dev/null
      sleep 1
      setsid $DIR/frpc-loop.sh >/dev/null 2>&1 &
    fi
    sleep 3
    ;;
  stop)
    [ -n "$INIT" ] && setprop ctl.stop $SVC
    [ -f $PID ] && kill $(cat $PID) 2>/dev/null
    pkill -f '[f]rpc -c' 2>/dev/null
    ;;
esac
echo "init.svc.$SVC=${INIT:-<undefined>}"
if [ -f $PID ] && kill -0 $(cat $PID) 2>/dev/null; then
  echo "loop: running (pid $(cat $PID))"
else
  echo "loop: not running"
fi
pgrep -f '[f]rpc -c' | tr '\n' ' ' | sed 's/^/frpc pids: /'
echo
echo "adbd=$(getprop init.svc.adbd) service.adb.tcp.port=$(getprop service.adb.tcp.port) persist.adb.tcp.port=$(getprop persist.adb.tcp.port)"
netstat -tln 2>/dev/null | grep ":5555 " | grep LISTEN | sed 's/^/listen: /'
netstat -tn 2>/dev/null | grep -E '114\.66\.28\.186:8500' | sed 's/^/frps: /'
tail -4 $DIR/frpc.log 2>/dev/null
