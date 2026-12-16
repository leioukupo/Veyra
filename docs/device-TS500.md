# TS500「Android OCR Pen」设备文档

> 通过 ADB（Wi-Fi：`192.168.31.3:5555`）实测采集，采集时间：2026-10-26（Asia/Shanghai）。
> 设备序列号：`5013920111000108`

## 1. 设备概要

| 项 | 值 |
|---|---|
| 产品名 | Android OCR Pen（汉王 / Hanvon，OCR 智能笔） |
| 型号 | TS500 |
| 板卡 | Rockchip RK3326，`xzy-c501`（DT model：`Rockchip rk3326 ai voice assistant evb xzy-c501 board`） |
| SoC | Rockchip RK3326（quad A53 + Mali-450，RK3066/RK3036 家族） |
| 系统 | Android 8.1.0 (Oreo) `userdebug`，SDK 27 |
| 构建 | `rockchip/hanvon/hanvon:8.1.0/OPM8.190605.005/231511:userdebug/test-keys` |
| 构建设备 | `admin1-S2600CP`（zhanghg），构建日期 2020-11-18 |
| 版本 | 显示 ID `V1.0.0`，`ro.product.version=1.0.3` |
| 安全补丁 | 2019-10-05 |
| 串口 | `5013920111000108`（`ro.serialno`） |
| 设备类型 | `ro.build.characteristics=tablet`，无蜂窝（`noril`、dataonly RIL） |
| Root | **已 root：Magisk 28.1**；adb shell 上下文 `u:r:su:s0`（root） |
| 语言/时区 | `zh-CN` / `Asia/Shanghai` |

背景：这是一支基于 RK3326 的「学知识（xuezhiyou / dosmono）」OCR 扫描笔，
带 480×800 条状触摸屏、8MP 摄像头（朝纸面，Android 标记为 Back）、1250 mAh 电池、Wi-Fi。
当前设备处于**开发状态**（见 §7），原厂 dosmono 笔端 App 已于 2026-10 下旬卸载。

## 2. CPU / GPU / 内存

### CPU
- 4 × ARM **Cortex-A53**（r2，64-bit；NEON、AES、PMULL、SHA1/2、CRC32）
- 频率表（devfreq/cpufreq）：408 / 600 / 816 / 1008 / 1200 / 1248 / 1296 / 1416 / **1512 MHz**
- 当前 1200 MHz，governor `schedutil`（可用：conservative / ondemand / userspace / powersave / performance / schedutil）
- cpuidle：WFI、cpu-sleep、cluster-sleep（单 cluster）
- `BogoMIPS=48`（CR 时钟基准，不代表性能）

### GPU
- 驱动：Rockchip `mali` 模块（`/dev/mali0`、DRI `renderD128`/`controlD64`）
- DT compatible 写的是 `arm,malit602 / arm,mali-midgard`（EVB 模板残留），
  RK3326 实际硅片为 **Mali-450 MP0**
- devfreq：200 – **520 MHz**（采集时 200 MHz）
- 2D 加速：**RGA**（`/dev/rga`，`ff480000.rk_rga`）

### 内存
- 物理内存 **1 GB**（`MemTotal` 976948 kB ≈ 954 MiB）
- 交换：**zram0** 488 MB（`lzo` 压缩）
- CMA 16 MB；Dalvik 堆上限 512 MB；WebView VM ~120 MB
- DDR 控制器（DMC）：当前 450 MHz，可用 194/328/450/528 MHz

## 3. 存储（eMMC）

- 芯片：`mmcblk1`，15269888 × 512 B ≈ **7.3 GB**；CID `（CID 已打码：见本机 tmp/ENDPOINTS.md）`
- 另有 `mmcblk1boot0/1`、`mmcblk1rpmb`（安全分区）
- 挂载：`/system`（ro）、`/vendor`、`/oem`（ro，可 `remount,rw`）、`/cache`、`/data`（3.8 GB，实测已用 615 MB）

| 分区 | by-name | 大小 | 内容（实测头签名） |
|---|---|---|---|
| p1 | `uboot` | 4 MB | `LOADER`（U-Boot SPL） |
| p2 | `trust` | 4 MB | `BL3X`（ATF/BL31 等） |
| p3 | `misc` | 4 MB | 空 |
| p4 | `resource` | 16 MB | `RSCE`（DTB 容器） |
| p5 | **`kernel`** | 32 MB | `KRNL` = **当前运行的 aarch64 内核**（4.4.138 #211） |
| p6 | `boot` | 32 MB | `KRNL` = **32 位 ARMv7** 内核 ELF（GCC 4.9 工具链）+ gzip 压缩 cpio ramdisk（未启用；已被本地补丁改写，见 §7） |
| p7 | `recovery` | 64 MB | `KRNL`（32 位 recovery） |
| p8 | `backup` | 112 MB | 空 |
| p9 | `security` | 4 MB | `dirf.db`（dirf 安全库） |
| p10 | `cache` | 356 MB | ext4 |
| p11 | `system` | 1.4 GB | ext4（AOSP+Rockchip BSP） |
| p12 | `metadata` | 11 MB | ext4 |
| p13 | `vendor` | 472 MB | ext4（HAL/HIDL） |
| p14 | `oem` | 740 MB | ext4（厂方预置 App：CamCali、GoogleTTS、PinyinIME） |
| p15 | `frp` | 512 KB | — |
| p16 | `userdata` | 3.8 GB | /data（ext4+加密，FBE） |

> 注意：本板「kernel / boot」分离 —— 64 位内核在 `by-name/kernel`(p5)，
> `by-name/boot`(p6) 是遗留的 32 位镜像。**设备从 p5 启动。**

## 4. 显示 / 触摸

### 显示
- 面板：**480 × 800**（16:10 条状屏），MIPI DSI **2 lane**，video mode，RGB888
- DSI 时序（DT `timing0`）：hactive 480 / hsync 10 / hback 40 / hfront 30；
  vactive 800 / vsync 10 / vback 30 / vfront 40；pixel-clock **37.054 MHz → 75.2 Hz**
  （fb0 报 `480x800p75`）
- VOP：`rockchip,px30-vop-big`（ff460000）+ `px30-vop-lit`（ff470000）双 VOP；
  DRM `card0-DSI-1`，驱动 `rockchip-drm`
- **Android 可见区为面板中央 340 × 800 子窗口**：
  `persist.sys.framebuffer.main=340x800@60`，`persist.sys.fb.x=70`（(480−340)/2=70，左右各留 70 像素）
- `wm size` 800×340（自然方向横放），密度 **240 dpi**，60 Hz
- Backlight 0–255（采集时 229）；无广色域
- DT `width-mm=68 / height-mm=121` 为 EVB 模板值，不代表真实外形尺寸

### 触摸
- 控制器：**CST3xx**（I2C-1 @ 0x55，driver `cst3xx`）
- Input 设备 `event1`，DIRECT，多点（ABS_MT，原始范围 X 0–200 / Y 0–480，
  tracking id 至 800，pressure 至 480），映射到 340×800 显示区

## 5. 摄像头

共 **2** 路（Camera HAL 1.0 legacy，provider 2.4；无 flash 单元）：

| # | 朝向 | 能力 | 备注 |
|---|---|---|---|
| 0 | Back（朝纸面，OCR 主摄） | 最大拍照 **3264×2448（8MP）**；预览至 1920×1080；**AF**（fixed/auto/continuous，焦点距离 0.3–50 m） | 无 flash |
| 1 | Front | 最大 **128×96**；fixed focus | 极小辅助摄像头（笔尖/状态检测用途推测） |

- 图像管线：`/dev/camsys_marvin`（camsys）、CIF（`ff490000.cif`）、
  **RKISP**（`ff4a0000.rk_isp` + `rkisp1`）
