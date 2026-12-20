<p align="center">
  <img src="docs/images/banner.png" alt="Beamling · Open-source LAN screen casting &amp; mirroring">
</p>

<p align="center">
  <a href="README.md">简体中文</a> · <a href="README.en.md"><b>English</b></a>
</p>

<p align="center">
  <strong>Open-source LAN screen casting: Android phone / Windows PC → Android projector / TV</strong><br>
  <strong>开源局域网无线投屏：手机 / Windows 电脑 → Android 投影仪 / 电视</strong><br>
  No account, no ads, no time limit, no cloud relay — one APK works as both receiver and sender.<br>
  零账号、零广告、无时长限制、不经过任何服务器 —— 一个 APK 同时是接收端和发送端。
</p>

<p align="center">
  <b>Switch quality mid-cast</b> · <b>One QR to install &amp; connect</b> · <b>Your phone as the projector remote</b> · <b>Remote &amp; start casting from the notification shade</b> · <b>Scan at an angle</b><br>
  <span>投屏中随时切画质 · 一码装 App 并自动连上 · 手机就是投影仪遥控器 · 通知栏一键遥控 / 开始投屏 · 带角度也能扫码</span>
</p>

<p align="center">
  <sub><b>Beamling</b> = <b>beam</b> + <b>-ling</b> (small): a little beam of light thrown on the wall.<br>
  <b>Beamling</b> = <b>beam</b>（光束）+ <b>-ling</b>（小巧）：像投影仪投在墙上的那一束小光。</sub>
</p>

<p align="center">
  <sub>Screen mirroring · Cast phone to projector · Cast PC to TV · Wireless display · Projector / TV / set-top box · Direct LAN connection · Low latency with audio · No ads · No time limit · Free &amp; open source</sub>
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg" alt="MIT"></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3DDC84.svg" alt="Android 8+">
  <img src="https://img.shields.io/badge/Windows-10%2F11-0078D6.svg" alt="Windows 10/11">
  <img src="https://img.shields.io/badge/protocol-v3-orange.svg" alt="protocol v3">
</p>

---

## Why Beamling

If you are looking for **Android phone → projector / TV casting**, **Windows PC → projector / TV casting**, an ad-free, time-limit-free **open-source screen-mirroring app**, or a LAN-only alternative to Miracast / AirPlay / Chromecast, Beamling is built for you.

Many older Android projectors and TV boxes (for example, Hisilicon-based 2019-era devices, 32-bit armv7, without Wi-Fi Direct hardware) cannot see the system wireless-display feature, while commercial casting apps often come with ads, session limits, or cloud accounts. Beamling pushes screen and audio straight over its own LAN-only TCP stream:

- **Phone side**: `MediaProjection` screen capture + hardware encoding (H.264/H.265) + system playback audio capture (`AudioPlaybackCapture`, never the microphone), with portrait/landscape adaptation;
- **PC side**: `ffmpeg` screen capture + H.264, WASAPI loopback audio, and a dark graphical console with one-click casting; the console also controls the projector: Sleep / Wake / Autofocus / Back-to-cast screen;
- **Projector side**: minimal hardware decoding + aspect-preserving display, a 4-digit casting PIN, a single client, and feedback-driven adaptive bitrate with clear error messages.

## Status

**Current capabilities**: switch quality while casting without interrupting the picture or re-authorisation; in-app QR scanning works at an angle, blurred or in low light; your phone becomes the projector remote with a card you can drag anywhere; a persistent notification card lets you remote-control, start or stop casting without reopening the app; the waiting screen adapts to narrow displays.

- **Verified on real hardware**: Windows sender; Android receiver (PIN, control sheet, 1080p with audio, background cast & restore, auto-relaunch after the task is cleared, remote key injection); Android phone sender (casting dashboard, notification quick card, share-one-app with a floating window).
- Version history is in [CHANGELOG.md](CHANGELOG.md) (Chinese).

## Screenshots

| Windows console · setup | Windows console · casting (switch quality any time) |
|---|---|
| ![setup](docs/images/gui-setup.png) | ![casting](docs/images/gui-casting.png) |

