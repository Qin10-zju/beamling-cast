# Beamling 协议规范 v3

> 对应实现：`android/src/com/beamling/app/ReceiverActivity.java`（接收端）、`CastService.java`（Android 发送端）、`pc/cast.py`（PC 发送端）。三处必须保持一致。
> 所有多字节整数为**大端**（Java `DataOutputStream` 字节序）。

## 0. 总览

```
发送端（Android / Windows） ── TCP 8765 ──▶ 接收端（Android 投影仪/电视）
                                            │  MediaCodec 硬解 → SurfaceView
                                            │  AAC-LC 硬解 → AudioTrack
接收端 ── 36 字节反馈包（仅协商 bit3） ──▶ 发送端
局域网 ◀── UDP 8766 探测/应答/广播 ──▶ 发送端
手机 ◀── HTTP 8767 /version /Beamling.apk ── 接收端（自更新）
```

- 纯局域网直连；单客户端（投屏中第二路连接被立即关闭）；`TCP_NODELAY`，发送缓冲 256 KB。
- 视频：H.264 (`video/avc`) / H.265 (`video/hevc`，仅当发送端存在 HEVC 编码器)。音频：AAC-LC 48 kHz 立体声 192 kbps。
- 向后兼容：v0.8.0 起协议标识（`BLST` / `BEAMLING`）与包名（`com.beamling.app`）统一为 Beamling；与改名前的内部 v0.6/v0.7 构建（`MCST` / `MINICAST`）**不互通**，收发两端需同为 v0.8.0+。帧布局与反馈机制沿用协议 v3（见 §8）。

## 1. 握手（发送端 → 接收端，连接开头一次）

```
int    MAGIC      = 0x424C5354  ("BLST")
int    width      视频宽
int    height     视频高
int    codecId
         bit0 : 1 = HEVC，0 = H.264
         bit1 : 1 = 高清抗抖缓冲（视频队列 6 帧），0 = 低延迟（2 帧）
         bit2 : 1 = header 末尾带 4 位投屏码（v0.6+ 必填）
         bit3 : 1 = 发送端支持接收端反馈通道（v0.7+，可选）
int    csd0Len ; bytes csd0   （SPS / VPS+SPS，Annex-B 含起始码）
int    csd1Len ; bytes csd1   （PPS，Annex-B）
int    audioPresent (0/1)
if audioPresent == 1:
       int sampleRate (48000) ; int channels (2)
if codecId & 4:
       int pin   （4 位投屏码，与接收端等待界面一致）
```

接收端 header 阶段读超时 10 s。失败处理：

| 情况 | 接收端行为 | 若 `codecId & 8` |
|---|---|---|
| 无 bit2（旧协议） | 关连接并提示"需要新版客户端" | 先发错误反馈 `errCode=2` 再关 |
| PIN 不匹配 | 关连接并提示"投屏码错误"；同 IP 60 s 内错 5 次后锁 30 s | 先发错误反馈 `errCode=1` 再关；锁定期间 `errCode=4` |
| 投屏中第二路 | 立即 close（不读 header） | 无（发送端按连接断开处理） |

错误反馈包：36 字节，`flags=0x02`，`errCode` 见 §3，其余字段为 0 / -1。

PIN 限速（v0.8.2）：同一来源 IP 在 60 s 窗口内失败 5 次后锁定 30 s；锁定期间不校验 PIN，直接回 `errCode=4` 并断开；锁定到期重新计数，成功连接清零。

## 2. 流帧

```
byte  type
int   len
[long ptsUs  仅 type=3 / 4]
bytes data[len]
```

