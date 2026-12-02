# 2080ti Voice API — ASR / TTS 调用文档

> 面向需要写客户端的开发者/AI。  
> 最后验证：2026-10-26（Tailscale 内网）、2026-11-03（公网映射，见 §1.1），实际请求均已通过。  
> 主机：`2080ti`（Ubuntu 24.04，RTX 2080 Ti 22GB，Turing unlock 已启用）

## 1. 服务地址

优先使用 Tailscale IP，避免依赖 DHCP：

| 服务 | 地址 | 说明 |
|---|---|---|
| ASR | `http://100.64.0.70:8001` | SenseVoice 离线 + Paraformer 流式 |
| TTS | `http://100.64.0.70:8003` | CosyVoice2 VLLM |

局域网地址：`192.168.31.26`（可能随 DHCP 变化，不推荐写死）。

- 没有 HTTPS
- 没有 API Key / Bearer Token
- 只能在 Tailscale / 受信局域网内调用，不要暴露公网

> **不要使用 `8001` 的 `/v1/audio/speech`。**  
> 8001 当前 `LOAD_KOKORO=0`，TTS 模型列表为空，`/v1/audio/speech` 会 500。  
> TTS 统一走 **8003**。

### 1.1 公网映射（2026-11-03 实测）

| 2080ti 本机 | 公网地址 | 服务 |
|---|---|---|
| `127.0.0.1:8001` | `203.0.113.11:25304` | voice-server（ASR） |
| `127.0.0.1:8003` | `203.0.113.11:15462` | cosy-vllm（TTS） |

把文中所有 `100.64.0.70:8001 / :8003` 换成对应公网地址即可，**路径与协议完全不变**
（`/health`、`/ws/asr`、`/ws/tts` 已实测；公网侧同样没有 HTTPS、没有鉴权）。

实测（2026-11-03，宿主机 `192.168.31.88` → 公网）：

| 项 | 结果 |
|---|---|
| `GET :25304/health`、`GET :15462/health` | 都 `ok:true`，HTTP RTT ≈50 ms |
| `WS :15462/ws/tts`（"今天天气怎么样"） | 服务端自报首帧 **464 ms**，客户端收到首帧 0.71 s，音频时长 1.68 s |
| 把该音频 24k→16k 回灌 `WS :25304/ws/asr` | `final` 与原文完全一致（`今天天气怎么样`），首个 `partial` 0.20 s |
| 笔（TS500，2.4G Wi-Fi）`POST :8080/api/test/{asr,tts}` | 都 `ok`，往返 85 / 89 ms |

⚠ **公网暴露的安全问题**：两个服务都没有鉴权（见 §5 第 6 条），映射到公网后任何人都能调用并占用
GPU；TTS 还有全局锁，被外部流量打中会直接排队变慢。建议在映射侧限来源 IP、加反代 token，或改走 Tailscale。

---

## 2. ASR

### 2.1 健康检查

```http
GET http://100.64.0.70:8001/health
```

示例响应：

```json
{
  "ok": true,
  "asr_stream": "paraformer-bilingual-zh-en",
  "asr_final": "sensevoice",
  "tts": [],
  "voices": ["clone_test", "leijun", "news-female", "news-female-2"],
  "asr_sample_rate": 16000
}
```

- 流式 ASR：Paraformer，GPU
- 离线最终 ASR：SenseVoice，GPU
- 内部采样率固定 **16000 Hz，单声道**

---

### 2.2 离线转写（HTTP Multipart）

```http
POST http://100.64.0.70:8001/v1/audio/transcriptions
Content-Type: multipart/form-data
```

字段：

| 字段 | 类型 | 必填 | 默认值 | 说明 |
|---|---|---:|---|---|
| `file` | 文件 | 是 | - | 任意 ffmpeg 可解码音频：wav/mp3/m4a/flac 等 |
| `model` | string | 否 | `sensevoice` | 当前实现固定使用 SenseVoice，传值只做兼容 |
| `language` | string | 否 | `""` | 当前忽略 |
| `response_format` | string | 否 | `json` | 当前忽略，始终返回 JSON |

响应：

```json
{"text":"你好我是你的语音助手"}
```

curl：

```bash
curl -s http://100.64.0.70:8001/v1/audio/transcriptions \
  -F "file=@sample.wav" \
  -F "model=sensevoice"
```

Python：

```python
import requests

with open("sample.wav", "rb") as f:
    r = requests.post(
        "http://100.64.0.70:8001/v1/audio/transcriptions",
        files={"file": ("sample.wav", f, "audio/wav")},
        data={"model": "sensevoice"},
        timeout=120,
    )
r.raise_for_status()
print(r.json()["text"])
```

- 音频会自动转成 16k 单声道
- 适合“录完一整段再识别”
- 失败时按普通 FastAPI 错误处理：`422` 参数错误，其他非 2xx 视为服务错误

