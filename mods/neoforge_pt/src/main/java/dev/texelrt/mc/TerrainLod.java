package dev.texelrt.mc;

import com.mojang.blaze3d.platform.NativeImage;
import dev.texelrt.TexelRtMod;
import dev.texelrt.vk.RtRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Terrain LOD (s-0459, upgraded in t-0243): draws terrain far beyond what Minecraft has loaded, up to 256 chunks, inside the path tracer.
 *
 * <p>Near LOD (levels 0 &amp; 1, 1x1 and 2x2 block cells) stores multi-layer vertical spans ({@code MAX_SPANS = 4}) with 1/8-block vertical precision
 * (snow layers, slabs, carpets, paths, tree canopies, bridges, overhangs) instead of a single absolute top heightmap. Distant rings (levels 2..5)
 * store compact surface columns.
 */
public final class TerrainLod {
    public static final int LEVELS = 6;           // cell size 1, 2, 4, 8, 16, 32 blocks
    public static final int CELLS = 32;           // cells per tile side
    private static final int MAX_SPANS = 4;       // vertical solid/water intervals per column in near LOD
    private static final int INFO_FLAT = 0x8000;
    private static final long RETRY_NS = 20_000_000_000L;

    private static final int MAT_WATER = 1, MAT_ICE = 2, MAT_LAVA = 3;
    private static final int FLAG_WAT = 4, FLAG_AIR_BELOW = 8;

    private final RtRenderer renderer;
    private final ExecutorService pool;
    private final ConcurrentHashMap<Long, Cols[]> chunkCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> missingUntil = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<BlockState, BI> blockInfo = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, int[]> biomeTint = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Built> done = new ConcurrentLinkedQueue<>();
    private final Set<Long> inFlight = ConcurrentHashMap.newKeySet();
    private final Map<Long, Tile> tiles = new HashMap<>();   // render thread only
    private volatile Path regionDir;
    private volatile Registry<Biome> biomes;
    private ClientLevel boundLevel;
    private boolean warned;
    private int frame;
    private double lastCx = 1e18, lastCz = 1e18, lastInner = -1, lastMax = -1;
    private double base = 192;

    private final AtomicInteger chunksRead = new AtomicInteger();
    private final AtomicInteger tilesBuilt = new AtomicInteger();
    private final AtomicLong buildNs = new AtomicLong();
    private int tilesOnGpu;
    private long trisOnGpu;
    private final int[] tilesPerLevel = new int[LEVELS];

    private static final class Tile {
        long key;
        int level, tx, tz, tris;
        long builtNs;
        int hash;
        boolean incomplete, gpu;
    }

    private static final class Built {
        Tile tile;
        ByteBuffer verts;
        int tris;
        boolean incomplete;
    }

    /** Multi-span columns of one chunk at cell size 2^lc (CSR layout; heights in 1/8-block units). */
    private static final class Cols {
        final int[] off;
        final short[] top8, bot8;
        final int[] col, side;
        final byte[] flags;

        Cols(int cells, int totalSpans) {
            off = new int[cells + 1];
            top8 = new short[totalSpans];
            bot8 = new short[totalSpans];
            col = new int[totalSpans];
            side = new int[totalSpans];
            flags = new byte[totalSpans];
        }
    }

    private static final class Raw {
        final byte[] cnt = new byte[256];
        final short[] top8 = new short[256 * MAX_SPANS];
        final short[] bot8 = new short[256 * MAX_SPANS];
        final int[] col = new int[256 * MAX_SPANS];
        final int[] side = new int[256 * MAX_SPANS];
        final byte[] flags = new byte[256 * MAX_SPANS];

        void add(int idx, int t8, int b8, int c, int s, int fl) {
            int n = cnt[idx] & 255;
            if (n >= MAX_SPANS) return;
            int p = idx * MAX_SPANS + n;
            top8[p] = (short) Math.max(Short.MIN_VALUE + 1, Math.min(Short.MAX_VALUE, t8));
            bot8[p] = (short) Math.max(Short.MIN_VALUE + 1, Math.min(Short.MAX_VALUE, b8));
            col[p] = c;
            side[p] = s;
            flags[p] = (byte) fl;
            cnt[idx] = (byte) (n + 1);
        }
    }

    /** Per block state: 0 = see-through, 1 = solid surface, 2 = water. */
    private static final class BI {
        int cls;
        int mat;
        int top8 = 8, bot8 = 0;
        boolean thinTop;
        int top = 0x808080, side = 0x808080;
        int topKind, sideKind;      // 0 none, 1 grass, 2 foliage, 3 evergreen, 4 birch
    }

    private static final class Sec {
        BI[] bi;
        long[] data;
        int bits;
        String[] biomeNames;
        long[] bdata;
        int bbits;
        boolean allAir;

        int block(int i) {
            if (data == null) return 0;
            int per = 64 / bits;
            return (int) ((data[i / per] >>> ((i % per) * bits)) & ((1L << bits) - 1));
        }

        String biome(int bx, int by, int bz) {
            if (biomeNames == null || biomeNames.length == 0) return null;
            if (bdata == null || bbits == 0) return biomeNames[0];
            int i = (by * 4 + bz) * 4 + bx;
            int per = 64 / bbits;
            int idx = (int) ((bdata[i / per] >>> ((i % per) * bbits)) & ((1L << bbits) - 1));
            return biomeNames[Math.min(idx, biomeNames.length - 1)];
        }
    }

    public TerrainLod(RtRenderer renderer) {
        this.renderer = renderer;
        this.pool = Executors.newFixedThreadPool(3, r -> {
            Thread t = new Thread(r, "TexelRT-TerrainLOD");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        });
    }

    // ------------------------------------------------------------------ render-thread API

    /** Ring base: end of level 0 in blocks (level j ends at base * 2^j). */
    public double base() { return base; }

    public boolean idle() { return inFlight.isEmpty() && done.isEmpty(); }

    public boolean active() { return regionDir != null && tilesOnGpu > 0; }

    public String stats() {
        return String.format(java.util.Locale.ROOT, "terrainLod tiles %d (L0..5: %s) tris %d | chunks read %d cached %d | tiles built %d (%.0f ms avg) inFlight %d",
            tilesOnGpu, Arrays.toString(tilesPerLevel), trisOnGpu, chunksRead.get(), chunkCache.size(), tilesBuilt.get(),
            tilesBuilt.get() == 0 ? 0.0 : buildNs.get() / 1e6 / tilesBuilt.get(), inFlight.size());
    }

    public void clear() {
        for (Tile t : tiles.values()) if (t.gpu) renderer.removeLodTile(t.key);
        tiles.clear();
        done.clear();
        inFlight.clear();
        chunkCache.clear();
        missingUntil.clear();
        regionDir = null;
        boundLevel = null;
        tilesOnGpu = 0;
        trisOnGpu = 0;
        Arrays.fill(tilesPerLevel, 0);
        lastCx = lastCz = 1e18;
    }