| type | 含义 | data |
|---|---|---|
| 0 | 视频访问单元（无时间戳，旧格式） | Annex-B（可能多个 NAL） |
| 1 | 音频帧（无时间戳，旧格式） | 裸 AAC-LC 帧（无 ADTS 头） |
| 2 | 调试文本 | UTF-8 |
| 3 | 视频访问单元 + `ptsUs` | 发送端单调时钟微秒（`System.nanoTime()/1000` / `time.monotonic_ns()//1000`） |
| 4 | 音频帧 + `ptsUs` | 同上 |
| 5 | 视频重配置（旋转/尺寸变化） | `int w, int h, int len0, csd0, int len1, csd1` |
| 6 | 心跳 | `long` 发送时刻 us（8 字节）；接收端只刷新活跃时间，若启用反馈则立即回包（§3） |

约束：
- `len` 必须 `> 0` 且 `<= 8 MiB`。
- **心跳兼容旧接收端**：旧端读到 type 6 会刷新活跃时间后忽略；`len=8` 通过长度校验。
- **静止画面**：Android `MediaCodec` Surface 输入在画面无变化时不产帧；发送端独立线程每 500 ms 发 type 6 心跳，防止接收端 6 s 空闲看门狗误判断线。
- 接收端视频队列 `VQueue` 有界（低延迟 2 帧 / 高清 6 帧）：队列满时整段清空并进入 dropping，**直到下一个关键帧才恢复**（不单丢 P 帧，避免参考链断裂）。关键帧判定：H.264 NAL type 5；HEVC NAL type 16–21。
- 重配置：接收端更新 `VideoCfg`（版本号 +1）、按新宽高比重排 `SurfaceView`、重建解码器并 `requireKey()`（清空队列等关键帧）。
- 音画同步：接收端把视频/音频 `ptsUs` 传入解码器；音频线程记录最近音频 pts `lastAudioPtsUs`；视频输出帧若 `lastAudioPtsUs - videoPts > 150000 us` 则丢弃不渲染（音频为主钟）。`pts=0`（旧发送端）跳过判断。`AudioTrack` 缓冲 `max(minBufferSize*2, 8192)` 约 30–50 ms。
- Android 端音频只使用 `AudioPlaybackCapture`（系统播放内录，Android 10+ 且授予 RECORD_AUDIO），不会打开麦克风。

## 3. 反馈通道（接收端 → 发送端）

仅当 `codecId bit3=1` 时启用。接收端每 **200 ms** 发一包；收到 type 6 心跳时**立即**追加一包（回显该心跳时间戳，用于精确 RTT）。固定 36 字节：

| 偏移 | 类型 | 字段 | 说明 |
|---|---|---|---|
| 0 | byte | magic | `0x5A` |
| 1 | byte | flags | bit0 有音频；bit1 错误拒绝；bit2 needKey（解码器重建/等关键帧）；bit3 高清模式 |
| 2–3 | short | reserved | 0 |
| 4–7 | int | qdepth | 接收端视频队列当前深度（0–6） |
| 8–11 | int | errCode | 0 正常；1 投屏码错误；2 需要新版客户端；3 预留（接收端忙）；4 投屏码尝试次数过多（锁定中，v0.8.2） |
| 12–15 | int | videoAgeMs | 接收端距上一帧视频到达的毫秒数；尚无视频为 -1；≥1500 视为静止 |
| 16–23 | long | pingEchoUs | 最近一次心跳里携带的发送时刻 us |
| 24–31 | long | lastVideoPtsUs | 最近视频帧 pts（诊断） |
| 32–35 | int | sessionMs | 接收端会话运行毫秒（诊断） |

发送端处理：
- **断线感知**：反馈读线程 EOF/异常且非主动停止 → 立即结束并关 socket（秒级发现，而非等 TCP 超时）。
- **错误映射**：`flags & 2` → `errCode` 转为用户可读原因并终止会话。
- **延迟**：`RTT = nowUs - pingEchoUs`（心跳即时回包时成立）；`端到端延迟 ≈ videoAgeMs + RTT/2`；无视频流时为 -1（显示"静止"）。
- **needKey**：`flags & 4` → 发送端调用 `MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME`（限频 350 ms）。
- **ABR（Android 发送端）**：
  - 慢：`latency > 350 ms` 或 `qdepth > 5` 连续 3 个反馈（≈0.6 s）→ 目标码率 ×0.85（下限为基准 45%）并请求关键帧；
  - 快：`latency < 130 ms` 且 `qdepth <= 1` 连续 15 个反馈（≈3 s）→ ×1.15 + 100 kbps，最多回到基准；
  - 通过 `MediaCodec.PARAMETER_KEY_VIDEO_BITRATE` 生效；设备不支持时关闭本会话 ABR，不影响投屏。
