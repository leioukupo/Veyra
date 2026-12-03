#!/usr/bin/env python3
"""Veyra codex agent -- runs next to a codex checkout and dials out to the hub.

The agent owns the codex process (see `codex_core.py`) and translates hub
commands into codex calls, streaming codex events back to the hub:

    hub -> agent : run{text,id} | approve{approval_id,id} | deny{approval_id,id}
                   | stop{id} | reset{id} | ping{want_status}
    agent -> hub : status{...} | event{event:{...}} | ack{id,ok,error} | pong

Identity: a random `agent.id` generated on first run and persisted, which the
hub pins in its registry. Pairing uses the shared `agent_token`, proven with a
fresh nonce from the hub -- the token itself is never put on the wire.
"""
import argparse
import asyncio
import atexit
import json
import os
import platform
import shutil
import socket
import sys
import uuid

import websockets

import codex_core
from veyra_net import (AGENT_PATH, PROTOCOL, Backoff, RpcChannel, auth_mac,
                       consteq, jloads, load_config, log, new_token,
                       parse_endpoint)

HERE = os.path.dirname(os.path.abspath(__file__))
PENDING_WAIT = 12   # s between retries while a hub waits for approval
DEFAULTS = {
    "hub": "127.0.0.1:8765",         # host[:port] of the hub
    "token": "",                     # hub's pairing token (see hub_state.json)
    "name": "",                      # label shown on the pen / hub page
    "id_file": "agent.id",
    "pid_file": "",                   # single-instance lock; "" = <config dir>/agent.pid
    "workdir": "/root/Veyra",
    "codex_bin": "/root/.vscode-server/extensions/openai.chatgpt-26.1021.22027-linux-x64/bin/linux-x86_64/codex.real",
    # these boxes are meant to run codex with full access: no sandbox, no prompts
    "sandbox": "danger-full-access",
    "approval": "never",
    # where codex keeps its own rollout journals ("" = $CODEX_HOME or ~/.codex)
    "codex_home": "",
    # TLS for a public hub: pin the hub CA/cert with tls_ca (recommended);
    # tls_insecure=1 skips verification, which is only ever fine for a lab hub
    "tls_ca": "",
    "tls_insecure": "0",
}


def tls_context(cfg):
    import ssl as _ssl
    ctx = _ssl.create_default_context()
    ca = cfg.get("tls_ca") or ""
    if ca:
        ctx.load_verify_locations(cafile=ca)
    if cfg.get("tls_insecure") == "1":
        ctx.check_hostname = False
        ctx.verify_mode = _ssl.CERT_NONE
        log("agent", "tls: certificate verification DISABLED (dev only)")
    return ctx


def newest(paths):
    """The newest build wins. A plain string sort gets versions wrong
    (lexically 26.99 > 26.100), so order by the file's mtime -- an extension
    update writes a fresh binary -- with the path as a stable tie-break."""
    paths = list(paths)
    if not paths:
        return paths
    try:
        paths.sort(key=lambda q: (os.path.getmtime(q), q))
    except OSError:
        paths.sort()
    return paths


def resolve_codex(want):
    """Find the codex binary.

    The VS Code extension path changes on every upgrade, so a stale
    `codex_bin=...` must not take the agent down: fall back to PATH, then to the
    newest openai.chatgpt-* extension build on this machine.
    """
    want = (want or "").strip()
    if want and not shim(want):
        # an absolute path is taken at face value; a bare name goes through PATH.
        # (An agent installed next to codex has a ./codex in its own cwd, and a
        # relative path would be resolved against the run's workdir instead.)
        w = want if os.path.isabs(want) else shutil.which(want)
        if w and os.path.isfile(w) and os.access(w, os.X_OK):
            return os.path.abspath(w)
    names = [n for n in (want, "codex", "codex.real") if n]
    if os.name == "nt":
        names = [n + ".exe" for n in names] + names
    for name in names:
        w = shutil.which(name)
        if w and not shim(w):
            return w
    # `codex*` also matches helpers (codex-code-mode-host, codex-path...), so the
    # entry points are searched in order and the newest extension build wins.
    import glob
    homes = ["/root/.vscode-server", os.path.expanduser("~/.vscode-server"),
             os.path.expanduser("~")]
    pats = []
    for home in homes:
        for name in ("codex", "codex.real", "codex-cli"):
            pats.append(os.path.join(home, "extensions/openai.chatgpt-*/bin/*/"))
            pats[-1] += name
        pats += [os.path.join(home, ".local/bin/codex"), "/usr/local/bin/codex"]
    for p in pats:
        cands = newest([c for c in glob.glob(p)
                        if os.path.isfile(c) and not shim(c) and os.access(c, os.X_OK)])
        if cands:
            return cands[-1]
    if os.name == "nt":
        cands = newest(windows_codex(want))
        if cands:
            return cands[-1]
    return want


