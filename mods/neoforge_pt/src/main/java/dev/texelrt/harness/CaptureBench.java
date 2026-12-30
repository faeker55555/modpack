package dev.texelrt.harness;

import dev.texelrt.scene.SceneCapture;
import dev.texelrt.vk.FrameParams;
import dev.texelrt.vk.RtRenderer;
import dev.texelrt.vk.VulkanContext;

import javax.imageio.ImageIO;
import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.stream.IntStream;

/**
 * Frame-time benchmark on a CAPTURED Minecraft scene (headless, no Minecraft, deterministic).
 *
 * A capture is written by the mod itself (F7 or "Capture scene" in the F8 options screen): the meshed 16^3 sections of
 * the world around the player, the block atlas, the camera and the FrameParams of that moment. This runner replays
 * that scene through {@link RtRenderer} at the captured camera (static) and with a slowly moving / turning camera,
 * sweeping a few quality settings, and prints per-stage GPU and CPU times plus a CSV. Because the geometry, the atlas,
 * the camera and the captured flags are identical for every run of the same file, two tracer versions (or two GPU
 * drivers) can be compared directly.
 *
 * usage: CaptureBench &lt;width&gt; &lt;height&gt; &lt;outDir&gt; &lt;source[,source...]&gt; [warmFrames] [measureFrames]
 *   source = path to a .rtcap file, or  make:&lt;preset&gt;:&lt;file.rtcap&gt;  to write a capture from a synthetic
 *            SceneBench preset (presets: plains, forest, caves, city, mega) and benchmark that file (round-trip test)
 * run via: HARNESS_MAIN=CaptureBench JAVA_OPTS='-Xmx3g -XX:MaxDirectMemorySize=3g' bash harness.sh 960 540 cap_out scene.rtcap
 */
public final class CaptureBench {
    static final String HEADER = "capture,view,mode,config,width,height,wall_ms,gpu_ms,as_ms,primary_ms,trace_ms,resolve_ms,"
        + "cpu_inst_lights,cpu_ubo,cpu_record,cpu_submit,cpu_wait,cpu_ts,mob_ms,host_ms,lights,lights_truncated,entity_tris,winners";

    static final class Cam {
        double x, y, z;
        float[] fwd, right, up;

        Cam(double x, double y, double z, float[] fwd, float[] right, float[] up) {
            this.x = x; this.y = y; this.z = z;
            this.fwd = fwd; this.right = right; this.up = up;
        }
    }

    /** s-0361: rows per "view/config" across all captures, for the composite (all scenes averaged) line. */
    static final java.util.Map<String, List<Row>> COMPOSITE = new java.util.LinkedHashMap<>();

    /** Prints the captured FrameParams (public non-array fields) and the section / triangle distance histogram. */
    static void dumpParams(SceneCapture cap, String name) {
        StringBuilder sb = new StringBuilder("[capbench] params " + new File(name).getName() + ":");
        for (java.lang.reflect.Field f : FrameParams.class.getFields()) {
            try {
                Object v = f.get(cap.params);
                if (v == null || v.getClass().isArray()) continue;
                sb.append(' ').append(f.getName()).append('=').append(v);
            } catch (Exception ignored) { }
        }
        System.out.println(sb);
        double cx = cap.params.camX, cy = cap.params.camY, cz = cap.params.camZ;
        long[] tris = new long[9], secs = new long[9];
        long cutT = 0, opqT = 0;
        for (SceneCapture.Section s : cap.sections) {
            double dx = (s.sx << 4) + 8 - cx, dy = (s.sy << 4) + 8 - cy, dz = (s.sz << 4) + 8 - cz;
            int b = Math.min(8, (int) (Math.sqrt(dx * dx + dy * dy + dz * dz) / 32));
            secs[b]++; tris[b] += s.nOpaque + s.nCutout;
            cutT += s.nCutout; opqT += s.nOpaque;
        }
        System.out.println("[capbench] dist hist (32-block bins) sections " + java.util.Arrays.toString(secs) + " tris " + java.util.Arrays.toString(tris)
            + " opaqueTris " + opqT + " cutoutTris " + cutT + " cam y " + cy);
    }

