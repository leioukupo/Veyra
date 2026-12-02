#!/usr/bin/env python3
"""Fake streaming ASR (mimics the 2080ti /ws/asr protocol) for pen-side testing.

FAKE_ASR_TEXT overrides the final transcript (use %d for a call counter), so the
pen can be driven with a meaningful instruction instead of the default greeting.
"""
import asyncio, json, os
import http, websockets

PORT = 18001
count = 0
TEMPLATE = os.environ.get("FAKE_ASR_TEXT", "你好，这是第%d次模拟识别结果")


def final_text():
    return TEMPLATE % count if "%d" in TEMPLATE else TEMPLATE

async def asr(ws, path):
    global count
    frames = 0
    async for msg in ws:
        if isinstance(msg, bytes):
            frames += 1
            if frames == 5:
                await ws.send(json.dumps({"type": "partial", "text": "你好"}, ensure_ascii=False))
            elif frames == 10:
                await ws.send(json.dumps({"type": "partial", "text": "你好，测试语音"}, ensure_ascii=False))
            elif frames == 15:
                await ws.send(json.dumps({"type": "partial", "text": "你好，测试语音识别"}, ensure_ascii=False))
        else:
            try:
                o = json.loads(msg)
            except Exception:
                continue
            if o.get("type") == "reset":
                frames = 0
                print("asr: reset (frames so far: %d)" % frames, flush=True)
            elif o.get("type") == "finish":
                count += 1
                print("asr: finish (frames: %d)" % frames, flush=True)
                await ws.send(json.dumps(
                    {"type": "final", "text": final_text()}, ensure_ascii=False))

async def main():
    async def process_request(path, request):
        if path == "/health":
            body = json.dumps({"ok": True, "asr_sample_rate": 16000}).encode()
            return (http.HTTPStatus.OK, [("Content-Type", "application/json")], body)
        return None
    async with websockets.serve(asr, "0.0.0.0", PORT, process_request=process_request):
        print("fake ASR on %d" % PORT, flush=True)
        await asyncio.Future()

asyncio.get_event_loop().run_until_complete(main())
