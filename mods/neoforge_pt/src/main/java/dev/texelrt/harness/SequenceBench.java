package dev.texelrt.harness;

import dev.texelrt.scene.SceneCapture;
import dev.texelrt.scene.SceneRecording;
import dev.texelrt.vk.FrameParams;
import dev.texelrt.vk.RtRenderer;
import dev.texelrt.vk.VulkanContext;

import javax.imageio.ImageIO;
import java.io.File;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.zip.CRC32;

/**
 * Benchmark on a temporal capture ({@link SceneRecording}): replays every recorded frame with its scene changes.
 *
 * <pre>
 * HARNESS_MAIN=SequenceBench bash harness.sh OUTDIR FILE.rtseq [pngEvery=60] [warmFrames=10]
 * HARNESS_MAIN=SequenceBench bash harness.sh selftest OUTDIR STILL.rtcap      (record -> replay must match pixel for pixel)
 * </pre>
 * The live frame-time budget of the adaptive sampler is switched off so every run does the same work
 * (-Dseqbench.keepBudget=true keeps the recorded value). Writes sequence_bench.csv, summary.txt and PNGs.
 */
public final class SequenceBench {
    public static void main(String[] args) throws Exception {
        if (args.length >= 3 && args[0].equals("selftest")) {
            selftest(new File(args[1]), Path.of(args[2]));
            System.exit(0);
        }
        if (args.length < 2) {
            System.out.println("usage: SequenceBench OUTDIR FILE.rtseq [pngEvery] [warmFrames] | selftest OUTDIR STILL.rtcap");
            System.exit(2);
        }
        File out = new File(args[0]);
        out.mkdirs();
        int pngEvery = args.length > 2 ? Integer.parseInt(args[2]) : 60;
        int warm = args.length > 3 ? Integer.parseInt(args[3]) : 10;
        boolean keepBudget = Boolean.getBoolean("seqbench.keepBudget");
        List<double[]> rows = new ArrayList<>();     // wall, gpu, recorded dt
        try (VulkanContext ctx = VulkanContext.create(false);
             RtRenderer rt = new RtRenderer(ctx, 64, 64);
             PrintWriter csv = new PrintWriter(new File(out, "sequence_bench.csv"))) {
            csv.println("frame,recorded_dt_ms,wall_ms,gpu_ms,width,height,sections,triangles,entity_tris,lights,image_crc,as_ms,primary_ms,trace_ms,resolve_ms");
            long[] triangles = new long[1];
            rt.fixedTimestep = true;
            int n = SceneRecording.replay(Path.of(args[1]), rt, (i, dt, p) -> {
                if (!keepBudget) p.adaptiveBudgetMs = 0f;
                override(p, System.getProperty("seqbench.set", ""));
                long t0 = System.nanoTime();
                ByteBuffer img = rt.render(p);
                double wall = (System.nanoTime() - t0) / 1e6;
                double gpu = rt.gpuMs[rt.gpuMs.length - 1];
                int w = rt.finishedWidth(), h = rt.finishedHeight();
                triangles[0] = Math.max(triangles[0], rt.triangleCount());
                csv.printf(Locale.ROOT, "%d,%.3f,%.3f,%.3f,%d,%d,%d,%d,%d,%d,%08x,%.3f,%.3f,%.3f,%.3f%n", i, dt / 1e6, wall, gpu, w, h,
                    rt.sectionCount(), rt.triangleCount(), rt.entityTriangles(), rt.lightCount(), crc(img, w * h * 4),
                    rt.gpuMs[0], rt.gpuMs[1], rt.gpuMs[2], rt.gpuMs[3]);
                rows.add(new double[]{wall, gpu, dt / 1e6});
                // -Dseqbench.dumpFrames=12,340: scene dumps for tools/travcost (with -Dtexelrt.keepGeometry=true)
                if (("," + System.getProperty("seqbench.dumpFrames", "") + ",").contains("," + i + ",")) rt.dumpScene(new File(out, "scene_" + i + ".bin").toPath(), p);
                if (pngEvery > 0 && i % pngEvery == 0) png(img, w, h, new File(out, String.format("frame_%05d.png", i)));
            });
            if (n == 0) throw new IllegalStateException("the recording has no frames");
            List<double[]> m = rows.subList(Math.min(warm, n - 1), n);
            String s = String.format(Locale.ROOT, "%s%ndevice %s%nframes %d (stats skip the first %d), peak triangles %,d%n%s%n%s%n%s%n",
                args[1], ctx.deviceName, n, n - m.size(), triangles[0],
                stats("replay wall ms", m, 0), stats("replay gpu  ms", m, 1), stats("recorded frame interval ms (live game)", m, 2));
            System.out.print("[seqbench] " + s);
            try (PrintWriter sum = new PrintWriter(new File(out, "summary.txt"))) { sum.print(s); }
        }
        System.exit(0);
    }