<p align="center">
  <img src="docs/images/android-waiting-qr.png" width="720" alt="Android receiver waiting screen with QR code">
  <br><sub>Projector / TV receiver waiting screen: 4-digit PIN, one QR that both installs the app and lets the app scan to connect, and phone / PC connection hints</sub>
</p>

The Android phone sender uses the same visual language: device discovery card, 4-digit PIN entry, three quality cards and a casting dashboard (timer, bitrate, audio, latency, link health). While casting, press OK on the projector remote to open the on-screen control sheet.

<table align="center">
  <tr>
    <td align="center"><img src="docs/images/remote-fab.png" width="280" alt="Floating remote button on the sender screen"><br><sub>Sender screen · floating “Remote” button</sub></td>
    <td align="center"><img src="docs/images/remote-fab-open.png" width="280" alt="Opened remote card overlaid on the phone UI"><br><sub>Opened · floating remote card</sub></td>
  </tr>
</table>

<p align="center"><sub>Your phone becomes the projector remote: a replica of the physical layout with power / source, round D-pad + OK, back / menu, volume, home / mute, F+ / F− manual focus, and a “Cast screen / Focus / Settings” row. Directions, volume and focus support press-and-hold repeat, and the card can be dragged wherever feels natural.</sub></p>

<!-- TODO image docs/images/notif-card.png: real notification-shade card with the v0.13.8 icons (cropped to the card, status bar / clock / wallpaper removed).
     Remove the opening/closing comment markers once the image exists; keep it commented until then so nothing broken gets pushed.
<p align="center">
  <img src="docs/images/notif-card.png" width="560" alt="Persistent notification card with Remote and Start casting buttons">
  <br><sub>Persistent notification card: return to the app, open the remote or start casting while idle; Remote / Mute / Stop while casting</sub>
</p>
-->

## Features

