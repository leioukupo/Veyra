# Veyra — 使用与配置细节（原 README）

> 这份是**细粒度**的行为说明与踩坑记录（配置表、播报/markdown、按键门限、MCP 排错）。
> 仓库根目录的 [README.md](../README.md) 是总览与快速上手；架构见
> [docs/gateway-hub-agent.md](gateway-hub-agent.md)，逐任务验收见 [docs/plan.md](plan.md)。

TS500「Android OCR Pen」（Rockchip RK3326 / Android 8.1 userdebug）语音笔项目：
长按说话 → ASR → AI（带 MCP 工具）→ TTS 播报，配 Web 配置与监控页。
讲话键**松手不结束**：等 `asr_vad_ms`（默认 900 ms）静音由服务端/本地收尾，想立刻结束就再长按一次主键；
主键按一下重播上次回答，**松手不会停**，播报中再按一次才打断。

## 文档

- [docs/plan.md](plan.md) — 实现方案 v3（含各任务状态与验收结果）
- [docs/device-TS500.md](device-TS500.md) — 设备详尽文档（硬件 / 系统 / 分区 / 当前开发状态 / 调试速查）
- [docs/gateway-hub-agent.md](gateway-hub-agent.md) — **已停用**：云 hub + 反连 agent 的 Codex 通路（2026-12-16 从笔端移除，服务端仍在 `gateway/`）
- [tools/README.md](../tools/README.md) — 笔端 root 侧按键守护（keyd）与设备侧一键安装/自测方法

## 目录

- `app/` — `com.veyra.pen`（2 页 UI + ASR/TTS/AI/MCP 客户端 + WebServer `:8080`）
- `web/index.html` — 配置 / 端点测试 / 监控页（构建时打进 APK 的 res/raw）
- `gateway/` — **已停用**（笔不再连）：`hub.py` / `agent.py` / 旧单进程 `gw.py` / fake 联调服务 /
  `hatest.py`。要复活那条通路时按 docs/gateway-hub-agent.md 接回来，否则整目录可删
- `tools/` — keyd 守护、设备侧安装脚本（含 PassNAT frpc 隧道 + Web 桥）、构建链 API 检查
- `build.sh` — 手动工具链出 `app/veyra.apk`（aapt2 → javac → d8 → zipalign → apksigner → api-check）
- `.github/workflows/release.yml` — 打 tag 就在 CI 上跑同一个 `build.sh`，签好名的 apk 挂到 Release

## 快速上手
> 本文与 docs/ 里的 `203.0.113.x`、`*.example.com` 都是**占位**（推 GitHub 前统一打码）；
> 真地址与令牌位置见本机 `tmp/ENDPOINTS.md`（未跟踪）。签名口令在 `key/pass`（未跟踪），
> `build.sh` 也可读 `VEYRA_KS_PASS`。


```bash
./build.sh                                   # 出 apk
adb connect 203.0.113.10:12993            # 笔现在在外网（公网 adb）
adb -s 203.0.113.10:12993 install -r app/veyra.apk
./tools/install-device.sh                    # 幂等设备侧配置（kl / keyd / appops / home）
# ↓ 以下 hub / agent 命令属于**已停用**的 Codex 通路（2026-12-16 起笔不再连，留着备查，不用跑）
gateway/deploy/install-hub.sh --port 8765    # 云 hub（systemd；打印 AGENT_TOKEN / PEN_TOKEN）
# 每台 codex 机器（只出站）：**在要让 codex 改的仓库目录里**跑一行安装，运行文件从 hub 取并逐个校验 sha256；
# 已装好的 codex 会被 --probe 探到并复用（不重复安装），agent 文件装到 codex 同目录，没有 --workdir 了
cd /root/myrepo && curl -fsSL https://hub.example.com/install-agent.sh | \
  bash -s -- --token <AGENT_TOKEN>
#   AGENT_TOKEN：hub 机器上 `grep agent_token gateway/hub.config`；不给 --token 脚本会问
#   装完机器进「待批准」：在笔的网页「Hub 机器」卡（或 hub 状态页）点「批准」即接入
# Windows: iwr https://hub.example.com/install-agent.ps1 -UseBasicParsing -OutFile ia.ps1
#          （计划任务 VeyraAgent：S4U + AtStartup 开机触发 + AtLogOn + 每 5 分钟兜底；
#           守护脚本 agent-loop.cmd，日志 agent.log —— 关掉命令窗口也不会掉线）
#          cd C:\repos\myrepo; .\ia.ps1 -Token <AGENT_TOKEN>
gateway/deploy/install-agent.sh --hub <云hub>:8765 --token <AGENT_TOKEN>   # 有本地 checkout 时
gateway/start.sh                             # 本机同时跑 hub+agent（本地联调，循环守护）
# 联调（2080ti 不可达时用假服务）：gateway/restart.sh 会一起拉起 fake_asr/tts/ai
# 笔上配置：浏览器打开 http://<笔 IP>:8080
#   8080 会被 frpc 映射到公网（PassNAT），所以 Web 页里有“访问密码”（HTTP Basic，用户 veyra）
#   ai_key/web_pass 只在带用户名+密码的请求里回明文，未鉴权一律 ********（防公网偷 key）
#   页面上还能直接编辑笔上的 frpc 配置：见 tools/README.md 的“远程访问”一节
```

