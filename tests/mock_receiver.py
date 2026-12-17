#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Mock Beamling receiver for protocol tests (v0.8.1)."""
import argparse
import socket
import struct
import sys
import threading
import time

MAGIC = 0x424C5354
FB_FMT = ">BBhiiiqqi"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=18765)
    ap.add_argument("--pin", type=int, default=1234)
    ap.add_argument("--mode", default="normal", choices=["normal", "old", "reject-pin", "silent"])
    ap.add_argument("--seconds", type=float, default=15)
    ap.add_argument("--need-key-once", action="store_true")
    ap.add_argument("--slow-feedback", action="store_true", help="simulate slow link: big age/latency")
    args = ap.parse_args()

    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", args.port))
    srv.listen(1)
    srv.settimeout(args.seconds)
    print("MOCK listening", args.port, "mode", args.mode, flush=True)
    try:
        c, addr = srv.accept()
    except socket.timeout:
        print("MOCK timeout accept", flush=True)
        return
    c.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    f = c.makefile("rb")

    def rd(fmt):
        n = struct.calcsize(fmt)
        b = f.read(n)
        if len(b) < n:
            raise EOFError("eof in header")
        return struct.unpack(fmt, b)

    magic, w, h, codec = rd(">iiii")
    l0, = rd(">i"); csd0 = f.read(l0)
    l1, = rd(">i"); csd1 = f.read(l1)
    apres, = rd(">i")
    sr = ch = 0
    if apres == 1:
        sr, ch = rd(">ii")
    pin = None
    if codec & 4:
        pin, = rd(">i")
    print(f"MOCK header magic={magic:x} {w}x{h} codec={codec} hevc={codec&1} hd={(codec>>1)&1} fb={(codec>>3)&1} "
          f"csd={len(csd0)}/{len(csd1)} audio={apres} sr={sr} ch={ch} pin={pin}", flush=True)
    if args.mode == "reject-pin" or pin != args.pin:
        if codec & 8:
            pkt = struct.pack(FB_FMT, 0x5A, 2, 0, 0, 1, -1, 0, 0, 0)
            c.sendall(pkt)
            time.sleep(0.1)
        print("MOCK reject pin", flush=True)
        c.close(); srv.close(); return
    if args.mode == "old":
        print("MOCK old-style receiver (no feedback)", flush=True)

    state = {"v": 0, "a": 0, "ping": 0, "k": 0, "last_video_arr": None, "last_ping": 0,
             "need_key": bool(args.need_key_once), "stop": False, "first_pts": None, "last_pts": None,
             "video_bytes": 0, "keyframes": 0, "max_gap": 0.0, "t_prev": None}

    def reader():
        try:
            c.settimeout(None)
            while not state["stop"]:
                t = f.read(1)
                if not t:
                    break
                typ = t[0]
                ln, = struct.unpack(">i", f.read(4))
                pts = None
                if typ in (3, 4):
                    pts, = struct.unpack(">q", f.read(8))
                data = f.read(ln)
                if len(data) < ln:
                    break
                now = time.time()
                if typ in (0, 3):
                    state["v"] += 1
                    state["video_bytes"] += ln
                    state["last_video_arr"] = now
                    if state["t_prev"]:
                        state["max_gap"] = max(state["max_gap"], now - state["t_prev"])
                    state["t_prev"] = now
                    if state["first_pts"] is None:
                        state["first_pts"] = pts
                    state["last_pts"] = pts
                    if b"\x00\x00\x00\x01\x65" in data[:16] or b"\x00\x00\x01\x65" in data[:16] or b"\x00\x00\x00\x01\x25" in data[:8] or b"\x00\x00\x01\x25" in data[:8]:
                        state["k"] += 1
                        state["need_key"] = False
                elif typ in (1, 4):
                    state["a"] += 1
                elif typ == 6:
                    state["ping"] += 1
                    if len(data) >= 8:
                        state["last_ping"] = struct.unpack(">q", data[:8])[0]
                elif typ == 2:
                    print("MOCK peer:", data.decode("utf-8", "replace"), flush=True)
        except Exception as e:
            print("MOCK reader end:", e, flush=True)

    th = threading.Thread(target=reader, daemon=True)
    th.start()

    if args.mode == "old":
        t0 = time.time()
        while th.is_alive() and time.time() - t0 < args.seconds:
            time.sleep(0.1)
        print("MOCK old-style wait done", flush=True)
    if args.mode != "old":
        t0 = time.time()
        k_sent = 0
        while not state["stop"] and time.time() - t0 < args.seconds:
            time.sleep(0.2)
            now = time.time()
            age = -1
            if state["last_video_arr"] is not None:
                age = int(max(0, min(1500, (now - state["last_video_arr"]) * 1000)))
            if args.slow_feedback:
                age = 420 if age >= 0 else -1
            flags = (1 if apres else 0) | (8 if (codec & 2) else 0)
            if state["need_key"]:
                flags |= 4
            pkt = struct.pack(FB_FMT, 0x5A, flags, 0, 0, 0, age, state["last_ping"], state["last_pts"] or 0,
                              int((now - t0) * 1000))
            try:
                c.sendall(pkt)
            except Exception as e:
                print("MOCK send fb error", e, flush=True)
                break
            if state["need_key"] and k_sent < 3:
                pass
            if args.need_key_once and (now - t0) > 1.5 and state["need_key"]:
                state["need_key"] = False

    # wait reader finish (bounded)
    th.join(timeout=2.0)
    state["stop"] = True
    try:
        c.shutdown(socket.SHUT_RDWR)
    except Exception:
        pass
    try:
        c.close()
    except Exception:
        pass
    srv.close()
    dur = 0
    print("MOCK summary:", {k: state[k] for k in ("v", "a", "ping", "k", "video_bytes", "keyframes", "max_gap")}, flush=True)


if __name__ == "__main__":
    main()
