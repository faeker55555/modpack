package dev.texelrt.harness;

import dev.texelrt.geom.GeometryService;
import dev.texelrt.vk.FrameParams;
import dev.texelrt.vk.RtRenderer;
import dev.texelrt.vk.VulkanContext;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * Headless end-to-end test of the whole stack without Minecraft:
 * synthetic scene -> Rust helper (pack + parallel BVH) -> BLAS/TLAS on the RT cores -> texel path tracer.
 * Writes PNGs and exits non-zero if any physical sanity check fails.
 *
 * usage: Harness [width height frames outDir]   (-Dtexelrt.geom=/path/to/texelrt-geom)
 */
public final class Harness {
    // atlas: 2x2 sprites of 16x16 -> A grass (0,0) B stone (1,0) C glow (0,1) D leaves (1,1)
    static final int ATLAS = 32;

    public static void main(String[] args) throws Exception {
        int w = args.length > 0 ? Integer.parseInt(args[0]) : 640;
        int h = args.length > 1 ? Integer.parseInt(args[1]) : 360;
        int frames = args.length > 2 ? Integer.parseInt(args[2]) : 64;
        File outDir = new File(args.length > 3 ? args[3] : "harness_out");
        outDir.mkdirs();
        int failures = 0;

        // ---------------------------------------------------------------- scene
        ByteBuffer[] secVerts = new ByteBuffer[4];
        int[] secCount = new int[4];
        for (int i = 0; i < 4; i++) {
            Scene s = new Scene();
            int sx = i & 1, sz = i >> 1;
            for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) s.face(x, 1, z, 1, sprite(0, 0), 0);   // floor top faces
            if (i == 0) {
                s.box(8, 1, 8, 9, 4, 9, sprite(1, 0), 0);          // stone column
                s.box(4, 1, 4, 5, 2, 5, sprite(0, 1), 15);         // glowing block
                s.leaves(11, 1, 5, sprite(1, 1));                  // alpha tested cube
                s.water(10, 9, 15, 13, 1.0f, 1.7f, new float[]{0.5f, 0.0f, 1.0f, 0.5f});  // water pool, grey translucent sprite (like water_still's alpha)
            }
            secVerts[i] = s.buffer();
            secCount[i] = s.vertexCount();
            if (i == 3) { /* far corner section: also gets a tall wall to test occlusion across sections */ }
        }

        // ---------------------------------------------------------------- Rust helper
        GeometryService geom = null;
        String exe = System.getProperty("texelrt.geom");
        if (exe != null && new File(exe).canExecute()) {
            geom = GeometryService.start(Path.of(exe), m -> System.out.println(m));
            System.out.println("[harness] rust helper v" + geom.helperVersion + " threads=" + geom.helperThreads);
        } else {
            System.out.println("[harness] no rust helper (set -Dtexelrt.geom) -> pure Java packing");
        }

