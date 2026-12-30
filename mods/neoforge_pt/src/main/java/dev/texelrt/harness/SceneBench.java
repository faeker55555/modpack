package dev.texelrt.harness;

import dev.texelrt.geom.GeometryService;
import dev.texelrt.vk.FrameParams;
import dev.texelrt.vk.RtRenderer;
import dev.texelrt.vk.VulkanContext;

import javax.imageio.ImageIO;
import java.io.File;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.IntStream;

/**
 * Heavy-scene frame-time profiler for the TexelRT stack (headless, no Minecraft).
 *
 * Builds procedural Minecraft-like worlds (hills, caves + lava, lakes, forests, glass towers, torches, mobs) with
 * thousands of 16^3 sections, then measures per-stage GPU time (timestamp queries) and per-stage CPU time of
 * RtRenderer.render() for several camera views, feature ablations, resolutions and a moving camera.
 *
 * usage: SceneBench [width height outDir presets(comma list: plains,forest,caves,city,mega | all) warmFrames measureFrames]
 * run via: HARNESS_MAIN=SceneBench JAVA_OPTS="-Xmx3g -XX:MaxDirectMemorySize=3g" ./harness.sh 960 540 bench_out all
 */
public final class SceneBench {
    static final int AIR = 0, GRASS = 1, STONE = 2, LEAVES = 3, GLOW = 4, WATER = 5, GLASS = 6, LAVA = 7, TRUNK = 8;
    static final int HTOP = 96;               // world height in blocks (6 sections)
    static final int SECTIONS_Y = HTOP / 16;
    static final int FULL = 7 | FrameParams.FLAG_WATER | FrameParams.FLAG_TEXEL_PERFECT | FrameParams.FLAG_GLASS | FrameParams.FLAG_SSS;
    static final float[] GLASS_SPR = {0.75f, 0f, 1f, 0.5f};

    record Preset(String name, int radius, int hMin, int hMax, int sea, double cave, int lavaY,
                  double trees, double torches, double towers, int mobs) {}

    static final Preset[] PRESETS = {
        //     name      R  hMin hMax sea  cave  lava trees  torch  towers mobs
        new Preset("plains", 6, 30, 44, 30, 0.00, 0, 0.004, 0.0004, 0.00, 20),
        new Preset("forest", 10, 28, 60, 34, 0.62, 12, 0.030, 0.0010, 0.00, 80),
        new Preset("caves", 10, 36, 70, 32, 0.54, 16, 0.006, 0.0020, 0.00, 60),
        new Preset("city", 10, 34, 42, 30, 0.60, 12, 0.004, 0.0100, 0.55, 400),
        new Preset("mega", 16, 26, 66, 34, 0.57, 14, 0.015, 0.0030, 0.20, 200),
    };

    // ------------------------------------------------------------------ noise
    static int hash(int x, int y, int z, int s) {
        int h = x * 0x27d4eb2d ^ y * 0x165667b1 ^ z * 0x9e3779b1 ^ s * 0x85ebca6b;
        h ^= h >>> 15; h *= 0x2c1b3c6d; h ^= h >>> 12; h *= 0x297a2d39; h ^= h >>> 15;
        return h;
    }

    static double rnd(int x, int y, int z, int s) { return (hash(x, y, z, s) >>> 8) / 16777216.0; }

    static double sm(double t) { return t * t * (3 - 2 * t); }

    static double vn2(double x, double z, int s) {
        int xi = (int) Math.floor(x), zi = (int) Math.floor(z);
        double fx = sm(x - xi), fz = sm(z - zi);
        double a = rnd(xi, 0, zi, s), b = rnd(xi + 1, 0, zi, s), c = rnd(xi, 0, zi + 1, s), d = rnd(xi + 1, 0, zi + 1, s);
        double top = a + (b - a) * fx, bot = c + (d - c) * fx;
        return top + (bot - top) * fz;
    }

    static double vn3(double x, double y, double z, int s) {
        int xi = (int) Math.floor(x), yi = (int) Math.floor(y), zi = (int) Math.floor(z);
        double fx = sm(x - xi), fy = sm(y - yi), fz = sm(z - zi);
        double[] l = new double[2];
        for (int k = 0; k < 2; k++) {
            double a = rnd(xi, yi + k, zi, s), b = rnd(xi + 1, yi + k, zi, s), c = rnd(xi, yi + k, zi + 1, s), d = rnd(xi + 1, yi + k, zi + 1, s);
            double top = a + (b - a) * fx, bot = c + (d - c) * fx;
            l[k] = top + (bot - top) * fz;
        }
        return l[0] + (l[1] - l[0]) * fy;
    }

