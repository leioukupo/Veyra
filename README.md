# Veyra — TS500 语音笔

长按说话 → 转文字 → AI（带 MCP 工具）/ Codex → 语音播报；配一个 Web 配置与监控页。
Codex 那一路是 **一台云 hub + 多台机器上的 agent 反连**（Beszel 式拓扑），笔只连云 hub，
codex 机器不需要任何入站端口。

- 设备：TS500「Android OCR Pen」— Rockchip RK3326 / Android 8.1 userdebug / 480×800 竖屏 / 已 root
- App：`com.veyra.pen`（minSdk 21，无第三方 UI 库，只带 okhttp），HTTP 服务在 `:8080`
- 两个物理键：**203 = 菜单键（说话）**、**202 = 主键（重播）**，长按 500 ms 判定，短按交还系统 HOME/BACK

## 现在的状态（2026-12-03 实测）

- 三页 UI，**左右滑动切换**：① 应用列表 ② AI 对话 ③ Codex；第②页下滑开对话历史抽屉，
  顶部是 `ASR / TTS / AI / GW` 四个状态灯 + 实时电量 `xx%`（灯色即状态，超出配置的端点会标黄/红）。
- 语音与 AI **都走同一个 OpenAI 兼容网关**（现场没有 GPU 再自建 ASR/TTS）：
  `whisper-1` 整段转写、`tts-1` 逐句流式播（24k PCM）、AI `stream=false`（网关不吐 SSE）。
  默认是**一问一答**：长按 203 开始说，**松手可以一直讲**，停顿自动送 AI。
- 第③页列出**那台机器上 codex 已有的会话**（读 codex 自己的索引，标题/「已归档」与机器上的 Codex 面板一致），
  点开按窗口读长会话（打开落在最新一段，往上滑加载更早的）；**长按 = 归档 / 删除**，
  两条都走 codex 自己的 `thread/archive` / `thread/delete`，文件与索引行一起处理 —— 不再留下
  「新聊天」那种点开报错的空条目（见 [docs/gateway-hub-agent.md](docs/gateway-hub-agent.md) §6）。
- 车队当前两台在线：`pve-codex`（Linux）与 `LEIOUKUPO-WIN`（Windows，开机自启、隐藏启动器）。
- 验收：`gateway/hatest.py` **75 项**（假 codex，不碰真模型、不出网）、`./hatest.py --smoke` 10 项
  打生产 hub、`./selftest.py "…"` 对真 hub+agent+codex 跑一个真回合。

## 通路

```
笔 com.veyra.pen
 ├── HTTPS ──► AI / ASR / TTS：同一个 OpenAI 兼容网关 {base}/v1（令牌 = ai_key，端点全在 Web 页填）
 ├── HTTPS ──► MCP 服务器（tools/list + tools/call，可按服务器/单个工具开关）
 └── WSS  ───► hub（云，hub.py，Docker）◄──反连── agent.py ×N（每台 codex 机器，只出站）
                        └─► 该机自己的 codex：常驻 app-server（回退 codex exec），继承它的 ~/.codex 登录与配置
```

## 快速上手

> 仓库里的 `203.0.113.x`、`*.example.com` 都是**占位**（推 GitHub 前统一打码）。
> 真地址/令牌只在未跟踪的 `tmp/ENDPOINTS.md`、笔的 `shared_prefs` 和 hub 机器的 `hub.config` 里；
> 签名口令 `key/pass`（未跟踪），`build.sh` 也可读 `VEYRA_KS_PASS`。

```bash
./build.sh                                   # aapt2 → javac → d8 → zipalign → apksigner → js-check → api-check
adb connect 203.0.113.10:12993               # 笔（公网 adb，隧道会掉，先 connect）
adb -s 203.0.113.10:12993 install -r app/veyra.apk
./tools/install-device.sh                    # 幂等设备侧：keylayout / keyd 守护 / appops / home App / frpc

gateway/deploy/install-hub.sh --port 8765    # 云 hub（systemd 版；现场用的是 gateway/deploy/docker-compose.yml）
                                             # 打印 AGENT_TOKEN / PEN_TOKEN

# 每台 codex 机器：**在要让 codex 改的仓库目录里**跑一行安装（agent 文件从 hub 取，逐个 sha256 校验）
cd /root/myrepo && curl -fsSL https://hub.example.com/install-agent.sh | bash -s -- --token <AGENT_TOKEN>
#   已装好的 codex 会被 --probe 探到并复用，不重复装 codex；agent 装到 codex 同目录；没有 --workdir
#   Windows：iwr https://hub.example.com/install-agent.ps1 -OutFile ia.ps1; .\ia.ps1 -Token <AGENT_TOKEN>
#   AGENT_TOKEN：在 hub 机器上 `grep agent_token gateway/hub.config`
#   新机器先进「待批准」：笔的 Web 页「Hub 机器」卡或 hub 状态页点「批准」即接入
#   agent 不会自更新：升级 = 在原目录重跑这一行

gateway/start.sh                             # 本机同时跑 hub + agent（本地联调，循环守护）
gateway/restart.sh                           # 联调时连 fake_asr / fake_tts / fake_ai 一起拉起
```

