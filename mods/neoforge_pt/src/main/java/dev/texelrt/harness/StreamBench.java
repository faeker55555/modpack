package dev.texelrt.harness;

import dev.texelrt.scene.SceneCapture;
import dev.texelrt.vk.FrameParams;
import dev.texelrt.vk.RtRenderer;
import dev.texelrt.vk.VramPool;
import dev.texelrt.vk.VulkanContext;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.locks.LockSupport;
import java.util.zip.CRC32;

/**
 * s-0535: frame spikes while the world streams in, on CAPTURED scenes. Same call order as RtController with pipelined tracing, paced to 60 Hz so the
 * "wait" column holds what the driver costs and not the GPU time: two sections are replaced every frame (neighbour refresh), every 45 frames
 * a row of 100 sections is dropped at once (chunk border) and comes back through the upload queue, 6 per frame.
 * usage: StreamBench W H a.rtcap[,b.rtcap] [frames]      -Dstream.modes=dedicated,pool
 */
public final class StreamBench {
    public static void main(String[] a) throws Exception {
        int w = Integer.parseInt(a[0]), h = Integer.parseInt(a[1]), frames = a.length > 3 ? Integer.parseInt(a[3]) : 600;
        try (VulkanContext ctx = VulkanContext.create(false)) {
            for (String f : a[2].split(",")) {
                SceneCapture cap = SceneCapture.read(Path.of(f));
                String tag = Path.of(f).getFileName().toString().replace(".rtcap", "");
                System.out.println("[stream] === " + tag + ": " + SceneCapture.describe(cap));
                for (String m : System.getProperty("stream.modes", "dedicated,pool").split(",")) {
                    VramPool.enabled = m.equals("pool");
                    try (RtRenderer rt = new RtRenderer(ctx, w, h)) { run(rt, cap, tag, m, frames); }
                }
            }
        }
        System.out.println("[stream] DONE");
        System.exit(0);
    }

    static void put(RtRenderer rt, SceneCapture.Section s) {
        rt.putSection(s.key, s.sx << 4, s.sy << 4, s.sz << 4, s.verts, s.nOpaque, s.nCutout);
    }

    static void run(RtRenderer rt, SceneCapture cap, String tag, String mode, int frames) throws Exception {
        rt.setAtlas(cap.atlasRgba(), cap.atlasW, cap.atlasH);
        ByteBuffer pn = cap.pbrNormalRgba(), ps = cap.pbrSpecRgba();
        FrameParams p = cap.params.copy();
        if (pn != null && ps != null) rt.setPbrAtlas(pn, ps, cap.atlasW, cap.atlasH); else p.pbrFlags &= ~5;
        rt.setEntities(null, 0);
        List<SceneCapture.Section> all = new ArrayList<>(cap.sections);
        Collections.shuffle(all, new Random(5));
        long l0 = System.nanoTime();
        for (SceneCapture.Section s : all) put(rt, s);
        double loadMs = (System.nanoTime() - l0) / 1e6;
        double x0 = p.camX, z0 = p.camZ;
        for (int f = 0; f < 60; f++) { rt.finishFrame(); rt.submitFrame(p, true); }

        double[][] t = new double[4][frames];                       // wait, stream, submit, total
        double gpu = 0, as = 0;
        ArrayDeque<SceneCapture.Section> back = new ArrayDeque<>();
        int cur = 0, row = 0, n = all.size();
        for (int f = 0; f < frames; f++) {
            long t0 = System.nanoTime();
            rt.finishFrame();
            long t1 = System.nanoTime();
            for (int i = 0; i < 2; i++) { SceneCapture.Section s = all.get(cur++ % n); if (!back.contains(s)) put(rt, s); }
            if (f % 45 == 0) for (int i = 0; i < Math.min(100, n / 2); i++) {
                SceneCapture.Section s = all.get((row++ * 7) % n);
                if (back.contains(s)) continue;
                rt.removeSection(s.key);
                back.add(s);
            }
            for (int i = 0; i < 6 && !back.isEmpty(); i++) put(rt, back.poll());
            long t2 = System.nanoTime();
            p.camX = x0 + p.forward[0] * 0.05 * f; p.camZ = z0 + p.forward[2] * 0.05 * f;
            rt.submitFrame(p, true);
            long t3 = System.nanoTime();
            t[0][f] = (t1 - t0) / 1e6; t[1][f] = (t2 - t1) / 1e6; t[2][f] = (t3 - t2) / 1e6; t[3][f] = (t3 - t0) / 1e6;
            double[] g = rt.gpuMs;
            if (g.length > 0) { gpu += g[g.length - 1]; as += g[0]; }
            long next = t0 + 16_666_667L;
            while (System.nanoTime() < next) LockSupport.parkNanos(Math.max(1, next - System.nanoTime()));
        }
        while (!back.isEmpty()) put(rt, back.poll());
        String[] nm = {"wait", "stream", "submit", "TOTAL cpu"};
        for (int k = 0; k < 4; k++) {
            double[] s = t[k].clone();
            Arrays.sort(s);
            int over = 0; for (double v : s) if (v > 8.0) over++;
            System.out.printf(Locale.ROOT, "[stream] %-15s %-9s %-9s mean %6.2f  p50 %6.2f  p95 %6.2f  p99 %6.2f  max %7.2f ms   frames > 8 ms: %d of %d%n",
                tag, mode, nm[k], Arrays.stream(s).average().orElse(0), s[frames / 2], s[(int) (frames * 0.95)], s[(int) (frames * 0.99)], s[frames - 1], over, frames);
        }
        p.camX = x0; p.camZ = z0;
        StringBuilder crc = new StringBuilder();
        for (int v = 1; v <= 3; v++) {                                 // albedo, normals, texel ids: must not depend on where the geometry lives
            p.debugView = v;
            ByteBuffer img = null;
            for (int i = 0; i < 3; i++) img = rt.render(p);
            CRC32 c = new CRC32();
            c.update(img.duplicate());
            crc.append(String.format(" view%d=%08x", v, c.getValue()));
        }
        System.out.printf(Locale.ROOT, "[stream] %-15s %-9s load %.0f ms, gpu %.2f ms (AS %.2f)%s, geometry%s%n", tag, mode, loadMs, gpu / frames, as / frames, rt.vramStats(), crc);
    }
}
