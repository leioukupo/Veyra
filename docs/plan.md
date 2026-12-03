# Veyra TS500 语音笔 — 完整实现方案（v3 定稿，含实现期修正与验收结果）

> 设备：TS500 OCR Pen（RK3326 / Android 8.1 userdebug / root），详见 `device-TS500.md`
> 需求来源：`要求.md`（2026-10-26 与用户确认后的 v2 版）

## 0. 已确认决策

| 项 | 决定 |
|---|---|
| 旧 launcher | `com.ts500.launcher` 卸载，新 App 设为默认 home |
| 页面 | 3 页：① 应用列表（全部 App）② 主页面=语音 AI 交互 ③ Codex 语音指令 |
| 按键 | 202（HOME 键）长按=TTS 播放/暂停；203（BACK 键）长按=说话；短按保留原 HOME/BACK（App 内判 ~500ms） |
| TTS 默认 | AI 回答默认自动播放；202 长按=重播上一条/播放控制（按住播、松开停） |
| ASR/TTS 端点 | **不预置任何 IP**，全部 Web 填写（ASR、TTS、AI、gateway 四个端点默认空）；2026-11-03 起笔端实际填的是 2080ti 的**公网映射**（见 §5 末），改地址即时重连 |
| AI 后端 | OpenAI 兼容 chat/completions；流式与否由 `ai_stream` 开关（现场：New API/DeepSeek 无流式 → 关），Web 配置 |
| 页面3 | Codex 走 **云 hub**（`hub.py`），codex 机器上的 `agent.py` 反连 hub；笔只连 hub 一个地址（见 §3 与 docs/gateway-hub-agent.md） |
| 流式/长连 | ASR WS 常驻（自动重连、句间 reset）；TTS 长文切句串行；要求低延迟（指标见 §8） |

## 1. 架构

```
 ┌── TS500 笔（当前网络，无公网入口）──────────────┐   ┌── 云 hub（唯一可被笔入站访问）──┐
 │ com.veyra.pen (App, 默认 launcher)             │   │ hub.py :8765（可 wss + pen_token）│
 │  ├ 页面1 应用列表   ├ 页面2 AI对话  ├ 页面3 Codex │   │ agent 注册表 hub_state.json     │
 │  ├ AsrLink  TtsEngine  AiClient  GatewayClient │   │ 路由/busy/事件 + 状态页 GET /   │
 │  ├ McpClient(AI 工具)  WebServer :8080         │   └──▲──────────▲──────────▲────────┘
 │  └ ConfigStore(SharedPreferences, 端点默认空)   │      │ /ws/agent 反连（只出站）      │
 └────────────┬──────────────────────┬───────────┘   ┌────┴─────┐ ┌────┴─────┐ ┌───┴────┐
              │ ASR WS/HTTP          │ TTS WS/HTTP   │agent.py  │ │agent.py  │ │agent.py│
              ▼   (OpenAI 兼容网关)   ▼               │家里机器   │ │公司机    │ │笔记本  │
         用户 ASR / TTS / AI 端点（都在 Web 页填写）    │codex+repoA│ │codex+repoB│ └────────┘
                                                     └──────────┘ └──────────┘
```

## 2. App（com.veyra.pen）

### 2.1 技术选型
- minSdk 21 / targetSdk 27（对齐设备），Java 8，原生 UI（1GB 内存，不用 WebView）
- 依赖（纯 JAR，无 AAR）：okhttp 3.12.13 + okio 1.15.0（WS/SSE）；NanoHTTPD 2.3.1（Web 服务）；JSON 用 Android 内置 org.json
- 手动构建链（宿主机 `/opt/android-sdk`：platforms;android-27 + build-tools;28.0.3）：
  `aapt2 compile → aapt2 link → javac → d8 → zipalign → apksigner`，`build.sh` 一键
- manifest：`usesCleartextTraffic=true`（内网明文 HTTP/WS）

### 2.2 权限与开机
- `RECORD_AUDIO`（运行时申请 + 安装时 appops 预授权）、`INTERNET`、`ACCESS_NETWORK_STATE`、
  `WAKE_LOCK`、`FOREGROUND_SERVICE`、`RECEIVE_BOOT_COMPLETED`
- 前台服务（小通知"Veyra 运行中"）+ BOOT_COMPLETED 自动拉起（ASR WS / WebServer）
- appops 预置 `ignore_battery_optimizations`（保证"长时间不断"）

### 2.3 按键处理（实现期修正，见 `tools/README.md`）
- 实测：`adc-keys` 的 keybit 只有 **114/115/202/203**，且框架对该设备**不应用任何 keylayout 映射**
  （注入任一原始码，窗口都收到 `KEYCODE_UNKNOWN`）；HOME 由厂商 KeyHold 注入、且被
  PhoneWindowManager 拦截，永不下发窗口。所以 kl 只保留 `WAKE`（熄屏唤醒），keycode 语义不靠它。
- 按键语义全部由 root 侧守护 `com.veyra.keys.KeyDaemon`（init 服务 `veyra_keyd`）翻译成可投递的键：
  主键 202 **长按 ≥500ms → 注入 `KEYCODE_MENU`**、**短按 → 注入 `KEYCODE_HOME`**（2026-11-02 补上：
  这台设备根本没人做 HOME——KeyHold v8 只读触摸屏 event1 做侧滑 BACK，框架也不映射 adc-keys，
  短按 202 实测原本是死键）；menu 键 203 → 整段镜像成 `KEYCODE_BACK`（长按阈值由 App 判定）
- App 侧 dispatchKey：DOWN 起 500ms 计时——
  - <500ms 松开 → 交还默认语义（203 短按=BACK，在其他 App 里正常返回；本 App 内切到 AI 页；
    202 短按=HOME，由 keyd 注入，PhoneWindowManager 拦截后不会进窗口，因此不会与长按语义打架）
  - ≥500ms → 消费：203=进入聆听（**2026-11-05 起松手不发 finish**，等 `asr_vad_ms` 静音收尾）；
    202=TTS（按一下=重播上次回答，**松手继续播**；正在播报再按一次=打断；正在聆听时按一次=立即收尾）

### 2.4 页面
- **页面1 应用列表**：网格（2 列）列全部已装 App（图标+名称，用户 App 在前），点按启动
- **页面2 主页面（默认页）**：
  - 顶部：ASR/TTS/AI 三状态灯 + 网络
  - 中部状态区 5 态：待机 / 聆听（波形+ASR 实时字幕）/ 思考（spinner）/ 说话（波形+流式文本）/ 错误（含原因）
  - 底部：[历史] [清空]
- **页面3 Codex**：
  - 顶部：state + codex 模式（app-server/exec）
  - 中部：滚动输出（thought 灰 / message 白 / tool 单行摘要）
  - 底部功能键：[批准] [停止] [新会话] [重播回答]
  - 流程：203 长按说话 → final 文本 → gateway run → 流式 chunk 上屏 → final 自动 TTS
- 页间切换：底部三 tab（触摸）

### 2.5 核心模块
- **AsrService**：AudioRecord（16k/mono/s16le，3200 样本=200ms/帧）→ 常驻 WS
  `{base}/ws/asr`；`reset`/`finish` 协议；断线指数退避重连（1s→30s 封顶），状态灯联动
- **TtsEngine**：切句（。！？；.!? \n，≤60 字/段）→ 串行发 `{base}/ws/tts`
  （voice/speed 取自配置）→ `start` 取 sample_rate → AudioTrack 流式播放（24k mono 16bit）→ `end` 播下一段
- **AiClient**：`POST {ai_base}/chat/completions`（stream:true，Bearer key，model 可配）；
  手解 SSE；历史保留最近 20 轮（持久化）
- **GatewayClient**：WS `{gateway_base}`，协议见 §3.3
- **ConfigStore**：SharedPreferences；字段（默认全空）：`asr_base` `tts_base` `ai_base`
  `ai_model` `ai_key` `gateway_base` `tts_voice` `tts_speed` `auto_tts`(默认开) `web_port`(8080)
- **WebServer**（NanoHTTPD，`web_port`）：
  - `GET /` → 单文件 HTML（配置+监控+测试）
  - `GET/POST /api/config`；`GET /api/metrics`（CPU 每核 /proc/stat 差分、Mali devfreq 频率、
    内存、/data//system//oem//cache 占用、3 温区、电池、网络、ASR 首 partial/TTS 首帧/AI 首 token
    延迟样本、各服务状态）
  - `POST /api/test/{asr,tts,ai,gateway}`（ASR=WS 握手；TTS=GET {tts}/health 取 voices；
    AI=发最小 chat 请求；gateway=WS hello）→ 返回 ok/latency/详情
  - `POST /api/audio_test`（录 3s 存 /sdcard/veyra_test.wav + 播放 1kHz 试音）
  - 内网无鉴权（用户可配 web_port）

## 3. Codex 通路：hub + agent（2026-12-02 按 Beszel 架构重构）

> 完整设计 / 协议表 / 部署与排查：**[docs/gateway-hub-agent.md](gateway-hub-agent.md)**。
> 这里只留结论与验收口径。

### 3.1 形态
- **hub（云服务器，`hub.py`）**：笔只连它（`:8765`，可 wss）；agent 注册表 `hub_state.json`；
  路由 / busy / 事件环；HTTP `GET /`（状态页，2 s 自刷新）、`/health`、`/api/agents`、`/api/events`
- **agent（每台有 codex 的机器，`agent.py`）**：**反连** hub（`/ws/agent`），只出站，家里机器不需要
  公网 IP / 端口映射 / frp；持有 codex 进程；上报 name/host/workdir/codex 版本/busy/load1/disk
- `codex_core.py`（app-server 优先、`exec --json` 回退）与 `veyra_net.py`（id-keyed RPC、令牌握手、
  退避）由 agent 与旧 `gw.py` 共用；`gw.py` 保留作单进程回退
- 部署件：`gateway/deploy/{install-hub.sh,install-agent.sh,veyra-hub.service,veyra-agent.service,
  Dockerfile,docker-compose.yml,nginx-hub.conf}`；**已落地**：云server `203.0.113.20` 上的容器
  `veyra-hub`（`:8765`，UFW 已放行，`allow_new_agents=0`），详见 docs/gateway-hub-agent.md §4.1

### 3.2 鉴权（仿 beszel 的 token + fingerprint）
- `agent_token`：hub 首启自动生成；**上线只传 HMAC(nonce)**，令牌本身不传 → 假 hub 会被 agent 拒，
  错 token 的 agent 会被 hub 拒
- `agent.id`（首启生成）＝ agent 身份；hub 首见自动**钉定**（`allow_new_agents=1`，TOFU），锁死改 0
- `pen_token`：笔侧令牌（`gateway_token`），公网 hub 必配；HTTP 状态页/list API 也用它（`?token=` 或 Basic）
- TLS：`tls_cert/tls_key` 直连 TLS，或 nginx 终结 wss；agent 用 `tls_ca` 钉证书

### 3.3 WS 协议（笔 ↔ hub）
```
pen → hub : hello{token?,agent?} | select{agent} | run{text} | approve{id} | deny{id} | stop | reset
hub → pen : hello_ok{codex,mode,agent,agents[]} | agents{agents[]}
            | state{s,agent} | chunk{kind:thought|message|tool,text,agent}
            | approval{id,prompt,agent} | final{text,agent} | error{message,agent}
```
- 审批 id 由 hub 加命名空间 `<agent8>#<raw>`；agent 忙时第二次 run 直接 `error{busy}`
- hub ↔ agent：`challenge/auth/status/event/ack/pong`，命令带 id 必有 ack（15–20 s 超时），
  `heartbeat_s=10` ping、`agent_stale_s=45` 判死

