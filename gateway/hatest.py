#!/usr/bin/env python3
"""Hub + agent acceptance suite (no model, no real codex, no network egress).

Verifies the cloud topology the pen actually uses:

  cloud hub  <-  pen (ws/wss, optional pen_token)
     ^  agents dial out (NAT-friendly, pairing token, challenge both ways)

Run:  ./hatest.py            (exit 0 = every check passed)
"""
import asyncio
import json
import os
import shutil
import signal
import sqlite3
import subprocess
import sys
import time

import ssl as sslmod
import websockets

HERE = os.path.dirname(os.path.abspath(__file__))
TMP = "/tmp/veyra_hatest"
FAKE = os.path.join(HERE, "fake_codex.py")
results = []
procs = []
# set by --hub-url: run the whole suite against an already deployed hub
REMOTE = {"url": None, "port": None, "host": None, "agent_token": None,
          "pen_token": None, "tls": False}


def target(port, tls=False):
    """In remote mode every hub endpoint is the deployed one, whatever port a
    test passed (it also rewrites the host + scheme)."""
    if REMOTE["url"]:
        return REMOTE["host"], REMOTE["port"], REMOTE["tls"]
    return "127.0.0.1", port, tls


def wr(path, lines):
    with open(path, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")


def spawn(cmd, log, env=None):
    fh = open(log, "w")
    # a hermetic HOME: an agent mirrors its identity into ~/.veyra-agent, and a test
    # agent must never adopt (or hand out) the developer's own machine identity
    if "HOME" not in (env or {}):
        home = os.path.join(TMP, "home")
        os.makedirs(home, exist_ok=True)
        env = {**(env or {}), "HOME": home, "USERPROFILE": home}
    # a new session per child: cleanup can then kill the whole tree (an agent
    # leaves a live `codex app-server` behind otherwise) and never shoots itself
    p = subprocess.Popen(cmd, cwd=HERE, stdout=fh, stderr=subprocess.STDOUT,
                         start_new_session=True, env={**os.environ, **(env or {})})
    procs.append((p, fh))
    return p


def port_free(port):
    import socket
    with socket.socket() as sk:
        return sk.connect_ex(("127.0.0.1", port)) != 0


def preflight():
    """Leftover hub/agent processes from an earlier run poison every assertion."""
    for p in (18901, 18902, 18903, 18904, 18905, 18906, 18907):
        if not port_free(p):
            raise SystemExit("test port %d is already in use -- kill the leftover "
                             "hub/agent (pgrep -f '[h]ub.py') and rerun" % p)


def mk_hub(port, **over):
    if REMOTE["url"]:
        return port, REMOTE["agent_token"]
    cfg = os.path.join(TMP, "hub-%d.config" % port)
    lines = ["port=%d" % port, "state_file=%s/hub-%d.json" % (TMP, port),
             "allow_new_agents=1", "heartbeat_s=2", "agent_stale_s=6"]
    for k, v in over.items():
        lines.append("%s=%s" % (k, v))
    wr(cfg, lines)
    p = spawn([sys.executable, "hub.py", "--config", cfg],
              "%s/hub-%d.log" % (TMP, port), env={"HUB_QUIET": "1"})
    for _ in range(80):
        if p.poll() is not None:
            raise SystemExit("hub %d exited at once:\n%s"
                             % (port, open("%s/hub-%d.log" % (TMP, port)).read()[-400:]))
        try:
            with open("%s/hub-%d.json" % (TMP, port)) as f:
                tok = json.load(f)["agent_token"]
        except Exception:
            time.sleep(0.25)
            continue
        if tok and not port_free(port):
            # A state file alone is not proof of a live hub: a hub that fails to
            # bind (a port another case already took) writes it and then dies, and
            # every later assertion silently talks to the *other* hub.
            return port, tok
        time.sleep(0.25)
    raise SystemExit("hub %d never listened on %d (log: %s)"
                     % (port, port, open("%s/hub-%d.log" % (TMP, port)).read()[-400:]))


def hub_token(port):
    for _ in range(40):
        try:
            with open("%s/hub-%d.json" % (TMP, port)) as f:
                t = json.load(f)["agent_token"]
            if t:
                return t
        except Exception:
            time.sleep(0.25)
    raise SystemExit("no token in hub-%d.json" % port)


DAY = os.path.join("sessions", "2026", "12", "02")
GHOST_ID = "dddd0004-0000-0000-0000-000000000004"
IDX_TITLE = "面板里的标题（索引优先）"
FILE_ONLY = "只有会话文件里有的一句话"
SIBLING = "同线程里还存在的那个会话文件"


def mk_sessions(home):
    """Three codex rollout journals in the real layout (sessions/YYYY/MM/DD/
    rollout-*.jsonl) **plus codex's own thread index** (`state_5.sqlite.threads`) --
    the index is what that machine's Codex panel lists, and a row whose journal is
    gone is an untitled ghost that opens nowhere. One journal deliberately has a
    different title in the index, and one index row is such a ghost.
    """
    day = os.path.join(home, DAY)
    os.makedirs(day, exist_ok=True)

    def one(tid, stamp, user, reply, calls=1):
        path = os.path.join(day, "rollout-%s-%s.jsonl" % (stamp.replace(":", "-"), tid))
        with open(path, "w", encoding="utf-8") as f:
            def w(obj):
                f.write(json.dumps(obj, ensure_ascii=False) + chr(10))
            w({"timestamp": stamp, "type": "session_meta",
               "payload": {"id": tid, "session_id": tid, "timestamp": stamp,
                           "cwd": TMP, "source": "test", "cli_version": "9.9"}})
            w({"timestamp": stamp, "type": "response_item",
               "payload": {"type": "message", "role": "user",
                           "content": [{"type": "input_text", "text": user}]}})
            for _ in range(calls):
                w({"timestamp": stamp, "type": "response_item",
                   "payload": {"type": "function_call", "name": "exec_command",
                               "arguments": "{\"cmd\":\"ls\"}"}})
            w({"timestamp": stamp, "type": "response_item",
               "payload": {"type": "message", "role": "assistant",
                           "content": [{"type": "output_text", "text": reply}]}})
        return path

    now = int(time.time())
    p1 = one("aaaa0001-0000-0000-0000-000000000001", "2026-12-02T10-00-00",
             "把 README 加一节 Hub 部署", "已经加好了")
    p2 = one("bbbb0002-0000-0000-0000-000000000002", "2026-12-02T11-00-00",
             "修 hub 的批准流程", "修好了", calls=3)
    p3 = one("cccc0003-0000-0000-0000-000000000003", "2026-12-02T12-00-00",
             FILE_ONLY, "嗯", calls=0)
    # the ghost's own row points at a missing file, but the same thread still has
    # a readable journal under another name -- cleaning the row must not eat it
    p4 = one(GHOST_ID, "2026-12-02T13-00-00", SIBLING, "还在", calls=0)
    con = sqlite3.connect(os.path.join(home, "state_5.sqlite"))
    con.execute("create table threads(id TEXT PRIMARY KEY, rollout_path TEXT NOT NULL,"
                " created_at INTEGER, updated_at INTEGER, source TEXT,"
                " model_provider TEXT, cwd TEXT, title TEXT, sandbox_policy TEXT,"
                " approval_mode TEXT, archived INTEGER DEFAULT 0,"
                " first_user_message TEXT DEFAULT '', preview TEXT DEFAULT '',"
                " name TEXT DEFAULT '', history_mode TEXT DEFAULT 'paginated')")
    for tid, path, title in (("aaaa0001-0000-0000-0000-000000000001", p1,
                              "把 README 加一节 Hub 部署"),
                             ("bbbb0002-0000-0000-0000-000000000002", p2,
                              "修 hub 的批准流程"),
                             ("cccc0003-0000-0000-0000-000000000003", p3, IDX_TITLE)):
        con.execute("insert into threads(id,rollout_path,created_at,updated_at,source,"
                    "model_provider,cwd,title,sandbox_policy,approval_mode,preview)"
                    " values(?,?,?,?,?,?,?,?,?,?,?)",
                    (tid, path, now - 7200, now - 600, "test", "apigateway", TMP,
                     title, "{}", "never", title))
    # a ghost: the index still lists it, the journal is gone
    con.execute("insert into threads(id,rollout_path,created_at,updated_at,source,"
                "model_provider,cwd,title,sandbox_policy,approval_mode,preview)"
                " values(?,?,?,?,?,?,?,?,?,?,?)",
                (GHOST_ID, os.path.join(home, DAY, "rollout-2026-12-01T09-00-00-%s"
                                        ".jsonl" % GHOST_ID), now - 90000, now - 86400,
                 "test", "apigateway", TMP, "早就没了的那次对话", "{}", "never",
                 "早就没了的那次对话"))
    con.commit()
    con.close()
    return home


def index_ids(home):
    con = sqlite3.connect(os.path.join(home, "state_5.sqlite"))
    try:
        return {r[0] for r in con.execute("select id from threads")}
    finally:
        con.close()


def mk_agent(port, name, token=None, hub_port=None, env=None, local=False, **over):
    """`env` drives fake_codex (HOLD/APPROVE/ANSWER); the config file cannot.
    An explicit hub_port other than the primary one stays local -- that is how
    the impostor-hub and self-signed-TLS cases get to dial something else."""
    token = token or (REMOTE["agent_token"] if REMOTE["url"] else hub_token(hub_port or port))
    remote = bool(REMOTE["url"]) and not local
    hub_ep = REMOTE["url"].split("://", 1)[1] if remote else "127.0.0.1:%d" % (hub_port or port)
    cfg = os.path.join(TMP, "agent-%s.config" % name)
    lines = ["hub=%s" % hub_ep, "token=%s" % token,
             "name=%s" % name, "id_file=%s/%s.id" % (TMP, name),
             "pid_file=%s/agent-%s.pid" % (TMP, name),
             "workdir=%s" % TMP, "codex_bin=%s" % FAKE, "approval=on-request",
             "sandbox=workspace-write"]
    for k, v in over.items():
        lines.append("%s=%s" % (k, v))
    wr(cfg, lines)
    return spawn([sys.executable, "agent.py", "--config", cfg],
                 "%s/agent-%s.log" % (TMP, name), env=env)


def verify_public_cert(host, port):
    """Handshake like a phone does: system trust store, hostname verification on."""
    import socket as _sock
    import ssl as _ssl
    try:
        ctx = _ssl.create_default_context()
        with ctx.wrap_socket(_sock.create_connection((host, port), timeout=10),
                             server_hostname=host) as s:
            cert = s.getpeercert()
            iss = dict(x[0] for x in cert.get("issuer", ()))
            return True, "%s / TLS%s" % (iss.get("organizationName", "?")
                                         + "-" + iss.get("commonName", "?"),
                                         s.version()[3:])
    except Exception as e:
        return False, repr(e)


def http_get(port, path, tls=False, headers=None):
    import http.client
    host, port, tls = target(port, tls)
    if tls:
        ctx = sslmod.create_default_context()
        ctx.check_hostname = False
        ctx.verify_mode = sslmod.CERT_NONE
        c = http.client.HTTPSConnection(host, port, context=ctx, timeout=5)
    else:
        c = http.client.HTTPConnection(host, port, timeout=5)
    c.request("GET", path, headers=headers or {})
    r = c.getresponse()
    body = r.read().decode()
    c.close()
    return r.status, body


async def wait_until(fn, timeout=15.0, what="condition"):
    end = time.time() + timeout
    while time.time() < end:
        try:
            v = fn()
        except Exception:
            v = None
        if v:
            return v
        await asyncio.sleep(0.2)
    raise AssertionError("timeout waiting for " + what)


def api(port, path):
    """GET a hub API path, presenting the pen token when the hub demands one."""
    tok = REMOTE["pen_token"]
    return json.loads(http_get(port, path + (("?token=" + tok) if tok else ""))[1])


def agents_of(port, tls=False, token=None):
    path = "/api/agents" + (("?" + "token=" + (token or REMOTE["pen_token"] or ""))
                            if (token or REMOTE["pen_token"]) else "")
    st, body = http_get(port, path, tls)
    if st != 200:
        return None
    return json.loads(body)["agents"]


class Pen:
    def __init__(self, port, tls=False, token=None):
        host, port, tls = target(port, tls)
        self.url = "%s://%s:%d/" % ("wss" if tls else "ws", host, port)
        # against a deployed hub the pen must authenticate unless the test asks
        # for the unauthenticated case explicitly (token="")
        self.token = token if token is not None else (REMOTE["pen_token"] or "")
        self.ev = []
        self.ws = None
        self.task = None
        self.ctx = None
        if tls:
            self.ctx = sslmod.create_default_context()
            self.ctx.check_hostname = False
            self.ctx.verify_mode = sslmod.CERT_NONE

    async def __aenter__(self):
        self.ws = await websockets.connect(self.url, ssl=self.ctx, max_size=2 ** 22)
        self.task = asyncio.ensure_future(self._pump())
        return self

    async def __aexit__(self, *a):
        self.task.cancel()
        try:
            await self.ws.close()
        except Exception:
            pass

    async def _pump(self):
        async for raw in self.ws:
            o = json.loads(raw)
            self.ev.append(o)

    async def send(self, **o):
        await self.ws.send(json.dumps(o, ensure_ascii=False))

    async def hi(self, agent=None):
        o = {"type": "hello"}
        if self.token:
            o["token"] = self.token
        if agent:
            o["agent"] = agent
        await self.send(**o)

    def find(self, t, **match):
        for e in self.ev:
            if e.get("type") == t and all(e.get(k) == v for k, v in match.items()):
                return e
        return None

    async def expect(self, t, timeout=15.0, **match):
        def chk():
            return self.find(t, **match)
        return await wait_until(chk, timeout, "%s %s" % (t, match))

    def count_of(self, t):
        return len([e for e in self.ev if e.get("type") == t])

    async def expect_next(self, t, before, timeout=15.0):
        """The newest frame of `t`, but only once one more has actually arrived --
        paging answers all look alike, so matching by type would re-read window 1."""
        def chk():
            hits = [e for e in self.ev if e.get("type") == t]
            return hits[-1] if len(hits) > before else None
        return await wait_until(chk, timeout, "%s window #%d" % (t, before + 1))


def live(name):
    """The online entry for an agent name (offline leftovers stay in the registry)."""
    for a in (agents_of(18901) or []):
        if a["name"] == name and a["online"]:
            return a
    return None


async def use(pen, name):
    """Pin the pen to one test agent: a deployed hub may also serve real ones."""
    await pen.send(type="select", agent=name)
    await pen.expect("state", s="idle", agent=name, timeout=10)


def note(name, detail=""):
    print("  NOTE   " + name + ("  · " + str(detail) if detail else ""), flush=True)


def check(name, ok, detail=""):
    results.append((name, bool(ok), detail))
    print(("  PASS  " if ok else "  FAIL  ") + name + (("  · " + str(detail)) if detail else ""), flush=True)


async def smoke_run():
    """Deployment check against a production hub.

    A hardened hub keeps `allow_new_agents=0`, so test agents cannot enrol here;
    what matters is that the public entry works: TLS, both tokens, the fleet
    view, and one real codex turn end to end.
    """
    from veyra_net import parse_endpoint as pe
    check("endpoint parsing: wss://host means :443, plain host means the hub port",
          pe("wss://hub.example.com", 8765)[2] == 443
          and pe("hub.example.com", 8765)[2] == 8765
          and pe("wss://hub.example.com/ws/agent", 8765)[3] == "/ws/agent")
    st, body = http_get(0, "/health", tls=REMOTE["tls"])
    j = json.loads(body) if st == 200 else {}
    check("hub /health answers over TLS", st == 200 and j.get("role") == "hub",
          "%d %s" % (st, j.get("role")))
    check("health stays minimal without a token",
          j.get("auth") == "pen_token required", j.get("auth"))
    ok, why = verify_public_cert(REMOTE["host"], REMOTE["port"])
    check("cert validates against the system CA store (no pinning, hostname on)",
          ok, why)
    try:
        async with websockets.connect("ws://%s:%d/" % (REMOTE["host"], REMOTE["port"]),
                                      max_size=2 ** 22) as ws:
            plain = True
    except Exception as e:
        plain = False
        why2 = e.__class__.__name__
    check("the public port refuses a plaintext ws (TLS only)", not plain,
          "accepted plaintext!" if plain else why2)
    st, _b = http_get(0, "/api/agents", tls=REMOTE["tls"])
    check("fleet API is behind the pen token", st in (401, 403), st)
    st, body = http_get(0, "/agent/manifest.json", tls=REMOTE["tls"])
    check("the deployed hub serves the agent bundle over TLS",
          st == 200 and "agent.py" in json.loads(body).get("files", {}), st)
    ags = [a for a in (agents_of(0, tls=REMOTE["tls"]) or []) if a["online"]]
    check("fleet shows an online codex agent", bool(ags),
          [(a["name"], a.get("codex"), a.get("mode")) for a in ags])
    async with Pen(0, tls=REMOTE["tls"]) as pen:
        await pen.hi()
        okmsg = await pen.expect("hello_ok", timeout=15)
        check("pen hello -> hello_ok routed to an agent",
              bool(okmsg) and bool(okmsg.get("agent")),
              "routed=%s codex=%s" % (okmsg.get("agent"), okmsg.get("codex")))
        await pen.send(type="run", text="只用一句话回答：1+1 等于几？不要读写任何文件。")
        fin = await pen.expect("final", timeout=90)
        check("a real codex turn round-trips over the public TLS hub",
              bool(fin) and len(fin.get("text", "")) > 0,
              (fin or {}).get("text", "")[:70])


async def run():
    # ---------------- hub + 2 agents (one "cloud", one behind NAT at home) -----
    h1, tok = mk_hub(18901)
    from veyra_net import parse_endpoint as pe
    check("endpoint parsing: wss://host means :443, plain host means the hub port",
          pe("wss://hub.example.com", 8765)[2] == 443
          and pe("hub.example.com", 8765)[2] == 8765
          and pe("wss://hub.example.com/ws/agent", 8765)[3] == "/ws/agent"
          and pe("10.0.0.5:9000", 8765)[1:] [:2] == ("10.0.0.5", 9000),
          pe("wss://hub.example.com", 8765))
    check("hub answers /health without a token",
          http_get(18901, "/health")[0] == 200)
    check("fleet endpoint answers", agents_of(18901) is not None)

    # ---- the bundle endpoint: a new codex box installs with one command -----
    import hashlib as _h
    st, body = http_get(18901, "/agent/manifest.json")
    man = json.loads(body) if st == 200 else {}
    files = man.get("files") or {}
    check("hub publishes an agent bundle manifest", "agent.py" in files,
          "bundle=%s %d files" % (man.get("bundle"), len(files)))
    mism = []
    for name, meta in files.items():
        if not meta.get("sha256"):
            continue
        path = "/" + name if name.endswith((".sh", ".ps1")) else "/agent/" + name
        st2, raw = http_get(18901, path)
        if st2 != 200 or _h.sha256(raw.encode()).hexdigest() != meta["sha256"]:
            mism.append(name)
    check("every published file matches its sha256", not mism, mism or sorted(files))
    st, unit = http_get(18901, "/agent/veyra-agent.service")
    check("the bundle ships the systemd unit, so a one-line install persists",
          st == 200 and "__DIR__" in unit and "ExecStart=" in unit,
          "%d bytes" % len(unit))
    st, served = http_get(18901, "/agent/agent.config")
    check("the served agent.config is a template (pairing token never leaves)",
          st == 200 and tok not in served and "token=\n" in served,
          "%d bytes" % len(served))
    st, _b = http_get(18901, "/agent/hub.config")
    check("hub.config (the tokens) is unreachable through the bundle", st == 404, st)
    st, _b = http_get(18901, "/agent/..%2Fhub.config")
    check("bundle paths are an allowlist (no traversal)", st == 404, st)
    for name in ("/install-agent.sh", "/install-agent.ps1"):
        st, _b = http_get(18901, name)
        check("installer served: %s" % name, st == 200, st)
    st, sh_txt = http_get(18901, "/install-agent.sh")
    check("the served installer knows its own hub, so the one-liner needs no --hub",
          st == 200 and 'HUB="http://127.0.0.1:18901"' in sh_txt,
          [l for l in sh_txt.splitlines() if l.startswith("HUB")])
    st, ps_txt = http_get(18901, "/install-agent.ps1")
    check("same for the Windows installer", st == 200
          and '[string]$Hub      = "http://127.0.0.1:18901"' in ps_txt,
          [l.strip() for l in ps_txt.splitlines() if "$Hub" in l][:1])

    mk_agent(18901, "alpha", env={"FAKE_CODEX_HOLD": "2.0"},   # this machine's box
             codex_home=mk_sessions(os.path.join(TMP, "codexhome")))
    mk_agent(18901, "beta", tok, env={"FAKE_CODEX_HOLD": "2.0"})  # a second box
    # remote mode shares the hub with the production agent, so match by name
    mine = lambda: [a for a in (agents_of(18901) or [])
                    if a["name"] in ("alpha", "beta") and a["online"]]
    ags = await wait_until(mine, 30, "the two test agents online")
    check("two agents dial in and get registered", len(ags) == 2,
          sorted(a["name"] for a in ags))
    check("agent reports its codex + workdir",
          all(a["codex"] == "fake_codex/9.9" and a["workdir"] == TMP for a in ags),
          ags[0].get("codex"))
    check("agent ids are pinned in the hub registry (TOFU enrolment)",
          all(a.get("pinned") for a in ags))
    # one install = one agent. The pid lock must refuse a second process: two
    # connections with the same agent.id make the hub flip between them, and an
    # installer cannot even see the first one (cross-session CommandLine is NULL).
    spawn([sys.executable, "agent.py", "--config", TMP + "/agent-alpha.config"],
          "%s/agent-dup.log" % TMP)
    await asyncio.sleep(2.5)
    dup = open("%s/agent-dup.log" % TMP, errors="replace").read()
    check("a second agent on the same install refuses to start (agent.pid lock)",
          "already owns this install" in dup,
          [l for l in dup.splitlines() if "owns this install" in l][:1])
    all_ags = agents_of(18901)

    async with Pen(18901) as pen:
        await pen.hi()
        ok = await pen.expect("hello_ok")
        check("pen hello -> hello_ok with the agent fleet",
              {"alpha", "beta"} <= {a["name"] for a in ok["agents"] if a["online"]},
              "%d agents, routed=%s codex=%s" % (len(ok["agents"]), ok.get("agent"),
                                                 ok.get("codex")))

        # ---- routed run (pin a test agent, then drive it)
        await use(pen, "alpha")
        home0 = os.path.join(TMP, "codexhome")
        files_before = sorted(os.listdir(os.path.join(home0, DAY)))
        await pen.send(type="sessions", limit=10)
        got = await pen.expect("sessions", timeout=15)
        rows = got.get("sessions") or []
        check("列表标题用 codex 索引里的名字（和那台机器的聊天面板一致），不是自己编的",
              any(r.get("title") == IDX_TITLE for r in rows)
              and not any(r.get("title") == FILE_ONLY for r in rows),
              [r.get("title") for r in rows][:4])
        check("索引里指向已删文件的失效条目会被发现并清掉（面板不再留空聊天）",
              got.get("ghosts", 0) >= 1 and got.get("pruned", 0) >= 1
              and GHOST_ID not in index_ids(home0),
              (got.get("ghosts"), got.get("pruned"), len(index_ids(home0))))
        # the repair is index-only: codex's own thread/delete would also have
        # removed every other rollout of that thread, which is not what a stale
        # pointer justifies
        check("清理失效条目只动索引，一个会话文件都不碰",
              sorted(os.listdir(os.path.join(home0, DAY))) == files_before
              and any(r.get("title") == SIBLING for r in rows),
              [r.get("title") for r in rows][:5])
        check("the agent reports the codex conversations already on the machine",
              {r.get("title") for r in rows} >= {"把 README 加一节 Hub 部署",
                                               "修 hub 的批准流程"},
              [(r.get("title"), r.get("turns"), r.get("calls")) for r in rows][:3])
        key = [r for r in rows if str(r.get("title", "")).startswith("修 hub")][0]["key"]
        check("list rows carry a unique key + cwd + timestamps",
              all(r.get("key") and r.get("cwd") == TMP and r.get("started")
                  for r in rows), key[-24:])
        await pen.send(type="session", id=key)
        opened = await pen.expect("session", timeout=15)
        ses = opened.get("session") or {}
        check("a conversation can be opened (messages + tool calls in order)",
              [m["role"] for m in ses.get("messages") or []]
              == ["user", "tool", "tool", "tool", "assistant"],
              [m["role"] for m in ses.get("messages") or []])
        n_ses = pen.count_of("session")

        # ---- a long conversation is read in windows: the page keeps asking as you
        #      scroll to the bottom, rather than showing the first N and going quiet
        # 4 is the smallest window session_detail allows
        await pen.send(type="session", id=key, max_msgs=4)
        w1 = (await pen.expect_next("session", n_ses)).get("session") or {}
        n_ses = pen.count_of("session")
        check("a long session comes back as a window with total + has_more",
              [m["role"] for m in w1.get("messages") or []]
              == ["user", "tool", "tool", "tool"]
              and w1.get("skip") == 0 and w1.get("count") == 4
              and w1.get("total") == 5 and w1.get("has_more"),
              {k: w1.get(k) for k in ("skip", "count", "total", "has_more")})
        await pen.send(type="session", id=key, max_msgs=4, skip=2)
        w2 = (await pen.expect_next("session", n_ses)).get("session") or {}
        n_ses = pen.count_of("session")
        check("skip=2 returns the rest and keeps the same title",
              [m["role"] for m in w2.get("messages") or []]
              == ["tool", "tool", "assistant"]
              and w2.get("skip") == 2 and w2.get("title") == w1.get("title"),
              [m["role"] for m in w2.get("messages") or []])
        await pen.send(type="session", id=key, max_msgs=4, skip=4)
        w3 = (await pen.expect_next("session", n_ses)).get("session") or {}
        n_ses = pen.count_of("session")
        check("the last window reports nothing more to load",
              [m["role"] for m in w3.get("messages") or []] == ["assistant"]
              and w3.get("skip") == 4 and not w3.get("has_more"),
              {k: w3.get(k) for k in ("skip", "count", "total", "has_more")})
        # opening a conversation lands on its NEWEST part (skip < 0 = last window),
        # and earlier windows are pulled by scrolling up
        await pen.send(type="session", id=key, max_msgs=4, skip=-1)
        t1 = (await pen.expect_next("session", n_ses)).get("session") or {}
        check("skip=-1 returns the LAST window and says there is more before it",
              [m["role"] for m in t1.get("messages") or []]
              == ["tool", "tool", "tool", "assistant"]
              and t1.get("skip") == 1 and t1.get("total") == 5
              and t1.get("has_before") and not t1.get("has_more"),
              {k: t1.get(k) for k in ("skip", "count", "total", "has_before", "has_more")})
        n_ses = pen.count_of("session")
        await pen.send(type="session", id=key, max_msgs=4, skip=0)
        t2 = (await pen.expect_next("session", n_ses)).get("session") or {}
        check("an earlier window keeps the same title and total",
              [m["role"] for m in t2.get("messages") or []]
              == ["user", "tool", "tool", "tool"]
              and not t2.get("has_before") and t2.get("total") == 5
              and t2.get("title") == t1.get("title"),
              [m["role"] for m in t2.get("messages") or []])
        # ---- archive / delete a conversation, executed on that machine
        home = os.path.join(TMP, "codexhome")
        sess_key = [r for r in rows if str(r.get("title", "")).startswith("把 README")][0]["key"]
        await pen.send(type="session_archive", key=sess_key)
        moved = await pen.expect("session_op", key=sess_key, op="archive", timeout=15)
        archived_file = os.path.join(home, "archived_sessions", "2026", "12", "02",
                                     sess_key + ".jsonl")
        check("archive moves the rollout into archived_sessions on the machine",
              moved.get("ok") is True and os.path.isfile(archived_file),
              str(moved)[:90])
        pen.ev.clear()          # expect() scans every frame it has seen
        await pen.send(type="sessions", limit=20)
        again = [r for r in (await pen.expect("sessions", timeout=15))["sessions"]
                 if r["key"] == sess_key]
        check("an archived session is still listed, flagged 已归档",
              bool(again) and again[0].get("archived") is True, again)
        badkey = "../../../etc/passwd"
        await pen.send(type="session_del", key=badkey)
        refused = await pen.expect("session_op", key=badkey, timeout=15)
        check("a key outside the sessions directory is refused",
              refused.get("ok") is not True, str(refused)[:90])
        await pen.send(type="session_del", key=sess_key)
        gone = await pen.expect("session_op", key=sess_key, op="delete", timeout=15)
        check("delete removes the file on the machine",
              gone.get("ok") is True and not os.path.exists(archived_file),
              str(gone)[:90])
        # this is the whole point: a journal removed on its own leaves codex's index
        # row behind, and the panel then lists an untitled chat that will not open
        check("delete 也把 codex 索引里的行一起删掉（不留打不开的幽灵聊天）",
              "aaaa0001-0000-0000-0000-000000000001" not in index_ids(home),
              sorted(x[:8] for x in index_ids(home)))
        pen.ev.clear()          # expect() scans every frame it has seen
        await pen.send(type="sessions", limit=20)
        left = [r for r in (await pen.expect("sessions", timeout=15))["sessions"]
                if r["key"] == sess_key]
        check("the deleted session is gone from the list", not left, left)

        await pen.send(type="session", id="does-not-exist-9")
        miss = await pen.expect("error", timeout=10)
        check("an unknown session says so instead of returning nothing",
              "no such codex session" in (miss.get("message") or ""),
              miss.get("message"))
        # A pen that named a machine which is not online must be told so in the
        # failure, not quietly handed to another box: that is how an archive or
        # delete "did nothing" to the conversation on screen -- it ran elsewhere.
        await pen.hi(agent="no-such-box")
        n_err = pen.count_of("error")
        n_ses = pen.count_of("sessions")
        await pen.send(type="sessions", limit=5)
        lost = await pen.expect_next("error", n_err, timeout=10)
        await asyncio.sleep(0.4)      # nobody should have answered the request
        check("点名的机器离线时明确报错，不会悄悄换一台执行（删除不会落到别的机器）",
              "no-such-box" in (lost.get("message") or "")
              and pen.count_of("sessions") == n_ses,
              lost.get("message"))
        await use(pen, "alpha")
        await pen.send(type="run", text="第一问：你好")
        fin = await pen.expect("final", agent="alpha", timeout=25)
        kinds = {e.get("kind") for e in pen.ev if e.get("type") == "chunk"}
        check("run -> thought/tool/message chunks", {"thought", "tool"} <= kinds,
              sorted(kinds))
        check("run -> final text", "fake codex 回答" in (fin.get("text") or ""),
              fin.get("text"))
        check("events are tagged with the serving agent",
              fin.get("agent") == "alpha", fin.get("agent"))
        first_agent = "alpha"

        # ---- explicit agent selection
        other = "beta" if first_agent == "alpha" else "alpha"
        await use(pen, other)
        await pen.send(type="run", text="第二问：换一台")
        fin2 = await pen.expect("final", agent=other, timeout=25)
        check("select{agent} routes the next run", bool(fin2), "agent=" + other)
        await use(pen, "alpha")

        # ---- busy refusal
        pen.ev.clear()
        await pen.send(type="run", text="占住 alpha")
        await asyncio.sleep(0.6)
        await pen.send(type="run", text="alpha 还在忙")
        err = await pen.expect("error", timeout=8)
        check("a second run while busy is refused", "busy" in (err.get("message") or ""),
              err.get("message"))
        check("the hub tracks busy per agent",
              live("alpha") and live("alpha")["busy"] is True)
        fin3 = await pen.expect("final", agent="alpha", timeout=25)
        check("the busy agent still finishes its turn", bool(fin3))

        # ---- stop
        pen.ev.clear()
        await pen.send(type="reset")
        await pen.send(type="run", text="长任务，请中途停止")
        await asyncio.sleep(0.6)
        pen.ev.clear()
        await pen.send(type="stop")
        await pen.expect("state", s="idle", timeout=10)
        check("stop interrupts the run", True)
        check("stop clears the busy flag", live("alpha")["busy"] is False)

    # ---- approval round trip through the hub (namespaced ids)
    h4, tok4 = mk_hub(18905)
    mk_agent(18905, "appr", tok4, hub_port=18905,
                 env={"FAKE_CODEX_APPROVE": "1", "FAKE_CODEX_HOLD": "0.6"})
    await wait_until(lambda: [a for a in agents_of(18905) if a["online"]], 25,
                     "approval agent online")
    async with Pen(18905) as pen:
        await pen.hi()
        await pen.expect("hello_ok")
        await use(pen, "appr")
        await pen.send(type="run", text="需要审批的操作")
        ap = await pen.expect("approval", timeout=25)
        check("approval reaches the pen with a namespaced id",
              "#" in (ap.get("id") or ""), ap.get("id"))
        await pen.send(type="approve", id=ap["id"])
        fin = await pen.expect("final", timeout=25)
        check("approve is relayed back to the agent", "accept" in (fin.get("text") or ""),
              fin.get("text"))

    # ---- agent dies, comes back
    async with Pen(18901) as pen:
        await pen.hi()
        await pen.expect("hello_ok")
        before = pen.find("hello_ok")["agents"]
        victim = [a for a in before if a["name"] == "beta"][0]
        for p, _ in procs:
            if p.poll() is None and open("/proc/%d/cmdline" % p.pid, "rb").read().decode().find("agent-beta.config") >= 0:
                p.send_signal(signal.SIGKILL)
                p.wait()          # reap it: an unwaited child stays a zombie, and a
                break             # zombie still answers kill(0) -- see acquire_pid_lock
        def beta_offline():
            for a in pen.ev:
                if a.get("type") != "agents":
                    continue
                b = [x for x in a["agents"] if x["name"] == "beta"]
                if b and not b[0]["online"]:
                    return [b[0]]
            return None
        gone = await wait_until(beta_offline, 25, "hub to report beta offline")
        check("killed agent -> hub marks it offline and pushes the fleet",
              gone is not None)
        mk_agent(18901, "beta", tok, env={"FAKE_CODEX_HOLD": "2.0"})
        back = await wait_until(
            lambda: [a for a in (agents_of(18901) or [])
                     if a["online"] and a["name"] == "beta"], 40, "beta back online")
        check("agent reconnects on its own (agent-side backoff)", bool(back))
        await use(pen, "beta")
        await pen.send(type="run", text="beta 恢复后的指令")
        check("routing works again after a reconnect",
              bool(await pen.expect("final", agent="beta", timeout=25)))

    # ---- security: wrong agent token, impostor hub, pen token, wss
    async def rogue_agent(port, token):
        from veyra_net import auth_mac as am
        host, rport, tls = target(port)
        url = "%s://%s:%d/ws/agent" % ("wss" if tls else "ws", host, rport)
        async with websockets.connect(url) as ws:
            c = json.loads(await asyncio.wait_for(ws.recv(), 8))
            await ws.send(json.dumps({"type": "auth", "agent_id": "evil-%d" % port,
                                      "name": "evil",
                                      "mac": am(token, "agent", c.get("nonce") or ""),
                                      "info": {"name": "evil"}}))
            try:
                return json.loads(await asyncio.wait_for(ws.recv(), 8))
            except Exception:
                return {}

    rep = await rogue_agent(18901, "definitely-the-wrong-token")
    evs = api(18901, "/api/events")["events"]
    check("agent with a wrong token is refused by the hub",
          rep.get("type") == "auth_error"
          and any("bad token" in e["text"] for e in evs),
          rep.get("message"))
    check("the refused agent never entered the fleet",
          not [a for a in agents_of(18901) if a["name"] == "evil"])

    # ---- enrolment: a closed hub queues unknown machines instead of dropping
    # them, and the operator approves from the hub page / the pen web page. Without
    # this path, adding a second codex box means hand-editing hub_state.json -- which
    # the hub overwrites from memory every heartbeat.
    if not REMOTE["url"]:
        from veyra_net import auth_mac as am2
        eport, etok = mk_hub(18907, allow_new_agents="0")
        new_id = "enroltest0000000000000000000ab"

        async def dial(port, token, aid, hold=False, name="new-box"):
            host, rport, tls = target(port)
            url = "%s://%s:%d/ws/agent" % ("wss" if tls else "ws", host, rport)
            ws = await websockets.connect(url)
            try:
                c = json.loads(await asyncio.wait_for(ws.recv(), 8))
                await ws.send(json.dumps({
                    "type": "auth", "agent_id": aid, "name": name,
                    "mac": am2(token, "agent", c.get("nonce") or "", aid),
                    "info": {"host": "enrol-box", "workdir": "/srv/repo",
                             "codex": "codex-cli 9.9", "mode": "app-server",
                             "platform": "linux"}}))
                first = json.loads(await asyncio.wait_for(ws.recv(), 8))
                if hold:
                    return first, ws
                await ws.close()
                return first
            except Exception:
                await ws.close()
                raise

        rep = await dial(eport, etok, new_id)
        check("an unknown agent_id is queued for approval, not dropped",
              rep.get("type") == "auth_pending", rep.get("message") or rep.get("type"))
        pend = (api(eport, "/api/agents") or {}).get("pending") or []
        check("the pending machine is listed with what it reported",
              any(x.get("id") == new_id and x.get("workdir") == "/srv/repo"
                  and x.get("codex") == "codex-cli 9.9" for x in pend),
              [(x.get("name"), x.get("codex")) for x in pend])
        got = api(eport, "/api/pin?agent_id=" + new_id)
        check("the hub approves a pending machine over HTTP",
              got.get("ok") is True, str(got)[:90])
        check("approving clears it from the pending queue",
              not ((api(eport, "/api/agents") or {}).get("pending") or []))
        rep2, live_ws = await dial(eport, etok, new_id, hold=True)
        check("the approved machine gets in on its next dial",
              rep2.get("type") == "auth_ok", rep2.get("type"))
        joined = await wait_until(
            lambda: [a for a in (agents_of(eport) or [])
                     if a["id"] == new_id and a["online"]], 15, "approved agent online")
        check("the approved machine joins the fleet, pinned",
              bool(joined) and joined[0].get("pinned") is True,
              joined and joined[0].get("name"))
        async with Pen(eport, token="") as pen2:
            await pen2.hi()
            view = await pen2.expect("hello_ok")
            check("a pen is told about the pending queue too (its 批准 button)",
                  "pending" in view, sorted(view.keys()))
            # a second live machine: the fleet push must name the one this pen drives
            await pen2.send(type="select", agent="new-box")
            await pen2.expect("state", s="idle", agent="new-box", timeout=10)
            rep3, extra_ws = await dial(eport, etok, new_id + "c", True, "other-box")
            try:
                push = await pen2.expect("agents", agent="new-box", timeout=20)
                check("the fleet push names the machine this pen drives",
                      push.get("agent") == "new-box", push.get("agent"))
            finally:
                try:
                    await extra_ws.close()
                except Exception:
                    pass
        unp = api(eport, "/api/unpin?agent_id=" + new_id)
        try:
            await asyncio.wait_for(live_ws.wait_closed(), 8)
            dropped = True
        except Exception:
            dropped = False
        try:
            await live_ws.close()
        except Exception:
            pass
        check("unpin drops a live machine and closes its socket",
              dropped and unp.get("ok") is True, str(unp)[:60])
        check("a revoked machine is back in the pending queue when it dials again",
              (await dial(eport, etok, new_id)).get("type") == "auth_pending")
        check("approving by name works too (no copying 32 hex chars)",
              api(eport, "/api/pin?agent_id=new-box").get("ok") is True)
        chk = api(eport, "/api/pin?agent_id=" + new_id)
        rep4, live2 = await dial(eport, etok, new_id, hold=True)
        check("an unapproved-then-reapproved machine dials back in",
              chk.get("ok") is True and rep4.get("type") == "auth_ok",
              str(rep4.get("type")))
        ok_live = api(eport, "/api/forget?agent_id=" + new_id)
        check("a live machine cannot be deleted outright (unpin first)",
              ok_live.get("ok") is not True, str(ok_live)[:90])
        try:
            await live2.close()
        except Exception:
            pass
        await wait_until(lambda: [a for a in (agents_of(eport) or [])
                                  if a["id"] == new_id and not a["online"]],
                         20, "the dialed-out machine marked offline")
        api(eport, "/api/unpin?agent_id=" + new_id)
        gone_rec = api(eport, "/api/forget?agent_id=" + new_id)
        check("a decommissioned machine disappears from the fleet view",
              gone_rec.get("ok") is True
              and not [a for a in (agents_of(eport) or []) if a["id"] == new_id],
              str(gone_rec)[:60])
        api(eport, "/api/unpin?agent_id=" + new_id)

    rogue = os.path.join(TMP, "rogue.py")
    wr(rogue, ['import asyncio, json, websockets',
               'async def h(ws, path):',
               '    await ws.send(json.dumps({"type":"challenge","nonce":"n","hub_mac":"deadbeef"}))',
               '    try:',
               '        m = json.loads(await asyncio.wait_for(ws.recv(), 4))',
               '        print("GOT", m.get("type"), flush=True)',
               '    except Exception as e:',
               '        print("NOTHING", flush=True)',
               'async def main():',
               '    async with websockets.serve(h, "127.0.0.1", 18904):',
               '        await asyncio.sleep(8)',
               'asyncio.get_event_loop().run_until_complete(main())'])
    spawn([sys.executable, rogue], "%s/rogue.log" % TMP)
    await asyncio.sleep(1)
    mk_agent(18901, "tofake", tok, hub_port=18904, local=True)
    await asyncio.sleep(4)
    check("agent refuses an impostor hub (challenge MAC verified both ways)",
          "NOTHING" in open("%s/rogue.log" % TMP).read())

    if REMOTE["url"]:
        pt_port, pt = 18902, REMOTE["pen_token"]
        if not pt:
            check("pen_token is set on the deployed hub", False,
                  "--pen-token not given: the hub would let any pen in")
            pt = ""
    else:
        pt_port, _t = mk_hub(18902, pen_token="s3cret-pen")
        pt = "s3cret-pen"
    st, _ = http_get(pt_port, "/")
    check("hub status page requires the pen token", st == 401, st)
    st, body = http_get(pt_port, "/health")
    check("health stays minimal without a token",
          json.loads(body).get("auth") == "pen_token required")
    async with Pen(pt_port, token="") as pen:
        await pen.hi()
        e = await pen.expect("error", timeout=8)
        check("pen without the token is rejected", "unauthorized" in e.get("message", ""))
    async with Pen(pt_port, token=pt) as pen:
        await pen.send(type="hello", token=pt)
        check("pen with the token gets in", bool(await pen.expect("hello_ok", timeout=8)))

    # wss end to end (the cloud hub has a real cert; the local case is self-signed)
    if REMOTE["url"] and REMOTE["tls"]:
        ok, why = verify_public_cert(REMOTE["host"], REMOTE["port"])
        check("hub cert validates against the system CA store (no pinning)", ok, why)
    elif REMOTE["url"]:
        note("deployed hub is plain ws -- put it behind TLS "
             "(docs/gateway-hub-agent.md 4.1)")
    elif shutil.which("openssl"):
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                        "-keyout", TMP + "/hub.key", "-out", TMP + "/hub.crt",
                        "-days", "2", "-subj", "/CN=veyra-hub",
                        "-addext", "subjectAltName=IP:127.0.0.1,DNS:localhost"],
                       cwd=TMP, capture_output=True)
        h3, tok3 = mk_hub(18903, tls_cert=TMP + "/hub.crt", tls_key=TMP + "/hub.key")
        wr(TMP + "/agent-tls.config", [
            "hub=wss://127.0.0.1:18903", "token=%s" % tok3, "name=tlsbox",
            "id_file=%s/tls.id" % TMP, "pid_file=%s/tls.pid" % TMP,
            "workdir=%s" % TMP, "codex_bin=%s" % FAKE,
            "tls_ca=%s/hub.crt" % TMP])
        spawn([sys.executable, "agent.py", "--config", TMP + "/agent-tls.config"],
              "%s/agent-tls.log" % TMP)
        wr(TMP + "/agent-tlsnaive.config", [
            "hub=wss://127.0.0.1:18903", "token=%s" % tok3, "name=tlsnaive",
            "id_file=%s/tlsn.id" % TMP, "pid_file=%s/tlsn.pid" % TMP,
            "workdir=%s" % TMP, "codex_bin=%s" % FAKE])
        spawn([sys.executable, "agent.py", "--config", TMP + "/agent-tlsnaive.config"],
              "%s/agent-tlsnaive.log" % TMP)
        online = await wait_until(lambda: [a for a in agents_of(18903, tls=True)
                                           if a["online"]], 30, "tls agent")
        check("agent dials the cloud hub over wss (hub cert pinned)", bool(online))
        await asyncio.sleep(2.5)
        check("an agent without the pinned cert refuses a self-signed hub",
              "CERTIFICATE_VERIFY_FAILED" in open("%s/agent-tlsnaive.log" % TMP).read())
        async with Pen(18903, tls=True) as pen:
            await pen.hi()
            await pen.expect("hello_ok")
            await pen.send(type="run", text="wss 隧道里跑一次")
            check("pen runs a codex turn over wss",
                  bool(await pen.expect("final", timeout=25)))
    else:
        check("openssl present for the wss case", False, "skipped")


