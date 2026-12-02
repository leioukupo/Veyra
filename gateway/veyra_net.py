#!/usr/bin/env python3
"""Shared WebSocket plumbing for the Veyra codex hub + agents.

Modelled on beszel's hub/agent split:

  * the **agent** (a machine that owns a codex checkout) dials *out* to the hub
    and keeps one persistent WebSocket open -- dev machines need no inbound port
  * the **hub** is the single endpoint the pen talks to; it keeps a registry of
    agents (name / workdir / codex version / online state) and routes one pen
    "session" to one agent
  * commands hub -> agent carry an `id` and are answered with an `ack{id}`
    (beszel's request manager), while agent -> hub results stream as events
  * a fresh random nonce is challenged both ways, so the pairing token is never
    put on the wire
"""
import asyncio
import hashlib
import hmac
import json
import os
import secrets
import time

AGENT_PATH = "/ws/agent"
PROTOCOL = 1


# ------------------------------------------------------------------ config

def load_config(path, defaults):
    cfg = dict(defaults)
    if path and os.path.exists(path):
        for line in open(path, encoding="utf-8"):
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            if "=" in line:
                k, v = line.split("=", 1)
                cfg[k.strip()] = v.strip()
    return cfg


def log(tag, *a):
    print("[%s]" % tag, *a, flush=True)


# ------------------------------------------------------------------- auth

def new_token(n=24):
    return secrets.token_urlsafe(n)


def auth_mac(token, role, nonce, agent_id=""):
    """HMAC over the hub's fresh nonce; proves both sides know `token`."""
    msg = ("%s\n%s\n%s" % (role, nonce, agent_id)).encode()
    return hmac.new(token.encode(), msg, hashlib.sha256).hexdigest()


def consteq(a, b):
    return hmac.compare_digest(str(a or ""), str(b or ""))


# ------------------------------------------------------- id-keyed requests

class RpcChannel:
    """Outbound id -> pending future, so hub commands can be answered reliably."""

    def __init__(self, ws, tag="rpc"):
        self.ws = ws
        self.tag = tag
        self.pending = {}
        self.seq = 0
        self.last_rx = time.time()

    async def request(self, payload, timeout=15.0):
        """Send one command, wait for the matching ack. None = no answer."""
        self.seq += 1
        rid = str(self.seq)
        fut = asyncio.get_event_loop().create_future()
        self.pending[rid] = fut
        payload = dict(payload)
        payload["id"] = rid
        try:
            await self.ws.send(json.dumps(payload, ensure_ascii=False))
        except Exception as e:
            self.pending.pop(rid, None)
            log(self.tag, "send failed:", repr(e))
            return None
        try:
            return await asyncio.wait_for(fut, timeout)
        except asyncio.TimeoutError:
            self.pending.pop(rid, None)
            return None

    def resolve(self, msg):
        """Feed an inbound frame in; True if it was an ack we were waiting for."""
        rid = msg.get("id")
        if msg.get("type") != "ack" or rid is None:
            return False
        fut = self.pending.pop(str(rid), None)
        if fut is not None and not fut.done():
            fut.set_result(msg)
        return True

    def fail_all(self, reason="connection lost"):
        for fut in self.pending.values():
            if not fut.done():
                fut.set_result({"type": "ack", "ok": False, "error": reason})
        self.pending.clear()


# ---------------------------------------------------------------- helpers

def parse_endpoint(base, default_port):
    """'host[:port]' | 'ws(s)://host[:port]' -> (scheme, host, port)."""
    b = (base or "").strip()
    scheme = "ws"
    for p in ("wss://", "https://"):
        if b.startswith(p):
            scheme = "wss"
            b = b[len(p):]
            break
    else:
        for p in ("ws://", "http://"):
            if b.startswith(p):
                b = b[len(p):]
                break
    path = ""
    if "/" in b:
        b, path = b.split("/", 1)
        path = "/" + path
    host = b
    # "wss://hub.example.com" (behind nginx on 443) must not fall back to 8765
    port = 443 if scheme == "wss" else default_port
    if ":" in b:
        host, _, p = b.rpartition(":")
        try:
            port = int(p)
        except ValueError:
            pass
    return scheme, host or "127.0.0.1", port, path


class Backoff:
    """1s .. 30s, reset on a handshake that got us to `auth_ok`."""

    def __init__(self, lo=1.0, hi=30.0):
        self.lo, self.hi = lo, hi
        self.cur = lo

    def next(self):
        d = self.cur
        self.cur = min(self.cur * 2, self.hi)
        return d

    def reset(self):
        self.cur = self.lo


def jloads(raw):
    try:
        o = json.loads(raw)
        return o if isinstance(o, dict) else None
    except Exception:
        return None
