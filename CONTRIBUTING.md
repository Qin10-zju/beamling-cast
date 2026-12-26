# Contributing to Beamling

Thanks for your interest! Issues and pull requests are welcome.

## Ground rules

- **Original code only.** Do not paste decompiled code, leaked binaries, APK assets or
  third-party UI resources. If a feature is inspired by another product, describe the
  idea and write a clean implementation.
- **No new runtime dependencies on Android.** The app is intentionally built against
  the Android framework only (no AndroidX, no Gradle plugins). Keep it that way unless
  there is a strong reason and the maintainers agree first.
- **Protocol changes touch three places + docs**: `android/.../ReceiverActivity.java`,
  `android/.../CastService.java`, `pc/cast.py`, and `docs/PROTOCOL.md`. Keep backward
  compatibility with existing receivers/senders whenever possible (use the negotiated
  bits / additive frame types).
- **UI**: code-drawn views live in `Ui.java` / `PinView.java` / `BackdropView.java` (Android)
  and `pc/cast_gui.py` (Canvas). Keep animations small and cheap — this is a latency-sensitive tool.

## Development checks

```bash
# Python syntax
python -m py_compile pc/cast.py pc/cast_gui.py tests/mock_receiver.py tests/test_pc.py

# Protocol regression tests (needs ffmpeg; audio case needs soundcard + numpy)
python tests/test_pc.py

# Android APK (needs JDK 17 + Android SDK platforms;android-34, build-tools;34.0.0)
export ANDROID_HOME=/path/to/android-sdk
bash android/build.sh
```

For manual testing, start the receiver on an Android device/projector, then connect
from the PC (`python pc/cast.py --ip <ip> --pin <pin>`) or from the phone app.

## Pull requests

- Keep changes focused; describe what you tested and on which devices/OS versions.
- Update `CHANGELOG.md` under an "Unreleased" section when behaviour changes.
- By contributing you agree your work is licensed under the GNU General Public License v3.0 (GPL-3.0-only).
