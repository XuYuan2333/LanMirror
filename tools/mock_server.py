#!/usr/bin/env python3
"""Local mock of the phone's HTTP service for testing assets/index.html in a desktop browser."""
import argparse
import io
import json
import math
import os
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse

from PIL import Image, ImageDraw, ImageFont, ImageFilter

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
HTML_PATH = os.path.join(ROOT, "app", "src", "main", "assets", "index.html")

FONT_REG = "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc"
FONT_BOLD = "/usr/share/fonts/opentype/noto/NotoSansCJK-Bold.ttc"
FONT_BLACK = "/usr/share/fonts/opentype/noto/NotoSansCJK-Black.ttc"

W, H = 720, 1584
REAL_W, REAL_H = 1264, 2780

RES_SHORT = {"540": 540, "720": 720, "960": 960, "1080": 1080, "native": REAL_W}
RES_LABEL = {
    "540": "流畅 540p",
    "720": "标准 720p",
    "960": "高清 960p",
    "1080": "超清 1080p",
    "native": "原生分辨率",
}


def _make_even(value):
    n = int(round(value))
    if n % 2:
        n += 1
    return max(2, n)


def dims_for(resolution, landscape=False):
    """Same proportional short-side scaling as CastService (real phone 1264x2780)."""
    short = min(RES_SHORT.get(resolution, 960), REAL_W)
    long_side = _make_even(short * REAL_H / REAL_W)
    w, h = _make_even(short), long_side
    return (h, w) if landscape else (w, h)


def auto_bitrate_kbps(w, h, fps):
    raw = w * h * max(1, int(fps)) * 0.40 / 1000.0 / 100.0
    kbps = int(math.floor(raw + 0.5)) * 100
    return max(2000, min(80000, kbps))


def font(path, size):
    try:
        return ImageFont.truetype(path, size)
    except Exception:
        return ImageFont.load_default()


def rounded(draw, box, radius, fill, outline=None, width=1):
    draw.rounded_rectangle(box, radius=radius, fill=fill, outline=outline, width=width)


