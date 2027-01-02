# TexelRT (NeoForge 1.21.1) - texel-space path tracer as a mod

Vulkan `ray_query` path tracer that writes into a world-space texel cache (see `docs/`), presented over the vanilla frame.
Linux x86_64, needs a Vulkan device with ray-query support (RTX 3060 tested headless).


**Smoothness:** what caused the 50 to 330 ms frame spikes, what fixed them and how to measure it: [docs/SMOOTHNESS.md](docs/SMOOTHNESS.md).

## Keys / UI
| Key | Action |
|---|---|
| F9 | toggle path tracer |
| F10 | cycle debug views (0 final, 1 albedo, 2 shading normal, 3 texel ids, 4 history, 5 irradiance, 6 material, 7 reflection history, 8 subsurface, 9 adaptive convergence, 10 paths traced this frame) |
| F8 | open the options screen (also: Video Settings > "TexelRT...", Mods > TexelRT > Config) |
| F7 | capture the current scene into `texelrt/captures/scene-<UTC>.rtcap` (for the captured-scene benchmark) |
| unbound | "Reset TexelRT light cache" (Controls > TexelRT) |

All options apply immediately and are saved to `config/texelrt-client.toml` when the screen closes.

## Quality presets and the perf HUD (s-0533)

The F8 screen has four preset buttons at the top. Each one sets a coherent bundle of the settings that decide both
the look and the frame time, drops the light cache (it holds radiance integrated with the previous bounce / path
settings, so mixing two presets in one cache would be wrong) and saves the config. They are a starting point, not a
limit: every value stays editable afterwards, and the sliders/labels refresh to show what the preset actually chose.

| Preset | res (max) | budget | bounces | paths/texel | burst/target | reflections | SSS | spectral | far LOD | RT radius | water steps |
|---|---|---|---|---|---|---|---|---|---|---|---|
| **Performance** | 50 % | 6 ms | 2 | 1 | 6 / 8 % | off | off | off | from 16 blocks | 4 ch | 4 |
| **Balanced** | 75 % | 8 ms | 3 | 2 | 8 / 5 % | on | on | off | from 24 blocks | 6 ch | 6 |
| **Quality** | 100 % | 12 ms | 4 | 3 | 10 / 4 % | on | on | off | from 32 blocks | 8 ch | 10 |
| **Ultimate** | 100 % | 20 ms | 5 | 4 | 12 / 3 % | on x1.25 | on | on | from 48 blocks | 12 ch | 14 |

All four keep dynamic resolution, adaptive sampling, texel LOD, far terrain LOD, volumetric fog, RT water and RT mobs
on - the presets trade *how much* light is integrated and *how far* things are traced, not which features exist.

`hud/showPerf` (`Perf HUD` in the F8 screen) draws the last measured performance snapshot in the top-left corner:

    TexelRT 1280x720  scale 75% of 75%
    game 33.8 ms  30 fps  (prep 0.28  present 0.22)
    rt 9.96 ms wall  9.96 ms gpu  (AS 0.38  trace 3.14  resolve 4.38)
    sections 545  tris 769790  entityTris 0  lights 324  uploads 0

It is refreshed once a second while the tracer runs (the `TexelRT perf:` log line stays on its 5 s cadence), so
"does it run smoothly" is a measured number on screen rather than a feeling. The resolve pass is the one to watch:
it grows with the number of *visible texels*, not with the pixel count, so it is the cost that does not go away when
the internal resolution drops.

In a scripted run (`mcrun.sh start rt autotest/...`) the new autotest commands `hud on|off`, `preset N` and
`settings` drive both features; `preset N` also resets the cache, exactly like the button does.

## What moves in front of the traced world (s-0537, s-0538)

The traced image covers the vanilla frame, so everything vanilla draws that is not a surface the tracer knows has to be drawn again on top of it, hidden by the traced depth.
Everything here has a switch in the F8 screen and in the `[effects]` block of `config/texelrt-client.toml`.

| What | Setting | How it works |
|---|---|---|
| **Zero-copy frames** | `zeroCopyPresent` | The finished frame stays in video memory: Vulkan exports the buffer (`VK_KHR_external_memory_fd`, `vk/SharedBuffer`), OpenGL imports it (`GL_EXT_memory_object_fd`) and copies it into its textures on the GPU. Three buffers rotate, fenced on both sides. Missing extensions, two different GPUs or a failed import fall back to the old copy through host memory by themselves; the log says which path is used. |
| **Particles & weather** | `worldOverlay` | `mc/OverlayPass`: the frame also carries the depth of the traced image, so vanilla's own code can draw what the tracer does not know on top and it is hidden by exactly the surfaces on screen: particles, rain and snow, mining cracks, block outline, name tags, beacon beams, lightning, outlines of glowing entities, world border, F3 debug lines. |
| **Light in hand** | `heldLight`, `heldLightStrength` | Strength = light level of the item, colour = brightest texels of its sprite (`mc/HeldLight`). One shadow ray per texel from the texel centre, never cached, so it follows the hand without lag or noise. |
| **Coloured sunlight** | `colouredSunlight` | A texel the sun reaches follows that ray once more through the sections that hold glass or water and takes the colour of every pane pixel it passes; water absorbs along the wet part. Bounce light does the same, but only in sections where glass or water can lie towards the sun (`RtRenderer.markTinted`). |
| **Caustics** | `caustics` | Brightness of sunlight refracted by a wavy surface, 1 / det of the map surface -> floor, evaluated at the texel centre. |
| **Wet ground** | `wetGround` | Surfaces under open sky darken in rain, flat ones collect puddles with one mirror ray per texel. Soaks in seconds, dries slowly, follows the biome (no puddles in a desert). |

