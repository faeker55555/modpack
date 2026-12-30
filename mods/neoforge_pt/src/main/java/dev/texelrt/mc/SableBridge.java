package dev.texelrt.mc;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.joml.Vector3dc;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Soft integration with Sable (https://github.com/ryanhcode/sable): objects that live inside a sub-level plot (entities, block entities)
 * are stored at extreme "plot grid" coordinates and drawn through the sub-level's interpolated render pose. Everything here is reflective,
 * so TexelRT neither needs Sable at compile time nor breaks when it is missing: {@link #available()} is false and every query returns
 * "not in a sub-level".
 *
 * Pose maths (sable-companion Pose3dc.transformPosition): global = orientation * ((local - rotationPoint) * scale) + position.
 * We turn the pose into a 3x4 affine matrix once per sub-level and frame ({@link Xf}), so per-vertex work is plain arithmetic.
 */
public final class SableBridge {
    /** global = M * (x, y, z, 1) with M row-major 3x4. */
    public static final class Xf {
        public final double[] m = new double[12];
        public final UUID id;

        Xf(UUID id) { this.id = id; }

        public void apply(double x, double y, double z, double[] out) {
            out[0] = m[0] * x + m[1] * y + m[2] * z + m[3];
            out[1] = m[4] * x + m[5] * y + m[6] * z + m[7];
            out[2] = m[8] * x + m[9] * y + m[10] * z + m[11];
        }
    }

    private static boolean tried, ok;
    private static Object companion;
    private static Method getContainingChunk, getAllIntersecting, renderPose, logicalPose, uniqueId;
    private static Method posPosition, posOrientation, posRotationPoint, posScale;
    private static Constructor<?> bbCtor;
    private static Method getPlot, plotChunkMin, plotChunkMax;

    private SableBridge() {}

    public static synchronized boolean available() {
        if (tried) return ok;
        tried = true;
        try {
            Class<?> sc = load("dev.ryanhcode.sable.companion.SableCompanion");
            companion = sc.getField("INSTANCE").get(null);
            Class<?> sla = load("dev.ryanhcode.sable.companion.SubLevelAccess");
            Class<?> csla = load("dev.ryanhcode.sable.companion.ClientSubLevelAccess");
            Class<?> pose = load("dev.ryanhcode.sable.companion.math.Pose3dc");
            Class<?> bb = load("dev.ryanhcode.sable.companion.math.BoundingBox3dc");
            getContainingChunk = sc.getMethod("getContaining", Level.class, int.class, int.class);
            getAllIntersecting = sc.getMethod("getAllIntersecting", Level.class, bb);
            renderPose = csla.getMethod("renderPose", float.class);
            logicalPose = sla.getMethod("logicalPose");
            uniqueId = sla.getMethod("getUniqueId");
            posPosition = pose.getMethod("position");
            posOrientation = pose.getMethod("orientation");
            posRotationPoint = pose.getMethod("rotationPoint");
            posScale = pose.getMethod("scale");
            try {
                bbCtor = load("dev.ryanhcode.sable.companion.math.BoundingBox3d").getConstructor(double.class, double.class, double.class,
                    double.class, double.class, double.class);
            } catch (Throwable t) {
                bbCtor = null;      // sub-level enumeration unavailable, per-object lookups still work
            }
            ok = true;
        } catch (Throwable t) {
            ok = false;
        }
        return ok;
    }

    private static Class<?> load(String name) throws ClassNotFoundException {
        try {
            return Class.forName(name, false, SableBridge.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            return Class.forName(name, false, Thread.currentThread().getContextClassLoader());
        }
    }

    /** The sub-level whose plot contains the given world coordinates, or null (also null when Sable is absent). */
    public static Object containing(Level level, double x, double z) {
        if (!available()) return null;
        try {
            return getContainingChunk.invoke(companion, level, ((int) Math.floor(x)) >> 4, ((int) Math.floor(z)) >> 4);
        } catch (Throwable t) {
            return null;
        }
    }

    /** All loaded sub-levels whose global bounds intersect the box around (cx, cy, cz). */
    public static List<Object> nearby(Level level, double cx, double cy, double cz, double range) {
        List<Object> r = new ArrayList<>();
        if (!available() || bbCtor == null) return r;
        try {
            Object box = bbCtor.newInstance(cx - range, cy - range, cz - range, cx + range, cy + range, cz + range);
            for (Object o : (Iterable<?>) getAllIntersecting.invoke(companion, level, box)) r.add(o);
        } catch (Throwable ignored) {
        }
        return r;
    }

    public static UUID idOf(Object sub) {
        try {
            return (UUID) uniqueId.invoke(sub);
        } catch (Throwable t) {
            return new UUID(0, System.identityHashCode(sub));
        }
    }

    /** Plot space -> global space for this frame (interpolated render pose; falls back to the logical pose). Null when unreadable. */
    public static Xf renderXf(Object sub, float partial) {
        try {
            Object pose;
            try {
                pose = renderPose.invoke(sub, partial);
            } catch (Throwable t) {
                pose = logicalPose.invoke(sub);
            }
            Vector3dc pos = (Vector3dc) posPosition.invoke(pose);
            Quaterniondc ori = (Quaterniondc) posOrientation.invoke(pose);
            Vector3dc rot = (Vector3dc) posRotationPoint.invoke(pose);
            Vector3dc sc = (Vector3dc) posScale.invoke(pose);
            Xf xf = new Xf(idOf(sub));
            Vector3d c0 = ori.transform(new Vector3d(1, 0, 0)), c1 = ori.transform(new Vector3d(0, 1, 0)), c2 = ori.transform(new Vector3d(0, 0, 1));
            c0.mul(sc.x());
            c1.mul(sc.y());
            c2.mul(sc.z());
            double[] m = xf.m;
            m[0] = c0.x; m[1] = c1.x; m[2] = c2.x;
            m[4] = c0.y; m[5] = c1.y; m[6] = c2.y;
            m[8] = c0.z; m[9] = c1.z; m[10] = c2.z;
            m[3] = pos.x() - (c0.x * rot.x() + c1.x * rot.y() + c2.x * rot.z());
            m[7] = pos.y() - (c0.y * rot.x() + c1.y * rot.y() + c2.y * rot.z());
            m[11] = pos.z() - (c0.z * rot.x() + c1.z * rot.y() + c2.z * rot.z());
            return xf;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Block entities stored in the plot of a sub-level (scans the plot's chunk rectangle through the client chunk source). */
    public static List<BlockEntity> blockEntitiesRect(Level level, Object sub, int maxChunks) {
        List<BlockEntity> r = new ArrayList<>();
        try {
            if (getPlot == null) {
                getPlot = sub.getClass().getMethod("getPlot");
                Class<?> plot = getPlot.getReturnType();
                plotChunkMin = plot.getMethod("getChunkMin");
                plotChunkMax = plot.getMethod("getChunkMax");
            }
            Object plot = getPlot.invoke(sub);
            ChunkPos lo = (ChunkPos) plotChunkMin.invoke(plot), hi = (ChunkPos) plotChunkMax.invoke(plot);
            if ((long) (hi.x - lo.x + 1) * (hi.z - lo.z + 1) > maxChunks) return r;
            for (int cx = lo.x; cx <= hi.x; cx++) {
                for (int cz = lo.z; cz <= hi.z; cz++) {
                    ChunkAccess ca = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
                    if (ca instanceof LevelChunk lc) {
                        for (BlockEntity be : lc.getBlockEntities().values()) if (!be.isRemoved()) r.add(be);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return r;
    }

    /**
     * Positions (BlockPos.asLong) of all blocks inside the plot of a sub-level that are drawn with a baked model (air, fluids and
     * block-entity-only blocks excluded), at most maxBlocks. Scans the plot chunk rectangle through the client chunk source.
     */
    public static long[] modelBlocksRect(Level level, Object sub, int maxChunks, int maxBlocks) {
        long[] buf = new long[256];
        int n = 0;
        try {
            if (getPlot == null) {
                getPlot = sub.getClass().getMethod("getPlot");
                Class<?> plot = getPlot.getReturnType();
                plotChunkMin = plot.getMethod("getChunkMin");
                plotChunkMax = plot.getMethod("getChunkMax");
            }
            Object plot = getPlot.invoke(sub);
            ChunkPos lo = (ChunkPos) plotChunkMin.invoke(plot), hi = (ChunkPos) plotChunkMax.invoke(plot);
            if ((long) (hi.x - lo.x + 1) * (hi.z - lo.z + 1) > maxChunks) return new long[0];
            for (int cx = lo.x; cx <= hi.x; cx++) {
                for (int cz = lo.z; cz <= hi.z; cz++) {
                    ChunkAccess ca = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
                    if (!(ca instanceof LevelChunk lc)) continue;
                    var secs = lc.getSections();
                    for (int i = 0; i < secs.length; i++) {
                        var sec = secs[i];
                        if (sec == null || sec.hasOnlyAir()) continue;
                        int y0 = lc.getSectionYFromSectionIndex(i) << 4;
                        for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                            var st = sec.getBlockState(x, y, z);
                            if (st.isAir() || st.getRenderShape() != net.minecraft.world.level.block.RenderShape.MODEL) continue;
                            if (n == buf.length) buf = java.util.Arrays.copyOf(buf, n * 2);
                            buf[n++] = BlockPos.asLong((cx << 4) + x, y0 + y, (cz << 4) + z);
                            if (n >= maxBlocks) return java.util.Arrays.copyOf(buf, n);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return java.util.Arrays.copyOf(buf, n);
    }

    private static Method getLoadedChunks, holderChunk;

    /** Chunks that actually exist in the plot of a sub-level (the plot rectangle itself is 128x128 chunks, mostly empty). */
    public static List<LevelChunk> plotChunks(Object sub) {
        List<LevelChunk> r = new ArrayList<>();
        try {
            if (getPlot == null) {
                getPlot = sub.getClass().getMethod("getPlot");
                Class<?> plot = getPlot.getReturnType();
                plotChunkMin = plot.getMethod("getChunkMin");
                plotChunkMax = plot.getMethod("getChunkMax");
            }
            Object plot = getPlot.invoke(sub);
            if (getLoadedChunks == null) getLoadedChunks = load("dev.ryanhcode.sable.sublevel.plot.LevelPlot").getMethod("getLoadedChunks");
            for (Object h : (Iterable<?>) getLoadedChunks.invoke(plot)) {
                if (holderChunk == null) {
                    for (Method m : h.getClass().getMethods()) {
                        if (m.getParameterCount() == 0 && LevelChunk.class.isAssignableFrom(m.getReturnType())) { holderChunk = m; break; }
                    }
                }
                if (holderChunk == null) break;
                Object c = holderChunk.invoke(h);
                if (c instanceof LevelChunk lc) r.add(lc);
            }
        } catch (Throwable ignored) {
        }
        return r;
    }

    public static List<BlockEntity> blockEntities(Level level, Object sub, int maxChunks) {
        List<BlockEntity> r = new ArrayList<>();
        for (LevelChunk lc : plotChunks(sub)) for (BlockEntity be : lc.getBlockEntities().values()) if (!be.isRemoved()) r.add(be);
        return r;
    }

    public static long[] modelBlocks(Level level, Object sub, int maxChunks, int maxBlocks) {
        long[] buf = new long[256];
        int n = 0;
        for (LevelChunk lc : plotChunks(sub)) {
            var secs = lc.getSections();
            int cx = lc.getPos().x, cz = lc.getPos().z;
            for (int i = 0; i < secs.length; i++) {
                var sec = secs[i];
                if (sec == null || sec.hasOnlyAir()) continue;
                int y0 = lc.getSectionYFromSectionIndex(i) << 4;
                for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                    var st = sec.getBlockState(x, y, z);
                    if (st.isAir() || st.getRenderShape() != net.minecraft.world.level.block.RenderShape.MODEL) continue;
                    if (n == buf.length) buf = java.util.Arrays.copyOf(buf, n * 2);
                    buf[n++] = BlockPos.asLong((cx << 4) + x, y0 + y, (cz << 4) + z);
                    if (n >= maxBlocks) return java.util.Arrays.copyOf(buf, n);
                }
            }
        }
        return java.util.Arrays.copyOf(buf, n);
    }

    public static String plotRect(Object sub) {
        try {
            Object plot = getPlot.invoke(sub);
            return plotChunkMin.invoke(plot) + ".." + plotChunkMax.invoke(plot);
        } catch (Throwable t) {
            return "?" + t;
        }
    }

    public static int tagOf(UUID id, BlockPos p) {
        long h = id.getMostSignificantBits() * 31 + id.getLeastSignificantBits() + p.asLong() * 0x9E3779B97F4A7C15L;
        return (int) (h ^ (h >>> 32));
    }
}