def make_frames():
    base = Image.new("RGB", (W, H), "#0b5c55")
    # wallpaper gradient
    px = base.load()
    top = (196, 240, 228)
    mid = (72, 176, 155)
    bot = (12, 80, 84)
    for y in range(H):
        t = y / (H - 1)
        if t < 0.55:
            k = t / 0.55
            c = tuple(int(top[i] + (mid[i] - top[i]) * k) for i in range(3))
        else:
            k = (t - 0.55) / 0.45
            c = tuple(int(mid[i] + (bot[i] - mid[i]) * k) for i in range(3))
        for x in range(W):
            px[x, y] = c

    # soft blobs
    blob = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    bd = ImageDraw.Draw(blob)
    bd.ellipse([-160, 240, 380, 820], fill=(255, 255, 255, 46))
    bd.ellipse([360, -140, 900, 420], fill=(130, 255, 224, 44))
    bd.ellipse([260, 950, 900, 1600], fill=(6, 44, 60, 80))
    bd.ellipse([-180, 1100, 320, 1660], fill=(120, 230, 205, 36))
    blob = blob.filter(ImageFilter.GaussianBlur(42))
    base = Image.alpha_composite(base.convert("RGBA"), blob).convert("RGB")

    frames = []
    for sec in range(6):
        img = base.copy()
        d = ImageDraw.Draw(img)
        white = (255, 255, 255)
        soft = (236, 252, 246)

        # status bar
        d.text((42, 26), "21:08", font=font(FONT_BOLD, 25), fill=white)
        # punch hole
        d.ellipse([348, 26, 372, 50], fill=(6, 20, 26))
        # signal bars
        for i in range(4):
            x = 566 + i * 9
            d.rounded_rectangle([x, 44 - i * 5, x + 5, 46], radius=2, fill=white)
        # wifi arcs
        d.arc([608, 24, 648, 64], 225, 315, fill=white, width=4)
        d.arc([616, 32, 640, 56], 225, 315, fill=white, width=4)
        d.ellipse([624, 42, 632, 50], fill=white)
        # battery
        rounded(d, [656, 30, 690, 48], 5, None, white, 2)
        d.rounded_rectangle([659, 33, 684, 45], radius=2, fill=white)
        d.rectangle([691, 36, 694, 42], fill=white)

        # clock + date + weather
        d.text((50, 108), "09:41", font=font(FONT_BLACK, 128), fill=white)
        d.text((56, 262), "12月17日  星期四", font=font(FONT_REG, 28), fill=soft)
        pill = [56, 312, 336, 364]
        rounded(d, pill, 26, (255, 255, 255, 255))
        d.ellipse([74, 327, 96, 349], fill=(255, 190, 70))
        d.text((108, 322), "扬州 · 晴  12°C", font=font(FONT_BOLD, 23), fill=(28, 100, 88))

        # app grid
        apps = [
            ("微", "微信", (38, 190, 108), (18, 150, 86)),
            ("相", "相机", (52, 62, 80), (26, 32, 46)),
            ("图", "相册", (255, 150, 92), (240, 92, 122)),
            ("设", "设置", (128, 146, 170), (74, 90, 112)),
            ("地", "地图", (86, 170, 255), (42, 112, 222)),
            ("乐", "音乐", (255, 108, 96), (232, 64, 92)),
            ("浏", "浏览器", (70, 212, 210), (20, 142, 168)),
            ("时", "时钟", (38, 52, 72), (14, 24, 42)),
        ]
        grid_top = 430
        for i, (ch, label, c1, c2) in enumerate(apps):
            col = i % 4
            row = i // 4
            x = 56 + col * 160
            y = grid_top + row * 196
            # icon tile gradient
            tile = Image.new("RGB", (108, 108), c1)
            tp = tile.load()
            for yy in range(108):
                for xx in range(108):
                    k = (xx + yy) / 214.0
                    tp[xx, yy] = tuple(int(c1[j] + (c2[j] - c1[j]) * k) for j in range(3))
            mask = Image.new("L", (108, 108), 0)
            md = ImageDraw.Draw(mask)
            md.rounded_rectangle([0, 0, 107, 107], radius=28, fill=255)
            img.paste(tile, (x, y), mask)
            d = ImageDraw.Draw(img)
            f = font(FONT_BOLD, 46)
            bbox = d.textbbox((0, 0), ch, font=f)
            tw, th = bbox[2] - bbox[0], bbox[3] - bbox[1]
            d.text((x + 54 - tw / 2 - bbox[0], y + 54 - th / 2 - bbox[1]), ch, font=f, fill=white)
            lf = font(FONT_BOLD, 22)
            lb = d.textbbox((0, 0), label, font=lf)
            d.text((x + 54 - (lb[2] - lb[0]) / 2 - lb[0], y + 122), label, font=lf, fill=white)

        # widget cards
        rounded(d, [52, 866, 342, 1040], 30, (255, 255, 255, 62), (255, 255, 255, 110), 2)
        d.text((76, 886), "今日步数", font=font(FONT_REG, 22), fill=(228, 250, 244))
        d.text((76, 924), "8,432", font=font(FONT_BLACK, 58), fill=white)
        d.text((76, 998), "目标 10,000 步", font=font(FONT_REG, 20), fill=(222, 248, 240))

        rounded(d, [366, 866, 668, 1040], 30, (8, 44, 54, 120), (255, 255, 255, 60), 2)
        d.text((392, 886), "正在播放", font=font(FONT_REG, 22), fill=(200, 240, 230))
        d.text((392, 924), "晴天", font=font(FONT_BLACK, 44), fill=white)
        d.text((392, 988), "周杰伦 · 叶惠美", font=font(FONT_REG, 20), fill=(200, 232, 226))
        # progress line
        d.rounded_rectangle([392, 1020, 638, 1026], radius=3, fill=(255, 255, 255, 70))
        prog = 120 + sec * 18
        d.rounded_rectangle([392, 1020, 392 + prog, 1026], radius=3, fill=white)

        # page dots
        for i in range(3):
            cx = 344 + (i - 1) * 22
            r = 5 if i == 0 else 3
            d.ellipse([cx - r, 1210 - r, cx + r, 1210 + r], fill=(255, 255, 255, 235 if i == 0 else 140))

        # dock
        rounded(d, [38, 1268, 682, 1474], 48, (255, 255, 255, 48), (255, 255, 255, 78), 2)
        dock = [
            ("话", (62, 214, 122), (24, 164, 88)),
            ("信", (86, 176, 255), (40, 118, 232)),
            ("网", (255, 168, 86), (246, 102, 96)),
            ("照", (70, 78, 100), (28, 34, 50)),
        ]
        for i, (ch, c1, c2) in enumerate(dock):
            x = 68 + i * 152
            y = 1310
            tile = Image.new("RGB", (100, 100), c1)
            tp = tile.load()
            for yy in range(100):
                for xx in range(100):
                    k = (xx + yy) / 198.0
                    tp[xx, yy] = tuple(int(c1[j] + (c2[j] - c1[j]) * k) for j in range(3))
            mask = Image.new("L", (100, 100), 0)
            ImageDraw.Draw(mask).rounded_rectangle([0, 0, 99, 99], radius=27, fill=255)
            img.paste(tile, (x, y), mask)
            d = ImageDraw.Draw(img)
            f = font(FONT_BOLD, 42)
            bb = d.textbbox((0, 0), ch, font=f)
            d.text((x + 50 - (bb[2] - bb[0]) / 2 - bb[0], y + 50 - (bb[3] - bb[1]) / 2 - bb[1]), ch, font=f, fill=white)

        # dynamic second indicator to make successive frames perceptibly different
        d.text((612, 22), f"0{sec}", font=font(FONT_BOLD, 22), fill=(255, 255, 255, 180))
        rounded(d, [50, 1536, 670, 1554], 9, (255, 255, 255, 200))

        buf = io.BytesIO()
        img.save(buf, "JPEG", quality=66, optimize=False)
        frames.append(buf.getvalue())
    return frames


