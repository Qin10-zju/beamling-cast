# Changelog

All notable changes to Beamling are documented here.

## Unreleased

- **许可证变更（2026-12-27）**：项目许可证由 MIT 改为 GNU General Public License v3.0（GPL-3.0-only，见 `LICENSE`）；`README.md`、`README.en.md`、`CONTRIBUTING.md`、`THIRD-PARTY-NOTICES.md` 已同步。此前已经发布的 MIT 版本仍按 MIT 授权，新提交与新版本适用 GPL-3.0-only。内置 ZXing（Apache-2.0）保持原许可证，与 GPL-3.0 兼容。

## v0.13.0 — 发送端通知栏快捷卡片：未投屏也常驻，后台一键回应用 / 打开遥控器（2026-12-20）

- **需求**：之前只有开始投屏后 `CastService` 的前台通知才会出现在通知栏；没在投屏时 App 切到后台就没有任何入口。希望未投屏、切到后台也能常驻一个卡片：点击直接回到应用，最好卡片上带「打开遥控器」按钮，一步回到应用并弹出遥控面板。
- **实现**：新增 `SenderNotify`（普通低优先级常驻通知，渠道「Beamling 快捷入口」，不占前台服务；进程被杀后通知仍在，点击可冷启动 App）：
  - 发送页退到后台（`onStop`）且未在投屏时发「Beamling 待命中」常驻卡片；回到应用（`onStart`）即撤；跳转 App 内扫码 / 角色切换 / 录屏授权时不发；开始投屏由 `CastService` 的前台通知接管（撤掉待命卡片）。
  - 点击卡片回到发送页（`SINGLE_TOP | CLEAR_TOP`，若遥控面板开着会一并收起）；卡片动作「打开遥控器」带着 `open_remote` 回到发送页，随后自动弹出遥控面板（`onNewIntent` 与冷启动 `onCreate` 均处理，入口 intent 消费后清除避免重建重复弹出）。
  - 投屏中的前台通知新增第一个动作「遥控」，同样回到应用并打开遥控面板（与「静音」「停止投屏」共三个动作）。
  - 从通知栏点「停止投屏」结束时若 App 在后台，`CastService.onDestroy` 会补发待命卡片。
  - Android 13+ 首次打开发送页时申请一次通知权限（`REQ_NOTIF_CARD`，与「开始投屏」时的申请流程分开）；拒绝后横幅提示可到系统设置开启。
- 版本：v0.13.0 / versionCode 39；协议帧不变。
- 说明：手机端改动，需要在手机 App 更新到 v0.13.0 后生效（首次启动请允许通知）。
- 验证：私有与公开仓 Android 构建成功；公开 APK 版本 39 / 0.13.0，dex 确认包含 `SenderNotify`、`beamling_quick`、`Beamling 待命中`、`打开遥控器`、`open_remote`、`quick_notif_asked` 等字符串。

## v0.12.0 — 接收端常驻加固：后台自动拉起、返回键不退出、开机自启（2026-12-20）

- **问题**：接收端的网络监听（TCP 8765 / UDP 8766 / HTTP 8767）都跑在接收界面 `ReceiverActivity` 里；一旦界面被系统或厂商清理（清任务、回收 Activity）或返回键退出，监听随之关闭——进程还活着、通知还在，但手机搜不到设备、遥控也连不上，必须到投影仪上手动重新打开 App。
- **实现**：① `ReceiverActivity` 返回键改为 `moveTaskToBack(true)` 收起到后台继续待命，不再退出关闭监听；`onDestroy()` 不再调用 `ReceiverService.stop()`。② `ReceiverService` 兼作看门狗：`onTaskRemoved`（任务被划掉）后立即尝试拉起，另有一条 1 秒巡检线程兜底——发现 `ReceiverActivity` 已不存在且屏幕处于可交互状态时自动重新拉起；两次拉起请求间隔至少 4 秒防抖，息屏/待机时不拉起（避免意外点亮屏幕）。拉起优先经本机辅助进程（`127.0.0.1:8768` 发送 `LAUNCH pin=<投屏码>`，走系统 `am start`，不受后台启动 Activity 限制），不可用时退回普通 `startActivity`。`START_STICKY` 保证服务被系统杀掉后重建，看门狗继续工作。③ 新增 `BootReceiver`：开机（`BOOT_COMPLETED` / `QUICKBOOT_POWERON`）与应用更新（`MY_PACKAGE_REPLACED`）后自动启动常驻服务，再由看门狗拉起接收界面；manifest 增加 `RECEIVE_BOOT_COMPLETED` 权限与 `ReceiverService` 的 `stopWithTask="false"`。
- 版本：v0.12.0 / versionCode 38；协议帧不变。
- 验证：接收端实机（Android 9）——重启后无需手动打开即自动进入接收界面且 `/version`、UDP 发现正常；按返回键收起到后台后端口仍在线；清掉任务后约 0.3 秒经辅助进程自动拉回前台；`kill -9` 进程后服务重建并在约 1 秒内自动拉起接收界面；HOME 切后台/其它应用在前台时不抢焦点、端口保持在线。私有与公开仓 Android 构建成功。

## v0.11.9 — 单应用共享：窗口/小窗尺寸变化时自适应输出比例（2026-12-20）

