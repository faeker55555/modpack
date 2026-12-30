# Sampler research and TexelAS (adaptive per-texel sampler) - s-0340

Scope requested by Artem: survey modern real-time light-transport samplers and cache-invalidation schemes (starting from
*ReSTIR PT Enhanced*, Lin / Kettunen / Wyman, I3D 2026, best paper), **exclude neural methods and anything that blurs / uses
screen-space TAA**, and turn the result into a final sampler for TexelRT with **adaptive samples per texel** (converged texels
need few or no paths, but a quick turn-around must re-converge fast).

Sources actually read this session: the NVIDIA RTR project page and the ACM abstract/summary of ReSTIR PT Enhanced, the NVIDIA SHaRC
guide / DeepWiki, the NVIDIA-RTX "path tracing performance" whitepaper, the abstract of *Gradient-Domain ReSTIR PT* (Wang et al.,
EG 2026). Everything marked (memory) comes from general knowledge and was not re-read here.

## 1. What the literature offers, and what applies to a world-space texel cache

TexelRT is not a screen-space renderer: light is accumulated in a world-space hash of texels (`CacheEntry`, key = texel id), the
screen only *claims* texels (pass_primary) and reads them back (pass_resolve). That changes what each technique is worth.

| Technique | Core idea | Verdict for TexelRT |
|---|---|---|
| **ReSTIR PT Enhanced** (2026) | 2-3x cheaper ReSTIR PT: *reciprocal neighbour selection* halves spatial reuse, *dual ray-footprint + single-vertex roughness reconnection criteria* (scene independent shift mapping), *duplication maps* + adaptive `cCap` reduction to decorrelate, DI and GI unified in one 64 B reservoir (2x64 B/pixel instead of 2x(88+16) B; 431 MB -> 265 MB at 1080p), colour-noise and disocclusion-noise reduction | The reservoir machinery lives on pixels and screen-space motion vectors, which the texel cache does not have. **Adopted in spirit:** (a) cap-based decorrelation = our history capacity in paths, (b) unified storage, (c) its disocclusion handling = our burst for texels never seen. **Not adopted yet:** spatial path reuse between neighbouring texels (needs shift mappings; see phase 2) |
| ReSTIR DI / GI / PT, GRIS (memory) | resampled importance sampling with reservoirs, temporal + spatial reuse, generalized RIS theory | Basis of phase 2: a per-texel *light* reservoir fed by neighbouring texels (world-space, no screen motion vectors needed) |
| Area ReSTIR, ReSTIR PG, Stochastic pairwise MIS (listed on the NVIDIA page, abstracts not read) | sub-pixel / path-guiding / unbiased large-kernel reuse | Not applicable to texel-centre sampling (no pixel footprint, no pixel jitter). Pairwise MIS is the right tool for phase 2 |
| **Gradient-domain ReSTIR PT** (2026) | estimates differences between correlated paths (spatial / temporal pairs) and reconstructs with a Poisson solve | The *reconstruction* is a screen-space filter (excluded). Its idea of **correlated pairs to detect change** is used differently: TexelAS z-tests a fresh batch against the cached mean |
| **SHaRC / hash-grid radiance caches** | world-space hashed cache, sparse update (about 4 % of pixels), resolve pass with `maxAccumulatedFrames`, `staleFrameNumMax` eviction, 10-20 % occupancy is healthy; 8 B hash + 2x16 B per voxel | Same family as our cache. Take-aways: separate eviction age from history length (we have `frame` for eviction), and *time-limited accumulation* (our aging is change-driven instead of fixed) |
| NVIDIA path-tracing whitepaper | "use confidence from temporal accumulation to detect stale history; update records more often near the camera / dynamic lights / high variance" | Exactly the TexelAS controller: confidence = relative standard error, refresh by variance |
| ReGIR / world-space light grids (memory + whitepaper) | candidate lights per world cell, kept as *proposal* only | Phase 2 candidate list for NEE; fixes the 2.5x cost of MIS when the 8192 light list is capped (m-0502) |
| Variance-driven adaptive sampling (Overbeck 2009, Rousselle 2011) (memory) | allocate samples by estimated error | Core of TexelAS, but *per cache texel* and without a filter |
| DDGI hysteresis / Lumen surface-cache priority (memory) | change-detect, lower hysteresis, refresh by priority | Same idea as drift aging + probes |
| SVGF, ReBLUR, NRD, TAA, DLSS-RR, neural radiance caches | filters / neural | **excluded by request** |