def shim(path):
    """A Windows npm/VS Code launcher (.cmd/.bat): CreateProcess cannot run it,
    and wrapping it in cmd.exe would make terminate() kill the wrapper and leave
    codex behind, so treat it as unusable and keep looking for the .exe."""
    return os.name == "nt" and str(path).lower().endswith((".cmd", ".bat"))


def windows_codex(want):
    """codex.exe from an npm global install, a standalone install, or the VS
    Code extension (bin/<platform>/codex.exe). Newest path wins."""
    import glob
    roots = [os.path.expandvars("%APPDATA%/npm/node_modules/@openai"),
             os.path.expandvars("%LOCALAPPDATA%/Programs"),
             os.path.expandvars("%LOCALAPPDATA%/codex"),
             os.path.expanduser("~/.vscode/extensions")]
    found = []
    for root in roots:
        if not os.path.isdir(root):
            continue
        for pat in ("**/codex.exe", "openai.chatgpt-*/bin/*/codex.exe"):
            for hit in sorted(glob.glob(os.path.join(root, pat), recursive=True)):
                if os.path.isfile(hit):
                    found.append(hit)
    if not found and want and not shim(want):
        log("agent", "codex not found; set codex_bin to codex.exe (not the npm",
            "shim). Searched:", ", ".join(roots))
    return found


def probe(cfg):
    """Print what this machine would actually run, and exit. Installers use it
    to answer 'is codex already here?' without duplicating the search rules."""
    found = resolve_codex(cfg.get("codex_bin"))
    version, mode = "", "missing"
    if found:
        import subprocess
        try:
            out = subprocess.run([found, "--version"], capture_output=True, timeout=15,
                                 text=True, cwd=cfg.get("workdir") or HERE)
            version = (out.stdout or out.stderr or "").strip().splitlines()[0] if \
                      (out.stdout or out.stderr) else ""
            mode = "ok"
        except Exception as e:
            version = str(e)
            mode = "unusable"
    workdir = (cfg.get("workdir") or "").strip() or HERE
    info = {"codex_bin": found or "", "codex_version": version, "codex_mode": mode,
            "workdir": workdir, "workdir_ok": os.path.isdir(workdir),
            "python": sys.version.split()[0], "os": os.name,
            "websockets": _ws_version()}
    print(json.dumps(info, ensure_ascii=False, indent=2))
    return 0 if found and mode == "ok" and info["workdir_ok"] else 1


def _ws_version():
    try:
        import websockets
        return getattr(websockets, "__version__", "?")
    except Exception:
        return "MISSING"


# A stable home for an agent's identity. An agent installed next to codex moves
# every time the VS Code extension updates (openai.chatgpt-<version>), and a new
# directory would otherwise mean a new agent.id, a re-enrolment and a hub that
# shows the box as "not approved yet". So each agent also mirrors its id here --
# keyed by its name, because one box can legitimately run two agents (two hubs,
# two repos) and they must not start sharing an identity.
def stable_id_path(name):
    safe = "".join(c if c.isalnum() or c in "._-" else "_" for c in (name or "agent"))
    return os.path.join(os.path.expanduser("~"), ".veyra-agent", safe + ".id")


def write_id(path, value):
    try:
        d = os.path.dirname(path)
        if d and not os.path.isdir(d):
            os.makedirs(d, exist_ok=True)
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        os.write(fd, value.encode())
        os.close(fd)
        return True
    except Exception:
        return False


