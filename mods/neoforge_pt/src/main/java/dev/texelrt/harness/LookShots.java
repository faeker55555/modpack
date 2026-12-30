package dev.texelrt.harness;

import dev.texelrt.scene.SceneCapture;
import dev.texelrt.vk.FrameParams;
import dev.texelrt.vk.RtRenderer;
import dev.texelrt.vk.VulkanContext;

import javax.imageio.ImageIO;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Before / after pictures of one scene at several sun heights (s-0534). usage: LookShots w h outDir source[;source] elevations [yawOffsetDeg] [pitchDeg] [upBlocks]
 * source = .rtcap or preset@view; elevation in degrees, below 0 = night (moon). Writes tag_e<elev>_{old,new}.png and prints GPU times (last 20 of 90 frames).
 */
public final class LookShots {
    /** Same light set-up as RtController.frameParams for a sun at this elevation (east-west path, z = 0). */
    static void sun(FrameParams p, double elevDeg) {
        double a = Math.toRadians(elevDeg);
        float sx = (float) Math.cos(a), sy = (float) Math.sin(a);
        float day = (float) Math.max(0, Math.min(1, (sy + 0.05) / 0.30));
        if (sy > 0f) {
            float k = (float) Math.min(1.0, sy / 0.12), warm = 1f - (float) Math.min(1.0, sy / 0.45);
            p.lightDir = new float[]{sx, sy, 0f};
            p.lightColor = new float[]{3.0f * k, (2.85f - 0.9f * warm) * k, (2.6f - 1.5f * warm) * k};
            p.dayFactor = day; p.skyIntensity = 0.06f + 0.94f * day;
        } else {
            p.lightDir = new float[]{-sx, -sy, 0f};
            p.lightColor = new float[]{0.16f, 0.19f, 0.30f};
            p.dayFactor = 0f; p.skyIntensity = 0.06f;
        }
    }
    static java.util.Map<String, int[]> blockTextures(String jar) throws Exception {
        java.util.Map<String, int[]> m = new java.util.HashMap<>();
        try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(jar)) {
            for (var e : java.util.Collections.list(z.entries())) {
                String n = e.getName();
                if (!n.startsWith("assets/minecraft/textures/block/") || !n.endsWith(".png")) continue;
                java.awt.image.BufferedImage im = ImageIO.read(z.getInputStream(e));
                if (im == null || im.getWidth() != 16 || im.getHeight() < 16) continue;
                int[] t = new int[256];
                for (int i = 0; i < 256; i++) { int c = im.getRGB(i % 16, i / 16); t[i] = (c >>> 24) == 0 ? 0 : (c & 0xFF00FF00) | (c >> 16 & 255) | (c & 255) << 16; }
                m.put("block/" + n.substring(n.lastIndexOf('/') + 1, n.length() - 4), t);
            }
        }
        return m;
    }
    static void look(FrameParams p) {
        p.radianceCells = true; p.reconstruct = 1; p.fogFroxels = true; p.physicalSky = true; p.clouds = true; p.toneMap = 1; p.autoExposure = true;
    }
    public static void main(String[] a) throws Exception {
        int w = Integer.parseInt(a[0]), h = Integer.parseInt(a[1]);
        File out = new File(a[2]);
        out.mkdirs();
        double yaw = a.length > 5 ? Math.toRadians(Double.parseDouble(a[5])) : 0, up = a.length > 7 ? Double.parseDouble(a[7]) : 0;
        try (VulkanContext ctx = VulkanContext.create(false)) {
            for (String src : a[3].split(";")) {
                SceneCapture cap;
                String tag;
                if (src.endsWith(".rtcap")) { cap = SceneCapture.read(Path.of(src)); tag = new File(src).getName().replace(".rtcap", ""); }
                else { String[] q = src.split("@"); cap = CaptureBench.make(q[0], q.length > 1 ? Integer.parseInt(q[1]) : 0); tag = src.replace('@', '_'); }
                System.out.println("[look] " + SceneCapture.describe(cap));
                try (RtRenderer rt = new RtRenderer(ctx, w, h)) {
                    rt.setAtlas(cap.atlasRgba(), cap.atlasW, cap.atlasH);
                    ByteBuffer pn = cap.pbrNormalRgba(), ps = cap.pbrSpecRgba();
                    boolean havePbr = pn != null && ps != null;
                    String jar = System.getProperty("look.autopbr");          // jar with assets/minecraft/textures/block/*.png: derive materials for the "new" picture
                    dev.texelrt.scene.AutoPbr auto = null;
                    if (havePbr) rt.setPbrAtlas(pn, ps, cap.atlasW, cap.atlasH);
                    else if (jar != null) {
                        var names = dev.texelrt.scene.AutoPbr.locate(cap.atlasRgba(), cap.atlasW, cap.atlasH, blockTextures(jar));
                        auto = new dev.texelrt.scene.AutoPbr(cap.atlasRgba(), cap.atlasW, cap.atlasH, names, null, null, null, null);
                        System.out.println("[look] auto materials: " + names.size() + " sprites located, " + auto.painted + " painted, " + auto.emissive.size() + " emissive");
                    }
                    for (SceneCapture.Section s : cap.sections) rt.putSection(s.key, s.sx << 4, s.sy << 4, s.sz << 4, s.verts, s.nOpaque, s.nCutout);
                    for (String es : a[4].split(",")) for (boolean neu : new boolean[]{false, true}) {
                        FrameParams p = cap.params.copy();
                        if (!havePbr) p.pbrFlags &= ~(5 | FrameParams.FLAG_SSS);
                        if (auto != null && neu) {
                            rt.setPbrAtlas(auto.normal, auto.spec, cap.atlasW, cap.atlasH);
                            p.pbrFlags |= 1 | 2 | 4 | FrameParams.FLAG_TEXEL_PERFECT | FrameParams.FLAG_SSS;
                        } else if (auto != null) rt.clearPbrAtlas();
                        if (!es.equals("cap")) sun(p, Double.parseDouble(es));
                        if (yaw != 0 || a.length > 6) {
                            double y0 = Math.atan2(p.forward[0], p.forward[2]) + yaw, pt = a.length > 6 ? Math.toRadians(Double.parseDouble(a[6])) : Math.asin(p.forward[1]);
                            float cy = (float) Math.cos(y0), sy = (float) Math.sin(y0), cp = (float) Math.cos(pt), sp = (float) Math.sin(pt);
                            p.forward = new float[]{sy * cp, sp, cy * cp};
                            p.right = new float[]{-cy, 0, sy};
                            p.up = new float[]{-sy * sp, cp, -cy * sp};
                        }
                        p.camY += up;
                        if (p.fogDensity <= 0) { p.fogDensity = 0.004f; p.fogSteps = 10; }
                        if (neu) look(p);
                        rt.resetCache();
                        ByteBuffer img = null;
                        double[] g = new double[5];
                        for (int i = 0; i < 90; i++) {
                            p.time = 100f + i / 60f;
                            img = rt.render(p);
                            if (i >= 70) for (int k = 0; k < 5; k++) g[k] += rt.gpuMs[k] / 20;
                        }
                        ImageIO.write(Harness.toImage(img, w, h), "png", new File(out, tag + "_e" + es + (neu ? "_new" : "_old") + ".png"));
                        System.out.printf(Locale.ROOT, "[look] %-28s sun %4s %s | gpu %.2f = setup %.2f primary %.2f trace %.2f resolve %.2f | exposure x%.2f lights %d%n", tag, es, neu ? "new" : "old",
                            g[4], g[0], g[1], g[2], g[3], rt.autoExposureScale(), rt.lightCount());
                    }
                }
            }
        }
        System.out.println("[look] DONE");
        System.exit(0);
    }
}