---

### 2.3 流式转写（WebSocket）

```text
ws://100.64.0.70:8001/ws/asr
```

#### 客户端发送

**二进制帧**：PCM 音频

- 格式：**signed 16-bit little-endian**
- 采样率：**16000 Hz**
- 声道：**单声道**
- 建议每帧 3200 samples（200 ms）左右
- 不需要发送 WAV 头，直接发 PCM

**文本帧**：控制命令

```json
{"type":"reset"}
```

```json
{"type":"finish"}
```

- `reset`：丢弃当前识别状态
- `finish`：结束当前输入，服务端返回最终文本

#### 服务端返回

```json
{"type":"partial","text":"你好我是"}
```

```json
{"type":"final","text":"你好，我是你的语音助手。"}
```

```json
{"type":"error","message":"..."}
```

说明：

- `partial` 是实时中间结果，可能重复/修正
- `final` 可能在**检测到静音端点**时提前出现
- 收到 `finish` 后也会返回一个 `final`
- `final` 之后服务端会重置当前 stream
- 如果一次连接只识别一句话，推荐：
  1. 持续发 PCM
  2. 发 `{"type":"finish"}`
  3. 收到最后一个 `final` 后关闭

Python 示例：

```python
import asyncio, json, wave
import websockets

async def transcribe_stream(path: str):
    with wave.open(path, "rb") as w:
        assert w.getframerate() == 16000, "必须是 16k wav"
        assert w.getnchannels() == 1, "必须是单声道"
        assert w.getsampwidth() == 2, "必须是 s16le"
        pcm = w.readframes(w.getnframes())

    async with websockets.connect("ws://100.64.0.70:8001/ws/asr") as ws:
        # 按 200ms 发送
        chunk = 3200 * 2
        for i in range(0, len(pcm), chunk):
            await ws.send(pcm[i:i + chunk])

        await ws.send(json.dumps({"type": "finish"}))

        final_text = ""
        while True:
            msg = await asyncio.wait_for(ws.recv(), timeout=60)
            if isinstance(msg, bytes):
                continue
            data = json.loads(msg)
            if data["type"] == "partial":
                print("partial:", data["text"])
            elif data["type"] == "final":
                final_text = data["text"]
                break
            elif data["type"] == "error":
                raise RuntimeError(data["message"])
        return final_text

print(asyncio.run(transcribe_stream("sample16k.wav")))
```

---

## 3. TTS

### 3.1 健康检查

```http
GET http://100.64.0.70:8003/health
```

示例：

```json
{
  "ok": true,
  "backend": "vllm",
  "load_s": 88.9,
  "voices": ["clone_test", "leijun", "news-female", "news-female-2"],
  "default_voice": "news-female",
  "sample_rate": 24000
}
```

- 输出：**WAV / PCM 16-bit / 单声道 / 24000 Hz**
- 当前声音：`news-female`（默认）、`news-female-2`、`leijun`、`clone_test`

---

### 3.2 一次生成完整 WAV（HTTP）

```http
POST http://100.64.0.70:8003/v1/audio/speech
Content-Type: application/json
```

请求字段：

| 字段 | 类型 | 必填 | 默认值 | 说明 |
|---|---|---:|---|---|
| `model` | string | 否 | `cosyvoice2` | 当前固定 CosyVoice2 |
| `input` | string | 是 | `""` | 要合成的文本 |
| `voice` | string | 否 | 服务默认 | 建议显式传 `news-female` |
| `response_format` | string | 否 | `wav` | 当前忽略，始终 WAV |
| `speed` | number | 否 | `1.0` | 语速 |

响应：

```http
HTTP/1.1 200 OK
Content-Type: audio/wav
```

响应体就是完整 WAV 文件，可直接写盘或播放。

curl：

```bash
curl -s http://100.64.0.70:8003/v1/audio/speech \
  -H "Content-Type: application/json" \
  -d '{"model":"cosyvoice2","input":"你好，我是你的语音助手。","voice":"news-female","speed":1.0}' \
  -o out.wav
```

Python：

```python
import requests

r = requests.post(
    "http://100.64.0.70:8003/v1/audio/speech",
    json={
        "model": "cosyvoice2",
        "input": "你好，我是你的语音助手。",
        "voice": "news-female",
        "speed": 1.0,
    },
    timeout=300,
)
r.raise_for_status()
open("out.wav", "wb").write(r.content)
```

- 长文本可能耗时数秒，客户端超时建议 **≥ 300 秒**
- 返回的是完整 WAV，不是流式
- 空 `input` 返回 `400`：`{"error":{"message":"empty input"}}`

---

### 3.3 流式 TTS（WebSocket）

```text
ws://100.64.0.70:8003/ws/tts
```

#### 客户端发送

一次请求一个 JSON：

