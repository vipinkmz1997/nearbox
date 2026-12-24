#!/usr/bin/env python3
"""Draws the Nearbox mark: two devices (dots) joined by a beam (arc) on a blue-violet tile."""
import sys, os
from PIL import Image, ImageDraw, ImageFilter

def mark(size, tile=True):
    S = size * 4
    img = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    if tile:
        grad = Image.new("RGBA", (S, S))
        top, bot = (99, 102, 241), (14, 165, 233)
        px = grad.load()
        for y in range(S):
            for x in range(S):
                t = (x + y) / (2 * S)
                px[x, y] = tuple(int(top[i] + (bot[i] - top[i]) * t) for i in range(3)) + (255,)
        mask = Image.new("L", (S, S), 0)
        ImageDraw.Draw(mask).rounded_rectangle([0, 0, S - 1, S - 1], radius=int(S * 0.23), fill=255)
        img.paste(grad, (0, 0), mask)
    d = ImageDraw.Draw(img)
    cx, cy = S * 0.5, S * 0.60
    # inner beam: joins the two devices
    r = S * 0.215
    w = int(S * 0.07)
    d.arc([cx - r, cy - r, cx + r, cy + r], start=180, end=360, fill=(255, 255, 255, 255), width=w)
    # outer wave
    r3 = S * 0.33
    d.arc([cx - r3, cy - r3, cx + r3, cy + r3], start=212, end=328, fill=(255, 255, 255, 150), width=int(S * 0.045))
    # the two devices
    rd = S * 0.072
    for x in (cx - r + w / 2, cx + r - w / 2):
        d.ellipse([x - rd, cy - rd, x + rd, cy + rd], fill=(255, 255, 255, 255))
    return img.resize((size, size), Image.LANCZOS)

out = sys.argv[1]
os.makedirs(out, exist_ok=True)
big = mark(512)
big.save(os.path.join(out, "icon.png"))
mark(32).save(os.path.join(out, "32x32.png"))
mark(128).save(os.path.join(out, "128x128.png"))
mark(256).save(os.path.join(out, "128x128@2x.png"))
mark(256).save(os.path.join(out, "icon.ico"), sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)])
mark(64, tile=False).save(os.path.join(out, "tray.png"))
print("icons written to", out)
