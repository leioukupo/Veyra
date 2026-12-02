# tools/ — 笔端 root 侧配套（按键守护 + 安装 + 构建检查）

## 为什么需要按键守护（keyd）

实测 TS500 的三个事实决定了按键方案：

1. `adc-keys`（`/dev/input/event2`）的 keybit 是 **{114, 115, 202, 203}**
   （`cat /sys/class/input/event2/device/capabilities/key` = `c00 0 c000000000000 0`），
   即主键=202、menu 键=203（DT 声明值原样上报，厂商文档里的 242/243 只是保险）。
2. 框架**没有为这个设备应用任何 keylayout 映射**：注入 202/203/114 任一原始码，
   窗口收到的都是 `KEYCODE_UNKNOWN(0)`（`dispatchKeyEvent` 实测）。原因是 EventHub 只给
   「像键盘」的设备加载 kl（`getDeviceType()` 要求声明过 alpha 键或
   `KEY_HOME(102)/KEY_BACK(158)/KEY_MENU(139)/KEY_SEARCH(217)`），adc-keys 只声明
   {114,115,202,203} → 判为 UNKNOWN → **不加载任何 kl**，evdev 码原样上传
   （`dumpsys input` 里 adc-keys 与 rk8xx_pwrkey 的 `KeyLayoutFile:` 都是空的）。
   所以改 kl 里的 `key 203 BACK` 并不会让 App 看到 BACK；kl 里的 `WAKE` 只对熄屏唤醒有用，保留。
3. **没有任何组件把主键(202) 翻译成 HOME**：厂商 `com.keyhold.Ts500Daemon`
   （`/system/etc/init/ts500sup.rc` 起的 32 位 app_process）现在只打开 `/dev/input/event1`
   （触摸屏，做全局侧滑 BACK），v8 已删除 keywatch(spen.key) 分支；框架也不映射 adc-keys。
   实测（2026-11-02）短按 202 焦点不变 = 死键，而 `input keyevent 3` 能正常回桌面
   → HOME 注入通路可用，只是没人调用。另外 `KEYCODE_HOME` 会被 PhoneWindowManager 拦截，
   **永不投递给窗口**（所以它不会和 App 的长按判定打架）。
4. **音量键与开机键同样是死的**（2026-11-07 定位）：事实 2 对 adc-keys 的音量键(114/115)
   和 `rk8xx_pwrkey`（`/dev/input/event0`，`B: KEY` 只声明 116）一样成立 —— 114/115/116
   不是合法 AKEYCODE，进框架变成 UNKNOWN：音量键无反应、开机键不能锁屏。
   对照实验：`input keyevent 24`（框架注入的 `KEYCODE_VOLUME_UP`）音量立刻变，
   而 `sendevent /dev/input/event2 1 115 1` 一点不变 → 问题在映射层，不在 AudioService。

因此长按语义只能在 root 侧完成：`KeyDaemon` 直接读 evdev，把长按翻译成能投递给窗口的键。

## 组成

