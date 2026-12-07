#!/usr/bin/env python3
"""Original 'silk' wallpaper: flowing folded ribbons in warm neutrals (procedural, 2560x1600)."""
import sys, numpy as np
from PIL import Image, ImageFilter
out = sys.argv[1]
dark = len(sys.argv) > 2 and sys.argv[2] == "dark"
W, H = 2560, 1600
y, x = np.mgrid[0:H, 0:W].astype(np.float32)
u, v = x / W, y / H

def curve(base, amp, freq, phase):
    return base + amp * np.sin(v * freq + phase) + 0.45 * amp * np.sin(v * freq * 1.9 + phase * 0.6) + 0.18 * (v - 0.5)

# ribbon edges, left to right (they sweep diagonally like folded fabric)
edges = [curve(b, a, f, p) + 0.55 * (0.5 - v) * s for (b, a, f, p, s) in [
    (-0.10, 0.08, 3.0, 0.4, 1.0), (0.14, 0.10, 2.6, 1.3, 1.1), (0.40, 0.12, 2.3, 2.2, 1.2),
    (0.64, 0.10, 2.8, 3.1, 1.0), (0.86, 0.09, 3.2, 0.9, 0.9), (1.20, 0.08, 2.5, 2.0, 0.8)]]
edges = [edges[0] - 0.40] + edges + [edges[-1] + 0.40]  # ribbons that fill the corners
if dark:
    pal = [(0.16, 0.16, 0.19), (0.30, 0.29, 0.33), (0.22, 0.22, 0.27), (0.36, 0.33, 0.36), (0.19, 0.19, 0.24)]
else:
    pal = [(0.86, 0.80, 0.72), (0.74, 0.71, 0.70), (0.92, 0.89, 0.84), (0.69, 0.66, 0.70), (0.83, 0.78, 0.71)]
img = np.zeros((H, W, 3), np.float32)
for i in range(len(edges) - 1):
    a, b = edges[i], edges[i + 1]
    t = np.clip((u - a) / np.maximum(b - a, 1e-3), 0, 1)
    inside = ((u >= a) & (u < b))[..., None]
    col = np.array(pal[i % len(pal)])
    # fold shading: bright crest a third of the way in, falling into shadow at the far edge
    shade = 0.80 + 0.30 * np.maximum(np.sin(np.pi * np.clip(t * 1.25, 0, 1)), 0) ** 1.5 - 0.22 * t ** 3
    shade = shade[..., None]
    # contact shadow cast onto this ribbon by the previous one
    cast = (1 - 0.30 * np.exp(-((u - a) * W) / 55.0))[..., None]
    img = np.where(inside, col * shade * cast, img)
glow = np.exp(-(((u - 0.62) / 0.35) ** 2 + ((v - 0.30) / 0.30) ** 2))[..., None]
img = img + glow * (0.06 if not dark else 0.04)
img = np.clip(img + (np.random.default_rng(3).random((H, W, 1)) - 0.5) / 255 * 2, 0, 1)
Image.fromarray((img * 255).astype(np.uint8)).filter(ImageFilter.GaussianBlur(2.0)).save(out, quality=90, optimize=True, progressive=True)
print("wrote", out)
