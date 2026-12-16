#!/system/bin/sh
# Supervise the mic bridge (restart-on-death). Started by init.
DIR=/data/local/tmp/veyra
PID=$DIR/micd.pid
echo $$ > $PID
while :; do
  /system/bin/sh $DIR/micd.sh
  echo "$(date) micd: exited rc=$?, restarting in 2s" >> $DIR/mic/micd.log
  sleep 2
done
