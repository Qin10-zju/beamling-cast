#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Beamling PC 发送端（v0.9.1）
  ffmpeg gdigrab 抓主屏 -> H.264（libx264 优先 / NVENC 回退）
  + WASAPI loopback 内录 -> AAC 192k（20ms 小块）
  -> Beamling 私有协议（TCP 8765）推给投影仪上的 Beamling 接收端。

协议（与 ReceiverActivity.java / CastService.java 对应，全部大端）：
  header : int MAGIC(0x424C5354) int w int h int codecId
           int len(csd0) csd0 int len(csd1) csd1 int audioPresent [sampleRate channels]
           [int pin if codecId&4]
           codecId 位：bit0=HEVC  bit1=高清缓冲(6帧；0=低延迟2帧)  bit2=带投屏码  bit3=支持反馈通道
  frame  : byte type | int len | [long ptsUs if type=3/4] | data
           type 0/3 视频(Annex-B 访问单元)   type 1/4 音频(裸 AAC-LC 帧)
           type 2 调试文本   type 5 视频重配置   type 6 心跳(len=8，发送时刻 us)
  feedback（接收端→发送端，仅当 codecId bit3）：36 字节 0x5A 状态包，格式 ">BBhiiiqqi"

v0.8.0 改进：
  - DPI 感知 + 自动识别主屏物理分辨率（不再写死 2560x1440）
  - 三档画质（latency 流畅 / hd 标准 / ultra 超清）
  - 视频发送线程 + 有界队列 + 关键帧边界整段丢帧（慢网络不堆延迟）
  - 500ms 心跳（type 6）+ 反馈读取（错误人话提示 / 延迟估算 / 1s 级断线感知）
  - --stats-json：每 0.5s 输出 __STAT__ {json} 给图形控制台
