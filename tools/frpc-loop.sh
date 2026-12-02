#!/system/bin/sh
# Supervise frpc (PassNAT tunnel: TCP adb :5555 + web :8080) and keep adbd on 5555.
# Started by init (/system/etc/init/frpc.rc, "veyra_frp"); init respawns this script,
# this loop respawns frpc, watches adbd, and bridges the config to/from the Web page.
#
# Web bridge (the app runs as untrusted_app: it cannot read /data/local/tmp, and it
# must never write the live config directly):
#   $APP_FRP/frpc.pending.toml  <- app writes the wanted config here (its own data dir)
#   $APP_FRP/frpc.view.toml     <- we mirror the live config (0666) so the page can show it
#   $APP_FRP/frpc.status        <- key=value status the page renders (heartbeat, errors)
# A candidate is applied only after `frpc verify` passes; the previous config is kept
# as $CONF.bak and restored if frpc dies right after the switch.
DIR=/data/local/tmp/veyra
BIN=$DIR/frpc
CONF=$DIR/frpc.toml
LOG=$DIR/frpc.log
PID=$DIR/frpc.pid
PORT=${1:-5555}
REARM_MIN_SECS=${2:-60}
APP_FRP=/data/data/com.veyra.pen/files/frp
PENDING=$APP_FRP/frpc.pending.toml
VIEW=$APP_FRP/frpc.view.toml
STATUS=$APP_FRP/frpc.status
POLL=5
ADB_PAT="localPort *= *$PORT"

echo $$ > "$PID" 2>/dev/null
log() { echo "$(date) frpc: $*" >> "$LOG"; }
rotate() { [ -f "$LOG" ] && [ "$(wc -c < "$LOG")" -gt 262144 ] && { mv "$LOG" "$LOG.1"; : > "$LOG"; }; }
sha() { sha256sum "$1" 2>/dev/null | cut -d' ' -f1; }
listening() { netstat -tln 2>/dev/null | grep ":$PORT" | grep -q LISTEN; }
ports() { grep -o 'localPort *= *[0-9]*' "$1" 2>/dev/null | tr -cd '0-9\n' | tr '\n' ' '; }

since_rearm=$REARM_MIN_SECS
rearm_adb() {
  [ "$since_rearm" -ge "$REARM_MIN_SECS" ] || { log "adbd down but re-armed ${since_rearm}s ago - waiting"; return; }
  log "nothing listening on :$PORT -> re-arm tcp adb"
  setprop service.adb.tcp.port "$PORT"
  setprop persist.adb.tcp.port "$PORT"
  setprop ctl.restart adbd
  since_rearm=0
  sleep 10
}

err=""
applied_at=0
restart_for_config=0
pub_sha=""
pub_hb=0

publish() {
  [ -d "$APP_FRP" ] && [ -f "$CONF" ] || return 0
  s=$(sha "$CONF")
  now=$(date +%s)
  [ "$s" = "$pub_sha" ] && [ $((now - pub_hb)) -lt 30 ] && return 0
  {
    echo "at=$now"
    echo "live_sha=$s"
    echo "version=$($BIN --version 2>/dev/null)"
    echo "proxies=$(grep -c '\[\[proxies\]\]' "$CONF" 2>/dev/null)"
    echo "ports=$(ports "$CONF")"
    echo "applied_at=$applied_at"
    echo "bak=$( [ -f "$CONF.bak" ] && echo yes || echo no)"
    echo "err=$err"
  } > "$STATUS.tmp" 2>/dev/null && mv "$STATUS.tmp" "$STATUS" && chmod 0666 "$STATUS"
  cp "$CONF" "$VIEW.tmp" 2>/dev/null && mv "$VIEW.tmp" "$VIEW" && chmod 0666 "$VIEW"
  pub_sha=$s
  pub_hb=$now
}

apply_pending() {
  [ -f "$PENDING" ] || return 0
  sz=$(wc -c < "$PENDING")
  if [ "$sz" -lt 1 ] || [ "$sz" -gt 8192 ]; then
    err="配置大小 ${sz} 字节（限 1-8192）"; rm -f "$PENDING"; log "reject pending: size=$sz"; return 1
  fi
  s=$(sha "$PENDING")
  # the page writes with rename(), but stay stable for one poll before acting
  [ "$s" = "$seen" ] || { seen=$s; return 0; }
  if ! grep -q 'serverAddr' "$PENDING"; then
    err="配置缺少 serverAddr"; rm -f "$PENDING"; log "reject pending: no serverAddr"; return 1
  fi
  if [ "$(grep -c '\[\[proxies\]\]' "$PENDING")" -lt 1 ]; then
    err="配置里没有 [[proxies]]"; rm -f "$PENDING"; log "reject pending: no proxies"; return 1
  fi
  if ! grep -q "$ADB_PAT" "$PENDING" && ! grep -q 'veyra-allow-no-adb' "$PENDING"; then
    err="没有 localPort = $PORT 的代理 = 会断掉远程 adb，已拒绝（真要删就在配置里加一行 # veyra-allow-no-adb）"
    rm -f "$PENDING"; log "reject pending: adb proxy ($PORT) missing"; return 1
  fi
  vout=$(timeout 15 "$BIN" verify -c "$PENDING" 2>&1)
  if [ $? -ne 0 ]; then
    err="frpc verify 失败: $(echo "$vout" | head -2 | tr '\n' ' ')"
    rm -f "$PENDING"; log "reject pending: verify failed: $(echo "$vout" | head -3 | tr '\n' ' ')"; return 1
  fi
  cp "$CONF" "$CONF.bak" 2>/dev/null
  cat "$PENDING" > "$CONF.tmp" && mv "$CONF.tmp" "$CONF" && chmod 0600 "$CONF"
  rm -f "$PENDING"
  applied_at=$(date +%s)
  err=""
  log "config applied sha=$s ports=[$(ports "$CONF")] -> restart frpc (bak saved)"
  restart_for_config=1
  kill "$1" 2>/dev/null
}

rollback() {
  [ -f "$CONF.bak" ] || return 0
  cp "$CONF.bak" "$CONF.tmp" && mv "$CONF.tmp" "$CONF" && chmod 0600 "$CONF"
  applied_at=0
  err="新配置让 frpc 立刻退出，已回滚到上一版"
  log "rolled back to $CONF.bak"
}

applied_at=0
restart_for_config=0
while :; do
  while [ ! -x "$BIN" ] || [ ! -f "$CONF" ]; do sleep 15; done
  rotate
  listening || rearm_adb
  log "start loop_pid=$$ frpc=$($BIN --version 2>/dev/null) adbd=$(getprop init.svc.adbd) tcp_port=$(getprop service.adb.tcp.port) ports=[$(ports "$CONF")]"
  "$BIN" -c "$CONF" >> "$LOG" 2>&1 &
  frpc_pid=$!
  while kill -0 "$frpc_pid" 2>/dev/null; do
    sleep "$POLL"
    since_rearm=$((since_rearm + POLL))
    listening || rearm_adb
    publish
    apply_pending "$frpc_pid"
  done
  wait "$frpc_pid"
  rc=$?
  if [ "$restart_for_config" = 1 ]; then
    # we killed frpc ourselves to pick up the new config - not a failure
    restart_for_config=0
  elif [ "$applied_at" -gt 0 ] && [ $(( $(date +%s) - applied_at )) -le 15 ] && [ "$rc" -ne 0 ]; then
    rollback
  fi
  log "frpc exited rc=$rc -> restart in 3s"
  sleep 3
done