    static void printComposite() {
        for (var e : COMPOSITE.entrySet()) {
            List<Row> rs = e.getValue();
            if (rs.size() < 2 || !e.getKey().endsWith("/captured")) continue;
            double wall = 0, gpu = 0, cpu = 0;
            double[] st = new double[RtRenderer.GPU_STAGES.length];
            StringBuilder per = new StringBuilder();
            for (Row r : rs) {
                wall += r.wall; gpu += r.gpu; cpu += r.cpu[0] + r.cpu[1] + r.cpu[2] + r.cpu[3] + r.cpu[4];
                for (int k = 0; k < st.length; k++) st[k] += r.stage[k];
                per.append(String.format(Locale.ROOT, " %.2f/%.2f", r.wall, r.gpu));
            }
            int n = rs.size();
            System.out.printf(Locale.ROOT, "[capbench] COMPOSITE %-16s n=%d  wall %.3f ms (%.1f fps)  gpu %.3f ms | AS %.3f prim %.3f trace %.3f resolve %.3f | per-scene wall/gpu:%s%n",
                e.getKey(), n, wall / n, 1000.0 * n / wall, gpu / n, st[0] / n, st[1] / n, st[2] / n, st[3] / n, per);
        }
    }

    record Cfg(String name, Consumer<FrameParams> f, int w, int h) {}

    static final class Row {
        String name;
        int w, h;
        double wall, gpu;
        double[] stage = new double[RtRenderer.GPU_STAGES.length];
        double[] cpu = new double[RtRenderer.CPU_STAGES.length];
        int lights, cand, entTris, winners;
        boolean truncated;
    }

    // ------------------------------------------------------------------ main
    public static void main(String[] args) throws Exception {
        int w = args.length > 0 ? Integer.parseInt(args[0]) : 960;
        int h = args.length > 1 ? Integer.parseInt(args[1]) : 540;
        File outDir = new File(args.length > 2 ? args[2] : "cap_out");
        String srcArg = args.length > 3 ? args[3] : "";
        int warm = args.length > 4 ? Integer.parseInt(args[4]) : 24;
        int meas = args.length > 5 ? Integer.parseInt(args[5]) : 40;
        if (srcArg.isBlank()) {
            System.out.println("[capbench] usage: CaptureBench <width> <height> <outDir> <capture.rtcap[,more]|make:preset:file.rtcap> [warm] [measure]");
            System.exit(2);
        }
        outDir.mkdirs();
        List<String> sources = new ArrayList<>();
        for (String s : srcArg.split(",")) if (!s.isBlank()) sources.add(s.trim());
        try (VulkanContext ctx = VulkanContext.create(false);
             PrintWriter csv = new PrintWriter(new File(outDir, "capture_bench.csv"))) {
            csv.println(HEADER);
            System.out.println("[capbench] device: " + ctx.deviceName + "  base " + w + "x" + h + "  warm " + warm + " measure " + meas);
            for (String s : sources) {
                SceneCapture cap;
                String tag;
                if (s.startsWith("make:")) {
                    String[] parts = s.split(":", 3);
                    if (parts.length < 3) {
                        System.out.println("[capbench] bad make source: " + s);
                        continue;
                    }
                    cap = make(parts[1]);
                    cap.write(Path.of(parts[2]));
                    System.out.println("[capbench] wrote capture " + parts[2] + ": " + SceneCapture.describe(cap));
                    tag = baseName(parts[2]);
                } else {
                    cap = SceneCapture.read(Path.of(s));
                    tag = baseName(s);
                }
                System.out.println("[capbench] === " + SceneCapture.describe(cap));
                if (Boolean.getBoolean("capbench.dump")) dumpParams(cap, s);
                try (RtRenderer rt = new RtRenderer(ctx, w, h)) {
                    runCapture(rt, cap, tag, w, h, warm, meas, outDir, csv);
                }
            }
            printComposite();
            System.out.println("[capbench] DONE");
        }
        System.exit(0);
    }

    private static String baseName(String path) {
        String n = new File(path).getName();
        return n.endsWith(".rtcap") ? n.substring(0, n.length() - 6) : n;
    }

