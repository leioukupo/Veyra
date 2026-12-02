#!/usr/bin/env python3
"""Fake TTS (mimics the 2080ti /ws/tts protocol: start -> PCM -> end)."""
import asyncio, json, math, struct
import http, websockets

PORT = 18003
RATE = 24000

def sine_ms(ms, freq=440.0, vol=0.35):
    n = int(RATE * ms / 1000)
    out = bytearray()
    for i in range(n):
        v = int(32767 * vol * math.sin(2 * math.pi * freq * i / RATE))
        out += struct.pack("<h", v)
    return bytes(out)

async def tts(ws, path):
    async for msg in ws:
        if isinstance(msg, bytes):
            continue
        try:
            o = json.loads(msg)
        except Exception:
            continue
        text = o.get("text", "")
        if not text:
            await ws.send(json.dumps({"type": "error", "message": "empty text"}))
            continue
        await ws.send(json.dumps({"type": "start",
                                  "voice": o.get("voice", "news-female"),
                                  "sample_rate": RATE}))
        await asyncio.sleep(0.15)  # fake first-token latency
        await ws.send(json.dumps({"type": "first", "ms": 150}))
        # one short beep per char-ish, capped
        chunks = 3 + min(len(text), 6)
        for i in range(chunks):
            await ws.send(sine_ms(200, 440 + 40 * i))
            await asyncio.sleep(0.02)
        await ws.send(json.dumps({"type": "end"}))

async def main():
    async def process_request(path, request):
        if path == "/health":
            body = json.dumps({"ok": True, "voices": ["news-female", "news-male"]}).encode()
            return (http.HTTPStatus.OK, [("Content-Type", "application/json")], body)
        return None
    async with websockets.serve(tts, "0.0.0.0", PORT, process_request=process_request):
        print("fake TTS on %d" % PORT, flush=True)
        await asyncio.Future()

asyncio.get_event_loop().run_until_complete(main())
