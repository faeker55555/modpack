package dev.texelrt.mc;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.lwjgl.system.MemoryUtil;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Builds the labPBR 1.3 companions of the block atlas. For every block-atlas sprite {@code ns:dir/name} the
 * active resource packs may provide {@code assets/ns/textures/dir/name_n.png} (normal: rg = xy, b = AO, a = height)
 * and {@code name_s.png} (specular: r = perceptual smoothness, g = F0 / metal id, b = porosity / SSS, a = emission).
 * The result has exactly the size and sprite layout of the albedo atlas, so the shaders reuse the albedo UVs.
 * Sprites without data keep the defaults (flat normal, no AO, smoothness 0, F0 = 10/255, no emission).
 * Animated textures use their first frame. Textures whose resolution differs from the albedo sprite are
 * nearest-resampled.
 */
public final class PbrTextures {
    /** Buffers are null when no pack provides any material texture. Free them with {@link MemoryUtil#memFree}. */
    public record Result(ByteBuffer normal, ByteBuffer spec, int w, int h, int normalCount, int specCount) {}

    private static final int DEFAULT_NORMAL = 0xFFFF8080;   // ABGR: r128 g128 b255 a255
    private static final int DEFAULT_SPEC = 0xFF000A00;     // ABGR: r0 g10 b0 a255

    /** s-0375: block-atlas sprites whose _s.png has at least one emission texel (alpha 1..254). Replaced atomically by build(). */
    private static volatile Set<ResourceLocation> emissiveSprites = Set.of();

    /** True when the sprite has a real labPBR emission map; then the block light level must not make the whole quad emit. */
    public static boolean hasEmissionMap(ResourceLocation sprite) {
        return emissiveSprites.contains(sprite);
    }

    private static volatile int autoCount = 0;
    /** Sprites that got a derived material in the last build. */
    public static int autoCount() { return autoCount; }

    /** {@code atlasRgba}: pixels of the block atlas (RGBA8); when given, sprites without pack data get materials derived from their own texture (AutoPbr). */
    public static Result build(Minecraft mc, int w, int h, ByteBuffer atlasRgba) {
        emissiveSprites = Set.of();
        autoCount = 0;
        ResourceManager rm = mc.getResourceManager();
        TextureAtlas atlas = mc.getModelManager().getAtlas(TextureAtlas.LOCATION_BLOCKS);
        Map<ResourceLocation, Resource> n = rm.listResources("textures", l -> l.getPath().endsWith("_n.png"));
        Map<ResourceLocation, Resource> s = rm.listResources("textures", l -> l.getPath().endsWith("_s.png"));
        if (n.isEmpty() && s.isEmpty() && atlasRgba == null) return new Result(null, null, w, h, 0, 0);
        ByteBuffer nb = alloc(w, h, DEFAULT_NORMAL);
        ByteBuffer sb = alloc(w, h, DEFAULT_SPEC);
        Set<String> doneN = new HashSet<>(), doneS = new HashSet<>();
        int nc = paint(atlas, n, "_n.png", nb, w, h, null, doneN);
        Set<ResourceLocation> emis = new HashSet<>();
        int sc = paint(atlas, s, "_s.png", sb, w, h, emis, doneS);
        if (atlasRgba != null) {
            java.util.List<dev.texelrt.scene.AutoPbr.Sprite> all = new java.util.ArrayList<>();
            for (Map.Entry<ResourceLocation, TextureAtlasSprite> e : atlas.getTextures().entrySet()) {
                TextureAtlasSprite sp = e.getValue();
                all.add(new dev.texelrt.scene.AutoPbr.Sprite(e.getKey().toString(), sp.getX(), sp.getY(), sp.contents().width(), sp.contents().height()));
            }
            dev.texelrt.scene.AutoPbr auto = new dev.texelrt.scene.AutoPbr(atlasRgba, w, h, all, nb, sb, doneN, doneS);
            autoCount = auto.painted;
            nc += auto.painted;
            sc += auto.painted;
            for (String id : auto.emissive) emis.add(ResourceLocation.parse(id));
        }
        // s-0641: snow marker and ice F0 must survive pack maps
        java.util.List<dev.texelrt.scene.AutoPbr.Sprite> fix = new java.util.ArrayList<>();
        for (Map.Entry<ResourceLocation, TextureAtlasSprite> e : atlas.getTextures().entrySet()) {
            TextureAtlasSprite sp = e.getValue();
            fix.add(new dev.texelrt.scene.AutoPbr.Sprite(e.getKey().toString(), sp.getX(), sp.getY(), sp.contents().width(), sp.contents().height()));
        }
        int fixed = "false".equals(System.getProperty("texelrt.matFix")) ? 0 : dev.texelrt.scene.MaterialFixups.apply(sb, w, h, fix);   // A/B: -Dtexelrt.matFix=false
        dev.texelrt.TexelRtMod.LOG.info("TexelRT: snow / ice specular fixups on {} sprites ({} pack spec maps)", fixed, doneS.size());
        emissiveSprites = Set.copyOf(emis);
        if (nc + sc == 0) {
            MemoryUtil.memFree(nb);
            MemoryUtil.memFree(sb);
            return new Result(null, null, w, h, 0, 0);
        }
        return new Result(nb, sb, w, h, nc, sc);
    }

