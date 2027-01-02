package dev.faekpack.frost.client;

import dev.faekpack.frost.Temperature;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.fml.ModList;
import org.joml.Matrix4d;
import org.joml.Quaterniondc;
import org.joml.Vector3dc;

/**
 * Sable sub-levels (Create Aeronautics airships). Their blocks live at far away "plot" coordinates and are drawn through a
 * pose, so each one gets its own little column grid; both renderers use it. Sable is reached by reflection only.
 */
final class FrostShips {
    private FrostShips() {}

    static final int MAX = 8, SIDE = 64, HEADER = 4, RECORD = 16;
    static final int COLUMNS = HEADER + MAX * RECORD;
    /** What TexelRT appends after the world columns. */
    static final int[] DATA = new int[COLUMNS + MAX * SIDE * SIDE];

    static final class Ship {
        Object sub;
        int baseX, baseZ, sizeX = SIDE, sizeZ = SIDE;
        final int[] columns = new int[SIDE * SIDE];
        long builtAt;
        int version;
        int minY, maxY;
        /** World position -> plot position, and the world box within reach of the ship's light. */
        Matrix4d inverse;
        double[] reach;

        int value(int x, int z) {
            return x < 0 || z < 0 || x >= sizeX || z >= sizeZ ? 0 : columns[z * SIDE + x];
        }
    }

    static final List<Ship> SHIPS = new ArrayList<>();
    private static final Map<Object, Ship> KNOWN = new HashMap<>();
    private static ClientLevel level;

    private static boolean tried, ok;
    private static Object companion;
    private static Method intersecting, renderPose, getPlot, loadedChunks, position, orientation, rotationPoint, scale;
    private static java.lang.reflect.Constructor<?> box;

    private static boolean available() {
        if (tried) return ok;
        tried = true;
        if (!ModList.get().isLoaded("sable")) return false;
        try {
            Class<?> api = Class.forName("dev.ryanhcode.sable.companion.SableCompanion");
            companion = api.getField("INSTANCE").get(null);
            Class<?> bounds = Class.forName("dev.ryanhcode.sable.companion.math.BoundingBox3d");
            box = bounds.getConstructor(double.class, double.class, double.class, double.class, double.class, double.class);
            for (Method m : api.getMethods()) {
                if (m.getName().equals("getAllIntersecting") && m.getParameterCount() == 2
                        && m.getParameterTypes()[1].isAssignableFrom(bounds)) intersecting = m;
            }
            Class<?> pose = Class.forName("dev.ryanhcode.sable.companion.math.Pose3dc");
            renderPose = Class.forName("dev.ryanhcode.sable.companion.ClientSubLevelAccess").getMethod("renderPose", float.class);
            position = pose.getMethod("position");
            orientation = pose.getMethod("orientation");
            rotationPoint = pose.getMethod("rotationPoint");
            scale = pose.getMethod("scale");
            loadedChunks = Class.forName("dev.ryanhcode.sable.sublevel.plot.LevelPlot").getMethod("getLoadedChunks");
            ok = intersecting != null;
        } catch (ReflectiveOperationException e) {
            org.slf4j.LoggerFactory.getLogger("faek_frost").warn("airship frost off, Sable API not as expected: {}", e.toString());
        }
        return ok;
    }

    /** global = matrix * plot position, for this frame. */
    static Matrix4d pose(Ship s, float partial) throws ReflectiveOperationException {
        Object p = renderPose.invoke(s.sub, partial);
        Vector3dc pos = (Vector3dc) position.invoke(p), rot = (Vector3dc) rotationPoint.invoke(p), sc = (Vector3dc) scale.invoke(p);
        return new Matrix4d().translation(pos.x(), pos.y(), pos.z())
            .rotate((Quaterniondc) orientation.invoke(p))
            .scale(sc.x(), sc.y(), sc.z())
            .translate(-rot.x(), -rot.y(), -rot.z());
    }

    static void tick(ClientLevel now, double px, double py, double pz) {
        if (now != level) { level = now; KNOWN.clear(); SHIPS.clear(); }
        if (!available()) return;
        try {
            SHIPS.clear();
            Object area = box.newInstance(px - 96, py - 96, pz - 96, px + 96, py + 96, pz + 96);
            Map<Object, Ship> seen = new HashMap<>();
            for (Object sub : (Iterable<?>) intersecting.invoke(companion, now, area)) {
                Ship s = KNOWN.get(sub);
                if (s == null) { s = new Ship(); s.sub = sub; }
                seen.put(sub, s);
                if (System.nanoTime() - s.builtAt > 1_000_000_000L) columns(now, s);
                locate(s);
                SHIPS.add(s);
                if (SHIPS.size() == MAX) break;
            }
            KNOWN.clear();
            KNOWN.putAll(seen);
        } catch (ReflectiveOperationException e) {
            ok = false;
            SHIPS.clear();
        }
    }

    static {
        Temperature.SHIP_LIGHT = FrostShips::lightAt;
    }

    private static void locate(Ship s) throws ReflectiveOperationException {
        Matrix4d m = pose(s, 1f);
        double[] r = {1e18, 1e18, 1e18, -1e18, -1e18, -1e18};
        org.joml.Vector3d v = new org.joml.Vector3d();
        for (int i = 0; i < 8; i++) {
            m.transformPosition((i & 1) == 0 ? s.baseX : s.baseX + s.sizeX, (i & 2) == 0 ? s.minY : s.maxY,
                (i & 4) == 0 ? s.baseZ : s.baseZ + s.sizeZ, v);
            for (int a = 0; a < 3; a++) {
                r[a] = Math.min(r[a], v.get(a) - 15);
                r[a + 3] = Math.max(r[a + 3], v.get(a) + 15);
            }
        }
        s.reach = r;
        s.inverse = m.invert();
    }

