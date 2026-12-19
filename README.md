<p align="center">
  <img src="docs/images/banner.png" alt="Beamling · 开源局域网无线投屏 / Open-source LAN screen casting &amp; mirroring">
</p>

<p align="center">
  <a href="README.md"><b>简体中文</b></a> · <a href="README.en.md">English</a>
</p>

<p align="center">
  <strong>开源局域网无线投屏：手机 / Windows 电脑 → Android 投影仪 / 电视</strong><br>
  <strong>Open-source LAN screen casting: Android phone / Windows PC → Android projector / TV</strong><br>
  零账号、零广告、无时长限制、不经过任何服务器 —— 一个 APK 同时是接收端和发送端。<br>
  No account, no ads, no time limit, no cloud relay — one APK works as both receiver and sender.
</p>

<p align="center">
  <b>投屏中随时切画质</b> · <b>一码装 App 并自动连上</b> · <b>手机就是投影仪遥控器</b> · <b>带角度也能扫码</b><br>
  <span>Switch quality mid-cast · One QR to install &amp; connect · Your phone as the projector remote · Scan at an angle</span>
</p>

<p align="center">
  <sub><b>Beamling</b> = <b>beam</b>（光束）+ <b>-ling</b>（小巧）：像投影仪投在墙上的那一束小光。<br>
  <b>Beamling</b> = <b>beam</b> + <b>-ling</b> (small): a little beam of light thrown on the wall.</sub>
</p>

<p align="center">
  <sub>无线投屏 · 手机投屏 · 电脑投屏 · 屏幕镜像 · 同屏 · 投影仪 / 电视 / 机顶盒 · 局域网直连 · 低延迟带声音 · 无广告 · 无时长限制 · 开源免费</sub>
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg" alt="MIT"></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3DDC84.svg" alt="Android 8+">
  <img src="https://img.shields.io/badge/Windows-10%2F11-0078D6.svg" alt="Windows 10/11">
  <img src="https://img.shields.io/badge/protocol-v3-orange.svg" alt="protocol v3">
</p>

---

## 为什么做这个

如果你在找：**安卓手机投屏到投影仪 / 电视**、**Windows 电脑投屏到投影仪 / 电视**、无广告无时长限制的**开源投屏 App**，或 Miracast / AirPlay / Chromecast 的局域网替代方案，Beamling 就是为此而做。

很多老款 Android 投影仪 / 电视盒子（例如 2019 年前后的海思方案、32 位 armv7、没有 Wi-Fi Direct 硬件）既搜不到系统无线显示，商业投屏 App 又经常带广告、时长限制或依赖云端账号。Beamling 用一条纯局域网的私有 TCP 流把屏幕和声音直接推过去：

- **手机端**：`MediaProjection` 录屏 + 硬件编码（H.264/H.265）+ 系统播放内录（`AudioPlaybackCapture`，不碰麦克风），横竖屏自适应；
- **电脑端**：`ffmpeg` 抓屏 + H.264，WASAPI 回环录音，深色图形控制台一键投屏；控制台可控制投影仪 待机 / 唤醒 / 对焦 / 投屏界面；
- **投影仪端**：极简硬解 + 按比例显示，4 位投屏码，单客户端，自带基于反馈通道的自适应码率与错误提示。

## 当前状态

**最新版本 v0.11.5**：① **投屏中直接切换画质**——手机端投屏仪表盘与 Windows 控制台都新增「流畅 / 标准 / 超清」分段控件，切换时复用已授权的录屏会话，仅重建编码器并下发 `type 5` 重配置，画面不中断、无需重新授权；② **扫码投屏识别与界面强化**——相机缓冲即借即还、节流与工作线程解码，旋转/倾斜/模糊/暗光/小码等 35 组合成帧 35/35 识别通过，扫码页重做取景框、扫描线、状态提示与图库入口；③ **遥控器整卡可拖动**——卡片内除按钮外的文字与空白处按住即可拖动（6dp 阈值），配合右侧贴边悬浮圆钮，右手单手操作更顺；④ 接收端等待页窄屏改可滚动、HTTP 8767 改并发处理（下载 APK 不再堵住遥控/对焦请求）；⑤ 全量 UI 审查与对抗性复核后，修掉画质切换按钮「回弹」与请求撤销问题。此前 v0.11.4 已完成 F+/F− 实体手感调焦、悬浮遥控圆钮与 PC 控制台补齐对焦/投屏界面。