    public void close() {
        clear();
        pool.shutdownNow();
    }

    private boolean bind(ClientLevel level) {
        if (boundLevel == level && regionDir != null) return true;
        if (boundLevel != level) clear();
        boundLevel = level;
        IntegratedServer srv = Minecraft.getInstance().getSingleplayerServer();
        if (srv == null) {
            if (!warned) { warned = true; TexelRtMod.LOG.info("TexelRT terrain LOD: no integrated server (multiplayer); needs local region files, disabled"); }
            return false;
        }
        Path root = srv.getWorldPath(LevelResource.ROOT);
        regionDir = DimensionType.getStorageFolder(level.dimension(), root).resolve("region");
        biomes = level.registryAccess().registryOrThrow(Registries.BIOME);
        TexelRtMod.LOG.info("TexelRT terrain LOD: reading {}", regionDir);
        return true;
    }

    /**
     * @param inner   horizontal radius (blocks) inside which real sections draw; level 0 starts here
     * @param maxDist farthest terrain LOD distance in blocks (<= 4096 for 256 chunks)
     */
    public void update(ClientLevel level, double camX, double camZ, double inner, double maxDist) {
        if (!bind(level)) return;
        base = Math.max(192.0, Math.ceil(inner * 1.5 / 32.0) * 32.0);
        frame++;
        int ups = 0;
        Built b;
        while (ups < 2 && (b = done.poll()) != null) {
            Tile t = b.tile;
            inFlight.remove(t.key);
            Tile old = tiles.get(t.key);
            boolean had = old != null && old.gpu;
            if (had && b.tris == 0) { renderer.removeLodTile(old.key); trisOnGpu -= old.tris; tilesOnGpu--; tilesPerLevel[old.level]--; had = false; }
            if (b.tris > 0 && had && old.hash == t.hash && old.tris == b.tris) {
                old.builtNs = t.builtNs; old.incomplete = t.incomplete;
                continue;
            }
            if (b.tris > 0) {
                int oldTris = had ? old.tris : 0;
                renderer.putLodTile(t.key, t.tx * CELLS * (1 << t.level), 0, t.tz * CELLS * (1 << t.level), b.verts, b.tris, t.level);
                t.gpu = true;
                if (!had) { tilesOnGpu++; tilesPerLevel[t.level]++; }
                trisOnGpu += b.tris - oldTris;
                ups++;
            }
            tiles.put(t.key, t);
        }
        boolean moved = Math.abs(camX - lastCx) > 6 || Math.abs(camZ - lastCz) > 6 || inner != lastInner || maxDist != lastMax;
        if (!moved && (frame % 30) != 0) return;
        lastCx = camX; lastCz = camZ; lastInner = inner; lastMax = maxDist;
        long now = System.nanoTime();

        List<long[]> want = new ArrayList<>();       // {key, level, tx, tz, dist*16}
        Set<Long> keep = new HashSet<>();
        for (int j = 0; j < LEVELS; j++) {
            int c = 1 << j, S = CELLS * c;
            double lo = j == 0 ? inner : base * (1 << (j - 1));
            double hi = Math.min(base * (1 << j) + 4.0 * c, maxDist);
            if (lo >= maxDist) break;
            int x0 = (int) Math.floor((camX - hi - S) / S), x1 = (int) Math.floor((camX + hi + S) / S);
            int z0 = (int) Math.floor((camZ - hi - S) / S), z1 = (int) Math.floor((camZ + hi + S) / S);
            for (int tx = x0; tx <= x1; tx++) {
                for (int tz = z0; tz <= z1; tz++) {
                    double nx = Math.max(Math.max(tx * (double) S - camX, camX - (tx + 1) * (double) S), 0), nz = Math.max(Math.max(tz * (double) S - camZ, camZ - (tz + 1) * (double) S), 0);
                    double near = Math.hypot(nx, nz);
                    double fx = Math.max(Math.abs(tx * (double) S - camX), Math.abs((tx + 1) * (double) S - camX)), fz = Math.max(Math.abs(tz * (double) S - camZ), Math.abs((tz + 1) * (double) S - camZ));
                    double far = Math.hypot(fx, fz);
                    if (near >= hi + S * 0.5 || far <= lo - S * 0.5) continue;
                    long key = key(j, tx, tz);
                    keep.add(key);
                    if (near < hi && far > lo) {
                        Tile t = tiles.get(key);
                        boolean stale = t != null && t.incomplete && now - t.builtNs > RETRY_NS;
                        if ((t == null || stale) && !inFlight.contains(key)) want.add(new long[]{key, j, tx, tz, (long) (near * 16)});
                    }
                }
            }
        }
        var it = tiles.values().iterator();
        while (it.hasNext()) {
            Tile t = it.next();
            if (!keep.contains(t.key)) {
                if (t.gpu) { renderer.removeLodTile(t.key); trisOnGpu -= t.tris; tilesOnGpu--; tilesPerLevel[t.level]--; }
                it.remove();
            }
        }
        want.sort((p, q) -> Long.compare(p[4], q[4]));
        for (long[] w : want) {
            if (inFlight.size() >= 8) break;
            Tile t = new Tile();
            t.key = w[0]; t.level = (int) w[1]; t.tx = (int) w[2]; t.tz = (int) w[3];
            if (!inFlight.add(t.key)) continue;
            final Tile ft = t;
            final Path dir = regionDir;
            pool.execute(() -> {
                long t0 = System.nanoTime();
                try {
                    Built r = buildTile(ft, dir);
                    done.add(r);
                    tilesBuilt.incrementAndGet();
                    buildNs.addAndGet(System.nanoTime() - t0);
                } catch (Throwable e) {
                    TexelRtMod.LOG.error("TexelRT terrain LOD tile build failed", e);
                    inFlight.remove(ft.key);
                }
            });
        }
    }

    private static long key(int level, int tx, int tz) {
        return ((long) level << 56) | ((long) (tx & 0xFFFFFFF) << 28) | (tz & 0xFFFFFFFL);
    }

    // ------------------------------------------------------------------ chunk source (region files)

