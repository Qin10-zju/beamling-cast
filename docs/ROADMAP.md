# Roadmap

## Near term (v0.10.x and next)
- [x] In-cast quality hot-switch on both phone (`CastService.requestQuality` + type 5 reconfig) and PC (`--control-file` / `.beamling.mode`) senders (v0.11.5).
- [x] Full UI review + adversarial re-check of phone (prep / casting / remote card / scanner) and PC console, incl. draggable-area and QR-angle handling (v0.11.5).
- [x] Receiver on-device verification on Android 9 armeabi-v7a projector (waiting UI, PIN error,
      control sheet, 1080p + audio, feedback RTT/latency, wrong-PIN error code, directed-broadcast discovery).
- [ ] Phone sender on-device regression of the new UI + ABR / need-key feedback path + in-app QR scanner camera path.
- [x] QR code on the receiver waiting screen so phones without the app can scan and install (v0.9.0).
- [x] Phone sender can push its own APK to the receiver for upgrade (`POST /install`, v0.9.0).
- [x] One QR for install + in-app scan-to-cast (PIN embedded in URL query), auto device-role routing (v0.10.0).
- [x] Projector autofocus command from the phone/PC (`GET /focus`, vendor component, v0.10.0).
- [x] Legacy update path compatibility for pre-rename MiniCast v0.7 clients (`/MiniCast.apk` alias + proper 404, v0.10.0).
- [ ] Add phone-sender screenshots/video to `docs/images/`.
- [x] Rate-limit PIN attempts in the receiver and show lock-out feedback (v0.8.2: 5 fails / 60 s per IP → 30 s lock, `errCode=4`).
- [ ] Receiver: optional mDNS/SSDP advertisement so Beamling can appear in LAN discovery
      lists on desktop OSes (not a replacement for system Miracast).
- [ ] PC: mute toggle + volume control in the GUI; automatic mode fallback when the link
      degrades (restart encoder at a lower preset).

## Mid term
- [ ] Session encryption (X25519 + AES-GCM or ChaCha20-Poly1305) negotiated opt-in,
      keeping the current protocol for compatibility.
- [ ] Linux / macOS sender (ffmpeg x11grab / avfoundation + PipeWire / CoreAudio).
- [ ] Receiver: Android TV Leanback launcher banner + remote-first navigation.
- [ ] Phone sender: adaptive resolution (e.g. drop from 1080p to 720p when ABR hits floor).
- [ ] Optional clipboard/file transfer channel (out of scope for mirroring core).

## Ideas / explored but deferred
- Miracast / Wi-Fi Direct: requires hardware p2p support; many cheap projectors lack it.
- Power-on/standby control: most projectors drop Wi-Fi in standby; practical routes are
  smart plugs, IR blasters or HDMI-CEC, i.e. hardware/OS integration outside this app.
- Multi-client simultaneous mirroring: intentionally unsupported; single client keeps
  latency and decoder behaviour predictable.