- **已实机验证**：Windows 发送端；Android 接收端（Android 9 投影仪：等待页、投屏码/错误提示、控制面板、1080p 带声音、反馈通道 RTT 2–27 ms / 端到端延迟约 10–30 ms、后台投屏与回前台恢复、遥控按键注入）；Android 手机发送端投屏仪表盘（Xiaomi 17 Pro Max / HyperOS 4 实测）；协议回归测试。
- **待真机回归**：Android 手机发送端的扫码相机路径与自适应码率（ABR）；遥控模拟器 UI 在手机端的完整交互（投影仪侧 `/key` 已实测）。
- 首个公开版本 v0.8.0 由内部代号 MiniCast 更名而来；版本历史（v0.8.1 待机/唤醒、v0.8.2 PIN 限速锁定、v0.8.3 手机端待机/唤醒、v0.9.0 扫码安装与手机给投影仪升级、v0.9.1 排版重做与遥控器焦点、v0.10.0 一码多用与自动对焦、v0.10.3 投屏页布局修复、v0.11.0 遥控模拟器与投屏页交互增强、v0.11.1 实体遥控器复刻布局、v0.11.2 悬浮卡片与一键回投屏、v0.11.3 远程启动投影仪 Beamling、v0.11.4 实体手感调焦与悬浮遥控圆钮、v0.11.5 投屏中画质热切换与全量 UI 审查落地等）详见 [CHANGELOG.md](CHANGELOG.md)。

## 界面预览

| Windows 控制台 · 设置（v0.11.5） | Windows 控制台 · 投屏中（v0.11.5，画质可热切换） |
|---|---|
| ![setup](docs/images/gui-setup.png) | ![casting](docs/images/gui-casting.png) |

<p align="center">
  <img src="docs/images/android-waiting-qr.png" width="720" alt="Android receiver waiting screen with QR code">
  <br><sub>投影仪 / 电视接收端等待页（v0.10.0 实机截图）：品牌、4 位投屏码牌、「扫码安装 / 投屏」二维码（同时含投屏码，App 内扫码直接连接）、手机/电脑双端指引（IP 与投屏码已脱敏；v0.11.5 沿用同款布局，仅窄屏可滚动）</sub>
</p>

Android 手机发送端采用同一套代码绘制视觉：设备发现卡片、4 格投屏码、三档画质卡、投屏仪表盘（计时/画面/码率/声音/延迟 + 链路健康）；投影仪投屏中可按遥控器 OK 呼出控制面板（焦点高亮，默认停在「收起」）。

<table align="center">
  <tr>
    <td align="center"><img src="docs/images/remote-fab.png" width="280" alt="发送页右侧的悬浮遥控圆钮"><br><sub>发送页 · 右侧贴边「遥控」悬浮圆钮</sub></td>
    <td align="center"><img src="docs/images/remote-fab-open.png" width="280" alt="点开后悬浮遥控卡片叠加在手机界面上"><br><sub>点开后 · 卡片叠加在手机界面上</sub></td>
  </tr>
</table>

<p align="center"><sub>v0.11.4 实机截图（v0.11.5 沿用同款布局，IP / 设备名 / 投屏码已脱敏）：卡片贴右下、宽约屏宽 62%，按实体遥控器复刻电源/信号源、圆形方向键 + OK、返回/菜单、音量摇杆、主页/静音、F+ / F− 对焦，底部一行「投屏界面 / 对焦 / 设置」。卡片内除按钮外的文字与空白处按住即可拖动（6dp 阈值）</sub></p>

## 特性

