package dev.faekpack.frost;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;

/**
 * Air temperature of the perpetual winter, in degrees Celsius. A pure function of the world state, usable on both
 * sides, so later gameplay (player cold, Create machines) reads the same numbers the frost is drawn from.
 */
public final class Temperature {
    private Temperature() {}

    /** Biome base temperature x 10 minus this: plains -7, snowy biomes -15, desert +5 before the other terms. */
    public static final float WINTER_OFFSET = 15f;

    public static float at(Level level, BlockPos pos) {
        if (level.dimensionType().ultraWarm()) return 60f;
        if (!level.dimensionType().hasSkyLight()) return 5f;
        float base = level.getBiome(pos).value().getBaseTemperature();
        if (WorldSnow.enabled()) base = Math.min(base, 0.8f);               // no warm biome in a snow world
        float t = base * 10f - WINTER_OFFSET;
        t -= Math.max(0, pos.getY() - 64) * 0.06f;
        // dayTime 6000 = noon (+3), 18000 = midnight (-3)
        t += 3f * (float) Math.sin((level.getDayTime() % 24000L) / 24000.0 * Math.PI * 2.0);
        if (level.isRaining()) t -= 2f;
        t += (15 - level.getBrightness(LightLayer.SKY, pos)) * 0.5f;      // shelter
        t += level.getBrightness(LightLayer.BLOCK, pos) * 1.4f;           // torches, fire, lava, burners
        return t;
    }

    /** Frost the air at this temperature settles towards: none from +1 C up, full snow cover at -8 C. */
    public static float frostFor(float celsius) {
        return Math.max(0f, Math.min(1f, (1f - celsius) / 9f));
    }
}
