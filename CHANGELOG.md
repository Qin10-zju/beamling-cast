# Changelog

All notable changes to Beamling are documented here.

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
