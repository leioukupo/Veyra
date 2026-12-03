#!/usr/bin/env python3
"""Veyra codex hub -- one hub, many agents (beszel-shaped).

    pen  --WS-->  hub  <--WS-- agent #1 (codex + repo A)
                      <--WS-- agent #2 (codex + repo B)

An agent always dials *out* to the hub, so a dev machine never needs an inbound
port; the hub is the only address the pen knows. The hub keeps the agent
registry, routes a pen session to one agent, and re-broadcasts agent state.

Pen protocol (unchanged, plus agent selection):
    pen -> hub : hello{token?,agent?} | select{agent} | run{text}
                 | approve{id} | deny{id} | stop | reset
    hub -> pen : hello_ok{codex,mode,agent,agents,pending}
                 | agents{agents,pending,agent}
                 | state{s,agent} | chunk{kind,text,agent}
                 | approval{id,prompt,agent} | final{text,agent} | error{message,agent}

Agent protocol (agent speaks first only after the hub's challenge):
    hub -> agent : challenge{nonce,hub_mac} | auth_ok{agent_id} | auth_pending
                   | ping
                   | run{text,id} | approve{approval_id,id} | deny{...} | stop{id}
                   | reset{id}
    agent -> hub : auth{agent_id,name,mac,info} | status{...} | event{...}
                   | ack{id,ok,error} | pong
    (`id` always correlates a hub command with its ack; an approval's own id is
    `approval_id`, and the id the pen sees is namespaced "<agent8>#<raw id>")

HTTP: GET / (status page) | /api/agents | /api/events | /health
      GET /agent/<file> + /agent/manifest.json | /install-agent.sh|.ps1
          -- the agent bundle, so a new codex box installs with one command
"""
import argparse
import asyncio
import hashlib
import http
import json
import os
import signal
import time

import websockets

from veyra_net import (AGENT_PATH, PROTOCOL, Backoff, RpcChannel, auth_mac,
                       consteq, jloads, load_config, log, new_token)

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULTS = {
    "port": "8765",                 # pen WS + agent WS (path /ws/agent) + HTTP
    "agent_token": "",              # pairing secret; auto-generated if empty
    "pen_token": "",                # if set, pens must send hello{token}
    "allow_new_agents": "1",        # enrol an unknown agent_id on first connect
    "state_file": "hub_state.json",
    "agent_stale_s": "45",          # no frame at all -> the agent is gone
    "heartbeat_s": "10",
    # TLS for public-internet pens (a self-signed chain is enough for the pen,
    # which does no CA pinning; let's encrypt / an nginx front is cleaner)
    "tls_cert": "",
    "tls_key": "",
}
USAGE = "usage: pen hello|run|approve|deny|stop|reset | agent dials /ws/agent"


# ------------------------------------------------------------------- state

class State:
    """Hub-persisted facts: the pairing token, pinned agents, last-known meta.

    A hand-rolled stand-in for beszel's PocketBase registry: small, auditable,
    and the hub still answers while every agent is offline.
    """

    def __init__(self, path, cfg_token=""):
        self.path = path
        self.raw = {"agent_token": "", "pinned": [], "agents": {}}
        self.dirty = False
        if os.path.exists(path):
            try:
                self.raw = json.load(open(path, encoding="utf-8"))
            except Exception as e:
                log("hub", "state unreadable (%s), starting clean" % e)
        # hub.config carries the operator's intent: an explicit agent_token there
        # wins, so install-hub.sh can set the pairing secret directly
        if cfg_token:
            if self.raw.get("agent_token") and self.raw["agent_token"] != cfg_token:
                log("hub", "agent_token changed in hub.config -- update every "
                            "agent.config, old agents will fail the challenge")
            self.raw["agent_token"] = cfg_token
            self.dirty = True
        elif not self.raw.get("agent_token"):
            self.raw["agent_token"] = new_token()
            self.dirty = True
            log("hub", "no agent_token in hub.config -- generated one into "
                        "state; pin it in hub.config for reproducible deploys")

    @property
    def agent_token(self):
        return self.raw["agent_token"]

    @property
    def pinned(self):
        return set(self.raw.get("pinned") or [])

    def pin(self, agent_id, meta):
        if agent_id not in self.pinned:
            self.raw.setdefault("pinned", []).append(agent_id)
        self.drop_pending(agent_id)
        self.record(agent_id, meta)

    # A closed-enrolment hub does not throw a well-behaved machine away: it keeps
    # what that machine announced in `pending` until a human approves it. Without
    # this, adding a second codex box means hand-editing hub_state.json, which the
    # hub overwrites from memory every heartbeat.
    def note_pending(self, agent_id, meta):
        ent = self.raw.setdefault("pending", {}).setdefault(agent_id, {})
        now = int(time.time())
        if not ent.get("first_seen"):
            ent["first_seen"] = now
        ent["last_seen"] = now
        for k, v in (meta or {}).items():
            if v not in (None, ""):
                ent[k] = v
        self.dirty = True

    def pending_list(self):
        now = time.time()
        out = []
        for aid, ent in sorted((self.raw.get("pending") or {}).items()):
            d = dict(ent)
            d["id"] = aid
            d["seen_s"] = int(now - float(ent.get("last_seen", 0))) \
                if ent.get("last_seen") else None
            out.append(d)
        return out

    def find_pending(self, want):
        """Accept a full id, an id prefix, or the machine name the agent reported."""
        want = (want or "").strip()
        if not want:
            return None
        hit = [a for a in (self.raw.get("pending") or {}) if a == want]
        if not hit:
            hit = [a for a in (self.raw.get("pending") or {}) if a.startswith(want)]
        if not hit:
            hit = [a for a, e in (self.raw.get("pending") or {}).items()
                   if (e.get("name") or "") == want]
        return hit[0] if len(hit) == 1 else None

    def drop_pending(self, agent_id):
        if agent_id in (self.raw.get("pending") or {}):
            del self.raw["pending"][agent_id]
            self.dirty = True

    def record(self, agent_id, meta):
        ent = self.raw.setdefault("agents", {}).setdefault(agent_id, {})
        changed = False
        for k, v in (meta or {}).items():
            if ent.get(k) != v:
                ent[k] = v
                changed = True
        if changed:
            self.dirty = True

    def unpin(self, agent_id):
        """Take a machine off the allow-list but keep its row: the operator
        can re-approve it later, or delete the record with forget()."""
        if agent_id in self.raw.get("pinned", []):
            self.raw["pinned"].remove(agent_id)
            self.dirty = True
            return True
        return False

    def forget(self, agent_id):
        """Remove every trace of a machine (pinned, last-known record,
        pending request)."""
        gone = False
        if agent_id in self.raw.get("pinned", []):
            self.raw["pinned"].remove(agent_id)
            gone = True
        if agent_id in (self.raw.get("agents") or {}):
            del self.raw["agents"][agent_id]      # last-known meta, offline rows
            gone = True
        if agent_id in (self.raw.get("pending") or {}):
            del self.raw["pending"][agent_id]
            gone = True
        if gone:
            self.dirty = True
        return gone

    def known(self, agent_id):
        return (self.raw.get("agents") or {}).get(agent_id) or {}

    def save(self):
        if not self.dirty:
            return
        self.dirty = False
        tmp = self.path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(self.raw, f, ensure_ascii=False, indent=1)
        os.replace(tmp, self.path)