| 文件 | 作用 |
|---|---|
| `src/com/veyra/keys/KeyDaemon.java` | `--dev` 可重复（默认 `event2` + `event0`，每个节点一个读线程）；主键(202/242) 长按 ≥500ms → 注入 `KEYCODE_MENU`（按住期间的 down/up 用真实时刻），短按（<500ms）→ 注入 `KEYCODE_HOME` 保住原生桌面语义（`--no-home` 可关，`--home <code>` 可换键）；menu 键(203/243) → 整段镜像成 `KEYCODE_BACK`，长按阈值由 App 判定；音量键(114/115，兼容 +40 的 154/155) → 注入 `KEYCODE_VOLUME_DOWN/UP`：每次按下发一整对 DOWN/UP（adc-keys 不发 EV_REP），按住 400 ms 后每 130 ms 补一次（`--repeat <ms>`，`0`=不连发，`--no-volume` 可关）；电源键(event0 的 116) → 注入 `KEYCODE_POWER`，短按锁屏、再按唤醒、长按出电源菜单（`--no-power` 可关） |
| `src/com/veyra/keys/Inject.java` | `InputManager.injectInputEvent`（反射），`app_process` 下 root 可直接调用；也是手工注入工具：`Inject <keycode> [holdMs]` |
| `keyd-loop.sh` | 守护循环（崩溃 2s 重启 + pidfile + 日志），由 init 启动；参数 1 = adc-keys 节点，其余 = 额外节点，**都不传时默认 `event2 + event0`**（音量键与电源键都靠它）。⚠ mksh 在 `$#`=0 时执行 `shift` 会直接退出脚本（POSIX 行为；2026-11-07 踩过：keyd 起不来、init 一直停在 `restarting`），所以只能写 `if [ $# -gt 0 ]; then shift; fi` |
| `veyra.rc` | 装到 `/system/etc/init/veyra.rc`：`service veyra_keyd … class core user root seclabel u:r:su:s0`，init 负责开机自启与死亡重起 |
| `service.d-veyra.sh` | 装到 `/data/adb/service.d/veyra.sh`：开机把 `Capture MIC Path` 复位成 Main Mic（`tinymix 1 1`）；仅当 `/system/etc/init/veyra.rc` 缺失时兜底启动 keyd |
| `keyd-ctl.sh` | `start|stop|status`（优先走 `setprop ctl.start/stop veyra_keyd`，否则回退 setsid + pidfile） |
| `adc-keys.kl` | 保留的 kl（202/203/242/243 全部 `HOME/BACK + WAKE`，114/115 音量不变）；只是给唤醒与将来可能的固件改动兜底，keycode 映射实际不生效 |
| `frpc.toml` | PassNAT 生成的 frpc 配置：`127.0.0.1:5555`（adbd）+ `127.0.0.1:8080`（Web 页）两条 tcp 代理，服务器 `203.0.113.10:8500`；**改它之前先看下面“网页端编辑”一节** |
| `frpc-loop.sh` | 守护循环（5 s 一轮）：拉起 frpc（退出 3 s 重启）；`:5555` 不 LISTEN 就 `ctl.restart adbd`（60 s 节流）；**Web↔root 配置桥**（导出 `frpc.view.toml`/`frpc.status`，收 `frpc.pending.toml`，`frpc verify` 通过才应用，旧配置存 `frpc.toml.bak`，新配置让 frpc 秒退就自动回滚）；日志 `frpc.log`（>256 KB 轮转） |
| `frpc.rc` | 装到 `/system/etc/init/frpc.rc`：`service veyra_frp … class main user root seclabel u:r:su:s0`（init 开机自启 + 死亡重起），并在 `on boot` 补 `persist.adb.tcp.port`/`service.adb.tcp.port` |
| `frpc-ctl.sh` | `start|stop` + 状态打印（init.svc / loop pid / frpc pid / adbd / :5555 / 到 frps 的 ESTABLISHED / 日志尾） |
| `install-frpc.sh` | 幂等一键：按下表 ABI 取 frp（缓存 `build/frpc/`、arm64 固定 SHA-256）→ push frpc/脚本/配置 → 写 frpc.rc → 保证 5555 → 立即拉起 → 打印状态 |
| `install-device.sh` | 幂等一键：推 jar/脚本、写 kl、写 veyra.rc、写 service.d、appops/deviceidle、set-home、拉起 keyd |
| `build-keys.sh` | `javac → d8` 出 `build/keyd/veyra-keys.jar`（无 APK 依赖，跑在 app_process 上） |
| `src/com/veyra/keys/Play.java` | 裸 PCM 播放工具（诊断用）：root `app_process64` 下走 `AudioTrack`，即与 App TTS 完全相同的通路，用来证明喇叭出声、并让笔的麦克风听到一段真实语音再喂给 ASR。用法 `Play <raw-pcm> [rate] [ch]`（默认 24000 / 1，s16le，无 WAV 头）。⚠ 必须用 `AudioAttributes` 构造器：本机 `new AudioTrack(STREAM_MUSIC, …)` 老构造器虽然能打开 HAL 输出流（logcat 有 `start_output_stream`/`set route 0`），但 mixer 不消费缓冲（`getPlaybackHeadPosition()` 恒为 0）= 完全不出声（2026-11-03 实测） |
| `api-check.py` | `build.sh` 的 dex 层检查：抓 JDK-only API（如 `String.isEmpty`）泄漏进 API 27 运行时 |

