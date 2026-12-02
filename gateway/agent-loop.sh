#!/bin/bash
# Keep one agent alive. AGENT_CONFIG lets a single machine host several agents.
cd "$(dirname "$0")"
cfg="${AGENT_CONFIG:-agent.config}"
tag=$(basename "$cfg" .config)
while :; do
  python3 agent.py --config "$cfg" >> "agent-$tag.log" 2>&1
  echo "$(date) agent($cfg) exited rc=$?, restarting in 2s" >> "agent-$tag.log"
  sleep 2
done
