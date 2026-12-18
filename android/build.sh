#!/usr/bin/env bash
# Beamling Android build (portable)
#
# Requirements:
#   - JDK 17+            : JAVA_HOME, or javac/keytool on PATH
#   - Android SDK        : platforms;android-34 + build-tools (aapt2/d8/zipalign/apksigner)
#                          ANDROID_HOME or ANDROID_SDK_ROOT (common paths auto-detected)
# Optional:
#   - BEAMLING_KEYSTORE  : signing keystore path
#                          default: ./beamling.keystore (created automatically if missing)
# Output:
#   - build/Beamling.apk
#
# Keep your keystore private. If you publish builds, others only need the APK; you need the
# same keystore to ship updates that Android accepts as an in-place upgrade.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) EXE=".exe" ;;
  *) EXE="" ;;
esac

# ---------- JDK ----------
if [ -z "${JAVA_HOME:-}" ] && [ -x "$ROOT/../tools/jdk17/bin/javac$EXE" ]; then
  JAVA_HOME="$(cd "$ROOT/../tools/jdk17" && pwd)"
fi
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac$EXE" ]; then
  JAVAC="$JAVA_HOME/bin/javac$EXE"
  KEYTOOL="$JAVA_HOME/bin/keytool$EXE"
else
  JAVAC="$(command -v javac || true)"
  KEYTOOL="$(command -v keytool || true)"
fi
if [ -z "${JAVAC:-}" ] || [ ! -x "$JAVAC" ]; then
  echo "ERROR: javac not found. Install JDK 17+ and set JAVA_HOME." >&2
  exit 1
fi
if [ -z "${KEYTOOL:-}" ] || [ ! -x "$KEYTOOL" ]; then
  echo "ERROR: keytool not found (part of the JDK)." >&2
  exit 1
fi
# SDK tools (d8 / apksigner launchers) expect java on PATH or JAVA_HOME set
if [ -z "${JAVA_HOME:-}" ]; then
  JAVA_HOME="$(cd "$(dirname "$JAVAC")/.." && pwd)"
fi
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"

# ---------- Android SDK ----------
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ] && [ -d "$ROOT/../tools/android-sdk" ]; then
  SDK="$(cd "$ROOT/../tools/android-sdk" && pwd)"
fi
if [ -z "$SDK" ]; then
  for c in "$HOME/AppData/Local/Android/Sdk" "$HOME/Library/Android/sdk" \
           "$HOME/Android/Sdk" "/usr/lib/android-sdk" "/opt/android-sdk"; do
    if [ -d "$c" ]; then SDK="$c"; break; fi
  done
fi
if [ -z "$SDK" ] || [ ! -d "$SDK" ]; then
  echo "ERROR: Android SDK not found. Set ANDROID_HOME (or ANDROID_SDK_ROOT)." >&2
  exit 1
fi
BT="$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1 || true)"
PLATFORM_DIR="$(ls -d "$SDK"/platforms/android-* 2>/dev/null | sort -V | tail -1 || true)"
if [ -z "$BT" ] || [ -z "$PLATFORM_DIR" ]; then
  echo "ERROR: Android SDK needs platforms;android-34 and build-tools;34.0.0." >&2
  exit 1
fi
AJ="$PLATFORM_DIR/android.jar"
AAPT2="$BT/aapt2$EXE"
ZIPALIGN="$BT/zipalign$EXE"
if [ -n "$EXE" ] && [ -f "$BT/d8.bat" ]; then D8="$BT/d8.bat"; else D8="$BT/d8"; fi
if [ -n "$EXE" ] && [ -f "$BT/apksigner.bat" ]; then APKSIGNER="$BT/apksigner.bat"; else APKSIGNER="$BT/apksigner"; fi
for tool in "$AAPT2" "$D8" "$ZIPALIGN" "$APKSIGNER"; do
  if [ ! -e "$tool" ]; then echo "ERROR: missing SDK tool: $tool" >&2; exit 1; fi
done
PY="$(command -v python3 || command -v python || true)"
if [ -z "$PY" ]; then echo "ERROR: python3 not found." >&2; exit 1; fi

