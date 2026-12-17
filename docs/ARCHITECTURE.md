# Architecture & Design Notes

Beamling is small on purpose: no Gradle, no AndroidX, no third-party Android libraries; the PC
sender is a single Python script plus a Canvas-based Tk GUI. Everything is drawn in code and the
protocol is documented byte-for-byte (`docs/PROTOCOL.md`).

## 1. Components

```
Android APK (com.beamling.app)
├── MainActivity        role chooser (receiver / sender)
├── ReceiverActivity    projector/TV side: TCP 8765 + UDP 8766 + HTTP 8767 + decoder UI
├── CastService         phone sender foreground service: capture → encode → TCP
├── SenderActivity      phone UI: discovery, PIN, quality cards, live dashboard
├── PinView             ／ 4-digit PIN input (hidden EditText + four boxes)
├── Ui / BackdropView   design tokens, drawables in code, static ambient background
└── UpdateProvider      content:// provider for the self-update APK

Windows sender
├── pc/cast.py          ffmpeg capture/encode + WASAPI loopback + protocol + feedback
├── pc/cast_gui.py      dark Canvas control console (Tkinter), spawns cast.py
└── pc/*.bat            double-click launchers
```

### Data flow

```
 Phone: MediaProjection ─▶ VirtualDisplay ─▶ MediaCodec(H.264/H.265) ─┐
        AudioPlaybackCapture ─▶ AAC-LC ───────────────────────────────┼─▶ TCP 8765
 PC:    ffmpeg gdigrab ─▶ libx264 ────────────────────────────────────┤
        WASAPI loopback ─▶ AAC-LC ────────────────────────────────────┘
                                                                      ▼
 Projector: reader ─▶ VQueue ─▶ MediaCodec decoder ─▶ SurfaceView
                   └─▶ audioQ ─▶ AAC decoder ─▶ AudioTrack
           feedback writer ──▶ 36-byte status packets（每 200 ms + 心跳即时回包）
           watchdog         ──▶ 6 s 无任何数据 → 关连接并给出原因
```

## 2. Android receiver (`ReceiverActivity`)

Threads per session:

| thread | responsibility |
|---|---|
| `accept` | `ServerSocket(8765)` loop; `sessionBusy` gate rejects a second client immediately |
| `reader` | blocking read of frames; splits into video queue / audio queue; handles type 5 and type 6 |
| `watchdog` | wakes every 400 ms; closes the socket with a reason when no data arrived for 6 s |
| `feedback` | 36-byte status packets every 200 ms (only if `codecId bit3`) |
| `vdec` | owns the video `MediaCodec`; rebuilds on surface change / config version change / errors; 4 s no-output watchdog |
| `adec` | owns the AAC decoder + `AudioTrack`; updates `lastAudioPtsUs` |

Key decisions and why:

- **Stream phase has no `SO_TIMEOUT`.** A 1 s read timeout would fire in the middle of a large
  I-frame on a slow Wi-Fi link and corrupt framing. Instead the stream blocks and a watchdog
  closes the socket on total silence. Only the tiny header phase keeps a 10 s timeout.
- **`VQueue` drops at keyframe boundaries.** On overflow the whole backlog is discarded and the
  decoder waits for the next keyframe (`dropping`). Dropping a single P-frame would break the
  reference chain and freeze/stain the picture.
- **A/V sync with audio as master.** Sender stamps video and audio frames with its monotonic clock
  at send time. Receiver passes PTS into the decoder; if a decoded video frame is more than 150 ms
  behind the latest audio timestamp it is released without rendering. AudioTrack buffer is kept
  tiny (`max(minBuf*2, 8192)`).
- **Surface lifecycle.** While waiting, the `SurfaceView` is `INVISIBLE` (releases the Surface and
  clears any stale frame). Each session re-applies layout, makes the view visible, and the decoder
  thread rebinds/reopens whenever `surface` changes or becomes null.
- **Immersive stage UI + remote focus.** Waiting screen is full-screen with a large 4-digit PIN
  board, phone/PC guide cards, and a footer. During casting a status pill fades out after 3 s;
  OK / click opens a control sheet whose default focus sits on "收起" so a stray OK never
  disconnects. Focused buttons are highlighted (StateListDrawable).
- **Discovery + HTTP servers** live in the same activity so a single foreground component is enough
  for a TV-style device: UDP 8766 answers probes and broadcasts legacy announcements; TCP 8767
  serves the installed APK for phone self-updates.

## 3. Android sender (`CastService` + `SenderActivity`)

`CastService` runs a single `cast-main` thread plus helper threads (`cast-audio`, `cast-ping`,
`cast-fb`). Session lifecycle is protected by a generation counter `runGen`:

- `cleanup(gen)` is idempotent and only clears shared state if `gen == runGen`; starting a new
  session first cleans the previous one synchronously.
- **Stop path closes the socket first**, then releases codecs/projection. This unblocks any thread
  stuck in `out.write` (which would otherwise ignore a `running=false` flag). The UI calls
  `stopService()`; the notification action calls `ACTION_STOP` on the same `stopCurrent()` path.
