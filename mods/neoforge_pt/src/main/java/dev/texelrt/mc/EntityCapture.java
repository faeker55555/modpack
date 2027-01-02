package dev.texelrt.mc;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.texelrt.geom.GeometryService;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.opengl.GL11;
import org.lwjgl.system.MemoryUtil;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Mobs / players / dropped items / block entities (chests, signs, beds, banners, skulls, ...) and everything inside Sable sub-levels for the
 * ray tracer. Vanilla's own renderers are run once per frame against a capturing {@link MultiBufferSource}: every vertex they would draw
 * (model parts, armor, held items, layers) is recorded as camera-relative triangles, so animations, poses and equipment come for free.
 * Textures are looked up from the render type, read back from the GL texture (works for resource textures and dynamic player skins) and
 * packed into a runtime atlas that the shaders sample through {@code INFO_ENTATLAS}.
 *
 * <h3>Model-space texels (s-0445)</h3>
 * Dynamic geometry used to be lit directly and never entered the texel cache, because its world-space texels change every frame. Now every
 * captured quad carries a <i>model-space</i> identity: {@code qid} = hash(object tag, render type, quad ordinal inside the object) - the
 * object tag is the entity id or the block entity position (plus the sub-level id inside a Sable sub-level), so it does not depend on where
 * the object is or how it is posed. The shader keys a texel by (qid, skin texel cell, side) - the texel of the skin texture, not a world
 * cell - and finds the texel centre on the surface through the triangle's uv derivatives. The cache entry therefore follows the entity
 * around, and its lighting history survives movement. Because the lighting around a moving texel changes, each quad also carries a
 * <i>history cap</i> (info bits 16..23, in frames): 0 = the quad did not move (keep everything), n = clamp the texel's history to n frames,
 * derived from how far the quad's vertices travelled since the previous frame (cap = 0.5 block / displacement).
 *
 * Vertex layout for dynamic geometry: {@code info} = flags | cap << 16, {@code pad} = block light | sky light << 4 | qid << 8
 * (qid = 0: no model-space identity, lit directly as before).
 */
public final class EntityCapture {
    public record Result(ByteBuffer verts, int tris) {}

    public static final int MAX_TRIS = 131072;
    public static final int ATLAS_W = 2048, ATLAS_H = 2048;