def read_id(path):
    try:
        return open(path, encoding="utf-8").read().strip()
    except Exception:
        return ""


def load_or_make_id(path, name=""):
    stable = stable_id_path(name)
    local = read_id(path)
    if local:
        if not os.path.exists(stable):
            write_id(stable, local)        # mirror once; a pinned id is never replaced
        return local
    # the install directory moved (extension update): adopt the mirrored identity.
    # Only the file for THIS agent name -- an unnamed one would make two agents on
    # one box share an id, which the hub then reads as one flapping connection.
    for cand in (stable,):
        adopted = read_id(cand)
        if adopted:
            log("agent", "adopting this agent's identity from", cand,
                "(the agent directory moved -- a codex/extension update)")
            write_id(path, adopted)
            write_id(stable, adopted)
            return adopted
    v = uuid.uuid4().hex
    write_id(path, v)
    write_id(stable, v)
    return v


def pid_alive(pid):
    """Is this pid still a live process? (Windows has no kill(pid, 0).)"""
    if pid <= 0:
        return False
    if os.name == "nt":
        import ctypes
        kernel32 = ctypes.windll.kernel32
        handle = kernel32.OpenProcess(0x1000, False, pid)   # QUERY_LIMITED_INFORMATION
        if not handle:
            return False
        try:
            code = ctypes.c_ulong()
            if not kernel32.GetExitCodeProcess(handle, ctypes.byref(code)):
                return False
            return code.value == 259                        # STILL_ACTIVE
        finally:
            kernel32.CloseHandle(handle)
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True                                          # exists, just not ours
    # A killed child its parent never waited on still answers kill(0) as a ZOMBIE, and
    # a zombie must not hold the lock (hatest SIGKILLs an agent, then starts a new one).
    try:
        with open("/proc/%d/stat" % pid, encoding="utf-8") as f:
            state = f.read().rsplit(")", 1)[1].split()[0]
        return state != "Z"
    except Exception:
        return True


def acquire_pid_lock(path):
    """Claim this install directory for one agent process.

    The lock is a pid file rather than a process scan, because the scan is not
    answerable from where it would have to run: an unelevated Win32_Process query
    cannot read the command line of a process Task Scheduler started in another
    session, so a caller could not tell "already running" from "not started" --
    and two connections with the same agent.id make the hub flip between them.
    Returns the pid that already holds it, or None once the lock is ours.
    """
    held = 0
    try:
        if os.path.exists(path):
            held = int((open(path, encoding="utf-8").read() or "0").strip() or 0)
    except Exception:
        held = 0
    if held and held != os.getpid() and pid_alive(held):
        return held
    try:
        open(path, "w", encoding="utf-8").write(str(os.getpid()))
        atexit.register(_release_pid_lock, path)
    except Exception as e:
        log("agent", "cannot write the pid lock", path, "-", e)
    return None


def _release_pid_lock(path):
    try:
        if os.path.exists(path) and int((open(path, encoding="utf-8").read()
                                         or "0").strip() or 0) == os.getpid():
            os.remove(path)
    except Exception:
        pass