## 发布 APK（GitHub Actions）

`.github/workflows/release.yml`：**打一个 tag 就发布** —— ubuntu runner 装 `build-tools;28.0.3` +
`platforms;android-27` + JDK 11 + node，跑的就是本机那个 `./build.sh`（工具链一致，不搞 Gradle），
产物 `Veyra-<versionName>-<versionCode>.apk` 与 `.sha256` 挂到 Release（同时留 artifact）。

```bash
# 1) 一次性配置签名（仓库 secret；必须与笔上已装的那把 key 相同，否则只能先卸载再装）
base64 -w0 key/veyra.keystore | gh secret set VEYRA_KS_B64
tr -d '\r\n' < key/pass       | gh secret set VEYRA_KS_PASS
#    验签：keytool -list -keystore key/veyra.keystore -storepass $(cat key/pass) -v | grep -i sha256
#    与 apk 上的一致：$ANDROID_HOME/build-tools/28.0.3/apksigner verify --print-certs app/veyra.apk
# 2) 发版：先改版本号，再打 tag
#    app/AndroidManifest.xml 的 android:versionName / android:versionCode
#    versionCode 约定 = 主*1000000 + 次*1000 + 补丁（1.0.0 -> 1000000），保证单调（-r 装才不会 downgrade 失败）
git tag v1.0.0 && git push origin v1.0.0      # tag 必须等于 v + versionName，不一致 workflow 直接失败
```

- **版本只有一个来源**：`app/AndroidManifest.xml`。tag 与 `versionName` 不符 → 构建前就报错，避免发出去
  的包和界面/历史里显示的版本串起来。
- **缺 secret 时明确失败**，不会现造一把钥匙签出一个装不上的包（签名不同 → `INSTALL_FAILED_UPDATE_INCOMPATIBLE`）。
  没有真实签名钥匙时也可以手动跑 workflow（Actions → Run workflow），它会因为同样的检查而失败 ——
  想验证「CI 能不能构建」就临时用一把自造 key（`keytool -genkeypair` 后 `base64 -w0` 塞进 secret），
  但那种 apk **只能全新安装**，别发 Release。
- Release 正文自动带：commit sha、`versionName/versionCode`、sha256、签名证书指纹、`adb install -r` 命令。
- 手动跑（无 tag）只上传 artifact 不发 Release，适合验证 CI 与本机构建一致。



网关：`https://api.example.com/v1`（New API，OpenAI 兼容）。Web 页各字段怎么填：