    /** Block light the ships cast on a world position, read from the light inside their plots. */
    private static int lightAt(net.minecraft.world.level.Level at, BlockPos pos) {
        if (at != level) return 0;
        int light = 0;
        double x = pos.getX() + 0.5, y = pos.getY() + 0.5, z = pos.getZ() + 0.5;
        for (Ship s : SHIPS) {
            double[] r = s.reach;
            if (r == null || x < r[0] || y < r[1] || z < r[2] || x > r[3] || y > r[4] || z > r[5]) continue;
            var p = s.inverse.transformPosition(new org.joml.Vector3d(x, y, z));
            light = Math.max(light, at.getBrightness(LightLayer.BLOCK, BlockPos.containing(p.x, p.y, p.z)));
        }
        return light;
    }

    private static void columns(ClientLevel level, Ship s) throws ReflectiveOperationException {
        if (getPlot == null) getPlot = s.sub.getClass().getMethod("getPlot");
        List<LevelChunk> chunks = new ArrayList<>();
        for (Object holder : (Iterable<?>) loadedChunks.invoke(getPlot.invoke(s.sub))) {
            LevelChunk c = (LevelChunk) holder.getClass().getMethod("getChunk").invoke(holder);
            if (c != null) chunks.add(c);
        }
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        Map<Long, Integer> tops = new HashMap<>();
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
        for (LevelChunk c : chunks) {
            ChunkPos at = c.getPos();
            for (int i = 0; i < c.getSectionsCount(); i++) {
                var section = c.getSection(i);
                if (section.hasOnlyAir()) continue;
                int y0 = level.getSectionYFromSectionIndex(i) << 4;
                for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) for (int y = 0; y < 16; y++) {
                    BlockState st = section.getBlockState(x, y, z);
                    if (st.isAir() || st.getCollisionShape(level, pos.set(at.getMinBlockX() + x, y0 + y, at.getMinBlockZ() + z)).isEmpty()) continue;
                    tops.merge(BlockPos.asLong(pos.getX(), 0, pos.getZ()), y0 + y + 1, Math::max);
                    minX = Math.min(minX, pos.getX());
                    minZ = Math.min(minZ, pos.getZ());
                    minY = Math.min(minY, y0 + y);
                    maxY = Math.max(maxY, y0 + y + 1);
                }
            }
        }
        java.util.Arrays.fill(s.columns, 0);
        s.builtAt = System.nanoTime();
        if (tops.isEmpty()) return;
        s.baseX = minX;
        s.baseZ = minZ;
        s.sizeX = s.sizeZ = 1;
        s.minY = minY;
        s.maxY = maxY;
        // each column reads the real air where it currently is in the world; fire and lamps aboard or nearby warm it
        Matrix4d m = pose(s, 1f);
        org.joml.Vector3d w = new org.joml.Vector3d();
        for (var e : tops.entrySet()) {
            int x = BlockPos.getX(e.getKey()), z = BlockPos.getZ(e.getKey()), lx = x - minX, lz = z - minZ;
            if (lx >= SIDE || lz >= SIDE) continue;
            int heat = level.getBrightness(LightLayer.BLOCK, pos.set(x, e.getValue(), z));
            m.transformPosition(x + 0.5, e.getValue() + 0.5, z + 0.5, w);
            BlockPos world = BlockPos.containing(w.x, w.y, w.z);
            float f = FrostField.forced >= 0f ? FrostField.forced
                : Temperature.frostFor(Temperature.at(level, world, Math.max(heat, Temperature.blockLight(level, world))));
            s.columns[lz * SIDE + lx] = (e.getValue() + 2048) << 8 | Math.round(f * 255f);
            s.sizeX = Math.max(s.sizeX, lx + 1);
            s.sizeZ = Math.max(s.sizeZ, lz + 1);
        }
        s.version++;
    }

    /** Fills {@link #DATA} for a camera position; transforms map camera relative positions into a ship's column grid. */
    static int[] data(double camX, double camY, double camZ, float partial) {
        int n = 0;
        for (Ship s : SHIPS) {
            if (Minecraft.getInstance().level != level) break;
            try {
                Matrix4d toLocal = new Matrix4d().translation(-s.baseX, 0, -s.baseZ).mul(pose(s, partial).invert()).translate(camX, camY, camZ);
                int o = HEADER + n * RECORD;
                double[] rows = {
                    toLocal.m00(), toLocal.m10(), toLocal.m20(), toLocal.m30(),
                    toLocal.m01(), toLocal.m11(), toLocal.m21(), toLocal.m31(),
                    toLocal.m02(), toLocal.m12(), toLocal.m22(), toLocal.m32()};
                for (int i = 0; i < 12; i++) DATA[o + i] = Float.floatToRawIntBits((float) rows[i]);
                DATA[o + 12] = s.baseX;
                DATA[o + 13] = s.baseZ;
                DATA[o + 14] = s.sizeX | s.sizeZ << 16;
                DATA[o + 15] = COLUMNS + n * SIDE * SIDE;
                System.arraycopy(s.columns, 0, DATA, COLUMNS + n * SIDE * SIDE, SIDE * SIDE);
                n++;
            } catch (ReflectiveOperationException ignored) {
            }
        }
        DATA[0] = n;
        return DATA;
    }
}