winpath() {
  if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s' "$1"; fi
}

# 第三方 jar（目前仅 android/libs/zxing-core-*.jar，Apache-2.0，用于 App 内扫码）
LIBS_CP=""
D8_EXTRA=()
if [ -d libs ]; then
  for j in libs/*.jar; do
    [ -f "$j" ] || continue
    pj="$(winpath "$ROOT/$j")"
    LIBS_CP="${LIBS_CP:+$LIBS_CP:}$pj"
    D8_EXTRA+=("$pj")
  done
fi

rm -rf build && mkdir -p build/classes build/dex build/gen

echo "[1/6] aapt2 link"
if [ -d res ]; then
  "$AAPT2" compile --dir "$(winpath "$ROOT/res")" -o "$(winpath "$ROOT/build/res.zip")"
  "$AAPT2" link -I "$(winpath "$AJ")" --manifest "$(winpath "$ROOT/AndroidManifest.xml")" \
    --min-sdk-version 26 --target-sdk-version 29 -o "$(winpath "$ROOT/build/base.apk")" \
    "$(winpath "$ROOT/build/res.zip")" --java "$(winpath "$ROOT/build/gen")"
else
  "$AAPT2" link -I "$(winpath "$AJ")" --manifest "$(winpath "$ROOT/AndroidManifest.xml")" \
    --min-sdk-version 26 --target-sdk-version 29 -o "$(winpath "$ROOT/build/base.apk")"
fi

echo "[2/6] javac"
{ find src -name "*.java"; [ -d build/gen ] && find build/gen -name "*.java"; } > build/sources.txt
"$JAVAC" -encoding UTF-8 -source 8 -target 8 -bootclasspath "$(winpath "$AJ")" \
  ${LIBS_CP:+-classpath "$LIBS_CP"} \
  -d build/classes @build/sources.txt

echo "[3/6] d8"
# Windows cmd.exe 命令行上限约 8191 字符；类文件多时逐项传给 d8.bat 会报「命令行太长」。
# 先把编译产物打成 jar 作为单个 program input 传入（d8 支持 jar 输入），libs/*.jar 仍作为附加输入。
mkdir -p build/obj
"$JAVA_HOME/bin/jar$EXE" cf "$(winpath "$ROOT/build/obj/classes.jar")" -C "$(winpath "$ROOT/build/classes")" .
"$D8" --lib "$(winpath "$AJ")" --min-api 26 --output build/dex \
  "$(winpath "$ROOT/build/obj/classes.jar")" "${D8_EXTRA[@]}"

echo "[4/6] package"
"$PY" - <<'PYEOF'
import os
import zipfile

base, dex, out = "build/base.apk", "build/dex/classes.dex", "build/unaligned.apk"
with zipfile.ZipFile(base, "r") as zin, zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        zout.writestr(item, zin.read(item.filename))
    zout.write(dex, "classes.dex")
print("packed:", os.path.getsize(out))
PYEOF

echo "[5/6] zipalign"
"$ZIPALIGN" -f 4 build/unaligned.apk build/aligned.apk

echo "[6/6] apksigner"
KS="${BEAMLING_KEYSTORE:-$ROOT/beamling.keystore}"
if [ ! -f "$KS" ]; then
  echo "Keystore not found, generating: $KS"
  echo "Keep it private and out of git; reuse it for future updates."
  "$KEYTOOL" -genkeypair -keystore "$(winpath "$KS")" -alias beamling -keyalg RSA \
    -keysize 2048 -validity 10000 -storepass android -keypass android \
    -dname "CN=Beamling, OU=Dev, O=OpenSource, C=CN" >/dev/null 2>&1
fi
"$APKSIGNER" sign --ks "$(winpath "$KS")" --ks-key-alias beamling --ks-pass pass:android \
  --key-pass pass:android --out "$(winpath "$ROOT/build/Beamling.apk")" "$(winpath "$ROOT/build/aligned.apk")"

ls -lh build/Beamling.apk
echo DONE
