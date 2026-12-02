#!/bin/bash
# Bring up the Veyra codex hub (and, by default, this machine's codex agent).
#   ./start.sh              hub + agent
#   ./start.sh hub          hub only (agents live elsewhere)
#   HUB=10.0.0.5:8765 ./start.sh agent    agent dialing a remote hub
cd "$(dirname "$0")"
what="${1:-all}"

start_sup() {  # $1=loop script $2=pidfile
  if [ -f "$2" ] && kill -0 "$(cat "$2")" 2>/dev/null; then
    echo "already running ($2 pid $(cat $2))"; return 0
  fi
  setsid nohup bash "$1" >/dev/null 2>&1 &
  echo $! > "$2"
  sleep 1
  kill -0 "$(cat "$2")" 2>/dev/null || { echo "$1 failed to start"; return 1; }
}

if [ "$what" = hub ] || [ "$what" = all ]; then
  start_sup hub-loop.sh hub.pid && echo "hub started (pid $(cat hub.pid)), log: hub.log"
  # first run generates the pairing token; seed it into the local agent config
  sleep 1
  tok=$(python3 - <<'PY'
import json,os
try: print(json.load(open("hub_state.json"))["agent_token"])
except Exception: print("")
PY
)
  if [ -n "$tok" ] && grep -q '^token=$' agent.config 2>/dev/null; then
    sed -i "s|^token=$|token=$tok|" agent.config
    echo "paired agent.config to the hub token"
  fi
fi
if [ "$what" = agent ] || [ "$what" = all ]; then
  if [ -n "$HUB" ]; then
    sed -i "s|^hub=.*|hub=$HUB|" agent.config
    echo "agent -> hub $HUB"
  fi
  start_sup agent-loop.sh agent.pid && echo "agent started (pid $(cat agent.pid)), log: agent-agent.log"
fi
[ "$what" = all ] || [ "$what" = hub ] && sleep 1 && curl -s "http://127.0.0.1:$(sed -n 's/^port=//p' hub.config | head -1)/health" && echo
exit 0
