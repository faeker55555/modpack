package dev.texelrt.harness;

import dev.texelrt.geom.GeometryService;
import dev.texelrt.vk.FrameParams;
import dev.texelrt.vk.RtRenderer;
import dev.texelrt.vk.VulkanContext;

import javax.imageio.ImageIO;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * s-0697 (u-0521/u-0522): a closed house lit by ONE placed torch block (vanilla template_torch planes: full faces,
 * only a 2x10 texel stripe opaque). -Dtorch.lava=true adds a sealed lava lake under the floor (thousands of far lights).
 * usage: HARNESS_MAIN=TorchBench ./harness.sh outDir        (writes f0002/f0008/f0032/f0128.png)
 *        -Dtorch.ref=true writes ref.png (many paths, long history, no ReGIR).
 */
public final class TorchBench {
    static final int W = 640, H = 360, AT = 32;

    public static void main(String[] args) throws Exception {
        File out = new File(args.length > 0 ? args[0] : "torch_out");
        out.mkdirs();
        boolean ref = Boolean.getBoolean("torch.ref"), lava = Boolean.getBoolean("torch.lava");
        try (VulkanContext ctx = VulkanContext.create(false); RtRenderer rt = new RtRenderer(ctx, W, H)) {
            rt.setAtlas(atlas(), AT, AT);
            rt.setAnimTable(new int[RtRenderer.MAX_ANIMS * 4], 0, 1f);
            put(rt, 1L, 0, 0, 0, room());
            if (lava) {
                long key = 10L;
                for (int sx = -1; sx <= 1; sx++) for (int sz = -1; sz <= 1; sz++) put(rt, key++, sx, -1, sz, lake());
            }
            FrameParams p = new FrameParams();
            double[] cam = {2.5, 3.6, 2.5};
            p.camX = cam[0]; p.camY = cam[1]; p.camZ = cam[2];
            float[] fwd = Harness.norm(new float[]{7.5f, -2.2f, 7.5f});
            float[] right = Harness.norm(Harness.cross(fwd, new float[]{0, 1, 0}));
            p.forward = fwd; p.right = right; p.up = Harness.cross(right, fwd);
            p.tanHalfFovY = (float) Math.tan(Math.toRadians(38));
            p.exposure = 16.0f;
            p.radianceCells = !ref;
            p.adaptive = false;
            p.pathsPerTexel = ref ? 8 : 1;
            p.historyCap = ref ? 4096f : 48f;
            p.regir = !ref;
            ByteBuffer img = null;
            int frames = ref ? 1500 : 128;
            for (int f = 1; f <= frames; f++) {
                img = rt.render(p);
                if (!ref && (f == 2 || f == 8 || f == 32 || f == 128))
                    ImageIO.write(Harness.toImage(img, W, H), "png", new File(out, String.format("f%04d.png", f)));
            }
            if (ref) ImageIO.write(Harness.toImage(img, W, H), "png", new File(out, "ref.png"));
        }
    }

    static void put(RtRenderer rt, long key, int sx, int sy, int sz, Harness.Scene s) {
        GeometryService.Meshed m = GeometryService.packLocally((int) key, sx, sy, sz, s.buffer(), s.vertexCount());
        rt.putSection(key, sx * 16, sy * 16, sz * 16, m.verts(), m.nOpaque(), m.nCutout());
    }

    static void quad(Harness.Scene s, float[] spr, int info, float... c) {
        s.quad(new float[]{c[0], c[1], c[2]}, new float[]{c[3], c[4], c[5]}, new float[]{c[6], c[7], c[8]}, new float[]{c[9], c[10], c[11]}, spr, info);
    }

    static Harness.Scene room() {
        Harness.Scene s = new Harness.Scene();
        float[] stone = Harness.sprite(1, 0), wood = Harness.sprite(0, 0), torch = Harness.sprite(1, 1);
        for (int a = 1; a < 15; a++) {
            for (int b = 1; b < 15; b++) {
                quad(s, wood, 0, a, 1, b, a, 1, b + 1, a + 1, 1, b + 1, a + 1, 1, b);
                quad(s, stone, 0, a, 6, b, a + 1, 6, b, a + 1, 6, b + 1, a, 6, b + 1);
            }
            for (int y = 1; y < 6; y++) {
                quad(s, stone, 0, a, y, 1, a + 1, y, 1, a + 1, y + 1, 1, a, y + 1, 1);
                quad(s, stone, 0, a + 1, y, 15, a, y, 15, a, y + 1, 15, a + 1, y + 1, 15);
                quad(s, stone, 0, 1, y, a + 1, 1, y, a, 1, y + 1, a, 1, y + 1, a + 1);
                quad(s, stone, 0, 15, y, a, 15, y, a + 1, 15, y + 1, a + 1, 15, y + 1, a);
            }
        }
        // a table-like block and a pillar so that there are shadows
        s.box(6, 1, 10, 8, 2, 12, wood, 0);
        s.box(11, 1, 6, 12, 5, 7, stone, 0);
        // torch block in cell (9, 1, 9)
        int t = GeometryService.INFO_CUTOUT | 14;
        float x0 = 9 + 7 / 16f, x1 = 9 + 9 / 16f, z0 = 9 + 7 / 16f, z1 = 9 + 9 / 16f;
        quad(s, torch, t, x0, 1, 9, x0, 1, 10, x0, 2, 10, x0, 2, 9);
        quad(s, torch, t, x1, 1, 10, x1, 1, 9, x1, 2, 9, x1, 2, 10);
        quad(s, torch, t, 10, 1, z0, 9, 1, z0, 9, 2, z0, 10, 2, z0);
        quad(s, torch, t, 9, 1, z1, 10, 1, z1, 10, 2, z1, 9, 2, z1);
        return s;
    }

    static Harness.Scene lake() {
        Harness.Scene s = new Harness.Scene();
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) s.face(x, 8, z, 0, Harness.sprite(0, 1), 15);
        return s;
    }

    /** 2x2 sprites of 16x16: wood (0,0), stone (1,0), lava (0,1), torch (1,1). */
    static ByteBuffer atlas() {
        ByteBuffer b = ByteBuffer.allocateDirect(AT * AT * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int y = 0; y < AT; y++) for (int x = 0; x < AT; x++) {
            int sx = x / 16, sy = y / 16, tx = x % 16, ty = y % 16;
            int n = ((tx * 7 + ty * 13) % 5) * 6;
            int r, g, bl, a = 255;
            if (sy == 0) { r = sx == 0 ? 160 + n : 128 + n; g = sx == 0 ? 120 + n : 128 + n; bl = sx == 0 ? 80 : 128 + n; }
            else if (sx == 0) { r = 230; g = 110 + n * 2; bl = 20; }
            else {
                boolean stripe = (tx == 7 || tx == 8) && ty >= 6;
                a = stripe ? 255 : 0;
                boolean flame = ty < 8;
                r = flame ? 255 : 100; g = flame ? 210 : 70; bl = flame ? 110 : 35;
            }
            b.put((byte) r).put((byte) g).put((byte) bl).put((byte) a);
        }
        b.flip();
        return b;
    }
}
