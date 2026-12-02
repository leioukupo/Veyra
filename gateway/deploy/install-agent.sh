#!/bin/bash
# Install a Veyra codex AGENT on a machine that already runs codex. The agent only
# dials OUT to the hub, so this box needs no inbound port.
#
#   one line, run from the repo you want codex to edit:
#     cd /root/myrepo && curl -fsSL https://hub.example.com/install-agent.sh \
#                        | bash -s -- --token <AGENT_TOKEN>
#   with a local checkout (also run it from the repo):
#     cd /root/myrepo && sudo ./deploy/install-agent.sh --token <AGENT_TOKEN>
#
# There is no --workdir on purpose: the working directory (what codex edits) is the
# directory you run this from, and the agent's own files are installed **next to the
# codex binary it found** -- one directory per machine, nothing to remember. Use
# --prefix <dir> only if you want a fixed location instead.
#
# Without --token the script asks for it on /dev/tty (so `curl | bash` can still
# prompt, and the secret stays out of shell history). The token is the hub's
# agent_token: on the hub machine, `grep agent_token gateway/hub.config`.
#
# codex is probed for, never installed silently: agent.py --probe reports what this
# machine would run (PATH, the VS Code extension build, npm globals).
set -e
# HUB sits alone on its line: when the hub serves this file it rewrites that one
# line to its own base URL, which is what lets `curl <hub>/install-agent.sh |
# bash -s -- --token …` work with no --hub and no local checkout.
HUB=""
TOKEN="" TOKEN_FILE="" NAME="" TLS_CA="" CODEX_BIN="" PREFIX="" SYSTEMD=1
INSTALL_CODEX=0 SELFDIR="$(cd "$(dirname "$0")" 2>/dev/null && pwd || echo .)"
WORKDIR="$PWD"

while [ $# -gt 0 ]; do
  case "$1" in
    --hub) HUB="$2"; shift 2;;
    --token) TOKEN="$2"; shift 2;;
    --token-file) TOKEN_FILE="$2"; shift 2;;
    --name) NAME="$2"; shift 2;;
    --codex-bin) CODEX_BIN="$2"; shift 2;;
    --tls-ca) TLS_CA="$2"; shift 2;;
    --prefix) PREFIX="$2"; shift 2;;
    --install-codex) INSTALL_CODEX=1; shift;;
    --no-systemd) SYSTEMD=0; shift;;
    --workdir) echo "--workdir is gone: run the installer inside the repo codex should edit" \
               && echo "          (it now uses the current directory: $PWD)" && exit 2;;
    *) echo "unknown option: $1"; exit 2;;
  esac
done
# The pairing secret lives on the hub: hub.config `agent_token=` (or, if the hub
# was installed without one, the agent_token in gateway/hub_state.json). It is not
# baked into anything the hub serves, so ask for it rather than guess.
if [ -z "$TOKEN" ] && [ -n "$TOKEN_FILE" ] && [ -r "$TOKEN_FILE" ]; then
  TOKEN="$(head -n 1 "$TOKEN_FILE" | tr -d ' \r\n')"
fi
if [ -z "$TOKEN" ] && [ -r /dev/tty ]; then
  printf 'hub agent_token (on the hub: grep agent_token hub.config) > ' > /dev/tty
  IFS= read -r TOKEN < /dev/tty || TOKEN=""
  printf '\n' > /dev/tty
fi
[ -n "$TOKEN" ] || { echo "--token <AGENT_TOKEN> (or --token-file <path>, or run it interactively)" \
                     && echo "   find it on the hub machine: grep agent_token gateway/hub.config" \
                     && echo "   the pen's web page does not show it; only the hub does" && exit 2; }
command -v python3 >/dev/null 2>&1 || { echo "python3 is required"; exit 1; }

SRC=""
for cand in "$SELFDIR" "$SELFDIR/.." "$(pwd)" "$(pwd)/gateway"; do
  [ -f "$cand/agent.py" ] && { SRC="$cand"; break; }
