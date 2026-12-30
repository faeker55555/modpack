#!/usr/bin/env python3
"""s-0538: share of stray pixels in a picture: pixels that differ from ALL four neighbours by more than 6 of 255 in some channel while their left and right (or upper and lower)
neighbours agree with each other. Texel art has practically none (a texel is many pixels wide up close); z-fighting has thousands. usage: purity.py IMG x y w h"""
import subprocess
import sys

img, x, y, w, h = sys.argv[1], *map(int, sys.argv[2:6])
raw = subprocess.run(["convert", img, "-crop", f"{w}x{h}+{x}+{y}", "+repage", "-depth", "8", "rgb:-"], capture_output=True, check=True).stdout
px = lambda i, j: raw[3 * (j * w + i):3 * (j * w + i) + 3]
far = lambda a, b: max(abs(p - q) for p, q in zip(a, b)) > 6
n = 0
for j in range(1, h - 1):
    for i in range(1, w - 1):
        c = px(i, j)
        l, r, u, d = px(i - 1, j), px(i + 1, j), px(i, j - 1), px(i, j + 1)
        if far(c, l) and far(c, r) and far(c, u) and far(c, d) and (not far(l, r) or not far(u, d)):
            n += 1
print(f"{img} {w}x{h}+{x}+{y}: {n} stray pixels = {100 * n / ((w - 2) * (h - 2)):.3f} %")