- **单 APK 双角色 · 自动识别**：投影仪/电视（无触摸屏、leanback）安装后打开直接进入接收端等待页；手机/平板直接进入发送端准备页，无需先手动选角色（页面底部保留「切换角色」入口）。
- **低延迟链路**：TCP 直连 + `TCP_NODELAY`，视频/音频帧带发送端单调时钟时间戳；接收端以音频为主时钟做同步（落后 >150 ms 的视频帧不渲染）。
- **抗卡顿设计**：接收端有界队列（低延迟 2 帧 / 高清 6 帧）只在关键帧边界整段丢帧，不破坏参考链；解码器异常自动重建并请求关键帧。
- **反向反馈通道（协议 v3）**：接收端每 200 ms 回 36 字节状态包并即时回显心跳 —— 发送端获得真实 RTT/端到端延迟、接收队列深度、`needKey` 与错误码；手机端据此做动态码率（ABR）和快速断线提示。
- **静止画面保活**：独立 `type 6` 心跳解决手机静止/息屏时编码器不出帧被误判断线的问题，并向后兼容旧接收端。
- **横竖屏自适应**：旋转时复用同一个 `VirtualDisplay`（规避 Android 14+ 单次 `createVirtualDisplay` 限制），通过 `type 5` 重配置让接收端切换尺寸并重建解码器。
- **投屏码 + 单客户端**：接收端显示 4 位投屏码，错误码/错误投屏码直接给出可读提示；第二路连接立即拒绝；连续 5 次输错后按来源 IP 锁定 30 秒（v0.8.2）。
- **投屏中交互与断线反馈（v0.10.0）**：手机发送端投屏仪表盘（计时、码率、画面、声音、延迟、静音、最小化、停止）由独立 ticker 实时驱动；投影仪异常退出或 WiFi 静默断开时，发送端 4 秒内判定并回到准备页显示错误横幅。
- **即时发现**：UDP 8766 探测—单播应答（<200 ms），同时发全局广播与本机 `/24` 定向广播（多网卡 Windows 更稳）；支持手动输入 IP。
- **自我更新**：投影仪端 HTTP 8767 提供当前 APK，手机端一键检查更新（SHA-256 校验 + 系统安装器签名校验；SHA 不符自动重试一次；兼容更名前 MiniCast v0.7 旧客户端请求的 `/MiniCast.apk` 路径）。
- **待机 / 唤醒 / 自动对焦（可选，接收端 v0.8.1 / 手机端 v0.8.3、v0.10.0）**：手机 App 准备页「投影仪控制」卡片的「待机 / 唤醒 / 自动对焦」、控制台「待机 / 唤醒」按钮或 `pc/projector_ctl.py` 通过 HTTP 8767 控制投影仪轻休眠、点亮或重新自动对焦；在支持 `lightsleep` 的机型上待机仍保留 Wi-Fi，投屏连接会自动点亮屏幕（详见下文「投影仪待机与唤醒」）。
- **一码多用（v0.10.0）**：投影仪等待页只显示一张二维码（`http://<IP>:8767/Beamling.apk?pin=<4位投屏码>`）：没装 App 的手机用相机/浏览器扫 → 下载安装同版本 App；已装 App 的手机在发送页点「扫码投屏」→ 自动识别投影仪 IP 与投屏码并开始投屏。
- **手机给投影仪升级（v0.9.0）**：手机 App「投影仪端 App」卡片可检测投影仪端版本，并把本机 APK 推给投影仪（`POST /install`，需在投影仪上确认）。
- **遥控模拟器（v0.11.0，v0.11.1 复刻实体遥控器，v0.11.2 悬浮卡片，v0.11.3 投屏界面/远程启动，v0.11.4 悬浮圆钮与调焦手感）**：发送页右侧贴边悬浮「遥控」圆钮（默认约屏高 66%，可上下拖动，始终可点）打开透明悬浮卡片（初始贴右下、宽约屏宽 62%；卡片内除按钮外的文字与空白处按住即可拖动，6dp 阈值）；布局按实体遥控器复刻——电源、信号源、圆形方向键 + 中央 OK、返回、菜单、音量摇杆、主页 + 静音、F+ / F− 手动对焦摇杆（省略语音麦克风），底部一行「投屏界面 / 对焦 / 设置」。经 `GET /key?code=<KeyCode>&pin=<投屏码>` 注入投影仪（PIN 校验）；方向 / 音量 / 对焦支持长按连发；F+/F− 对应键码 141/142。F+/F− 按实体长按协议注入（DOWN + repeat 1..4 + UP，约 200ms），投影仪厂商服务 100ms 轮询也能显示 FOCUS 参照图并连续步进。「投屏界面」一键切回/启动投影仪 Beamling（见上）；发送页「投影仪控制」卡另有「启动投影仪 Beamling」与「自动对焦」。普通安装的投影仪无按键注入权限时，音量/静音/主页/信号源/设置/自动对焦仍可用，其余按键返回不可用提示；当前私有投影仪通过 init 服务与受限 token 配置了按键注入与启动辅助。
- **投屏中界面增强（v0.11.0）**：投屏时隐藏「检查更新」与大标题，保留右侧悬浮「遥控」圆钮（可在投屏中直接调出遥控卡片）；点击仪表盘查看链路详情（分辨率/编码/码率/延迟/队列/时长等）并可复制诊断信息；停止投屏改为长按约 0.65 秒防误触；静音状态醒目显示；通知栏新增静音/停止按钮；系统快捷设置磁贴可一键开始/停止。
- **投屏中画质热切换（v0.11.5）**：手机端在投屏仪表盘上、Windows 端在控制台上，都能随时在「流畅 / 标准 / 超清」间切换。手机端 `CastService` 复用旋转重建编码器的既有路径（`VirtualDisplay.setSurface/resize` + 重建 `MediaCodec`），PC 端由 `.beamling.mode` 控制文件让 `cast.py` 热重启 ffmpeg；两端都在拿到新 SPS/PPS 后发 `type 5` 重配置，接收端据此重建解码器。会话、投屏码与录屏授权全程不中断。
- **扫码识别与界面（v0.11.5）**：App 内扫码页用 Camera1 预览 + ZXing 解 Y 平面，相机缓冲即刻归还、120ms 节流与工作线程解码；支持画面旋转、倾斜、模糊、噪声、暗光、小码与偏移，JVM 合成帧测试 35/35 通过。界面提供取景框、扫描线、成功/警告态、角度/距离/模糊提示、图库入口与相机权限降级。
- **接收端等待页与并发加固（v0.11.5）**：窄屏等待页放进 `ScrollView` 避免小屏溢出；HTTP 8767 用 6 线程池并发处理连接，APK 下载/升级上传不再阻塞 `/key`、`/show`、`/focus` 等控制请求。
- **投影仪后台投屏（v0.10.3 实测）**：投影仪端退出 Beamling（HOME/其他应用）时投屏会话保持，重新打开 Beamling 自动重建解码并恢复画面；手机切后台/锁屏同样继续投屏。
- **极简依赖**：Android 端只用 Framework，不用 Gradle/AndroidX（仅打包 ZXing core 用于二维码解码，Apache-2.0，见 `THIRD-PARTY-NOTICES.md`）；PC 端仅需 `ffmpeg` 与 Python（`soundcard`、`numpy`，GUI 用标准库 `tkinter`）。

