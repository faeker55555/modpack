#!/usr/bin/env python3
"""Heatmaps and a table from travcost output.  plot.py OUT_DIR NAME...  (NAME.raw / NAME.txt in OUT_DIR)"""
import sys
import numpy as np
from PIL import Image, ImageDraw, ImageFont

TYPES = ["primary", "sun_shadow", "lamp_shadow_old", "lamp_shadow_ris", "bounce"]
METRICS = [("box tests", 0), ("triangle tests", 1), ("alpha candidates", 2)]
d = sys.argv[1]
names = sys.argv[2:]
font = ImageFont.load_default(size=18)
data = {}
for n in names:
    head = open(f"{d}/{n}.txt").read().split("\n")
    W, H = int(head[0].split()[1]), int(head[0].split()[2])
    a = np.fromfile(f"{d}/{n}.raw", np.float32)
    data[n] = (a[:15 * W * H].reshape(5, 3, H, W), a[15 * W * H:].reshape(H, W), head)
# one colour scale per metric over all frames and ray types, so every picture is comparable
vmax = [max(np.percentile(c[:, m][c[:, m] >= 0], 99.0) for c, _, _ in data.values()) for m in range(3)]
stops = np.array([[0, 0, 40], [0, 90, 255], [0, 220, 130], [255, 230, 0], [255, 40, 0], [255, 255, 255]], np.float32)


def colour(v, top):
    x = np.clip(v / max(top, 1), 0, 1) * (len(stops) - 1)
    i = np.minimum(x.astype(int), len(stops) - 2)
    f = (x - i)[..., None]
    rgb = stops[i] * (1 - f) + stops[i + 1] * f
    rgb[v < 0] = (45, 45, 45)
    return Image.fromarray(rgb.astype(np.uint8))


rows = ["| frame | ray type | rays | hit/occluded | box mean / p99 | tri mean / p99 | alpha cand. mean | share of box+tri work |",
        "|---|---|---|---|---|---|---|---|"]
for n, (c, prev, head) in data.items():
    H, W = prev.shape
    cw, ch, lab = W // 2, H // 2, 26
    sheet = Image.new("RGB", (cw * 3, (ch + lab) * 6), (0, 0, 0))
    g = ImageDraw.Draw(sheet)
    g.text((6, 4), f"{n}: {head[0]}", font=font, fill=(255, 255, 255))
    sheet.paste(Image.fromarray((np.clip(prev, 0, 1) * 255).astype(np.uint8)).resize((cw, ch)), (0, lab))
    for m, (mn, _) in enumerate(METRICS):
        if m:
            g.text((cw * m + 6, lab + 30 * m), f"{mn}: 0 (dark blue) .. {vmax[m]:.0f}+ (white)", font=font, fill=(255, 255, 255))
        else:
            g.text((cw + 6, lab), f"{mn}: 0 (dark blue) .. {vmax[m]:.0f}+ (white)", font=font, fill=(255, 255, 255))
    tot = {t: sum(np.where(c[i, m] >= 0, c[i, m], 0).sum() for m in (0, 1)) for i, t in enumerate(TYPES)}
    # the two lamp strategies are alternatives: the frame share counts only one of them
    base = sum(v for t, v in tot.items() if t != "lamp_shadow_old")
    for i, t in enumerate(TYPES):
        y = (ch + lab) * (i + 1)
        for m, (mn, _) in enumerate(METRICS):
            g.text((cw * m + 6, y + 4), f"{t} - {mn}", font=font, fill=(255, 255, 255))
            sheet.paste(colour(c[i, m], vmax[m]).resize((cw, ch), Image.NEAREST), (cw * m, y + lab))
        _, _, rays, _, hit = head[i + 1].split()
        v = [c[i, m][c[i, m] >= 0] for m in range(3)]
        if len(v[0]):
            rows.append(f"| {n} | {t} | {int(rays):,} | {100 * int(hit) / max(int(rays), 1):.0f}% | {v[0].mean():.0f} / {np.percentile(v[0], 99):.0f} | "
                        f"{v[1].mean():.1f} / {np.percentile(v[1], 99):.0f} | {v[2].mean():.2f} | "
                        + ("(alternative)" if t == "lamp_shadow_old" else f"{100 * tot[t] / base:.0f}%") + " |")
    sheet.save(f"{d}/{n}.png")
open(f"{d}/TABLE.md", "w").write("\n".join(rows) + "\n")
print("\n".join(rows))