- **One APK, two roles, automatic** — On a projector/TV (no touchscreen, leanback) the app opens straight into the receiver waiting screen; on a phone/tablet it opens straight into the sender prep screen. No manual role selection (an entry to switch roles remains at the bottom).
- **Low-latency link** — Direct TCP with `TCP_NODELAY`; video/audio frames carry sender monotonic timestamps; the receiver syncs on the audio master clock (video frames more than 150 ms behind are not rendered).
- **Stall-resistant buffering** — A bounded receiver queue (2 frames in low-latency mode, 6 in HD) drops whole frames only at keyframe boundaries, so the reference chain stays intact; a failing decoder is rebuilt automatically and requests a keyframe.
- **Reverse feedback channel (protocol v3)** — The receiver returns a 36-byte status packet every 200 ms and echoes heartbeats immediately, giving the sender real RTT / end-to-end latency, receiver queue depth, `needKey`, and error codes; the phone uses it for adaptive bitrate (ABR) and fast disconnect detection.
- **Idle-screen keepalive** — A standalone `type 6` heartbeat prevents false timeouts when a static phone screen produces no encoder frames, and stays backward-compatible with older receivers.
- **Rotation without restarting capture** — Rotation reuses the same `VirtualDisplay` (avoiding the Android 14+ one-`createVirtualDisplay` restriction) and reconfigures the receiver through a `type 5` message to resize and rebuild the decoder.
- **Share a single app / floating window** — Choose the system's “Share one app” option in the capture prompt (Android 14 QPR2+): the shared app keeps playing in a floating window on the phone while the projector shows it at the content's real aspect ratio instead of letterboxing it into the portrait canvas (the output follows content size changes).
- **PIN + single client** — The receiver shows a 4-digit PIN and readable prompts for wrong PINs/errors; a second connection is rejected immediately; five wrong PINs from one IP lock it out for 30 s.
- **In-cast interactions and disconnect feedback** — The phone casting dashboard (timer, bitrate, resolution, audio, latency, mute, minimize, stop) is driven by an independent ticker; if the projector exits or Wi-Fi silently drops, the sender detects it within 4 seconds and returns to the prep screen with an error banner.
- **Instant discovery** — UDP 8766 probe → unicast reply (<200 ms), sent as both a global broadcast and a directed `/24` broadcast (more reliable on multi-NIC Windows); manual IP entry is always available.
- **Self-update** — The receiver's HTTP 8767 server serves its own APK; the phone app checks for updates in one tap (SHA-256 check + system installer signature check; retries once on mismatch; keeps the legacy `/MiniCast.apk` path requested by pre-rename MiniCast v0.7 clients).
- **Standby / wake / autofocus (optional)** — The phone's “Projector control” card (“Standby / Wake / Autofocus”), the PC console's “Standby / Wake” buttons, or `pc/projector_ctl.py` control the projector over HTTP 8767. On models supporting `lightsleep`, standby keeps Wi-Fi alive and an incoming cast wakes the screen automatically (see “Projector standby and wake” below).
- **One QR for two jobs** — The waiting screen shows a single QR code (`http://<IP>:8767/Beamling.apk?pin=<4-digit-PIN>`). Without the app, scan with the phone camera or browser to download and install the same version; with the app installed, tap “Scan to cast” and it fills in the projector IP and PIN and starts casting.
- **Phone pushes updates to the projector** — The “Projector app” card checks the projector's version and pushes the phone's own APK to it (`POST /install`, confirmed on the projector).
- **Remote-control simulator** — A draggable “遥控” circular button floats on the right edge of the sender (default ~66% screen height, drag vertically, always tappable) and opens a translucent card docked bottom-right (~62% of screen width; any non-button text or empty area drags it with a 6 dp threshold, ✕ to close) laid out like the physical remote: Power, Source, circular D-pad with centre OK, Back, Menu, Volume rocker, Home + Mute, and F+ / F− manual-focus rockers (voice microphone omitted); a compact bottom row keeps “投屏界面 / 对焦 / 设置”. Buttons call `GET /key?code=<KeyCode>&pin=<PIN>` with PIN validation; directions, volume and focus support press-and-hold repeat; F+/F− use keycodes 141/142 injected as a physical-like sequence (DOWN + repeat 1..4 + UP, ~200 ms) so the projector shows the FOCUS reference chart and steps focus reliably. “投屏界面” returns to or remotely launches the projector’s Beamling receiver (`GET /show?pin=`, falling back to the LAN helper on port 8768); the sender’s projector-control card also has “启动投影仪 Beamling” and “自动对焦”. On a projector without key-injection permission, volume/mute/home/source/settings/autofocus still work and the rest return a clear hint.
- **In-cast UI upgrades** — While casting the title and “Check updates” are hidden and the right-edge floating “遥控” button stays; tap the dashboard for link details (resolution/codec/bitrate/latency/queue/duration) with copy-diagnostics; stop requires a ~0.65 s long press; muted state is highlighted; the notification adds Mute/Stop actions; a Quick Settings tile starts/stops casting.
- **Persistent quick card in the notification shade** — With the app in the background and no cast running, a persistent card stays in the shade: tap it to return to the app, tap “Remote” to open the remote panel, or tap “Start casting” to begin (the system still shows the screen-capture prompt once). While casting, the same card switches to “Remote / Mute / Stop”, so you never have to hunt for the app first.
- **Quality hot-switch while casting** — On the phone casting dashboard and the Windows console you can move between Smooth / Standard / Ultra at any time. The phone `CastService` reuses the existing rotation path (`VirtualDisplay.setSurface/resize` + a fresh `MediaCodec`), while the PC side writes `.beamling.mode` and `cast.py` hot-restarts ffmpeg; both send a `type 5` reconfigure once the new SPS/PPS are available and the receiver rebuilds its decoder. Session, PIN and capture grant stay intact.
- **QR scanning and scan UI** — Camera1 preview + ZXing on the Y plane, with buffers returned to the camera immediately, 120 ms throttling and worker-thread decoding; handles rotation, tilt, blur, noise, dark light, small codes and offsets (JVM synthetic frames 35/35 PASS). The scan screen adds a viewfinder, scan line, success/warning states, angle/distance/blur hints, a gallery entry and a camera-permission fallback.
- **Receiver waiting screen and concurrency** — The waiting screen scrolls on narrow displays; the HTTP 8767 server uses a 6-thread pool so APK downloads or upgrade uploads no longer block `/key`, `/show` or `/focus`.
- **Background cast on the projector** — Leaving Beamling on the projector (HOME/other apps) keeps the session alive; opening Beamling again rebuilds the decoder and resumes the picture. Phone background/lock casting works as before.
- **Receiver stays reachable** — Back on the projector only moves the receiver to the background instead of closing it; if the task is swiped away or the screen is reclaimed, the foreground service brings it back within a second, and it is rebuilt and relaunched after the process is killed; the receiver also starts automatically at boot. Your phone can therefore always discover the device and the remote always works (nothing is relaunched while the screen is off or in light sleep, so it never lights up by accident).
- **Minimal dependencies** — Android uses only the framework (no Gradle, no AndroidX; the only bundled library is ZXing core for QR decoding, Apache-2.0, see `THIRD-PARTY-NOTICES.md`); the PC side needs only `ffmpeg` and Python (`soundcard`, `numpy`; GUI uses `tkinter` from the standard library).

