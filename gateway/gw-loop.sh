#!/bin/bash
# Keep the gateway alive: gw.py may be killed (or crash), and a missing gateway
# silently takes the pen's Codex page down. Started detached by start.sh.
cd "$(dirname "$0")"
while :; do
  python3 gw.py >> gw.log 2>&1
  echo "$(date) gw exited rc=$?, restarting in 2s" >> gw.log
  sleep 2
done
