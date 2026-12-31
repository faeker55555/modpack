package dev.texelrt.harness;

import dev.texelrt.scene.SceneCapture;
import dev.texelrt.vk.FrameParams;
import dev.texelrt.vk.RtRenderer;
import dev.texelrt.vk.VulkanContext;

import javax.imageio.ImageIO;
import java.io.File;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * How fast does the picture become RIGHT (s-0534)? Every mode is compared with a converged reference of the same camera pose:
 *   cold   - cache cleared, camera still: PSNR after 1, 2, 4 ... 64 frames
 *   moving - camera walks and turns: PSNR at fixed poses along the path (this is what playing looks like)
 *   floor  - PSNR once a mode has converged (its systematic error)
 * together with the GPU time per pass. References are kept in outDir/ref and reused.
 *
 * usage: ReconBench w h outDir sources [modes]     source = preset[@view] (forest@0, caves@2, ...) or a .rtcap file
 * -Drecon.refFrames=160 -Drecon.dump=dir (raw texel states for training) -Drecon.noFloor=true -Drecon.fog=0.004
 */
public final class ReconBench {
    static final int[] COLD = {1, 2, 4, 8, 16, 32, 64, 128, 256};
    static final int MOVE_FRAMES = 60;
    static final int[] MOVE_AT = {15, 30, 45, 60};
    static final Map<String, Consumer<FrameParams>> MODES = new LinkedHashMap<>();
    static {
        MODES.put("base", p -> { });
        MODES.put("cells", p -> p.radianceCells = true);
        // s-0565: "history" means exactly frames x paths: no adaptive sampling, no history cap
        MODES.put("hist", p -> { p.radianceCells = true; p.adaptive = false; p.historyCap = 60000; });
        MODES.put("hist+net", p -> { p.radianceCells = true; p.adaptive = false; p.historyCap = 60000; p.reconstruct = 2; });
        MODES.put("hist+latent", p -> { p.radianceCells = true; p.adaptive = false; p.historyCap = 60000; p.reconstruct = 3; });
        MODES.put("recon", p -> p.reconstruct = 1);
        // s-0650: Artem's live settings (always-on reconstruction)
        MODES.put("al", p -> { p.radianceCells = true; p.reconstruct = 3; p.reconstructAlways = true; });
        MODES.put("af", p -> { p.radianceCells = true; p.reconstruct = 1; p.reconstructAlways = true; });
        MODES.put("cells+latent", p -> { p.radianceCells = true; p.reconstruct = 3; });
        MODES.put("cells+recon", p -> { p.radianceCells = true; p.reconstruct = 1; });
        MODES.put("cells+net", p -> { p.radianceCells = true; p.reconstruct = 2; });
        MODES.put("cells+net,m4", p -> { p.radianceCells = true; p.reconstruct = 2; p.adaptiveMaxPaths = 4; });
        MODES.put("cells+recon,t10", p -> { p.radianceCells = true; p.reconstruct = 1; p.adaptiveTarget = 0.10f; });
        MODES.put("cells+recon,t10,m4", p -> { p.radianceCells = true; p.reconstruct = 1; p.adaptiveTarget = 0.10f; p.adaptiveMaxPaths = 4; });
        MODES.put("cells+recon,t15,m2", p -> { p.radianceCells = true; p.reconstruct = 1; p.adaptiveTarget = 0.15f; p.adaptiveMaxPaths = 2; });
        MODES.put("fogold", p -> { p.radianceCells = true; p.reconstruct = 1; p.fogDensity = 0.004f; p.fogSteps = 10; });
        MODES.put("fogfrox", p -> { p.radianceCells = true; p.reconstruct = 1; p.fogDensity = 0.004f; p.fogSteps = 10; p.fogFroxels = true; });
        MODES.put("look", p -> { p.radianceCells = true; p.reconstruct = 1; p.fogDensity = 0.004f; p.fogSteps = 10; p.fogFroxels = true; p.physicalSky = true; p.clouds = true; p.toneMap = 1; p.autoExposure = true; });
        MODES.put("cells,t10,m4", p -> { p.radianceCells = true; p.adaptiveTarget = 0.10f; p.adaptiveMaxPaths = 4; });
    }

