package dev.texelrt.mc;

import com.mojang.blaze3d.platform.GlStateManager;
import dev.texelrt.geom.GeometryService;
import dev.texelrt.scene.SceneCapture;
import dev.texelrt.vk.FrameParams;
import dev.texelrt.vk.RtRenderer;
import dev.texelrt.vk.VulkanContext;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import net.neoforged.fml.loading.FMLPaths;
import org.joml.Vector3f;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.lwjgl.opengl.GL11;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.locks.LockSupport;

/**
 * Owns the Vulkan renderer, the Rust helper, the section tracker and the presenter. All methods run on the
 * client (render) thread. Any failure disables the tracer and leaves vanilla rendering untouched.
 */
public final class RtController {
    private boolean enabled = false;
    private boolean failed = false;
    private int debugView = 0;

    private VulkanContext ctx;
    private RtRenderer renderer;
    private TerrainLod terrainLod;
    private GeometryService geom;
    private final GlPresenter presenter = new GlPresenter();
    /** s-0363: picks the internal resolution from the measured ray tracing frame time. */
    private final dev.texelrt.vk.ResGovernor resGovernor = new dev.texelrt.vk.ResGovernor();
    private long lastPerfNs = 0L, lastFrameNs = 0L;
    /** s-0370: a frame was submitted without waiting; its image is collected and shown at the start of the next frame. */
    private boolean pipePending = false;
    /** s-0363 perf counters, averaged over one log interval: controller prep, tracer wall time, GL present, game frame (avg / max). */
    private long perfN = 0L, perfPrepNs = 0L, perfRenderNs = 0L, perfPresentNs = 0L, perfGameNs = 0L, perfGameMaxNs = 0L, perfWaitNs = 0L;
    /** s-0533: last performance snapshot, shown on the HUD by TexelRtMod (see perfHud()). */
    private String hudRes, hudFps, hudRt, hudScene;
    private final SectionMesher mesher = new SectionMesher();
    /** s-0535: meshing on worker threads; null = everything on the render thread. */
    private final AsyncMesher workers = AsyncMesher.ENABLED ? new AsyncMesher() : null;
    /** s-0535: stray single-frame illumination (fireflies) from the finished frame; see vk/FrameMetrics. */
    public final dev.texelrt.vk.FrameMetrics metrics = new dev.texelrt.vk.FrameMetrics();
    private final EntityCapture entities = new EntityCapture();
    // s-0537: particles, weather, outline ... on top of the traced image; light in the player's hand; rain on the ground
    private final OverlayPass overlay = new OverlayPass();
    private final HeldLight heldLight = new HeldLight();
    private OverlayPass.View flightView;        // camera of the frame that is being traced (pipelined mode shows it one game frame later)
    private Matrix4f curProj, curView;          // vanilla's matrices of the current game frame
    private boolean overrideDrew = false, drewThisFrame = false;
    private OverlayPass.View lastShown;         // camera of the picture on screen
    private float wet = 0f;
    private long wetNs = 0L;
    private boolean atlasDirty = true;
    private int atlasW, atlasH;
    private boolean pbrActive = false;          // labPBR atlases currently uploaded
    private int pbrNormals, pbrSpeculars;       // how many sprites got a _n / _s texture from the packs
    private ClientLevel lastLevel;

    // section bookkeeping
    private final Map<Long, Integer> built = new HashMap<>();          // key -> geometry hash (0 = empty)
    private final Deque<Long> todo = new ArrayDeque<>();
    private final List<Long> rescan = new ArrayList<>();
    private int rescanPtr = 0;
    private final ArrayDeque<GeometryService.Meshed> pendingUpload = new ArrayDeque<>();
    private int tick = 0;
    private long lastLogNanos = 0;

    // block edit events (sent by the ClientLevel mixin) -> urgent remesh -> cache invalidation, see onBlockChanged
    /** Set by the mixin the first time it fires; from then on edits arrive as events and the hash polling is only a slow safety net. */
    public static volatile boolean hookSeen = false;
    private static final int MESH_NONE = -2, MESH_DROPPED = -1;       // results of meshAndSubmit; >= 0 is the helper job id
    private static final int DIRTY_MESH_PER_FRAME = 16, NEIGHBOUR_MESH_PER_FRAME = 2, MAX_PENDING_EDITS = 8192, BATCH_TIMEOUT_FRAMES = 120;
    /** Upper bound for one scene capture file (sections); the radius settings normally stay well below it. */
    private static final int MAX_CAPTURE_SECTIONS = 4096;
    /** Path of the last scene capture written, shown in the options screen. */
    private String lastCapture = "";

    private record Edit(int x, int y, int z, float radius, float hard, float shadow, boolean gpu) {}

    /** The edits of one frame: the cache is invalidated only after the sections they touched have been re-uploaded. */
    private static final class Batch {
        final Set<Long> wait = new HashSet<>();
        final List<Edit> events = new ArrayList<>();
        boolean changed;
        int age;
    }

    private final List<Edit> edits = new ArrayList<>();
    private final LinkedHashSet<Long> urgentQ = new LinkedHashSet<>();       // sections touched by block edits: remeshed before the next frame
    private final LinkedHashSet<Long> dirtyQ = new LinkedHashSet<>();        // neighbours of newly built sections: a trickle per frame
    private final Set<Integer> urgentJobs = new HashSet<>();                 // helper jobs the frame waits a moment for
    private final ArrayDeque<GeometryService.Meshed> urgentUpload = new ArrayDeque<>();
    private final Map<Long, Integer> latestJob = new HashMap<>();            // section -> newest job id (-1 = section is empty now); older results are dropped
    private final List<Batch> batches = new ArrayList<>();
    public long editEventsSent, editSectionsMeshed;
    // s-0535: sections at the mesh workers -> token of the request; a result with another token (or generation) is stale
    private final Map<Long, Integer> meshing = new HashMap<>();
    private final Set<Long> meshAgain = new HashSet<>();                     // changed once more while a worker had them
    private final Set<Long> openEdge = new HashSet<>();                      // meshed while a neighbour chunk was missing
    private int meshToken = 0, meshGen = 0;
    /** Every game frame time of the current log interval, for the percentiles (averages hide stutter). */
    private final float[] frameTimes = new float[4096];
    private int frameTimesN = 0;

    // ------------------------------------------------------------------ keys
    public void toggle() {
        if (failed) {
            say("TexelRT is disabled after an error; see latest.log");
            return;
        }
        enabled = !enabled;
        lastShown = flightView = null;             // neither freeze on nor flash a picture from before
        resGovernor.reset();          // fresh measurement window (s-0363); the scale is re-learnt from the first frames
        lastFrameNs = 0L;
        say(enabled ? "TexelRT: path tracer ON" : "TexelRT: path tracer OFF");
        FlywheelCompat.apply(enabled);
    }

    public void cycleDebug() {
        debugView = (debugView + 1) % 12;
        say("TexelRT debug view " + debugView + " (0 final, 1 albedo, 2 normal, 3 texel ids, 4 history, 5 irradiance, 6 material, 7 reflection history, 8 subsurface, 9 adaptive convergence, 10 paths this frame, 11 texel LOD level)");
    }

    public void onResourcesReloaded() {
        atlasDirty = true;
        entities.reset();
        heldLight.clear();
    }

    public void reset() {
        stopRecording();
        built.clear();
        todo.clear();
        rescan.clear();
        pendingUpload.clear();
        urgentUpload.clear();
        edits.clear();
        dirtyQ.clear();
        urgentQ.clear();
        urgentJobs.clear();
        latestJob.clear();
        batches.clear();
        forgetMeshing();
        if (renderer != null) {
            for (long k : new ArrayList<>(knownGpu)) renderer.removeSection(k);
            renderer.resetCache();
        }
        knownGpu.clear();
        emptySections.clear();
        if (terrainLod != null) terrainLod.clear();
        lastLevel = null;
        lastShown = flightView = null;
    }

    private final Set<Long> knownGpu = new HashSet<>();
    private final Set<Long> emptySections = new HashSet<>();
    private final int[] lodRealMask = new int[128];

    /** Whatever the workers still return belongs to an old world or an old atlas. */
    private void forgetMeshing() {
        meshGen++;
        meshing.clear();
        meshAgain.clear();
        openEdge.clear();
    }