- **Camera.** Position, direction and field of view are taken out of vanilla's own projection (`RtController.useVanillaCamera`): spyglass, sprinting, potions, view bobbing and the hurt tilt work.
- **Full override is the default now** (`render.fullOverride`, all presets set it; an existing config file keeps its value until a preset is clicked). The vanilla world would be painted over anyway. Two bugs went with it:
  `AFTER_LEVEL` is sent even when the level render was cancelled, so every frame was traced twice, and vanilla's light engine stood still.
- **Menus.** Chat, inventories and the F8 screen keep tracing, menus that pause the game show the last traced picture. On the host memory path every menu stops the tracer, as before (driver crash 151226).
- **Plants are texel exact.** A plant is two crossed planes with a front and a back quad on the same spot and mirrored textures; rays hit either one by chance and texels turned into pixel noise. Quads of all cutout and
  translucent models are one-sided now, like in vanilla. Slanted faces are lit once per *texture* texel at its centre (`uvTexel` / `snapTexelLod`) instead of on a 3D grid that cut their texels into slivers.
- **Tests run on their own display.** `mcrun.sh` starts the client inside `gamescope --backend headless` (real NVIDIA GL), so it cannot take keyboard focus on the desktop and nobody resizes it during a measurement.
  `MC_DESKTOP=1` brings the window back. Scripts: `autotest/fx_sets.txt` (one set per feature, off and on), `fx_perf.txt` (A B C D A B C D in a forest), `fx_create.txt` (Create, name tags, glow). `perf_table.py LOG` prints the table.

Not covered: light carried by other players and mobs, particles in reflections, world drawings of other mods in `RenderLevelStageEvent`.

Measured on the RTX 3060 in a forest (normal world, seed 1234, render distance 12, 1920x1080 at 100 %, Quality preset, no frame limit, private display), A B C D A B C D, 7 one-second averages per window.
Log: `nf_s0537/run_logs/client_20261222T111954.log`. (An earlier table here showed 4.1 ms for C: during that window the game was only 943 pixels wide.)

| | game, round 1 / 2 | fps | present | tracer GPU |
|---|---|---|---|---|
| A as it was: host copy, vanilla world below | 9.03 / 9.24 ms | 110 | 1.2 ms | 6.4 ms |
| B + zero-copy | 5.90 / 5.80 ms | 171 | 0.10 ms | 5.3 ms |
| C + overlay and effects | 5.97 / 6.11 ms | 166 | 0.13 ms | 5.4 ms |
| D + full override (default) | 5.30 / 5.63 ms | 183 | 0.12 ms | 4.9 ms |
| D in flight / in rain (once) | 6.69 / 5.80 ms | 150 / 172 | 0.27 / 0.62 ms | 5.8 / 5.0 ms |

Worst single frame 22 ms standing, 34 ms in flight.

## Light through stained glass, caustics (s-0540, after Artem's review)

* The colour of the sunlight is averaged over the SAME rays inside the sun disc that make the soft visibility (`sunVisL` + `sunFilterL` in pass_trace, kept in `refl.w` of sun-facing texels, see `packTint`). One ray through the
  middle of the sun stamped the pane onto the floor with hard edges and a white rim. Glass absorbs in linear light (`glassPass`), the same for the light on the floor, the shafts in the fog grid and the view through the pane.
* Haze behind a pane is seen through the pane, not laid over it, and a sunlit pane glows a little.
* Caustics: `effects.causticStrength` (default 0.3, F8 > Water & mobs). Light on the ground only: the water surface keeps vanilla's texture, flat, without displacement.
* Cost, A B A B against the tree without it: hall with ten panes 6.02 -> 5.93 ms GPU, pool 7.75 -> 7.66 ms, i.e. none that can be measured (`ab.log` in nf_s0540). Scenes: `autotest/fx_review.txt`.
* Not done here: skylight, lamps and mirror images through glass are still unfiltered (s-0541 works on it).

## Light cache scale / reset
* `cache.cacheScaleExp` (-5..4, default 0): cache entries = 2^(21+exp), 64 bytes each: x1 = 2M texels = 128 MB, x1/32 = 4 MB, x16 (exp 4) = 32M texels = 2 GiB (clamped to the device limit, falls back if the allocation fails).
* **Adaptive sampler TexelAS** (`[adaptive]`, F8 screen): every texel traces as many paths per frame as its own noise estimate needs (burst for new / invalidated texels, nothing for converged ones, probes to notice changes). See `docs/SAMPLER_RESEARCH.md`.
  Changing it re-allocates the GPU buffer (the cache starts empty).
* "Reset light cache" button / key clears all accumulated lighting (useful after changing sun/light settings or to watch convergence).

## labPBR 1.3 resource packs
Reads `<texture>_n.png` and `<texture>_s.png` for every block-atlas sprite from the active resource packs
(re-read on every resource reload and via the "Reload PBR packs" button). Animated textures use frame 0; differently sized textures are nearest-resampled.

| Channel | Use |
|---|---|
| `_n` rg | tangent-space normal xy (OpenGL, +Y = up in the image), z reconstructed; scaled by `pbr.normalStrength` |
| `_n` b | ambient occlusion on indirect light (`pbr.aoStrength`) |
| `_n` a | height - ignored (no parallax yet) |
| `_s` r | perceptual smoothness; GGX alpha = (1-s)^2 |
| `_s` g | 0..229 dielectric F0; 230..237 hard-coded metals (iron, gold, aluminium, chrome, copper, lead, platinum, silver); 255 albedo-as-F0 |
| `_s` b | porosity / SSS - ignored |
| `_s` a | emission 0..254 (255 = none), `max`ed with the block light level (`pbr.emission`) |

