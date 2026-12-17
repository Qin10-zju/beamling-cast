#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Beamling projector power control (HTTP 8767).

Usage:
    python pc/projector_ctl.py --ip 192.168.1.50 sleep
    python pc/projector_ctl.py --ip 192.168.1.50 wake

sleep: asks the receiver (installed on an Android projector) to enter system
standby via DevicePolicyManager.lockNow(). On projectors whose suspend mode is
set to "lightsleep" (persist.sys.suspend.mode=lightsleep), Wi-Fi stays up and
the Beamling receiver stays alive, so the next cast / `wake` lights it again.
Requires Beamling device admin to be active on the projector.
wake: turns the screen on and brings the receiver UI to the front.
"""
import argparse
import json
import sys
import urllib.request


def ctl(ip, action, port=8767, timeout=5.0):
    url = "http://%s:%d/%s" % (ip, port, action)
    try:
        with urllib.request.urlopen(url, timeout=timeout) as r:
            body = r.read().decode("utf-8", "replace")
        js = json.loads(body)
        return js
    except Exception as e:
        return {"ok": False, "error": str(e)}


def main():
    ap = argparse.ArgumentParser(description="Beamling projector sleep/wake control")
    ap.add_argument("action", choices=["sleep", "wake", "status"])
    ap.add_argument("--ip", default="", help="projector IP (required for sleep/wake)")
    ap.add_argument("--port", type=int, default=8767, help="receiver HTTP port (default 8767)")
    ap.add_argument("--timeout", type=float, default=5.0)
    a = ap.parse_args()
    if a.action == "status":
        r = ctl(a.ip, "version", a.port, a.timeout) if a.ip else {"ok": False, "error": "need --ip"}
        print(json.dumps(r, ensure_ascii=False))
        return 0 if r.get("ok", True) and "error" not in r else 1
    if not a.ip:
        print("error: --ip is required", file=sys.stderr)
        return 2
    r = ctl(a.ip, a.action, a.port, a.timeout)
    print(json.dumps(r, ensure_ascii=False))
    if r.get("ok"):
        print(("projector sleep requested (lightsleep keeps Wi-Fi; cast wakes it)"
               if a.action == "sleep" else "projector wake requested"))
        return 0
    print("failed: %s" % r.get("error", "unknown"), file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