    private static CompoundTag readChunk(Path dir, int cx, int cz) throws java.io.IOException {
        Path f = dir.resolve("r." + (cx >> 5) + "." + (cz >> 5) + ".mca");
        if (!Files.exists(f)) return null;
        try (RandomAccessFile raf = new RandomAccessFile(f.toFile(), "r")) {
            if (raf.length() < 8192) return null;
            raf.seek((((cx & 31) + (cz & 31) * 32)) * 4L);
            int off = raf.readInt();
            int sector = off >>> 8, count = off & 255;
            if (sector < 2 || count == 0) return null;
            raf.seek(sector * 4096L);
            int len = raf.readInt();
            int comp = raf.readByte() & 255;
            if (len <= 1 || len > count * 4096 || (comp & 128) != 0) return null;
            byte[] data = new byte[len - 1];
            raf.readFully(data);
            RegionFileVersion v = RegionFileVersion.fromId(comp);
            if (v == null) return null;
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(v.wrap(new ByteArrayInputStream(data))))) {
                return NbtIo.read(in);
            }
        }
    }

    /** s-0666 (#10): in 32 compass directions, how far from the camera the LOD data reaches before the first chunk that is not there. */
    public void coverage(double camX, double camZ, double inner, double maxDist, float[] out) {
        for (int i = 0; i < out.length; i++) {
            double a = i * 2.0 * Math.PI / out.length, dx = Math.cos(a), dz = Math.sin(a), d = inner;
            for (; d < maxDist; d += 32.0) {
                int cx = (int) Math.floor((camX + dx * d) / 16.0), cz = (int) Math.floor((camZ + dz * d) / 16.0);
                if (!chunkCache.containsKey(((long) cx << 32) | (cz & 0xFFFFFFFFL))) break;
            }
            out[i] = (float) Math.min(d, maxDist);
        }
    }

    private Cols chunkCols(Path dir, int cx, int cz, int lc) {
        long k = ((long) cx << 32) | (cz & 0xFFFFFFFFL);
        Cols[] a = chunkCache.get(k);
        if (a != null && a[lc] != null) return a[lc];
        Long mu = missingUntil.get(k);
        long now = System.nanoTime();
        if (mu != null && now - mu < 0) return null;
        Raw raw = null;
        try {
            CompoundTag t = readChunk(dir, cx, cz);
            if (t != null) raw = parse(t);
        } catch (Throwable e) {
            raw = null;
        }
        if (raw == null) { missingUntil.put(k, now + RETRY_NS); return null; }
        chunksRead.incrementAndGet();
        Cols[] built = new Cols[5];
        for (int l = 0; l < 5; l++) built[l] = aggregate(raw, l);
        if (chunkCache.size() > 120_000) chunkCache.clear();
        chunkCache.put(k, built);
        return built[lc];
    }

    private static int avg2(int sum2, int n) { return (int) Math.min(255, Math.round(Math.sqrt(sum2 / (double) n))); }

    private static int major(int cnt, int wet, int ice, int lava) {
        return wet * 2 >= cnt ? MAT_WATER : ice * 2 >= cnt ? MAT_ICE : lava * 2 >= cnt ? MAT_LAVA : 0;
    }

    private static int mix(int a, int b, float t) {
        int r = (int) (((a >> 16) & 255) * (1 - t) + ((b >> 16) & 255) * t), g = (int) (((a >> 8) & 255) * (1 - t) + ((b >> 8) & 255) * t);
        return (r << 16) | (g << 8) | (int) ((a & 255) * (1 - t) + (b & 255) * t);
    }

    private static Cols aggregate(Raw r, int lc) {
        if (lc == 0) {
            int total = 0;
            for (int i = 0; i < 256; i++) total += r.cnt[i] & 255;
            Cols out = new Cols(256, total);
            int p = 0;
            for (int i = 0; i < 256; i++) {
                out.off[i] = p;
                int n = r.cnt[i] & 255;
                int src = i * MAX_SPANS;
                for (int s = 0; s < n; s++) {
                    out.top8[p] = r.top8[src + s];
                    out.bot8[p] = r.bot8[src + s];
                    out.col[p] = r.col[src + s];
                    out.side[p] = r.side[src + s];
                    out.flags[p] = r.flags[src + s];
                    p++;
                }
            }
            out.off[256] = p;
            return out;
        }
        int c = 1 << lc, n = 16 / c;
        if (lc == 1) {
            // 2x2 near LOD: preserve overhangs/canopies present in >= 2 sub-columns plus the aggregated ground surface
            List<short[]> tmpT = new ArrayList<>(n * n * 2);
            int[] counts = new int[n * n];
            int total = 0;
            short[] ohTop = new short[16], ohBot = new short[16];
            int[] ohCol = new int[16], ohSide = new int[16];
            byte[] ohFl = new byte[16];
            for (int cz = 0; cz < n; cz++) {
                for (int cx = 0; cx < n; cx++) {
                    int o = cz * n + cx;
                    int cnt = 0, wet = 0, iced = 0, lava = 0, hs = 0, bs = 0;
                    int r1 = 0, g1 = 0, b1 = 0, r2 = 0, g2 = 0, b2 = 0;
                    int ohN = 0;
                    for (int z = 0; z < 2; z++) {
                        for (int x = 0; x < 2; x++) {
                            int idx = (cz * 2 + z) * 16 + cx * 2 + x;
                            int scnt = r.cnt[idx] & 255;
                            if (scnt == 0) continue;
                            int base = idx * MAX_SPANS;
                            int gs = base + scnt - 1;
                            cnt++;
                            hs += r.top8[gs];
                            bs += r.bot8[gs];
                            byte fl = r.flags[gs];
                            int mat = fl & 3;
                            if ((fl & FLAG_WAT) != 0) wet++;
                            if (mat == MAT_ICE) iced++;
                            if (mat == MAT_LAVA) lava++;
                            int a = r.col[gs], s = r.side[gs];
                            r1 += ((a >> 16) & 255) * ((a >> 16) & 255); g1 += ((a >> 8) & 255) * ((a >> 8) & 255); b1 += (a & 255) * (a & 255);
                            r2 += ((s >> 16) & 255) * ((s >> 16) & 255); g2 += ((s >> 8) & 255) * ((s >> 8) & 255); b2 += (s & 255) * (s & 255);
                            for (int si = 0; si < scnt - 1 && ohN < 16; si++) {
                                ohTop[ohN] = r.top8[base + si];
                                ohBot[ohN] = r.bot8[base + si];
                                ohCol[ohN] = r.col[base + si];
                                ohSide[ohN] = r.side[base + si];
                                ohFl[ohN] = r.flags[base + si];
                                ohN++;
                            }
                        }
                    }
                    if (cnt == 0) continue;
                    short gTop = (short) Math.round(hs / (float) cnt);
                    short gBot = (short) Math.round(bs / (float) cnt);
                    int gMat = major(cnt, wet, iced, lava);
                    byte gFl = (byte) (gMat | (gMat == MAT_WATER ? FLAG_WAT : 0));
                    int gCol = (avg2(r1, cnt) << 16) | (avg2(g1, cnt) << 8) | avg2(b1, cnt);
                    int gSide = (avg2(r2, cnt) << 16) | (avg2(g2, cnt) << 8) | avg2(b2, cnt);

                    // Cluster overhang spans from top to bottom
                    int kept = 0;
                    boolean[] used = new boolean[ohN];
                    while (kept < MAX_SPANS - 1) {
                        int best = -1;
                        for (int k = 0; k < ohN; k++) if (!used[k] && (best < 0 || ohTop[k] > ohTop[best])) best = k;
                        if (best < 0) break;
                        int refT = ohTop[best], refB = ohBot[best];
                        int cN = 0, cTs = 0, cBs = 0, cr1 = 0, cg1 = 0, cb1 = 0, cr2 = 0, cg2 = 0, cb2 = 0, cw = 0, ci = 0, cl = 0;
                        for (int k = 0; k < ohN; k++) {
                            if (used[k]) continue;
                            if (ohTop[k] >= refB - 16 && ohBot[k] <= refT + 16) {
                                used[k] = true;
                                cN++;
                                cTs += ohTop[k];
                                cBs += ohBot[k];
                                int a = ohCol[k], s = ohSide[k], m = ohFl[k] & 3;
                                if ((ohFl[k] & FLAG_WAT) != 0) cw++;
                                if (m == MAT_ICE) ci++;
                                if (m == MAT_LAVA) cl++;
                                cr1 += ((a >> 16) & 255) * ((a >> 16) & 255); cg1 += ((a >> 8) & 255) * ((a >> 8) & 255); cb1 += (a & 255) * (a & 255);
                                cr2 += ((s >> 16) & 255) * ((s >> 16) & 255); cg2 += ((s >> 8) & 255) * ((s >> 8) & 255); cb2 += (s & 255) * (s & 255);
                            }
                        }
                        if (cN >= 2) {
                            short ct = (short) Math.round(cTs / (float) cN);
                            short cb = (short) Math.round(cBs / (float) cN);
                            if (cb > gTop + 4 && ct > cb) {
                                int cm = major(cN, cw, ci, cl);
                                byte cf = (byte) (cm | (cm == MAT_WATER ? FLAG_WAT : 0) | FLAG_AIR_BELOW);
                                tmpT.add(new short[]{ct, cb});
                                tmpT.add(new short[]{(short) o, (short) cf});
                                int cc = (avg2(cr1, cN) << 16) | (avg2(cg1, cN) << 8) | avg2(cb1, cN);
                                int cs = (avg2(cr2, cN) << 16) | (avg2(cg2, cN) << 8) | avg2(cb2, cN);
                                tmpT.add(new short[]{(short) (cc >>> 16), (short) cc, (short) (cs >>> 16), (short) cs});
                                kept++;
                                counts[o]++;
                                total++;
                            }
                        }
                    }
                    // Add ground span last
                    tmpT.add(new short[]{gTop, gBot});
                    tmpT.add(new short[]{(short) o, gFl});
                    tmpT.add(new short[]{(short) (gCol >>> 16), (short) gCol, (short) (gSide >>> 16), (short) gSide});
                    counts[o]++;
                    total++;
                }
            }
            Cols out = new Cols(n * n, total);
            int p = 0, ti = 0;
            for (int o = 0; o < n * n; o++) out.off[o] = (p += (o == 0 ? 0 : counts[o - 1]));
            out.off[n * n] = total;
            for (int k = 0; k < total; k++) {
                short[] tb = tmpT.get(ti++);
                short[] meta = tmpT.get(ti++);
                short[] cs = tmpT.get(ti++);
                out.top8[k] = tb[0];
                out.bot8[k] = tb[1];
                out.flags[k] = (byte) meta[1];
                out.col[k] = ((cs[0] & 0xFFFF) << 16) | (cs[1] & 0xFFFF);
                out.side[k] = ((cs[2] & 0xFFFF) << 16) | (cs[3] & 0xFFFF);
            }
            return out;
        }

        // lc >= 2 (4x4, 8x8, 16x16): single aggregated top surface per cell
        int[] t8 = new int[n * n], b8 = new int[n * n], co = new int[n * n], sd = new int[n * n];
        byte[] fl = new byte[n * n];
        boolean[] valid = new boolean[n * n];
        int total = 0;
        for (int cz = 0; cz < n; cz++) {
            for (int cx = 0; cx < n; cx++) {
                int cnt = 0, wet = 0, iced = 0, lava = 0, hs = 0;
                int r1 = 0, g1 = 0, b1 = 0, r2 = 0, g2 = 0, b2 = 0;
                for (int z = 0; z < c; z++) {
                    for (int x = 0; x < c; x++) {
                        int idx = (cz * c + z) * 16 + cx * c + x;
                        if (r.cnt[idx] == 0) continue;
                        int p = idx * MAX_SPANS;      // top-most surface span
                        cnt++;
                        hs += r.top8[p];
                        byte f = r.flags[p];
                        int m = f & 3;
                        if ((f & FLAG_WAT) != 0) wet++;
                        if (m == MAT_ICE) iced++;
                        if (m == MAT_LAVA) lava++;
                        int a = r.col[p], s = r.side[p];
                        r1 += ((a >> 16) & 255) * ((a >> 16) & 255); g1 += ((a >> 8) & 255) * ((a >> 8) & 255); b1 += (a & 255) * (a & 255);
                        r2 += ((s >> 16) & 255) * ((s >> 16) & 255); g2 += ((s >> 8) & 255) * ((s >> 8) & 255); b2 += (s & 255) * (s & 255);
                    }
                }
                int o = cz * n + cx;
                if (cnt == 0) continue;
                valid[o] = true;
                total++;
                t8[o] = Math.round(hs / (float) cnt);
                b8[o] = t8[o] - 8;
                int m = major(cnt, wet, iced, lava);
                fl[o] = (byte) (m | (m == MAT_WATER ? FLAG_WAT : 0));
                co[o] = (avg2(r1, cnt) << 16) | (avg2(g1, cnt) << 8) | avg2(b1, cnt);
                sd[o] = (avg2(r2, cnt) << 16) | (avg2(g2, cnt) << 8) | avg2(b2, cnt);
            }
        }
        Cols out = new Cols(n * n, total);
        int p = 0;
        for (int o = 0; o < n * n; o++) {
            out.off[o] = p;
            if (valid[o]) {
                out.top8[p] = (short) t8[o];
                out.bot8[p] = (short) b8[o];
                out.col[p] = co[o];
                out.side[p] = sd[o];
                out.flags[p] = fl[o];
                p++;
            }
        }
        out.off[n * n] = p;
        return out;
    }

    // ------------------------------------------------------------------ chunk NBT -> multi-span surface columns

    private Raw parse(CompoundTag t) {
        if (!t.getString("Status").endsWith("full")) return null;
        ListTag secs = t.getList("sections", Tag.TAG_COMPOUND);
        if (secs.isEmpty()) return null;
        int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
        for (int i = 0; i < secs.size(); i++) {
            int y = secs.getCompound(i).getByte("Y");
            minY = Math.min(minY, y);
            maxY = Math.max(maxY, y);
        }
        Sec[] arr = new Sec[maxY - minY + 1];
        for (int i = 0; i < secs.size(); i++) {
            CompoundTag c = secs.getCompound(i);
            Sec s = new Sec();
            CompoundTag bs = c.getCompound("block_states");
            ListTag pal = bs.getList("palette", Tag.TAG_COMPOUND);
            if (pal.isEmpty()) continue;
            s.bi = new BI[pal.size()];
            boolean air = true;
            for (int k = 0; k < pal.size(); k++) {
                s.bi[k] = info(NbtUtils.readBlockState(BuiltInRegistries.BLOCK.asLookup(), pal.getCompound(k)));
                if (s.bi[k].cls != 0) air = false;
            }
            s.allAir = air;
            s.data = bs.contains("data", Tag.TAG_LONG_ARRAY) ? bs.getLongArray("data") : null;
            s.bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(Math.max(1, pal.size() - 1)));
            if (!air) {
                CompoundTag bm = c.getCompound("biomes");
                ListTag bp = bm.getList("palette", Tag.TAG_STRING);
                s.biomeNames = new String[bp.size()];
                for (int k = 0; k < bp.size(); k++) s.biomeNames[k] = bp.getString(k);
                s.bdata = bm.contains("data", Tag.TAG_LONG_ARRAY) ? bm.getLongArray("data") : null;
                s.bbits = bp.size() <= 1 ? 0 : 32 - Integer.numberOfLeadingZeros(bp.size() - 1);
            }
            arr[c.getByte("Y") - minY] = s;
        }
        Raw r = new Raw();
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int idx = z * 16 + x;
                boolean inSolid = false, curThin = false;
                int curTop8 = 0, curBot8 = 0, curTopCol = 0, curSideCol = 0, curMat = 0;
                boolean wet = false;
                int waterY = 0;
                int[] wtint = null;
                int iceY = Integer.MIN_VALUE, iceCol = 0;
                outer:
                for (int si = arr.length - 1; si >= 0; si--) {
                    Sec s = arr[si];
                    int baseY = (minY + si) * 16;
                    if (s == null || s.allAir) {
                        if (inSolid) {
                            r.add(idx, curTop8, curBot8, curTopCol, curSideCol, curMat | FLAG_AIR_BELOW);
                            inSolid = false; curThin = false;
                            if ((r.cnt[idx] & 255) >= MAX_SPANS) break outer;
                        }
                        if (iceY != Integer.MIN_VALUE) {
                            r.add(idx, iceY * 8 + 8, iceY * 8, iceCol, iceCol, MAT_ICE | FLAG_AIR_BELOW);
                            iceY = Integer.MIN_VALUE;
                            if ((r.cnt[idx] & 255) >= MAX_SPANS) break outer;
                        }
                        if (wet) {
                            r.add(idx, waterY * 8 + 8, (baseY + 16) * 8, wtint[2] & 0xFFFFFF, wtint[2] & 0xFFFFFF, MAT_WATER | FLAG_WAT | FLAG_AIR_BELOW);
                            wet = false;
                            if ((r.cnt[idx] & 255) >= MAX_SPANS) break outer;
                        }
                        continue;
                    }
                    for (int yy = 15; yy >= 0; yy--) {
                        BI b = s.bi[Math.min(s.block((yy * 16 + z) * 16 + x), s.bi.length - 1)];
                        int wy = baseY + yy;
                        if (b.cls == 0) {
                            if (inSolid) {
                                r.add(idx, curTop8, curBot8, curTopCol, curSideCol, curMat | FLAG_AIR_BELOW);
                                inSolid = false; curThin = false;
                                if ((r.cnt[idx] & 255) >= MAX_SPANS) break outer;
                            }
                            if (iceY != Integer.MIN_VALUE) {
                                r.add(idx, iceY * 8 + 8, iceY * 8, iceCol, iceCol, MAT_ICE | FLAG_AIR_BELOW);
                                iceY = Integer.MIN_VALUE;
                                if ((r.cnt[idx] & 255) >= MAX_SPANS) break outer;
                            }
                            if (wet) {
                                r.add(idx, waterY * 8 + 8, (wy + 1) * 8, wtint[2] & 0xFFFFFF, wtint[2] & 0xFFFFFF, MAT_WATER | FLAG_WAT | FLAG_AIR_BELOW);
                                wet = false;
                                if ((r.cnt[idx] & 255) >= MAX_SPANS) break outer;
                            }
                            continue;
                        }
                        int[] bt = tint(s.biome(x >> 2, yy >> 2, z >> 2));
                        if (b.mat == MAT_ICE && !wet) {
                            if (inSolid) {
                                r.add(idx, curTop8, curBot8, curTopCol, curSideCol, curMat);
                                inSolid = false; curThin = false;
                                if ((r.cnt[idx] & 255) >= MAX_SPANS) break outer;
                            }
                            if (iceY == Integer.MIN_VALUE) { iceY = wy; iceCol = tinted(b.top, b.topKind, bt); }
                            continue;
                        }
                        if (iceY != Integer.MIN_VALUE) {          // first thing under the ice
                            int under = b.cls == 2 ? mix(0, bt[2], 0.5f) : mix(0, tinted(b.top, b.topKind, bt), 0.75f);
                            int mcol = mix(under, iceCol, 0.65f);
                            r.add(idx, iceY * 8 + 8, wy * 8, mcol, mcol, MAT_ICE);
                            iceY = Integer.MIN_VALUE;
                            break outer;
                        }
                        if (b.cls == 2) {
                            if (inSolid) {
                                r.add(idx, curTop8, curBot8, curTopCol, curSideCol, curMat);
                                inSolid = false; curThin = false;
                                if ((r.cnt[idx] & 255) >= MAX_SPANS) break outer;
                            }
                            if (!wet) { wet = true; waterY = wy; wtint = bt; }
                            continue;
                        }
                        int col = tinted(b.top, b.topKind, bt), side = tinted(b.side, b.sideKind, bt);
                        if (wet) {
                            int depth = waterY - wy;
                            float a = Math.min(0.96f, 0.5f + depth * 0.045f);
                            int wc = wtint[2];
                            int cr = (int) (((col >> 16) & 255) * 0.75f * (1 - a) + ((wc >> 16) & 255) * a);
                            int cg = (int) (((col >> 8) & 255) * 0.75f * (1 - a) + ((wc >> 8) & 255) * a);
                            int cb = (int) ((col & 255) * 0.75f * (1 - a) + (wc & 255) * a);
                            int wcol = (cr << 16) | (cg << 8) | cb;
                            r.add(idx, waterY * 8 + 8, (wy + 1) * 8, wcol, wcol, MAT_WATER | FLAG_WAT);
                            wet = false;
                            break outer;
                        }
                        if (!inSolid) {
                            inSolid = true;
                            curTop8 = wy * 8 + b.top8;
                            curBot8 = wy * 8 + b.bot8;
                            curTopCol = col;
                            curSideCol = side;
                            curMat = b.mat;
                            curThin = b.thinTop;
                        } else {
                            if (curThin) { curSideCol = side; curThin = false; }
                            if (b.top8 < 8 && curBot8 > wy * 8 + b.top8) {
                                r.add(idx, curTop8, curBot8, curTopCol, curSideCol, curMat | FLAG_AIR_BELOW);
                                inSolid = false;
                                if ((r.cnt[idx] & 255) >= MAX_SPANS) break outer;
                                inSolid = true;
                                curTop8 = wy * 8 + b.top8;
                                curBot8 = wy * 8 + b.bot8;
                                curTopCol = col;
                                curSideCol = side;
                                curMat = b.mat;
                                curThin = b.thinTop;
                            } else {
                                curBot8 = wy * 8 + b.bot8;
                            }
                        }
                        if (inSolid && b.bot8 > 0) {
                            r.add(idx, curTop8, curBot8, curTopCol, curSideCol, curMat | FLAG_AIR_BELOW);
                            inSolid = false; curThin = false;
                            if ((r.cnt[idx] & 255) >= MAX_SPANS) break outer;
                        }
                    }
                }
                if (inSolid && (r.cnt[idx] & 255) < MAX_SPANS) {
                    r.add(idx, curTop8, curBot8, curTopCol, curSideCol, curMat);
                }
                if (iceY != Integer.MIN_VALUE && (r.cnt[idx] & 255) < MAX_SPANS) {
                    r.add(idx, iceY * 8 + 8, iceY * 8, iceCol, iceCol, MAT_ICE);
                }
                if (wet && (r.cnt[idx] & 255) < MAX_SPANS) {
                    int wc = wtint[2] & 0xFFFFFF;
                    r.add(idx, waterY * 8 + 8, waterY * 8, wc, wc, MAT_WATER | FLAG_WAT);
                }
            }
        }
        return r;
    }

    private static int tinted(int rgb, int kind, int[] bt) {
        if (kind == 0) return rgb;
        int t = kind == 1 ? bt[0] : kind == 2 ? bt[1] : kind == 3 ? 0x619961 : 0x80a755;
        int r = ((rgb >> 16) & 255) * ((t >> 16) & 255) / 255, g = ((rgb >> 8) & 255) * ((t >> 8) & 255) / 255, b = (rgb & 255) * (t & 255) / 255;
        return (r << 16) | (g << 8) | b;
    }

    private static final int[] DEFAULT_TINT = {0x79c05a, 0x59ae30, 0x3f76e4};

    private int[] tint(String biome) {
        if (biome == null || biomes == null) return DEFAULT_TINT;
        return biomeTint.computeIfAbsent(biome, n -> {
            try {
                Biome b = biomes.get(ResourceLocation.parse(n));
                if (b == null) return DEFAULT_TINT;
                return new int[]{b.getGrassColor(0, 0) & 0xFFFFFF, b.getFoliageColor() & 0xFFFFFF, b.getWaterColor() & 0xFFFFFF};
            } catch (Throwable e) {
                return DEFAULT_TINT;
            }
        });
    }

    private BI info(BlockState st) {
        BI b = blockInfo.get(st);
        if (b == null) { b = computeInfo(st); blockInfo.put(st, b); }
        return b;
    }

    private BI computeInfo(BlockState st) {
        BI b = new BI();
        if (st.isAir()) return b;
        var fs = st.getFluidState();
        if (!fs.isEmpty()) {
            if (fs.is(FluidTags.WATER)) { b.cls = 2; return b; }
            b.cls = 1; b.top = b.side = 0xD9560F; b.mat = MAT_LAVA;
            return b;
        }
        if (st.is(Blocks.SNOW)) {
            int layers = st.hasProperty(SnowLayerBlock.LAYERS) ? st.getValue(SnowLayerBlock.LAYERS) : 1;
            b.cls = 1; b.top = b.side = 0xF0FBFB; b.top8 = layers; b.bot8 = 0; b.thinTop = layers < 8;
            return b;
        }
        if (st.is(Blocks.POWDER_SNOW)) { b.cls = 1; b.top = b.side = 0xF0FBFB; return b; }
        if (st.getBlock() instanceof CarpetBlock) {
            b.cls = 1; b.top8 = 1; b.bot8 = 0; b.thinTop = true;
            sampleModelColors(st, b);
            return b;
        }
        if (st.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty()) return b;
        b.cls = 1;
        if (st.is(Blocks.ICE) || st.is(Blocks.FROSTED_ICE)) b.mat = MAT_ICE;   // packed / blue ice are opaque blocks
        if (st.getBlock() instanceof SlabBlock && st.hasProperty(SlabBlock.TYPE)) {
            SlabType tp = st.getValue(SlabBlock.TYPE);
            if (tp == SlabType.BOTTOM) { b.top8 = 4; b.bot8 = 0; }
            else if (tp == SlabType.TOP) { b.top8 = 8; b.bot8 = 4; }
        } else if (st.is(Blocks.DIRT_PATH) || st.is(Blocks.FARMLAND)) {
            b.top8 = 7; b.bot8 = 0;
        }
        sampleModelColors(st, b);
        return b;
    }

    private static void sampleModelColors(BlockState st, BI b) {
        try {
            BakedModel m = Minecraft.getInstance().getBlockRenderer().getBlockModel(st);
            RandomSource rs = RandomSource.create(42L);
            int[] up = avgQuad(m.getQuads(st, Direction.UP, rs), Direction.UP);
            if (up == null) up = avgQuad(m.getQuads(st, null, rs), Direction.UP);
            int[] sd = avgQuad(m.getQuads(st, Direction.NORTH, rs), Direction.NORTH);
            if (sd == null) sd = avgQuad(m.getQuads(st, null, rs), Direction.NORTH);
            if (up == null) throw new IllegalStateException("no quads");
            if (sd == null) sd = up;
            int kind = kindOf(st);
            b.top = up[0]; b.topKind = up[1] >= 0 ? kind : 0;
            b.side = sd[0]; b.sideKind = sd[1] >= 0 ? kind : 0;
            // s-0704: distant canopies are white too when the winter mod is there
            if (st.is(BlockTags.LEAVES) && net.neoforged.fml.ModList.get().isLoaded("faek_frost")) { b.top = b.side = 0xEDF2FA; b.topKind = b.sideKind = 0; }
        } catch (Throwable e) {
            b.top = b.side = st.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
        }
    }

    private static int kindOf(BlockState st) {
        if (st.is(BlockTags.LEAVES)) {
            if (st.is(Blocks.SPRUCE_LEAVES)) return 3;
            if (st.is(Blocks.BIRCH_LEAVES)) return 4;
            return 2;
        }
        if (st.is(Blocks.VINE) || st.is(Blocks.LILY_PAD)) return 2;
        return 1;
    }

    /** Average colour of the sprite of the first quad facing {@code want} (else the first quad) and its tint index. */
    private static int[] avgQuad(List<BakedQuad> quads, Direction want) {
        if (quads == null || quads.isEmpty()) return null;
        BakedQuad q = quads.get(0);
        for (BakedQuad x : quads) if (x.getDirection() == want) { q = x; break; }
        SpriteContents sc = q.getSprite().contents();
        NativeImage img = sc.getOriginalImage();
        int w = sc.width(), h = sc.height();
        long r = 0, g = 0, bl = 0, n = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int p = img.getPixelRGBA(x, y);       // ABGR
                int a = (p >>> 24) & 255;
                if (a < 40) continue;
                r += (p & 255); g += (p >> 8) & 255; bl += (p >> 16) & 255; n++;
            }
        }
        if (n == 0) return null;
        return new int[]{((int) (r / n) << 16) | ((int) (g / n) << 8) | (int) (bl / n), q.getTintIndex()};
    }

    // ------------------------------------------------------------------ tile mesher

    private static final class CellSpans {
        int cnt;
        boolean missing;
        final float[] top = new float[MAX_SPANS];
        final float[] bot = new float[MAX_SPANS];
        final int[] col = new int[MAX_SPANS];
        final int[] side = new int[MAX_SPANS];
        final byte[] flags = new byte[MAX_SPANS];
    }

    private void sampleSpans(Path dir, int lvl, int gx, int gz, CellSpans o) {
        o.cnt = 0; o.missing = false;
        float yBias = -0.015f * lvl;
        int c = 1 << lvl;
        if (lvl <= 4) {
            int xb = gx * c, zb = gz * c;
            Cols cc = chunkCols(dir, Math.floorDiv(xb, 16), Math.floorDiv(zb, 16), lvl);
            if (cc == null) { o.missing = true; return; }
            int n = 16 / c, i = (((zb & 15) / c) * n) + (xb & 15) / c;
            int p0 = cc.off[i], p1 = cc.off[i + 1];
            int k = 0;
            for (int p = p0; p < p1 && k < MAX_SPANS; p++) {
                byte fl = cc.flags[p];
                boolean wat = (fl & FLAG_WAT) != 0;
                o.top[k] = cc.top8[p] * 0.125f + yBias - (wat ? 0.11f : 0f);
                o.bot[k] = cc.bot8[p] * 0.125f + yBias;
                o.col[k] = cc.col[p];
                o.side[k] = cc.side[p];
                o.flags[k] = fl;
                k++;
            }
            o.cnt = k;
            return;
        }
        int cnt = 0, wet = 0, iced = 0, lava = 0, r1 = 0, g1 = 0, b1 = 0, r2 = 0, g2 = 0, b2 = 0;
        float hs = 0;
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                Cols cc = chunkCols(dir, gx * 2 + dx, gz * 2 + dz, 4);
                if (cc == null || cc.off[1] == cc.off[0]) continue;
                int p = cc.off[0];
                cnt++;
                hs += cc.top8[p] * 0.125f;
                byte fl = cc.flags[p];
                int m = fl & 3;
                if ((fl & FLAG_WAT) != 0) wet++;
                if (m == MAT_ICE) iced++;
                if (m == MAT_LAVA) lava++;
                int a = cc.col[p], s = cc.side[p];
                r1 += ((a >> 16) & 255) * ((a >> 16) & 255); g1 += ((a >> 8) & 255) * ((a >> 8) & 255); b1 += (a & 255) * (a & 255);
                r2 += ((s >> 16) & 255) * ((s >> 16) & 255); g2 += ((s >> 8) & 255) * ((s >> 8) & 255); b2 += (s & 255) * (s & 255);
            }
        }
        if (cnt == 0) { o.missing = true; return; }
        int mat = major(cnt, wet, iced, lava);
        boolean wat = mat == MAT_WATER;
        o.cnt = 1;
        o.top[0] = hs / cnt + yBias - (wat ? 0.11f : 0f);
        o.bot[0] = o.top[0] - 1.0f;
        o.col[0] = (avg2(r1, cnt) << 16) | (avg2(g1, cnt) << 8) | avg2(b1, cnt);
        o.side[0] = (avg2(r2, cnt) << 16) | (avg2(g2, cnt) << 8) | avg2(b2, cnt);
        o.flags[0] = (byte) (mat | (wat ? FLAG_WAT : 0));
    }

    private float sampleGroundTop(Path dir, int lvl, int gx, int gz, CellSpans tmp) {
        sampleSpans(dir, lvl, gx, gz, tmp);
        return tmp.cnt == 0 ? Float.NaN : tmp.top[tmp.cnt - 1];
    }

    private static final class Out {
        ByteBuffer b = ByteBuffer.allocateDirect(1 << 20).order(ByteOrder.LITTLE_ENDIAN);
        int tris;
        private static final int[] ORDER = {0, 1, 2, 0, 2, 3};

        void v(float x, float y, float z, float u, float v, int tint, int pad) {
            if (b.remaining() < 32) {
                ByteBuffer n = ByteBuffer.allocateDirect(b.capacity() * 2).order(ByteOrder.LITTLE_ENDIAN);
                b.flip();
                n.put(b);
                b = n;
            }
            b.putFloat(x).putFloat(y).putFloat(z).putFloat(u).putFloat(v).putInt(0xFF000000 | tint).putInt((pad >>> 8) == MAT_LAVA ? INFO_FLAT | 15 : INFO_FLAT).putInt(pad);
        }

        void quad(float[] p, float u, float v, int tint, int pad) {
            for (int k : ORDER) v(p[k * 3], p[k * 3 + 1], p[k * 3 + 2], u, v, tint, pad);
            tris += 2;
        }
    }

    private static int quant(int col, int mat) {
        return (((col >> 19) & 31) << 10) | (((col >> 11) & 31) << 5) | ((col >> 3) & 31) | (mat << 15);
    }

    private static void emitSkirt(Out o, float[] q, int dx, int dz, int i, int j, int c, float yb, float yt, int sideCol, int pad) {
        if (yt <= yb + 0.01f) return;
        float xa = (i - 1) * c, xb = i * c, za = (j - 1) * c, zb = j * c;
        float cu = (i - 0.5f) * c, cv = (j - 0.5f) * c;
        if (dx > 0) { q[0] = xb; q[1] = yb; q[2] = za; q[3] = xb; q[4] = yb; q[5] = zb; q[6] = xb; q[7] = yt; q[8] = zb; q[9] = xb; q[10] = yt; q[11] = za; }
        else if (dx < 0) { q[0] = xa; q[1] = yb; q[2] = za; q[3] = xa; q[4] = yb; q[5] = zb; q[6] = xa; q[7] = yt; q[8] = zb; q[9] = xa; q[10] = yt; q[11] = za; }
        else if (dz > 0) { q[0] = xa; q[1] = yb; q[2] = zb; q[3] = xb; q[4] = yb; q[5] = zb; q[6] = xb; q[7] = yt; q[8] = zb; q[9] = xa; q[10] = yt; q[11] = zb; }
        else { q[0] = xa; q[1] = yb; q[2] = za; q[3] = xb; q[4] = yb; q[5] = za; q[6] = xb; q[7] = yt; q[8] = za; q[9] = xa; q[10] = yt; q[11] = za; }
        o.quad(q, cu, cv, sideCol, pad);
    }

    private Built buildTile(Tile t, Path dir) {
        final int lvl = t.level, c = 1 << lvl;
        final int gx0 = t.tx * CELLS, gz0 = t.tz * CELLS;
        final int W = CELLS + 2;
        CellSpans[] cells = new CellSpans[W * W];
        int missing = 0, valid = 0;
        for (int j = 0; j < W; j++) {
            for (int i = 0; i < W; i++) {
                int k = j * W + i;
                CellSpans cs = new CellSpans();
                sampleSpans(dir, lvl, gx0 + i - 1, gz0 + j - 1, cs);
                cells[k] = cs;
                boolean inner = i >= 1 && i <= CELLS && j >= 1 && j <= CELLS;
                if (inner && cs.missing) missing++;
                if (inner && cs.cnt > 0) valid++;
            }
        }
        Built out = new Built();
        out.tile = t;
        t.builtNs = System.nanoTime();
        t.incomplete = missing > 0;
        out.incomplete = t.incomplete;
        if (valid == 0) { t.tris = 0; out.tris = 0; return out; }
        Out o = new Out();
        float[] q = new float[12];

        // 1. Top quads (with greedy X-run merging per span slot)
        for (int j = 1; j <= CELLS; j++) {
            for (int s = 0; s < MAX_SPANS; s++) {
                int i = 1;
                while (i <= CELLS) {
                    CellSpans cs = cells[j * W + i];
                    if (s >= cs.cnt) { i++; continue; }
                    int mat = cs.flags[s] & 3;
                    int qc = quant(cs.col[s], mat);
                    float y = cs.top[s];
                    int run = 1;
                    while (i + run <= CELLS && run < 8) {
                        if (lvl <= 4 && (((i - 1 + run) * c) & 15) == 0) break;
                        CellSpans cs2 = cells[j * W + i + run];
                        if (s >= cs2.cnt || cs2.top[s] != y || quant(cs2.col[s], cs2.flags[s] & 3) != qc) break;
                        run++;
                    }
                    float x0 = (i - 1) * c, x1 = (i - 1 + run) * c, z0 = (j - 1) * c, z1 = j * c;
                    float cu = (x0 + x1) * 0.5f, cv = (z0 + z1) * 0.5f;
                    q[0] = x0; q[1] = y; q[2] = z0; q[3] = x1; q[4] = y; q[5] = z0; q[6] = x1; q[7] = y; q[8] = z1; q[9] = x0; q[10] = y; q[11] = z1;
                    o.quad(q, cu, cv, cs.col[s], lvl | (mat << 8));
                    i += run;
                }
            }
        }

        // 2. Bottom quads for overhang spans (air below)
        for (int j = 1; j <= CELLS; j++) {
            for (int i = 1; i <= CELLS; i++) {
                CellSpans cs = cells[j * W + i];
                float x0 = (i - 1) * c, x1 = i * c, z0 = (j - 1) * c, z1 = j * c;
                float cu = (x0 + x1) * 0.5f, cv = (z0 + z1) * 0.5f;
                for (int s = 0; s < cs.cnt; s++) {
                    if ((cs.flags[s] & FLAG_AIR_BELOW) == 0) continue;
                    int mat = cs.flags[s] & 3;
                    float yb = cs.bot[s];
                    q[0] = x0; q[1] = yb; q[2] = z0; q[3] = x1; q[4] = yb; q[5] = z0; q[6] = x1; q[7] = yb; q[8] = z1; q[9] = x0; q[10] = yb; q[11] = z1;
                    o.quad(q, cu, cv, cs.side[s], lvl | (mat << 8));
                }
            }
        }

        // 3. Interval-subtracted side skirts
        final int[] dx = {1, -1, 0, 0}, dz = {0, 0, 1, -1};
        CellSpans tmp = new CellSpans();
        for (int j = 1; j <= CELLS; j++) {
            for (int i = 1; i <= CELLS; i++) {
                CellSpans cs = cells[j * W + i];
                if (cs.cnt == 0) continue;
                for (int s = 0; s < cs.cnt; s++) {
                    int mat = cs.flags[s] & 3;
                    if (mat == MAT_WATER) continue;
                    boolean airBelow = (cs.flags[s] & FLAG_AIR_BELOW) != 0;
                    float sTop = cs.top[s];
                    int pad = lvl | (mat << 8);
                    for (int d = 0; d < 4; d++) {
                        CellSpans nb = cells[(j + dz[d]) * W + i + dx[d]];
                        if (nb.cnt == 0) {
                            if (airBelow) emitSkirt(o, q, dx[d], dz[d], i, j, c, cs.bot[s], sTop, cs.side[s], pad);
                            continue;
                        }
                        float sBot;
                        if (airBelow) {
                            sBot = cs.bot[s];
                        } else {
                            sBot = nb.top[nb.cnt - 1];
                            boolean border = (i + dx[d] < 1 || i + dx[d] > CELLS || j + dz[d] < 1 || j + dz[d] > CELLS);
                            if (border) {
                                int bxb = dx[d] > 0 ? (gx0 + i) * c : dx[d] < 0 ? (gx0 + i - 1) * c - 1 : (gx0 + i - 1) * c + c / 2;
                                int bzb = dz[d] > 0 ? (gz0 + j) * c : dz[d] < 0 ? (gz0 + j - 1) * c - 1 : (gz0 + j - 1) * c + c / 2;
                                if (lvl < LEVELS - 1) {
                                    float nt = sampleGroundTop(dir, lvl + 1, Math.floorDiv(bxb, c * 2), Math.floorDiv(bzb, c * 2), tmp);
                                    if (!Float.isNaN(nt)) sBot = Math.min(sBot, nt);
                                }
                                if (lvl > 0) {
                                    float nt = sampleGroundTop(dir, lvl - 1, Math.floorDiv(bxb, c / 2), Math.floorDiv(bzb, c / 2), tmp);
                                    if (!Float.isNaN(nt)) sBot = Math.min(sBot, nt);
                                }
                            }
                        }
                        if (sTop <= sBot + 0.01f) continue;
                        float curTop = sTop;
                        for (int ts = 0; ts < nb.cnt; ts++) {
                            float tTop = nb.top[ts];
                            boolean tAir = (nb.flags[ts] & FLAG_AIR_BELOW) != 0;
                            float tBot = tAir ? nb.bot[ts] : -1e5f;
                            if (tTop <= sBot + 0.01f) break;
                            if (tBot >= curTop - 0.01f) continue;
                            if (curTop > tTop + 0.01f) {
                                emitSkirt(o, q, dx[d], dz[d], i, j, c, Math.max(sBot, tTop), curTop, cs.side[s], pad);
                            }
                            curTop = Math.min(curTop, tBot);
                            if (curTop <= sBot + 0.01f) break;
                        }
                        if (curTop > sBot + 0.01f) {
                            emitSkirt(o, q, dx[d], dz[d], i, j, c, sBot, curTop, cs.side[s], pad);
                        }
                    }
                }
            }
        }
        o.b.flip();
        int hs = 1;
        java.nio.IntBuffer ib = o.b.asIntBuffer();
        for (int i = 0; i < ib.limit(); i++) hs = hs * 31 + ib.get(i);
        t.hash = hs;
        out.verts = o.b;
        out.tris = o.tris;
        t.tris = o.tris;
        return out;
    }
}