    // ------------------------------------------------------------------ tick: world -> geometry
    public void onClientTick() {
        if (!enabled || failed) return;
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) return;
        if (frozenBy(mc)) return;   // nothing queued on the helper either
        try {
            ensureInit();
            if (level != lastLevel) {
                reset();
                lastLevel = level;
            }
            tick++;
            trackScene(mc, level);
        } catch (Throwable t) {
            fail(t);
        }
    }

    private void trackScene(Minecraft mc, ClientLevel level) {
        int cx = mc.player.chunkPosition().x, cz = mc.player.chunkPosition().z;
        int cy = mc.player.getBlockY() >> 4;
        int R = RtConfig.RADIUS_CHUNKS.get(), V = RtConfig.VERTICAL_SECTIONS.get();

        if (tick % 10 == 1) {
            // unload far sections
            Iterator<Map.Entry<Long, Integer>> it = built.entrySet().iterator();
            while (it.hasNext()) {
                long k = it.next().getKey();
                if (Math.abs(sx(k) - cx) > R + 2 || Math.abs(sz(k) - cz) > R + 2 || Math.abs(sy(k) - cy) > V + 2) {
                    it.remove();
                    meshing.remove(k);
                    meshAgain.remove(k);
                    openEdge.remove(k);
                    dropGpu(k);
                }
            }
            // find missing sections, nearest first
            List<long[]> missing = new ArrayList<>();
            for (int x = cx - R; x <= cx + R; x++) {
                for (int z = cz - R; z <= cz + R; z++) {
                    if (level.getChunkSource().getChunkNow(x, z) == null) continue;
                    for (int y = cy - V; y <= cy + V; y++) {
                        if (y < level.getMinSection() || y >= level.getMaxSection()) continue;
                        long k = key(x, y, z);
                        if (!built.containsKey(k)) {
                            long d = (long) (x - cx) * (x - cx) + (long) (z - cz) * (z - cz) + (long) (y - cy) * (y - cy);
                            missing.add(new long[]{d, k});
                        }
                    }
                }
            }
            missing.sort(Comparator.comparingLong(a -> a[0]));
            todo.clear();
            for (long[] m : missing) todo.add(m[1]);
            if (rescanPtr >= rescan.size()) {        // a full polling cycle is done: start the next one, nearest sections first
                rescan.clear();
                rescan.addAll(built.keySet());
                rescan.sort(Comparator.comparingLong(k -> (long) (sx(k) - cx) * (sx(k) - cx) + (long) (sz(k) - cz) * (sz(k) - cz) + (long) (sy(k) - cy) * (sy(k) - cy)));
                rescanPtr = 0;
            }
        }

        int budget = RtConfig.MESH_BUDGET_PER_TICK.get();
        while (workers == null && budget > 0 && !todo.isEmpty()) {       // with workers: feedWorkers(), every frame
            long k = todo.poll();
            meshAndSubmit(level, k, true, false);
            budget--;
        }
        // Safety net for changes that sendBlockUpdated does not report (chunk loads, biome tint changes, ...): refresh built sections
        // round-robin (cheap hash compare, only changed ones are re-sent). Block edits themselves arrive as events (onBlockChanged),
        // so once the mixin has fired the polling drops to one section per tick.
        if (hookSeen) budget = Math.min(budget, 1);
        while (budget > 0 && rescanPtr < rescan.size()) {
            long k = rescan.get(rescanPtr++);
            if (!built.containsKey(k)) continue;
            if (workers == null) meshAndSubmit(level, k, false, false);
            else if (!requestMesh(level, k, false, false)) break;
            budget--;
        }
    }

    // ------------------------------------------------------------------ block edit events
    /**
     * Called by the ClientLevel#sendBlockUpdated mixin (render thread, the moment a block changes: own placement/breaking, server
     * packets, ...). Queues the edit; {@link #processEdits} remeshes the touched sections at the start of the next frame and sends the
     * cache invalidation once the new geometry is on the GPU.
     */
    public void onBlockChanged(ClientLevel level, BlockPos pos, BlockState oldS, BlockState newS) {
        hookSeen = true;
        if (!enabled || failed || renderer == null || level != lastLevel || oldS == newS) return;
        if (edits.size() >= MAX_PENDING_EDITS) return;          // the polling safety net picks up what is dropped here
        float radius = 0f, hard = 0f, shadow = 0f;
        VoxelShape so = oldS.getCollisionShape(level, pos), sn = newS.getCollisionShape(level, pos);
        boolean sameBlock = oldS.getBlock() == newS.getBlock();
        if (sameBlock ? so != sn : (!so.isEmpty() || !sn.isEmpty())) {      // something that blocks light appeared, vanished or moved (door)
            radius = sameBlock ? 4.5f : 6.5f;
            hard = 1.3f;
            shadow = sameBlock ? 12f : 24f;
        }
        int eo = oldS.getLightEmission(level, pos), en = newS.getLightEmission(level, pos);
        if (eo != en) {                                          // light source placed / removed / switched
            int e = Math.max(eo, en);
            radius = Math.max(radius, 5f + 0.9f * e);
            hard = Math.max(hard, 1.6f + 0.3f * e);
        }
        edits.add(new Edit(pos.getX(), pos.getY(), pos.getZ(), radius, hard, shadow, radius > 0f));
    }

    private void queueDirty(long k, boolean urgent, Batch batch) {
        if (urgent) {
            dirtyQ.remove(k);
            urgentQ.add(k);
        } else if (!urgentQ.contains(k)) {
            dirtyQ.add(k);
        }
        if (batch != null) batch.wait.add(k);
    }

    /** Turns the queued edits into dirty sections (all sections within one block of an edit: face culling and water corners read neighbours). */
    private void flushEdits(Minecraft mc, ClientLevel level) {
        if (edits.isEmpty()) return;
        int cx = mc.player.chunkPosition().x, cz = mc.player.chunkPosition().z, cy = mc.player.getBlockY() >> 4;
        int R = RtConfig.RADIUS_CHUNKS.get(), V = RtConfig.VERTICAL_SECTIONS.get();
        Batch batch = new Batch();
        for (Edit e : edits) {
            boolean any = false;
            for (int sx = (e.x() - 1) >> 4; sx <= (e.x() + 1) >> 4; sx++) {
                for (int sy = (e.y() - 1) >> 4; sy <= (e.y() + 1) >> 4; sy++) {
                    for (int sz = (e.z() - 1) >> 4; sz <= (e.z() + 1) >> 4; sz++) {
                        if (Math.abs(sx - cx) > R || Math.abs(sz - cz) > R || Math.abs(sy - cy) > V) continue;
                        if (sy < level.getMinSection() || sy >= level.getMaxSection()) continue;
                        queueDirty(key(sx, sy, sz), true, batch);
                        any = true;
                    }
                }
            }
            if (any && e.gpu()) batch.events.add(e);
        }
        edits.clear();
        if (!batch.wait.isEmpty()) batches.add(batch);
    }

    /** Remeshes the sections touched by edits (up to DIRTY_MESH_PER_FRAME per frame) plus a trickle of neighbour refreshes. */
private void processDirty(ClientLevel level) {
        // The player's own edits show up in this very frame. A burst (explosion, flowing water, leaf decay) or an edit far away goes to the workers
        // instead and shows up a frame or two later: it must not stop the game.
        long end = System.nanoTime() + 3_000_000L;
        for (int budget = DIRTY_MESH_PER_FRAME; budget > 0 && !urgentQ.isEmpty(); budget--) {
            Iterator<Long> it = urgentQ.iterator();
            long k = it.next();
            it.remove();
            editSectionsMeshed++;
            if (workers != null && (System.nanoTime() > end || !nearPlayer(k))) {
                requestMesh(level, k, false, true);
                continue;
            }
            meshing.remove(k);              // a result still under way is older than this mesh
            meshAgain.remove(k);
            batchResult(k, meshAndSubmit(level, k, false, true));
        }
        for (int budget = workers == null ? NEIGHBOUR_MESH_PER_FRAME : 6; budget > 0 && !dirtyQ.isEmpty(); budget--) {
            Iterator<Long> it = dirtyQ.iterator();
            long k = it.next();
            if (workers != null) {
                if (!requestMesh(level, k, false, false)) break;
                it.remove();
                continue;
            }
            it.remove();
            meshAndSubmit(level, k, false, false);
        }
    }

    private void batchResult(long k, int r) {
        for (Batch b : batches) {
            if (!b.wait.contains(k)) continue;
            if (r == MESH_NONE) {
                b.wait.remove(k);
            } else {
                b.changed = true;
                if (r == MESH_DROPPED) b.wait.remove(k);
            }
        }
    }

    private static boolean nearPlayer(long k) {
        var pl = Minecraft.getInstance().player;
        return pl != null && Math.abs((sx(k) << 4) + 8 - pl.getX()) < 40 && Math.abs((sy(k) << 4) + 8 - pl.getY()) < 40 && Math.abs((sz(k) << 4) + 8 - pl.getZ()) < 40;
    }

    // ------------------------------------------------------------------ s-0535: mesh workers
    /** Gives a section to the workers. False when they have enough to do: the caller keeps it queued. */
    private boolean requestMesh(ClientLevel level, long k, boolean first, boolean urgent) {
        if (meshing.containsKey(k)) {
            if (!first) meshAgain.add(k);                     // changed since its snapshot was taken: once more when the worker is back
            return true;
        }
        if (!urgent && workers.backlog() >= workers.limit()) return false;
        int x = sx(k), y = sy(k), z = sz(k);
        var chunk = level.getChunkSource().getChunkNow(x, z);
        if (chunk == null) {                                  // not loaded (yet); trackScene finds it again
            batchResult(k, MESH_NONE);
            return true;
        }
        if (y < level.getMinSection() || y >= level.getMaxSection() || chunk.getSection(chunk.getSectionIndexFromSectionY(y)).hasOnlyAir()) {
            batchResult(k, applyMesh(k, new AsyncMesher.Done(k, 0, meshGen, false, false, 0, 0, 0, null, false)));
            return true;
        }
        var pl = Minecraft.getInstance().player;
        long dx = pl == null ? 0 : (x << 4) + 8 - (long) pl.getX(), dy = pl == null ? 0 : (y << 4) + 8 - (long) pl.getY(), dz = pl == null ? 0 : (z << 4) + 8 - (long) pl.getZ();
        meshing.put(k, ++meshToken);
        workers.submit(new AsyncMesher.Snapshot(level, x, y, z), k, x, y, z, meshToken, meshGen, built.get(k), geom, urgent ? -1 : dx * dx + dy * dy + dz * dz);
        return true;
    }

    /** Next missing sections, nearest first, as long as the workers have room. */
    private void feedWorkers(ClientLevel level) {
        for (int n = 0; n < 12 && !todo.isEmpty(); n++) {
            long k = todo.peek();
            if (!built.containsKey(k) && !requestMesh(level, k, true, false)) return;
            todo.poll();
        }
    }

    private void drainWorkers(ClientLevel level) {
        AsyncMesher.Done d;
        while (workers != null && (d = workers.poll()) != null) {
            long k = d.key();
            Integer tok = meshing.get(k);
            if (d.gen() != meshGen || tok == null || tok != d.token()) continue;       // world, atlas or section changed since: stale
            meshing.remove(k);
            boolean again = meshAgain.remove(k);
            int r = d.failed() ? meshAndSubmit(level, k, !built.containsKey(k), false) : applyMesh(k, d);
            if (!again) {
                batchResult(k, r);
            } else {
                if (r != MESH_NONE) for (Batch b : batches) if (b.wait.contains(k)) b.changed = true;
                requestMesh(level, k, false, true);           // the newer mesh settles the edit (see sectionDone)
            }
        }
    }

    /** Bookkeeping of a mesh made by a worker; same result codes as {@link #meshAndSubmit}. */
    private int applyMesh(long k, AsyncMesher.Done d) {
        Integer old = built.get(k);
        if (d.same() || (old != null && old == d.hash())) {
            if (old != null && !d.open()) openEdge.remove(k);
            return MESH_NONE;
        }
        built.put(k, d.hash());
        if (d.open()) openEdge.add(k); else openEdge.remove(k);
        if (old == null) queueNeighbours(k);
        if (d.vertexCount() == 0) {
            dropGpu(k);
            emptySections.add(k);
            if (geom != null) latestJob.put(k, -1);
            return old == null ? MESH_NONE : MESH_DROPPED;
        }
        if (d.packed() != null) {
            pendingUpload.add(d.packed());
            return 0;
        }
        latestJob.put(k, d.job());
        return d.job();
    }