- **共享单个应用 + 悬浮小窗**：适配 Android 14（API 34）的 app screen sharing。`CastService` 现在实现 `MediaProjection.Callback.onCapturedContentResize(w, h)` 与 `onCapturedContentVisibilityChanged(visible)`：开启「共享单个应用」后，被共享的 App 旋转、进入悬浮小窗、拖动缩放小窗时，系统会回调被捕获内容的实际像素尺寸；发送端以它为准重建编码器（`VirtualDisplay.resize` + `setSurface`），并经既有 `type 5` 重配置让接收端按新比例重排画面——不再把内容 letterbox 进旧的主屏竖屏画布。连续回调做 250ms 防抖；收到回调后输出尺寸不再跟随主屏方向。Android 14 以下系统行为不变。
- 版本：v0.11.9 / versionCode 37；协议帧不变。
- 说明：单应用共享依赖 Android 14 QPR2 及以上系统授权弹窗中的「共享单个应用」选项；需要在手机端安装 v0.11.9 后使用（手机端改动）。

## v0.11.8 — 遥控面板去掉常驻操作提示（2026-12-19）

- **界面精简**：遥控卡片顶部不再常驻「点按发送 · 方向/音量长按连发 · 空白处拖动 · 点面板外收起」说明文字（操作本就符合遥控器直觉）；空闲时卡片直接是「手柄 + ✕ + 按键区」，更紧凑。操作反馈（如「已发送：音量+」、错误提示）仍会短暂出现，约 2.4 秒后自动隐藏。
- 版本：v0.11.8 / versionCode 36；协议帧不变。
- 验证：投影仪实机（adb 拉起 `RemoteActivity`）截屏——空闲无提示行、点音量+ 短暂显示「已发送：音量+」且随后消失、点卡片外收起仍正常；私有与公开仓 Android 构建成功。

## v0.11.7 — 遥控面板：点面板外任意位置自动收起（2026-12-19）

- **新交互**：手机端悬浮遥控卡片支持「点面板（卡片）以外的任意位置即自动收起」；卡片顶部提示文案同步改为「…点面板外收起」。
- **实现**：`RemoteActivity` 改为透明全屏窗口承托，卡片仍是 62% 屏宽的悬浮块（初始右下角、位置不变）；点卡片外落在全屏 root 上即 `finish()`，且本次点击被本窗口消费，不会误触下面的发送页；卡片拖动改为调整 `rightMargin/bottomMargin`（拖动边界与手感不变；按钮、长按连发、✕ 关闭均不受影响）。
- 版本：v0.11.7 / versionCode 35；协议帧不变。
- 验证：投影仪实机（adb 拉起 `RemoteActivity`）测试——点卡片外收起（含拖动后）、点卡片内文字/空白不收起、卡片拖动位移正常、音量+/− 按钮、设置、✕ 关闭均正常；私有与公开仓 Android 构建成功。

## v0.11.6 — 虚拟遥控音量键重新弹出系统音量条（2026-12-19）

- **修复**：手机虚拟遥控的「音量+ / 音量− / 静音」能调整投影仪音量，但屏幕上看不到音量条（实体遥控器按音量键会弹出底部系统音量条）。根因是 v0.11.5 起接收端对键码 24/25/164 直接调用 `AudioManager.adjustStreamVolume(STREAM_MUSIC, …, 0)`，flags=0 只改音量流、不通知系统显示音量面板。现改为 `FLAG_SHOW_UI`（与实体键走同一条系统音量条），并保留「已在最大/最小音量时也照常调用以显示音量条」；无 root 辅助进程时的降级分支同样带 `FLAG_SHOW_UI`。
- 版本：v0.11.6 / versionCode 34；协议帧不变。
- 验证：投影仪覆盖 `/system/priv-app/Beamling/Beamling.apk` 并重启后 `/version` = 34/0.11.6；`/key?code=25` 音量 24→23 且截屏出现底部系统音量条（`dumpsys audio` 事件 `flags:0x1`）；`code=24` 在音量 100（最大）与 `code=25` 在音量 0（最小）时仍弹出音量条；`code=164` 静音切换正常；私有与公开仓 Android 构建均成功。

## v0.11.5 — 投屏中画质热切换 + 扫码/遥控/等待页全量审查落地（2026-12-19）