Shading: the cache stores cosine-averaged *indirect* radiance plus a soft sun-visibility value per texel. The resolve pass applies the
sun with the per-pixel shading normal (diffuse + GGX specular), indirect * AO, and one glossy reflection ray per pixel for smooth/metal
materials (`pbr.reflections`, alpha < 0.35) whose hit is shaded from the texel cache (no extra bounces). Rough materials use the
cached irradiance as a blurred ambient specular lobe. Packs with no `_n`/`_s` render exactly like before.

## Water, mobs, texel-perfect reflections (s0331)
* **Water** (`water.enabled`): `SectionMesher` emits water top/side quads (vanilla-style corner heights, biome tint) into the cutout class with
  `INFO_WATER (0x200)`. Normal rays (`candidateSolid`) ignore them; sections containing water get TLAS instance mask bit 2 and the resolve pass casts one
  `traceWater` ray (`gl_RayFlagsCullOpaqueEXT`, mask 2). Shading per texel: animated 4-wave normal sampled at the texel centre, Fresnel mix of a
  reflection ray (texel cache / sky / mobs) and a refracted ray with Beer-Lambert absorption + in-scatter, GGX sun glints, total internal reflection
  from below, underwater fog when the camera is submerged (`FogType.WATER`). Not handled: foam, a second water layer in one ray, lava.
* **Mobs** (`entities.enabled`, `entities.range`): `EntityCapture` runs vanilla's `EntityRenderDispatcher.render` for every entity in range into a capturing
  `MultiBufferSource` (animations, armor, held items, layers come for free). Triangles go to one dynamic BLAS rebuilt each frame (`RtRenderer.setEntities`,
  capacity 49152 tris). Textures are found from the render type by reflection, read back from GL and packed into a 2048^2 runtime atlas (binding 9,
  `INFO_ENTATLAS`). Entities never enter the texel cache: lit in pass A with vanilla sky/block light + a real soft sun shadow ray; they cast shadows into
  the cache and appear in reflections/water. Skipped: eyes/glint/outline/shadow/text render types, block entities (chests, signs...), translucent layers are alpha-tested at 0.1.
* **Texel-perfect reflections** (`pbr.texelPerfectReflections`): view vector, ray origin and jitter seed come from the texel centre (`g.pos`, texel key) so a
  texel reflects one constant thing. Same for water.
* Vertex `info` bits: 0..3 emission, 0x100 cutout, 0x200 water, 0x400 entity, 0x800 entity atlas; entity vertex `pad` = block | sky<<8 light.
* Harness additionally checks: water region differs / animates / flag-off identical, mob changes pixels and casts a floor shadow, texel-perfect equal-neighbour fraction.

## Animated block textures (s-0368)

The block atlas only holds frame 0 of every sprite. On every atlas upload (resource reload, PBR toggle) `AnimTextures`
appends the remaining frames of EVERY animated block sprite below the original atlas: any block-atlas sprite whose
resource carries a `.png.mcmeta` with an `animation` section (vanilla has 49: water_still, lava_still, fire_0, soul_fire_0,
nether_portal, campfire_fire, sea_lantern, sculk sensors, command blocks, ...). The mcmeta frame ORDER is baked into the
appended strip (`frames`), and `frametime` (ticks) plus `interpolate` go into a per-animation table in the Frame UBO
(`anim[64]`, 16 bytes each: v additive offset, v step between frames, frame count, frametime | interpolate<<8;
`anim0.x` = original atlas height / new height). Each vertex carries its sprite's animation id in the vertex `pad` field
(0 = static), written by `SectionMesher` from the baked quad's sprite / the fluid sprites; `captureScene` and the scene
capture files therefore already carry it. Shaders use `atlasTex(uv, animId, lod)` (common.glsl): v is scaled into the
original part, the animated frame is picked from `f1.w` (seconds) and cross-faded when the mcmeta asks for it.
- Sampled through it: albedo alpha test (`candidateSolid`), `surfaceOf` (hit shading), the animated water surface, glass,
  `traceTransl` glass alpha. NOT animated: the light list (frame 0, the CPU does not track animation ids per light),
  the labPBR `_n`/`_s` atlases, entity textures.
- Cost: two `textureLod` per lookup instead of one for animated sprites; atlas height grows (vanilla: ~+20 %), no extra
  memory per vertex.

## Water (s-0367, s-0368)

Water is a participating medium plus a surface. The surface splits with Fresnel; the ray then marches the water body
(`waterTrace`, `common.glsl`) from the entry surface to its exit - the far water surface or solid geometry - with
absorption and in-scatter towards the biome water colour (Henyey-Greenstein sun, shadowed with `water.volumeSunSamples`
rays), and refracts out through the far surface. `water.volumeSteps = 0` is the old single Beer-Lambert step.
- `water.vanillaLook` (default on): **vanilla water**: the surface shows Minecraft's own `water_still` sprite, animated
  frame by frame from the atlas (nearest sampled, one sprite per block face, biome tinted, alpha 180/255), flat - no wave
  normals, no sun glint - and the mirror term is scaled by `water.reflectionScale` (0.35; vanilla has none). Off = physical
  Fresnel surface with animated wave normals and glint. `water.refraction` (off) bends the view through the surface.
- Camera inside water: the medium is integrated only to the first water surface the ray reaches (the surface above or a
  side wall) - beyond it the ray is in air. (s-0367 integrated the whole 96 block fog distance for the submerged camera:
  surfaces above the water line were absorbed and sun-shadowed as if in water; fixed in s-0368.)
- One-sidedness: the volume is entered only through a water surface, so with `vanillaLook` (no refraction) the view of
  something BELOW water from outside gets just the surface tint; the physical look (`vanillaLook = false`) or `refraction = true`
  marches it.

## Real in-game fps, dynamic resolution, perf log (s-0363)