## 与其他方案对比

| | **Beamling** | 系统 Miracast | 商业投屏 App | scrcpy |
|---|---|---|---|---|
| 方向 | 手机/电脑 → 投影仪/电视 | 手机 → 电视 | 多端 | 手机 → 电脑 |
| 老设备无 Wi-Fi Direct | **可用** | 不可用 | 多数可用 | 不适用 |
| 声音 | 系统内录（不录麦克风） | 视设备 | 常见于付费档 | 可转发 |
| 账号 / 云端 | 无 | 无 | 常有 | 无 |
| 时长限制 | 无 | 无 | 常见 | 无 |
| 需要投影仪装 App | 是（同一 APK） | 否 | 是 | 否（需 USB/ADB） |

## 系统要求

| 组件 | 要求 |
|---|---|
| 投影仪接收端 | Android 8.0+（API 26），建议 Android 9+；`armeabi-v7a` / `arm64-v8a` 均可；HEVC 硬解可选 |
| 手机发送端 | Android 8.0+；系统内录音频需要 Android 10+ 与「录音」权限 |
| Windows 发送端 | Windows 10/11；Python 3.9+（含 tkinter）；`ffmpeg`；`soundcard`、`numpy` |

## 快速开始

### 1. 投影仪 / 电视（接收端）

