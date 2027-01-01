#!/usr/bin/env bash
# Replay every temporal capture (*.rtseq, F6 in game) with SequenceBench and print one table.
#   ./bench.sh CAPTURE_DIR OUT_DIR [pngEvery=60]
# Extra JVM flags (A/B switches) go in JAVA_OPTS, shader defines in GLSLC_FLAGS.
set -euo pipefail
src=$(realpath "$1"); mkdir -p "$2"; out=$(realpath "$2"); png=${3:-60}
cd "$(dirname "$0")"
for f in "$src"/*.rtseq; do
  n=$(basename "$f" .rtseq)
  HARNESS_MAIN=SequenceBench JAVA_OPTS="${JAVA_OPTS:--Xmx4g -XX:MaxDirectMemorySize=4g}" bash harness.sh "$out/$n" "$f" "$png" > "$out/$n.log" 2>&1 || { tail -30 "$out/$n.log"; exit 1; }
done
python3 - "$out" <<'PY'
import csv, glob, os, sys
print(f"{'capture':28} {'frames':>6} {'res':>10} {'gpu mean':>9} {'p50':>6} {'p95':>6} {'p99':>6} {'gpu fps':>8} {'live p50':>9}")
tot = []; stages = ("as_ms", "primary_ms", "trace_ms", "resolve_ms")
for f in sorted(glob.glob(sys.argv[1] + "/*/sequence_bench.csv")):
    r = list(csv.DictReader(open(f)))[10:]
    g = sorted(float(x["gpu_ms"]) for x in r); l = sorted(float(x["recorded_dt_ms"]) for x in r)
    m = sum(g) / len(g); tot.append(m); q = lambda v, p: v[int(len(v) * p)]
    print(f"{os.path.basename(os.path.dirname(f)):28} {len(r):6} {r[-1]['width']+'x'+r[-1]['height']:>10} {m:9.2f} {q(g,.5):6.2f} {q(g,.95):6.2f} {q(g,.99):6.2f} {1000/m:8.1f} {q(l,.5):9.2f}   " + " ".join(f"{k[:-3]} {sum(float(x[k]) for x in r)/len(r):5.2f}" for k in stages))
print(f"mean of captures: gpu {sum(tot)/len(tot):.3f} ms")
PY