    // ------------------------------------------------------------------ one capture
    static void runCapture(RtRenderer rt, SceneCapture cap, String tag, int w, int h, int warm, int meas,
                           File outDir, PrintWriter csv) throws Exception {
        ByteBuffer atlas = cap.atlasRgba();
        if (atlas == null) throw new IllegalStateException("capture " + tag + " has no block atlas");
        rt.setAtlas(atlas, cap.atlasW, cap.atlasH);
        ByteBuffer pbrN = cap.pbrNormalRgba(), pbrS = cap.pbrSpecRgba();
        boolean havePbr = pbrN != null && pbrS != null;
        if (havePbr) rt.setPbrAtlas(pbrN, pbrS, cap.atlasW, cap.atlasH);
        if (!havePbr && (cap.params.pbrFlags & 5) != 0) {
            System.out.println("[capbench] note: capture has no labPBR atlases -> material / emission flags cleared (pbrFlags "
                + cap.params.pbrFlags + " -> " + (cap.params.pbrFlags & ~5) + ")");
        }
        boolean upStats = Boolean.getBoolean("capbench.uploadStats");
        long t0 = System.nanoTime();
        double[] secMs = upStats ? new double[cap.sections.size()] : null;
        double[] secTris = upStats ? new double[cap.sections.size()] : null;
        int si = 0;
        for (SceneCapture.Section s : cap.sections) {
            long a = System.nanoTime();
            rt.putSection(s.key, s.sx << 4, s.sy << 4, s.sz << 4, s.verts, s.nOpaque, s.nCutout);
            if (upStats) { secMs[si] = (System.nanoTime() - a) / 1e6; secTris[si] = s.nOpaque + s.nCutout; si++; }
        }
        System.out.printf(Locale.ROOT, "[capbench] uploaded %d sections, %,d triangles, %d lights candidates; %.1f s (BLAS builds)%n",
            rt.sectionCount(), rt.triangleCount(), rt.lightCandidates(), (System.nanoTime() - t0) / 1e9);
        if (upStats) printUploadStats(secMs, secTris);
        rt.setEntities(null, 0);
        // s-0365: optional inert synthetic entity geometry (alpha-rejected at the chosen atlas uv), to measure the per-frame
        // entity BLAS rebuild + traversal cost that the live game pays and this bench otherwise never exercises
        int entN = Integer.getInteger("capbench.entities", 0);
        if (entN > 0) {
            ByteBuffer at = cap.atlasRgba();
            float au = 0.5f, av = 0.5f;
            outer:
            for (int y = 0; y < cap.atlasH; y += 2) {
                for (int x = 0; x < cap.atlasW; x += 2) {
                    if ((at.get((y * cap.atlasW + x) * 4 + 3) & 0xFF) == 0) { au = (x + 0.5f) / cap.atlasW; av = (y + 0.5f) / cap.atlasH; break outer; }
                }
            }
            ByteBuffer eb = ByteBuffer.allocateDirect(entN * 3 * RtRenderer.VERTEX_SIZE).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            java.util.Random rnd = new java.util.Random(7);
            for (int t = 0; t < entN; t++) {
                float ex = (rnd.nextFloat() - 0.5f) * 24f, ey = (rnd.nextFloat() - 0.5f) * 4f, ez = (rnd.nextFloat() - 0.5f) * 24f;
                for (int k = 0; k < 3; k++) {
                    eb.putFloat(ex + (k == 1 ? 0.3f : 0f)).putFloat(ey + (k == 2 ? 0.3f : 0f)).putFloat(ez);
                    eb.putFloat(au).putFloat(av).putInt(0xFFFFFFFF).putInt(0x400).putInt(0x0F0F);
                }
            }
            eb.clear();
            rt.setEntities(eb, entN);
            System.out.printf(Locale.ROOT, "[capbench] inert entity BLAS: %,d triangles at uv %.4f,%.4f (alpha 0)%n", entN, au, av);
        }
        System.out.printf(Locale.ROOT, "[capbench] promoted %,d of %,d cutout triangles to opaque geometry%n", rt.promotedTris, rt.cutoutTrisSeen);

        FrameParams cp = cap.params;
        Cam start = new Cam(cp.camX, cp.camY, cp.camZ, cp.forward.clone(), cp.right.clone(), cp.up.clone());
        List<Cfg> cfgs = new ArrayList<>();
        cfgs.add(new Cfg("captured", q -> { }, 0, 0));
        cfgs.add(new Cfg("captured fixed 2spp", q -> { q.adaptive = false; q.pathsPerTexel = 2; }, 0, 0));
        cfgs.add(new Cfg("captured paths=1", q -> { q.adaptive = false; q.pathsPerTexel = 1; }, 0, 0));
        cfgs.add(new Cfg("captured bounces=1", q -> q.bounces = 1, 0, 0));
        cfgs.add(new Cfg("captured maxDist=128", q -> q.maxDistance = 128, 0, 0));
        cfgs.add(new Cfg("captured water off", q -> q.pbrFlags &= ~FrameParams.FLAG_WATER, 0, 0));
        cfgs.add(new Cfg("captured water steps=0", q -> q.waterSteps = 0, 0, 0));
        cfgs.add(new Cfg("captured water physical", q -> q.waterVanilla = false, 0, 0));
        cfgs.add(new Cfg("captured water refract", q -> { q.waterVanilla = false; q.waterRefraction = true; }, 0, 0));
        cfgs.add(new Cfg("captured water steps=12", q -> { q.waterSteps = 12; q.waterSunSamples = 2; }, 0, 0));
        cfgs.add(new Cfg("captured 1280x720", q -> { }, 1280, 720));
        cfgs.add(new Cfg("captured 1920x1080", q -> { }, 1920, 1080));
        cfgs.add(new Cfg("captured 2560x1440", q -> { }, 2560, 1440));

        List<Row> rows = new ArrayList<>();
        final boolean quick = Boolean.getBoolean("capbench.quick");
        // s-0364: -Dcapbench.tpb=16,8,4 replaces the config list with a texelsPerBlock sweep at the base resolution (static view only)
        String tpbArg = System.getProperty("capbench.tpb");
        if (tpbArg != null && !tpbArg.isBlank()) {
            cfgs.clear();
            for (String t : tpbArg.split(",")) {
                final float tv = Float.parseFloat(t.trim());
                cfgs.add(new Cfg("captured tpb=" + t.trim(), q -> q.texelsPerBlock = tv, 0, 0));
            }
        }
        // s-0458: -Dcapbench.lod=24,8,4 replaces the config list with a texel-LOD sweep (start distance in blocks; first entry 0 = LOD off reference)
        String lodArg = System.getProperty("capbench.lod");
        if (lodArg != null && !lodArg.isBlank()) {
            cfgs.clear();
            for (String t : lodArg.split(",")) {
                final float lv = Float.parseFloat(t.trim());
                cfgs.add(new Cfg("captured lod=" + t.trim(), q -> q.lodStart = lv, 0, 0));
            }
        }
        final boolean resOnly = "res".equals(System.getProperty("capbench.only"));
        final boolean waterOnly = "water".equals(System.getProperty("capbench.only"));
        for (String view : new String[]{"static", "moving"}) {
            boolean moving = view.equals("moving");
            for (Cfg cfg : cfgs) {
                if ((tpbArg != null && !tpbArg.isBlank()) || (lodArg != null && !lodArg.isBlank())) {
                    if (moving) continue;
                } else if (resOnly) {
                    if (moving || !(cfg.name().equals("captured") || cfg.w() > 0)) continue;
                } else if (quick && !cfg.name().equals("captured")) continue;
                if (waterOnly && moving) continue;
                if (waterOnly && !(cfg.name().equals("captured") || cfg.name().startsWith("captured water"))) continue;
                if (moving && !(cfg.name().equals("captured") || cfg.name().equals("captured fixed 2spp")
                    || cfg.name().equals("captured bounces=1") || cfg.name().equals("captured maxDist=128"))) continue;
                File img = !moving && (cfg.name().equals("captured") || cfg.name().startsWith("captured water") || cfg.name().startsWith("captured lod="))
                    ? new File(outDir, tag + "_" + cfg.name().replace(' ', '_').replace("=", "") + ".png") : null;
                Row r = measure(rt, cap, havePbr, start, new Cfg(cfg.name() + (moving ? " [moving]" : ""), cfg.f(), cfg.w(), cfg.h()),
                    w, h, moving, warm, meas, img);
                rows.add(r);
                COMPOSITE.computeIfAbsent(view + "/" + cfg.name(), k -> new ArrayList<>()).add(r);
                System.out.println("[capbench] " + tag + "/" + view + " " + fmt(r));
                csv.printf(Locale.ROOT, "%s,%s,%s,%s,%d,%d,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%d,%b,%d,%d%n",
                    tag, view, moving ? "moving" : "static", cfg.name(), r.w, r.h, r.wall, r.gpu,
                    r.stage[0], r.stage[1], r.stage[2], r.stage[3],
                    r.cpu[0], r.cpu[1], r.cpu[2], r.cpu[3], r.cpu[4], r.cpu[5], 0.0, 0.0,
                    r.lights, r.truncated, r.entTris, r.winners);
                csv.flush();
            }
            rt.resize(w, h);
        }
        summarize(tag, rows);
        if (Boolean.getBoolean("capbench.uploadStats")) {
            long r0 = System.nanoTime();
            for (SceneCapture.Section s : cap.sections) rt.removeSection(s.key);
            double rm = (System.nanoTime() - r0) / 1e6 / Math.max(1, cap.sections.size());
            System.out.printf(Locale.ROOT, "[capbench] removeSection: %d sections, %.3f ms each (each one vkDeviceWaitIdle)%n", cap.sections.size(), rm);
        }
    }