**为什么不用 Magisk service.d 起守护**：service.d 脚本是 init 的一个 service，脚本返回后
init 会连带杀掉它启动的进程组；实测开机启动的 keyd 会在此被 `SIGTERM`。必须走 init `.rc`。

## 装到笔上 / 控制

```bash
./tools/build-keys.sh          # 只在改了 java 后需要
./tools/install-device.sh      # 幂等；改代码后重跑即可（会推新 jar 并重启 keyd）
adb shell /data/local/tmp/veyra/keyd-ctl.sh          # 状态（含 init.svc.veyra_keyd）
adb shell 'setprop ctl.restart veyra_keyd'           # 重启守护（**push 新 jar 后必须做**，
                                                     #  否则 init 服务还在跑内存里的旧 jar）
adb shell 'tail -f /data/local/tmp/veyra/keyd.log'   # 事件与注入日志
```

设备侧文件：`/data/local/tmp/veyra/{veyra-keys.jar,keyd-loop.sh,keyd-ctl.sh,veyra.rc,keyd.log,keyd.pid,oat/}`。

## 远程访问（PassNAT frp 隧道）+ 网页密码

笔换网络/出门后 LAN 里就摸不到了，frpc 把两条本地端口挂到 PassNAT 的 frps
（`203.0.113.10:8500`）：**`127.0.0.1:5555` = adbd**、**`127.0.0.1:8080` = Web 页**。
公网 `IP:端口` 由 PassNAT 按代理名分配（实测同一代理名重启后端口不变，例如 adb 一直是
`203.0.113.10:12993`），具体值只能看它的面板。frp 0.7x 默认 `transport.tls.enable=true`
= 隧道本身是 TLS；**tcp 代理没有密码概念，所以 8080 一映射出去就必须给 Web 页设密码**。

```bash
./tools/install-frpc.sh                     # 幂等；换网络后用隧道 serial 跑也行（adb connect 后）
adb shell /data/local/tmp/veyra/frpc-ctl.sh # init.svc.veyra_frp / frpc pid / :5555 / 到 frps 的连接
adb shell 'setprop ctl.restart veyra_frp'   # 重启隧道（改配置后，隧道会瞬断，公网端口不变）
adb shell 'tail -30 /data/local/tmp/veyra/frpc.log'   # login / start proxy success / config applied
```

### 网页密码（HTTP Basic）

Web 页设置里多一个“访问密码”（`POST /api/config` 的 `web_pass`）：**留空 = 不鉴权**（只适合纯内网），
非空 = 每个请求都要 `Authorization: Basic`，用户名固定 **`veyra`**。鉴权在 `WebServer`
的 route 之前，`/`、`/api/*` 全挡（实测无凭据 `401 + WWW-Authenticate: Basic realm="Veyra TS500"`，
带凭据 `200`）。

**密钥只给登录过的人看**：`GET /api/config` 里的 `ai_key` / `web_pass` / MCP 令牌只在请求带了正确用户名+密码时
回明文；没带凭据时回 `********`，并附 `ai_key_set` / `ai_key_masked`（`web_pass_*` 同理）让页面解释状态。
也就是说**就算没设密码（不鉴权），公网也抓不到 AI Key**。页面上这两个框此时显示 `********`，
保存时把它原样回传 = 保持原值不动（服务端跳过），**清空并保存 = 真的删除**（`ai_key` 清空 = 不发鉴权头，
`web_pass` 清空 = 关闭鉴权）；“拉取模型”带 `********` 时服务端自动换成保存的真 Key。

```bash
# 带凭据 -> ai_key 明文；不带凭据（且未设密码）-> "ai_key":"********","ai_key_masked":true
curl -u veyra:密码 http://<公网IP>:<8080映射端口>/api/config
```