    // ------------------------------------------------------------------ world
    static final class World {
        static final int[] NONE = new int[0];
        final Preset p;
        final int x0, z0, n;
        short[] ht;
        boolean[] tree;
        final Map<Long, int[]> towers = new ConcurrentHashMap<>();

        World(Preset p) {
            this.p = p;
            x0 = -p.radius() * 16 - 4;
            z0 = x0;
            n = (2 * p.radius() + 1) * 16 + 8;
            build();
        }

        private void build() {
            final short[] hts = new short[n * n];
            final boolean[] trs = new boolean[n * n];
            IntStream.range(0, n).parallel().forEach(i -> {
                for (int j = 0; j < n; j++) {
                    int x = x0 + i, z = z0 + j;
                    int h = calc(x, z);
                    hts[i * n + j] = (short) h;
                    trs[i * n + j] = p.trees() > 0 && h > p.sea() + 1 && rnd(x, 0, z, 5) < p.trees();
                }
            });
            ht = hts;
            tree = trs;
        }

        int calc(int x, int z) {
            double v = 0.50 * vn2(x / 96.0, z / 96.0, 1) + 0.28 * vn2(x / 40.0, z / 40.0, 2)
                + 0.15 * vn2(x / 16.0, z / 16.0, 3) + 0.07 * vn2(x / 6.0, z / 6.0, 4);
            v = Math.max(0, Math.min(1, (v - 0.5) * 1.7 + 0.5));
            return p.hMin() + (int) (v * (p.hMax() - p.hMin()));
        }

        int hAt(int x, int z) {
            int i = x - x0, j = z - z0;
            if (i < 0 || j < 0 || i >= n || j >= n) return calc(x, z);
            return ht[i * n + j];
        }

        boolean treeAt(int x, int z) {
            int i = x - x0, j = z - z0;
            return i >= 0 && j >= 0 && i < n && j < n && tree[i * n + j];
        }

        /** {x, z, size, baseY, height} of the tower in a 32x32 cell, or NONE. */
        int[] tower(int cx, int cz) {
            long key = ((long) cx << 32) ^ (cz & 0xFFFFFFFFL);
            return towers.computeIfAbsent(key, k -> {
                if (p.towers() <= 0 || rnd(cx, 0, cz, 11) >= p.towers()) return NONE;
                int hs = hash(cx, 1, cz, 12) >>> 4;
                int size = 5 + hs % 3;
                int tx = cx * 32 + 6 + (hs >> 3) % 14, tz = cz * 32 + 6 + (hs >> 9) % 14;
                int base = calc(tx + size / 2, tz + size / 2);
                int height = 10 + (hs >> 13) % 18;
                return new int[]{tx, tz, size, base, height};
            });
        }

        int blockAt(int x, int y, int z) {
            if (y < 0) return STONE;
            if (y >= HTOP) return AIR;
            if (p.towers() > 0) {
                int[] t = tower(Math.floorDiv(x, 32), Math.floorDiv(z, 32));
                if (t.length > 0 && x >= t[0] && x < t[0] + t[2] && z >= t[1] && z < t[1] + t[2] && y >= t[3] && y < t[3] + t[4]) {
                    int rel = y - t[3];
                    boolean wall = x == t[0] || x == t[0] + t[2] - 1 || z == t[1] || z == t[1] + t[2] - 1;
                    if (rel == t[4] - 1 || rel % 4 == 0) return STONE;
                    if (!wall) return (rel % 4 == 1 && x == t[0] + t[2] / 2 && z == t[1] + t[2] / 2) ? GLOW : AIR;
                    return GLASS;
                }
            }
            int h = hAt(x, z);
            if (y > h) {
                if (y <= p.sea()) return WATER;
                if (y == h + 1 && h > p.sea() + 1 && p.torches() > 0 && rnd(x, 0, z, 31) < p.torches()) return GLOW;
                if (p.trees() > 0 && y <= p.hMax() + 7) {
                    for (int dz = -2; dz <= 2; dz++) {
                        for (int dx = -2; dx <= 2; dx++) {
                            if (!treeAt(x + dx, z + dz)) continue;
                            int dy = y - hAt(x + dx, z + dz);
                            if (dx == 0 && dz == 0 && dy >= 1 && dy <= 4) return TRUNK;
                            int ax = Math.abs(dx), az = Math.abs(dz);
                            if ((dy == 3 || dy == 4) && !(ax == 2 && az == 2)) return LEAVES;
                            if (dy == 5 && ax <= 1 && az <= 1) return LEAVES;
                            if (dy == 6 && ax + az <= 1) return LEAVES;
                        }
                    }
                }
                return AIR;
            }
            if (y == h) return h <= p.sea() + 1 ? STONE : GRASS;
            if (p.cave() > 0 && y > 3 && y < h - 2) {
                double c = 0.65 * vn3(x / 16.0, y / 10.0, z / 16.0, 21) + 0.35 * vn3(x / 7.0, y / 5.0, z / 7.0, 22);
                if (c > p.cave()) return y <= p.lavaY() ? LAVA : AIR;
            }
            return STONE;
        }
    }