    // ------------------------------------------------------------------ measurement
    static Row measure(RtRenderer rt, SceneCapture cap, boolean havePbr, Cam start, Cfg cfg, int baseW, int baseH,
                       boolean moving, int warm, int meas, File imgOut) throws Exception {
        int rw = cfg.w() > 0 ? cfg.w() : baseW, rh = cfg.h() > 0 ? cfg.h() : baseH;
        rt.resize(rw, rh);
        FrameParams p = cap.params.copy();
        if (!havePbr) p.pbrFlags &= ~5;
        cfg.f().accept(p);
        double cx = start.x, cy = start.y, cz = start.z;
        float[] fwd = start.fwd.clone(), right = start.right.clone(), up = start.up.clone();
        rt.resetCache();
        Row r = new Row();
        r.name = cfg.name(); r.w = rw; r.h = rh;
        ByteBuffer img = null;
        for (int f = 0; f < warm + meas; f++) {
            if (moving) {
                // slow drift along the view direction + a slow turn, same motion the SceneBench moving rows use
                cx += fwd[0] * 0.12;
                cy += fwd[1] * 0.12;
                cz += fwd[2] * 0.12;
                float a = 0.006f, c = (float) Math.cos(a), s = (float) Math.sin(a);
                for (float[] v : new float[][]{fwd, right}) {
                    float x = v[0], z = v[2];
                    v[0] = x * c + z * s;
                    v[2] = -x * s + z * c;
                }
            }
            p.camX = cx; p.camY = cy; p.camZ = cz;
            p.forward = fwd.clone(); p.right = right.clone(); p.up = up.clone();
            img = rt.render(p);
            if (f >= warm) {
                r.wall += rt.lastFrameNanos / 1e6;
                for (int k = 0; k < r.stage.length; k++) r.stage[k] += rt.gpuMs[k];
                for (int k = 0; k < r.cpu.length; k++) r.cpu[k] += rt.cpuMs[k];
            }
        }
        r.wall /= meas;
        for (int k = 0; k < r.stage.length; k++) r.stage[k] /= meas;
        for (int k = 0; k < r.cpu.length; k++) r.cpu[k] /= meas;
        r.gpu = r.stage[r.stage.length - 1];
        r.lights = rt.lightCount();
        r.cand = rt.lightCandidates();
        r.truncated = rt.lightsTruncated();
        r.entTris = rt.entityTriangles();
        r.winners = rt.winnerCount();
        if (imgOut != null) ImageIO.write(Harness.toImage(img, rw, rh), "png", imgOut);
        if (imgOut != null && Boolean.getBoolean("capbench.upscaleTest") && !upTestDone && !moving) {
            upTestDone = true;
            upscaleTest(rt, p, Harness.toImage(img, rw, rh), rw, rh, imgOut);
        }
        return r;
    }

