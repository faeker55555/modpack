> **SUPERSEDED (s-0455).** The voxel-hull LOD code described here was removed from the mod at Artem's request. `VoxelLod.java`, the `RtRenderer` hooks and the CPU test are deleted; `RtRenderer.java` is restored from `RtRenderer.java.bak_s0451`. This document is kept as an experiment record only.

# Voxel-aware and LOD-aware acceleration in TexelRT — plan, experiment, measurements (s-0451)

Deliverable for: "plan voxel-aware and LOD-aware acceleration in TexelRT, test an implementation of it, measure speed."
Status 2026-12-18: one design (voxel-hull far LOD, option A below) is implemented behind system properties, **off by
default**, compiled and CPU-tested, and measured with CaptureBench on all 20 real captures at 960x540 on the RTX 3060.
A live-client autotest was added afterwards (s-0453, section 10). No default behaviour changed. Logs and scripts: `/home/artem/jev_gpu/neoforge_pt/run_s0451/`.

## 1. Result in one paragraph

The existing acceleration structure is Vulkan KHR hardware ray tracing: a BLAS per 16^3 section (full block geometry),
one entity BLAS rebuilt per frame, one camera-relative TLAS rebuilt per frame. Its build/top-level work is only
**3.0 % of GPU frame time** on the real captures (AS-build), while the path-tracing pass is **57.5 %** and the resolve
pass 27.8 %. I built a voxel-aware far-LOD: each section gets an extra coarse BLAS built from a voxel occupancy of its
triangles, and `writeInstances` swaps a section's instance to that hull BLAS beyond a camera-distance threshold. In a
6-pass × 20-scene interleaved A/B/A/B/A/B (CaptureBench `-Dcapbench.quick=true`, 960x540, warm 12 / measure 48):

* **d = 32 blocks, cell 4:** GPU 4.190 → 4.219 ms mean (**+0.7 %**, no gain; median −0.012 ms), while the rendered
  image already drops to **27.5 dB PSNR** (median; 6.9 % of pixels differ by > 8/255).
* **d = 8 blocks, cell 4:** GPU 4.190 → 3.626 ms mean (**−13.5 %**, median −0.475 ms, 14/20 scenes faster), but the
  image is destroyed: **14.7 dB PSNR** median, 63.2 % of pixels differ, and several scenes get slower instead.
  These are the numbers after the camera-section guard (section 6.1); the first pass without the guard produced
  black frames whenever the camera's own section was hulled.
* Finer hulls are gentle on the image but buy nothing; coarser cells or nearer thresholds buy a tenth to a fifth of
  the frame only by replacing visible surfaces with blocky voxel shells.

**Verdict: geometric BVH LOD is not the lever for TexelRT.** Keep the implementation behind `-Dtexelrt.voxelLod`
as a measured experiment, do not expose it in the UI, and spend trace-cost effort on sampling / texel-level LOD /
light reuse instead. Section 8 lists what geometric LOD would still be good for (shadow-only far TLAS, memory) and
which parts were deliberately not implemented because option A's numbers cap their value.

## 2. Baseline facts, measured first

CaptureBench (`-Dcapbench.quick=true`, static view per capture) on the 20 `.rtcap` files in
`/home/artem/.var/app/ch.tlaun.TL/data/game/texelrt/captures`, RTX 3060, 960x540, default 2^21-texel cache:

* Mean frame over the 20 scenes: **4.190 ms GPU** (wall 5.4 ms). Slowest scene 15.46 ms, fastest 1.67 ms.
* Pass shares (mean of per-scene shares): **AS-build 3.0 % | primary 11.6 % | trace 57.5 % | resolve 27.8 %**.
* Example scene `scene-20261215-141347`: 633 sections, 740,350 triangles (67.8 MB of vertices); upload + BLAS
  builds 0.4 s; frame 5.56 ms: AS 0.11 | primary 0.53 | trace 3.98 | resolve 0.96 ms.
* Run-to-run noise (A1 vs A2, same binary, same scene): GPU |Δ| **median 0.025 ms, max 2.07 ms** (two scenes are
  bimodal); image PSNR **median 46.4 dB** (range 32.1–67.7 dB) from path-tracing randomness. Treat differences
  below ~0.1 ms per scene and below ~45 dB as noise.
