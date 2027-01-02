package dev.faekpack.frost;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;

/**
 * Air temperature of the perpetual winter, in degrees Celsius. A pure function of the world state, usable on both
 * sides, so later gameplay (player cold, Create machines) reads the same numbers the frost is drawn from.
 */
public final class Temperature {
    private Temperature() {}

    /** Biome base temperature x 10 minus this: plains -24, snowy biomes -32 before the other terms. */
    public static final float WINTER_OFFSET = 32f;

    /** Block light that moving structures (Sable sub-levels) cast on a world position; set by the client. */
    public static volatile java.util.function.ToIntBiFunction<Level, BlockPos> SHIP_LIGHT = (level, pos) -> 0;

    /** World block light, or a ship's if that is stronger. */
    public static int blockLight(Level level, BlockPos pos) {
        return Math.max(level.getBrightness(LightLayer.BLOCK, pos), SHIP_LIGHT.applyAsInt(level, pos));
    }

    public static float at(Level level, BlockPos pos) {
        return at(level, pos, blockLight(level, pos));
    }

    /** The world's air temperature at `pos`, warmed by the given block light. */
    public static float at(Level level, BlockPos pos, int blockLight) {
        if (level.dimensionType().ultraWarm()) return 60f;
        if (!level.dimensionType().hasSkyLight()) return 5f;
        if (level.getFluidState(pos).is(FluidTags.LAVA)) return 900f;
        float base = level.getBiome(pos).value().getBaseTemperature();
        if (WorldSnow.enabled()) base = Math.min(base, 0.8f);               // no warm biome in a snow world
        float t = base * 10f - WINTER_OFFSET;
        t -= Math.max(0, pos.getY() - 64) * 0.06f;
        // dayTime 6000 = noon (+3), 18000 = midnight (-3)
        t += 3f * (float) Math.sin((level.getDayTime() % 24000L) / 24000.0 * Math.PI * 2.0);
        if (level.isRaining()) t -= 2f;
        t += (15 - level.getBrightness(LightLayer.SKY, pos)) * 0.5f;      // shelter
        t += blockLight * 2.2f;           // torches, fire, lava, burners
        return t;
    }

    /** What a body standing here reads: the air temperature plus the radiant heat of lava and fire close by. */
    public static float felt(Level level, BlockPos pos) {
        float t = at(level, pos);
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        for (int dx = -3; dx <= 3; dx++) for (int dy = -3; dy <= 2; dy++) for (int dz = -3; dz <= 3; dz++) {
            p.setWithOffset(pos, dx, dy, dz);
            var state = level.getBlockState(p);
            float heat = state.getFluidState().is(FluidTags.LAVA) ? 900f : state.is(BlockTags.FIRE) ? 500f : 0f;
            if (heat > 0f) t = Math.max(t, heat / (1f + 0.6f * (dx * dx + dy * dy + dz * dz)));
        }
        return t;
    }

    /** Frost the air at this temperature settles towards: none from +1 C up, full snow cover at -8 C. */
    public static float frostFor(float celsius) {
        return Math.max(0f, Math.min(1f, (1f - celsius) / 9f));
    }
}