## Comparison

| | **Beamling** | System Miracast | Commercial casting apps | scrcpy |
|---|---|---|---|---|
| Direction | Phone/PC → projector/TV | Phone → TV | Multi-direction | Phone → PC |
| Old devices without Wi-Fi Direct | **Works** | No | Mostly works | Not applicable |
| Audio | System playback capture (no microphone) | Depends on device | Often paid tier only | Can forward |
| Account / cloud | None | None | Often required | None |
| Time limit | None | None | Common | None |
| App needed on projector | Yes (same APK) | No | Yes | No (USB/ADB) |

## Requirements

| Component | Requirement |
|---|---|
| Projector receiver | Android 8.0+ (API 26), Android 9+ recommended; `armeabi-v7a` / `arm64-v8a`; HEVC hardware decoding optional |
| Phone sender | Android 8.0+; playback audio capture requires Android 10+ and the microphone permission |
| Windows sender | Windows 10/11; Python 3.9+ with tkinter; `ffmpeg`; `soundcard`, `numpy` |

## Quick start

### 1. Projector / TV (receiver)

Download `Beamling-*.apk` from [Releases](../../releases) (or build it as described below). Install and open the app: a projector/TV (no touchscreen, leanback) enters the receiver waiting screen automatically. The waiting screen shows:

- A 4-digit casting PIN (randomly generated on first run and saved)
- Device model, IP address, and port (default `8765`)
- Connection hints for both phone and PC

### 2. Phone (sender)

Install the same APK — it opens straight into the sender on a phone/tablet. Or tap “Scan to cast” in the top-right corner and point the camera at the QR code on the projector waiting screen; the projector IP and PIN are filled in automatically and casting starts:

1. Make sure the phone and projector are on the same Wi-Fi; the app discovers devices automatically (you can also use “Scan to cast” or enter the IP manually).
2. Enter the 4-digit PIN shown on the projector screen (auto-filled when you used QR scanning).
3. Pick a quality preset: **Smooth** (720p / low latency) / **Standard** (1080p, recommended) / **Ultra** (1080p, high bitrate).
4. Tap “Start casting” and allow the system prompts in order: notifications → audio recording (used only for system playback capture, never the microphone) → screen recording.
5. While casting, see live bitrate, resolution, audio, and latency; mute, minimize, or stop.
6. The projector's waiting screen also serves the phone's “check for updates” feature, so the phone app can be upgraded in one tap.

> Rotating the phone does not interrupt casting; in portrait the picture is scaled to the long edge. Stop casting from the “Stop” button or the notification action.

### 3. Windows PC (sender)

```bash
# 1) Install Python dependencies (soundcard/numpy; tkinter ships with Python)
pip install -r pc/requirements.txt
# 2) Install ffmpeg and add it to PATH, or set BEAMLING_FFMPEG to ffmpeg.exe
# 3) Launch the graphical console
python pc/cast_gui.py          # or double-click pc\cast-gui.bat
```

The console discovers receivers on the LAN automatically: pick a device → pick a quality preset → enter the 4-digit PIN → start casting. While casting it shows live latency, bitrate, FPS, resolution, and link health; “Stop” exits gracefully in under 0.2 s, and closing the window cleans up. Once a projector is selected, the “Standby / Wake” buttons next to the title suspend or wake it remotely.

