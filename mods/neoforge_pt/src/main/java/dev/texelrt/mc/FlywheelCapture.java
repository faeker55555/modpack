package dev.texelrt.mc;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.engine_room.flywheel.api.backend.Backend;
import dev.engine_room.flywheel.api.backend.Engine;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.api.instance.Instance;
import dev.engine_room.flywheel.api.instance.InstanceHandle;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.instance.Instancer;
import dev.engine_room.flywheel.api.instance.InstancerProvider;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.material.Transparency;
import dev.engine_room.flywheel.api.model.Mesh;
import dev.engine_room.flywheel.api.model.Model;
import dev.engine_room.flywheel.api.task.Plan;
import dev.engine_room.flywheel.api.vertex.MutableVertexList;
import dev.engine_room.flywheel.api.visualization.VisualEmbedding;
import dev.engine_room.flywheel.api.visualization.VisualizationManager;
import dev.engine_room.flywheel.lib.instance.ColoredLitInstance;
import dev.engine_room.flywheel.lib.instance.OrientedInstance;
import dev.engine_room.flywheel.lib.instance.PosedInstance;
import dev.engine_room.flywheel.lib.instance.TransformedInstance;
import dev.engine_room.flywheel.lib.task.SimplePlan;
import dev.engine_room.flywheel.lib.task.functional.RunnableWithContext;
import dev.engine_room.flywheel.lib.visualization.VisualizationHelper;
import dev.texelrt.TexelRtMod;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderBuffers;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.Vec3i;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3fc;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryUtil;

