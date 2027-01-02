package dev.texelrt.mc;

import net.neoforged.neoforge.common.ModConfigSpec;

public final class RtConfig {
    public static final ModConfigSpec SPEC;
    public static final ModConfigSpec.DoubleValue RESOLUTION_SCALE;
    public static final ModConfigSpec.BooleanValue DYNAMIC_RESOLUTION;
    public static final ModConfigSpec.BooleanValue TERRAIN_LOD;
    public static final ModConfigSpec.IntValue TERRAIN_LOD_CHUNKS;
    public static final ModConfigSpec.DoubleValue DYNAMIC_BUDGET_MS;
    public static final ModConfigSpec.DoubleValue DYNAMIC_MIN_SCALE;
    public static final ModConfigSpec.BooleanValue PERF_LOG;
    public static final ModConfigSpec.IntValue RADIUS_CHUNKS;
    public static final ModConfigSpec.IntValue VERTICAL_SECTIONS;
    public static final ModConfigSpec.IntValue BOUNCES;
    public static final ModConfigSpec.IntValue PATHS_PER_TEXEL;
    public static final ModConfigSpec.DoubleValue EXPOSURE;
    public static final ModConfigSpec.DoubleValue EMISSION_SCALE;
    public static final ModConfigSpec.IntValue TEXELS_PER_BLOCK;
    public static final ModConfigSpec.BooleanValue LOD_ENABLED;
    public static final ModConfigSpec.IntValue LOD_START, LOD_MAX_LEVEL;
    public static final ModConfigSpec.DoubleValue LOD_BLEND;
    public static final ModConfigSpec.IntValue HISTORY;
    public static final ModConfigSpec.BooleanValue FULL_OVERRIDE;
    public static final ModConfigSpec.BooleanValue PIPELINED;
    public static final ModConfigSpec.BooleanValue UPSCALER;
    public static final ModConfigSpec.BooleanValue RENDER_IN_MENUS;
    public static final ModConfigSpec.IntValue MESH_BUDGET_PER_TICK;
    public static final ModConfigSpec.IntValue UPLOAD_BUDGET_PER_FRAME;
    public static final ModConfigSpec.IntValue CACHE_SCALE_EXP;
    public static final ModConfigSpec.BooleanValue ADAPTIVE_ENABLED;
    public static final ModConfigSpec.IntValue ADAPTIVE_MAX_PATHS;
    public static final ModConfigSpec.DoubleValue ADAPTIVE_TARGET;
    public static final ModConfigSpec.IntValue ADAPTIVE_PROBE;
    public static final ModConfigSpec.DoubleValue ADAPTIVE_BUDGET_MS;
    public static final ModConfigSpec.BooleanValue ADAPTIVE_MOTION;
    public static final ModConfigSpec.BooleanValue PBR_ENABLED;
    public static final ModConfigSpec.DoubleValue PBR_NORMAL_STRENGTH;
    public static final ModConfigSpec.DoubleValue PBR_AO_STRENGTH;
    public static final ModConfigSpec.BooleanValue PBR_REFLECTIONS;
    public static final ModConfigSpec.DoubleValue PBR_REFLECTION_STRENGTH;
    public static final ModConfigSpec.BooleanValue PBR_EMISSION;
    public static final ModConfigSpec.BooleanValue TEXEL_PERFECT_REFLECTIONS;
    public static final ModConfigSpec.BooleanValue WATER_ENABLED;
    public static final ModConfigSpec.IntValue WATER_VOLUME_STEPS;
    public static final ModConfigSpec.IntValue WATER_SUN_SAMPLES;
    public static final ModConfigSpec.BooleanValue WATER_VANILLA;
    public static final ModConfigSpec.BooleanValue WATER_REFRACTION;
    public static final ModConfigSpec.DoubleValue WATER_DENSITY;
    public static final ModConfigSpec.DoubleValue WATER_REFLECTION;
    public static final ModConfigSpec.BooleanValue GLASS_ENABLED;
    public static final ModConfigSpec.BooleanValue ICE_MIRROR;
    public static final ModConfigSpec.BooleanValue PBR_SSS;
    public static final ModConfigSpec.BooleanValue ENTITIES_ENABLED;
    public static final ModConfigSpec.IntValue ENTITY_RANGE;
    public static final ModConfigSpec.BooleanValue ENTITY_TEXELS, BLOCK_ENTITIES_ENABLED, SABLE_ENABLED, FLYWHEEL_OFF, FLYWHEEL_NATIVE, SABLE_TERRAIN;
    public static final ModConfigSpec.BooleanValue MIS_ENABLED;
    public static final ModConfigSpec.BooleanValue REGIR;
    public static final ModConfigSpec.BooleanValue SPATIAL_REUSE;
    public static final ModConfigSpec.BooleanValue SPECTRAL;
    public static final ModConfigSpec.BooleanValue FOG_ENABLED;
    public static final ModConfigSpec.DoubleValue FOG_DENSITY;
    public static final ModConfigSpec.DoubleValue FOG_CAVE_MULT;
    public static final ModConfigSpec.IntValue FOG_STEPS;
    public static final ModConfigSpec.BooleanValue FOG_CACHE;
    public static final ModConfigSpec.BooleanValue INVALIDATE_ON_EDIT;
    public static final ModConfigSpec.IntValue EDIT_SYNC_WAIT_MS;
    public static final ModConfigSpec.BooleanValue HUD_SHOW;
    /** s-0534: the "RTX" generation: see docs/RECONSTRUCTION.md and the README section of the same name. */
    public static final ModConfigSpec.BooleanValue RADIANCE_CELLS, PHYSICAL_SKY, CLOUDS, AUTO_EXPOSURE, FOG_FROXELS, AUTO_MATERIALS;
    public static final ModConfigSpec.IntValue RECONSTRUCT, TONE_MAP;
    public static final ModConfigSpec.BooleanValue RECONSTRUCT_ALWAYS;
    /** s-0537: presentation and direct-light features, see README "What moves in front of the traced world". */
    public static final ModConfigSpec.BooleanValue ZERO_COPY, WORLD_OVERLAY, HELD_LIGHT, SUN_FILTER, CAUSTICS, WET_GROUND;
    public static final ModConfigSpec.DoubleValue HELD_STRENGTH, CAUSTIC_STRENGTH, SNOW_SPARKLE;

