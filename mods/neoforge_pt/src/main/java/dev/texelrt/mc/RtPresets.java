package dev.texelrt.mc;

/**
 * Quality presets (s-0533, lane B). One named bundle of the settings that decide both the look and the
 * frame time, so "does it run smoothly on my card" is a choice in the options screen instead of eleven sliders.
 *
 * <p>Everything in here is applied live to the config; nothing here touches the UI or the light cache, so the
 * caller decides whether to reset it (the screen does, AutoTest does) - the cache holds radiance that was
 * accumulated with the previous bounce / path / texel-grid settings, so a preset change without a reset would
 * mix two different integrations in one image.
 *
 * <p>Purely a table over {@link RtConfig}: no rendering, no Vulkan, safe to call from anywhere on the client thread.
 */
public final class RtPresets {
    public static final String[] NAMES = { "Performance", "Balanced", "Quality", "Ultimate" };

    public static String name(int p) { return p >= 0 && p < NAMES.length ? NAMES[p] : "custom"; }

    /** What preset p is for, shown in the action bar when it is picked. */
    public static String describe(int p) {
        return switch (p) {
            case 0 -> "holds the frame on the 3060: 2 bounces, texel LOD early, no reflection rays";
            case 1 -> "the shipped default: 3 bounces, adaptive sampler, reflections on";
            case 2 -> "screenshot tier: 4 bounces, 3 paths/texel, longer history";
            case 3 -> "everything on: 5 bounces, neural texel reconstruction, longest integration";
            default -> "custom";
        };
    }