    private static ByteBuffer alloc(int w, int h, int fill) {
        ByteBuffer b = MemoryUtil.memAlloc(w * h * 4);
        b.order(ByteOrder.LITTLE_ENDIAN);
        IntBuffer ib = b.asIntBuffer();
        for (int i = 0, n = w * h; i < n; i++) ib.put(i, fill);
        return b;
    }

    private static int paint(TextureAtlas atlas, Map<ResourceLocation, Resource> files, String suffix, ByteBuffer dst, int w, int h, Set<ResourceLocation> emissive, Set<String> done) {
        IntBuffer out = dst.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        int count = 0;
        for (Map.Entry<ResourceLocation, Resource> e : files.entrySet()) {
            String path = e.getKey().getPath();
            if (!path.startsWith("textures/")) continue;
            String id = path.substring("textures/".length(), path.length() - suffix.length());
            ResourceLocation spriteId = ResourceLocation.fromNamespaceAndPath(e.getKey().getNamespace(), id);
            TextureAtlasSprite sp = atlas.getSprite(spriteId);
            if (!sp.contents().name().equals(spriteId)) continue;       // not a block-atlas sprite (missing-texture fallback)
            int sx = sp.getX(), sy = sp.getY(), sw = sp.contents().width(), sh = sp.contents().height();
            if (sx < 0 || sy < 0 || sx + sw > w || sy + sh > h || sw <= 0 || sh <= 0) continue;
            try (InputStream in = e.getValue().open(); NativeImage img = NativeImage.read(in)) {
                boolean hasEmis = false;
                double scale = (double) img.getWidth() / sw;                 // pack texture may be higher resolution
                for (int y = 0; y < sh; y++) {
                    int srcY = Math.min(img.getHeight() - 1, (int) ((y + 0.5) * scale));
                    for (int x = 0; x < sw; x++) {
                        int srcX = Math.min(img.getWidth() - 1, (int) ((x + 0.5) * scale));
                        int px = img.getPixelRGBA(srcX, srcY);
                        out.put((sy + y) * w + sx + x, px);
                        int ea = px >>> 24;                                  // labPBR emission: 0 / 255 = none, 1..254 = emissive
                        if (ea > 0 && ea < 255) hasEmis = true;
                    }
                }
                if (emissive != null && hasEmis) emissive.add(spriteId);
                count++;
                done.add(spriteId.toString());
            } catch (Exception ex) {
                dev.texelrt.TexelRtMod.LOG.warn("TexelRT: cannot read PBR texture {}: {}", e.getKey(), ex.toString());
            }
        }
        return count;
    }

    private PbrTextures() {}
}