    static boolean upTestDone = false;

    /** s-0370: 2x upscale of the converged internal frame with the texel-aware pass vs. bilinear, both compared with a native full-res render. */
    static void upscaleTest(RtRenderer rt, FrameParams p, java.awt.image.BufferedImage low, int rw, int rh, File imgOut) throws Exception {
        int ow = rw * 2, oh = rh * 2;
        java.awt.image.BufferedImage bil = new java.awt.image.BufferedImage(ow, oh, java.awt.image.BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < oh; y++) for (int x = 0; x < ow; x++) {
            double fx = (x + 0.5) * rw / ow - 0.5, fy = (y + 0.5) * rh / oh - 0.5;
            int x0 = (int) Math.floor(fx), y0 = (int) Math.floor(fy);
            double ax = fx - x0, ay = fy - y0;
            int rgb = 0;
            for (int sh = 16; sh >= 0; sh -= 8) {
                double v = 0;
                for (int k = 0; k < 4; k++) {
                    int xx = Math.max(0, Math.min(rw - 1, x0 + (k & 1))), yy = Math.max(0, Math.min(rh - 1, y0 + (k >> 1)));
                    double wgt = ((k & 1) == 0 ? 1 - ax : ax) * ((k >> 1) == 0 ? 1 - ay : ay);
                    v += wgt * ((low.getRGB(xx, yy) >> sh) & 255);
                }
                rgb |= ((int) Math.round(v) & 255) << sh;
            }
            bil.setRGB(x, y, rgb);
        }
        long t0 = System.nanoTime();
        rt.setOutput(ow, oh, 1);
        ByteBuffer ub = rt.render(p);
        if (rt.finishedWidth() != ow || rt.finishedHeight() != oh) {
            System.out.println("[upscale] FAIL: output is " + rt.finishedWidth() + "x" + rt.finishedHeight() + ", expected " + ow + "x" + oh + " (upscaler available: " + rt.upscalerAvailable() + ")");
            return;
        }
        java.awt.image.BufferedImage tex = Harness.toImage(ub, ow, oh);
        // s-0371: the upscaler must not create colours: every output pixel has to be a copy of an internal sample. The upscale call renders one
        // more frame (temporal accumulation moves a little), so compare with the 3x3 internal neighbourhood of the pixel's source position and
        // a small per-channel tolerance; the bilinear image is measured the same way for contrast.
        System.out.println("[upscale] no-interpolation check (output pixel vs 3x3 internal neighbourhood; 'off' = max channel diff > 6): texel-aware off "
            + offNeighbourhood(tex, low, rw, rh, ow, oh, 6) + ", bilinear off " + offNeighbourhood(bil, low, rw, rh, ow, oh, 6) + " (of " + (long) ow * oh + ")");
        // pipelined API: submit, then collect
        rt.submitFrame(p, true);
        ByteBuffer ub2 = rt.finishFrame();
        boolean same = ub2 != null && rt.finishedWidth() == ow;
        rt.setOutput(ow, oh, 0);
        rt.resize(ow, oh);
        rt.resetCache();
        ByteBuffer rb = null;
        for (int f = 0; f < 150; f++) rb = rt.render(p);
        java.awt.image.BufferedImage ref = Harness.toImage(rb, ow, oh);
        String base = imgOut.getPath().replaceAll("\\.png$", "");
        ImageIO.write(bil, "png", new File(base + "_up_bilinear.png"));
        ImageIO.write(tex, "png", new File(base + "_up_texel.png"));
        ImageIO.write(ref, "png", new File(base + "_up_ref.png"));
        System.out.printf(Locale.ROOT, "[upscale] %dx%d -> %dx%d PSNR vs native: bilinear %.2f dB, texel-aware %.2f dB; pipelined submit/finish ok=%b%n",
            rw, rh, ow, oh, psnr(bil, ref), psnr(tex, ref), same);
    }