- **投屏中直接切换画质（手机 + Windows 两端对齐）**：手机端 `SenderActivity` 投屏仪表盘新增「画质」三段控件（流畅/标准/超清），`switchCastQuality()` 调 `CastService.requestQuality()`；`CastService` 增加 `curQuality` / `pendingQuality` / `qualityParams()`，把原本「旋转才重建编码器」的主循环泛化为「旋转或画质变化都重建」——复用同一个 `VirtualDisplay`（`setSurface`/`resize`）、新建 `MediaCodec`、重发 `type 5` 重配置，录屏授权与投屏码全程不中断。Windows 端 `pc/cast.py` 新增 `--control-file`，每 0.3 s 读档位名；变化时重建 ffmpeg 命令、清空队列与 SPS/PPS，拿到新 csd 后发 `type 5`；`pc/cast_gui.py` 新增 `.beamling.mode` 控制文件与「画质 · 投屏中可切换」控件，运行态 `set_mode()` 只写控制文件，不结束会话；另补 `parse_bitrate()` 修正 `4M`/`14M` 导致 `__STAT__` 中 `bitrate=0` 的问题。
- **扫码投屏识别与界面重做**：`ScanActivity` 把 Y 平面复制到自有缓冲后立刻归还相机缓冲（消除与相机复用的竞态）、120 ms 节流、工作线程解码；新增取景框/扫描线/成功与警告态/图库入口/角度·距离·模糊提示/相机权限降级。`QrDecoder` + `ScanUtil` 支持旋转、缩放裁剪与多次尝试，拒绝普通网页与 WiFi QR；JVM 合成帧测试覆盖 base/small/roll/pitch/yaw/blur/noise/dark/offset/combo/hard，**35/35 PASS（181 ms）**。
- **遥控器整卡可拖动**：`RemoteActivity` 改为「卡片内除按钮外任意文字/空白处按住即可拖动」（6 dp 阈值），可点击子视图优先消费触摸，其余事件冒泡到卡片；配合右侧贴边可上下拖动的「遥控」悬浮圆钮，右手单手操作更顺。
- **接收端加固**：`ReceiverActivity.buildWaitingUi()` 在窄屏把等待页放进 `ScrollView` 避免溢出；HTTP 8767 由单线程顺序处理改为 `Executors.newFixedThreadPool(6)`，APK 下载/升级上传不再阻塞 `/key`、`/show`、`/focus`。
- **全量 UI 审查与对抗性复核**：系统化盘点手机端（准备/投屏/遥控卡片/扫码）与 PC 控制台（设置/投屏中）各状态按钮、布局、视觉与交互后，对结论反向验证，修正两处真实缺陷：① 画质切换后 `curQuality` 需等主循环消费，ticker 的反向同步会在窗口期把 `quality` 拉回旧值造成按钮「回弹」→ 新增 `requestedQuality()` / `qualityPending()`，pending 期间高亮目标档位且不做反向同步；② 已有 pending 时点回当前档位原先直接 return、不会撤销请求 → `requestQuality()` 在 `q == curQuality` 时清空 pending。**按键灵敏度审查结论为无需改动**：干净采样（仅音量/方向键，直连）p50 305 ms / p90 335 ms / 最快 34 ms，~335 ms 来自 `injectInputEvent(..., WAIT_FOR_FINISH)` 同步注入的固有开销，改异步会被厂商 `InputDispatcher` 丢弃（v0.11.2 已验证）；同时识别出两个测量陷阱：Python `urllib` 不认 CIDR 形式的 `NO_PROXY` 而走系统代理返回 502，以及用 BACK/HOME/MENU 做压测会把接收端 Activity 切走、8767 随之关闭（此时需 8768 `LAUNCH` 恢复）。
- **构建修复**：Windows `cmd.exe` 命令行上限约 8191 字符，类文件增多后 `d8.bat` 报「命令行太长」。两仓 `android/build.sh` 改为先把 `build/classes` 打成 `build/obj/classes.jar`，再以单个 jar 作为 d8 program input。
- 版本：v0.11.5 / versionCode 33；协议帧不变（type 5 重配置复用既有语义）。
- 验证：投影仪覆盖 `/system/priv-app/Beamling/Beamling.apk` 并重启后 `/version` = 33/0.11.5，`/Beamling.apk` 与 `/MiniCast.apk` 别名 SHA 一致、`Cache-Control: no-store`、未知路径 404、`beamling_keyd=running`、`ReceiverActivity` 前台；`/focus`、`/show?pin=` 正确 PIN 200 / 错 PIN `bad_pin`、8768 `LAUNCH` 远程启动恢复前台；PC 画质热切 E2E（hd → latency → ultra）两次 `reconfig 已发送`，接收端日志 `video cfg changed, reopen decoder` 两次；`tests/test_pc.py` 5/5 PASS、GUI `--smoke` rc=0、`py_compile` 通过、私有与公开仓 Android 构建均成功、扫码 35/35、公开仓隐私扫描无命中。Release APK 沿用 `beamling-cast-release/beamling.keystore`（证书指纹与 v0.11.4 一致，可覆盖安装）。

## v0.11.4 — 虚拟遥控 F+/F− 调焦手感复刻实体 + 右侧可拖动悬浮「遥控」圆钮 + PC 控制台补齐对焦/投屏界面（2026-12-19）

- **F+ / F− 调焦参照图与灵敏度修复**：拆厂商 `PhoneWindowManager`（`services.jar`）确认 141/142 处理逻辑——`repeatCount<5` 时写 `sys.lzn.motor.action=1/2` 并广播 `action.eostek.adjtfocus(action=1/2)`，抬起广播 action=3；`EostekSystemService` 线程 100ms 轮询才显示 `AdjustFocusView` 参照图。之前虚拟遥控只注入 16ms 的 DOWN+UP，Eostek 线程常常错过按下态（参照图不出现），也只写 1 次电机动作（偏不灵敏）。`KeyDaemon` 对 141/142 改为注入物理按键序列：DOWN(repeat 0) → 4×重复 DOWN(repeat 1..4，45ms 间隔) → UP（约 200ms，电机动作写 5 次）；`RemoteActivity` 的 F+/F− 按住时每 ~200ms 循环发送该序列（串行等回包），单次点按也稳定显示 FOCUS 参照图 ~1.5s。
- **遥控入口改右侧贴边悬浮圆钮**：`SenderActivity` 撤掉顶栏「遥控器」胶囊，改为 root 上叠放的 54dp 圆形「遥控」悬浮按钮（渐变蓝紫、阴影），默认位于屏高约 66% 的右边缘（右手拇指区），可在右侧上下拖动（夹在状态栏与底部导航栏之间），点按打开遥控悬浮卡片；准备页与投屏仪表盘都常驻可点。
- **Windows 控制台补齐投影仪控制**：`pc/cast_gui.py` 投影仪行新增「对焦」「投屏界面」按钮（与手机同款）：`/focus`；`投屏界面` 先 `GET /show?pin=`，连不上/`bad_pin` 处理，再回退 LAN 8768 `LAUNCH pin=`（`socket` 直接连接，PIN 校验与锁定提示一致）。
- 版本：v0.11.4 / versionCode 32；协议帧不变。
- 验证：投影仪重启后 `/version` 32/0.11.4；`/key?code=141` 单次 → logcat `EOSTEK KEYCODE_FOCUS_UP` ×6、`AdjustFocusController: showWindow cmd: 3` ×6，截图稳定出现「闪菲智能 ==FOCUS==」参照图；虚拟遥控长按 F+ 0.9s → 4 次注入（24 次 FOCUS 事件、7 次 cmd 3），参照图持续显示；发送页 720×1280 截图：顶栏只剩「检查更新」，右侧「遥控」圆钮约 62%–66% 屏高位置，可上下拖动，点按打开遥控卡片；PC 控制台逻辑与手机共用同一接口（`--smoke` 通过）；`tests/test_pc.py` 5/5 PASS。