- PC 发送端不做动态码率，仅使用反馈做延迟/队列显示与断线/错误处理。

## 4. 发现（UDP 8766）

- 接收端绑定 8766：
  - 每 1.2 s 广播 `BEAMLING|8765|MODEL`；
  - 收到以 `BEAMLING_DISCOVER` 开头的探测包 → 单播回复 `BEAMLING|8765|MODEL|<version>` 到来源地址/端口。
- 发送端：向 `255.255.255.255:8766`（以及本机 `/24` 定向广播，多网卡 Windows 更可靠）发 `BEAMLING_DISCOVER|...`，同时监听同 socket（或临时端口）上的单播应答与广播；收到首台后继续等待 ~0.7 s 以发现多台设备。正常接收端 **< 200 ms** 发现。返回字段分隔符 `|`：`[0]=BEAMLING, [1]=tcpPort, [2]=model, [3]=version(可选)`。
- 发送端也可以手动输入 IP（PC：`--ip`，GUI 输入框；手机：手动输入 IP）。

## 5. 画质档位

| 端 | `--mode` | 名称 | 分辨率（长边/宽） | 码率 | 队列 | `codecId bit1` |
|---|---|---|---|---|---|---|
| Android | quality=0 | 流畅 | 长边 ≤ 720 | H.264 4M / H.265 3M | 2 帧 | 0 |
| Android | quality=1（默认） | 标准 | 长边 ≤ 1080 | 9M / 6M | 6 帧 | 1 |
| Android | quality=2 | 超清 | 长边 ≤ 1080 | 14M / 10M | 6 帧 | 1 |
| PC | `latency` | 流畅 | 宽 1280（720p） | 4M | 2 帧 | 0 |
| PC | `hd`（默认） | 标准 | 宽 1920（1080p） | 9M | 6 帧 | 1 |
| PC | `ultra` | 超清 | 宽 1920（1080p） | 14M | 6 帧 | 1 |

- Android 编码器参数：30 fps、GOP 1 s、Surface 输入；尝试 `KEY_LATENCY=1`、`KEY_OPERATING_RATE=30`、`KEY_PRIORITY=0`、`prepend-sps-pps-to-idr-frames=1`、CBR；若 `configure` 被厂商拒绝则自动回退基础参数重试。
- PC 编码参数：ffmpeg `gdigrab` 抓主屏（`--screen auto`：DPI 感知 + `GetSystemMetrics`；或显式 `WxH`）→ `scale`（流畅 `fast_bilinear`，标准/超清 `bicubic`）→ `libx264 -preset ultrafast -tune zerolatency`（无可用 x264 时回退 `h264_nvenc -preset p1 -tune ull`）→ `h264_metadata=aud=insert`、`-flush_packets 1`；30 fps、GOP 15、无 B 帧；音频 `soundcard` WASAPI loopback 20 ms 块 → AAC 192 k。
- PC 有界发送队列（`maxsize=90`）：队列 ≥ 24 时非关键帧丢弃并计入 `dropped`；关键帧到来且积压时清空积压队列，从该 IDR 重新开始。音频与心跳直写（不经过视频队列）。
- 旋转（Android 发送端）：`DisplayManager.DisplayListener` 置标记 → 新建编码器/输入 Surface → 复用同一个 `VirtualDisplay` 执行 `setSurface(newSurface)` + `resize(w, h, dpi)`（Android 14+ 每个 MediaProjection 令牌只允许创建一次 VirtualDisplay）→ 释放旧编码器 → 新编码器格式变化时发 type 5。尺寸按当前方向取长边 ≤ 档位上限并取偶数。
- 投屏中画质热切换（v0.11.5）：档位不是只能在开局选定。UI 调 `CastService.requestQuality(q)` 置 `pendingQuality`，主循环与旋转共用同一条重建路径（`if (rotatePending || pendingQuality >= 0)`）：更新 `MAX_W`/码率与 `curQuality` → 复用 `VirtualDisplay` → 重建 `MediaCodec` → 新 SPS/PPS 到位后发 type 5 `reconfig`（尺寸 + csd-0/csd-1）。PC 端等价做法是 `cast.py --control-file <file>` 每 0.3 s 读档位名（`.beamling.mode` 由 `cast_gui.py` 写入），热重启 ffmpeg 并在新 SPS/PPS 到齐后发同一个 type 5。**不新建 TCP 会话、不重发 header、不重新申请 MediaProjection 授权**；接收端收到 type 5 后按新尺寸/csd 重建解码器（见 §接收端解码流程）。

