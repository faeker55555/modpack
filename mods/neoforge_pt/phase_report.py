#!/usr/bin/env python3
"""Per-phase report of one live run: frame times, fps, GPU time and the spike metric, weighted by frames.
usage: python3 phase_report.py [client.log]        (default: run_logs/latest.log)"""
import re, sys
path = sys.argv[1] if len(sys.argv) > 1 else "run_logs/latest.log"
phases, lab = [], "(before the first label)"
cur = {"label": lab, "rows": []}
phases.append(cur)
for line in open(path, errors="replace"):
    m = re.search(r"AUTOTEST --- (.*)", line)
    if m:
        cur = {"label": m.group(1).strip(), "rows": []}
        phases.append(cur)
        continue
    if "AUTOTEST shot" in line or "AUTOTEST travel" in line:
        cur = {"label": cur["label"] + " (travel)", "rows": []}
        phases.append(cur)
        continue
    if "TexelRT perf:" not in line:
        continue
    res = re.search(r"perf: (\d+x\d+)", line)
    game = re.search(r"game ([\d.]+) ms avg \(max ([\d.]+)\)", line)
    pct = re.search(r"game p50 ([\d.]+) p95 ([\d.]+) p99 ([\d.]+) of (\d+)", line)
    gpu = re.search(r"gpu ([\d.]+) = ", line)
    sp = re.search(r"spikes ([\d.]+)/Mpx flash ([\d.]+)/Mpx excess ([\d.]+) worst ([\d.]+) stable ([\d.]+)/Mpx", line)
    if not game:
        continue
    cur["rows"].append(dict(
        res=res.group(1) if res else "?", avg=float(game.group(1)), worst=float(game.group(2)),
        p50=float(pct.group(1)) if pct else 0, p95=float(pct.group(2)) if pct else 0, p99=float(pct.group(3)) if pct else 0,
        n=int(pct.group(4)) if pct else 1, gpu=float(gpu.group(1)) if gpu else 0,
        spikes=float(sp.group(1)) if sp else 0, flash=float(sp.group(2)) if sp else 0,
        excess=float(sp.group(3)) if sp else 0, sworst=float(sp.group(4)) if sp else 0, stable=float(sp.group(5)) if sp else 0))
print("phase                                  res        frames   avg   p50   p95   p99  worst   gpu | spikes/Mpx flash/Mpx  excess  max  stable/Mpx")
for p in phases:
    r = p["rows"]
    if not r:
        continue
    n = sum(x["n"] for x in r) or 1
    w = lambda k: sum(x[k] * x["n"] for x in r) / n
    print("%-36s %-10s %6d %5.1f %5.1f %5.1f %5.1f %6.1f %5.2f | %11.2f %10.2f %7.2f %4.2f %11.1f" % (
        p["label"][:36], r[-1]["res"], n, w("avg"), w("p50"), w("p95"), w("p99"), max(x["worst"] for x in r), w("gpu"),
        w("spikes"), w("flash"), w("excess"), max(x["sworst"] for x in r), w("stable")))
print("\nspikes = texels clearly brighter than all eight neighbours (a stray strong illumination); flash = of those, dark one frame ago;")
print("excess = how far over the neighbourhood they are (0..1); stable = texels that stay bright (real lamps): the same picture with more stable")
print("texels is not noisier. Numbers are per megapixel of the traced picture, sampled every 4th frame (FrameMetrics).")