## 4. 设备侧改动清单（`./tools/install-device.sh` 一键、幂等）
1. 安装 `com.veyra.pen`；`appops … RECORD_AUDIO allow` + `dumpsys deviceidle whitelist +com.veyra.pen`
   （8.1 上 ignore-battery-optimizations 的等价入口就是 deviceidle 白名单）
2. `pm uninstall com.ts500.launcher`（用户级 App）
3. `cmd package set-home-activity com.veyra.pen/.MainActivity`
4. keylayout 加 WAKE（§2.3）：`adc-keys.kl` / `adc_keys.kl` / `Generic.kl`（`Vendor_0001_Product_0001.kl`
   也写了同样几行——该设备的 EVIOCGID 是 `0001:0001`，EventHub 优先按 vendor/product 找 kl）
5. keyd 守护：jar/脚本 → `/data/local/tmp/veyra/`，init 服务 → `/system/etc/init/veyra.rc`
   （`/system` 是 ext4 直写，重启后保留）；**不要**用 Magisk service.d 起守护（进程组会被 init 连带杀掉）
6. `/data/adb/service.d/veyra.sh`：每次开机 `tinymix 1 1`（rk817 `Capture MIC Path` 空闲态复位成
   Main Mic）；注意 `tinymix 1` 输出里 `>` 前缀才是当前值。**这条不是录音的前提**：
   Audio HAL 会在采集流启动时自己置 `Main Mic`、停止时回 `MIC OFF`（实测录音 3 s 内稳定 `Main Mic`，
   录到 rms 701 的真实信号；直接 `tinycap` 绕过 HAL 时 `MIC OFF` 才是全零静音）
7. KeyHold 守护（侧滑 BACK / 触摸注入）与 p6、`ts500/` 一律不动

## 5. 构建与部署流
```
宿主机:  ./build.sh                     # 出 app/veyra.apk（含 dex 层 API 级别检查）
         adb -s 192.168.31.8:5555 install -r app/veyra.apk
         ./tools/install-device.sh      # 幂等设备侧：kl / veyra.rc / service.d / appops / home / keyd
hub(云): gateway/deploy/install-hub.sh --port 8765      # systemd + 打印 AGENT_TOKEN/PEN_TOKEN
agent:   gateway/deploy/install-agent.sh --hub <云hub>:8765 --token <AGENT_TOKEN> --workdir <repo>
本机联调: gateway/start.sh [hub|agent|all]              # hub-loop/agent-loop 守护（日志 hub.log / agent-agent.log）
         gateway/restart.sh                            # 开发用：hub+agent+fake_* 一起重启（pidfile 停止）
验收:    gateway/hatest.py（30 项，假 codex） / gateway/selftest.py "<一句话>"（真 codex 一个回合）
笔:      Web(http://192.168.31.8:8080) 填 ASR/TTS/AI + Codex Hub(<云hub>:8765 + Hub 令牌 + 选 agent) → 逐条测试
```
- 笔的实际 IP 是 **192.168.31.8**（本文早期写的 .3 已过时）
- **当前笔端生效端点（2026-11-03）**：`asr_base=203.0.113.11:25304`、`tts_base=203.0.113.11:15462`
  （= 2080ti 的 voice-server / cosy-vllm 经公网映射，协议与 `tts和asr.md` §1.1 一致）、
  `ai_base=https://api.example.com/v1` + `ai_model=qwen3.8-flash-next`；
  **`gateway_base` 现为空**（笔在 172.29.x 网络，家宽 192.168.31.88 无公网入口、笔侧也没有 IPv6，
  实测连不通）—— 云 hub 就位后填 `<云hub>:8765` + `gateway_token`，codex 机器改为反连它
- 早期（笔 → 2080ti 直连不通时）用 `gateway/fake_asr.py`(18001) / `fake_tts.py`(18003) /
  `fake_ai.py`(18005) 模拟同一套 WS/HTTP 协议；fake 服务仍在跑，Web 页改 `asr_base/tts_base`
  就能来回切，**改完立即重连**（见 T12）

## 6. 验收标准（2026-11-02 实测标注）
1. 重启后新 App 是 home，无"选择默认"对话框；`com.ts500.launcher` 已不在
2. 页面1 列出全部可启动 App（含系统 App，用户 App 在前），点按可启动 —— ✅ 已验证拉起「设置」
3. 短按 202/203 = HOME / BACK —— ✅ 用 `sendevent` 注入真实原始码实测（2026-11-02，含重启后）：
   在「设置」里短按 202 → 焦点回到 `com.veyra.pen`（keyd 日志 `main tap 399ms -> HOME`）；
   短按 203 → 焦点回到桌面（`BACK up after 440ms`）；本 App 内短按 203 切到 AI 页、
   页 3 不被重置。⚠ 注意：本机原本没有任何组件把 202 翻译成 HOME（KeyHold v8 只读 event1），
   所以该语义由 keyd 补上；改完 jar 需 `setprop ctl.restart veyra_keyd` 才会重载
4. 长按 203（≥500ms）进入聆听：波形动、实时字幕在首句后 <500ms 出现（服务可达时）；
   松手出 final —— ✅ 用 `sendevent` 注入真实原始码 203（等价物理按键）实测：App 500ms 判定长按、
   字幕随 partial 更新、松手 final；`lat_asr_ms`≈1.1s（fake_asr 自己在第 15 帧才发最后一个 partial）。
   2026-11-05 改为静音收尾后重测：1.2 s 长按 + 0.5 s 后松手 → 麦克风仍开着，5.9 s 后才 final（松手后的语音照样识别）
5. AI 端点配置后：回答流式上屏；自动 TTS 在首句生成后 <1.5s 出声（服务热时）—— ✅
   `lat_tts_ms`≈35ms（fake_tts）；`lat_ai_ms` 5–7s 是因为该模型先吐 reasoning（换非推理模型即降到 <1s）。
   换公网真实端点后（2026-11-03）：`lat_tts_ms` 223–442 ms、服务端自报 TTS WS 首帧 464 ms —— 仍在 <1.5s 内
6. 长按 202：重播上一条 / 播放-暂停 —— ✅ 实测（播放中长按=打断并转聆听；空闲时长按=重播，松开即停）。
   2026-11-05 改语义后重测：按一下（0.8 s 长按）开始重播，**松手后连续 8 s `/api/metrics` 的 `st_tts` 仍是 `up`（=speaking）**；
   播报中再按一次 → 立刻回 `idle`
7. 页面3：语音指令 → codex 运行 → 输出流式上屏 → 批准/停止/新会话可用 → final 自动 TTS —— ✅
   实测含完整审批闭环：`run` → `item/commandExecution/requestApproval` → 笔上弹「批准/拒绝」→
   点批准 → `{"type":"approve","id":"0"}` → 继续跑 → final 自动播报（`停止`/`新会话` 亦实测）
8. Web 配置修改后保存、重启笔仍保留；测试按钮对 4 端点返回 ok/latency；监控面板 2s 刷新 —— ✅
   重启后 `ai_base/ai_model/asr_base/tts_base/gateway_base` 均在；`/api/test/{asr,tts,ai,gateway}` 全 ok
9. 杀掉 ASR 服务 → 状态灯变红 → 服务恢复后自动转绿（无需人工干预）—— ✅（退避上限 30s，
   `/api/metrics` 的 `st_asr/st_tts/st_ai/st_gw` 与页面顶部灯同源）
10. 延迟：ASR 首 partial <500ms（真实服务；fake 是 1s 才发第一个 partial）；TTS 首帧 <1.5s ✅；
    Web 展示实测值 ✅。公网端点实测（2026-11-03）：把 TTS 合成语音 24k→16k 回灌 `WS /ws/asr`，
    首个 `partial` **0.20 s**、`final` 与原文完全一致；笔上 `/api/test/{asr,tts}` 往返 85 / 89 ms