| 字段 | 值 | 说明 |
|---|---|---|
| AI 服务 / Key / 模型 | 网关 `/v1` + 令牌 + `qwen3.8-flash-next` | token **没有 deepseek-chat 权限**；实测可用的是这个 |
| 流式 | 关闭 | 网关不吐 SSE：请求带 `stream:false`，整段返回（笔端早已内建非流式解析） |
| ASR 服务 / 模式 / 模型 | 同一个 `/v1` + **OpenAI 兼容 HTTP** + `whisper-1` | 整段转写（说完才出字，无实时字幕）；实测 3.3 s 往返 |
| TTS 服务 / 模式 / 模型 / 音色 | 同一个 `/v1` + **OpenAI 兼容 HTTP** + `tts-1` + `alloy` | `response_format=pcm`（24k 裸 PCM）逐句流式播；实测首段 1.4–3 s |
| 对话记录 | `GET /api/history` + 笔屏第 ② 页下滑抽屉 | **只是与 AI 助手的对话**（语音 / 网页），100 轮 |

- 第 ② 页顶部状态灯（ASR / TTS / AI / GW）后面是**实时电量** `xx%`：灯色即状态 —— 充电中蓝、≥40% 绿、20–39% 黄、<20% 红；读的是 sticky `ACTION_BATTERY_CHANGED`，注册当场就有第一个值，之后随电量/充电状态变化更新。
- 语音端点与 AI **共用同一个令牌**（`ai_key`），不用单独配。
- 语音两栏留空 = 功能自动关闭（长按 203/202 笔屏明确提示「未配置」，不再无响应）。
- Web 页顶部「笔上对话」（`POST /api/chat`）：打字走完整管线（历史 + MCP + 笔屏同步 + 自动 TTS），
  不方便按按键或没有麦克风时用它。

## 回答显示 / 播报

- **Web 页**（`AI 试问` 结果卡片）把回答按 **markdown** 渲染：标题、列表、表格、引用、行内码、链接；
  **SVG 直接画出来** —— 正文里的内联 `<svg>` 和 ```` ```svg ```` 代码块都会被提成图片框（顺手剥掉
  `<script>`、`on*=`、`javascript:`，其余 HTML 一律转义）。
- **笔屏**走 `app/src/com/veyra/pen/Md.java` 的 `toHtml()` + `Html.fromHtml`（标题/粗斜体/列表/链接，
  表格降级成 `a · b` 行）；TextView 光栅化不了 SVG，笔屏只显示占位说明，图在 Web 页看。
  答案区可滚动，「历史 / 清空」按钮也修回可见（之前被 `MATCH_PARENT` 顶出屏幕）。
- **播报期间第②页顶部那条声纹**由真实播放幅度驱动（`onTtsAmplitude` → `WaveView`），状态文字让位、播完回来；
  只有需要说明原因时才写文字回执
  （「TTS 未配置…」「这条会话里没有可播报的回复…」「没有可播报的回答…」），正在播报时再按一次 = 打断（「已打断播报」）。
  「新会话 / 停止 / 切换机器」这类动作回执 8 s 内不会被 10 s 一轮的车队状态推送擦掉。
- **播报文本先过 `Md.speakable()`**：`**`、`#`、表格线、代码块、SVG 不会被念出来，只念该念的话。
- **试听**：TTS 行的「试听（笔上朗读）」和答案卡片里的「朗读（笔上）」走 `POST :8080/api/speak {text}`
  （text 为空 = 重播上一条），隔着 frp 隧道就能确认笔上真的出声。
  排查看 `logcat -s TtsEngine:V`：每句 `chunk#N done: … -> …ms`，收尾
  `stream done: … fed N frames, played N (Ns: X s speech + Y s padding)` —— **played == fed 才是真播完**，
  其中 `padding` 就是塞进时间轴的静音总量（听感上的停顿），一次三句话的回答应该是个位数秒；
  出现 `BUFFER TIMEOUT` / `underrun` 就说明音轨在空转 —— **`played 0` 不是日志误报**：
  2026-12-03 实测过，短回答（≤2.6 s）配上 192 KB 大缓冲时 AudioFlinger 会在 play() 后 ~600 ms
  把轨道摘掉，真的完全不出声；现在缓冲只留 1 s，句间间隙由 `TtsEngine.keepAlive` 补 60 ms 静音桥过去
  （根因与修法见 [device-TS500.md](device-TS500.md)）。量 HAL 真播了多久可以用
  `dumpsys media.audio_flinger | grep framesWritten` 前后差 ÷ 44100。

## 按键（203 = 菜单键）

