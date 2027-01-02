package dev.faekpack.frost.client;

import dev.faekpack.frost.Temperature;
import java.util.Arrays;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;

/** Frost per column in a 256 x 256 toroidal window around the player; frost builds up and melts over time. */
public final class FrostField {
    private FrostField() {}

    public static final int RADIUS = 127;
    static final int[] DATA = new int[65536];
    private static final long[] OWNER = new long[65536];
    private static final float[] AMOUNT = new float[65536];
    private static final float[] TARGET = new float[65536];
    private static final int PER_TICK = 2048;              // a full sweep takes 32 ticks
    static volatile int version;
    static volatile float farFrost;
    /** /frost set: a forced amount 0..1, or negative for the temperature simulation. */
    static float forced = -1f;

    private static ClientLevel level;
    private static int cursor;
    private static float farSum;
    private static int farCount;
    private static boolean primed;

    static void reset() {
        Arrays.fill(DATA, 0);
        Arrays.fill(TARGET, 0f);
        Arrays.fill(AMOUNT, 0f);
        Arrays.fill(OWNER, Long.MIN_VALUE);
        cursor = 0;
        farFrost = 0f;
        farSum = 0;
        farCount = 0;
        primed = false;
        version++;
    }

    private static long lastFrame;

    /** Every rendered frame: columns move towards their target by elapsed time, so frost melts smoothly at any frame rate. */
    static void frame(boolean snowing, boolean paused) {
        long t = System.nanoTime();
        float dt = lastFrame == 0 || paused ? 0f : Math.min(0.1f, (t - lastFrame) * 1e-9f);
        lastFrame = t;
        if (dt <= 0f) return;
        float grow = dt * (snowing ? 0.03f : 0.015f), melt = dt * 0.05f;      // full cover in ~30..60 s, melted in ~20 s
        boolean changed = false;
        for (int i = 0; i < 65536; i++) {
            float d = TARGET[i] - AMOUNT[i];
            if (d == 0f || DATA[i] == 0) continue;
            AMOUNT[i] = d > 0f ? Math.min(TARGET[i], AMOUNT[i] + grow) : Math.max(TARGET[i], AMOUNT[i] - melt);
            int v = (DATA[i] & ~255) | Math.round(AMOUNT[i] * 255f);
            if (v != DATA[i]) { DATA[i] = v; changed = true; }
        }
        if (changed) version++;
    }

    static int value(int x, int z) {
        int i = (x & 255) | (z & 255) << 8;
        return OWNER[i] == key(x, z) ? DATA[i] : 0;
    }

    private static long key(int x, int z) { return (long) x << 32 | z & 0xFFFFFFFFL; }

    static void tick(ClientLevel now, int px, int pz) {
        if (now != level) { level = now; reset(); }
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        boolean snowing = now.isRaining();
        // first sweep after joining is done at once so the world does not frost over column by column
        int budget = primed ? PER_TICK : 65536;
        primed = true;
        for (int n = 0; n < budget; n++) {
            int i = cursor;
            cursor = (cursor + 1) & 65535;
            // the world column this slot stands for, nearest to the player
            int x = px + ((((i & 255) - px) + 128) & 255) - 128;
            int z = pz + (((((i >> 8) & 255) - pz) + 128) & 255) - 128;
            ChunkAccess chunk = now.getChunkSource().getChunk(x >> 4, z >> 4, ChunkStatus.FULL, false);
            if (chunk == null) {
                DATA[i] = 0;
                OWNER[i] = Long.MIN_VALUE;
            } else {
                int top = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x & 15, z & 15) + 1;
                pos.set(x, top, z);
                float target = forced >= 0f ? forced : Temperature.frostFor(Temperature.at(now, pos));
                long key = key(x, z);
                if (OWNER[i] != key || forced >= 0f) {
                    OWNER[i] = key;
                    AMOUNT[i] = target;
                }
                TARGET[i] = target;                              // frame() walks AMOUNT there
                DATA[i] = (top + 2048) << 8 | Math.round(AMOUNT[i] * 255f);
                if ((i & 63) == 0) { farSum += AMOUNT[i]; farCount++; }
            }
            if (cursor == 0) {
                if (farCount > 0) farFrost = farSum / farCount;
                farSum = 0;
                farCount = 0;
            }
        }
        version++;
    }
}
