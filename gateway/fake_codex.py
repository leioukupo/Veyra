#!/usr/bin/env python3
"""`codex app-server` stand-in for hub/agent tests (no model, no network).

Speaks just enough of the app-server JSON-RPC for codex_core.py:
initialize / thread/start / turn/start / turn/interrupt, item deltas,
turn/completed, and (when asked) a commandApproval server-request.

  FAKE_CODEX_ANSWER="..."     the reply text
  FAKE_CODEX_APPROVE=1        raise an approval before answering
  FAKE_CODEX_HOLD=2           seconds to spend streaming (also lets --stop test)
"""
import json
import os
import sys
import time

ANSWER = os.environ.get("FAKE_CODEX_ANSWER") or "fake codex 回答：已完成。"
APPROVE = os.environ.get("FAKE_CODEX_APPROVE") == "1"
HOLD = float(os.environ.get("FAKE_CODEX_HOLD") or "0.4")
INTERRUPTED = False


def out(o):
    sys.stdout.write(json.dumps(o, ensure_ascii=False) + "\n")
    sys.stdout.flush()


def notify(method, params):
    out({"jsonrpc": "2.0", "method": method, "params": params})


def wait_for_reply(rid, timeout=30):
    """Read stdin until the client answers our server-request."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        line = sys.stdin.readline()
        if not line:
            return None
        try:
            m = json.loads(line)
        except Exception:
            continue
        if m.get("id") == rid and "method" not in m:
            return m
        if m.get("method") == "turn/interrupt":
            out({"jsonrpc": "2.0", "id": m["id"], "result": {}})
    return None


def run_turn(prompt):
    global INTERRUPTED
    notify("turn/started", {"turn": {"id": "turn-%d" % int(time.time() * 1000)}})
    notify("item/reasoning/summaryTextDelta", {"delta": "思考：要处理「%s」\n" % prompt[:40]})
    notify("item/started", {"item": {"type": "commandExecution",
                                     "command": ["sh", "-c", "echo hi"]}})
    notify("item/commandExecution/outputDelta", {"delta": "hi\n"})
    if APPROVE:
        rid = 9001
        out({"jsonrpc": "2.0", "id": rid,
             "method": "item/commandExecution/requestApproval",
             "params": {"command": "sh -c 'echo approve-me'"}})
        rep = wait_for_reply(rid)
        decision = ((rep or {}).get("result") or {}).get("decision", "declined")
        notify("item/started", {"item": {"type": "commandExecution",
                                         "command": "decision=%s" % decision}})
        ANSWER_NOW = ("审批结果 %s，已按此继续。" % decision) if os.environ.get(
            "FAKE_CODEX_ANSWER") is None else ANSWER
    else:
        ANSWER_NOW = ANSWER
    pieces = [ANSWER_NOW[i:i + 6] for i in range(0, len(ANSWER_NOW), 6)] or [""]
    step = max(HOLD / len(pieces), 0.005)   # HOLD = the whole streaming phase
    for piece in pieces:
        if INTERRUPTED:
            break
        notify("item/agentMessage/delta", {"delta": piece})
        time.sleep(step)
    notify("turn/completed", {"turn": {"id": "turn-1", "items": [
        {"type": "agentMessage", "text": ANSWER_NOW}]}})


def main():
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            m = json.loads(line)
        except Exception:
            continue
        method, rid = m.get("method"), m.get("id")
        if method == "initialize":
            out({"jsonrpc": "2.0", "id": rid,
                 "result": {"userAgent": "fake_codex/9.9 (Linux test; x86_64)"}})
        elif method == "thread/start":
            out({"jsonrpc": "2.0", "id": rid,
                 "result": {"thread": {"id": "thread-%d" % (int(time.time() * 1000) % 100000)}}})
        elif method == "turn/start":
            out({"jsonrpc": "2.0", "id": rid, "result": {"turn": {"id": "turn-1"}}})
            INTERRUPTED = False
            run_turn(((m.get("params") or {}).get("input") or [{}])[0].get("text", ""))
        elif method == "turn/interrupt":
            INTERRUPTED = True
            out({"jsonrpc": "2.0", "id": rid, "result": {}})
        elif rid is not None:
            out({"jsonrpc": "2.0", "id": rid, "result": {}})


main()
