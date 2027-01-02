package dev.faekpack.frost;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/**
 * "Make the entire world snow": every biome precipitates snow (BiomeMixin), and chunks around players that were
 * generated before, or without, the snow get their snow cover and ice. This changes blocks in the saved world.
 */
public final class WorldSnow {
    private WorldSnow() {}

    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();
    private static final ModConfigSpec.BooleanValue ENABLED = BUILDER
        .comment("Snow in every biome: snowfall, frozen water and snow cover (places blocks in the world).")
        .define("wholeWorldSnow", true);
    private static final ModConfigSpec.IntValue LAYERS = BUILDER
        .comment("How many snow layers pile up while it snows (sets the snowAccumulationHeight game rule if it is still 1).")
        .defineInRange("snowLayers", 3, 1, 8);
    static final ModConfigSpec SPEC = BUILDER.build();

    private static final int RADIUS = 8, CHUNKS_PER_TICK = 4;
    /** Ticks until a chunk is looked at again for fences etc. that appeared since. */
    private static final long REFILL = 300;
    private static final Map<ServerLevel, Long2LongOpenHashMap> DONE = new WeakHashMap<>();

    /** Metal glazes over with ice (drawn by the frost renderers) instead of collecting snow layers. */
    public static boolean glazes(BlockState state) {
        var s = state.getSoundType();
        return s == net.minecraft.world.level.block.SoundType.METAL || s == net.minecraft.world.level.block.SoundType.COPPER
            || s == net.minecraft.world.level.block.SoundType.NETHERITE_BLOCK;
    }

    public static boolean enabled() {
        return SPEC.isLoaded() && ENABLED.get();
    }

    static void tick(ServerTickEvent.Post event) {
        if (!enabled()) return;
        for (ServerPlayer player : event.getServer().getPlayerList().getPlayers()) {
            ServerLevel level = player.serverLevel();
            if (!level.dimensionType().hasSkyLight() || level.dimensionType().ultraWarm()) continue;
            var piling = level.getGameRules().getRule(net.minecraft.world.level.GameRules.RULE_SNOW_ACCUMULATION_HEIGHT);
            if (piling.get() == 1 && LAYERS.get() > 1) piling.set(LAYERS.get(), event.getServer());
            Long2LongOpenHashMap done = DONE.computeIfAbsent(level, l -> new Long2LongOpenHashMap());
            ChunkPos at = player.chunkPosition();
            int budget = CHUNKS_PER_TICK;
            for (int d = 0; d <= RADIUS && budget > 0; d++) {
                for (int dx = -d; dx <= d && budget > 0; dx++) {
                    for (int dz = -d; dz <= d && budget > 0; dz++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) != d) continue;
                        int cx = at.x + dx, cz = at.z + dz;
                        long key = ChunkPos.asLong(cx, cz);
                        long now = level.getGameTime(), last = done.getOrDefault(key, Long.MIN_VALUE / 2);
                        if (now - last < REFILL || level.getChunkSource().getChunkNow(cx, cz) == null) continue;
                        if (!done.containsKey(key)) cover(level, cx << 4, cz << 4);
                        else refill(level, cx << 4, cz << 4);
                        done.put(key, now);
                        budget--;
                    }
                }
            }
        }
    }

    /** Later visits only snow-log: snow layers a player shovelled away are left to the weather. */
    private static void refill(ServerLevel level, int x0, int z0) {
        if (!SnowLogging.available()) return;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < 256; i++) {
            pos.set(x0 + (i & 15), 0, z0 + (i >> 4));
            BlockPos top = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING, pos);
            if (!level.getBiome(top).value().coldEnoughToSnow(top)) continue;
            SnowLogging.fill(level, top);
            SnowLogging.fill(level, top.below());
        }
    }

    /** Layers of the first snow cover: mostly one, long wind drifts of two and three. */
    private static int drift(int x, int z) {
        double a = Math.sin(x * 0.11 + Math.sin(z * 0.07) * 2.3) + Math.sin(z * 0.17 + x * 0.05);
        return a > 1.45 ? 3 : a > 0.8 ? 2 : 1;
    }

    private static void cover(ServerLevel level, int x0, int z0) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < 256; i++) {
            pos.set(x0 + (i & 15), 0, z0 + (i >> 4));
            BlockPos top = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING, pos);
            BlockPos below = top.below();
            Biome biome = level.getBiome(top).value();
            if (biome.shouldFreeze(level, below, false)) level.setBlock(below, Blocks.ICE.defaultBlockState(), 2);
            // grass tufts would leave bare holes in the cover
            BlockState there = level.getBlockState(top);
            if (!SnowLogging.available() && (there.is(Blocks.SHORT_GRASS) || there.is(Blocks.FERN))) level.setBlock(top, Blocks.AIR.defaultBlockState(), 2);
            if (biome.shouldSnow(level, top)) {
                int have = level.getBlockState(top).is(Blocks.SNOW) ? level.getBlockState(top).getValue(net.minecraft.world.level.block.SnowLayerBlock.LAYERS) : 0;
                int want = Math.max(have, drift(top.getX(), top.getZ()));
                if (want != have) level.setBlock(top, Blocks.SNOW.defaultBlockState().setValue(net.minecraft.world.level.block.SnowLayerBlock.LAYERS, want), 2);
            }
            if (biome.coldEnoughToSnow(top)) {
                SnowLogging.fill(level, top);          // grass, flowers
                SnowLogging.fill(level, top.below());  // fences, walls, stairs, slabs
            }
        }
    }
}
