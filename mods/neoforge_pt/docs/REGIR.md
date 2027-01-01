# ReGIR light sampling (branch s0693-light-sampling, Artem u-0504..u-0509)

## What it does
- `shaders/pass_regir.comp`: world cells of 4 blocks (toroidal 32x16x32 around the camera), 64 light reservoirs per cell,
  each the RIS winner of 24 candidates from the global light CDF. No rays. Only cells queried in the last 2 frames are built.
- `shaders/regir.glsl`: a path vertex resamples 4 slots of its jittered cell against its own position and normal and traces
  at most one shadow ray. Winners fainter than luminance 0.08 get the ray by roulette. Unbuilt cell -> old CDF sample.
- MIS with the bounce ray: both strategies use the same weight (plain CDF density x 8), so the weights still sum to 1.
- A/B: `-Dtexelrt.regir=false`. Defines: REGIR_M, REGIR_K, REGIR_MISK, REGIR_RR, REGIR_ONESIDED.
- Memory: about 34 MB of VRAM.

## Measurements
4 temporal captures, 1896x1004, RTX 3060. PSNR against 32-path references rendered once with each sampler
(a reference made by one sampler favours that sampler). Final numbers: see the table in the ONE handoff / commit message.
Identical baseline runs differ by about 0.6 ms GPU, so smaller time differences mean nothing.

## Tried and rejected
| idea | result |
|---|---|
| back-face rejection by triangle winding | captures fine, but the harness lost ~70% of the light next to lava. Off. |
| remember the last visible light per texel (forget blocked ones) | biased bright, +4.7/255, 26.5 dB vs 33.4 |
| per-cell visibility learning (trace a share of rays in blocked cells), floor 0.125 | -4% GPU, -0.65 dB at 1 spp |
| same, floor 0.5 | -0.25 ms (noise level), -0.13 dB |
| K=8, M=32 | +0.2 dB, +0.4..0.7 ms |

## Open
- Most lamp shadow rays on the slow frames are occluded (tools/travcost: 87-100%). This is the largest remaining waste.
  A visibility-aware cell target (per light, not per cell) is the thing to try; per-cell roulette was not enough.
- Denoiser latents as sampling guidance (u-0507): not started, needs training data and a training run.
- Texel reservoirs (`spatialReuse`) with ReGIR candidates: not done; harness checks it only with CDF candidates.
- Not tested in the live game, only replayed captures and the headless harness. No in-game config toggle yet.

## Final table (shipping configuration)
```
== against ../ref
run               gpu ms trace ms  PSNR dB    bias   per capture PSNR
lo_base            11.00     6.77    28.83   -1.02   35.67 24.43 26.29 28.94
lo_final           10.97     6.85    29.20   -0.52   35.59 24.43 27.34 29.45
base               19.79    15.68    33.87   -0.27   40.26 27.58 33.25 34.36
base2              20.42    16.23    33.84   -0.27   40.27 27.59 33.16 34.34
def_final          19.79    15.67    33.31   -0.05   39.73 26.52 32.89 34.10
== against ref_rg
run               gpu ms trace ms  PSNR dB    bias   per capture PSNR
lo_base            11.00     6.77    28.73   -1.00   35.55 24.18 26.22 28.95
lo_final           10.97     6.85    29.30   -0.49   35.67 24.59 27.49 29.44
base               19.79    15.68    33.34   -0.24   39.78 26.88 32.55 34.16
base2              20.42    16.23    33.33   -0.24   39.79 26.88 32.52 34.14
def_final          19.79    15.67    33.67   -0.03   40.40 26.99 33.16 34.13
```