从 [Releases](../../releases) 下载 `Beamling-*.apk`（或按下方「构建」自行编译），安装后打开 App：投影仪/电视（无触摸屏、leanback）会自动进入接收端等待页。等待界面会显示：

- 4 位投屏码（首次随机生成并保存）
- 本机型号、IP、端口（默认 `8765`）
- 手机 / 电脑两种连接指引

### 2. 手机（发送端）

安装同一个 APK → 打开 App 会自动进入发送端（手机/平板）。也可以直接点右上角「扫码投屏」，对着投影仪等待页的二维码扫一下，自动填入投影仪 IP 与投屏码并启动投屏：

1. 确保手机与投影仪在同一 Wi-Fi；App 会自动发现设备（也可点「扫码投屏」或手动输入 IP）。
2. 输入投影仪屏幕上的 4 位投屏码（扫码投屏会自动填入）。
3. 选择画质：**流畅**（720p / 低延迟）/ **标准**（1080p，推荐）/ **超清**（1080p 高码率）。
4. 点「开始投屏」，按系统顺序允许：通知 → 录音（仅用于系统内录，不会打开麦克风）→ 录屏。
5. 投屏中可查看实时码率、分辨率、声音与延迟；支持静音、最小化、停止，并可在「画质」分段控件上随时切换流畅 / 标准 / 超清（不中断投屏）。
6. 投影仪端的等待界面也可被手机端的「检查更新」访问，一键升级手机 App。

> 旋转手机不会中断投屏；竖屏时画面按住长边限幅自动适配。退出投屏可点「停止投屏」或通知栏按钮。

### 3. Windows 电脑（发送端）

```bash
# 1) 安装依赖（soundcard/numpy；tkinter 随 Python 安装）
pip install -r pc/requirements.txt
# 2) 安装 ffmpeg 并加入 PATH，或设置环境变量 BEAMLING_FFMPEG 指向 ffmpeg.exe
# 3) 启动图形控制台
python pc/cast_gui.py          # 或双击 pc\cast-gui.bat
```

控制台会自动探测局域网内的接收端，选设备 → 选画质 → 输入 4 位投屏码 → 开始投屏；投屏中实时显示延迟、码率、帧率、分辨率与链路健康，点「停止投屏」<0.2 s 优雅退出，关窗自动收尾。选中投影仪后，标题旁的「待机 / 唤醒」可远程让投影仪进入轻休眠或点亮屏幕。

命令行同样可用：

```bash
python pc/cast.py --ip 192.168.1.50 --pin 1234 --mode hd
python pc/cast.py --mode latency --ip auto          # 自动探测；投屏码交互输入
python pc/cast.py --mode ultra --screen 2560x1440   # 手动指定采集分辨率
```

参数速查：`--mode latency|hd|ultra`、`--pin`、`--ip auto|IP`、`--port 8765`、`--screen auto|WxH`、`--width`、`--fps`、`--bitrate`、`--encoder auto|x264|nvenc`、`--no-audio`、`--no-feedback`、`--stats-json`、`--seconds N`、`--stop-file PATH`。也提供 `cast-hd.bat` / `cast-latency.bat` / `cast-ultra.bat`。

投影仪待机/唤醒（命令行）：

```bash
python pc/projector_ctl.py --ip 192.168.1.50 sleep   # 请求轻休眠待机（保持 Wi-Fi）
python pc/projector_ctl.py --ip 192.168.1.50 wake    # 点亮屏幕并回到接收界面
```

### 4. 投影仪待机与唤醒（可选，需要机型支持）