## v0.11.3 — 手机远程启动投影仪 Beamling + `/show` 校验 PIN 与后台启动兜底（2026-12-19）

- **投影仪没启动 Beamling 也能远程打开**：投影仪端 `KeyDaemon`（root，init 服务 `beamling_keyd`）新增 LAN 监听 `0.0.0.0:8768`，接受一行 `LAUNCH pin=<4位投屏码>`；读取 App `shared_prefs/beamling_recv.xml` 的投屏码校验（每 IP 60s 内错 5 次锁 30s），通过后 `am start -n com.beamling.app/.ReceiverActivity` 拉起/切回接收界面；回复 `ok / bad_pin / locked / err`。实测进程被 kill 后（8767 无监听）8768 返回 ok，约 1–3 秒后接收界面到前台、8767 恢复监听。
- **手机端统一入口 `ProjectorOpener`**：先 `GET /show?pin=`（Beamling 已运行：前台或后台），失败再走 `投影仪IP:8768` 的 `LAUNCH pin=`；返回 shown / launched / bad_pin / locked / no_helper / unreachable 并映射中文提示。发送页「投影仪控制」卡新增「启动投影仪 Beamling」按钮；遥控悬浮卡片底部按钮改为「投屏界面」（后台→切回，未启动→启动）。
- **`/show` 加固**：增加 `pin` 校验（错误返回 `bad_pin`）；并在 App 内 `startActivity` 被 ROM 拦截（日志 `ActivityManager: Activity start request from 10054 stopped`）时，由同机 `127.0.0.1:8768` 的 root 辅助进程 `am start` 兜底。实测 `/show` 在投屏或非投屏后台场景都能切回前台（173 ms）。
- **`am start` 细节**：从 root 辅助进程启动时不要带 `-f 0x10200000`（`REORDER_TO_FRONT`）——实测新进程启动的新任务会落到非前台 stack 不显示；普通 `am start -n com.beamling.app/.ReceiverActivity` 在「进程被杀、任务不存在」和「后台任务存在」两种场景都能拉起/切到前台。
- 版本：v0.11.3 / versionCode 31。
- 验证：JVM `ProjectorOpener` 实测 wrong pin→bad_pin、前台/后台→shown、kill 进程后→launched（1.1s）；投影仪重启后 `/version` 31/0.11.3、`beamling_keyd=running`、8768 可连；发送页 720×1280 截图「启动投影仪 Beamling」按钮显示正常；`tests/test_pc.py` 5/5 PASS、GUI `--smoke` 通过。

## v0.11.2 — 遥控器改为可拖动悬浮卡片 + 修复方向键注入 + 一键回投屏（2026-12-19）

- **修复方向/OK/返回/菜单等按键不生效**：`KeyDaemon` 原来用 `injectInputEvent(..., 0)`（ASYNC）注入，厂商 ROM 的 `InputDispatcher` 报 `Asynchronous input event injection failed` 并丢弃（只有 HOME/音量/对焦等全局键被 WindowManager 拦截才生效）。改为 `WAIT_FOR_FINISH(1)` 同步注入，并用 `SOURCE_KEYBOARD`；实测投影仪桌面焦点可用方向键移动、`totti dispatchKeyEvent : 22`。
- **悬浮遥控卡片**：`RemoteActivity` 改为 `Theme.Translucent.NoTitleBar` 透明悬浮窗，初始贴屏幕右下（宽约屏宽 62%，夹在 196–244dp），圆角深色卡片 + 顶部「⠿ 遥控器 · 按住拖动」手柄（拖动基于 `BOTTOM|END` 偏移、夹在屏幕内）+ ✕ 关闭；从发送页「遥控器」按钮以 `NEW_TASK|SINGLE_TOP` 打开，盖在 Beamling 页面上，不遮住整屏。布局保持实体遥控器复刻并整体缩小，一屏完整可见。
- **一键回投屏（`GET /show?pin=`）**：接收端新增 `/show`，调用 `ReceiverService.wakeTemporarily()` + `bringToFront()`（`REORDER_TO_FRONT`）把后台的接收界面拉回前台，投屏会话不中断、Surface 重建后自动恢复。卡片底部新增「回投屏 / 对焦 / 设置」一行。实测：PC 投屏中注入 HOME 切到桌面（会话保持）→ `/show` 后 `ReceiverActivity` 回前台，日志 `surface changed, rebind decoder` → `video decoder started`，发送端继续出帧 431 帧正常结束。
- 版本：v0.11.2 / versionCode 30；协议不变（HTTP 新增 `/show`）。
- 验证：投影仪 `/version` 返回 30/0.11.2；`/key?code=22` 注入后桌面焦点移动；悬浮卡片截图（右下 62% 宽）与拖动后截图正常；`tests/test_pc.py` 5/5 PASS、GUI `--smoke` 通过。

## v0.11.1 — 遥控模拟器复刻实体遥控器布局（2026-12-19）

