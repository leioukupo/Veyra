# Veyra — TS500 语音笔

[![apk release](https://github.com/leioukupo/Veyra/actions/workflows/release.yml/badge.svg)](https://github.com/leioukupo/Veyra/releases/latest)

把一支闲置的安卓扫描笔（TS500）改成**随身的语音 AI 终端**：拿起来长按就说话，AI 听懂、回答、念出来；
翻到第③页还能**用语音指挥任意一台机器上的 codex 干活**，并在笔上阅读/管理那台机器上 codex 的历史会话。

它解决的是「人不在键盘前，也想驱动 AI / vibecoding」：手边只有一支笔、一句话，就能问东西、下指令、
打断重听、切机器，不用找终端也不用打开 IDE。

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
- 顶部常驻四个状态灯 `ASR / TTS / AI / GW`（绿=已连上、红=连不上、灰=未配置/未连接，原因写在 Web 页监控里）
  + **实时电量** `xx%`（充电蓝、≥40% 绿、20–39% 黄、<20% 红）。
- **向下滑**弹出对话历史（含「清空」），只记与 AI 助手的对话（语音 / 网页 / 通话），保留最近 100 轮。
- 页面**左右滑动切换**①②③。

### ③ Codex 页：语音驱动 vibecoding
- 长按 203 在第③页**原地聆听**（不跳页），话进底部草稿框，**点「发送」才交给 codex** —— 说错了可以先看一眼再发。
- 一行四键：`停止`（中断当前回合）/ `新会话` / `播报`（念上一条回答）/ `发送`。
- 实时输出按类型着色：思考（灰）/ 回答（白）/ 工具调用（单行）。
- **直接读那台机器上 codex 已有的会话**（不是我们自己另存一份）：列表标题、`已归档` 标记与机器上的 Codex 面板一致；点开按窗口读，**打开落在最新一段**，往上滑加载更早的（标头写「已显示 1545-1604 / 共 1604 条」）。
- **长按一条会话 = 归档 / 删除**，走 codex 自己的 `thread/archive` / `thread/delete`，文件与它的索引行一起处理，不会留下打不开的空条目；归档项仍可读。
- 顶部机器 chips：**点一下就换一台 codex 机器**（同时切换它的会话历史）。

### 语音与 AI：全部可配置，不写死
- 两种传输：**`ws`**（自建语音服务：实时 partial 字幕、长连接不掐）与 **`http`**（OpenAI 兼容网关：`whisper-1` 整段转写、`tts-1` 逐句流式播 24k PCM）—— ASR / TTS / AI 现在可以都是**同一个网关 + 同一个令牌**。
- 拾音细节可调且默认已按这块硬件实测过：软件 AEC、AGC、预滚 150 ms、VAD 门限、本地电平一票否决（丢掉服务端自己切出来的「嗯」）、播报后 2.5 s 不开句。
- AI：模型 / Key / `chat` 或 `responses` 协议 / 是否流式 / **思考强度**（无思考…极高）/ 自定义人设。
- **MCP 工具**：可加多台服务器，Web 页里**逐个展开看工具名+描述**，**每个工具或整台服务器单独开关**；工具目录缓存 + 描述截断，实测把首字延迟从 8.8 s 压到 0.9 s。

### Web 端（`http://<笔 IP>:8080`，HTTP Basic）
配置（端点、模型、音色、门限、开关，一张表填完）、**端点测试**（ASR / TTS / AI / MCP / Hub 各一键，返回耗时）、**监控**（每 2 s：CPU 每核与总占用、GPU 频率、内存/可用、Swap、温度、电池、实时网络、AEC 状态、MCP 工具数、当前 codex 机器与断开原因、AI 正在干什么）、**笔上对话**（打字走完整管线 + 自动播报）、**Hub 机器**管理（切机器 / 批准 / 移出名单 / 删除记录）、**Codex 会话**（与笔上同一份）、**远程访问**（直接编辑笔上的 frpc 隧道配置）。
公网可达所以有访问密码：`ai_key` / `web_pass` 只对带正确凭据的请求回明文。

### 多台 codex 机器（Beszel 式：hub 在云，agent 反连）
一台云 hub，N 台机器上的 agent **只出站**连它（NAT / 家用网络无需开洞），笔也只连 hub。
一行安装（Linux / Windows，脚本会**复用机器上已装好的 codex**，不重复装）、新机器进「待批准」在笔上或状态页点批准、身份钉定（TOFU）、TLS + 令牌，agent 挂 systemd / 计划任务开机自启。协议、部署与排查见 [docs/gateway-hub-agent.md](docs/gateway-hub-agent.md)。

## 怎么用（一分钟版）

拿起笔 → 第②页 → **长按 203** → 「今天天气怎么样」→ 停顿后自己送 AI → 笔念回答（波形+文本滚动）
→ 不满意：**短按 203** 打断，**再长按 203** 接着说「要含穿衣指数」
→ 翻到第③页（往左滑或点底部 `③ Codex`）→ 长按 203 → 「给 README 加一节安装说明」→ 看草稿没问题点**发送**
→ 屏幕跟着 codex 的思考/工具/回答走 → 想停就点**停止** → 点**播报**听结果
→ 长按某条会话 → 归档/删除；点顶部另一台机器 → 换一台继续

| 动作 | 结果 |
|---|---|
| 长按 203 | 开始说（第②页送 AI；第③页进草稿框等「发送」）。聆听中再按一次 = 立刻送 |
| 短按 203 | 聆听/播报中 = 打断并接着说；否则交还系统 BACK |
| 长按 202 | 播报上一条回答（AI 正在自动播时长按 = 打断转聆听） |
| 短按 202 | 交还系统 HOME |
| 左右滑 | 切换 ①②③ 页 |
| 第②页向下滑 | 对话历史抽屉（含清空） |
| 长按某条 codex 会话 | 归档 / 删除（真落在那台机器上） |

可选**通话模式**（`call_mode`）：长按 203 进入/退出，之后完全免按键，每句停顿 600 ms 自动送出。
默认关：非流式网关下一问一答更自然。

## 通路

```
笔 com.veyra.pen
 ├── HTTPS ──► AI / ASR / TTS：同一个 OpenAI 兼容网关 {base}/v1（令牌 = ai_key，端点全在 Web 页填）
 ├── HTTPS ──► MCP 服务器（tools/list + tools/call，可按服务器或单个工具开关）
 └── WSS  ───► hub（云，hub.py）◄──反连── agent.py ×N（每台 codex 机器，只出站）
                        └─► 该机自己的 codex：常驻 app-server（回退 codex exec），继承它的 ~/.codex 登录与配置
```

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

浏览器打开 `http://<笔 IP>:8080` 填 ASR / TTS / AI / MCP / Codex Hub 五个端点即可用 ——
**端点全部由用户填，代码里不预置**。

## 目录

- `app/` — 笔端 App：三页 UI + `AsrLink` / `TtsEngine` / `AiClient` / `GatewayClient` / `McpClient` / `WebServer`
- `web/index.html` — 配置 / 测试 / 监控页（构建时打进 APK 的 `res/raw`）
- `gateway/` — Codex 通路：`hub.py` + `agent.py` + `codex_sessions.py`（读那台机器的会话索引与 journal）+ fake 服务 + `hatest.py` / `selftest.py` / `deploy/`（Docker、systemd、两份一行安装脚本）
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
- codex 车队默认 `sandbox=danger-full-access` + `approval=never`：笔上**没有批准/拒绝键**，真收到 approval 帧说明那台机器没开完全访问，笔自动拒绝并提示去改它的 `~/.codex/config.toml`
- 语音端点的可达性由用户负责（自建服务/网关的防火墙、映射、TLS 不在本项目范围，App 只报告测试结果）