    /** Applies preset p (0..3) to the live config. Out of range leaves the config alone. */
    public static void apply(int p) {
        switch (p) {
            case 0 -> { // PERFORMANCE: the frame budget wins over the look
                RtConfig.RESOLUTION_SCALE.set(0.5);
                RtConfig.DYNAMIC_RESOLUTION.set(true);
                RtConfig.DYNAMIC_BUDGET_MS.set(6.0);
                RtConfig.UPSCALER.set(true);
                RtConfig.FULL_OVERRIDE.set(true);          // s-0537: vanilla's own world render would be painted over anyway
                RtConfig.BOUNCES.set(2);
                RtConfig.PATHS_PER_TEXEL.set(1);
                RtConfig.HISTORY.set(32);
                RtConfig.ADAPTIVE_MAX_PATHS.set(6);
                RtConfig.ADAPTIVE_TARGET.set(0.08);
                RtConfig.CACHE_SCALE_EXP.set(0);
                RtConfig.ADAPTIVE_BUDGET_MS.set(4.0);
                RtConfig.LOD_ENABLED.set(true);
                RtConfig.LOD_START.set(16);
                RtConfig.LOD_MAX_LEVEL.set(4);
                RtConfig.TERRAIN_LOD.set(true);
                RtConfig.TERRAIN_LOD_CHUNKS.set(128);
                RtConfig.RADIUS_CHUNKS.set(4);
                RtConfig.PBR_REFLECTIONS.set(false);
                RtConfig.PBR_SSS.set(false);
                RtConfig.SPECTRAL.set(false);
                RtConfig.SPATIAL_REUSE.set(false);
                RtConfig.FOG_STEPS.set(6);
                RtConfig.WATER_VOLUME_STEPS.set(4);
                RtConfig.WATER_SUN_SAMPLES.set(1);
                RtConfig.ENTITY_RANGE.set(32);
                rtx(1);
            }
            case 1 -> { // BALANCED: the shipped default
                RtConfig.RESOLUTION_SCALE.set(0.75);
                RtConfig.DYNAMIC_RESOLUTION.set(true);
                RtConfig.DYNAMIC_BUDGET_MS.set(8.0);
                RtConfig.UPSCALER.set(false);
                RtConfig.FULL_OVERRIDE.set(true);          // s-0537: vanilla's own world render would be painted over anyway
                RtConfig.BOUNCES.set(3);
                RtConfig.PATHS_PER_TEXEL.set(2);
                RtConfig.HISTORY.set(48);
                RtConfig.ADAPTIVE_MAX_PATHS.set(8);
                RtConfig.ADAPTIVE_TARGET.set(0.05);
                RtConfig.CACHE_SCALE_EXP.set(1);
                RtConfig.ADAPTIVE_BUDGET_MS.set(5.5);
                RtConfig.LOD_ENABLED.set(true);
                RtConfig.LOD_START.set(24);
                RtConfig.LOD_MAX_LEVEL.set(4);
                RtConfig.TERRAIN_LOD.set(true);
                RtConfig.TERRAIN_LOD_CHUNKS.set(256);
                RtConfig.RADIUS_CHUNKS.set(6);
                RtConfig.PBR_REFLECTIONS.set(true);
                RtConfig.PBR_REFLECTION_STRENGTH.set(1.0);
                RtConfig.PBR_SSS.set(true);
                RtConfig.SPECTRAL.set(false);
                RtConfig.SPATIAL_REUSE.set(false);
                RtConfig.FOG_STEPS.set(10);
                RtConfig.WATER_VOLUME_STEPS.set(6);
                RtConfig.WATER_SUN_SAMPLES.set(1);
                RtConfig.ENTITY_RANGE.set(48);
                rtx(1);
            }
            case 2 -> { // QUALITY
                RtConfig.RESOLUTION_SCALE.set(1.0);
                RtConfig.DYNAMIC_RESOLUTION.set(true);
                RtConfig.DYNAMIC_BUDGET_MS.set(12.0);
                RtConfig.UPSCALER.set(true);
                RtConfig.FULL_OVERRIDE.set(true);          // s-0537: vanilla's own world render would be painted over anyway
                RtConfig.BOUNCES.set(4);
                RtConfig.PATHS_PER_TEXEL.set(3);
                RtConfig.HISTORY.set(96);
                RtConfig.ADAPTIVE_MAX_PATHS.set(10);
                RtConfig.ADAPTIVE_TARGET.set(0.04);
                RtConfig.CACHE_SCALE_EXP.set(2);
                RtConfig.ADAPTIVE_BUDGET_MS.set(8.0);
                RtConfig.LOD_ENABLED.set(true);
                RtConfig.LOD_START.set(32);
                RtConfig.LOD_MAX_LEVEL.set(4);
                RtConfig.TERRAIN_LOD.set(true);
                RtConfig.TERRAIN_LOD_CHUNKS.set(256);
                RtConfig.RADIUS_CHUNKS.set(8);
                RtConfig.PBR_REFLECTIONS.set(true);
                RtConfig.PBR_REFLECTION_STRENGTH.set(1.0);
                RtConfig.PBR_SSS.set(true);
                RtConfig.SPECTRAL.set(false);
                RtConfig.SPATIAL_REUSE.set(false);
                RtConfig.FOG_STEPS.set(14);
                RtConfig.WATER_VOLUME_STEPS.set(10);
                RtConfig.WATER_SUN_SAMPLES.set(2);
                RtConfig.ENTITY_RANGE.set(64);
                rtx(1);
            }
            case 3 -> { // ULTIMATE: every feature, longest integration
                RtConfig.RESOLUTION_SCALE.set(1.0);
                RtConfig.DYNAMIC_RESOLUTION.set(true);
                RtConfig.DYNAMIC_BUDGET_MS.set(20.0);
                RtConfig.UPSCALER.set(true);
                RtConfig.FULL_OVERRIDE.set(true);          // s-0537: vanilla's own world render would be painted over anyway
                RtConfig.BOUNCES.set(5);
                RtConfig.PATHS_PER_TEXEL.set(4);
                RtConfig.HISTORY.set(192);
                RtConfig.ADAPTIVE_MAX_PATHS.set(12);
                RtConfig.ADAPTIVE_TARGET.set(0.03);
                RtConfig.CACHE_SCALE_EXP.set(2);
                RtConfig.ADAPTIVE_BUDGET_MS.set(12.0);
                RtConfig.LOD_ENABLED.set(true);
                RtConfig.LOD_START.set(48);
                RtConfig.LOD_MAX_LEVEL.set(4);
                RtConfig.TERRAIN_LOD.set(true);
                RtConfig.TERRAIN_LOD_CHUNKS.set(256);
                RtConfig.RADIUS_CHUNKS.set(12);
                RtConfig.PBR_REFLECTIONS.set(true);
                RtConfig.PBR_REFLECTION_STRENGTH.set(1.25);
                RtConfig.PBR_SSS.set(true);
                RtConfig.SPECTRAL.set(false);           // s-0534: spectral paths cannot end in radiance cells; cells + net give the better picture
                RtConfig.SPATIAL_REUSE.set(false);
                RtConfig.FOG_STEPS.set(16);
                RtConfig.WATER_VOLUME_STEPS.set(14);
                RtConfig.WATER_SUN_SAMPLES.set(2);
                RtConfig.ENTITY_RANGE.set(96);
                rtx(2);
            }
            default -> { }
        }
    }

    /** s-0534: the parts every tier shares; they make the picture better AND the frame shorter, so no tier goes without them. */
    static void rtx(int reconstruct) {
        RtConfig.RADIANCE_CELLS.set(true);
        RtConfig.RECONSTRUCT.set(reconstruct);
        RtConfig.FOG_FROXELS.set(true);
        RtConfig.PHYSICAL_SKY.set(true);
        RtConfig.CLOUDS.set(true);
        RtConfig.AUTO_EXPOSURE.set(true);
        RtConfig.TONE_MAP.set(1);
        RtConfig.AUTO_MATERIALS.set(true);
    }

    /** The renderer as it was before s-0534 (for before / after comparisons in AutoTest). */
    static void classic() {
        RtConfig.RADIANCE_CELLS.set(false);
        RtConfig.RECONSTRUCT.set(0);
        RtConfig.FOG_FROXELS.set(false);
        RtConfig.PHYSICAL_SKY.set(false);
        RtConfig.CLOUDS.set(false);
        RtConfig.AUTO_EXPOSURE.set(false);
        RtConfig.TONE_MAP.set(0);
        RtConfig.AUTO_MATERIALS.set(false);
    }

    private RtPresets() {}
}