private void drainMeshed(ClientLevel level) {
        GeometryService.Meshed m;
        while ((m = geom.pollMeshed()) != null) {
            drainWorkers(level);             // the worker announced this job before the helper got it, so latestJob knows it after this
            if (urgentJobs.remove(m.job())) urgentUpload.add(m); else pendingUpload.add(m);
        }
    }

    /** Uploads a finished mesh unless the section was unloaded or a newer mesh of it has been requested since. */
    private void uploadSection(GeometryService.Meshed m) {
        long k = key(m.sx(), m.sy(), m.sz());
        if (!built.containsKey(k)) {                       // unloaded while meshing
            sectionDone(k);
            return;
        }
        Integer lj = latestJob.get(k);
        if (geom != null && (lj == null || lj != m.job())) return;      // superseded: the helper can finish jobs out of order
        latestJob.remove(k);
        renderer.putSection(k, m.sx() << 4, m.sy() << 4, m.sz() << 4, m.verts(), m.nOpaque(), m.nCutout());
        if (m.nOpaque() + m.nCutout() > 0) { knownGpu.add(k); emptySections.remove(k); } else { knownGpu.remove(k); emptySections.add(k); }
        sectionDone(k);
    }

    private void sectionDone(long k) {
        if (meshing.containsKey(k)) return;       // a newer mesh of it is being made: that one settles the edit
        for (Batch b : batches) b.wait.remove(k);
    }

    /** Sends the cache invalidation of every batch whose geometry is uploaded (or that waited too long). */
    private void tickBatches() {
        for (Iterator<Batch> it = batches.iterator(); it.hasNext(); ) {
            Batch b = it.next();
            if (!b.wait.isEmpty() && ++b.age <= BATCH_TIMEOUT_FRAMES) continue;
            it.remove();
            if (b.changed && !b.events.isEmpty()) sendInvalidation(b.events);
        }
    }

    private void sendInvalidation(List<Edit> events) {
        if (renderer == null || !RtConfig.INVALIDATE_ON_EDIT.get()) return;
        if (events.size() <= 12) {
            for (Edit e : events) {
                renderer.invalidate(e.x() + 0.5, e.y() + 0.5, e.z() + 0.5, e.radius(), e.hard(), e.shadow());
                editEventsSent++;
            }
            return;
        }
        // many edits at once (explosion, world edit, structure): one event per touched section around the centroid of its edits
        Map<Long, List<Edit>> groups = new LinkedHashMap<>();
        for (Edit e : events) groups.computeIfAbsent(key(e.x() >> 4, e.y() >> 4, e.z() >> 4), x -> new ArrayList<>()).add(e);
        for (List<Edit> g : groups.values()) {
            double mx = 0, my = 0, mz = 0;
            for (Edit e : g) { mx += e.x() + 0.5; my += e.y() + 0.5; mz += e.z() + 0.5; }
            mx /= g.size(); my /= g.size(); mz /= g.size();
            double rmax = 0;
            float radius = 0, hard = 0, shadow = 0;
            for (Edit e : g) {
                rmax = Math.max(rmax, Math.sqrt((e.x() + 0.5 - mx) * (e.x() + 0.5 - mx) + (e.y() + 0.5 - my) * (e.y() + 0.5 - my) + (e.z() + 0.5 - mz) * (e.z() + 0.5 - mz)));
                radius = Math.max(radius, e.radius());
                hard = Math.max(hard, e.hard());
                shadow = Math.max(shadow, e.shadow());
            }
            renderer.invalidate(mx, my, mz, (float) rmax + radius, (float) rmax + hard, shadow);
            editEventsSent++;
        }
    }

    /** Start of a frame: edits -> dirty sections -> remesh -> (short wait for the helper) -> uploads -> cache invalidation. */
    private void processEdits(Minecraft mc, ClientLevel level) {
        flushEdits(mc, level);
        processDirty(level);
        if (geom != null) {
            // give the helper a moment to return the edit meshes so the change shows up in this very frame
            long end = System.nanoTime() + RtConfig.EDIT_SYNC_WAIT_MS.get() * 1_000_000L;
            while (true) {
                drainMeshed(level);
                if (urgentJobs.isEmpty() || System.nanoTime() >= end) break;
                LockSupport.parkNanos(40_000L);
            }
            urgentJobs.clear();          // whatever is still missing is uploaded as soon as it arrives, without waiting
        }
        for (int n = 0; n < 16 && !urgentUpload.isEmpty(); n++) uploadSection(urgentUpload.poll());
        int ub = RtConfig.UPLOAD_BUDGET_PER_FRAME.get(), tris = 40_000;
        if (pendingUpload.size() > 40) { ub *= 4; tris *= 3; }        // world join, teleport: fill the scene first
        while (ub-- > 0 && tris > 0 && !pendingUpload.isEmpty()) {
            GeometryService.Meshed m = pendingUpload.poll();
            tris -= m.nOpaque() + m.nCutout();
            uploadSection(m);
        }
        tickBatches();
    }

    /** Neighbours of a newly built section: their faces towards it were meshed against unloaded air, so they get a (cheap, hash compared) remesh. */