    // ------------------------------------------------------------------ meshing
    static final class Mesh {
        ByteBuffer b = ByteBuffer.allocate(1 << 14).order(ByteOrder.LITTLE_ENDIAN);
        int verts;

        void quad(float[] c, float[] spr, int info) {
            if (b.remaining() < 6 * 32) {
                ByteBuffer nb = ByteBuffer.allocate(b.capacity() * 2).order(ByteOrder.LITTLE_ENDIAN);
                b.flip();
                nb.put(b);
                b = nb;
            }
            float u0 = spr[0], v0 = spr[1], u1 = spr[2], v1 = spr[3];
            vtx(c, 0, u0, v1, info); vtx(c, 1, u1, v1, info); vtx(c, 2, u1, v0, info);
            vtx(c, 0, u0, v1, info); vtx(c, 2, u1, v0, info); vtx(c, 3, u0, v0, info);
        }

        private void vtx(float[] c, int i, float u, float v, int info) {
            b.putFloat(c[i * 3]).putFloat(c[i * 3 + 1]).putFloat(c[i * 3 + 2]).putFloat(u).putFloat(v).putInt(0xFFFFFFFF).putInt(info).putInt(0);
            verts++;
        }
    }

    record Built(long key, int ox, int oy, int oz, ByteBuffer verts, int nOpaque, int nCutout) {}

    static final int[] OFF = {324, -324, -18, 18, -1, 1};
    static final float[] S_GRASS = Harness.sprite(0, 0), S_STONE = Harness.sprite(1, 0), S_GLOW = Harness.sprite(0, 1), S_LEAF = Harness.sprite(1, 1);

    static boolean opaque(int t) { return t == GRASS || t == STONE || t == GLOW || t == LAVA || t == TRUNK; }

    static void corners(int d, float x, float y, float z, float y1, float[] o) {
        float[] c;
        switch (d) {
            case 0: c = new float[]{x, y1, z, x, y1, z + 1, x + 1, y1, z + 1, x + 1, y1, z}; break;
            case 1: c = new float[]{x, y, z, x + 1, y, z, x + 1, y, z + 1, x, y, z + 1}; break;
            case 2: c = new float[]{x, y, z, x + 1, y, z, x + 1, y1, z, x, y1, z}; break;
            case 3: c = new float[]{x + 1, y, z + 1, x, y, z + 1, x, y1, z + 1, x + 1, y1, z + 1}; break;
            case 4: c = new float[]{x, y, z + 1, x, y, z, x, y1, z, x, y1, z + 1}; break;
            default: c = new float[]{x + 1, y, z, x + 1, y, z + 1, x + 1, y1, z + 1, x + 1, y1, z}; break;
        }
        System.arraycopy(c, 0, o, 0, 12);
    }

    static Built meshSection(World w, int sx, int sy, int sz) {
        byte[] vox = new byte[18 * 18 * 18];
        int ox = sx * 16, oy = sy * 16, oz = sz * 16;
        int nonAir = 0;
        for (int y = 0; y < 18; y++) for (int z = 0; z < 18; z++) for (int x = 0; x < 18; x++) {
            int t = w.blockAt(ox + x - 1, oy + y - 1, oz + z - 1);
            vox[(y * 18 + z) * 18 + x] = (byte) t;
            if (t != AIR) nonAir++;
        }
        if (nonAir == 0) return null;
        Mesh op = new Mesh(), cu = new Mesh();
        float[] c = new float[12];
        for (int ly = 0; ly < 16; ly++) for (int lz = 0; lz < 16; lz++) for (int lx = 0; lx < 16; lx++) {
            int idx = ((ly + 1) * 18 + (lz + 1)) * 18 + (lx + 1);
            int t = vox[idx];
            if (t == AIR) continue;
            for (int d = 0; d < 6; d++) {
                int nt = vox[idx + OFF[d]];
                boolean emit;
                switch (t) {
                    case WATER: emit = nt == AIR && d != 1; break;
                    case GLASS: emit = !opaque(nt) && nt != GLASS; break;
                    default: emit = !opaque(nt); break;
                }
                if (!emit) continue;
                float y1 = ly + 1;
                if (t == WATER && vox[idx + 324] != WATER) y1 = ly + 0.875f;
                corners(d, lx, ly, lz, y1, c);
                switch (t) {
                    case GRASS: op.quad(c, S_GRASS, 0); break;
                    case STONE: case TRUNK: op.quad(c, S_STONE, 0); break;
                    case GLOW: case LAVA: op.quad(c, S_GLOW, 15); break;
                    case LEAVES: cu.quad(c, S_LEAF, GeometryService.INFO_CUTOUT); break;
                    case GLASS: cu.quad(c, GLASS_SPR, GeometryService.INFO_CUTOUT | GeometryService.INFO_GLASS); break;
                    default: cu.quad(c, S_GLOW, GeometryService.INFO_CUTOUT | GeometryService.INFO_WATER); break;
                }
            }
        }
        if (op.verts + cu.verts == 0) return null;
        ByteBuffer out = ByteBuffer.allocateDirect((op.verts + cu.verts) * 32).order(ByteOrder.LITTLE_ENDIAN);
        op.b.flip(); out.put(op.b);
        cu.b.flip(); out.put(cu.b);
        out.flip();
        long key = ((long) (sx + 1024) << 32) | ((long) sy << 16) | (sz + 1024);
        return new Built(key, ox, oy, oz, out, op.verts / 3, cu.verts / 3);
    }