import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Native Flywheel support for the path tracer (s-0449). Instead of switching Flywheel off (which makes Create fall back to block entity
 * renderers that are missing for many kinetic parts), TexelRT registers its own Flywheel {@link Backend} {@code texelrt:capture}.
 * Flywheel keeps running all visuals (Create shafts / cogs / belts / contraptions / fluids, Sable sub-level visuals, ...), but every
 * {@link Instancer} is a plain CPU list. Each frame {@link #capture} walks all instances, applies the same per-vertex maths as the
 * instance vertex shaders of Flywheel and Create ({@code transformed / posed / oriented / rotating / scrolling / fluid}) to the mesh of the
 * instancer's model and emits the triangles into {@link EntityCapture}'s buffers, i.e. exactly like model parts of mobs: model-space
 * texel ids per instance, history caps from the vertex motion, block atlas or own texture, Sable sub-level poses.
 *
 * <p>Visual embeddings (contraptions) are chained: world = embedding pose * instance transform. Positions are relative to the engine's
 * render origin (a Vec3i near the camera); the origin is added back per object through {@link CaptureSink#begin}.
 */
public final class FlywheelCapture {
    public static final ResourceLocation ID = ResourceLocation.fromNamespaceAndPath("texelrt", "capture");
    private static final AtomicInteger SERIAL = new AtomicInteger(1);
    private static volatile Eng current;
    private static boolean registered;
    private static boolean hasCreate;
    private static int lastInstances, lastTris;
    private static boolean warned;

    private FlywheelCapture() {}

    // ------------------------------------------------------------------ registration / queries
    /** Registers the backend in Flywheel's registry (must happen before the registries are frozen: mod construction). */
    public static synchronized boolean register() {
        if (registered) return true;
        try {
            if (Backend.REGISTRY.isFrozen()) {
                TexelRtMod.LOG.warn("TexelRT: Flywheel registries already frozen, native Flywheel capture unavailable");
                return false;
            }
            Backend.REGISTRY.register(ID, new CaptureBackend());
            registered = true;
            try {
                Class.forName("com.simibubi.create.content.kinetics.base.RotatingInstance", false, FlywheelCapture.class.getClassLoader());
                hasCreate = true;
            } catch (Throwable t) {
                hasCreate = false;
            }
            TexelRtMod.LOG.info("TexelRT: registered Flywheel backend {} (Create instance types: {})", ID, hasCreate);
        } catch (Throwable t) {
            TexelRtMod.LOG.warn("TexelRT: could not register the Flywheel capture backend: {}", t.toString());
        }
        return registered;
    }

    public static boolean registered() { return registered; }

    /** True while Flywheel actually runs on the capture engine of this level. */
    public static boolean engineActive(Object level) {
        Eng e = current;
        return e != null && e.level == level;
    }

    /** Mining cracks on the instances that belong to {@code bp}; (dx, dy, dz) = block corner relative to the camera. */
    static void cracks(ClientLevel level, BlockPos bp, VertexConsumer out, float dx, float dy, float dz) {
        Eng eng = current;
        if (eng == null || eng.level != level) return;
        Vec3i o = eng.origin;
        float ticks = level.getGameTime() + Minecraft.getInstance().getTimer().getGameTimeDeltaPartialTick(false);
        Matrix4f m = new Matrix4f();
        Vector3f v = new Vector3f();
        float[] x = new float[3];
        for (Inst<?> inst : eng.root.instancers.values()) {
            Parsed[] meshes = null;
            for (Entry en : inst.snapshot()) {
                if (en.h.deleted || !en.h.visible) continue;
                m.identity();
                if (transform(en.inst, m, ticks / 20f, ticks, x) == 0 || Math.abs(m.determinant()) < 1e-12f) continue;
                m.transformPosition(0.5f, 0.5f, 0.5f, v);
                if (Mth.floor(v.x + o.getX()) != bp.getX() || Mth.floor(v.y + o.getY()) != bp.getY() || Mth.floor(v.z + o.getZ()) != bp.getZ()) continue;
                if (meshes == null) meshes = inst.parsed();
                // engine space -> camera relative
                float sx = o.getX() - bp.getX() + dx, sy = o.getY() - bp.getY() + dy, sz = o.getZ() - bp.getZ() + dz;
                for (Parsed p : meshes) {
                    int per = p.quads ? 4 : 3, count = p.quads ? p.n : p.idx.length;
                    for (int i = 0; i + per <= count; i += per) {
                        for (int k = 0; k < 4; k++) {          // a triangle becomes a quad with a doubled corner
                            int c = i + Math.min(k, per - 1), j = p.quads ? c : p.idx[c];
                            m.transformPosition(p.px[j], p.py[j], p.pz[j], v);
                            out.addVertex(v.x + sx, v.y + sy, v.z + sz).setColor(-1).setUv(0f, 0f).setOverlay(0).setLight(0xF000F0);
                            m.transformDirection(p.nx[j], p.ny[j], p.nz[j], v).normalize();
                            out.setNormal(v.x, v.y, v.z);
                        }
                    }
                }
            }
        }
    }

    /** Applies the instance's vertex shader maths to {@code m}; returns the vertex mode, 0 = do not draw. */
    private static int transform(Instance in, Matrix4f m, float seconds, float ticks, float[] x) {
        int mode = hasCreate ? FlywheelCreate.prep(in, m, seconds, ticks, x) : -1;
        if (mode >= 0) return mode;
        if (in instanceof TransformedInstance t) m.mul(t.pose);
        else if (in instanceof PosedInstance p) m.mul(p.pose);
        else if (in instanceof OrientedInstance oi) {
            m.translate(oi.posX + oi.pivotX, oi.posY + oi.pivotY, oi.posZ + oi.pivotZ).rotate(oi.rotation).translate(-oi.pivotX, -oi.pivotY, -oi.pivotZ);
        } else return 0;
        return 1;
    }

    public static String stats() { return lastInstances + " flywheel instances, " + lastTris + " tris"; }

    public static boolean skipVanilla(BlockEntity be) {
        try {
            return VisualizationHelper.skipVanillaRender(be);
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean skipVanilla(Entity e) {
        try {
            return VisualizationHelper.skipVanillaRender(e);
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------ backend / engine
    private static final class CaptureBackend implements Backend {
        @Override public Engine createEngine(LevelAccessor level) {
            Eng e = new Eng(level);
            current = e;
            TexelRtMod.LOG.info("TexelRT: Flywheel capture engine created");
            return e;
        }

        @Override public int priority() { return -1_000_000; }

        @Override public boolean isSupported() { return true; }
    }

    private static final class Eng implements Engine {
        final LevelAccessor level;
        volatile Vec3i origin = Vec3i.ZERO;
        boolean originSet;
        final Ctx root;
        final List<Ctx> ctxs = new CopyOnWriteArrayList<>();
        final AtomicInteger renders = new AtomicInteger();
        int seenRenders;

        Eng(LevelAccessor level) {
            this.level = level;
            root = new Ctx(this, null, Vec3i.ZERO, true);
            ctxs.add(root);
        }

        @Override public dev.engine_room.flywheel.api.visualization.VisualizationContext createVisualizationContext() { return root; }

        @Override public Plan<RenderContext> createFramePlan() {
            return SimplePlan.<RenderContext>of((RunnableWithContext<RenderContext>) c -> { });
        }

        @Override public Vec3i renderOrigin() { return origin; }

        @Override public boolean updateRenderOrigin(Camera camera) {
            Vec3 p = camera.getPosition();
            Vec3i o = origin;
            if (originSet && Math.abs(p.x - o.getX()) < 100 && Math.abs(p.y - o.getY()) < 100 && Math.abs(p.z - o.getZ()) < 100) return false;
            originSet = true;
            origin = new Vec3i(Mth.floor(p.x) >> 4 << 4, Mth.floor(p.y) >> 4 << 4, Mth.floor(p.z) >> 4 << 4);
            return true;
        }

        @Override public void lightSections(LongSet sections) { }

        @Override public void onLightUpdate(SectionPos sectionPos, LightLayer layer) { }

        @Override public void render(RenderContext context) { renders.incrementAndGet(); }

        @Override public void renderCrumbling(RenderContext context, List<CrumblingBlock> crumblingBlocks) { }

        @Override public void delete() {
            if (current == this) current = null;
            ctxs.clear();
        }
    }

    // ------------------------------------------------------------------ visualization contexts (root + embeddings)
    private record Key(InstanceType<?> type, Model model, int bias) {}

    private static final class Ctx implements VisualEmbedding, InstancerProvider {
        final Eng eng;
        final Ctx parent;
        final Vec3i origin;
        final boolean isRoot;
        final Matrix4f pose = new Matrix4f();
        final Map<Key, Inst<?>> instancers = new ConcurrentHashMap<>();
        volatile boolean deleted;

        Ctx(Eng eng, Ctx parent, Vec3i origin, boolean isRoot) {
            this.eng = eng;
            this.parent = parent;
            this.origin = origin;
            this.isRoot = isRoot;
        }

        @Override public InstancerProvider instancerProvider() { return this; }

        @Override public Vec3i renderOrigin() { return isRoot ? eng.origin : origin; }

        @Override public VisualEmbedding createEmbedding(Vec3i renderOrigin) {
            Ctx c = new Ctx(eng, this, renderOrigin, false);
            eng.ctxs.add(c);
            return c;
        }

        @Override public void transforms(Matrix4fc matrix, Matrix3fc normal) {
            synchronized (pose) { pose.set(matrix); }
        }

        @Override public void delete() {
            deleted = true;
            instancers.clear();
        }

        boolean isDeleted() { return deleted || (parent != null && parent.isDeleted()); }

        /** local space of this context -> engine render-origin space. */
        Matrix4f world(Matrix4f out) {
            if (parent != null) parent.world(out); else out.identity();
            if (!isRoot) synchronized (pose) { out.mul(pose); }
            return out;
        }

        @SuppressWarnings("unchecked")
        @Override public <I extends Instance> Instancer<I> instancer(InstanceType<I> type, Model model, int bias) {
            return (Instancer<I>) instancers.computeIfAbsent(new Key(type, model, bias), k -> new Inst<>(type, model));
        }
    }

    private static final class Handle implements InstanceHandle {
        volatile boolean visible = true, deleted;
        volatile Inst<?> owner;
        final int serial = SERIAL.getAndIncrement();

        @Override public void setChanged() { }

        @Override public void setDeleted() { deleted = true; }

        @Override public void setVisible(boolean v) { visible = v; }

        @Override public boolean isVisible() { return visible; }
    }

    private record Entry(Handle h, Instance inst) {}

    private static final class Inst<I extends Instance> implements Instancer<I> {
        final InstanceType<I> type;
        final Model model;
        final List<Entry> list = new ArrayList<>();
        private Parsed[] parsed;

        Inst(InstanceType<I> type, Model model) {
            this.type = type;
            this.model = model;
        }

        @Override public I createInstance() {
            Handle h = new Handle();
            I i = type.create(h);
            h.owner = this;
            synchronized (this) { list.add(new Entry(h, i)); }
            return i;
        }

        @Override public void stealInstance(I instance) {
            if (!(instance.handle() instanceof Handle h)) return;
            Inst<?> old = h.owner;
            if (old == this) return;
            Entry moved = null;
            if (old != null) {
                synchronized (old) {
                    for (int k = 0; k < old.list.size(); k++) {
                        if (old.list.get(k).h == h) { moved = old.list.remove(k); break; }
                    }
                }
            }
            if (moved == null) moved = new Entry(h, instance);
            h.owner = this;
            synchronized (this) { list.add(moved); }
        }

        synchronized Entry[] snapshot() { return list.toArray(new Entry[0]); }

        synchronized void drop(Entry en) { list.remove(en); }

        Parsed[] parsed() {
            if (parsed == null) {
                List<Parsed> out = new ArrayList<>();
                try {
                    for (Model.ConfiguredMesh cm : model.meshes()) {
                        Parsed p = Parsed.of(cm.material(), cm.mesh());
                        if (p != null) out.add(p);
                    }
                } catch (Throwable t) {
                    TexelRtMod.LOG.warn("TexelRT: Flywheel model parse failed: {}", t.toString());
                }
                parsed = out.toArray(new Parsed[0]);
            }
            return parsed;
        }
    }

    // ------------------------------------------------------------------ parsed (CPU copy of) a model mesh
    private static final class Parsed implements MutableVertexList {
        final int n;
        final float[] px, py, pz, cr, cg, cb, ca, tu, tv;
        final int[] ov, lt;
        final float[] nx, ny, nz;
        boolean quads;
        int[] idx;                 // triangle list (null for quads)
        RenderType rt;

        Parsed(int n) {
            this.n = n;
            px = new float[n]; py = new float[n]; pz = new float[n];
            cr = new float[n]; cg = new float[n]; cb = new float[n]; ca = new float[n];
            tu = new float[n]; tv = new float[n];
            nx = new float[n]; ny = new float[n]; nz = new float[n];
            ov = new int[n]; lt = new int[n];
        }

        static Parsed of(Material mat, Mesh mesh) {
            int n = mesh.vertexCount();
            if (n <= 0) return null;
            Transparency tr = mat.transparency();
            boolean translucent = tr == Transparency.TRANSLUCENT || tr == Transparency.ORDER_INDEPENDENT;
            if (!translucent && tr != Transparency.OPAQUE) return null;       // additive / glint / crumbling overlays
            Parsed p = new Parsed(n);
            mesh.write(p);
            ResourceLocation tex = mat.texture();
            if (TextureAtlas.LOCATION_BLOCKS.equals(tex)) p.rt = translucent ? RenderType.translucent() : RenderType.cutoutMipped();
            else p.rt = translucent ? RenderType.entityTranslucent(tex) : RenderType.entityCutoutNoCull(tex);
            int ic = mesh.indexCount();
            IntBuffer ib = MemoryUtil.memAllocInt(Math.max(ic, 1));
            try {
                mesh.indexSequence().fill(MemoryUtil.memAddress(ib), ic);
                int[] idx = new int[ic];
                for (int i = 0; i < ic; i++) idx[i] = ib.get(i);
                boolean q = n % 4 == 0 && ic == n / 4 * 6 && ic >= 6;
                for (int i = 0; i < ic && q; i += 6) {
                    int b = i / 6 * 4;
                    // s-0688: Flywheel's own quad sequence is 0 1 2, 0 2 3; missing it split every Create quad into two degenerate ones
                    q = idx[i] == b && idx[i + 1] == b + 1 && idx[i + 2] == b + 2
                        && (idx[i + 3] == b + 2 && idx[i + 4] == b + 3 && idx[i + 5] == b || idx[i + 3] == b && idx[i + 4] == b + 2 && idx[i + 5] == b + 3);
                }
                p.quads = q;
                p.idx = q ? null : idx;
            } finally {
                MemoryUtil.memFree(ib);
            }
            return p;
        }

        int triangles() { return quads ? n / 2 : idx.length / 3; }

        @Override public void x(int i, float v) { px[i] = v; }
        @Override public void y(int i, float v) { py[i] = v; }
        @Override public void z(int i, float v) { pz[i] = v; }
        @Override public void r(int i, float v) { cr[i] = v; }
        @Override public void g(int i, float v) { cg[i] = v; }
        @Override public void b(int i, float v) { cb[i] = v; }
        @Override public void a(int i, float v) { ca[i] = v; }
        @Override public void u(int i, float v) { tu[i] = v; }
        @Override public void v(int i, float v) { tv[i] = v; }
        @Override public void overlay(int i, int v) { ov[i] = v; }
        @Override public void light(int i, int v) { lt[i] = v; }
        @Override public void normalX(int i, float v) { nx[i] = v; }
        @Override public void normalY(int i, float v) { ny[i] = v; }
        @Override public void normalZ(int i, float v) { nz[i] = v; }
        @Override public float x(int i) { return px[i]; }
        @Override public float y(int i) { return py[i]; }
        @Override public float z(int i) { return pz[i]; }
        @Override public float r(int i) { return cr[i]; }
        @Override public float g(int i) { return cg[i]; }
        @Override public float b(int i) { return cb[i]; }
        @Override public float a(int i) { return ca[i]; }
        @Override public float u(int i) { return tu[i]; }
        @Override public float v(int i) { return tv[i]; }
        @Override public int overlay(int i) { return ov[i]; }
        @Override public int light(int i) { return lt[i]; }
        @Override public float normalX(int i) { return nx[i]; }
        @Override public float normalY(int i) { return ny[i]; }
        @Override public float normalZ(int i) { return nz[i]; }
        @Override public int vertexCount() { return n; }
    }

    // ------------------------------------------------------------------ capture
    private record Rc(Minecraft mc, ClientLevel level, Camera camera, float partial, Matrix4f view, Matrix4f proj, Matrix4f viewProj) implements RenderContext {
        @Override public LevelRenderer renderer() { return mc.levelRenderer; }
        @Override public RenderBuffers buffers() { return mc.renderBuffers(); }
        @Override public Matrix4fc modelView() { return view; }
        @Override public Matrix4fc projection() { return proj; }
        @Override public Matrix4fc viewProjection() { return viewProj; }
        @Override public float partialTick() { return partial; }
    }

    /**
     * Captures all Flywheel instances of the level into the sink.
     * @return false when Flywheel does not run on the capture engine (nothing captured)
     */
    public static boolean capture(CaptureSink sink, Minecraft mc, ClientLevel level, Camera camera, float partial, double range) {
        Eng eng = current;
        if (eng == null || eng.level != level) return false;
        drive(eng, mc, level, camera, partial, range);

        Vec3i o = eng.origin;
        float seconds = (level.getGameTime() + partial) / 20f;
        float ticks = level.getGameTime() + partial;
        Matrix4f world = new Matrix4f(), m = new Matrix4f();
        Vector3f tmp = new Vector3f();
        float[] x = new float[3];
        SableBridge.Xf[] xfOut = new SableBridge.Xf[1];
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        int instances = 0, tris = 0;
        for (Ctx c : eng.ctxs) {
            if (c != eng.root && c.isDeleted()) { eng.ctxs.remove(c); continue; }
            for (Inst<?> inst : c.instancers.values()) {
                Entry[] arr = inst.snapshot();
                if (arr.length == 0) continue;
                Parsed[] meshes = inst.parsed();
                if (meshes.length == 0) continue;
                c.world(world);
                for (Entry en : arr) {
                    if (en.h.deleted) { inst.drop(en); continue; }
                    if (!en.h.visible) continue;
                    m.set(world);
                    int mode = transform(en.inst, m, seconds, ticks, x);
                    if (mode == 0) continue;
                    if (Math.abs(m.determinant()) < 1e-12f) continue;           // setZeroTransform = hidden
                    m.transformPosition(0.5f, 0.5f, 0.5f, tmp);
                    double wx = tmp.x + o.getX(), wy = tmp.y + o.getY(), wz = tmp.z + o.getZ();
                    if (!sink.resolve(wx, wy, wz, xfOut)) continue;
                    int need = 0;
                    for (Parsed p : meshes) need += p.triangles();
                    if (!sink.reserve(need)) continue;

                    int cr = 255, cg = 255, cb = 255, ca = 255, il = 0;
                    if (en.inst instanceof ColoredLitInstance cl) {
                        il = cl.light;
                        if (mode != 2) {            // Create's scrolling shaders ignore the instance colour (belts carry a per-network one)
                            cr = cl.red & 255; cg = cl.green & 255; cb = cl.blue & 255; ca = cl.alpha & 255;
                        }
                    }
                    if (il == 0) {
                        mp.set(Mth.floor(wx), Mth.floor(wy), Mth.floor(wz));
                        il = LevelRenderer.getLightColor(level, mp);
                    }
                    sink.begin(0x30000000 ^ (en.h.serial * 0x9E3779B1), xfOut[0], o.getX(), o.getY(), o.getZ());
                    for (Parsed p : meshes) {
                        VertexConsumer vc = sink.buffer(p.rt);
                        if (p.quads) {
                            for (int i = 0; i < p.n; i++) vertex(vc, p, i, m, tmp, mode, x, cr, cg, cb, ca, il);
                        } else {
                            int[] idx = p.idx;
                            for (int t = 0; t + 2 < idx.length; t += 3) {
                                vertex(vc, p, idx[t], m, tmp, mode, x, cr, cg, cb, ca, il);
                                vertex(vc, p, idx[t + 1], m, tmp, mode, x, cr, cg, cb, ca, il);
                                vertex(vc, p, idx[t + 2], m, tmp, mode, x, cr, cg, cb, ca, il);
                                vertex(vc, p, idx[t + 2], m, tmp, mode, x, cr, cg, cb, ca, il);      // triangle as a degenerate quad
                            }
                        }
                        tris += p.triangles();
                    }
                    sink.end();
                    instances++;
                }
            }
        }
        lastInstances = instances;
        lastTris = tris;
        return true;
    }

    private static void vertex(VertexConsumer vc, Parsed p, int i, Matrix4f m, Vector3f tmp, int mode, float[] x,
                               int cr, int cg, int cb, int ca, int il) {
        float vx = p.px[i], vy = p.py[i], vz = p.pz[i];
        float u = p.tu[i], v = p.tv[i];
        if (mode == 2) {                    // scrolling textures
            u += x[0];
            v += x[1];
        } else if (mode == 3) {             // Create fluid: height scale + v from the height
            vy *= x[0];
            v = x[2] + vy * x[1];
        }
        m.transformPosition(vx, vy, vz, tmp);
        int r = Math.min(255, Math.round(p.cr[i] * cr)), g = Math.min(255, Math.round(p.cg[i] * cg));
        int b = Math.min(255, Math.round(p.cb[i] * cb)), a = Math.min(255, Math.round(p.ca[i] * ca));
        int l = p.lt[i];
        int bl = Math.max(l & 0xFFFF, il & 0xFFFF), sl = Math.max(l >>> 16, il >>> 16);
        vc.addVertex(tmp.x, tmp.y, tmp.z).setColor(r, g, b, a).setUv(u, v).setUv2(bl, sl);
    }

    /** Flywheel's own level hook did not run for this frame (full override cancels the vanilla level render): run visuals ourselves. */
    private static void drive(Eng eng, Minecraft mc, ClientLevel level, Camera camera, float partial, double range) {
        int r = eng.renders.get();
        if (r != eng.seenRenders) {
            eng.seenRenders = r;
            return;
        }
        try {
            VisualizationManager vm = VisualizationManager.get(level);
            if (vm == null) return;
            float R = (float) Math.max(range, 32.0) + 32f;
            Matrix4f proj = new Matrix4f().ortho(-R, R, -R, R, -R, R);
            Rc rc = new Rc(mc, level, camera, partial, new Matrix4f(), proj, new Matrix4f(proj));
            vm.renderDispatcher().onStartLevelRender(rc);
            vm.renderDispatcher().afterEntities(rc);       // waits for the frame plan, calls Engine.render
        } catch (Throwable t) {
            if (!warned) {
                warned = true;
                TexelRtMod.LOG.warn("TexelRT: Flywheel frame drive failed: {}", t.toString());
            }
        }
        eng.seenRenders = eng.renders.get();
    }
}
