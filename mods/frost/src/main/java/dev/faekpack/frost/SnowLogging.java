package dev.faekpack.frost;

import java.lang.reflect.Method;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.fml.ModList;

/** Snow under and inside non-full blocks is Snow! Real Magic!'s job; this only asks it to fill what is already there. */
final class SnowLogging {
    private SnowLogging() {}

    private static final boolean DEBUG = Boolean.getBoolean("faek_frost.perf");
    private static boolean tried;
    private static Method can, convert;

    static boolean available() {
        if (!tried) {
            tried = true;
            if (ModList.get().isLoaded("snowrealmagic")) {
                try {
                    Class<?> hooks = Class.forName("snownee.snow.Hooks");
                    can = hooks.getMethod("canContainState", BlockState.class);
                    convert = hooks.getMethod("convert", net.minecraft.world.level.LevelAccessor.class, BlockPos.class,
                        BlockState.class, int.class, int.class, boolean.class);
                } catch (ReflectiveOperationException e) {
                    org.slf4j.LoggerFactory.getLogger("faek_frost").warn("Snow Real Magic API not as expected: {}", e.toString());
                    convert = null;
                }
            }
        }
        return convert != null;
    }

    static void fill(ServerLevel level, BlockPos pos) {
        if (!available()) return;
        BlockState state = level.getBlockState(pos);
        // warm corners (torches) stay clear, like vanilla snow
        if (state.isAir() || level.getBrightness(LightLayer.BLOCK, pos) > 11) return;
        try {
            if ((boolean) can.invoke(null, state) && (boolean) convert.invoke(null, level, pos, state, 1, 3, true) && DEBUG) {
                org.slf4j.LoggerFactory.getLogger("faek_frost").info("snow-logged {} at {}", state.getBlock(), pos.toShortString());
            }
        } catch (ReflectiveOperationException e) {
            convert = null;
        }
    }
}