    /** Cache entries at scale x1 = 2^21 (64 MB). */
    public static final int BASE_CACHE_BITS = 21;

    static {
        ModConfigSpec.Builder b = new ModConfigSpec.Builder();
        b.push("render");
        RESOLUTION_SCALE = b.comment("Internal resolution relative to the window (the MAXIMUM when dynamicResolution is on)").defineInRange("resolutionScale", 0.5, 0.2, 1.0);
        DYNAMIC_RESOLUTION = b.comment("Dynamic internal resolution: every frame the tracer measures its own wall time and lowers the internal",
                "resolution while it is over dynamicBudgetMs, then raises it back towards resolutionScale when there is headroom.",
                "The presenter stretches the image to the window, so this only costs sharpness. This is the knob for real in-game fps:",
                "at 1080p with resolutionScale 1.0 and the quality settings the tracer alone can take 30 ms per frame, which with vsync on",
                "means every frame misses the refresh period (30 fps instead of 60).").define("dynamicResolution", true);
        DYNAMIC_BUDGET_MS = b.comment("Target wall time of the ray traced frame in ms when dynamicResolution is on.",
                "Leave room for the game's own frame: 16.7 ms (60 fps) - about 8 ms for vanilla rendering and presentation.")
            .defineInRange("dynamicBudgetMs", 8.0, 2.0, 33.0);
        DYNAMIC_MIN_SCALE = b.comment("Lowest internal resolution the dynamic governor may pick, relative to the window.").defineInRange("dynamicMinScale", 0.4, 0.2, 1.0);
        PERF_LOG = b.comment("Log one 'TexelRT perf:' line every 5 s while the tracer runs: internal resolution and scale, ray traced wall",
                "and GPU ms per pass, the game's frame interval and fps, sections / triangles, entity triangles.")
            .define("perfLog", true);
        BOUNCES = b.defineInRange("bounces", 3, 1, 8);
        PATHS_PER_TEXEL = b.comment("Paths traced per visible texel per frame").defineInRange("pathsPerTexel", 2, 1, 16);
        EXPOSURE = b.defineInRange("exposure", 0.8, 0.05, 8.0);
        EMISSION_SCALE = b.comment("Radiance of a light-level-15 block").defineInRange("emissionScale", 10.0, 0.0, 100.0);
        TEXELS_PER_BLOCK = b.comment("Texel grid density; match the resource pack resolution (16 = vanilla)").defineInRange("texelsPerBlock", 16, 1, 128);
        LOD_ENABLED = b.comment("Texel LOD (s-0458): flat block faces far from the camera are lit on a coarser texel grid (16 -> 8 -> 4 -> 2 -> 1 texels per block, one level per doubling of the distance),",
            "so a cache texel never shrinks below ~2 pixels. The picture keeps the texelsPerBlock look: every full-resolution (virtual) texel gets the bilinearly interpolated",
            "light of the coarse texels around it (an 8x8 lit face is displayed as 16x16 texels). Fewer cache texels, less tracing and cache pressure far away.").define("lod", true);
        LOD_START = b.comment("Distance in blocks where the first LOD level starts (level n starts at start * 2^(n-1))").defineInRange("lodStart", 24, 4, 512);
        LOD_MAX_LEVEL = b.comment("Deepest LOD level: level L lights texelsPerBlock / 2^L texels per block (4 = down to 1 for 16)").defineInRange("lodMaxLevel", 4, 1, 4);
        LOD_BLEND = b.comment("s-0543: width of the dithered transition between two texel LOD levels, in levels (0 = hard rings as before). Each block face flips level on its own, so the seam is a block-granular dither, not a line").defineInRange("lodBlend", 0.6, 0.0, 2.5);
        TERRAIN_LOD = b.comment("Terrain LOD (s-0459): draw terrain beyond the chunks Minecraft has loaded, from the integrated server's saved region files,",
            "as height-field tiles in 6 distance rings (cells of 1, 2, 4 ... 32 blocks). Needs a singleplayer world; unexplored (never generated) chunks stay empty.").define("terrainLod", true);
        TERRAIN_LOD_CHUNKS = b.comment("Terrain LOD range in chunks (16 blocks each), up to 256").defineInRange("terrainLodChunks", 256, 16, 256);
        HISTORY = b.comment("Max frames averaged per cached texel").defineInRange("history", 48, 1, 1024);
        RENDER_IN_MENUS = b.comment("Keep ray tracing behind menus that pause the game, too. Off (default): they show the last traced picture, frozen. Chat, inventories and the TexelRT",
                "options keep tracing either way as long as frames stay in video memory (effects.zeroCopyPresent). What follows describes the host memory path:",
                "Off (default): while any screen is open the tracer does nothing at all - no Vulkan submit, no frame upload to GL,",
                "so the game's own menu rendering (the blur post chain) runs with the tracer idle. The pause menu then shows the",
                "vanilla world blurred behind it instead of the ray traced frame. Also the easiest way to test whether a driver crash",
                "is tied to the menu: turn it on and open the pause menu again.").define("renderInMenus", false);
        FULL_OVERRIDE = b.comment("Full override: skip the vanilla world render (terrain, entities, sky, clouds, weather, particles) and let TexelRT draw the whole world.",
                "The ray traced image then is the world, not an overlay on top of a frame nobody needs; the HUD, the hand and the menus stay vanilla.",
                "Needs the optional LevelRenderer mixin (see latest.log / README); if it does not apply, the image is still drawn over the vanilla frame as before.",
                "On by default since s-0537: particles, weather, outlines and Create's machines work with it, and the game no longer renders a world nobody sees.").define("fullOverride", true);
        PIPELINED = b.comment("Pipelined tracing (s-0370): the frame is submitted to the GPU without waiting and its image is shown at the start of the next game frame,",
                "so the GPU traces while the game thread does the HUD, the hand, the swap, the next tick and the frame preparation, instead of one waiting for the other.",
                "Costs one frame (about one refresh) of extra latency on the ray traced image. Matters most with fullOverride, where there is no vanilla world render left to overlap with.",
                "false = old behaviour: submit, wait, present in the same frame.").define("pipelined", true);
        UPSCALER = b.comment("Texel-aware upscaler (s-0370, rewritten s-0371): when the internal resolution is below the window (resolutionScale / dynamic resolution), upscale on the GPU",
                "with NO blur and NO interpolation: each output pixel copies exactly one internal sample, chosen by the texel grid (the sample whose texel contains the point",
                "the pixel really sees, nearest surface first). No colours are averaged, so texel borders stay crisp and nothing bleeds across silhouettes.",
                "false = the presenter stretches the internal image with bilinear filtering.").define("texelAwareUpscaler", false);
        b.pop();
        b.push("cache");
        CACHE_SCALE_EXP = b.comment("World texel cache size as a power of two relative to the default (0 = x1 = 2M entries / 128 MB, -1 = x1/2, 1 = x2 ... 4 = x16 = 32M entries / 2 GiB).",
            "Larger caches hold more texels before older ones get evicted; applying a new size clears the cache. Reduced automatically if the GPU cannot fit it.")
            .defineInRange("cacheScaleExp", 1, -5, 4);
        b.pop();
        b.push("adaptive");
        ADAPTIVE_ENABLED = b.comment("TexelAS: every cached texel decides how many paths it needs from its own noise estimate. Converged texels trace (almost) nothing,",
            "new / edited / noisy texels get a burst. false = fixed render.pathsPerTexel for every visible texel.").define("enabled", true);
        ADAPTIVE_MAX_PATHS = b.comment("Most paths one texel may trace per frame (burst for freshly seen or invalidated texels)").defineInRange("maxPaths", 8, 1, 15);
        ADAPTIVE_TARGET = b.comment("Target relative standard error of cached light. Lower = cleaner but more rays (0.04 ~ very clean, 0.1 ~ visibly grainy)").defineInRange("targetError", 0.05, 0.01, 0.5);
        ADAPTIVE_PROBE = b.comment("A converged texel traces one probe path every N frames on average (detects unnoticed lighting changes)").defineInRange("probePeriod", 16, 1, 240);
        ADAPTIVE_MOTION = b.comment("Throttle the burst for newly seen texels while the camera turns / moves fast (they are only visible for a few frames); full strength when the camera slows down").define("motionThrottle", true);
        ADAPTIVE_BUDGET_MS = b.comment("GPU time limit in ms for the path tracing pass when many texels appear at once (fast turn, teleport, chunks popping in). What a calm scene needs all the time is never cut. 0 = unlimited").defineInRange("budgetMs", 8.0, 0.0, 50.0);
        b.pop();
        b.push("world");
        RADIUS_CHUNKS = b.comment("Horizontal radius (chunks) of geometry kept in the ray tracing scene").defineInRange("radiusChunks", 6, 2, 24);
        VERTICAL_SECTIONS = b.comment("Vertical section radius around the camera").defineInRange("verticalSections", 3, 1, 12);
        MESH_BUDGET_PER_TICK = b.defineInRange("meshBudgetPerTick", 3, 1, 32);
        UPLOAD_BUDGET_PER_FRAME = b.comment("BLAS builds per frame").defineInRange("uploadBudgetPerFrame", 6, 1, 64);
        b.pop();
        b.push("pbr");
        PBR_ENABLED = b.comment("Read labPBR 1.3 material textures (<name>_n.png / <name>_s.png) from the active resource packs")
            .define("enabled", true);
        PBR_NORMAL_STRENGTH = b.comment("Scales the xy part of labPBR normal maps (0 = flat, 1 = as authored)")
            .defineInRange("normalStrength", 1.0, 0.0, 2.0);
        PBR_AO_STRENGTH = b.comment("How much the baked ambient occlusion (normal map blue channel) darkens indirect light")
            .defineInRange("aoStrength", 1.0, 0.0, 1.0);
        PBR_REFLECTIONS = b.comment("Trace one glossy reflection ray per pixel for smooth / metallic materials (looked up in the texel cache)")
            .define("reflections", true);
        PBR_REFLECTION_STRENGTH = b.defineInRange("reflectionStrength", 1.0, 0.0, 2.0);
        PBR_EMISSION = b.comment("Use the alpha channel of _s textures as per-pixel emission").define("emission", true);
        TEXEL_PERFECT_REFLECTIONS = b.comment("Reflections / specular use the texel centre (view vector, ray origin, noise seed) so every texel reflects one constant thing")
            .define("texelPerfectReflections", true);
        PBR_SSS = b.comment("labPBR subsurface scattering (_s blue 65..255): backlit leaves / wool / wax transmit sun through the thin layer.",
                "Costs one extra shadow ray per frame only for subsurface texels that face away from the sun.")
            .define("subsurfaceScattering", true);
        b.pop();
        b.push("water");
        WATER_ENABLED = b.comment("Ray traced water: animated per-texel normals, Fresnel reflection, volumetric absorption + in-scatter, sun glints")
            .define("enabled", true);
        WATER_VOLUME_STEPS = b.comment("Water is a volume: the transmitted ray is marched through the water body in this many steps",
                "(absorption + in-scatter towards the biome water colour, up to the far water surface or the solid hit).",
                "0 = the old single Beer-Lambert step to the first opaque hit.")
            .defineInRange("volumeSteps", 6, 0, 32);
        WATER_SUN_SAMPLES = b.comment("Shadow rays towards the sun inside the water volume per pixel and frame (0 = in-scatter without shadows;",
                "1 or 2 is enough, the surface texture hides the noise).").defineInRange("volumeSunSamples", 1, 0, 4);
        WATER_VANILLA = b.comment("Vanilla look: the water surface shows Minecraft's own water texture (the water_still sprite of the block atlas,",
                "animated inside its sprite rectangle) tinted by the biome water colour, with the sprite's own 70 % alpha and a weak mirror term,",
                "i.e. you mostly see the blue tinted surface with the bottom faintly showing through - like vanilla. Off = physical Fresnel surface.")
            .define("vanillaLook", true);
        WATER_REFRACTION = b.comment("Refract the view through the water surface (physical). Vanilla does not bend what is behind the water;",
                "off keeps the ray straight through the surface (still absorbed and scattered by the volume).").define("refraction", false);
        WATER_DENSITY = b.comment("Multiplier on the water extinction derived from the biome water colour (1 = default: red is gone in ~4 blocks,",
                "blue in ~30; 0.5 = much clearer water).").defineInRange("density", 1.0, 0.1, 4.0);
        WATER_REFLECTION = b.comment("Strength of the Fresnel mirror term on the water surface (vanilla has none: 0.35 keeps a hint at grazing angles,",
                "1.0 is the physical value).").defineInRange("reflectionScale", 0.35, 0.0, 1.0);
        b.pop();
        b.push("glass");
        GLASS_ENABLED = b.comment("Translucent glass / ice / slime: alpha blended coloured layers (up to 2) with Fresnel reflections and sun glints.",
                "Off = they behave like alpha tested cutouts. Sections without translucent blocks or water pay (almost) nothing.")
            .define("enabled", true);
        ICE_MIRROR = b.comment("Ice is a solid block that reflects through its specular map like other shiny blocks (cheaper).",
                "Off = see-through, refracting ice.")
            .define("iceMirror", true);
        b.pop();
        b.push("lighting");
        MIS_ENABLED = b.comment("Multiple importance sampling: next-event estimation towards emissive blocks (lava, torches, glowstone ...) and the sun",
            "combined with cosine sampling by the power heuristic. Off = cosine sampling only (noisier around small bright lights).")
            .define("mis", true);
        REGIR = b.comment("ReGIR world-space light grid: resamples nearby visible lamps per 4-block cell instead of sampling the whole light list.")
            .define("regir", true);
        SPATIAL_REUSE = b.comment("Spatial reuse of light samples (ReSTIR-style reservoirs per cache texel, shared with coplanar neighbours and the previous frames).",
            "Experimental, off by default: unbiased in the harness but no measured gain yet. Needs MIS and an uncapped light list; costs 32 bytes of video memory per cache entry (64 MB at the default cache size).")
            .define("spatialReuse", false);
        SPECTRAL = b.comment("Spectral path tracing (s-0374): the global-illumination paths carry 4 wavelengths (380-700 nm) instead of an RGB triple.",
                "Every RGB albedo / light colour met on a path is lifted to a smooth spectrum, bounces multiply spectra, and the result is projected back to sRGB",
                "(CIE 1931 matching functions) before it enters the texel cache. Colour bleeding and saturated multi-bounce colours then follow spectral physics;",
                "grey surfaces and single-bounce colours are unchanged. Costs a little colour noise (wavelength sampling) and ~10-20 % of pass_trace.",
                "false = classic RGB throughput.").define("spectral", false);
        b.pop();
        b.push("rtx");
        RADIANCE_CELLS = b.comment("Bounced light is read from a small world-space table (half a block face per cell) instead of being traced to the end:",
            "cleaner light, more bounces, fewer rays. Not used together with lighting.spectral.").define("radianceCells", true);
        RECONSTRUCT = b.comment("Texel reconstruction: freshly seen texels borrow LIGHT (never colour) from neighbouring texels of the same surface until their own samples are good.",
            "0 = off (raw samples), 1 = fitted filter (best quality per ms), 2 = small neural net (about +0.4 dB, about +0.6 ms at 960x540).",
            "3 = experimental latent net: every texel also carries 4 learned numbers that neighbours read (32 neighbours, more VRAM).").defineInRange("reconstruct", 1, 0, 3);
        RECONSTRUCT_ALWAYS = b.comment("Keep the reconstruction filter on after a texel has converged: smoother everywhere, at the cost of very fine lighting detail.",
                "Off = converged texels show their own raw mean.").define("reconstructAlways", false);
        PHYSICAL_SKY = b.comment("Sky from atmospheric scattering with square sun, moon and stars. false = the old two-colour gradient.").define("physicalSky", true);
        CLOUDS = b.comment("Block clouds at y = 192 (needs physicalSky)").define("clouds", true);
        AUTO_EXPOSURE = b.comment("Eye adaptation: the exposure follows the brightness of the picture within limits").define("autoExposure", true);
        TONE_MAP = b.comment("0 = simple curve, 1 = filmic ACES (bright light rolls off to white, colours keep their hue)").defineInRange("toneMap", 1, 0, 1);
        AUTO_MATERIALS = b.comment("Derive texel-exact materials (metal, polish, relief, glow, translucency) for blocks that no labPBR resource pack covers").define("autoMaterials", true);
        b.pop();
        b.push("fog");
        FOG_ENABLED = b.comment("Volumetric fog: ray marched single scattering with sun, sky and emissive-block (lava) in-scattering")
            .define("enabled", true);
        FOG_DENSITY = b.comment("Extinction per block of the slight fog over the surface (0.004 = about 30% haze at 100 blocks)")
            .defineInRange("density", 0.004, 0.0, 0.2);
        FOG_CAVE_MULT = b.comment("Density multiplier for air with a roof above it (caves)").defineInRange("caveMultiplier", 3.0, 0.0, 30.0);
        FOG_STEPS = b.comment("Ray march steps per pixel (cached fog: ~0.2 shadow rays each, legacy march: 3)").defineInRange("steps", 10, 1, 24);
        FOG_CACHE = b.comment("Read in-scatter from a world-space cell cache shared by all pixels and frames (cell size grows with distance) instead of tracing 3 shadow rays per step and pixel")
            .define("cache", true);
        FOG_FROXELS = b.comment("March the fog once per frame in a small camera-aligned grid instead of for every pixel (about 5x cheaper at 1080p, same look)").define("froxels", true);
        b.pop();
        b.push("edits");
        INVALIDATE_ON_EDIT = b.comment("When a block is placed, broken or changes shape / light, drop the cached light of the texels near it (and in the sun shadow behind it) so they re-converge in a few frames instead of fading over the whole history length")
            .define("invalidateCache", true);
        EDIT_SYNC_WAIT_MS = b.comment("Longest time (ms) a frame waits for the geometry helper to return the meshes of a block edit, so the edit appears in the same frame (0 = never wait, it appears one or two frames later)")
            .defineInRange("syncWaitMs", 4, 0, 25);
        b.pop();
        b.push("entities");
        ENTITIES_ENABLED = b.comment("Put mobs, players and dropped items into the ray traced scene (shadows, reflections, water)")
            .define("enabled", true);
        ENTITY_RANGE = b.comment("Only entities closer than this many blocks are traced").defineInRange("range", 48, 8, 128);
        ENTITY_TEXELS = b.comment("Model-space texels: mobs, players, items and block entities get a stable texel cache entry per skin texel (keyed by entity id + quad + texel, not by world position), so their lighting accumulates like terrain and follows them around. Off = direct lighting every frame.")
            .define("texelCache", true);
        BLOCK_ENTITIES_ENABLED = b.comment("Trace block entities (chests, signs, beds, banners, skulls, shulker boxes, ...) too")
            .define("blockEntities", true);
        SABLE_ENABLED = b.comment("Sable sub-levels (needs the Sable mod): entities and block entities that live in a sub-level are drawn through its interpolated pose, with model-space texels")
            .define("sable", true);
        FLYWHEEL_OFF = b.comment("While the path tracer is on, switch Flywheel (Create) to its off backend in memory so Create kinetic blocks and contraptions are drawn by regular renderers that the tracer can capture. Restored when the tracer is off.")
            .define("flywheelOff", true);
        FLYWHEEL_NATIVE = b.comment("While the path tracer is on, run Flywheel (Create) on TexelRT's own capture backend (texelrt:capture) instead of switching it off: all instanced visuals (kinetic blocks, belts, contraptions, fluids, Sable sub-level visuals) are traced natively. Takes precedence over flywheelOff; needs a restart to register the backend.")
            .define("flywheelNative", true);
        SABLE_TERRAIN = b.comment("Trace the blocks of Sable sub-levels (moving structures, Create Aeronautics contraptions) as rotated instances")
            .define("sableTerrain", true);
        b.pop();
        b.push("effects");
        ZERO_COPY = b.comment("Hand finished frames to OpenGL inside video memory instead of copying them through host memory (needs external memory support in both drivers; falls back by itself).").define("zeroCopyPresent", true);
        WORLD_OVERLAY = b.comment("Draw what the tracer does not know on top of its image, hidden by the traced surfaces: particles, rain and snow, mining cracks, block outline, name tags, world border.").define("worldOverlay", true);
        HELD_LIGHT = b.comment("Torches, lanterns and other light sources in the player's hands light the world: one shadow ray per texel, no noise, no lag.").define("heldLight", true);
        HELD_STRENGTH = b.comment("Brightness of the carried light").defineInRange("heldLightStrength", 1.0, 0.1, 4.0);
        SUN_FILTER = b.comment("Sunlight takes the colour of the stained glass it passes, pixel by pixel, and fades with the depth of the water above a surface.").define("colouredSunlight", true);
        CAUSTICS = b.comment("Moving light pattern on surfaces under water (needs colouredSunlight)").define("caustics", true);
        CAUSTIC_STRENGTH = b.comment("How strongly the light under water is bundled: 0 = even, 1 = full. The water surface itself is never changed").defineInRange("causticStrength", 0.3, 0.0, 1.0);
        SNOW_SPARKLE = b.comment("Sun glitter on snow: tiny ice crystals flash one texel at a time as you move. 0 = off, 1 = default, 2 = very sparkly").defineInRange("snowSparkle", 1.0, 0.0, 2.0);
        WET_GROUND = b.comment("Rain darkens surfaces that see the sky and fills puddles that mirror the world").define("wetGround", true);
        b.pop();
        b.push("hud");
        HUD_SHOW = b.comment("Draw a small TexelRT performance overlay on the HUD: internal resolution and scale, the game's own fps,",
                "the ray traced wall and GPU time with the cost of each pass, and the scene size. Updates once a second;",
                "this is the honest number to judge 'does it run smoothly' by - it is measured, not guessed.").define("showPerf", false);
        b.pop();
        SPEC = b.build();
    }

    /** log2 of the number of cache entries for the current setting. */
    public static int cacheBits() {
        return Math.max(16, Math.min(25, BASE_CACHE_BITS + CACHE_SCALE_EXP.get()));
    }

    public static long cacheBytesFor(int bits) { return (1L << bits) * 64L; }

    private RtConfig() {}
}
