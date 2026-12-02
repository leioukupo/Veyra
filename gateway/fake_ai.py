#!/usr/bin/env python3
"""Fake OpenAI-compatible chat endpoint (SSE streaming + non-stream)."""
import json, time
from http.server import BaseHTTPRequestHandler, HTTPServer

ANSWER = ("好的！这是模拟 AI 的回答。"
          "我会分成几个句子来说。"
          "这样可以测试 TTS 的逐句切分与流式播放，"
          "也能验证自动播报的延迟表现。")

class H(BaseHTTPRequestHandler):
    def log_message(self, fmt, *a):
        import sys
        print("ai: " + (fmt % a), file=sys.stderr, flush=True)

    def do_GET(self):
        if self.path == "/health":
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps({"ok": True}).encode())
        else:
            self.send_response(404)
            self.end_headers()

    def do_POST(self):
        if self.path != "/chat/completions":
            self.send_response(404)
            self.end_headers()
            return
        n = int(self.headers.get("Content-Length", 0))
        body = self.rfile.read(n).decode("utf-8", "replace")
        try:
            req = json.loads(body)
        except Exception:
            req = {}
        q = ""
        msgs = req.get("messages") or []
        if msgs:
            q = str(msgs[-1].get("content", ""))
        if req.get("stream"):
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.end_headers()
            # answer depends a bit on the question so E2E can be verified
            reply = ANSWER + ("（你刚才说的是：%s。）" % q[:20]) if q else ANSWER
            for i in range(0, len(reply), 2):
                chunk = reply[i:i + 2]
                data = json.dumps({"choices": [{"delta": {"content": chunk}, "index": 0}]},
                                  ensure_ascii=False)
                self.wfile.write(("data: " + data + "\n\n").encode())
                self.wfile.flush()
                time.sleep(0.05)
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
        else:
            # DeepSeek-style: one JSON body after the whole answer is ready
            time.sleep(0.8)
            reply = ANSWER + ("（你刚才说的是：%s。）" % q[:20]) if q else ANSWER
            out = json.dumps({"choices": [{"message": {"role": "assistant",
                                                       "content": reply},
                                            "finish_reason": "stop"}],
                              "model": req.get("model", "fake")},
                             ensure_ascii=False)
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(out.encode())

if __name__ == "__main__":
    print("fake AI on 18005", flush=True)
    HTTPServer(("0.0.0.0", 18005), H).serve_forever()