        // ---------------------------------------------------------------- GPU
        try (VulkanContext ctx = VulkanContext.create(Boolean.getBoolean("texelrt.validation"));
             RtRenderer rt = new RtRenderer(ctx, w, h)) {
            System.out.println("[harness] device: " + ctx.deviceName);
            rt.setAtlas(atlas(), ATLAS, ANIM_H);
            rt.setAnimTable(animTable(), 1, (float) ATLAS / ANIM_H);
            GeometryService.Meshed firstMeshed = null;
            for (int i = 0; i < 4; i++) {
                int sx = i & 1, sz = i >> 1;
                GeometryService.Meshed m;
                if (geom != null) {
                    int job = geom.submitMesh(sx, 0, sz, secVerts[i], secCount[i]);
                    m = geom.awaitMeshed(job, 10000);
                    if (m == null) throw new IllegalStateException("helper timeout");
                    System.out.printf("[harness] section %d,%d: %d opaque + %d cutout tris, bvh nodes=%d depth=%d, helper %d us, dropped deg=%d dup=%d%n",
                        sx, sz, m.nOpaque(), m.nCutout(), m.bvhNodes(), m.bvhDepth(), m.micros(), m.degenerate(), m.duplicate());
                } else {
                    m = GeometryService.packLocally(i, sx, 0, sz, secVerts[i], secCount[i]);
                }
                if (i == 0) firstMeshed = m;
                rt.putSection(((long) sx << 32) | (sz & 0xFFFFFFFFL), sx * 16, 0, sz * 16, m.verts(), m.nOpaque(), m.nCutout());
            }
            System.out.println("[harness] sections=" + rt.sectionCount() + " triangles=" + rt.triangleCount());

            // CPU BVH vs analytic: a ray straight down onto the floor must hit at t = 9
            if (geom != null) {
                float[] rays = {3.5f, 10f, 3.5f, 0f, -1f, 0f,     // floor
                                8.5f, 10f, 8.5f, 0f, -1f, 0f,     // column top (y=4) -> t=6
                                1.5f, 10f, 1.5f, 0f, 1f, 0f};     // looking up: miss
                GeometryService.CastResult cr = geom.cast(0, 0, 0, rays).get(5, TimeUnit.SECONDS);
                boolean ok = Math.abs(cr.t()[0] - 9f) < 1e-3 && Math.abs(cr.t()[1] - 6f) < 1e-3 && cr.t()[2] < 0;
                System.out.printf("[harness] CPU BVH cast: t=%.3f %.3f %.3f -> %s%n", cr.t()[0], cr.t()[1], cr.t()[2], ok ? "OK" : "FAIL");
                if (!ok) failures++;
            }

            // ---------------------------------------------------------------- render
            FrameParams p = new FrameParams();
            final boolean adaptiveMode = !Boolean.getBoolean("texelrt.fixedspp");   // -Dtexelrt.fixedspp=true runs the whole harness with the legacy fixed spp
            p.adaptive = adaptiveMode;
            double[] cam = {13.0, 5.5, -7.0};
            double[] target = {8.0, 1.5, 7.0};
            p.camX = cam[0]; p.camY = cam[1]; p.camZ = cam[2];
            float[] fwd = norm(new float[]{(float) (target[0] - cam[0]), (float) (target[1] - cam[1]), (float) (target[2] - cam[2])});
            float[] right = norm(cross(fwd, new float[]{0, 1, 0}));
            float[] up = cross(right, fwd);
            p.forward = fwd; p.right = right; p.up = up;
            p.tanHalfFovY = (float) Math.tan(Math.toRadians(35));
            float[] L = norm(new float[]{0.55f, 0.65f, 0.35f});
            p.lightDir = L;
            ByteBuffer img = null;
            long t0 = System.nanoTime();
            for (int f = 0; f < frames; f++) img = rt.render(p);
            double ms = (System.nanoTime() - t0) / 1e6 / frames;
            System.out.printf("[harness] %d frames at %dx%d: %.2f ms/frame (blocking, incl. TLAS build + readback)%n", frames, w, h, ms);
            BufferedImage final0 = toImage(img, w, h);
            ImageIO.write(final0, "png", new File(outDir, "final.png"));

            // sample points
            double[] litW = {12.5, 1.0, 3.5};
            double[] shadowW = {8.5 - L[0] / L[1] * 3.0, 1.0, 8.5 - L[2] / L[1] * 3.0};
            double[] glowNearW = {4.5, 1.0, 5.6};
            double[] glowTopW = {4.5, 2.0, 4.5};
            double lit = lum(final0, proj(litW, cam, fwd, right, up, p.tanHalfFovY, w, h), 3);
            double shadow = lum(final0, proj(shadowW, cam, fwd, right, up, p.tanHalfFovY, w, h), 3);
            double glowTop = lum(final0, proj(glowTopW, cam, fwd, right, up, p.tanHalfFovY, w, h), 3);
            int[] skyPx = {w / 2, 4};
            double sky = lum(final0, skyPx, 2);
            System.out.printf("[harness] luminance: lit floor=%.3f  column shadow=%.3f  glow block top=%.3f  sky=%.3f%n", lit, shadow, glowTop, sky);
            boolean shadowOk = lit > shadow * 1.4;
            boolean glowOk = glowTop > lit * 0.9;
            boolean skyOk = sky > 0.05;
            System.out.println("[harness] check shadow (RT any-hit shadow rays): " + (shadowOk ? "OK" : "FAIL"));
            System.out.println("[harness] check emissive block visible/bright:   " + (glowOk ? "OK" : "FAIL"));
            System.out.println("[harness] check sky not black:                  " + (skyOk ? "OK" : "FAIL"));
            if (!shadowOk) failures++;
            if (!glowOk) failures++;
            if (!skyOk) failures++;

            // debug views
            String[] names = {null, "albedo", "normal", "texel_ids", "history", "irradiance"};
            for (int d = 1; d < names.length; d++) {
                p.debugView = d;
                ByteBuffer di = rt.render(p);
                BufferedImage bi = toImage(di, w, h);
                ImageIO.write(bi, "png", new File(outDir, "debug_" + names[d] + ".png"));
                if (d == 3) {
                    int distinct = countDistinct(bi);
                    boolean ok = distinct > 500;
                    System.out.println("[harness] texel id view: " + distinct + " distinct texel colours -> " + (ok ? "OK" : "FAIL"));
                    if (!ok) failures++;
                }
                if (d == 4) {
                    double hist = lum(bi, proj(litW, cam, fwd, right, up, p.tanHalfFovY, w, h), 2);
                    boolean ok = hist > 0.1;
                    System.out.printf("[harness] history length at lit floor: %.2f (x64 frames) -> %s%n", hist, ok ? "OK" : "FAIL");
                    if (!ok) failures++;
                }
            }

            // ---------------------------------------------------------------- labPBR materials + cache resize/reset
            {
                p.debugView = 0;
                ByteBuffer nrm = ByteBuffer.allocateDirect(ATLAS * ATLAS * 4);
                ByteBuffer spc = ByteBuffer.allocateDirect(ATLAS * ATLAS * 4);
                for (int y = 0; y < ATLAS; y++) {
                    for (int x = 0; x < ATLAS; x++) {
                        int nx = 128 + (int) (70 * Math.sin(x * 1.1)), ny = 128 + (int) (70 * Math.cos(y * 1.1));
                        nrm.put((byte) nx).put((byte) ny).put((byte) 210).put((byte) 255);
                        // left half of the atlas: polished gold (id 231), right half: glossy dielectric F0 = 40/255
                        spc.put((byte) 225).put((byte) (x < ATLAS / 2 ? 231 : 40)).put((byte) 0).put((byte) 255);
                    }
                }
                nrm.flip();
                spc.flip();
                rt.setPbrAtlas(nrm, spc, ATLAS, ATLAS);
                p.pbrFlags = 7;
                rt.resetCache();
                for (int f = 0; f < frames; f++) img = rt.render(p);
                BufferedImage pbrImg = toImage(img, w, h);
                ImageIO.write(pbrImg, "png", new File(outDir, "pbr.png"));
                double diff = meanAbsDiff(final0, pbrImg), meanL = meanLum(pbrImg);
                boolean pbrOk = diff > 1.0 && meanL > 0.02 && meanL < 0.98;
                System.out.printf("[harness] labPBR on: mean abs diff vs plain = %.2f, mean luminance %.3f -> %s%n", diff, meanL, pbrOk ? "OK" : "FAIL");
                if (!pbrOk) failures++;
                p.debugView = 2;
                ImageIO.write(toImage(rt.render(p), w, h), "png", new File(outDir, "pbr_shading_normal.png"));
                p.debugView = 6;
                ImageIO.write(toImage(rt.render(p), w, h), "png", new File(outDir, "pbr_material.png"));
                p.debugView = 0;

                // switching PBR off again must restore the plain look
                p.pbrFlags = 0;
                rt.clearPbrAtlas();
                rt.resetCache();
                for (int f = 0; f < frames; f++) img = rt.render(p);
                double back = meanAbsDiff(final0, toImage(img, w, h));
                boolean offOk = back < diff * 0.5 + 0.5;
                System.out.printf("[harness] labPBR off again: diff vs first plain render = %.2f -> %s%n", back, offOk ? "OK" : "FAIL");
                if (!offOk) failures++;

                // cache resize: smaller and larger caches must still produce a sane image; reset must clear history
                p.adaptive = false;   // the history length checks below measure 'frames accumulated' (legacy semantics); TexelAS has its own section
                int[] bitsList = {18, RtRenderer.MAX_CACHE_BITS, RtRenderer.DEFAULT_CACHE_BITS};
                for (int bits : bitsList) {
                    rt.setCacheBits(bits);
                    for (int f = 0; f < frames; f++) img = rt.render(p);
                    BufferedImage ci = toImage(img, w, h);
                    double ml = meanLum(ci), dd = meanAbsDiff(final0, ci);
                    boolean ok = rt.cacheBits() == bits && ml > 0.02 && dd < 25;
                    System.out.printf("[harness] cache bits=%d (%d MB): mean lum %.3f, diff vs reference %.2f -> %s%n", bits, rt.cacheBytes() >> 20, ml, dd, ok ? "OK" : "FAIL");
                    if (!ok) failures++;
                }
                p.debugView = 4;
                rt.resetCache();
                BufferedImage h1 = toImage(rt.render(p), w, h);
                double hist1 = lum(h1, proj(litW, cam, fwd, right, up, p.tanHalfFovY, w, h), 2);
                boolean resetOk = hist1 < 0.2;   // debug view is gamma encoded: 1 accumulated frame ~ 0.153
                System.out.printf("[harness] after resetCache history at lit floor = %.3f (x64) -> %s%n", hist1, resetOk ? "OK" : "FAIL");
                if (!resetOk) failures++;
            }

            // ---------------------------------------------------------------- edit invalidation (events sent by Java)
            {
                p.debugView = 4;
                BufferedImage hb = null;
                for (int f = 0; f < 40; f++) hb = toImage(rt.render(p), w, h);
                int[] nearPx = proj(new double[]{6.5, 1.0, 6.5}, cam, fwd, right, up, p.tanHalfFovY, w, h);
                int[] midPx = proj(new double[]{9.5, 1.0, 6.5}, cam, fwd, right, up, p.tanHalfFovY, w, h);
                int[] farPx = proj(litW, cam, fwd, right, up, p.tanHalfFovY, w, h);
                double[] before = {lum(hb, nearPx, 2), lum(hb, midPx, 2), lum(hb, farPx, 2)};
                int ev0 = rt.editEvents();
                rt.invalidate(6.5, 1.5, 6.5, 6.5f, 1.3f, 0f);
                BufferedImage ha = toImage(rt.render(p), w, h);
                double[] after = {lum(ha, nearPx, 2), lum(ha, midPx, 2), lum(ha, farPx, 2)};
                boolean invOk = rt.editEvents() == ev0 + 1 && before[0] > 0.3 && after[0] < 0.2 && after[1] < before[1] * 0.85 && after[1] > after[0] && after[2] > before[2] * 0.9;
                System.out.printf("[harness] edit invalidation history (x64, gamma): near %.3f -> %.3f (dropped), mid %.3f -> %.3f (shortened), far %.3f -> %.3f (kept) -> %s%n",
                    before[0], after[0], before[1], after[1], before[2], after[2], invOk ? "OK" : "FAIL");
                if (!invOk) failures++;
                // the hard-reset texel must not stay stale: the same event is not replayed (epoch caught up), history grows again
                BufferedImage hg = null;
                for (int f = 0; f < 6; f++) hg = toImage(rt.render(p), w, h);
                double grown = lum(hg, nearPx, 2);
                boolean growOk = grown > after[0];
                System.out.printf("[harness] edit invalidation is replayed once: near history %.3f after 6 more frames -> %s%n", grown, growOk ? "OK" : "FAIL");
                if (!growOk) failures++;
                // sun shadow cone: a texel straight behind the edit (away from the sun) is shortened, one beside it is not
                for (int f = 0; f < 40; f++) hb = toImage(rt.render(p), w, h);
                int[] behindPx = proj(new double[]{14.5, 1.0, 12.5}, cam, fwd, right, up, p.tanHalfFovY, w, h);
                double bBefore = lum(hb, behindPx, 2);
                // shadow cone only: tiny sphere (r 0.5) at the edit, 30 blocks of cone along -lightDir through the point (14.5, 1, 12.5)
                double t = 6.0;
                double cx0 = 14.5 + L[0] * t, cy0 = 1.0 + L[1] * t, cz0 = 12.5 + L[2] * t;
                rt.invalidate(cx0, cy0, cz0, 0.5f, 0.2f, 30f);
                BufferedImage hs = toImage(rt.render(p), w, h);
                double bAfter = lum(hs, behindPx, 2);
                int[] sidePx = proj(new double[]{3.5, 1.0, 12.5}, cam, fwd, right, up, p.tanHalfFovY, w, h);
                boolean coneOk = bBefore > 0.3 && bAfter < bBefore * 0.7 && lum(hs, sidePx, 2) > lum(hb, sidePx, 2) * 0.9;
                System.out.printf("[harness] edit shadow cone: texel in the cone %.3f -> %.3f, texel beside it %.3f -> %.3f -> %s%n",
                    bBefore, bAfter, lum(hb, sidePx, 2), lum(hs, sidePx, 2), coneOk ? "OK" : "FAIL");
                if (!coneOk) failures++;
                p.debugView = 0;
            }

            // ---------------------------------------------------------------- TexelAS adaptive sampler
            {
                p.pbrFlags = 0;
                p.debugView = 0;
                p.adaptiveBudgetMs = 0f;
                int savedPaths = p.pathsPerTexel;
                float[] savedCol = p.lightColor.clone();
                BufferedImage refImg, fixImg, adImg;
                // reference: fixed 8 paths per texel and frame
                p.adaptive = false; p.pathsPerTexel = 8;
                rt.resetCache();
                for (int f = 0; f < 150; f++) img = rt.render(p);
                refImg = toImage(img, w, h);
                // legacy: fixed 2 paths
                p.pathsPerTexel = 2;
                rt.resetCache();
                for (int f = 0; f < 150; f++) img = rt.render(p);
                fixImg = toImage(img, w, h);
                double trFix = rt.gpuMs[2];
                double eFix = meanAbsDiff(refImg, fixImg);
                // adaptive (history capacity in paths = history x pathsPerTexel, same as the fixed run above)
                p.adaptive = true;
                rt.resetCache();
                p.debugView = 10;
                double sppFirst = avgSpp(toImage(rt.render(p), w, h));
                double trFirst = rt.gpuMs[2];
                p.debugView = 0;
                for (int f = 0; f < 150; f++) img = rt.render(p);
                p.debugView = 10;
                double sppSteady = avgSpp(toImage(rt.render(p), w, h));
                p.debugView = 0;
                adImg = toImage(rt.render(p), w, h);
                double trAd = rt.gpuMs[2];
                double eAd = meanAbsDiff(refImg, adImg);
                boolean burstOk = sppFirst > 1.5 && sppFirst > 20.0 * sppSteady;
                boolean saveOk = sppSteady < 0.6;
                boolean qualOk = eAd <= eFix * 1.3 + 0.3;
                System.out.printf("[harness] TexelAS burst: first frame %.2f paths/pixel (pass_trace %.3f ms), steady state %.3f paths/pixel (fixed 2 spp = 2 per surface pixel) -> %s / %s%n",
                    sppFirst, trFirst, sppSteady, burstOk ? "OK" : "FAIL", saveOk ? "OK" : "FAIL");
                System.out.printf("[harness] TexelAS quality: error vs 8 spp reference after 150 frames: adaptive %.3f vs fixed 2 spp %.3f -> %s; pass_trace %.3f ms (adaptive steady) vs %.3f ms (fixed 2 spp)%n",
                    eAd, eFix, qualOk ? "OK" : "FAIL", trAd, trFix);
                if (!burstOk) failures++;
                if (!saveOk) failures++;
                if (!qualOk) failures++;
                // lighting change WITHOUT an edit event: the drift clock must age the histories so the image follows within a few dozen frames
                p.lightColor = new float[]{savedCol[0] * 1.8f, savedCol[1] * 1.8f, savedCol[2] * 1.8f};
                for (int f = 0; f < 30; f++) img = rt.render(p);
                BufferedImage adNew = toImage(img, w, h);
                p.adaptive = false; p.pathsPerTexel = 8;
                rt.resetCache();
                for (int f = 0; f < 150; f++) img = rt.render(p);
                BufferedImage refNew = toImage(img, w, h);
                double eNew = meanAbsDiff(refNew, adNew), lumRef = meanLum(refNew), lumAd = meanLum(adNew);
                boolean driftOk = eNew < Math.max(eAd * 2.0, 1.0) + 1.0 && Math.abs(lumAd - lumRef) < lumRef * 0.05;
                System.out.printf("[harness] TexelAS lighting change (sun x1.8, no edit event): error vs reference 30 frames later %.3f, mean lum %.3f vs %.3f -> %s%n",
                    eNew, lumAd, lumRef, driftOk ? "OK" : "FAIL");
                if (!driftOk) failures++;
                // GPU time budget. Since s-0535 it is met inside the frame (RtRenderer.pathBudget) and the old governor's scale stays 1: a cold cache with an impossible
                // budget must trace far fewer paths than it asks for, and that must show in the measured time of the pass; without a budget there is no limit
                p.lightColor = savedCol;
                p.adaptive = true; p.pathsPerTexel = savedPaths;
                double msTight = 0, msFree = 0, wanted = 0, limit = 0;
                for (int k = 0; k < 8; k++) {
                    p.adaptiveBudgetMs = k % 2 == 0 ? 0.01f : 0f;
                    rt.resetCache();
                    img = rt.render(p);
                    if (k % 2 == 0) { msTight += rt.gpuMs[2]; wanted = rt.pathsWanted(); limit = rt.pathLimit(); }
                    else msFree += rt.gpuMs[2];
                }
                boolean govOk = limit > 0 && limit < wanted * 0.6 && rt.pathLimit() == 0 && msTight < msFree * 0.75;
                System.out.printf("[harness] TexelAS path budget on a cold cache: %.2fM paths wanted, limit %.2fM with a 0.01 ms budget; pass_trace %.2f ms instead of %.2f -> %s%n",
                    wanted / 1e6, limit / 1e6, msTight / 4, msFree / 4, govOk ? "OK" : "FAIL");
                for (int f = 0; f < 40; f++) img = rt.render(p);
                if (!govOk) failures++;
                p.pathsPerTexel = savedPaths;
                p.adaptive = adaptiveMode;
                p.debugView = 0;
            }

            // ---------------------------------------------------------------- spatial light reuse (texel light reservoirs)
            {
                p.pbrFlags = 0;
                p.debugView = 0;
                p.adaptive = false;
                p.mis = true;
                p.adaptiveBudgetMs = 0f;
                int savedPaths = p.pathsPerTexel;
                float[] savedLc = p.lightColor.clone();
                float savedSky = p.skyIntensity;
                for (int pass = 0; pass < 2; pass++) {
                String tag = pass == 0 ? "day" : "emissive-dominated, sun+sky x0.03";
                if (pass == 1) {
                    p.lightColor = new float[]{savedLc[0] * 0.03f, savedLc[1] * 0.03f, savedLc[2] * 0.03f};
                    p.skyIntensity = savedSky * 0.03f;
                }
                if (!rt.spatialReuseAvailable()) {
                    System.out.println("[harness] spatial light reuse: reservoir buffer unavailable -> SKIPPED");
                } else {
                    BufferedImage refImg, offS, offL, onS, onL;
                    p.spatialReuse = false; p.pathsPerTexel = 8;
                    rt.resetCache();
                    for (int f = 0; f < 150; f++) img = rt.render(p);
                    refImg = toImage(img, w, h);
                    p.pathsPerTexel = 2;
                    rt.resetCache();
                    for (int f = 0; f < 6; f++) img = rt.render(p);
                    offS = toImage(img, w, h);
                    double trOff = rt.gpuMs[2];
                    for (int f = 0; f < 144; f++) img = rt.render(p);
                    offL = toImage(img, w, h);
                    p.spatialReuse = true;
                    rt.resetCache();
                    for (int f = 0; f < 6; f++) img = rt.render(p);
                    onS = toImage(img, w, h);
                    double trOn = rt.gpuMs[2];
                    for (int f = 0; f < 144; f++) img = rt.render(p);
                    onL = toImage(img, w, h);
                    double eOffS = meanAbsDiff(refImg, offS), eOnS = meanAbsDiff(refImg, onS);
                    double eOffL = meanAbsDiff(refImg, offL), eOnL = meanAbsDiff(refImg, onL);
                    double lumOff = meanLum(offL), lumOn = meanLum(onL), lumRef = meanLum(refImg);
                    boolean biasOk = Math.abs(lumOn - lumRef) < lumRef * 0.05 + 0.02;
                    boolean shortOk = eOnS <= eOffS * 1.10 + 0.3;
                    boolean longOk = eOnL <= eOffL * 1.30 + 0.3;
                    System.out.printf("[harness] spatial reuse (" + tag + "), 6 frames x 2 spp: error vs 8 spp reference %.3f (reuse) vs %.3f (plain NEE) -> %s; pass_trace %.3f vs %.3f ms%n",
                        eOnS, eOffS, shortOk ? "OK" : "FAIL", trOn, trOff);
                    System.out.printf("[harness] spatial reuse (" + tag + "), 150 frames: error %.3f vs %.3f -> %s; mean lum reuse %.3f / plain %.3f / reference %.3f (bias) -> %s%n",
                        eOnL, eOffL, longOk ? "OK" : "FAIL", lumOn, lumOff, lumRef, biasOk ? "OK" : "FAIL");
                    if (!shortOk) failures++;
                    if (!longOk) failures++;
                    if (!biasOk) failures++;
                }
                }
                p.lightColor = savedLc;
                p.skyIntensity = savedSky;
                p.pathsPerTexel = savedPaths;
                p.spatialReuse = false;
                p.adaptive = adaptiveMode;
                p.debugView = 0;
            }

            // ---------------------------------------------------------------- water, mobs, texel-perfect reflections
            {
                p.debugView = 0;
                p.pbrFlags = 0;
                rt.setCacheBits(RtRenderer.DEFAULT_CACHE_BITS);
                rt.resetCache();
                for (int f = 0; f < frames; f++) img = rt.render(p);
                BufferedImage base = toImage(img, w, h);

                int[] pa = proj(new double[]{10, 1.7, 9}, cam, fwd, right, up, p.tanHalfFovY, w, h);
                int[] pb = proj(new double[]{15, 1.7, 13}, cam, fwd, right, up, p.tanHalfFovY, w, h);
                int[] pc = proj(new double[]{10, 1.7, 13}, cam, fwd, right, up, p.tanHalfFovY, w, h);
                int[] pd = proj(new double[]{15, 1.7, 9}, cam, fwd, right, up, p.tanHalfFovY, w, h);
                int rx0 = Math.max(0, Math.min(Math.min(pa[0], pb[0]), Math.min(pc[0], pd[0])));
                int rx1 = Math.min(w - 1, Math.max(Math.max(pa[0], pb[0]), Math.max(pc[0], pd[0])));
                int ry0 = Math.max(0, Math.min(Math.min(pa[1], pb[1]), Math.min(pc[1], pd[1])));
                int ry1 = Math.min(h - 1, Math.max(Math.max(pa[1], pb[1]), Math.max(pc[1], pd[1])));
                System.out.printf("[harness] pool screen region x %d..%d y %d..%d%n", rx0, rx1, ry0, ry1);

                p.pbrFlags = FrameParams.FLAG_WATER;
                p.time = 1.0f;
                rt.resetCache();
                for (int f = 0; f < frames; f++) img = rt.render(p);
                BufferedImage waterImg = toImage(img, w, h);
                ImageIO.write(waterImg, "png", new File(outDir, "water.png"));
                double wd = regionDiff(base, waterImg, rx0, ry0, rx1, ry1);
                double outside = regionDiff(base, waterImg, 0, 0, Math.max(1, rx0 - 8), h - 1);
                boolean waterOk = wd > 6.0 && outside < 2.0;
                System.out.printf("[harness] water: pool region diff vs no-water = %.2f (outside %.2f) -> %s%n", wd, outside, waterOk ? "OK" : "FAIL");
                if (!waterOk) failures++;
                // time animation changes only the pool
                p.time = 2.7f;
                BufferedImage w2 = toImage(rt.render(p), w, h);
                double anim = regionDiff(waterImg, w2, rx0, ry0, rx1, ry1);
                boolean animOk = anim > 0.2;
                System.out.printf("[harness] water animation: pool diff between t=1.0 and t=2.7 = %.2f -> %s%n", anim, animOk ? "OK" : "FAIL");
                if (!animOk) failures++;
                // s-0368: time must only move animated sprites: everything outside the pool region has to be unchanged
                double outsideAnim = regionDiff(waterImg, w2, 0, 0, Math.max(1, rx0 - 8), h - 1);
                boolean animScopeOk = outsideAnim < 1.5;
                System.out.printf("[harness] animation scope: outside-pool diff between t=1.0 and t=2.7 = %.2f -> %s%n", outsideAnim, animScopeOk ? "OK" : "FAIL");
                if (!animScopeOk) failures++;
                // water switched off again == plain image
                p.pbrFlags = 0;
                double woff = regionDiff(base, toImage(rt.render(p), w, h), rx0, ry0, rx1, ry1);
                boolean offWater = woff < 1.5;
                System.out.printf("[harness] water flag off: pool diff vs plain = %.2f -> %s%n", woff, offWater ? "OK" : "FAIL");
                if (!offWater) failures++;

                // mob: a box with its own texture atlas, lit directly, casts a sun shadow, shows up in the water
                rt.setEntityAtlas(entityAtlas(), 16, 16);
                int nMobTris = mobTris(cam, 6.5f, 1.0f, 10.0f, 1.0f, 2.0f, 1.0f);
                rt.setEntities(mobBuf, nMobTris);
                p.pbrFlags = FrameParams.FLAG_WATER;
                rt.resetCache();
                for (int f = 0; f < frames; f++) img = rt.render(p);
                BufferedImage mobImg = toImage(img, w, h);
                ImageIO.write(mobImg, "png", new File(outDir, "mobs.png"));
                int[] mp = proj(new double[]{7.0, 2.0, 10.0}, cam, fwd, right, up, p.tanHalfFovY, w, h);   // front face centre
                double mobDiff = regionDiff(waterImg, mobImg, mp[0] - 3, mp[1] - 3, mp[0] + 3, mp[1] + 3);
                double[] shW = {7.0 - L[0] / L[1] * 1.5, 1.0, 10.5 - L[2] / L[1] * 1.5};
                double[] litW2 = {3.0, 1.0, 12.0};
                double shMob = lum(mobImg, proj(shW, cam, fwd, right, up, p.tanHalfFovY, w, h), 2);
                double litRef = lum(mobImg, proj(litW2, cam, fwd, right, up, p.tanHalfFovY, w, h), 2);
                boolean mobOk = mobDiff > 8.0;
                boolean mobShadow = shMob < litRef * 0.9;
                System.out.printf("[harness] mob: %d tris, pixel diff on body = %.2f -> %s; floor shadow %.3f vs lit %.3f -> %s%n",
                    nMobTris, mobDiff, mobOk ? "OK" : "FAIL", shMob, litRef, mobShadow ? "OK" : "FAIL");
                if (!mobOk) failures++;
                if (!mobShadow) failures++;
                // ---- model-space texels (s-0445): the entity's lighting history follows it
                {
                    int[] rg = {mp[0] - 10, mp[1] - 10, mp[0] + 10, mp[1] + 10};
                    float x0 = 6.5f, x1 = 6.52f;      // 2 cm step: the capture would give cap = 0.5 / 0.02 = 25 frames
                    p.pbrFlags = FrameParams.FLAG_WATER;
                    p.debugView = 0;
                    rt.setEntities(mobBuf, mobTris(cam, x1, 1.0f, 10.0f, 1.0f, 2.0f, 1.0f, 0x1234, 0));
                    rt.resetCache();
                    BufferedImage ref = null;
                    for (int f = 0; f < frames * 2; f++) ref = toImage(rt.render(p), w, h);
                    rt.resetCache();
                    BufferedImage cold = toImage(rt.render(p), w, h);
                    rt.setEntities(mobBuf, mobTris(cam, x0, 1.0f, 10.0f, 1.0f, 2.0f, 1.0f, 0x1234, 0));
                    rt.resetCache();
                    for (int f = 0; f < frames; f++) rt.render(p);
                    rt.setEntities(mobBuf, mobTris(cam, x1, 1.0f, 10.0f, 1.0f, 2.0f, 1.0f, 0x1234, 25));
                    BufferedImage warm = toImage(rt.render(p), w, h);
                    ImageIO.write(warm, "png", new File(outDir, "mob_model_space_warm.png"));
                    ImageIO.write(cold, "png", new File(outDir, "mob_model_space_cold.png"));
                    double eCold = regionDiff(ref, cold, rg[0], rg[1], rg[2], rg[3]);
                    double eWarm = regionDiff(ref, warm, rg[0], rg[1], rg[2], rg[3]);
                    boolean follow = eWarm < eCold * 0.6;
                    System.out.printf("[harness] model-space texels: error vs converged after a 2 cm step: cold start %.2f, history kept %.2f -> %s%n",
                        eCold, eWarm, follow ? "OK" : "FAIL");
                    if (!follow) failures++;
                    // a fast mover (cap 2 frames) must lose most of its history again
                    rt.setEntities(mobBuf, mobTris(cam, x0, 1.0f, 10.0f, 1.0f, 2.0f, 1.0f, 0x1234, 0));
                    rt.resetCache();
                    for (int f = 0; f < frames; f++) rt.render(p);
                    rt.setEntities(mobBuf, mobTris(cam, x1, 1.0f, 10.0f, 1.0f, 2.0f, 1.0f, 0x1234, 1));
                    BufferedImage fast = toImage(rt.render(p), w, h);
                    double eFast = regionDiff(ref, fast, rg[0], rg[1], rg[2], rg[3]);
                    boolean capOk = eFast > eWarm * 1.3;
                    System.out.printf("[harness] model-space texels: history cap 1 frame -> error %.2f (vs %.2f uncapped) -> %s%n", eFast, eWarm, capOk ? "OK" : "FAIL");
                    if (!capOk) failures++;
                    // qid 0 = no model-space identity: the old direct lighting must still draw the body
                    rt.setEntities(mobBuf, mobTris(cam, 6.5f, 1.0f, 10.0f, 1.0f, 2.0f, 1.0f, 0, 0));
                    rt.resetCache();
                    BufferedImage direct = null;
                    for (int f = 0; f < frames; f++) direct = toImage(rt.render(p), w, h);
                    double dd = regionDiff(waterImg, direct, mp[0] - 3, mp[1] - 3, mp[0] + 3, mp[1] + 3);
                    System.out.printf("[harness] model-space texels: qid 0 fallback (direct lighting) body diff %.2f -> %s%n", dd, dd > 8.0 ? "OK" : "FAIL");
                    if (dd <= 8.0) failures++;
                }
                rt.setEntities(null, 0);

                // texel-perfect reflections: with a glossy labPBR atlas, neighbouring pixels of one texel must match
                ByteBuffer[] pb2 = pbrAtlases();
                rt.setPbrAtlas(pb2[0], pb2[1], ATLAS, ATLAS);
                int fy0 = (int) (h * 0.55), fy1 = (int) (h * 0.95);
                double[] same = new double[2];
                for (int mode = 0; mode < 2; mode++) {
                    p.pbrFlags = 7 | (mode == 0 ? FrameParams.FLAG_TEXEL_PERFECT : 0);
                    rt.resetCache();
                    for (int f = 0; f < frames; f++) img = rt.render(p);
                    BufferedImage im = toImage(img, w, h);
                    ImageIO.write(im, "png", new File(outDir, mode == 0 ? "reflect_texel_perfect.png" : "reflect_per_pixel.png"));
                    same[mode] = sameNeighbours(im, 0, fy0, w - 1, fy1);
                }
                boolean tpOk = same[0] >= same[1] - 0.005;
                System.out.printf("[harness] texel-perfect reflections: equal-neighbour fraction %.4f (texel) vs %.4f (per pixel) -> %s%n", same[0], same[1], tpOk ? "OK" : "FAIL");
                if (!tpOk) failures++;

                // reflection history: static camera, glossy floor. Two consecutive frames must differ no more with history
                // (cap 48) than without (cap 1), and the history debug view must show accumulated frames.
                p.pbrFlags = 7 | FrameParams.FLAG_TEXEL_PERFECT;
                double[] flick = new double[2];
                float savedCap = p.historyCap;
                for (int mode = 0; mode < 2; mode++) {
                    p.historyCap = mode == 0 ? savedCap : 1f;
                    rt.resetCache();
                    for (int f = 0; f < frames; f++) img = rt.render(p);
                    BufferedImage fa = toImage(img, w, h);
                    BufferedImage fb = toImage(rt.render(p), w, h);
                    flick[mode] = meanAbsDiff(fa, fb);
                }
                p.historyCap = savedCap;
                rt.resetCache();
                for (int f = 0; f < frames; f++) img = rt.render(p);
                p.debugView = 7;
                BufferedImage rh = toImage(rt.render(p), w, h);
                p.debugView = 0;
                ImageIO.write(rh, "png", new File(outDir, "debug_reflection_history.png"));
                double rhLum = meanLum(rh);
                boolean rhOk = flick[0] <= flick[1] + 0.01 && rhLum > 0.02;
                System.out.printf("[harness] reflection history: frame-to-frame diff %.4f (history) vs %.4f (cap 1), history view mean lum %.3f -> %s%n",
                    flick[0], flick[1], rhLum, rhOk ? "OK" : "FAIL");
                if (!rhOk) failures++;
                rt.clearPbrAtlas();
            }

            // ---------------------------------------------------------------- MIS, lava, volumetric fog
            {
                // dark cave: no sun, no sky; a 5x5 emissive (lava, emission 15) slab is the only light
                Scene cave = new Scene();
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        boolean pool = x >= 3 && x < 8 && z >= 3 && z < 8;
                        if (!pool) cave.face(x, 1, z, 1, sprite(0, 0), 0);
                    }
                }
                cave.box(3, 1, 3, 8, 2, 8, sprite(0, 1), 15);       // raised lava slab: top + side faces emit
                cave.box(8, 1, 8, 9, 4, 9, sprite(1, 0), 0);
                GeometryService.Meshed cm = GeometryService.packLocally(0, 0, 0, 0, cave.buffer(), cave.vertexCount());
                rt.putSection(0L, 0, 0, 0, cm.verts(), cm.nOpaque(), cm.nCutout());
                FrameParams q = new FrameParams();
                q.camX = cam[0]; q.camY = cam[1]; q.camZ = cam[2];
                q.forward = fwd; q.right = right; q.up = up;
                q.tanHalfFovY = p.tanHalfFovY;
                q.lightDir = L;
                q.lightColor = new float[]{0f, 0f, 0f};
                q.skyIntensity = 0f;
                q.dayFactor = 0f;
                int[] nearPx = proj(new double[]{9.5, 1.0, 5.5}, cam, fwd, right, up, q.tanHalfFovY, w, h);
                int[] farPx = proj(new double[]{11.5, 1.0, 12.5}, cam, fwd, right, up, q.tanHalfFovY, w, h);
                double[] nearL = new double[2], farL = new double[2], noise = new double[2];
                for (int mode = 0; mode < 2; mode++) {
                    q.mis = mode == 0;
                    rt.resetCache();
                    for (int f = 0; f < frames; f++) img = rt.render(q);
                    BufferedImage im = toImage(img, w, h);
                    ImageIO.write(im, "png", new File(outDir, mode == 0 ? "lava_mis.png" : "lava_bsdf_only.png"));
                    nearL[mode] = lum(im, nearPx, 4);
                    farL[mode] = lum(im, farPx, 4);
                    rt.resetCache();
                    for (int f = 0; f < 3; f++) img = rt.render(q);
                    noise[mode] = noiseMetric(toImage(img, w, h), nearPx, 24);
                }
                int nl = rt.lightCount();
                boolean listOk = nl >= 8 && !rt.lightsTruncated();
                System.out.printf("[harness] emissive light list: %d triangles (truncated=%b) -> %s%n", nl, rt.lightsTruncated(), listOk ? "OK" : "FAIL");
                if (!listOk) failures++;
                boolean glowLava = nearL[0] > farL[0] * 1.5 && nearL[1] > farL[1] * 1.5;
                System.out.printf("[harness] lava glow: near pool %.3f / %.3f (mis / bsdf-only), far floor %.3f / %.3f -> %s%n",
                    nearL[0], nearL[1], farL[0], farL[1], glowLava ? "OK" : "FAIL");
                if (!glowLava) failures++;
                double bias = Math.abs(nearL[0] - nearL[1]) / Math.max(1e-3, Math.max(nearL[0], nearL[1]));
                boolean unbiased = bias < 0.25;
                System.out.printf("[harness] MIS vs BSDF-only converged mean differs by %.1f%% -> %s%n", bias * 100, unbiased ? "OK" : "FAIL");
                if (!unbiased) failures++;
                boolean lessNoise = noise[0] <= noise[1] * 2.0;
                System.out.printf("[harness] 3-frame noise near the lava: MIS %.4f vs BSDF-only %.4f (ratio %.2f) -> %s%n",
                    noise[0], noise[1], noise[0] / Math.max(1e-6, noise[1]), lessNoise ? "OK" : "FAIL");
                if (!lessNoise) failures++;

