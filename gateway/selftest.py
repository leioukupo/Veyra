#!/usr/bin/env python3
"""Drive the pen<->hub WS protocol end to end (host-side smoke test).

  ./selftest.py --agents                 show the hub's codex fleet and exit
  ./selftest.py --agent veyra-host "…"   route this run to one agent
Against the legacy single-process gateway, point --url at it (no agents field).

  ./selftest.py "一句话回答：1+1=?"            # run, print every event
  ./selftest.py --approve "运行 touch /tmp/veyra_approve_test"
  ./selftest.py --deny  "运行 touch /tmp/veyra_deny_test"
  ./selftest.py --stop-after 4 "写一个 300 行的 python 文件"
  ./selftest.py --reset "<prompt>"             # send reset (new thread) first
"""
import argparse, asyncio, json, os, sys
import websockets


def load_config(path=None):
    cfg = {"port": 8765}
    if path is None:
        here = os.path.dirname(os.path.abspath(__file__))
        for cand in ("hub.config", "gw.config"):
            if os.path.exists(os.path.join(here, cand)):
                path = os.path.join(here, cand)
                break
    try:
        for line in open(path, encoding="utf-8"):
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                k, v = line.split("=", 1)
                cfg[k.strip()] = v.strip()
    except FileNotFoundError:
        pass
    return cfg


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("prompt", nargs="?", default="")
    ap.add_argument("--approve", action="store_true")
    ap.add_argument("--deny", action="store_true")
    ap.add_argument("--stop-after", type=float, default=0)
    ap.add_argument("--reset", action="store_true")
    ap.add_argument("--url", default=None)
    ap.add_argument("--timeout", type=float, default=180)
    ap.add_argument("--agent", default=None, help="route to this codex agent")
    ap.add_argument("--token", default=None, help="hub pen_token, if required")
    ap.add_argument("--agents", action="store_true", help="just print the fleet")
    a = ap.parse_args()

    url = a.url or "ws://127.0.0.1:%s/" % load_config().get("port", 8765)
    if a.agents:
        ap.exit(0, "use: curl -s http://127.0.0.1:%s/api/agents"
                % load_config().get("port", 8765))
    events = []
    async with websockets.connect(url, ping_interval=20) as ws:
        async def send(**o):
            await ws.send(json.dumps(o, ensure_ascii=False))

        if a.agent:
            await send(type="select", agent=a.agent)
        await send(type="hello", token=a.token or None)
        first = json.loads(await ws.recv())
        ags = first.get("agents")
        if ags is not None:
            print("hub fleet: " + ", ".join(
                "%s%s(%s)" % (x["name"], "*" if x.get("online") else " ",
                              "busy" if x.get("busy") else "idle")
                for x in ags) + "   <- routed: " + str(first.get("agent")))
        else:
            print("(legacy gateway: no fleet in hello_ok)")
        print("<- " + json.dumps(first, ensure_ascii=False)[:300])
        if a.reset:
            await send(type="reset")

        async def pump():
            async for raw in ws:
                try:
                    o = json.loads(raw)
                except Exception:
                    print("<- raw:", raw[:200]); continue
                events.append(o)
                t = o.get("type")
                if t == "chunk":
                    print("  [%-7s] %s" % (o.get("kind"), (o.get("text") or "")[:160].replace("\n", " ")))
                else:
                    print("<- %s" % raw[:400])
                if t == "approval":
                    if a.approve:
                        await send(type="approve", id=o.get("id"))
                        print("-> approve", o.get("id"))
                    elif a.deny:
                        await send(type="deny", id=o.get("id"))
                        print("-> deny", o.get("id"))
                    else:
                        print("!! approval seen but neither --approve nor --deny")
                if t in ("final", "error"):
                    return

        task = asyncio.ensure_future(pump())
        if not a.prompt:
            await asyncio.sleep(1.5)
            task.cancel()
            return 0
        await send(type="run", text=a.prompt)
        if a.stop_after:
            await asyncio.sleep(a.stop_after)
            await send(type="stop")
            print("-> stop (after %ss)" % a.stop_after)
        try:
            await asyncio.wait_for(task, timeout=a.timeout)
        except asyncio.TimeoutError:
            print("!! timeout after %ss" % a.timeout)
            task.cancel()

    kinds = {}
    for e in events:
        k = e.get("type")
        if k == "chunk":
            k = "chunk:" + str(e.get("kind"))
        kinds[k] = kinds.get(k, 0) + 1
    print("summary:", kinds)
    return 0 if any(e.get("type") == "final" for e in events) else 1


sys.exit(asyncio.get_event_loop().run_until_complete(main()))