Take-away: the 2026 papers make *screen-space* reuse cheaper. For a world-space cache the leverage is elsewhere: stop paying for
texels that are already right, pay a lot for texels that are new or changed, and notice change cheaply.

## 2. TexelAS - the sampler that was built

Files: `shaders/pass_trace.comp` (decision + update), `shaders/common.glsl` (state layout, helpers), `RtRenderer` (drift clock,
governor), `RtConfig` `[adaptive]`, debug views 9 and 10.

### State (per cache texel, in the 64 B entry; `st` is new)
* `count` - effective number of **paths** in the history (frames when TexelAS is off).
* `st.x` nu2 - EMA of the *relative per-path variance* of the texel's visible value (luminance of indirect + sun term, weights 0.4/0.4/0.2,
  relative to `mean + darkFloor`, darkFloor = 4e-4 / exposure so invisible noise in black is ignored).
* `st.y` outlier suspicion, `st.z` frame<<4 | paths traced, `st.w` drift clock the texel has caught up with.

### Per frame, for every texel that wins its claim
1. **Change-driven aging.** `n *= exp(-(driftNow - st.w))`. The CPU drift clock advances by `20 * (sun angle change + relative sun colour
   change + relative sky change)` and by 50 when a quality setting changes. 20 per unit = a stored sample is worthless once the light it saw
   differs by ~5 % (the noise target). A static scene never ages, so **looking away and back keeps converged texels converged**.
2. **How many paths?** `se^2 = (nu2*n + 6) / (n + 6) / n` (unit-variance prior of 6 pseudo samples, so a lucky dark run cannot fake
   convergence). Required `n_req = nu2_eff / target^2`, limited to 75 % of the history capacity. Fresh / invalidated texel (`n = 0`): `maxPaths`.
   Deficit `n_req - n > 0`: `clamp(deficit / horizon, 1, maxPaths)`. Converged: `1 / probePeriod` (a probe path on average every 16 frames).
   Fractions are rounded stochastically (unbiased); the CPU governor scales everything by `ad0.y`.
3. **Trace** the paths exactly like before (MIS NEE, sun NEE, same estimator) and blend: `mean = mix(old, new, s / min(n+s, cap))`,
   variance EMA with the same weight.
4. **Outlier test.** z = |batch mean - cached mean| / (sigma/sqrt(s)). z > 5 twice in a row with the same sign, or z > 15 once = the light around the texel
   really changed (lamp, door, lava, mob light): history cut to 3 paths, which immediately triggers a burst. Heavy-tailed fireflies are clamped at 24 and need two strikes.
5. Edits still arrive as events (`applyInvalidation`, unchanged): near an edit `count` is capped, which makes the deficit large and the burst re-converges the area in a few frames.
6. Reflection history (glossy texels) still gets its one ray per winner texel per frame - mirror images depend on the view.

No spatial filter, no screen-space history, no network: only a texel's own samples are ever combined.

### Why this answers the screenshots
* Converged cave (img 1): every texel is at its capacity (about 96 paths, same as 48 frames x 2 spp before), so the frame costs one 16 B read per pixel plus
  about 6 % probe paths. Measured in the harness: **0.015 paths/pixel vs 2 per surface pixel** (about 100x fewer), pass_trace 0.157 ms vs 0.259 ms where the rest is fixed dispatch cost.
* Cache reset / fast turn (img 2): never-seen texels start with `maxPaths` = 8 instead of 2, so a texel reaches the ~72-path convergence level after about 9 frames
  (fixed 2 spp: 36). The very first frame after a reset costs 2-5x pass_trace in the small harness scene (0.6-1.3 ms vs 0.26 ms); `adaptive.budgetMs` caps that.
  Texels that were already converged before the turn stay converged (no time-based decay).
