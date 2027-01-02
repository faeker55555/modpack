package dev.faekpack.frost.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;

/**
 * Raster path (vanilla and Sodium): its own mesh of the sky-exposed block faces, drawn over the terrain. It touches no
 * terrain shader or chunk mesher, so it does not care which of the two built the world underneath.
 */
final class FrostOverlay {
    static ShaderInstance shader;
    static int radiusChunks = 7;

    private static final class Mesh {
        VertexBuffer buffer;                // null = nothing frosted in this chunk
        int hash;
        long builtAt, checkedAt;
    }

    private static final Long2ObjectOpenHashMap<Mesh> MESHES = new Long2ObjectOpenHashMap<>();
    private static final ByteBufferBuilder BYTES = new ByteBufferBuilder(1 << 18);
    private static final int MAX_SIDE = 8;
    private static ClientLevel level;

    static void clear() {
        for (Mesh m : MESHES.values()) if (m.buffer != null) m.buffer.close();
        MESHES.clear();
        FrostSurface.clear();
        for (Mesh m : SHIP_MESHES.values()) if (m.buffer != null) m.buffer.close();
        SHIP_MESHES.clear();
    }

    static void render(RenderLevelStageEvent event) {
        Minecraft mc = Minecraft.getInstance();
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_ENTITIES || shader == null || mc.level == null) return;
        if (level != mc.level) { level = mc.level; clear(); }
        Vec3 cam = event.getCamera().getPosition();
        int ccx = (int) Math.floor(cam.x) >> 4, ccz = (int) Math.floor(cam.z) >> 4;
        int r = Math.min(radiusChunks, Math.min(7, mc.options.getEffectiveRenderDistance()));
        long t0 = System.nanoTime();
        update(mc.level, ccx, ccz, r);