* TexelRT's `rt.bvh.rs` (Rust helper) is a CPU-only BVH for packing/validation; RT cores traverse only the driver-built
  BLAS/TLAS (m-0477). The older TexelPT shader pack has its own GPU BVHs, unrelated to this renderer.

Consequence: work on BLAS/TLAS building or instance count (compaction, merging, async builds, skipping TLAS rebuilds)
is bounded by the 3 % AS-build share of the frame; work on **what gets traversed** is bounded by the trace pass. That
is the basis for the options below.

## 3. Options considered

| # | Option | Attacks | Ceiling from the baseline | State |
|---|---|---|---|---|
| A | Voxel occupancy hull per section (LOD1), chosen per instance by camera distance | triangles traversed in far sections | far share of the trace pass | **implemented, tested, measured** |
| B | Coarser hull for farther sections (LOD2: 8-block cells) | same, more aggressively | same pass, larger visual cost | measured (cell 8 in appendix; large image loss) |
| C | Merge far sections / voxel tiles into one exact HLOD BLAS | TLAS instances, TLAS build, BLAS count | **≤ 3 % of the frame** (AS-build share); VRAM/upload win only | not implemented: capped by measurement |
| D | Separate far TLAS with hulls for shadow rays only; camera rays keep full geometry | far shadow-traversal cost without changing the visible image | at most the A gain (−13.5 % at d=8/hull-everywhere); smaller at tolerable thresholds | plan only |
| E | BLAS compaction (`ALLOW_COMPACTION`), async builds, update instead of rebuild | upload stalls, VRAM; ≤3 % frame | upload time and memory only; no trace gain | plan only (t-0185) |
| F | Sampling / texel-level LOD / light reuse (ReSTIR-style) | cost inside `pass_trace` where the 57.5 % sits | the actual lever | recommendation; see `docs/SAMPLER_RESEARCH.md` (TexelAS exists already) |

## 4. Design of A, as implemented

**Voxel occupancy.** A section (16^3 blocks, section-local coordinates 0..16) is split into n^3 voxel cells,
cell = 2, 4 or 8 blocks. Every source triangle (opaque and cutout) marks cells:
* For the two axes other than the triangle's dominant normal axis, an exact 2D separating-axis test between the
  projected triangle and the cell rectangle decides whether a column is overlapped (closed sets: a triangle that
  only touches a column edge may mark both neighbouring columns; conservative).
* Along the dominant axis the cells of the triangle's AABB are marked. Half-open voxel grid, with one special
  rule: a surface lying exactly on a cell plane belongs to the cells **behind** it, i.e. opposite the vertex-order
  outward normal. So an axis-aligned floor at y=64 with normal +y claims cell [60,64), not both [60,64) and
  [64,68); a hull never grows in front of a grid-aligned visible surface because of the marking itself.

**Hull proxy.** The boundary of the occupied cells: one quad (two triangles, outward CCW winding, geometric normal
checked against the cell direction) per exposed cell face, i.e. per cell side whose neighbour is empty or outside
the section. For sections thinner than two cells this is a solid block of cells; for thicker ones it is a
one-cell-thick voxel **shell** (outer surface plus an inner cavity surface), because only cells touched by source
triangles are occupied. Each cell takes u, v, tint and the 4-bit emission from the first source triangle that
marked it; every other vertex field is cleared (info = emission only, so opaque / two-sided / no cutout / no
water / no entity / static, anim id 0), position from the cell, two triangles per quad, 32-byte TexelRT vertex.

**Selection.** In `writeInstances`, a section uses its hull when `lodTris > 0` and the squared distance from the
camera to the section centre exceeds `lodDistance^2`; the instance then points at the hull BLAS, the section-info
table at the hull vertex buffer with the hull triangle counts, and the instance is flagged FORCE_OPAQUE. The
section that contains the camera position is never hulled (`camInside` in `writeInstances`): otherwise the camera
can sit inside its own voxel hull and render black. This was found by inspecting the d=8 images of the first C
pass (mean brightness 3–5 of 255 on several scenes) and fixed before the reported C numbers were produced. Otherwise
the original full BLAS is used. Instance transforms, masks, ordering and entity instances are unchanged.
Light lists are still extracted from the full geometry, so emissive blocks in LOD sections keep contributing to
NEE/light sampling. **No shader was changed**: hull triangles are ordinary section triangles to `pass_trace`,
`pass_resolve` and their helper functions.