`CaptureBench` numbers are at 960x540 with the default cache. In the live game `render.resolutionScale` multiplies the
WINDOW framebuffer (default 0.5, this config had it at 1.0) and the tracer's cost grows faster than the pixel count: on
the five real captures the composite is ~6.5 ms at 960x540, ~16 ms at 1920x1080 and ~25 ms at 2560x1440, and the heaviest
(lush cave) capture is 33 ms at 1080p. With `enableVsync:true` one missed 16.7 ms period is an instant 30 fps, which is what
"30 fps sometimes" was.

* `render.dynamicResolution` (default true) holds the tracer's own wall time under `render.dynamicBudgetMs` (default 8.0)
  by scaling the internal resolution between `render.dynamicMinScale` (0.4) and `render.resolutionScale`; the presenter
  stretches the image to the window with a linear filter. The scale moves down at once (proportional to the overshoot) and
  back up slowly (7.5 % per second after two quiet decisions), and decisions use the MEDIAN of the last ~250 ms, so a chunk
  upload or a GC pause does not blur the frame. Logic: `dev.texelrt.vk.ResGovernor` (pure, clock injected; tested with a
  synthetic cost model: 30 ms at scale 1.0 settles at 0.475 = 6.8 ms; a 2 ms scene returns to 1.0 in ~9 s).
* The frame targets (`gbuf`, `winBuf`, `outBuf`, `readback`) are allocated for a capacity in pixels and indexed by the ACTIVE
  size (`view.z/w`), so `RtRenderer.resize()` to a smaller frame no longer reallocates or waits for the device.
* `render.perfLog` (default true) writes one line every 5 s while tracing:
  `TexelRT perf: WxH (scale S of MAX) rt X ms gpu Y ms | AS a primary b trace c resolve d | game frame F ms (N fps) |
  sections S tris T entityTris E lights L pendingUploads P`. If `game frame` is much larger than `rt` + `gpu`, the game's
  own frame (vanilla world render, 16-chunk render distance, clouds, entity shadows) is the limit, not the tracer; that is
  what `render.fullOverride` (skip the vanilla world render) addresses.

## Build / test
```
./harness.sh 960 540 40 harness_out     # headless GPU test: shadows, emission, texel ids, history, labPBR on/off, cache resize 2^18..2^23, reset
JAVA_HOME=~/.gradle/jdks/eclipse_adoptium-21-amd64-linux.2 ./gradlew build   # build/libs/texelrt-0.1.0.jar
```
Not yet verified in a live Minecraft client: the options screen, `PbrTextures` (atlas sprite lookup / NativeImage decode) and the F8 / Video Settings hooks only compile-checked.

## MIS, lava, volumetric fog (s-0332)

**Multiple importance sampling** (`[lighting] mis`, F8 screen "MIS (light sampling)"). `RtRenderer` collects every emissive
triangle (block light > 0, not water) of the sections in the TLAS into a per-frame light list (binding 10, max 8192 triangles,
5 vec4 each: camera-relative p0 + cumulative selection probability, e1 + tint bits, e2 + info bits, uvs). Selection weight =
`emission * area / (d_camera^2 + 64)`; the shader recomputes the same weight for a hit triangle, so the BSDF-side pdf needs no lookup
table. `pass_trace` combines, at every path vertex (the cached texel itself included), light sampling (`lightNEE`: one point on an
emissive triangle + shadow ray) and cosine sampling with the power heuristic (`bsdfHitWeight`). The sun cone gets the same treatment
(`sunNEE` weight, sun disc hit by cosine-sampled rays from bounce vertices). With MIS off, or if the list overflows, only cosine sampling
counts emission (the old behaviour; the harness uses it as the unbiased reference). Note: NEE at the last bounce vertex adds one extra
bounce of direct light, so MIS renders are slightly brighter than BSDF-only (about 8% in the harness cave).

**Lava**: `SectionMesher` now meshes lava fluid (top + exposed sides, same corner-height logic as water) as *opaque* quads with
`lava_still`, tint white and block light 15. Rays see it like any solid, it lights its surroundings through the texel cache and the
light list, and it is a light source for fog. Camera inside lava (`FogType.LAVA`) gives short orange fog (`u2.x` bit 4).

**Volumetric fog** (`[fog] enabled / density / caveMultiplier / steps`): `applyFog` in `pass_resolve` ray marches the primary ray
(`steps` samples, jittered). Extinction = `density * exp(-0.06 * (y - base))` in open air, `density * caveMultiplier` where a ray
straight up hits geometry. In-scatter = sky ambient (open) or dim cave ambient, the sun via a shadow ray with a Henyey-Greenstein lobe,
and one emissive light from the list with a shadow ray (so lava glows in cave air). Costs about 2 rays per step per pixel. It is not
temporally filtered, so it is noisy at few steps. Skipped while the camera is under water.

UBO grew from 160 to 192 bytes: `f2` = fog density, cave multiplier, base height, camera world y; `u2.x` flags (1 MIS, 2 fog, 4 lava), `u2.y` steps.

## Reflection history and layered blocks (s-0333)

* **Per-texel reflection history.** With labPBR reflections + texel-perfect on, the glossy reflection ray is no longer traced per
  frame in the resolve pass. Pass B (frame winner of each texel only) traces ONE reflection ray from the texel centre with the
  texel's own view vector and accumulates it into `cache[slot].refl` (EMA, cap = `historyCap`, max 255). `rmeta` stores the
  effective history length (bits 0..7) and the octahedral view direction of the last sample (bits 8..31); when the camera moves the
  history is cut with `exp(-angle / (0.012 + 0.5 * alpha))`, so rough surfaces keep more history than mirrors. The resolve pass
  just reads `refl` (fallback: old per-frame ray when the cache slot is missing). Debug view 7 shows the reflection history length.
  Cache entries grew from 32 to 48 bytes (default cache = 96 MB). Water reflections are still per frame (the surface animates).