    private final ByteBuffer out = ByteBuffer.allocateDirect(MAX_TRIS * 3 * GeometryService.VERTEX_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private int tris;

    private record Kind(boolean skip, ResourceLocation tex, boolean quads, int id) {}

    private final Map<RenderType, Kind> kinds = new HashMap<>();
    private final Map<RenderType, Cap> caps = new HashMap<>();
    private final Map<ResourceLocation, int[]> rects = new HashMap<>();   // x, y, w, h inside the entity atlas (null = unusable)
    private ByteBuffer atlas;
    private int shelfX, shelfY, shelfH;
    private boolean atlasDirty;
    private int skippedEntities;
    private int kindSeq = 1;

    // per frame state
    private double camX, camY, camZ;
    private boolean texels;
    private Map<Long, double[]> prevPos = new HashMap<>(), nextPos = new HashMap<>();
    // the object that is being rendered right now
    private int curTag;
    /** s-0705: light sources aboard Sable sub-levels, at their world position this frame (HeldLight.fillShips). */
    record ShipLamp(double x, double y, double z, BlockPos plot, int light) {}
    final java.util.List<ShipLamp> shipLamps = new java.util.ArrayList<>();
    private final Map<Integer, Integer> glowing = new HashMap<>();   // object tag -> emission level (glowing item entities)
    private SableBridge.Xf curXf;
    private final Map<java.util.UUID, long[]> subBlocks = new HashMap<>();
    private final Map<java.util.UUID, Integer> subStamp = new HashMap<>();
    private int captureCount;
    private int selfTag;            // s-0565: object tag of the first-person player's body (0 = none)
    private boolean fwActive;
    private int fwPending, fwInstancesStat;
    private double curAx, curAy, curAz;
    // statistics of the last capture (for the perf log / tests)
    private int lastEntities, lastBlockEntities, lastSubLevelObjects;

    public boolean atlasDirty() { return atlasDirty; }

    public ByteBuffer atlas() {
        atlasDirty = false;
        return atlas;
    }

    public int failures() { return skippedEntities; }

    public String stats() {
        return lastEntities + " entities, " + lastBlockEntities + " block entities, " + lastSubLevelObjects + " in sub-levels"
            + (fwActive ? ", " + FlywheelCompat.stats() : "");
    }

    public void reset() {
        rects.clear();
        kinds.clear();
        prevPos.clear();
        nextPos.clear();
        if (atlas != null) MemoryUtil.memFree(atlas);
        atlas = null;
        shelfX = shelfY = shelfH = 0;
        atlasDirty = false;
    }

    // ------------------------------------------------------------------ capture
    public Result capture(Minecraft mc, ClientLevel level, Camera camera, float partial, double range) {
        tris = 0;
        captureCount++;
        selfTag = 0;
        glowing.clear();
        shipLamps.clear();
        out.clear();
        caps.clear();
        nextPos.clear();
        lastEntities = lastBlockEntities = lastSubLevelObjects = 0;
        Vec3 cam = camera.getPosition();
        camX = cam.x;
        camY = cam.y;
        camZ = cam.z;
        texels = RtConfig.ENTITY_TEXELS.get();
        boolean sable = RtConfig.SABLE_ENABLED.get() && SableBridge.available();
        double r2 = range * range;
        EntityRenderDispatcher erd = mc.getEntityRenderDispatcher();
        MultiBufferSource src = rt -> capFor(mc, rt);
        Map<Object, SableBridge.Xf> xfs = new HashMap<>();
        fwActive = FlywheelCompat.nativeActive(level);
        fwPending = 0;

        for (Entity e : level.entitiesForRendering()) {
            if (e.isRemoved()) continue;
            if (fwActive && FlywheelCompat.skipVanilla(e)) continue;        // drawn by its Flywheel visual
            boolean self = e == camera.getEntity() && !camera.isDetached();      // first person: own body for reflections only (INFO_SELF)
            if (self && e.isSpectator()) continue;
            SableBridge.Xf xf = null;
            if (sable) {
                Object sub = SableBridge.containing(level, e.getX(), e.getZ());
                if (sub != null) {
                    xf = xfs.computeIfAbsent(sub, s -> SableBridge.renderXf(s, partial));
                    if (xf == null) continue;
                }
            }
            double ax = Mth.lerp(partial, e.xOld, e.getX());
            double ay = Mth.lerp(partial, e.yOld, e.getY());
            double az = Mth.lerp(partial, e.zOld, e.getZ());
            if (xf == null) {
                double dx = ax - camX, dy = ay - camY, dz = az - camZ;
                if (dx * dx + dy * dy + dz * dz > r2) continue;
            } else {
                double[] g = new double[3];
                xf.apply(ax, ay, az, g);
                double dx = g[0] - camX, dy = g[1] - camY, dz = g[2] - camZ;
                if (dx * dx + dy * dy + dz * dz > r2) continue;
            }
            float yaw = Mth.lerp(partial, e.yRotO, e.getYRot());
            int tag = 0x10000000 ^ (e.getId() * 0x9E3779B1) ^ (xf != null ? xf.id.hashCode() : 0);
            if (self) selfTag = tag;
            if (e instanceof net.minecraft.world.entity.item.ItemEntity ie) {       // s-0666 (#12): the dropped item itself glows
                int lv = HeldLight.levelOf(ie.getItem());
                if (lv > 0) glowing.put(tag, lv);
            }
            begin(tag, xf, ax, ay, az);
            try {
                erd.render(e, 0, 0, 0, yaw, partial, new PoseStack(), src, erd.getPackedLightCoords(e, partial));
            } catch (Throwable t) {
                skippedEntities++;
            }
            end();
            lastEntities++;
            if (xf != null) lastSubLevelObjects++;
        }

        if (RtConfig.BLOCK_ENTITIES_ENABLED.get()) {
            BlockEntityRenderDispatcher bd = mc.getBlockEntityRenderDispatcher();
            try {
                bd.prepare(level, camera, mc.hitResult);       // vanilla only does this inside its own world render (skipped in full override)
            } catch (Throwable ignored) {
            }
            int cr = (int) Math.ceil(range / 16.0) + 1;
            int ccx = Mth.floor(camX) >> 4, ccz = Mth.floor(camZ) >> 4;
            for (int dx = -cr; dx <= cr; dx++) {
                for (int dz = -cr; dz <= cr; dz++) {
                    ChunkAccess ca = level.getChunkSource().getChunk(ccx + dx, ccz + dz, ChunkStatus.FULL, false);
                    if (!(ca instanceof LevelChunk lc)) continue;
                    for (BlockEntity be : lc.getBlockEntities().values()) {
                        BlockPos bp = be.getBlockPos();
                        double ddx = bp.getX() + 0.5 - camX, ddy = bp.getY() + 0.5 - camY, ddz = bp.getZ() + 0.5 - camZ;
                        if (ddx * ddx + ddy * ddy + ddz * ddz > r2) continue;
                        int tag = 0x20000000 ^ SableBridge.tagOf(new java.util.UUID(0, 0), bp);
                        if (HeldLight.isTank(be.getBlockState())) glowing.put(tag, be.getBlockState().getLightEmission(level, bp) & 15);   // s-0704 (#25): the fluid glows
                        renderBlockEntity(bd, be, partial, src, null, tag);
                    }
                }
            }
            if (sable) {
                for (Object sub : SableBridge.nearby(level, camX, camY, camZ, range)) {
                    SableBridge.Xf xf = xfs.computeIfAbsent(sub, s -> SableBridge.renderXf(s, partial));
                    if (xf == null) continue;
                    for (BlockEntity be : SableBridge.blockEntities(level, sub, 256)) {
                        int tag = 0x20000000 ^ SableBridge.tagOf(xf.id, be.getBlockPos());
                        if (HeldLight.isTank(be.getBlockState())) glowing.put(tag, be.getBlockState().getLightEmission(level, be.getBlockPos()) & 15);
                        renderBlockEntity(bd, be, partial, src, xf, tag);
                        lastSubLevelObjects++;
                    }
                }
            }
        }

        if (sable && RtConfig.SABLE_TERRAIN.get()) renderSubLevelBlocks(mc, level, partial, range, src, xfs);

        // s-0449: Flywheel visuals (Create kinetics, contraptions, ...) through the capture backend
        if (fwActive) FlywheelCompat.captureNative(new FwSink(mc, sable, xfs, r2, partial), mc, level, camera, partial, range);

        for (Cap c : caps.values()) c.flush();
        caps.clear();
        Map<Long, double[]> t = prevPos;       // positions of this frame become the reference of the next one (objects not seen drop out)
        prevPos = nextPos;
        nextPos = t;
        out.position(0).limit(tris * 3 * GeometryService.VERTEX_SIZE);
        return new Result(out, tris);
    }

    /** Blocks of Sable sub-levels: block models rendered through the capture buffers with the interpolated render pose of the sub-level. */
    private void renderSubLevelBlocks(Minecraft mc, ClientLevel level, float partial, double range, MultiBufferSource src, Map<Object, SableBridge.Xf> xfs) {
        net.minecraft.client.renderer.block.BlockRenderDispatcher brd = mc.getBlockRenderer();
        net.minecraft.util.RandomSource rnd = net.minecraft.util.RandomSource.create();
        PoseStack ps = new PoseStack();
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        for (Object sub : SableBridge.nearby(level, camX, camY, camZ, range)) {
            SableBridge.Xf xf = xfs.computeIfAbsent(sub, s -> SableBridge.renderXf(s, partial));
            if (xf == null) continue;
            long[] list = subBlocks.get(xf.id);
            Integer st = subStamp.get(xf.id);
            if (list == null || st == null || captureCount - st > 20) {
                list = SableBridge.modelBlocks(level, sub, 64, 20000);
                subBlocks.put(xf.id, list);
                subStamp.put(xf.id, captureCount);
            }
            for (long l : list) {
                if (tris + 16 > MAX_TRIS) return;
                mp.set(l);
                net.minecraft.world.level.block.state.BlockState bs = level.getBlockState(mp);
                if (bs.isAir() || bs.getRenderShape() != net.minecraft.world.level.block.RenderShape.MODEL) continue;
                int tag = 0x40000000 ^ SableBridge.tagOf(xf.id, mp);
                int light = bs.getLightEmission(level, mp) & 15;        // s-0705: blocks aboard glow like blocks on the ground
                if (light > 0) {
                    if (!HeldLight.isTank(bs)) glowing.put(tag, light);     // a tank's light belongs to its fluid, not its walls
                    double[] g = new double[3];
                    xf.apply(mp.getX() + 0.5, mp.getY() + 0.5, mp.getZ() + 0.5, g);
                    shipLamps.add(new ShipLamp(g[0], g[1], g[2], mp.immutable(), light));
                }
                begin(tag, xf, mp.getX(), mp.getY(), mp.getZ());
                try {
                    net.minecraft.client.resources.model.BakedModel bm = brd.getBlockModel(bs);
                    var md = bm.getModelData(level, mp, bs, level.getModelData(mp));
                    for (RenderType rt : bm.getRenderTypes(bs, rnd, md)) {
                        rnd.setSeed(bs.getSeed(mp));
                        brd.renderBatched(bs, mp, level, ps, src.getBuffer(rt), true, rnd, md, rt);
                    }
                } catch (Throwable t) {
                    skippedEntities++;
                }
                end();
                lastSubLevelObjects++;
            }
        }
    }

    private void renderBlockEntity(BlockEntityRenderDispatcher bd, BlockEntity be, float partial, MultiBufferSource src, SableBridge.Xf xf, int tag) {
        if (be.isRemoved() || be.getLevel() == null) return;
        if (fwActive && FlywheelCompat.skipVanilla(be)) return;      // drawn by its Flywheel visual
        BlockPos bp = be.getBlockPos();
        begin(tag, xf, bp.getX(), bp.getY(), bp.getZ());
        try {
            if (xf == null) bd.render(be, partial, new PoseStack(), src);       // renders at the block's own origin; vanilla's LevelRenderer does the translation
            else renderAboard(bd, be, partial, src);
        } catch (Throwable t) {
            skippedEntities++;
        }
        end();
        lastBlockEntities++;
    }

    /**
     * s-0705: the dispatcher's render() drops block entities that are far from the camera, and a sub-level's sit at far-off plot
     * coordinates: call the renderer directly (the caller has already range checked the sub-level).
     */
    private static <T extends BlockEntity> void renderAboard(BlockEntityRenderDispatcher bd, T be, float partial, MultiBufferSource src) {
        var renderer = bd.getRenderer(be);
        if (renderer == null || !be.getType().isValid(be.getBlockState())) return;
        renderer.render(be, partial, new PoseStack(), src, net.minecraft.client.renderer.LevelRenderer.getLightColor(be.getLevel(), be.getBlockPos()),
            net.minecraft.client.renderer.texture.OverlayTexture.NO_OVERLAY);
    }

    private void begin(int tag, SableBridge.Xf xf, double ax, double ay, double az) {
        curTag = tag;
        curXf = xf;
        curAx = ax;
        curAy = ay;
        curAz = az;
    }

    private void end() {
        for (Cap c : caps.values()) c.commit();     // the open vertex belongs to the object that just finished
    }

    private VertexConsumer capFor(Minecraft mc, RenderType rt) {
        Kind k = kinds.computeIfAbsent(rt, r -> classify(r));
        if (k.skip()) return NULL;
        Cap c = caps.get(rt);
        if (c == null) {
            int[] rect = null;
            if (!TextureAtlas.LOCATION_BLOCKS.equals(k.tex())) {
                rect = rectFor(mc, k.tex());
                if (rect == null) return NULL;         // texture not available (yet)
            }
            c = new Cap(k, rect);
            caps.put(rt, c);
        }
        return c;
    }

    private static final String[] SKIP = {"shadow", "glint", "outline", "lines", "eyes", "swirl", "lightning", "beacon", "wind",
        "leash", "crumbling", "text", "gui", "portal", "gateway", "breeze", "see_through", "debug", "line", "water_mask"};

    private Kind classify(RenderType rt) {
        VertexFormat.Mode mode = rt.mode();
        boolean quads = mode == VertexFormat.Mode.QUADS;
        if (!quads && mode != VertexFormat.Mode.TRIANGLES) return new Kind(true, null, false, 0);
        String s = rt.toString();
        int a = s.indexOf('['), b = s.indexOf(':');
        String name = (a >= 0 && b > a ? s.substring(a + 1, b) : s).toLowerCase();
        for (String t : SKIP) if (name.contains(t)) return new Kind(true, null, false, 0);
        ResourceLocation tex = textureOf(rt);
        if (tex == null) return new Kind(true, null, false, 0);
        return new Kind(false, tex, quads, kindSeq++);
    }

    /** Finds the texture of a composite render type without depending on obfuscated member names. */
    private static ResourceLocation textureOf(RenderType rt) {
        try {
            Object state = null;
            for (Class<?> c = rt.getClass(); c != null && state == null; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (RenderType.CompositeState.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        state = f.get(rt);
                        break;
                    }
                }
            }
            if (state == null) return null;
            for (Field f : state.getClass().getDeclaredFields()) {
                if (!RenderStateShard.EmptyTextureStateShard.class.isAssignableFrom(f.getType())) continue;
                f.setAccessible(true);
                Object shard = f.get(state);
                if (shard == null) continue;
                for (Class<?> c = shard.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                    for (Method m : c.getDeclaredMethods()) {
                        if (m.getParameterCount() != 0 || !Optional.class.isAssignableFrom(m.getReturnType())) continue;
                        m.setAccessible(true);
                        Object r = m.invoke(shard);
                        if (r instanceof Optional<?> o && o.isPresent() && o.get() instanceof ResourceLocation rl) return rl;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ------------------------------------------------------------------ atlas
    private int[] rectFor(Minecraft mc, ResourceLocation tex) {
        if (rects.containsKey(tex)) return rects.get(tex);
        int[] r = null;
        try {
            AbstractTexture t = mc.getTextureManager().getTexture(tex);
            if (t.getId() <= 0) return null;                     // not uploaded yet: retry next frame
            GlStateManager._bindTexture(t.getId());
            int w = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
            int h = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
            if (w <= 0 || h <= 0) return null;                   // not uploaded yet (e.g. a skin still downloading): retry next frame
            if (w * (long) h > 1024L * 1024L) { /* too large for the runtime atlas */ } else {
                if (atlas == null) atlas = MemoryUtil.memCalloc(ATLAS_W * ATLAS_H * 4);
                if (shelfX + w > ATLAS_W) {
                    shelfY += shelfH;
                    shelfX = 0;
                    shelfH = 0;
                }
                if (shelfY + h <= ATLAS_H) {
                    ByteBuffer tmp = MemoryUtil.memAlloc(w * h * 4);
                    try {
                        GlPresenter.setPackState();      // tightly packed readback, whatever other GL code left behind
                        GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, tmp);
                        if (GlPresenter.glCheckEnabled()) GlPresenter.checkGl("entity texture readback");
                        for (int y = 0; y < h; y++) atlas.put(((shelfY + y) * ATLAS_W + shelfX) * 4, tmp, y * w * 4, w * 4);
                    } finally {
                        MemoryUtil.memFree(tmp);
                    }
                    r = new int[]{shelfX, shelfY, w, h};
                    shelfX += w;
                    shelfH = Math.max(shelfH, h);
                    atlasDirty = true;
                }
            }
        } catch (Throwable ignored) {
        }
        rects.put(tex, r);
        return r;
    }

    // ------------------------------------------------------------------ model-space identity
    static int mix(int a, int b, int c) {
        int h = a * 0x9E3779B1;
        h = (h ^ (h >>> 15)) * 0x85EBCA6B + b;
        h = (h ^ (h >>> 13)) * 0xC2B2AE35 + c;
        h ^= h >>> 16;
        h *= 0x7FEB352D;
        h ^= h >>> 15;
        return h;
    }

    /** History cap in frames for a quad that travelled {@code d} blocks since the previous frame (-1 = unknown). 0 = static. */
    static int capCode(double d) {
        if (d < 0) return 6;
        if (d < 0.0015) return 0;
        return (int) Mth.clamp(0.5 / d, 2.0, 255.0);
    }

    /** Sink for {@link FlywheelCapture}: ranges, Sable sub-level poses and the triangle budget of the shared capture buffers. */
    private final class FwSink implements CaptureSink {
        private final Minecraft mc;
        private final boolean sable;
        private final Map<Object, SableBridge.Xf> xfs;
        private final double r2;
        private final float partial;
        private final double[] g = new double[3];
        private final Map<Long, Object> chunkSub = new HashMap<>();
        private static final Object NONE = new Object();

        FwSink(Minecraft mc, boolean sable, Map<Object, SableBridge.Xf> xfs, double r2, float partial) {
            this.mc = mc;
            this.sable = sable;
            this.xfs = xfs;
            this.r2 = r2;
            this.partial = partial;
        }

        @Override public VertexConsumer buffer(RenderType rt) { return capFor(mc, rt); }

        @Override public void begin(int tag, SableBridge.Xf xf, double ax, double ay, double az) { EntityCapture.this.begin(tag, xf, ax, ay, az); }

        @Override public void end() { EntityCapture.this.end(); }

        @Override public boolean resolve(double x, double y, double z, SableBridge.Xf[] out) {
            SableBridge.Xf xf = null;
            if (sable) {
                long ck = ((long) (Mth.floor(x) >> 4) << 32) ^ (Mth.floor(z) >> 4 & 0xFFFFFFFFL);
                Object sub = chunkSub.get(ck);
                if (sub == null) {
                    sub = SableBridge.containing(mc.level, x, z);
                    // s-0688: the marker has to be used on this lookup too, else the first object of every chunk is dropped
                    if (sub == null) sub = NONE;
                    chunkSub.put(ck, sub);
                }
                if (sub != NONE) {
                    xf = xfs.computeIfAbsent(sub, s -> SableBridge.renderXf(s, partial));
                    if (xf == null) return false;
                }
            }
            double gx = x, gy = y, gz = z;
            if (xf != null) {
                xf.apply(x, y, z, g);
                gx = g[0];
                gy = g[1];
                gz = g[2];
            }
            double dx = gx - camX, dy = gy - camY, dz = gz - camZ;
            if (dx * dx + dy * dy + dz * dz > r2) return false;
            out[0] = xf;
            if (xf != null) lastSubLevelObjects++;
            return true;
        }

        @Override public boolean reserve(int n) {
            if (fwPending + n > MAX_TRIS - 16384) return false;       // keep room for mobs and block entities
            fwPending += n;
            return true;
        }
    }

    // ------------------------------------------------------------------ vertex capture
    private static final VertexConsumer NULL = new VertexConsumer() {
        @Override public VertexConsumer addVertex(float x, float y, float z) { return this; }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { return this; }
        @Override public VertexConsumer setUv(float u, float v) { return this; }
        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
    };

    private final class Cap implements VertexConsumer {
        private final Kind kind;
        private final int[] rect;
        private float[] pos = new float[3 * 1024];
        private float[] uv = new float[2 * 1024];
        private int[] col = new int[1024];
        private int[] lit = new int[1024];
        private int[] vtag = new int[1024];
        private int n;
        private boolean open;
        private float cx, cy, cz, cu, cv;
        private int ccol = 0xFFFFFFFF, clit = 15 << 8;
        private boolean hurt;
        private final double[] tmp = new double[3];

        Cap(Kind kind, int[] rect) {
            this.kind = kind;
            this.rect = rect;
        }

        private void commit() {
            if (!open) return;
            open = false;
            if (n == col.length) {
                pos = java.util.Arrays.copyOf(pos, pos.length * 2);
                uv = java.util.Arrays.copyOf(uv, uv.length * 2);
                col = java.util.Arrays.copyOf(col, col.length * 2);
                lit = java.util.Arrays.copyOf(lit, lit.length * 2);
                vtag = java.util.Arrays.copyOf(vtag, vtag.length * 2);
            }
            // object-local -> (sub-level) world -> camera relative
            double wx = cx + curAx, wy = cy + curAy, wz = cz + curAz;
            if (curXf != null) {
                curXf.apply(wx, wy, wz, tmp);
                wx = tmp[0];
                wy = tmp[1];
                wz = tmp[2];
            }
            pos[3 * n] = (float) (wx - camX);
            pos[3 * n + 1] = (float) (wy - camY);
            pos[3 * n + 2] = (float) (wz - camZ);
            uv[2 * n] = cu;
            uv[2 * n + 1] = cv;
            int c = ccol;
            if (hurt) {      // damage flash: keep red, damp green / blue
                int g = (int) (((c >> 8) & 255) * 0.45f), b = (int) ((c & 255) * 0.45f);
                c = (c & 0xFFFF0000) | (g << 8) | b;
            }
            col[n] = c;
            lit[n] = clit;
            vtag[n] = curTag;
            n++;
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            commit();
            cx = x;
            cy = y;
            cz = z;
            cu = cv = 0f;
            ccol = 0xFFFFFFFF;
            clit = 15 << 8;
            hurt = false;
            open = true;
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            ccol = (a & 255) << 24 | (r & 255) << 16 | (g & 255) << 8 | (b & 255);
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            cu = u;
            cv = v;
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            hurt = v == 3;      // OverlayTexture.RED_OVERLAY_V
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            clit = Math.min(15, Math.max(0, u >> 4)) | Math.min(15, Math.max(0, v >> 4)) << 8;
            return this;
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) { return this; }

        void flush() {
            commit();
            int step = kind.quads() ? 4 : 3;
            int baseInfo = GeometryService.INFO_CUTOUT | GeometryService.INFO_ENTITY | (rect != null ? GeometryService.INFO_ENTATLAS : 0);
            int s = 0;
            while (s < n) {
                // consecutive vertices of one object (the object tag changes whenever the next entity / block entity starts)
                int tag = vtag[s], e = s;
                while (e < n && vtag[e] == tag) e++;
                long gk = ((long) tag << 12) ^ kind.id();
                double[] cur = new double[(e - s) * 3];
                for (int i = 0; i < e - s; i++) {
                    cur[3 * i] = pos[3 * (s + i)] + camX;
                    cur[3 * i + 1] = pos[3 * (s + i) + 1] + camY;
                    cur[3 * i + 2] = pos[3 * (s + i) + 2] + camZ;
                }
                double[] prev = prevPos.get(gk);
                nextPos.put(gk, cur);
                boolean same = prev != null && prev.length == cur.length;
                int ord = 0;
                for (int q = s; q + step <= e; q += step, ord++) {
                    int qid = 0, cap = 0;
                    if (texels) {
                        qid = mix(tag, kind.id(), ord) & 0xFFFFFF;
                        if (qid == 0) qid = 1;
                        if (prev != null) {
                            double d = 0;
                            if (same) {
                                for (int k = 0; k < step; k++) {
                                    int o = (q - s + k) * 3;
                                    d = Math.max(d, Math.max(Math.abs(cur[o] - prev[o]), Math.max(Math.abs(cur[o + 1] - prev[o + 1]), Math.abs(cur[o + 2] - prev[o + 2]))));
                                }
                            } else {
                                d = -1;
                            }
                            cap = capCode(d);
                        }
                    }
                    int info = baseInfo | glowing.getOrDefault(tag, 0) | (cap << 16) | (selfTag != 0 && tag == selfTag ? GeometryService.INFO_SELF : 0);
                    if (kind.quads()) {
                        if (tris + 2 > MAX_TRIS) return;
                        put(q, info, qid); put(q + 1, info, qid); put(q + 2, info, qid);
                        put(q, info, qid); put(q + 2, info, qid); put(q + 3, info, qid);
                        tris += 2;
                    } else {
                        if (tris + 1 > MAX_TRIS) return;
                        put(q, info, qid); put(q + 1, info, qid); put(q + 2, info, qid);
                        tris += 1;
                    }
                }
                s = e;
            }
        }

        private void put(int i, int info, int qid) {
            float u = uv[2 * i], v = uv[2 * i + 1];
            if (rect != null) {
                u = (rect[0] + Mth.clamp(u, 0f, 1f) * rect[2]) / ATLAS_W;
                v = (rect[1] + Mth.clamp(v, 0f, 1f) * rect[3]) / ATLAS_H;
            }
            int l = lit[i];
            int pad = (l & 15) | (((l >> 8) & 15) << 4) | (qid << 8);
            out.putFloat(pos[3 * i]).putFloat(pos[3 * i + 1]).putFloat(pos[3 * i + 2])
                .putFloat(u).putFloat(v).putInt(col[i]).putInt(info).putInt(pad);
        }
    }
}