- **手机遥控界面重做**：按投影仪实体遥控器自上而下复刻——顶部「电源 / 信号源」（中间为装饰麦克风孔），自绘圆形方向键 + 中央 OK（按方位判定、边界内滑动可切换按键、分区高亮、长按连发），「返回 / 菜单」（原语音麦克风按钮已省略），底部三列：音量摇杆（音量+/音量−）、主页 + 静音、F+ / F− 手动对焦摇杆（长按连发）。
- **F+ / F− 手动对焦恢复**：新增键码 `141`（F+，厂商 `KEYCODE_FOCUS_UP`）/ `142`（F−，`KEYCODE_FOCUS_DOWN`），经 `/key` 注入后由投影仪厂商 WindowManager 发 `action.eostek.adjtfocus` 驱动对焦电机；不再用「自动对焦」替代实体 F+/F− 键。
- **扩展行**：实体遥控器没有的「设置」（厂商设置页）与「自动对焦」（`GET /focus`，约 10–20 秒）保留在遥控器机身下方；并压缩机身尺寸，360×640dp 一屏可完整看到整只遥控器。
- 版本：v0.11.1 / versionCode 29；协议不变。
- 验证：投影仪 720×1280@320dpi 实拍确认布局与实体遥控器一致；模拟器内点按 电源/方向/OK/音量/F+ 经 `/key` 注入成功（`remote key injected code=141/19/23/24`，厂商日志 `EOSTEK KEYCODE_FOCUS_UP`；音量 4→5→1→0）；`tests/test_pc.py` 5/5 PASS、GUI `--smoke` 通过。

## v0.11.0 — 手机遥控模拟器 + 投屏中 UI 增强 + 后台投屏验证（2026-12-19）

- **遥控模拟器（手机端 + 接收端 `/key`）**：新增 `RemoteActivity`（电源/信号源/设置/方向+OK/返回/主页/菜单/音量±/静音/自动对焦；方向与音量长按连发）；接收端 HTTP 8767 新增 `GET /key?code=<KeyCode>&repeat=<1..20>&pin=<4位投屏码>`，校验投屏码后经 root 辅助进程（`KeyDaemon`，只监听 `127.0.0.1:18768`，token 文件 `/data/misc/beamling_key_token` 仅 root 与 Beamling 可读）用 `InputManager.injectInputEvent` 注入按键；信号源（178）与设置（2005）直接拉起厂商 `QuickSourceActivity` / `MainSettings`。普通安装无注入权限时降级支持音量/静音/主页/信号源/设置/自动对焦。
- **投屏中界面增强**：投屏态隐藏标题与「检查更新」、标题栏保留紧凑「遥控器」按钮；点击仪表盘弹出「投屏链路详情」（设备/档位/编码/分辨率/码率/声音/延迟/队列/反馈/时长）并可复制诊断信息；停止投屏改为按住约 0.65 秒防误触；静音按钮醒目显示并联动通知栏；通知栏新增「静音/取消静音」action；新增 `CastTileService` 快捷设置磁贴（一键开始/停止）。
- **后台投屏验证**：在投影仪实测 `HOME` 切后台再打开 Beamling：会话保持、发送端 0 丢帧、重新进入后自动重建视频解码并恢复；无需额外代码改动（`vdec` 已支持 surface 重建 + 反馈请求关键帧）。
- **投影仪配置（本机）**：`/system/bin/beamling-keyd.sh` + `/init.bigfish.rc` 服务 `beamling_keyd`（root、`ulimit -v unlimited`、Android env）；token 文件；`su` 权限已恢复原样（root:shell 4750）。
- 版本：v0.11.0 / versionCode 28；协议帧格式不变（v3）。
- 验证：投影仪实机 `/key` 音量 2→3→2、主页、信号源、设置、方向/OK 均成功；`tests/test_pc.py` 5/5 PASS；待手机安装 v0.11.0 实机回归遥控 UI 与投屏仪表盘交互。

## v0.10.3 — 修复手机投屏页只剩顶部品牌行；接收端启动恢复 App 轻休眠属性（2026-12-19）

- **修复投屏中界面只显示「Beamling + 检查更新」**（Xiaomi 17 Pro Max / HyperOS 4 实测）：`SenderActivity` 的 `ScrollView` 原来开启 `fillViewport=true`，投屏页内容比视口矮时会被强制按 EXACT 视口高度（2404 px）重新测量；该机型框架在此约束下把首个子项（横向品牌行）量成全部可用高度 2230 px，导致标题、副标题、投屏仪表盘与按钮全部被量成 0 高度（诊断实测 `#0 h=2230 / #1 h=0 / #2 h=0 / #5 h=0`），品牌行内部垂直居中，于是表现为页面中央孤零零一行。修复：`setFillViewport(false)`（按内容自然高度从顶部排列，准备页仍可滚动），同时去掉 ScrollView 与内容之间多余的 `FrameLayout holder` 并显式 `setGravity(TOP)`；投屏页恢复完整仪表盘（计时、画面、码率、声音、延迟、链路健康、静音、最小化、停止投屏）。
- **接收端启动恢复 App 轻休眠属性**：真关机时厂商 `HiRMBroadcastReceiver` 会把 `persist.sys.suspend.mode` 写回 `shutdown`；`ReceiverActivity.onCreate` 现在检查并恢复为 `lightsleep`（实测：置 `shutdown` 后重启接收端自动变回 `lightsleep`），保持 App「待机 / 唤醒 / 投屏自动唤醒」可用；不改 `setting_standby_mode`，遥控器电源键仍走厂商 `shutdown` 真关机（灯灭、风扇停）。
- 版本：v0.10.3 / versionCode 27；协议帧格式不变（v3）。
- 验证：投影仪实机 `/version` versionCode 27；HyperOS 4 手机投屏仪表盘实拍显示计时 00:11、画面 496×1080 H.265、实时码率 10.0 Mbps、声音 带声音、端到端延迟 3 ms、连接优秀及静音/最小化/停止投屏按钮；接收端 `persist.sys.suspend.mode` 自动恢复实测通过；PC 协议回归 `tests/test_pc.py` 5/5 PASS，GUI `--smoke` 通过。

