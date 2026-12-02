#!/usr/bin/env python3
"""
LEGACY single-process gateway (pre-hub/agent split, kept as a fallback):
bridges the TS500 pen (WebSocket) straight to the Codex CLI on this host.

New deployments should use hub.py + agent.py (one hub, many agents -- see
docs/plan.md). The codex plumbing lives in codex_core.py and is shared.

  pen -> gw : hello | run{text} | approve{id} | deny{id} | stop | reset
  gw  -> pen: hello_ok{codex,mode} | state{s} | chunk{kind,text}
              | approval{id,prompt} | final{text} | error{message}

Codex integration:
  - primary : `codex app-server` (stdio JSON-RPC v2: initialize /
              thread/start / turn/start / turn/interrupt + item deltas +
              approval server-requests)
  - fallback: `codex exec --json` (JSONL) when the app-server handshake fails
              (non-interactive: approval degrades to display-only)
"""
import asyncio
import json
import os
import signal
import subprocess
import sys

import http, websockets

HERE = os.path.dirname(os.path.abspath(__file__))
CONFIG_PATH = sys.argv[1] if len(sys.argv) > 1 else os.path.join(HERE, "gw.config")


def load_config(path):
    cfg = {
        "port": "8765",
        "workdir": "/root/Veyra",
        "codex_bin": "/root/.vscode-server/extensions/openai.chatgpt-26.1021.22027-linux-x64/bin/linux-x86_64/codex.real",
        "sandbox": "workspace-write",
        "approval": "on-request",
    }
    if os.path.exists(path):
        for line in open(path, encoding="utf-8"):
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            if "=" in line:
                k, v = line.split("=", 1)
                cfg[k.strip()] = v.strip()
    return cfg


CFG = load_config(CONFIG_PATH)
PORT = int(CFG["port"])


DEBUG = os.environ.get("GW_DEBUG") == "1"


def log(*a):
    print("[gw]", *a, flush=True)


# ---------------------------------------------------------------- codex core


from codex_core import CodexAppServer, CodexExec, configure as configure_codex
configure_codex(CFG)
import codex_core
codex_core.DEBUG = DEBUG

# ---------------------------------------------------------------- gateway

async def safe_send(ws, payload):
    """Send to the pen, tolerating a client that vanished mid-run."""
    try:
        await ws.send(payload if isinstance(payload, str) else json.dumps(payload))
        return True
    except websockets.exceptions.ConnectionClosed:
        return False


class Gateway:
    def __init__(self):
        self.mode = None
        self.version = "unknown"
        self.codex = None
        self.busy = False

    async def hello(self, ws):
        await safe_send(ws, {"type": "hello_ok",
                             "codex": self.version, "mode": self.mode})

    def event(self, ws):
        async def on_event(e):
            await safe_send(ws, e)
        return on_event

    async def boot(self):
        on_dummy = None
        async def sink(e):
            pass
        app = CodexAppServer(sink)
        if await app.start():
            self.codex = app
            self.mode = "app-server"
            self.version = app.version
            log("codex app-server ready:", self.version)
            return
        await app.stop()
        log("app-server failed, falling back to exec mode")
        ex = CodexExec(sink)
        if await ex.start():
            self.codex = ex
            self.mode = "exec"
            self.version = ex.version
            log("codex exec ready:", self.version)
            return
        self.mode = None
        self.version = "unavailable"
        log("codex unavailable")

    async def handle(self, ws, raw):
        log("msg from", getattr(ws, "remote_address", "?"), ":", raw[:160])
        try:
            msg = json.loads(raw)
        except Exception:
            return
        t = msg.get("type")
        c = self.codex
        if t == "hello":
            await self.hello(ws)
        elif t == "run":
            text = (msg.get("text") or "").strip()
            if not text:
                return
            if self.busy:
                await safe_send(ws, {"type": "error",
                                     "message": "busy: previous run active"})
                return
            self.busy = True
            await safe_send(ws, {"type": "state", "s": "thinking"})
            on_event = self.event(ws)
            if isinstance(c, CodexAppServer):
                # rebind events to this socket (clears busy on done/error)
                c.on_event = build_event_hook(self, ws)
                if c.new_thread_next or c.thread_id is None:
                    if not await c.new_thread():
                        await self._fail(ws, "codex thread/start failed")
                        return
                if await c.start_turn(text) is None:
                    await self._fail(ws, "codex turn/start failed")
                    return
            elif isinstance(c, CodexExec):
                c.on_event = build_event_hook(self, ws)
                await c.new_thread()
                if await c.start_turn(text) is None:
                    await self._fail(ws, "codex exec failed")
                    return
            else:
                await self._fail(ws, "codex unavailable")
        elif t in ("approve", "deny"):
            rid = msg.get("id") or ""
            if c is not None:
                c.respond_approval(rid, t == "approve")
                await safe_send(ws, {"type": "state", "s": "running"})
        elif t == "stop":
            if c is not None:
                await c.interrupt()
            self.busy = False
            await safe_send(ws, {"type": "state", "s": "idle"})
        elif t == "reset":
            if isinstance(c, CodexAppServer):
                c.new_thread_next = True
            await safe_send(ws, {"type": "state", "s": "idle"})

    async def _fail(self, ws, message):
        self.busy = False
        await safe_send(ws, {"type": "state", "s": "error"})
        await safe_send(ws, {"type": "error", "message": message})


def build_event_hook(gw, ws):
    async def on_event(e):
        await safe_send(ws, e)
        if e.get("type") in ("final", "error") or e.get("type") == "state" \
                and e.get("s") in ("done", "error"):
            gw.busy = False
    return on_event


async def main():
    log("starting on 0.0.0.0:%d (config: %s)" % (PORT, CONFIG_PATH))
    gw = Gateway()
    await gw.boot()

    async def process_request(path, request):
        if path == "/health":
            import http
            body = json.dumps({"ok": gw.mode is not None,
                               "codex": gw.version, "mode": gw.mode,
                               "workdir": CFG["workdir"]}).encode()
            return (http.HTTPStatus.OK,
                    [("Content-Type", "application/json"),
                     ("Content-Length", str(len(body)))],
                    body)
        return None

    async def handler(ws, path):
        log("pen connected:", getattr(ws, "remote_address", "?"))
        # bind the current codex events to this socket
        if gw.codex is not None:
            gw.codex.on_event = build_event_hook(gw, ws)
        try:
            async for raw in ws:
                await gw.handle(ws, raw)
        except websockets.exceptions.ConnectionClosed as e:
            # the pen vanished mid-message; a normal part of reconnect churn
            log("pen connection closed:", getattr(e, "code", "?"),
                getattr(e, "reason", ""))
        except Exception as e:
            log("handler error:", repr(e))
        finally:
            gw.busy = False
            log("pen disconnected")

    stop = asyncio.get_event_loop().create_future()
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            asyncio.get_event_loop().add_signal_handler(sig, stop.set_result, None)
        except Exception:
            pass

    async with websockets.serve(handler, "0.0.0.0", PORT,
                                process_request=process_request):
        log("listening on 0.0.0.0:%d" % PORT)
        await stop

    if gw.codex is not None:
        await gw.codex.stop()
    log("bye")


if __name__ == "__main__":
    try:
        asyncio.get_event_loop().run_until_complete(main())
    except KeyboardInterrupt:
        pass