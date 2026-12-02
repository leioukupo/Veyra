#!/bin/bash
# Install the Veyra codex HUB on a public server (the only address the pen knows).
#   sudo ./install-hub.sh [--port 8765] [--prefix /opt/veyra] [--no-systemd]
#   ./install-hub.sh --no-systemd --prefix ./out      # dry-ish run, no root needed
set -e
cd "$(dirname "$0")/.."            # the gateway/ directory (hub.py sits here)
PREFIX=/opt/veyra
PORT=8765
SYSTEMD=1
while [ $# -gt 0 ]; do
  case "$1" in
    --port) PORT="$2"; shift 2;;
    --prefix) PREFIX="$2"; shift 2;;
    --no-systemd) SYSTEMD=0; shift;;
    *) echo "unknown option: $1"; exit 2;;
  esac
done
DIR="$PREFIX/gateway"
mkdir -p "$DIR"
for f in hub.py agent.py codex_core.py veyra_net.py selftest.py hatest.py fake_codex.py \
         hub.config agent.config hub-loop.sh agent-loop.sh start.sh stop.sh restart.sh; do
  [ -f "$f" ] && cp -f "$f" "$DIR/"
done
python3 -c "import websockets" 2>/dev/null || {
  echo "installing the websockets python module..."
  python3 -m pip install --quiet "websockets>=10,<11" || {
    echo "pip failed -- install python3-websockets (apt) or pip yourself"; exit 1; }
}
# tokens: one pairs the agents, one guards the pen (a public hub must have both)
python3 - "$DIR" "$PORT" <<'PY'
import json, os, re, secrets, sys
d, port = sys.argv[1], sys.argv[2]
cfg = os.path.join(d, "hub.config")
s = open(cfg, encoding="utf-8").read()
s = re.sub(r"(?m)^port=.*$", "port=%s" % port, s)
state = os.path.join(d, "hub_state.json")
tok = None
if os.path.exists(state):
    try: tok = json.load(open(state)).get("agent_token")
    except Exception: pass
tok = tok or secrets.token_urlsafe(24)
pen = secrets.token_urlsafe(18)
s = re.sub(r"(?m)^agent_token=.*$", "agent_token=%s" % tok, s)
s = re.sub(r"(?m)^pen_token=.*$", "pen_token=%s" % pen, s)
open(cfg, "w", encoding="utf-8").write(s)
print("=" * 62)
print("AGENT_TOKEN (put in every agent.config):  %s" % tok)
print("PEN_TOKEN   (put in the pen's web page):  %s" % pen)
print("=" * 62)
PY
if [ "$SYSTEMD" = 1 ] && command -v systemctl >/dev/null 2>&1 && [ -w /etc/systemd/system ]; then
  sed "s|__DIR__|$DIR|g; s|__PORT__|$PORT|g" deploy/veyra-hub.service > /etc/systemd/system/veyra-hub.service
  systemctl daemon-reload
  systemctl enable --now veyra-hub
  echo "systemd: systemctl status veyra-hub   (log: journalctl -u veyra-hub -f)"
  [ -x /usr/bin/ufw ] && echo "open the port if you use ufw: ufw allow $PORT/tcp"
else
  echo "no systemd here -- start it with: cd $DIR && ./start.sh hub"
fi
echo "next: on every codex machine run deploy/install-agent.sh --hub <this-host>:$PORT --token <AGENT_TOKEN>"