async def cleanup():
    for p, _ in procs:
        try:
            os.killpg(os.getpgid(p.pid), signal.SIGTERM)
        except Exception:
            pass
    await asyncio.sleep(1.0)
    for p, fh in procs:
        try:
            os.killpg(os.getpgid(p.pid), signal.SIGKILL)
        except Exception:
            pass
        fh.close()


def main():
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument("--hub-url", help="run against a deployed hub, e.g. ws://1.2.3.4:8765")
    ap.add_argument("--agent-token", help="that hub's agent_token")
    ap.add_argument("--pen-token", help="that hub's pen_token")
    ap.add_argument("--smoke", action="store_true",
                    help="deployment check: no test agents enrol, pen side only")
    a, _ = ap.parse_known_args()
    if a.hub_url:
        if not a.agent_token:
            raise SystemExit("--agent-token is required with --hub-url")
        from veyra_net import parse_endpoint
        scheme, host, port, _p = parse_endpoint(a.hub_url, 8765)
        REMOTE.update(url=a.hub_url, port=port, host=host,
                      agent_token=a.agent_token, pen_token=a.pen_token,
                      tls=(scheme == "wss"))
        print("remote hub mode: %s (agents here dial it; TLS-local checks skipped)"
              % a.hub_url, flush=True)
    else:
        preflight()
    shutil.rmtree(TMP, ignore_errors=True)
    os.makedirs(TMP, exist_ok=True)
    coro = run
    if a.hub_url and a.smoke:
        print("smoke mode: pen-side checks only (the hub keeps agents pinned)",
              flush=True)
        coro = smoke_run
    try:
        asyncio.get_event_loop().run_until_complete(coro())
    finally:
        asyncio.get_event_loop().run_until_complete(cleanup())
    bad = [r for r in results if not r[1]]
    print("\n%d/%d checks passed" % (len(results) - len(bad), len(results)))
    for n, _, d in bad:
        print("  FAILED:", n, d)
    return 1 if bad else 0


sys.exit(main())