    // ------------------------------------------------------------------ mobs (dynamic entity BLAS)
    static final class Mobs {
        final int n;
        final double[] mx, my, mz;
        final ByteBuffer buf = ByteBuffer.allocateDirect(RtRenderer.ENTITY_MAX_TRIS * 3 * 32).order(ByteOrder.LITTLE_ENDIAN);

        Mobs(World w, int count, double cx, double cz) {
            n = Math.min(count, RtRenderer.ENTITY_MAX_TRIS / 12);
            mx = new double[n]; my = new double[n]; mz = new double[n];
            for (int i = 0; i < n; i++) {
                mx[i] = cx + (rnd(i, 0, 0, 91) - 0.5) * 120;
                mz[i] = cz + (rnd(i, 0, 0, 92) - 0.5) * 120;
                my[i] = Math.max(w.hAt((int) Math.floor(mx[i]), (int) Math.floor(mz[i])), w.p.sea()) + 1;
            }
        }

        /** Rewrites all mob boxes camera-relative; returns the triangle count. */
        int write(double camX, double camY, double camZ) {
            buf.clear();
            int info = GeometryService.INFO_CUTOUT | GeometryService.INFO_ENTITY | GeometryService.INFO_ENTATLAS;
            int light = 15 << 8;
            int[][] faces = {{0, 1, 3, 2}, {4, 6, 7, 5}, {0, 2, 6, 4}, {1, 5, 7, 3}, {0, 4, 5, 1}, {2, 3, 7, 6}};
            float[][] uvs = {{0, 1}, {1, 1}, {1, 0}, {0, 0}};
            int[] order = {0, 1, 2, 0, 2, 3};
            float[][] c = new float[8][3];
            int tris = 0;
            for (int m = 0; m < n; m++) {
                for (int i = 0; i < 8; i++) {
                    c[i][0] = (float) (mx[m] + (i & 1) * 0.6 - camX);
                    c[i][1] = (float) (my[m] + ((i >> 1) & 1) * 1.8 - camY);
                    c[i][2] = (float) (mz[m] + ((i >> 2) & 1) * 0.6 - camZ);
                }
                for (int[] f : faces) {
                    for (int k : order) {
                        float[] v = c[f[k]];
                        buf.putFloat(v[0]).putFloat(v[1]).putFloat(v[2]).putFloat(uvs[k][0]).putFloat(uvs[k][1]).putInt(0xFFFFFFFF).putInt(info).putInt(light);
                    }
                    tris += 2;
                }
            }
            buf.flip();
            return tris;
        }
    }

    // ------------------------------------------------------------------ camera
    static final class Cam {
        double x, y, z, yaw, pitch;
        boolean followGround;
        String name;

        Cam copy() {
            Cam c = new Cam();
            c.x = x; c.y = y; c.z = z; c.yaw = yaw; c.pitch = pitch; c.followGround = followGround; c.name = name;
            return c;
        }
    }

    static void aim(FrameParams p, Cam c) {
        double cp = Math.cos(c.pitch);
        float[] f = {(float) (cp * Math.sin(c.yaw)), (float) Math.sin(c.pitch), (float) (cp * Math.cos(c.yaw))};
        float[] r = Harness.norm(Harness.cross(f, new float[]{0, 1, 0}));
        p.forward = f;
        p.right = r;
        p.up = Harness.cross(r, f);
        p.camX = c.x; p.camY = c.y; p.camZ = c.z;
    }