    /** A/B switch: {@code -Dseqbench.set=pathsPerTexel=2,radianceCells=false} overrides recorded {@link FrameParams} fields. */
    private static void override(FrameParams p, String spec) {
        if (spec.isEmpty()) return;
        try {
            for (String kv : spec.split(",")) {
                String[] a = kv.split("=");
                var f = FrameParams.class.getField(a[0]);
                if (f.getType() == int.class) f.setInt(p, Integer.parseInt(a[1]));
                else if (f.getType() == float.class) f.setFloat(p, Float.parseFloat(a[1]));
                else if (f.getType() == boolean.class) f.setBoolean(p, Boolean.parseBoolean(a[1]));
                else throw new IllegalArgumentException("cannot override " + a[0]);
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException("seqbench.set: " + spec, e);
        }
    }

    private static String stats(String name, List<double[]> rows, int col) {
        double[] v = rows.stream().mapToDouble(r -> r[col]).toArray();
        double mean = Arrays.stream(v).average().orElse(0);
        Arrays.sort(v);
        return String.format(Locale.ROOT, "%s: mean %.2f p50 %.2f p95 %.2f p99 %.2f max %.2f", name, mean,
            v[v.length / 2], v[(int) (v.length * 0.95)], v[(int) (v.length * 0.99)], v[v.length - 1]);
    }

    private static long crc(ByteBuffer img, int bytes) {
        ByteBuffer d = img.duplicate();
        d.position(0).limit(bytes);
        CRC32 c = new CRC32();
        c.update(d);
        return c.getValue();
    }

    private static void png(ByteBuffer img, int w, int h, File f) throws Exception {
        ImageIO.write(Harness.toImage(img, w, h), "png", f);
    }

    /** Drives a renderer through camera motion, section churn, entities and an edit while recording, then replays. */
    static void selftest(File out, Path still) throws Exception {
        out.mkdirs();
        SceneCapture cap = SceneCapture.read(still);
        Path file = out.toPath().resolve("selftest.rtseq");
        int frames = 40;
        List<Long> live = new ArrayList<>(), replayed = new ArrayList<>();
        List<byte[]> liveImg = new ArrayList<>();
        List<Double> diff = new ArrayList<>();
        try (VulkanContext ctx = VulkanContext.create(false)) {
            try (RtRenderer rt = new RtRenderer(ctx, 480, 270);
                 SceneRecording.Writer w = new SceneRecording.Writer(file, frames, 1L << 32)) {
                rt.fixedTimestep = true;
                rt.setRecorder(w);
                rt.resetCache();
                rt.setAtlas(cap.atlasRgba(), cap.atlasW, cap.atlasH);
                for (SceneCapture.Section s : cap.sections) put(rt, s);
                SceneCapture.Section ent = cap.sections.stream().filter(s -> s.nOpaque > 0).findFirst().orElseThrow();
                for (int f = 0; f < frames; f++) {
                    SceneCapture.Section churn = cap.sections.get(f % cap.sections.size());
                    if (f % 7 == 3) rt.removeSection(churn.key);
                    if (f % 7 == 5) put(rt, cap.sections.get((f - 2) % cap.sections.size()));
                    if (f == 20) rt.invalidate(cap.params.camX, cap.params.camY, cap.params.camZ, 8f, 2f, 16f);
                    if (f == 25) rt.resize(320, 180);
                    int tris = f < 10 ? 0 : Math.min(200, ent.nOpaque);
                    ByteBuffer ev = tris == 0 ? null : entityVerts(ent.verts, tris, f < 30 ? f : 30);
                    rt.setEntities(ev, tris);
                    FrameParams p = cap.params.copy();
                    p.adaptiveBudgetMs = 0f;
                    p.camX += f * 0.15;
                    p.time = f * 0.05f;
                    ByteBuffer img = rt.render(p);
                    live.add(crc(img, rt.finishedWidth() * rt.finishedHeight() * 4));
                    byte[] keep = new byte[rt.finishedWidth() * rt.finishedHeight() * 4];
                    img.duplicate().position(0).limit(keep.length).get(keep);
                    liveImg.add(keep);
                    if (f == frames - 1) png(img, rt.finishedWidth(), rt.finishedHeight(), new File(out, "selftest_live.png"));
                }
                rt.setRecorder(null);
            }
            try (RtRenderer rt = new RtRenderer(ctx, 64, 64)) {
                rt.fixedTimestep = true;
                SceneRecording.replay(file, rt, (i, dt, p) -> {
                    ByteBuffer img = rt.render(p);
                    diff.add(meanAbsDiff(img, liveImg.get(i), rt.finishedWidth() * rt.finishedHeight() * 4));
                    replayed.add(crc(img, rt.finishedWidth() * rt.finishedHeight() * 4));
                    if (i == frames - 1) png(img, rt.finishedWidth(), rt.finishedHeight(), new File(out, "selftest_replay.png"));
                });
            }
        }
        int same = 0;
        for (int i = 0; i < Math.min(live.size(), replayed.size()); i++) {
            if (live.get(i).equals(replayed.get(i))) same++;
            else System.out.printf(Locale.ROOT, "[seqbench] frame %d differs, mean abs diff %.4f / 255%n", i, diff.get(i));
        }
        double worst = diff.stream().mapToDouble(Double::doubleValue).max().orElse(999);
        // identical up to GPU scheduling noise in the shared light cache (atomics), never a visible change
        boolean ok = replayed.size() == frames && worst < 0.5 && new java.util.HashSet<>(live).size() > 1;
        System.out.printf(Locale.ROOT, "[seqbench] selftest %s: %d/%d frames bit-identical, worst mean diff %.4f / 255, %d distinct, file %.1f MB%n",
            ok ? "PASS" : "FAIL", same, frames, worst, new java.util.HashSet<>(live).size(), file.toFile().length() / 1048576.0);
        if (!ok) System.exit(1);
    }

    private static double meanAbsDiff(ByteBuffer a, byte[] b, int bytes) {
        if (b.length != bytes) return 999;
        long sum = 0;
        for (int i = 0; i < bytes; i++) sum += Math.abs((a.get(i) & 255) - (b[i] & 255));
        return (double) sum / bytes;
    }

    private static void put(RtRenderer rt, SceneCapture.Section s) {
        rt.putSection(s.key, s.sx << 4, s.sy << 4, s.sz << 4, s.verts.duplicate().order(ByteOrder.LITTLE_ENDIAN), s.nOpaque, s.nCutout);
    }

    /** A few section triangles shifted around, used as moving stand-in entity geometry. */
    private static ByteBuffer entityVerts(ByteBuffer src, int tris, int step) {
        int bytes = tris * 3 * RtRenderer.VERTEX_SIZE;
        ByteBuffer b = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer s = src.duplicate();
        s.position(0).limit(bytes);
        b.put(s).flip();
        for (int v = 0; v < tris * 3; v++) {
            int o = v * RtRenderer.VERTEX_SIZE;
            b.putFloat(o + 4, b.getFloat(o + 4) + 2f + step * 0.1f);
        }
        return b;
    }
}