    static void pose(FrameParams p, FrameParams start, int step) {
        double a = 0.0105 * step;                               // 0.6 deg / frame turn, 0.09 blocks / frame walk (~5.4 blocks/s at 60 fps)
        double c = Math.cos(a), s = Math.sin(a);
        p.forward = rot(start.forward, c, s); p.right = rot(start.right, c, s); p.up = rot(start.up, c, s);
        double hx = start.right[0], hz = start.right[2];
        p.camX = start.camX + hx * 0.09 * step;
        p.camY = start.camY;
        p.camZ = start.camZ + hz * 0.09 * step;
    }
    static float[] rot(float[] v, double c, double s) { return new float[]{(float) (v[0] * c + v[2] * s), v[1], (float) (-v[0] * s + v[2] * c)}; }

    static byte[] grab(ByteBuffer b, int n) { byte[] r = new byte[n]; b.duplicate().get(r); return r; }

    static double psnr(byte[] a, byte[] b) {
        double e = 0;
        long n = 0;
        for (int i = 0; i < a.length; i++) {
            if ((i & 3) == 3) continue;
            double d = (a[i] & 255) - (b[i] & 255);
            e += d * d;
            n++;
        }
        return 10 * Math.log10(255.0 * 255.0 / Math.max(e / n, 1e-6));
    }

    static byte[] reference(RtRenderer rt, FrameParams p, int w, int h, File f, int frames, File dumpTo) throws Exception {
        if (f.exists() && (dumpTo == null || dumpTo.exists())) return Files.readAllBytes(f.toPath());
        FrameParams q = p.copy();
        q.adaptive = false; q.pathsPerTexel = 12; q.bounces = 8; q.historyCap = 60000; q.radianceCells = false; q.reconstruct = 0;
        // s-0565: refSame = the converged value of what the GAME computes (same bounces, radiance cells), so that error is history noise, not estimator bias
        if (Boolean.getBoolean("recon.refSame")) { q.bounces = p.bounces; q.radianceCells = true; }
        rt.resetCache();
        ByteBuffer img = null;
        for (int i = 0; i < frames; i++) img = rt.render(q);
        byte[] r = grab(img, w * h * 4);
        Files.write(f.toPath(), r);
        ImageIO.write(Harness.toImage(ByteBuffer.wrap(r), w, h), "png", new File(f.getPath().replace(".bin", ".png")));
        if (dumpTo != null) dump(rt, q, w, h, dumpTo);
        return r;
    }

