#!/usr/bin/env python3
"""Generates the original artwork shipped in the APK: desktop wallpaper, menu icon, launcher icon."""
import sys, os
import numpy as np
from PIL import Image, ImageFilter

out = sys.argv[1] if len(sys.argv) > 1 else "app/src/main/assets/linux"
os.makedirs(out, exist_ok=True)

# Wallpaper: layered soft waves over a dusk gradient (original artwork, 2560x1600)
W, H = 2560, 1600
y, x = np.mgrid[0:H, 0:W].astype(np.float32)
u, v = x / W, y / H
top = np.array([0.10, 0.16, 0.42]); mid = np.array([0.47, 0.30, 0.66]); bot = np.array([0.98, 0.56, 0.45])
t = v[..., None]
img = np.where(t < 0.55, top + (mid - top) * (t / 0.55), mid + (bot - mid) * ((t - 0.55) / 0.45))
def wave(base, amp, freq, phase, color, alpha, soft):
    global img
    curve = base + amp * np.sin(u * freq + phase) + 0.35 * amp * np.sin(u * freq * 2.3 + phase * 1.7)
    d = (v - curve) / soft
    m = np.clip(0.5 + d, 0, 1)[..., None] * alpha
    img = img * (1 - m) + np.array(color) * m
wave(0.52, 0.06, 5.0, 0.4, [0.36, 0.22, 0.62], 0.55, 0.020)
wave(0.62, 0.05, 4.2, 2.1, [0.62, 0.30, 0.62], 0.55, 0.018)
wave(0.72, 0.045, 3.6, 4.0, [0.90, 0.42, 0.52], 0.60, 0.016)
wave(0.83, 0.04, 3.1, 1.2, [0.99, 0.62, 0.46], 0.70, 0.014)
glow = np.exp(-(((u - 0.72) / 0.25) ** 2 + ((v - 0.25) / 0.2) ** 2))[..., None]
img = img + glow * np.array([0.18, 0.12, 0.20])
noise = (np.random.default_rng(7).random((H, W, 1)) - 0.5) / 255.0 * 2
img = np.clip(img + noise, 0, 1)
Image.fromarray((img * 255).astype(np.uint8)).filter(ImageFilter.GaussianBlur(1.2)).convert("RGB").save(
    os.path.join(out, "wallpaper.jpg"), quality=90, optimize=True, progressive=True)

# Menu button icon: rounded square with a 3x3 app grid (original, monochrome-friendly)
dots = "".join(f'<circle cx="{5 + i * 7}" cy="{5 + j * 7}" r="2.2"/>' for i in range(3) for j in range(3))
open(os.path.join(out, "menu-icon.svg"), "w").write(
    f'<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24">'
    f'<g fill="#3a3a3c">{dots}</g></svg>\n')
print("assets written to", out)