**Guards.** A hull is built only if it has at most 8192 triangles and `fullTris >= lodMinRatio * hullTris`
(default ratio 4, so a hull must actually reduce geometry). Sections flagged `hasWater` (water or translucent
glass) never get a hull, keeping the water optical path intact. Building a hull costs one extra transfer + BLAS
build in `putSection` (upload time for the example scene rose from 0.4 s to ~0.7-0.8 s with hulls for 190-262
sections). Hulls are destroyed with the section and in `close()`.

**Switches (system properties, default off):** `-Dtexelrt.voxelLod=true`, `-Dtexelrt.lodCell=2|4|8` (default 4),
`-Dtexelrt.lodDistance=<blocks>` (default 64; camera to section centre), `-Dtexelrt.lodMinRatio=<n>` (default 4),
`-Dtexelrt.lodStats=true` (prints used/total hull instances and hull triangles for the first frames).

**Files.** New `src/main/java/dev/texelrt/vk/VoxelLod.java` (occupancy + hull builder, no Vulkan dependency).
Patched `src/main/java/dev/texelrt/vk/RtRenderer.java` (backup: `RtRenderer.java.bak_s0451`): switches and build
counters, `Section.lodBuf / lodBlas / lodBlasAddr / lodTris`, `buildLodBlas(...)` called at the end of
`putSection`, the per-instance switch in `writeInstances`, cleanup in `removeSection`/`close`, `lodBuilt*()` getters.

## 5. Verification

* `harness.sh`'s `javac` compiles all vk/geom/scene/harness sources with the new class and renderer (exit 0).
* CPU test `run_s0451/VoxelLodTest.java` (run: `java -cp build_h/classes:run_s0451/test_classes dev.texelrt.vk.VoxelLodTest`),
  **all checks pass** (`VOXELLODTEST OK`):
  - fixture: a 12-triangle box [4,12]^3 is an outward, closed surface (signed volume 512);
  - box [4,12]^3, cell 4: hull = 2×2×2 cells, 48 triangles, bounds stay [4,12], closed and consistently oriented
    (every directed edge once, reverse once), signed volume 512; uv/tint kept, emission nibble 3 only, anim 0;
  - box [4,12]^3, cell 2: hull is a one-cell shell around the 2×2×2-cell cavity, 240 triangles (outer 192 + inner
    48), closed, signed volume 448 (= 512 − 4^3);
  - box [4,12]^3, cell 8: not aligned to the 8-block grid, snaps to [0,16]^3 (48 triangles, volume 4096);
  - triangle cap: a 48-triangle hull is refused at `maxTris=46`, accepted at 48;
  - a wall exactly on the cell plane z=8 with +z normal: one cell layer z∈[4,8], 32-triangle slab, closed,
    volume 256;
  - a floor at y=5 inside a cell: hull slab y∈[4,8] — the documented snapping: the hull's top sits 3 blocks above
    the real floor at cell 4 (7 blocks at cell 8);
  - empty source, cell size not dividing 16 → null.
* GPU: every run compiled the scene set, uploaded and built all sections (base and hull BLAS), rendered the static
  and moving views, wrote one PNG per capture and a CSV, and exited 0, with zero exceptions in the logs. The A/B
  has 6 variants × 20 captures; after the camera-section guard only the two C variants were re-run (`ab3`), so the
  reported data are **120 completed scene runs**: A1, A2, B1, B2 from `ab2` and C1, C2 from `ab3`. The first,
  unguarded C runs remain in `ab2` for the record but are not part of the results. All base runs (switch off) used
  the unmodified code path.

## 6. Measurements (final implementation)

### 6.1 Multi-capture interleaved A/B/A/B/A/B

One process per variant and pass; source list = all 20 real captures, same order; 960x540;
`JAVA_OPTS="-Xmx3g -XX:MaxDirectMemorySize=3g -Dcapbench.quick=true"`, warm 12 / measure 48. Variants:
A = base (no switch), B = `-Dtexelrt.voxelLod=true -Dtexelrt.lodDistance=32 -Dtexelrt.lodCell=4`,
C = `-Dtexelrt.voxelLod=true -Dtexelrt.lodDistance=8 -Dtexelrt.lodCell=4`; order A1 B1 C1 A2 B2 C2. Times are
the static-scene GPU ms printed in each Summary; image error is against the A1 image of that scene (same scene,
same camera), PSNR over all RGB channels, `%px>8` = pixels with a channel difference above 8/255. Logs:
`run_s0451/ab2/*.log` for A and B, `run_s0451/ab3/*.log` for C (the guarded d=8 rerun), images in the matching
`*_out` directories; table generated by `run_s0451/abstats2.py ab3`.

