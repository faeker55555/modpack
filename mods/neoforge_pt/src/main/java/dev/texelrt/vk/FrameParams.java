package dev.texelrt.vk;

/** Everything the renderer needs for one frame. Plain data, no Minecraft types. */
public final class FrameParams {
    /** Camera position in world space (double precision; the GPU works camera-relative). */
    public double camX, camY, camZ;
    public float[] right = {1, 0, 0};
    public float[] up = {0, 1, 0};
    public float[] forward = {0, 0, -1};
    /** tan(vertical fov / 2) */
    public float tanHalfFovY = 0.6f;
    /** Unit vector towards the active light (sun, or moon at night). */
    public float[] lightDir = {0.3f, 0.8f, 0.2f};
    /** Light colour in E/pi units (a white surface facing the light gets exactly this radiance). */
    public float[] lightColor = {3.0f, 2.85f, 2.6f};
    public float dayFactor = 1.0f;
    public float skyIntensity = 1.0f;
    public float exposure = 1.0f;
    public float emissionScale = 10.0f;
    public float texelsPerBlock = 16.0f;
    public float historyCap = 48.0f;
    /** Texel LOD (s-0458): flat block faces further than this many blocks are lit on a coarser grid (T/2, T/4 ... down to 1 texel per block, one level per doubling
     *  of the distance) and shown as interpolated virtual texels on the full T grid. <= 0 = off. */
    public float lodStart = 0f;
    /** Deepest LOD level (1..4): level L lights floor(texelsPerBlock / 2^L) texels per block (min 1). */
    public int lodMaxLevel = 4;
    public float lodBlend = 0.6f;
    public int bounces = 3;
    /** s-0537: light the player carries (torch, lantern ...): position relative to the camera, reach in blocks (0 = none), colour x strength (E/pi at 1 block). One shadow ray per
     *  texel in the resolve pass, never cached, so it follows the hand without lag. */
    public float[] heldPos = {0, 0, 0};
    public float heldRadius = 0f;
    public float[] heldColor = {0, 0, 0};
    /** s-0666: glowing dropped items as point lamps (xyz + reach, rgb), and the distance where the far haze is complete. */
    public int itemLights;
    public final float[] itemPos = new float[32], itemColor = new float[32];
    public final float[] hazeEnd = new float[32];
    public boolean haze;
    /** s-0537: 0 dry .. 1 soaked: surfaces that see the sky darken, flat ones collect puddles that mirror the world. */
    public float wetness = 0f;
    /** s-0537: sunlight takes the colour of stained glass and fades with the water above a texel; caustics = moving light pattern under water (needs sunFilter). */
    public boolean sunFilter = false, caustics = false;
    /** s-0540: 0 = even light under water, 1 = full focusing. Only the light on the ground: the water surface keeps its vanilla texture and stays flat. */
    public float causticStrength = 0.3f;
    /** s-0544: strength of the texel-level glitter on snow (0 = off, 1 = default, 2 = very sparkly). */
    public float snowSparkle = 1.0f;
    /** s-0686: faek_frost column data (null = mod absent), its change counter and the amount beyond the window. */
    public int[] frost;
    public int frostVersion;
    public float frostFar;
    /** s-0704: snowfall around the camera 0..1, drawn as traced flakes. */
    public float snowfall;
    public int[] frostShips;
    public int pathsPerTexel = 2;
    /** TexelAS adaptive sampling: per-texel paths from convergence state (pathsPerTexel then only scales the history capacity, history x pathsPerTexel paths). */
    public boolean adaptive = true;
    /** Paths per texel and frame for fresh / invalidated / noisy texels (1..15). */
    public int adaptiveMaxPaths = 8;
    /** Target relative standard error of the cached radiance (0.05 = 5 %). */
    public float adaptiveTarget = 0.05f;
    /** A converged texel traces one probe path every this many frames on average. */
    public int adaptiveProbePeriod = 16;
    /** A texel tries to close its sample deficit within this many frames. */
    public int adaptiveHorizon = 4;
    /** z-score of a probe against the cached mean that counts as an outlier (two in a row = real change). */
    public float adaptiveOutlierK = 5.0f;
    /** Optional pass_trace GPU time budget in ms (0 = off); the spp budget scale is throttled to stay under it. */
    public float adaptiveBudgetMs = 0f;
    /** Scale the burst down (to 30 %) with camera speed: fast turns reveal many texels that are only visible for a few frames. */
    public boolean adaptiveMotionThrottle = true;
    /** 0 final, 1 albedo, 2 normal, 3 texel ids, 4 history length, 5 irradiance, 6 material, 7 reflection history length, 8 subsurface */
    public int debugView = 0;
    /** Sections further than this (blocks) are left out of the TLAS; <= 0 = no limit. */
    public double maxDistance = 0;
    /** bit 0 labPBR materials (normal/AO/smoothness/F0), bit 1 glossy reflections, bit 2 labPBR emission. */
    public int pbrFlags = 0;
    public float normalStrength = 1.0f;
    public float aoStrength = 1.0f;
    public float reflectionStrength = 1.0f;
    /** pbrFlags bit 3 (8): water surfaces, bit 4 (16): texel-perfect reflections / specular. */
    public static final int FLAG_WATER = 8, FLAG_TEXEL_PERFECT = 16;
    /** pbrFlags bit 5 (32): translucent glass / ice (alpha blended layers found by a mask-gated ray), bit 6 (64): labPBR subsurface scattering (_s blue >= 65). */
    public static final int FLAG_GLASS = 32, FLAG_SSS = 64;
    /** Seconds, drives the water animation. */
    public float time = 0f;
    /** The camera is inside water: underwater fog. */
    public boolean submerged = false;
    /** The camera is inside lava: opaque orange fog. */
    public boolean lavaSubmerged = false;
    /** Multiple importance sampling: emissive-light NEE + sun-cone NEE combined with BSDF sampling (power heuristic). false = BSDF sampling only. */
    public boolean mis = true;
    /** Spatial + temporal reuse of light samples between neighbouring texels (texel light reservoirs, needs mis and an uncapped light list). */
    /** Spectral path tracing (s-0374): GI paths carry 4 wavelengths, RGB scene data is lifted to spectra on the fly (u2.x bit 6). */
    public boolean spectral = false;
    public boolean spatialReuse = false;   // off by default: unbiased but no measured gain in the harness scenes, ~1.9x pass_trace (s-0341)
    /** s-0534: bounced light is read from a small world-space table of radiance cells (half a block face each) instead of being traced to the end. */
    public boolean radianceCells = false;
    /** ReGIR world-space light grid (shaders/regir.glsl): receiver-aware choice among many lights, one shadow ray per path vertex. */
    public boolean regir = true;
    /** s-0534: physically based sky (atmospheric scattering table, square sun / moon, stars) instead of the two-colour gradient. */
    public boolean physicalSky = false;
    /** s-0534: block clouds at y = 192 (needs physicalSky). */
    public boolean clouds = false;
    /** s-0534: 0 clear .. 1 rain clouds everywhere (physicalSky / clouds). */
    public float overcast = 0f;
    /** s-0534: 0 = simple ACES curve, 1 = full ACES RRT + ODT fit (highlights roll off to white, hues stay put). */
    public int toneMap = 0;
    /** s-0534: eye adaptation: the exposure follows the average brightness of the picture (partial, limited range). */
    public boolean autoExposure = false;
    /** s-0534: fog from a small camera-aligned grid marched once per frame instead of per-pixel marching (needs fogDensity > 0). */
    public boolean fogFroxels = false;
    /** s-0534: texel-space reconstruction: young / noisy texels borrow light from coplanar neighbour texels until their own history is good.
     *  0 off, 1 = filter with fitted constants, 2 = small trained net (161 weights) that rates the neighbours. Both measured in docs/RECONSTRUCTION.md.
     *  3 = latent-channel net (s-0575 port of latent_s0566). */
    public int reconstruct = 0;
    /** s-0578: reconstruction stays on for converged texels too (smooth look everywhere it applies), instead of handing over to the texel's raw mean. */
    public boolean reconstructAlways = false;
    /** Volumetric fog: extinction per block at the base height (0 = off), multiplier for enclosed (cave) air, base world height, march steps. */
    public float fogDensity = 0f;
    public float fogCaveMul = 3f;
    public float fogBaseY = 64f;
    public int fogSteps = 6;
    /** Fog from the world-space cell cache (cheap, temporally stable); false = legacy per-pixel march with 3 shadow rays per step. */
    public boolean fogCache = true;
    /** Cached fog: exact 8-cell trilinear read (slower) instead of one stochastically chosen corner per step. */
    public boolean fogTrilinear = false;
    /** Water medium (s-0367): volume march steps per water segment (0 = single-step Beer-Lambert), vanilla look, refraction. */
    public int waterSteps = 6;
    public int waterSunSamples = 1;
    public boolean waterVanilla = true;
    public boolean waterRefraction = false;
    public float waterDensity = 1.0f;
    public float waterReflectScale = 0.35f;