"""
import argparse
import ctypes
import json
import os
import queue
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time

MAGIC = 0x424C5354  # "BLST"
FB_MAGIC = 0x5A
FB_FMT = ">BBhiiiqqi"
FB_SIZE = struct.calcsize(FB_FMT)  # 36
def find_ffmpeg():
    """Locate ffmpeg: BEAMLING_FFMPEG env > project-local copies > PATH > common paths."""
    env = os.environ.get("BEAMLING_FFMPEG", "").strip()
    if env and os.path.exists(env):
        return env
    base = os.path.dirname(os.path.abspath(__file__))
    parent = os.path.dirname(base)
    cands = [
        shutil.which("ffmpeg"),
        os.path.join(base, "ffmpeg.exe"),
        os.path.join(base, "ffmpeg", "bin", "ffmpeg.exe"),
        os.path.join(parent, "ffmpeg", "bin", "ffmpeg.exe"),
        os.path.join(parent, "tools", "ffmpeg", "bin", "ffmpeg.exe"),
        os.path.join(parent, "ffmpeg", "bin", "ffmpeg"),
        "/usr/bin/ffmpeg",
        "/usr/local/bin/ffmpeg",
        "/opt/homebrew/bin/ffmpeg",
    ]
    for c in cands:
        if c and os.path.exists(c):
            return c
    return "ffmpeg"


DEFAULT_FFMPEG = find_ffmpeg()
AUDIO_SR = 48000
AUDIO_CH = 2

MODES = {
    "latency": dict(label="流畅", desc="720p · 4 Mbps · 最低延迟", width=1280, bitrate="4M",
                    scale="fast_bilinear", gop=15, mode_id=0),
    "hd":      dict(label="标准", desc="1080p · 9 Mbps · 清晰均衡", width=1920, bitrate="9M",
                    scale="bicubic", gop=15, mode_id=2),
    "ultra":   dict(label="超清", desc="1080p · 14 Mbps · 对 WiFi 要求高", width=1920, bitrate="14M",
                    scale="bicubic", gop=15, mode_id=2),
}


def log(*a):
    print(time.strftime("[%H:%M:%S]"), *a, flush=True)


def emit_stat(enabled, **kw):
    if not enabled:
        return
    try:
        print("__STAT__ " + json.dumps(kw, ensure_ascii=False), flush=True)
    except Exception:
        pass


def dpi_aware():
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


def primary_screen():
    """DPI 感知后 GetSystemMetrics 返回物理像素主屏分辨率"""
    dpi_aware()
    if os.name == "nt":
        try:
            u = ctypes.windll.user32
            w = int(u.GetSystemMetrics(0))
            h = int(u.GetSystemMetrics(1))
            if w > 0 and h > 0:
                return w, h
        except Exception:
            pass
    return 1920, 1080


def feedback_error(code):
    return {
        1: "投屏码错误，请核对投影仪屏幕上的 4 位数字",
        2: "投影仪端版本过旧，请先升级接收端",
        3: "投影仪正在被其他设备投屏，请稍后再试",
        4: "投屏码尝试次数过多，请稍后再试",
    }.get(code, "投影仪拒绝了本次连接")


def friendly_socket_error(e):
    s = str(e)
    low = s.lower()
    if isinstance(e, ConnectionRefusedError):
        return "无法连接投影仪：请确认接收端 Beamling 已打开且 IP 正确"
    if isinstance(e, socket.timeout):
        return "连接投影仪超时：请检查 WiFi 与投影仪地址"
    if "broken pipe" in low or "10053" in s or "10054" in s or "reset" in low or "aborted" in low:
        return "投影仪拒绝了连接或连接已断开（可能投屏码错误，或正在被其他设备投屏）"
    return s or e.__class__.__name__


def try_encoder(ffmpeg, enc):
    if enc == "h264_nvenc":
        enc_args = ["-c:v", "h264_nvenc", "-preset", "p1", "-tune", "ull"]
    else:
        enc_args = ["-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency"]
    cmd = [ffmpeg, "-hide_banner", "-loglevel", "error", "-f", "lavfi",
           "-i", "testsrc=size=640x360:rate=30", "-t", "0.5", *enc_args, "-f", "null", "-"]
    try:
        r = subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=30)
        return r.returncode == 0
    except Exception:
        return False


def build_video_cmd(ffmpeg, encoder, width, fps, bitrate, screen_w, screen_h,
                    scale="fast_bilinear", gop=15):
    w = width
    h = int(round(width * screen_h / screen_w / 2.0)) * 2
    cmd = [ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin",
           "-f", "gdigrab", "-framerate", str(fps),
           "-offset_x", "0", "-offset_y", "0", "-video_size", f"{screen_w}x{screen_h}",
           "-i", "desktop",
           "-vf", f"scale={w}:{h}:flags={scale},format=yuv420p"]
    if encoder == "h264_nvenc":
        cmd += ["-c:v", "h264_nvenc", "-preset", "p1", "-tune", "ull",
                "-profile:v", "high", "-pix_fmt", "yuv420p",
                "-rc", "cbr", "-b:v", str(bitrate), "-maxrate", str(bitrate),
                "-bufsize", str(max(500000, int(bitrate) // 4)),
                "-g", str(gop), "-bf", "0",
                "-delay", "0", "-zerolatency", "1", "-rc-lookahead", "0",
                "-surfaces", "4", "-no-scenecut", "1", "-forced-idr", "1"]
    else:
        cmd += ["-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
                "-profile:v", "high", "-pix_fmt", "yuv420p",
                "-b:v", str(bitrate), "-maxrate", str(bitrate),
                "-bufsize", str(bitrate), "-g", str(gop), "-bf", "0"]
    cmd += ["-bsf:v", "h264_metadata=aud=insert", "-flush_packets", "1",
            "-f", "h264", "pipe:1"]
    return cmd, w, h


def extract_nals(buf):
    starts = []
    i = 0
    while True:
        j = buf.find(b"\x00\x00\x01", i)
        if j < 0:
            break
        s = j - 1 if (j > 0 and buf[j - 1] == 0) else j
        starts.append(s)
        i = j + 3
    if not starts:
        return [], buf
    nals = []
    for k in range(len(starts) - 1):
        nals.append(buf[starts[k]:starts[k + 1]])
    rest = buf[starts[-1]:]
    return nals, rest


def nal_type(nal):
    p = 4 if nal[:4] == b"\x00\x00\x00\x01" else 3
    if len(nal) <= p:
        return -1
    return nal[p] & 0x1F


def parse_adts(buf):
    frames = []
    i = 0
    L = len(buf)
    while True:
        while i + 7 <= L and not (buf[i] == 0xFF and (buf[i + 1] & 0xF0) == 0xF0):
            i += 1
        if i + 7 > L:
            break
        flen = ((buf[i + 3] & 0x03) << 11) | (buf[i + 4] << 3) | ((buf[i + 5] & 0xE0) >> 5)
        hlen = 7 if (buf[i + 1] & 0x01) else 9
        if flen < hlen or flen > 8192:
            i += 1
            continue
        if i + flen > L:
            break
        frames.append(buf[i + hlen:i + flen])
        i += flen
    return frames, buf[i:]


class Sender:
    def __init__(self, sock, stop_evt):
        self.sock = sock
        self.lock = threading.Lock()
        self.dead = False
        self.stop_evt = stop_evt
        self.error = None

    def send_raw(self, msg):
        with self.lock:
            if self.dead:
                raise OSError("connection closed")
            try:
                self.sock.sendall(msg)
            except Exception as e:
                self.dead = True
                if self.error is None:
                    self.error = e
                self.stop_evt.set()
                raise

    def send_frame(self, typ, data, pts=None):
        if pts is None:
            msg = bytes([typ]) + struct.pack(">i", len(data)) + data
        else:
            msg = bytes([typ]) + struct.pack(">i", len(data)) + struct.pack(">q", pts) + data
        self.send_raw(msg)


def start_audio(ffmpeg, sender, stop_evt, stats):
    try:
        import soundcard as sc
        import numpy as np
    except Exception as e:
        log("音频不可用(soundcard 未安装):", e)
        return None
    try:
        sp = sc.default_speaker()
        mics = [m for m in sc.all_microphones(include_loopback=True)
                if m.isloopback and m.name == sp.name]
        if not mics:
            log("音频不可用: 找不到默认扬声器的 loopback")
            return None
        mic = mics[0]
    except Exception as e:
        log("音频不可用(枚举设备失败):", e)
        return None

    enc = subprocess.Popen(
        [ffmpeg, "-hide_banner", "-loglevel", "error",
         "-f", "s16le", "-ar", str(AUDIO_SR), "-ac", str(AUDIO_CH), "-i", "pipe:0",
         "-c:a", "aac", "-b:a", "192k", "-f", "adts", "pipe:1"],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=0)

    def cap_loop():
        try:
            with mic.recorder(samplerate=AUDIO_SR, channels=AUDIO_CH) as rec:
                while not stop_evt.is_set():
                    data = rec.record(numframes=960)  # 20ms
                    pcm = (np.clip(data, -1.0, 1.0) * 32767).astype("<i2").tobytes()
                    try:
                        enc.stdin.write(pcm)
                    except Exception:
                        break
        except Exception as e:
            if not stop_evt.is_set():
                log("音频采集出错:", e)

    def aac_reader():
        buf = b""
        n = 0
        try:
            fd = enc.stdout.fileno()
            while not stop_evt.is_set():
                chunk = os.read(fd, 8192)
                if not chunk:
                    break
                buf += chunk
                frames, buf = parse_adts(buf)
                for f in frames:
                    try:
                        sender.send_frame(4, f, time.monotonic_ns() // 1000)
                        n += 1
                    except Exception:
                        stop_evt.set()
                        return
                stats["aframes"] = n
        except Exception as e:
            if not stop_evt.is_set():
                log("音频读取出错:", e)

    threading.Thread(target=cap_loop, daemon=True).start()
    threading.Thread(target=aac_reader, daemon=True).start()
    log(f"音频已启动: loopback「{mic.name}」→ AAC {AUDIO_SR}Hz {AUDIO_CH}ch 192k（20ms 块）")

    def stop():
        stop_evt.set()
        for fn in (lambda: enc.stdin.close(), enc.terminate):
            try:
                fn()
            except Exception:
                pass

    return stop


def discover(timeout=3.0):
    """探测式发现：广播 BEAMLING_DISCOVER，新接收端单播即时应答；同时兼容旧接收端广播。"""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    try:
        s.bind(("", 8766))
    except Exception:
        try:
            s.close()
        except Exception:
            pass
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    s.settimeout(0.16)
    probe = ("BEAMLING_DISCOVER|pc-" + str(os.getpid())).encode("utf-8")
    targets = ["255.255.255.255"]
    try:
        tmp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        tmp.connect(("8.8.8.8", 80))
        lip = tmp.getsockname()[0]
        tmp.close()
        parts = lip.split(".")
        if len(parts) == 4:
            b = ".".join(parts[:3] + ["255"])
            if b not in targets:
                targets.insert(0, b)  # 定向广播：多网卡 Windows 上比 255.255.255.255 可靠
    except Exception:
        pass
    deadline = time.time() + timeout
    next_probe = 0.0
    found_at = None
    result = None
    try:
        while time.time() < deadline:
            now = time.time()
            if now >= next_probe:
                for tgt in targets:
                    try:
                        s.sendto(probe, (tgt, 8766))
                    except Exception:
                        pass
                next_probe = now + 0.5
            if found_at is not None and now - found_at > 0.7:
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
            if len(parts) < 2:
                continue
            try:
                port = int(parts[1].strip())
            except Exception:
                port = 8765
            name = parts[2].strip() if len(parts) > 2 else "投影仪"
            result = (addr[0], port, name)
            if found_at is None:
                found_at = time.time()
    finally:
        try:
            s.close()
        except Exception:
            pass
    return result


def main():
    ap = argparse.ArgumentParser(description="Beamling PC 发送端 (Windows)")
    ap.add_argument("--mode", choices=list(MODES.keys()), default="hd",
                    help="画质预设：latency=流畅(720p/4M/2帧) hd=标准(1080p/9M/6帧，默认) ultra=超清(1080p/14M/6帧)")
    ap.add_argument("--pin", type=int, default=None,
                    help="4 位投屏码（投影仪等待界面显示）；不传则读 BEAMLING_PIN 或交互输入")
    ap.add_argument("--ip", default="auto", help="投影仪 IP；auto=探测发现")
    ap.add_argument("--port", type=int, default=8765)
    ap.add_argument("--width", type=int, default=0, help="输出宽, 0=按 --mode 预设")
    ap.add_argument("--fps", type=int, default=30)
    ap.add_argument("--bitrate", default="", help="码率, 空=按 --mode 预设；如 6000000 或 6M")
    ap.add_argument("--screen", default="auto", help="被捕获主屏分辨率 WxH 或 auto")
    ap.add_argument("--encoder", default="auto", choices=["auto", "nvenc", "x264"])
    ap.add_argument("--no-audio", action="store_true", help="不采集声音")
    ap.add_argument("--no-feedback", action="store_true", help="关闭反馈协商（调试/兼容用）")
    ap.add_argument("--seconds", type=int, default=0, help="运行 N 秒后自动退出(测试用, 0=一直跑)")
    ap.add_argument("--stop-file", default="", help="存在该文件时优雅停止（GUI 控制台用）")
    ap.add_argument("--control-file", default="", help="内容为画质档位名的文件；投屏中改写可热切换画质（GUI 控制台用）")
    ap.add_argument("--stats-json", action="store_true", help="输出 __STAT__ {json} 给图形控制台")
    ap.add_argument("--ffmpeg", default=DEFAULT_FFMPEG, help="ffmpeg 可执行文件路径（默认自动查找）")
    args = ap.parse_args()
    stats_json = args.stats_json
    t_start = time.time()

    pin = args.pin
    if pin is None:
        env_pin = os.environ.get("BEAMLING_PIN", "").strip()
        if env_pin:
            try:
                pin = int(env_pin)
            except Exception:
                pin = None
        if pin is None:
            try:
                pin = int(input("请输入投影仪屏幕上显示的 4 位投屏码: ").strip())
            except Exception:
                log("未提供投屏码（--pin / BEAMLING_PIN）")
                emit_stat(stats_json, state="error", error="未提供 4 位投屏码")
                sys.exit(2)

    preset = MODES[args.mode]
    width = args.width if args.width else preset["width"]
    br = args.bitrate if args.bitrate else preset["bitrate"]
    if br.lower().endswith("m"):
        try:
            br = str(int(float(br[:-1]) * 1000000))
        except Exception:
            pass
    if args.screen.strip().lower() == "auto":
        sw, sh = primary_screen()
    else:
        try:
            sw, sh = [int(x) for x in args.screen.lower().split("x")]
        except Exception:
            log("--screen 格式错误，应为 WxH 或 auto")
            emit_stat(stats_json, state="error", error="--screen 参数格式错误")
            sys.exit(2)
    if not os.path.exists(args.ffmpeg):
        log("找不到 ffmpeg:", args.ffmpeg)
        emit_stat(stats_json, state="error", error="找不到 ffmpeg：" + args.ffmpeg)
        sys.exit(2)

    enc = None
    if args.encoder in ("auto", "x264") and try_encoder(args.ffmpeg, "libx264"):
        enc = "libx264"
    if enc is None and args.encoder in ("auto", "nvenc") and try_encoder(args.ffmpeg, "h264_nvenc"):
        enc = "h264_nvenc"
    if not enc:
        log("没有可用的 H.264 编码器")
        emit_stat(stats_json, state="error", error="没有可用的 H.264 编码器")
        sys.exit(2)

    cmd, out_w, out_h = build_video_cmd(args.ffmpeg, enc, width, args.fps, br, sw, sh,
                                        scale=preset["scale"], gop=preset["gop"])
    # 投屏中画质热切换：GUI 改写 --control-file，主循环检测后重启 ffmpeg 并下发 type5 重配置
    qswitch = {"checked": 0.0, "pending": False}
    log(f"模式={preset['label']} 编码器={enc} 输出={out_w}x{out_h}@{args.fps} 码率={br} "
        f"GOP={preset['gop']} 抓屏={sw}x{sh}")

    audio_ok = False
    if not args.no_audio:
        try:
            import soundcard as sc
            sp = sc.default_speaker()
            audio_ok = any(m.isloopback and m.name == sp.name
                           for m in sc.all_microphones(include_loopback=True))
        except Exception:
            audio_ok = False
    log("音频:", "开(loopback 内录)" if audio_ok else "关(无声)")

    def parse_bitrate(v):
        try:
            t = str(v).strip().lower()
            if t.endswith("m"):
                return int(float(t[:-1]) * 1e6)
            if t.endswith("k"):
                return int(float(t[:-1]) * 1e3)
            return int(float(t))
        except Exception:
            return 0

    def base_stat(**kw):
        d = dict(mode=args.mode, modeLabel=preset["label"], encoder=enc,
                 width=out_w, height=out_h, fps=args.fps,
                 bitrate=parse_bitrate(br), audio=audio_ok,
                 screen=f"{sw}x{sh}")
        d.update(kw)
        return d

    emit_stat(stats_json, state="connecting", video=0, audioFrames=0, mbps=0,
              dropped=0, latency=-1, rtt=-1, qdepth=0, feedback=False,
              elapsed=0, **base_stat())

    ip, port = args.ip, args.port
    if ip == "auto":
        log("自动发现投影仪（UDP 8766 探测，最多 3 秒）...")
        got = discover(3.0)
        if got:
            ip, port, model = got
            log(f"发现投影仪: {ip}:{port} ({model})")
        else:
            ip = os.environ.get("BEAMLING_IP", "192.168.1.50")
            log(f"未发现投影仪，回退默认地址 {ip}:{port}（可用 --ip 指定）")

    log(f"连接投影仪 {ip}:{port} ...")
    try:
        sock = socket.create_connection((ip, port), timeout=8)
    except Exception as e:
        msg = friendly_socket_error(e)
        log("连接失败:", msg)
        emit_stat(stats_json, state="error", error=msg, **base_stat())
        sys.exit(1)
    sock.settimeout(None)  # 建连超时只用于 connect；之后阻塞写 + 反馈线程阻塞读
    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 256 * 1024)
    except Exception:
        pass
    log("已连接，启动 ffmpeg 抓屏...")

    stop_evt = threading.Event()
    user_stop = [False]
    caught = [None]
    sender = Sender(sock, stop_evt)
    stats = {"aframes": 0, "vframes": 0, "vbytes": 0}
    fb_state = {"supported": False, "last": 0.0, "latency": -1, "rtt": -1, "qdepth": 0, "error": None}

    errlog = tempfile.NamedTemporaryFile(prefix="beamling-ffmpeg-", suffix=".log", delete=False)
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=errlog, bufsize=0)
    stop_audio = None
    sps = pps = None
    cur_au = bytearray()
    cur_key = False
    completed = []
    header_sent = False
    buf = b""
    dropped = 0
    t_stat = time.time()

    chunk_q = queue.Queue(maxsize=128)
    last_data = [time.time()]

    def pump(p, qq):
        try:
            while True:
                ch = p.stdout.read(65536)
                if not ch:
                    break
                last_data[0] = time.time()
                try:
                    qq.put(ch, timeout=2.0)
                except Exception:
                    pass
        except Exception:
            pass

    def start_ffmpeg():
        p = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=errlog, bufsize=0)
        threading.Thread(target=pump, args=(p, chunk_q), daemon=True).start()
        last_data[0] = time.time()
        return p

    threading.Thread(target=pump, args=(proc, chunk_q), daemon=True).start()

    stop_watch = threading.Event()

    def close_sock():
        try:
            sock.shutdown(socket.SHUT_RDWR)
        except Exception:
            pass
        try:
            sock.close()
        except Exception:
            pass

    if args.control_file:
        try:
            os.remove(args.control_file)
        except Exception:
            pass

    if args.stop_file:
        def stop_watcher():
            while not stop_watch.is_set():
                if os.path.exists(args.stop_file):
                    user_stop[0] = True
                    stop_evt.set()
                    close_sock()
                    return
                time.sleep(0.25)
        threading.Thread(target=stop_watcher, daemon=True).start()

    HIGH_WATER = 24
    send_q = queue.Queue(maxsize=90)

    def send_worker():
        while not stop_watch.is_set():
            try:
                item = send_q.get(timeout=0.2)
            except queue.Empty:
                if stop_evt.is_set():
                    break
                continue
            if item is None:
                break
            typ, data, pts = item
            try:
                sender.send_frame(typ, data, pts)
                stats["vframes"] += 1
                stats["vbytes"] += len(data)
            except Exception as e:
                caught[0] = e
                stop_evt.set()
                break

    threading.Thread(target=send_worker, daemon=True).start()

    def ping_loop():
        while not stop_evt.is_set() and not stop_watch.is_set():
            try:
                sender.send_frame(6, struct.pack(">q", time.monotonic_ns() // 1000))
            except Exception:
                stop_evt.set()
                break
            if stop_evt.wait(0.5):
                break

    def feedback_loop():
        local = b""
        try:
            while not stop_evt.is_set():
                chunk = sock.recv(256)
                if not chunk:
                    break
                local += chunk
                while len(local) >= FB_SIZE:
                    pkt, local = local[:FB_SIZE], local[FB_SIZE:]
                    try:
                        magic, flags, _res, qdepth, err, age, ping_echo, vpts, sess = struct.unpack(FB_FMT, pkt)
                    except Exception:
                        continue
                    if magic != FB_MAGIC:
                        continue
                    now_us = time.monotonic_ns() // 1000
                    fb_state["supported"] = True
                    fb_state["last"] = time.time()
                    fb_state["qdepth"] = qdepth
                    if flags & 2:
                        fb_state["error"] = feedback_error(err)
                        stop_evt.set()
                        close_sock()
                        return
                    # 只有心跳即时回包才带 pingEcho；周期包 pingEcho=0 → 沿用上次有效 RTT
                    if ping_echo > 0:
                        r = now_us - ping_echo
                        if 0 <= r < 2_000_000:
                            fb_state["rtt"] = int(r // 1000)
                        else:
                            fb_state["rtt"] = -1
                    rtt_for_lat = fb_state["rtt"]
                    if 0 <= age < 1500:
                        fb_state["latency"] = age + (rtt_for_lat // 2 if rtt_for_lat >= 0 else 0)
                    else:
                        fb_state["latency"] = -1
        except Exception:
            pass
        if not stop_evt.is_set() and not stop_watch.is_set():
            fb_state["error"] = "投影仪已断开连接"
            stop_evt.set()
            close_sock()

    def emit_live(state_key):
        now = time.time()
        dur = max(0.001, now - t_start)
        fb_lat = fb_state["latency"] if fb_state["supported"] else -1
        emit_stat(stats_json, state=state_key, video=stats["vframes"],
                  audioFrames=stats["aframes"],
                  mbps=round(stats["vbytes"] / dur * 8 / 1e6, 1),
                  dropped=dropped, latency=fb_lat, rtt=fb_state["rtt"],
                  qdepth=fb_state["qdepth"], feedback=fb_state["supported"],
                  elapsed=int(now - t_start), restarts=restarts, **base_stat())

    restarts = 0
    try:
        while True:
            if stop_evt.is_set():
                break
            if args.stop_file and os.path.exists(args.stop_file):
                user_stop[0] = True
                log("检测到停止信号，结束投屏")
                break
            if args.seconds and (time.time() - t_start) >= args.seconds:
                user_stop[0] = True
                log("到达 --seconds，自动结束")
                break
            # ---- 投屏中画质热切换：读控制文件，重建 ffmpeg 并通知接收端重配置 ----
            now = time.time()
            if args.control_file and header_sent and now - qswitch["checked"] >= 0.3:
                qswitch["checked"] = now
                try:
                    with open(args.control_file, "r", encoding="utf-8") as cf:
                        req = cf.read().strip()
                except Exception:
                    req = ""
                if req in MODES and req != args.mode:
                    preset = MODES[req]
                    args.mode = req
                    width = preset["width"]
                    br = preset["bitrate"]
                    cmd, out_w, out_h = build_video_cmd(args.ffmpeg, enc, width, args.fps,
                                                         br, sw, sh, scale=preset["scale"],
                                                         gop=preset["gop"])
                    try:
                        proc.kill()
                    except Exception:
                        pass
                    try:
                        while True:
                            chunk_q.get_nowait()
                    except Exception:
                        pass
                    buf = b""
                    cur_au = bytearray()
                    cur_key = False
                    completed = []
                    sps = pps = None
                    qswitch["pending"] = True
                    proc = start_ffmpeg()
                    log(f"画质切换 -> {preset['label']} 输出={out_w}x{out_h} 码率={br}")

            try:
                chunk = chunk_q.get(timeout=1.0)
            except queue.Empty:
                stalled = time.time() - last_data[0]
                limit = 5.0 if header_sent else 4.0
                if proc.poll() is not None or stalled > limit:
                    restarts += 1
                    log(f"ffmpeg 无输出 {stalled:.1f}s (exit={proc.poll()}) → 第 {restarts} 次重启抓屏")
                    try:
                        proc.kill()
                    except Exception:
                        pass
                    try:
                        while True:
                            chunk_q.get_nowait()
                    except Exception:
                        pass
                    buf = b""
                    cur_au = bytearray()
                    cur_key = False
                    completed = []
                    proc = start_ffmpeg()
                now = time.time()
                if now - t_stat >= 0.5:
                    t_stat = now
                    emit_live("casting" if header_sent else "connecting")
                continue

            buf += chunk
            last_data[0] = time.time()
            nals, buf = extract_nals(buf)
            for nal in nals:
                t = nal_type(nal)
                if t == 7:
                    sps = nal
                elif t == 8:
                    pps = nal
                if t == 5:
                    cur_key = True
                if t == 9 and cur_au:
                    completed.append((bytes(cur_au), cur_key))
                    cur_au = bytearray()
                    cur_key = False
                cur_au += nal

            if sps and pps and not header_sent:
                codec_id = preset["mode_id"] | 4 | (0 if args.no_feedback else 8)
                hdr = struct.pack(">iiii", MAGIC, out_w, out_h, codec_id)
                hdr += struct.pack(">i", len(sps)) + sps
                hdr += struct.pack(">i", len(pps)) + pps
                if audio_ok:
                    hdr += struct.pack(">iii", 1, AUDIO_SR, AUDIO_CH)
                else:
                    hdr += struct.pack(">i", 0)
                hdr += struct.pack(">i", pin)
                sender.send_raw(hdr)
                header_sent = True
                log(f"header 已发送: {out_w}x{out_h} csd0={len(sps)}B csd1={len(pps)}B "
                    f"audio={'on' if audio_ok else 'off'} mode={preset['label']}"
                    f"(id={preset['mode_id']}) feedback={'on' if not args.no_feedback else 'off'}")
                if not args.no_feedback:
                    threading.Thread(target=feedback_loop, daemon=True).start()
                threading.Thread(target=ping_loop, daemon=True).start()
                if audio_ok:
                    stop_audio = start_audio(args.ffmpeg, sender, stop_evt, stats)
                if stop_evt.is_set():
                    time.sleep(0.15)  # 给反馈线程收完“投屏码错误”等错误包

            # 画质切换后拿到新编码器的 SPS/PPS：下发 type5 重配置（接收端会重建解码器并要关键帧）
            if qswitch["pending"] and header_sent and sps and pps:
                body = struct.pack(">ii", out_w, out_h)
                body += struct.pack(">i", len(sps)) + sps
                body += struct.pack(">i", len(pps)) + pps
                sender.send_frame(5, body)
                qswitch["pending"] = False
                log(f"reconfig 已发送: {out_w}x{out_h} csd={len(sps)}/{len(pps)}")

            if header_sent and completed:
                for au, is_key in completed:
                    if is_key and send_q.qsize() >= HIGH_WATER:
                        # 关键帧到达且积压：整段旧 GOP 作废，从这个 IDR 重新起步
                        try:
                            while True:
                                send_q.get_nowait()
                                dropped += 1
                        except queue.Empty:
                            pass
                    elif not is_key and send_q.qsize() >= HIGH_WATER:
                        dropped += 1
                        continue
                    try:
                        send_q.put_nowait((3, au, time.monotonic_ns() // 1000))
                    except queue.Full:
                        dropped += 1
                completed = []

            now = time.time()
            if now - t_stat >= 0.5:
                t_stat = now
                emit_live("casting" if header_sent else "connecting")
            if args.seconds and (now - t_start) >= args.seconds:
                user_stop[0] = True
                log("到达 --seconds，自动结束")
                break

    except KeyboardInterrupt:
        user_stop[0] = True
        log("用户中断 (Ctrl+C)")
    except (BrokenPipeError, ConnectionResetError, OSError) as e:
        caught[0] = e
        if not user_stop[0] and not (args.stop_file and os.path.exists(args.stop_file)):
            log("连接中断:", friendly_socket_error(e))
    finally:
        stop_watch.set()
        stop_evt.set()
        close_sock()
        if stop_audio:
            try:
                stop_audio()
            except Exception:
                pass
        try:
            proc.terminate()
            try:
                proc.wait(timeout=2)
            except Exception:
                proc.kill()
        except Exception:
            pass
        err_msg = ""
        if not user_stop[0]:
            if fb_state["error"]:
                err_msg = fb_state["error"]
            elif caught[0] is not None:
                err_msg = friendly_socket_error(caught[0])
            elif sender.error is not None:
                err_msg = friendly_socket_error(sender.error)
        emit_stat(stats_json, state="error" if err_msg else "ended", error=err_msg,
                  video=stats["vframes"], audioFrames=stats["aframes"], mbps=0,
                  dropped=dropped, latency=-1, rtt=-1, qdepth=0,
                  feedback=fb_state["supported"], elapsed=int(time.time() - t_start),
                  restarts=restarts, **base_stat())
        try:
            errlog.close()
            if os.path.getsize(errlog.name) > 0:
                txt = open(errlog.name, "r", encoding="utf-8", errors="replace").read().strip()
                if txt:
                    log("ffmpeg 日志:", txt[-600:])
            os.unlink(errlog.name)
        except Exception:
            pass
        dur = max(0.001, time.time() - t_start)
        log(f"结束：视频 {stats['vframes']} 帧 / 音频 {stats['aframes']} 帧 / "
            f"{dur:.0f}s / 丢帧 {dropped}" + (f" / 原因：{err_msg}" if err_msg else ""))
        if fb_state["supported"]:
            log(f"接收端反馈: 延迟={fb_state['latency']}ms RTT={fb_state['rtt']}ms 队列={fb_state['qdepth']}")


if __name__ == "__main__":
    main()