The command line works too:

```bash
python pc/cast.py --ip 192.168.1.50 --pin 1234 --mode hd
python pc/cast.py --mode latency --ip auto          # auto-discover; prompts for the PIN
python pc/cast.py --mode ultra --screen 2560x1440   # override capture resolution
```

Options: `--mode latency|hd|ultra`, `--pin`, `--ip auto|IP`, `--port 8765`, `--screen auto|WxH`, `--width`, `--fps`, `--bitrate`, `--encoder auto|x264|nvenc`, `--no-audio`, `--no-feedback`, `--stats-json`, `--seconds N`, `--stop-file PATH`. Batch files `cast-hd.bat`, `cast-latency.bat`, `cast-ultra.bat` are included.

Projector standby / wake from the command line:

```bash
python pc/projector_ctl.py --ip 192.168.1.50 sleep   # request light standby (keeps Wi-Fi)
python pc/projector_ctl.py --ip 192.168.1.50 wake    # wake the screen back to the receiver UI
```

### 4. Projector standby and wake (optional, model-dependent)

The receiver runs a persistent foreground service and holds a Wi-Fi lock while waiting or casting; when a cast connects it uses an `ACQUIRE_CAUSES_WAKEUP` wake lock to light the screen and bring the receiver UI to the front. So as long as the projector's system standby keeps Wi-Fi alive, **wake-on-cast works**:

1. **Keep networking in standby** — On some Hisilicon/Skyworth platforms, setting `persist.sys.suspend.mode` (and `setting_standby_mode`) to `lightsleep` turns “standby” into screen-off + suspend with Wi-Fi/ADB still online (the default `shutdown` really powers off and drops the network). This usually requires root/adb and is not supported on every model.
2. **Let the receiver survive standby** — Some vendors force-stop third-party apps on screen-off even if they run foreground services. Install the APK as a system app (`/system/priv-app` or `/system/app`, `android:persistent="true"` in the manifest, and vendor whitelisting if needed) to survive; a normal install cannot bypass vendor kills, in which case “wake/cast” still works if the device wakes by other means.
3. **Grant standby control** — Activate device admin on the projector (`adb shell dpm set-active-admin com.beamling.app/.BeamlingAdminReceiver`, or Settings → Device administrators; some TV systems need the `android.software.device_admin` feature). Then the phone's “Standby” or the PC console's “Standby” calls `lockNow()`; if the receiver runs as a privileged system app with `DEVICE_POWER`, it calls `goToSleep()` directly.
4. **Where to control it** — Phone: open the Beamling sender (with a projector selected or an IP entered) → “Projector control” card at the bottom → “Standby / Wake / Autofocus”. PC: console buttons or `pc/projector_ctl.py`. Autofocus calls the receiver's `GET /focus`, which launches the vendor autofocus component (about 10–20 s; requires that component on the device and returns `busy_casting` while casting).

Projectors that do not support this are unaffected: casting, audio, feedback, and self-update all work; only software standby/wake is unavailable (use the remote or a smart plug).

### 5. QR install, scan-to-cast, and projector upgrades

- **One QR, two jobs** — The receiver waiting screen shows one QR code whose payload is `http://<projector-IP>:8767/Beamling.apk?pin=<4-digit-PIN>`:
  - Phone without the app: scan with the system camera/browser → the URL downloads `Beamling.apk` and installs it (same version and signing key as the projector).
  - Phone with the app: tap “Scan to cast” → the in-app camera reads the QR code → projector IP and PIN are filled in and casting starts.