| scene | base ms | d=32 / cell 4 ms | d=8 / cell 4 ms | d=32 vs base | d=8 vs base | PSNR noise dB | PSNR d=32 dB | PSNR d=8 dB | %px>8 d=32 | %px>8 d=8 |
|---|---|---|---|---|---|---|---|---|---|---|
| scene-20261215-141347 | 5.56 | 5.26 | 5.35 | -5.4% | -3.8% | 49.1 | 28.8 | 28.9 | 23.8 | 23.1 |
| scene-20261215-141426 | 5.94 | 4.50 | 3.37 | -24.2% | -43.3% | 57.4 | 12.8 | 11.1 | 65.6 | 93.2 |
| scene-20261215-141534 | 5.67 | 6.22 | 6.97 | +9.9% | +23.0% | 46.3 | 17.7 | 17.7 | 48.4 | 49.2 |
| scene-20261215-141635 | 9.63 | 10.89 | 12.38 | +13.1% | +28.5% | 41.2 | 12.4 | 11.9 | 95.5 | 97.4 |
| scene-20261215-141736 | 2.10 | 2.10 | 1.73 | -0.2% | -17.8% | 46.6 | 42.4 | 16.9 | 0.8 | 84.1 |
| scene-20261216-073538 | 3.08 | 3.07 | 1.68 | -0.3% | -45.5% | 50.8 | 47.1 | 24.4 | 0.4 | 26.2 |
| scene-20261216-074313 | 4.71 | 4.88 | 5.26 | +3.7% | +11.7% | 66.4 | 26.3 | 24.7 | 36.7 | 38.2 |
| scene-20261216-074411 | 1.85 | 1.84 | 1.56 | -0.3% | -15.7% | 61.4 | 24.5 | 13.9 | 2.6 | 66.4 |
| scene-20261216-075831 | 2.19 | 2.21 | 1.46 | +1.1% | -33.0% | 61.9 | 24.5 | 12.1 | 3.8 | 75.7 |
| scene-20261216-081630 | 1.94 | 1.90 | 1.35 | -2.3% | -30.6% | 67.7 | 20.3 | 10.6 | 10.0 | 59.9 |
| scene-20261216-081655 | 1.73 | 1.71 | 1.15 | -0.9% | -33.3% | 57.8 | 42.1 | 10.9 | 0.3 | 97.3 |
| scene-20261216-082037 | 2.72 | 2.65 | 1.42 | -2.8% | -47.6% | 44.9 | 22.9 | 9.4 | 23.3 | 60.1 |
| scene-20261216-084910 | 1.69 | 1.83 | 1.58 | +7.7% | -6.5% | 40.1 | 19.9 | 12.4 | 16.1 | 70.8 |
| scene-20261216-102245 | 1.69 | 1.67 | 1.74 | -1.5% | +2.7% | 32.1 | 31.2 | 22.7 | 17.0 | 39.8 |
| scene-20261216-102514 | 6.39 | 7.10 | 2.48 | +11.1% | -61.1% | 52.0 | 17.4 | 11.9 | 17.0 | 70.3 |
| scene-20261216-102529 | 15.46 | 15.03 | 16.79 | -2.8% | +8.6% | 45.3 | 45.6 | 44.9 | 1.5 | 1.7 |
| scene-20261216-102609 | 1.67 | 1.65 | 1.73 | -0.9% | +3.9% | 43.5 | 45.1 | 44.0 | 0.3 | 0.3 |
| scene-20261216-102624 | 4.37 | 4.36 | 1.65 | -0.3% | -62.4% | 43.7 | 45.4 | 14.8 | 0.2 | 97.6 |
| scene-20261216-102855 | 3.00 | 3.14 | 1.39 | +4.5% | -53.7% | 44.7 | 45.1 | 25.2 | 0.4 | 20.9 |
| scene-20261216-102934 | 2.41 | 2.38 | 1.48 | -1.2% | -38.7% | 40.8 | 40.4 | 14.6 | 0.9 | 91.1 |