        RenderSystem.enableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.enableCull();
        RenderSystem.enablePolygonOffset();
        RenderSystem.polygonOffset(-1f, -10f);
        mc.gameRenderer.lightTexture().turnOnLightLayer();
        shader.setSampler("Sampler2", RenderSystem.getShaderTexture(2));
        Matrix4f view = event.getModelViewMatrix();
        for (var e : MESHES.long2ObjectEntrySet()) {
            Mesh m = e.getValue();
            if (m.buffer == null) continue;
            int x = ChunkPos.getX(e.getLongKey()) << 4, z = ChunkPos.getZ(e.getLongKey()) << 4;
            if (!event.getFrustum().isVisible(new AABB(x, level.getMinBuildHeight(), z, x + 16, level.getMaxBuildHeight(), z + 16))) continue;
            shader.safeGetUniform("ChunkOffset").set((float) (x - cam.x), (float) -cam.y, (float) (z - cam.z));
            var origin = shader.getUniform("ChunkOrigin");
            if (origin != null) origin.set(x, 0, z);
            m.buffer.bind();
            m.buffer.drawWithShader(view, event.getProjectionMatrix(), shader);
        }
        ships(event, cam);
        VertexBuffer.unbind();
        mc.gameRenderer.lightTexture().turnOffLightLayer();
        RenderSystem.polygonOffset(0f, 0f);
        RenderSystem.disablePolygonOffset();
        RenderSystem.disableBlend();
        RenderSystem.depthMask(true);
        FrostPerf.frame(System.nanoTime() - t0);
    }

    private static final java.util.IdentityHashMap<FrostShips.Ship, Mesh> SHIP_MESHES = new java.util.IdentityHashMap<>();

    /** Airships: a mesh in the ship's own column grid, drawn through its pose. */
    private static void ships(RenderLevelStageEvent event, Vec3 cam) {
        var it = SHIP_MESHES.entrySet().iterator();
        while (it.hasNext()) {
            var e = it.next();
            if (!FrostShips.SHIPS.contains(e.getKey())) {
                if (e.getValue().buffer != null) e.getValue().buffer.close();
                it.remove();
            }
        }
        for (FrostShips.Ship s : FrostShips.SHIPS) {
            Mesh m = SHIP_MESHES.computeIfAbsent(s, k -> new Mesh());
            if (m.hash != s.version) {
                m.hash = s.version;
                buildShip(level, s, m);
            }
            if (m.buffer == null) continue;
            try {
                float partial = event.getPartialTick().getGameTimeDeltaPartialTick(false);
                Matrix4f model = new Matrix4f(new org.joml.Matrix4d().translation(-cam.x, -cam.y, -cam.z)
                    .mul(FrostShips.pose(s, partial)).translate(s.baseX, 0, s.baseZ));
                shader.safeGetUniform("ChunkOffset").set(0f, 0f, 0f);
                var origin = shader.getUniform("ChunkOrigin");
                if (origin != null) origin.set(s.baseX, 0, s.baseZ);
                m.buffer.bind();
                m.buffer.drawWithShader(new Matrix4f(event.getModelViewMatrix()).mul(model), event.getProjectionMatrix(), shader);
            } catch (ReflectiveOperationException ignored) {
            }
        }
    }

    private static void buildShip(ClientLevel level, FrostShips.Ship s, Mesh mesh) {
        BufferBuilder out = new BufferBuilder(BYTES, VertexFormat.Mode.QUADS, DefaultVertexFormat.BLOCK);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos air = new BlockPos.MutableBlockPos();
        for (int lx = 0; lx < s.sizeX; lx++) {
            for (int lz = 0; lz < s.sizeZ; lz++) {
                int v = s.value(lx, lz);
                if ((v & 255) <= 5) continue;
                int top = (v >>> 8) - 2048, x = s.baseX + lx, z = s.baseZ + lz;
                BlockState state = level.getBlockState(pos.set(x, top - 1, z));
                int light = LevelRenderer.getLightColor(level, air.set(x, top, z));
                for (AABB b : state.getShape(level, pos).toAabbs()) face(out, level, Direction.UP, b, lx, top - 1, lz, v & 255, light, top, FrostSurface.icy(state));
                for (Direction dir : Direction.Plane.HORIZONTAL) {
                    int n = s.value(lx + dir.getStepX(), lz + dir.getStepZ());
                    int from = Math.max(n == 0 ? top - MAX_SIDE : (n >>> 8) - 2048, top - MAX_SIDE);
                    for (int y = from; y < top; y++) {
                        BlockState side = level.getBlockState(pos.set(x, y, z));
                        if (side.isAir()) continue;
                        air.set(x + dir.getStepX(), y, z + dir.getStepZ());
                        if (level.getBlockState(air).isSolidRender(level, air)) continue;
                        int l = LevelRenderer.getLightColor(level, air);
                        for (AABB b : side.getShape(level, pos).toAabbs()) face(out, level, dir, b, lx, y, lz, v & 255, l, top, FrostSurface.icy(side));
                    }
                }
            }
        }
        MeshData data = out.build();
        if (data == null) {
            if (mesh.buffer != null) { mesh.buffer.close(); mesh.buffer = null; }
            return;
        }
        if (mesh.buffer == null) mesh.buffer = new VertexBuffer(VertexBuffer.Usage.STATIC);
        mesh.buffer.bind();
        mesh.buffer.upload(data);
        VertexBuffer.unbind();
    }

    /** Rebuilds the few chunks whose frost, surface or age asks for it, nearest first. */
    private static void update(ClientLevel level, int ccx, int ccz, int r) {
        var it = MESHES.long2ObjectEntrySet().iterator();
        while (it.hasNext()) {
            var e = it.next();
            if (Math.abs(ChunkPos.getX(e.getLongKey()) - ccx) > r || Math.abs(ChunkPos.getZ(e.getLongKey()) - ccz) > r) {
                if (e.getValue().buffer != null) e.getValue().buffer.close();
                it.remove();
            }
        }
        long now = System.nanoTime();
        int built = 0;
        for (int d = 0; d <= r && built < 2; d++) {
            for (int dx = -d; dx <= d && built < 2; dx++) {
                for (int dz = -d; dz <= d && built < 2; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != d) continue;
                    int cx = ccx + dx, cz = ccz + dz;
                    long key = ChunkPos.asLong(cx, cz);
                    Mesh m = MESHES.get(key);
                    long age = m == null ? Long.MAX_VALUE : now - m.builtAt;
                    if (age < 500_000_000L || (m != null && now - m.checkedAt < 500_000_000L) || !level.hasChunk(cx, cz)) continue;
                    int hash = hash(cx, cz);
                    if (m != null) m.checkedAt = now;
                    // block light and side shapes can change without the hash: refresh every 10 s too
                    if (m != null && m.hash == hash && age < 10_000_000_000L) continue;
                    if (m == null) MESHES.put(key, m = new Mesh());
                    m.hash = hash;
                    m.builtAt = now;
                    long t0 = System.nanoTime();
                    build(level, cx, cz, m);
                    FrostPerf.build(System.nanoTime() - t0);
                    built++;
                }
            }
        }
    }

    private static int hash(int cx, int cz) {
        int h = 1;
        for (int i = 0; i < 256; i++) {
            int v = FrostField.value((cx << 4) + (i & 15), (cz << 4) + (i >> 4));
            h = h * 31 + (v & ~15);          // ignore changes below 1/16 of frost
        }
        return h;
    }

    private static void build(ClientLevel level, int cx, int cz, Mesh mesh) {
        BufferBuilder out = new BufferBuilder(BYTES, VertexFormat.Mode.QUADS, DefaultVertexFormat.BLOCK);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos air = new BlockPos.MutableBlockPos();
        for (int lx = 0; lx < 16; lx++) {
            for (int lz = 0; lz < 16; lz++) {
                int x = (cx << 4) + lx, z = (cz << 4) + lz;
                int v = FrostField.value(x, z);
                if (v == 0) continue;
                int top = (v >>> 8) - 2048;
                leaves(out, level, x, z, lx, lz, top, v & 255);
                pos.set(x, top - 1, z);
                BlockState state = level.getBlockState(pos);
                // a thin snow layer lies on top without blocking motion: it is the visible surface then
                BlockState above = level.getBlockState(air.set(x, top, z));
                boolean snowed = above.getBlock() instanceof net.minecraft.world.level.block.SnowLayerBlock;
                boolean leafTop = state.getBlock() instanceof net.minecraft.world.level.block.LeavesBlock;
                if (!snowed && !leafTop && (v & 255) > 5 && state.getFluidState().isEmpty()) {
                    int light = LevelRenderer.getLightColor(level, air);
                    for (AABB b : state.getShape(level, pos).toAabbs()) face(out, level, Direction.UP, b, lx, top - 1, lz, v & 255, light, top, FrostSurface.icy(state));
                }
                for (Direction dir : Direction.Plane.HORIZONTAL) {
                    int n = FrostField.value(x + dir.getStepX(), z + dir.getStepZ());
                    if (n == 0 || (n & 255) <= 5) continue;
                    int from = Math.max((n >>> 8) - 2048, top - MAX_SIDE);
                    for (int y = from; y < top; y++) {
                        BlockState s = level.getBlockState(pos.set(x, y, z));
                        if (s.isAir() || !s.getFluidState().isEmpty()) continue;
                        air.set(x + dir.getStepX(), y, z + dir.getStepZ());
                        if (level.getBlockState(air).isSolidRender(level, air)) continue;
                        int light = LevelRenderer.getLightColor(level, air);
                        for (AABB b : s.getShape(level, pos).toAabbs()) face(out, level, dir, b, lx, y, lz, n & 255, light, top, FrostSurface.icy(s));
                    }
                }
            }
        }
        MeshData data = out.build();
        if (data == null) {
            if (mesh.buffer != null) { mesh.buffer.close(); mesh.buffer = null; }
            return;
        }
        if (mesh.buffer == null) mesh.buffer = new VertexBuffer(VertexBuffer.Usage.STATIC);
        mesh.buffer.bind();
        mesh.buffer.upload(data);
        VertexBuffer.unbind();
    }

    /** s-0704: whole canopies go white: every open face of the leaf blocks in the top of the column. */
    private static void leaves(BufferBuilder out, ClientLevel level, int x, int z, int lx, int lz, int top, int frost) {
        if (frost <= 12) return;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(), next = new BlockPos.MutableBlockPos();
        for (int y = top - 1; y >= top - 12; y--) {
            BlockState state = level.getBlockState(pos.set(x, y, z));
            if (!(state.getBlock() instanceof net.minecraft.world.level.block.LeavesBlock)) continue;
            for (Direction dir : Direction.values()) {
                BlockState there = level.getBlockState(next.setWithOffset(pos, dir));
                if (there.getBlock() instanceof net.minecraft.world.level.block.LeavesBlock || there.isSolidRender(level, next)) continue;
                for (AABB b : state.getShape(level, pos).toAabbs())
                    face(out, level, dir, b, lx, y, lz, frost, LevelRenderer.getLightColor(level, next), top, false, true);
            }
        }
    }

    private static void face(BufferBuilder out, ClientLevel level, Direction dir, AABB b, int x, int y, int z, int frost, int light, int wallTop, boolean icy) {
        face(out, level, dir, b, x, y, z, frost, light, wallTop, icy, false);
    }

    private static void face(BufferBuilder out, ClientLevel level, Direction dir, AABB b, int x, int y, int z, int frost, int light, int wallTop, boolean icy, boolean leaf) {
        float x0 = (float) (x + b.minX), x1 = (float) (x + b.maxX);
        float y0 = (float) (y + b.minY), y1 = (float) (y + b.maxY);
        float z0 = (float) (z + b.minZ), z1 = (float) (z + b.maxZ);
        int shade = Math.round(level.getShade(dir, true) * 255f);
        float e = 0.002f;
        float[][] q = switch (dir) {                // counter-clockwise seen from outside
            case UP -> new float[][]{{x0, y1 + e, z0}, {x0, y1 + e, z1}, {x1, y1 + e, z1}, {x1, y1 + e, z0}};
            case NORTH -> new float[][]{{x1, y1, z0 - e}, {x1, y0, z0 - e}, {x0, y0, z0 - e}, {x0, y1, z0 - e}};
            case SOUTH -> new float[][]{{x0, y1, z1 + e}, {x0, y0, z1 + e}, {x1, y0, z1 + e}, {x1, y1, z1 + e}};
            case WEST -> new float[][]{{x0 - e, y1, z0}, {x0 - e, y0, z0}, {x0 - e, y0, z1}, {x0 - e, y1, z1}};
            case EAST -> new float[][]{{x1 + e, y1, z1}, {x1 + e, y0, z1}, {x1 + e, y0, z0}, {x1 + e, y1, z0}};
            case DOWN -> new float[][]{{x0, y0 - e, z0}, {x1, y0 - e, z0}, {x1, y0 - e, z1}, {x0, y0 - e, z1}};
        };
        if (q == null) return;
        for (float[] p : q) {
            out.addVertex(p[0], p[1], p[2])
                .setColor(shade, leaf ? 128 : icy ? 255 : 0, shade, frost)
                .setUv(wallTop, 0f)
                .setLight(light)
                .setNormal(dir.getStepX(), dir.getStepY(), dir.getStepZ());
        }
    }
}