## v0.10.0 — 扫码投屏（一码多用）+ 角色自动识别 + 投影仪自动对焦 + 旧版升级修复（2026-12-18）

- **修复旧版 MiniCast 手机端「检查更新」报 SHA-256 不符**：根因是更名前 v0.7.0 更新器请求 `/MiniCast.apk`，新接收端对未知路径返回 `200` 提示文本被当成安装包；现 `/MiniCast.apk` 别名到当前 APK（与 `/version` 的 `sha256` 一致），未知路径改为 `404`；`/version` 每次按当前文件重新计算 SHA-256 并加 `Cache-Control: no-store`；发送端校验失败时重取一次版本与安装包后再判定，并校验 APK 魔数 `PK`。
- **一码多用**：等待页二维码内容变为 `http://<IP>:8767/Beamling.apk?pin=<投屏码>`（服务器忽略查询参数，相机扫码仍直接下载 APK；App 内扫码读取 `pin` 自动连接）；二维码卡片标题改为「扫码安装 / 投屏」。
- **手机端「扫码投屏」（v0.10.0）**：发送页设备卡片新增「扫码投屏」按钮 → 内置扫码页（Camera1 预览 + ZXing core 解码，纯代码取景框/压暗/角标）；识别二维码中的 IP/端口/投屏码后自动填入并开始投屏；拒绝非 Beamling 网页/普通二维码；相机权限被拒时回退手动输入。
- **设备角色自动识别**：`MainActivity` 入口自动路由——无触摸屏/leanback/电视模式直接进入 `ReceiverActivity`，触屏手机/平板直接进入 `SenderActivity`；只有从页面底部「切换角色」进入时才显示手动选择页。启动无需再手动选接收端/发送端。
- **投影仪自动对焦（v0.10.0）**：接收端 HTTP 8767 新增 `GET /focus`：投屏中返回 `busy_casting`，未装厂商对焦组件返回 `no_focus_app`；否则确保 `sys.threeto.bootcompleted=1`、临时点亮并拉起 `com.threeto.autofocus/.MainActivity`（实测 11–19 秒后自动回到接收等待页）。手机发送页「投影仪控制」卡片改为「待机 / 唤醒 / 自动对焦」三个紧凑按钮。
- **修复投屏中交互消失 / 中断无反馈（手机发送端 v0.10.0 回归）**：
  - `SenderActivity.enterCastingUi()` 现在直接启动状态 ticker（不再只依赖 `onResume`）：即使录屏授权弹窗不触发 pause/resume 或 onResume 先于 onActivityResult，投屏仪表盘也会持续刷新、静音/最小化/停止按钮正常出现。
  - `CastService` 反馈读线程在收到首包后启用 4 秒读超时看门狗：WiFi 静默断开或投影仪异常退出且无 RST 时，主动判定「连接已中断（4 秒未收到投影仪反馈）」并关闭连接，手机界面回到准备页并给出红色错误横幅（ticker 启动宽限调到 2.5s）。
  - 「最小化 · 去播放视频」按钮文案精简为「最小化」，避免 360dp 竖屏下换行；投屏仪表盘在 360×640dp 模拟与真机流程截图复核（计时、码率、静音、停止均正常显示）。
- **界面微调**：二维码卡片说明文案精简避免换行截断；投影仪控制卡片标题/提示更新。
- 版本：v0.10.0 / versionCode 23；协议帧格式不变（v3）。
- 验证（投影仪 Android 9 + PC）：`/version` 与 `/Beamling.apk`、`/MiniCast.apk` SHA-256 一致；未知路径 404；真机等待页截图二维码 OpenCV 解码包含 `Beamling.apk?pin=`（实际 IP/投屏码已脱敏，示例见下）；`/focus` 在 prop=0 下可拉起对焦并完成返回；投屏中 `/focus` 返回 `busy_casting`；PC 投屏 200 帧 0 丢帧；JVM 扫码解析/旋转解码测试 15/15 PASS；公开 `tests/test_pc.py` 5/5 PASS；GUI 冒烟通过。

## v0.9.1 — 手机端/入口页排版重做 + 投影仪遥控焦点修复（2026-12-18）

- **宽屏限宽居中**：手机发送页与入口页在横屏/平板/TV 上内容列最大 560dp 居中（不再被拉成超宽横条）；卡片内边距 18→16dp。
- **排版比例与层级**：头部标题 24sp；标签 12.5sp；投屏码 4 格限宽 ≤300dp 居中（格子 56dp 高 / 24sp 数字、间距 8dp）；画质由 3 张高卡片改为 3 段紧凑分段（58dp 高，两行：档位 + 规格），说明合并；「开始投屏」按钮收紧为 16.5sp/14dp 纵向内边距；「投影仪电源」「投影仪端 App」改为紧凑卡片（新增 14sp 小号按钮，约 42dp 高），说明文字缩短为 1–2 行；底部留白 36dp，页脚不再贴边截断。
- **入口页**：角色卡改为紧凑（修复底部行占位 View 撑高整张卡的问题）；无触摸屏的投影仪/电视启动即聚焦「作为接收端」卡片，按一次 OK 即进入等待页；保留 OK 兜底聚焦（焦点在 ScrollView 等不可点击容器时先移焦点）。
- **遥控器验证（投影仪实机）**：入口页启动聚焦角色卡 → OK 进入接收端；投屏中 OK 呼出控制面板（默认焦点「收起」）→ 方向键右移至「断开本次投屏」（红色高亮）→ OK 断开（发送端显示「投影仪已断开连接」）；返回键关闭面板；再按 OK 打开后直接 OK 点「收起」关闭。
- 版本：v0.9.1 / versionCode 22；协议帧与 HTTP 接口无变化。