接收端在等待/投屏时运行常驻前台服务并持有 Wi-Fi 锁；有新投屏连接时用 `ACQUIRE_CAUSES_WAKEUP` WakeLock 点亮屏幕并把接收界面拉到前台。因此只要投影仪的系统「待机」会保留 Wi-Fi，就能实现**待机后投屏自动唤醒**：

1. **让待机保持联网**：部分海思/创维方案把 `persist.sys.suspend.mode`（及 `setting_standby_mode`）设为 `lightsleep` 后，息屏只关背光并挂起，Wi-Fi/ADB 仍在线（默认 `shutdown` 则是真关机，网络断开）。这通常需要 root/adb，且不是所有机型都支持。
2. **允许接收端待机存活**：有些厂商在息屏时会强制停止第三方应用（即使前台服务）；可把 APK 作为系统应用安装（`/system/priv-app` 或 `/system/app`，manifest 加 `android:persistent="true"`，必要时加入厂商白名单）。普通安装无法绕过厂商强杀，此时待机后只保留「唤醒/投屏」不受影响。
3. **授权待机控制**：在投影仪上激活设备管理（`adb shell dpm set-active-admin com.beamling.app/.BeamlingAdminReceiver`，或系统设置 → 设备管理器；部分 TV 系统需存在 `android.software.device_admin` 特性）。之后手机 App「让投影仪待机」或 PC 控制台「待机」会调用 `lockNow()` 进入系统休眠；若接收端是拥有 `DEVICE_POWER` 的特权系统应用则直接调用 `goToSleep()`。
4. **在哪控制**：手机端打开 Beamling 发送页（选好投影仪或填了 IP 后）→ 页面底部「投影仪控制」卡片 → 「待机 / 唤醒 / 自动对焦」；PC 端控制台按钮或 `pc/projector_ctl.py`。自动对焦通过接收端 `GET /focus` 拉起厂商对焦组件（约 10–20 秒，投影仪需装有该组件，投屏中会返回 `busy_casting`）。

不支持该机制的投影仪不受影响：投屏、声音、反馈与自更新等全部功能照常，只是不能通过软件进入待机或从待机唤醒（仍用遥控器/智能插座）。

### 5. 扫码安装、扫码投屏与投影仪端升级

- **一码多用（v0.10.0）**：投影仪/电视打开 Beamling 接收端，等待页右侧的二维码内容为 `http://<投影仪IP>:8767/Beamling.apk?pin=<4位投屏码>`。
  - 手机没装 App：用系统相机/浏览器扫码 → 打开该地址即下载 `Beamling.apk` 并安装（与投影仪端同版本、同签名）。
  - 手机已装 App：发送页点「扫码投屏」→ App 内相机识别二维码 → 自动填入投影仪 IP 与投屏码并直接开始投屏。
- **设备角色自动识别（v0.10.0）**：同一 APK 安装后打开自动进入对应角色（投影仪/电视 → 接收端；手机/平板 → 发送端），无需手动选择；发送页底部保留「切换角色」入口。
- **手机给投影仪升级（v0.9.0）**：手机上打开 Beamling 发送页，选好投影仪后滑到「投影仪端 App」卡片点「检测并升级投影仪端」——App 会先读取投影仪端版本，较低时把本机 APK 推给投影仪；投影仪会弹出系统安装界面，用遥控器确认即可。
- **投影仪自动对焦（v0.10.0）**：手机发送页「投影仪控制」→「自动对焦」，接收端调用厂商对焦组件（`com.threeto.autofocus`）重新对焦，约 10–20 秒；投屏中会拒绝（`busy_casting`），不支持的机型返回 `no_focus_app` 并给出提示。
- **旧版 MiniCast（v0.7.0）升级兼容（v0.10.0）**：若手机还装着更名前的旧版，其「检查更新」请求的是 `/MiniCast.apk`；接收端现在把该路径别名为当前 Beamling APK（`/version` 哈希一致），旧客户端可正常下载并调起系统安装器安装 Beamling（安装后请卸载旧版权名称 MiniCast）。
- **限制**：投影仪必须已安装 Beamling 接收端并在线（没有任何接收端时手机无法凭空安装）；系统常驻（`android:persistent`）安装的版本不能被安装器覆盖，需要按上文手动更新 `/system/priv-app` 中的 APK 并重启；不同签名的包无法覆盖安装（会得到「签名不一致」提示）。