# ------------------------------------------------------------------ links

class AgentLink:
    def __init__(self, hub, ws, agent_id, name, addr):
        self.hub = hub
        self.ws = ws
        self.rpc = RpcChannel(ws, "agent:" + (name or agent_id))
        self.agent_id = agent_id
        self.name = name or agent_id[:8]
        self.addr = addr
        # the agent's status() fields the hub keeps in its registry; load/disk
        # make the fleet page read like beszel's system list
        self.meta = {"name": self.name, "host": "", "platform": "", "workdir": "",
                     "codex": "", "mode": "", "agent_version": "", "busy": False,
                     "thread": "", "protocol": PROTOCOL, "load1": None,
                     "disk_free_gb": None}
        self.connected_at = time.time()
        self.last_seen = time.time()
        self.alive = True

    async def send(self, payload):
        try:
            await self.ws.send(json.dumps(payload, ensure_ascii=False))
            return True
        except Exception:
            return False

    async def cmd(self, ptype, timeout=15.0, **fields):
        fields["type"] = ptype
        ack = await self.rpc.request(fields, timeout=timeout)
        if ack is None:
            return {"ok": False, "error": "agent did not answer"}
        return ack

    def short(self):
        return self.agent_id[:8]


class PenLink:
    def __init__(self, hub, ws, addr):
        self.hub = hub
        self.ws = ws
        self.addr = addr
        self.route = None            # agent_id this pen is talking to
        self.want = ""               # machine the pen asked to drive (by name)
        self.hello_done = False
        self.last_seen = time.time()

    async def send(self, payload):
        try:
            await self.ws.send(json.dumps(payload, ensure_ascii=False))
            return True
        except websockets.exceptions.ConnectionClosed:
            return False
        except Exception:
            return False


# -------------------------------------------------------------------- hub

