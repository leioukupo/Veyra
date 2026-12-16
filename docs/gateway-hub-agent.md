# ⚠️ 已停用（2026-12-16）

笔端不再连 hub：`GatewayClient`（WSS）、第③页 Codex UI、`/api/codex*`、`/api/hub/*` 与
`gateway_base / gateway_token / gateway_agent` 三个配置项已从 App 移除（这条通路长期连不上——
`hub.20010327.xyz` 没有 DNS 记录——而真正在用的是「AI + MCP 工具」）。
下面的内容保留给 `gateway/` 服务端本身：要复活这条通路就照它重新接，不想要就把仓库里的 `gateway/`
整目录删掉。
# Codex 通路：hub + agent（Beszel 式重构）

把原来「笔 ↔ 单进程 gateway」拆成 **一个 hub + N 个 agent**：hub 部署在云服务器上，
笔只连云 hub；有 codex 的机器（家里 2080ti、公司机、笔记本）跑 agent **反连** hub。
参照 [beszel](https://github.com/henrygd/beszel) 的 hub/agent 架构与鉴权思路。

## 1. 为什么这么拆

| 之前的单进程 gateway | 现在 |
|---|---|
| 笔直连宿主机 `192.168.31.88:8765` —— 家宽没有公网入口，笔在外面就连不上 | 笔连**云 hub**（公网域名/IP，可 wss）；家里机器只需**出站**连接 |
| 一台宿主机 = 一个 codex 工作目录 | 一个 hub 挂多台 agent（不同机器 / 不同 repo），笔上点一下切机器 |
| 谁都能连 gateway = 谁都能驱动 codex | 双向令牌握手 + agent 身份钉定 + 可选 pen_token + 可选 TLS |
| 进程崩了笔只看到红灯 | hub 常开，agent 掉线自动重连（1→30 s 退避），hub 状态页看得见整个 fleet |

对应 Beszel 的做法：agent 主动外连 hub（`/ws/agent`）、token 配对 + 挑战应答、
hub 维护 agent 注册表（beszel 用 PocketBase，这里用 `hub_state.json`）、
hub→agent 的请求带 id 并有超时（beszel 的 request manager）、hub 有实时状态页。

## 2. 拓扑

```
   手写笔 (com.veyra.pen)
      │  ws/wss  gateway_base = 云 hub 地址        （唯一需要被入站访问的组件）
      ▼
  ┌──────────── hub.py  (云服务器, :8765) ────────────┐
  │ agent 注册表 hub_state.json / 路由 / busy / 事件环 │
  │ GET /  状态页   GET /health   GET /api/agents     │
  └───▲───────────────────▲───────────────────▲──────┘
      │ /ws/agent 反连     │                   │
   agent.py            agent.py            agent.py
   家里 2080ti          公司机              笔记本
   codex + /root/Veyra  codex + 别的 repo
```

文件（都在 `gateway/`）：

| 文件 | 角色 |
|---|---|
| `hub.py` | hub：笔端 WS、agent WS、注册表、路由、HTTP 状态页 |
| `agent.py` | agent：反连 hub、持有 codex、跑 run/停止/新会话（协议里保留 approve/deny，但整条车队默认完全访问，见 §3.1）、上报状态；启动时锁 `agent.pid`（一个安装目录只允许一个 agent，见 §4.2） |
| `codex_core.py` | codex 集成（`app-server` 优先，`exec --json` 回退）——agent 与旧 gw 共用 |
| `veyra_net.py` | 共用件：配置、日志、id-keyed RPC、令牌握手、退避、endpoint 解析 |
| `codex_sessions.py` | agent 侧：列出 / 展开这台机器上 codex 自己的会话记录，并把归档、删除真正作用在那台机器的文件上 |
| `hub.config` / `agent.config` | 两侧配置 |
| `hub_state.json` | hub 的持久状态：agent_token、已钉定的 agent、最后已知信息 |
| `deploy/install-hub.sh` `install-agent.sh` `install-agent.ps1` `agent.config.template` `*.service` `Dockerfile` `docker-compose.yml` `nginx-hub.conf`、`../.dockerignore` | 云/机器部署件（agent 脚本也从 hub 的 `/install-agent.*` 下发） |
| `hatest.py` `selftest.py` `fake_codex.py` | 验收（假 codex，75 项）与真机烟测 |
| `gw.py` | 旧单进程形态（保留作回退，已改为复用 `codex_core`） |

## 3. 协议

### 3.1 笔 ↔ hub（对旧 gateway 向后兼容）

```
pen → hub : hello{token?,agent?} | select{agent} | run{text}
            | approve{id} | deny{id} | stop | reset
            | sessions{limit} | session{id, skip, max_msgs}   # skip<0 = 最后一段
            | session_archive{key} | session_del{key}
hub → pen : hello_ok{codex,mode,agent,agents[],pending[]}
            | agents{agents[],pending[],agent}
            | state{s,agent} | chunk{kind:thought|message|tool, text, agent}
            | approval{id,prompt,agent} | final{text,agent} | error{message,agent}
            | sessions{sessions[],roots} | session{session{…,skip,count,total,has_more}}
            | session_op{op,key,ok,error,agent}
```

- `agents[]` = `{name, online, busy, codex, mode, workdir, host, seen_s, id, pinned}`；
  `pending[]` = 带对了 `agent_token` 但还没批准的机器（`{id,name,host,workdir,codex,seen_s}`）。
- 每条 `agents`/`state` 都带 `agent` = **这条连接**当前驱动的机器名（两台笔可以各驱动一台），
  笔上的 chips 高亮、会话列表读的是哪台机器，都跟着它走。
- `sessions{limit}` / `session{id, skip, max_msgs}` 是只读查询：hub 转给路由的 agent，对方读
  `~/.codex/sessions`（或 `codex_home`）并用 `sessions` / `session` 事件回。
  **长会话按窗口读**：一次最多 400 条（笔上默认 60），回包带 `skip / count / total / has_before / has_more`。
  **`skip < 0` 表示「取最后 `max_msgs` 条」**（agent 用环形缓冲，仍然单遍扫描），打开会话就该用它——
  聊天从最新一段读起；回包里的 `skip` 是绝对下标，界面立刻能写「已显示 1545-1604 / 共 1604 条」。
  之后**往上滑**要更早的窗（`skip = 已显示第一条 - 窗口大小`），只有会话在期间又变长时才往下补（`skip = 末尾`）。
  每边给的都是整窗，**可能和已显示区间重叠**，客户端要按索引裁切（只接没显示过的部分），
  首尾直接相连就会出现 `m0..m3,m1..m8` 这种重复。标题取第一条 user 消息（`first_user`），不随窗口移动。
- `session_archive{key}` / `session_del{key}` 让那台机器自己动文件：归档 = 移到
  `archived_sessions/`（保留日期子路径，仍可列出并标 `archived`），删除 = 直接删掉，
  **不可恢复**。结果用 `session_op{op,key,ok,error,agent}` 回执；`key` 必须是该目录内的
  rollout 文件名（越界路径 agent 直接拒）。
- `select{agent}` 之后该笔的所有 run 都路由到这台 agent；`gateway_agent` 会被记住，
  重连时 hello 里带上，落回同一台机器。留空 = hub 挑一台空闲的。
- 审批 id 被 hub 加命名空间：`<agent前8位>#<codex 原始 id>`，多台 agent 同时审批不会串。
- **车队默认完全访问**：`agent.py` 与 `agent.config.template` 里 `sandbox=danger-full-access`、
  `approval=never`（`codex_core.py` 的 `thread/start` 与 exec 回退都按这两个值起 codex）。
  因此**笔上没有批准/拒绝按钮**：真收到 `approval` 就说明那台机器没开完全访问，笔直接
  `deny` 掉（不让回合挂在那儿），并在 Codex 页写清楚去把该机 `~/.codex/config.toml` 设成
  `sandbox_mode = "danger-full-access"` + `approval_policy = "never"`。approve/deny 帧留着
  是给别的客户端/回退用的，`hatest.py` 里也照样验。
- 一个 hub 可挂多路笔连接；每台 agent 的 busy 独立，busy 时第二次 run 直接返回
  `error{busy: <agent> is already running}`。

### 3.2 hub ↔ agent（agent 永远主动外连）

```
agent → hub : 连接 ws://hub:8765/ws/agent
hub → agent : challenge{nonce, hub_mac}
agent → hub : auth{agent_id, name, mac, info}      （mac = HMAC(agent_token, "agent\n"+nonce+agent_id)）
hub → agent : auth_ok{agent_id} | auth_pending{agent_id,message} | auth_error{message}
agent → hub : status{name,host,workdir,codex,mode,busy,load1,disk_free_gb} | event{event:{…}} | pong | ack{id,ok,error}
hub → agent : run{text,id} | approve{approval_id,id} | deny{id} | stop{id}
                  | reset{id} | ping{want_status}
                  | sessions_req{limit,workdir} | session_req{session,max_msgs,skip}
                  | session_archive_req{key} | session_del_req{key}
```

- **令牌永不上线**：hub 发随机 nonce，两侧各自算 HMAC 证明知道 `agent_token`；
  假 hub 会被 agent 拒（不 auth），错 token 的 agent 会被 hub 拒。
- `agent.id`（`agent.id` 文件，首启生成）是 agent 的身份；hub 首次见到时按
  `allow_new_agents=1` 自动**钉定**（TOFU，写进 `hub_state.json` 的 `pinned`），
  之后可把 `allow_new_agents=0` 锁死机器名单。
- hub→agent 的每条命令带 id，agent 回 `ack{id,ok,error}`，hub 侧超时 15–20 s（不会静默丢）。
- hub 每 `heartbeat_s`(10 s) ping 一次；`agent_stale_s`(45 s) 没任何帧就判定掉线。

### 3.3 HTTP（hub）

| 路径 | 说明 |
|---|---|
| `GET /` | 状态页：agent 列表（在线/busy/离线、workdir、codex 版本、最后上报）+ 最近事件，2 s 自刷新。**批准 / 移出名单 / 删除记录都在页里就地执行**（fetch 后重绘，不跳走）；在线机器也能「移出名单」（立刻踢线），离线机器三条都有；页面 URL 上的 `?token=` 会被带进每个动作请求 |
| `GET /health` | 无鉴权时只回 `{ok, role, online, auth}`；带令牌时回完整 fleet |
| `GET /api/agents` `/api/events` | 需 `?token=<pen_token>` 或 Basic（用户名随意）；`/api/agents` 还回 `pending`（待批准机器）与 `enrolment`（open / approval required） |
| `GET /api/pin?agent_id=<id 前缀或机器名>` | **批准**一台待批准的机器（加入名单，机器 ~12 s 内上线）；机器名重复时不会瞎猜，直接拒绝 |
| `GET /api/unpin?agent_id=` | 移出名单：立即断开它，但保留记录（列表里显示离线，可再批准） |
| `GET /api/pending_reject?agent_id=` | 忽略一次待批准请求（机器再连会重新出现） |
| `GET /api/forget?agent_id=` | 彻底删除机器记录；机器还在线时拒绝（先移出名单） |
| `GET /agent/manifest.json` | **agent 安装包清单**：每个文件 `sha256`+`bytes`；`agent.config` 标 `generated`（无固定哈希） |
| `GET /agent/<file>` | 下发 agent 运行文件，严格 allowlist（`agent.py`/`codex_core.py`/`veyra_net.py`/`fake_codex.py`/`codex_sessions.py`/`veyra-agent.service`）；`/agent/hub.config`、`..%2F` 一律 404 |
| `GET /agent/agent.config` | 按请求的 `Host` + `X-Forwarded-Proto` 现场生成 `hub=`，**`token=` 永远留空**（密钥不出 hub） |
| `GET /install-agent.sh` / `.ps1` | 一行安装脚本本体（Linux/macOS 与 Windows），**现场把 `HUB=` 那一行改成本次请求的地址**，所以 `curl <hub>/install-agent.sh \| bash` 不需要 `--hub`；manifest 里标 `generated`（没有固定 sha256） |

## 4. 部署

### 4.1 云 hub

```bash
# 把 gateway/ 目录放到云上（git clone / scp -r 都行），然后：
sudo ./deploy/install-hub.sh --port 8765
# 输出两行令牌：AGENT_TOKEN（写进每台 agent）、PEN_TOKEN（填到笔的网页）
# 装成 systemd 服务：systemctl status veyra-hub；日志 journalctl -u veyra-hub -f
```

- Docker：`cd deploy && docker compose up -d`（状态文件挂在卷里，`VEYRA_STATE` 已配好）。
  构建上下文是整个 `gateway/`，所以 `gateway/.dockerignore` 必须排除 `hub.config`/`*.id`/`*.log`
  —— 否则令牌会被 `COPY .` 打进镜像层（运行时是靠 bind mount 覆盖的，镜像里那份是漏的）。
- TLS：`hub.config` 里 `tls_cert/tls_key` 直接指向证书即可（hub 自带 TLS）；
  或按 `deploy/nginx-hub.conf` 用 nginx 终结 wss（`Upgrade` 头 + 长 `proxy_read_timeout`）。
  **公网 hub 一定要设 `pen_token`**，否则状态页/agent 列表对全网可见。
- 端口要放行：`ufw allow 8765/tcp`（或云安全组）。

#### 已落地（2026-12-02）：云server 上的 hub

| 项 | 值 |
|---|---|
| 机器 | `203.0.113.20`（Ubuntu 20.04，Docker 28.1.1 + compose v2.35） |
| 目录 | `/root/veyra-gateway/gateway/`（`hub.py`、`veyra_net.py`、`hub.config`(600)、`deploy/`） |
| 容器 | `veyra-hub`（`restart: unless-stopped`，healthcheck 打 `/health`），状态在卷 `deploy_hub-state` |
| 入口 | **`https://hub.example.com`**（443 → sni-router → 127.0.0.1:8445 → hub），TLS 由 1Panel openresty 终结；`8765` 只绑 `127.0.0.1`，UFW 的 8765 规则已撤 |
| 配置 | `agent_token` + `pen_token` 都在 `hub.config`；`allow_new_agents=0`（机器名单已钉死） |
| 已钉 agent | `pve-codex`（PVE 上的 codex LXC，`192.168.31.88`；`workdir=/root/Veyra`，codex 来自 VS Code server 扩展 `0.173.0-alpha.4.1`；装在 `/opt/veyra/gateway`，`systemctl status veyra-agent`） |
| 笔 | `gateway_base=https://hub.example.com` + `gateway_token` + `gateway_agent=pve-codex` + `dns_override=hub.example.com=203.0.113.20`（笔的手机热点用 fake-ip 劫持 DNS，见 §6） |
| agent | `gateway/agent.config` → `hub=wss://hub.example.com`（LE 链系统本来就信任，`tls_ca` 留空） |

运维：

```bash
cd /root/veyra-gateway/gateway/deploy
docker compose logs -f hub          # 或 docker logs -f veyra-hub
docker compose up -d --build        # 换代码后重建（配置在宿主机，不会丢令牌）
docker compose stop && <清 hub_state.json> && docker compose up -d   # 改注册表要先停，否则被回写
```

对着云端 hub 跑整套验收（agent 仍从本机反连，正好等于生产拓扑）：

```bash
# 生产 hub 钉死了 agent 名单（allow_new_agents=0），云端只跑「笔侧」冒烟集：
cd gateway && ./hatest.py --hub-url wss://hub.example.com --agent-token <AGENT_TOKEN> --pen-token <PEN_TOKEN> --smoke   # 10/10
./hatest.py                            # 本机全套（自建 hub + 2 个测试 agent）  75/75
./selftest.py --url wss://hub.example.com/ --token <PEN_TOKEN> "只用两个字回答：收到"
```

#### TLS 已落地（2026-12-02）：`https://hub.example.com`

不新签证书，直接复用 1Panel 已经在续期的泛域名 `*.example.com`：

| 层 | 位置 | 说明 |
|---|---|---|
| DNS | `hub.example.com A → 203.0.113.20` | 用户手工加（该机没有可用的 acme DNS API） |
| 443 | `/opt/stream-sni/nginx.conf`（容器 `sni-router`，host 网络） | `ssl_preread` 按 SNI 分流；已加 `hub.example.com → 127.0.0.1:8445` |
| TLS | `/opt/1panel/apps/openresty/openresty/conf/conf.d/hub.example.com.conf` | `listen 127.0.0.1:8445 ssl;`（**不带 http2**）+ `proxy_pass http://127.0.0.1:8765` + `Upgrade/Connection` + `proxy_read_timeout 3600s`；证书复用 `www/sites/mcp.example.com/ssl/{fullchain,privkey}.pem` |
| hub | `deploy/docker-compose.yml` → `"127.0.0.1:8765:8765"` | 明文端口只绑回环，公网只剩 443/TLS；UFW 的 8765 规则已删 |

为什么单独给一个 8445：nginx **不能在 HTTP/2 连接上做 WebSocket 升级**，而共享的 8443 监听带
`http2`（ALPN 会协商到 h2）→ hub 用只有 http/1.1 的监听口，任何客户端都能升级。

改这两处 nginx 配置要注意：`sni-router` 的 nginx.conf 是**单文件 bind mount**，编辑器换 inode 后
容器里仍是旧文件（改完要 `cd /opt/stream-sni && docker compose restart sni` 才会重新解析，
而容器内那份还是只读的）。openresty 用 `docker exec 1Panel-openresty-ZK7D sh -c 'openresty -t'` 验、
`openresty -s reload` 生效（全站都有 http2 deprecation warning，输出 16 KB，别整段读）。
重启 sni-router 会瞬断该机 **所有** 443 服务（OneSSH 网关自己也在上面）。

### 4.2 每台 codex 机器（agent）

**一行安装**：**在你要让 codex 改的那个仓库目录里跑**。没有本地 checkout 也行，运行文件与
`agent.config` 都从 hub 取并逐个校验 sha256。没有 `--workdir` —— 工作目录就是当前目录；
agent 自己的文件**装到探测到的 codex 同目录**（想固定位置才用 `--prefix <dir>`）。

```bash
# Linux / macOS（不用给 --hub：hub 下发脚本时把自己的地址注入进去）
cd /root/myrepo && curl -fsSL https://hub.example.com/install-agent.sh | \
  bash -s -- --token <AGENT_TOKEN>

# Windows（PowerShell 5.1+，不需要管理员；同样在目标仓库目录里跑）
iwr https://hub.example.com/install-agent.ps1 -UseBasicParsing -OutFile install-agent.ps1
.\install-agent.ps1 -Token <AGENT_TOKEN>
#   后台靠计划任务 VeyraAgent：AtLogOn + 每 5 分钟重复（IgnoreNew）→ 进程被杀也会回来；
#   实际动作是 wscript.exe //B <安装目录>\agent-hidden.vbs（**无控制台窗口**），它查一遍 WMI
#   确认没有同 config 的 python 在跑，再隐藏启动 agent-loop.cmd（崩了 5 s 后重启、输出进 agent.log）。
#   为什么绕这一层：交互式任务跑 cmd.exe 必然带控制台 —— 每 5 分钟重复触发就闪一个黑色命令行窗口
#   默认 S4U（「无论是否登录都运行」，不存密码）+ **AtStartup** 开机触发器，所以没登录也在跑：
#     S4U 挂在 **New-ScheduledTaskPrincipal -LogonType S4U** 上，再用 -Principal 交给 Register-ScheduledTask；
#     Register-ScheduledTask **本身没有 -LogonType**（写了就报「找不到与参数名称 'LogonType' 匹配的参数」、
#     整个注册被跳过），New-ScheduledTaskTrigger 也**没有 -AtBoot**（开机触发器叫 -AtStartup）。
#   这两处都包在 try 里，任一拿不到就降级（交互任务 / 只用 AtLogOn+每 5 分钟重复）并打印说明，不中断安装。
#   注册按「最好用的形态」逐个试，**哪个真的把 agent 起来就用哪个**（每次最多等 20 s，证据看 agent.log 的
#   mtime 或 agent.pid 里的 pid 还活着 —— 不要靠列进程判断，见下面）：
#     S4U + 隐藏启动器 → 交互 + 隐藏启动器 → S4U + cmd.exe → 交互 + cmd.exe
#   每次换形态前都 Stop-ScheduledTask + 杀掉 cmd/wscript/python（否则 launcher 的守卫与 agent.pid 锁
#   会把新实例挡掉，机器反而一个都不跑）。全失败会明确警告并给出手工跑 loop 的命令
#   看状态：Get-ScheduledTask VeyraAgent | Get-ScheduledTaskInfo   · 日志：notepad <安装目录>\agent.log
#   停掉：Stop-ScheduledTask VeyraAgent 再把 python 子进程杀了（loop 会重新拉起）
#   想真正以 SYSTEM/服务方式开机跑仍需管理员；普通用户下 S4U + AtStartup 已经做到「不登录也在跑」
# 有本地 checkout 时：cd /root/myrepo && sudo ./deploy/install-agent.sh --token <AGENT_TOKEN>
```

- **装到哪**：codex 所在的那个目录（Linux 上常见就是
  `~/.vscode-server/extensions/openai.chatgpt-*/bin/linux-x86_64/`）。脚本会打出来；扩展升级可能连它
  一起删，重跑一行安装即可恢复。该目录不可写时退回 `~/.veyra-agent`（Windows 退回 `%LOCALAPPDATA%\VeyraAgent`）。
- **bundle 里带 `veyra-agent.service`**：一行安装因此会写好 systemd 单元并 `restart`
  （`enable --now` 不会换掉正在跑的服务，这是踩过一次的坑）；已有同名单元时打一行提示 —— 一台机器只跑一个 agent。
- **`codex_bin` 写成绝对路径**：脚本把 `--probe` 探到的路径写进 `agent.config`。裸 `codex` 在
  systemd 的 PATH 里通常找不到，而 agent 与 codex 同目录时 `./codex` 又是相对 run 的 workdir 解析的，
  会报 `codex unavailable: 'codex'`（`agent.py resolve_codex` 现在只接受绝对路径或 PATH 命中的结果）。
- **判断「agent 起没起来」不能用进程扫描**（2026-12-03 踩过）：非管理员的 `Win32_Process` 查询**读不到别的会话里那个进程的 `CommandLine`**（返回 NULL），于是任务用 S4U 正常跑着、脚本却数出 0 个进程，把没窗口的 S4U 任务降级成了有窗口的交互任务（黑窗口就是这么回来的），而且 `Register -Force` 会顺手停掉本来已经 `paired` 的那个 agent。可靠证据有两个：`agent.log` 的 mtime 晚于本次启动、`agent.pid` 里的 pid 还活着。`agent.py` 自己会写/清 `agent.pid`（默认在配置文件所在目录，可用 `pid_file=` 指定），并且**第二个实例读到活着的锁就直接退出（rc=3）**，`agent-loop.cmd` 见 rc=3 就不再有节奏地重试 —— 两条同 `agent.id` 的连接会让 hub 在两条 WS 间来回换路由，看起来就是机器忽在线忽离线。判断 pid 存活时注意 **僵尸**：被 SIGKILL 但没被父进程 wait 的子进程仍然回答 `kill(pid,0)`，所以 `pid_alive()` 会看 `/proc/<pid>/stat` 的 `Z` 状态。
- **agent 身份也搬得出扩展目录**：`agent.id` 默认放在安装目录里，而「装到 codex 同目录」意味着
  每次扩展升级（`openai.chatgpt-<版本>`）都会搬家 → 新目录会生成新 id，hub 里这台机器变成
  「待批准」，旧的离线记录还留着（踩过，2026-12-02 Windows 实测）。现在 `load_or_make_id`
  把身份按 **agent 名字**镜像到 `~/.veyra-agent/<name>.id`（Windows 是 `%USERPROFILE%\.veyra-agent\<name>.id`），
  本地缺 id 时自动认领镜像；两个安装脚本也会在上一次安装的目录里找回 `agent.id` 复用（并覆盖掉
  刚生成的新 id）。镜像按名字分文件，所以同一台机器跑两个 agent 不会共用身份。
- **带版本号的绝对路径不会随 codex 升级失效**：`resolve_codex` 对绝对路径只做「存在才用」，
  不存在就重新发现（PATH → VS Code / vscode-server 扩展里**按 mtime 最新**的 `openai.chatgpt-*/bin/*` 构建 →
  `~/.local/bin`、`/usr/local/bin` → Windows 的 npm/独立/扩展目录），日志里会打
  `codex_bin '<旧路径>' -> '<新路径>'`。排序用 mtime 而不是字符串：`26.99` 字典序大于 `26.100`，
  纯字符串会挑错版本。实测：把 `codex_bin` 指向已删除的 `openai.chatgpt-26.1021.22027-...` →
  probe 解析到当前 `26.1123.91003`；再造一棵假的 Windows 目录树（旧版本字典序更大）→ 选中的是 mtime 新的那个。

- **AGENT_TOKEN 从哪来**：hub 机器上 `grep agent_token gateway/hub.config`（`install-hub.sh`
  装完打印一次；没有写死时 hub 自己生成并记在启动日志）。安装脚本不给 `--token` 会
  **交互式问**（读写 `/dev/tty`，所以 `curl | bash` 也能问，密钥不落进 shell history），也支持 `--token-file <path>`。
- **新机器怎么进名单**（生产 hub 是 `allow_new_agents=0`）：带对 token 反连后不会被打发走，而是进
  「待批准」队列；在 hub 状态页或**笔的网页「Hub 机器」卡**点「批准」即加入，机器每 12 s
  重连一次，批准后 ~12 s 内上线。`allow_new_agents=1` 才是首连自动钉定。
  移出名单用 `/api/unpin`（保留离线记录，可重新批准），彻底删除用 `/api/forget`。
- **先探测，绝不重复装 codex**：脚本调 `python3 agent.py --probe` —— 也就是 agent 自己要用的
  那一条发现规则（PATH 的 `codex`/`codex.real` → VS Code / VS Code server 扩展里最新的
  `openai.chatgpt-*/bin/*/codex` → `~/.local/bin`、`/usr/local/bin` → npm 全局与 Windows 常见目录）。
  探到就写 `codex_bin=<绝对路径>` 并打印 `codex already installed -- reusing it, nothing to install`；
  只有确实没有、且显式给了 `--install-codex` / `-InstallCodex` 时才 `npm i -g @openai/codex`。
- 想看某台机器到底会跑什么，单独跑一次即可（退出码 0 = 可用）：
  `python3 agent.py --probe` → `{codex_bin, codex_version, codex_mode, workdir, workdir_ok, python, os, websockets}`。
- 服务化：Linux 用 systemd（`veyra-agent.service` → `systemctl status veyra-agent`、
  `journalctl -u veyra-agent -f`）；Windows 用计划任务 `VeyraAgent`（**AtLogOn** 而非常驻服务：
  codex 的登录态在用户的 `~/.codex/auth.json`，服务跑在 SYSTEM 下看不到它），
  退出后自动重启（999 次 / 1 分钟）。`-Uninstall` 摘任务，目录里的 `agent.id`/配置留着。
- Windows 只接受真正的 `codex.exe`：npm/VS Code 的 `codex.cmd` 是 shim，`CreateProcess` 起不动，
  套一层 `cmd.exe` 又会让 stop 只杀壳、留下 codex 进程 —— 所以 `.cmd/.bat` 一律跳过，
  `-CodexBin` 也必须指 `.exe`。`codex login` 要和计划任务同一个用户。
- 换 hub 地址 / 换机器：`agent.config` 里改 `hub=`、`name=`、`workdir=` 就行；
  `agent.id` 是该机在 hub 注册表里的身份（`allow_new_agents=0` 时未钉定的新 id 会被拒）。
- 自签证书 hub 用 `--tls-ca /path/hub.crt`（`-TlsCa`）钉定；Let's Encrypt 的链系统本来就信任，留空即可。
- agent 只出站：家里/公司机器不需要公网 IP、端口映射或 frp。
- 本机同时跑 hub+agent（本地联调）：`gateway/start.sh`（会顺手把 `agent.config` 的空 `token=` 填上）。

### 4.3 笔（网页 → Codex 卡片）

| 字段 | 填什么 |
|---|---|
| Codex Hub | `hub.example.com:8765` 或 `wss://hub.example.com`（留空 = Codex 功能关闭） |
| Hub 令牌 | `pen_token`（hub 没设就留空） |
| Codex 机器 | 点「测试」后会列出 hub 上的 agent，选一台；留「自动」由 hub 挑空闲的 |

网页「Codex 指令」框（`POST /api/codex`）= 不按键也能给 codex 下指令，走的是与语音完全相同的入口；
流式过程在笔屏第 3 页滚动，完成后的回答按 `auto_tts` 自动朗读。

| 笔侧 | 说明 |
|---|---|
| 网页「Hub 机器」卡（`GET /api/hub/agents`） | 列出 hub 上每台机器（在线/忙/离线、workdir、codex 版本、load/盘），单选切驱动（`POST /api/hub/select`，同时写 `gateway_agent`）；待批准的就地「批准/忽略」，离线的可「重新批准/删除记录」 |
| 笔屏第 3 页顶部的机器 chips | 点一下切机器；黄色 `待批准 xxx` chip 点一下就是批准 |
| 对话记录（`GET /api/history` + 笔屏第 ② 页下滑抽屉） | **只放与 AI 助手的对话**（语音、网页两个入口），最近 100 轮；模型上下文仍是最近 20 轮（`veyra_ai.xml` 的 `log` / `history`）；升级时旧 `history` 自动种进 `log`，早先误写进去的 `codex@` 行会被清掉 |
| Codex 页（笔屏第 ③ 页）中部 | **那台机器上 codex 已有的会话列表**（时间 / 标题 / 轮数 / 工具次数 / cwd），点一条展开它的完整对话——**打开直接停在最新一段**（自动滚到底），往上滑到顶自动加载更早的一段（顶部有「↑ 还有更早的 N 条」可点），窗口按索引裁切不会重复，标题行写「已显示 1545-1604 / 共 1604 条」；**长按**一条弹出菜单「归档 / 删除」，改动真的落在那台机器上（删除不可恢复，笔上先二次确认）；点顶部机器 chip 同时切驱动 + 切会话列表；有 run 在跑时自动切到实时输出 |
| 第 ③ 页顶部 bar | 只有两个按钮：**最左 `刷新`**（重取那台机器的会话列表）、**最右 `返回`**（逐级退：会话详情 → 列表 → 第 ② 页）。没有「实时输出」切换按钮，也没有会话计数 |
| 第 ③ 页底部一行（四个键） | `停止` / `新会话` / `播报`（念上一条 codex 回答）/ `发送`（把草稿框里的话交给 codex）。没有批准/拒绝键 |
| 第 ③ 页长按 203 = 在本页聆听 | 不跳到 AI 页：聆听中/实时字幕显示在底部的**草稿框**里，说完（松手后静音自动收尾，或再长按一次 203）文字停在那里，**点「发送」才真的 run**。没说内容 → 提示「没听到什么」；空草稿点发送 → 提示「没有可发送的内容」 |
| 网页「Codex 会话（机器上已有）」（`POST /api/codex/sessions`、`POST /api/codex/session {key, skip}`、`POST /api/codex/archive`、`POST /api/codex/delete`，都带 `{key}`） | 同一份历史在浏览器里看：列表 + 点标题展开消息（含工具调用）；长的会话末尾给「继续加载剩下的 N 条」（`skip` 递增），显示到 `共 T 条，已全部显示` 为止；每行的「归档 / 删除」与笔上长按菜单走同一条通路，作用在那台机器的文件上 |

## 5. 验收

```bash
cd gateway && ./hatest.py          # 75 项，假 codex，不碰真模型：见下
./selftest.py "只用两个字回答：收到"  # 对真 hub+agent+codex 跑一次真回合
```

`hatest.py` 覆盖：两个 agent 反连并注册、hub 钉定 id、笔 hello/hello_ok fleet、
run→thought/tool/message chunk→final、`select` 换机器、busy 拒绝、stop、
审批（id 加命名空间 + 回传 agent）、agent 被杀→hub 标离线→agent 自动重连→路由恢复、
错 token 的 agent 被拒、假 hub 被 agent 拒、**同一安装目录的第二个 agent 被 `agent.pid` 锁拒掉**
（日志出现 `already owns this install`、rc=3，且不会第二条连接上来）、`pen_token` 对页面/API/笔的约束、
wss（钉证书能连、不钉会拒）与 wss 下的完整回合、hub 的 agent 安装包端点
（manifest / 逐文件 sha256 / 生成的 `agent.config` 不含 token / `hub.config` 404 / 路径穿越 404 /
两个安装脚本可下载 + bundle 里带 systemd 单元 + 两份安装脚本都自带「服务它的那个 hub 地址」），
  云端 `--smoke` 再验一遍 TLS 下的同一批端点。历史会话也在内：造三个真实布局的 rollout 文件，**外加 codex 自己的会话索引 `state_5.sqlite`** → 笔发 `sessions` 拿到列表（标题取索引里的名字，与那台机器 Codex 面板一致）、发 `session` 拿到消息顺序、不存在的 id 要报错；再发 `session_archive` 验证文件**真的被移进** `archived_sessions/`（归档后仍列出且带 `archived:true`，索引行跟着改指向新路径）、`../..` 之类的 key 被拒、`session_del` 后文件与列表条目都消失**并且索引行也一起删掉**（不留打不开的空聊天）；索引里指向已删文件的失效条目会被拉列表时顺带清掉，但**清理只动索引、一个会话文件都不碰**（同线程还存在的兄弟 journal 必须留着）；笔点名了一台离线机器时命令要明确报错，而不是悄悄换一台执行。

## 6. 排查

| 现象 | 原因与处置 |
|---|---|
| hub 重启后笔上机器列表不动、灯还是绿的但指令没回应 | 笔的 WS 挂在半开连接上（`docker compose up -d` 换掉容器时不一定有 FIN）。现在 okhttp `pingInterval(15s)` + 静默 45 s 看门狗（日志 `VeyraGw: hub silent for Ns`，`gw_reason` 会写进监控），主动断开重连 |
| 切了机器但回答/标签还是旧机器 | hub 的 `agents`/`state` 带 `agent` 字段、笔端 `selectAgent()` 立即改 `agentName`（对话记录的 `codex@` 标签取自它）；机器掉线时 hub 会清掉这条连接的路由并推一条 `error` |
| 笔上出现「完全访问权限未开启，操作被沙箱挡住」 | 那台机器的 codex 不是全访问：`agent.config` 的 `sandbox/approval`（默认 `danger-full-access` / `never`）或 `~/.codex/config.toml` 被改小了。改回来 + `systemctl restart veyra-agent`（Windows 重启计划任务 VeyraAgent），再点笔上「新会话」重试；笔端收到 `approval` 会自动拒绝，不会卡住 |
| agent 报 `codex unavailable: 'codex'` | `codex_bin` 是裸名字且不在 PATH 里（agent 与 codex 同目录时尤其容易踩，见 §4.2）。一行安装会写绝对路径；手工装就 `agent.py --probe` 拿路径填进 `agent.config` |
| Windows 上机器时在线时离线、日志里 `not approved yet` | 十有八九是 codex/扩展升级把安装目录换了（`openai.chatgpt-<版本>`），新目录里的 `agent.id` 是新身份 → 去笔的 Codex 页点黄色「待批准」chip 批准即可；用当前安装脚本重跑一次会找回旧 `agent.id` 复用（身份镜像在 `%USERPROFILE%\.veyra-agent\<name>.id`） |
| Windows：明明 S4U 任务在跑，脚本却说 `S4U task started nothing` 然后降级成交互任务（黑窗口回来） | 上一版靠列进程判断，而非管理员查不到别的会话里进程的 `CommandLine` → 数出 0。现在看 `agent.log` mtime + `agent.pid`；只有 `LastTaskResult=0x80070569`（账户缺「作为批处理作业登录」）或 20 s 内三样证据都没有，才降级，且降级前会先 `Stop-ScheduledTask` + 杀掉 cmd/wscript/python（否则 launcher 的守卫和 `agent.pid` 会拒绝新实例，机器反而一个都不跑）。重跑一行安装即可 |
| agent 日志出现 `another agent (pid N) already owns this install` | 同一安装目录已有 agent 在跑（`agent.pid` 锁）。多半是手工跑过一次 + 计划任务又跑一次；杀掉多余的那个，或让任务自己跑。若那个 pid 其实已经死了：那是它没被父进程回收（僵尸），`pid_alive()` 已按 `/proc/<pid>/stat` 的 `Z` 处理 |
| Windows 上「必须一直开着那个命令窗口」/ 任务 `State=Running` 但 hub 里看不到机器 | 2026-12-02 之前的 `install-agent.ps1` 直接把 python 挂在任务上：没有日志、窗口一关就断、且旧实例还在时 hub 会在两条同 `agent.id` 的连接间来回切换（看起来就是「手工跑才在线」）。**重跑一行安装**即可：现在生成 `agent-loop.cmd`（重启 + `agent.log`）、注册前会杀掉本目录旧 agent 进程、并加 5 分钟重复触发兜底 |
| 笔的 Web「Hub 机器」里点「移出名单 / 删除记录」没反应 | 两个独立原因：① 那四个动作没有 try/catch，HTTP 层失败（未鉴权、apk 里还没有这条路由返回 404、hub 不可达）变成**静默的 Promise reject**，看起来就是「点了没反应」—— 现在统一走 `fleetAct()`，失败一定 toast 并在状态行写明原因；② 页面重读的是笔的 WS 推送缓存，而 hub 只在**事件**时推 `agents`，离线条目的「Ns 前」会冻结、笔断线期间的改动也看不见 —— `GET /api/hub/agents` 改成**先向 hub 实时取**（`source:"http"`），失败才回退推送缓存，且 pin/unpin/reject/forget 成功后笔端 `GatewayClient.refreshFleet()` 立刻刷缓存（chip / 监控 / 表格三处一致） |
| hub 状态页上在线机器没有「移除」入口、点动作整页跳走 | 旧版离线行才有操作列（在线行是空的），链接是裸 `<a href="/api/unpin?...">` 不带 token、点了就把状态页换成一段 JSON。现在三条动作都在页里 fetch 完重绘，在线行也给「移出名单（会立刻踢下线）」，机器名/workdir 走 `esc()` |
| Windows 桌面上每隔几分钟闪一个黑色命令行窗口（或窗口一直挂着） | 那是 VeyraAgent 任务本身：注册成**交互任务**时，动作 `cmd.exe /c agent-loop.cmd` 一定带控制台窗口，5 分钟重复触发就再弹一个。现在动作换成 `wscript.exe //B agent-hidden.vbs`（window style 0，无控制台）+ VBS 里的单实例守卫（launcher 立刻退出，否则每次重复都会再起一个 agent，两条同 `agent.id` 连接会让 hub 来回换路由）。旧残留直接清：`\.\install-agent.ps1 -Uninstall`，或 `Stop-ScheduledTask VeyraAgent` + `Unregister-ScheduledTask VeyraAgent -Confirm:$false`，再把 `cmd.exe`(`*agent-loop.cmd*`) / `wscript.exe`(`*agent-hidden.vbs*`) / `python.exe`(`*agent.py*`) 三类进程杀掉——**只杀 python 会被 loop 立刻拉回来** |
| Windows 一行安装报 `New-ScheduledTaskTrigger: 找不到与参数名称 'AtBoot' 匹配的参数`，或 `Register-ScheduledTask: 找不到与参数名称 'LogonType' 匹配的参数`，之后任务没注册、机器还是要手动开着窗口跑 | 两个参数名都不存在：开机触发器是 **`New-ScheduledTaskTrigger -AtStartup`**（没有 `-AtBoot`），登录类型挂在 **`New-ScheduledTaskPrincipal -LogonType S4U`** 上并用 `-Principal` 交给 `Register-ScheduledTask`（该 cmdlet 只有 `-User`/`-Password`，没有 `-LogonType`）。两处都包在 try 里并带降级路径，注册后还会检查是否真有 agent 进程，没有就自动改回交互任务。**重跑一行安装**即可（先 `cd` 到要改的仓库目录） |
| 归档/删除点了没动静 | 走的是 `session_op` 回执：笔上会 Toast、agent 日志打 `archive/delete session <key> ok via codex`（`via:file` 表示那台没起 app-server 或 codex 太旧，退回文件操作 + 手工修索引）。归档是 codex 的 `thread/archive`（移到 `archived_sessions/`，列表里排到最后并标 `已归档`），删除是 `thread/delete`，**不可恢复** |
| 在笔上删了会话，机器上的 Codex 面板里它变成「新聊天」，点开读不出来 | 2026-12-03 之前删除只是 `os.remove` 那个 `.jsonl`，而 codex 另有一份索引 `~/.codex/state_<n>.sqlite`（表 `threads`）——**面板列的就是它**。文件没了、行还在：条目留在列表里、标题取不到就成了「新聊天」，`thread/read` 直接回 `invalid paginated history lineage … missing source rollout`，就是「打不开」。**现在删除走 codex 自己的 `thread/delete`**（文件、索引行、`thread_history_<n>.sqlite` 里的 turn/item 一起清），归档走 `thread/archive`；`codex_sessions.list_sessions()` 也先读索引（标题/已归档与面板一致，且不用重扫 20 MB journal）。历史残留由 `stale_rows()` 在每次拉列表时清掉，**只删索引行、不碰文件**（`thread/delete` 会连该线程其余 journal 一起删，用在自动修复上过头了）。**实测**：`hatest.py` 75/75；真机造一条会话 → 笔上长按 → 删除 → 确认 → agent 日志 `delete session … ok via codex`、journal 与索引行都消失、`ghosts 0`、笔上列表少一条、面板不再留空聊天 |
| 删/归档「没作用」，其实是落在另一台机器上 | 笔点名机器后（hello/select 带 `agent`）hub 会**记住这台**（`PenLink.want`）；那台离线时明确回「机器 X 当前离线（不会悄悄换一台执行）」，不再 `pick()` 抓一台顶替。之前 hub 重启 / agent 重连的窗口里路由会静默换机器，看起来就是「点了删除，那台什么都没变」 |
| Codex 页会话列表是空的 | 列表来自那台机器的 `~/.codex/sessions`（可用 `$CODEX_HOME` 或 agent.config 的 `codex_home` 改位置）；没这个目录就是真没有记录。agent 日志会打 `sessions: N under <路径>` |
| 新机器装完不上线，agent 日志反复 `not approved yet` | 正常：它在「待批准」队列里，去 hub 页或笔的「Hub 机器」卡点批准；机器每 12 s 重试一次 |

| 现象 | 看哪里 |
|---|---|
| 笔上 `st_gw=down` | 笔网页「测试」的 detail；hub 日志 `pen connected`；中间设备（nginx）是否有 `Upgrade` 头 |
| hub 说 0 agents online | agent 日志 `dialing hub` / `paired`；`token mismatch` = agent_token 不一致 |
| agent 反复 `hub failed the token challenge` | hub 的 `agent_token` 与 agent 的 `token=` 不同（hub_state.json 为准） |
| `codex unavailable` | `agent.log` 的 `codex_bin ... -> ...`；`codex --version` 手动验；agent 每 10 s 自动重试 |
| run 一直 thinking | `journalctl -u veyra-hub` 里有没有 `ack`（超时=agent 没答）；`GET /api/agents` 看 busy |
| 想拒绝陌生 agent | `allow_new_agents=0`（hub 会回 `agent not pinned`），并从 `hub_state.json` 的 `pinned` 删条目 |
| 笔 `gw_reason=SSLHandshakeException: Connection closed by peer`，且只花 30-50 ms | 亚 RTT = 包根本没到云端。笔网页「测试」会打印解析到的 IP：手机热点/代理常把新域名解析成 **fake-ip 198.18.x.x**，TLS 在中间设备里终结后被关掉。填 `dns_override=域名=真实IP`（只绕解析，SNI/证书校验照旧），或给代理加 DIRECT 规则 |
| 换了域名后云端 curl 正常、笔连不上 | `POST /api/test/gateway` 返回 `dns` + `hint` 字段直接指出解析问题；`hatest.py --smoke` 从外网复现同一检查 |

## 7. 与旧 `gw.py` 的关系

`gw.py` 保留（笔不带 `agent/agents` 字段时也能连它，网页测试会标「旧版单进程 gateway」），
它现在只是 `codex_core` 外面的一层单进程 WS；正式通路请用 `hub.py + agent.py`。