- 内核内置 sensor 驱动：GC0307/0308/0309/0312/0328/0329、GC2015/2035/2145/2155、
  HM2057/HM5065；ISP 驱动库含 GC0329 / OV7251 / OV8858
- 补光/状态 LED：`/sys/class/leds/camera-led`（当前关）

## 6. 音频 / 电池 / 按键 / 无线

### 音频
- Codec：**Rockchip RK817**（I2C-0 @ 0x20 上的 PMIC，兼充电管理）
  - I2S TDM（`ff070000.i2s`）：1 路播放 + 1 路采集
  - **PDM**（`ff0a0000.pdm`）：1 路采集（PDM 麦克风）
  - ASoC 卡：`rockchiprk817co`（rk817-hifi-0/1）
- 扬声器功放：**AW87519**（`awinic,aw87519_pa`，I2C-1 @ 0x58）
- 耳机口：`rk_headset`（插孔检测 + 按键，keycode 0xe2）
- Audio HAL 2.0（primary/usb/submix + 音效）

### 电池
- 单节锂电池：**1250 mAh**（`CHARGE_FULL=1250000 µAh`），最大充电 **1000 mA / 4350 mV**
- 充电管理：RK817 PMIC；`charge-animation`（rockchip 充电模式）DT 节点
- 采集时：100%，4228 mV，18.8 °C，USB 供电中
- **采集麦克风通路每次开机复位成 `MIC OFF`**：`tinymix 1 1` = Main Mic（`tinymix 1` 输出里
  `>` 前缀才是当前值，例如 `Capture MIC Path: MIC OFF >Main Mic …` 表示当前已是 Main Mic）；
  本项目现由 `/system/etc/init/veyra.rc` 的 oneshot `veyra_micpath` 每次开机复位
  （`/data/adb/service.d/` 是 Magisk 特性，这台 unit 没有 Magisk，那里放什么都不会执行）
- **空闲时显示 `MIC OFF` 不是"开机丢失"，而是 HAL 的正常行为**（2026-11-02 实测）：
  `audio.primary.rk30board.so` 的 `route_set_input_source` 在 input stream 启动时置 `Main Mic`，
  `in_standby`（采集流停止）时改回 `MIC OFF`。App 侧 `POST /api/audio_test` 录音的 3 s 内通路稳定
  为 `Main Mic`，录音一停立刻回 `MIC OFF`，且录到真实声音（rms 701 / max 27421）。
  对照实验（`tinycap off.wav -D 0 -d 0 -c 2 -r 16000 -b 16 -T 3` 直接抓 PCM，绕过 HAL，通路不被改写）：
  `MIC OFF` → 全零静音（rms 0）；`Main Mic` → 环境噪声底（rms≈128）。
  → **走 `AudioRecord` 的真实 ASR 不会静音**；`service.d` 的 `tinymix 1 1` 只影响空闲态，
  便于 tinycap 这类绕过 HAL 的调试工具（tinycap 的文件参数必须写在选项**前面**）
- **2026-12-16 复测更正（曾据此把硬件判死，务必看清）**：真麦克风挂在 **PDM（card 0 / dev 1）**，
  而这条链的 codec 侧就是 rk817（`ff0a0000.pdm-rk817-hifi`），所以它同样受 `Capture MIC Path` 支配。
  `POST /api/audio_test` 在 8000/16000/22050/24000/44100/48000、单声道与双声道下**全部录到真实人声**
  （rms 698~1090，max 27421~32543；用笔自己的喇叭念话做激励时 pcm1c 直采 peak 6055~9878）。
  **card 0 / dev 0（rk817 I2S 采集）在这颗板子上没接线**：`Main Mic`(IN1P) 只有 ~220 码的悬浮底噪，
  喇叭念话时也只抬到 288（+30%，纯电性串扰）；`Hands Free Mic`(IN2P) 全零。
  → 谁把拾音指向 dev0，谁就「按住说话没反应」；`asr_capture` 默认已改回 `android`，
  `tools/micd.sh`（root 直采备选）也已从 `-d 0` 改成 `-d 1`。
  `veyra_micpath` 依然必要：直采（micd/tinycap）没有它就只有数字零，框架流则靠 HAL
  `route_set_input_source` 自己复位。ASoC 开机那两条
  `no source widget found for MICBIAS1 / no sink widget found for IN1P` 是**无害告警**：
  DT 的 routing 名（MICBIAS1/IN1P/HPOL）是主线 rk817 驱动的写法，板上跑的是 Rockchip 厂商版
  rk817（DAPM 只有 HiFi/Voice Playback/Capture 四个 widget + 两个 enum kcontrol），
  模拟通路走 kcontrol 而不走 DAPM route，**不需要改 DT/重烧内核**。
- **播放侧与采集侧对称**（2026-11-03 实测）：输出流启动时 `alsa_route: route_set_controls() set route 0`
  （`tinymix 0` = `Playback Path`，`OFF` → `SPK`），停止后约 3 s 是 `set route 24` +
  `AudioHardwareTiny: close device`。⚠ 切换比流启动晚 ~1 s，所以刚 `start_output_stream` 就读
  `tinymix 0` 会看到 `OFF`，别据此判定"没走扬声器"。（对照：控制 1 是 `Capture MIC Path`，控制 2 以上无效）
- **`tinyplay` 不可用**（2026-11-03 实测）：只认 riff/WAV（裸 PCM 报 `is not a riff/wave file`）；
  单声道 WAV 被拒 `Sample is 1 channels, device only supports >= 2 channels`；双声道 WAV 能启动但
  不退出（要 `timeout` 杀），且它走 tinyalsa 直连 PCM、logcat 里完全没有 HAL/route 活动 = 不受
  HAL 路由控制。要播裸 PCM 用 `com.veyra.keys.Play`（`AudioTrack`，与 App TTS 同一条通路）
- ⚠ `app_process` 下建 `AudioTrack` 必须用 `AudioAttributes` 构造器：`new AudioTrack(STREAM_MUSIC, …)`
  老构造器在这块板子上能打开输出流（logcat 有 `start_output_stream` / `set route 0`）但 mixer 不消费缓冲，
  `getPlaybackHeadPosition()` 恒为 0 → **完全不出声**（`Play.java` 2026-11-03 踩到并修掉）

### 物理按键（keylayout 为厂商定制，`/system/usr/keylayout/`）

**实测修正（2026-11-02）**：
- `adc-keys` 的 keybit = **{114, 115, 202, 203}**（`cat /sys/class/input/event2/device/capabilities/key`
  = `c00 0 c000000000000 0`）——主键/menu 键就是 DT 声明的 202/203，历史上记的 242/243 只是保险值；
  注入未声明的 code 会被内核直接丢弃。
- 该设备的 `EVIOCGID` 是 `Bus=0019 Vendor=0001 Product=0001`，所以 EventHub 先找
  `Vendor_0001_Product_0001.kl`（`gpio-keys`/`rk_headset` 同 id）。
- 但**框架对该设备没有应用任何 keylayout 映射**：注入 202 / 203 / 114 任一原始码，
  窗口收到的都是 `KEYCODE_UNKNOWN(0)`（`dispatchKeyEvent` 实测）。原因（2026-11-07 定位）：
  EventHub 的 `getDeviceType()` 只把「声明过 alpha 键或 `KEY_HOME(102)/KEY_BACK(158)/
  KEY_MENU(139)/KEY_SEARCH(217)`」的设备判为键盘，adc-keys 的 keybit 只有
  {114,115,202,203} → 类型 UNKNOWN → **kl 根本不加载**，`dumpsys input` 里
  `KeyLayoutFile:` 为空、只有 `KeyCharacterMapFile: Generic.kcm`；evdev 码原样上传，
  不是合法 AKEYCODE 的就变成 0。所以改 kl 里的 keycode 不会让 App 看到 HOME/BACK，
  kl 里唯一有效的是 `WAKE`（熄屏时按键唤醒）。`rk8xx_pwrkey`(event0，只声明 116) 同理。