## 画质档位

| 端 | 档位 | 分辨率 | 码率 | 接收队列 |
|---|---|---|---|---|
| 手机 | 流畅 | 长边 ≤ 720 | H.264 4 Mbps / H.265 3 Mbps | 2 帧（低延迟） |
| 手机 | 标准（默认） | 长边 ≤ 1080 | 9 / 6 Mbps | 6 帧（抗抖） |
| 手机 | 超清 | 长边 ≤ 1080 | 14 / 10 Mbps | 6 帧 |
| PC | `latency` 流畅 | 1280×720 | 4 Mbps | 2 帧 |
| PC | `hd` 标准（默认） | 1920×1080 | 9 Mbps | 6 帧 |
| PC | `ultra` 超清 | 1920×1080 | 14 Mbps | 6 帧 |

三档在**投屏中也能随时切换**（v0.11.5）：手机端点投屏仪表盘的「画质」分段控件，电脑端点控制台的「画质 · 投屏中可切换」；切换不中断会话、不重新申请录屏授权，接收端按 `type 5` 重配置重建解码器。

## 工作原理一览

```mermaid
flowchart LR
  subgraph Phone["Android 发送端（同一 APK）"]
    MP["MediaProjection"] --> VD["VirtualDisplay"] --> VE["MediaCodec\nH.264 / H.265"]
    AC["AudioPlaybackCapture"] --> AE["AAC-LC 192k"]
  end
  subgraph PC["Windows 发送端"]
    FF["ffmpeg gdigrab"] --> X264["libx264"]
    LB["WASAPI loopback"] --> FA["AAC-LC 192k"]
  end
  subgraph TV["Android 接收端（投影仪 / 电视）"]
    RX["TCP 8765 reader"] --> VQ["VQueue\n2 / 6 帧关键帧边界丢帧"] --> VD2["MediaCodec 硬解"] --> SV["SurfaceView 按比例居中"]
    RX --> AQ["AAC 硬解"] --> AT["AudioTrack\n音频主时钟同步"]
    FB["反馈线程\n36B @5Hz + 心跳即时回包"] --> RX
  end
  VE -- "type 3 视频+pts（TCP 8765）" --> RX
  AE -- "type 4 音频+pts" --> RX
  X264 -- "type 3 视频+pts" --> RX
  FA -- "type 4 音频+pts" --> RX
  TV -. "反馈：flags/qdepth/errCode/videoAgeMs/pingEcho\n（codecId bit3 协商）" .-> Phone
  TV -. 反馈 .-> PC
  Phone -- "UDP 8766 BEAMLING_DISCOVER" --> TV
  TV -- "单播应答 BEAMLING|8765|MODEL|ver" --> Phone
  TV -- "HTTP 8767 /Beamling.apk（自更新）" --> Phone
```

协议细节（握手、帧格式、反馈包字段、心跳、探测、兼容矩阵）见 **[docs/PROTOCOL.md](docs/PROTOCOL.md)**（中文）；线程模型、关键取舍与故障行为见 **[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)**（英文）。

## 构建

### Android APK（无需 Gradle）

预备：JDK 17+，Android SDK 的 `platforms;android-34` 与 `build-tools;34.0.0`。

```bash
export ANDROID_HOME=/path/to/android-sdk     # 或 ANDROID_SDK_ROOT
export JAVA_HOME=/path/to/jdk17              # 或确保 javac/keytool 在 PATH
bash android/build.sh                        # 产物：android/build/Beamling.apk
```

- 使用 `aapt2` 编译资源与清单 → `javac` → `d8` → 打包 → `zipalign` → `apksigner`。
- 签名密钥：默认 `android/beamling.keystore`（不存在会自动生成）。**请勿提交到仓库**；如需指定路径：`BEAMLING_KEYSTORE=/path/to/key.keystore`。
- 同一把密钥才能覆盖升级已安装的 App。

### PC 端