```json
{
  "text": "你好，我是你的语音助手。",
  "voice": "news-female",
  "speed": 1.0
}
```

#### 服务端返回

1. JSON：

```json
{"type":"start","voice":"news-female","sample_rate":24000}
```

2. 可能先来：

```json
{"type":"first","ms":520}
```

3. 随后多个**二进制帧**：

- PCM signed 16-bit little-endian
- 单声道
- 24000 Hz
- **没有 WAV 头**，需要自己拼 PCM
4. 最后：

```json
{"type":"end"}
```

异常：

```json
{"type":"error","message":"..."}
```

Python：

```python
import asyncio, json, wave
import websockets

async def tts_stream(text: str, out_path: str):
    async with websockets.connect("ws://100.64.0.70:8003/ws/tts") as ws:
        await ws.send(json.dumps({
            "text": text,
            "voice": "news-female",
            "speed": 1.0,
        }))

        sample_rate = 24000
        with wave.open(out_path, "wb") as w:
            w.setnchannels(1)
            w.setsampwidth(2)
            w.setframerate(sample_rate)

            while True:
                msg = await asyncio.wait_for(ws.recv(), timeout=300)
                if isinstance(msg, bytes):
                    w.writeframes(msg)
                    continue
                data = json.loads(msg)
                if data["type"] == "start":
                    sample_rate = data["sample_rate"]
                    w.setframerate(sample_rate)
                elif data["type"] == "error":
                    raise RuntimeError(data["message"])
                elif data["type"] == "end":
                    break

asyncio.run(tts_stream("你好，我是你的语音助手。", "stream.wav"))
```

---

### 3.4 音色列表 / 新增音色

获取当前音色：

```http
GET http://100.64.0.70:8003/health
```

从 `voices` 字段读取。

`GET /voices` **不存在**（会返回 405），不要调用。

新增音色：

```http
POST http://100.64.0.70:8003/voices
Content-Type: multipart/form-data
```

字段：

| 字段 | 类型 | 说明 |
|---|---|---|
| `name` | string | 只能包含字母、数字、`_`、`-`，1–32 字符 |
| `text` | string | 参考音频对应的文本 |
| `file` | 文件 | 参考音频 wav |

响应：

```json
{"ok":true,"name":"myvoice","voices":["..."]}
```

---

## 4. 端口与调用选择

| 需求 | 接口 |
|---|---|
| 一段录音转文字 | `POST 8001 /v1/audio/transcriptions` |
| 实时麦克风转文字 | `WS 8001 /ws/asr` |
| 一次生成整段语音 | `POST 8003 /v1/audio/speech` |
| 边生成边播放 | `WS 8003 /ws/tts` |
| 查看 TTS 音色 | `GET 8003 /health` |
| 查看 ASR 状态 | `GET 8001 /health` |

---

## 5. 重要实现细节

1. **ASR 流式固定 16k / 单声道 / s16le**。  
   如果客户端是 48k 或浮点 PCM，先重采样并转成 int16。

2. **TTS 输出固定 24k / 单声道 / s16le**。  
   WebSocket 二进制帧是裸 PCM，必须自己加 WAV 头或直接送播放器。

3. **ASR 的 `model`、`language`、`response_format` 目前不改变行为**。  
   当前固定 SenseVoice 离线 + Paraformer 流式。

4. **TTS 的 `model`、`response_format` 目前不改变行为**。  
   当前固定 CosyVoice2，始终返回 WAV。

5. **TTS 有全局锁**：  
   8003 一次只处理一个合成请求，其他请求会排队。  
   并发高时不要开很多连接，建议客户端串行或小并发。

6. **ASR / TTS 都没有鉴权**。  
   只用于 Tailscale 内网；不要把 8001/8003 暴露到公网。
   现状（2026-11-03）：两者已按 §1.1 映射到公网 `203.0.113.11`，属于「明知故犯」，
   所以映射侧必须补来源 IP 限制或 token，否则任何人都能免费用这台 GPU。

7. **超时建议**：
   - ASR HTTP：120 秒
   - TTS HTTP：300 秒
   - TTS WS：首包/整体 300 秒
   - ASR WS：单句 60 秒

8. **文本编码统一 UTF-8**。

---

## 6. 最小端到端示例

```python
# pip install requests websockets
import requests

ASR = "http://100.64.0.70:8001"
TTS = "http://100.64.0.70:8003"

# ASR
with open("input.wav", "rb") as f:
    text = requests.post(
        f"{ASR}/v1/audio/transcriptions",
        files={"file": ("input.wav", f, "audio/wav")},
        timeout=120,
    ).json()["text"]

# TTS
wav = requests.post(
    f"{TTS}/v1/audio/speech",
    json={"model": "cosyvoice2", "input": text, "voice": "news-female", "speed": 1.0},
    timeout=300,
).content
open("reply.wav", "wb").write(wav)
```