- 厂商守护 `com.keyhold.Ts500Daemon`（32 位 `app_process`）现在**只读 `/dev/input/event1`**
  （触摸屏，做全局侧滑 BACK + 触摸注入）；v8 已删掉 keywatch(spen.key) 分支，
  所以**没有任何组件把主键(202) 翻译成 HOME**——短按主键曾经是死键（实测 2026-11-02：
  短按 202 焦点不变；`input keyevent 3` 则能正常回 home，说明 HOME 注入通路本身可用）。
  另外 `KEYCODE_HOME` 被 PhoneWindowManager 拦截，**不会投递到任何窗口**。
- 结论：本项目的按键语义全部由 root 侧 `keyd` 完成（`/system/etc/init/veyra.rc` +
  `com.veyra.keys.KeyDaemon`）：主键**短按注入 `KEYCODE_HOME`**（保住原生 HOME）、
  **长按 ≥500 ms 注入 `KEYCODE_MENU`**（TTS 播报控制）；menu 键整段镜像成 `KEYCODE_BACK`。
  详见 `tools/README.md`。
- **按键语义（2026-11-05 起）**：讲话键长按进聆听，**松手不再结束**——麦克风继续开着，直到静音
  `asr_vad_ms`（默认 900 ms，Web 页「静音收尾」，`0`=回到旧的松手即结束）；`AsrLink` 的本地 VAD 是兜底
  （单段上限 30 s、全程静音 8 s 放弃），实测公网 ASR 服务端自己也在 2–6 s 内回 `final`，本地 VAD 4 次均未抢先切断。
  聆听中长按主键一次 = **不等静音立即收尾**（`asr.endUtterance()`，实测 0.15 s 内 `final`）；
  空闲时按一下主键 = 重播上一条回答，**松手继续播**；播报中再按一次 = 打断（`tts.stop()`）。
  注意 `/api/metrics` 里 `st_tts` 只有 `up`(=正在播报)/`idle` 两态。
- **音量键 / 开机键也交给 keyd**（2026-11-07）：因为上面的 kl 不加载，114/115（音量）与
  116（`rk8xx_pwrkey` 电源）在框架里都是 UNKNOWN → **音量键没反应、开机键不能锁屏**。
  `KeyDaemon` 现在同时读 `event2 + event0`：114/115 → 注入 `KEYCODE_VOLUME_DOWN/UP`
  （每次按下是一整对 DOWN/UP，adc-keys 不发 EV_REP；按住 400 ms 后每 130 ms 连发），
  116 → 注入 `KEYCODE_POWER`（POWER 在输入策略里本就是 wake key，不需要 FLAG_WAKE）。
  实测：`sendevent event2 115` 一下音量 9→11（本机每键 ±2 级）、按住 1.2 s 顶到 15；
  `sendevent event0 116` 后 `mWakefulness=Awake→Asleep`（`mAwake=false`），再按回 `Awake`。
  对照：改 kl / 改 `dumpsys audio` 都没用，只有框架注入 `input keyevent 24` 与 keyd 注入有效。
| 设备 | 原始 keycode | 映射 |
|---|---|---|
| `rk8xx_pwrkey`（event0） | 116 | POWER（**无 kl→框架看到 UNKNOWN**；由 keyd 注入 `KEYCODE_POWER`） |
| `adc-keys`（event2，SARADC `ff288000`） | 202 | **HOME**（宏键→HOME） |
| `adc-keys` | 203 | **BACK**（宏键→BACK，「menu」物理键） |
| `adc-keys` | 115 / 114 | VOLUME_UP / VOLUME_DOWN（同样**无 kl**；由 keyd 注入 `KEYCODE_VOLUME_UP/DOWN`） |
| `gpio-keys`（event3） | 212 | **CAMERA**（拍照/扫描键；同样无 kl，物理按下目前进框架也是 UNKNOWN，尚未接） |
| `rk_headset`（event4） | 226 | 耳机线控 |

### 无线
- **Wi-Fi**：Broadcom 芯片（SDIO **02D0:A9A6**，BCM43430 系列），driver `cywdhd`/`bcmsdh_sdmmc`，**仅 2.4 GHz**
  - MAC `20:4E:F6:94:43:03`
  - 采集时：SSID `Redmi_149c`（BSSID `e4:60:4d:28:36:3e`，2422 MHz / ch11），RSSI ≈ −74，链路 26–72 Mbps
  - IP `192.168.31.8/24`（2026-11-02 实测；更早记录为 `192.168.31.3`，会随 DHCP 变），
    网关 `192.168.31.1`，DNS `192.168.31.222 / 8.8.4.4`
  - IPv6：`2408:823c:412:2e2a::/64`（动态，CM 前缀）
  - **ADB over Wi-Fi：端口 5555 监听中**
- **Bluetooth**：内核模块 `rtk_btusb`（Realtek BT，`/dev/rtk_btusb`）已加载，
  但 USB 总线上**未见控制器设备**；BT HIDL 服务在跑，
  适配器为假地址 `22:22:AE:D4:0C:00`（name `rk3326`）→ **蓝牙实际不可用**
- **无**：蜂窝、NFC（`/data/nfc` 仅目录壳）、GPS（`/data/gps` 空）、传感器（`No Sensors on the device`）、
  震动马达（仅 vibrator HAL 桩）

## 7. 安全 / Root / 当前开发状态

### 安全
- SELinux：**permissive**（`androidboot.selinux=permissive`）
- `androidboot.veritymode=enforcing`（Rockchip 自定）；`ro.boot.flash.locked=1`，`oem_unlocked=0`
- 实测 `/oem` 可 `remount,rw`；userdebug + Magisk 环境，开发不受限
- OP-TEE：`tee0`/`teepriv0`，`/data/tee`
- 内核 cmdline：
  `storagemedia=emmc androidboot.mode=emmc androidboot.oem_unlocked=0 earlyprintk=uart8250,mmio32,0xff160000 swiotlb=1 console=ttyFIQ0 androidboot.baseband=N/A androidboot.selinux=permissive androidboot.veritymode=enforcing androidboot.hardware=rk30board androidboot.console=ttyFIQ0 init=/init kpti=0`

### Root
- **Magisk 28.1**（`com.topjohnwu.magisk`，versionCode 28100）
- `adb shell` 直接 root（`u:r:su:s0`）

### 当前开发态（2026-11-02 更新，Veyra 相关工作）
- **`com.veyra.pen` 已安装并设为默认 home**（`cmd package set-home-activity com.veyra.pen/.MainActivity`），
  重启后直接进 App、无“选择默认应用”对话框；`com.ts500.launcher` 已卸载
- appops `RECORD_AUDIO=allow`、`dumpsys deviceidle whitelist +com.veyra.pen`（8.1 的电池优化豁免入口）
- **keyd 按键守护**：`/system/etc/init/veyra.rc`（`service veyra_keyd … class core user root
  seclabel u:r:su:s0`）跑 `/data/local/tmp/veyra/keyd-loop.sh`；`getprop init.svc.veyra_keyd` = running。
  2026-11-02 起补上短按主键 → `KEYCODE_HOME` 注入（此前该语义无人实现）；改完 jar 要
  `setprop ctl.restart veyra_keyd`，否则 init 服务仍在跑旧 jar
  - ⚠ 教训：Magisk `service.d` 脚本启动的后台进程会在该 service 退出时被 init 连带杀掉
    （进程组 SIGTERM），守护类进程必须写成 init `.rc` service