- **Automatic device-role detection** — After installing the same APK, opening it routes straight to the right role (projector/TV → receiver; phone/tablet → sender); an entry to switch roles remains at the bottom of the sender screen.
- **Phone upgrades the projector** — On the sender screen, select the projector, scroll to the “Projector app” card and tap “Check and upgrade projector”. The app reads the receiver's version and, if lower, pushes its own APK to the projector, which shows the system install prompt for confirmation with the remote.
- **Projector autofocus** — Sender → “Projector control” → “Autofocus”: the receiver launches the vendor autofocus component (`com.threeto.autofocus`), which takes about 10–20 s; while casting the request is refused (`busy_casting`); unsupported models return `no_focus_app` with a hint.
- **Legacy MiniCast upgrade compatibility** — Pre-rename clients request `/MiniCast.apk` when checking for updates; the receiver now aliases that path to the current Beamling APK (same hash as `/version`), so old clients download it and launch the system installer, which installs Beamling over the old build (uninstall the old app afterwards).
- **Limits** — The projector must already have the Beamling receiver installed and online (a phone cannot install it from nothing). System-persistent installs (`android:persistent`) cannot be replaced by the package installer; update the APK under `/system/priv-app` manually and reboot as described above. Packages signed with different keys cannot be installed over each other (“signatures do not match”).

## Quality presets

| End | Preset | Resolution | Bitrate | Receiver queue |
|---|---|---|---|---|
| Phone | Smooth | long edge ≤ 720 | H.264 4 Mbps / H.265 3 Mbps | 2 frames (low latency) |
| Phone | Standard (default) | long edge ≤ 1080 | 9 / 6 Mbps | 6 frames (jitter buffer) |
| Phone | Ultra | long edge ≤ 1080 | 14 / 10 Mbps | 6 frames |
| PC | `latency` | 1280×720 | 4 Mbps | 2 frames |
| PC | `hd` (default) | 1920×1080 | 9 Mbps | 6 frames |
| PC | `ultra` | 1920×1080 | 14 Mbps | 6 frames |

All three presets are **switchable mid-cast**: use the “画质” segmented control on the phone casting dashboard or “画质 · 投屏中可切换” in the Windows console. Switching keeps the session and capture grant; the receiver rebuilds its decoder from a `type 5` reconfigure.

## How it works

```mermaid
flowchart LR
  subgraph Phone["Android sender (same APK)"]
    MP["MediaProjection"] --> VD["VirtualDisplay"] --> VE["MediaCodec\nH.264 / H.265"]
    AC["AudioPlaybackCapture"] --> AE["AAC-LC 192k"]
  end
  subgraph PC["Windows sender"]
    FF["ffmpeg gdigrab"] --> X264["libx264"]
    LB["WASAPI loopback"] --> FA["AAC-LC 192k"]
  end
  subgraph TV["Android receiver (projector / TV)"]
    RX["TCP 8765 reader"] --> VQ["VQueue\ndrop 2 / 6 frames at keyframe boundaries"] --> VD2["MediaCodec hardware decode"] --> SV["SurfaceView centered, aspect preserved"]
    RX --> AQ["AAC decode"] --> AT["AudioTrack\naudio-master sync"]
    FB["Feedback thread\n36B @ 5 Hz + immediate ping echo"] --> RX
  end
  VE -- "type 3 video+pts (TCP 8765)" --> RX
  AE -- "type 4 audio+pts" --> RX
  X264 -- "type 3 video+pts" --> RX
  FA -- "type 4 audio+pts" --> RX
  TV -. "feedback: flags/qdepth/errCode/videoAgeMs/pingEcho\n(codecId bit 3 negotiation)" .-> Phone
  TV -. feedback .-> PC
  Phone -- "UDP 8766 BEAMLING_DISCOVER" --> TV
  TV -- "unicast reply BEAMLING|8765|MODEL|ver" --> Phone
  TV -- "HTTP 8767 /Beamling.apk (self-update)" --> Phone
```

Protocol details (handshake, frame format, feedback fields, heartbeats, discovery, compatibility matrix) are in **[docs/PROTOCOL.md](docs/PROTOCOL.md)** (Chinese; English translation pending). Threading model, trade-offs, and failure behavior are in **[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)**.

## Building

### Android APK (no Gradle)

You need JDK 17+ and Android SDK `platforms;android-34` plus `build-tools;34.0.0`.

```bash
export ANDROID_HOME=/path/to/android-sdk     # or ANDROID_SDK_ROOT
export JAVA_HOME=/path/to/jdk17              # or make sure javac/keytool are on PATH
bash android/build.sh                        # output: android/build/Beamling.apk
```