## Web 页（`http://<笔 IP>:8080`）

HTTP Basic（用户 `veyra` + 访问密码）。8080 会被 frpc 映射到公网，所以 `ai_key` / `web_pass`
只在带正确用户名密码的请求里回明文，未鉴权一律 `********`。

| 卡片 | 要点 |
|---|---|
| 语音 / AI | 端点、模型、音色、`流式`、思考强度、VAD 门限；两栏留空 = 功能关掉并在笔屏明确提示 |
| 端点测试 | ASR / TTS / AI / MCP / Hub 各一个测试按钮，返回 `ok` + 往返耗时 |
| 监控 | 2 s 刷新：四个状态灯与原因、CPU/内存/磁盘/温度/网络、队列与播报字节、`cx_sessions` 等 |
| 笔上对话 | `POST /api/chat`：打字走完整管线（历史 + MCP + 笔屏同步 + 自动播报），没麦克风时用 |
| MCP | 逐个服务器展开**工具名 + 描述**，每个工具/整台服务器可单独开关 |
| Hub 机器 | 单选要驱动的机器；待批准的就地点「批准」；也能移出名单/删除记录（失败一定 toast） |
| Codex 会话 | 与笔第③页同一份历史：点标题展开、分页加载、每行「归档 / 删除」 |
| 远程访问 | 直接编辑笔上的 frpc 配置（PassNAT 隧道），改完即生效 |

## 目录

- `app/` — 笔端 App：三页 UI + `AsrLink`/`TtsEngine`/`AiClient`/`GatewayClient`/`McpClient` + `WebServer :8080`
- `web/index.html` — 配置 / 测试 / 监控页（构建时打进 APK 的 `res/raw`，与 `app/res/raw/index.html` 同源）
- `gateway/` — Codex 通路：`hub.py`（云 hub）+ `agent.py`（机器侧反连）+ `codex_sessions.py`（读那台机器的会话索引/journal）
  + `veyra_net.py` / `fake_asr|tts|ai|codex.py` / `hatest.py`（75 项）/ `selftest.py` / `deploy/`（Docker、systemd、两份一行安装脚本）
- `tools/` — 笔端 root 侧：`keyd` 按键守护、`install-device.sh`、frpc 安装与控制、`js-check.py` / `api-check.py` / `web-smoke.mjs`
- `docs/` — 见下
- `build.sh` — 手动工具链出 `app/veyra.apk`（不依赖 Gradle/Android Studio）

## 文档

- [docs/plan.md](docs/plan.md) — 实现方案 v3 + 逐任务验收记录（T1…T32，每条都带实测证据）
- [docs/gateway-hub-agent.md](docs/gateway-hub-agent.md) — Codex 通路：架构 / 协议 / 部署 / 运维 / 排查表
- [docs/device-TS500.md](docs/device-TS500.md) — 设备详尽文档：硬件、系统、分区、按键与音频链路、调试速查
- [docs/usage.md](docs/usage.md) — 原 README：细粒度的行为说明、配置对照表、踩坑与调门限记录
- [tools/README.md](tools/README.md) — 设备侧一键安装 / keyd / 远程访问的做法

## 约定

- **端点与令牌一律不预置**：ASR / TTS / AI / MCP / hub 全部由用户在 Web 页填写，代码里不放真地址
- 车队默认 `sandbox=danger-full-access` + `approval=never`：笔上**没有批准/拒绝键**，
  真收到 approval 帧说明那台机器的 codex 没开完全访问，笔自动拒绝并提示去改它的 `~/.codex/config.toml`
- 密钥、令牌、公网 IP/域名不进仓库（提交前扫一遍 staged diff）