done
if [ -z "$SRC" ] && [ -z "$HUB" ]; then
  echo "no gateway/ checkout next to this script -- pass --hub https://hub.host"
  exit 2
fi

# Runtime files land in a staging directory first: the codex probe needs agent.py,
# and only the probe says which directory the agent should end up living in.
STAGE="$(mktemp -d "${TMPDIR:-/tmp}/veyra-agent-stage.XXXXXX")"
trap 'rm -rf "$STAGE"' EXIT
RUNTIME="agent.py codex_core.py veyra_net.py fake_codex.py codex_sessions.py veyra-agent.service"
if [ -n "$SRC" ]; then
  for f in $RUNTIME; do [ -f "$SRC/$f" ] && cp -f "$SRC/$f" "$STAGE/"; done
  [ -f "$SRC/deploy/veyra-agent.service" ] && cp -f "$SRC/deploy/veyra-agent.service" "$STAGE/"
  cp -f "$SRC/agent-loop.sh" "$STAGE/" 2>/dev/null || true
  cp -f "$SRC/deploy/agent.config.template" "$STAGE/agent.config"
  echo "files: copied from $SRC"
else
  BASE="$HUB"
  case "$BASE" in
    http://*|https://*) : ;;
    ws://*|wss://*) BASE="https://${BASE#*://}" ;;
    *) BASE="http://$BASE" ;;
  esac
  BASE="${BASE%/}"
  echo "files: fetching from $BASE"
  python3 - "$BASE" "$STAGE" <<'PY'
import hashlib, json, os, sys, urllib.request
base, out = sys.argv[1], sys.argv[2]
man = json.load(urllib.request.urlopen(base + "/agent/manifest.json", timeout=20))
for fname, meta in man["files"].items():
    if fname.endswith((".sh", ".ps1")):
        continue          # installers are not part of the runtime bundle
    if not meta.get("sha256"):
        continue          # agent.config is generated per request (no fixed hash)
    raw = urllib.request.urlopen(base + "/agent/" + fname, timeout=30).read()
    if hashlib.sha256(raw).hexdigest() != meta["sha256"]:
        raise SystemExit("checksum mismatch: " + fname)
    open(os.path.join(out, fname), "wb").write(raw)
    print("  ok %-20s %6d B" % (fname, len(raw)))
open(os.path.join(out, "agent.config"), "wb").write(
    urllib.request.urlopen(base + "/agent/agent.config", timeout=20).read())
print("hub bundle", man["bundle"])
PY
fi
[ -f "$STAGE/agent.config" ] || { echo "agent.config missing"; exit 1; }

python3 -c "import websockets" 2>/dev/null || \
  python3 -m pip install --quiet --user "websockets>=10,<11" 2>/dev/null || \
  { echo "websockets is required (apt install python3-websockets, or pip install 'websockets>=10,<11')"; exit 1; }

# ---- config ---------------------------------------------------------------
[ -n "$HUB" ] || HUB="$(python3 -c "
import re;print(re.search(r'(?m)^hub=(.*)$',open('$STAGE/agent.config').read()).group(1).strip())")"
python3 - "$STAGE" "$HUB" "$TOKEN" "${NAME:-$(hostname)}" "$WORKDIR" "$TLS_CA" "$CODEX_BIN" <<'PY'
import re, sys
stage, hub, token, name, workdir, tls_ca, codex_bin = sys.argv[1:8]
p = stage + "/agent.config"
s = open(p, encoding="utf-8").read()
for k, v in (("hub", hub), ("token", token), ("name", name), ("workdir", workdir),
             ("tls_ca", tls_ca)):
    if v != "":
        s = re.sub(r"(?m)^%s=.*$" % k, "%s=%s" % (k, v), s)
