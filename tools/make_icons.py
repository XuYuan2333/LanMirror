#!/usr/bin/env python3
"""Generate legacy launcher PNGs (the adaptive vector icon is used on Android 8+)."""
from PIL import Image, ImageDraw
import math, os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES = os.path.join(ROOT, "app", "src", "main", "res")
S = 1024


def lerp(a, b, t):
    return tuple(int(round(a[i] + (b[i] - a[i]) * t)) for i in range(3))


def gradient_bg(size, c1=(24, 190, 148), c2=(9, 104, 126)):
    img = Image.new("RGB", (size, size))
    px = img.load()
    for y in range(size):
        for x in range(0, size, 4):
            t = (x + y) / (2 * size)
            c = lerp(c1, c2, t)
            for k in range(4):
                if x + k < size:
                    px[x + k, y] = c
    return img


def rounded(draw, box, radius, fill):
    draw.rounded_rectangle(box, radius=radius, fill=fill)


def arc_stroke(draw, center, r0, start, end, width, fill):
    draw.arc(
        [center[0] - r0, center[1] - r0, center[0] + r0, center[1] + r0],
        start=start, end=end, fill=fill, width=width
    )


def make_icon():
    img = gradient_bg(S)
    d = ImageDraw.Draw(img)
    white = (255, 255, 255, 255)
    # phone body (same proportions as the adaptive foreground: 36..72 x 21..87 in 108)
    u = S / 108.0
    body = [36 * u, 21 * u, 72 * u, 87 * u]
    rounded(d, body, 8 * u, white)
    # screen cutout
    cut = [43 * u, 28 * u, 65 * u, 75 * u]
    rounded(d, cut, 2.2 * u, (14, 143, 114))
    # cast glyph inside the screen
    gx, gy = 45.0 * u, 41.0 * u
    gw = 18.0 * u
    w = max(2, int(1.7 * u))
    # TV outline (top/right/bottom + left upper portion)
    x0, y0, x1, y1 = gx, gy, gx + gw, gy + gw * 0.82
    d.line([(x0 + gw * 0.32, y0), (x1, y0), (x1, y1), (x0 + gw * 0.36, y1)], fill=white, width=w, joint="curve")
    # cast dot + two arcs
    dot = gw * 0.09
    d.ellipse([x0, y1 - 2 * dot, x0 + 2 * dot, y1], fill=white)
    arc_stroke(d, (x0, y1), gw * 0.30, 270, 360, w, white)
    arc_stroke(d, (x0, y1), gw * 0.56, 270, 360, w, white)
    # home indicator
    rounded(d, [50.5 * u, 80.5 * u, 57.5 * u, 83.5 * u], 1.5 * u, (14, 143, 114))
    return img


def main():
    base = make_icon()
    sizes = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
    for dens, px in sizes.items():
        out = os.path.join(RES, f"mipmap-{dens}")
        os.makedirs(out, exist_ok=True)
        base.resize((px, px), Image.LANCZOS).save(os.path.join(out, "ic_launcher.png"))
        print("wrote", out)


if __name__ == "__main__":
    main()