    /** Deep copy (used by the captured-scene benchmark, which varies one field at a time off the captured frame). */
    public FrameParams copy() {
        FrameParams p = new FrameParams();
        p.camX = camX; p.camY = camY; p.camZ = camZ;
        p.right = right.clone(); p.up = up.clone(); p.forward = forward.clone();
        p.tanHalfFovY = tanHalfFovY;
        p.lightDir = lightDir.clone(); p.lightColor = lightColor.clone();
        p.dayFactor = dayFactor; p.skyIntensity = skyIntensity;
        p.exposure = exposure; p.emissionScale = emissionScale;
        p.texelsPerBlock = texelsPerBlock; p.historyCap = historyCap; p.lodStart = lodStart; p.lodMaxLevel = lodMaxLevel; p.lodBlend = lodBlend;
        p.bounces = bounces; p.pathsPerTexel = pathsPerTexel;
        p.adaptive = adaptive; p.adaptiveMaxPaths = adaptiveMaxPaths; p.adaptiveTarget = adaptiveTarget;
        p.adaptiveProbePeriod = adaptiveProbePeriod; p.adaptiveHorizon = adaptiveHorizon;
        p.adaptiveOutlierK = adaptiveOutlierK; p.adaptiveBudgetMs = adaptiveBudgetMs;
        p.adaptiveMotionThrottle = adaptiveMotionThrottle;
        p.debugView = debugView; p.maxDistance = maxDistance; p.pbrFlags = pbrFlags;
        p.normalStrength = normalStrength; p.aoStrength = aoStrength; p.reflectionStrength = reflectionStrength;
        p.time = time; p.submerged = submerged; p.lavaSubmerged = lavaSubmerged;
        p.mis = mis; p.regir = regir; p.spatialReuse = spatialReuse; p.spectral = spectral;
        p.radianceCells = radianceCells; p.reconstruct = reconstruct; p.reconstructAlways = reconstructAlways;
        p.overcast = overcast;
        p.physicalSky = physicalSky; p.clouds = clouds; p.toneMap = toneMap; p.autoExposure = autoExposure; p.fogFroxels = fogFroxels;
        p.fogDensity = fogDensity; p.fogCaveMul = fogCaveMul; p.fogBaseY = fogBaseY;
        p.fogSteps = fogSteps; p.fogCache = fogCache; p.fogTrilinear = fogTrilinear;
        p.waterSteps = waterSteps; p.waterSunSamples = waterSunSamples; p.waterVanilla = waterVanilla;
        p.waterRefraction = waterRefraction; p.waterDensity = waterDensity; p.waterReflectScale = waterReflectScale;
        return p;
    }
}