## v0.9.0 — 扫码安装 + 手机给投影仪升级 + 等待页改版（2026-12-18）

- **接收端等待页**：改为左右分栏（品牌/状态/大号投屏码 + 「手机扫码安装」二维码卡片），投屏码牌不再被挤压；二维码内容为 `http://<IP>:8767/Beamling.apk`，手机没装 App 也能扫码安装。纯 Java QR 生成器（`QrCode.java`，Byte 模式 / 纠错 M / 版本 1–10 / 掩码自动优选）与 `QrView.java`（白底圆角 + 静区），无第三方依赖；已用 OpenCV 从真机截图解码校验。
- **手机 → 投影仪升级**：接收端 HTTP 8767 新增 `POST /install`（校验包名/版本更高/签名一致后调起系统安装器，需在投影仪上确认，无静默安装）；手机发送页新增「投影仪端 App」卡片（显示接收端版本 + 「检测并升级投影仪端」，后台线程 + 可读错误：不是 Beamling 包 / 版本不够新 / 签名不一致 / 传输中断 / 无法启动安装器）。
- **健壮性**：接收端 `launchMode=singleTask`；新实例启动前让进程内旧实例释放端口，监听端口被占用时自动重试（修复 Activity 被重建/重复启动时 `EADDRINUSE` 导致 8765/8767 全灭的问题）。
- 版本：v0.9.0 / versionCode 21；协议帧格式不变（v3）。
- 握手阶段的探测/垃圾流量不再在等待页显示技术错误（静默处理，只有真实拒绝才提示）。
- 文档新增脱敏实机截图 `docs/images/android-waiting-qr.png`。
- 验证：真机截图二维码可被 OpenCV 解码为下载 URL；`POST /install` 对垃圾文件返回 `bad_apk`、对旧版本 APK 返回 `not_newer`（投影仪端未被改动）；手机端按钮实测读回接收端版本「接收端 v0.9.0」；公开 `tests/test_pc.py` 5/5 PASS。

## v0.8.3 — 手机端投影仪待机/唤醒（2026-12-18）

- **手机 App 新增「投影仪电源」卡片**（发送端准备页底部）：选好投影仪（或手动填 IP）后点「让投影仪待机」/「唤醒投影仪」，App 调 `GET http://<投影仪IP>:8767/sleep|wake`（与 PC 控制台同一接口）；显示「已进入轻休眠 / 已发送唤醒」或可读错误（未开启轻休眠/设备管理：`no_permission`；机型不支持：`sleep_failed`；无响应等）。请求在后台线程执行，按钮防重复点击。
- 手机端「唤醒」后接收端会回到等待页；投屏开始时若投影仪处于轻休眠，接收端仍会自动亮屏（v0.8.1 机制）。
- 接收端代码未变；PC `cast.py` / `cast_gui.py` 仅版本号同步为 0.8.3。
- 验证：在投影仪（Android 9，系统常驻版 v0.8.3/20）上直接点 App 的「让投影仪待机」→ `mWakefulness=Asleep`、进程/服务存活、Wi‑Fi 保持；PC 发送 `/wake` 后恢复 `Awake`；等待页/电源卡片布局经 UI dump 与截图核对。
- 版本：v0.8.3 / versionCode 20。

## v0.8.2 — PIN 防暴力尝试（2026-12-18）

- **接收端 PIN 限速**：同一来源 IP 在 60 秒窗口内输错 5 次投屏码后锁定 30 秒；锁定期间不再校验 PIN，直接回错误反馈 `errCode=4`（发送端显示「投屏码尝试次数过多，请稍后再试」），等待页红胶囊显示剩余秒数（「请 N 秒后再试」）；锁定到期重新计数，成功连接清零。按 IP 记录、最多 64 条并自动清理，不影响其他设备。
- **发送端错误映射**：PC `cast.py` 与 Android `CastService` 增加 `errCode=4` 的人话提示。
- 协议帧格式不变（仍为协议 v3），仅新增错误码取值；旧发送端不读反馈时行为仍是断开连接。
- 真机验证：连续 5 次错码后第 6 次与正确码均 0.3 s 内被 `errCode=4` 拒绝，等待页显示锁定提示；31 s 后正确码恢复正常投屏（116 帧 / 0 丢帧）。
- 版本：v0.8.2 / versionCode 19。

## v0.8.1 — 投影仪待机/唤醒 + 接收端常驻服务（2026-12-18）

- **仓库检索优化（2026-12-18）**：GitHub 仓库由 `beamling` 更名为 **`beamling-cast`**（旧链接自动跳转）；简介补充中英文功能关键词，topics 扩到 20 个（screen-mirroring / screen-casting / wireless-display / android-tv / projector / miracast-alternative / airplay-alternative 等）；README 增加中文副标题与检索关键词说明。应用名与包名 `com.beamling.app` 不变。

