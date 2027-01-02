package dev.texelrt.geom;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Client for the Rust helper process (texelrt-geom). See rust/src/main.rs for the wire protocol.
 * Section meshing/packing/BVH building runs in the helper on its own thread pool; this class only
 * frames requests and demultiplexes replies on a reader thread, so the game thread never blocks.
 */
public final class GeometryService implements AutoCloseable {
    public static final int VERTEX_SIZE = 32;
    public static final int INFO_CUTOUT = 0x100;
    /** Water surface: stored in the cutout class, but only visible to the dedicated water ray (see common.glsl). */
    public static final int INFO_WATER = 0x200;
    /** Dynamic entity triangle (shaded directly, never in the texel cache). */
    public static final int INFO_ENTITY = 0x400;
    /** The triangle's uv addresses the runtime entity atlas instead of the block atlas. */
    public static final int INFO_ENTATLAS = 0x800;
    /** Translucent render layer (stained glass, ice, slime ...): stored in the cutout class; with the glass flag only the dedicated translucent ray sees texels below the solid-alpha limit. */
    public static final int INFO_GLASS = 0x1000;
    /** s-0372: block-model quad that is back-face culled like vanilla (leaves): closest-hit rays ignore it when they hit it from behind. */
    public static final int INFO_ONESIDED = 0x2000;
    /** s-0375: the quad's sprite has a labPBR emission map (_s alpha 1..254): only the map's texels emit, the block light level no longer lights the whole quad. */
    public static final int INFO_EMAP = 0x4000;
    /** s-0565: cutout-layer glass (clear glass, panes): the see-through texels are refracting glass surfaces (common.glsl). */
    public static final int INFO_CLEAR = 0x10;
    /** s-0565: translucent ice: lower index of refraction and a frosted surface. */
    public static final int INFO_ICE = 0x20;
    /** s-0565: the first-person player's own body: visible to mirror rays only. */
    public static final int INFO_SELF = 0x40;
    /** s-0703 (#22): cutout-layer face of a block that has a body (grass block, snow variants): alpha tested, but NOT a thin sheet for subsurface scattering. */
    public static final int INFO_BODY = 0x100000;
    /** s-0704: a leaf block (goes white in the snow) and an ice block (structure inside, drifts on top). */
    public static final int INFO_LEAVES = 0x200000, INFO_ICEBLOCK = 0x400000;

    public record Meshed(int job, int sx, int sy, int sz, int nOpaque, int nCutout, int bvhNodes, int bvhDepth,
                         float[] bmin, float[] bmax, int micros, int degenerate, int duplicate, ByteBuffer verts) {}

    public record CastResult(float[] t, int[] tri) {}

    private final Process process;
    private final DataOutputStream out;
    private final AtomicInteger jobs = new AtomicInteger(1);
    private final ConcurrentLinkedQueue<Meshed> meshed = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<int[]> forgets = new ConcurrentLinkedQueue<>();
    private final Map<Integer, CompletableFuture<CastResult>> casts = new ConcurrentHashMap<>();
    private final CompletableFuture<int[]> pong = new CompletableFuture<>();
    private final Consumer<String> log;
    public volatile int helperThreads;
    public volatile int helperVersion;