Aggregate, 20 scenes:

* GPU mean: base **4.190 ms** | d=32/cell 4 **4.219 ms** | d=8/cell 4 **3.626 ms** (guarded).
* d=32/cell 4 vs base: mean **+0.7 %** (+0.029 ms), median −0.012 ms, range −1.44 .. +1.26 ms; faster in 13/20.
  This is inside the run-to-run noise (base |A1−A2| median 0.025 ms, max 2.07 ms) → **no speed gain**.
* d=8/cell 4 vs base: mean **−13.5 %** (−0.564 ms), median −0.475 ms, range −3.91 .. +2.75 ms; faster in 14/20.
  It is also *slower* on several scenes (worst +2.75 ms, +28.5 %, with an 11.9 dB PSNR image), so the effect is not
  a uniform speedup even ignoring quality.
* Image: base A1 vs A2 noise floor **46.4 dB** median. d=32/cell 4 **27.5 dB** median (min 12.4, max 47.1;
  6.9 % of pixels > 8/255). d=8/cell 4 **14.7 dB** median (min 9.4, max 44.9; 63.2 % of pixels > 8/255).
* Pass shares shift from trace 57.5 % / resolve 27.8 % / primary 11.6 % / AS-build 3.0 % at base to trace 43.2 % /
  resolve 38.2 % / primary 14.6 % / AS-build 4.3 % at d=8: the trace pass shrinks, the others become relatively
  more expensive, and AS-build cost rises slightly with the extra hull BLAS memory traffic.
* Where d=8 is fast it is fast because the image is gone: scene-20261216-102514 6.39 → 2.48 ms (−61.1 %, 11.9 dB),
  scene-20261216-102624 4.37 → 1.65 ms (−62.4 %, 14.8 dB),
  20261216-102855 3.00 → 1.39 ms (−53.7 %, 25.2 dB), 20261215-141426 5.94 → 3.37 ms (−43.3 %, 11.1 dB).
  Scenes whose images survive d=8 are not faster: 20261216-102529 15.46 → 16.79 ms (+8.6 %, 44.9 dB) and
  20261216-102609 1.67 → 1.73 ms (+3.9 %, 44.0 dB) are slower; the scenes with the smallest d=32 damage
  (141736 42.4 dB, 073538 47.1 dB) gain only 0.2–0.3 %. **There is no setting in this design where a real,
  noise-free gain comes with a preserved image.**

### 6.2 What the numbers mean

* The far-LOD idea works in the narrow sense: fewer triangles in the BLAS, fewer hull triangles to traverse, trace
  share drops (57.5 → 43.2 % of the frame at d=8). But the headroom it can reach is only the trace pass, and the
  price is geometric: replacing 16^3 sections with 4- or 8-block voxel shells replaces visible surfaces. Floors and
  ceilings in particular snap to cell tops: a floor at y=5 becomes a solid slab up to y=8 at cell 4, hiding three
  blocks of scene above it. That is why the image collapses before the speed gain becomes interesting.
* With cell 2 (measured in the preliminary sweep, appendix) the hull is visually gentle (44 dB) and produces 68.5k
  hull triangles for 125 hull instances, i.e. essentially no reduction, and no speedup. Geometry LOD and image
  fidelity cross at "no useful LOD".
* AS-build is 3 % of the frame and stays small; merging far sections into HLOD BLASs (C) or rebuilding the TLAS
  only when the camera moves (E) cannot change frame time noticeably. The 57.5 % trace pass is where the next
  work belongs; it is not dominated by BVH traversal of far sections (otherwise the d=8 hulls would have moved
  the frame much more than 13.5 % while also removing most visible geometry).
* The experiment also shows the value of measuring first: the originally planned task (t-0185: BLAS compaction,
  merged far LOD BLAS, TLAS cost) was aimed at the 3 % part.

## 7. Limits and what was not verified

* **Bug found and fixed during the experiment.** The first C pass (before the guard) replaced the camera's own
  section with its hull whenever the camera was more than 8 blocks from that section's centre. On 102514 and
  081630 this produced nearly black frames (mean RGB 3–5 of 255) and a spurious speedup (6.39 → 0.94 ms, 2.9 dB).
  Those numbers are discarded; the reported d=8 numbers use the guard. The guard cannot affect d=32 (a camera is
  at most 13.9 blocks from its section centre), so the A and B results are unchanged.