## 7. 任务分解（顺序）
| # | 任务 | 状态 |
|---|---|---|
| T1 | 宿主机 SDK（cmdline-tools→platforms;android-27+build-tools;28.0.3） | ✅ |
| T2 | App 骨架 + build.sh 构建链打通（可安装可启动的空壳） | ✅ |
| T3 | ConfigStore + WebServer + Web 页（配置/测试/监控） | ✅ 笔端 `:8080` config/metrics/test 全通，4 个测试按钮 ok |
| T4 | ASR 音频管线（AudioRecord+常驻 WS+重连）+ 聆听 UI | ✅ 203 长按→partial 上屏→松手 final；杀服务→灯红→恢复自动转绿 |
| T5 | TTS 引擎（切句+AudioTrack+202 键） | ✅ 增量播报（首句即出声，fake 端点 `lat_tts_ms`≈35ms；公网真实端点 223–442 ms，见 T12）；202 长按重播/打断 |
| T6 | AiClient（SSE）+ 主页面 5 态状态机 | ✅ 真端点（`ai_base` 需填到 `/v1`）流式上屏 + 逐句 TTS + 历史持久化 |
| T7 | 页面1 应用列表 + tab 导航 | ✅ 2 列网格（含系统 App，用户 App 在前），点按已验证可拉起 |
| T8 | gateway（WS + codex 集成 + health） | ✅ `codex app-server` 模式；`selftest.py` 通 run/approve/deny/stop/reset |
| T9 | 页面3 Codex | ✅ 语音→run→thought/message/tool 流式→审批→final 自动 TTS（笔端点「批准」实测） |
| T10 | 设备侧改动（keylayout/set-home/卸载/appops） | ✅ 见 §4；另加 keyd 守护（`/system/etc/init/veyra.rc`）。2026-11-02 两处修正：MIC 空闲态其实是 HAL 自己切的（录音期间必为 Main Mic，见 §4 第 6 条）；keyd 补上短按主键 → `KEYCODE_HOME` |
| T11 | 端到端验收（§6 全项） | ✅ 全项实测，2026-11-02 又跑了一次「重启后」复验：home 无对话框、keyd/端点自动恢复、语音链路（203 长按→partial→final→AI 流式→逐句 TTS）与短按 202/203 语义均通过（`sendevent` 注入真实原始码，物理手指仍欢迎用户顺手确认一次） |
| T12 | 端点切公网映射 + WS 热切换修复 + 真实端点实测（2026-11-03） | ✅ 见 §5 末「当前笔端生效端点」。修了一个真 bug：`AsrLink`/`GatewayClient.refresh()` 原来只在 `!wsOpen` 时才 `connect()`，所以 Web 页改了地址后常驻 WS 仍连旧端点 —— 改为记 `connectedBase`，地址一变即 `close()` + 退避复位 + 重连（日志 `endpoint changed A -> B`）。公网侧实测：`/health` 两端 ok（RTT≈50 ms）、TTS WS 服务端自报首帧 **464 ms**、把合成语音回灌 ASR WS 得到与原文一致的 `final`；笔上 `/api/test/{asr,tts,ai,gateway}` 四个 ok、`st_*=up`、`lat_tts_ms`≈223 ms
| T13 | 无 GPU 现场适配（2026-12-02）：自建 ASR/TTS 下线 → 全链路转 New API 网关 | ✅ 实机打通（笔在新网络，公网 adb `203.0.113.10:12993`）。现场网关 `https://api.example.com/v1`：token 无 deepseek-chat 权限，实际模型 `qwen3.8-flash-next`（**非流式**，`ai_stream` 开关默认关）；意外之喜：网关带 **whisper-1 / tts-1** OpenAI 音频端点 → 语音链没有死，`asr_mode/tts_mode="http"` 走 `POST /audio/transcriptions`（整段转写，无实时字幕）+ `POST /audio/speech response_format=pcm`（24k 裸 PCM 流式入 AudioTrack，PREFETCH=2 顺序播放器），共用 ai_key。实测：`/api/test/{asr,tts,ai}`=3336/1445/2549 ms 全 ok；`/api/chat`（网页「笔上对话」，新接口，走历史+MCP+笔屏）10s 完整回答且自动 TTS 实播（`lat_tts_ms` 3057）。Web 页重构：AI 优先 + 语音卡带协议/模型选择 + 「网页访问」卡；长按 203/202 未配置时明确提示。**物理按键实录闭环 ✅**：203 长按进通话 → whisper 真实转写（「你好，喂喂喂。」2261ms /「说两句话。」1139ms，turn 电平 930-1283）→ AI（qwen3.8-flash-next + mcphub 80 工具）→ tts-1 三段流式播报 10s。两个坑：通话模式下松键曾错误 endUtterance 掐掉麦克风（releasePtt 现在 call mode 下忽略）；现场「没回应」真因＝人不在笔旁（mic 电平 0-191 vs 正常 900+），通话要在 30cm 内说。**2026-12-02 模式改版：默认一问一答**（`call_mode` 默认 off）——长按 203 开录，说完静音 `asr_vad_ms`(900ms) 自动收尾，或再长按 202 立刻收尾；AI 整段回答由 tts-1 逐句读出；打断＝播报中长按 202 停下 / 长按 203 直接下一问（`beginListen`/`ttsHold` 现在连同还在生成的 AI 请求一起取消 `dropGeneration`）；纯静音不再送给 whisper（`voicedAny` 才发请求）。通话模式保留但降为高级选项（WS 自建下才好用）。**播报无缝化**：HTTP TTS 首包只含首句（出声 2.2s，原 4-6s），后续句子派发时打包 ≤100 字（`HTTP_PACK_CHARS`）+ `HTTP_PREFETCH=4` 并行合成、顺序播放垫缓冲；实测 20s 音频总开销 ~0.25s（原 2s+），句间停顿基本消失。**MCP 工具级开关（同日）**：`/api/mcp_tools` 返回每个服务的完整目录（name/description/disabled，描述截 500 字），Web 页每服务可展开工具表逐项勾选（写回 `mcp_servers[i].disabled`）；`McpClient.catalog()` 按名单过滤——实测 mcphub 86→禁用 2 后 `AiClient mcp tools=84`。「单独测」仍报原始目录数（连通性语义）。**状态灯语义修正（同日）**：`st_*` 从“正在用”改为“配置了且最近一次没坏”——TTS/AI/MCP 在 HTTP 模式下常亮绿，合成/请求失败转红并恢复，未配置才灰；AEC 语义：关闭(off)=灰、armed 待触发=黄、已锁定=绿。**AI 活动常驻（同日）**：`Metrics.aiActivity` 覆盖整轮请求——`思考中`→`准备 MCP 工具`→`MCP: <工具名>`→`生成中 · 第 N 轮`→`推理中`/`输出中`，正常结束与所有出错分支统一清空；Web 侧「AI 活动」格子常驻（无活动显示「空闲」，不再时有时无），长值用 `wide`+mono 小字，`.cell{min-width:0}`+`overflow-wrap:anywhere` 修掉 grid 轨道被长工具名撑破的溢出。实测链路：`思考中 → MCP: mcphub__memory-search_memory → 生成中 · 第 2 轮 → 空闲`。**PTT 收尾语义（同日）**：按住 203 期间完全不做静音收尾（只剩 30s 硬上限），松手后才按 `asr_vad_ms` 收尾；已开口 >1.5s 后停顿窗口自适应放宽到 `max(1.5x,1400)≤2500ms`——现场反馈「话还没说完就发给 AI」正是 900ms 的思考停顿被判句末；现场配置 `asr_vad_ms` 900→1100、`asr_agc` 恢复 auto（AGC 关闭时轻声低于 VAD 门限也会被当静音）。短按 203 改成「先打断、再开麦」（此前正在播报时短按只打断不开麦，用户接着说话完全没反应）。**按键可靠性**：adc-keys 每次按压上报两路事件（242/243→HOME/BACK，202/203→KEYCODE_UNKNOWN），日志里出现过整次按压只有 UNKNOWN 的情况＝按键看起来是死的；`MainActivity.handleKey` 现在按 scanCode 202/203 兜底解析成 replay/talk，并丢弃同一按压的重复流，UNKNOWN 的 50ms 自动重复不再刷日志。模拟按压实测：`LONGPRESS → capture open → ptt held=true →（按住 2s 不收尾）→ up wasLong → talk key released → 静音 8s → nothing voiced, skipping the request`。**笔端 UI 修正（同日）**：状态灯从 `TextView "●"`（12sp 字形被固定 `dp(22)` 行高上下裁掉 → 圆显示不全）改为 oval `GradientDrawable` View（10dp）+ 行高 `WRAP_CONTENT`；灯原本只在 onCreate（CoreService 还没发布状态）取一次数，导致首页四个灯常亮灰而 Web 上是绿的，现改为直读 `Metrics` 状态字段 + `onResume` 起 2s 轻量轮询（不走 `collect()` 采样），`onPause` 停；待机提示文案随 `call_mode` 动态生成（旧文案还在讲「长按进入通话模式」）。screencap 复核：ASR/TTS/AI 绿、GW 灰（未配置），与 `/api/metrics` 的 `st_*` 一致。**历史改为下滑抽屉（同日）**：AI 页底部的「历史 / 清空」两个按钮删除，`aiCenter` 占满整列；在 AI 页任意位置下滑拉出历史抽屉（`host` 内的覆盖层，高度 = 页面高 - 150dp，行程 ~527px 够长），跟手拖动、松手按拖动方向吸附（距离不够也认方向，抽屉太高用位置阈值会拖不动）；抽屉顶部有把手条 + 「对话历史」标题 + 「清空」「收起」按钮，正文是可滚动的历史（`refreshHistory()` 每次打开重建）；点页面空白处、切页都会收起抽屉，DOWN 时把停放位置归一到 `travel()` 消除开头空行程。实测：下滑开 → 上滑/点空白收起 → 切到页1 抽屉不残留（screencap 复核）。**抽屉触发距离加长（同日）**：起步跟手阈值提到 `dp(24)` 且要求纵向位移明显大于横向（横扫不会误拉抽屉）；展开需要 `max(dp(90), travel*0.34)`（实测 ≈179px ≈ 屏高 1/4），不足则回弹；收起保持便宜 `max(dp(28), travel*0.12)`（≈63px）。实测 120px 下拉不展开、340px 展开、70px 上推收起。另给 `AiClient` 补了 `loadHistory`（条数）与 `clearHistory`（带调用栈）日志：现场出现过一次历史被写成 `[]`，按手势序列复现不出来，留日志抓现行——后来确认那两次是我自己的测试点到了「清空」按钮，**清空已改成二段确认**（一下变红「确定」，5 秒内再点才真清；标签前后都是两个汉字，按钮不会因重新测量而挪位），并给 `AiClient.loadHistory/clearHistory` 留下的日志正是抓出它的东西。**左右滑动切页（同日）**：`MainActivity.dispatchTouchEvent` 层拦截（应用页 GridView、Codex 页 ScrollView 会吃掉手势，必须在 Activity 层抢，抢之前先给子 view 发 ACTION_CANCEL）；横向 `dx>dp(24)` 且明显大于 dy 才进入滑动，三页跟手平移、越界橡皮筋（×0.3），松手按 `行程×0.28` 或快速 flick（>dp(30) 且 |v|>0.4px/ms）提交，170ms 动画后 `switchPage`；与历史抽屉的纵向手势互不干扰（纵向先过阈值就交给子 view）。实测：2→3、3→2→1、在第1页继续右拉回弹、最后一页继续左拉回弹；待机文案补了「左右滑动切换页面 · 向下滑看对话历史」。**长按后免按键讲述（同日，用户明确要求）**：长按 203 进入聆听之后完全不用管按键——按住期间不收尾，松手后继续听，讲到停顿才收尾送 AI；静音窗口按已说话时长分档放宽 `<1.2s→vadMs(1100) / <3s→≥1800 / <6s→≥2400 / 更长→≥2800ms`（`AsrLink.pauseWindowMs`），"房间一直没出声"的放弃窗口从 **松手那一刻** 起算 15s（`releasePtt` 里重置 `capStartMs`，长按想着要说也免费），单条最长 60s；想立刻送就再按一下 203（`CoreService.endListenNow` → 直接 `endUtterance`）。实测：`capture open → ptt held=true →（按住 2s 不收尾）→ talk key released → 静音 15.0s → endpoint total=15021ms → nothing voiced, skipping the request`；聆听中再短按 203 → 280ms 内就收尾（`up short code=84 → asrCapturing=false`）。顺带证明按键兜底可靠：注入只发 raw 203 时 `pending=84`（scanCode 解析成 talk），随后到来的 BACK 流被判为 duplicate stream。**播报卡顿定位（同日，用户：问天气时 AI 回答播报卡顿）**：现场日志显示一次 157 字回答被切成 3 个 HTTP 合成请求，网关每请求首字节 3.3-4.6s，而 `AudioTrack` 缓冲只有 `max(minBuf*2, 32768)`=0.68s；第三个分片更晚 18s 才被派发（预取窗口只在整条流排空后才补派）→ `AudioTrack: releaseBuffer() track disabled due to previous underrun, restarting` = 听到的卡顿/爆音；另外 `checkDrained` 只看两次 250ms 采样是否变化，把还有 0.2-1.6s 尾巴的轨道判成 STALLED 直接 release（句尾被吃）。修法：轨道缓冲 32KB→192KB（~4s 余量）；`HTTP_PREFETCH` 4→6；首个包从"只一句"放宽到 `FIRST_PACK_CHARS=48`（首声仍 2.2-3.2s，但这一段音频足够盖住下一段的合成时间）；每个分片放完立刻 `pump()` 补派下一包；drain 判定改为按剩余音频给时间（`pending/OUT_RATE + 1.2s` 的停顿预算）。复测（`/api/speak` 同一条链路）：修前 `underrun` + `played 545576 < fed 551040`；修后 120 字只发 2 个请求、`track on (196608 B, ~4 s cushion)`、中途 2.9s 的体流等待被缓冲吸收、**无 underrun**、`fed 408960 == played 408960`（尾巴完整）。剩下的下限是服务本身：网关 TTS 每请求 3-4s，天气那次 AI 侧 12s（hefeng 工具 4.5s + 两轮模型）。**历史抽屉改为全屏覆盖（同日）**：抽屉从 `pageHost` 挪到 `rootView` 且在 tab bar 之后 addView，去掉 `bottomMargin(dp(150))` → 完全盖住「① 应用 / ② AI 对话 / ③ Codex」底栏，行程变成整屏（travel≈818px，展开阈值随之变成 ~278px）；因为底部不再是可点的空白，抽屉**底部也加了一条把手 grip**（上推/点它都能收起，顶部 grip 与标题行依旧可拖）；抽屉打开时 `dispatchTouchEvent` 不再进入左右切页分支（`!drawerOpen`），免得页面在抽屉底下偷偷换。实测：冷启动抽屉隐藏、下滑整屏覆盖（底栏消失）、底部 grip 上推收起（底栏回来）、开着时左右滑不换页、收起后左右滑正常切页。顶部那根把手小横条按用户要求去掉（标题行「对话历史 / 清空 / 收起」自己就能拖），只保留底部一条 grip；实测底部上推、点「收起」两种收起方式都有效（像素级核对底栏在收起后重新可见）。**聆听中长按 203 = 结束（同日）**：新增 `UiHub.Cmd.listenToggle()`（`CoreService` 里按 `asr.isCapturing()` 真实状态判断：正在采集 → `endUtterance()` 立即收尾送出；否则开麦 + `setPttHeld(true)`），长按分支改走它；`endedTake` 标记让这次按压的 UP 不再走 `releasePtt`（否则会把手势当成"刚开麦的松手"）。实测：`capture open → ptt held=true → up wasLong → mic stays open until silence →（2s 后再次长按）→ CoreService: talk key held while listening: ending the take → 150ms 后收尾 → up after ending the take: nothing to release`。短按 203 结束仍然保留（长短按都行）。注意：现场配置被网页保存回 `asr_vad_ms=900 / asr_agc=off`，已按建议恢复 1100 / auto |
| T14 | Codex 通路按 **Beszel 架构**重构：一个 hub + N 个 agent（2026-12-02） | ✅ `gateway/hatest.py` **30/30**（假 codex 全链路：两 agent 反连注册 / hub 钉 id / `select` 换机器 / busy 拒绝 / stop / 审批 id 命名空间 `<agent8>#<raw>` / agent 被杀→标离线→自动重连→路由恢复 / 错 token agent 被 hub 拒 / 假 hub 被 agent 拒 / pen_token 对页面+API+笔的约束 / wss 钉证书能连不钉会拒 / wss 完整回合）；真 codex 实测 `selftest.py "只用两个字回答：收到"` → `thought×21 + message + final`，hub health 显示 `codex_vscode/0.173.0-alpha.4.1 / app-server`。**动机**：笔在 172.29.x、家宽 192.168.31.88 无公网入口且笔侧无 IPv6（实测 IPv6 dial 13 ms 即失败），旧 gateway 从笔侧根本连不上；现在 hub 放云，codex 机器**只出站**反连。**拆法**：`hub.py`（笔 WS + agent WS + 注册表 `hub_state.json` + 路由 + 状态页 `/`、`/health`、`/api/agents`、`/api/events`）/ `agent.py`（反连 + 持有 codex + `agent.id` 身份 + 状态上报 load1/disk）/ 共用 `codex_core.py`、`veyra_net.py`（id-keyed RPC、HMAC nonce 双向挑战、退避、endpoint 解析）；`gw.py` 留作单进程回退。**鉴权**：`agent_token` 自动生成且**不上线**（只传 HMAC）、agent 首见 TOFU 钉定（`allow_new_agents=0` 锁名单）、`pen_token` 保护状态页与 API（`?token=`/Basic）、TLS `tls_cert/tls_key` 或 nginx wss，agent 侧 `tls_ca` 钉证书。**部署件**：`deploy/install-hub.sh`（打印 AGENT_TOKEN/PEN_TOKEN + systemd `veyra-hub.service`）、`install-agent.sh`（`--hub/--token/--name/--workdir/--tls-ca`）、`Dockerfile`+`docker-compose.yml`（单镜像两角色）、`nginx-hub.conf`；已在 /tmp 用两个 prefix 实跑 installer → 起 hub+agent → selftest 走通。**codex_bin 自愈**：`codex` 不在 PATH 时按 VS Code 扩展目录取最新（修掉「扩展升级 gateway 就废」：老配置 26.1021 已不存在，现解析到 26.1123 的 `codex`，且不会误选 `codex-code-mode-host`）。**笔端**：`GatewayClient` hello 带 `gateway_token/gateway_agent`、解析 `hello_ok.agents`/`agents` 推送、`selectAgent` 持久化（`gateway_agent`）、fleet 写入 `Metrics`（`gw_agent/gw_agents/gw_online` → 监控新增「Codex agent」格子）；Codex 页顶部加 **agent chip 条**（点一下换机器，在线/忙/离线着色，未配置时提示「hub 未填写」——已装机截图核对）；Web 页 Codex 卡改成 Hub 三行（地址 / Hub 令牌(secret) / Codex 机器 select + 测试列 fleet）并加「Codex 指令」→ 新 `POST /api/codex`（与语音同一条 `UiHub.cmdGwRun` 入口，实测两条守卫：`Hub 地址未填写` / `text 为空`）。装机实测：`/api/config` 新字段生效、`/api/test/gateway` 回 `hub ok · N 台 agent 在线：…`（旧单进程 gateway 会标「旧版」）。**途中修掉两个真 bug**：hub→agent 的命令 id 与审批 id 撞字段（审批误发到 RPC id 2）→ 审批改走 `approval_id`；`agent.emit` 不是协程导致 `ensure_future` 报「an awaitable is required」，整条 codex 事件流被吞。| T15 | **hub 部署到云server（Docker）+ 笔连云 hub 端到端**（2026-12-02） | ✅ 云server `203.0.113.20`：`/root/veyra-gateway/gateway/` + `deploy/docker-compose.yml` → 容器 `veyra-hub`（`restart: unless-stopped`、healthcheck、状态在卷 `deploy_hub-state`），`ufw allow 8765/tcp`（该机默认 deny incoming），`agent_token/pen_token` 写在 `hub.config`(600)，`allow_new_agents=0` 钉死机器名单。代码搬运走 **base64 分块 + md5 校验**（本机↔云端 `hub.py` md5 一致：`5eda13a7…`），改动用同一补丁脚本在两侧各跑一遍，避免两份实现漂移。家里这台机器的 agent 改名 `home-2080ti-codex` **反连云 hub**（只出站，本机不需要任何公网入口），hub 注册表里带上 `load1/disk_free_gb/platform`（像 beszel 的机器列表）。**验收**：对云端 hub 跑 `hatest.py --hub-url …` **28/28**（远端模式下额外修了：hub 已有生产 agent 所以断言改成按名字匹配 / API 需要 pen_token / 假 hub 与自签 TLS 两类本地实验保持本地）；笔上 `/api/test/gateway` **ok 223 ms**、`st_gw=up gw_agent=home-2080ti-codex online=1/1`；网页「Codex 指令」→ 真 codex 回答 ``com.veyra.pen`` → 笔屏流式 + TTS 朗读；再跑「用 curl 访问 example.com」触发 **沙箱外授权**：笔收到 `approval{id:"a353d5dc#0", prompt:"/bin/bash -lc curl …"}` → `adb shell input tap 78 661`（笔上点「批准」）→ agent 日志 `responding approval 0 accept` → final「HTTP 状态码是 200」→ TTS 两段播完 `fed 233280 == played 233280`（9 s 无 underrun）。**已知待补**：TLS 见 T16（已落地）；单句短播报偶发 `stream done … played 0 <-- STALLED` 是 TTS 计量在读 head position 时轨道已释放的**日志误报**（长回答 fed==played 正常）。
| T16 | **hub 上 TLS：`https://hub.example.com` + fake-ip 排障**（2026-12-02） | ✅ 用户加了 A 记录后接上现成的 TLS 入口：443 由 `sni-router`（nginx stream `ssl_preread`，host 网络）按 SNI 分流，给 hub 单加一条 `hub.example.com → 127.0.0.1:8445`，1Panel openresty 里新建站点 `conf.d/hub.example.com.conf`：`listen 127.0.0.1:8445 ssl;`（**不带 http2**）+ `proxy_pass 127.0.0.1:8765` + `Upgrade/Connection` + `proxy_read_timeout 3600s`，证书直接复用 1Panel 在续期的泛域名 `*.example.com`（`www/sites/mcp.example.com/ssl/`）。**为什么要独立监听口**：nginx 不能在 HTTP/2 连接上升级 WebSocket，共享的 8443 带 `http2`（ALPN 会选 h2）。收紧：`docker-compose.yml` 端口改 `127.0.0.1:8765:8765`（公网只剩 443/TLS，实测外网连 8765 已不通），`ufw delete` 8765 两条规则。**坑（记进 memory）**：`/opt/stream-sni/nginx.conf` 是单文件 bind mount —— 编辑器换 inode 后容器仍读旧文件且容器内只读，必须 `docker compose restart sni`（会瞬断该机全部 443 服务，OneSSH 网关本身也在上面）；openresty 侧 `openresty -t && openresty -s reload` 全站有 16 KB http2 deprecation 噪声。**笔侧真 bug 级排障**：切域名后 `st_gw=down`、`/api/test/gateway` 只花 35-46 ms 报 `SSLHandshakeException: Connection closed by peer` —— 亚 RTT 说明包根本没出热点：手机热点（红米 K80）的 fake-ip 代理把**新域名**解析成 `198.18.14.136`，TLS 在中间设备终结后被关。设备侧 tcpdump + 重放 ClientHello 定位（注意 okhttp3 的 `HttpUrl.parse()` 不认 `wss:`，别被假 alert 50 误导）。**修法（新功能）**：`dns_override`（`host=IP`，`;` 分行）+ `VeyraDns implements okhttp3.Dns` 挂到全部 9 个 OkHttpClient：只绕开解析，**SNI 与证书校验照旧**；Web 页加「DNS 覆盖」输入，`/api/test/gateway` 现在回 `dns`/`hint`（解析到 198.18.x.x 直接提示），`GatewayClient.onFailure/onClosed` 不再吞异常 → `Metrics.gw_reason` 进 `/api/metrics` 与监控格「Hub 断开原因」。实测：钉 IP 后 458 ms（走代理 5419 ms 且偶发失败）；`st_gw=up`、真 codex 流式 + final + TTS、审批闭环（`approval{a353d5dc#0}` → 点「批准」→ 「HTTP 200」）全部走 TLS 通过。**测试**：`hatest.py` 本地 **31/31**；新增 `--smoke`（生产 hub `allow_new_agents=0`，不能塞测试 agent）对云端 **9/9**：TLS 健康、`verify_public_cert` 用系统 CA 校验（Let's Encrypt YE2 / TLSv1.3）、公网端口拒绝明文 ws、`/api/agents` 要令牌(403)、fleet 在线、hello 路由、真 codex 回合。云端 `hub.py`/`veyra_net.py` md5 与仓库一致。|
| T17 | **agent 一行安装 + Windows 版 + codex 探测复用**（2026-12-02） | ✅ hub 新增安装包端点：`GET /agent/manifest.json`（逐文件 sha256/bytes，`agent.config` 标 generated）、`GET /agent/<file>`（严格 allowlist，`/agent/hub.config` 与 `..%2F` 实测 404）、`GET /agent/agent.config`（按 `Host`+`X-Forwarded-Proto` 生成 `hub=`，`token=` 永远空 → 密钥不出 hub）、`GET /install-agent.sh|.ps1`。**先探测再安装**：`agent.py --probe` 是 agent 自己那条发现规则（PATH `codex`/`codex.real` → VS Code / vscode-server 扩展里最新的 `openai.chatgpt-*/bin/*/codex` → `~/.local/bin`、`/usr/local/bin` → npm 全局 → Windows 常见目录），两个安装脚本都先跑它，探到就写 `codex_bin=<绝对路径>` 并打印 `codex already installed -- reusing it`，**只有显式 `--install-codex`/`-InstallCodex` 且确实没找到才 npm 安装**。`deploy/install-agent.sh` 支持 `curl … | bash -s -- --token … --workdir …`（无本地 checkout 时从 hub 拉包并校验），修了 `--prefix` 早算 DIR 的老 bug；新增 `deploy/install-agent.ps1`（PS 5.1 兼容：TLS1.2/1.3、python/winget、`Get-FileHash` 校验、`Resolve-Codex`、无 BOM 写配置、计划任务 `VeyraAgent` **AtLogOn**（codex 登录态在用户 `~/.codex`，SYSTEM 服务看不到）、`-Uninstall`；Windows 只认 `codex.exe`，`.cmd/.bat` shim 一律跳过）。顺带修一个安全隐患：`gateway/.dockerignore`（排除 `hub.config`/`*.id`/`*.log`）—— 之前 `COPY .` 会把令牌打进镜像层。**本机 agent 正式化**：`/opt/veyra/gateway` + systemd `veyra-agent.service`（enabled/active，掉线自动重连），复用 dev 的 `agent.id` → 仍钉定为 `pve-codex`（原历史误名 `home-2080ti-codex` 已改）。**实测**：`hatest.py` 本地 **38/38**（新增 7 项 bundle 检查）、对生产 hub `--smoke` **10/10**（含「部署后的 hub 在 TLS 下发 bundle」+ 真 codex 公网回合）；从本机走公网一行安装两次演练：sh 装到 `/tmp/pub3` 与 pwsh 7.4.6 装到 `/tmp/pubwin`，都成功拉包+校验+探到现成 codex（`codex-cli 0.173.0-alpha.4.1`）+不重复安装；笔 `/api/test/gateway` ok 494 ms `dns=203.0.113.20 (覆盖)` `st_gw=up gw_agent=pve-codex`。**未验**：Windows 脚本只在 Linux pwsh 上做过语法/全流程 dry-run，没有任何真 Windows 实跑。|
| T18 | **多设备切换 + 机器批准 + 全量对话记录**（2026-12-02） | ✅ 之前 `allow_new_agents=0` 会把新机器的 id 直接拒掉，等于**加不了第二台机器**、也就无从切换。hub 现在把带对 token 但未批准的机器记进 `pending` 并回 `auth_pending`，agent 每 12 s 重试；新增 `GET /api/pin|unpin|pending_reject|forget`（可按 id 前缀或机器名批准，名字有歧义就拒绝；`unpin` 断开但保留离线记录，`forget` 删记录且在线时拒绝），状态页与笔都能操作。**笔侧**：网页新增「Hub 机器」卡（`GET /api/hub/agents`：在线/忙/离线、workdir、codex 版本、load/盘 + 单选切机器 `POST /api/hub/select`（同时写 `gateway_agent`）+ 待批准就地批准/忽略 + 离线重新批准/删除记录），笔屏第 3 页 chips 同样可点（黄色「待批准 xxx」= 批准）。**对话记录**：语音/网页/每台 Codex 的往返统一进 `veyra_ai.xml` 的 `log`（100 轮，模型上下文仍是 `history` 20 轮），标签 `codex@机器名`；新增 `GET /api/history` + 网页「对话记录」卡，笔屏下滑抽屉读同一份，旧安装首次升级会把 `history` 种进 `log`。**两个真 bug**：① hub 的 `agents`/`state` 不带当前路由、笔端 select 不更新 `agentName` → 切了机器但记录/高亮还是旧机器（现在 `agent` 字段随连接走，`selectAgent()` 立即改）；② 笔的 WS 没有协议级 ping，hub 换容器后挂在半开连接上（绿灯、机器列表不动）→ okhttp `pingInterval(15s)` + 静默 45 s 看门狗（`gw_reason` 可见）。**安装令牌**：`install-agent.sh` 不给 `--token` 会走 `/dev/tty` 交互式问（`curl | bash` 也能问）、支持 `--token-file`，文档写明出处是 hub 机器 `grep agent_token gateway/hub.config`。**实测**：`hatest.py` **52/52**（新增 10 项批准流程）、生产 `--smoke` **10/10**；真机走一遍完整流程 —— `demo-box` 一行安装 → agent 日志 `not approved yet` → 笔 `/api/hub/agents` 看到 pending → 笔 `/api/hub/pin` 批准 → ~12 s 后 fleet 两台 → `/api/hub/select` 来回切（`gw_agent` 跟着变）→ 两轮 Codex 记录标签分别 `codex@demo-box` / `codex@pve-codex`（真 codex 与 fake_codex 各答一次）→ `/api/hub/unpin`+`forget` 清理干净（云端只剩 `pve-codex`）；hub `docker compose restart` 后笔 6 s 内仍 `st_gw=up`、`/api/test/gateway` ok 650 ms；截图确认抽屉显示「12-03 01:39 你: …」带时间戳的历史。|
| T19 | **Codex 历史改成“机器上 codex 已有的会话”，并且只在 Codex 页显示**（2026-12-02，用户纠正） | ❌→✅ T18 把 Codex 回合塞进 AI 对话抽屉是错的：那个抽屉只属于我与 AI 助手的对话。现在：① `AiClient` 不再写 codex 行，`loadLog` 会把旧的 `codex@` 行清掉（实测设备从 14 条回到 8 条、tags 只剩空）；②新增 `gateway/codex_sessions.py`：直接读该机器上 codex 自己的 rollout 日志 `~/.codex/sessions/YYYY/MM/DD/rollout-*.jsonl`（可用 `codex_home` / `$CODEX_HOME` 改位置，`archived_sessions` 也看）—— `list_sessions` 回 id/key/标题（首条用户消息）/cwd/source/cli/轮数/工具次数/字节/时间，`session_detail` 回消息与工具调用顺序（取消 resume 导致的 id 歧义：用文件名作 key，模糊时取最新）；③协议新增：笔→hub `sessions{limit}`/`session{id}`，hub→agent `sessions_req`/`session_req`，agent 在工作线程读文件并用 `sessions`/`session` 事件回（不阻塞 codex 管道）；③笔屏第 ③ 页：**去掉「会话历史」按钮与覆盖层**，页面中部直接就是会话列表（bar 显示 `N 个会话 · 机器 xxx` + 刷新 + 会话列表/实时输出互切），点一条展开完整对话；**点顶部机器 chip 同时切驱动和切会话列表**；run 开始（thinking/running/approval）自动切到实时输出；④网页新增 `POST /api/codex/sessions`、`POST /api/codex/session {key}` 与「Codex 会话（机器上已有）」卡。**实测**：`hatest.py` **56/56**（新增：造真实布局的 rollout → 笔取列表、取消息顺序、未知 id 报错）；笔上截图：③ 页直接列出 30 个真实会话（含之前针对性提示的那些），点开显示 `cwd · vscode · cli · KB` + 用户/codex/工具顺序；再起一台 `demo-box`（自带 3 个造的会话、codex_home 隔离）→ 笔上批准 → 点它的 chip → bar 变 `3 个会话 · 机器 demo-box`、列表变成 demo 的三条（cwd /tmp/demo2-repo）→ 清理（停 agent + unpin + forget）后回到 `30 个会话 · 机器 pve-codex`。云端 bundle 现在包含 `codex_sessions.py`（新机器一行安装后同样能报历史会话）。|
| T20 | **Codex 会话列表：长按归档/删除（真落在机器上）+ 列表 UI 收敛**（2026-12-02） | ✅ 按要求去掉 bar 上的「N 个会话 · 机器 xxx」（机器名由顶部 chips 表达，bar 只留 `刷新` / `会话列表↔实时输出`）；**长按**一条会话弹出菜单「归档（移到已归档）/ 删除（不可恢复）/ 取消」，删除前再二次确认；两条相邻标题之间的**分界线强化**（1dp→2dp、`0xFF1C2530`→`0xFF2E3B4A`、行内上下 padding 8dp→11dp）。**改动真的作用在那台机器上**：`codex_sessions.py` 加 `_safe_path()`（realpath 必须落在 sessions 根内且是 `.jsonl`）、`archive_session()`（`shutil.move` 到 `archived_sessions/` 保留日期子路径，重名加 `.N`）、`delete_session()`（`os.remove`）；协议新增笔→hub `session_archive{key}` / `session_del{key}`、hub→agent `session_archive_req` / `session_del_req`、hub→笔 `session_op{op,key,ok,error,agent}`（agent 侧 `serve_sessions()` 在工作线程执行，日志 `archive/delete session <key> ok`）。笔端链路：`GatewayClient.requestSessionOp` → `UiHub.cmdGwSessionOp` → `CoreService.gwSessionOp` / `webSessionOp(action,key)`（latch 10 s）→ 新增 `POST /api/codex/archive`、`POST /api/codex/delete {key}`，网页每行同样给「归档 / 删除」按钮（`data-*` 传参，零转义）；回执后笔上 Toast + 自动重取列表（归档项标 `· 已归档` 并排到最后）。**实测**：`hatest.py` **61/61**（新增：归档后文件真在 `archived_sessions/`、归档项仍列出且 `archived:true`、`../../etc/passwd` 这类 key 被拒、删除后文件与列表条目都消失）；笔上实机走一遍 —— ③ 页 chips 切 `demo-box` → 长按已归档那条 → 删除 → 确认 → agent 日志 `delete session … ok`、机器上文件消失、`sessions: 3→2`、笔上只剩 2 条；网页侧 `POST /api/codex/archive` 同样把文件移进 `archived_sessions/`；收尾（停 demo agent + `unpin` + `forget`）后云端只剩 `pve-codex`，切回后列出 40 条真实会话。|
| T21 | **Codex 页改成「按键 + 草稿」形态，整条车队默认完全访问**（2026-12-02） | ① bar：**去掉 `实时输出` 切换键**，`刷新` 挪到最左，最右新增 `返回`（会话详情→列表→第②页逐级退）；② 底部从两行五键收敛成一行四键：`停止` / `新会话` / `播报`（原「重播」改名）/ `发送`（等宽 1f + 12→11sp + 单行，`新会话` 不再被裁），按钮上下换行被 dp(40) 裁字的问题已修（`setSingleLine` + 内边距 dp(2)）；③ **第③页长按 203 原地聆听**：不再跳页，partial/final 写进底部草稿框（`setDraft`），`CoreService` 的 asr final 在 codex 页**不再自动 gwRun**，改由「发送」触发（空草稿 / Hub 未配置各有提示；静音 15 s → 「没听到什么」）；④ **批准/拒绝彻底移除**：用户一贯给完全访问权限，出现审批即配置错误 —— `agent.py` 默认与 `agent.config` / `agent.config.template` 改成 `sandbox=danger-full-access`、`approval=never`，`codex_core.py` 的 `thread/start` 与 `exec --json` 回退都读这两个值；笔上 `onGwApproval` 自动 `deny` 并写明去改该机 `~/.codex/config.toml`（`sandbox_mode`/`approval_policy`），state 标签改成「沙箱拦住了：该机未开完全访问权限」。**实测**：同一句「只用 curl 访问 example.com」改配置前触发 `approval{id:"a353d5dc#0"}`（笔上那版还弹出过批准/拒绝行），改完直接跑：`$ /bin/bash -lc "curl …"` → `$ 200` → 状态「完成」，日志里该轮 0 个 approval 帧；长按 203 两次（进聆听 / 主动收尾）与静音收尾都在第③页完成（截图）；`刷新`→列表、`返回`→第②页逐级退（截图）；`gateway/hatest.py` 仍 **61/61**（approve/deny 协议帧继续被覆盖）。**三处代码一致**：`/root/Veyra/gateway` = `/opt/veyra/gateway`（agent.py 3b902df2…、codex_core.py 8df56838…）= 云端 bundle（`_sync/up8.txz` md5 dcfc161d…，`docker compose up -d --build`，manifest bundle 变为 `088cf41c…`，pen 自动重连 `st_gw=up`）。|
| T22 | **agent 一行安装简化：去掉 `--workdir`，agent 装到 codex 同目录**（2026-12-02） | `cd <repo> && curl -fsSL <hub>/install-agent.sh | bash -s -- --token <T>`（Windows 同理，在当前目录跑）：**workdir = 当前目录**（`--workdir/-Workdir` 取消，误传会直接报错并解释），**agent 文件装到 --probe 探到的 codex 同目录**（不可写退回 `~/.veyra-agent` / `%LOCALAPPDATA%\VeyraAgent`，`--prefix` 可固定），装在 VS Code 扩展目录时打一行「扩展升级可能删掉它，重跑即可」提示。**顺带修三件事**：① hub 下发安装脚本时把自己的地址注入 `HUB=` 行（该行现在单独成行；此前 hub 的替换会吃掉同一行后面的 `TOKEN=… SYSTEMD=1`，导致 systemd 分支静默失效），所以一行安装不再需要 `--hub`；manifest 把两份安装脚本标 `generated`（无固定 sha256）；② bundle 新增 `veyra-agent.service`（allowlist 同步），一行安装自此**能装并启用 systemd 单元**，且改用 `systemctl restart` 而不是 `enable --now`（后者不会把正在跑的服务换到新路径）；③ 真 bug：agent 与 codex 同目录时 `codex_bin=codex` 会被 `os.path.isfile("codex")` 按 cwd 命中，而 codex 子进程在 workdir 下 exec → `app-server failed: FileNotFoundError` + `codex unavailable: 'codex'`；`agent.py:resolve_codex` 改成只接受绝对路径或 PATH 命中并 abspath，安装脚本也把探到的绝对路径写进 `agent.config`。**实测**：`gateway/hatest.py` **64/64**（新增：bundle 带 systemd 单元、两份安装脚本都自带服务它们的 hub 地址）；本机连跑四次一行安装：文件落进 `~/.vscode-server/extensions/openai.chatgpt-26.1123.91003-linux-x64/bin/linux-x86_64/`、`workdir=/tmp/veyra-oneline`（就是运行目录）、单元被替换并 restart（MainPID 从 codex 目录跑）、hub 里先 pending 再批准 → `oneline-test online codex=veyra-gw/0.173.0-alpha.4.1 mode=app-server`（修 ③ 之前是 `unavailable`）；收尾：stop → 还原原单元（`/tmp/veyra-unit.bak`）→ start，`pve-codex` 重新 online，`unpin`+`forget` 掉测试机，把装进 codex 目录的文件 `mv` 走（沙箱禁 `rm -f`），令牌文件 truncate；笔端网页「Hub 机器」卡的一行安装提示同步更新（`/api/codex/sessions` 仍取到 40 条）。**三处一致**：`gateway/agent.py ea73e9f5` = `/opt/veyra/gateway/agent.py` = 云端 bundle；**ps1 顺带加固**（pwsh 7.4.6 在本机全流程 dry-run 走通：fetch+sha256+probe+落到 codex 同目录+写配置）：`-Prefix` 默认与 stage 目录不再依赖 `$env:LOCALAPPDATA` / `$env:TEMP`（Linux 上 pwsh 会直接抛错），装在扩展目录的提示改用 `-like '*\extensions\*'`（原来的 `-match '\extensions\'` 是非法正则）。云端 bundle 最终 manifest `e8237df4`（9 个文件），`hatest.py --smoke` 复验通过；**Windows 真机仍未实跑**。install-agent.sh `ff34b76e`、hub.py `2486a6f7` 同步到云并 `--force-recreate`，manifest bundle 变为 `9fef293e`。|
| T23 | **第 ② 页顶部加实时电量**（2026-12-02） | 灯行末尾（GW 之后）多一盏灯 + `xx%`：`addBatteryLight()` 与状态灯同样式，值来自 sticky `ACTION_BATTERY_CHANGED`（`onCreate` 里 `registerReceiver` 即拿到第一值，`onDestroy` 注销），灯色表示状态：充电中 `ACCENT` 蓝、≥40% 绿、20–39% 黄、<20% 红。第一版文字被挤成两行（`2`/`7%`）—— 灯行只有 ~340dp：行内边距 dp(12)→dp(8)、灯间距 dp(10)→dp(7)、标签 dp(4)→dp(3) 并 `setSingleLine`。**实测**：装机后显示 `28%`（真机 27→28 充电中，蓝灯）；`dumpsys battery set level 66` → 笔上不重启就变 `66%`，`dumpsys battery reset` → 回到真值 `29%`（截图）。|
| T24 | **Windows 后台自启真做扎实 + codex 升级后路径自愈**（2026-12-02，用户反馈） | 用户反馈：Win 端「要一直跑那条命令才在线」，计划任务看着是 Running（`LastTaskResult=267009`）但没真起后台作用。`install-agent.ps1` 的服务段重写：① 生成 `<安装目录>\agent-loop.cmd` 作为守护（`chcp`-free、CRLF 无 BOM、`ping -n 6 127.0.0.1` 代替 `timeout`——计划任务里没有控制台 stdin，`timeout` 会报错导致空转），python 崩溃 5 s 后自动拉起，输出重定向到 `<安装目录>\agent.log`（>2MB 自动清），**不再需要留着控制台窗口**；② 计划任务改为 `cmd.exe /c agent-loop.cmd` + **两个触发器**（AtLogOn 与每 5 分钟重复，`-RepetitionDuration 3900 天`）+ `MultipleInstances IgnoreNew`，进程被杀也能在 5 分钟内回来；③ 注册前先 `Stop-ScheduledTask` 并按命令行（`*agent.py*--config*<cfgPath>*`）杀掉**上一次同目录的 agent 进程**——两条同 `agent.id` 的连接会让 hub 来回换路由，正是「手工跑才在线」的成因；④ 装完立刻自检：打印任务 State/LastTaskResult、当前 agent 进程数、`agent.log` 最后 6 行，并给出查看/停止/未登录不启动（要真开机跑需管理员服务）的说明；`-Uninstall` 顺手杀 agent 进程。**codex 升级后带版本号的绝对路径**：`resolve_codex` 对绝对路径只做「存在才用」，否则重新发现，并把「最新构建」的判据从字符串排序改成 **mtime 排序**（`26.99` 字典序 > `26.100` 会挑错）。实测：`agent.py --probe --codex_bin <已删除的 26.1021.22027 路径>` → 解析到当前 `26.1123.91003`；伪造 Windows 目录树（旧版本号字典序更大、mtime 更旧）→ `newest(windows_codex())` 选中 mtime 新的那个；生成的 `agent-loop.cmd` 用 pwsh 真跑一遍确认内容（CRLF、无 BOM、引号正确、python 路径已代入）；`hatest.py` 仍 **64/64**。三处一致：`agent.py 3c3e6a25` = `/opt/veyra/gateway` = 云端，ps1 `00c5726a` 已同步、hub `--force-recreate` 后 bundle `8aa53673`。**仍缺**：真 Windows 机器上的实跑验证（命令与判据都给了用户）。|
| T25 | **Windows 关掉 cmd 仍离线 = 两件事：S4U 无会话 + 身份随扩展目录搬家**（2026-12-02，用户日志） | 日志显示守护与 `agent.log` 已经工作（`State=Running`、1 个 agent 进程、尾巴可读），但真因是：① 任务注册成**交互会话**任务，关掉那个 cmd 窗口 = 给进程发 Ctrl+Close；② codex 扩展从 `openai.chatgpt-26.1123.91003` 升到 `26.1123.92249`，「装到 codex 同目录」跟着搬家，新目录里的 `agent.id` 是新身份（一台机器因此出现两条同名记录）→ hub 回 `not approved yet`，机器根本不在队里，看起来就像「窗口一关就离线」。修：`install-agent.ps1` 默认 `-LogonType S4U`（不进交互会话，没有控制台窗口，关窗杀不掉）+ **AtBoot** 触发器（**这个名字是错的**：cmdlet 里没有 `-AtBoot`，见 T26），S4U 被拒（无 batch logon 权限）时自动退回交互并打印说明；`agent.py:load_or_make_id` 把身份按 **agent 名字**镜像到 `~/.veyra-agent/<name>.id`（Windows `%USERPROFILE%\.veyra-agent\`），本地缺 id 就认领镜像（日志 `adopting this agent's identity from …`），**镜像按名字分文件**所以一台机器两个 agent 不会串身份；两份安装脚本额外在上一次安装的目录里找回 `agent.id` 复用，并把刚生成的新 id 覆盖掉；安装自检里若日志出现 `not approved yet`，直接打印去哪批准（笔上黄色 chip / hub 状态页 / `GET /api/pin?agent_id=<8位>`）。`asyncio.get_event_loop()` → `asyncio.run()`（消掉 `DeprecationWarning: There is no current event loop`）。**实测**：本机 codex 扩展真的从 91003 升到 92249 → agent 日志 `codex_bin 'codex' -> '…92249…'`，身份仍是 `a353d5dc`、一路 online；身份复用单测：伪造旧/新两个扩展目录 → `reusing …/agent.id` + `replaced the id just created in …`，两处都变成旧 id；镜像按名字：`/tmp/idhome/.veyra-agent/…` 下 A、B 两个目录 `same=True`；`hatest.py` 连跑两次 **64/64**（顺带把测试子进程的 HOME 隔离进 TMP/home —— 之前有个测试 agent 认领了开发机 pve-codex 的身份，导致 hub 路由抖动）。云端 bundle 同步：agent.py `1be51ffb` = 本地 = `/opt/veyra/gateway`，manifest `0bddc31e`。|
| T26 | **Windows 一行安装崩在 `-AtBoot`；Web「Hub 机器」的移除/删除看着没反应**（2026-12-02，用户日志） | ✅ ① `install-agent.ps1:322` 用 `New-ScheduledTaskTrigger -AtBoot` —— 该 cmdlet **没有**这个参数（开机触发器叫 `-AtStartup`），而且它写在 try 之外：抛错后 `Register-ScheduledTask` 根本没跑，任务不存在，于是「cmd 窗口一关还是不行」。改为 `-AtStartup`，并把触发器创建包进 try —— 这台机器不给开机触发器时退回「AtLogOn + 每 5 分钟重复」，绝不再让安装崩在半路。Linux 上没有 ScheduledTasks 模块，只能静态校验：`[System.Management.Automation.Language.Parser]::ParseFile` 通过。② 笔网页四个 fleet 动作（批准 / 忽略 / 移出名单 / 删除记录）没有 try/catch：HTTP 层失败（未鉴权、旧 apk 无此路由 404、hub 不可达）是**静默的 Promise reject**，症状就是「点了没反应」；而且页面只读笔的 WS 推送缓存 —— hub 只在**事件**时推 `agents`，离线条目的「Ns 前」会冻结、笔断线期间发生的改动也看不见。现在四个动作统一走 `fleetAct()`（失败必 toast + 状态行写明原因），`GET /api/hub/agents` **先向 hub 实时取**（`source:"http"`）、失败才回退推送缓存，mutate 成功后笔端 `GatewayClient.refreshFleet()` 同步刷缓存，chip / 监控 / 表格三处一致。③ hub 状态页顺带修：在线机器那一行原本**没有任何操作**（想移掉正在跑的机器无处可点），动作链接不带 `token` 且点了把整页换成 JSON；现在在线行给「移出名单（会立刻踢下线）」、离线行给 批准 / 移出名单 / 删除记录，全部 fetch 就地执行 + 重绘，页面 URL 上的 `?token=` 带进每个请求，机器名/workdir 过 `esc()`。**实测**：本地 `hatest.py` **64/64**（unpin 立刻踢线、在线时拒绝 forget、forget 后 fleet 消失都在套件里）；云端同一个 hub 走 `GET /api/unpin?agent_id=…&token=…` → `{"ok":true,"unpinned":…}`，再 `forget` → `{"ok":true,"forgotten":…}`，fleet 4 → 3 条（清掉的是本轮遗留的 `oneline-test` 测试 agent —— 它和一个真 agent 共用 id 反复抢路由，日志里就是 up/down 抖动）；`./build.sh` 出 apk（js-check / api-check 全过）；云端已 `--force-recreate`：`hub.py 7afdbd88`、`install-agent.ps1 3b2f440e` 与本地一致，`GET /install-agent.ps1` 现场下发的是带 `-AtStartup` 的版本。**未做**：真 Windows 机器上重跑一行安装的实跑验证；笔的公网 adb 此刻 connection refused，新 apk 在 `app/veyra.apk` 待装。|
| T27 | **Windows 注册任务又崩在 `-LogonType`：登录类型挂在 Principal 上，并给 S4U 加运行时自愈**（2026-12-03，用户日志） | ✅ T26 修掉 `-AtBoot` 之后用户重跑一行安装，仍然没有任务：`Register-ScheduledTask: 找不到与参数名称 'LogonType' 匹配的参数`。`Register-ScheduledTask` **没有** `-LogonType`（它只有 `-User / -Password / -RunLevel / -Principal / -Xml / -Force / -Settings / -Trigger / -Action`），「无论是否登录都运行」必须 `$p = New-ScheduledTaskPrincipal -UserId "$env:USERDOMAIN\$env:USERNAME" -LogonType S4U -RunLevel Limited` 再 `-Principal $p` 交进去；更糟的是 catch 里的交互回退也写了 `-LogonType Interactive` → **两条路都抛**，任务照样不存在（这就是「关掉 cmd 窗口还是离线」一直没被治好的原因）。改成：principal 创建单独 try（该 cmdlet 不存在就打说明）、S4U 注册 try，两条注册路径都不再出现 `-LogonType`，交互回退回到 08238f3 里**实测能注册成功**的形态（完全不传 -User/-Principal）。再加**运行时自愈**：`Start-ScheduledTask` + 8 s 后按命令行 `*agent.py*--config*<cfgPath>*` 数 agent 进程，S4U 却是 0 个（通常账户缺「作为批处理作业登录」→ 启动报 0x80070569）就自动改登记交互任务并再启一次；自检打印 LastTaskResult 的含义（267009=正在运行 / 0x80070569=登录失败 / 0x41309=在等触发器）。顺带：在家目录里跑安装时直接警告「workdir=家目录，codex 会把这里当项目」。**实测**：把服务段抽出来配 pwsh 桩 cmdlet 跑四种分支全对 —— S4U 正常（3 个触发器、不降级、1 个进程）/ S4U 注册被拒（catch → 交互、2 个触发器）/ S4U 注册成功但没有进程（自动改交互 + 再 start 一次）/ `New-ScheduledTaskPrincipal` 不存在（直接交互）；`Parser::ParseFile` 语法 OK。云端已同步（tar md5 `db028639` 三段一致）并 `--force-recreate`：`GET /install-agent.ps1` 现场下发的就是 `install-agent.ps1 548fd79f`（本地 = 云端），`/health` ok，`pve-codex` 与用户的 `LEIOUKUPO-WIN` 都重新 online。**仍待**：真 Windows 机器上重跑一行安装的实跑确认（`cd` 到要改的仓库目录再跑）。|
| T28 | **Windows「定时黑窗口」= 交互任务跑 cmd.exe 必带控制台：改隐藏启动器 + 单实例守卫**（2026-12-03，用户提问） | ✅ 弹窗的不是别人，就是 `VeyraAgent` 自己：注册成交互任务时，动作 `cmd.exe /c agent-loop.cmd` **必然带一个控制台窗口**（S4U principal 在那台机器上被拒 → 上一轮的回退路径就是它），于是每次触发/每 5 分钟重复都能看到黑窗口，loop 不退出时窗口还一直挂着。改成：安装时额外生成 `agent-hidden.vbs`（CRLF 无 BOM），任务动作换成 `wscript.exe //B <目录>\agent-hidden.vbs`，VBS 用 `sh.Run Chr(34)&…&Chr(34), 0, False`（window style 0 = 无控制台）；`wscript.exe` 不存在时退回原来的 `cmd.exe` 形态并明确警告会看到窗口。**launcher 立刻退出**，所以必须防重复启动：VBS 先用 WMI（`Select * from Win32_Process`，按 `agent.config` 全路径匹配命令行）确认没有同配置的 python 在跑，有就 `Quit 0` —— 否则每次重复触发都会再起一个 agent，两条同 `agent.id` 连接又会让 hub 来回换路由（就是之前「只有手工跑才在线」的成因）。注册前的清理也补齐：**先杀 `cmd.exe`(`*agent-loop.cmd*`) 与 `wscript.exe`(`*agent-hidden.vbs*`)，再杀 python**（只杀 python 会被 loop 当场拉回来），`-Uninstall` 同样杀这三类；停止提示与文档写明。**实测**：pwsh 打桩（`New-ScheduledTaskAction`/`Register-ScheduledTask`/`Get-CimInstance` 桩 + 假 SystemRoot）跑两件事 ——① 生成物：`agent-hidden.vbs` 内容正确（CRLF、`winmgmts:\\.\root\cimv2`、`Chr(92)`/`Chr(34)` 引号、无 BOM），有 wscript 时动作是 `…\System32\wscript.exe //B "…agent-hidden.vbs"`，没有时退回 `cmd.exe /c agent-loop.cmd`；② 注册链四分支仍全对（S4U 正常 3 触发器不降级 / S4U 注册被拒→交互 2 触发器 / S4U 起来没进程→自动改交互再 start / principal cmdlet 缺失→直接交互），清理段日志 `stopped an older supervisor (cmd.exe pid …)`、`(wscript.exe pid …)`、`stopped an older agent process`。`Parser::ParseFile` 语法 OK。云端已同步（tar md5 `d2f23636` 三段一致）+ `--force-recreate`，`GET /install-agent.ps1` 下发的就是 `install-agent.ps1 19b84648`（本地=云端），`/health` ok、2 台 agent online。**给用户的一次性清理**：`Unregister-ScheduledTask VeyraAgent -Confirm:$false` 杀掉 cmd/wscript/python 后重跑一行安装（先 cd 到仓库目录）。|
| T29 | **自检误判把 S4U 降级回交互任务（黑窗口又回来）→ 用 `agent.pid` + `agent.log` 判活，并给 agent 加单实例锁**（2026-12-03，用户日志） | ✅ 用户重跑后仍不对：`S4U task started nothing (LastTaskResult=0)` → 自动降级成交互任务。真相是 **S4U 成功了**（`wscript` 立刻退出所以 rc=0，日志里都写了 `paired with hub, agent_id …`），是**我的判活方式错了**：非管理员的 `Win32_Process` 查询**读不到别的会话里进程的 `CommandLine`**（NULL），所以按 `--config <路径>` 匹配数出 0 个进程；更糟的是降级用的 `Register -Force` 会顺手停掉那个已经 paired 的 agent，而 launcher 的守卫又拒绝再起一个 → 这台机器彻底离线。修：① `agent.py` 启动时锁 **`agent.pid`**（默认在**配置文件所在目录**，可用 `pid_file=` 指定；退出时 `atexit` 清理），已有活锁就 `rc=3` 退出并解释「两条同 agent.id 的连接会让 hub 来回换路由」，`agent-loop.cmd` 见 rc=3 直接退出不再重试；`pid_alive()` 在 Linux 读 `/proc/<pid>/stat` 把**僵尸**（被 SIGKILL 但没被 wait，`kill(pid,0)` 仍成功）判为死；Windows 用 `OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION)` + `STILL_ACTIVE`。② 自检最多等 20 s，证据三选一：能看到进程 / `agent.log` mtime 晚于本次启动 / `agent.pid` 里的 pid 还活着；只有 `LastTaskResult=0x80070569`（缺「作为批处理作业登录」）或三样都没有才降级，降级前先 `Stop-ScheduledTask` + 杀 cmd/wscript/python（否则守卫与锁会把新实例挡掉）。③ launcher VBS 改名 `baseDir`（不遮蔽内建 `Dir`）+ `On Error Resume Next`（WMI 失败也要把 agent 拉起来）；④ 注册改成**按形态阶梯逐个试**，最多 20 s 一次，谁真的把 agent 起来就用谁：`S4U+隐藏启动器 → 交互+隐藏启动器 → S4U+cmd.exe → 交互+cmd.exe`，换形态前先 `Stop-ScheduledTask`+杀 cmd/wscript/python；四种都不行就明确 WARNING 并给出手工跑 loop 的命令（用户机器上「隐藏启动器到底能不能起来」不用再猜）。agent 起不来时打印跨会话说明，日志出现 `paired with hub` 就明说。④ **发现自己之前的 pwsh 语法校验根本没跑**（`[ref]$null` 让 ParseFile 直接 InvalidOperation，我把错误行过滤掉了），换成 `$t=$null;$e=$null` 的正常调用后立刻抓到 `Say "$phase: …"` 里 `$phase:` 被当成作用域限定名的解析错。**实测**：`hatest.py` **65/65**（新增单实例那条；顺手把测试里 SIGKILL 之后 `p.wait()` 回收，否则僵尸占锁）；pwsh 打桩跑新自检四个分支：S4U+日志新→保持 S4U 不降级（用户的场景）、S4U+只有 `agent.pid` 活→保持、`LastTaskResult=0x80070569`→降级前杀干净并重试成功、无 principal cmdlet→直接交互；本机 agent 换新后 `agent.pid` 已写入并 `systemctl restart veyra-agent` 正常 online。三处一致：`agent.py 1d084033` = 本地 = `/opt/veyra/gateway` = 云端，`install-agent.ps1 bf258678`、`hatest 051b0350`，云端 `--force-recreate` 后 bundle `05403240`、`/health` ok。笔已装新 apk：页面里 5 处 `fleetAct`，`GET /api/hub/agents` 回 `source:"http"` 的实时列表。**仍待**：Windows 上再跑一次一行安装，确认保持 S4U（无窗口）且 hub 里 online。|
| T30 | **长会话分页：笔上滚到底自动续拉、网页「继续加载剩下的 N 条」**（2026-12-03，用户：只显示最近若干条，拉到底不加载剩下的） | ✅ 原来 `codex_sessions.session_detail` 只取**前** `max_msgs` 条（文案写「只显示了最近若干条」其实反了），界面就一个静态提示，没有任何续拉。改成**窗口式**：`session_detail(cfg, key, max_msgs, skip)` 一路扫文件统计 `total`、只保留 `skip..skip+max_msgs` 区间（内存有界），回包带 `skip/count/total/has_more`，`truncated` 仍保留给旧调用方；`title` 取第一条 user 消息（`first_user`），**不随窗口移动**。协议：笔→hub `session{id,skip,max_msgs}`、hub→agent `session_req{session,max_msgs,skip}`（`hub.py` 原来把 skip 丢了）。笔上第③页：`cxList` 的 `OnScrollChangedListener` 在离底部 56dp 内自动要下一窗（`loadMoreSession`），底部还有一条可点的 `（已显示 N / 共 T 条 · 继续下拉，或点这里加载剩下的）`，到底显示 `（共 T 条，已全部显示）`；合并进来的窗口按 `skip` 追加，并**只接受本屏发起的请求的回包**（`cxSessionKey` 为空、`skip>0` 但不是自己 `cxMoreBusy`、或 detail 已渲染却收到别人的 `skip=0` 都丢弃）——否则网页端打开会话会把笔的 detail 视图串成「前半窗 + 后半窗」。网页：`POST /api/codex/session {key,skip}` + `cxOpen` 状态 + `data-k` 委托的「继续加载剩下的 N 条」。**实测**：`hatest.py` **68/68**（新增三条：窗口带 `total/has_more`、`skip=2` 给下一窗且标题不变、最后一窗 `has_more=false`；`Pen.expect_next()` 按「新到一条才算」取最新帧，避免重复 `session` 帧被第一次匹配吃掉）。真机（笔 + pve-codex 真实会话）：`POST /api/codex/sessions` 40 条，最大的那条 `total=1604`，`skip=0/60/780` 三窗都正确（count=60、内容不同）；笔上点开长会话后连续下滑，logcat 依次出现 `VeyraCx: load next window skip=60` → `skip=120`（`cxShown` 随合并递增，证明窗口真的接上了）。Web 分页逻辑用 node + 桩 API 跑：skip 依次 0/2/4、`继续加载剩下的 3 条 → 1 条 →（已全部显示）`。已同步：云端 `codex_sessions.py 3734119a` = 本地 = `/opt/veyra/gateway`（agent 已 restart），云端 hub `--force-recreate` 后 2 台 online；笔已 `install -r` 新 apk。|
| T31 | **长会话改成「从最新一段往回读」**（2026-12-03，用户要求） | ✅ 打开会话不再从第一条开始灌：`session_detail(..., skip)` 支持 **`skip < 0` = 取最后 `max_msgs` 条**（单遍扫描 + `deque(maxlen=max_msgs)` 环形缓冲，内存仍然有界），回包多给 `has_before`，`skip` 是绝对下标，所以界面能写「已显示 1545-1604 / 共 1604 条」。笔上第③页：首窗回来后 `cxList.fullScroll(DOWN)` 直接停在最新一段；`OnScrollChangedListener` 在 `scrollY<=48dp` 时 `loadEarlierSession()`（`skip = cxFrom - 60`），prepend 之后用 `cxHistList` 高度差把视口推回去（`postDelayed 160ms`），读的人不会被弹走；顶部一条可点的「↑ 还有更早的 N 条」；`cxMoreAfter`（会话在打开期间还在变长）才显示「还有更新的 N 条」。网页：`cxOpen[key]` 记 `[from,to)` 区间，顶部「加载更早的 N 条」、末尾「继续加载后面的 N 条」，`cxRender` 顺带写已显示区间。**两个真 bug 顺带修掉**：① `CoreService.webSession` 里 `sessPendingSkip = skip < 0 ? 0 : skip` 把尾窗请求夹成 0，导致笔上永远拿第一段（数据层单独测是对的、走完整链路却不对，就是这种中间层夹参数）；② 每一边返回的都是**整窗**，与已显示区间会重叠，直接首尾相连就出现 `m0..m3,m1..m8` 重复 → 改成按索引裁切（笔上 `want = min(count, cxFrom - skip)`、网页 `ms.slice(0, st.from - from)`）。验证滑动类交互时 `adb shell input swipe` 的起点必须落在列表区内（这次两次浪费：一次撞底部按钮条、一次撞顶部 bar）。 **实测**：`hatest.py` **70/70**（新增 `skip=-1` 给最后一窗且 `has_before=true`、更早窗口标题/total 不变）；数据层直连真实会话（1604 条）：`skip=-1` → 1544-1604；笔 API 同样 `skip 1544 / count 60 / total 1604 / has_before True`；笔上点开一个正在写的会话（total 1019）→ 画面直接停在**最新**一段（显示的就是刚刚执行的命令），往上滑到顶后 logcat 出现 `load earlier skip=899 shown=959-1019/1019`，之后的画面停在被 prepend 内容的中部（视口没弹走）；网页分页用 node+桩 API 验：`open(5-9) → earlier(1-9) → earlier(0-9)` 无重复，到底后「加载更早的」链接消失。已同步：`codex_sessions.py 8cc83676` = 本地 = `/opt/veyra/gateway`（agent restart 后 online）= 云端，hub `--force-recreate` 后 2 台 online；笔已装新 apk。|
| T32 | **删除/归档真正同步到机器：走 codex 自己的 thread/delete（修「变成新聊天、打不开」）+ 列表以 codex 索引为准 + hub 路由不再悄悄换机器**（2026-12-03，用户报告） | **根因**：旧删除只是 `os.remove` 掉 `~/.codex/sessions/**.jsonl`，但 codex 另有一份自己的会话索引 `~/.codex/state_<n>.sqlite`（表 `threads`，VS Code Codex 面板列的就是它），`thread_history_<n>.sqlite` 里还有 turn/item。文件没了而行还在 → 面板里那条变成取不到标题的「新聊天」，点开 codex 直接回 `invalid paginated history lineage for <id>: missing source rollout`（实测就是这个错）。**改法**：`agent.py` 的 `session_del_req`/`session_archive_req` 先解析 key→线程 id（`codex_sessions.thread_id_for()` 严格按索引里那一行匹配，**故意不从文件名猜 id**：同一线程的历史 rollout 共享 id，猜会把正在用的那条一起删掉），再调 codex 的 `thread/delete` / `thread/archive`（`codex_core.call()` 新增严格 RPC，能拿到 JSON-RPC 错误；没有常驻 app-server 时临时起一个）；回执后 `index_has()`/`index_is_archived()` **验证效果而不是相信回执**，没做到再退回文件操作 + `index_remove()`/`index_archived()`。删除成功但仍残留的 journal 由 `journal_path()` 扫掉。`codex_sessions.list_sessions()` 改成先读索引（标题/`已归档`/轮数/工具次数与面板一致，顺带不用重扫 20 MB 文件），没有索引行的 journal 仍然按文件列出。`stale_rows()` 找出「索引指向已删文件」的幽灵条目并在拉列表时清理，**只删索引行、绝不碰文件**（自动修复用 `thread/delete` 会连该线程其余 journal 一并删掉，过头；本机上 38 条幽灵就是这么被清掉的，同时 codex 顺手删了 36 个已损坏线程的残留 journal —— 这个副作用正是改成 index-only 的原因）。hub 侧 `PenLink.want` 记住笔点名的机器，`target()`/`no_target()` 让离线时明确报「机器 X 当前离线（不会悄悄换一台执行）」，`agent_event()` 也不再向没点名的笔广播。笔端：`onGwError` 现在会结束挂住的会话请求（以前 `cxBusy` 永远不清 → 详情页卡在「打开中…」，这就是「打不开」的另一半），失败原因直接写在页上（`cxError`）；`onSessions(sessions, ghosts, pruned)` 带上清理计数，状态行显示「已清理 N 条失效会话」。网页状态行同样显示，删除 toast 区分 `codex 索引已同步` / `仅删文件`。**实测**：`hatest.py` **75/75**（新增：标题取索引名、幽灵条目被发现并清掉、**清理一个会话文件都不碰**、点名离线机器明确报错且没有任何 agent 收到请求）。真机（笔 + pve-codex 真实 codex 0.173）：`codex exec` 造一条会话 → 笔第③页长按该行 → 删除 → 确认 → agent 日志 `delete session … ok via codex`，journal 文件与索引行同时消失（`threads` 17→16）、`ghosts 0`、笔上列表 22→21 且该行不再出现；API 侧同样 `ok:true via:codex`，删完再打开那个 key 得到干净的 `no such codex session`。列表标题现在与面板一致（「使用adb探测…」`/`「给adb连接的设备装frpc…」）。**三处一致**：`agent.py 7dbc9254`、`codex_sessions.py 80ca75ae`、`codex_core.py 75ea9df5`、`hub.py a10ab18e`、`hatest.py 69a7281d` = 本地 = `/opt/veyra/gateway`（agent 已 restart）= 云端 bundle（`_sync/up27.txz` md5 be0f63b1…，`docker compose up -d --build --force-recreate` 后 2 台 online、health 200）；笔已 `install -r` 新 apk（`lastUpdateTime 2026-12-03 12:43`）。**Windows 那台仍需重跑一行安装**才会拿到新的 agent（agent 不自更新），它上面的幽灵条目会在下次拉列表时被安全清掉。 |