### MCP 端点的 Bearer 令牌

MCP 端点一般是 Bearer 认证，所以每个 MCP 服务多了一个 **`token`** 字段（页面上“Bearer token”框）。
非空时笔上对这台 MCP 的**每个**请求都带 `Authorization: Bearer <token>` —— 包括 `initialize`、
`notifications/initialized`、`tools/list`、`tools/call`，以及会话失效后的重新握手（`McpClient.post()`
一处统一加，不会漏某个方法）。若 `headers`（JSON 或 `K:v;K:v`）里显式写了 `Authorization`，
**以 headers 为准**，便于 OAuth/API-key 这类非 Bearer 方案。

令牌按密钥处理：`GET /api/config` 未鉴权时 `mcp_servers[i].token` 与 `headers` 里的 `Authorization`
都回 `********`；`POST /api/config` 收到 `********` 会按 url+name（找不到再按位置）从旧配置里把真值
填回来，所以未登录时保存页面不会把令牌擦掉。占位符 `********` 永远不会被发出去（`post()` 里挡）。

**先握手再调用**：`rpc()` 发现该 url 还没有会话时，先跑 `initialize` + `notifications/initialized`
拿到 `Mcp-Session-Id`，之后的 `tools/list` / `tools/call` 都带上它。像 mcphub 这类严格实现会直接以
`HTTP 400 {"code":-32000,"message":"Bad Request: No valid session ID provided"}` 拒掉未握手的请求
（实测踩过）。服务器不带会话头（stateless）时记一个空标记，避免每次调用都重新 initialize；
会话失效（错误里含 `session` 或 `-32000`）会自动重握手一次再重试。

```bash
# 验证笔上到底发了什么头：笔上起个监听，再点页面上的“单独测”或 POST /api/test/mcp
adb shell "sleep 40 | toybox nc -l -p 19101 >/data/local/tmp/cap.txt 2>&1" &
adb shell "cat /data/local/tmp/cap.txt"     # 期望看到 Authorization: Bearer …
```

忘记密码（笔在异地时仍可靠 adb 隧道恢复，adb 隧道只受 frp 保护、不受这个密码影响）：

```bash
adb shell 'sed -i "s|<string name=\"web_pass\">.*</string>|<string name=\"web_pass\"></string>|" \
  /data/data/com.veyra.pen/shared_prefs/veyra.xml'
adb shell 'am force-stop com.veyra.pen'     # home 应用，会被自动拉起并重新读密码
```

### 网页端编辑 frp 配置（`/api/frpc`）

页面上“远程访问（PassNAT frp 隧道）”卡片能直接读/写笔上的 `frpc.toml`。app 是
`untrusted_app`，既读不到 `/data/local/tmp`，也不该直接改活动配置，所以走 root 侧文件桥：

| 文件（`/data/data/com.veyra.pen/files/frp/`） | 方向 | 作用 |
|---|---|---|
| `frpc.view.toml` | root → app | 当前生效配置的镜像（0666），页面显示它 |
| `frpc.status` | root → app | `key=value` 状态：`at` 心跳、`live_sha`、`version`、`proxies`、`ports`、`applied_at`、`err` |
| `frpc.pending.toml` | app → root | 页面提交的候选配置（`rename` 落盘）；root 一轮 sha 稳定后处理 |

root 侧（`frpc-loop.sh`）把关：**`frpc verify` 通过才替换** `frpc.toml` 并重启隧道（≤10 s），
旧配置转 `frpc.toml.bak`，新配置让 frpc 15 s 内非零退出就**自动回滚**；缺 `localPort = 5555`
的候选直接拒绝（app 侧 + root 侧各挡一次），防止把远程 adb 一起断掉 —— 真要删就在配置里加一行
`# veyra-allow-no-adb`。校验失败时页面 `frpc_err` 显示原因（实测：未知字段
`transport.this_key_does_not_exist` 被 `frpc verify` 挡下，`live_sha` 不变、隧道不动）。

改 `tools/frpc.toml` 走 `install-frpc.sh`（同样先 `frpc verify`，失败就不动笔上的文件），
两条路最终都落到同一个文件。