## 6. 接收端超时与状态

- header 阶段 `SO_TIMEOUT = 10 s`；进入流阶段后改为阻塞读（无超时），由独立看门狗线程每 400 ms 检查 `now - lastAny`：
  - `> 6000 ms` 无任何帧（含心跳）→ `endReason = "投屏已中断（超时未收到数据）"`，关闭 socket，回等待页显示红字；
  - 正常 EOF → 安静回等待；连接 reset 等 → "连接已中断"；用户主动点"断开本次投屏" → 安静回等待（不报错）。
- 解码看门狗：有输入（1 s 内有输入）但 4 s 无解码输出 → 重建解码器并置 `needKey`。
- 接收端内部线程：`accept`、`session`（含 `reader`、`watchdog`、`feedback`、`vdec`、`adec`）。每次会话使用局部队列/时钟/原子标志，旧会话不会污染新会话。
- 发送端反馈读线程（v0.10.0）：收到接收端首包后启用 4s 读超时；接收端每 200ms 一包，超时即判定链路中断（WiFi 静默断开/投影仪异常退出），写入可读错误并由 `SenderActivity` ticker 显示。
- 发送端 UI ticker（v0.10.0）：`enterCastingUi()` 直接启动 250ms ticker，不依赖 `onResume`；投屏中断后自动回到准备页并显示错误横幅。

## 7. 自更新（HTTP 8767，接收端提供）