- 默认是**一问一答**（2026-12-03 起 `call_mode` 默认 off：非流式网关下这个节奏最自然）：
  **长按 203 开始说，之后可以松手一直讲**，讲到停顿（`asr_vad_ms` 900 ms）自动转文字送 AI；
  说完再按一次 203（长短按都行）立刻送。正在播报/正在生成时**短按 203 = 打断**（连生成一起掐）。
- **长按 202 = 播报上一条回答**（播报中再按/短按 203 打断）。
- **通话模式**（勾上 `call_mode`）：长按 203 进入/退出，之后完全免按键，每句静音 `call_vad_ms` 600 ms 就送出；
  通话中短按 203 = 让它闭嘴。

- 麦克风常驻，但**不常驻推流**：`AsrLink.callFrame()` 本地分句，句子开了才上传，开句前发 `reset`、静音后发 `finish`。
  一路推流会让 ASR 服务端对着房间噪声自己切句，实测刷出一串「嗯」，AI 就开始跟自己聊天。
- **“直接开口打断”默认关闭**（`call_barge_ms=0`）：实测这支笔的麦克风在软件 AEC 之后仍然听见自己喇叭
  1000-4300 的电平，跟人对它说话一样响 —— 能让人插话的门限也一定会让它自己掐断自己。安静环境想试就把
  `call_barge_ms` 设成 600 左右，门限会跟着实测回声均值走（播报起播后 1 s 内不允许打断）。
- 播报中/播报后 2.5 s 不开句，180 s 没人说话自动挂断；
- **本地 VAD 一票否决**：自己没听见人说话（帧电平没过 `max(150, noiseFloor+120)`）时，服务端送来的
  `final`/`partial` 一律丢弃（`dropped phantom final`）。实测静音房间 2.3 s 就能被服务端切出一句「嗯」，
  接着就是一整轮 AI（含 MCP 记忆读取，20-30 s），笔上一直停在“正在思考…” —— 这就是“对话没反应/瞎答”的另一半原因。
`POST :8080/api/call {on:"1"|"0"|"toggle"|"interrupt"}`
  远程接听/挂断/打断。物理长按靠 keyd：它把 203 的整段按住镜像成带真实时间戳的 `KEYCODE_BACK`，
  App 侧 500 ms 判定（`LONG_PRESS_MS`）才会触发。`input keyevent --long` 注入不出真长按
  （该固件 down/up 只差 3 ms），要远程验证按键路径就注入带时长的：
  `app_process64 -Djava.class.path=/data/local/tmp/veyra/veyra-keys.jar /system/bin com.veyra.keys.Inject 4 900`
  （实测 `LONGPRESS fired pending=4` → `st_call=on`；`60 ms` 那次走的是短按打断，`st_call` 不变）。
- 调门限用的实测量在 `/api/metrics`：`st_call`、`call_level`、`call_floor`、`call_threshold`。

## 对话记录 / 「清空」到底清了什么

- Web 页的 **`清空对话记录（AI 上下文 + 笔上记录）`** 走 `POST /api/history_clear` →
  `WebServer.clearHistory()` → `AiClient.clearHistory()`，只清两份**本地副本**：
  `HISTORY`（AI 上下文，最近 20 轮）和 `LOG`（笔上对话记录，最近 100 轮；笔屏顶部下滑看到的是同一份）。
- **不调用任何 MCP 工具**：整个 App 里唯一发起 MCP 工具调用的地方是
  `AiClient.finishRound` 里的 `mcp.call(...)`（模型在回合中自己请求工具时）。所以 MCP 那侧的长期记忆
  （Nocturne / mcphub）不会因为点这个按钮被清掉 —— 要改它只能让模型调它的记忆工具，或在 MCP 侧操作。
- 按下去会先弹确认，正文里写清「会清掉 / 不会动」两栏；接口回执也带「MCP 记忆未动」。

## 排错：AI 页一直「正在思考…」

一条语音回合的正常日志链（`adb logcat -v time | grep -E "AsrLink|AiClient|CoreService|VeyraGw"`）：