## 不碰硬件的自测

```bash
# 模拟一次 900ms 的主键长按（应看到 App 判定长按 → 正在聆听=立即收尾 / 播报中=打断 / 空闲=重播）
adb shell 'app_process64 -Djava.class.path=/data/local/tmp/veyra/veyra-keys.jar \
  /system/bin com.veyra.keys.KeyDaemon --feed 900'
# 模拟 900ms 的 menu 键长按（应进入聆听）
adb shell '… KeyDaemon --feed-menu 900'
# 直接注入任意键（如 MENU / SEARCH）
adb shell 'app_process64 -Djava.class.path=… com.veyra.keys.Inject 82 900'

# 播一段裸 PCM（24k mono s16le，比如 /ws/tts 的响应）：走 AudioTrack，与 App TTS 同一条通路
adb push reply.raw /data/local/tmp/veyra/
adb shell 'app_process64 -Djava.class.path=/data/local/tmp/veyra/veyra-keys.jar \
  /system/bin com.veyra.keys.Play /data/local/tmp/veyra/reply.raw 24000 1'
#   输出 `done in 3373 ms, head=2995 ms` 即真的在播（head 随音频推进）；
#   若出现 `playback stalled at 0 ms` 说明输出流卡死（多半是构造器/通路问题），不出声
# 配合笔的录音自检：播放的同时 `POST :8080/api/audio_test`，rms / nonsilent_pct 会明显上升
```

模拟真实物理按键（等价于手指按下，走内核 evdev → 框架）：

> 原始码只能写驱动**声明过**的 202/203/114/115（见 `/proc/bus/input/devices` 里 adc-keys 的 `B: KEY=`）；
> 写 `getevent` 实际看到的 242/243 会被内核丢掉（实测 2026-11-04：另一个 evdev 读者收不到任何事件）。

```bash
# menu 键(203) 长按 1.2s：进聆听（松手不结束，等静音 asr_vad_ms 收尾）
# 主键(202) 长按一次：正在聆听→立即收尾；空闲→重播上一条（松手继续播）；播报中→打断
adb shell 'sendevent /dev/input/event2 1 203 1; sendevent /dev/input/event2 0 0 0; \
           sleep 1.2; sendevent /dev/input/event2 1 203 0; sendevent /dev/input/event2 0 0 0'

# 短按（<500ms）验证原生语义：202 → HOME（焦点回桌面），203 → BACK（在别的 App 里返回）
adb shell 'sendevent /dev/input/event2 1 202 1; sendevent /dev/input/event2 0 0 0; \
           sleep 0.3; sendevent /dev/input/event2 1 202 0; sendevent /dev/input/event2 0 0 0'
# 期望 keyd 日志：`main tap 399ms -> HOME` / `menu release -> BACK up after 440ms`

# 音量键：115=音量+ / 114=音量-（keyd 注入真 KEYCODE_VOLUME_UP/DOWN）
adb shell 'sendevent /dev/input/event2 1 115 1; sendevent /dev/input/event2 0 0 0; \
           sleep 0.3; sendevent /dev/input/event2 1 115 0; sendevent /dev/input/event2 0 0 0'
adb shell "dumpsys audio | grep -A4 'STREAM_MUSIC:' | grep 'Current:'"
# 实测 2026-11-07：按一下 9→11（本机每键 ±2 级），按住 1.2 s 一路顶到 15（连发生效）

# 开机键：event0 的 116 → KEYCODE_POWER
adb shell 'sendevent /dev/input/event0 1 116 1; sendevent /dev/input/event0 0 0 0; \
           sleep 0.35; sendevent /dev/input/event0 1 116 0; sendevent /dev/input/event0 0 0 0'
adb shell "dumpsys power | grep mWakefulness="
# 实测 2026-11-07：Awake → Asleep（`mAwake=false`），再按一次回 Awake；
# keyd 日志：`power press -> POWER down` / `POWER up after 471ms`
```
注意：只能注入 keybit 里声明过的 code（114/115/202/203），其它 code 会被内核丢弃。
