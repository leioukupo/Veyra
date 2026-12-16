#!/system/bin/sh
# start/stop/status for the Veyra mic bridge (mirrors keyd-ctl.sh)
DIR=/data/local/tmp/veyra
PIDF=$DIR/micd.pid
case "$1" in
  start)
    [ -f $PIDF ] && kill -0 $(cat $PIDF) 2>/dev/null && { echo "micd: already running (pid $(cat $PIDF))"; exit 0; }
    setsid /system/bin/sh $DIR/micd-loop.sh >/dev/null 2>&1 &
    sleep 1
    echo "micd: started"
    ;;
  stop)
    [ -f $PIDF ] && pkill -F $PIDF 2>/dev/null
    pkill -f "$DIR/micd.sh" 2>/dev/null
    pkill -f "$DIR/micd-loop.sh" 2>/dev/null
    rm -f $DIR/mic/mic.on
    echo "micd: stopped"
    ;;
  status|*)
    if [ -f $PIDF ] && kill -0 $(cat $PIDF) 2>/dev/null; then
      echo "micd: running (loop pid $(cat $PIDF))"
    else
      echo "micd: not running"
    fi
    ls -l $DIR/mic 2>/dev/null
    tail -3 $DIR/mic/micd.log 2>/dev/null
    ;;
esac