- **UI state machine** reads static volatile fields (`active`, `connected`, `lastError`,
  `curLatencyMs`, `curRxQueue`, `curFeedback`, `curW/H/Bitrate/...`). The activity gives the
  service a 1.5 s grace window before declaring "ended" so there is no flash back to the setup
  screen right after granting screen capture.
- **Rotation** reuses the one `VirtualDisplay` (Android 14+ forbids calling
  `createVirtualDisplay()` twice on a MediaProjection token): create new encoder → `setSurface` →
  `resize` → release old encoder → send type 5 when the new encoder emits its format. Long edge is
  clamped to the quality preset (portrait 1080×2400 becomes 486×1080).
- **Feedback driven control loop**: ping every 500 ms; feedback thread parses 36-byte packets;
  ABR adjusts bitrate via `MediaCodec.setParameters` (disabled automatically if unsupported);
  `needKey` triggers `PARAMETER_KEY_REQUEST_SYNC_FRAME`; remote rejection maps to user-facing
  error text; EOF sets a disconnect error within ~1 s.
- **Audio** uses `AudioPlaybackCapture` only (system playback; never the microphone). Negative
  `AudioRecord.read` results are counted and abort the audio loop instead of spinning.

`SenderActivity` layout is code-drawn with a shared design system (`Ui.java`):

- Dark navy backdrop + two static radial glows (`BackdropView`, drawn once per size change).
- Setup: device card (discovered rows with radio/tag, manual IP field, search status), four-box
  PIN (`PinView`, digits only, focus/error states), three quality cards showing real trade-offs,
  gradient primary button, inline error/info banner.
- Casting: pulsing status dot, large timer, 2×2 metric tiles (resolution+codec, live bitrate,
  audio/muted, end-to-end latency), link health line, secondary mute/minimize buttons, danger stop.
- Update flow checks "install unknown apps" permission first, then downloads from the projector and
  resumes automatically when returning from Settings.

## 4. Windows sender (`pc/cast.py` + `pc/cast_gui.py`)

- **Capture size**: `dpi_aware()` (`SetProcessDpiAwareness(2)`) then `GetSystemMetrics(0/1)` for
  physical primary-screen pixels; `--screen WxH` overrides.
- **Video**: ffmpeg raw H.264 Annex-B on stdout, parsed into access units at AUD boundaries (NAL 9).
  SPS (7) / PPS (8) are captured for the header; IDR (5) marks a keyframe.
- **Bounded queue**: completed access units go to a 90-slot queue drained by a sender thread. When
  backlog ≥ 24, non-key frames are dropped; when a keyframe arrives with backlog, the stale queue is
  flushed and the stream restarts from that IDR. Audio and pings bypass the queue.
- **Audio**: `soundcard` loopback of the default speaker, 20 ms blocks → s16le → ffmpeg AAC ADTS →
  ADTS stripped → type 4 frames.
- **Failure handling**: feedback thread detects remote close/rejection; stop file watcher closes
  the socket from an independent thread so a blocked `sendall` cannot trap the process; ffmpeg is
  restarted if it exits or stops producing output. `__STAT__ {json}` lines (every 500 ms) feed the
  GUI; `--stop-file` guarantees <0.2 s stop.
- **GUI**: everything is drawn on a single Canvas (rounded cards, hover states, keyboard/IME-free
  text fields for PIN/IP with paste support, DWM dark title bar, DPI-scaled fonts/coordinates).
  Worker threads never touch Tk; they push to a `queue.Queue` polled by `root.after`.

## 5. Failure behaviour cheat-sheet

| Situation | Behaviour |
|---|---|
| Wrong PIN | Receiver sends error packet then closes; sender stays on setup, shows "投屏码错误…", focuses PIN boxes red |
| Receiver busy (2nd client) | TCP connect succeeds then closes; sender reports rejected/disconnected |
| Sender stops | Socket closed first → blocked writes abort → codecs/projection released within ~100 ms |
| Wi-Fi drops mid-cast | Feedback EOF on sender (~1 s) or 6 s idle watchdog on receiver → clean return to waiting/setup with message |
| Static phone screen | Encoder may emit no video frames; type 6 heartbeat keeps session alive; latency shows "静止" |
| Slow link | Receiver queue overflow drops whole GOP until next keyframe; sender ABR lowers bitrate when latency > 350 ms or queue > 5 |
| Rotation | Reused VirtualDisplay + new encoder + type 5; receiver re-lays out SurfaceView and waits for keyframe |
| Decoder error | Receiver releases/recreates decoder and requests keyframe via feedback; old frames never stick on surface |
| Sender/Receiver mismatch | Documented compatibility matrix; capability negotiation via `codecId` bits |

## 6. Testing strategy

- `tests/mock_receiver.py` is a tiny Python server implementing the receiver's handshake, feedback
  sender, error injection (wrong PIN), legacy mode (no feedback) and summary counters.
- `tests/test_pc.py` launches `pc/cast.py` against the mock and asserts on `__STAT__` lines and the
  mock's header log: frame counts, feedback negotiation, friendly errors, audio frame counts, exit
  codes. It uses ports ≥ 18765 to avoid reserved-port ranges on Windows.
- Manual testing on hardware: install the APK on both the projector and the phone; verify PIN,
  audio capture, rotation, feedback metrics and the GUI. See `CHANGELOG.md` for current status.