* **Offline only in s-0451:** the measurements below are CaptureBench. The live-client autotest in section 10
  (s-0453) confirms the code path and the visual cost; it is not a clean speed comparison. No measurement at 1080p/1440p, no VRAM figures, no
  moving-camera end-to-end run besides CaptureBench's `moving` row (not part of this table).
* Hulls are used for **all ray types** of hulled instances (camera/primary, bounce, shadow, water reflections,
  and `pass_resolve` reflection rays). Primary rays on hulled sections see flat voxel-cell colours; cutout alpha
  (leaves, plants, glass panes info bits without water) becomes solid; mip/LOD selection uses the constant uv.
* Materials: one u, v, tint and emission nibble per cell (first marking triangle). No labPBR normal/specular data
  on hull faces; no animation (anim id 0). Emissive **light list** still comes from full geometry, but hull faces
  can hide emitters from bounce rays and change MIS weights.
* No texel-history invalidation when a section flips between hull and full geometry as the camera moves; static
  benchmark views do not exercise this. A moving camera could show stale far texels for a few frames.
* Water/glass sections never get a hull and keep their full cost; the hull is a one-cell shell for thick sections,
  so the reduction depends on how "thin" the geometry is. No attempt was made to fill interior cells or to merge
  cells across sections (C would be needed for a real HLOD).
* No comparison against a radiometric ground truth; image errors are against our own baseline render.
* Not implemented: compaction, async builds, TLAS reuse (E), shadow-only far TLAS (D), merged far BLAS (C).
* GPU lock for s-0451 held only during the measurements; benchmark processes were started detached with
  `nohup setsid` from `/run` because `/bg` returned an empty reply for the first job; all finished (`ABDONE`,
  `SWEEPDONE`), none was stopped, and no other user job was touched.

## 8. Recommendation

1. **Do not ship voxel-hull far-LOD as a default.** Keep the code and switches as an experiment; if it is kept in
   the tree at all, do not expose it in the config screen. The image clearly changes at every setting that saves
   time.
2. **Do not implement C (merged far BLAS) or E (compaction/TLAS cost) for frame time.** AS-build is 3 %; the gain
   is capped. They remain reasonable only for VRAM or upload-time reasons, which were not measured here.
3. **If geometric LOD is wanted, restrict it to shadow rays (option D)** with its own far TLAS, or accept cell 2
   only where it is invisible (d ≥ 32, 44 dB) and expect no speedup. A geometric construction that respects the
   image (flood-fill interiors, merge across sections, keep floors at their exact height) is a different project.
4. **Put the next session on the trace pass:** profile inside `pass_trace` (traversal vs NEE/light sampling vs
   shading vs adaptive-sampler decisions), then texel-level LOD / reservoir reuse (TexelAS, ReSTIR-style light
   reuse) rather than more BVH levels. `docs/SAMPLER_RESEARCH.md` already lays out the sampler direction.
5. Keep CaptureBench's interleaved A/B and the 20-capture set as the standard: single-run deltas below ~5 % are
   inside the noise on several scenes.

## 9. Reproduce

```sh
cd /home/artem/jev_gpu/neoforge_pt
# CPU test of the hull builder (after one harness.sh run has compiled build_h/classes)
javac -d run_s0451/test_classes -cp build_h/classes run_s0451/VoxelLodTest.java
java -cp build_h/classes:run_s0451/test_classes dev.texelrt.vk.VoxelLodTest
# one CaptureBench run with far-LOD (example: all real captures, d=32, cell 4)
C=/home/artem/.var/app/ch.tlaun.TL/data/game/texelrt/captures
SRC=$(ls $C/*.rtcap | sort | tr '\n' ',' | sed 's/,$//')
HARNESS_MAIN=CaptureBench JAVA_OPTS="-Xmx3g -XX:MaxDirectMemorySize=3g -Dcapbench.quick=true \
  -Dtexelrt.voxelLod=true -Dtexelrt.lodDistance=32 -Dtexelrt.lodCell=4 -Dtexelrt.lodStats=true" \
  bash harness.sh 960 540 run_s0451/repro_d32 "$SRC" 12 48
# the whole A/B/A/B/A/B (about 3 minutes) and its statistics
bash run_s0451/ab2.sh
python3 run_s0451/abstats2.py ab2 > run_s0451/ab2_stats.txt
```

