# Spectral path tracing (s-0374)

Switch: config `render.spectral` (in the `lighting` section of the toml) (default **false**), in-game button "Spectral tracing" in the TexelRT screen.
`FrameParams.spectral` -> Frame UBO `u2.x` bit 6 (64). Changing it moves the TexelAS drift clock (settings signature), so the cache re-converges.

## What it does
* Only the GI paths of `pass_trace.comp` change. Scene data stays RGB (textures, sun, sky, lamps, the RGB texel cache).
* Per path: 4 hero wavelengths in 380..700 nm (one random offset, others +80/160/240 nm, so each one is uniform). `g_lam` holds them.
* Every RGB reflectance / emission met from the first bounce on is lifted to a spectrum at those wavelengths (`rgbToSpec`), the
  throughput is a per-wavelength vec4, Russian roulette uses the max over the 4 wavelengths.
* End of path: `specToRGB` (Wyman-Sloan-Shirley CIE 1931 fit -> XYZ -> linear sRGB, per-channel normalised so flat 1 -> RGB 1,1,1;
  estimator = range/4 * sum cmf(l_i) * L_i) adds the result to the RGB radiance that goes into the cache. Terms before the first
  reflectance product (texel NEE) are illuminants and stay RGB. The resolve pass (sun, per-pixel albedo, reflections, water, fog) is unchanged.
* RGB -> spectrum: Smits decomposition `lo*white + (mid-lo)*secondary + (hi-mid)*primary` with 7 smooth non-negative basis spectra, 17 knots
  every 20 nm, linear interpolation (`SPEC_BASIS` in common.glsl). Basis fitted offline (projected gradient, smoothness penalty) so that
  the CMF integral returns the colour; white row is exactly 1.0. Round trip: red 0.994/0.019/0.003, green 0.003/0.994/0.005, blue 0/0.002/0.999,
  cyan/magenta/yellow within 2 %. The same decomposition is used for unbounded emission (it is linear).
* Non-spectral path is bit-for-bit the same maths as before (same rng order).

## Expected differences (offline, same basis and CMFs; RGB product vs spectral product)
| bounces | RGB | spectral |
|---|---|---|
| red*red (0.8,0.1,0.1) | 0.64 0.01 0.01 | 0.576 0.004 0.001 |
| green*green (0.2,0.7,0.2) | 0.04 0.49 0.04 | 0.016 0.467 0.031 |
| red*green | 0.16 0.07 0.02 | 0.202 0.086 0.018 |
| grass^3 (0.3,0.6,0.2) | 0.027 0.216 0.008 | 0.019 0.200 0.000 |
| grey 0.5^2 | 0.25 flat | 0.25 flat |
Negative lobes of the sRGB CMFs are clamped at 0 after the projection.

## Costs / limits
* More colour noise per path (wavelength sampling; stratified over 4 wavelengths, averaged by the texel history). Not measured live yet.
* No dispersion (water / glass IOR is not wavelength dependent), no fluorescence; textures are not truly spectral, only upsampled.
* Harness: `spectral vs RGB` check (mean colour / luminance within 12 %, image diff close to the RGB-vs-RGB noise floor).
  Not tested in live Minecraft.