- kl 已写入 `adc-keys.kl` / `adc_keys.kl` / `Generic.kl` / `Vendor_0001_Product_0001.kl`
  （202/203/242/243 + WAKE；见上节的映射实测）
- `/data/adb/service.d/veyra.sh`：开机复位 `Capture MIC Path` → Main Mic
- **PassNAT/frpc 隧道（2026-11-04 装，现已两条代理）**：`/system/etc/init/frpc.rc` 定义 init 服务
  `veyra_frp`（`class main / user root / group root / seclabel u:r:su:s0`）跑
  `/data/local/tmp/veyra/frpc-loop.sh`，由它拉起 frpc 0.71.1（arm64，
  `/data/local/tmp/veyra/frpc`，RSS ≈12 MB），把本机 `127.0.0.1:5555`（adbd）与
  `127.0.0.1:8080`（Veyra Web）挂到 PassNAT `203.0.113.10:8500`
  （`metadatas.id=<PassNAT 账户 id>`，代理名两条 UUID —— 真值在 `tools/frpc.toml`，已 gitignore，仓库里只有 `.example`）。实测公网端口按代理名稳定
  （adb 隧道重启多次仍是 `203.0.113.10:12993`），8080 的公网端口看 PassNAT 面板；
  笔换网后（实测 `10.190.164.62`，已不在 192.168.31.0/24）隧道是唯一入口
- **网页改 frpc 配置走 root 文件桥**：app（`untrusted_app`，读不到 `/data/local/tmp`）只写
  `/data/data/com.veyra.pen/files/frp/frpc.pending.toml`（目录属主 u0_a50 / `0771`，root 写回
  `frpc.view.toml` + `frpc.status` 且 0666），root 侧 5 s 轮询：sha 稳定 + `frpc verify` 通过才
  替换 `/data/local/tmp/veyra/frpc.toml`（旧的转 `.bak`，新配置让 frpc 15 s 内非零退出即回滚）
  并重启隧道；缺 `localPort = 5555` 一律拒绝（除非配置里有 `# veyra-allow-no-adb`）
- **Web 页 HTTP Basic 鉴权**：`web_pass`（`shared_prefs/veyra.xml`）为空 = 不鉴权；
  非空则 `/`、`/api/*` 全要求 `Authorization: Basic`（用户名固定 `veyra`）。
  `ai_key` / `web_pass` / MCP 令牌本身还要“过了鉴权才回明文”：未鉴权的 `GET /api/config` 回 `********`
  （附 `*_set` / `*_masked` 标记），所以没设密码时公网也读不到 AI Key；把 `********` 回传
  `POST /api/config` 表示“不改这个字段”，清空才是删除
  忘记密码用 adb（root）`sed` 掉 `<string name="web_pass">…</string>` 再 `am force-stop` 即可
- **“对话没反应”两个原因（2026-11-08）**：① 通话模式上线后，开麦只剩“长按 203”一条路（`call_mode=1` 时长按 =
  `callToggle`，短按只剩切页），用户短按之后麦克风其实是静音的 —— 按键日志只有 `up short code=4`，整段没有一条
  `AsrLink`/`AiClient`。现在短按 = 切页 + `beginUtterance()`（`MainActivity.handleKey`），长按仍是通话模式开关；
  `callInterrupt()` 在非通话态也 `ai.cancel()`，否则“打断”只停了喇叭、回答还在后台流。
  ② ASR 服务端会**对着房间噪声自己切句**：静音房间 2.3 s 就回 `final="嗯"`，`CoreService.onFinal` 一看非空就跑
  `doAiAsk`，于是一轮完整 AI（`memory-read_memory` 2-6 s + 67 个工具的 prefill）+ “正在思考…”卡半分钟。
  现在 `AsrLink` 用本地电平否决：`heardAny`（PTT，门限 `max(150, noiseFloor+120)`，比收尾门限低一档，免得误杀小声
  说话）/ `turnOpen` / `turnPending`（通话模式自己 `finish` 的那条 final 仍算数，挂断时也补上）三者全 false 就丢弃
  并打 `dropped phantom final`。实测静音短按连丢 4 条「嗯」，`st_ai` 始终 idle；拿笔自己的喇叭当声源（`aec_mode=none`
  + `call_barge_ms=600`）仍能 `barge-in level=4233` → `call turn open` → final 被接受 → AI 接话。
- **Web 页“配置全没了”多半是前端解析错（2026-11-08）**：`web/index.html` 只有一段内联 `<script>`，
  任一处语法错都会让整段脚本不执行 → `load()` 不跑 → 23 个输入框全空，而 `/api/config` 里配置其实完好无损。
  实际两个错：`async async function callSet(on)`（多打一个 `async`）、`function echoTest(src)` 漏 `async`
  （里面有 `await`）。这类错 `adb install` 和 `javac` 都不会报。现在两层防护：`build.sh` 调
  `tools/js-check.py`（抽出内联 JS 做 `node --check`），以及 `tools/web-smoke.mjs`（无头执行页面脚本，
  打桩 `document`/`fetch`，对着真实 `/api/config` 断言 23 个字段都填上、MCP 行渲染出 1 行）。
- **MCP 走 Bearer 令牌**：每个 MCP 服务一个 `token` 字段，`McpClient.post()` 统一加
  `Authorization: Bearer <token>`，覆盖 `initialize` / `notifications/initialized` / `tools/list` /
  `tools/call` 与会话失效后的重握手；`headers` 里显式写了 `Authorization` 时以 headers 为准。
  `rpc()` 在无会话时先 `initialize` 拿 `Mcp-Session-Id`（mcphub 这类实现会以
  `HTTP 400 -32000 “No valid session ID provided”` 拒掉未握手的调用）；stateless 服务器记空标记，
  避免每次调用重复握手
  令牌也算密钥：未鉴权的 `/api/config` 里 `token` 与 headers 里的 `Authorization` 都回 `********`，
  回传时按 url+name（否则按位置）从旧配置还原，占位符本身不会被发出（详见 tools/README.md）
- **TCP adb 5555 常驻**：ramdisk `/init.debug.rc`（由 `/init.rockchip.rc` import）在
  `on early-boot` 与 `property:sys.boot_completed=1` 两处 `setprop service.adb.tcp.port 5555`
  （后者还设 `service.adb.root 1` 并 `restart adbd`）；`frpc.rc` 的 `on boot` 再补
  `persist.adb.tcp.port` / `service.adb.tcp.port`（rk30board 的 `persist.internet.adb.enable`
  触发器没人用，所以 5555 全靠上面两处）；`frpc-loop.sh` 每 10 s 查 `:5555` 是否在 LISTEN，
  掉了就 `setprop ctl.restart adbd`（60 s 节流）
- **当前生效端点（2026-11-04，笔上 `POST :8080/api/config`）**：`asr_base=203.0.113.11:25304`、
  `tts_base=203.0.113.11:15462`（2080ti 公网映射）、`ai_base=https://api.example.com/v1`、
  `gateway_base=192.168.31.88:8765`（**2026-12-02 复核：其实不可达** —— 笔当前在 172.29.165.0/24、无 IPv6，家宽 192.168.31.88 没有公网入口；该字段现已清空）、MCP `https://mcp.example.com/mcp`
  （Bearer 令牌只存 prefs，未鉴权不回显）；`/api/test/{asr,tts,ai,gateway,mcp}` 全 ok，
  实测往返 108 / 123 / 2917 / 53 ms，MCP 侧 67 个工具（playwright / hefeng 天气 / amap / memory）。
  改地址后 WS **即时重连**（`AsrLink` 日志 `endpoint changed …`），无需重启 App