    /** Raw texel state: header (w, h, cam floor xyz, sun colour, sun dir), then per winner pixel: key, k.z, k.w, pos.xyz (camera relative), axis+sign, cache key.count, rad(4), st.x, st.z, albedo lum. */
    static void dump(RtRenderer rt, FrameParams p, int w, int h, File f) throws Exception {
        ByteBuffer g = rt.dumpBuffer("gbuf", 0, w * h * RtRenderer.GBUF_BYTES);
        int cb = (int) Math.min(rt.cacheBytes(), 1L << 30);
        ByteBuffer c = rt.dumpBuffer("cache", 0, cb);
        ByteBuffer o = ByteBuffer.allocate(w * h * 64 + 64).order(ByteOrder.LITTLE_ENDIAN);
        o.putInt(w).putInt(h).putInt((int) Math.floor(p.camX)).putInt((int) Math.floor(p.camY)).putInt((int) Math.floor(p.camZ));
        for (int i = 0; i < 3; i++) o.putFloat(p.lightColor[i]);
        for (int i = 0; i < 3; i++) o.putFloat(p.lightDir[i]);
        o.putFloat((float) (p.camX - Math.floor(p.camX))).putFloat((float) (p.camY - Math.floor(p.camY))).putFloat((float) (p.camZ - Math.floor(p.camZ)));
        o.putFloat(p.exposure).putFloat(p.texelsPerBlock);
        for (int i = 0; i < w * h; i++) {
            int b = i * RtRenderer.GBUF_BYTES;
            int kz = g.getInt(b + 24), kw = g.getInt(b + 28), slot = g.getInt(b + 20);
            if ((kz & 1) == 0 || (kw & 1) == 0 || slot == -1) continue;
            int s = slot * 64;
            if (c.getInt(s) != g.getInt(b + 16)) continue;
            float ex = Math.max(-1f, (short) g.getInt(b + 32) / 32767f), ez = Math.max(-1f, (g.getInt(b + 32) >> 16) / 32767f), ny = 1 - Math.abs(ex) - Math.abs(ez), nx = ex, nz = ez;
            if (ny < 0) { nx = (1 - Math.abs(ez)) * (ex >= 0 ? 1 : -1); nz = (1 - Math.abs(ex)) * (ez >= 0 ? 1 : -1); }
            int ax = Math.abs(nx) > Math.abs(ny) ? (Math.abs(nx) > Math.abs(nz) ? 0 : 2) : (Math.abs(ny) > Math.abs(nz) ? 1 : 2);
            float nv = ax == 0 ? nx : ax == 1 ? ny : nz;
            o.putInt(g.getInt(b + 16)).putInt(kz).putInt(kw);
            o.putFloat(g.getFloat(b)).putFloat(g.getFloat(b + 4)).putFloat(g.getFloat(b + 8));
            o.putInt(ax * 2 + (nv > 0 ? 0 : 1));
            o.putInt(c.getInt(s + 8) & 0xFFFF);
            for (int j = 0; j < 4; j++) o.putFloat(c.getFloat(s + 16 + j * 4));
            o.putFloat(c.getFloat(s + 48)).putInt(c.getInt(s + 56));
            int al = g.getInt(b + 36);
            float ar = (al & 255) / 255f, ag = (al >> 8 & 255) / 255f, ab = (al >> 16 & 255) / 255f;
            o.putFloat(0.3f * ar * ar + 0.5f * ag * ag + 0.2f * ab * ab).putInt(i);
        }
        o.flip();
        f.getParentFile().mkdirs();
        try (FileChannel ch = FileChannel.open(f.toPath(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) { ch.write(o); }
    }

    public static void main(String[] a) throws Exception {
        int w = Integer.parseInt(a[0]), h = Integer.parseInt(a[1]);
        File out = new File(a[2]);
        new File(out, "ref").mkdirs();
        String[] sources = a[3].split(";");
        String[] modes = a.length > 4 ? a[4].split(";") : MODES.keySet().toArray(new String[0]);
        int refFrames = Integer.getInteger("recon.refFrames", 160);
        String dumpDir = System.getProperty("recon.dump");
        boolean floor = !Boolean.getBoolean("recon.noFloor"), refOnly = Boolean.getBoolean("recon.refOnly"), png = Boolean.getBoolean("recon.png");
        Map<String, double[]> tot = new LinkedHashMap<>();
        try (VulkanContext ctx = VulkanContext.create(false); PrintWriter csv = new PrintWriter(new File(out, "recon.csv"))) {
            csv.println("source,mode,test,frame,psnr,gpu_ms,primary_ms,trace_ms,resolve_ms,winners");
            for (String src : sources) {
                SceneCapture cap;
                String tag;
                double yaw = 0;                                         // s-0565: "file.rtcap#90" = the captured camera turned by 90 degrees
                int hash = src.indexOf('#');
                if (hash >= 0) { yaw = Double.parseDouble(src.substring(hash + 1)); src = src.substring(0, hash); }
                if (src.endsWith(".rtcap")) { cap = SceneCapture.read(Path.of(src)); tag = new File(src).getName().replace(".rtcap", "") + (hash >= 0 ? "_y" + (int) yaw : ""); }
                else { String[] q = src.split("@"); cap = CaptureBench.make(q[0], q.length > 1 ? Integer.parseInt(q[1]) : 0); tag = src.replace('@', '_'); }
                try (RtRenderer rt = new RtRenderer(ctx, w, h)) {
                    rt.setAtlas(cap.atlasRgba(), cap.atlasW, cap.atlasH);
                    ByteBuffer pn = cap.pbrNormalRgba(), ps = cap.pbrSpecRgba();
                    if (pn != null && ps != null) rt.setPbrAtlas(pn, ps, cap.atlasW, cap.atlasH);
                    for (SceneCapture.Section s : cap.sections) rt.putSection(s.key, s.sx << 4, s.sy << 4, s.sz << 4, s.verts, s.nOpaque, s.nCutout);
                    FrameParams start = cap.params.copy();
                    if (pn == null || ps == null) start.pbrFlags &= ~5;
                    if (!src.endsWith(".rtcap")) start.lodStart = 24f;                   // the live default
                    start.fogDensity = Float.parseFloat(System.getProperty("recon.fog", "0"));
                    start.time = 1f;
                    if (yaw != 0) {
                        double c = Math.cos(Math.toRadians(yaw)), sn = Math.sin(Math.toRadians(yaw));
                        start.forward = rot(start.forward, c, sn); start.right = rot(start.right, c, sn); start.up = rot(start.up, c, sn);
                    }
                    String rk = tag + "_" + w + "x" + h + "_";
                    byte[] refCold = reference(rt, start, w, h, new File(out, "ref/" + rk + "cold.bin"), refFrames,
                        dumpDir == null ? null : new File(dumpDir, tag + "_ref.bin"));
                    List<byte[]> refMove = new ArrayList<>();
                    if (dumpDir == null) for (int m : MOVE_AT) {
                        FrameParams p = start.copy();
                        pose(p, start, m);
                        refMove.add(reference(rt, p, w, h, new File(out, "ref/" + rk + "m" + m + ".bin"), refFrames, null));
                    }
                    if (refOnly) continue;
                    for (String mode : modes) {
                        Consumer<FrameParams> f = MODES.get(mode);
                        if (f == null) throw new IllegalArgumentException("unknown mode " + mode);
                        FrameParams p = start.copy();
                        f.accept(p);
                        // ---- cold start
                        rt.resetCache();
                        StringBuilder sb = new StringBuilder();
                        double sum = 0, trace = 0, late = 0;
                        int ci = 0;
                        double[] acc = tot.computeIfAbsent(mode, k -> new double[64]);
                        for (int i = 1; i <= COLD[COLD.length - 1]; i++) {
                            ByteBuffer img = rt.render(p);
                            sum += rt.gpuMs[4]; trace += rt.gpuMs[2];
                            if (i > 32) late += rt.gpuMs[4];
                            if (i == COLD[ci]) {
                                byte[] im = grab(img, w * h * 4);
                                double q = psnr(im, refCold);
                                sb.append(String.format(Locale.ROOT, " %5.2f", q));
                                acc[ci] += q;
                                csv.printf(Locale.ROOT, "%s,%s,cold,%d,%.3f,%.3f,%.3f,%.3f,%.3f,%d%n", tag, mode, i, q, rt.gpuMs[4], rt.gpuMs[1], rt.gpuMs[2], rt.gpuMs[3], rt.winnerCount());
                                if (png && (i == 1 || i == 4 || i == 64)) ImageIO.write(Harness.toImage(ByteBuffer.wrap(im), w, h), "png", new File(out, tag + "_" + mode + "_cold" + i + ".png"));
                                if (dumpDir != null && i <= 256) dump(rt, p, w, h, new File(dumpDir, tag + "_" + mode + "_f" + i + ".bin"));
                                ci++;
                            }
                        }
                        double q4 = sum / 64, lateMs = late / 32;
                        acc[10] += q4; acc[11] += trace / 64; acc[12] += lateMs;
                        String fl = "";
                        if (floor) {
                            FrameParams c = p.copy();
                            c.adaptiveTarget = 0.01f; c.historyCap = 4000; c.adaptiveMaxPaths = 15;
                            ByteBuffer img = null;
                            for (int i = 0; i < 120; i++) img = rt.render(c);
                            byte[] im = grab(img, w * h * 4);
                            double q = psnr(im, refCold);
                            acc[20] += q;
                            fl = String.format(Locale.ROOT, " floor %5.2f", q);
                            if (png) ImageIO.write(Harness.toImage(ByteBuffer.wrap(im), w, h), "png", new File(out, tag + "_" + mode + "_floor.png"));
                        }
                        // ---- moving
                        StringBuilder mv = new StringBuilder();
                        double ms = 0, mt = 0, mp = 0, mr = 0, worst = 0;
                        if (dumpDir == null) {
                            rt.resetCache();
                            for (int i = 0; i < 20; i++) rt.render(p);
                            int mi = 0;
                            double qs = 0;
                            for (int i = 1; i <= MOVE_FRAMES; i++) {
                                pose(p, start, i);
                                ByteBuffer img = rt.render(p);
                                ms += rt.gpuMs[4]; mt += rt.gpuMs[2]; mp += rt.gpuMs[1]; mr += rt.gpuMs[3];
                                worst = Math.max(worst, rt.gpuMs[4]);
                                if (i == MOVE_AT[mi]) {
                                    byte[] im = grab(img, w * h * 4);
                                    double q = psnr(im, refMove.get(mi));
                                    qs += q;
                                    mv.append(String.format(Locale.ROOT, " %5.2f", q));
                                    csv.printf(Locale.ROOT, "%s,%s,moving,%d,%.3f,%.3f,%.3f,%.3f,%.3f,%d%n", tag, mode, i, q, rt.gpuMs[4], rt.gpuMs[1], rt.gpuMs[2], rt.gpuMs[3], rt.winnerCount());
                                    if (png && i == MOVE_FRAMES) ImageIO.write(Harness.toImage(ByteBuffer.wrap(im), w, h), "png", new File(out, tag + "_" + mode + "_move.png"));
                                    mi++;
                                    if (mi == MOVE_AT.length) break;
                                }
                            }
                            acc[30] += qs / MOVE_AT.length; acc[31] += ms / MOVE_FRAMES; acc[32] += mt / MOVE_FRAMES; acc[33] += mp / MOVE_FRAMES; acc[34] += mr / MOVE_FRAMES; acc[35] += worst;
                        }
                        acc[40]++;
                        System.out.printf(Locale.ROOT, "[recon] %-10s %-20s cold[1,2,4,8,16,32,64]%s%s | cold gpu avg %.2f (trace %.2f) late %.2f | moving%s gpu %.2f trace %.2f max %.2f%n",
                            tag, mode, sb, fl, q4, trace / 64, lateMs, mv, ms / MOVE_FRAMES, mt / MOVE_FRAMES, worst);
                    }
                }
            }
            for (var e : tot.entrySet()) {
                double[] v = e.getValue();
                double n = Math.max(1, v[40]);
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < COLD.length; i++) sb.append(String.format(Locale.ROOT, " %5.2f", v[i] / n));
                System.out.printf(Locale.ROOT, "[recon] MEAN %-20s cold%s floor %5.2f | cold gpu %.2f trace %.2f settled %.2f | moving psnr %5.2f gpu %.2f (primary %.2f trace %.2f resolve %.2f) worst %.2f%n",
                    e.getKey(), sb, v[20] / n, v[10] / n, v[11] / n, v[12] / n, v[30] / n, v[31] / n, v[33] / n, v[32] / n, v[34] / n, v[35] / n);
            }
        }
        System.out.println("[recon] DONE");
        System.exit(0);
    }
}
