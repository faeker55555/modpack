#!/usr/bin/env python3
"""s-0538: table from a TexelRT live log. Groups the 'TexelRT perf' lines by the AUTOTEST label ('--- NAME ...') they follow.
usage: perf_table.py LOG [--drop HH:MM:SS-HH:MM:SS]   (local time; lines inside that window are left out, e.g. because a build ran)"""
import re
import sys

log = sys.argv[1]
drop = None
if "--drop" in sys.argv:
    drop = sys.argv[sys.argv.index("--drop") + 1].split("-")
label, rows, order = None, {}, []
for line in open(log, errors="replace"):
    t = re.match(r"\[(\d\d:\d\d:\d\d)\]", line)
    m = re.search(r"AUTOTEST (.*)", line)
    if m:
        s = m.group(1)
        if s.startswith("--- "):
            label = s[4:].strip()
            rows[label] = []
            order.append((label, t.group(1)))
        elif s.startswith(("shot", "vista", "fx", "hud", "travel", "done")):
            label = None if not s.startswith("hud") else label
        if s.startswith(("vista", "done", "error", "TIMEOUT")):
            print(" ", t.group(1), s[:150])
        continue
    m = re.search(r"TexelRT perf: (\S+) .*?game ([\d.]+) ms avg \(max ([\d.]+)\).*?prep ([\d.]+) wait ([\d.]+) present ([\d.]+).*?gpu ([\d.]+) = AS ([\d.]+) primary ([\d.]+) trace ([\d.]+) resolve ([\d.]+) \| sections (\d+) tris (\d+)", line)
    if m and label and not (drop and drop[0] <= t.group(1) <= drop[1]):
        rows[label].append([float(x) for x in m.groups()[1:]])
for name, at in order:
    v = rows[name][1:]            # the first line still averages over the switch
    if not v:
        print(f"{at} {name[:58]:58s} no clean lines")
        continue
    n = len(v)
    a = [sum(c) / n for c in zip(*v)]
    print(f"{at} {name[:58]:58s} n={n} game {a[0]:5.2f} ms {1000 / a[0]:4.0f} fps, worst {max(r[1] for r in v):5.1f} | present {a[4]:.2f} | gpu {a[5]:5.2f} = primary {a[7]:.2f} trace {a[8]:.2f} resolve {a[9]:.2f}")