class MockState:
    def __init__(self):
        self.lock = threading.Lock()
        self.log = []
        self.clients = 0
        self.resolution = "960"
        self.fps = 30
        self.bitrate_mode = "auto"
        self.bitrate_kbps = 20000
        self.accessible = True
        self.landscape = False
        self.capture_mode = "projection"
        self.ws_only = False

    def add(self, item):
        with self.lock:
            self.log.append(item)

    def reset(self):
        with self.lock:
            self.log.clear()

    def target_kbps(self):
        w, h = dims_for(self.resolution, self.landscape)
        if self.bitrate_mode == "manual":
            return self.bitrate_kbps
        return auto_bitrate_kbps(w, h, self.fps)

    def config_json(self):
        with self.lock:
            w, h = dims_for(self.resolution, self.landscape)
            target = self.target_kbps()
            return {
                "ok": True,
                "resolution": self.resolution,
                "resolutionLabel": RES_LABEL[self.resolution],
                "fps": self.fps,
                "bitrateMode": self.bitrate_mode,
                "bitrateKbps": self.bitrate_kbps,
                "bitrateTargetKbps": target,
                "width": w,
                "height": h,
            }

    def status(self):
        with self.lock:
            w, h = dims_for(self.resolution, self.landscape)
            target = self.target_kbps()
            return {
                "ok": True,
                "running": True,
                "url": "http://192.168.1.23:8080",
                "clients": self.clients,
                "fps": self.fps,
                "width": w,
                "height": h,
                "realWidth": REAL_W,
                "realHeight": REAL_H,
                "resolution": self.resolution,
                "resolutionLabel": RES_LABEL[self.resolution],
                "bitrateMode": self.bitrate_mode,
                "bitrateKbps": self.bitrate_kbps,
                "bitrateTargetKbps": target,
                "fpsActual": round(self.fps * 0.92, 1),
                "bitrateActualKbps": int(round(target * 0.86)),
                "accessible": self.accessible,
                "transport": "mjpeg",
                "ws": False,
                "wsClients": 0,
                "captureMode": self.capture_mode,
                "wsOnly": self.ws_only,
            }

    def apply_config(self, data):
        """Validate and apply the same subset semantics as CastService.apiConfig."""
        with self.lock:
            new_res = self.resolution
            new_fps = self.fps
            new_mode = self.bitrate_mode
            new_kbps = self.bitrate_kbps

            if "resolution" in data:
                res = data.get("resolution")
                if not isinstance(res, str) or res not in RES_LABEL:
                    return None, "不支持的分辨率选项"
                new_res = res
            if "fps" in data:
                fps = data.get("fps")
                if isinstance(fps, bool) or not isinstance(fps, (int, float)):
                    return None, "帧率格式不正确"
                if (isinstance(fps, float) and not fps.is_integer()) or int(fps) < 5 or int(fps) > 60:
                    return None, "帧率需在 5–60 FPS 之间"
                fps = int(fps)
                new_fps = fps
            if "bitrateMode" in data:
                mode = data.get("bitrateMode")
                if mode not in ("auto", "manual"):
                    return None, "码率模式不正确"
                new_mode = mode
            if "bitrateKbps" in data:
                kbps = data.get("bitrateKbps")
                if isinstance(kbps, bool) or not isinstance(kbps, (int, float)) or not math.isfinite(kbps):
                    return None, "码率格式不正确"
                if kbps < 2000 or kbps > 100000:
                    return None, "码率需在 2–100 Mbps 之间"
                new_kbps = int(round(kbps))

            self.resolution = new_res
            self.fps = new_fps
            self.bitrate_mode = new_mode
            self.bitrate_kbps = new_kbps
            w, h = dims_for(new_res, self.landscape)
            target = new_kbps if new_mode == "manual" else auto_bitrate_kbps(w, h, new_fps)
            self.log.append({
                "type": "config",
                "resolution": new_res,
                "fps": new_fps,
                "bitrateMode": new_mode,
                "bitrateKbps": new_kbps,
            })
            return {
                "ok": True,
                "resolution": new_res,
                "resolutionLabel": RES_LABEL[new_res],
                "fps": new_fps,
                "bitrateMode": new_mode,
                "bitrateKbps": new_kbps,
                "bitrateTargetKbps": target,
                "width": w,
                "height": h,
            }, None


