package dev.texelrt.mc;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;

/**
 * s-0535: player-like movement for the live harness (autotest). The old {@code glide} command moved the player at a constant speed along a straight
 * line with a constant turn, which is machine motion: the frame times it produces say nothing about playing. Here the player accelerates and slows down,
 * follows the terrain (steps up and down instead of floating), hops over one-block obstacles, slides along walls, and the camera eases towards where
 * it is going with a little hand jitter. Fast turns are done as flicks with an ease-out, the way a mouse turn looks.
 *
 * <p>Commands (in the autotest script, see AutoTest): {@code walkto X Z [speed]} · {@code flyto X Z [above] [speed]} · {@code wander SECONDS [speed]} ·
 * {@code lookto YAW PITCH [degPerTick]} · {@code flick dYAW [ticks]} · {@code jitter AMP}. While a move is running the script waits, exactly like glide.
 */
final class Tour {
    private static final int IDLE = 0, WALK = 1, WANDER = 2;
    private static int mode = IDLE, ticks, hold, stuck;
    private static double tx, tz, cruise, speed, flyAbove = -1;
    private static float yawT, pitchT, yaw, pitch, turn = 6f, jitter = 0.12f;
    private static boolean haveYaw;
    private static int wanderLeft;

    static boolean tick(Minecraft mc) {
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null || mode == IDLE) return false;
        ticks++;
        if (!haveYaw) {
            yaw = p.getYRot();
            pitch = p.getXRot();
            yawT = yaw;
            pitchT = pitch;
            haveYaw = true;
        }
        if (mode == WANDER && --wanderLeft <= 0) {
            mode = IDLE;
            return false;
        }
        double dx = tx - p.getX(), dz = tz - p.getZ();
        double dist = Math.sqrt(dx * dx + dz * dz);
        if (mode == WALK && dist < 1.2) {
            mode = IDLE;
            speed = 0;
            return false;
        }
        if (mode == WANDER && (dist < 1.6 || ++stuck > 100)) {   // arrived, or walking into something for five seconds
            stuck = 0;
            double a = Math.random() * Math.PI * 2, r = 9 + Math.random() * 16;
            tx = p.getX() + Math.sin(a) * r;
            tz = p.getZ() + Math.cos(a) * r;
            yawT = (float) Math.toDegrees(Math.atan2(-(tx - p.getX()), tz - p.getZ()));
            pitchT = (float) (Math.random() * 12 - 6);
            hold = 10 + (int) (Math.random() * 30);              // stop and look around sometimes
        }
        if (mode == WALK || mode == WANDER) {
            dx = tx - p.getX();
            dz = tz - p.getZ();
            dist = Math.sqrt(dx * dx + dz * dz);
            if (dist > 0.05) yawT = yaw + Mth.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)) - yaw);   // shortest way round
            double want = hold > 0 ? 0.0 : Math.min(cruise, Math.min(dist * 0.25, cruise));
            speed += (want - speed) * (want > speed ? 0.12 : 0.22);       // start slower than you stop
            if (hold > 0) hold--;
            double step = speed;
            double mx = -Math.sin(Math.toRadians(yawT)) * step, mz = Math.cos(Math.toRadians(yawT)) * step;
            Level lv = mc.level;
            // a wall in front: hop over a single block, otherwise slide along it and look the other way
            boolean low = solid(lv, p.getX() + mx * 2, p.getY() + 0.2, p.getZ() + mz * 2);
            boolean high = solid(lv, p.getX() + mx * 2, p.getY() + 1.4, p.getZ() + mz * 2);
            double ny;
            if (flyAbove >= 0) {
                double want2 = ground(lv, p.getX(), p.getY(), p.getZ()) + flyAbove;
                ny = p.getY() + Mth.clamp(want2 - p.getY(), -0.9, 0.9);
            } else {
                double g = ground(lv, p.getX() + mx * 3, p.getY(), p.getZ() + mz * 3);
                if (low && !high) {
                    ny = p.getY() + 0.42;                          // hop
                    step *= 0.75;
                } else if (low) {
                    yawT += 28 * (Math.random() < 0.5 ? 1 : -1);   // blocked: turn aside
                    ny = p.getY();
                    step *= 0.5;
                } else {
                    ny = p.getY() + Mth.clamp(g - p.getY(), -0.55, 0.55);   // follow the ground, step by step
                }
            }
            mx = -Math.sin(Math.toRadians(yawT)) * step;
            mz = Math.cos(Math.toRadians(yawT)) * step;
            p.setDeltaMovement(0, 0, 0);
            p.setPos(p.getX() + mx, ny, p.getZ() + mz);
        }
        float t = ticks * 0.05f;
        float j = jitter * (float) (Math.sin(t * 1.9) * 0.6 + Math.sin(t * 0.73 + 2.1) * 0.4);   // hand jitter, in degrees
        float jp = jitter * 0.5f * (float) (Math.sin(t * 1.31 + 0.7) + Math.sin(t * 2.7) * 0.3);
        float diff = Mth.wrapDegrees(yawT - yaw);
        float step2 = Mth.clamp(diff, -turn, turn);
        if (Math.abs(diff) > 4 * turn) step2 = Mth.clamp(diff, -turn * 3, turn * 3);   // flick: fast in, settle out
        yaw = yaw + step2;
        pitch += Mth.clamp(pitchT - pitch, -turn * 0.6f, turn * 0.6f);
        p.setYRot(yaw + j);
        p.setXRot(Mth.clamp(pitch + jp, -89f, 89f));
        return true;
    }

    private static boolean solid(Level lv, double x, double y, double z) {
        BlockPos pos = new BlockPos(Mth.floor(x), Mth.floor(y), Mth.floor(z));
        return lv.getBlockState(pos).isSolidRender(lv, pos);
    }

    /** Top of the highest solid block around the feet, clamped so the player does not fall three blocks in one tick. */
    private static double ground(Level lv, double x, double y, double z) {
        int bx = Mth.floor(x), bz = Mth.floor(z);
        for (int dy = 2; dy >= -10; dy--) {
            BlockPos pos = new BlockPos(bx, Mth.floor(y) + dy, bz);
            if (lv.getBlockState(pos).isSolidRender(lv, pos)) return pos.getY() + 1;
        }
        return y;
    }

    // ------------------------------------------------------------------ commands
    static void walkTo(double x, double z, double speedBlocksPerSecond) {
        tx = x;
        tz = z;
        cruise = Mth.clamp(speedBlocksPerSecond / 20.0, 0.02, 0.6);
        flyAbove = -1;
        speed = 0;
        stuck = 0;
        mode = WALK;
    }

    static void flyTo(double x, double z, double above, double speedBlocksPerSecond) {
        walkTo(x, z, speedBlocksPerSecond);
        flyAbove = above;
    }

    static void wander(double seconds, double speedBlocksPerSecond) {
        cruise = Mth.clamp(speedBlocksPerSecond / 20.0, 0.02, 0.6);
        flyAbove = -1;
        speed = 0;
        stuck = 0;
        hold = 0;
        wanderLeft = (int) (seconds * 20);
        mode = WANDER;
        LocalPlayer p = Minecraft.getInstance().player;
        if (p != null) {
            double a = Math.random() * Math.PI * 2, r = 8 + Math.random() * 12;
            tx = p.getX() + Math.sin(a) * r;
            tz = p.getZ() + Math.cos(a) * r;
        }
    }

    static void lookTo(float yawTarget, float pitchTarget, float degPerTick) {
        yawT = yawTarget;
        pitchT = Mth.clamp(pitchTarget, -89f, 89f);
        turn = Mth.clamp(degPerTick, 0.2f, 60f);
    }

    static void flick(float deltaYaw, int inTicks) {
        LocalPlayer p = Minecraft.getInstance().player;
        if (p == null) return;
        yawT = p.getYRot() + deltaYaw;
        turn = Mth.clamp(Math.abs(deltaYaw) / Math.max(1, inTicks) * 1.6f, 4f, 45f);
    }

    static void jitter(float amplitude) {
        jitter = Mth.clamp(amplitude, 0f, 3f);
    }

    static void stop() {
        mode = IDLE;
        speed = 0;
    }

    private Tour() {}
}
