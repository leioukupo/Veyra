#!/bin/bash
# Keep the hub alive (a hub that is down silently takes the pen's Codex page away).
cd "$(dirname "$0")"
while :; do
  python3 hub.py >> hub.log 2>&1
  echo "$(date) hub exited rc=$?, restarting in 2s" >> hub.log
  sleep 2
done