* **Grass block sides were brown.** Layered models (grass block = dirt side quad + tinted `grass_block_side_overlay` quad) emit
  several quads on the same plane; the Rust helper drops triangles with identical corner positions ("z-fighting double faces"), so
  the tinted overlay was thrown away. `SectionMesher` now lifts each later coincident layer by 0.0006 blocks along its normal so it
  survives the dedupe and is hit first; its alpha test lets rays fall through to the dirt below where it is transparent.

## Cached volumetric fog (s0335)
`fog.cache` (default true, FrameParams.fogCache): fog in-scatter no longer traces 3 shadow rays per march step and pixel. Openness (up-ray), sun visibility
and one emissive-light sample are stored per world cell in a hash cache (binding 11, 2^19 x 32 B = 16 MB, cleared with the texel cache). Cell size is
2^L blocks, L = log2(distance/8) dithered per step, so far fog uses big cells. Each step refreshes only the cell it is inside of (always when the cell has < 12
samples or is older than 6 frames, else p = 0.015; EMA over <= 160 samples, sample point = the ray point so cells average air only) and reads one corner
chosen with the trilinear weights (stochastic trilinear; FrameParams.fogTrilinear = exact 8-cell read, slower). Camera world position reaches the shader via
u2.z/u2.w (floor x/z), f3 (fraction, floor y). `fog.cache=false` restores the legacy per-pixel march. Default steps 6 -> 10.
Harness (harness_s0335.log): fog cost on the synthetic 960x540 scene 3.9x lower (day) / 2.3x lower (cave) than legacy, frame-to-frame fog noise lower.


## Block edit events and cache invalidation (s-0339)

* `dev.texelrt.mixin.ClientLevelMixin` (optional, `require = 0`) reports every `ClientLevel#sendBlockUpdated` to
  `RtController.onBlockChanged`. Without the mixin the old hash polling still works (full speed until the first event arrives,
  then one section per tick as a safety net; newly built sections also queue their face neighbours).
* Per frame (`processEdits`): edits -> all sections within one block of them are remeshed immediately (urgent queue, 16/frame) ->
  the frame waits up to `edits.syncWaitMs` (4) for the Rust helper -> urgent uploads bypass the BLAS upload budget -> stale
  out-of-order helper results are dropped (`latestJob`). A block placed in a click therefore shows up in the same frame.
* Cache: once the touched sections are on the GPU the controller calls `RtRenderer.invalidate(x, y, z, radius, hard, shadowLen)`.
  The renderer keeps a ring of 32 events in the Frame UBO (camera-relative, `ev0/evA/evB`); every cache texel stores in
  `count >> 16` the last event it has seen and the frame winner replays the missed ones in `pass_primary.comp`
  (`applyInvalidation`): history dropped within `hard` blocks, shortened up to `radius` and in the sun shadow cone behind the edit
  (`shadowLen`). No cache scan or clear, no GPU cost measured (pass_primary 0.158 ms either way). Disable with
  `edits.invalidateCache = false`.
* Harness checks: `edit invalidation history`, `replayed once`, `edit shadow cone` (harness_s0339b.log).

## Scene capture and the captured-scene benchmark (s-0358)

Two things this session added: a captured-scene benchmark ("use the current scene later as a benchmark") and an
option that stops vanilla world rendering and lets TexelRT draw the world itself.

### Capture (`dev.texelrt.scene.SceneCapture`, F7 / "Capture scene" in the F8 screen)
* `RtController.captureScene()` re-meshes every section that is in the RT scene (`knownGpu`) and writes, GZIP-compressed:
  camera + the complete `FrameParams` of that moment, the block atlas and the labPBR normal/specular atlases as PNG
  (so the UVs in the meshes still resolve, and labPBR looks the same later), and per section: key, section coordinates,
  opaque/cutout triangle counts and the 32-byte vertex data (section-local, the layout the shaders expect).
  `FrameParams.time` is frozen to 0 so the water animation cannot make two runs differ. File:
  `<gamedir>/texelrt/captures/scene-<yyyyMMdd-HHmmss>.rtcap`. Sections are sorted by key, at most 4096 per capture.
* Needs the tracer enabled (it is the section list of the live scene). Entities are not captured (mobs are per-frame
  geometry); ghosts: the capture is taken on the render thread, so the game pauses for the capture time.
* Format: magic `RTELCAP1`, version, name, dimension, capture time, all FrameParams fields, three length-prefixed PNGs
  (atlas, labPBR normal, labPBR specular), section count, then the sections. `SceneCapture.read()` validates the counts,
  the vertex byte count against the triangle counts and caps the size of files from disk.

### Benchmark (`dev.texelrt.harness.CaptureBench`, headless, no Minecraft)
```
cd /home/artem/jev_gpu/neoforge_pt
HARNESS_MAIN=CaptureBench JAVA_OPTS='-Xmx3g -XX:MaxDirectMemorySize=3g' setsid -f bash harness.sh 960 540 cap_out scene.rtcap 24 40
HARNESS_MAIN=CaptureBench ... bash harness.sh 960 540 cap_out make:plains:cap_out/plains.rtcap   # synthetic capture, no file needed
```
* Uploads the captured sections/atlas (and labPBR atlases when present), then measures `RtRenderer.render()` at the
  captured camera ("static") and with a slowly drifting/turning camera ("moving"), sweeping: captured settings,
  fixed 2spp, paths=1, bounces=1, maxDist=128 and 1280x720/1920x1080/2560x1440. Prints per-stage GPU/CPU ms plus
  `cap_out/capture_bench.csv` and `cap_out/<capture>_captured.png`.
