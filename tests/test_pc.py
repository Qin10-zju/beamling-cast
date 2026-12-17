#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Protocol regression tests for Beamling PC sender (pc/cast.py).

Runs pc/cast.py against tests/mock_receiver.py covering:
  1. normal session with feedback channel (v0.7 protocol)
  2. legacy receiver (no feedback) -> must not falsely disconnect
  3. wrong PIN -> receiver sends error packet -> friendly error
  4. sender with --no-feedback (debug / compatibility)
  5. HD mode with loopback audio (skipped if `soundcard` is unavailable)

Usage:
    python tests/test_pc.py
Environment:
    BEAMLING_FFMPEG  path to ffmpeg if it is not on PATH (optional)
    BEAMLING_TEST_PORT  first local port to use (default 18765)
"""
import json
import os
import subprocess
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CAST = os.path.join(ROOT, "pc", "cast.py")
MOCK = os.path.join(ROOT, "tests", "mock_receiver.py")
PY = sys.executable
BASE_PORT = int(os.environ.get("BEAMLING_TEST_PORT", "18765"))


def has_soundcard():
    try:
        r = subprocess.run([PY, "-c", "import soundcard, numpy"],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=15)
        return r.returncode == 0
    except Exception:
        return False


def run_case(name, port, mock_mode="normal", extra=None, seconds=4, pin="1234",
             mock_args=None, expect_error=None, min_video=0, expect_feedback=None,
             min_audio=0, no_audio=True, expect_header_fb=None):
    print("\n=== %s (port %d, mock=%s) ===" % (name, port, mock_mode), flush=True)
    mock_cmd = [PY, "-u", MOCK, "--port", str(port), "--mode", mock_mode,
                "--seconds", str(seconds + 3), "--pin", "1234"] + (mock_args or [])
    mock = subprocess.Popen(mock_cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, encoding="utf-8", errors="replace")
    time.sleep(0.4)
    cast_cmd = [PY, "-u", CAST, "--mode", "latency", "--ip", "127.0.0.1",
                "--port", str(port), "--pin", pin, "--seconds", str(seconds),
                "--screen", "auto", "--stats-json"]
    if no_audio:
        cast_cmd.append("--no-audio")
    cast_cmd += (extra or [])
    try:
        r = subprocess.run(cast_cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                           text=True, encoding="utf-8", errors="replace", timeout=seconds + 25)
        out = r.stdout
        rc = r.returncode
    except subprocess.TimeoutExpired as e:
        out = e.stdout or ""
        if isinstance(out, bytes):
            out = out.decode("utf-8", "replace")
        rc = -999
    try:
        mock_out, _ = mock.communicate(timeout=10)
    except subprocess.TimeoutExpired:
        mock.kill()
        mock_out, _ = mock.communicate()

    lines = out.splitlines()
    stats = []
    for ln in lines:
        if ln.startswith("__STAT__ "):
            try:
                stats.append(json.loads(ln[len("__STAT__ "):]))
            except Exception:
                pass
    last = stats[-1] if stats else {}
    errs = []
    if rc != 0:
        errs.append("exit code %s" % rc)
    if expect_error:
        if expect_error not in (last.get("error") or ""):
            errs.append("expected error containing %r, got %r" % (expect_error, last.get("error")))
    else:
        if last.get("state") != "ended":
            errs.append("final state=%r error=%r" % (last.get("state"), last.get("error")))
    if min_video and int(last.get("video", 0)) < min_video:
        errs.append("video frames %s < %s" % (last.get("video"), min_video))
    if expect_feedback is not None:
        seen_fb = any(bool(s.get("feedback")) == expect_feedback for s in stats if s.get("state") == "casting")
        if not seen_fb:
            errs.append("feedback=%s not observed in casting stats" % expect_feedback)
    if min_audio:
        max_a = max([int(s.get("audioFrames", 0)) for s in stats] or [0])
        if max_a < min_audio:
            errs.append("audio frames %s < %s" % (max_a, min_audio))
    header_lines = [l for l in mock_out.splitlines() if "MOCK header" in l]
    if expect_header_fb is None:
        expect_header_fb = expect_feedback
    if expect_header_fb is not None and header_lines:
        want = "fb=1" if expect_header_fb else "fb=0"
        if want not in header_lines[0]:
            errs.append("mock header missing %s: %s" % (want, header_lines[0]))

    for ln in lines:
        if not ln.startswith("__STAT__ "):
            print("  [cast]", ln)
    print("  [stat]", {k: last.get(k) for k in
                       ("state", "error", "video", "audioFrames", "mbps", "dropped",
                        "latency", "rtt", "feedback", "elapsed")})
    for ln in header_lines:
        print("  [mock]", ln)
    if errs:
        print("  RESULT: FAIL - " + "; ".join(errs))
        return False
    print("  RESULT: PASS")
    return True


def main():
    ff = os.environ.get("BEAMLING_FFMPEG", "")
    if not ff:
        print("note: BEAMLING_FFMPEG not set; cast.py will look for ffmpeg on PATH/project dirs")
    results = {}
    results["normal-feedback"] = run_case(
        "normal session with feedback", BASE_PORT, min_video=60,
        expect_feedback=True, seconds=4)
    results["legacy-receiver"] = run_case(
        "legacy receiver without feedback", BASE_PORT + 1, mock_mode="old",
        min_video=50, expect_feedback=False, expect_header_fb=True, seconds=3)
    results["bad-pin"] = run_case(
        "wrong PIN is rejected with friendly error", BASE_PORT + 2, mock_mode="reject-pin",
        pin="9999", expect_error="投屏码错误", seconds=4)
    results["sender-no-feedback"] = run_case(
        "sender --no-feedback", BASE_PORT + 3, extra=["--no-feedback"],
        min_video=40, expect_feedback=False, seconds=3)
    if has_soundcard():
        results["audio"] = run_case(
            "video + loopback audio", BASE_PORT + 4, extra=["--mode", "hd"],
            no_audio=False, min_video=40, expect_feedback=True, min_audio=30, seconds=4)
        # extra --mode hd above comes after the default --mode latency; argparse keeps the last one
    else:
        print("\n=== audio test SKIPPED (soundcard/numpy not installed) ===")
        results["audio"] = True

    print("\n===== SUMMARY =====")
    ok = True
    for k, v in results.items():
        print("  %-22s %s" % (k, "PASS" if v else "FAIL"))
        ok = ok and v
    print("ALL PASS" if ok else "SOME TESTS FAILED")
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