class Hub:
    def __init__(self, cfg, state):
        self.cfg = cfg
        self.state = state
        self.agents = {}             # agent_id -> AgentLink (online only)
        self.pens = []               # live pen connections
        self.approvals = {}          # namespaced id -> (agent_id, raw id)
        self.events = []             # small ring of recent activity for the page
        self.seq = 0
        self.started = time.time()
        # True when this hub terminates TLS itself (a proxy in front sets
        # X-Forwarded-Proto instead); only used to build the config template.
        self.tls = False
        self.stale_s = float(cfg["agent_stale_s"])
        self._path = ""
        self.hb_s = float(cfg["heartbeat_s"])

    # ---------------- registry / views

    def agent_list(self):
        out = []
        for aid, ent in sorted((self.state.raw.get("agents") or {}).items()):
            live = self.agents.get(aid)
            d = dict(ent)
            if live:
                d.update(live.meta)
                d["online"] = True
                d["seen_s"] = 0
                d["uptime_s"] = int(time.time() - live.connected_at)
            else:
                d["online"] = False
                d["busy"] = False
                d["seen_s"] = int(time.time() - float(d.get("last_seen", 0))) \
                    if d.get("last_seen") else None
            d["id"] = aid
            d["pinned"] = aid in self.state.pinned
            out.append(d)
        return out

    def _rid(self):
        self.seq += 1
        return "r%d" % self.seq

    def note(self, text, kind="hub"):
        self.seq += 1
        self.events.append({"n": self.seq, "t": int(time.time()),
                            "kind": kind, "text": text})
        if len(self.events) > 200:
            del self.events[:100]
        self._page_dirty = True

    def pick(self, want=None):
        """Resolve the agent a pen command should go to."""
        if want:
            for aid, lk in self.agents.items():
                if aid == want or aid.startswith(want) or lk.name == want:
                    return lk
            return None
        live = list(self.agents.values())
        if not live:
            return None
        free = [lk for lk in live if not lk.meta.get("busy")]
        return (free or live)[0]

    def target(self, p):
        """Which agent a pen command goes to -- and never a different one.

        A pen names the machine it is showing (hello/select). If that box is
        offline the command must fail by name: silently driving another machine
        is how an archive/delete "did nothing" to the conversation on screen --
        it happened somewhere else.
        """
        if p.route and p.route in self.agents:
            return self.agents[p.route]
        if p.want:
            lk = self.pick(p.want)
            p.route = lk.agent_id if lk else None
            return lk
        lk = self.pick()
        p.route = lk.agent_id if lk else None
        return lk

    def no_target(self, p):
        """The message a pen gets when there is nobody to serve it."""
        if p.want:
            return "机器 %s 当前离线（不会悄悄换一台执行）" % p.want
        return ("no codex agent online" if not self.agents
                else "selected agent went away")

    # ---------------- agents

    async def handle_agent(self, ws, path):
        addr = getattr(ws, "remote_address", "?")
        nonce = new_token(16)
        await ws.send(json.dumps({"type": "challenge", "nonce": nonce,
                                  "hub_mac": auth_mac(self.state.agent_token,
                                                      "hub", nonce)}))
        try:
            raw = await asyncio.wait_for(ws.recv(), timeout=15)
        except Exception:
            log("hub", "agent never authenticated:", addr)
            return
        msg = jloads(raw) or {}
        if msg.get("type") != "auth":
            log("hub", "unexpected first frame from", addr)
            return
        aid = str(msg.get("agent_id") or "")
        name = str(msg.get("name") or "")
        if not aid or not consteq(msg.get("mac"),
                                  auth_mac(self.state.agent_token, "agent",
                                           nonce, aid)):
            self.note("agent rejected (bad token) from %s" % (addr,), "warn")
            await ws.send(json.dumps({"type": "auth_error",
                                      "message": "token mismatch"}))
            return
        pinned = self.state.pinned
        if aid not in pinned:
            info = msg.get("info") or {}
            if self.cfg["allow_new_agents"] != "1":
                self.state.note_pending(aid, {
                    "name": name, "host": info.get("host"),
                    "platform": info.get("platform"), "workdir": info.get("workdir"),
                    "codex": info.get("codex"), "mode": info.get("mode")})
                self.note("agent %s (%s) awaits approval: open the hub page or the "
                          "pen's Codex card and allow it" % (name, aid[:8]), "warn")
                await ws.send(json.dumps({
                    "type": "auth_pending", "agent_id": aid,
                    "message": "not approved yet -- approve it on the hub status "
                               "page or the pen web page (Codex card)"}))
                self.state.save()
                self.broadcast_agents()
                return
            self.state.pin(aid, {"name": name})
            self.note("new agent enrolled: %s (%s)" % (name, aid[:8]), "warn")
        lk = AgentLink(self, ws, aid, name, addr)
        lk.meta.update({k: v for k, v in (msg.get("info") or {}).items()
                        if k in lk.meta})
        self.state.drop_pending(aid)
        lk.meta["last_seen"] = time.time()
        prev = self.agents.get(aid)
        if prev is not None:
            # the same agent_id must have exactly one live link: a reconnect
            # (over a dropped socket) replaces the old one, which otherwise
            # would keep receiving commands and answer events to nobody
            log("hub", "replacing stale link for agent", lk.name)
            prev.alive = False
            prev.rpc.fail_all("replaced by a newer link")
            try:
                await prev.ws.close()
            except Exception:
                pass
        self.agents[aid] = lk
        self.state.record(aid, dict(lk.meta, last_seen=time.time()))
        await ws.send(json.dumps({"type": "auth_ok", "agent_id": aid,
                                  "protocol": PROTOCOL,
                                  "hub_version": "veyra-hub/1.0"}))
        self.note("agent up: %s (%s)" % (lk.name, aid[:8]))
        self.broadcast_agents()
        self.state.save()

        try:
            async for raw in ws:
                lk.last_seen = lk.meta["last_seen"] = time.time()
                m = jloads(raw)
                if m is None:
                    continue
                lk.rpc.resolve(m)
                t = m.get("type")
                if t == "status" or t == "info":
                    upd = {k: v for k, v in m.items()
                           if k in lk.meta and k != "name"}
                    lk.meta.update(upd)
                    self.state.record(aid, dict(upd, last_seen=time.time()))
                    self.broadcast_agents()
                elif t == "event":
                    self.agent_event(aid, m.get("event") or {})
                elif t == "pong":
                    pass
                elif t == "log":
                    self.note("%s: %s" % (lk.name, str(m.get("text"))[:200]),
                              m.get("kind", "agent"))
        except websockets.exceptions.ConnectionClosed as e:
            log("hub", "agent closed:", lk.name, getattr(e, "code", "?"))
        except Exception as e:
            log("hub", "agent handler:", repr(e))
        finally:
            if self.agents.get(aid) is lk:
                self.agents.pop(aid, None)
            lk.rpc.fail_all()
            lk.meta["busy"] = False
            self.state.record(aid, dict(lk.meta, last_seen=time.time()))
            # drop dangling routes: a pen left without its machine gets a live one
            # on its next command (and the state event names it, so the pen's chip
            # and the transcript tag follow the machine that actually ran)
            for q in list(self.pens):
                if q.route == aid:
                    q.route = None
                    asyncio.ensure_future(q.send({
                        "type": "error", "agent": lk.name,
                        "message": "%s 掉线：下一条指令由 hub 另选机器，"
                                   "或在笔上手动选一台" % lk.name}))
            self.note("agent down: %s (%s)" % (lk.name, aid[:8]), "warn")
            self.broadcast_agents()
            self.state.save()

    async def sweeper(self):
        while True:
            await asyncio.sleep(self.hb_s)
            for aid, lk in list(self.agents.items()):
                if time.time() - lk.last_seen > self.stale_s:
                    self.note("agent silent, dropping: %s" % lk.name, "warn")
                    lk.alive = False
                    try:
                        await lk.ws.close()
                    except Exception:
                        pass
                    continue
                if not lk.alive:
                    continue
                await lk.send({"type": "ping", "want_status": True})
                self.state.record(aid, dict(lk.meta, last_seen=lk.last_seen))
            self.state.save()

    # ---------------- pen-facing

    def broadcast_agents(self):
        for p in list(self.pens):
            # `agent` is per pen: two pens can drive two different machines, and the
            # client uses it to label the chip it is currently talking to.
            lk = self.agents.get(p.route)
            asyncio.ensure_future(p.send({"type": "agents",
                                          "agents": self.agent_list(),
                                          "pending": self.state.pending_list(),
                                          "agent": (lk.name if lk else "")}))

    def agent_event(self, agent_id, e):
        """Re-broadcast an agent's codex event to the pens routed to it."""
        lk = self.agents.get(agent_id)
        t = e.get("type")
        if t == "approval":
            self.seq += 1
            ns = "%s#%s" % (agent_id[:8], e.get("id"))
            self.approvals[ns] = (agent_id, e.get("id"))
            e = dict(e, id=ns)
        if lk is not None:
            e = dict(e, agent=lk.name, agent_id=agent_id)
            if t == "state" and e.get("s") in ("running", "thinking",
                                               "approval"):
                lk.meta["busy"] = True
            elif t in ("final", "error") or (t == "state"
                                             and e.get("s") in ("done", "error",
                                                                "idle")):
                lk.meta["busy"] = False
        if t == "final":
            self.note("%s → final (%d chars)"
                      % ((lk.name if lk else agent_id[:8]),
                         len(e.get("text") or "")))
        elif t == "session_op":
            self.note("%s → %s session %s: %s"
                      % (lk.name if lk else agent_id[:8], e.get("op"),
                         str(e.get("key") or "")[-24:],
                         "ok" if e.get("ok") else e.get("error")),
                      "warn" if not e.get("ok") else "hub")
        elif t == "sessions":
            self.note("%s → %d codex sessions"
                      % (lk.name if lk else agent_id[:8],
                         len(e.get("sessions") or [])))
        elif t == "error":
            self.note("%s → error: %s"
                      % ((lk.name if lk else agent_id[:8]),
                         str(e.get("message"))[:120]), "warn")
        for p in list(self.pens):
            if p.route == agent_id or (p.route is None and not p.want
                                       and lk is not None and self.pick() is lk):
                asyncio.ensure_future(p.send(e))

    async def handle_pen(self, ws, path):
        addr = getattr(ws, "remote_address", "?")
        p = PenLink(self, ws, addr)
        self.pens.append(p)
        log("hub", "pen connected:", addr)
        try:
            async for raw in ws:
                p.last_seen = time.time()
                m = jloads(raw)
                if m is None:
                    continue
                await self.pen_msg(p, m)
        except websockets.exceptions.ConnectionClosed as e:
            log("hub", "pen closed:", getattr(e, "code", "?"),
                getattr(e, "reason", ""))
        except Exception as e:
            log("hub", "pen handler:", repr(e))
        finally:
            if p in self.pens:
                self.pens.remove(p)
            log("hub", "pen disconnected")

    async def pen_msg(self, p, m):
        t = m.get("type")
        if t == "hello":
            pt = self.cfg.get("pen_token") or ""
            if pt and not consteq(m.get("token"), pt):
                await p.send({"type": "error", "message": "unauthorized"})
                self.note("pen rejected (bad pen_token) from %s" % (p.addr,),
                          "warn")
                try:
                    await p.ws.close()
                except Exception:
                    pass
                return
            want = m.get("agent") or m.get("agent_id") or ""
            p.want = str(want)
            lk = self.pick(p.want)
            p.route = lk.agent_id if lk else None
            p.hello_done = True
            await p.send({"type": "hello_ok",
                          "codex": (lk.meta.get("codex") if lk else "none"),
                          "mode": (lk.meta.get("mode") if lk else "none"),
                          "agent": (lk.name if lk else ""),
                          "agents": self.agent_list(),
                          "pending": self.state.pending_list(),
                          "hub": "veyra-hub/1.0",
                          "protocol": PROTOCOL})
            return
        if not p.hello_done:
            p.hello_done = True      # legacy pens skip hello bookkeeping
        lk = self.target(p)
        if lk is None and t in ("run", "approve", "deny", "stop", "reset"):
            await p.send({"type": "error", "message": self.no_target(p)})
            return

        if t in ("sessions", "session", "session_archive", "session_del"):
            lk = self.target(p)
            if lk is None:
                await p.send({"type": "error", "message": self.no_target(p)})
                return
            p.route = lk.agent_id
            if t == "sessions":
                await lk.send({"type": "sessions_req", "id": self._rid(),
                               "limit": m.get("limit") or 30,
                               "workdir": m.get("workdir") or ""})
            elif t == "session":
                # skip/limit travel through: a long conversation is read in windows
                await lk.send({"type": "session_req", "id": self._rid(),
                               "session": str(m.get("id") or m.get("key") or ""),
                               "max_msgs": m.get("max_msgs") or 60,
                               "skip": int(m.get("skip") or 0)})
            else:
                key = str(m.get("key") or m.get("id") or "")
                if not key:
                    await p.send({"type": "error", "message": "缺会话 key"})
                    return
                # the operation happens on that machine, on its own files
                await lk.send({"type": "session_archive_req"
                               if t == "session_archive" else "session_del_req",
                               "id": self._rid(), "key": key})
                self.note("pen %s session %s → %s"
                          % ("归档" if t == "session_archive" else "删除",
                             key[-24:], lk.name), "warn")
            return

        if t == "select":
            nxt = self.pick(str(m.get("agent") or m.get("agent_id") or ""))
            if nxt is None:
                await p.send({"type": "error", "message": "no such agent"})
                return
            p.route = nxt.agent_id
            p.want = nxt.name
            await p.send({"type": "state", "s": "idle", "agent": nxt.name})
            self.note("pen → agent %s" % nxt.name)
            return

        if lk is None:
            return
        if t == "run":
            text = (m.get("text") or "").strip()
            if not text:
                return
            if lk.meta.get("busy"):
                await p.send({"type": "error", "agent": lk.name,
                              "message": "busy: %s is already running"
                                         % lk.name})
                return
            p.route = lk.agent_id
            self.note("run → %s: %s" % (lk.name, text[:120]))
            ack = await lk.cmd("run", text=text, timeout=20)
            if ack.get("ok"):
                lk.meta["busy"] = True   # don't wait for a state event to know
            if not ack.get("ok"):
                await p.send({"type": "error", "agent": lk.name,
                              "message": ack.get("error") or "agent refused"})
                return
            await p.send({"type": "state", "s": "thinking", "agent": lk.name})
        elif t in ("approve", "deny"):
            rid = str(m.get("id") or "")
            ent = self.approvals.pop(rid, None)
            if ent is None:
                ent = (lk.agent_id, rid)      # pen answered with the raw id
            # `id` is the hub->agent RPC id, so the approval id rides separately
            await lk.cmd("approve" if t == "approve" else "deny",
                         approval_id=str(ent[1]), timeout=10)
            self.note("%s %s (#%s)" % (lk.name, t, rid[:24]))
        elif t == "stop":
            ack = await lk.cmd("stop", timeout=10)
            lk.meta["busy"] = False
            await p.send({"type": "state", "s": "idle", "agent": lk.name})
            self.note("stop → %s%s" % (lk.name,
                                       "" if ack.get("ok") else " (no ack)"))
        elif t == "reset":
            ack = await lk.cmd("reset", timeout=20)
            if not ack.get("ok"):
                await p.send({"type": "error", "agent": lk.name,
                              "message": ack.get("error") or "reset failed"})
                return
            await p.send({"type": "state", "s": "idle", "agent": lk.name})
            self.note("new thread on %s" % lk.name)

    # ---------------- http

    def authed(self, headers):
        """A hub on a public IP must not leak the fleet to whoever probes it."""
        pt = self.cfg.get("pen_token") or ""
        if not pt:
            return True
        import base64
        hdr = headers.get("Authorization") or ""
        if hdr.lower().startswith("basic "):
            try:
                got = base64.b64decode(hdr[6:].strip()).decode().split(":", 1)[1]
            except Exception:
                return False
            return consteq(got, pt)
        if "?" in (self._path or ""):
            for kv in self._path.split("?", 1)[1].split("&"):
                if kv.startswith("token=") and consteq(kv[6:], pt):
                    return True
        return False

    # ---- the agent bundle: how a new codex machine gets installed ----------
    # A strict allowlist, so hub.config (the tokens) is unreachable by
    # construction, and agent.config is served as the checked-in template with
    # hub/token filled in per request -- a live pairing token never leaves here.
    BUNDLE = {"agent.py": "agent.py", "codex_core.py": "codex_core.py",
              "veyra_net.py": "veyra_net.py", "fake_codex.py": "fake_codex.py",
              "codex_sessions.py": "codex_sessions.py",
              # the systemd unit ships in the bundle too: a one-line install over the
              # public hub then survives a reboot (it used to be checkout-only)
              "veyra-agent.service": "deploy/veyra-agent.service"}
    TEMPLATES = {"agent.config": "deploy/agent.config.template"}
    INSTALLERS = {"install-agent.sh": "deploy/install-agent.sh",
                  "install-agent.ps1": "deploy/install-agent.ps1"}

    def _file(self, rel, ctype="text/plain"):
        p = os.path.join(HERE, rel)
        if not os.path.isfile(p):
            return self._missing("not shipped with this hub: " + rel)
        return self._ok(open(p, "rb").read(), ctype=ctype)

    @staticmethod
    def _missing(detail):
        return (http.HTTPStatus.NOT_FOUND,
                [("Content-Type", "application/json"), ("Cache-Control", "no-store")],
                json.dumps({"error": detail}).encode())

    def bundle(self, path, headers):
        if path == "/agent/manifest.json":
            files = {}
            for group in (self.BUNDLE, self.TEMPLATES, self.INSTALLERS):
                for name, rel in group.items():
                    p = os.path.join(HERE, rel)
                    if os.path.isfile(p):
                        raw = open(p, "rb").read()
                        item = {"bytes": len(raw)}
                        if group is self.TEMPLATES or group is self.INSTALLERS:
                            # hub=/token= are filled in per request, so a fixed
                            # hash would be wrong by construction. Installers count
                            # too: they get this hub's own base URL injected, which is
                            # what makes `curl <hub>/install-agent.sh | bash` work with
                            # no --hub and no local checkout.
                            item["generated"] = True
                        else:
                            item["sha256"] = hashlib.sha256(raw).hexdigest()
                        files[name] = item
            blob = "|".join("%s:%s" % (k, files[k].get("sha256", "generated"))
                            for k in sorted(files))
            return self._ok(json.dumps({
                "protocol": PROTOCOL, "files": files,
                "bundle": hashlib.sha256(blob.encode()).hexdigest()[:16]}).encode())
        # what this hub is called from the outside (behind nginx: the forwarded
        # host/proto, not the 127.0.0.1 socket it listens on)
        host = (headers.get("X-Forwarded-Host") or headers.get("Host") or "").strip()
        scheme = "https" if (headers.get("X-Forwarded-Proto") == "https"
                             or self.tls) else "http"

        if path.startswith("/agent/"):
            name = path[len("/agent/"):]
            if name in self.TEMPLATES:
                out = []
                for line in open(os.path.join(HERE, self.TEMPLATES[name]),
                                 encoding="utf-8").read().splitlines():
                    if line.startswith("hub=") and host:
                        out.append("hub=%s://%s" % (scheme, host))
                    else:
                        out.append(line)
                return self._ok((chr(10).join(out) + chr(10)).encode())
            if name in self.BUNDLE:
                return self._file(self.BUNDLE[name], ctype="text/plain; charset=utf-8")
            return self._missing("unknown agent file")
        if path in ("/install-agent.sh", "/install-agent.ps1"):
            fname = path.split("/")[-1]
            rel = self.INSTALLERS[fname]
            if not os.path.isfile(os.path.join(HERE, rel)):
                return self._missing("not shipped with this hub: " + rel)
            out, done = [], False
            for line in open(os.path.join(HERE, rel), encoding="utf-8").read().splitlines():
                if host and not done:
                    if fname.endswith(".sh") and line.startswith('HUB=""'):
                        line = 'HUB="%s://%s"' % (scheme, host); done = True
                    elif fname.endswith(".ps1") and "$Hub" in line and line.lstrip().startswith("[string]$Hub"):
                        line = '    [string]$Hub      = "%s://%s",' % (scheme, host); done = True
                out.append(line)
            return self._ok((chr(10).join(out) + chr(10)).encode(),
                            ctype="text/plain; charset=utf-8")
        return self._missing("not found")

    def http(self, path, request, headers=None):
        """Public endpoints: /health only says the hub is alive. Everything that
        describes the fleet needs the pen token once one is configured."""
        html = False
        self._path = path                      # authed() reads the query token here
        path = path.split("?", 1)[0]
        hdrs = headers or {}
        if path.startswith("/agent/") or path in ("/install-agent.sh",
                                                  "/install-agent.ps1"):
            return self.bundle(path, hdrs)
        full = self.authed(hdrs)
        if not full:
            if path == "/health":
                body = json.dumps({"ok": True, "role": "hub", "protocol": PROTOCOL,
                                   "online": len(self.agents),
                                   "auth": "pen_token required"}).encode()
                return self._ok(body)
            if path in ("/", "/index.html", "/status"):
                return (http.HTTPStatus.UNAUTHORIZED,
                        [("Content-Type", "text/plain"),
                         ("WWW-Authenticate", 'Basic realm="veyra-hub"')],
                        b"veyra hub: pen_token required (?token= or Basic auth)\n")
            return (http.HTTPStatus.FORBIDDEN,
                    [("Content-Type", "application/json")],
                    json.dumps({"error": "pen_token required"}).encode())
        if path == "/health":
            body = json.dumps({
                "ok": True, "role": "hub", "protocol": PROTOCOL,
                "agents": [{"name": a["name"], "online": a["online"],
                            "codex": a.get("codex"), "mode": a.get("mode"),
                            "busy": a.get("busy")} for a in self.agent_list()],
                "online": len(self.agents), "pens": len(self.pens),
                "uptime_s": int(time.time() - self.started)}).encode()
        elif path in ("/api/agents", "/api/agents.json"):
            body = json.dumps({"agents": self.agent_list(),
                               "pending": self.state.pending_list(),
                               "pens": len(self.pens),
                               "enrolment": "open" if self.cfg["allow_new_agents"]
                               == "1" else "approval required"}).encode()
        elif path in ("/api/pin", "/api/unpin", "/api/pending_reject", "/api/forget"):
            return self.api_mutate(path)
        elif path in ("/api/events", "/api/events.json"):
            body = json.dumps({"events": self.events[-60:]}).encode()
        elif path in ("/", "/index.html", "/status"):
            body = PAGE_HTML.encode()
            html = True
        else:
            return None
        return self._ok(body, html)

    def api_mutate(self, path):
        """Approve or revoke a machine over HTTP. Enrolment is otherwise closed,
        and hand-editing hub_state.json does not work (the hub rewrites that file
        from memory every heartbeat), so this is the supported way to add a box."""
        from urllib.parse import parse_qs, urlparse
        q = parse_qs(urlparse(self._path).query)
        want = (q.get("agent_id") or q.get("id") or q.get("name") or [""])[0].strip()
        if not want:
            return self._json(http.HTTPStatus.BAD_REQUEST,
                              {"ok": False, "error": "agent_id (or name) is required"})
        if path == "/api/pin":
            aid = self.state.find_pending(want)
            meta = {}
            if aid:
                meta = dict((self.state.raw.get("pending") or {}).get(aid) or {})
            else:
                known = [a for a in (self.state.raw.get("agents") or {})
                         if a == want or a.startswith(want)]
                if len(known) == 1:
                    aid = known[0]
                    meta = dict((self.state.raw.get("agents") or {}).get(aid) or {})
                elif len(want) >= 32:
                    aid, meta = want, {"name": (q.get("name") or [""])[0]}
            if not aid:
                return self._json(http.HTTPStatus.NOT_FOUND, {
                    "ok": False, "error": "no such pending agent",
                    "pending": [p.get("name") for p in self.state.pending_list()]})
            self.state.pin(aid, {k: meta.get(k) for k in
                                 ("name", "host", "platform", "workdir", "codex", "mode")
                                 if meta.get(k)})
            self.note("agent approved: %s (%s) -- it reconnects within ~12 s"
                      % (meta.get("name") or aid[:8], aid[:8]), "warn")
            self.state.save()
            self.broadcast_agents()
            return self._json(http.HTTPStatus.OK, {"ok": True, "agent_id": aid,
                                                   "agents": self.agent_list()})
        aid = None
        for a in list(self.agents) + sorted((self.state.raw.get("agents") or {})):
            if a == want or a.startswith(want):
                aid = a
                break
        if aid is None:
            aid = self.state.find_pending(want)
        if aid is None:
            return self._json(http.HTTPStatus.NOT_FOUND,
                              {"ok": False, "error": "no such agent"})
        if path == "/api/pending_reject":
            self.state.drop_pending(aid)
            self.note("pending agent ignored: %s" % aid[:8], "warn")
            self.state.save()
            self.broadcast_agents()
            return self._json(http.HTTPStatus.OK, {"ok": True, "rejected": aid})
        lk = self.agents.pop(aid, None)
        if path == "/api/forget":
            # a decommissioned box should leave the list entirely, not sit there as
            # an offline row the pen keeps showing
            if lk is not None:
                self.agents[aid] = lk
                return self._json(http.HTTPStatus.CONFLICT, {
                    "ok": False,
                    "error": "%s 还在线：先移出名单（或停掉它的 agent）再删除记录"
                             % lk.name})
            if not self.state.forget(aid):
                return self._json(http.HTTPStatus.NOT_FOUND,
                                  {"ok": False, "error": "no such agent record"})
            self.note("agent record forgotten: %s" % aid[:8], "warn")
            self.state.save()
            self.broadcast_agents()
            return self._json(http.HTTPStatus.OK, {"ok": True, "forgotten": aid})
        self.state.unpin(aid)
        if lk is not None:
            lk.alive = False
            lk.rpc.fail_all("unpinned by the operator")
            asyncio.ensure_future(self.close_ws(lk))
        self.note("agent unpinned: %s (%s) -- it needs approval to come back"
                  % (lk.name if lk else aid[:8], aid[:8]), "warn")
        self.state.save()
        self.broadcast_agents()
        return self._json(http.HTTPStatus.OK, {"ok": True, "unpinned": aid})

    async def close_ws(self, lk):
        try:
            await lk.ws.close()
        except Exception:
            pass

    def _json(self, status, obj):
        body = json.dumps(obj, ensure_ascii=False).encode()
        return (status, [("Content-Type", "application/json"),
                         ("Content-Length", str(len(body))),
                         ("Cache-Control", "no-store")], body)

    @staticmethod
    def _ok(body, html=False, ctype=None):
        return (http.HTTPStatus.OK,
                [("Content-Type", ctype or ("text/html; charset=utf-8" if html
                                            else "application/json")),
                 ("Content-Length", str(len(body))),
                 ("Cache-Control", "no-store")],
                body)


