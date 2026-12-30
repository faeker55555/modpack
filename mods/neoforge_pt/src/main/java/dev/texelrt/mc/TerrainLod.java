package dev.texelrt.mc;

import com.mojang.blaze3d.platform.NativeImage;
import dev.texelrt.TexelRtMod;
import dev.texelrt.vk.RtRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.resources.model.BakedModel;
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
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.client.server.IntegratedServer;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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
 * Terrain LOD (s-0459): draws terrain far beyond what Minecraft has loaded, up to 256 chunks, inside the path tracer.
 *
 * <p>Clean-room design (nothing copied from Voxy or any other LOD mod):
 * <ul>
 * <li><b>Source.</b> The saved region files of the integrated server ({@code region/r.X.Z.mca}) are read directly (read-only, a fresh file handle
 *   per chunk, own tiny anvil reader) and each chunk is reduced to a surface column map: top block colour (block model sprite average x biome tint),
 *   side colour, height and water (water colour blended with the sea floor by depth). Chunks the server never generated simply stay empty and are
 *   retried every 20 s, so exploring fills the horizon in.</li>
 * <li><b>Hierarchy.</b> Level j draws cells of 2^j blocks (1 .. 32). Level j owns the distance ring [base*2^(j-1), base*2^j) around the camera (level 0 starts
 *   where the real, vanilla-loaded sections end). A tile = 32x32 cells of one level; tile contents depend only on (level, tx, tz), never on the camera,
 *   so tiles are built once on worker threads and the camera only decides which tiles are resident.</li>
 * <li><b>Geometry.</b> Height-field columns: one top quad per run of equal cells plus vertical skirts down to the lower neighbour (also towards the
 *   other LOD levels, so rings do not crack). Triangles use the section vertex layout with {@code INFO_FLAT}: the tint is the albedo, u/v carry the
 *   cell centre (tile local x/z) and pad the level; the shaders hide a cell outside its ring (see candidateSolidX) and light a flat cell on a grid
 *   that grows with the distance (snapTexelLod), so far terrain costs about one cache texel per few pixels.</li>
 * </ul>
 */
public final class TerrainLod {
    public static final int LEVELS = 6;           // cell size 1, 2, 4, 8, 16, 32 blocks
    public static final int CELLS = 32;           // cells per tile side
    private static final int INFO_FLAT = 0x8000;
    private static final long RETRY_NS = 20_000_000_000L;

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

    /** Surface columns of one chunk at cell size 2^lc: height (top face y), colour | water << 24, side colour. */
    private static final class Cols {
        final short[] top;
        final int[] col;
        final int[] side;
        Cols(int n) { top = new short[n]; col = new int[n]; side = new int[n]; }
    }

    private static final class Raw {
        final short[] top = new short[256];
        final int[] col = new int[256];
        final int[] side = new int[256];
        final boolean[] wat = new boolean[256];
        final byte[] mat = new byte[256];        // s-0576: MAT_*
    }

    /** s-0576: LOD surface material (column colour bits 24.., vertex pad bits 8..). */
    private static final int MAT_WATER = 1, MAT_ICE = 2, MAT_LAVA = 3;