## 8. 假设与边界
- ASR/TTS 服务的可达性由用户负责（2080ti 防火墙/端口映射/Tailscale 等不在本项目范围；App 只报告测试结果）。
  2026-12-02 起现场**没有 GPU 再跑自建 ASR/TTS**：两栏配置留空即整体关闭语音，AI 走 New API 上的
  DeepSeek（`http://192.168.31.3:8080/v1`，非流式），文字输入用 Web 页「笔上对话」。将来有自建
  ASR/TTS 时把地址填回即可，无需改代码。
  当前用的是公网映射 `203.0.113.11:25304/15462`（见 `tts和asr.md` §1.1）：两个服务都**没有鉴权**，
  被公网别人占用会直接排队变慢，来源限制/token 由用户在映射侧收敛
- 2.4G Wi-Fi（26–72Mbps）对 16k/24k PCM（≈40KB/s）足够，不做压缩
- 笔上 GPU 基本空载，监控只报频率（Mali devfreq 无利用率字段）
- hub / agent 用 `deploy/install-*.sh` 装成 systemd 服务（`Restart=always`）；本机联调用
  `gateway/start.sh [hub|agent|all]`（`hub-loop.sh` / `agent-loop.sh` 守护），停止用 `stop.sh`（按 pidfile）
- agent 的 codex 继承该机器用户的 `~/.codex`（apigateway + auth.json，零登录）；`codex_bin=codex`
  时 agent 自己按 PATH → 最新 `openai.chatgpt-*` 扩展目录解析，扩展升级不用改配置
- 公网 hub 的安全底线：`pen_token` 必设（状态页/API/笔三处都要）+ TLS（`tls_cert/tls_key` 或 nginx）；
  agent 侧 `allow_new_agents=0` 可把机器名单钉死
- AI 端点必须是 OpenAI 兼容根路径（填到 `/v1`，否则返回 HTML 会被识别成配置错误并明确报错）
- 页面3 只做 Codex；Claude Code 预留协议位（run 可带 tool 字段），后续扩展