    static List<Cam> views(World w) {
        List<Cam> v = new ArrayList<>();
        Preset p = w.p;
        int gx = 0, gz = 0;
        outer:
        for (int r = 0; r < 200; r += 4) for (int a = 0; a < 8; a++) {
            gx = (int) (r * Math.cos(a)); gz = (int) (r * Math.sin(a));
            if (w.hAt(gx, gz) > p.sea() + 1 && w.blockAt(gx, w.hAt(gx, gz) + 1, gz) == AIR) break outer;
        }
        Cam g = new Cam();
        g.name = "ground"; g.x = gx + 0.5; g.z = gz + 0.5; g.y = w.hAt(gx, gz) + 2.7; g.yaw = 0.6; g.pitch = -0.05; g.followGround = true;
        v.add(g);
        Cam a = new Cam();
        a.name = "aerial"; a.x = gx; a.z = gz; a.y = p.hMax() + 30; a.yaw = 0.6; a.pitch = -0.42;
        v.add(a);
        // cave: an air voxel with stone below, close to the lava layer, near the origin
        if (p.cave() > 0) {
            Cam cv = null;
            search:
            for (int yy = p.lavaY() + 1; yy < p.hMin() - 8; yy++) {
                for (int x = -60; x <= 60; x += 3) for (int z = -60; z <= 60; z += 3) {
                    if (yy < w.hAt(x, z) - 8 && w.blockAt(x, yy, z) == AIR && w.blockAt(x, yy + 1, z) == AIR && w.blockAt(x, yy - 1, z) == STONE) {
                        cv = new Cam();
                        cv.name = "cave"; cv.x = x + 0.5; cv.y = yy + 1.6; cv.z = z + 0.5; cv.yaw = 0.3; cv.pitch = -0.1;
                        break search;
                    }
                }
            }
            if (cv != null) v.add(cv);
        }
        if (p.towers() > 0) {
            for (int cx = -2; cx <= 2; cx++) for (int cz = -2; cz <= 2; cz++) {
                int[] t = w.tower(cx, cz);
                if (t.length == 0) continue;
                Cam tc = new Cam();
                tc.name = "tower";
                tc.x = t[0] - 12; tc.z = t[1] - 12; tc.y = t[3] + 8;
                tc.yaw = Math.atan2(12 + t[2] / 2.0, 12 + t[2] / 2.0); tc.pitch = 0.12;
                v.add(tc);
                return v;
            }
        }
        return v;
    }

    // ------------------------------------------------------------------ measurement
    record Cfg(String name, Consumer<FrameParams> f, int w, int h) {}

    static final class Row {
        String name;
        int w, h;
        double wall, gpu;
        double[] stage = new double[RtRenderer.GPU_STAGES.length];
        double[] cpu = new double[RtRenderer.CPU_STAGES.length];
        double host;      // whole loop iteration incl. mob rewrite
        double mob;
        int lights, cand;
        boolean truncated;
        int entTris;
    }

    static Row measure(RtRenderer rt, World world, Mobs mobs, Cam start, Cfg cfg, int baseW, int baseH, boolean moving, int warm, int meas,
                       File imgOut) throws Exception {
        int rw = cfg.w() > 0 ? cfg.w() : baseW, rh = cfg.h() > 0 ? cfg.h() : baseH;
        rt.resize(rw, rh);
        Cam cam = start.copy();
        FrameParams p = new FrameParams();
        p.tanHalfFovY = (float) Math.tan(Math.toRadians(35));
        p.lightDir = Harness.norm(new float[]{0.55f, 0.65f, 0.35f});
        p.fogBaseY = world.p.sea();
        cfg.f().accept(p);
        rt.resetCache();
        Row r = new Row();
        r.name = cfg.name(); r.w = rw; r.h = rh;
        ByteBuffer img = null;
        for (int f = 0; f < warm + meas; f++) {
            long h0 = System.nanoTime();
            if (moving) {
                cam.x += Math.sin(cam.yaw) * 0.12;
                cam.z += Math.cos(cam.yaw) * 0.12;
                cam.yaw += 0.006;
                if (cam.followGround) cam.y = world.hAt((int) Math.floor(cam.x), (int) Math.floor(cam.z)) + 2.7;
            }
            aim(p, cam);
            long m0 = System.nanoTime();
            if (mobs != null && mobs.n > 0) rt.setEntities(mobs.buf, mobs.write(p.camX, p.camY, p.camZ));
            long m1 = System.nanoTime();
            img = rt.render(p);
            long h1 = System.nanoTime();
            if (f >= warm) {
                r.wall += rt.lastFrameNanos / 1e6;
                for (int k = 0; k < r.stage.length; k++) r.stage[k] += rt.gpuMs[k];
                for (int k = 0; k < r.cpu.length; k++) r.cpu[k] += rt.cpuMs[k];
                r.host += (h1 - h0) / 1e6;
                r.mob += (m1 - m0) / 1e6;
            }
        }
        r.wall /= meas; r.host /= meas; r.mob /= meas;
        for (int k = 0; k < r.stage.length; k++) r.stage[k] /= meas;
        for (int k = 0; k < r.cpu.length; k++) r.cpu[k] /= meas;
        r.gpu = r.stage[r.stage.length - 1];
        r.lights = rt.lightCount();
        r.cand = rt.lightCandidates();
        r.truncated = rt.lightsTruncated();
        r.entTris = rt.entityTriangles();
        if (imgOut != null) ImageIO.write(Harness.toImage(img, rw, rh), "png", imgOut);
        return r;
    }

