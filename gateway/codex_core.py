#!/usr/bin/env python3
"""Codex integration shared by the agent (and the legacy single-process gw.py).

Lives on the *agent* side of the hub/agent split: one long-lived
`codex app-server` (stdio JSON-RPC) or, as fallback, one `codex exec --json`
subprocess per run. Events are pushed to a sink callback as plain dicts:

  {type: state|chunk|approval|final|error, ...}

The hub/pen vocabulary is unchanged, so an agent is drop-in behind a hub.
"""
import asyncio
import json
import subprocess

CFG = {}                 # set by configure() (workdir / codex_bin / sandbox / approval)


def configure(cfg):
    CFG.clear()
    CFG.update(cfg)


DEBUG = False


def log(*a):
    print("[codex]", *a, flush=True)


class CodexAppServer:
    """Wraps one long-lived `codex app-server` subprocess (stdio JSON-RPC)."""

    def __init__(self, on_event):
        self.on_event = on_event          # async fn(dict) -> pen-bound message
        self.proc = None
        self.version = "unknown"
        self.thread_id = None
        self.turn_id = None
        self.new_thread_next = True
        self.pending = {}                # rpc id -> Future
        self.approvals = {}              # server request id -> method
        self.seq = 0

    async def start(self):
        self.proc = await asyncio.create_subprocess_exec(
            CFG["codex_bin"], "app-server",
            cwd=CFG["workdir"],
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.DEVNULL,
        )
        asyncio.ensure_future(self._read_loop())
        res = await self._rpc("initialize",
                              {"clientInfo": {"name": "veyra-gw", "version": "1.0"}},
                              timeout=20)
        if res is None:
            return False
        ua = res.get("userAgent", "codex")
        # userAgent like "codex_vscode/0.164.0-alpha.11.1 (Linux Unknown; x86_64) ..."
        self.version = ua.split(" (")[0]
        return True

    async def stop(self):
        if self.proc is None:
            return
        try:
            self.proc.terminate()
            await asyncio.wait_for(self.proc.wait(), 5)
        except Exception:
            try:
                self.proc.kill()
            except Exception:
                pass
        self.proc = None

    async def _read_loop(self):
        proc = self.proc
        try:
            while True:
                line = await proc.stdout.readline()
                if not line:
                    break
                line = line.decode("utf-8", "replace").strip()
                if not line:
                    continue
                try:
                    msg = json.loads(line)
                except Exception:
                    continue
                if DEBUG:
                    log("app-server <<", line[:600])
                try:
                    if "method" not in msg and "id" in msg:
                        fut = self.pending.pop(msg["id"], None)
                        if fut is not None and not fut.done():
                            if "error" in msg:
                                fut.set_exception(RuntimeError(str(msg["error"])))
                            else:
                                fut.set_result(msg.get("result"))
                    elif "method" in msg and "id" in msg:
                        self._server_request(msg)
                    else:
                        self._notification(msg)
                except Exception as e:
                    log("msg handler error:", e)
        except Exception as e:
            log("app-server read loop died:", e)

    def _next_id(self):
        self.seq += 1
        return str(self.seq)

    async def call(self, method, params, timeout=30):
        """Strict RPC -> (result, error_message).

        `_rpc` swallows failures, which is fine for a run but not for a session
        delete: the pen has to say why codex refused.
        """
        if self.proc is None:
            return None, "no app-server running"
        rid = self._next_id()
        fut = asyncio.get_event_loop().create_future()
        self.pending[rid] = fut
        try:
            self.proc.stdin.write(
                (json.dumps({"jsonrpc": "2.0", "id": rid,
                             "method": method, "params": params}) + "\n").encode())
            await self.proc.stdin.drain()
            return await asyncio.wait_for(fut, timeout), None
        except Exception as e:
            self.pending.pop(rid, None)
            return None, str(e) or repr(e)

    async def _rpc(self, method, params, timeout=30):
        res, _err = await self.call(method, params, timeout)
        return res

    def _server_request(self, msg):
        method = msg.get("method", "")
        rid = msg.get("id")
        params = msg.get("params") or {}
        approval_methods = (
            "item/commandExecution/requestApproval",
            "item/fileChange/requestApproval",
            "item/permissions/requestApproval",
            "applyPatchApproval",
            "execCommandApproval",
        )
        if method in approval_methods:
            # normalize id to str for the pen; keep the raw value for the reply
            self.approvals[str(rid)] = (method, rid)
            prompt = self._approval_prompt(method, params)
            self._emit({"type": "state", "s": "approval"})
            self._emit({"type": "approval", "id": str(rid), "prompt": prompt})
        else:
            # unsupported server request (mcp elicitation, attestation, ...)
            try:
                self.proc.stdin.write((json.dumps(
                    {"jsonrpc": "2.0", "id": rid,
                     "error": {"code": -32000,
                               "message": "not supported by veyra-gw"}}) + "\n").encode())
                asyncio.ensure_future(self.proc.stdin.drain())
            except Exception:
                pass

    @staticmethod
    def _approval_prompt(method, params):
        cmd = params.get("command")
        if isinstance(cmd, str) and cmd:
            return cmd[:300]
        if isinstance(cmd, list) and cmd:
            return " ".join(str(c) for c in cmd)[:300]
        parsed = params.get("parsedCmd")
        if isinstance(parsed, list) and parsed:
            return str(parsed[0])[:300]
        if params.get("reason"):
            return str(params["reason"])[:300]
        return method

    def respond_approval(self, rid, accept):
        ent = self.approvals.pop(str(rid), None)
        if ent is None:
            return
        _, raw_rid = ent
        msg = {"jsonrpc": "2.0", "id": raw_rid,
               "result": {"decision": "accept" if accept else "decline"}}
        log("responding approval", raw_rid, "accept" if accept else "decline")
        try:
            self.proc.stdin.write((json.dumps(msg) + "\n").encode())
            asyncio.ensure_future(self.proc.stdin.drain())
        except Exception as e:
            log("approval reply failed:", e)

    def _notification(self, msg):
        m = msg.get("method")
        p = msg.get("params") or {}
        if m == "item/agentMessage/delta":
            self._emit({"type": "chunk", "kind": "message",
                        "text": p.get("delta", "")})
        elif m == "item/reasoning/textDelta":
            self._emit({"type": "chunk", "kind": "thought",
                        "text": p.get("delta", "")})
        elif m == "item/reasoning/summaryTextDelta":
            self._emit({"type": "chunk", "kind": "thought",
                        "text": p.get("delta", "")})
        elif m in ("item/commandExecution/outputDelta",
                   "item/fileChange/outputDelta"):
            self._emit({"type": "chunk", "kind": "tool",
                        "text": (p.get("delta") or "")[:800]})
        elif m == "item/fileChange/patchUpdated":
            path = (p.get("fileDelta") or {}).get("path", "")
            self._emit({"type": "chunk", "kind": "tool",
                        "text": "file: %s\n" % path})
        elif m == "item/started":
            it = p.get("item") or {}
            t = it.get("type")
            if t == "commandExecution":
                cmd = it.get("command")
                if isinstance(cmd, list):
                    cmd = " ".join(str(c) for c in cmd)
                self._emit({"type": "chunk", "kind": "tool",
                            "text": "$ %s\n" % str(cmd)[:300]})
            elif t == "fileChange":
                path = (it.get("fileDelta") or {}).get("path", "")
                self._emit({"type": "chunk", "kind": "tool",
                            "text": "file: %s\n" % path})
        elif m == "turn/started":
            self.turn_id = (p.get("turn") or {}).get("id")
            self._emit({"type": "state", "s": "running"})
        elif m == "turn/completed":
            turn = p.get("turn") or {}
            self.turn_id = None
            err = turn.get("error")
            text = ""
            for it in turn.get("items") or []:
                if it.get("type") == "agentMessage" and it.get("text"):
                    text = it["text"]
            if err:
                self._emit({"type": "state", "s": "error"})
                self._emit({"type": "error", "message": str(err)[:500]})
            else:
                self._emit({"type": "state", "s": "done"})
                if text:
                    self._emit({"type": "final", "text": text})
        # everything else: ignore

    def _emit(self, e):
        asyncio.ensure_future(self.on_event(e))

    # -- session / turn ops --

    async def new_thread(self):
        if self.thread_id and not self.new_thread_next:
            return self.thread_id
        res = await self._rpc("thread/start", {
            "cwd": CFG["workdir"],
            "approvalPolicy": CFG.get("approval", "never"),
            "sandbox": CFG.get("sandbox", "danger-full-access"),
        }, timeout=60)
        if res is None:
            return None
        self.thread_id = (res.get("thread") or {}).get("id")
        self.new_thread_next = False
        return self.thread_id

    async def start_turn(self, text):
        res = await self._rpc("turn/start", {
            "threadId": self.thread_id,
            "input": [{"type": "text", "text": text}],
        }, timeout=60)
        if res is None:
            return None
        self.turn_id = (res.get("turn") or {}).get("id") or self.turn_id
        return res

    async def interrupt(self):
        if self.thread_id and self.turn_id:
            await self._rpc("turn/interrupt",
                            {"threadId": self.thread_id, "turnId": self.turn_id},
                            timeout=5)
            self.turn_id = None