PAGE_HTML = """<!doctype html><meta charset=utf-8>
<title>Veyra codex hub</title>
<style>
body{background:#0b0e11;color:#e6edf3;font:14px/1.5 ui-sans-serif,system-ui;margin:24px}
h1{font-size:18px;margin:0 0 4px}.sub{color:#8b98a5;margin-bottom:18px;font-size:12px}
table{border-collapse:collapse;width:100%;max-width:900px}
th,td{text-align:left;padding:7px 10px;border-bottom:1px solid #1c2530;font-size:13px}
th{color:#8b98a5;font-weight:500}
.dot{display:inline-block;width:9px;height:9px;border-radius:50%;background:#4b5563;margin-right:7px}
.dot.up{background:#3fb950}.dot.warn{background:#d29922}
code{font:12px ui-monospace,monospace;color:#a8bccf}
.ev{color:#8b98a5;font:12px ui-monospace,monospace;margin-top:18px;max-width:900px}
</style>
<h1>Veyra codex hub</h1>
<div class="sub" id="s">loading…</div>
<table><thead><tr><th></th><th>Agent</th><th>workdir</th><th>codex</th>
<th>状态</th><th>最后上报</th><th></th></tr></thead><tbody id="b"></tbody></table>
<h1 style="font-size:15px;margin-top:24px">待批准机器</h1>
<div class="sub">机器带对了 agent_token 但还没进名单 -- 点「批准」后它 ~12 s 内接入</div>
<table><thead><tr><th>Agent</th><th>host</th><th>workdir</th><th>上报的 codex</th>
<th>请求于</th><th>操作</th></tr></thead><tbody id="p"></tbody></table>
<div class="ev" id="e"></div>
<script>
// The page can be opened with ?token=<pen_token>; action links have to carry it too,
// otherwise they answer "pen_token required" once the browser stops replaying the
// Basic auth header. Acting in place (fetch, then re-render) also keeps you from
// losing the page the moment you click something.
const TK=(new URLSearchParams(location.search).get('token')||'');
const U_PIN='/api/pin?agent_id=',U_UNPIN='/api/unpin?agent_id=',
      U_FORGET='/api/forget?agent_id=',U_REJ='/api/pending_reject?agent_id=';
function q(u){return u+(TK?('&token='+encodeURIComponent(TK)):'')}
function esc(s){return String(s).replace(/[&<>"]/g,c=>(
  {'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]))}
function act(el){
  fetch(q(el.href)).then(x=>x.json()).then(j=>{
    document.getElementById('s').textContent
      =j.ok?('已'+el.textContent+'，名单已更新')
            :('操作失败（'+el.textContent+'）：'+(j.error||JSON.stringify(j)));
    r();
  }).catch(x=>{document.getElementById('s').textContent='操作失败: '+x});
  return false;
}
function link(u,id,txt){return '<a href="'+u+id+'" onclick="return act(this)">'+txt+'</a>'}
async function r(){
  let a,e;
  try{a=await (await fetch(q('/api/agents'))).json();
      e=await (await fetch(q('/api/events'))).json()}catch(x){
    document.getElementById('s').textContent='hub unreachable';return}
  document.getElementById('s').textContent=a.agents.length+' agent(s) · '
    +(a.agents.filter(x=>x.online).length)+' online · '+a.pens+' pen(s) connected'
    +(a.pending&&a.pending.length?(' · '+a.pending.length+' awaiting approval'):'')
    +' · enrolment: '+(a.enrolment||'?');
  document.getElementById('b').innerHTML=a.agents.map(x=>'<tr><td><span class="dot '
    +(x.online?(x.busy?'warn':'up'):'')+'"></span></td><td>'+esc(x.name)+'</td><td><code>'
    +esc(x.workdir||'-')+'</code></td><td><code>'+esc(((x.codex||'')+' '+(x.mode||''))
    .trim())+'</code></td><td>'+(x.online?(x.busy?'busy':'idle'):'offline')
    +'</td><td>'+(x.online?(x.uptime_s||0)+'s':(x.seen_s!=null?x.seen_s+'s ago':'-'))
    +'</td><td>'+(x.online
      ?(link(U_UNPIN,x.id,'移出名单')+'（会立刻踢下线）')
      :(link(U_PIN,x.id,'批准')+' · '+link(U_UNPIN,x.id,'移出名单')+' · '
        +link(U_FORGET,x.id,'删除记录')))
    +'</td></tr>').join('')
    ||'<tr><td colspan=7>no agent has ever connected</td></tr>';
  document.getElementById('p').innerHTML=(a.pending||[]).map(x=>'<tr><td>'
    +esc(x.name||'?')+'</td><td><code>'+esc(x.host||'-')+'</code></td><td><code>'
    +esc(x.workdir||'-')+'</code></td><td><code>'+esc(((x.codex||'')+' '+(x.mode||''))
    .trim())+'</code></td><td>'+(x.seen_s!=null?x.seen_s+'s ago':'-')+'</td><td>'
    +link(U_PIN,x.id,'批准')+' · '+link(U_REJ,x.id,'忽略')+'</td></tr>').join('')
    ||'<tr><td colspan=6>none</td></tr>';
  document.getElementById('e').innerHTML=(e.events||[]).slice(-14).reverse()
    .map(v=>new Date(v.t*1000).toLocaleTimeString()+'  '+v.text)
    .join('<br>');
}
r();setInterval(r,2000);
</script>
"""