    /** Per block state: 0 = see-through, 1 = solid surface, 2 = water. */
    private static final class BI {
        int cls;
        int mat;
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
            tilesOnGpu, java.util.Arrays.toString(tilesPerLevel), trisOnGpu, chunksRead.get(), chunkCache.size(), tilesBuilt.get(),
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
        java.util.Arrays.fill(tilesPerLevel, 0);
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
        // upload finished tiles (the BLAS build waits for the GPU, so only a few per frame)
        int ups = 0;
        Built b;
        while (ups < 2 && (b = done.poll()) != null) {
            Tile t = b.tile;
            inFlight.remove(t.key);
            Tile old = tiles.get(t.key);
            boolean had = old != null && old.gpu;
            if (had && b.tris == 0) { renderer.removeLodTile(old.key); trisOnGpu -= old.tris; tilesOnGpu--; tilesPerLevel[old.level]--; had = false; }
            if (b.tris > 0 && had && old.hash == t.hash && old.tris == b.tris) {      // retry found nothing new: keep the resident tile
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
        Cols cols = aggregate(raw, lc);
        if (chunkCache.size() > 120_000) chunkCache.clear();
        chunkCache.compute(k, (kk, old) -> { Cols[] n = old != null ? old : new Cols[5]; n[lc] = cols; return n; });
        return cols;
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
        int c = 1 << lc, n = 16 / c;
        Cols out = new Cols(n * n);
        for (int cz = 0; cz < n; cz++) {
            for (int cx = 0; cx < n; cx++) {
                int cnt = 0, wet = 0, iced = 0, lava = 0, hs = 0;
                int r1 = 0, g1 = 0, b1 = 0, r2 = 0, g2 = 0, b2 = 0;
                for (int z = 0; z < c; z++) {
                    for (int x = 0; x < c; x++) {
                        int i = (cz * c + z) * 16 + cx * c + x;
                        if (r.top[i] == Short.MIN_VALUE) continue;
                        cnt++;
                        hs += r.top[i];
                        if (r.wat[i]) wet++;
                        if (r.mat[i] == MAT_ICE) iced++;
                        if (r.mat[i] == MAT_LAVA) lava++;
                        int a = r.col[i], s = r.side[i];
                        r1 += ((a >> 16) & 255) * ((a >> 16) & 255); g1 += ((a >> 8) & 255) * ((a >> 8) & 255); b1 += (a & 255) * (a & 255);
                        r2 += ((s >> 16) & 255) * ((s >> 16) & 255); g2 += ((s >> 8) & 255) * ((s >> 8) & 255); b2 += (s & 255) * (s & 255);
                    }
                }
                int o = cz * n + cx;
                if (cnt == 0) { out.top[o] = Short.MIN_VALUE; continue; }
                out.top[o] = (short) Math.round(hs / (float) cnt);
                out.col[o] = (avg2(r1, cnt) << 16) | (avg2(g1, cnt) << 8) | avg2(b1, cnt) | (major(cnt, wet, iced, lava) << 24);
                out.side[o] = (avg2(r2, cnt) << 16) | (avg2(g2, cnt) << 8) | avg2(b2, cnt);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ chunk NBT -> surface columns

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
                r.top[idx] = Short.MIN_VALUE;
                boolean wet = false;
                int waterY = 0;
                int[] wtint = null;
                int iceY = Integer.MIN_VALUE, iceCol = 0;
                outer:
                for (int si = arr.length - 1; si >= 0; si--) {
                    Sec s = arr[si];
                    if (s == null || s.allAir) continue;
                    int baseY = (minY + si) * 16;
                    for (int yy = 15; yy >= 0; yy--) {
                        BI b = s.bi[Math.min(s.block((yy * 16 + z) * 16 + x), s.bi.length - 1)];
                        if (b.cls == 0) continue;
                        int[] bt = tint(s.biome(x >> 2, yy >> 2, z >> 2));
                        if (b.mat == MAT_ICE && !wet) {
                            if (iceY == Integer.MIN_VALUE) { iceY = baseY + yy; iceCol = tinted(b.top, b.topKind, bt); }
                            continue;
                        }
                        if (iceY != Integer.MIN_VALUE) {          // first thing under the ice
                            int under = b.cls == 2 ? mix(0, bt[2], 0.5f) : mix(0, tinted(b.top, b.topKind, bt), 0.75f);
                            iceColumn(r, idx, iceY, mix(under, iceCol, 0.65f));
                            break outer;
                        }
                        if (b.cls == 2) {
                            if (!wet) { wet = true; waterY = baseY + yy; wtint = bt; }
                            continue;
                        }
                        int wy = baseY + yy;
                        int col = tinted(b.top, b.topKind, bt), side = tinted(b.side, b.sideKind, bt);
                        if (!wet) {
                            r.mat[idx] = (byte) b.mat;
                            r.top[idx] = (short) (wy + 1);
                            r.col[idx] = col;
                            r.side[idx] = side;
                        } else {
                            int depth = waterY - wy;
                            float a = Math.min(0.96f, 0.5f + depth * 0.045f);
                            int wc = wtint[2];
                            int cr = (int) (((col >> 16) & 255) * 0.75f * (1 - a) + ((wc >> 16) & 255) * a);
                            int cg = (int) (((col >> 8) & 255) * 0.75f * (1 - a) + ((wc >> 8) & 255) * a);
                            int cb = (int) ((col & 255) * 0.75f * (1 - a) + (wc & 255) * a);
                            r.top[idx] = (short) (waterY + 1);
                            r.col[idx] = (cr << 16) | (cg << 8) | cb;
                            r.side[idx] = r.col[idx];
                            r.wat[idx] = true;
                        }
                        break outer;
                    }
                }
                if (iceY != Integer.MIN_VALUE && r.top[idx] == Short.MIN_VALUE) iceColumn(r, idx, iceY, iceCol);
                if (wet && r.top[idx] == Short.MIN_VALUE) {      // water above the void
                    r.top[idx] = (short) (waterY + 1);
                    r.col[idx] = r.side[idx] = wtint[2] & 0xFFFFFF;
                    r.wat[idx] = true;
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

    private static void iceColumn(Raw r, int idx, int y, int col) {
        r.top[idx] = (short) (y + 1);
        r.col[idx] = r.side[idx] = col;
        r.mat[idx] = MAT_ICE;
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
        if (st.is(Blocks.SNOW) || st.is(Blocks.POWDER_SNOW)) { b.cls = 1; b.top = b.side = 0xF0FBFB; return b; }
        if (st.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty()) return b;
        b.cls = 1;
        if (st.is(Blocks.ICE) || st.is(Blocks.FROSTED_ICE)) b.mat = MAT_ICE;   // packed / blue ice are opaque blocks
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
        } catch (Throwable e) {
            b.top = b.side = st.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
        }
        return b;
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

    private static final class Smp {
        float top = Float.NaN;
        int col, side;
        boolean wat, missing;
        int mat;
    }

    private void sample(Path dir, int lvl, int gx, int gz, Smp o) {
        o.top = Float.NaN; o.missing = false; o.wat = false;
        int c = 1 << lvl;
        if (lvl <= 4) {
            int xb = gx * c, zb = gz * c;
            Cols cc = chunkCols(dir, Math.floorDiv(xb, 16), Math.floorDiv(zb, 16), lvl);
            if (cc == null) { o.missing = true; return; }
            int n = 16 / c, i = (((zb & 15) / c) * n) + (xb & 15) / c;
            if (cc.top[i] == Short.MIN_VALUE) return;
            o.mat = cc.col[i] >>> 24;
            o.wat = o.mat == MAT_WATER;
            o.top = cc.top[i] - (o.wat ? 0.11f : 0f);
            o.col = cc.col[i] & 0xFFFFFF;
            o.side = cc.side[i];
            return;
        }
        int cnt = 0, wet = 0, iced = 0, lava = 0, r1 = 0, g1 = 0, b1 = 0, r2 = 0, g2 = 0, b2 = 0;
        float hs = 0;
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                Cols cc = chunkCols(dir, gx * 2 + dx, gz * 2 + dz, 4);
                if (cc == null || cc.top[0] == Short.MIN_VALUE) continue;
                cnt++;
                hs += cc.top[0];
                int m = cc.col[0] >>> 24;
                if (m == MAT_WATER) wet++;
                if (m == MAT_ICE) iced++;
                if (m == MAT_LAVA) lava++;
                int a = cc.col[0], s = cc.side[0];
                r1 += ((a >> 16) & 255) * ((a >> 16) & 255); g1 += ((a >> 8) & 255) * ((a >> 8) & 255); b1 += (a & 255) * (a & 255);
                r2 += ((s >> 16) & 255) * ((s >> 16) & 255); g2 += ((s >> 8) & 255) * ((s >> 8) & 255); b2 += (s & 255) * (s & 255);
            }
        }
        if (cnt == 0) { o.missing = true; return; }
        o.mat = major(cnt, wet, iced, lava);
        o.wat = o.mat == MAT_WATER;
        o.top = hs / cnt - (o.wat ? 0.11f : 0f);
        o.col = (avg2(r1, cnt) << 16) | (avg2(g1, cnt) << 8) | avg2(b1, cnt);
        o.side = (avg2(r2, cnt) << 16) | (avg2(g2, cnt) << 8) | avg2(b2, cnt);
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
            b.putFloat(x).putFloat(y).putFloat(z).putFloat(u).putFloat(v).putInt(0xFF000000 | tint).putInt(pad >>> 8 == MAT_LAVA ? INFO_FLAT | 15 : INFO_FLAT).putInt(pad);      // lava glows
        }

        void quad(float[] p, float u, float v, int tint, int pad) {
            for (int k : ORDER) v(p[k * 3], p[k * 3 + 1], p[k * 3 + 2], u, v, tint, pad);
            tris += 2;
        }
    }

    private static int quant(int col, int mat) {
        return (((col >> 19) & 31) << 10) | (((col >> 11) & 31) << 5) | ((col >> 3) & 31) | (mat << 15);
    }

    private Built buildTile(Tile t, Path dir) {
        final int lvl = t.level, c = 1 << lvl;
        final int gx0 = t.tx * CELLS, gz0 = t.tz * CELLS;
        final int W = CELLS + 2;
        float[] ty = new float[W * W];
        int[] col = new int[W * W], sc = new int[W * W];
        int[] mat = new int[W * W];
        Smp s = new Smp();
        int missing = 0, valid = 0;
        for (int j = 0; j < W; j++) {
            for (int i = 0; i < W; i++) {
                int k = j * W + i;
                sample(dir, lvl, gx0 + i - 1, gz0 + j - 1, s);
                ty[k] = s.top; col[k] = s.col; sc[k] = s.side; mat[k] = s.mat;
                boolean inner = i >= 1 && i <= CELLS && j >= 1 && j <= CELLS;
                if (inner && s.missing) missing++;
                if (inner && !Float.isNaN(s.top)) valid++;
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
        Smp s2 = new Smp();
        for (int j = 1; j <= CELLS; j++) {
            int i = 1;
            while (i <= CELLS) {
                int k = j * W + i;
                if (Float.isNaN(ty[k])) { i++; continue; }
                int qc = quant(col[k], mat[k]);
                int run = 1;
                while (i + run <= CELLS && run < 8) {
                    int k2 = k + run;
                    if (Float.isNaN(ty[k2]) || ty[k2] != ty[k] || quant(col[k2], mat[k2]) != qc) break;
                    run++;
                }
                float x0 = (i - 1) * c, x1 = (i - 1 + run) * c, z0 = (j - 1) * c, z1 = j * c;
                float cu = (x0 + x1) * 0.5f, cv = (z0 + z1) * 0.5f, y = ty[k];
                q[0] = x0; q[1] = y; q[2] = z0; q[3] = x1; q[4] = y; q[5] = z0; q[6] = x1; q[7] = y; q[8] = z1; q[9] = x0; q[10] = y; q[11] = z1;
                o.quad(q, cu, cv, col[k], lvl | mat[k] << 8);
                i += run;
            }
        }
        // skirts down to the lower neighbour (at this level and, on tile borders, the neighbouring levels)
        final int[] dx = {1, -1, 0, 0}, dz = {0, 0, 1, -1};
        for (int j = 1; j <= CELLS; j++) {
            for (int i = 1; i <= CELLS; i++) {
                int k = j * W + i;
                if (Float.isNaN(ty[k]) || mat[k] == MAT_WATER) continue;
                float cu = (i - 0.5f) * c, cv = (j - 0.5f) * c;
                for (int d = 0; d < 4; d++) {
                    int k2 = (j + dz[d]) * W + i + dx[d];
                    float nt = ty[k2];
                    boolean border = (i + dx[d] < 1 || i + dx[d] > CELLS || j + dz[d] < 1 || j + dz[d] > CELLS);
                    if (border && !Float.isNaN(nt)) {
                        int bxb = dx[d] > 0 ? (gx0 + i) * c : dx[d] < 0 ? (gx0 + i - 1) * c - 1 : (gx0 + i - 1) * c + c / 2;
                        int bzb = dz[d] > 0 ? (gz0 + j) * c : dz[d] < 0 ? (gz0 + j - 1) * c - 1 : (gz0 + j - 1) * c + c / 2;
                        if (lvl < LEVELS - 1) {
                            sample(dir, lvl + 1, Math.floorDiv(bxb, c * 2), Math.floorDiv(bzb, c * 2), s2);
                            if (!Float.isNaN(s2.top)) nt = Math.min(nt, s2.top);
                        }
                        if (lvl > 0) {
                            sample(dir, lvl - 1, Math.floorDiv(bxb, c / 2), Math.floorDiv(bzb, c / 2), s2);
                            if (!Float.isNaN(s2.top)) nt = Math.min(nt, s2.top);
                        }
                    }
                    if (Float.isNaN(nt) || ty[k] <= nt + 0.01f) continue;
                    float xa = (i - 1) * c, xb = i * c, za = (j - 1) * c, zb = j * c, yt = ty[k];
                    if (dx[d] > 0) { q[0] = xb; q[1] = nt; q[2] = za; q[3] = xb; q[4] = nt; q[5] = zb; q[6] = xb; q[7] = yt; q[8] = zb; q[9] = xb; q[10] = yt; q[11] = za; }
                    else if (dx[d] < 0) { q[0] = xa; q[1] = nt; q[2] = za; q[3] = xa; q[4] = nt; q[5] = zb; q[6] = xa; q[7] = yt; q[8] = zb; q[9] = xa; q[10] = yt; q[11] = za; }
                    else if (dz[d] > 0) { q[0] = xa; q[1] = nt; q[2] = zb; q[3] = xb; q[4] = nt; q[5] = zb; q[6] = xb; q[7] = yt; q[8] = zb; q[9] = xa; q[10] = yt; q[11] = zb; }
                    else { q[0] = xa; q[1] = nt; q[2] = za; q[3] = xb; q[4] = nt; q[5] = za; q[6] = xb; q[7] = yt; q[8] = za; q[9] = xa; q[10] = yt; q[11] = za; }
                    o.quad(q, cu, cv, sc[k], lvl | mat[k] << 8);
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