    static long offNeighbourhood(java.awt.image.BufferedImage out, java.awt.image.BufferedImage low, int rw, int rh, int ow, int oh, int tol) {
        long off = 0;
        for (int y = 0; y < oh; y++) for (int x = 0; x < ow; x++) {
            int cx = Math.min(rw - 1, x * rw / ow), cy = Math.min(rh - 1, y * rh / oh);
            int o = out.getRGB(x, y);
            boolean found = false;
            for (int dy = -1; dy <= 1 && !found; dy++) for (int dx = -1; dx <= 1 && !found; dx++) {
                int q = low.getRGB(Math.max(0, Math.min(rw - 1, cx + dx)), Math.max(0, Math.min(rh - 1, cy + dy)));
                if (Math.abs(((o >> 16) & 255) - ((q >> 16) & 255)) <= tol && Math.abs(((o >> 8) & 255) - ((q >> 8) & 255)) <= tol && Math.abs((o & 255) - (q & 255)) <= tol) found = true;
            }
            if (!found) off++;
        }
        return off;
    }

    static double psnr(java.awt.image.BufferedImage a, java.awt.image.BufferedImage b) {
        double se = 0;
        int w = a.getWidth(), h = a.getHeight();
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int pa = a.getRGB(x, y), pb = b.getRGB(x, y);
            for (int sh = 0; sh < 24; sh += 8) { double d = ((pa >> sh) & 255) - ((pb >> sh) & 255); se += d * d; }
        }
        double mse = se / (3.0 * w * h);
        return mse <= 0 ? 99.0 : 10 * Math.log10(255.0 * 255.0 / mse);
    }

    /** Per-section putSection wall time (one blocking BLAS build + fence wait each) and the fixed / per-triangle split. */
    static void printUploadStats(double[] ms, double[] tris) {
        int n = ms.length;
        double[] sorted = ms.clone();
        java.util.Arrays.sort(sorted);
        double mean = 0, st = 0;
        for (int i = 0; i < n; i++) { mean += ms[i]; st += tris[i]; }
        mean /= n;
        double mt = st / n, sxx = 0, sxy = 0;
        for (int i = 0; i < n; i++) { sxx += (tris[i] - mt) * (tris[i] - mt); sxy += (tris[i] - mt) * (ms[i] - mean); }
        double b = sxx > 0 ? sxy / sxx : 0, a = mean - b * mt;
        System.out.printf(Locale.ROOT, "[capbench] putSection: n=%d mean %.3f ms p50 %.3f p95 %.3f max %.3f | fit %.3f ms fixed + %.4f ms per 1k triangles (%.1f us/tri) | mean tris %.0f%n",
            n, mean, sorted[n / 2], sorted[(int) (n * 0.95)], sorted[n - 1], a, b * 1000, b * 1000, mt);
    }

    static String fmt(Row r) {
        return String.format(Locale.ROOT,
            "%-34s %9s | wall %6.2f gpu %6.2f | AS %5.2f prim %5.2f trace %6.2f resolve %5.2f | winners %7d (%.2f px/texel, %.1f ns/texel) | lights %d%s",
            r.name, r.w + "x" + r.h, r.wall, r.gpu, r.stage[0], r.stage[1], r.stage[2], r.stage[3],
            r.winners, r.winners > 0 ? (double) r.w * r.h / r.winners : 0.0,
            r.winners > 0 ? r.stage[2] * 1e6 / r.winners : 0.0, r.lights, r.truncated ? " (TRUNCATED at 8192)" : "");
    }

    static void summarize(String tag, List<Row> rows) {
        Row base = null;
        for (Row r : rows) if (r.name.equals("captured")) base = r;
        if (base == null) return;
        final Row b = base;
        double g = Math.max(1e-6, b.gpu);
        System.out.printf(Locale.ROOT, "[capbench] SUMMARY %s captured (static, %dx%d): gpu %.2f ms (%.2f ns/pixel) = AS-build %.0f%% | primary %.0f%% | trace %.0f%% | resolve %.0f%%; wall %.2f ms (CPU not overlapped %.2f ms); lights %d%s%n",
            tag, b.w, b.h, b.gpu, b.gpu * 1e6 / ((double) b.w * b.h), 100 * b.stage[0] / g, 100 * b.stage[1] / g, 100 * b.stage[2] / g, 100 * b.stage[3] / g,
            b.wall, b.wall - b.gpu, b.lights, b.truncated ? " (TRUNCATED at 8192)" : "");
        List<Row> abl = new ArrayList<>();
        for (Row r : rows) {
            if (r.name.startsWith("captured") && !r.name.equals("captured") && !r.name.contains("[moving]") && r.w == b.w && r.h == b.h) abl.add(r);
        }
        abl.sort((x, y) -> Double.compare(Math.abs(y.gpu - b.gpu), Math.abs(x.gpu - b.gpu)));
        for (Row r : abl) {
            System.out.printf(Locale.ROOT, "[capbench]    %-30s gpu %6.2f (%+6.2f, %+5.1f%%)  wall %6.2f (%+6.2f)%n",
                r.name, r.gpu, r.gpu - b.gpu, 100 * (r.gpu - b.gpu) / g, r.wall, r.wall - b.wall);
        }
        for (Row r : rows) {
            if (r.name.startsWith("captured ") && r.name.matches("captured \\d+x\\d+")) {
                System.out.printf(Locale.ROOT, "[capbench] SUMMARY %s resolution %s: gpu %.2f ms (%.2f ns/pixel), wall %.2f, trace %.2f resolve %.2f AS %.2f%n",
                    tag, r.w + "x" + r.h, r.gpu, r.gpu * 1e6 / ((double) r.w * r.h), r.wall, r.stage[2], r.stage[3], r.stage[0]);
            }
        }
        for (Row r : rows) {
            if (!r.name.contains("[moving]")) continue;
            Row st = null;
            for (Row s : rows) if (s.name.equals(r.name.replace(" [moving]", ""))) st = s;
            if (st != null) System.out.printf(Locale.ROOT, "[capbench] SUMMARY %s moving vs static %-22s gpu %6.2f vs %6.2f (%+.2f), wall %6.2f vs %6.2f%n",
                tag, st.name, r.gpu, st.gpu, r.gpu - st.gpu, r.wall, st.wall);
        }
    }

    // ------------------------------------------------------------------ synthetic capture (round-trip / no world needed)
    /**
     * Builds a capture file from a SceneBench preset: same geometry generator, the harness atlas and the first preset
     * camera view. Used to test the capture format without Minecraft and to have a stable benchmark scene on demand.
     */
    static SceneCapture make(String presetName) { return make(presetName, 0); }

    /** view = index into SceneBench.views (0 ground, 1 aerial, 2 cave, 3 tower where the preset has them). */
    static SceneCapture make(String presetName, int view) {
        SceneBench.Preset pr = null;
        for (SceneBench.Preset p : SceneBench.PRESETS) if (p.name().equals(presetName)) pr = p;
        if (pr == null) throw new IllegalArgumentException("unknown preset '" + presetName + "' (plains, forest, caves, city, mega)");
        SceneBench.World world = new SceneBench.World(pr);
        SceneCapture cap = new SceneCapture();
        cap.name = "preset-" + pr.name();
        cap.dimension = "texelrt:preset";
        FrameParams p = new FrameParams();
        p.tanHalfFovY = (float) Math.tan(Math.toRadians(35));
        p.lightDir = Harness.norm(new float[]{0.55f, 0.65f, 0.35f});
        p.fogBaseY = pr.sea();
        p.pbrFlags = SceneBench.FULL;
        List<SceneBench.Cam> vs = SceneBench.views(world);
        SceneBench.Cam cam = vs.get(Math.min(view, vs.size() - 1));
        SceneBench.aim(p, cam);
        p.time = 0f;
        cap.params = p;
        cap.atlasW = Harness.ATLAS;
        cap.atlasH = Harness.ATLAS;
        try {
            cap.atlasPng = SceneCapture.pngFromRgbaAlpha(Harness.atlas(), Harness.ATLAS, Harness.ATLAS);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        List<int[]> cols = new ArrayList<>();
        for (int cx = -pr.radius(); cx <= pr.radius(); cx++) {
            for (int cz = -pr.radius(); cz <= pr.radius(); cz++) cols.add(new int[]{cx, cz});
        }
        List<SceneBench.Built> built = cols.parallelStream()
            .flatMap(c -> IntStream.range(0, SceneBench.SECTIONS_Y).mapToObj(sy -> SceneBench.meshSection(world, c[0], sy, c[1])))
            .filter(Objects::nonNull).toList();
        for (SceneBench.Built b : built) {
            SceneCapture.Section s = new SceneCapture.Section();
            s.key = b.key();
            s.sx = b.ox() >> 4;
            s.sy = b.oy() >> 4;
            s.sz = b.oz() >> 4;
            s.nOpaque = b.nOpaque();
            s.nCutout = b.nCutout();
            s.verts = b.verts();
            cap.sections.add(s);
        }
        return cap;
    }
}
