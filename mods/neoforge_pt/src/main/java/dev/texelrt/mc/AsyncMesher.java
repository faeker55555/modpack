package dev.texelrt.mc;

import dev.texelrt.geom.GeometryService;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * s-0535: section meshing on worker threads.
 *
 * <p>Meshing one forest section takes 2-10 ms (every block asks its neighbours, its model and its biome tint). It used to run on the render thread,
 * up to 16 sections in one frame, which was the bulk of the 40-80 ms "sections" spikes while flying. Now the render thread only copies the
 * block states of the 3 x 3 x 3 sections around the target ({@link Snapshot}, some 20 us) and a worker does the rest, including the hand-over to the
 * Rust helper, whose pipe can block. Vanilla meshes its own chunks the same way, so block models and tint lookups are safe to call from here.
 *
 * <p>Order of events seen by the render thread: a worker queues its {@link Done} BEFORE it sends the triangles to the helper. Whoever holds the helper's
 * reply can therefore always find the matching Done first.
 */
final class AsyncMesher {
    /** -Dtexelrt.asyncMesh=false: mesh on the render thread as before (A/B measurements). */
    static final boolean ENABLED = !"false".equals(System.getProperty("texelrt.asyncMesh"));
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();

    /** Block states of the 27 sections around one section, detached from the world. */
    static final class Snapshot implements BlockAndTintGetter {
        private final ClientLevel level;
        private final int bx, by, bz;
        private final PalettedContainer<BlockState>[] sec;
        private final java.util.Map<BlockPos, net.neoforged.neoforge.client.model.data.ModelData> models = new java.util.HashMap<>();
        private final java.util.Map<BlockPos, BlockEntity> entities = new java.util.HashMap<>();
        private final java.util.Map<BlockPos, BlockState> contained = new java.util.HashMap<>();

        /** s-0687: the block inside a snow-logged one (needs its block entity, so it is read on the render thread). */
        BlockState contained(BlockPos p, BlockState state) {
            BlockState s = contained.get(p);
            return s != null ? s : SnowCompat.raw(this, p, state);
        }

        /** A chunk next to the section was not loaded: its faces there are provisional. */
        final boolean open;

        @SuppressWarnings("unchecked")
        Snapshot(ClientLevel level, int sx, int sy, int sz) {
            this.level = level;
            bx = sx - 1; by = sy - 1; bz = sz - 1;
            sec = new PalettedContainer[27];
            boolean gap = false;
            int lo = level.getMinSection(), hi = level.getMaxSection();
            for (int z = 0; z < 3; z++) {
                for (int x = 0; x < 3; x++) {
                    LevelChunk c = level.getChunkSource().getChunkNow(bx + x, bz + z);
                    if (c == null) { gap = true; continue; }
                    if (x == 1 && z == 1) {
                        for (BlockPos at : c.getBlockEntities().keySet()) {
                            if (at.getY() >> 4 != sy) continue;
                            models.put(at.immutable(), level.getModelData(at));
                            BlockState state = c.getBlockState(at);
                            if (SnowCompat.isVariant(state)) contained.put(at.immutable(), SnowCompat.raw(level, at, state));
                        }
                    }
                    // s-0688: live references, as vanilla's RenderChunkRegion hands out; Create's connected textures ask the block
                    // entities which tanks / vaults form one multiblock
                    for (var be : c.getBlockEntities().entrySet()) {
                        int d = (be.getKey().getY() >> 4) - by;
                        if (d >= 0 && d < 3) entities.put(be.getKey().immutable(), be.getValue());
                    }
                    for (int y = 0; y < 3; y++) {
                        if (by + y < lo || by + y >= hi) continue;
                        LevelChunkSection s = c.getSection(c.getSectionIndexFromSectionY(by + y));
                        if (!s.hasOnlyAir()) sec[x + 3 * (z + 3 * y)] = s.getStates().copy();
                    }
                }
            }
            open = gap;
        }

        PalettedContainer<BlockState> centre() { return sec[1 + 3 * (1 + 3)]; }

        @Override
        public BlockState getBlockState(BlockPos p) {
            int x = (p.getX() >> 4) - bx, y = (p.getY() >> 4) - by, z = (p.getZ() >> 4) - bz;
            if (x < 0 || y < 0 || z < 0 || x > 2 || y > 2 || z > 2) return AIR;
            PalettedContainer<BlockState> c = sec[x + 3 * (z + 3 * y)];
            return c == null ? AIR : c.get(p.getX() & 15, p.getY() & 15, p.getZ() & 15);
        }