| 请求 | 响应 |
|---|---|
| `GET /version` | `200 application/json`：`{"versionCode":23,"versionName":"0.10.0","size":<bytes>,"sha256":"<64hex>"}`（取自接收端已安装 APK；每次按当前文件重新计算，响应带 `Cache-Control: no-store`） |
| `GET /Beamling.apk`（别名 `/MiniCast.apk`、`/beamling.apk`） | `200 application/vnd.android.package-archive`，完整 APK 字节（`Cache-Control: no-store`）。`/MiniCast.apk` 兼容更名前 MiniCast v0.7.0 旧发送端的更新器 |
| `GET /sleep` | `200 application/json`：`{"ok":true}` 或 `{"ok":false,"error":"no_permission"}`；先回包，随后 `goToSleep()`（需 `DEVICE_POWER`）或 `DevicePolicyManager.lockNow()`（需设备管理激活）让设备进入系统休眠/待机 |
| `GET /wake` | `200 application/json`：`{"ok":true}`；点亮屏幕 30 秒并拉起接收界面（不建立投屏会话） |
| `GET /focus` | `200 application/json`：`{"ok":true}` 或 `{"ok":false,"error":"busy_casting\|no_focus_app"}`；等待态下确保 `sys.threeto.bootcompleted=1` 并拉起厂商对焦组件 `com.threeto.autofocus/.MainActivity`（约 10–20 秒，完成后自动回到接收界面）；投屏中拒绝 |
| `GET /key`（v0.11.0，v0.11.2 修复注入模式） | `200 application/json`：`{"ok":true}` 或 `{"ok":false,"error":"bad_code\|bad_pin\|no_key_inject"}`；参数 `code=<KeyCode>&repeat=<1..20>&pin=<投屏码>`；校验投屏码后：178 → 厂商 `QuickSourceActivity`，2005 → `MainSettings`，其余经 root 辅助进程 `KeyDaemon`（`127.0.0.1:18768` + token 文件校验）以 `INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH` 同步注入 `InputManager.injectInputEvent`；键码 141/142（F+/F−）由厂商 WindowManager 识别为 `KEYCODE_FOCUS_UP/DOWN` 驱动对焦电机 |
| `GET /show`（v0.11.2，v0.11.3 校验投屏码） | `200 application/json`：`{"ok":true}` 或 `{"ok":false,"error":"bad_pin"}`；校验 `?pin=<投屏码>` 后把后台的投影仪 Beamling 接收界面拉回前台（`REORDER_TO_FRONT`，投屏会话不中断，Surface 重建后自动恢复画面）；若 ROM 拦截后台应用 `startActivity`（日志 `Activity start request from uid stopped`），再由本机 root 辅助进程 `127.0.0.1:8768` 用 `am start` 兜底 |
| `POST /install`（v0.9.0） | 请求体为原始 APK 字节（`Content-Length` ≤ 16 MiB）。接收端校验：可解析 APK → 包名必须是 `com.beamling.app` → `versionCode` 必须大于已装版本 → 签名必须与已装版本一致；通过后写入 cache 并调起系统安装器（`content://com.beamling.app.update/update.apk`，**需在投影仪上确认**；无静默安装）。响应 `200 application/json`：`{"ok":true,"mode":"prompt","versionCode":N}` 或 `{"ok":false,"error":"bad_apk\|wrong_package\|not_newer\|signature_mismatch\|bad_length\|incomplete\|read_failed\|install_failed"}` |
| 其它 | `404 text/plain`（v0.10.0 起；此前返回 200 提示文本，曾导致旧客户端把提示当安装包而 SHA 校验失败） |

实现细节：先读完请求头（到 `\r\n\r\n`）再响应，避免 TCP RST（同时解析 `Content-Length` / `Expect: 100-continue`）。Android 发送端流程：检查「安装未知应用」权限（未授权则跳系统设置，返回后自动继续）→ 下载 → 校验 SHA-256 → 写入 cache → 通过 `ContentProvider`（`content://com.beamling.app.update/update.apk` + `FLAG_GRANT_READ_URI_PERMISSION`）调系统安装器。覆盖安装由 Android 强制校验签名一致。

扫码安装 / 扫码投屏（v0.10.0，v0.9.0 起有码）：接收端等待页显示二维码，内容为 `http://<本机IP>:8767/Beamling.apk?pin=<4位投屏码>`（纯 Java 实现的 QR 生成器：Byte 模式、纠错 M、版本 1–10 自动选择、掩码按惩罚分自动选）。
- 手机相机/浏览器扫码：请求路径为 `/Beamling.apk`（查询参数被服务器忽略）→ 下载安装同版本 APK。
- App 内「扫码投屏」：解析 URL 主机与 `pin`/`port` 查询参数（也接受 `beamling://` 或 `BEAMLING|ip|port|pin`），自动填入并启动投屏；普通网页/WiFi 二维码会被拒绝。
- 更新包校验：发送端 `GET /version` 取 `sha256` → 下载 → 校验；不一致时重取一次 `/version` 并重新下载后再判定，另校验 APK 魔数 `PK`。

手机端给投影仪升级（v0.9.0）：发送端「投影仪端 App」卡片先 `GET /version`，若投影仪端版本较低则把本机 APK 以 `POST /install` 推给接收端。前提：投影仪已安装 Beamling 接收端并在线；系统常驻（persistent）安装的版本无法由安装器覆盖，需按 README 手动更新。