class CodexExec:
    """Fallback: one `codex exec --json` subprocess per run (JSONL events)."""

    def __init__(self, on_event):
        self.on_event = on_event
        self.version = "unknown"
        self.proc = None
        self.approvals = {}
        self.pending_turn = None  # (text, agent_buf)

    async def start(self):
        try:
            out = subprocess.run(
                [CFG["codex_bin"], "--version"],
                capture_output=True, text=True, timeout=20,
            ).stdout.strip()
            self.version = out or "codex-exec"
            return True
        except Exception:
            return False

    def _emit(self, e):
        asyncio.ensure_future(self.on_event(e))

    async def new_thread(self):
        return "exec"  # no real threads; each run is a fresh session

    async def start_turn(self, text):
        cmd = [CFG["codex_bin"], "exec", "--json",
               "-C", CFG["workdir"],
               "-c", "sandbox_mode=%s" % CFG.get("sandbox", "danger-full-access"),
               "-c", "approval_policy=%s" % CFG.get("approval", "never"),
               text]
        self.proc = await asyncio.create_subprocess_exec(
            *cmd, cwd=CFG["workdir"],
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.DEVNULL,
        )
        self.pending_turn = {"agent": "", "final_sent": False}
        asyncio.ensure_future(self._read_loop())
        return {"ok": True}

    async def _read_loop(self):
        proc = self.proc
        try:
            while True:
                line = await proc.stdout.readline()
                if not line:
                    break
                line = line.decode("utf-8", "replace").strip()
                if not line:
                    continue
                try:
                    ev = json.loads(line)
                except Exception:
                    continue
                self._handle(ev)
        finally:
            st = -1
            try:
                st = proc.returncode if proc.returncode is not None else 0
            except Exception:
                pass
            if self.pending_turn is not None:
                pt = self.pending_turn
                self.pending_turn = None
                if st == 0 and pt["agent"] and not pt["final_sent"]:
                    self._emit({"type": "state", "s": "done"})
                    self._emit({"type": "final", "text": pt["agent"]})
                elif st != 0:
                    self._emit({"type": "state", "s": "error"})
                    self._emit({"type": "error",
                                "message": "codex exec exited %d" % st})
                else:
                    self._emit({"type": "state", "s": "done"})
                self.proc = None

    def _handle(self, ev):
        t = ev.get("type", "")
        if t == "session":
            self._emit({"type": "state", "s": "running"})
        elif t == "item.completed":
            it = ev.get("item") or {}
            itype = it.get("type")
            if itype == "agentMessage" and it.get("text"):
                if self.pending_turn is not None:
                    self.pending_turn["agent"] = it["text"]
                self._emit({"type": "chunk", "kind": "message",
                            "text": it["text"]})
            elif itype in ("reasoning", "commandExecution",
                           "exec_command", "patch_apply", "file_change"):
                text = it.get("text") or it.get("command") or ""
                if isinstance(text, list):
                    text = " ".join(str(x) for x in text)
                self._emit({"type": "chunk",
                            "kind": "thought" if itype == "reasoning" else "tool",
                            "text": str(text)[:800]})
        elif t.startswith("item") and t.endswith("requestApproval"):
            rid = ev.get("id") or ev.get("callId") or "exec-approval"
            self.approvals[str(rid)] = True
            prompt = ev.get("command") or ev.get("reason") or t
            if isinstance(prompt, list):
                prompt = " ".join(str(x) for x in prompt)
            self._emit({"type": "state", "s": "approval"})
            self._emit({"type": "approval", "id": str(rid),
                        "prompt": str(prompt)[:300]})
        elif t == "turn.completed":
            if self.pending_turn is not None:
                self.pending_turn["final_sent"] = True
            self._emit({"type": "state", "s": "done"})
            if self.pending_turn is not None and self.pending_turn["agent"]:
                self._emit({"type": "final",
                            "text": self.pending_turn["agent"]})
        elif t == "error":
            self._emit({"type": "state", "s": "error"})
            self._emit({"type": "error", "message": str(ev.get("message", ""))[:300]})

    def respond_approval(self, rid, accept):
        # exec mode: display-only; the subprocess decides by its own policy
        self.approvals.pop(rid, None)

    async def interrupt(self):
        if self.proc is not None:
            try:
                self.proc.terminate()
            except Exception:
                pass

    async def stop(self):
        await self.interrupt()