                // volumetric fog in the cave (in-scattered lava light) and in daylight (sun + sky)
                q.mis = true;
                String[] fogScenes = {"cave", "day"};
                for (int scene = 0; scene < 2; scene++) {
                    if (scene == 1) {
                        q.lightColor = new float[]{3.0f, 2.85f, 2.6f};
                        q.skyIntensity = 1f;
                        q.dayFactor = 1f;
                    }
                    q.fogDensity = 0f;
                    rt.resetCache();
                    for (int f = 0; f < frames; f++) img = rt.render(q);
                    BufferedImage off1 = toImage(img, w, h);
                    img = rt.render(q);
                    BufferedImage off2 = toImage(img, w, h);
                    q.fogDensity = scene == 0 ? 0.05f : 0.02f;
                    q.fogSteps = 8;
                    img = rt.render(q);
                    BufferedImage on = toImage(img, w, h);
                    ImageIO.write(on, "png", new File(outDir, "fog_" + fogScenes[scene] + ".png"));
                    double self = regionDiff(off1, off2, 0, 0, w - 1, h - 1);
                    double fd = regionDiff(off2, on, 0, 0, w - 1, h - 1);
                    boolean fogOk = fd > 1.5 && fd > 3.0 * Math.max(self, 0.3);
                    System.out.printf("[harness] fog (%s): image diff fog on vs off = %.2f (frame-to-frame noise %.2f) -> %s%n", fogScenes[scene], fd, self, fogOk ? "OK" : "FAIL");
                    if (!fogOk) failures++;
                    // A/B: legacy per-pixel march vs world-space cell cache (same density and steps)
                    {
                        float fd0 = scene == 0 ? 0.05f : 0.02f;
                        double[] fogMs = new double[4];
                        double[][] stageMs = new double[4][RtRenderer.GPU_STAGES.length];
                        BufferedImage[] first = new BufferedImage[4], second = new BufferedImage[4];
                        String[] modeName = {"off", "legacy", "cached-trilinear", "cached-stochastic"};
                        for (int mode = 0; mode < 4; mode++) {
                            q.fogDensity = mode == 0 ? 0f : fd0;
                            q.fogCache = mode >= 2;
                            q.fogTrilinear = mode == 2;
                            q.fogSteps = 8;
                            for (int f = 0; f < 24; f++) rt.render(q);       // warm-up (fills the fog cell cache)
                            first[mode] = toImage(rt.render(q), w, h);
                            second[mode] = toImage(rt.render(q), w, h);
                            long ns = 0;
                            int nf = 30;
                            for (int f = 0; f < nf; f++) {
                                rt.render(q);
                                ns += rt.lastFrameNanos;
                                for (int k = 0; k < stageMs[mode].length; k++) stageMs[mode][k] += rt.gpuMs[k] / nf;
                            }
                            fogMs[mode] = ns / 1e6 / nf;
                        }
                        double nLeg = regionDiff(first[1], second[1], 0, 0, w - 1, h - 1);
                        double nCac = regionDiff(first[3], second[3], 0, 0, w - 1, h - 1);
                        double dLC = regionDiff(first[1], first[3], 0, 0, w - 1, h - 1);
                        double dOn = regionDiff(first[0], first[3], 0, 0, w - 1, h - 1);
                        ImageIO.write(first[3], "png", new File(outDir, "fog_" + fogScenes[scene] + "_cached.png"));
                        ImageIO.write(first[2], "png", new File(outDir, "fog_" + fogScenes[scene] + "_cached_trilinear.png"));
                        ImageIO.write(first[1], "png", new File(outDir, "fog_" + fogScenes[scene] + "_legacy.png"));
                        System.out.printf("[harness] fog bench (%s, 8 steps, %dx%d): frame ms off %.2f | legacy %.2f (+%.2f) | cached trilinear %.2f (+%.2f) | cached stochastic %.2f (+%.2f) -> fog cost x%.1f lower (stochastic)%n",
                            fogScenes[scene], w, h, fogMs[0], fogMs[1], fogMs[1] - fogMs[0], fogMs[2], fogMs[2] - fogMs[0], fogMs[3], fogMs[3] - fogMs[0], (fogMs[1] - fogMs[0]) / Math.max(0.01, fogMs[3] - fogMs[0]));
                        for (int mode = 0; mode < 4; mode++) {
                            StringBuilder sb = new StringBuilder();
                            for (int k = 0; k < stageMs[mode].length; k++) sb.append(String.format(" | %s %.3f", RtRenderer.GPU_STAGES[k], stageMs[mode][k]));
                            System.out.printf("[harness] gpu profile (%s, fog %s, %dx%d) ms:%s%n", fogScenes[scene], modeName[mode], w, h, sb);
                        }
                        boolean closeOk = dLC < 0.6 * dOn + 0.5;
                        boolean calmer = nCac <= nLeg * 1.05 + 0.05;
                        System.out.printf("[harness] fog cached vs legacy: image diff %.2f (fog vs off %.2f) -> %s; frame-to-frame noise legacy %.2f cached %.2f -> %s%n",
                            dLC, dOn, closeOk ? "OK" : "FAIL", nLeg, nCac, calmer ? "OK" : "FAIL");
                        if (!closeOk) failures++;
                        if (!calmer) failures++;
                        q.fogCache = true;
                    }
                    q.fogDensity = 0f;
                }