- **接收端常驻**：新增 `ReceiverService` 前台服务（等待/投屏期间保活进程 + Wi-Fi 高性能锁）；收到 TCP 投屏连接时用 `ACQUIRE_CAUSES_WAKEUP` WakeLock 点亮屏幕，并把接收界面拉回前台——在轻休眠待机下投屏可自动亮屏。
- **HTTP 控制接口（8767）**：新增 `GET /sleep` 与 `GET /wake`。`/sleep` 优先调用 `PowerManager.goToSleep()`（需特权系统安装具备 `DEVICE_POWER`），否则回退到 `DevicePolicyManager.lockNow()`（需激活设备管理，新增 `BeamlingAdminReceiver` + `res/xml/device_admin.xml`）；`/wake` 点亮屏幕 30 秒并拉起接收界面。
- **PC 控制台**：选中投影仪后显示「待机 / 唤醒」按钮；新增命令行工具 `pc/projector_ctl.py --ip <IP> sleep|wake|status`。
- 权限：`WAKE_LOCK`、`REQUEST_INSTALL_PACKAGES` 沿用；设备管理接收器受 `BIND_DEVICE_ADMIN` 保护。协议帧格式未变（仍为协议 v3）。
- 已知前提：要让投影仪待机保网需机型支持轻休眠（如 `persist.sys.suspend.mode=lightsleep`），且厂商息屏时可能强杀第三方应用——需系统常驻安装/白名单；普通安装时不影响原有投屏功能。
- 修复/验证：真机验证 `/sleep` → 轻休眠（ADB/WiFi/8765/8767 保持在线）→ 投屏连接自动唤醒并正常出图（延迟 25–34 ms，0 丢帧）；`/wake` 点亮并回到接收界面。

## v0.8.0 — 更名 Beamling · 首个公开版本（2026-12）

- **更名**：MiniCast → **Beamling**（beam 光束 + -ling 小巧）。应用名、包名 `com.beamling.app`、APK 文件名 `Beamling.apk`、日志标签、PC 环境变量（`BEAMLING_*`）与配置文件（`beamling-gui.json`）全部同步更新。
- **协议标识统一**：握手魔数改为 `0x424C5354`（`"BLST"`），UDP 发现为 `BEAMLING|` / `BEAMLING_DISCOVER`，自更新路径 `/Beamling.apk`。帧格式与反馈机制沿用协议 v3；与改名前的内部 v0.6/v0.7 构建不互通，收发两端需同为 v0.8.0+。
- **签名密钥**：默认路径 `android/beamling.keystore`（环境变量 `BEAMLING_KEYSTORE`）；发布版使用独立发布密钥。
- 其余功能与 v0.7.0 相同；PC 端与协议回归测试通过，Android 接收端在 Android 9 投影仪实机复测。

## v0.7.0 — 首个公开版本（2026-12）

将此前内部迭代整合为可公开构建的开源版本。核心特性：

### Android（同一 APK 含接收端与发送端）
- 接收端：MediaCodec 硬解 H.264/H.265，SurfaceView 按比例居中；AAC-LC 硬解 AudioTrack；4 位投屏码；单客户端（第二路立即拒绝）。
- 发送端：MediaProjection 录屏 + 编码器（优先 HEVC，失败回退 H.264），Android 10+ `AudioPlaybackCapture` 系统内录（绝不使用麦克风）；横竖屏旋转自适应。
- 协议 v3：视频/音频帧携带发送端单调时钟时间戳；音频为主时钟的音画同步（视频落后 >150ms 不渲染）。
- 反馈通道（`codecId bit3`）：接收端 200ms 状态包 + 收到心跳即时回包；发送端据此估算 RTT / 端到端延迟，做快速断线、友好错误（投屏码错误/版本过旧）、按需关键帧与 ABR（延迟高 0.6s 降码率、稳定 3s 回升）。
- `type 6` 心跳：解决手机静止画面不产帧被 6s 空闲看门狗误判断线的问题，同时兼容旧接收端。
- 发现：UDP 8766 探测-单播即时应答，保留旧版 1.2s 广播。
- 旋转：复用同一个 `VirtualDisplay`（`setSurface` + `resize`），规避 Android 14+ 单次 `createVirtualDisplay` 限制；`type 5` 重配置通知接收端重建解码器。
- 有界视频队列 `VQueue`（低延迟 2 帧 / 高清 6 帧），满时在关键帧边界整段丢帧；解码器异常自动重建并等关键帧。
- 新 UI（纯代码绘制，无 XML/第三方库）：手机端设备发现 → 4 格投屏码 → 三档画质卡 → 投屏仪表盘；投影仪端舞台式等待页 + 遥控控制面板（焦点高亮）。
- 自更新：投影仪端 HTTP 8767 提供 `/version` 与 `/Beamling.apk`，手机端校验 SHA-256 后调系统安装器（Android 签名校验为准）。

### Windows PC 发送端
- `pc/cast.py`：ffmpeg `gdigrab` 抓主屏（DPI 感知、自动识别物理分辨率）+ H.264 编码；`soundcard` WASAPI loopback 20ms 块 → AAC 192k；三档画质 `latency / hd / ultra`；有界发送队列 + 关键帧边界丢帧；心跳 + 反馈读取；`--stats-json` 输出机器可读状态。
- `pc/cast_gui.py`：Canvas 自绘深色控制台（设备发现、三档画质卡、4 格投屏码、实时延迟/码率/帧率/分辨率仪表盘、日志窗、窗口置顶、0.1s 优雅停止）。

### 测试与文档
- `tests/mock_receiver.py` + `tests/test_pc.py`：反馈/旧接收端/错 PIN/关闭反馈/音频五组协议回归。
- `docs/PROTOCOL.md`、`docs/ARCHITECTURE.md`、`docs/SECURITY.md`、`docs/ROADMAP.md`。

> 状态说明（2026-12-18）：PC 端与协议回归测试通过；Android 接收端已在 Android 9（armeabi-v7a）投影仪上实机验证——等待页/PIN 错误提示/遥控器控制面板、标准档 1080p 视频 + AAC 音频、反馈通道（RTT 2–27 ms，端到端延迟约 10–30 ms，队列 0，丢帧 0）。Android 手机发送端的新界面与 ABR 真机回归待完成。