    static String fmt(Row r) {
        return String.format(Locale.ROOT,
            "%-30s %9s | wall %6.2f gpu %6.2f | AS %5.2f prim %5.2f trace %6.2f resolve %5.2f | cpu: inst+lights %5.2f ubo %4.2f rec %5.2f submit %5.2f wait %6.2f ts %4.2f | lightbuild %5.2f cand %d | mobs %5.2f host %6.2f",
            r.name, r.w + "x" + r.h, r.wall, r.gpu, r.stage[0], r.stage[1], r.stage[2], r.stage[3],
            r.cpu[0], r.cpu[1], r.cpu[2], r.cpu[3], r.cpu[4], r.cpu[5], r.cpu[7], r.cand, r.mob, r.host);
    }

    // ------------------------------------------------------------------ main
    public static void main(String[] args) throws Exception {
        int w = args.length > 0 ? Integer.parseInt(args[0]) : 960;
        int h = args.length > 1 ? Integer.parseInt(args[1]) : 540;
        File outDir = new File(args.length > 2 ? args[2] : "bench_out");
        String presetArg = args.length > 3 ? args[3] : "plains,forest,caves,city";
        int warm = args.length > 4 ? Integer.parseInt(args[4]) : 24;
        int meas = args.length > 5 ? Integer.parseInt(args[5]) : 40;
        outDir.mkdirs();
        List<Preset> sel = new ArrayList<>();
        for (Preset p : PRESETS) {
            if (presetArg.equals("all") || ("," + presetArg + ",").contains("," + p.name() + ",")) sel.add(p);
        }
        try (PrintWriter csv = new PrintWriter(new File(outDir, "bench.csv"));
             VulkanContext ctx = VulkanContext.create(false);
             RtRenderer rt = new RtRenderer(ctx, w, h)) {
            csv.println("preset,view,mode,config,width,height,wall_ms,gpu_ms,as_ms,primary_ms,trace_ms,resolve_ms,cpu_inst_lights,cpu_ubo,cpu_record,cpu_submit,cpu_wait,cpu_ts,mob_ms,host_ms,lights,lights_truncated,entity_tris");
            System.out.println("[bench] device: " + ctx.deviceName + "  base " + w + "x" + h + "  warm " + warm + " measure " + meas);
            rt.setAtlas(Harness.atlas(), Harness.ATLAS, Harness.ATLAS);
            rt.setEntityAtlas(Harness.entityAtlas(), 16, 16);
            for (Preset pr : sel) {
                long t0 = System.nanoTime();
                World world = new World(pr);
                List<Long> keys = new ArrayList<>();
                int side = 2 * pr.radius() + 1;
                int cols = side * side;
                int done = 0;
                long meshNs = 0, uploadNs = 0;
                int chunk = 48;
                for (int c0 = 0; c0 < cols; c0 += chunk) {
                    final int base = c0, cnt = Math.min(chunk, cols - c0);
                    long m0 = System.nanoTime();
                    List<Built> res = IntStream.range(0, cnt * SECTIONS_Y).parallel().mapToObj(i -> {
                        int col = base + i / SECTIONS_Y, sy = i % SECTIONS_Y;
                        return meshSection(world, col / side - pr.radius(), sy, col % side - pr.radius());
                    }).toList();
                    long m1 = System.nanoTime();
                    for (Built b : res) {
                        if (b == null) continue;
                        rt.putSection(b.key(), b.ox(), b.oy(), b.oz(), b.verts(), b.nOpaque(), b.nCutout());
                        keys.add(b.key());
                    }
                    meshNs += m1 - m0;
                    uploadNs += System.nanoTime() - m1;
                    done += cnt;
                    if ((done / chunk) % 6 == 0) System.out.printf(Locale.ROOT, "[bench] %s: %d/%d columns%n", pr.name(), done, cols);
                }
                Mobs mobs = pr.mobs() > 0 ? new Mobs(world, pr.mobs(), 0, 0) : null;
                System.out.printf(Locale.ROOT, "[bench] === preset %s: radius %d (%dx%d columns), %d sections, %,d triangles; build total %.1f s (mesh %.1f s, upload+BLAS %.1f s), mobs %d (%d tris)%n",
                    pr.name(), pr.radius(), side, side, rt.sectionCount(), rt.triangleCount(),
                    (System.nanoTime() - t0) / 1e9, meshNs / 1e9, uploadNs / 1e9, mobs == null ? 0 : mobs.n, mobs == null ? 0 : mobs.n * 12);

                List<Cfg> cfgs = new ArrayList<>();
                cfgs.add(new Cfg("default(flags 0)", q -> q.pbrFlags = 0, 0, 0));
                cfgs.add(new Cfg("FULL", q -> q.pbrFlags = FULL, 0, 0));
                cfgs.add(new Cfg("FULL+fog cached", q -> { q.pbrFlags = FULL; q.fogDensity = 0.01f; q.fogSteps = 8; q.fogCache = true; }, 0, 0));
                cfgs.add(new Cfg("FULL+fog legacy", q -> { q.pbrFlags = FULL; q.fogDensity = 0.01f; q.fogSteps = 8; q.fogCache = false; }, 0, 0));
                cfgs.add(new Cfg("FULL -pbr(mat/gloss/emis)", q -> q.pbrFlags = FULL & ~7, 0, 0));
                cfgs.add(new Cfg("FULL -texel-perfect", q -> q.pbrFlags = FULL & ~FrameParams.FLAG_TEXEL_PERFECT, 0, 0));
                cfgs.add(new Cfg("FULL -water", q -> q.pbrFlags = FULL & ~FrameParams.FLAG_WATER, 0, 0));
                cfgs.add(new Cfg("FULL -glass", q -> q.pbrFlags = FULL & ~FrameParams.FLAG_GLASS, 0, 0));
                cfgs.add(new Cfg("FULL -sss", q -> q.pbrFlags = FULL & ~FrameParams.FLAG_SSS, 0, 0));
                cfgs.add(new Cfg("FULL -mis", q -> { q.pbrFlags = FULL; q.mis = false; }, 0, 0));
                cfgs.add(new Cfg("FULL bounces=1", q -> { q.pbrFlags = FULL; q.bounces = 1; }, 0, 0));
                cfgs.add(new Cfg("FULL bounces=2", q -> { q.pbrFlags = FULL; q.bounces = 2; }, 0, 0));
                cfgs.add(new Cfg("FULL bounces=5", q -> { q.pbrFlags = FULL; q.bounces = 5; }, 0, 0));
                cfgs.add(new Cfg("FULL fixed 2spp (legacy)", q -> { q.pbrFlags = FULL; q.adaptive = false; }, 0, 0));
                cfgs.add(new Cfg("FULL paths=1", q -> { q.pbrFlags = FULL; q.adaptive = false; q.pathsPerTexel = 1; }, 0, 0));
                cfgs.add(new Cfg("FULL paths=4", q -> { q.pbrFlags = FULL; q.adaptive = false; q.pathsPerTexel = 4; }, 0, 0));
                cfgs.add(new Cfg("FULL maxDist=64", q -> { q.pbrFlags = FULL; q.maxDistance = 64; }, 0, 0));
                cfgs.add(new Cfg("FULL maxDist=128", q -> { q.pbrFlags = FULL; q.maxDistance = 128; }, 0, 0));
                cfgs.add(new Cfg("FULL texels/block=8", q -> { q.pbrFlags = FULL; q.texelsPerBlock = 8; }, 0, 0));
                cfgs.add(new Cfg("FULL texels/block=32", q -> { q.pbrFlags = FULL; q.texelsPerBlock = 32; }, 0, 0));
                cfgs.add(new Cfg("FULL 640x360", q -> q.pbrFlags = FULL, 640, 360));
                cfgs.add(new Cfg("FULL 1280x720", q -> q.pbrFlags = FULL, 1280, 720));
                cfgs.add(new Cfg("FULL 1920x1080", q -> q.pbrFlags = FULL, 1920, 1080));
                cfgs.add(new Cfg("FULL 2560x1440", q -> q.pbrFlags = FULL, 2560, 1440));

                for (Cam cam : views(world)) {
                    System.out.printf(Locale.ROOT, "[bench] --- %s / %s view: camera (%.1f, %.1f, %.1f)%n", pr.name(), cam.name, cam.x, cam.y, cam.z);
                    List<Row> rows = new ArrayList<>();
                    for (boolean moving : new boolean[]{false, true}) {
                        for (Cfg cfg : cfgs) {
                            // moving camera: only the realistic feature sets (cold texel claims dominate there)
                            if (moving && !(cfg.name().equals("default(flags 0)") || cfg.name().equals("FULL") || cfg.name().equals("FULL+fog cached")
                                || cfg.name().equals("FULL paths=1") || cfg.name().equals("FULL maxDist=128"))) continue;
                            File img = !moving && cfg.name().equals("FULL") ? new File(outDir, pr.name() + "_" + cam.name + ".png") : null;
                            Row r = measure(rt, world, mobs, cam, new Cfg(cfg.name() + (moving ? " [moving]" : ""), cfg.f(), cfg.w(), cfg.h()), w, h, moving, warm, meas, img);
                            rows.add(r);
                            System.out.println("[bench] " + pr.name() + "/" + cam.name + " " + fmt(r));
                            csv.printf(Locale.ROOT, "%s,%s,%s,%s,%d,%d,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%d,%b,%d%n",
                                pr.name(), cam.name, moving ? "moving" : "static", cfg.name(), r.w, r.h, r.wall, r.gpu, r.stage[0], r.stage[1], r.stage[2], r.stage[3],
                                r.cpu[0], r.cpu[1], r.cpu[2], r.cpu[3], r.cpu[4], r.cpu[5], r.mob, r.host, r.lights, r.truncated, r.entTris);
                            csv.flush();
                        }
                    }
                    rt.resize(w, h);
                    summarize(pr.name() + "/" + cam.name, rows);
                }
                for (long k : keys) rt.removeSection(k);
                rt.setEntities(null, 0);
            }
        }
        System.out.println("[bench] DONE");
        System.exit(0);
    }

