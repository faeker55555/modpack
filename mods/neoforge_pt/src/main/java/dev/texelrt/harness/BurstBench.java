package dev.texelrt.harness;

import dev.texelrt.scene.SceneCapture;
import dev.texelrt.vk.FrameParams;
import dev.texelrt.vk.RtRenderer;
import dev.texelrt.vk.VulkanContext;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

/**
 * s-0535: GPU frame time when many texels appear at once, on CAPTURED scenes at the settings of the Quality preset: a quick look around (180 degrees in 20 frames,
 * rest 25 frames, back) and a cut to an empty cache (teleport). Quality is the PSNR against a converged picture n frames after the turn has stopped.
 * usage: BurstBench W H a.rtcap[,b.rtcap] budgetMs[,budgetMs...]        budget 0 = no limit
 */
public final class BurstBench {
    static final int[] AFTER = {1, 2, 4, 8, 16, 24};

    static void yaw(FrameParams p, FrameParams o, double deg) {
        double c = Math.cos(Math.toRadians(deg)), s = Math.sin(Math.toRadians(deg));
        float[][] in = {o.forward, o.right, o.up}, out = {p.forward, p.right, p.up};
        for (int i = 0; i < 3; i++) { out[i][0] = (float) (in[i][0] * c - in[i][2] * s); out[i][1] = in[i][1]; out[i][2] = (float) (in[i][0] * s + in[i][2] * c); }
    }

    static double psnr(byte[] a, byte[] b) {
        double e = 0; int n = 0;
        for (int i = 0; i < a.length; i++) if ((i & 3) != 3) { double d = (a[i] & 255) - (b[i] & 255); e += d * d; n++; }
        return 10 * Math.log10(255.0 * 255.0 / Math.max(e / n, 1e-9));
    }

    static byte[] grab(ByteBuffer b) { byte[] r = new byte[b.remaining()]; b.duplicate().get(r); return r; }

    public static void main(String[] a) throws Exception {
        int w = Integer.parseInt(a[0]), h = Integer.parseInt(a[1]);
        try (VulkanContext ctx = VulkanContext.create(false)) {
            for (String f : a[2].split(",")) {
                SceneCapture cap = SceneCapture.read(Path.of(f));
                String tag = Path.of(f).getFileName().toString().replace(".rtcap", "");
                try (RtRenderer rt = new RtRenderer(ctx, w, h)) {
                    rt.setAtlas(cap.atlasRgba(), cap.atlasW, cap.atlasH);
                    ByteBuffer pn = cap.pbrNormalRgba(), ps = cap.pbrSpecRgba();
                    if (pn != null && ps != null) rt.setPbrAtlas(pn, ps, cap.atlasW, cap.atlasH);
                    for (SceneCapture.Section s : cap.sections) rt.putSection(s.key, s.sx << 4, s.sy << 4, s.sz << 4, s.verts, s.nOpaque, s.nCutout);
                    rt.setEntities(null, 0);
                    FrameParams o = cap.params.copy();
                    if (pn == null || ps == null) o.pbrFlags &= ~5;
                    o.radianceCells = true; o.reconstruct = 1; o.fogFroxels = true; o.physicalSky = o.lightColor[0] + o.lightColor[1] > 0f; o.clouds = o.physicalSky; o.toneMap = 1;
                    o.bounces = 4; o.pathsPerTexel = 3; o.historyCap = 96; o.adaptive = true; o.adaptiveMaxPaths = 10; o.adaptiveTarget = 0.04f; o.lodStart = 32; o.adaptiveMotionThrottle = true;
                    byte[][] ref = new byte[2][];
                    for (int side = 0; side < 2; side++) {
                        FrameParams p = o.copy();
                        yaw(p, o, side * 180.0);
                        p.historyCap = 400;
                        rt.resetCache();
                        ByteBuffer img = null;
                        for (int i = 0; i < 260; i++) img = rt.render(p);
                        ref[side] = grab(img);
                    }
                    if (Boolean.getBoolean("burst.fly")) { fly(rt, o, ref[1], tag); continue; }
                    for (String bs : a[3].split(",")) {
                        float budget = Float.parseFloat(bs);
                        double[] turn = new double[8 * 20], cut = new double[4 * 6], q = new double[AFTER.length], qc = new double[AFTER.length];
                        double rest = 0; int nt = 0, nc = 0, nr = 0;
                        FrameParams p = o.copy();
                        p.adaptiveBudgetMs = budget;
                        rt.resetCache();
                        for (int i = 0; i < 90; i++) rt.render(p);
                        for (int k = 0; k < 8; k++) {                         // the cache keeps what it has seen, so drop it every second swing: new places
                            if (k % 2 == 0) { rt.resetCache(); for (int i = 0; i < 40; i++) rt.render(p); }
                            for (int i = 1; i <= 20; i++) { yaw(p, o, (k % 2) * 180.0 + i * 9.0); rt.render(p); turn[nt++] = rt.gpuMs[rt.gpuMs.length - 1]; }
                            yaw(p, o, ((k + 1) % 2) * 180.0);
                            for (int i = 1, j = 0; i <= 25; i++) {
                                ByteBuffer img = rt.render(p);
                                rest += rt.gpuMs[rt.gpuMs.length - 1]; nr++;
                                if (j < AFTER.length && i == AFTER[j]) q[j++] += psnr(grab(img), ref[(k + 1) % 2]) / 8;
                            }
                        }
                        for (int k = 0; k < 4; k++) {
                            yaw(p, o, 0);
                            rt.render(p);
                            rt.resetCache();
                            for (int i = 1, j = 0; i <= 24; i++) {
                                ByteBuffer img = rt.render(p);
                                if (i <= 6) cut[nc++] = rt.gpuMs[rt.gpuMs.length - 1];
                                if (j < AFTER.length && i == AFTER[j]) qc[j++] += psnr(grab(img), ref[0]) / 4;
                            }
                        }
                        String stats = rt.pathStats();
                        Arrays.sort(turn); Arrays.sort(cut);
                        System.out.printf(Locale.ROOT, "[burst] %-15s limit %4.1f ms | turn gpu mean %5.2f p95 %5.2f max %5.2f | teleport p50 %5.2f max %5.2f | rest %5.2f | dB after turn %s | after teleport %s | %s%n",
                            tag, budget, Arrays.stream(turn).average().orElse(0), turn[(int) (nt * 0.95)], turn[nt - 1], cut[nc / 2], cut[nc - 1], rest / nr, fmt(q), fmt(qc), stats);
                    }
                }
            }
        }
        System.out.println("[burst] DONE");
        System.exit(0);
    }