if codex_bin:
    s = re.sub(r"(?m)^codex_bin=.*$", "codex_bin=" + codex_bin, s)
open(p, "w", encoding="utf-8").write(s)
print("workdir: %s  (the directory you ran this from)" % workdir)
PY

# ---- codex: probe first, install only if asked ----------------------------
probe() { python3 "$STAGE/agent.py" --probe --config "$STAGE/agent.config" 2>/dev/null || true; }
say() { printf '%s' "$PJ" | python3 -c "
import json,sys
try: d=json.load(sys.stdin)
except Exception: print('codex   : probe returned nothing'); sys.exit(0)
print('codex   :', d['codex_mode'], d.get('codex_version',''), '::', d['codex_bin'] or 'NOT FOUND')
print('workdir :', d['workdir'], 'ok' if d['workdir_ok'] else 'MISSING')
print('python  :', d['python'], ' websockets:', d['websockets'])
" ; }
has_codex() { printf '%s' "$PJ" | python3 -c "
import json,sys
try: sys.exit(0 if json.load(sys.stdin).get('codex_mode') == 'ok' else 1)
except Exception: sys.exit(1)
"; }
PJ="$(probe)"; say
if ! has_codex && [ "$INSTALL_CODEX" = 1 ] && command -v npm >/dev/null 2>&1; then
  echo "no codex on this machine -- npm install -g @openai/codex"
  npm install -g "@openai/codex"
  PJ="$(probe)"; say
fi
has_codex && echo "codex already installed -- reusing it, nothing to install"
# pin the absolute path the probe found: an agent installed next to codex would
# otherwise inherit the template's bare codex_bin=codex and resolve it wrongly
if has_codex; then
  FOUND="$(printf '%s' "$PJ" | python3 -c "import json,sys;print(json.load(sys.stdin).get('codex_bin') or '')" 2>/dev/null || true)"
  [ -n "$FOUND" ] && python3 -c "
import re, sys
p = sys.argv[1]; s = open(p, encoding='utf-8').read()
open(p, 'w', encoding='utf-8').write(re.sub(r'(?m)^codex_bin=.*$', 'codex_bin=' + sys.argv[2], s))
" "$STAGE/agent.config" "$FOUND" && echo "codex_bin: $FOUND"
fi
if ! has_codex; then
  echo
  echo "codex is not usable on this machine. Options:"
  echo "  * install it:  npm install -g @openai/codex   (then re-run, or use --install-codex)"
  echo "  * or point at an existing build:  --codex-bin /path/to/codex"
  echo "  * VS Code's Codex extension counts: agent.py finds the newest"
  echo "    openai.chatgpt-*/bin/*/codex build under ~/.vscode-server automatically."
  echo "  * log in once as the same user the agent will run as: codex login"
fi
CODEX_DIR="$(printf '%s' "$PJ" | python3 -c "
import json,os,sys
try: d=json.load(sys.stdin)
except Exception: d={}
b=d.get('codex_bin') or ''
print(os.path.dirname(os.path.abspath(b)) if b else '')
" 2>/dev/null || true)"

# ---- where the agent itself lives: next to codex ---------------------------
if [ -n "$PREFIX" ]; then
  DIR="$PREFIX/gateway"
elif [ -n "$CODEX_DIR" ] && [ -w "$CODEX_DIR" ]; then
  DIR="$CODEX_DIR"
else
  DIR="${HOME}/.veyra-agent"
  [ -n "$CODEX_DIR" ] && echo "note: $CODEX_DIR is not writable -- falling back to $DIR"
fi
mkdir -p "$DIR"
for f in $RUNTIME; do [ -f "$STAGE/$f" ] && cp -f "$STAGE/$f" "$DIR/"; done
cp -f "$STAGE/agent.config" "$DIR/agent.config"
[ -f "$STAGE/agent-loop.sh" ] && cp -f "$STAGE/agent-loop.sh" "$DIR/"
echo "agent files: $DIR  $( [ "$DIR" = "$CODEX_DIR" ] && echo '(same directory as codex)')"
case "$DIR" in
  */extensions/*) echo "note: that is a VS Code extension directory -- an extension update" \
                  && echo "      can remove it; re-run this one-liner afterwards to reinstall" ;;
esac

# ---- hub identity: it must survive an extension update -------------------
# The install directory is next to codex, i.e. openai.chatgpt-<version>/... ; when the
# extension updates, a fresh agent.id there would re-enrol the machine as "not approved".
AGENT_NAME="${NAME:-$(hostname)}"
SAFE_NAME="$(printf '%s' "$AGENT_NAME" | tr -c 'A-Za-z0-9._-' '_')"
STABLE_ID="${HOME}/.veyra-agent/${SAFE_NAME}.id"
if [ ! -f "$STABLE_ID" ]; then
  PREV=""
  for root in "$HOME/.vscode-server/extensions" "$HOME/.vscode/extensions"; do
    [ -d "$root" ] || continue
    cand="$(ls -t "$root"/openai.chatgpt-*/bin/*/agent.id 2>/dev/null | grep -v "^$DIR/" | head -1)"
    [ -n "$cand" ] && PREV="$cand" && break
  done
  if [ -n "$PREV" ]; then
    mkdir -p "$(dirname "$STABLE_ID")" && cp -f "$PREV" "$STABLE_ID"
    echo "identity: reusing $PREV (the hub keeps knowing this machine)"
  elif [ -f "$DIR/agent.id" ]; then
    cp -f "$DIR/agent.id" "$STABLE_ID"     # first run here: keep this dir's id
  fi
fi
# point agent.config at that stable path, so an extension update cannot re-enrol us
python3 -c "
import re, sys
p, v = sys.argv[1], sys.argv[2]
s = open(p, encoding='utf-8').read()
if re.search(r'(?m)^id_file=.*$', s):
    s = re.sub(r'(?m)^id_file=.*$', 'id_file=' + v, s)
else:
    s = 'id_file=' + v + chr(10) + s
open(p, 'w', encoding='utf-8').write(s)
" "$DIR/agent.config" "$STABLE_ID"
echo "id_file: $STABLE_ID  (survives a codex/extension update)"

# ---- service --------------------------------------------------------------
PY3="$(command -v python3 || echo /usr/bin/python3)"
if [ "$SYSTEMD" = 1 ] && command -v systemctl >/dev/null 2>&1 && [ -w /etc/systemd/system ]; then
  UNIT=""
  for cand in "$STAGE/veyra-agent.service" "$SRC/deploy/veyra-agent.service"; do
    [ -n "$cand" ] && [ -f "$cand" ] && { UNIT="$cand"; break; }
  done
  if [ -n "$UNIT" ]; then
    [ -f /etc/systemd/system/veyra-agent.service ] && \
      echo "note: a veyra-agent service already exists -- this machine runs one agent," \
      && echo "      pointing the unit at $DIR (the old install directory stays on disk)"
    sed -e "s|__DIR__|$DIR|g" -e "s|/usr/bin/python3|$PY3|" "$UNIT" \
        > /etc/systemd/system/veyra-agent.service
    systemctl daemon-reload
    systemctl enable veyra-agent >/dev/null 2>&1 || true
    # restart, not --now: an already running service would otherwise keep executing
    # the previous unit's path and never pick up this install
    systemctl restart veyra-agent
    echo "systemd: systemctl status veyra-agent   (log: journalctl -u veyra-agent -f)"
  else
    echo "no veyra-agent.service unit in this bundle -- start it with the command below"
  fi
fi
echo "start by hand: python3 $DIR/agent.py --config $DIR/agent.config"
echo "verify: the hub should now list this agent --"
echo "  curl -s '<hub>/api/agents?token=<PEN_TOKEN>'   or open the pen's Codex page"