* The same file always renders the same scene, atlas, camera and flags, so two tracer versions can be compared directly.
* Captures without labPBR atlases have flags 1|4 (materials, emission) cleared and the run prints a note.
* `make:<preset>:<file>` writes a capture from a SceneBench preset (`plains, forest, caves, city, mega`) with the harness
  atlas and the preset's first camera view: that is the format round-trip test (works without Minecraft and without a
  real world) and gives a stable on-demand benchmark scene.
* Verified in s-0358 on the RTX 3060 (capbench_s0358.log): `make:plains` round trip, 208 sections / 220k triangles,
  captured (static, 960x540) GPU 0.89 ms = AS 10% | primary 30% | trace 39% | resolve 21%, wall 1.62 ms; fixed 2spp
  +115% GPU (adaptive sampling is the big lever), paths=1 +46%, bounces=1 -16%; resolution scaling 1.72 -> 1.06 ns/pixel
  at 1440p; moving camera +0.99 ms GPU (cold texel claims). A real in-game capture needs Artem's display session.

### Full override (`render.fullOverride`, F8 screen "Full override (no vanilla world)")
* `dev.texelrt.mixin.LevelRendererMixin` injects at the head of `LevelRenderer#renderLevel` (optional, `require = 0`).
  With the option on and the tracer healthy, `RtController.onVanillaLevelRenderStart()` renders the RT frame there and
  the injection cancels the vanilla world render, so terrain, entities, sky, clouds, weather and particles are not drawn
  at all; the HUD, the first-person hand and the menus stay vanilla. The RT pass has to start from the mixin because
  cancelling the level render also cancels the `RenderLevelStageEvent` hooks the mod normally draws in.
* The tracer needs nothing from the vanilla world render: chunk data comes from `ClientLevel`, mobs are rasterised by
  `EntityCapture` into their own buffer, the block atlas is an ordinary texture. If the RT frame fails in that frame,
  the controller returns false and vanilla draws instead of a black screen. With the option off (default) or the mixin
  not applied (another mod's level renderer), the mod keeps presenting the image over the vanilla frame as before.
* Only compile-checked on the box (gradle build, s-0358); the mixin target signature and the visual result still need a
  live client (see t-0129).

## Crash while the tracer runs (crash_reports/151226, s-0359)

**What the report is.** `crash_reports/151226/latest.log` ends silently 3 s after F9, right after `Saving and pausing game...`
(ESC). There is no Java exception: the JVM itself died. `hs_err_pid784.log` (in the game dir) says SIGSEGV in
`libnvidia-glcore.so.610.57.04+0xac18b7` in a *native* (non-Java) thread, `si_addr 0x7f39a8c00000` = exactly the end of a
`/dev/nvidiactl` mapping, with registers showing a copy loop a little past its end. So the NVIDIA GL driver's own worker
thread ran off the end of one of its buffers; nothing in Java threw.

**Not caused by the s-0358 capture / full-override work.** The same signature is in `hs_err_pid199.log` (20:29) and
`hs_err_pid198.log` (Dec 13), both from the December 13 jar; the crashed 20:52 run had `fullOverride = false` and the
capture code is only reachable from F7. A run with RT on lived 21 minutes with many pause-menu visits
(`debug-1.log.gz`, 20:30-20:51), so ESC is not a deterministic trigger: the driver crashes at random points while the
tracer is running (26 s / 76 s / 142 s elapsed in the three dumps).

**What was hardened (s-0359).** The only GL work the mod does with client buffers is the per-frame frame upload and the
atlas / entity-texture readbacks, and the fault signature is an out-of-bounds copy of exactly that kind. So:
* `GlPresenter` now sets the complete pixel-store state before its upload (`UNPACK_ROW_LENGTH`, `UNPACK_SKIP_PIXELS/ROWS`,
  `UNPACK_ALIGNMENT`, `SWAP_BYTES`, `LSB_FIRST`) instead of only `UNPACK_ALIGNMENT`. A stale row length left by other GL
  code makes the driver read past the end of our frame buffer; the same is now done for every readback
  (`GlPresenter.setPackState()` in the block-atlas readback and in `EntityCapture.rectFor`).
* Texture creation/binding/deletion goes through `GlStateManager` (`_genTexture`, `_texImage2D`, `_texSubImage2D`,
  `_texParameter`, `_deleteTexture`) instead of raw `GL11` calls, uploads happen on texture unit 0, and the presenter
  refuses to upload when the buffer is shorter than `w*h*4` (logs once, skips the frame).
* `EntityCapture.rectFor` skips textures that are not uploaded yet (`getId() <= 0`) and never binds an id it did not get.
* `-Dtexelrt.glCheck=true` drains `glGetError` after our uploads/readbacks; the first GL error is logged and disables the
  tracer through the normal failure path instead of pushing more work at the driver.
* New option `render.renderInMenus` (default **false**): while any `Screen` is open the tracer does nothing at all - no
  Vulkan submit, no frame upload, no helper jobs - so Minecraft's own menu rendering (the 1.21 blur post chain that is
  created the first time a screen opens) runs with the tracer idle. The pause menu then shows the vanilla world blurred
  behind it. Turning it on restores the old behaviour and is the direct test of whether a crash is menu-related.