* **Motion throttle** (found with SceneBench, see section 4): while the camera turns / moves fast every frame reveals new texels that stay on screen for only a few frames, and the full
  8-path burst made moving views 2-4x MORE expensive than the old fixed 2 spp (forest/aerial 12.75 vs 3.37 ms). The burst is therefore scaled by camera speed:
  `m = clamp(1 - deg_per_frame/2 - blocks_per_frame/0.25, 0.3, 1)`; full strength again as soon as the camera slows down. `adaptive.motionThrottle`.

### Settings (`config/texelrt-client.toml`, F8 screen: Adaptive spp / Burst paths / Noise target)
`adaptive.enabled` (true), `maxPaths` (8, up to 15), `targetError` (0.05 = 5 % relative standard error), `probePeriod` (16), `budgetMs` (0 = off).
`render.history` x `render.pathsPerTexel` is the history capacity in paths (48 x 2 = 96 by default).
Debug views (F10): **9** green = converged, red = noisy, blue added = traced this frame (a static scene should be dark green with sparse blue speckles);
**10** paths traced this frame, grey = paths / 16.

## 3. 2 GiB cache
`CacheEntry` grew 48 -> 64 B (16 B `st`), still one aligned half cache line. `cacheScaleExp` range is now -5..4: 2^(21+exp) entries, so exp 4 = 2^25 entries = **exactly
2 GiB**, which keeps every byte offset below 2^31 (int32 safe in the shaders). The size is clamped to the device `maxStorageBufferRange`, and if the allocation fails it
falls back one power of two at a time (message on stderr). Harness: 2048 MB cache renders identically (mean lum 0.747, diff 0.10 vs reference).
Default (exp 0) is 2M entries = 128 MB (was 96 MB).

## 4. Verification (neoforge_pt/harness_s0340c.log, RTX 3060)
`harness.sh 960 540 40 ...` -> ALL CHECKS PASSED, new checks: burst vs steady state, quality vs an 8 spp reference (error 0.070 vs 0.046 grey levels for fixed 2 spp: within the
allowed 1.3x + 0.3), sun x1.8 without an edit event re-converges within 30 frames (mean lum 0.766 = 0.766), governor throttles to 0.08 under an impossible budget and recovers.
Legacy history-length checks run with `adaptive=false` (they measure frames).  `-Dtexelrt.fixedspp=true` runs the entire harness in legacy mode.
**Not verified in live Minecraft**; the harness scene is tiny.

SceneBench, 960x540 RTX 3060 (shared with the desktop, +-20 %), GPU ms of FULL, moving camera / static camera, per preset-view:

| view | legacy fixed 2 spp (bench_s0338f) | TexelAS, no motion throttle | TexelAS + motion throttle (bench_s0340b) |
|---|---|---|---|
| plains/ground | 1.72 / 1.87 | 4.17 / 1.55 | 1.69 / 1.07 |
| plains/aerial | 2.79 / 2.73 | 10.81 / 2.43 | 3.41 / 1.50 |
| forest/ground | 2.07 / 1.29 | 7.13 / 2.13 | 2.40 / 1.06 |
| forest/aerial | 3.37 / 3.66 | 12.75 / 2.87 | 4.11 / 1.91 |
| caves/ground | 1.72 / 1.37 | 3.05 / 1.08 | 2.03 / 1.08 |
| caves/aerial | 2.86 / 3.01 | 5.21 / 1.70 | 3.49 / 1.80 |
| city/aerial | 3.39 / 3.48 | 5.96 / 2.03 | 3.89 / 1.98 |

Static views are 25-50 % cheaper (the pass_trace share falls from 1.6-5 ms to 0.1-1.6 ms), moving views end up about equal to legacy (0-20 % more) while fresh texels
converge about 4x faster once the camera slows. Legacy numbers come from an earlier run under different desktop load, so differences under 20 % are noise.