    /** A long flight fills the texel cache: black pixels on the way (every 45th frame) and in a view first seen late in the flight, against its converged picture. */
    static void fly(RtRenderer rt, FrameParams o, byte[] ref, String tag) {
        for (String bits : System.getProperty("burst.bits", "21").split(",")) for (String lim : System.getProperty("burst.limits", "0").split(",")) {
            rt.setCacheBits(Integer.parseInt(bits));
            rt.resetCache();
            FrameParams p = o.copy();
            p.adaptiveBudgetMs = Float.parseFloat(lim);
            int n = 720, dark = 0, seen = 0;
            double[] gpu = new double[n];
            for (int i = 0; i < n; i++) {                                  // two rounds of a 40 block circle, looking around
                double t = i * 4 * Math.PI / n;
                p.camX = o.camX + 40 * Math.sin(t); p.camZ = o.camZ + 40 * (1 - Math.cos(t)); p.camY = o.camY + 10 + 10 * Math.sin(t * 0.5);
                yaw(p, o, i * 2.0);
                ByteBuffer img = rt.render(p);
                gpu[i] = rt.gpuMs[rt.gpuMs.length - 1];
                if (i % 45 == 44) { byte[] g = grab(img); for (int k = 0; k < g.length; k += 4) if ((g[k] & 255) + (g[k + 1] & 255) + (g[k + 2] & 255) < 7) dark++; seen++; }
            }
            float l = p.adaptiveBudgetMs;
            p = o.copy();
            p.adaptiveBudgetMs = l;
            yaw(p, o, 180);
            StringBuilder s = new StringBuilder();
            double rest = 0;
            for (int i = 1; i <= 60; i++) {
                byte[] img = grab(rt.render(p));
                rest += rt.gpuMs[rt.gpuMs.length - 1];
                if (i == 1 || i == 10 || i == 60) s.append(String.format(Locale.ROOT, " f%d %d px %.1f dB,", i, black(img, ref), psnr(img, ref)));
            }
            double mean = Arrays.stream(gpu).average().orElse(0);
            Arrays.sort(gpu);
            System.out.printf(Locale.ROOT, "[fly] %-15s cache %4d MB limit %4s ms | flight gpu mean %5.2f p95 %5.2f max %5.2f ms, black px per frame %d | late view gpu %.2f ms, wrongly black:%s%n",
                tag, (1L << Integer.parseInt(bits)) * 64 >> 20, lim, mean, gpu[(int) (n * 0.95)], gpu[n - 1], dark / seen, rest / 60, s);
        }
    }

    static int black(byte[] a, byte[] r) {
        int n = 0;
        for (int i = 0; i < a.length; i += 4) {
            int x = (a[i] & 255) + (a[i + 1] & 255) + (a[i + 2] & 255), y = (r[i] & 255) + (r[i + 1] & 255) + (r[i + 2] & 255);
            if (y > 60 && x < y / 5) n++;
        }
        return n;
    }

    static String fmt(double[] v) { StringBuilder b = new StringBuilder(); for (double d : v) b.append(String.format(Locale.ROOT, "%.1f ", d)); return b.toString().trim(); }
}