        @Override public FluidState getFluidState(BlockPos p) { return getBlockState(p).getFluidState(); }
        @Override public BlockEntity getBlockEntity(BlockPos p) { return entities.get(p); }
        @Override public net.neoforged.neoforge.client.model.data.ModelData getModelData(BlockPos p) {
            return models.getOrDefault(p, net.neoforged.neoforge.client.model.data.ModelData.EMPTY);
        }
        @Override public int getHeight() { return level.getHeight(); }
        @Override public int getMinBuildHeight() { return level.getMinBuildHeight(); }
        @Override public float getShade(Direction d, boolean shade) { return level.getShade(d, shade); }
        @Override public LevelLightEngine getLightEngine() { return level.getLightEngine(); }
        @Override public int getBlockTint(BlockPos p, ColorResolver r) { return level.getBlockTint(p, r); }
    }

    /**
     * One finished section. {@code same}: identical to {@code oldHash}, nothing was sent. {@code job}: id of the helper job that carries the triangles;
     * {@code packed}: the mesh itself when there is no helper. {@code failed}: the worker threw, mesh it on the render thread.
     */
    record Done(long key, int token, int gen, boolean failed, boolean same, int hash, int vertexCount, int job, GeometryService.Meshed packed, boolean open) {}

    private final class Task implements Runnable, Comparable<Task> {
        final Snapshot world;
        final long key, order;
        final int sx, sy, sz, token, gen, seq = seqs.getAndIncrement();
        final Integer oldHash;
        final GeometryService geom;

        Task(Snapshot world, long key, int sx, int sy, int sz, int token, int gen, Integer oldHash, GeometryService geom, long order) {
            this.world = world; this.key = key; this.sx = sx; this.sy = sy; this.sz = sz; this.token = token; this.gen = gen;
            this.oldHash = oldHash; this.geom = geom; this.order = order;
        }

        @Override public int compareTo(Task o) { return order != o.order ? Long.compare(order, o.order) : Integer.compare(seq, o.seq); }

        @Override
        public void run() {
            long t0 = System.nanoTime();
            try {
                SectionMesher.Result r = mesher.get().meshView(world, world.centre(), sx, sy, sz);
                if (oldHash != null && oldHash == r.hash()) {
                    done.add(new Done(key, token, gen, false, true, r.hash(), r.vertexCount(), 0, null, world.open));
                } else if (r.vertexCount() == 0) {
                    done.add(new Done(key, token, gen, false, false, r.hash(), 0, 0, null, world.open));
                } else if (geom != null) {
                    int job = geom.nextJob();
                    done.add(new Done(key, token, gen, false, false, r.hash(), r.vertexCount(), job, null, world.open));     // before the triangles, see above
                    geom.submitMesh(job, sx, sy, sz, r.verts(), r.vertexCount());
                } else {
                    done.add(new Done(key, token, gen, false, false, r.hash(), r.vertexCount(), 0, GeometryService.packLocally(0, sx, sy, sz, r.verts(), r.vertexCount()), world.open));
                }
            } catch (Throwable t) {
                if (errors.getAndIncrement() < 3) dev.texelrt.TexelRtMod.LOG.warn("TexelRT: mesh worker failed for section {} {} {}, using the render thread", sx, sy, sz, t);
                done.add(new Done(key, token, gen, true, false, 0, 0, 0, null, world.open));
            }
            busyNs.addAndGet(System.nanoTime() - t0);
            meshed.incrementAndGet();
            waiting.decrementAndGet();
        }
    }

    private final int threads = Math.max(1, Math.min(3, Runtime.getRuntime().availableProcessors() / 4));
    private final ThreadLocal<SectionMesher> mesher = ThreadLocal.withInitial(SectionMesher::new);
    private final ConcurrentLinkedQueue<Done> done = new ConcurrentLinkedQueue<>();
    private final AtomicInteger seqs = new AtomicInteger(), waiting = new AtomicInteger(), errors = new AtomicInteger();
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads, 1, TimeUnit.MINUTES, new PriorityBlockingQueue<>(), r -> {
        Thread t = new Thread(r, "texelrt-mesh");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY + 1);
        return t;
    });
    final AtomicLong busyNs = new AtomicLong(), meshed = new AtomicLong();

    int threads() { return threads; }

    /** Sections handed over and not finished yet. */
    int backlog() { return waiting.get(); }

    /** Enough work to keep every worker busy until the next frame, little enough that nearer sections are never stuck behind old requests. */
    int limit() { return threads * 8; }

    /** {@code order}: smaller runs first (squared distance; negative = urgent). */
    void submit(Snapshot w, long key, int sx, int sy, int sz, int token, int gen, Integer oldHash, GeometryService geom, long order) {
        waiting.incrementAndGet();
        pool.execute(new Task(w, key, sx, sy, sz, token, gen, oldHash, geom, order));
    }

    Done poll() { return done.poll(); }
}