## 5. Next steps, ordered by expected value
1. **Guard band prefetch for fast turns**: also claim and trace texels just outside the view (from the last 1-2 frames' predicted camera), so a 180 degree flick finds
   converged texels instead of a 9-frame burst. The 64 B entry already has what is needed; needs a pass_primary variant that casts rays outside the frustum at low resolution.
2. **Texel-space light reservoirs (ReSTIR DI flavour)**: 16 B side buffer per entry (+512 MB at 2 GiB), one candidate per traced texel from the capped light list, reuse from the 4 neighbouring
   texels with reciprocal selection and pairwise MIS. Target: bring MIS cost down to the no-MIS cost (m-0502: +2.5x) and remove the arbitrary light truncation (m-0497).
3. **Outlier test sensitivity**: probes use paths from the current frame's random stream; a small set of fixed-seed sentinel paths would detect smaller changes. Needs the light CDF to be camera independent.
4. Fog cache cells are still not covered by the invalidation (`TexelAS` only handles the texel cache).
5. Tune `targetError` / `maxPaths` live (view 9) and set `budgetMs` for the real scene; read stderr for cache fallback messages.


## 6. Spatial reuse of light samples (texel light reservoirs) - s-0341
Item 2 of the list above, first implementation. **Off by default** (`lighting.spatialReuse = false`, F8 "Spatial light reuse"; `FrameParams.spatialReuse`),
because it is unbiased but showed no measurable noise gain in the harness scenes and makes pass_trace about 1.9x slower there.

What it does (`shaders/common.glsl` end of file, `shaders/pass_trace.comp`, binding 12 `RsvBuf`, `RtRenderer.createRsvBuffer`):
* One 32 B reservoir per cache slot (2^bits x 32 B: 64 MB at the default cache, 1 GiB at 2^25 entries; a 256 B dummy and `spatialReuseAvailable() == false`
  if it does not fit). It holds the light point chosen the last time the texel was traced, as an **offset from the texel centre** (camera independent), Le (rgb9e5),
  the light normal (16 bit oct), the unbiased contribution weight W, the confidence M (cap 12), a frame stamp, the texel key and a hash (see the comment in common.glsl).
* In pass_trace each winner texel gathers its own reservoir (age <= 6 frames) and the reservoirs of up to 2 random neighbouring texels. Neighbours are *named* through
  the g-buffer (radius 1.5-6.5 px, same normal within acos 0.9, plane distance < 0.05, < 1 block away) but the data lives in the world-space cache; nothing is filtered or accumulated in screen space.
* Per path: 4 fresh candidates (light CDF + area sampling, no rays) + the gathered reservoirs are resampled with the unshadowed target `lum(Le) cos cosL / d^2` (RIS, 1/M biased
  combination), then ONE shadow ray goes to the winner. The last path's reservoir is stored.
* MIS: at the texel vertex the resampled sample is not combined with cosine sampling; cosine-sampled hits on listed emitters get weight 0 there (b = 0), deeper vertices keep the old `lightNEE` MIS.
* Only active when `lightMisActive()` (MIS on, light list not capped). With a capped list (most SceneBench presets, m-0497) it silently falls back to plain NEE, so **the truncation problem is NOT solved by this**.
* Known approximations: neighbour reuse ignores visibility differences (biased in penumbrae, like every ReSTIR spatial pass without the visibility term in the MIS), a removed emitter can ghost for up to 6 frames, torn reads are rejected by the hash.

Measured (harness 960x540, RTX 3060, `harness_s0341b.log`, fixed 2 spp, 6 and 150 frames, error = mean abs diff vs 8 spp plain NEE reference):
| scene | frames | error reuse / plain | pass_trace ms reuse / plain | mean lum reuse / plain / ref |
|---|---|---|---|---|
| day | 6 | 0.150 / 0.144 | 0.420 / 0.229 | - |
| day | 150 | 0.048 / 0.045 | - | 0.747 / 0.747 / 0.747 |
| emissive-dominated (sun, sky x0.03) | 6 | 0.180 / 0.183 | 0.424 / 0.221 | - |
| emissive-dominated | 150 | 0.056 / 0.053 | - | 0.103 / 0.103 / 0.103 |
Conclusion: no bias, no gain here (few lights, plain NEE is already good), higher cost. Not run in live Minecraft. Ideas to make it pay: use it only for texels with deficit (bursts), lower RSV_CAND to 1-2,
test in a torch/lava-heavy cave with an uncapped list (view 9/10), and let it work with the capped list by giving the reservoir the 8192 cut weight as an extra "uniform" candidate.