private void queueNeighbours(long k) {
        int x = sx(k), y = sy(k), z = sz(k);
        if (workers != null) {              // s-0535: only those that really were meshed next to a missing chunk; corners too (water heights, biome blend)
            if (openEdge.isEmpty()) return;
            for (int i = 0; i < 27; i++) {
                long nk = key(x + i % 3 - 1, y + i / 9 - 1, z + i / 3 % 3 - 1);
                if (i != 13 && openEdge.contains(nk) && built.containsKey(nk)) queueDirty(nk, false, null);
            }
            return;
        }
        int[][] d = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
        for (int[] o : d) {
            long nk = key(x + o[0], y + o[1], z + o[2]);
            if (built.containsKey(nk)) queueDirty(nk, false, null);
        }
    }

    /** Meshes one section and sends it on when it changed. Returns MESH_NONE (unloaded / unchanged), MESH_DROPPED (now empty) or the job id. */
    private int meshAndSubmit(ClientLevel level, long k, boolean first, boolean urgent) {
        SectionMesher.Result r = mesher.mesh(level, sx(k), sy(k), sz(k));
        if (r == null) return MESH_NONE; // chunk not loaded (yet)
        Integer old = built.get(k);
        if (old != null && old == r.hash()) return MESH_NONE;
        built.put(k, r.hash());
        if (old == null) queueNeighbours(k);
        if (r.vertexCount() == 0) {
            dropGpu(k);
            emptySections.add(k);
            if (geom != null) latestJob.put(k, -1);      // results of older jobs of this section are stale now
            return old == null ? MESH_NONE : MESH_DROPPED;
        }
        if (geom != null) {
            int job = geom.submitMesh(sx(k), sy(k), sz(k), r.verts(), r.vertexCount());
            latestJob.put(k, job);
            if (urgent) urgentJobs.add(job);
            return job;
        }
        GeometryService.Meshed m = GeometryService.packLocally(0, sx(k), sy(k), sz(k), r.verts(), r.vertexCount());
        if (urgent) urgentUpload.add(m); else pendingUpload.add(m);
        return 0;
    }

    private void dropGpu(long k) {
        emptySections.remove(k);
        if (renderer != null && knownGpu.remove(k)) renderer.removeSection(k);
        if (geom != null) geom.forget(sx(k), sy(k), sz(k));
        latestJob.remove(k);
        sectionDone(k);
    }

    /**
     * s-0537: does the open screen stop the tracer? Screens that pause the game do. Chat, inventories and TexelRT's own options do not: the world goes on behind them (and the
     * options are pointless without seeing what they change). When frames travel through host memory every screen stops it, as before (driver crash 151226).
     */
    private boolean frozenBy(Minecraft mc) {
        if (mc.screen == null || RtConfig.RENDER_IN_MENUS.get()) return false;
        return !presenter.sharing() || mc.screen.isPauseScreen() && !(mc.screen instanceof TexelRtScreen);
    }

    // ------------------------------------------------------------------ full override (no vanilla world render)
    /**
     * Called at the head of the vanilla level render by the optional {@code LevelRendererMixin} when
     * {@code render.fullOverride} is on. The RT frame is drawn here and the caller cancels the vanilla world render
     * (terrain, entities, sky, clouds, weather, particles); HUD, hand and menus stay vanilla.
     *
     * @return true when the vanilla level render must be skipped this frame
     */
    public boolean onVanillaLevelRenderStart() {
        if (!enabled || failed || renderer == null || !RtConfig.FULL_OVERRIDE.get()) return false;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null || mc.gameRenderer == null) return false;
        mc.level.pollLightUpdates();             // s-0537: part of the pass that is skipped; without it vanilla's light levels (mobs, particles) freeze
        mc.level.getChunkSource().getLightEngine().runLightUpdates();
        Camera cam = mc.gameRenderer.getMainCamera();
        float partial = mc.getTimer().getGameTimeDeltaPartialTick(false);
        Matrix4f proj = com.mojang.blaze3d.systems.RenderSystem.getProjectionMatrix(), view = new Matrix4f().rotation(cam.rotation().conjugate(new Quaternionf()));
        // the first lines of the pass that is skipped (Flywheel's part of it is run by FlywheelCapture.drive)
        com.mojang.blaze3d.systems.RenderSystem.setShaderGameTime(mc.level.getGameTime(), partial);
        mc.getBlockEntityRenderDispatcher().prepare(mc.level, cam, mc.hitResult);
        mc.getEntityRenderDispatcher().prepare(mc.level, cam, mc.crosshairPickEntity);
        overrideDrew = true;
        drewThisFrame = false;
        renderFrame(cam, partial, proj, view);
        // if the trace failed in this frame, let vanilla draw instead of leaving an empty frame
        return enabled && !failed && drewThisFrame;       // nothing to show yet (first frames after F9 or a world change): vanilla draws
    }

    /** Light level the player carries while the tracer shows it, 0 otherwise (HandLightMixin). */
    public int handLight() { return enabled && !failed ? heldLight.level : 0; }

    public boolean isFullOverrideActive() {
        return enabled && !failed && renderer != null && RtConfig.FULL_OVERRIDE.get();
    }

    // ------------------------------------------------------------------ scene capture (benchmark files)
    /**
     * Writes the current ray tracing scene to {@code <gamedir>/texelrt/captures/scene-<UTC>.rtcap}: every section that is
     * in the RT scene (remeshed here, so the file holds the meshes the tracer really uses), the block atlas, the labPBR
     * atlases when active, the camera and the frame parameters of this moment. The headless CaptureBench
     * ({@code HARNESS_MAIN=CaptureBench bash harness.sh 960 540 cap_out <file>.rtcap}) replays the file as a
     * reproducible benchmark, so quality/perf changes can be compared on a real scene without loading the world again.
     */
    public void captureScene() {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (failed) {
            say("TexelRT: cannot capture, the tracer is disabled");
            return;
        }
        if (!enabled) {
            say("TexelRT: enable the path tracer (F9) before capturing the scene");
            return;
        }
        if (level == null || mc.player == null || mc.gameRenderer == null) {
            say("TexelRT: no world to capture");
            return;
        }
        try {
            ensureInit();
            if (atlasDirty) uploadAtlas(mc);
            long t0 = System.nanoTime();
            SceneCapture cap = new SceneCapture();
            cap.name = "scene";
            cap.dimension = String.valueOf(level.dimension().location());
            cap.params = frameParams(level, mc.gameRenderer.getMainCamera(), mc.getTimer().getGameTimeDeltaPartialTick(false));
            cap.params.time = 0f;                 // freeze the water animation: the benchmark must be repeatable

            ByteBuffer atlas = readAtlasPixels(mc);
            if (atlas != null) {
                try {
                    cap.atlasW = atlasW;
                    cap.atlasH = atlasH;
                    cap.atlasPng = SceneCapture.pngFromRgbaAlpha(atlas, atlasW, atlasH);
                } finally {
                    MemoryUtil.memFree(atlas);
                }
                if (RtConfig.PBR_ENABLED.get() && atlasW > 0) {
                    PbrTextures.Result pr = buildPbr(mc);
                    try {
                        if (pr.normal() != null && pr.spec() != null) {
                            cap.pbrNormalPng = SceneCapture.pngFromRgbaAlpha(pr.normal(), pr.w(), pr.h());
                            cap.pbrSpecPng = SceneCapture.pngFromRgbaAlpha(pr.spec(), pr.w(), pr.h());
                        }
                    } finally {
                        if (pr.normal() != null) MemoryUtil.memFree(pr.normal());
                        if (pr.spec() != null) MemoryUtil.memFree(pr.spec());
                    }
                }
            }

            List<Long> keys = new ArrayList<>(knownGpu);
            keys.sort(Long::compare);
            for (long k : keys) {
                if (cap.sections.size() >= MAX_CAPTURE_SECTIONS) break;
                SectionMesher.Result r = mesher.mesh(level, sx(k), sy(k), sz(k));
                if (r == null || r.vertexCount() == 0) continue;
                GeometryService.Meshed m = GeometryService.packLocally(0, sx(k), sy(k), sz(k), r.verts(), r.vertexCount());
                if (m.nOpaque() + m.nCutout() == 0) continue;
                SceneCapture.Section s = new SceneCapture.Section();
                s.key = k;
                s.sx = sx(k);
                s.sy = sy(k);
                s.sz = sz(k);
                s.nOpaque = m.nOpaque();
                s.nCutout = m.nCutout();
                s.verts = m.verts();
                cap.sections.add(s);
            }
            if (cap.sections.isEmpty()) {
                say("TexelRT: nothing to capture yet, the scene is still loading");
                return;
            }
            String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(Instant.now());
            Path file = FMLPaths.GAMEDIR.get().resolve("texelrt").resolve("captures").resolve("scene-" + stamp + ".rtcap");
            cap.write(file);
            long bytes = Files.size(file);
            lastCapture = file.toString();
            String msg = String.format(Locale.ROOT, "%s (%d sections, %,d triangles, %.1f MB, %.1f s)",
                file, cap.sections.size(), cap.triangles(), bytes / 1048576.0, (System.nanoTime() - t0) / 1e9);
            dev.texelrt.TexelRtMod.LOG.info("TexelRT: scene captured -> {}", msg);
            say("TexelRT: scene captured -> " + msg);
        } catch (Throwable t) {
            dev.texelrt.TexelRtMod.LOG.error("TexelRT: scene capture failed", t);
            say("TexelRT: scene capture failed: " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    // ------------------------------------------------------------------ temporal capture (SceneRecording)
    private static final long MAX_RECORD_BYTES = 4L << 30;
    private dev.texelrt.scene.SceneRecording.Writer recording;
    private int recordFrames;               // > 0: a recording starts with the next traced frame

    /** Starts recording {@code frames} frames of everything the tracer receives, or stops the running recording. */
    public void toggleRecording(int frames) {
        if (recording != null || recordFrames > 0) {
            stopRecording();
            return;
        }
        if (failed || !enabled || Minecraft.getInstance().level == null) {
            say("TexelRT: enable the path tracer (F9) in a world before recording");
            return;
        }
        recordFrames = Math.max(1, frames);
        entities.reset();                   // their textures are added, and so uploaded, again
    }

    /** Runs on the render thread before the frame: attach, then send again what the renderer already holds. */
    private void beginRecording(Minecraft mc, ClientLevel level) {
        int frames = recordFrames;
        recordFrames = 0;
        try {
            String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(Instant.now());
            Path file = FMLPaths.GAMEDIR.get().resolve("texelrt").resolve("captures").resolve("sequence-" + stamp + ".rtseq");
            recording = new dev.texelrt.scene.SceneRecording.Writer(file, frames, MAX_RECORD_BYTES);
            renderer.setRecorder(recording);
            renderer.resetCache();          // live and replay both start from a cold light cache
            uploadAtlas(mc, false);         // atlas, animation table, labPBR
            for (long k : new ArrayList<>(knownGpu)) {
                SectionMesher.Result r = mesher.mesh(level, sx(k), sy(k), sz(k));
                if (r == null || r.vertexCount() == 0) continue;
                GeometryService.Meshed m = GeometryService.packLocally(0, sx(k), sy(k), sz(k), r.verts(), r.vertexCount());
                renderer.putSection(k, sx(k) << 4, sy(k) << 4, sz(k) << 4, m.verts(), m.nOpaque(), m.nCutout());
            }
            if (terrainLod != null) terrainLod.clear();     // far tiles stream in again over the first frames
            say("TexelRT: recording " + frames + " frames (press again to stop)");
        } catch (Throwable t) {
            dev.texelrt.TexelRtMod.LOG.error("TexelRT: could not start recording", t);
            say("TexelRT: could not start recording: " + t.getMessage());
            stopRecording();
        }
    }

    /** Detaches the recorder and finishes the file on a background thread. */
    public void stopRecording() {
        recordFrames = 0;
        dev.texelrt.scene.SceneRecording.Writer w = recording;
        if (w == null) return;
        recording = null;
        if (renderer != null) renderer.setRecorder(null);
        say("TexelRT: saving recording (" + w.frames() + " frames)");
        new Thread(() -> {                  // not a daemon: the JVM waits for the file to be complete on quit
            try {
                w.close();
                dev.texelrt.TexelRtMod.LOG.info("TexelRT: recording saved -> {} ({} frames, {} MB)", w.file(), w.frames(), Files.size(w.file()) >> 20);
            } catch (Exception e) {
                dev.texelrt.TexelRtMod.LOG.error("TexelRT: recording failed", e);
            }
        }, "texelrt-recording-close").start();
    }

    /** One line for the options screen. */
    public String captureDescription() {
        return lastCapture.isEmpty()
            ? "Scene capture: F7 writes texelrt/captures/*.rtcap (benchmark with CaptureBench)"
            : "Last capture: " + lastCapture;
    }

    // ------------------------------------------------------------------ render
    /**
     * AFTER_LEVEL event. GameRenderer sends it even when fullOverride cancelled the level render, so a frame that was already traced from there must not be traced
     * a second time (s-0537: it was, which made fullOverride slower than the overlay mode).
     */
    public void onRenderLevel(Camera camera, float partialTick, Matrix4f proj, Matrix4f view) {
        if (overrideDrew) {
            overrideDrew = false;
            return;
        }
        renderFrame(camera, partialTick, proj, view);
    }

    private void renderFrame(Camera camera, float partialTick, Matrix4f proj, Matrix4f view) {
        if (!enabled || failed) return;
        curProj = new Matrix4f(proj);
        curView = new Matrix4f(view);
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) return;
        if (frozenBy(mc)) {          // see RtConfig: no Vulkan work while the game is paused. The last traced picture stays instead of flashing back to the vanilla world (s-0537)
            if (lastShown != null && presenter.again()) {
                drewThisFrame = true;
                if (RtConfig.WORLD_OVERLAY.get()) overlay.draw(mc, level, camera, mc.getTimer(), partialTick, lastShown, overrideDrew);
            }
            return;
        }
        try {
            if (!ready()) return;
            long t0 = System.nanoTime();
            ensureInit();
            // s-0372: everything that only needs the CPU (entity capture, frame parameters) runs BEFORE waiting for the frame in flight, so it
            // overlaps with the GPU trace instead of keeping the GPU idle after it. With fullOverride there is no vanilla world render left to
            // hide that gap, which is why override was slower than the overlay mode.
            EntityCapture.Result er = RtConfig.ENTITIES_ENABLED.get()
                ? entities.capture(mc, level, camera, partialTick, RtConfig.ENTITY_RANGE.get()) : null;
            FrameParams p = frameParams(level, camera, partialTick);
            long tEnt = System.nanoTime();
            boolean atlasWasDirty = atlasDirty;
            int pbrBefore = pbrKey();
            long waitNs = 0L;
            int prevW = 0, prevH = 0, prevDW = 0, prevDH = 0, prevSlot = -1;
            ByteBuffer prevImg = null;
            if (pipePending) {                       // s-0370: collect the frame submitted last time (the GPU worked on it while the game ran)
                pipePending = false;
                long tq = System.nanoTime();
                prevSlot = renderer.finishShared();
                ByteBuffer prev = prevSlot >= 0 ? null : renderer.finishFrame();
                prevDW = renderer.finishedDepthWidth();
                prevDH = renderer.finishedDepthHeight();
                if (prevSlot >= 0) {                 // s-0537: the image stays in video memory
                    prevW = renderer.finishedWidth();
                    prevH = renderer.finishedHeight();
                }
                if (prev != null) {
                    // s-0372: copy the image out (about 0.2 ms) so the next frame can be submitted at once and the GL upload + draw
                    // below runs while the GPU traces; the tracer writes into the same readback buffer
                    prevW = renderer.finishedWidth();
                    prevH = renderer.finishedHeight();
                    prevImg = copyForPresent(prev, prevW, prevH, renderer.finishedDepth());
                }
                waitNs = System.nanoTime() - tq;
            }
            if (atlasDirty) uploadAtlas(mc);
            applySettings(mc);
            if (recordFrames > 0) beginRecording(mc, level);
            else if (recording != null && recording.full()) stopRecording();
            if (atlasWasDirty || pbrKey() != pbrBefore) p = frameParams(level, camera, partialTick);   // pbr flags changed in this frame

            double maxScale = RtConfig.RESOLUTION_SCALE.get();
            double scale = maxScale;
            long now = System.nanoTime();
            if (RtConfig.DYNAMIC_RESOLUTION.get()) {
                scale = resGovernor.update(renderer.lastFrameNanos, maxScale, RtConfig.DYNAMIC_MIN_SCALE.get(),
                    RtConfig.DYNAMIC_BUDGET_MS.get(), now);
            }
            double frameMs = lastFrameNs == 0L ? 0.0 : (now - lastFrameNs) / 1e6;
            lastFrameNs = now;
            int w = Math.max(64, (int) (mc.getWindow().getWidth() * scale));
            int h = Math.max(64, (int) (mc.getWindow().getHeight() * scale));
            renderer.resize(w, h);

            long tUp = System.nanoTime();
            drainWorkers(level);
            if (geom != null) drainMeshed(level);
            if (workers != null) feedWorkers(level);
            processEdits(mc, level);
            long tLod = System.nanoTime();
            updateTerrainLod(mc, level, p);
            long tLodEnd = System.nanoTime();

            // mobs / players / items: run the vanilla entity renderers into a capturing buffer source
            if (er != null) {
                if (entities.atlasDirty()) renderer.setEntityAtlas(entities.atlas(), EntityCapture.ATLAS_W, EntityCapture.ATLAS_H);
                rebaseEntities(er, camera, p);
                renderer.setEntities(er.verts(), er.tris());
            } else {
                renderer.setEntities(null, 0);
            }

            long tR0 = System.nanoTime();
            int winW = mc.getWindow().getWidth(), winH = mc.getWindow().getHeight();
            renderer.setOutput(winW, winH, RtConfig.UPSCALER.get() && (w < winW || h < winH) ? 1 : 0);
            long tP0, tP1;
            boolean pipelined = RtConfig.PIPELINED.get();
            boolean wantOverlay = RtConfig.WORLD_OVERLAY.get();
            boolean share = RtConfig.ZERO_COPY.get() && presenter.canShare(ctx);
            renderer.setShared(share, wantOverlay);
            if (share) presenter.awaitSlot(renderer.nextSharedSlot());
            OverlayPass.View now0 = OverlayPass.View.of(camera, curProj, curView), shown;
            boolean drawn = false;
            if (pipelined) {
                renderer.submitFrame(p, true);       // no wait: collected by the next call
                pipePending = true;
                tP0 = System.nanoTime();
                shown = flightView;                  // GPU is tracing the new frame while the previous one is drawn, with the matrices it was traced with
                flightView = now0;
                if (shown != null) drawn = prevSlot >= 0
                    ? presenter.presentShared(renderer.sharedBuffer(prevSlot), prevSlot, prevW, prevH, prevDW, prevDH, shown.proj())
                    : presenter.present(prevImg, prevW, prevH, prevDW, prevDH, shown.proj());
            } else {
                renderer.submitFrame(p, false);
                int s = renderer.finishShared();
                ByteBuffer img = s >= 0 ? null : renderer.finishFrame();
                tP0 = System.nanoTime();
                shown = now0;
                flightView = null;
                int iw = renderer.finishedWidth(), ih = renderer.finishedHeight(), idw = renderer.finishedDepthWidth(), idh = renderer.finishedDepthHeight();
                drawn = s >= 0 ? presenter.presentShared(renderer.sharedBuffer(s), s, iw, ih, idw, idh, shown.proj())
                    : img != null && presenter.present(copyForPresent(img, iw, ih, renderer.finishedDepth()), iw, ih, idw, idh, shown.proj());
            }
            if (drawn) {
                lastShown = shown;
                drewThisFrame = true;
                if (wantOverlay) overlay.draw(mc, level, camera, mc.getTimer(), partialTick, shown, overrideDrew);
            }
            tP1 = System.nanoTime();
            perfWaitNs += waitNs;
            perfN++;
            perfPrepNs += tR0 - t0;
            perfRenderNs += tP0 - tR0;
            perfPresentNs += tP1 - tP0;
            if (frameMs > 0.0 && frameMs < 1000.0) {                 // ignore menu / pause gaps
                long fNs = (long) (frameMs * 1e6);
                perfGameNs += fNs;
                if (fNs > perfGameMaxNs) perfGameMaxNs = fNs;
                if (frameTimesN < frameTimes.length) frameTimes[frameTimesN++] = (float) frameMs;
            }

            long after = System.nanoTime();
            if (after - t0 > worstNs) {        // s-0534: where the tracer's own worst frame went (CPU side)
                worstNs = after - t0;
                worst = String.format(Locale.ROOT, "%.1f ms = mobs %.1f wait %.1f sections %.1f far %.1f submit %.1f present %.1f, %d builds",
                    worstNs / 1e6, (tEnt - t0) / 1e6, waitNs / 1e6, (tLod - tUp) / 1e6, (tLodEnd - tLod) / 1e6, (tP0 - tR0) / 1e6, (tP1 - tP0) / 1e6, renderer.lastBuilds);
            }
            boolean wantHud = RtConfig.HUD_SHOW.get() && enabled;      // s-0533: the HUD needs a fresh snapshot more often than the log
            boolean wantLog = RtConfig.PERF_LOG.get() || Boolean.getBoolean("texelrt.debug");
            if ((wantHud || wantLog) && after - lastPerfNs > (wantHud ? 1_000_000_000L : 5_000_000_000L)) {
                lastPerfNs = after;
                if (terrainLod != null && RtConfig.TERRAIN_LOD.get()) dev.texelrt.TexelRtMod.LOG.info("TexelRT {}", terrainLod.stats());
                double rtMs = renderer.lastFrameNanos / 1e6;
                double[] g = renderer.gpuMs;
                long n = Math.max(1L, perfN);
                double gameMs = perfGameNs / 1e6 / n;
                if (wantLog) dev.texelrt.TexelRtMod.LOG.info(String.format(Locale.ROOT,
                    "TexelRT perf: %dx%d (scale %.2f of %.2f) game %.1f ms avg (max %.1f) = %.0f fps | prep %.2f wait %.2f present %.2f |"
                        + " rt(wall) %.2f gpu %.2f = AS %.2f primary %.2f trace %.2f resolve %.2f | sections %d tris %d entityTris %d lights %d uploads %d dynChanges %d | override %b pipelined %b upscaler %b | worst own frame %s%s",
                    w, h, scale, maxScale, gameMs, perfGameMaxNs / 1e6, gameMs > 0.0 ? 1000.0 / gameMs : 0.0,
                    perfPrepNs / 1e6 / n, perfWaitNs / 1e6 / n, perfPresentNs / 1e6 / n, rtMs, g.length > 0 ? g[g.length - 1] : 0.0,
                    g.length > 4 ? g[0] : 0.0, g.length > 4 ? g[1] : 0.0, g.length > 4 ? g[2] : 0.0, g.length > 4 ? g[3] : 0.0,
                    renderer.sectionCount(), renderer.triangleCount(), renderer.entityTriangles(), renderer.lightCount(),
                    pendingUpload.size(), resGovernor.changeCount(),
                    RtConfig.FULL_OVERRIDE.get(), pipelined, RtConfig.UPSCALER.get() && renderer.upscalerAvailable(), worst, meshStats()));
                worstNs = 0L;
                hudRes = String.format(Locale.ROOT, "%dx%d  scale %.0f%% of %.0f%%", w, h, scale * 100.0, maxScale * 100.0);
                hudFps = String.format(Locale.ROOT, "game %.1f ms  %.0f fps  (prep %.2f  present %.2f)", gameMs,
                    gameMs > 0.0 ? 1000.0 / gameMs : 0.0, perfPrepNs / 1e6 / n, perfPresentNs / 1e6 / n);
                hudRt = String.format(Locale.ROOT, "rt %.2f ms wall  %.2f ms gpu  (AS %.2f  trace %.2f  resolve %.2f)", rtMs,
                    g.length > 0 ? g[g.length - 1] : 0.0, g.length > 4 ? g[0] : 0.0, g.length > 4 ? g[2] : 0.0, g.length > 4 ? g[3] : 0.0);
                hudScene = String.format(Locale.ROOT, "sections %d  tris %d  entityTris %d  lights %d  uploads %d",
                    renderer.sectionCount(), renderer.triangleCount(), renderer.entityTriangles(), renderer.lightCount(), pendingUpload.size());
                perfN = 0L; perfWaitNs = 0L; perfPrepNs = 0L; perfRenderNs = 0L; perfPresentNs = 0L; perfGameNs = 0L; perfGameMaxNs = 0L;
                if (Boolean.getBoolean("texelrt.debug") && editEventsSent > 0)
                    dev.texelrt.TexelRtMod.LOG.info("TexelRT edits: {} invalidation events, {} sections remeshed urgently", editEventsSent, editSectionsMeshed);
            }
        } catch (Throwable t) {
            fail(t);
        }
    }

    private final float[] hazeNow = new float[32], hazeWant = new float[32];
    private int hazeTick;

    /** s-0666 (#10): the far haze closes before the terrain ends; eased so streaming chunks do not make it jump. */
    private void haze(FrameParams p, TerrainLod lod, double inner, double end) {
        if (lod == null) java.util.Arrays.fill(hazeWant, (float) end);
        else if (hazeTick++ % 20 == 0) lod.coverage(p.camX, p.camZ, inner, end, hazeWant);
        for (int i = 0; i < 32; i++) {
            hazeNow[i] = hazeNow[i] <= 0f ? hazeWant[i] : hazeNow[i] + (hazeWant[i] - hazeNow[i]) * 0.02f;
            p.hazeEnd[i] = Math.max(96f, hazeNow[i]);
        }
        p.haze = true;
    }

    /** Terrain LOD (s-0459): resident tiles follow the camera; the ring (inner radius = end of the real sections) goes to the shaders. */
    private void updateTerrainLod(Minecraft mc, ClientLevel level, FrameParams p) {
        if (terrainLod == null) return;
        // s-0535: the LOD ring has to start where the REAL sections end, not where the vanilla chunk mesh ends: with radiusChunks < renderDistance
        // there used to be an annulus (e.g. 192 to 218 blocks) that had neither real geometry nor LOD - holes between the LOD and the main geometry.
        // The overlap of 16 blocks is half a level-0 tile (tiles are 32 x 32 blocks), so the seam is hidden under real geometry.
        double real = RtConfig.RADIUS_CHUNKS.get() * 16.0;
        double inner = Math.min(Math.min(mc.options.getEffectiveRenderDistance() * 16.0, real), p.maxDistance) - 16.0;
        double maxD = RtConfig.TERRAIN_LOD_CHUNKS.get() * 16.0;
        if (!RtConfig.TERRAIN_LOD.get() || maxD <= inner) {
            terrainLod.clear();
            renderer.setLodRing(0f, 0f, 0f);
            renderer.setLodRealMask(0, 0, 0, -1, null);
            haze(p, null, inner, inner + 16.0);
            return;
        }
        terrainLod.update(level, p.camX, p.camZ, inner, maxD);
        haze(p, terrainLod, inner, maxD);
        renderer.setLodRing((float) inner, (float) terrainLod.base(), (float) maxD);
        updateLodRealMask(level, p);
    }

    private void updateLodRealMask(ClientLevel level, FrameParams p) {
        int cx = (int) Math.floor(p.camX) >> 4, cz = (int) Math.floor(p.camZ) >> 4, cy = (int) Math.floor(p.camY) >> 4;
        int R = RtConfig.RADIUS_CHUNKS.get(), V = RtConfig.VERTICAL_SECTIONS.get();
        int minSec = Math.max(level.getMinSection(), cy - V);
        int maxSec = Math.min(level.getMaxSection() - 1, cy + V);
        int ox = cx - 32, oz = cz - 32;
        double max2 = (p.maxDistance + 12.0) * (p.maxDistance + 12.0);
        Arrays.fill(lodRealMask, 0);
        for (int dz = 0; dz < 64; dz++) {
            int z = oz + dz;
            if (Math.abs(z - cz) > R) continue;
            for (int dx = 0; dx < 64; dx++) {
                int x = ox + dx;
                if (Math.abs(x - cx) > R) continue;
                if (level.getChunkSource().getChunkNow(x, z) == null) continue;
                boolean ok = true;
                for (int sy = minSec; sy <= maxSec; sy++) {
                    long k = key(x, sy, z);
                    if (knownGpu.contains(k)) {
                        double sdx = x * 16 + 8 - p.camX, sdy = sy * 16 + 8 - p.camY, sdz = z * 16 + 8 - p.camZ;
                        if (sdx * sdx + sdy * sdy + sdz * sdz > max2) { ok = false; break; }
                    } else if (!emptySections.contains(k)) {
                        ok = false; break;
                    }
                }
                if (ok) {
                    int idx = dz * 64 + dx;
                    lodRealMask[idx >> 5] |= 1 << (idx & 31);
                }
            }
        }
        renderer.setLodRealMask(ox, oz, minSec * 16, (maxSec + 1) * 16, lodRealMask);
    }

    /** Autotest: terrain LOD statistics / whether the worker queue is drained. */
    /** Last performance snapshot for the HUD (s-0533): null until the first traced frame has been measured. */
    public String[] perfHud() {
        if (hudRes == null) return null;
        return new String[] { hudRes, hudFps, hudRt, hudScene };
    }

    /** s-0535, for the perf log: mesh workers since the last call and the video memory of the sections. */
    private String meshStats() {
        float[] ft = Arrays.copyOf(frameTimes, frameTimesN);
        frameTimesN = 0;
        Arrays.sort(ft);
        String pct = ft.length == 0 ? "" : String.format(Locale.ROOT, " | game p50 %.1f p95 %.1f p99 %.1f of %d", ft[ft.length / 2], ft[(int) (ft.length * 0.95)], ft[(int) (ft.length * 0.99)], ft.length);
        return meshWorkerStats() + pct + " | " + metrics.summaryAndReset();
    }

    private String meshWorkerStats() {
        if (workers == null) return ", meshing on the render thread" + renderer.vramStats();
        long n = workers.meshed.getAndSet(0), ns = workers.busyNs.getAndSet(0);
        return String.format(Locale.ROOT, ", workers %d: %d meshed %.1f ms each, %d waiting, %d missing%s", workers.threads(), n, n == 0 ? 0.0 : ns / 1e6 / n, workers.backlog(), todo.size(), renderer.vramStats());
    }

    public String terrainStats() { return terrainLod == null ? "terrainLod off" : terrainLod.stats(); }
    public boolean terrainIdle() { return terrainLod == null || terrainLod.idle(); }

    private int pbrKey() { return (pbrActive ? 1 : 0) + 2 * pbrNormals + 65537 * pbrSpeculars; }

    private ByteBuffer presentCopy;
    private int presentCopyCap = 0;

    /** Copies the finished RGBA8 frame into a private direct buffer (the tracer reuses its readback buffer for the next frame). */
    private ByteBuffer copyForPresent(ByteBuffer src, int w, int h, ByteBuffer depth) {
        if (src != null && src.remaining() >= (long) w * h * 4) metrics.sample(src.duplicate(), w, h);   // s-0535: every finished frame passes here
        int col = w * h * 4, bytes = col + (depth == null ? 0 : depth.remaining());
        if (src.remaining() < col) return null;
        if (presentCopy == null || presentCopyCap < bytes) {
            if (presentCopy != null) MemoryUtil.memFree(presentCopy);
            presentCopy = MemoryUtil.memAlloc(bytes);
            presentCopyCap = bytes;
        }
        presentCopy.clear().limit(bytes);
        MemoryUtil.memCopy(MemoryUtil.memAddress(src), MemoryUtil.memAddress(presentCopy), col);
        if (depth != null) MemoryUtil.memCopy(MemoryUtil.memAddress(depth), MemoryUtil.memAddress(presentCopy) + col, bytes - col);
        return presentCopy;
    }

    /**
     * modpack issue #4: entities are captured relative to the camera entity's eye, the rays start at {@code p.cam}, which also carries vanilla's view bobbing and
     * hurt shake (useVanillaCamera). Without this shift mobs, pots and chests slide against the blocks while the player moves.
     */
    private static void rebaseEntities(EntityCapture.Result er, Camera camera, FrameParams p) {
        Vec3 eye = camera.getPosition();
        float dx = (float) (eye.x - p.camX), dy = (float) (eye.y - p.camY), dz = (float) (eye.z - p.camZ);
        if (dx == 0f && dy == 0f && dz == 0f) return;
        if (Math.random() < 0.05) com.mojang.logging.LogUtils.getLogger().info("S0657 entity rebase {} {} {}", dx, dy, dz);
        java.nio.ByteBuffer v = er.verts();
        int stride = dev.texelrt.vk.RtRenderer.VERTEX_SIZE;
        for (int i = 0, o = v.position(); i < er.tris() * 3; i++, o += stride) {
            v.putFloat(o, v.getFloat(o) + dx).putFloat(o + 4, v.getFloat(o + 4) + dy).putFloat(o + 8, v.getFloat(o + 8) + dz);
        }
    }

    private FrameParams frameParams(ClientLevel level, Camera camera, float partialTick) {
        Minecraft mc = Minecraft.getInstance();
        FrameParams p = new FrameParams();
        Vec3 pos = camera.getPosition();
        p.camX = pos.x;
        p.camY = pos.y;
        p.camZ = pos.z;
        Vector3f look = camera.getLookVector(), up = camera.getUpVector(), left = camera.getLeftVector();
        p.forward = new float[]{look.x, look.y, look.z};
        p.up = new float[]{up.x, up.y, up.z};
        p.right = new float[]{-left.x, -left.y, -left.z};
        p.tanHalfFovY = (float) Math.tan(Math.toRadians(mc.options.fov().get()) * 0.5);
        useVanillaCamera(p);

        // Sun: vanilla rotates the sky about the X axis then Y by -90deg -> direction (-sin a, cos a, 0)
        float a = level.getTimeOfDay(partialTick) * (float) (Math.PI * 2.0);
        float sx = -(float) Math.sin(a), sy = (float) Math.cos(a);
        boolean sky = level.dimensionType().hasSkyLight();
        float day = smooth(-0.10f, 0.15f, sy);
        if (!sky) {
            p.lightDir = new float[]{0, 1, 0};
            p.lightColor = new float[]{0, 0, 0};
            p.skyIntensity = 0.04f;
            p.dayFactor = 0f;
        } else if (sy > -0.02f) {
            float k = Math.min(1f, Math.max(0.05f, sy * 4f));
            float warm = 1f - Math.min(1f, sy * 3f);                // redder near the horizon
            p.lightDir = new float[]{sx, sy, 0f};
            p.lightColor = new float[]{3.0f * k, (2.85f - 0.9f * warm) * k, (2.6f - 1.5f * warm) * k};
            p.dayFactor = day;
            p.skyIntensity = 0.06f + 0.94f * day;
        } else {
            p.lightDir = new float[]{-sx, -sy, 0f};                  // moon
            p.lightColor = new float[]{0.16f, 0.19f, 0.30f};
            p.dayFactor = 0f;
            p.skyIntensity = 0.06f;
        }
        float rain = sky ? level.getRainLevel(partialTick) : 0f;
        if (rain > 0f) {                                              // s-0534: clouds in front of the sun: soft grey light, no hard shadows
            float dim = 1f - 0.88f * rain;
            for (int i = 0; i < 3; i++) p.lightColor[i] *= dim;
            p.skyIntensity *= 1f - 0.35f * rain;
        }
        p.overcast = Math.min(1f, 0.85f * rain + 0.15f * (sky ? level.getThunderLevel(partialTick) : 0f));
        p.radianceCells = RtConfig.RADIANCE_CELLS.get();
        p.reconstruct = RtConfig.RECONSTRUCT.get();
        p.reconstructAlways = RtConfig.RECONSTRUCT_ALWAYS.get();
        p.physicalSky = sky && RtConfig.PHYSICAL_SKY.get();
        p.clouds = p.physicalSky && RtConfig.CLOUDS.get();
        p.autoExposure = RtConfig.AUTO_EXPOSURE.get();
        p.toneMap = RtConfig.TONE_MAP.get();
        p.fogFroxels = RtConfig.FOG_FROXELS.get();
        p.exposure = RtConfig.EXPOSURE.get().floatValue();
        p.emissionScale = RtConfig.EMISSION_SCALE.get().floatValue();
        p.texelsPerBlock = RtConfig.TEXELS_PER_BLOCK.get();
        p.lodStart = RtConfig.LOD_ENABLED.get() ? RtConfig.LOD_START.get() : 0f;
        p.lodMaxLevel = RtConfig.LOD_MAX_LEVEL.get();
        p.lodBlend = RtConfig.LOD_BLEND.get().floatValue();
        p.historyCap = RtConfig.HISTORY.get();
        p.bounces = RtConfig.BOUNCES.get();
        p.pathsPerTexel = RtConfig.PATHS_PER_TEXEL.get();
        p.adaptive = RtConfig.ADAPTIVE_ENABLED.get();
        p.adaptiveMaxPaths = RtConfig.ADAPTIVE_MAX_PATHS.get();
        p.adaptiveTarget = RtConfig.ADAPTIVE_TARGET.get().floatValue();
        p.adaptiveProbePeriod = RtConfig.ADAPTIVE_PROBE.get();
        p.adaptiveBudgetMs = RtConfig.ADAPTIVE_BUDGET_MS.get().floatValue();
        p.adaptiveMotionThrottle = RtConfig.ADAPTIVE_MOTION.get();
        p.debugView = debugView;
        if (pbrActive && pbrNormals + pbrSpeculars > 0) {
            p.pbrFlags = 1 | (RtConfig.PBR_REFLECTIONS.get() ? 2 : 0) | (RtConfig.PBR_EMISSION.get() && pbrSpeculars > 0 ? 4 : 0);
        }
        if (RtConfig.WATER_ENABLED.get()) {
            p.pbrFlags |= FrameParams.FLAG_WATER;
            p.waterSteps = RtConfig.WATER_VOLUME_STEPS.get();
            p.waterSunSamples = RtConfig.WATER_SUN_SAMPLES.get();
            p.waterVanilla = RtConfig.WATER_VANILLA.get();
            p.waterRefraction = RtConfig.WATER_REFRACTION.get();
            p.waterDensity = RtConfig.WATER_DENSITY.get().floatValue();
            p.waterReflectScale = RtConfig.WATER_REFLECTION.get().floatValue();
        }
        if (RtConfig.GLASS_ENABLED.get()) p.pbrFlags |= FrameParams.FLAG_GLASS;
        if (pbrActive && pbrNormals + pbrSpeculars > 0 && RtConfig.PBR_SSS.get()) p.pbrFlags |= FrameParams.FLAG_SSS;
        p.pbrFlags |= FrameParams.FLAG_TEXEL_PERFECT;      // s-0543: all reflections are texel level, no switch
        p.time = (float) ((System.nanoTime() / 1.0e9) % 3600.0);
        p.submerged = camera.getFluidInCamera() == FogType.WATER;
        p.lavaSubmerged = camera.getFluidInCamera() == FogType.LAVA;
        p.mis = RtConfig.MIS_ENABLED.get();
        p.regir = RtConfig.REGIR.get();
        p.spatialReuse = RtConfig.SPATIAL_REUSE.get();
        p.spectral = RtConfig.SPECTRAL.get();
        p.fogDensity = RtConfig.FOG_ENABLED.get() ? RtConfig.FOG_DENSITY.get().floatValue() : 0f;
        p.fogCaveMul = RtConfig.FOG_CAVE_MULT.get().floatValue();
        p.fogSteps = RtConfig.FOG_STEPS.get();
        p.fogCache = RtConfig.FOG_CACHE.get();
        p.fogBaseY = level.getSeaLevel() + 1f;
        p.normalStrength = RtConfig.PBR_NORMAL_STRENGTH.get().floatValue();
        p.aoStrength = RtConfig.PBR_AO_STRENGTH.get().floatValue();
        p.reflectionStrength = RtConfig.PBR_REFLECTION_STRENGTH.get().floatValue();
        p.maxDistance = RtConfig.RADIUS_CHUNKS.get() * 16.0 + 24;
        if (RtConfig.HELD_LIGHT.get()) heldLight.fill(mc, level, p, RtConfig.HELD_STRENGTH.get().floatValue());
        else heldLight.level = 0;
        p.itemLights = 0;
        if (RtConfig.HELD_LIGHT.get()) heldLight.fillDropped(mc, level, mc.getTimer().getGameTimeDeltaPartialTick(false), p, RtConfig.HELD_STRENGTH.get().floatValue());
        heldLight.fillTanks(level, p, 1f);
        heldLight.fillShips(mc, level, entities.shipLamps, p, 1f);
        p.sunFilter = sky && RtConfig.SUN_FILTER.get();
        p.caustics = sky && RtConfig.CAUSTICS.get();
        p.causticStrength = RtConfig.CAUSTIC_STRENGTH.get().floatValue();
        p.snowSparkle = RtConfig.SNOW_SPARKLE.get().floatValue();
        FrostCompat.fill(p, camera.getPosition().x, camera.getPosition().y, camera.getPosition().z, partialTick);
        p.snowfall = RtConfig.WORLD_OVERLAY.get() ? OverlayPass.snowfall(level, camera.getPosition(), partialTick) : 0f;
        if (p.frost != null && sky) {                                 // issue #18: a winter sun is weak, snow should not glare
            float winter = Math.min(1f, p.frostFar * 1.5f);
            for (int i = 0; i < 3; i++) p.lightColor[i] *= 1f - 0.3f * winter;
            p.exposure *= 1f - 0.15f * winter;
        }
        p.wetness = wetness(level, pos, rain);
        return p;
    }

    /**
     * s-0537: takes the camera out of vanilla's own matrices. Sprinting, the spyglass, potions, view bobbing and the hurt tilt are all in there, so the traced world moves exactly
     * like the vanilla one and everything drawn on top lines up. projection = P0 * B with P0 = symmetric perspective and B = bobbing (rotation + shift):
     * row 0 = a * B0, row 1 = b * B1, row 3 = -B2. Anything else (nausea squeezes the image, a mod's own projection) keeps the plain camera.
     */
    private void useVanillaCamera(FrameParams p) {
        Matrix4f m = curProj, v = curView;
        if (m == null || v == null) return;
        float a = (float) Math.sqrt(m.m00() * m.m00() + m.m10() * m.m10() + m.m20() * m.m20());
        float b = (float) Math.sqrt(m.m01() * m.m01() + m.m11() * m.m11() + m.m21() * m.m21());
        float c = (float) Math.sqrt(m.m03() * m.m03() + m.m13() * m.m13() + m.m23() * m.m23());
        if (!(a > 1e-3f) || !(b > 1e-3f) || Math.abs(c - 1f) > 2e-3f) return;
        float[] b0 = {m.m00() / a, m.m10() / a, m.m20() / a, m.m30() / a}, b1 = {m.m01() / b, m.m11() / b, m.m21() / b, m.m31() / b},
            b2 = {-m.m03(), -m.m13(), -m.m23(), -m.m33()};
        if (Math.abs(dot3(b0, b1)) > 0.004f || Math.abs(dot3(b0, b2)) > 0.004f || Math.abs(dot3(b1, b2)) > 0.004f) return;
        float[] r = viewRow(b0, v), u = viewRow(b1, v), f = viewRow(b2, v);          // f points backwards, as in GL view space
        p.right = r;
        p.up = u;
        p.forward = new float[]{-f[0], -f[1], -f[2]};
        p.tanHalfFovY = 1f / b;
        p.camX -= b0[3] * r[0] + b1[3] * u[0] + b2[3] * f[0];
        p.camY -= b0[3] * r[1] + b1[3] * u[1] + b2[3] * f[1];
        p.camZ -= b0[3] * r[2] + b1[3] * u[2] + b2[3] * f[2];
    }

    private static float dot3(float[] a, float[] b) { return a[0] * b[0] + a[1] * b[1] + a[2] * b[2]; }

    private static float[] viewRow(float[] b, Matrix4f v) {
        return new float[]{b[0] * v.m00() + b[1] * v.m01() + b[2] * v.m02(), b[0] * v.m10() + b[1] * v.m11() + b[2] * v.m12(), b[0] * v.m20() + b[1] * v.m21() + b[2] * v.m22()};
    }

    /** Rain soaks the ground within seconds and dries slowly, and only where it really rains (not in deserts, not where it snows). */
    private float wetness(ClientLevel level, Vec3 pos, float rain) {
        long now = System.nanoTime();
        float dt = wetNs == 0L ? 0f : Math.min(0.25f, (now - wetNs) / 1e9f);
        wetNs = now;
        if (!RtConfig.WET_GROUND.get()) return wet = 0f;
        float want = 0f;
        if (rain > 0.05f) {
            BlockPos bp = BlockPos.containing(pos.x, pos.y, pos.z);
            if (level.getBiome(bp).value().getPrecipitationAt(bp) == net.minecraft.world.level.biome.Biome.Precipitation.RAIN) want = rain;
        }
        wet += (want - wet) * (1f - (float) Math.exp(-dt / (want > wet ? 6f : 14f)));
        return wet < 0.02f ? 0f : wet;
    }

    private static float smooth(float e0, float e1, float x) {
        float t = Math.max(0f, Math.min(1f, (x - e0) / (e1 - e0)));
        return t * t * (3f - 2f * t);
    }

    // ------------------------------------------------------------------ settings / public API (options screen)
    public boolean isEnabled() { return enabled; }

    /** Statistics of the last entity / Flywheel capture (autotest + perf log). */
    public String entityStats() { return entities.stats(); }

    public void setEnabled(boolean on) {
        if (on != enabled) toggle();
    }

    /** Clears all accumulated lighting; the cache refills over the next frames. */
    public void resetCache() {
        if (renderer != null) renderer.resetCache();
        say("TexelRT: light cache reset");
    }

    /** Re-reads the labPBR textures from the active resource packs on the next frame. */
    public void reloadPbr() {
        atlasDirty = true;
        say("TexelRT: reloading PBR textures");
    }

    public String cacheDescription() {
        int bits = renderer != null ? renderer.cacheBits() : RtConfig.cacheBits();
        long entries = 1L << bits;
        return String.format("Light cache: %d MB, %.2fM texels (applies on the fly, clears the cache)",
            RtConfig.cacheBytesFor(bits) >> 20, entries / 1048576.0);
    }

    private long worstNs = 0L;
    private String worst = "";
    private boolean iceMirror = true;           // s-0641: meshing mode of the built sections
    private boolean pbrAuto = false;            // auto materials were part of the last PBR upload

    /** Resource pack materials plus derived ones for uncovered sprites (s-0534). */
    private PbrTextures.Result buildPbr(Minecraft mc) {
        ByteBuffer px = RtConfig.AUTO_MATERIALS.get() ? readAtlasPixels(mc) : null;
        try {
            return PbrTextures.build(mc, atlasW, atlasH, px);
        } finally {
            if (px != null) MemoryUtil.memFree(px);
        }
    }

    public String pbrDescription() {
        if (!RtConfig.PBR_ENABLED.get()) return "labPBR: off";
        if (!pbrActive) return "labPBR: waiting for the texture atlas";
        if (pbrNormals + pbrSpeculars == 0) return "labPBR: no _n/_s textures in the active resource packs";
        return "Materials: " + pbrNormals + " relief, " + pbrSpeculars + " surface maps" + (pbrAuto ? " (" + PbrTextures.autoCount() + " derived automatically)" : " from the resource packs");
    }

    /** Applies option changes that need GPU work (cache re-allocation, PBR atlas upload / removal). */
    private void applySettings(Minecraft mc) {
        int bits = RtConfig.cacheBits();
        if (bits != renderer.cacheBits()) {
            renderer.setCacheBits(bits);
            dev.texelrt.TexelRtMod.LOG.info("TexelRT: light cache resized to {} MB", RtConfig.cacheBytesFor(bits) >> 20);
        }
        if (RtConfig.ICE_MIRROR.get() != iceMirror) {          // s-0641: ice changes geometry class: rebuild
            iceMirror = RtConfig.ICE_MIRROR.get();
            built.clear();
            todo.clear();
            tick = 0;
        }
        if (!atlasDirty && atlasW > 0 && RtConfig.PBR_ENABLED.get() != pbrActive) uploadPbr(mc);
        else if (!atlasDirty && atlasW > 0 && pbrActive && RtConfig.AUTO_MATERIALS.get() != pbrAuto) {
            uploadPbr(mc);
            built.clear();                       // emission maps changed: the light flags of the quads are baked into the sections
            todo.clear();
            tick = 0;
        }
    }

    private void uploadPbr(Minecraft mc) {
        pbrNormals = 0;
        pbrSpeculars = 0;
        if (!RtConfig.PBR_ENABLED.get() || atlasW <= 0) {
            renderer.clearPbrAtlas();
            pbrActive = false;
            return;
        }
        PbrTextures.Result r = buildPbr(mc);
        pbrAuto = RtConfig.AUTO_MATERIALS.get();
        if (r.normal() == null) {
            renderer.clearPbrAtlas();
        } else {
            try {
                renderer.setPbrAtlas(r.normal(), r.spec(), r.w(), r.h());
            } finally {
                MemoryUtil.memFree(r.normal());
                MemoryUtil.memFree(r.spec());
            }
        }
        pbrActive = true;
        pbrNormals = r.normalCount();
        pbrSpeculars = r.specCount();
        dev.texelrt.TexelRtMod.LOG.info("TexelRT: labPBR textures: {} normal, {} specular", pbrNormals, pbrSpeculars);
    }

    // ------------------------------------------------------------------ init / atlas / failure
    private java.util.concurrent.CompletableFuture<RtRenderer> starting;       // Vulkan device + shader compilation on a worker thread
    private long startedAt;

    /** Starts the renderer in the background (s-0534: the first start after an update compiles shaders for many seconds and used to freeze the game). */
    public void prewarm() {
        if (renderer != null || starting != null || failed) return;
        startedAt = System.nanoTime();
        RtRenderer.pipelineCacheFile = FMLPaths.GAMEDIR.get().resolve("texelrt").resolve("pipeline_cache.bin");
        java.util.concurrent.CompletableFuture<RtRenderer> f = new java.util.concurrent.CompletableFuture<>();
        starting = f;
        Thread t = new Thread(() -> {
            try {
                ctx = VulkanContext.create(Boolean.getBoolean("texelrt.validation"));
                f.complete(new RtRenderer(ctx, 960, 540));
            } catch (Throwable e) {
                f.completeExceptionally(e);
            }
        }, "texelrt-start");
        t.setDaemon(true);
        t.start();
    }

    /** False while the renderer is still starting (the game keeps drawing the vanilla picture meanwhile). */
    private boolean ready() {
        if (renderer != null) return true;
        prewarm();
        if (starting == null || starting.isDone()) return true;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null && System.nanoTime() - startedAt > 1_500_000_000L)
            mc.player.displayClientMessage(net.minecraft.network.chat.Component.literal("TexelRT: preparing shaders (only once after an update) ..."), true);
        return false;
    }

    private void ensureInit() throws Exception {
        if (renderer != null) return;
        prewarm();
        renderer = starting.get();             // finished already unless the caller cannot wait (scene capture)
        starting = null;
        dev.texelrt.TexelRtMod.LOG.info(String.format(Locale.ROOT, "TexelRT: renderer started %.1f s after it was requested", (System.nanoTime() - startedAt) / 1e9));
        terrainLod = new TerrainLod(renderer);
        dev.texelrt.TexelRtMod.LOG.info("TexelRT: Vulkan ray query device = {}", ctx.deviceName);
        try {
            Path exe = null;
            String override = System.getProperty("texelrt.geom");
            if (override != null) exe = Path.of(override);
            else exe = GeometryService.extractBundled(FMLPaths.GAMEDIR.get().resolve("texelrt"));
            if (exe != null) {
                geom = GeometryService.start(exe, s -> dev.texelrt.TexelRtMod.LOG.info(s));
                dev.texelrt.TexelRtMod.LOG.info("TexelRT: Rust geometry helper v{} with {} threads", geom.helperVersion, geom.helperThreads);
            }
        } catch (Exception e) {
            dev.texelrt.TexelRtMod.LOG.warn("TexelRT: Rust helper unavailable, packing in Java: {}", e.toString());
            geom = null;
        }
        atlasDirty = true;
    }

    /**
     * Reads the block atlas texture into a direct RGBA8 buffer (row 0 = top) and refreshes {@link #atlasW} /
     * {@link #atlasH}. Used by {@link #uploadAtlas} and by the scene capture (a capture has to carry the atlas, because
     * the meshes only store UVs into it). The caller frees the buffer.
     */
    private ByteBuffer readAtlasPixels(Minecraft mc) {
        AbstractTexture tex = mc.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
        GlStateManager._bindTexture(tex.getId());
        int w = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
        int h = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
        if (w <= 0 || h <= 0) return null;
        ByteBuffer b = MemoryUtil.memAlloc(w * h * 4);
        try {
            GlPresenter.setPackState();          // no stale row length / skips: the driver must write exactly w*h*4
            GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, b);
            if (GlPresenter.glCheckEnabled()) GlPresenter.checkGl("block atlas readback");
        } catch (Throwable t) {
            MemoryUtil.memFree(b);
            throw t;
        }
        atlasW = w;
        atlasH = h;
        return b;
    }

    private void uploadAtlas(Minecraft mc) {
        uploadAtlas(mc, true);
    }

    private void uploadAtlas(Minecraft mc, boolean remesh) {
        ByteBuffer b = readAtlasPixels(mc);
        if (b == null) return;
        try {
            // s-0368: append the frames of every animated sprite below the original atlas; the shaders pick the frame by time
            AnimTextures.Result an = AnimTextures.build(mc, b, atlasW, atlasH);
            if (an == null) {
                renderer.setAtlas(b, atlasW, atlasH);
            } else {
                renderer.setAtlas(an.pixels(), atlasW, an.height());
                renderer.setAnimTable(an.table(), an.count(), (float) atlasH / an.height());
                MemoryUtil.memFree(an.pixels());
                dev.texelrt.TexelRtMod.LOG.info("TexelRT: animated atlas {}x{} ({} animated sprites, {} frames)", atlasW, an.height(), an.count(), an.frames());
            }
        } finally {
            MemoryUtil.memFree(b);
        }
        atlasDirty = false;
        uploadPbr(mc);
        if (!remesh) return;
        built.clear();               // UVs may have moved: rebuild every section
        forgetMeshing();
        todo.clear();
        tick = 0;
    }

    private void fail(Throwable t) {
        failed = true;
        enabled = false;
        pipePending = false;
        dev.texelrt.TexelRtMod.LOG.error("TexelRT failed and was disabled", t);
        say("TexelRT disabled: " + t.getClass().getSimpleName() + ": " + t.getMessage());
    }

    public void shutdown() {
        enabled = false;
        try {
            if (geom != null) geom.close();
            if (terrainLod != null) terrainLod.close();
            stopRecording();
            if (renderer != null) renderer.close();
            if (ctx != null) ctx.close();
        } catch (Throwable ignored) {
        }
        entities.reset();
        presenter.close();
        if (presentCopy != null) MemoryUtil.memFree(presentCopy);
        presentCopy = null;
        presentCopyCap = 0;
        renderer = null;
        ctx = null;
        geom = null;
    }

    private static void say(String s) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) mc.player.displayClientMessage(Component.literal(s), true);
    }

    // ------------------------------------------------------------------ section key packing
    static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFF) << 42) | ((long) (z & 0x3FFFFF) << 20) | (y & 0xFFFFF);
    }

    static int sx(long k) { return (int) (k >> 42); }

    static int sz(long k) { return (int) ((k << 22) >> 42); }

    static int sy(long k) { return (int) ((k << 44) >> 44); }
}