```
AsrLink : capture open vadMs=1100 source=mic          # 按下 203，麦克风开了
AsrLink : http asr (utterance) 1968ms -> <识别文本>     # ASR 回来了
CoreService: asr final -> page=2 codex=false ...       # 路由：第②页交给 AI
AiClient: asking depth=0 /chat/completions msgs=40 tools=119 bytes=78675 stream=true
AiClient: response headers 200 after 4649 ms           # 端点开始回话
AiClient: round depth=0 finish=stop text=26 reasoning=0 tools=119 calls=0 effort=high
```

- 有 `asking` 但没有 `response headers` → 请求发出去了、端点/网络没回应：现在最多等 **90 s** 读超时
  （整轮 180 s `callTimeout`）就会变成红色错误，不再挂 5 分钟。
  旧版 `readTimeout=300s` + 连接池不过期，是「一直正在思考、后台却没收到请求」的根因：
  笔在 NAT/透明代理后面，空闲 TLS 会被悄悄掐掉（hub 那条链路同一时刻就报过
  `SSLException: Read error … Software caused connection abort`），写进这种半死连接的请求没人应答。
  现在空闲连接 **45 s** 就淘汰，不会复用一条已死的。
- **没有 `asking`** → 请求根本没发出：要么识别为空（AsrLink 直接跳过 whisper，界面会显示
  「识别中…（还没发给 AI）」而不是「正在思考」，然后弹「没听到什么」），要么停在第③页（草稿等「发送」）。
- 界面文案现在会区分：**「识别中…（还没发给 AI）」** = 还在等 ASR；**「正在思考…」** = 请求真的在飞。
- 变慢的另一半原因是上下文本身：`msgs=40 bytes=78675` 是 20 轮历史 + 119 个工具 schema。
  Web 页「清空对话记录（AI 上下文 + 笔上记录）」能把它瘦下来（不碰 MCP 记忆），首 token 明显变快。
- 静默房间会被 whisper 编出句子（实测「BOSS发飙，二话不说，拽起小迪就往外跑。他。」），
  然后这句话真的会去问 AI —— 觉得回答莫名其妙时先看 `http asr` 那行的文本是什么。

## AI 思考强度 / MCP 排错

- **思考强度**（`ai_reasoning`）：Web 页 AI 卡片下拉，`跟随模型 / 无思考 / 极简 / 低 / 中 / 高 / 极高`；
  `chat` 协议发 `reasoning_effort`、`responses` 协议发 `reasoning.effort`。实测“无思考”把
  `reasoning_content` 压到 0，也不会再出现“只有思考、没有正文”。
- **回答边收边显示**：`AiClient.readBody()` 逐行读 SSE，第一个 delta 就送进笔屏与 TTS（以前是 `body().string()`
  全量缓冲，整段生成期间笔上一直停在“正在思考…”）。没有正文时思考行第二行显示当前阶段
  （`准备 MCP 工具…` / `调用工具 X…` / `模型在推理…`），SSE 静默 90 s 直接报错，不会无限等。
- **MCP 不再拖慢每一轮**：`tools/list` 目录缓存 10 分钟（改配置即失效）、目录单独短超时 + 12 s 总预算，
  下发给模型的工具描述截到 300 字（mcphub 67 个工具 = 77 KB，光描述 35 KB 全要 prefill）。实测同一端点
  无工具回答的**首字延迟 8.8 s → 0.9 s**，细节见 [docs/device-TS500.md](device-TS500.md)。
- **记忆预读 `mem_prefetch`（默认开）**：开机 / 存配置时后台读一次 Nocturne 的 `system://boot` +
  `core://my_user`（`MemoryPrefetch`，TTL 10 min），结果贴进系统提示，并且**这一轮不发 `read_memory`**
  （search/create/update/alias 照旧）。身份与「我之前说过什么」类问题因此不用绕 MCP 轮次：
  实测「我之前跟你说过我在做什么项目？」21 s → **6.7 s**，答案内容不变。真被调用也不走网络
  （`MemoryPrefetch.cachedFor`）。手动重读：`POST :8080/api/memory_prefetch`，页面 MCP 卡里有按钮，
  状态页显示「记忆预读（上次读取 · 字数）」。