无需构建：`pc/cast.py`、`pc/cast_gui.py` 直接运行。依赖见 `pc/requirements.txt`，并安装 `ffmpeg`。

## 测试

```bash
python tests/test_pc.py
```

`tests/mock_receiver.py` 是一个最小的接收端模拟器，`tests/test_pc.py` 用它验证 5 个场景：正常反馈会话、旧接收端（无反馈）、错误投屏码（错误码 1）、发送端关闭反馈、标准档带回环音频（需要 `soundcard`，否则自动跳过）。测试使用 ≥18765 的本地端口，避开 Windows 保留端口区间。

## 已知限制

- **两端都需要安装 Beamling**：它不实现系统级 Miracast / Wi-Fi Direct，因此不会出现在系统「无线显示」列表里；老设备没有 Wi-Fi Direct 时这正是可用的替代路径。
- **不支持 DRM / 受保护内容与通话音频**：`AudioPlaybackCapture` 的系统限制。
- **单客户端**：同一时刻只有一路投屏；第二路会被立即拒绝。
- **安全模型**：局域网明文；4 位投屏码自 v0.8.2 起有失败限速（同一 IP 60 秒内 5 次失败锁定 30 秒），但仍不足以对抗不可信网络中的窃听；请只在可信的家庭/办公 Wi-Fi 使用，详见 [docs/SECURITY.md](docs/SECURITY.md)。
- **平台限制**：PC 发送端目前仅支持 Windows；PC 编码为 H.264；Android 发送端是否使用 H.265 取决于设备编码器。
- **待机/开机依赖机型**：默认 `shutdown` 待机等于真关机、断网，无法网络唤醒；仅当机型支持并启用轻休眠（如 `persist.sys.suspend.mode=lightsleep`）且接收端未被厂商息屏强杀时，v0.8.1 才能待机保网 + 投屏自动唤醒（见「投影仪待机与唤醒」）。其他情况仍需遥控器 / 红外 / 智能插座 / HDMI-CEC。
- **版本兼容**：v0.8.0 将包名改为 `com.beamling.app`、握手魔数改为 `BLST`、发现前缀改为 `BEAMLING`，与改名前的内部 v0.6/v0.7 构建不互通；请两端都安装 v0.8.0+。
- **真机回归**：Android 手机发送端的新界面、ABR 与旋转链路仍待真机回归；接收端已在 Android 9（armeabi-v7a）投影仪上验证。

## 路线图

见 [docs/ROADMAP.md](docs/ROADMAP.md)：会话加密、mDNS 发现、Linux/macOS 发送端、Android TV Leanback 支持、手机发送端自适应分辨率等。

## 项目结构

```
android/                 Android 工程源码（无 Gradle，纯 Framework）
  AndroidManifest.xml
  build.sh               可移植构建脚本（JDK + Android SDK 命令行工具）
  res/                   应用图标与通知图标
  res/xml/device_admin.xml 设备管理策略（仅 force-lock，用于待机控制）
  libs/zxing-core-3.5.3.jar  二维码解码（Apache-2.0）
  src/com/beamling/app/  ReceiverActivity / ReceiverService / BeamlingAdminReceiver / CastService / SenderActivity / ScanActivity / Ui / PinView ...
pc/
  cast.py                Windows 发送端（采集、编码、协议、反馈）
  cast_gui.py            深色 Canvas 控制台（含投影仪待机/唤醒按钮）
  projector_ctl.py       投影仪待机/唤醒命令行工具（HTTP 8767 /sleep /wake /focus）
  requirements.txt       Python 依赖
  *.bat / cast-*.bat     双击启动脚本
tests/                   mock 接收端与协议回归测试
docs/                    协议、架构、安全、路线图与图片
```

## 参与贡献

欢迎 issue / PR；请先阅读 [CONTRIBUTING.md](CONTRIBUTING.md)。特别欢迎：真机测试报告（手机型号 / 投影仪型号 / Android 版本）、其他平台发送端、加密与 PIN 限速实现、UI 改进。

## 许可证

[MIT](LICENSE) © 2026 Beamling Contributors