    private GeometryService(Process p, Consumer<String> log) {
        this.process = p;
        this.log = log;
        this.out = new DataOutputStream(new BufferedOutputStream(p.getOutputStream(), 1 << 16));
        Thread r = new Thread(this::readLoop, "texelrt-geom-reader");
        r.setDaemon(true);
        r.start();
        Thread e = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getErrorStream()))) {
                String line;
                while ((line = br.readLine()) != null) log.accept("[geom] " + line);
            } catch (IOException ignored) {
            }
        }, "texelrt-geom-stderr");
        e.setDaemon(true);
        e.start();
    }

    /** Starts the helper and performs a PING handshake. */
    public static GeometryService start(Path exe, Consumer<String> log) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(exe.toAbsolutePath().toString());
        pb.redirectErrorStream(false);
        GeometryService s = new GeometryService(pb.start(), log);
        s.send(5, new byte[0]);
        try {
            int[] pong = s.pong.get(5, TimeUnit.SECONDS);
            s.helperVersion = pong[0];
            s.helperThreads = pong[1];
        } catch (Exception ex) {
            s.close();
            throw new IOException("geometry helper did not answer PING", ex);
        }
        return s;
    }

    /** Extracts the bundled helper binary (if present in the jar) into {@code dir} and returns its path. */
    public static Path extractBundled(Path dir) throws IOException {
        String res = "/texelrt/native/linux-x86_64/texelrt-geom";
        try (InputStream in = GeometryService.class.getResourceAsStream(res)) {
            if (in == null) return null;
            Files.createDirectories(dir);
            Path target = dir.resolve("texelrt-geom");
            byte[] bytes = in.readAllBytes();
            if (!Files.exists(target) || Files.size(target) != bytes.length || !java.util.Arrays.equals(Files.readAllBytes(target), bytes)) {
                Path tmp = dir.resolve("texelrt-geom.tmp");
                Files.write(tmp, bytes);
                tmp.toFile().setExecutable(true);
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            target.toFile().setExecutable(true);
            return target;
        }
    }

    /** Submits a section. {@code verts} = nVerts*32 bytes of triangle-list vertices. Returns the job id. */
    public int submitMesh(int sx, int sy, int sz, ByteBuffer verts, int nVerts) {
        int job = nextJob();
        submitMesh(job, sx, sy, sz, verts, nVerts);
        return job;
    }

    /** Reserves a job id, so a caller can announce the job before its reply can possibly arrive (any thread). */
    public int nextJob() { return jobs.getAndIncrement(); }

    public void submitMesh(int job, int sx, int sy, int sz, ByteBuffer verts, int nVerts) {
        ByteBuffer b = ByteBuffer.allocate(20 + nVerts * VERTEX_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(sx).putInt(sy).putInt(sz).putInt(job).putInt(nVerts);
        ByteBuffer src = verts.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        src.position(0).limit(nVerts * VERTEX_SIZE);
        b.put(src);
        int[] f;
        while ((f = forgets.poll()) != null) {
            ByteBuffer g = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
            g.putInt(f[0]).putInt(f[1]).putInt(f[2]);
            send(7, g.array());
        }
        send(1, b.array());
    }

    public Meshed pollMeshed() { return meshed.poll(); }

    public Meshed awaitMeshed(int job, long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        java.util.List<Meshed> stash = new java.util.ArrayList<>();
        try {
            while (System.currentTimeMillis() < end) {
                Meshed m = meshed.poll();
                if (m == null) {
                    Thread.sleep(1);
                    continue;
                }
                if (m.job() == job) return m;
                stash.add(m);
            }
        } catch (InterruptedException ignored) {
        } finally {
            meshed.addAll(stash);
        }
        return null;
    }

    /** CPU ray queries against the helper's BVH of a section. rays = 6 floats each (origin, direction), section local. */
    public Future<CastResult> cast(int sx, int sy, int sz, float[] rays) {
        int job = jobs.getAndIncrement();
        int n = rays.length / 6;
        ByteBuffer b = ByteBuffer.allocate(20 + n * 24).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(sx).putInt(sy).putInt(sz).putInt(job).putInt(n);
        for (float f : rays) b.putFloat(f);
        CompletableFuture<CastResult> f = new CompletableFuture<>();
        casts.put(job, f);
        send(3, b.array());
        return f;
    }

    public void forget(int sx, int sy, int sz) {
        forgets.add(new int[]{sx, sy, sz});       // s-0535: sent with the next mesh. The render thread must not wait for a worker that is writing to the pipe
    }

    private synchronized void send(int type, byte[] payload) {
        try {
            ByteBuffer h = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            h.putInt(type).putInt(payload.length);
            out.write(h.array());
            out.write(payload);
            out.flush();
        } catch (IOException e) {
            log.accept("[geom] write failed: " + e);
        }
    }

    private void readLoop() {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(process.getInputStream(), 1 << 20))) {
            byte[] hdr = new byte[8];
            while (true) {
                in.readFully(hdr);
                ByteBuffer h = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
                int type = h.getInt(), len = h.getInt();
                byte[] payload = new byte[len];
                in.readFully(payload);
                ByteBuffer b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
                switch (type) {
                    case 2 -> {
                        int job = b.getInt(), sx = b.getInt(), sy = b.getInt(), sz = b.getInt();
                        int no = b.getInt(), nc = b.getInt(), nodes = b.getInt(), depth = b.getInt();
                        float[] bmin = {b.getFloat(), b.getFloat(), b.getFloat()};
                        float[] bmax = {b.getFloat(), b.getFloat(), b.getFloat()};
                        int micros = b.getInt(), deg = b.getInt(), dup = b.getInt();
                        // s-0535: a view of the reply; one direct buffer per section only fed the garbage collector
                        ByteBuffer v = ByteBuffer.wrap(payload, b.position(), (no + nc) * 3 * VERTEX_SIZE).slice().order(ByteOrder.LITTLE_ENDIAN);
                        meshed.add(new Meshed(job, sx, sy, sz, no, nc, nodes, depth, bmin, bmax, micros, deg, dup, v));
                    }
                    case 4 -> {
                        int job = b.getInt(), n = b.getInt();
                        float[] t = new float[n];
                        int[] tri = new int[n];
                        for (int i = 0; i < n; i++) {
                            t[i] = b.getFloat();
                            tri[i] = b.getInt();
                        }
                        CompletableFuture<CastResult> f = casts.remove(job);
                        if (f != null) f.complete(new CastResult(t, tri));
                    }
                    case 6 -> pong.complete(new int[]{b.getInt(), b.getInt()});
                    default -> log.accept("[geom] unknown reply " + type);
                }
            }
        } catch (EOFException eof) {
            // helper exited
        } catch (IOException e) {
            log.accept("[geom] reader stopped: " + e);
        }
    }

    public boolean isAlive() { return process.isAlive(); }

    @Override
    public void close() {
        try {
            send(0, new byte[0]);
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        process.destroy();
    }

    /** Pure-Java fallback when the helper is unavailable: partition opaque/cutout, no dedupe, no BVH. */
    public static Meshed packLocally(int job, int sx, int sy, int sz, ByteBuffer verts, int nVerts) {
        ByteBuffer src = verts.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int tris = nVerts / 3;
        int[] order = new int[tris];
        int no = 0;
        for (int t = 0; t < tris; t++) {
            if ((src.getInt(t * 3 * VERTEX_SIZE + 24) & INFO_CUTOUT) == 0) order[no++] = t;
        }
        int nc = tris - no, k = no;
        for (int t = 0; t < tris; t++) {
            if ((src.getInt(t * 3 * VERTEX_SIZE + 24) & INFO_CUTOUT) != 0) order[k++] = t;
        }
        ByteBuffer out = ByteBuffer.allocateDirect(tris * 3 * VERTEX_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < tris; i++) {
            ByteBuffer slice = src.duplicate();
            slice.position(order[i] * 3 * VERTEX_SIZE).limit(order[i] * 3 * VERTEX_SIZE + 3 * VERTEX_SIZE);
            out.put(slice);
        }
        out.flip();
        return new Meshed(job, sx, sy, sz, no, nc, 0, 0, new float[3], new float[3], 0, 0, 0, out);
    }
}