STATE = MockState()
FRAMES = make_frames()
_FRAME_CACHE = {}


def get_frames(resolution, landscape=False):
    key = (resolution, landscape)
    cached = _FRAME_CACHE.get(key)
    if cached is not None:
        return cached
    w, h = dims_for(resolution, landscape)
    if abs(w - W) < 2 and abs(h - H) < 2 and not landscape:
        out = list(FRAMES)
    else:
        out = []
        for data in FRAMES:
            img = Image.open(io.BytesIO(data)).convert("RGB")
            if landscape:
                img = img.rotate(90, expand=True)
            img = img.resize((w, h), Image.LANCZOS)
            buf = io.BytesIO()
            img.save(buf, "JPEG", quality=80, optimize=False)
            out.append(buf.getvalue())
    _FRAME_CACHE[key] = out
    return out


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def send_json(self, obj, code=200):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)
        self.close_connection = True

    def do_GET(self):
        path = urlparse(self.path).path
        if path in ("/", "/index.html"):
            with open(HTML_PATH, "rb") as f:
                body = f.read()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(body)
            self.close_connection = True
        elif path == "/stream":
            self.stream()
        elif path == "/api/status":
            self.send_json(STATE.status())
        elif path == "/__requests":
            with STATE.lock:
                self.send_json({"requests": list(STATE.log)})
        else:
            self.send_json({"ok": False, "error": "not_found"}, 404)

    def do_POST(self):
        path = urlparse(self.path).path
        length = int(self.headers.get("Content-Length", "0") or 0)
        raw = self.rfile.read(length) if length else b"{}"
        try:
            data = json.loads(raw.decode("utf-8") or "{}")
        except Exception:
            data = {}
        if path == "/__reset":
            STATE.reset()
            with STATE.lock:
                STATE.resolution = "960"
                STATE.fps = 30
                STATE.bitrate_mode = "auto"
                STATE.bitrate_kbps = 20000
            self.send_json({"ok": True})
            return
        if path == "/__requests":
            with STATE.lock:
                self.send_json({"requests": list(STATE.log)})
            return
        if path == "/__accessibility":
            STATE.accessible = bool(data.get("enabled", True))
            self.send_json({"ok": True, "accessible": STATE.accessible})
            return
        if path == "/__landscape":
            STATE.landscape = bool(data.get("enabled", False))
            self.send_json({"ok": True, "landscape": STATE.landscape})
            return
        if path == "/__mode":
            STATE.capture_mode = str(data.get("captureMode", "projection"))
            STATE.ws_only = bool(data.get("wsOnly", False))
            self.send_json({"ok": True, "captureMode": STATE.capture_mode, "wsOnly": STATE.ws_only})
            return
        if path == "/api/config":
            result, err = STATE.apply_config(data)
            if err is not None:
                self.send_json({"ok": False, "error": "bad_request", "message": err})
                return
            self.send_json(result)
            return
        if path in ("/api/tap", "/api/swipe", "/api/touch", "/api/key", "/api/text"):
            STATE.add(dict({"type": path.rsplit("/", 1)[-1]}, **data))
            if path == "/api/text" and not data.get("text"):
                self.send_json({"ok": False, "error": "bad_request", "message": "请输入要发送的文字"})
                return
            self.send_json({"ok": True})
            return
        self.send_json({"ok": False, "error": "not_found"}, 404)

    def stream(self):
        STATE.clients += 1
        try:
            self.send_response(200)
            self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
            self.send_header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0")
            self.send_header("Pragma", "no-cache")
            self.send_header("Connection", "close")
            self.end_headers()
            self.close_connection = True
            idx = 0
            while True:
                with STATE.lock:
                    landscape = STATE.landscape
                    resolution = STATE.resolution
                    fps = STATE.fps
                frames = get_frames(resolution, landscape)
                fw, fh = dims_for(resolution, landscape)
                frame = frames[idx % len(frames)]
                idx += 1
                head = (
                    "--frame\r\n"
                    "Content-Type: image/jpeg\r\n"
                    f"Content-Length: {len(frame)}\r\n"
                    f"X-Frame-Id: {idx}\r\n"
                    f"X-Frame-Width: {fw}\r\n"
                    f"X-Frame-Height: {fh}\r\n\r\n"
                ).encode("ascii")
                self.wfile.write(head)
                self.wfile.write(frame)
                self.wfile.write(b"\r\n")
                self.wfile.flush()
                time.sleep(1.0 / max(1, min(int(fps), 30)))
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            pass
        finally:
            STATE.clients = max(0, STATE.clients - 1)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=8765)
    args = parser.parse_args()
    server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    server.daemon_threads = True
    print(f"mock server listening on http://127.0.0.1:{args.port}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()