- The script runs `aapt2` → `javac` → `d8` → package → `zipalign` → `apksigner`.
- Signing key: `android/beamling.keystore` by default (auto-generated if missing). **Do not commit it.** Override with `BEAMLING_KEYSTORE=/path/to/key.keystore`.
- Only APKs signed with the same key can upgrade an installed build.

### PC side

No build step: run `pc/cast.py` or `pc/cast_gui.py` directly. Requires the packages in `pc/requirements.txt` and `ffmpeg`.

## Tests

```bash
python tests/test_pc.py
```

`tests/mock_receiver.py` is a minimal receiver simulator. `tests/test_pc.py` runs 5 scenarios against it: normal session with feedback, legacy receiver (no feedback), wrong PIN (error code 1), sender with feedback disabled, and standard mode with loopback audio (requires `soundcard`, skipped otherwise). Tests use local ports ≥18765 to stay clear of the Windows reserved port range.

## Known limitations

- **Beamling on both ends** — It does not implement system Miracast / Wi-Fi Direct, so it does not appear in the system “Wireless display” list; that gap is exactly why it exists for older devices.
- **No DRM / protected content or call audio** — A limit of `AudioPlaybackCapture`.
- **Limits of screen capture** — When the phone screen is off, or a shared floating window is collapsed into an icon, the system stops compositing that window and only audio reaches the projector (an Android platform limit). To keep watching with the phone screen off, the projector has to play the media itself (the app's own cast / DLNA); Beamling does not do media casting today.
- **Single client** — One cast at a time; a second connection is rejected immediately.
- **Security model** — Plaintext LAN traffic; failed PINs are rate-limited (5 failures per IP within 60 s → 30 s lock), but this is still not enough against eavesdropping on untrusted networks. Use only on a trusted home/office Wi-Fi. See [docs/SECURITY.md](docs/SECURITY.md).
- **Platform limits** — The PC sender is Windows-only for now and encodes H.264; whether the Android sender uses H.265 depends on the device encoder.
- **Standby/boot is model-dependent** — With the default `shutdown` standby the device really powers off and drops the network, so there is no wake-on-LAN. Only when the model supports light suspend (e.g. `persist.sys.suspend.mode=lightsleep`) and the receiver is not killed by the vendor on screen-off can standby keep Wi-Fi alive and wake on cast (see “Projector standby and wake”). Otherwise use the remote / IR / smart plug / HDMI-CEC.
- **Version compatibility** — Package `com.beamling.app`, handshake magic `BLST`, discovery prefix `BEAMLING`; not interoperable with pre-rename MiniCast builds. Install the same version on both ends.
## Roadmap

See [docs/ROADMAP.md](docs/ROADMAP.md): session encryption, mDNS discovery, Linux/macOS senders, Android TV Leanback support, adaptive resolution on the phone sender, and more.

## Project layout

```
android/                 Android sources (no Gradle, framework only)
  AndroidManifest.xml
  build.sh               portable build script (JDK + Android SDK command-line tools)
  res/                   app and notification icons
  res/xml/device_admin.xml device-admin policy (force-lock only, for standby control)
  libs/zxing-core-3.5.3.jar  QR decoding (Apache-2.0)
  src/com/beamling/app/  ReceiverActivity / ReceiverService / BeamlingAdminReceiver / CastService / SenderActivity / ScanActivity / Ui / PinView ...
pc/
  cast.py                Windows sender (capture, encode, protocol, feedback)
  cast_gui.py            dark Canvas console (with projector standby/wake buttons)
  projector_ctl.py       projector standby/wake CLI (HTTP 8767 /sleep /wake /focus)
  requirements.txt       Python dependencies
  *.bat / cast-*.bat     double-click launchers
tests/                   mock receiver and protocol regression tests
docs/                    protocol, architecture, security, roadmap, images
```

## Contributing

Issues and PRs are welcome; please read [CONTRIBUTING.md](CONTRIBUTING.md) first. Especially welcome: real-device test reports (phone model / projector model / Android version), senders for other platforms, encryption and PIN rate-limiting work, and UI improvements.

## License

[MIT](LICENSE) © 2026 Beamling Contributors

---

<p align="center"><a href="README.md">简体中文</a> · <b>English</b></p>