- **Codex 通路改为 hub + agent（2026-12-02）**：`gateway_base` 语义从「宿主机 gateway」变成「**云 hub** 地址」（`hub.py`，可 `wss://域名`），有 codex 的机器跑 `agent.py` **反连** hub，所以家里/公司机器都不需要公网入口；笔端新增 `gateway_token`（hub 的 `pen_token`）与 `gateway_agent`（选哪台 codex 机器），Codex 页顶部有 agent chip 条可点选，Web 页新增「Codex 指令」（`POST /api/codex`）。详见 [gateway-hub-agent.md](gateway-hub-agent.md)
- **MCP 客户端向 oracle-compass 对齐（2026-11-07）**：① 失败退避 —— 某个服务挂了就把它的 url 拉黑 30 s
  （`FAILURE_BACKOFF_MS`），不再每一句话都重新握手、重新超时；② `warmup()` 在 App 起来 / 改配置后
  后台预取目录（通话模式是“用户一开口就要开始算”，那 2-3 s 特别明显）；③ 每个请求带
  `MCP-Protocol-Version: 2025-06-18`；④ **会话 id 按 url+token 存**（换令牌后旧 `Mcp-Session-Id` 会造成
  `tools/list` 能用而 `tools/call` 被拒的怪现象）。
- **MCP 响应解析加固（2026-11-08）**：`McpClient.parseBody()` 取代原来的「取最后一条 `data:`」。
  SSE 一个事件允许把 JSON 拆成多行 `data:`（原逻辑会截成坏 JSON），现在按空行切事件、
  多行累加后取最后一个 JSON-RPC 对象；Content-Type 撒谎（声称 json 实际发 SSE）也照 body 前缀嗅探；
  没有 `result` 但根层直接带 `tools`/`content` 的代理响应按 result 用；json-rpc `id` 改成进程内自增
  （原来 `currentTimeMillis()%100000` 并发下会撞号）。
- **MCP 目录不能在主线拉**：ASR 的 `final` 回调是 post 到主线投递的，`AiClient.ask()` 里同步做
  `tools/list` 会撞 `NetworkOnMainThreadException` → 每轮语音都静默丢掉全部工具（`mcp_tools=0`）。
  现在 `ask()` 把「MCP catalog + 首轮」丢给单线程 `ExecutorService`，实测 `mcp_tools=67`、`st_mcp=up`（2026-11-05）
- **MCP 到 2026-11-07 才真正跑通**：`mcp_tools=67` 只证明目录拉到了，工具其实从来没被正确执行。四个叠加原因（都在 `app/src/com/veyra/pen/AiClient.java`）：
  - **流式 `arguments` 没回填**（决定性 bug）：`chat/completions` 的 `delta.tool_calls[].function.arguments` 是分十几条 delta 送来的，
    旧代码把它们塞进 `argBuf`，但**只有 `responses` 分支会消费 `argBuf`** → `ToolCall.arguments` 永远为 null →
    每次 `tools/call` 都发空参数 → 工具回 ERROR → 模型换工具重试到 `MAX_TOOL_ROUNDS` 用尽 → 表现就是「AI 说我没有工具 / AI 返回为空」。
    现在 `ToolCall` 自带 `StringBuilder args`，由 `Accum.finish()` 统一回填（不再拿 id/idx 当 key）。
  - **工具调用被写在正文里**：该网关/混合思考模型有时不产生结构化 delta，而是把调用当文本吐出来，且 opening tag 会被上游吃掉。
    设备上真存过这样一条 assistant 历史（`<mcphub__hefeng-get_weather_now>` + `<parameter name="city">南京` … `</function>` + `</tool_call>`）。
    现在流式正文一旦命中 marker（`<tool_call>` / `<function=` / `<parameter` / `</function>` …）就把之后的文本切进隐藏区
    （不进 TTS、不进历史），轮末解析成 ToolCall：支持 `<function=NAME>`、裸 `<NAME>`、`{"tool":NAME,"arguments":{…}}` 三种形态；
    name 必须能对上真实工具才执行（`hefeng.get.weather.now` → `hefeng-get_weather_now` 这类漂移做模糊匹配，歧义则拒绝）。
  - **没人告诉模型它有工具**：现在每轮自动前置一条 system prompt（可叠加 Web 的 `ai_system`）：要实时信息就必须真走 function calling，
    禁止把调用写成正文、禁止声称自己没有工具。
  - **工具预算用完后仍然下发 tools**：模型会一路 `finish=tool_calls`、正文永远为空；现在最后一轮不带 tools，逼它用已有结果出正文。
    配套口径（2026-11-07 调整）：`mcp_max_calls` 改成**整次提问的总调用数**（按请求里已有的 tool 结果条数计数，不再每轮重算），
    `MAX_TOOL_ROUNDS=4`；文本伪调用的执行窗口比结构化调用宽一轮（`depth <= MAX_TOOL_ROUNDS`，最深到 5），
    因为该模型正是在预算耗尽那一刻改成写文本调用的；最后一轮若正文仍只是调用格式，替换成一句人话提示，绝不把 XML 念出来。
  - 顺带修：Android `org.json` 的 `optString` 会把 JSON `null` 变成字符串 `"null"`，`content:null` 曾被当正文（TTS 会念「null」）→ 改用 `text()` 取值。
- **`ai_reasoning`（思考强度，2026-11-07）**：Web 页 AI 卡片下拉，`default|none|minimal|low|medium|high|xhigh`（非法值回落 `default`）。
  `chat` 协议下发 `reasoning_effort`、`responses` 协议下发 `reasoning.effort`；`default` 什么都不发（不认这字段的端点不会被搞坏）；
  端点若因这个字段回 400，会自动去掉它重试一次并记住（`refresh()` 时清）。实测 `qwen3.8-flash-next`：
  不下发时 `reasoning_content` 常 250-400 字、末轮能单独拖 60-70 s；`none`/`minimal` → `reasoning=0`；
  **`enable_thinking:false`、`thinking_budget` 该网关直接忽略**，只有 `reasoning_effort` 有效。
- **「一直显示正在思考」（2026-11-07 修，`AiClient` / `McpClient` / `UiHub` / `MainActivity`）**：`ai_reasoning=none`
  确实生效（日志里 `reasoning=0`），慢的是另外三件事，而旧代码把慢变成了黑箱：
  - **`onResponse` 里 `r.body().string()` 先把整个 SSE 读完**：所谓“流式”只存在于解析阶段，模型打完最后一个字，
    笔上才从「正在思考…」跳到正文，TTS 也才拿到第一句。现在 `readBody()` 用 `okio.BufferedSource.readUtf8Line()`
    逐行喂 `feedLine()`，第一个 delta 立刻进 UI/TTS；Content-Type 不是 `text/event-stream` 时先嗅第一行
    （有的网关把 SSE 标成 `application/json`），真非流式仍走原来的 JSON 分支。
  - **每次提问都重新 `initialize` + `tools/list`**：mcphub 实测 2.77 s。`McpClient.catalog()` 现在缓存 10 分钟
    （改配置经 `reset()` 立即失效；只拉到一半的目录不缓存），目录单独一套短超时（connect 4 s / read 8 s）
    加总预算 `CATALOG_BUDGET_MS=12 s`：一个死掉的 MCP 服务不再能把一轮对话拖成分钟。
  - **67 个工具的 schema 每轮全量下发**：`tools/list` 回来 76,991 B，其中 description 占 34,931 B（memory /
    playwright 单条描述就 2-3 KB），这些字节全要 prefill。同一句话：不带工具首字 1.86 s，带 67 个工具 8.8 s。
    现在 `toolsJson()` 把描述截到 300 字（工具名与 inputSchema 原样保留）。
  - 实测同一台笔、同一端点：无工具的 200 字回答 **总 13.2 s / 首字 8.8 s → 总 2.76 s / 首字 0.92 s**；
    带一次天气工具调用的问答 18 s → 5.2 s（工具那两轮该等还得等）。
  - **「正在思考」不再是黑箱**：`UiHub.fireAiStatus()` → `MainActivity.onAiStatus()`，思考行第二行显示当前阶段
    （`准备 MCP 工具…` / `调用工具 X…` / `工具查完，继续生成…` / `模型在推理（思考强度没生效）…`），
    首字到达即清除；`/api/metrics` 的 `ai_activity` 同源。
  - **卡死看门狗**：SSE 连续 90 s（`STALL_MS`）没有任何可用内容（无正文、无工具参数）就断开并报
    「AI 端点 90 秒没有输出任何内容」，不再靠 okhttp 300 s 读超时兜底。
  - `none` 还会在 system prompt 追加「本轮不开启思考：不要输出推理过程，直接给答案」，压混合思考模型的输出欲。
