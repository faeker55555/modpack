package dev.texelrt.mc;

import java.lang.reflect.Method;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.fml.ModList;

/**
 * s-0687: Snow! Real Magic draws a snow-logged block through the Fabric rendering API; its plain quad list holds only the
 * snow on top. The tracer meshes the block inside and the snow on the ground as well. Reflection only: the mod is optional.
 */
final class SnowCompat {
    private static final Class<?> VARIANT;
    private static final Method RAW;

    static {
        Class<?> variant = null;
        Method raw = null;
        try {
            if (ModList.get() != null && ModList.get().isLoaded("snowrealmagic")) {
                variant = Class.forName("snownee.snow.block.SnowVariant");
                raw = variant.getMethod("srm$getRaw", BlockState.class, BlockGetter.class, BlockPos.class);
            }
        } catch (ReflectiveOperationException e) {
            variant = null;
        }
        VARIANT = variant;
        RAW = raw;
    }

    static boolean isVariant(BlockState state) {
        return VARIANT != null && VARIANT.isInstance(state.getBlock());
    }

    static BlockState raw(BlockGetter level, BlockPos pos, BlockState state) {
        try {
            return (BlockState) RAW.invoke(state.getBlock(), state, level, pos);
        } catch (ReflectiveOperationException e) {
            return Blocks.AIR.defaultBlockState();
        }
    }

    /** What to mesh at this position, in order. */
    static BlockState[] parts(BlockGetter level, BlockPos pos, BlockState state) {
        if (!isVariant(state)) return new BlockState[]{state};
        BlockState inside = level instanceof AsyncMesher.Snapshot s ? s.contained(pos, state) : raw(level, pos, state);
        if (inside.isAir() || inside == state) return new BlockState[]{state};
        return new BlockState[]{inside, Blocks.SNOW.defaultBlockState(), state};
    }
}