**To verify (needs Artem's display session).** Copy `build/libs/texelrt-0.1.0.jar` into the game's `mods/`, start, F9,
wait, ESC. If it still dies, check the new `hs_err` for the same offset and try `-Dtexelrt.glCheck=true` plus
`renderInMenus = true` (keeps the tracer busy in menus) to see whether the GL error log or the menu path points at the
culprit. A driver-only workaround to try meanwhile: `render.cacheScaleExp = 2` (512 MB instead of the current 2 GiB), which
keeps far less VRAM allocated by Vulkan while GL is active.

### Pipelined tracing and texel-aware upscaler (s-0370)
* **Why:** live report: fullOverride off = 110 fps, on = 60 fps. RtRenderer.render() was submit + vkWaitForFences + readback, so the game thread idled during the whole trace and the GPU idled during the game thread work. With the vanilla world render gone there is nothing left to overlap with, so the costs added up. Root cause was inferred from the code, not measured live (no perf log from that run was available): read the "TexelRT perf: ... override X pipelined Y upscaler Z" line.
* **Fix:** render.pipelined (default true, F8 "Pipelined"): RtRenderer.submitFrame() records and submits without waiting; RtController presents the previous frame at the start of the next onRenderLevel via finishFrame(). One frame of extra latency on the RT image. Every mutator (putSection, setAtlas, setEntities, resize, descriptor updates, device idles) calls settle() first, which waits for the frame in flight. render() = submitFrame + finishFrame, so the harness is unchanged. In pipelined mode lastFrameNanos (governor input) is max(GPU total, CPU record+submit) instead of wall time.
* **Upscaler (rewritten s-0371: no blur / no interpolation):** render.texelAwareUpscaler (default false, F8 "Texel-aware upscaler"). pass_upscale.comp runs after resolve when the internal size is below the window: each output pixel rebuilds its view ray and intersects it with the planes of the 4 nearest internal samples. Candidates are samples whose texel contains the hit point; the nearest surface wins, ties go to the sample screen-closest to the output pixel. The output is a verbatim copy (one packed word from outPix) of that ONE sample: nothing is averaged, weighted or re-quantised. No candidate: the surface sample whose texel is closest to the hit (Chebyshev, capped at 3 half-texels); sky/entity/grazing: plain screen-nearest sample. Output is read back at window size (RtRenderer.setOutput). Harness: CaptureBench -Dcapbench.upscaleTest=true writes *_up_bilinear/_up_texel/_up_ref.png and prints how many output pixels carry a colour that does not exist in the internal frame (must be 0). Note: CaptureBench make: currently fails (SceneCapture.pngFromRgbaAlpha, atlas height changed in s-0368); use cap_s0358/plains.rtcap. Backup of the old blending shader: bak_s0371/pass_upscale.comp.

### Override fps ordering and one-sided leaves (s-0372)
* **Report (Artem):** override off/parallel off 141 fps, override ON/parallel off 92, override ON/parallel ON 100, override off/parallel ON 177. So pipelining gained +36 fps with the vanilla world render present, but only +8 with fullOverride.
* **Cause (code reading, not yet measured live):** in onRenderLevel the GPU sat idle after finishFrame() while the CPU did the GL present of the previous image, the entity capture and the frame parameters, and only then submitted the next frame. The vanilla world render used to hide that gap; with fullOverride nothing is left to hide it behind, so GPU time + CPU prep + present added up.
* **Fix:** entity capture and frameParams (CPU/GL only, no tracer state) now run BEFORE finishFrame(), i.e. while the previous frame is still on the GPU; the finished image is copied (about 0.2 ms) into a private buffer and the GL upload + draw runs AFTER submitFrame(), overlapping the new trace. If PBR/atlas state changes during the frame the params are rebuilt. perf line now has `wait` (ms the game thread blocked in finishFrame): wait close to rt gpu means GPU-bound, wait near 0 means CPU-bound.
* **Leaves, double faces:** closest-hit rays used gl_RayFlagsNone and treated back faces as hits, so a ray through a transparent leaf texel hit the inside of the same block's far face (vanilla back-face culls). SectionMesher now sets `INFO_ONESIDED` (0x2000) on every leaf quad except the single face kept on a leaf-leaf boundary (that one stands in for both blocks and stays two-sided); `traceClosest` (candidateSolidX(rq, true)) ignores ONESIDED triangles hit from behind. Shadow/SSS/water/translucent rays are unchanged (candidateSolid keeps the old behaviour).
* **Test:** Harness prints `one-sided culling: front visible, back culled, two-sided back visible -> OK`. Not yet seen in the live client.

### Merged leaf shell (s-0373)

* SectionMesher now drops a leaf face whenever the neighbouring block is also a `LeavesBlock` (both sides, no kept leaf-leaf face any more; neighbour is read from the level so section borders are handled). A leaf cluster is therefore one outer shell: faces only towards air, logs, glass and other non-leaf blocks. Every leaf quad is `INFO_ONESIDED`. Rays through a transparent texel of the outer layer no longer see leaf layers behind it (inside faces / back-side leaves).
* Side effect: canopy interior no longer adds extra cutout layers for sss/shadow rays (one layer per canopy side), so canopies are lighter than before. Not tested in live Minecraft; built with `./gradlew build --offline` (gradle_s0373.log). Backups: bak_s0373, texelrt-0.1.0.jar.pre_s0373.

## Spectral path tracing (s-0374)
`lighting.spectral` (default off; button "Spectral tracing" in the TexelRT screen): GI paths carry 4 wavelengths, RGB data is lifted to spectra and
projected back to sRGB before the texel cache (Frame UBO `u2.x` bit 6). Details, basis and expected colour differences: `docs/SPECTRAL.md`.
Harness has a `spectral vs RGB` check. Not tested in live Minecraft.

## Model-space texels for entities, block entities and Sable sub-levels (s-0445)

Entities used to be lit directly every frame and never entered the texel cache (their world-space texels change every frame).
Now they have a cache entry per **skin texel**, keyed in model space, so the lighting accumulates like terrain and follows the object.
* **Identity.** `EntityCapture` tags every captured quad with `qid` = hash(object tag, render type, quad ordinal inside the object); the tag
  is the entity id, or the block entity position (plus the sub-level UUID inside a Sable sub-level). The shader keys a texel by
  `hashKey(qid, floor(uv * atlasSize), side)` (`Hit.tk`, `traceClosest`), i.e. by the skin/atlas texel, independent of position and pose.
  The texel centre (the path origin) is found on the triangle plane from the uv derivatives (`Hit.tc`). `snapTexel` returns them for entities.
* **Vertex layout (dynamic geometry):** `info` = flags | history cap << 16, `pad` = block light | sky light << 4 | qid << 8. `qid == 0` = no
  model-space identity: the old direct lighting (`entityRadiance`) is used (also what `entities.texelCache = false` produces).
* **History cap.** Lighting around a moving texel changes, so `EntityCapture` compares each quad's vertices with the previous frame
  (world coordinates, per object + render type) and writes `cap = clamp(0.5 block / displacement, 2, 255)` frames (0 = did not move = keep all).
  `pass_primary.entityHistoryCap` clamps the texel's `count` (paths x cap when TexelAS is on) and its reflection history.
* **Secondary rays** (`radianceAt`, paths in `pass_trace`) read an entity texel from the cache (`entityBounce`) and fall back to direct
  lighting for texels that were never traced.
* **Block entities** (`entities.blockEntities`): chests, signs, beds, banners, skulls, shulker boxes ... are rendered by the vanilla
  `BlockEntityRenderDispatcher` into the same capture (chunks within `entities.range`). They stand still -> cap 0 -> fully converged.
* **Sable** (`entities.sable`, `SableBridge`, reflection on sable-companion, no compile dependency): an entity / block entity inside a sub-level plot
  is rendered in plot space and transformed with the sub-level's interpolated render pose (3x4 affine from `position/orientation/rotationPoint/scale`:
  `global = q * ((local - rotationPoint) * scale) + position`). Its texel ids do not contain the pose, so they survive the sub-level moving;
  the motion cap is measured in world space, so a drifting sub-level only shortens the history by how far it moves.
  **Not done:** the terrain blocks of a sub-level (they are plot chunks far away, never meshed); that needs rotated TLAS instances.