待机/唤醒补充（v0.8.1）：
- 任何 TCP 8765 新连接都会触发接收端 `ACQUIRE_CAUSES_WAKEUP` 点亮屏幕并拉起接收界面（不要求先完成 header）。
- 若设备 `persist.sys.suspend.mode=lightsleep` 且接收端未被息屏强杀，`/sleep` 后 Wi-Fi 仍在线、8765/8767 继续监听，随后可直接投屏或 `/wake`。
- 普通安装且未激活设备管理时 `/sleep` 返回 `no_permission`；未开启轻休眠（`shutdown`）时待机等同于关机，网络断开。

手动对焦 F+/F− 注入（v0.11.4）：`/key?code=141|142` 不再是一次 16ms 轻点，而是 `DOWN(repeat 0) → 4×重复 DOWN(repeat 1..4，间隔 45ms) → UP` 约 200ms 的序列。投影仪厂商 `PhoneWindowManager` 对 141/142 仅在 `repeatCount<5` 时写 `sys.lzn.motor.action=1/2` 并广播 `action.eostek.adjtfocus(action=1/2)`，抬起广播 action=3 让参照图保持约 1.5s；`EostekSystemService` 线程 100ms 轮询才显示 FOCUS 参照图，所以按下需保持 ≥100ms。手机端 F+/F− 按住时每 ~200ms 发一次该序列。

远程启动投影仪 Beamling（v0.11.3，root 辅助进程 LAN 8768）：
- 投影仪端 Beamling 完全没启动（8767 无监听）时，`GET /show` 不可达；手机改连 `投影仪IP:8768` 发送一行 TCP 文本 `LAUNCH pin=<4位投屏码>`。
- 投影仪端 init 服务 `beamling_keyd`（root，`KeyDaemon`）读取 App 保存的投屏码（`/data/data/com.beamling.app/shared_prefs/beamling_recv.xml`，5 秒缓存）校验；每 IP 60 秒内错 5 次锁 30 秒。
- 通过后执行 `am start -n com.beamling.app/.ReceiverActivity`（不加 `REORDER_TO_FRONT`：实测从 root 辅助进程带该 flag 新建任务会落到非前台 Stack），把接收界面拉起/切回前台；回复 `ok` / `bad_pin` / `locked` / `err`。
- 手机端统一逻辑（`ProjectorOpener`）：先 `GET /show?pin=`（Beamling 已运行，前台或后台），连不上再试 8768；发送页「投影仪控制 → 启动投影仪 Beamling」与遥控卡片底部「投屏界面」使用同一套逻辑。

## 8. 兼容性与演进约束

v0.8.0（Beamling）与改名前的内部 v0.6/v0.7 构建（MiniCast）不互通：握手魔数由 `MCST` 改为 `BLST`，发现标识由 `MINICAST` 改为 `BEAMLING`，包名改为 `com.beamling.app`。帧类型、反馈包与超时语义保持协议 v3 不变。

后续版本的兼容约束：
1. 只有 `codecId bit3=1` 时接收端才写反馈包（不读 socket 的发送端不会被阻塞）。
2. header 解析在投屏码后停止 —— 不得在 header 追加新字段；新能力放在帧类型或 `codecId` 保留位。
3. type 6 `len` 必须 > 0；type 5 的尺寸/csd 长度校验不可删。
4. 不支持反馈的接收端（测试中的 `old` 模式）仍与 v0.8.0 发送端互通：发送端仅失去延迟/队列显示与 ABR。

## 9. 测试

`tests/mock_receiver.py` 实现接收端协议子集（含错误包、反馈、旧端模式）；`tests/test_pc.py` 驱动 `pc/cast.py` 回归以下场景：

1. 正常会话（反馈通道开启）
2. 旧接收端（不发反馈，不误判断线）
3. 错误投屏码（收到 `errCode=1`，输出友好错误）
4. 发送端 `--no-feedback`
5. 标准档 + 回环音频（需要 `soundcard`，否则跳过）

```bash
python tests/test_pc.py
```