## 10. In-game autotest (s-0453, added after the offline report)

The request after the offline report was "no autotest logs, test it ingame". This section runs the real client.

**Setup.** Real dev Minecraft 1.21.1 NeoForge client through `./mcrun.sh start aero autotest/lod_ingame.txt` on
`Xvfb :99 -screen 0 1280x720x24 +extension GLX`: window 1280x720, render distance 8, RTX 3060 through Vulkan, GL
presentation from Mesa llvmpipe. Each run creates a fresh superflat creative world (seed 1234), sets noon and no
weather cycle, puts the player at (8.5, -60, 8.5) looking east (+x), builds a scene with vanilla blocks only, then
switches the RT on. Objects: stone-brick structure and glowstone 5-9 blocks from the camera; stone-brick tower at
x=28..32; oak-leaf arbor at x=40..48; low cobblestone wall at x=56..66; tall stone-brick pillar at x=80..84; far oak
leaf block at x=92..100 - i.e. 5 to 92 blocks away. Script: `autotest/lod_ingame.txt`.

Two runs, one driver (`run_s0451/ingame_ab.sh`, detached, driver log `run_s0451/ingame_driver.log`):

* **base**: no LOD system properties.
* **lod**: `-Dtexelrt.voxelLod=true -Dtexelrt.lodDistance=8 -Dtexelrt.lodCell=4 -Dtexelrt.lodMinRatio=4 -Dtexelrt.lodStats=true`.

The only code change made for this test: the `voxel LOD` stats line now prints for frames 1-2 and every 100th frame
(before, only for the first two frames). `RtRenderer.java` carries that change.

**Logs.** Both runs reach `AUTOTEST done code=0` after `AUTOTEST lod_ingame script end`; each log has 12 AUTOTEST
lines, 5 screenshots and 4 `TexelRT perf` lines.

* base: `run_logs/client_20261218T153408.log`, screenshots `run_logs/autotest_20261218T153408/`; copies under
  `run_s0451/ingame/base_client.log`, `base_autotest.txt`, `base_shots/`.
* lod: `run_logs/client_20261218T153520.log`, screenshots `run_logs/autotest_20261218T153520/`; copies under
  `run_s0451/ingame/lod_client.log`, `lod_autotest.txt`, `lod_shots/`.

Both logs contain the same pre-existing, non-LOD noise at start-up (mixin warnings for optional Iris / JetBrains
classes, narrator `flite` missing) and at exit (`Exception in thread "texelrt-shutdown"
java.lang.IllegalStateException: Rendersystem called from wrong thread` at `GlPresenter.close:125`). It appears
with the LOD off and on and is not caused by it; not investigated here.

**LOD activity in the live client** (`[texelrt] voxel LOD:` lines in the lod log; none in the base log):

| when | instances on a hull | hull triangles |
|---|---|---|
| while the world loads | 0 / 0 | 0 |
| world loading | 5 / 6 | 548 |
| scene placed | 87 / 89 | 8,620 |
| RT on | 146 / 148 | 14,340 |
| RT on, later | 169 / 171 | 16,548 |

So hull BLASs are built at section upload in the real client and 169 of 171 TLAS instances (the far sections; the
camera section is exempt) were rendered from hull geometry at the end of the script.

**Screenshots, 1280x720 whole window** (RT frame is part of the window shot). PSNR of the lod frame against the
base frame of the same view:

* `lod_scene_vanilla` (RT off): 61.1 dB, 0.0 % of pixels differ by > 8/255 - vanilla rendering is essentially
  identical, as it should be.
* `lod_scene_rt_a` / `_b` / `_after` (RT on): **17.4 dB each**, 35.9 / 36.2 / 36.3 % of pixels differ by > 8/255.
  Mean RT-image brightness drops from 139.4-140.2 to 133.4-134.1.

