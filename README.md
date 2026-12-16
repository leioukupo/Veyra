# Veyra — TS500 语音笔

[![apk release](https://github.com/leioukupo/Veyra/actions/workflows/release.yml/badge.svg)](https://github.com/leioukupo/Veyra/releases/latest)

把一支闲置的安卓扫描笔（TS500）改成**随身的语音 AI 终端**：拿起来长按就说话，AI 听懂、回答、念出来，
需要资料就用 MCP 工具去查。

它解决的是「人不在键盘前，也想问 AI、让 AI 带工具查东西」：手边只有一支笔、一句话就够了，
不用找终端也不用打开 IDE。

- 硬件：TS500「Android OCR Pen」— Rockchip RK3326 / Android 8.1 userdebug / 480×800 竖屏 / 已 root
- App：`com.veyra.pen`，**它就是桌面**（launcher 已卸载，`set-home-activity` 指向本 App，开机自启）
- 两个实体键就能操作全部功能：**203 = 菜单键（说话）**、**202 = 主键（重播）**，长按 500 ms 判定；短按仍是系统的 HOME / BACK

## 功能

### ① 应用列表页
本机所有 App 的网格（用户 App 在前），点一下就启动 —— 没有桌面也能装/开东西。

### ② AI 对话页（默认页）
- **长按 203 开始说，之后可以松手一直讲**：讲到停顿自动转文字送 AI；说完再按一次 203（长短按都行）马上送。
- 屏幕有**状态与动画**：待机 / 聆听（波形；`ws` 语音模式下还有实时字幕）/ 思考 / 说话（波形 + 流式文本）/ 错误（写明原因）。
- **回答默认自动播报**（`auto_tts`），文本先剔除 markdown/表格/代码，只念该念的话；播报中**短按 203 = 打断**（连 AI 生成一起掐），**长按 202 = 重播上一条**。
- 顶部常驻三个状态灯 `ASR / TTS / AI`（绿=已连上、红=连不上、灰=未配置/未连接，原因写在 Web 页监控里）
  + **实时电量** `xx%`（充电蓝、≥40% 绿、20–39% 黄、<20% 红）。
- **向下滑**弹出对话历史（含「清空」），只记与 AI 助手的对话（语音 / 网页 / 通话），保留最近 100 轮。
- 页面**左右滑动切换**①②。

### 语音与 AI：全部可配置，不写死
- 两种传输：**`ws`**（自建语音服务：实时 partial 字幕、长连接不掐）与 **`http`**（OpenAI 兼容网关：`whisper-1` 整段转写、`tts-1` 逐句流式播 24k PCM）—— ASR / TTS / AI 现在可以都是**同一个网关 + 同一个令牌**。
- 拾音细节可调且默认已按这块硬件实测过：软件 AEC、AGC、预滚 150 ms、VAD 门限、本地电平一票否决（丢掉服务端自己切出来的「嗯」）、播报后 2.5 s 不开句。
- AI：模型 / Key / `chat` 或 `responses` 协议 / 是否流式 / **思考强度**（无思考…极高）/ 自定义人设。
- **MCP 工具**：可加多台服务器，Web 页里**逐个展开看工具名+描述**，**每个工具或整台服务器单独开关**；工具目录缓存 + 描述截断，实测把首字延迟从 8.8 s 压到 0.9 s。
- **记忆预读**（`mem_prefetch`，默认开）：开机就把 Nocturne 的 boot 记忆读好塞进系统提示，那一轮不再发 `read_memory` —— 身份 / 「我之前说过什么」从 21 s 降到 6.7 s。
- **播报垫话**（`ai_fillers`，默认开）：工具跑起来时先按工具组说一句（「看下天气。」「搜一下。」…），10-20 s 的回合不再是一整段死寂。
- **数字口语化**（`Speech.say`）：送 TTS 的文本先改写 —— `3.5`→三点5、`-3~1℃`→零下3度到1度、`12/17`→12月17日、`16/9`→16比9、`85%`→百分之85、`5mm`→5毫米、`℃`→度；屏幕和记录里的原文不变。以前 `3.5` 会被切句器从小数点切断，听着就是"小数读不对"。

### Web 端（`http://<笔 IP>:8080`，HTTP Basic）
**分 8 个标签页**：对话 · AI · 语音 · 拾音/AEC · MCP · 网络·访问 · 记录 · 状态（2026-12-16 重排：
原来是一条 3000+ px 的长页，找个 VAD 门限要滚半天）。顶部一条**常驻状态栏**：ASR / TTS / AI / MCP / AEC
五个灯 + 电量·温度·CPU·可用内存 + **AI 正在干什么** + 「保存配置」（改了任何一栏没保存会亮黄点提示，`Ctrl+S` 也能存）。
标签选择记在 `localStorage` 和 URL `#hash` 里，刷新/重开回到原来那一页。
配置（端点、模型、音色、门限、开关）、**端点测试**（ASR / TTS / AI / MCP 各一键，返回耗时）、**监控**（每 2 s：CPU 每核与总占用、GPU 频率、内存/可用、Swap、温度、电池、实时网络、AEC 状态、通话电平、MCP 工具数）、**笔上对话**（打字走完整管线 + 自动播报）、**远程访问**（直接编辑笔上的 frpc 隧道配置）都在里面；
长段说明（实测结论、原理）默认折成「说明 · 实测结论」，点开才占地方。
公网可达所以有访问密码：`ai_key` / `web_pass` 只对带正确凭据的请求回明文。

### 已下线：hub WSS / Codex 页（2026-12-16 拆掉）
笔端**不再连云 hub**：`GatewayClient`（WSS 长连）、第③页 Codex UI、`/api/codex*` 与 `/api/hub/*`、
`gateway_base/gateway_token/gateway_agent` 三个配置项、GW 状态灯全部移除。原因是这条通路依赖
`hub.20010327.xyz` 的 DNS 记录，长期连不上（第③页常亮红灯），而真正在用的是「AI + MCP 工具」那条。
`gateway/`（hub.py / agent.py / 部署脚本 / hatest.py）**先留在仓库里**，要复活这条通路时按
[docs/gateway-hub-agent.md](docs/gateway-hub-agent.md) 重新接；不需要就整目录删掉即可。

## 怎么用（一分钟版）

拿起笔 → 第②页 → **长按 203** → 「今天天气怎么样」→ 停顿后自己送 AI → 笔念回答（波形+文本滚动）
→ 不满意：**短按 203** 打断，**再长按 203** 接着说「要含穿衣指数」
→ 答完想重听：**长按 202** 播报上一条

| 动作 | 结果 |
|---|---|
| 长按 203 | 开始说（送 AI）。聆听中再按一次 = 立刻送 |
| 短按 203 | 聆听/播报中 = 打断并接着说；否则交还系统 BACK |
| 长按 202 | 播报上一条回答（AI 正在自动播时长按 = 打断转聆听） |
| 短按 202 | 交还系统 HOME |
| 左右滑 | 切换 ①② 页 |
| 第②页向下滑 | 对话历史抽屉（含清空） |

可选**通话模式**（`call_mode`）：长按 203 进入/退出，之后完全免按键，每句停顿 600 ms 自动送出。
默认关：非流式网关下一问一答更自然。

## 通路

```
笔 com.veyra.pen
 ├── HTTPS ──► AI / ASR / TTS：同一个 OpenAI 兼容网关 {base}/v1（令牌 = ai_key，端点全在 Web 页填）
 └── HTTPS ──► MCP 服务器（tools/list + tools/call，可按服务器或单个工具开关）
```
（旧的第 4 条 `WSS → hub → agent.py ×N → codex` 已移除，见上文「已下线」。）

## 快速上手

> 仓库里的 `203.0.113.x`、`*.example.com` 都是**占位**（推 GitHub 前统一打码）；真地址与令牌只在
> 未跟踪的 `tmp/ENDPOINTS.md`、笔的 `shared_prefs`、hub 机器的 `hub.config` 里。签名口令 `key/pass`（未跟踪）。

```bash
./build.sh                                   # 手动工具链出 app/veyra.apk（aapt2→javac→d8→签名→api-check）
adb connect 203.0.113.10:12993 && adb -s 203.0.113.10:12993 install -r app/veyra.apk
git tag v1.0.0 && git push origin v1.0.0     # 正式版走 GitHub Actions：构建+签名 → Release 挂 apk（见 docs/usage.md）
./tools/install-device.sh                    # 幂等：keylayout / keyd 守护 / appops / 桌面接管 / frpc
gateway/deploy/install-hub.sh --port 8765    # 云 hub（打印 AGENT_TOKEN / PEN_TOKEN；现场用 docker-compose）

# 每台 codex 机器：**在要让 codex 改的仓库目录里**跑一行安装（agent 文件从 hub 取并校验 sha256）
cd /root/myrepo && curl -fsSL https://hub.example.com/install-agent.sh | bash -s -- --token <AGENT_TOKEN>
#   Windows：iwr https://hub.example.com/install-agent.ps1 -OutFile ia.ps1; .\ia.ps1 -Token <AGENT_TOKEN>
#   装完进「待批准」：笔的 Web 页「Hub 机器」卡（或 hub 状态页）点批准
#   agent 不自更新：升级 = 在原目录重跑这一行

gateway/start.sh                             # 本机联调：hub + agent + 假 ASR/TTS/AI（gateway/restart.sh）
cd gateway && ./hatest.py                    # 75 项验收（假 codex，不出网）；--smoke 打生产 hub；selftest.py 跑真回合
```

浏览器打开 `http://<笔 IP>:8080` 填 ASR / TTS / AI / MCP 四个端点即可用 ——
**端点全部由用户填，代码里不预置**。

## 目录

- `app/` — 笔端 App：两页 UI + `AsrLink` / `TtsEngine` / `AiClient` / `McpClient` / `WebServer`
- `web/index.html` — 配置 / 测试 / 监控页（构建时打进 APK 的 `res/raw`）
- `gateway/` — **已停用**（笔不再连）：`hub.py` + `agent.py` + `codex_sessions.py` + fake 服务 + `hatest.py` / `deploy/`。留着只是为了将来可能复活这条通路
- `tools/` — 设备侧 root 配置：`keyd` 按键守护、`install-device.sh`、frpc 隧道、`js-check.py` / `api-check.py` / `web-smoke.mjs`
- `docs/` — 文档见下

## 文档

- [docs/plan.md](docs/plan.md) — 实现方案 v3 + 逐任务验收记录（T1…T32，每条带实测证据）
- [docs/gateway-hub-agent.md](docs/gateway-hub-agent.md) — Codex 通路：架构 / 协议 / 部署 / 运维 / 排查表
- [docs/device-TS500.md](docs/device-TS500.md) — 设备详尽文档：硬件、系统、分区、按键与音频链路、调试速查
- [docs/usage.md](docs/usage.md) — 细粒度行为说明与踩坑记录（原 README：配置对照表、播报/markdown、VAD 门限、MCP 排错）
- [tools/README.md](tools/README.md) — 设备侧一键安装 / keyd / 远程访问的做法

## 约定与边界

- 端点与令牌一律不预置；密钥、公网 IP、域名不进仓库（提交前扫 staged diff）
- 不再包含 codex 车队：笔上没有 agent 批准/拒绝这回事（2026-12-16 起 hub WSS 已移除）
- 语音端点的可达性由用户负责（自建服务/网关的防火墙、映射、TLS 不在本项目范围，App 只报告测试结果）