- **播报垫话 `ai_fillers`（默认开）**：工具一开始跑，就按要调的工具组挑一句短的（memory「我想想之前的事。」/
  hefeng「看下天气。」/ tavily「搜一下。」/ onessh「连上机器看看。」…，第二轮用「还在查。」一类），
  连着两轮不重样、每回合最多两句；正式答案 `beginStream()` 时会把它替换掉，所以句子都 ≤10 字。
  存在的理由：一轮 MCP 要 10-20 s，而答案文本要等最后一轮才有 —— 没有垫话时笔在头 15 s 里完全没动静，
  听起来就像「按了没反应」。实测问天气：第 3 s 出声「看下天气。」，第 12 s 开始念正文。
- **播报前的口语化 `Speech.say()`**（2026-12-17）：只有送给 TTS 的那份文本会改，笔屏 / 对话记录里还是原文。
  规则由 `tools/speech-check.py` 锁住（17 个用例，`./build.sh` 会跑）：
  `3.5`→`3点5`、`-3~1℃`→`零下3度到1度`（两头各带一个「度」，用户要求的说法）、`℃`→`度`、`85%`→`百分之85`、
  `5mm`→`5毫米`、`180MB/s`→`180兆每秒`、
  `12/17`→`12月17日`（`13/9` 这种不像日期的不动）、`16/9`/`3/4`→`16比9`/`3比4`、
  `10:30`→`10点30分`、`2026-12-16`→`2026年12月16日`、`4-5级`→`4到5级`、`2-3 元`→`2到3元`（`5-3=2` 保持不动）、
  `4.4.138`→`4点4点138`、markdown 的 `- 3 个` 列表符号不会被当成负号。
  另一起根因：**切句器以前把两个数字之间的 `.` 当句号**，所以「气温3.5度」被切成「气温3」+「5度」两段分别合成，
  听着就是小数读不对。`TtsEngine.boundary()` 现在统一判句末（CoreService 的流式切句也用同一个），
  并且缓冲区末尾的 `.` 不当句末（等下一个 token 再定）。
- **AI 试问**（`POST :8080/api/ask`，页面上的“AI 试问”输入框）：走真实 MCP，不带语音历史、
  不写入对话历史、不 TTS 播报，返回正文 + 真正执行过的工具名 + 耗时。
- 工具没被调用的排查顺序：`/api/test/mcp`（有没有目录）→ “AI 试问”（有没有 `tools`）→
  `logcat -s AiClient:V` 里的 `round depth=… calls=…` 与 `tool <name> args=…`。

- **设置页字段全空 ≠ 配置丢了**（2026-11-08 实测）：整个页面是一段内联 `<script>`，一个语法错就够
  （那次的元凶是 `async async function callSet`，还有一处 `echoTest` 漏了 `async`）—— 浏览器在解析阶段
  就抛错，`load()` 根本没跑，于是 ASR/TTS/AI/MCP 全空，看着像被清空了。`./build.sh` 现在会跑
  `tools/js-check.py`（有 node 就 `node --check`），装机后远程自检：
  `BASE=http://127.0.0.1:18080 node tools/web-smoke.mjs --live`（无头跑页面脚本 + 真实 `/api/config`，
  打印 34 个字段的回填值和 MCP 行数）。
- **改页面布局必跑 `tools/page-check.js`**（2026-12-16）：web-smoke 用的是假 DOM，元素取不到会自动造一个，
  所以「某个 `<input>` 的 id 被 sed 掉了」这种它看不出来 —— 而真浏览器里 `load()` 会在那里抛异常，
  后面的字段（MCP 列表、指标格子）全都填不上，看着又像配置被清空。`page-check.js` 用 jsdom 跑**真实 HTML**，
  断言 34 个字段都绑定、标签页能切、指标格子有东西、`save()` 一个字段都不丢；`./build.sh` 里装了 jsdom 就跑
  （CI 会装，装不上自动跳过）。同一天还顺手修了 `!!v`：`/api/config` 的开关回的是 JSON 布尔，
  但 POST 回来的是 `"0"`/`"1"` 字符串，`"0"` 是 truthy ⇒ 关着的开关会显示成打开，现在统一走 `on()`。
  根因与踩坑记录见 [docs/device-TS500.md](device-TS500.md) 的“当前开发态”一节。

