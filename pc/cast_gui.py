#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Beamling 桌面投屏控制台 v0.9.1（Canvas 自绘深色界面）
- 设置页：探测/选择投影仪、手动 IP、4 格投屏码、三档画质、大按钮、错误横幅
- 投屏页：脉冲状态 + 大计时 + 2×2 实时指标（延迟/码率/帧率/分辨率）+ 链路健康 + 停止
- 与 cast.py 子进程通过 `__STAT__ {json}` 行通信，UI 线程只轮询队列（Tk 线程安全）
- 关闭窗口自动优雅停止（写 stop 文件，超时强杀），不残留 ffmpeg
- 本脚本需带 tkinter 的 Python（如 C:\\Python314\\python.exe）；cast.py 子进程自动找带
  soundcard 的 Python（BEAMLING_PY 可指定）。
"""
import ctypes
import glob
import json
import math
import os
import queue
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
import tkinter as tk
import tkinter.font as tkfont
from tkinter import messagebox

BASE = os.path.dirname(os.path.abspath(__file__))
CAST = os.path.join(BASE, "cast.py")
STOP_FILE = os.path.join(BASE, ".beamling.stop")
MODE_FILE = os.path.join(BASE, ".beamling.mode")
CFG = os.path.join(BASE, "beamling-gui.json")
DISCOVERY_PORT = 8766
CREATE_NO_WINDOW = 0x08000000 if os.name == "nt" else 0
GUI_VERSION = "0.11.5"

W, H = 470, 700
M = 20          # 左右边距
INNER = W - 2 * M

C_BG = "#070B13"
C_CARD = "#101725"
C_CARD_TOP = "#141D2E"
C_CARD2 = "#182235"
C_STROKE = "#243247"
C_SOFT = "#162034"
C_TEXT = "#F1F5FB"
C_SUB = "#94A3B8"
C_MUTED = "#64748B"
C_ACCENT = "#4C8DFF"
C_ACCENT_HI = "#6EA3FF"
C_ACCENT2 = "#7C5CFF"
C_TINT = "#152744"
C_OK = "#34D399"
C_WARN = "#FBBF24"
C_CYAN = "#22D3EE"
C_DANGER = "#F87171"
C_DEEP = "#E5484D"
C_DEEP_HI = "#F0656A"
C_DANGER_BG = "#2A131B"
C_DANGER_STROKE = "#5B2430"

MODES = [
    ("latency", "流畅", "720p · 4 Mbps", "最低延迟 · 最跟手"),
    ("hd", "标准", "1080p · 9 Mbps", "清晰均衡 · 推荐"),
    ("ultra", "超清", "1080p · 14 Mbps", "极致清晰 · 需好 WiFi"),
]


def read_manifest_version():
    try:
        p = os.path.normpath(os.path.join(BASE, "..", "android", "AndroidManifest.xml"))
        s = open(p, "r", encoding="utf-8").read()
        m = re.search(r'versionName="([^"]+)"', s)
        if m:
            return m.group(1)
    except Exception:
        pass
    return GUI_VERSION


APP_VERSION = read_manifest_version()


def load_cfg():
    try:
        with open(CFG, "r", encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {}


def save_cfg(cfg):
    try:
        with open(CFG, "w", encoding="utf-8") as f:
            json.dump(cfg, f, ensure_ascii=False, indent=2)
    except Exception:
        pass


def setup_dpi():
    if os.name != "nt":
        return
    try:
        ctypes.windll.shcore.SetProcessDpiAwareness(2)
        return
    except Exception:
        pass
    try:
        ctypes.windll.user32.SetProcessDPIAware()
    except Exception:
        pass


def get_scale():
    if os.name != "nt":
        return 1.0
    try:
        d = int(ctypes.windll.user32.GetDpiForSystem())
        if d > 0:
            return max(1.0, d / 96.0)
    except Exception:
        pass
    try:
        hdc = ctypes.windll.user32.GetDC(0)
        dpi = int(ctypes.windll.gdi32.GetDeviceCaps(hdc, 88))
        ctypes.windll.user32.ReleaseDC(0, hdc)
        if dpi > 0:
            return max(1.0, dpi / 96.0)
    except Exception:
        pass
    return 1.0


def enable_dark_titlebar(root):
    if os.name != "nt":
        return
    try:
        root.update_idletasks()
        hwnd = ctypes.windll.user32.GetParent(root.winfo_id())
        for attr in (20, 19):
            try:
                v = ctypes.c_int(1)
                ctypes.windll.dwmapi.DwmSetWindowAttribute(hwnd, attr, ctypes.byref(v), 4)
            except Exception:
                pass
        try:
            # Win11 标题栏颜色 == 背景色（COLORREF 为 0x00BBGGRR）
            v = ctypes.c_int(0x00130B07)
            ctypes.windll.dwmapi.DwmSetWindowAttribute(hwnd, 35, ctypes.byref(v), 4)
        except Exception:
            pass
    except Exception:
        pass


def find_cast_python():
    """Find a Python interpreter that has `soundcard` + `numpy` (needed by cast.py)."""
    cands = []
    envp = os.environ.get("BEAMLING_PY")
    if envp:
        cands.append(envp)
    cands.append(sys.executable)
    local = os.environ.get("LOCALAPPDATA")
    if local:
        cands += sorted(glob.glob(os.path.join(local, "Programs", "Python", "Python3*", "python.exe")),
                        reverse=True)
    for root in (r"C:\Python314", r"C:\Python313", r"C:\Python312", r"C:\Python311", r"C:\Python310"):
        cands.append(os.path.join(root, "python.exe"))
    if os.name == "nt":
        for name in ("python", "python3", "py"):
            w = shutil.which(name)
            if w:
                cands.append(w)
    else:
        for name in ("python3", "python"):
            w = shutil.which(name)
            if w:
                cands.append(w)
    seen = set()
    for c in cands:
        if not c or c in seen:
            continue
        seen.add(c)
        if c != "python" and not os.path.exists(c):
            continue
        try:
            r = subprocess.run([c, "-c", "import soundcard, numpy"],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                               creationflags=CREATE_NO_WINDOW, timeout=15)
            if r.returncode == 0:
                return c
        except Exception:
            continue
    return "python"


class App:
    def __init__(self, root):
        self.root = root
        self.sc = get_scale()
        self.cfg = load_cfg()
        self.mode = self.cfg.get("mode", "hd")
        if self.mode not in ("latency", "hd", "ultra"):
            self.mode = "hd"
        self.pin = str(self.cfg.get("pin", ""))[:4]
        self.pin = "".join(ch for ch in self.pin if ch.isdigit())
        self.ip = str(self.cfg.get("ip", ""))
        self.topmost = bool(self.cfg.get("topmost", False))

        self.phase = "setup"      # setup | run
        self.stat = {}
        self.devices = []         # [(ip, name)]
        self.device_names = {}
        self.device_ports = {}
        self.error = ""
        self.notice = ""
        self.focus = None         # "pin" | "ip" | None
        self.cursor_on = True
        self.hover = None
        self.pulse = True
        self.discovering = False
        self.proc = None
        self.user_stop = False
        self.stat_error = ""
        self.stopping = False
        self.logs = []
        self.logwin = None
        self.log_text = None
        self.regions = []
        self.started_at = 0.0
        self.prev_video = None
        self.prev_t = None
        self.fps = 0.0
        self.last_redraw = 0.0
        self.cast_python = None
        self.last_tick = 0.0
        self._font_cache = {}

        root.title(f"Beamling 投屏控制台 v{APP_VERSION}")
        root.configure(bg=C_BG)
        root.resizable(False, False)
        if self.topmost:
            root.attributes("-topmost", True)
        self.u = self.sc
        root.geometry(f"{int(W * self.sc)}x{int(H * self.sc)}")
        self.c = tk.Canvas(root, width=int(W * self.sc), height=int(H * self.sc),
                           bg=C_BG, highlightthickness=0, bd=0)
        self.c.pack(fill="both", expand=True)
        self.c.bind("<Button-1>", self.on_click)
        self.c.bind("<Motion>", self.on_motion)
        root.bind("<Key>", self.on_key)
        root.protocol("WM_DELETE_WINDOW", self.on_close)
        enable_dark_titlebar(root)

        self.uiq = queue.Queue()
        self.redraw()
        self.root.after(90, self.poll)
        self.root.after(300, self.start_discover)

    # ---------- 缩放/字体/绘制基础 ----------
    def s(self, v):
        return int(round(v * self.sc))

    def font(self, px, weight="normal", mono=False):
        key = (int(px), weight, mono)
        f = self._font_cache.get(key)
        if f is None:
            fam = "Consolas" if mono else "Microsoft YaHei UI"
            if not mono:
                try:
                    fams = tkfont.families()
                    if "Microsoft YaHei UI" not in fams and "Microsoft YaHei" in fams:
                        fam = "Microsoft YaHei"
                except Exception:
                    pass
            f = tkfont.Font(family=fam, size=-max(8, int(round(px * self.sc))), weight=weight)
            self._font_cache[key] = f
        return f

    def rr(self, x1, y1, x2, y2, r, fill=None, outline=None, width=1):
        sc = self.sc
        x1, y1, x2, y2, r = x1 * sc, y1 * sc, x2 * sc, y2 * sc, r * sc
        r = max(0, min(r, (x2 - x1) / 2.0, (y2 - y1) / 2.0))
        pts = []
        for cx, cy, a0 in ((x1 + r, y1 + r, 180), (x2 - r, y1 + r, 270),
                           (x2 - r, y2 - r, 0), (x1 + r, y2 - r, 90)):
            for k in range(7):
                a = math.radians(a0 + 90.0 * k / 6)
                pts.extend((cx + r * math.cos(a), cy + r * math.sin(a)))
        self.c.create_polygon(pts, fill=fill or "", outline=outline or "",
                              width=max(1, int(round(width * sc))))

    def txt(self, x, y, text, px, color, weight="normal", anchor="nw", mono=False, width=None):
        kw = dict(text=text, fill=color, font=self.font(px, weight, mono), anchor=anchor)
        if width is not None:
            kw["width"] = int(width * self.sc)
        self.c.create_text(int(x * self.sc), int(y * self.sc), **kw)

    def line(self, x1, y1, x2, y2, color):
        self.c.create_line(int(x1 * self.sc), int(y1 * self.sc), int(x2 * self.sc),
                           int(y2 * self.sc), fill=color)

    def region(self, x1, y1, x2, y2, rid, cb):
        sc = self.sc
        self.regions.append((x1 * sc, y1 * sc, x2 * sc, y2 * sc, rid, cb))

    def wrap_lines(self, text, px, maxw, weight="normal"):
        f = self.font(px, weight)
        out = []
        for para in text.split("\n"):
            if not para:
                out.append("")
                continue
            cur = ""
            for ch in para:
                if f.measure(cur + ch) <= maxw * self.sc:
                    cur += ch
                else:
                    out.append(cur)
                    cur = ch
            out.append(cur)
        return out

    def pill(self, x, y, text, px, fg, bg, padx=9, h=22, anchor="left"):
        f = self.font(px, "bold")
        w = f.measure(text) / self.sc + padx * 2
        if anchor == "right":
            x1, x2 = x - w, x
        else:
            x1, x2 = x, x + w
        self.rr(x1, y, x2, y + h, h / 2.0, fill=bg)
        self.txt((x1 + x2) / 2.0, y + h / 2.0, text, px, fg, "bold", anchor="center")
        return w

    # ---------- 重绘入口 ----------
    def redraw(self):
        self.last_redraw = time.time()
        self.c.delete("all")
        self.regions = []
        # 背景柔光（近似半径较大的圆角色块）
        self.rr(-120, -160, 300, 260, 220, fill="#0B182B")
        self.rr(300, H - 220, W + 140, H + 160, 200, fill="#0F1024")
        self.rr(-10, -10, W + 10, H + 10, 0, fill=None)
        self.draw_header()
        if self.phase == "run":
            self.draw_run()
        else:
            self.draw_setup()
        self.draw_footer()

    def draw_header(self):
        self.rr(M, 12, M + 24, 36, 7, fill=C_ACCENT)
        self.rr(M + 12, 12, M + 24, 36, 7, fill=C_ACCENT2)
        self.txt(M + 12, 24, "B", 13, "#FFFFFF", "bold", anchor="center")
        self.txt(M + 34, 24, "Beamling", 14, "#E5EDF9", "bold", anchor="w")
        self.txt(W - M, 24, f"v{APP_VERSION}", 10.5, C_MUTED, anchor="e")
        self.line(M, 44, W - M, 44, "#182335")

    def draw_footer(self):
        y = H - 28
        # 窗口置顶开关
        on = self.topmost
        hov = self.hover == "topmost"
        x = M
        self.rr(x, y - 1, x + 34, y + 15, 8, fill=C_ACCENT if on else C_CARD2,
                outline=None if on else C_STROKE)
        knob_x = x + 26 if on else x + 8
        self.rr(knob_x - 6, y + 1, knob_x + 6, y + 13, 6, fill="#FFFFFF")
        self.txt(x + 42, y + 7, "窗口置顶", 11, C_TEXT if hov else C_SUB, anchor="w")
        self.region(x - 4, y - 6, x + 96, y + 22, "topmost", self.toggle_topmost)
        # 详情日志
        lx2 = W - M
        lx1 = lx2 - 64
        self.txt(lx2, y + 7, "详情日志", 11, C_ACCENT_HI if self.hover == "log" else C_SUB,
                 "bold" if self.hover == "log" else "normal", anchor="e")
        self.region(lx1 - 8, y - 6, lx2 + 4, y + 22, "log", self.open_log)

    # ---------- 设置页 ----------
    def draw_setup(self):
        y = 58
        self.txt(M, y, "投屏到投影仪", 23, C_TEXT, "bold")
        y += 32
        self.txt(M, y, "Windows 桌面 → 投影仪 · 无线直连 · 无时长限制", 11.5, C_SUB)
        y += 22

        msg = self.error or self.notice
        is_err = bool(self.error)
        if msg:
            lines = self.wrap_lines(msg, 11.5, INNER - 24)
            bh = 14 + len(lines) * 17
            self.rr(M, y, W - M, y + bh, 11, fill=C_DANGER_BG if is_err else "#111C2E",
                    outline=C_DANGER_STROKE if is_err else C_STROKE)
            self.txt(M + 12, y + 8, "\n".join(lines), 11.5, "#FCA5A5" if is_err else "#B7C4D8")
            y += bh + 10

        # ===== 投影仪 =====
        self.txt(M, y, "投 影 仪", 10.5, C_SUB, "bold")
        # 搜索按钮
        sb = "搜索中…" if self.discovering else ("重新搜索" if self.devices else "搜索")
        sf = self.font(11, "bold")
        sw = sf.measure(sb) / self.sc + 20
        sx2 = W - M
        sx1 = sx2 - sw
        self.rr(sx1, y - 7, sx2, y + 17, 12, fill=C_TINT if self.hover != "search" else "#1D355F")
        self.txt((sx1 + sx2) / 2.0, y + 5, sb, 11, "#9DBBFF", "bold", anchor="center")
        if not self.discovering and self.phase == "setup":
            self.region(sx1, y - 7, sx2, y + 17, "search", self.start_discover)
        # 投影仪控制（HTTP 8767 / LAN 8768；接收端待机关联设备管理，启动/切回需 v0.11.3+ 辅助）
        has_ip = bool(self.ip.strip())
        pw_gap = 5
        xr = sx1 - 8
        ctl_btns = (
            ("psleep", "待机", 34, lambda: self.projector_ctl("sleep")),
            ("pwake", "唤醒", 34, lambda: self.projector_ctl("wake")),
            ("pfocus", "对焦", 34, lambda: self.projector_ctl("focus")),
            ("pshow", "投屏界面", 58, lambda: self.projector_ctl("show")),
        )
        for rid, label, bw, cb in reversed(ctl_btns):
            bx1, bx2 = xr - bw, xr
            hov = self.hover == rid and has_ip
            self.rr(bx1, y - 7, bx2, y + 17, 12, fill="#1D355F" if hov else "#111A28",
                    outline=C_ACCENT if hov else C_STROKE)
            self.txt((bx1 + bx2) / 2.0, y + 5, label, 10.5,
                     "#CFE0FF" if has_ip else "#3E4C63", "bold", anchor="center")
            if has_ip:
                self.region(bx1, y - 7, bx2, y + 17, rid, cb)
            xr = bx1 - pw_gap
        y += 24

        # 设备卡片高度预估
        devs = self.devices
        row_h = 40
        gap = 6
        card_pad = 11
        status_h = 22
        manual_h = 32
        card_h = card_pad * 2 + status_h + (gap + len(devs) * (row_h + gap)) if devs else card_pad * 2 + status_h
        card_h += gap + manual_h
        card_top = y
        self.rr(M, y, W - M, y + card_h, 18, fill=C_CARD_TOP, outline=C_SOFT)
        cy = y + card_pad
        # 状态行
        st_txt = ("正在同一 WiFi 下搜索投影仪…" if self.discovering else
                  (f"已发现 {len(devs)} 台 · 点选可切换" if devs else
                   "未发现投影仪 · 可手动输入 IP 或点右上角重试"))
        dot_c = C_ACCENT if self.discovering else (C_OK if devs else C_WARN)
        self.rr(M + 13, cy + 6, M + 19, cy + 12, 3, fill=dot_c)
        self.txt(M + 27, cy + 9, st_txt, 11.5, C_SUB, anchor="w")
        cy += status_h

        cur_ip = self.ip.strip()
        for i, (dip, dname, dport) in enumerate(devs):
            cy += gap
            sel = (dip == cur_ip)
            rid = f"dev:{dip}"
            hov = self.hover == rid
            self.rr(M + 9, cy, W - M - 9, cy + row_h, 12,
                    fill="#172947" if sel else (C_CARD2 if hov else "#131D2E"),
                    outline=C_ACCENT if sel else C_STROKE, width=1.4 if sel else 1)
            self.rr(M + 21, cy + 14, M + 33, cy + 26, 6,
                    fill=C_ACCENT if sel else None, outline=C_ACCENT if sel else C_MUTED)
            if sel:
                self.rr(M + 24.5, cy + 17.5, M + 29.5, cy + 22.5, 2.5, fill="#FFFFFF")
            self.txt(M + 43, cy + 12, dname, 13, C_TEXT, "bold", anchor="w")
            self.txt(M + 43, cy + 28, f"{dip} · 端口 {dport}", 10, C_SUB, anchor="w")
            self.pill(W - M - 20, cy + 9, "已选择" if sel else "选择", 10,
                      "#9DBBFF" if sel else C_MUTED, C_TINT if sel else "#141A26",
                      padx=8, h=21, anchor="right")
            self.region(M + 9, cy, W - M - 9, cy + row_h, rid,
                        lambda ip_=dip: self.choose_device(ip_))
            cy += row_h

        cy += gap
        # 手动 IP 输入框
        focus_ip = (self.focus == "ip")
        self.rr(M + 12, cy, W - M - 12, cy + manual_h, 10, fill="#0B1322",
                outline=C_ACCENT if focus_ip else C_STROKE, width=1.3 if focus_ip else 1)
        self.txt(M + 22, cy + manual_h / 2.0, "IP", 10.5, C_SUB, "bold", anchor="w")
        shown = self.ip
        if not shown and not focus_ip:
            self.txt(M + 44, cy + manual_h / 2.0, "手动输入投影仪 IP，例如 192.168.1.50",
                     11.5, C_MUTED, anchor="w")
        else:
            caret = "|" if (focus_ip and self.cursor_on) else ""
            self.txt(M + 44, cy + manual_h / 2.0, shown + caret, 13, C_TEXT, "normal",
                     anchor="w", mono=True)
        self.region(M + 12, cy, W - M - 12, cy + manual_h, "ipbox", self.focus_ip)
        y = card_top + card_h + 12

        # ===== 画质 =====
        self.txt(M, y, "画 质", 10.5, C_SUB, "bold")
        y += 22
        gap_q = 8
        tw = (INNER - 2 * gap_q) / 3.0
        th = 72
        for i, (key, name, l1, l2) in enumerate(MODES):
            tx = M + i * (tw + gap_q)
            sel = self.mode == key
            rid = f"mode:{key}"
            hov = self.hover == rid
            self.rr(tx, y, tx + tw, y + th, 14,
                    fill="#172947" if sel else (C_CARD2 if hov else "#111A28"),
                    outline=C_ACCENT if sel else C_SOFT, width=1.6 if sel else 1)
            self.txt(tx + 11, y + 9, name, 14, C_TEXT if sel else "#C7D2E3", "bold")
            self.txt(tx + 11, y + 31, l1, 10.5, "#BBD3FF" if sel else C_SUB)
            self.txt(tx + 11, y + 48, l2, 9.2, "#8FB0E8" if sel else C_MUTED)
            self.region(tx, y, tx + tw, y + th, rid, lambda k=key: self.set_mode(k))
        y += th + 14

        # ===== 投屏码 =====
        self.txt(M, y, "投 屏 码", 10.5, C_SUB, "bold")
        y += 22
        pin_h = 96
        self.rr(M, y, W - M, y + pin_h, 18, fill=C_CARD_TOP, outline=C_SOFT)
        n = 4
        bw, bgap = 54, 10
        total = n * bw + (n - 1) * bgap
        bx = (W - total) / 2.0
        by = y + 11
        focus_pin = (self.focus == "pin")
        for i in range(n):
            x0 = bx + i * (bw + bgap)
            filled = i < len(self.pin)
            active = focus_pin and i == len(self.pin)
            if self.error and ("投屏码" in self.error or "pin" in self.error.lower()):
                fill, outline, ow = C_DANGER_BG, C_DANGER, 1.5
            elif filled:
                fill, outline, ow = C_TINT, C_ACCENT, 1.5
            elif active:
                fill, outline, ow = C_CARD2, C_ACCENT, 1.8
            else:
                fill, outline, ow = C_CARD2, C_STROKE, 1.0
            self.rr(x0, by, x0 + bw, by + 52, 12, fill=fill, outline=outline, width=ow)
            if filled:
                self.txt(x0 + bw / 2.0, by + 26, self.pin[i], 26,
                         C_DANGER if (self.error and "投屏码" in self.error) else C_TEXT,
                         "bold", anchor="center", mono=True)
            elif active and self.cursor_on:
                self.txt(x0 + bw / 2.0, by + 26, "|", 24, C_ACCENT, "bold",
                         anchor="center", mono=True)
        self.txt(W / 2.0, by + 52 + 10, "投影仪等待界面上显示的 4 位数字", 10, C_MUTED,
                 anchor="center")
        self.region(M, y, W - M, y + pin_h, "pinbox", self.focus_pin)
        y += pin_h + 14

        # ===== 主按钮 =====
        target_empty = not self.ip.strip()
        active_btn = not self.discovering or True
        hov_start = self.hover == "start"
        base = C_ACCENT_HI if hov_start else C_ACCENT
        self.rr(M, y, W - M, y + 48, 15, fill=base)
        self.rr(M + 1, y + 1, W - M - 1, y + 23, 14, fill=C_ACCENT_HI if not hov_start else "#7FB0FF")
        self.rr(M + 1, y + 26, W - M - 1, y + 47, 14, fill="#3F7FF0" if not hov_start else base)
        self.rr(M + 4, y + 4, W - M - 4, y + 44, 12, fill=None)
        self.txt(W / 2.0, y + 24, "开始投屏", 16, "#FFFFFF", "bold", anchor="center")
        self.region(M, y, W - M, y + 48, "start", self.start_cast)
        y += 48 + 10
        self.txt(W / 2.0, y, "只在你家局域网直连 · 不经过任何服务器 · 数据不离开 WiFi",
                 9.8, C_MUTED, anchor="center")

    # ---------- 投屏页 ----------
    def draw_run(self):
        st = self.stat or {}
        state = st.get("state", "connecting")
        casting = state == "casting"
        y = 56
        # 标题 + 状态点 + 模式胶囊
        pulse_c = (C_OK if self.pulse else "#1F8F6A") if casting else (C_ACCENT if self.pulse else "#2D4C80")
        self.rr(M, y + 6, M + 12, y + 18, 6, fill=pulse_c)
        self.txt(M + 20, y + 12, "投屏中" if casting else ("正在停止…" if self.stopping else "正在连接投影仪…"),
                 21, C_TEXT, "bold", anchor="w")
        mode_label = st.get("modeLabel") or self.mode_name()
        self.pill(W - M, y + 1, mode_label, 11, "#9DBBFF", C_TINT, padx=10, h=23, anchor="right")
        y += 36
        dev = self.device_names.get(self.ip, "")
        target = (dev + " · " if dev else "") + self.ip + ":" + str(self.device_ports.get(self.ip, 8765))
        self.txt(M, y, target, 11.5, C_SUB)
        y += 26

        # Hero 卡：计时 + 编码器 + 链路健康
        hero_h = 128
        self.rr(M, y, W - M, y + hero_h, 20, fill=C_CARD_TOP, outline=C_SOFT)
        elapsed = int(st.get("elapsed", 0)) if casting else 0
        timer = f"{elapsed // 60:02d}:{elapsed % 60:02d}"
        self.txt(M + 18, y + 14, "已持续", 10.5, C_MUTED, "bold")
        self.txt(M + 16, y + 30, timer, 46, C_TEXT if casting else "#8FA3BF", "normal", mono=False)
        enc = st.get("encoder", "")
        enc_txt = "H.264 · " + enc if enc else "H.264"
        self.txt(W - M - 18, y + 22, enc_txt, 11, C_SUB, anchor="e")
        self.txt(W - M - 18, y + 42,
                 f"输出 {st.get('width', 0)}×{st.get('height', 0)} · {st.get('fps', 0)} fps 采集",
                 10.5, C_MUTED, anchor="e")

        # 链路行
        lat = st.get("latency", -1)
        fb = bool(st.get("feedback", False))
        rtt = st.get("rtt", -1)
        qd = st.get("qdepth", 0)
        if not casting:
            lc, ltxt = C_ACCENT, ("正在等待投影仪响应…" if not self.stopping else "正在结束投屏…")
        elif not fb:
            lc, ltxt = C_WARN, "接收端为旧版本 · 无实时反馈"
        elif lat is not None and lat >= 0 and (lat > 350 or qd > 5):
            lc, ltxt = C_WARN, f"网络偏慢 · 延迟 {lat} ms · 接收队列 {qd}"
        elif lat is not None and lat >= 0:
            lc = C_OK if lat < 130 else C_CYAN
            ltxt = f"连接{'优秀' if lat < 130 else '良好'} · 延迟 {lat} ms · RTT {rtt if rtt >= 0 else '—'} ms · 队列 {qd}"
        else:
            lc, ltxt = C_OK, f"连接稳定 · RTT {rtt if rtt >= 0 else '—'} ms · 队列 {qd}"
        self.rr(M + 20, y + hero_h - 34, M + 28, y + hero_h - 26, 4, fill=lc)
        self.txt(M + 36, y + hero_h - 30, ltxt, 11, C_SUB, anchor="w")
        y += hero_h + 12

        # 2×2 指标
        gap = 10
        cw = (INNER - gap) / 2.0
        ch = 74
        mbps = st.get("mbps", 0)
        dropped = st.get("dropped", 0)
        fps = self.fps if casting else 0.0
        if casting and lat is not None and lat >= 0:
            lat_v = f"{lat} ms"
            lat_c = C_WARN if lat > 350 else (C_OK if lat < 130 else C_TEXT)
        elif casting:
            lat_v, lat_c = ("静止" if fb else "—"), C_SUB
        else:
            lat_v, lat_c = "—", C_SUB
        tiles = [
            ("端到端延迟", lat_v, lat_c),
            ("实时码率", (f"{mbps:.1f} Mbps" if casting else "—"), C_TEXT),
            (f"采集帧率 · 丢帧 {dropped}", (f"{fps:.1f} fps" if casting and fps > 0 else "—"), C_TEXT),
            ("输出分辨率", (f"{st.get('width', 0)}×{st.get('height', 0)}" if casting else "—"), C_TEXT),
        ]
        for idx, (label, val, col) in enumerate(tiles):
            cx = M + (idx % 2) * (cw + gap)
            cy = y + (idx // 2) * (ch + gap)
            self.rr(cx, cy, cx + cw, cy + ch, 16, fill=C_CARD, outline=C_SOFT)
            self.txt(cx + 14, cy + 12, label, 10.2, C_MUTED, "bold")
            self.txt(cx + 14, cy + 32, val, 20 if len(val) <= 10 else 17, col, "bold")
        y += 2 * ch + gap + 12

        # 投屏中画质热切换（GUI 写控制文件，cast.py 重建编码器并下发 type5 重配置）
        self.txt(M, y, "画 质 · 投屏中可切换", 10.5, C_SUB, "bold")
        y += 20
        qgap = 8
        qtw = (INNER - 2 * qgap) / 3.0
        qth = 40
        active_mode = st.get("mode") or self.mode
        for i, (key, name, _, _) in enumerate(MODES):
            qx = M + i * (qtw + qgap)
            sel = key == active_mode
            rid = "castmode:" + key
            hov = self.hover == rid
            self.rr(qx, y, qx + qtw, y + qth, 12,
                    fill="#172947" if sel else (C_CARD2 if hov else "#111A28"),
                    outline=C_ACCENT if sel else C_SOFT, width=1.6 if sel else 1)
            self.txt(qx + qtw / 2.0, y + qth / 2.0, name, 12.5,
                     C_TEXT if sel else C_SUB, "bold", anchor="center")
            self.region(qx, y, qx + qtw, y + qth, rid, lambda k=key: self.set_mode(k))
        y += qth + 12

        # 停止按钮
        hov = self.hover == "stop"
        dis = self.stopping
        self.rr(M, y, W - M, y + 46, 15, fill="#3A2A2E" if dis else (C_DEEP_HI if hov else C_DEEP))
        self.txt(W / 2.0, y + 23, "正在停止…" if dis else "停止投屏", 15.5, "#FFFFFF", "bold", anchor="center")
        if not dis:
            self.region(M, y, W - M, y + 46, "stop", self.stop_cast)
        y += 46 + 9
        self.txt(W / 2.0, y, "可最小化本窗口，投屏继续运行 · 关闭窗口自动停止", 9.8, C_MUTED, anchor="center")

    # ---------- 状态/动作 ----------
    def mode_name(self):
        for k, name, _, _ in MODES:
            if k == self.mode:
                return name
        return "标准"

    def save(self):
        save_cfg({"mode": self.mode, "pin": self.pin, "ip": self.ip, "topmost": self.topmost})

    def set_mode(self, k):
        self.mode = k
        self.save()
        if self.phase == "run":
            # 投屏中直接改控制文件，cast.py 主循环热切换（不结束会话）
            try:
                with open(MODE_FILE, "w", encoding="utf-8") as f:
                    f.write(k)
                self.notice = "正在切换为「" + self.mode_name() + "」…"
            except Exception as e:
                self.error = "画质切换失败：" + str(e)
        self.redraw()

    def choose_device(self, ip):
        self.ip = ip
        self.error = ""
        self.notice = ""
        self.save()
        self.redraw()

    def focus_pin(self):
        self.focus = "pin"
        self.cursor_on = True
        self.redraw()

    def focus_ip(self):
        self.focus = "ip"
        self.cursor_on = True
        self.redraw()

    def toggle_topmost(self):
        self.topmost = not self.topmost
        try:
            self.root.attributes("-topmost", self.topmost)
        except Exception:
            pass
        self.save()
        self.redraw()

    def open_log(self):
        if self.logwin is not None:
            try:
                self.logwin.lift()
                return
            except Exception:
                self.logwin = None
        w = tk.Toplevel(self.root)
        w.title("Beamling 运行日志")
        w.configure(bg=C_BG)
        w.geometry(f"{int(560 * self.sc)}x{int(360 * self.sc)}")
        try:
            w.attributes("-topmost", self.topmost)
        except Exception:
            pass
        t = tk.Text(w, bg="#0B1220", fg="#C9D6EA", insertbackground=C_ACCENT,
                    relief="flat", bd=0, wrap="word", font=("Consolas", 9),
                    padx=10, pady=8)
        t.pack(fill="both", expand=True, padx=10, pady=10)
        t.configure(state="normal")
        t.insert("end", "\n".join(self.logs[-400:]) + ("\n" if self.logs else ""))
        t.see("end")
        t.configure(state="disabled")
        self.logwin = w
        self.log_text = t

        def on_destroy():
            self.logwin = None
            self.log_text = None
        w.protocol("WM_DELETE_WINDOW", lambda: (w.destroy(), on_destroy()))

    def append_log(self, line):
        if self.log_text is not None:
            try:
                self.log_text.configure(state="normal")
                self.log_text.insert("end", line + "\n")
                self.log_text.see("end")
                self.log_text.configure(state="disabled")
            except Exception:
                pass

    # ---------- 发现 ----------
    def projector_ctl(self, action):
        """投影仪控制（HTTP 8767）：待机 / 唤醒 / 自动对焦 / 打开投屏界面。
        打开投屏界面先 GET /show?pin=，连不上（Beamling 没运行）再走投影仪 LAN 8768 的 LAUNCH pin=（v0.11.3+）。"""
        ip = self.ip.strip()
        if not ip:
            self.error = "先选择投影仪或输入 IP"
            self.redraw()
            return
        pin = (self.pin or "").strip()
        self.error = ""
        self.notice = {
            "sleep": "正在让投影仪进入待机…",
            "wake": "正在唤醒投影仪…",
            "focus": "正在通知投影仪自动对焦…",
            "show": "正在打开投影仪 Beamling 画面…",
        }.get(action, "正在发送指令…")
        self.redraw()

        def lan_launch(pin4):
            sk = socket.socket()
            try:
                sk.settimeout(1.2)
                sk.connect((ip, 8768))
                sk.settimeout(6.0)
                sk.sendall(("LAUNCH pin=%s\n" % pin4).encode("utf-8"))
                return sk.recv(32).decode("utf-8", "replace").strip()
            finally:
                try:
                    sk.close()
                except Exception:
                    pass

        def work():
            import urllib.request
            if action == "show":
                if len(pin) != 4:
                    self.uiq.put(("error", "先填写 4 位投屏码，再打开投影仪投屏界面"))
                    return
                try:
                    with urllib.request.urlopen(
                            "http://%s:8767/show?pin=%s" % (ip, pin), timeout=2.4) as r:
                        body = r.read().decode("utf-8", "replace")
                    js = json.loads(body) if body.strip().startswith("{") else {}
                    if js.get("ok"):
                        self.uiq.put(("notice", "已切回投影仪 Beamling 画面"))
                        return
                    if js.get("error") == "bad_pin":
                        self.uiq.put(("error", "投屏码不匹配，请核对投影仪屏幕上的 4 位数字"))
                        return
                except Exception:
                    pass
                try:
                    rep = lan_launch(pin)
                except Exception:
                    rep = "no_helper"
                if rep == "ok":
                    self.uiq.put(("notice", "已启动投影仪 Beamling（投屏接收界面已打开）"))
                elif rep == "bad_pin":
                    self.uiq.put(("error", "投屏码不匹配，请核对投影仪屏幕上的 4 位数字"))
                elif rep == "locked":
                    self.uiq.put(("error", "投屏码错误次数过多，投影仪已暂时锁定，请约 30 秒后再试"))
                elif rep == "no_helper":
                    self.uiq.put(("error", "投影仪未运行 Beamling，且未安装启动辅助（需投影仪端 v0.11.3+）"))
                else:
                    self.uiq.put(("error", "无法连接投影仪（可能已关机或不在同一 WiFi）"))
                return
            url = "http://%s:8767/%s" % (ip, action)
            try:
                with urllib.request.urlopen(url, timeout=4.5) as r:
                    body = r.read().decode("utf-8", "replace")
                js = json.loads(body) if body.strip().startswith("{") else {}
                if js.get("ok"):
                    if action == "sleep":
                        msg = "投影仪已进入轻休眠待机（Wi‑Fi 保持，投屏会自动唤醒）"
                    elif action == "wake":
                        msg = "投影仪已唤醒"
                    else:
                        msg = "已发送自动对焦指令（约 10–20 秒完成）"
                    self.uiq.put(("notice", msg))
                else:
                    err = js.get("error", "unknown")
                    if err == "no_permission":
                        tip = "接收端未授权待机控制：需在投影仪上激活 Beamling 设备管理（或系统启用轻休眠）"
                    elif err == "busy_casting":
                        tip = "投影仪正在投屏，无法自动对焦（请先停止投屏）"
                    elif err == "no_focus_app":
                        tip = "这台投影仪不支持软件自动对焦（未找到厂商对焦组件）"
                    else:
                        tip = "投影仪返回错误：" + err
                    self.uiq.put(("error", tip))
            except Exception as e:
                self.uiq.put(("error", "无法连接投影仪控制接口（8767）：" + str(e)))

        threading.Thread(target=work, daemon=True).start()

    def start_discover(self):
        if self.discovering or self.phase != "setup":
            return
        self.discovering = True
        self.devices = []
        self.redraw()

        def work():
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            try:
                s.bind(("", DISCOVERY_PORT))
            except Exception:
                try:
                    s.close()
                except Exception:
                    pass
                s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            s.settimeout(0.16)
            probe = b"BEAMLING_DISCOVER|win-gui"
            targets = ["255.255.255.255"]
            try:
                tmp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                tmp.connect(("8.8.8.8", 80))
                ip = tmp.getsockname()[0]
                tmp.close()
                parts = ip.split(".")
                if len(parts) == 4:
                    b = ".".join(parts[:3] + ["255"])
                    if b not in targets:
                        targets.insert(0, b)  # 定向广播：多网卡 Windows 上比 255.255.255.255 可靠
            except Exception:
                pass
            found = {}
            end = time.time() + 2.2
            nextp = 0.0
            found_at = None
            try:
                while time.time() < end:
                    now = time.time()
                    if now >= nextp:
                        for tgt in targets:
                            try:
                                s.sendto(probe, (tgt, DISCOVERY_PORT))
                            except Exception:
                                pass
                        nextp = now + 0.5
                    if found_at and now - found_at > 0.7:
                        break
                    try:
                        data, addr = s.recvfrom(512)
                    except socket.timeout:
                        continue
                    except Exception:
                        break
                    txt = data.decode("utf-8", "replace")
                    if not txt.startswith("BEAMLING|"):
                        continue
                    parts = txt.split("|")
                    name = parts[2].strip() if len(parts) > 2 and parts[2].strip() else "投影仪"
                    try:
                        port = int(parts[1].strip())
                    except Exception:
                        port = 8765
                    if addr[0] not in found:
                        found[addr[0]] = (name, port)
                        found_at = time.time()
            finally:
                try:
                    s.close()
                except Exception:
                    pass
            devs = [(ip, info[0], info[1]) for ip, info in sorted(found.items(), key=lambda kv: kv[0])]
            self.uiq.put(("devices", devs))

        threading.Thread(target=work, daemon=True).start()

    def on_devices(self, devs):
        self.discovering = False
        self.devices = devs
        for ip, name, port in devs:
            self.device_names[ip] = name
            self.device_ports[ip] = port
        if devs and not self.ip:
            self.ip = devs[0][0]
            self.save()
        if not devs and not self.ip:
            self.notice = "未发现投影仪：确认投影仪已打开 Beamling 接收端；也可直接在上方输入投影仪 IP"
        else:
            self.notice = ""
        self.redraw()

    # ---------- 投屏进程 ----------
    def start_cast(self):
        if self.phase == "run":
            return
        ip = self.ip.strip()
        if not ip:
            self.error = "请先选择投影仪，或在上方 IP 输入框填写投影仪 IP"
            self.notice = ""
            self.focus = "ip"
            self.redraw()
            return
        if not (self.pin.isdigit() and len(self.pin) == 4):
            self.error = "请输入投影仪屏幕上显示的 4 位投屏码"
            self.notice = ""
            self.focus = "pin"
            self.redraw()
            return
        self.error = ""
        self.notice = ""
        self.save()
        try:
            os.remove(STOP_FILE)
        except Exception:
            pass
        if self.cast_python is None:
            self.cast_python = find_cast_python()
        env = dict(os.environ)
        env["PYTHONIOENCODING"] = "utf-8"
        env["PYTHONUTF8"] = "1"
        port = self.device_ports.get(ip, 8765)
        args = [self.cast_python, "-u", CAST, "--mode", self.mode, "--pin", self.pin,
                "--ip", ip, "--port", str(port), "--screen", "auto", "--stats-json",
                "--stop-file", STOP_FILE, "--control-file", MODE_FILE]
        try:
            proc = subprocess.Popen(args, cwd=BASE, stdin=subprocess.DEVNULL,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                    text=True, encoding="utf-8", errors="replace",
                                    env=env, creationflags=CREATE_NO_WINDOW)
        except Exception as e:
            self.error = "启动失败：" + str(e)
            self.redraw()
            return
        self.proc = proc
        self.user_stop = False
        self.stat_error = ""
        self.stat = {"state": "connecting"}
        self.phase = "run"
        self.stopping = False
        self.focus = None
        self.started_at = time.time()
        self.prev_video = None
        self.prev_t = None
        self.fps = 0.0
        self.redraw()

        def reader():
            try:
                for line in proc.stdout:
                    line = line.rstrip("\r\n")
                    if not line:
                        continue
                    if line.startswith("__STAT__ "):
                        try:
                            self.uiq.put(("stat", json.loads(line[len("__STAT__ "):])))
                            continue
                        except Exception:
                            pass
                    self.uiq.put(("log", line))
            except Exception:
                pass
            self.uiq.put(("exit", proc))

        threading.Thread(target=reader, daemon=True).start()

    def stop_cast(self):
        p = self.proc
        if not p or p.poll() is not None:
            return
        self.stopping = True
        self.user_stop = True
        try:
            with open(STOP_FILE, "w", encoding="utf-8") as f:
                f.write("stop")
        except Exception:
            pass
        self.redraw()

        def wait_kill():
            try:
                p.wait(timeout=5)
            except Exception:
                try:
                    p.kill()
                except Exception:
                    pass
            try:
                os.remove(STOP_FILE)
            except Exception:
                pass
        threading.Thread(target=wait_kill, daemon=True).start()

    def on_exit(self):
        self.proc = None
        self.stopping = False
        self.phase = "setup"
        self.stat = {}
        self.fps = 0.0
        try:
            os.remove(STOP_FILE)
        except Exception:
            pass
        if self.stat_error:
            self.error = self.stat_error
            if "投屏码" in self.error:
                self.focus = "pin"
            self.notice = ""
            self.stat_error = ""
        elif self.user_stop:
            self.error = ""
            self.notice = "已停止投屏"
        else:
            self.error = "投屏已结束（连接中断）"
        self.user_stop = False
        self.redraw()

    # ---------- 事件循环 ----------
    def poll(self):
        dirty = False
        try:
            while True:
                kind, payload = self.uiq.get_nowait()
                if kind == "log":
                    self.logs.append(payload)
                    self.logs = self.logs[-500:]
                    self.append_log(payload)
                elif kind == "stat":
                    self.stat = payload
                    if payload.get("state") == "error" and payload.get("error"):
                        self.stat_error = payload["error"]
                    now = time.time()
                    if payload.get("state") == "casting":
                        v = payload.get("video", 0)
                        if self.prev_video is not None and v >= self.prev_video:
                            dt = now - self.prev_t
                            if dt > 0.05:
                                self.fps = (v - self.prev_video) / dt
                        self.prev_video = v
                        self.prev_t = now
                    dirty = True
                elif kind == "exit":
                    if payload is self.proc:
                        self.on_exit()
                        dirty = False
                elif kind == "devices":
                    self.on_devices(payload)
                elif kind == "notice":
                    self.error = ""
                    self.notice = payload
                    dirty = True
                elif kind == "error":
                    self.notice = ""
                    self.error = payload
                    dirty = True
        except queue.Empty:
            pass

        # 计时：光标闪烁 / 脉冲 / 连接计时
        now = time.time()
        if now - self.last_tick >= 0.42:
            self.last_tick = now
            self.pulse = not self.pulse
            if self.focus is not None:
                self.cursor_on = not self.cursor_on
            if self.phase == "run":
                dirty = True
            elif self.focus is not None:
                dirty = True
            elif self.hover in (None,):
                pass
        if dirty and now - self.last_redraw >= 0.10:
            self.redraw()
        try:
            self.root.after(90, self.poll)
        except Exception:
            pass

    def on_click(self, e):
        for x1, y1, x2, y2, rid, cb in reversed(self.regions):
            if x1 <= e.x <= x2 and y1 <= e.y <= y2:
                cb()
                return
        if self.focus is not None:
            self.focus = None
            self.redraw()

    def on_motion(self, e):
        h = None
        for x1, y1, x2, y2, rid, cb in reversed(self.regions):
            if x1 <= e.x <= x2 and y1 <= e.y <= y2:
                h = rid
                break
        if h != self.hover:
            self.hover = h
            try:
                self.c.config(cursor="hand2" if h else "")
            except Exception:
                pass
            self.redraw()

    def on_key(self, e):
        if self.phase != "setup":
            if e.keysym == "Escape" and not self.stopping:
                self.stop_cast()
            return
        ks = e.keysym
        if ks == "Escape":
            self.focus = None
            self.redraw()
            return
        if ks in ("Return", "KP_Enter"):
            self.start_cast()
            return
        if ks == "Tab":
            self.focus = "ip" if self.focus == "pin" else "pin"
            self.cursor_on = True
            self.redraw()
            return
        ctrl = bool(e.state & 0x4)
        if ctrl and ks.lower() == "v":
            try:
                clip = self.root.clipboard_get()
            except Exception:
                clip = ""
            if self.focus == "pin":
                for ch in clip:
                    if ch.isdigit() and len(self.pin) < 4:
                        self.pin += ch
                self.save()
                self.redraw()
            elif self.focus == "ip":
                clean = "".join(ch for ch in clip.strip() if ch.isalnum() or ch in ".-:")
                self.ip = clean[:40]
                self.save()
                self.redraw()
            return
        if self.focus == "pin":
            if ks == "BackSpace":
                self.pin = self.pin[:-1]
            elif len(ks) == 1 and ks.isdigit() and len(self.pin) < 4:
                self.pin += ks
            elif ks.startswith("KP_") and ks[3:].isdigit() and len(self.pin) < 4:
                self.pin += ks[3:]
            else:
                return
            self.error = "" if "投屏码" in self.error else self.error
            self.save()
            self.redraw()
        elif self.focus == "ip":
            if ks == "BackSpace":
                self.ip = self.ip[:-1]
            elif len(ks) == 1 and (ks.isalnum() or ks in ".-:"):
                if len(self.ip) < 64:
                    self.ip += ks
            else:
                return
            self.save()
            self.redraw()

    def on_close(self):
        p = self.proc
        if p and p.poll() is None:
            try:
                with open(STOP_FILE, "w", encoding="utf-8") as f:
                    f.write("stop")
            except Exception:
                pass
            try:
                p.wait(timeout=2.5)
            except Exception:
                try:
                    p.kill()
                except Exception:
                    pass
        for fn in (lambda: os.remove(STOP_FILE) if os.path.exists(STOP_FILE) else None,):
            try:
                fn()
            except Exception:
                pass
        try:
            self.root.destroy()
        except Exception:
            pass


def main():
    setup_dpi()
    root = tk.Tk()
    App(root)
    if "--smoke" in sys.argv:
        root.after(1500, root.destroy)
    root.mainloop()


if __name__ == "__main__":
    main()