* Harness checks (`harness.sh`): model-space persistence (history kept after a 2 cm step: error 3.4 vs 7.5 cold), cap check, qid 0 fallback.
* Not verified live: all Minecraft-side code (`EntityCapture`, `SableBridge`) compiles (`gradlew build`) but was never run in a client.

## Glass, ice and water optics (s-0565)

`pass_resolve.comp` `traceDielectric()` walks every translucent surface in front of the primary hit with hardware ray queries, after
[Seb Lague's ray tracer](https://github.com/SebLague/Ray-Tracing): exact unpolarised Fresnel, Snell refraction, total internal reflection
and Beer-Lambert absorption. The view *through* glass and water is per pixel; mirror images stay one value per texel.
IOR: glass 1.52, ice 1.31, water 1.333. Clear glass and glass panes (tags `c:glass_blocks`, `c:glass_panes`) are glass too
(`INFO_CLEAR`). The first-person player is captured with `INFO_SELF` and is visible to mirror rays only (`traceMirror`).
Review scene: `./mcrun.sh test rt autotest/glass_s0565.txt`. Pre-change sources: `bak_s0565/`.

## Latent reconstruction (s-0575, u-0196): Reconstruction mode 3

F8 -> Reconstruction: **latent** (`reconstruct = 3`). Modes 0 off, 1 fitted and 2 neural (std) are unchanged; no preset selects 3.
Port of `latent_s0566/BEST_latent_z4_h8_nb32.pt`: every texel carries 4 learned numbers that its 32 neighbours read. Files:
`shaders/pass_reconlat.comp`, `latent_body.glsl`, `latent_net.glsl` (generated by `bak_s0575/latent_patch.py`). The latents
sit behind the filt buffer (+16 B per cache slot, allocated on first use; if it does not fit, the standard net is used).

Renderer benchmark, 9 held-out chamber views, 640x360 (`bak_s0575/reconeval.sh`, log `recon_s0575/bench.log`), PSNR dB:

| | 16 fr | 32 fr | 64 fr | moving | trace ms |
|---|---|---|---|---|---|
| history only, std | 29.20 | 30.57 | 32.40 | 28.40 | 2.42 |
| history only, latent | 30.29 | 32.28 | 34.10 | 29.35 | 3.31 |
| game-like, std | 30.33 | 32.02 | 33.88 | 29.02 | 2.37 |
| game-like, latent | 30.68 | 32.44 | 34.13 | 28.95 | 2.83 |

So: a clear gain where texels only have their own history, a small one with radiance cells + adaptive paths, none while moving
there, and it costs more. Experimental. The held-out views come from the same chamber session as the training data.

## Temporal capture (benchmark on a moving, changing scene)

F7 / `.rtcap` is one still frame. **F4** records the next 600 traced frames (press again to stop early) to
`texelrt/captures/sequence-<UTC>.rtseq`: everything the renderer receives, in order (sections and LOD tiles as they
change, entities and Flywheel geometry, atlases and labPBR maps, block-edit events, resolution) plus the full frame
parameters of every frame (camera, sun, sky, fog, water, held light, frost). Autotest: `record 300`, `record stop`.

Replay it without Minecraft:

    HARNESS_MAIN=SequenceBench bash harness.sh OUTDIR FILE.rtseq [pngEvery] [warmFrames]
    HARNESS_MAIN=SequenceBench bash harness.sh selftest OUTDIR STILL.rtcap

Output: `sequence_bench.csv` (per-frame times, counts, image CRC), `summary.txt`, PNGs. The adaptive sampler's
time budget is off during replay so every run does the same work (`-Dseqbench.keepBudget=true` keeps it).
Images repeat up to GPU scheduling noise in the light cache (a few dozen pixels), so compare them by PSNR, not CRC.

Limits: frames render at the recorded resolution; a recording starts from a cold light cache and far terrain
streams in over its first frames; starting one stalls the game briefly; the format stores what the renderer takes,
so a change to the vertex layout needs new recordings. Files hold game and resource-pack textures: do not publish them.