class Agent:
    def __init__(self, cfg):
        self.cfg = cfg
        if not (cfg.get("workdir") or "").strip():
            cfg["workdir"] = HERE
            log("agent", "workdir not set, using the agent dir:", HERE)
        if not os.path.isdir(cfg["workdir"]):
            log("agent", "workdir", cfg["workdir"], "does not exist")
        found = resolve_codex(cfg["codex_bin"])
        if found != cfg["codex_bin"]:
            log("agent", "codex_bin", repr(cfg["codex_bin"]), "->", repr(found)
                if found else "NOT FOUND")
        cfg["codex_bin"] = found
        codex_core.configure({k: cfg[k] for k in
                              ("workdir", "codex_bin", "sandbox", "approval")})
        self.name = cfg["name"] or socket.gethostname() or ""
        self.agent_id = load_or_make_id(
            cfg["id_file"] if os.path.isabs(cfg["id_file"])
            else os.path.join(HERE, cfg["id_file"]), self.name)
        self.name = self.name or self.agent_id[:8]
        self.codex = None
        self.mode = None
        self._op_lock = None      # one transient app-server at a time
        self.version = "unknown"
        self.busy = False
        self.ws = None
        self.rpc = None
        self.run_id = None           # the in-flight codex run, for stale acks
        self.running = True

    # ------------------------------------------------------------ codex

    async def ensure_codex(self):
        if self.codex is not None:
            proc = getattr(self.codex, "proc", None)
            if proc is not None and getattr(proc, "returncode", None) is not None:
                log("agent", "codex died (rc=%s), restarting" % proc.returncode)
                self.codex = None
            elif proc is None and isinstance(self.codex, codex_core.CodexAppServer):
                self.codex = None
        if self.codex is not None:
            return True
        sink = self.emit
        try:
            app = codex_core.CodexAppServer(sink)
            if await app.start():
                self.codex, self.mode = app, "app-server"
                self.version = app.version
                log("agent", "codex app-server ready:", self.version)
                return True
            await app.stop()
        except Exception as e:
            log("agent", "app-server failed:", repr(e))
        try:
            ex = codex_core.CodexExec(sink)
            if await ex.start():
                self.codex, self.mode = ex, "exec"
                self.version = ex.version
                log("agent", "codex exec fallback:", self.version)
                return True
        except Exception as e:
            log("agent", "codex exec failed:", repr(e))
        self.codex, self.mode = None, None
        self.version = "unavailable"
        log("agent", "codex unavailable:", repr(self.cfg["codex_bin"]),
            "(the agent stays connected; runs will report it)")
        return False

    async def emit(self, e):
        """codex event -> hub (the hub re-broadcasts it to routed pens)."""
        if e.get("type") in ("final", "error") or (e.get("type") == "state"
                                                   and e.get("s") in
                                                   ("done", "error", "idle")):
            self.busy = False
        ws = self.ws
        if ws is None:
            return                      # mid-reconnect: the turn is orphaned
        try:
            await ws.send(json.dumps({"type": "event", "event": e},
                                     ensure_ascii=False))
        except Exception as err:
            log("agent", "emit failed:", repr(err))

    async def do(self, m):
        """Handle one hub command; returns (ok, error)."""
        t = m.get("type")
        if t == "run":
            text = (m.get("text") or "").strip()
            if not text:
                return False, "empty prompt"
            if self.busy:
                return False, "busy: a run is already active"
            if not await self.ensure_codex():
                return False, "codex unavailable on %s" % self.name
            c = self.codex
            try:
                if isinstance(c, codex_core.CodexAppServer):
                    if c.new_thread_next or c.thread_id is None:
                        if not await c.new_thread():
                            return False, "codex thread/start failed"
                    if await c.start_turn(text) is None:
                        return False, "codex turn/start failed"
                else:
                    await c.new_thread()
                    if await c.start_turn(text) is None:
                        return False, "codex exec failed"
            except Exception as e:
                return False, "codex: %r" % (e,)
            self.busy = True
            log("agent", "run started:", text[:120])
            return True, None
        if t in ("approve", "deny"):
            if self.codex is None:
                return False, "no codex session"
            aid = m.get("approval_id") or m.get("rid") or m.get("id")
            self.codex.respond_approval(str(aid or ""), t == "approve")
            log("agent", t, "sent for approval", aid)
            return True, None
        if t == "stop":
            if self.codex is not None:
                await self.codex.interrupt()
            self.busy = False
            self.run_id = None
            log("agent", "stopped")
            return True, None
        if t in ("sessions_req", "session_req", "session_archive_req",
                 "session_del_req"):
            # reading hundreds of rollout files must not stall the codex pipe:
            # answer as an event, from a worker thread
            asyncio.ensure_future(self.serve_sessions(t, m))
            return True, None
        if t == "reset":
            if not await self.ensure_codex():
                return False, "codex unavailable"
            if isinstance(self.codex, codex_core.CodexAppServer):
                self.codex.new_thread_next = True
            log("agent", "thread reset (next run starts a new one)")
            return True, None
        return False, "unknown command %r" % t

    async def codex_thread_op(self, method, tid):
        """Let codex archive/delete one of its own threads.

        codex keeps an index (`state_*.sqlite.threads`) plus a history store, and
        the journal file is what `thread/read` replays. Removing only the file --
        what this used to do -- leaves an indexed thread with no journal, which the
        Codex panel then lists as an untitled "new chat" that fails to open.
        thread/delete and thread/archive keep file, index and history in step.

        Uses the agent's long-lived app-server when one is up; otherwise a
        transient one, so an exec-mode agent still does the right thing.
        """
        if not tid:
            return False, "no thread id for that key"
        live = (isinstance(self.codex, codex_core.CodexAppServer)
                and self.codex.proc is not None)
        if live:
            _res, err = await self.codex.call(method, {"threadId": tid}, timeout=20)
            if err is None and method == "thread/delete" \
                    and tid == self.codex.thread_id:
                self.codex.new_thread_next = True   # never append to a deleted thread
                log("agent", "that was our live thread; the next run starts a new one")
            return (err is None), (err or "")
        if self._op_lock is None:
            self._op_lock = asyncio.Lock()
        async with self._op_lock:
            srv = codex_core.CodexAppServer(lambda e: None)
            try:
                if not await srv.start():
                    return False, "app-server unavailable"
                _res, err = await srv.call(method, {"threadId": tid}, timeout=20)
                return (err is None), (err or "")
            except Exception as e:
                return False, repr(e)
            finally:
                await srv.stop()

    async def prune_ghosts(self, ghosts):
        """Drop codex index rows whose journal is already gone (untitled ghosts).

        Index only -- never codex's thread/delete. That call is broader than the
        row: it also removes every other rollout that belongs to the thread, and a
        ghost is by definition only a broken *pointer*, so the sibling journals
        (still readable here) would be collateral damage. Nothing on disk moves.
        """
        import codex_sessions as cs
        if not ghosts:
            return 0
        done = await asyncio.get_event_loop().run_in_executor(
            None, cs.index_remove, self.cfg,
            [g.get("id") or "" for g in ghosts])
        if done:
            log("agent", "pruned", done, "ghost codex index row(s) (no files touched)")
        return done or 0

    async def serve_sessions(self, kind, m):
        """List / read the codex conversations already recorded on this machine."""
        try:
            import codex_sessions as cs
            loop = asyncio.get_event_loop()
            if kind == "sessions_req":
                rows = await loop.run_in_executor(
                    None, cs.list_sessions, self.cfg, m.get("limit") or 30,
                    m.get("workdir") or "")
                ghosts = await loop.run_in_executor(None, cs.stale_rows, self.cfg)
                pruned = await self.prune_ghosts(ghosts) if ghosts else 0
                log("agent", "sessions:", len(rows), "under",
                    ",".join(cs.sessions_root(self.cfg)),
                    ("(pruned %d ghost)" % pruned) if pruned else "")
                await self.emit({"type": "sessions", "sessions": rows,
                                 "rid": m.get("id"),
                                 "roots": cs.sessions_root(self.cfg),
                                 "ghosts": len(ghosts), "pruned": pruned})
            elif kind == "session_archive_req":
                key = m.get("key") or ""
                tid = await loop.run_in_executor(None, cs.thread_id_for,
                                                 self.cfg, key)
                ok, why = await self.codex_thread_op("thread/archive", tid)
                via = "codex"
                if ok and not await loop.run_in_executor(
                        None, cs.index_is_archived, self.cfg, tid):
                    ok = False          # it answered, but nothing actually moved
                if not ok:
                    res = await loop.run_in_executor(None, cs.archive_session,
                                                     self.cfg, key)
                    ok, via = bool(res.get("ok")), "file"
                    why = res.get("error") or ""
                await self.emit({"type": "session_op", "op": "archive",
                                 "key": key, "rid": m.get("id"),
                                 "ok": ok, "error": why, "via": via,
                                 "id": tid or ""})
                log("agent", "archive session", str(key)[-24:],
                    "ok via " + via if ok else "failed: " + why)
            elif kind == "session_del_req":
                key = m.get("key") or ""
                tid = await loop.run_in_executor(None, cs.thread_id_for,
                                                 self.cfg, key)
                ok, why = await self.codex_thread_op("thread/delete", tid)
                via = "codex"
                if ok:
                    # codex owns the index, but not every build drops the row, and
                    # this key may be a journal of the same thread it never needed:
                    # sweep both, otherwise the panel keeps an untitled ghost.
                    def sweep():
                        left = cs.journal_path(self.cfg, key)
                        if left:
                            try:
                                os.remove(left)
                            except Exception as e:
                                log("agent", "journal sweep failed:", repr(e))
                        if cs.index_has(self.cfg, tid):
                            cs.index_remove(self.cfg, [tid])
                    await loop.run_in_executor(None, sweep)
                if not ok:
                    res = await loop.run_in_executor(None, cs.delete_session,
                                                     self.cfg, key)
                    ok, via = bool(res.get("ok")), "file"
                    why = res.get("error") or ""
                    tid = tid or res.get("id") or ""
                await self.emit({"type": "session_op", "op": "delete",
                                 "key": key, "rid": m.get("id"),
                                 "ok": ok, "error": why, "via": via,
                                 "id": tid or ""})
                log("agent", "delete session", str(key)[-24:],
                    "ok via " + via if ok else "failed: " + why)
            else:
                d = await loop.run_in_executor(
                    None, cs.session_detail, self.cfg,
                    m.get("session") or m.get("key") or "",
                    m.get("max_msgs") or 60, m.get("skip") or 0)
                if d is None:
                    await self.emit({"type": "error", "rid": m.get("id"),
                                     "message": "no such codex session"})
                else:
                    await self.emit({"type": "session", "session": d,
                                     "rid": m.get("id")})
        except Exception as e:
            log("agent", "sessions failed:", repr(e))
            await self.emit({"type": "error", "rid": m.get("id"),
                             "message": "sessions: %r" % e})

    def status(self):
        st = {"type": "status", "name": self.name, "host": socket.gethostname(),
              "platform": platform.system().lower(), "workdir": self.cfg["workdir"],
              "codex": self.version, "mode": self.mode or "none",
              "busy": self.busy, "protocol": PROTOCOL,
              "agent_version": "veyra-agent/1.0"}
        try:
            st["load1"] = round(os.getloadavg()[0], 2)
        except Exception:
            pass
        try:
            du = shutil.disk_usage(self.cfg["workdir"])
            st["disk_free_gb"] = round(du.free / 1e9, 1)
        except Exception:
            pass
        return st

    # ------------------------------------------------------------- connect

    async def run_forever(self):
        bo = Backoff()
        while self.running:
            try:
                await self.connect_once()
                bo.reset()
            except asyncio.CancelledError:
                raise
            except Exception as e:
                log("agent", "hub session ended:", repr(e))
            if not self.running:
                break
            d = bo.next()
            log("agent", "reconnecting to hub in %.0fs" % d)
            await asyncio.sleep(d)
        if self.codex is not None:
            await self.codex.stop()

    async def connect_once(self):
        token = self.cfg["token"]
        if not token:
            log("agent", "no pairing token: copy hub_state.json agent_token "
                         "into agent.config (token=...)")
        scheme, host, port, extra = parse_endpoint(self.cfg["hub"], 8765)
        url = "%s://%s:%d%s" % (scheme, host, port, extra or AGENT_PATH)
        log("agent", "dialing hub", url, "as", self.name)
        ctx = tls_context(self.cfg) if scheme == "wss" else None
        async with websockets.connect(url, ssl=ctx, ping_interval=20,
                                      ping_timeout=20, close_timeout=5,
                                      max_size=2 ** 21) as ws:
            self.ws = ws
            self.rpc = RpcChannel(ws, "hub")
            first = jloads(await asyncio.wait_for(ws.recv(), timeout=20)) or {}
            if first.get("type") != "challenge":
                log("agent", "hub spoke first with", first.get("type"))
                return
            nonce = first.get("nonce") or ""
            if not consteq(first.get("hub_mac"),
                           auth_mac(token, "hub", nonce)):
                log("agent", "hub failed the token challenge -- refusing "
                             "(wrong token or an impostor hub)")
                return
            await ws.send(json.dumps({
                "type": "auth", "agent_id": self.agent_id, "name": self.name,
                "mac": auth_mac(token, "agent", nonce, self.agent_id),
                "info": self.status()}, ensure_ascii=False))
            ok = jloads(await asyncio.wait_for(ws.recv(), timeout=20)) or {}
            if ok.get("type") == "auth_pending":
                # A hub with closed enrolment keeps us in its pending queue: keep
                # dialing so the operator can approve this machine from the hub
                # page or the pen's Codex card, and we join straight away.
                log("agent", "hub knows this machine but has not approved it:",
                    ok.get("message") or "")
                log("agent", "approve it (agent_id", self.agent_id[:8] + "...) -- retrying in",
                    PENDING_WAIT, "s")
                await asyncio.sleep(PENDING_WAIT)
                return
            if ok.get("type") != "auth_ok":
                log("agent", "hub rejected the agent:",
                    (ok.get("message") or ok.get("type")))
                await asyncio.sleep(4)          # avoid an enrolment-flap loop
                return
            log("agent", "paired with hub, agent_id", self.agent_id[:8])
            await self.ensure_codex()
            await ws.send(json.dumps(self.status(), ensure_ascii=False))
            await self.read_loop(ws)

    async def read_loop(self, ws):
        async for raw in ws:
            m = jloads(raw)
            if m is None:
                continue
            if self.rpc.resolve(m):
                continue
            t = m.get("type")
            if t == "ping":
                if self.codex is None:
                    await self.ensure_codex()      # a fixed codex_bin heals itself
                await ws.send(json.dumps({"type": "pong"}))
                if m.get("want_status"):
                    await ws.send(json.dumps(self.status(), ensure_ascii=False))
            elif t in ("run", "approve", "deny", "stop", "reset",
                       "sessions_req", "session_req", "session_archive_req",
                       "session_del_req"):
                ok, err = await self.do(m)
                await ws.send(json.dumps({"type": "ack",
                                          "id": str(m.get("id") or ""),
                                          "ok": ok, "error": err},
                                         ensure_ascii=False))
                await ws.send(json.dumps(self.status(), ensure_ascii=False))
            elif t in ("ack", "pong", "auth_ok"):
                pass
            else:
                log("agent", "unsolicited from hub:", str(m)[:160])


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--config", default=os.path.join(HERE, "agent.config"))
    ap.add_argument("--hub", default=None)
    ap.add_argument("--name", default=None)
    ap.add_argument("--token", default=None)
    ap.add_argument("--workdir", default=None)
    ap.add_argument("--codex_bin", default=None,
                    help="override codex_bin for this run (used by --probe)")
    ap.add_argument("--probe", action="store_true",
                    help="print the resolved codex/deps for this machine and exit")
    a = ap.parse_args()
    cfg = load_config(a.config, DEFAULTS)
    for k in ("hub", "name", "token", "workdir", "codex_bin"):
        if getattr(a, k) is not None:
            cfg[k] = getattr(a, k)
    if a.probe:
        sys.exit(probe(cfg))
    # the lock belongs to the INSTALL, and one directory can hold several configs
    # (hatest does), so the default follows the config file rather than agent.py
    lock = (cfg.get("pid_file") or "").strip()
    lock = (lock if os.path.isabs(lock)
            else os.path.join(os.path.dirname(os.path.abspath(a.config)), "agent.pid"))
    other = acquire_pid_lock(lock)
    if other:
        log("agent", "another agent (pid %s) already owns this install -- exiting."
            " Two connections with one agent.id make the hub flip between them, which"
            " looks like an offline machine." % other)
        sys.exit(3)                       # agent-loop.cmd stops rather than fighting
    ag = Agent(cfg)
    stop = asyncio.get_event_loop().create_future()
    loop = asyncio.get_event_loop()
    import signal
    for s in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(s, stop.set_result, None)
        except Exception:
            pass
    task = asyncio.ensure_future(ag.run_forever())
    await stop
    ag.running = False
    task.cancel()
    try:
        await task
    except Exception:
        pass
    log("agent", "bye")


if __name__ == "__main__":
    try:
        asyncio.run(main())        # 3.7+; get_event_loop() is deprecated and noisy
    except KeyboardInterrupt:
        pass