- **通话模式（2026-11-07，「像打电话一样实时交流」）**：长按菜单键(203) 进入/挂断，麦克风常驻，不再“说一句等一句”。
  - **不能一路推流**：第一版栽在这里 —— 常驻推流后 ASR 服务端自己的 VAD 会对着房间噪声切句（实测每 ~1.8 s 一个
    `final`，全是「嗯」），AI 回答「嗯」，回答又被麦克风听见 → 自我对话。现在 `AsrLink.callFrame()` 本地分句：
    **句子开了才上传**，开句前 `{"type":"reset"}`，静音 `call_vad_ms`（默认 600 ms）后 `{"type":"finish"}`；
    开句用 18 帧（3.6 s）preroll 环形缓冲补回触发前 400-800 ms（语音打断时只取 2 帧）。
  - 门限：安静时 `max(500, noiseFloor*2 + 300)`；`noiseFloor` 在播报中/播报后 2.5 s 内**不学习**（否则 AI 自己把底噪抬高）。
  - **语音打断默认关闭（`call_barge_ms=0`）**，这是实测结论：这支笔的麦克风在软件 AEC 之后仍然听见自己喇叭
    1000-4300 的电平（同一帧区间内 level=1853/502/26/1034/2487…，响度和人说话相当），
    任何“人能插话”的门限同时也让它自己掐断自己、再回答自己听见的词（真存过 `final=一条肠`、`final=第三遍` 这种）。
    所以现在：播报中/播报后 2.5 s 内**一律不开句**，打断请用**短按 203**（`callInterrupt()`：停 TTS + `ai.cancel()`）；
    想要语音打断就在 Web 页把 `call_barge_ms` 设成 600 左右（同时起播后 1 s 内不允许打断，门限跟着
    实测回声均值 `echoLevel+900`，播报后 2.5 s 内 `echoLevel+500`）。
  - 两个自己挖的坑（都修了，留个记录）：① 计数清零条件写成 `voiceRunMs < callBargeMs` → 播报中永远打不断；
    ② `call_barge_ms=0` 时 `need=0` → **没声音也开句**，又是一串「嗯」。判据现在是
    `need = speaking ? max(call_barge_ms, 160) : 160`，并且 `speaking && !bargeOn` 直接 return。
  - **自动挂断**：通话里连续 180 s（`CALL_IDLE_HANGUP_MS`）没有任何一句 → `onCallIdle()` → 挂断（实测 180.065 s 生效），
    麦克风还给系统和电池；挂断时顺手 `ai.cancel()` + 停 TTS，半截回答不会念完。
  - 配置：`call_mode`（默认开）、`call_vad_ms`（600）、`call_barge_ms`（0=关闭语音打断）。
    `POST :8080/api/call {on:"1"|"0"|"toggle"|"interrupt"}` 远程接听/挂断/打断 —— **必须走协议**：
    这台固件上 `input keyevent --long 4` 的 down/up 只差 3 ms，adb 模拟不出真长按；但
    `com.veyra.keys.Inject <code> <holdMs>` 注入的是带真实时间戳的按键（2026-11-08 实测 `Inject 4 900`
    → `LONGPRESS fired pending=4` → `st_call=on`，`Inject 4 60` → `up short` 走短按打断），按键路径可远程验证。
  - 可观测量：`GET :8080/api/metrics` 里新增 `st_call` + `call_level` / `call_floor` / `call_threshold`
    （每 2 s 打一条 `AsrLink: call level=… floor=… echo=… threshold=… turn=… speaker=quiet|busy|tail`），隔着 frp 就能调门限。
  - UI：AI 页顶部横条「通话中 · 直接说话就行 · 短按 203 打断 · 长按 203 挂断」；回答播完回 LISTENING 而不是 IDLE。
    `call_mode=0` 时长按 203 退回原来的“按住说话、松手等静音”。
  - 实测收口（aec_mode=sw，call_barge_ms=0，三段 8-15 s 长播报连播）：**误触发 0 次**（`barge-in`/`call turn open`/`asr final` 均为 0），
    播报全部完整播完（`stream done … played == fed`）；关掉 AEC 做正向验证时，语音打断路径能正常触发
    （`barge-in level=2137` → 停 TTS → ASR 回文本 → AI 接话）。
- **`/api/test/ai` 误报（2026-11-07 修）**：它发 `stream:false, max_tokens:1`，该网关回
  `choices[0].message.content = null` 加一段 `reasoning_content`，`extractMessage` 取不到正文就报
  「响应不含 choices」，看着像 AI 端点坏了。现在用 `AiClient.hasChoice()` 判定端点存活，正文为空只提示
  「chat ok（正文为空，模型只回了思考字段）」，实测 `{"ok":true,"ms":2397}`。
- **`POST :8080/api/ask`（Web「AI 试问」）**：走真实 MCP，但**不带语音历史、不写入历史、不播报**
  （`ask(text, cb, remember=false, useContext=false)`），回 `{ok, ms, text, tools[], detail}`；鉴权规则与其他接口一致。
  排 MCP 现在只看这一处 + `logcat -s AiClient:V`：每轮打
  `round depth=… finish=… text=… reasoning=… tools=… calls=… hidden=… effort=…`，
  外加 `tool <name> args=…`、`tool <name> -> <结果前 120 字>`、`recovered N text tool call(s): …`（文本伪调用被救回时才出现）。