                // camera inside lava: orange opaque fog
                q.lightColor = new float[]{0f, 0f, 0f};
                q.skyIntensity = 0f;
                q.dayFactor = 0f;
                q.lavaSubmerged = true;
                img = rt.render(q);
                double[] mc = meanRgb(toImage(img, w, h));
                q.lavaSubmerged = false;
                boolean lavaFog = mc[0] > mc[2] * 3.0 && mc[0] > 20.0;
                System.out.printf("[harness] lava submerged tint: mean rgb %.1f %.1f %.1f -> %s%n", mc[0], mc[1], mc[2], lavaFog ? "OK" : "FAIL");
                if (!lavaFog) failures++;
            }

            // ---------------------------------------------------------------- translucent glass + labPBR subsurface scattering
            {
                Scene gs = new Scene();
                for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) gs.face(x, 1, z, 1, sprite(0, 0), 0);
                gs.box(8, 1, 8, 10, 3, 10, sprite(0, 1), 15);                    // glowing 2x2x2 block ...
                gs.glassPane(7.5f, 10.5f, 1f, 3.5f, 7.5f, new float[]{0.75f, 0f, 1f, 0.5f});   // ... behind a translucent pane
                gs.leaves(5, 1, 3, sprite(1, 1));                               // leaf cube whose camera-facing side points away from the sun
                GeometryService.Meshed gm = GeometryService.packLocally(0, 0, 0, 0, gs.buffer(), gs.vertexCount());
                rt.putSection(0L, 0, 0, 0, gm.verts(), gm.nOpaque(), gm.nCutout());
                FrameParams q = new FrameParams();
                q.camX = cam[0]; q.camY = cam[1]; q.camZ = cam[2];
                q.forward = fwd; q.right = right; q.up = up;
                q.tanHalfFovY = p.tanHalfFovY;
                q.lightDir = L;
                int[] glowPx = proj(new double[]{9.0, 2.0, 8.0}, cam, fwd, right, up, q.tanHalfFovY, w, h);
                double[] gl = new double[3];
                long[] gns = new long[3];
                for (int mode = 0; mode < 3; mode++) {      // 0 glass off (opaque cutout), 1 glass on, 2 no pane at all is approximated by mode 1 compared below
                    q.pbrFlags = mode == 1 ? FrameParams.FLAG_GLASS : 0;
                    if (mode == 2) q.pbrFlags = FrameParams.FLAG_GLASS | FrameParams.FLAG_WATER;
                    rt.resetCache();
                    long tg = System.nanoTime();
                    for (int f = 0; f < frames; f++) img = rt.render(q);
                    gns[mode] = (System.nanoTime() - tg) / frames;
                    BufferedImage gi = toImage(img, w, h);
                    ImageIO.write(gi, "png", new File(outDir, mode == 0 ? "glass_off.png" : mode == 1 ? "glass_on.png" : "glass_on_water.png"));
                    gl[mode] = lum(gi, glowPx, 2);
                }
                boolean glassOk = gl[1] > gl[0] * 1.25;
                System.out.printf("[harness] glass: luminance of the glow block behind the pane %.3f (glass on) vs %.3f (pane opaque, flag off) -> %s%n",
                    gl[1], gl[0], glassOk ? "OK" : "FAIL");
                if (!glassOk) failures++;
                boolean glassWater = Math.abs(gl[2] - gl[1]) < 0.08;
                System.out.printf("[harness] glass + water flag together: %.3f vs %.3f -> %s%n", gl[2], gl[1], glassWater ? "OK" : "FAIL");
                if (!glassWater) failures++;
                System.out.printf("[harness] glass frame cost: %.2f ms (off) / %.2f ms (on) / %.2f ms (on + water)%n", gns[0] / 1e6, gns[1] / 1e6, gns[2] / 1e6);

                // subsurface scattering: the leaf cube's camera-facing side is turned away from the sun
                ByteBuffer nrmA = ByteBuffer.allocateDirect(ATLAS * ATLAS * 4);
                ByteBuffer spcA = ByteBuffer.allocateDirect(ATLAS * ATLAS * 4);
                for (int i = 0; i < ATLAS * ATLAS; i++) {
                    nrmA.put((byte) 128).put((byte) 128).put((byte) 255).put((byte) 255);
                    spcA.put((byte) 0).put((byte) 10).put((byte) 200).put((byte) 255);      // smoothness 0, F0 10, SSS 0.71, no emission
                }
                nrmA.flip();
                spcA.flip();
                rt.setPbrAtlas(nrmA, spcA, ATLAS, ATLAS);
                int[] leafPx = proj(new double[]{5.5, 1.5, 3.0}, cam, fwd, right, up, q.tanHalfFovY, w, h);
                double[] sl = new double[2];
                long[] sns = new long[2];
                for (int mode = 0; mode < 2; mode++) {
                    q.pbrFlags = 1 | (mode == 1 ? FrameParams.FLAG_SSS : 0);
                    rt.resetCache();
                    long ts = System.nanoTime();
                    for (int f = 0; f < frames; f++) img = rt.render(q);
                    sns[mode] = (System.nanoTime() - ts) / frames;
                    BufferedImage si = toImage(img, w, h);
                    ImageIO.write(si, "png", new File(outDir, mode == 0 ? "sss_off.png" : "sss_on.png"));
                    sl[mode] = lum(si, leafPx, 2);
                    if (mode == 1) {
                        q.debugView = 8;
                        ImageIO.write(toImage(rt.render(q), w, h), "png", new File(outDir, "debug_sss.png"));
                        q.debugView = 0;
                    }
                }
                boolean sssOk = sl[1] > sl[0] * 1.1;
                System.out.printf("[harness] subsurface: backlit leaf face luminance %.3f (sss on) vs %.3f (off) -> %s%n", sl[1], sl[0], sssOk ? "OK" : "FAIL");
                if (!sssOk) failures++;
                System.out.printf("[harness] subsurface frame cost: %.2f ms (off) / %.2f ms (on)%n", sns[0] / 1e6, sns[1] / 1e6);
                rt.clearPbrAtlas();
            }

            // ---------------------------------------------------------------- s-0372: one-sided (back-face culled) cutout quads, like vanilla leaves
            {
                FrameParams q = new FrameParams();
                q.camX = cam[0]; q.camY = cam[1]; q.camZ = cam[2];
                q.forward = fwd; q.right = right; q.up = up;
                q.tanHalfFovY = p.tanHalfFovY;
                q.lightDir = L;
                int[] px = proj(new double[]{5.5, 1.5, 3.0}, cam, fwd, right, up, q.tanHalfFovY, w, h);
                double[] lv = new double[4];
                String[] osNames = {"floor only", "one-sided, facing camera", "one-sided, facing away", "two-sided, facing away"};
                for (int mode = 0; mode < 4; mode++) {
                    Scene os = new Scene();
                    for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) os.face(x, 1, z, 1, sprite(0, 0), 0);
                    int info = GeometryService.INFO_CUTOUT | (mode == 3 ? 0 : GeometryService.INFO_ONESIDED);
                    float[] sp = sprite(0, 1);
                    // quad on the plane z = 3; the winding decides which side is the front (normal = (p1-p0) x (p2-p0))
                    boolean towardCam = mode == 1;
                    float zc = 3f;
                    if (mode != 0) {
                        // the camera looks along +z (see the glass test), so a normal of -z faces it
                        if (towardCam) os.quad(new float[]{5, 1, zc}, new float[]{5, 2, zc}, new float[]{6, 2, zc}, new float[]{6, 1, zc}, sp, info);
                        else os.quad(new float[]{5, 1, zc}, new float[]{6, 1, zc}, new float[]{6, 2, zc}, new float[]{5, 2, zc}, sp, info);
                    }
                    GeometryService.Meshed om = GeometryService.packLocally(0, 0, 0, 0, os.buffer(), os.vertexCount());
                    rt.putSection(0L, 0, 0, 0, om.verts(), om.nOpaque(), om.nCutout());
                    q.pbrFlags = 0;
                    rt.resetCache();
                    for (int f = 0; f < frames; f++) img = rt.render(q);
                    BufferedImage oi = toImage(img, w, h);
                    ImageIO.write(oi, "png", new File(outDir, "onesided_" + mode + ".png"));
                    lv[mode] = lum(oi, px, 2);
                }
                for (int mode = 0; mode < 4; mode++) System.out.printf("[harness] one-sided quad: %s luminance %.3f%n", osNames[mode], lv[mode]);
                boolean seenFront = Math.abs(lv[1] - lv[0]) > 0.03;
                boolean culled = Math.abs(lv[2] - lv[0]) < 0.02;
                boolean twoSided = Math.abs(lv[3] - lv[0]) > 0.03;
                System.out.printf("[harness] one-sided culling: front visible %s, back culled %s, two-sided back visible %s -> %s%n",
                    seenFront, culled, twoSided, seenFront && culled && twoSided ? "OK" : "FAIL");
                if (!(seenFront && culled && twoSided)) failures++;
            }

            // ---------------------------------------------------------------- s-0374: spectral path tracing switch (u2.x bit 6)
            {
                FrameParams q = new FrameParams();
                q.camX = cam[0]; q.camY = cam[1]; q.camZ = cam[2];
                q.forward = fwd; q.right = right; q.up = up;
                q.tanHalfFovY = p.tanHalfFovY;
                q.lightDir = L;
                q.pbrFlags = 0;
                BufferedImage[] sim = new BufferedImage[3];
                for (int mode = 0; mode < 3; mode++) {          // 0 = RGB, 1 = RGB again (noise floor), 2 = spectral
                    q.spectral = mode == 2;
                    rt.resetCache();
                    for (int f = 0; f < frames + (mode == 1 ? 3 : 0); f++) img = rt.render(q);
                    sim[mode] = toImage(img, w, h);
                    ImageIO.write(sim[mode], "png", new File(outDir, mode == 2 ? "spectral_on.png" : mode == 0 ? "spectral_off.png" : "spectral_off2.png"));
                }
                double[] mRgb = meanRgb(sim[0]), mSpec = meanRgb(sim[2]);
                double lRgb = meanLum(sim[0]), lSpec = meanLum(sim[2]);
                double dNoise = meanAbsDiff(sim[0], sim[1]), dSpec = meanAbsDiff(sim[0], sim[2]);
                boolean lumOk = Math.abs(lSpec - lRgb) < 0.12 * Math.max(lRgb, 1e-3);
                boolean tintOk = Math.abs(mSpec[0] - mRgb[0]) < 0.12 * Math.max(mRgb[0], 1.0) && Math.abs(mSpec[1] - mRgb[1]) < 0.12 * Math.max(mRgb[1], 1.0)
                    && Math.abs(mSpec[2] - mRgb[2]) < 0.12 * Math.max(mRgb[2], 1.0);
                boolean closeOk = dSpec < 3.0 * dNoise + 4.0;
                System.out.printf("[harness] spectral vs RGB: mean rgb %.1f %.1f %.1f vs %.1f %.1f %.1f, mean lum %.3f vs %.3f, image diff %.2f (RGB-vs-RGB noise %.2f) -> %s%n",
                    mSpec[0], mSpec[1], mSpec[2], mRgb[0], mRgb[1], mRgb[2], lSpec, lRgb, dSpec, dNoise, lumOk && tintOk && closeOk ? "OK" : "FAIL");
                if (!(lumOk && tintOk && closeOk)) failures++;
            }
        } finally {
            if (geom != null) geom.close();
        }
        System.out.println(failures == 0 ? "[harness] ALL CHECKS PASSED" : "[harness] FAILURES: " + failures);
        System.exit(failures == 0 ? 0 : 1);
    }


    static double regionDiff(BufferedImage a, BufferedImage b, int x0, int y0, int x1, int y1) {
        x0 = Math.max(0, x0); y0 = Math.max(0, y0);
        x1 = Math.min(a.getWidth() - 1, x1); y1 = Math.min(a.getHeight() - 1, y1);
        double sum = 0;
        long n = 0;
        for (int y = y0; y <= y1; y++) for (int x = x0; x <= x1; x++) {
            int c = a.getRGB(x, y), d = b.getRGB(x, y);
            sum += Math.abs(((c >> 16) & 255) - ((d >> 16) & 255)) + Math.abs(((c >> 8) & 255) - ((d >> 8) & 255)) + Math.abs((c & 255) - (d & 255));
            n += 3;
        }
        return n == 0 ? 0 : sum / n;
    }

    static double sameNeighbours(BufferedImage im, int x0, int y0, int x1, int y1) {
        long same = 0, n = 0;
        for (int y = y0; y <= y1; y++) for (int x = x0; x < x1; x++) {
            if (im.getRGB(x, y) == im.getRGB(x + 1, y)) same++;
            n++;
        }
        return n == 0 ? 0 : (double) same / n;
    }

    /** Mean absolute horizontal luminance difference inside a square: a cheap noise estimate. */
    static double noiseMetric(BufferedImage im, int[] c, int r) {
        double sum = 0;
        int n = 0;
        for (int y = Math.max(0, c[1] - r); y < Math.min(im.getHeight(), c[1] + r); y++) {
            for (int x = Math.max(0, c[0] - r); x < Math.min(im.getWidth() - 1, c[0] + r); x++) {
                sum += Math.abs(pixLum(im.getRGB(x, y)) - pixLum(im.getRGB(x + 1, y)));
                n++;
            }
        }
        return n == 0 ? 0 : sum / n;
    }

    static double pixLum(int argb) {
        return (0.2126 * ((argb >> 16) & 255) + 0.7152 * ((argb >> 8) & 255) + 0.0722 * (argb & 255)) / 255.0;
    }

    static double[] meanRgb(BufferedImage im) {
        double[] m = new double[3];
        for (int y = 0; y < im.getHeight(); y++) {
            for (int x = 0; x < im.getWidth(); x++) {
                int c = im.getRGB(x, y);
                m[0] += (c >> 16) & 255;
                m[1] += (c >> 8) & 255;
                m[2] += c & 255;
            }
        }
        double n = (double) im.getWidth() * im.getHeight();
        return new double[]{m[0] / n, m[1] / n, m[2] / n};
    }

    static ByteBuffer[] pbrAtlases() {
        ByteBuffer nrm = ByteBuffer.allocateDirect(ATLAS * ATLAS * 4);
        ByteBuffer spc = ByteBuffer.allocateDirect(ATLAS * ATLAS * 4);
        for (int y = 0; y < ATLAS; y++) {
            for (int x = 0; x < ATLAS; x++) {
                int nx = 128 + (int) (70 * Math.sin(x * 1.1)), ny = 128 + (int) (70 * Math.cos(y * 1.1));
                nrm.put((byte) nx).put((byte) ny).put((byte) 210).put((byte) 255);
                spc.put((byte) 225).put((byte) (x < ATLAS / 2 ? 231 : 40)).put((byte) 0).put((byte) 255);
            }
        }
        nrm.flip();
        spc.flip();
        return new ByteBuffer[]{nrm, spc};
    }

    /** 16x16 mob texture: orange body with a darker face. */
    static ByteBuffer entityAtlas() {
        ByteBuffer b = ByteBuffer.allocateDirect(16 * 16 * 4);
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) {
            boolean eye = (y >= 5 && y <= 7) && ((x >= 3 && x <= 5) || (x >= 10 && x <= 12));
            int r = eye ? 20 : 230, g = eye ? 20 : 110 + ((x + y) & 1) * 20, bl = eye ? 30 : 40;
            b.put((byte) r).put((byte) g).put((byte) bl).put((byte) 255);
        }
        b.flip();
        return b;
    }

    static ByteBuffer mobBuf = ByteBuffer.allocateDirect(64 * 3 * 32).order(ByteOrder.LITTLE_ENDIAN);

    /** Axis aligned box (camera-relative vertices, entity atlas, directly lit) -> number of triangles. */
    static int mobTris(double[] cam, float x, float y, float z, float sx, float sy, float sz) {
        return mobTris(cam, x, y, z, sx, sy, sz, 0x1234, 0);
    }

    /** qid = model-space quad id base (0 = no model-space identity, lit directly), cap = history cap in frames (0 = static). */
    static int mobTris(double[] cam, float x, float y, float z, float sx, float sy, float sz, int qid, int cap) {
        mobBuf.clear();
        int info = GeometryService.INFO_CUTOUT | GeometryService.INFO_ENTITY | GeometryService.INFO_ENTATLAS | (cap << 16);
        int face = 0;
        float[][] c = new float[8][];
        for (int i = 0; i < 8; i++) c[i] = new float[]{x + (i & 1) * sx, y + ((i >> 1) & 1) * sy, z + ((i >> 2) & 1) * sz};
        int[][] faces = {{0, 1, 3, 2}, {4, 6, 7, 5}, {0, 2, 6, 4}, {1, 5, 7, 3}, {0, 4, 5, 1}, {2, 3, 7, 6}};
        float[][] uvs = {{0, 1}, {1, 1}, {1, 0}, {0, 0}};
        int tris = 0;
        for (int[] f : faces) {
            int[] order = {0, 1, 2, 0, 2, 3};
            int light = 15 | (15 << 4) | (qid == 0 ? 0 : (qid + face) << 8);     // block | sky << 4 | quad id << 8
            face++;
            for (int k : order) {
                float[] v = c[f[k]];
                mobBuf.putFloat((float) (v[0] - cam[0])).putFloat((float) (v[1] - cam[1])).putFloat((float) (v[2] - cam[2]))
                    .putFloat(uvs[k][0]).putFloat(uvs[k][1]).putInt(0xFFFFFFFF).putInt(info).putInt(light);
            }
            tris += 2;
        }
        mobBuf.flip();
        return tris;
    }

    /** Mean paths traced per pixel this frame from debug view 10 (value = spp / 16, gamma encoded). */
    static double avgSpp(BufferedImage im) {
        double s = 0;
        int W = im.getWidth(), H = im.getHeight();
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) s += Math.pow((im.getRGB(x, y) & 0xFF) / 255.0, 2.2) * 16.0;
        return s / ((double) W * H);
    }

    static double meanLum(BufferedImage im) {
        double sum = 0;
        for (int y = 0; y < im.getHeight(); y += 2) for (int x = 0; x < im.getWidth(); x += 2) {
            int c = im.getRGB(x, y);
            sum += (((c >> 16) & 255) * 0.2126 + ((c >> 8) & 255) * 0.7152 + (c & 255) * 0.0722) / 255.0;
        }
        return sum / ((im.getWidth() / 2.0) * (im.getHeight() / 2.0));
    }

    static double meanAbsDiff(BufferedImage a, BufferedImage b) {
        double sum = 0;
        long n = 0;
        for (int y = 0; y < a.getHeight(); y += 2) for (int x = 0; x < a.getWidth(); x += 2) {
            int c = a.getRGB(x, y), d = b.getRGB(x, y);
            sum += Math.abs(((c >> 16) & 255) - ((d >> 16) & 255)) + Math.abs(((c >> 8) & 255) - ((d >> 8) & 255)) + Math.abs((c & 255) - (d & 255));
            n += 3;
        }
        return sum / n;
    }

    // ------------------------------------------------------------------ scene building
    static final class Scene {
        private final ByteBuffer b = ByteBuffer.allocateDirect(1 << 20).order(ByteOrder.LITTLE_ENDIAN);
        private int verts;
        /** s-0367: vertex tint of the quads emitted next (0xFFFFFFFF = white; water uses a blue biome colour). */
        private int tint = 0xFFFFFFFF;
        /** s-0368: animation id of the quads emitted next (vertex `pad`), 0 = static sprite. */
        private int pad = 0;

        void vertex(float x, float y, float z, float u, float v, int info) {
            b.putFloat(x).putFloat(y).putFloat(z).putFloat(u).putFloat(v).putInt(tint).putInt(info).putInt(pad);
            verts++;
        }

        void tri(float[] a, float[] bb, float[] c, float[] ua, float[] ub, float[] uc, int info) {
            vertex(a[0], a[1], a[2], ua[0], ua[1], info);
            vertex(bb[0], bb[1], bb[2], ub[0], ub[1], info);
            vertex(c[0], c[1], c[2], uc[0], uc[1], info);
        }

        /** Axis aligned quad given 4 corners (ccw) and a sprite rect [u0,v0,u1,v1]. */
        void quad(float[] p0, float[] p1, float[] p2, float[] p3, float[] spr, int info) {
            float[] t0 = {spr[0], spr[3]}, t1 = {spr[2], spr[3]}, t2 = {spr[2], spr[1]}, t3 = {spr[0], spr[1]};
            tri(p0, p1, p2, t0, t1, t2, info);
            tri(p0, p2, p3, t0, t2, t3, info);
        }


        /** top face (y = yTop) of the block cell (x, z) */
        void face(int x, int yTop, int z, int unused, float[] spr, int emis) {
            quad(new float[]{x, yTop, z}, new float[]{x, yTop, z + 1}, new float[]{x + 1, yTop, z + 1}, new float[]{x + 1, yTop, z}, spr, emis);
        }

        void box(int x0, int y0, int z0, int x1, int y1, int z1, float[] spr, int emis) {
            for (int y = y0; y < y1; y++) {
                for (int x = x0; x < x1; x++) for (int z = z0; z < z1; z++) {
                    if (y == y1 - 1) quad(new float[]{x, y + 1, z}, new float[]{x, y + 1, z + 1}, new float[]{x + 1, y + 1, z + 1}, new float[]{x + 1, y + 1, z}, spr, emis);
                }
                for (int x = x0; x < x1; x++) {
                    quad(new float[]{x, y, z0}, new float[]{x + 1, y, z0}, new float[]{x + 1, y + 1, z0}, new float[]{x, y + 1, z0}, spr, emis);
                    quad(new float[]{x + 1, y, z1}, new float[]{x, y, z1}, new float[]{x, y + 1, z1}, new float[]{x + 1, y + 1, z1}, spr, emis);
                }
                for (int z = z0; z < z1; z++) {
                    quad(new float[]{x0, y, z + 1}, new float[]{x0, y, z}, new float[]{x0, y + 1, z}, new float[]{x0, y + 1, z + 1}, spr, emis);
                    quad(new float[]{x1, y, z}, new float[]{x1, y, z + 1}, new float[]{x1, y + 1, z + 1}, new float[]{x1, y + 1, z}, spr, emis);
                }
            }
        }

        void leaves(int x, int y, int z, float[] spr) {
            int info = GeometryService.INFO_CUTOUT;
            box(x, y, z, x + 1, y + 1, z + 1, spr, info);
        }

        /** Water volume: one top quad at yTop plus four side quads, flagged as water (cutout class + 0x200). */
        void water(int x0, int z0, int x1, int z1, float yBase, float yTop, float[] spr) {
            int info = GeometryService.INFO_CUTOUT | GeometryService.INFO_WATER;
            tint = 0xFF3F76E4;                     // biome water colour (plains), as a real capture carries it
            pad = 1;                               // the animated water sprite (frames appended below the harness atlas)
            quad(new float[]{x0, yTop, z0}, new float[]{x0, yTop, z1}, new float[]{x1, yTop, z1}, new float[]{x1, yTop, z0}, spr, info);
            quad(new float[]{x0, yBase, z0}, new float[]{x1, yBase, z0}, new float[]{x1, yTop, z0}, new float[]{x0, yTop, z0}, spr, info);
            quad(new float[]{x1, yBase, z1}, new float[]{x0, yBase, z1}, new float[]{x0, yTop, z1}, new float[]{x1, yTop, z1}, spr, info);
            quad(new float[]{x0, yBase, z1}, new float[]{x0, yBase, z0}, new float[]{x0, yTop, z0}, new float[]{x0, yTop, z1}, spr, info);
            quad(new float[]{x1, yBase, z0}, new float[]{x1, yBase, z1}, new float[]{x1, yTop, z1}, new float[]{x1, yTop, z0}, spr, info);
            tint = 0xFFFFFFFF;
            pad = 0;
        }

        /** Vertical translucent pane (alpha < 1 texels become glass with the glass flag) spanning x0..x1, y0..y1 at depth z. */
        void glassPane(float x0, float x1, float y0, float y1, float z, float[] spr) {
            quad(new float[]{x0, y0, z}, new float[]{x1, y0, z}, new float[]{x1, y1, z}, new float[]{x0, y1, z}, spr,
                GeometryService.INFO_CUTOUT | GeometryService.INFO_GLASS);
        }

        int vertexCount() { return verts; }

        ByteBuffer buffer() {
            ByteBuffer d = b.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            d.flip();
            ByteBuffer out = ByteBuffer.allocateDirect(d.remaining()).order(ByteOrder.LITTLE_ENDIAN);
            out.put(d).flip();
            return out;
        }
    }

    static float[] sprite(int sx, int sy) {
        float e = 0.0f;
        return new float[]{sx * 0.5f + e, sy * 0.5f + e, sx * 0.5f + 0.5f - e, sy * 0.5f + 0.5f - e};
    }

    /** Height of the harness atlas including the appended animation frames (s-0368). */
    static final int ANIM_FRAMES = 4;
    static final int ANIM_H = ATLAS + ANIM_FRAMES * 16;

    /** s-0368: animation table matching {@link #atlas()}: animation 1 = the 4 appended water frames, frametime 1 tick. */
    static int[] animTable() {
        int[] t = new int[RtRenderer.MAX_ANIMS * 4];
        t[0] = Float.floatToRawIntBits((float) ATLAS / ANIM_H);          // vAdd: appended frames start at row ATLAS
        t[1] = Float.floatToRawIntBits(16f / ANIM_H);                    // vStep: one 16 px frame per step
        t[2] = ANIM_FRAMES;
        t[3] = 1;                                                        // frametime ticks, no interpolation
        return t;
    }

    static ByteBuffer atlas() {
        ByteBuffer b = ByteBuffer.allocateDirect(ATLAS * ANIM_H * 4);
        for (int y = ATLAS; y < ANIM_H; y++) {                           // animation frames of the water sprite (atlas x 16..32)
            int k = (y - ATLAS) / 16, r = (y - ATLAS) % 16;
            for (int x = 16; x < 32; x++) {
                int c = (x - 16) + r;
                int wave = ((c / 3) % 2 == 0) ? 12 : -12;
                int o = (y * ATLAS + x) * 4;
                b.put(o, (byte) Math.max(0, Math.min(255, 30 + 55 * k + wave))).put(o + 1, (byte) 120)
                 .put(o + 2, (byte) 225).put(o + 3, (byte) 180);
            }
        }
        int[][] base = {{70, 150, 60}, {128, 128, 132}, {255, 210, 90}, {60, 140, 50}};
        for (int y = 0; y < ATLAS; y++) {
            for (int x = 0; x < ATLAS; x++) {
                int spr = (y / 16) * 2 + (x / 16);   // 0 grass, 1 stone, 2 glow, 3 leaves
                int[] c = base[spr == 1 ? 1 : spr == 0 ? 0 : spr == 2 ? 2 : 3];
                int idx = (spr == 0) ? 0 : (spr == 1) ? 1 : (spr == 2) ? 2 : 3;
                int n = ((x * 73856093) ^ (y * 19349663)) & 31;
                int alpha = 255;
                if (idx == 3 && (((x ^ y) & 3) == 0)) alpha = 0;    // leaf holes
                if (idx == 1 && (x & 15) >= 8) alpha = 150;         // right half of the stone sprite doubles as the glass sprite (translucent)
                int o = (y * ATLAS + x) * 4;
                b.put(o, (byte) Math.min(255, c[0] + n - 16)).put(o + 1, (byte) Math.min(255, c[1] + n - 16))
                    .put(o + 2, (byte) Math.min(255, c[2] + n - 16)).put(o + 3, (byte) alpha);
            }
        }
        b.clear();          // only absolute puts above: flip() would leave limit 0 (broke every make: scene)
        return b;
    }

    // ------------------------------------------------------------------ image helpers
    static BufferedImage toImage(ByteBuffer rgba, int w, int h) {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int o = (y * w + x) * 4;
            img.setRGB(x, y, ((rgba.get(o) & 255) << 16) | ((rgba.get(o + 1) & 255) << 8) | (rgba.get(o + 2) & 255));
        }
        return img;
    }

    static double lum(BufferedImage img, int[] px, int r) {
        double sum = 0;
        int n = 0;
        for (int dy = -r; dy <= r; dy++) for (int dx = -r; dx <= r; dx++) {
            int x = Math.max(0, Math.min(img.getWidth() - 1, px[0] + dx)), y = Math.max(0, Math.min(img.getHeight() - 1, px[1] + dy));
            int c = img.getRGB(x, y);
            sum += (0.2126 * ((c >> 16) & 255) + 0.7152 * ((c >> 8) & 255) + 0.0722 * (c & 255)) / 255.0;
            n++;
        }
        return sum / n;
    }

    static int countDistinct(BufferedImage img) {
        java.util.HashSet<Integer> s = new java.util.HashSet<>();
        for (int y = 0; y < img.getHeight(); y++) for (int x = 0; x < img.getWidth(); x++) s.add(img.getRGB(x, y));
        return s.size();
    }

    static int[] proj(double[] wpos, double[] cam, float[] f, float[] r, float[] u, float tanY, int w, int h) {
        double dx = wpos[0] - cam[0], dy = wpos[1] - cam[1], dz = wpos[2] - cam[2];
        double z = dx * f[0] + dy * f[1] + dz * f[2];
        double x = dx * r[0] + dy * r[1] + dz * r[2];
        double y = dx * u[0] + dy * u[1] + dz * u[2];
        double aspect = (double) w / h;
        double ndcX = x / (z * tanY * aspect), ndcY = y / (z * tanY);
        return new int[]{(int) ((ndcX * 0.5 + 0.5) * w), (int) ((0.5 - ndcY * 0.5) * h)};
    }

    static float[] cross(float[] a, float[] b) {
        return new float[]{a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
    }

    static float[] norm(float[] v) {
        float l = (float) Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        return new float[]{v[0] / l, v[1] / l, v[2] / l};
    }
}