    static void summarize(String tag, List<Row> rows) {
        Row full = null;
        for (Row r : rows) if (r.name.equals("FULL")) full = r;
        if (full == null) return;
        final Row fr = full;
        double g = Math.max(1e-6, fr.gpu);
        System.out.printf(Locale.ROOT, "[bench] SUMMARY %s FULL (static, %dx%d): gpu %.2f ms = AS-build %.0f%% | primary %.0f%% | trace %.0f%% | resolve %.0f%%; wall %.2f ms -> CPU-not-overlapped %.2f ms (inst+lights %.2f, record %.2f, submit %.2f, fence-wait %.2f); lights %d%s, entity tris %d%n",
            tag, fr.w, fr.h, fr.gpu, 100 * fr.stage[0] / g, 100 * fr.stage[1] / g, 100 * fr.stage[2] / g, 100 * fr.stage[3] / g,
            fr.wall, fr.wall - fr.gpu, fr.cpu[0], fr.cpu[2], fr.cpu[3], fr.cpu[4], fr.lights, fr.truncated ? " (TRUNCATED at 8192)" : "", fr.entTris);
        List<Row> abl = new ArrayList<>();
        for (Row r : rows) {
            if (r.name.startsWith("FULL") && !r.name.equals("FULL") && !r.name.contains("[moving]") && r.w == fr.w && r.h == fr.h) abl.add(r);
        }
        abl.sort((a, b) -> Double.compare(Math.abs(b.gpu - fr.gpu), Math.abs(a.gpu - fr.gpu)));
        StringBuilder sb = new StringBuilder();
        for (Row r : abl) sb.append(String.format(Locale.ROOT, "%n[bench]    %-28s gpu %6.2f (%+6.2f, %+5.1f%%)  wall %6.2f (%+6.2f)", r.name, r.gpu, r.gpu - fr.gpu, 100 * (r.gpu - fr.gpu) / g, r.wall, r.wall - fr.wall));
        System.out.println("[bench] SUMMARY " + tag + " ablations vs FULL, ranked by GPU delta:" + sb);
        for (Row r : rows) {
            if (!r.name.contains("[moving]")) continue;
            Row st = null;
            for (Row s : rows) if (s.name.equals(r.name.replace(" [moving]", ""))) st = s;
            if (st != null) System.out.printf(Locale.ROOT, "[bench] SUMMARY %s moving vs static %-18s gpu %6.2f vs %6.2f (%+.2f), wall %6.2f vs %6.2f%n", tag, st.name, r.gpu, st.gpu, r.gpu - st.gpu, r.wall, st.wall);
        }
        for (Row r : rows) {
            if (r.name.startsWith("FULL ") && !r.name.contains("[moving]") && r.name.matches("FULL \\d+x\\d+"))
                System.out.printf(Locale.ROOT, "[bench] SUMMARY %s resolution %s: gpu %.2f ms (%.2f ns/pixel), wall %.2f, trace %.2f resolve %.2f AS %.2f%n", tag, r.w + "x" + r.h, r.gpu, r.gpu * 1e6 / ((double) r.w * r.h), r.wall, r.stage[2], r.stage[3], r.stage[0]);
        }
    }
}