`docs/img/lod_ingame_base_vs_on.jpg` shows the RT frame with the LOD off and on. The near stone-brick structure
(in the camera's own section, full geometry) keeps its detail; the far leaf arbor becomes a flat grey cuboid, the
stone tower loses its top and turns into smooth flat faces, the distant grass floor changes to a grey mosaic and the
far wall becomes a plain slab. This is the same failure mode as the offline captures, now seen in the live client.

**In-game performance is not a clean A/B.** `TexelRT perf` lines while the RT was on, same scene:

| run | internal res | game fps | rt(wall) ms | AS / primary / trace / resolve ms | sections | tris printed |
|---|---|---|---|---|---|---|
| base | 640x360 | 25 | 5.93 | 0.27 / 0.82 / 0.97 / 3.88 | 98 | 101,372 |
| base | 512x288 (0.40) | 23 | 5.20 | 0.88 / 0.55 / 0.75 / 3.03 | 165 | 170,920 |
| base | 512x288 (0.40) | 31 | 5.86 | 1.51 / 1.30 / 1.70 / 1.35 | 172 | 178,088 |
| lod | 640x360 | 23 | 3.65 | 0.23 / 0.92 / 1.13 / 1.37 | 98 | 101,372 |
| lod | 640x360 | 22 | 5.38 | 0.20 / 0.93 / 1.67 / 2.59 | 164 | 169,464 |
| lod | 640x360 | 27 | 0.69 | 0.13 / 0.19 / 0.25 / 0.12 | 172 | 177,656 |

The `tris printed` column is the renderer's full-geometry triangle count; the far geometry actually traversed is
the hull count above. These rows **cannot be compared as an A/B**: after its first heavy sample the base run dropped
its internal resolution to 512x288 (dynamic resolution, `render.dynamicResolution` default true) while the lod run
stayed at 640x360, so the same resolution is not being compared; and the last lod sample (rt 0.69 ms, 27 fps) comes
after ~28 s of a completely static camera with TexelAS converged, unlike the earlier samples. Game fps is 23-31
(base) vs 22-27 (lod), i.e. no visible in-game speedup under these conditions. That fits the offline result: the
hulls lower GPU trace cost somewhat but not enough to raise the frame rate here, and they visibly destroy the far
image. A controlled in-game speed comparison needs dynamic resolution off, a fixed internal resolution, a moving
camera and several repeats; that was not done here.

**Limits of the in-game test.** One window size on Xvfb, a flat creative test world with vanilla blocks only, a
static camera, no Sable sub-levels (profile aero loaded, `subLevelsNear=0`), no entities in the RT scene
(`entityTris 0`), two runs. It confirms the live code path, the logs and the visual cost; it is not a live
performance measurement.

## Appendix — preliminary single-capture sweep (earlier revision, superseded)

Before the A/B above, a threshold/cell sweep was run on one capture (`scene-20261215-141347.rtcap`, 960x540,
warm 16 / measure 60, logs `run_s0451/sweep/`). It used an earlier cell-marking rule that expanded each triangle's
AABB by an epsilon on both sides, so surfaces on cell planes claimed both adjacent cells and hulls were inflated
by up to one extra cell on each aligned side. The final builder avoids that (section 4). The sweep predates the
camera-section guard (section 4) as well; its single d=8 capture (141347, 29.1 dB) was not black, but the same
caveat applies. It is kept only as the record that chose the A/B settings; treat its speed numbers as an upper
bound for those thresholds and its image numbers as optimistic. (Base rerun in that sweep: 5.44 / 5.48 ms, 50.7 dB noise floor.)

| variant (earlier revision) | hull instances | hull tris | GPU ms | PSNR vs base | pixels > 8 |
|---|---|---|---|---|---|
| base | - | - | 5.44 | - | - |
| d=64, cell 4, ratio 4 | 190 / 596 | 26,720 | 5.37 | 33.5 dB | 5.6 % |
| d=32, cell 4, ratio 4 | 252 / 596 | 36,096 | 5.24 | 29.0 dB | 24.1 % |
| d=16, cell 4, ratio 4 | 262 / 596 | 37,476 | 5.21 | 29.1 dB | 23.2 % |
| d=8, cell 4, ratio 4 | 262 / 596 | 37,476 | 5.10 | 29.1 dB | 23.2 % |
| d=32, cell 8, ratio 4 | 320 / 596 | 12,356 | 5.21 | 25.3 dB | 50.0 % |
| d=32, cell 2, ratio 2 | 125 / 596 | 68,540 | 5.50 | 44.2 dB | 0.26 % |

Reading (still valid for the final builder): cell 2 is visually mild but removes almost no triangles (and no
speed); cell 8 is visually catastrophic; cell 4 sits in between with a large image cost. The final A/B confirms
both trends on all 20 captures.
