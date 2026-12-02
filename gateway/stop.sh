#!/bin/bash
# Stop hub / agents / fakes by pidfile (no pattern matching: pkill -f is a
# classic way of killing the script that ran it).
cd "$(dirname "$0")"
kill_group() {   # $1=pidfile
  [ -f "$1" ] || return 0
  pid=$(cat "$1")
  if kill -0 "$pid" 2>/dev/null; then
    kill -TERM -- -"$pid" 2>/dev/null || kill -TERM "$pid" 2>/dev/null
  fi
  rm -f "$1"
}
for f in hub.pid agent.pid gw.pid fake_asr.pid fake_tts.pid fake_ai.pid; do kill_group "$f"; done
