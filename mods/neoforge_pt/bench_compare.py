#!/usr/bin/env python3
"""Image error of bench.sh runs against a high-sample reference run, plus GPU time.
   bench_compare.py REF_DIR RUN_DIR...   (PSNR in dB over the saved PNGs, higher is closer; frame 0 skipped)"""
import csv, glob, os, sys
import numpy as np
from PIL import Image

def gpu(d):
    return np.mean([np.mean([float(r["gpu_ms"]) for r in list(csv.DictReader(open(f)))[10:]]) for f in sorted(glob.glob(d + "/*/sequence_bench.csv"))])

ref = sys.argv[1]
for run in sys.argv[2:]:
    per = []
    for cap in sorted(os.listdir(run)):
        if not os.path.isdir(f"{run}/{cap}"):
            continue
        mse = [np.mean((np.asarray(Image.open(f), np.float32) - np.asarray(Image.open(f.replace(run, ref, 1)), np.float32)) ** 2)
               for f in sorted(glob.glob(f"{run}/{cap}/frame_*.png"))[1:]]
        per.append(10 * np.log10(255 ** 2 / np.mean(mse)))
    print(f"{os.path.basename(run):14} gpu {gpu(run):6.2f} ms   psnr " + " ".join(f"{x:5.2f}" for x in per) + f"   mean {np.mean(per):5.2f} dB")
