package dev.texelrt.harness;

import dev.texelrt.scene.SceneCapture;
import dev.texelrt.vk.FrameParams;
import dev.texelrt.vk.RtRenderer;
import dev.texelrt.vk.VulkanContext;

import javax.imageio.ImageIO;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.file.Path;

/**
 * s-0578: still pictures of a capture with chosen settings.
 * usage: ShotBench width height outDir capture[,capture...]
 * -Dshot.cfgs="name:field=value;field=value|name2:..."  (public FrameParams fields)   -Dshot.frames=8,64,600
 */
public final class ShotBench {
    public static void main(String[] args) throws Exception {
        int w = Integer.parseInt(args[0]), h = Integer.parseInt(args[1]);
        File out = new File(args[2]);
        out.mkdirs();
        String[] cfgs = System.getProperty("shot.cfgs", "base:").split("\\|");
        String[] at = System.getProperty("shot.frames", "600").split(",");
        try (VulkanContext ctx = VulkanContext.create(false)) {
            for (String file : args[3].split(",")) {
                SceneCapture cap = SceneCapture.read(Path.of(file));
                String tag = new File(file).getName().replace(".rtcap", "").replaceAll(".*-", "");
                for (String cfg : cfgs) {
                    String[] nv = cfg.split(":", 2);
                    try (RtRenderer rt = new RtRenderer(ctx, w, h)) {
                        rt.setAtlas(cap.atlasRgba(), cap.atlasW, cap.atlasH);
                        ByteBuffer n = cap.pbrNormalRgba(), s = cap.pbrSpecRgba();
                        if (n != null && s != null) rt.setPbrAtlas(n, s, cap.atlasW, cap.atlasH);
                        // section upload cost: the first pass includes JIT warm-up, later passes replace the same sections
                        for (int pass = 0; pass < Integer.getInteger("shot.uploadPasses", 1); pass++) {
                            long in = rt.inputTris, gone = rt.mergedAway, u0 = System.nanoTime();
                            for (SceneCapture.Section sc : cap.sections) rt.putSection(sc.key, sc.sx << 4, sc.sy << 4, sc.sz << 4, sc.verts, sc.nOpaque, sc.nCutout);
                            System.out.printf("[shot] upload pass %d: %d sections %.3f ms each%n", pass, cap.sections.size(), (System.nanoTime() - u0) / 1e6 / cap.sections.size());
                            if (pass > 0) { rt.inputTris = in; rt.mergedAway = gone; }
                        }
                        System.out.printf("[shot] %s tris in %d, merged away %d%n", tag, rt.inputTris, rt.mergedAway);
                        rt.setEntities(null, 0);
                        FrameParams p = cap.params.copy();
                        if (nv.length > 1) for (String kv : nv[1].split(";")) {
                            if (kv.isBlank()) continue;
                            String[] e = kv.split("=");
                            java.lang.reflect.Field f = FrameParams.class.getField(e[0]);
                            if (f.getType() == int.class) f.setInt(p, Integer.parseInt(e[1]));
                            else if (f.getType() == float.class) f.setFloat(p, Float.parseFloat(e[1]));
                            else if (f.getType() == boolean.class) f.setBoolean(p, Boolean.parseBoolean(e[1]));
                        }
                        int done = 0;
                        for (String a : at) {
                            int target = Integer.parseInt(a.trim());
                            ByteBuffer img = null;
                            long t0 = System.nanoTime();
                            int from = done;
                            while (done < target) { img = rt.render(p); done++; }
                            System.out.printf("[shot] %s %s f%d %.2f ms/frame tris %d%n", tag, nv[0], target, (System.nanoTime() - t0) / 1e6 / Math.max(1, done - from), rt.triangleCount());
                            if (img != null) ImageIO.write(Harness.toImage(img, w, h), "png", new File(out, tag + "_" + nv[0] + "_f" + target + ".png"));
                        }
                    }
                }
                System.out.println("[shot] params pbrFlags=" + cap.params.pbrFlags + " reconstruct=" + cap.params.reconstruct + " adaptive=" + cap.params.adaptive
                    + " history=" + cap.params.historyCap + " cam " + cap.params.camX + " " + cap.params.camY + " " + cap.params.camZ);
            }
        }
        System.exit(0);
    }
}