- **TTS「天气不播报了」的两个根因（2026-11-07 修，`app/src/com/veyra/pen/TtsEngine.java`）**：
  1. **TTS 服务发完 `{"type":"end"}` 不关 socket**（实测 socket 再挂 12 s 仍 OPEN）。旧代码只在
     `onClosed`/`onFailure` 里推进队列 → 一条回答**只播第一句**，之后 `st_tts` 永远 `up`、`/api/metrics`
     里长期显示「播报中」。现在收到 `end` 就在**同一条 socket** 上发下一句（该服务支持同 socket 连续/
     流水线请求，实测第二句首包只多 ~0.5 s），`PREFETCH=2` 句在飞，句间不再断流；socket 静默 15 s
     判死、把没回话的句子回队重发。
  2. **空转的 `AudioTrack` 会被 AudioFlinger 摘掉**（`BUFFER TIMEOUT: remove(4096) from active list`），
     HAL 紧跟着 `close device`，此后 `write()` 全进黑洞 = **彻底静音**；而旧 `finishWhenDrained()` 的判据
     `head < Integer.MAX_VALUE` 恒真 → 音轨永不释放、状态永不回 `idle`，下一条回答就写进这条死音轨。
     现在音轨**在第一个 PCM 字节才创建**，`getPlaybackHeadPosition() >= framesWritten` 立刻释放；
     AI 工具轮次空档 >2.5 s 也主动释放、下一句重建（`ensureTrack` 里顺带重置 AEC 参考会话）。
  3. 播报文本先过 `Md.speakable()`：`**` `#` `|` 表格线、``` ``` ``` 代码块、`<svg>` 都不再被念出来。
- **短句播报「完全没声」的真因（2026-12-03 查清，`TtsEngine.ensureTrack/writePcm/keepAlive`）**：
  为了给句间间隙垫底，AudioTrack 缓冲曾放大到 **192 KB（≈4 s @24k mono）**，结果**短回答反而一句都不出声**：
  数据一次性写进大缓冲后客户端不再发布，mixer 在 play() 后 ~600 ms 把这条轨道移出活动列表
  （`BUFFER TIMEOUT: remove(4096) from active list`），`getPlaybackHeadPosition()` 永远 0，
  `fed 29760~61440 frames, played 0` —— 这不是日志误报，是真的没出声（同段文字改成 32 KB/48 KB 缓冲后
  `played == fed`，且 `BUFFER TIMEOUT` 计数 0；对照 `dumpsys media.audio_flinger` 的 `framesWritten`
  增量能直接量出 HAL 到底播了多久，2.5 s 的句子对应 0 帧、7 s 的句子对应完整时长）。
  **现在的做法**：设备缓冲只留 **1 s**（`minBuf*4` 与 `OUT_RATE*2` 取大），句间间隙由 **keeper** 补：
  一条播报没结束前，若 40 ms 内没有真 PCM 就写 60 ms 静音（`keepAlive`，60 ms 一跳），
  既保证持续发布（不会被摘出活动列表）又不会 underrun；另外 `play()` 改在**预灌 ≥0.3 s PCM 之后**才调
  （`startTrack()`，短于预灌量也在 `finishWhenDrained()` 里补一次 play），并且写轨统一加锁串行。
  实测（公网网关 TTS）：短句 `fed 43680 played 43680`、长句 `fed 210240 played 210240 (8 s)`、
  两句之间实测等待 2.04~2.22 s 由 keeper 跨过，`BUFFER TIMEOUT` 0 次、`previous underrun` 0 次；
  codex 短回答自动播报与「播报」键重播都 `played == fed`（之前正是这批 ≤2.6 s 的回答全哑）。
  验证口径：`logcat -s TtsEngine:V` 每句打 `chunk#N done: … -> …ms`，收尾打
  `stream done: N chunk(s), … fed 637440 frames, played 637440 (26 s)` —— **played==fed 才是真出声**；
  同时段不应再出现 `BUFFER TIMEOUT` / `releaseBuffer() … underrun`。
  实测（公网 TTS + frp 隧道）：6 句天气回答连续播完 26.5 s，零 underrun，播完 `st_tts` 回 `idle`。
- **播报「隔十几秒才出声 / 句间静音」的第三个根因（2026-12-03，`TtsEngine.pump/httpPlayer/padTrack`）**：
  `io` 是**单线程** executor，而播放循环 `httpPlayer()` 里的 `AudioTrack.write()` 是阻塞的、一占就是整条回答的
  时长 → 期间所有新的 `pump()`（流式回答的下一句、新一轮回答）都排在它后面。实测一轮 AI 回答的 TTS 请求在
  文本就绪 **11.5 s** 之后才发出，那 11 s keeper 持续往开着的音轨灌静音
  （`stream done: fed 511199 frames, played 511199 (21 s)`）。现在：播放器跑在独立 `tts-player` 线程上，
  `ttsGen` 代际号让被打断的旧循环立刻撒手（不再往新会话的音轨写残音），`ensureTrack()` 加锁（keeper 与播放器
  会同时到达），PCM 从「每 60 ms 复制一次整个缓冲区」改成按到达顺序 poll 小块（20 s 回答原先每跳要拷 ~900 KB），
  静音补齐改成 **`padTrack()` 按音轨里实际还压着多少帧**决定（目标 0.3 s），keeper 只在播放器不在场时出手 ——
  两个写入者各灌 60 ms 静音既会在句中插静音（听着像结巴），又追不上 DAC（实测 `BUFFER TIMEOUT` 与
  `releaseBuffer() … underrun` 各 1 次，发生在 play() 后 ~0.6 s）。
  改完实测（New API `tts-1`）：三句话 4~5 包并行合成 → `stream done: fed 577920 frames, played 577920
  (24 s: 24 s speech + 0 s padding)`，`BUFFER TIMEOUT`/`underrun` 0 次、播放期间 keeper 0 跳；短句仍
  `fed 43200 played 43200 (1 s: 1 s speech + 0 s padding)`；连着两轮 AI 回答不再排队 11 s（第二轮 1.2 s 内出声）。
- **`POST :8080/api/speak {text}`（Web「试听（笔上朗读）」/ 回答卡片里的「朗读（笔上）」）**：
  把文本直接送去 TTS 引擎播报（text 为空 = 重播上一条），隔着 frp 隧道就能验播报，不必走到笔跟前。
- **回答渲染（2026-11-07）**：Web「AI 试问」结果不再 `white-space:pre-wrap` 贴原文，改 `mdHtml()` 渲染
  markdown（标题/列表/表格/引用/代码/链接），并且 **SVG 真渲染**：内联 `<svg>` 与 ``` ```svg ``` ``` 代码块
  都提成 `.svgbox`，剥掉 `<script>`、`on*=`、`javascript:`（其余 HTML 一律转义）。
  笔屏走 `Md.toHtml()` + `Html.fromHtml`（标题/粗斜体/列表/链接/行内码，表格降级成「a · b」行）；
  TextView 光栅化不了 SVG，笔屏显示「［SVG 图：笔屏不能显示，Web 页可看］」占位。
  顺带修两个 UI 问题：答案区外面套 `ScrollView`（长回答不再被裁），`aiCenter` 由 `MATCH_PARENT` 改
  `weight=1` —— 之前「历史 / 清空」整行被顶出屏幕外（实测截图里根本看不见，现在可见可点）。
- **2026-11-07 实测（`effort=none`）**：`现在北京几度？只用一句话回答` → `tool mcphub__hefeng-get_weather_now args={"city":"北京"}` →
  和风真实 JSON → 答「北京现在6°C，阴，体感2°C。」（`round depth=1 finish=stop`）。
  端到端 20-90 s：网关末轮偶尔单独 60 s+，且 67 个工具的 schema ≈62 KB 每轮都算 prompt——真要提速，下一步是做工具白名单/按名过滤。
- `/system` 是 `mmcblk1p11` 的 ext4，`mount -o remount,rw /system` 后写入**重启后保留**（kl、`etc/init/veyra.rc` 均已验证）
- **ts500sup 服务**（`/system/etc/init/ts500sup.rc`，2026-10-25 添加）：
  `class main / user root / seclabel u:r:su:s0`，运行 `/data/local/tmp/ts500/supervise.sh`
  （v8：单实例 pidfile 守护、`oom_score_adj -1000`、崩溃 2 s 循环拉起）
- **KeyHold daemon**（`KeyHold.jar` → `app_process com.keyhold.Ts500Daemon`）：
  全局**侧滑 BACK** + 触摸注入（`inject ready / touch device ready`；
  `configureBlocking` 方法缺失报错可忽略）
- 脚本集：`daemon.sh / launch.sh / kill.sh / restart.sh / restart_v8.sh / canary.sh / inspect.sh`
  （canary 用 `ts500.exec.*` property 打点）
- **p6（`boot` by-name，32 位 ARMv7 镜像）补丁**（注意：设备实际从 p5 64 位内核启动）：
  - 原始镜像备份 `/data/local/tmp/p6_prepatch.img`
    （SHA-256 `49046a5d…`）
  - 当前 p6 = `p6_patched_v7.bin`（SHA-256 `12694c391a6919cabf0ca31080e5d870108372a3f01d0b908a36e478b0c88cfc`，
    与当前 `/dev/block/mmcblk1p6` 完全一致）
  - 与原镜像差异约 1.47 MB（4.4%）；p6 内核为 **4.9.x ARMv7**（**非**当前运行的 p5 内核）
  - `p6.cpio` / `live_p6.cpio`：p6 的 ramdisk 展开
