# Security Model

Beamling is designed for a **trusted home/office LAN**. It has no accounts, no cloud service and
does not send telemetry. This document states clearly what it does and does not protect.

## Trust boundaries

| Asset | Protection |
|---|---|
| Screen/audio stream (TCP 8765) | **Not encrypted.** Anyone who can sniff the LAN (e.g. shared office/guest Wi-Fi, or ARP spoofing) may read or inject traffic. Use only on networks you trust. |
| Joining a session | 4-digit PIN shown on the receiver's waiting screen (`codecId bit2/4`). Prevents accidental connections from other devices on the LAN, **not** a strong authentication mechanism. |
| Receiver discovery (UDP 8766) | Broadcast probe/reply containing model name, TCP port and version only. No personal data. |
| Update channel (HTTP 8767) | Serves the receiver's own installed APK, plus `GET /sleep`, `GET /wake`, `GET /focus` (launch the vendor autofocus component) and `POST /install` (push an APK to the receiver). **Plain HTTP**, no auth. Integrity relies on the Android package signature: only APKs signed with the same key can be installed as an upgrade over an existing install. SHA-256 from `/version` is an extra check, not a trust anchor. |
| Local app data | SharedPreferences: PIN (receiver), last IP/PIN/quality (sender). No logs uploaded anywhere. |

## Known weaknesses / limitations

1. **PIN brute force (mitigated, not eliminated)**: since v0.8.2 the receiver rate-limits failed
   PINs per source IP: 5 failures within a 60 s window lock that IP for 30 s (subsequent attempts get
   `errCode=4`; the waiting screen shows the remaining seconds; a successful login clears the counter).
   This makes online guessing impractical (≈135 guesses/hour per IP), but it is a soft lockout that
   only affects the offending IP and resets when the lock expires; a 4-digit space is still small, so
   do not expose the receiver to untrusted networks. There is no global/account lockout by design.
2. **No transport encryption/integrity**: an on-path attacker can view the screen, inject video or
   send fake feedback packets. Planned opt-in encryption is on the roadmap; it does not exist yet.
3. **Self-update / pushed install over HTTP**: a LAN attacker can replace the offered APK, but
   Android will refuse to install it unless signed with the same private key. `POST /install`
   additionally requires the same package name, a newer `versionCode` and a matching signature,
   and the install always needs on-device confirmation (no silent install) — a LAN peer cannot
   install arbitrary apps this way, but it can make the projector show an install prompt.
   Anyone on the LAN can also call `/sleep` / `/wake` / `/focus` (availability nuisance only; `/focus`
   only relaunches the installed vendor autofocus activity and is refused while casting). Keep your signing
   keystore private. If you sideload a modded APK signed with another key you must uninstall first.
5. **QR code carries the PIN (v0.10.0)**: the waiting-screen QR encodes the APK download URL plus the
   current 4-digit casting PIN in its query string, so anyone who can photograph the screen can read
   both. This is equivalent to the PIN already being displayed on the same screen in large digits; do
   not show the waiting screen on a public/untrusted display. The query string is ignored when the URL
   is opened in a browser (APK download only).
4. **QR code on the waiting screen** exposes the receiver's LAN IP and the APK download URL to
   anyone who can see the screen; treat the screen as semi-public in shared spaces.
6. **Discovery spoofing**: a rogue device can answer `BEAMLING_DISCOVER` with its own IP. The
   sender still needs the receiver's PIN; the user should verify the device name/IP before casting.
7. **No authentication on the feedback socket**: only relevant once a session is established.
8. **Audio capture scope**: `AudioPlaybackCapture` only captures apps that allow capture. Voicemail,
   phone calls and DRM-protected playback are excluded by Android. The app never opens the
   microphone; the `RECORD_AUDIO` permission is required by the platform for playback capture and is
   used for nothing else.

## Permissions (Android app)

| Permission | Reason |
|---|---|
| `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE` | LAN sockets; Wi-Fi state hint before discovery |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION` | Keep screen capture alive while the app is backgrounded (Android 14+ requires the typed permission) |
| `RECORD_AUDIO` | **Only** for `AudioPlaybackCapture` system audio capture (Android 10+). Declining results in silent casting; the app never records from the microphone |
| `POST_NOTIFICATIONS` | Show the ongoing casting notification with a Stop action (Android 13+); declining does not block casting |
| `REQUEST_INSTALL_PACKAGES` | Self-update: hand the downloaded APK to the system installer |
| `CAMERA` (v0.10.0) | Optional: in-app QR scanner on the sender. Frames are decoded locally on-device; nothing is stored or uploaded. Declining falls back to manual IP/PIN entry |

## Safe usage checklist

- Use Beamling on a WPA2/WPA3 home Wi-Fi or trusted office LAN only.
- Do not forward ports 8765/8766/8767 to the internet.
- Keep the projector's waiting screen visible only when you intend to cast.
- Builds published by the maintainers are signed with a fixed key; verify download hashes from the
  release page if you obtain APKs outside GitHub Releases.
