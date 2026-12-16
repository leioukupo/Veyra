#!/system/bin/sh
# Supervise the Veyra key companion (restart-on-death). Started by init
# (/system/etc/init/veyra.rc) - the only root hook that reliably runs on this unit.
# first arg = the adc-keys node, remaining args = extra nodes to watch
# (rk8xx_pwrkey carries the power key, whose 116 the framework cannot map either)
DEV=${1:-/dev/input/event2}
# mksh exits (POSIX) when shift runs with no positional params, so guard it
if [ $# -gt 0 ]; then shift; fi
EXTRA=${*:-"/dev/input/event0"}
DIR=/data/local/tmp/veyra
JAR=$DIR/veyra-keys.jar
# boot-time mic path fix as well (background: keyd must not wait on the sound card).
# The init oneshot in veyra.rc covers a late boot, this one covers a keyd restart.
[ -x $DIR/micpath.sh ] && $DIR/micpath.sh >/dev/null 2>&1 &

LOG=$DIR/keyd.log
PID=$DIR/keyd.pid
echo $$ > $PID
while :; do
  while [ ! -c "$DEV" ]; do sleep 2; done
  ARGS="--dev $DEV"
  for d in $EXTRA; do ARGS="$ARGS --dev $d"; done
  echo "$(date) keyd: loop pid=$$ sid=$(cut -d' ' -f6 /proc/$$/stat 2>/dev/null) $ARGS" >> "$LOG"
  app_process64 -Djava.class.path=$JAR /system/bin com.veyra.keys.KeyDaemon $ARGS >> "$LOG" 2>&1
  echo "$(date) keyd: daemon exited rc=$?, restarting in 2s" >> "$LOG"
  sleep 2
done