# ------------------------------------------------------------------- main

async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--config", default=os.path.join(HERE, "hub.config"))
    a = ap.parse_args()
    cfg = load_config(a.config, DEFAULTS)
    sp = os.environ.get("VEYRA_STATE") or cfg["state_file"]
    if not os.path.isabs(sp):
        sp = os.path.join(HERE, sp)
    state = State(sp, cfg.get("agent_token") or "")
    port = int(cfg["port"])
    hub = Hub(cfg, state)
    if not os.environ.get("HUB_QUIET"):
        log("hub", "agent pairing token:", state.agent_token)
        if cfg.get("pen_token"):
            log("hub", "pen token required (pen_token is set)")

    async def process_request(path, request_headers):
        if request_headers.get("Upgrade", "").lower() != "websocket":
            return hub.http(path, request_headers, request_headers)
        return None

    async def handler(ws, path):
        if path.startswith(AGENT_PATH):
            await hub.handle_agent(ws, path)
        else:
            await hub.handle_pen(ws, path)

    stop = asyncio.get_event_loop().create_future()
    for s in (signal.SIGINT, signal.SIGTERM):
        try:
            asyncio.get_event_loop().add_signal_handler(s, stop.set_result, None)
        except Exception:
            pass

    ssl_ctx = None
    cert, key = cfg.get("tls_cert") or "", cfg.get("tls_key") or ""
    if cert and key:
        import ssl
        ssl_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ssl_ctx.load_cert_chain(cert, key)
        hub.tls = True
        log("hub", "TLS on:", cert)

    asyncio.ensure_future(hub.sweeper())
    async with websockets.serve(handler, "0.0.0.0", port, ssl=ssl_ctx,
                                ping_interval=20,
                                ping_timeout=20, close_timeout=5,
                                process_request=process_request):
        scheme = "wss" if ssl_ctx else "ws"
        log("hub", "pens dial   %s://<this-host>:%d/" % (scheme, port))
        log("hub", "agents dial %s://<this-host>:%d%s" % (scheme, port, AGENT_PATH))
        log("hub", "status page http%s://127.0.0.1:%d/%s"
            % ("s" if ssl_ctx else "", port,
               "  (pen_token required)" if cfg.get("pen_token") else ""))
        hub.note("hub started on :%d" % port)
        state.save()
        await stop
    log("hub", "bye")


if __name__ == "__main__":
    try:
        asyncio.get_event_loop().run_until_complete(main())
    except KeyboardInterrupt:
        pass