- **spen（笔尖）相关**：`/data/spen_key_cap.bin`（400 B 校准数据）、
  `/data/local/tmp/cap_spen.pcap`（80 KB 抓包）
- **dosmono（学知识扫描笔）App 已卸载**（`cleanup_dosmono.sh`）：
  删 `com.dosmono.scanningpen/upgrade`、`/sdcard/{dosmono,ctnmt,hwdict,ocr,scan,YunYi,msc,excerpt,picture}`、
  `/oem/pre_set`；`/etc/hosts`（曾注入 `textin` 域）已恢复
- 残留工作目录：`/data/local/tmp/ts500/`（日志 `daemon.log` / `supervise.log` / `supervise.pid`）

## 8. 已安装应用（73 个）

**厂方 / 定制**
| 包名 | 版本 | 说明 |
|---|---|---|
| `com.ts500.launcher` | 1.0（targetSdk 33） | 定制启动器（AppDrawer，当前 home） |
| `com.xuezhiyou.scanpen.camcali` | 1.0 | 相机标定 App（`/oem/bundled_persist-app/CamCali`，77 MB APK+lib） |
| `android.rockchip.update.service` | — | Rockchip OTA/升级 |
| `com.DeviceTest` | 8.1.0 | 硬件测试 |
| `com.cghs.stresstest` | 4.4-20190722-8.1 | 压力测试 |
| `com.topjohnwu.magisk` | **28.1** | Root |

**系统**：标准 AOSP 8.1 集合（settings / systemui / launcher3 / camera2 /
pinyin IME / latin IME / svox pico / Google TTS / webview 61.0.3163.98 /
mms / phone / print / nfc(壳) / bluetooth / companiondevice 等）。
**已卸载**：`com.dosmono.scanningpen`、`com.dosmono.upgrade`（2026-10）。

## 9. 内核 / 启动 / 板级外设

- **内核**：4.4.138（Rockchip BSP `#211`，2020-11-16，aarch64）
- 启动链（eMMC）：`uboot`(p1, LOADER/SPL) → `trust`(p2, BL3X/ATF) →
  `resource`(p4, DTB) → **`kernel`(p5, KRNL: 64 位 zImage + ramdisk)** → init
- 关键内核模块：`mali`、`cywdhd`、`rtk_btusb`、`dwc_otg`、`cifs`、
  `encic_i2c`、`cst3xx`、`aw87519_pa`、`rk808`（rk817 PMIC）、`fiq_debugger`、
  `ramoops`、`drm`/`rockchip-drm`、`vpu_combo`、`hevc_service`、`ieep`（IEP）
  （`bifrost_kbase` 已编译但未绑定）
- **视频**：HEVC 编码（`ff440000.hevc_service`）+ VPU 解码（`ff442000.vpu_service`，
  `vpu_combo`）
- **I2C ×4**：0x20 RK817(PMIC/codec)；0x35 `encic-i2c`（笔定制 IC，`/dev/encic-dx8`）；
  0x55 触摸 CST3xx；0x58 功放 AW87519
- **SPI ×2**（ff1d0000/ff1d8000）；**UART**：ttyFIQ0(FIQ 调试串口) + ff158000/ff160000/ff168000/ff170000/ff178000
- **USB**：DWC2 OTG（`ff300000.usb`），当前 gadget **`mtp,adb`**；EHCI/OHCI（ff34/ff350000）
- 其它：GMAC(ff360000, 未布线)、LVDS(未用)、PWM ×8、SARADC(按键)、TSADC(温度)、
  RTC(32.768k)、OTP、watchdog、ramoops、IIO 设备、GICv2、24 MHz/32.768k 晶振
- 温控（2026-10-26 采样）：SOC 43.2 °C、GPU 42.7 °C、电池 18.8 °C（3 个 thermal zone）

## 10. 调试速查

```bash
# 连接（当前笔 IP 192.168.31.8；adb over Wi-Fi 慢/易掉，必要时 kill-server + connect）
adb connect 192.168.31.3:5555        # Wi-Fi（5555 常驻监听）
adb shell                            # 直接 root（u:r:su:s0）

# 常用
adb shell getprop ro.build.fingerprint
adb shell dumpsys media.camera       # 两路摄像头参数
adb shell dumpsys wifi               # Wi-Fi/信号
adb shell dmesg | grep -iv macevent  # 内核日志（dmesg_restrict=0）
adb shell logcat -b kernel          # kernel ring
adb shell cat /proc/interrupts      # 外设 IRQ 映射
adb shell ls /sys/class/input/       # 输入设备
adb shell /data/local/tmp/veyra/frpc-ctl.sh         # 隧道状态（init.svc.veyra_frp / frps 连接 / :5555）
adb shell 'tail -30 /data/local/tmp/veyra/frpc.log'  # frpc 日志（登录 / start proxy success / 重连）
adb shell 'setprop ctl.restart veyra_frp'            # 改了 frpc.toml 或 frpc 后重启隧道
adb root && adb devices             # 重连

# Veyra keyd（按键守护）
adb shell /data/local/tmp/veyra/keyd-ctl.sh
adb shell 'setprop ctl.restart veyra_keyd'
adb shell 'tail -f /data/local/tmp/veyra/keyd.log'
# 模拟物理按键（只能注入 keybit 里的 code：114/115/202/203）
adb shell 'sendevent /dev/input/event2 1 203 1; sendevent /dev/input/event2 0 0 0; \
           sleep 1.2; sendevent /dev/input/event2 1 203 0; sendevent /dev/input/event2 0 0 0'
# 麦克风通路
tinymix 0            # Playback Path（播放时应为 >SPK）
tinymix 1            # Capture MIC Path（`>` 前缀 = 当前值）
tinymix 1 1          # Main Mic

# 播裸 PCM（24k mono s16le，如 /ws/tts 的响应）：走 AudioTrack = App TTS 同一条通路
adb shell 'app_process64 -Djava.class.path=/data/local/tmp/veyra/veyra-keys.jar \
  /system/bin com.veyra.keys.Play /data/local/tmp/veyra/reply.raw 24000 1'
#   真在播的标志：`done in … ms, head=2995 ms`（head 跟着音频时长走）
#   `playback stalled at 0 ms` = 输出流卡死，不出声
# 想让笔的"麦克风"听到一段真实语音（不用人对着笔喊）：Play 的同时 POST :8080/api/audio_test，
#   或 sendevent 长按 203 进聆听 + Play（2026-11-03 实测公网 ASR 自听识别出「请帮我」）

# TS500 守护（厂商，勿动）
adb shell /data/local/tmp/ts500/inspect.sh
adb shell /data/local/tmp/ts500/restart_v8.sh
adb shell 'tail -f /data/local/tmp/ts500/daemon.log'

# 分区备份/回滚
adb shell dd if=/dev/block/mmcblk1p6 of=/sdcard/p6.img
# p6 原始备份: /data/local/tmp/p6_prepatch.img
```

## 11. 采集方法（可复现）

本文档全部数据来自 ADB shell（root），主要来源：
`getprop`、`/proc/{cpuinfo,meminfo,cmdline,interrupts,version,net/*}`、
`/sys/{block,devices/class,firmware}`、`/proc/device-tree`、
`dumpsys {media.camera,wifi,battery,bluetooth_manager,surfaceflinger,sensorservice}`、
`getevent -p`、`pm list packages`、`/dev/block/by-name`、`sha256sum`。
