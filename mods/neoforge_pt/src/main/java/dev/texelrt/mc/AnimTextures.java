package dev.texelrt.mc;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.lwjgl.system.MemoryUtil;

import java.io.InputStream;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Animated block textures (s-0368). The block atlas only holds frame 0 of every sprite; this class appends the remaining
 * frames of every ANIMATED sprite (any block-atlas sprite whose resource has a {@code .png.mcmeta} with an
 * {@code animation} section: water, lava, fire, nether portal, sea lantern, campfire, ...) below the original atlas,
 * so the shaders can look up frame k of a sprite by shifting V. Frame order from the mcmeta ({@code frames}) is baked
 * in, so frame k of the appended strip is the k-th time step; {@code frametime} (ticks) and {@code interpolate} go into
 * the per-animation table.
 *
 * <p>Every vertex carries its sprite's animation id in the vertex {@code pad} field (0 = static sprite), written by
 * {@link SectionMesher}; the shader turns that into a UV offset at the shaded time. Only the albedo atlas is animated -
 * the labPBR {@code _n}/{@code _s} companions stay on frame 0.
 */
public final class AnimTextures {
    public static final int MAX_ANIMS = 64;
    public static final int MAX_FRAMES = 64;
    public static final int MAX_HEIGHT = 16384;
    /** Per-animation table entry layout (uvec4 in the Frame UBO): x = float vAdd, y = float vStep, z = frames, w = frametime | interpolate << 8. */
    public static final int ENTRY = 4;

    /** sprite id -> animation id (1..MAX_ANIMS); filled by {@link #build}, read by the mesher. */
    private static final Map<ResourceLocation, Integer> IDS = new java.util.concurrent.ConcurrentHashMap<>();   // s-0535: mesh workers read it

    /**
     * @param pixels  new direct RGBA8 buffer (width w, height newHeight) to upload INSTEAD of the original atlas
     * @param table   MAX_ANIMS * 4 ints (see {@link #ENTRY})
     */
    public record Result(ByteBuffer pixels, int height, int[] table, int count, int frames, int appendedRows) {}

    /** Animation id of a sprite (0 = not animated / no animation system yet). */
    public static int idOf(ResourceLocation spriteId) {
        if (spriteId == null) return 0;
        Integer id = IDS.get(spriteId);
        return id == null ? 0 : id;
    }

    public static void reset() { IDS.clear(); }

    private static final class Anim {
        ResourceLocation sprite;
        int sx, sy, sw, sh;
        List<int[]> frames = new ArrayList<>();   // { index into the PNG strip }
        int frametime;
        boolean interpolate;
    }

    /**
     * Builds the animated atlas. Returns null when the atlas has no animated sprites (the caller then uploads the
     * original buffer unchanged and the shaders sample frame 0 everywhere).
     */
    public static Result build(Minecraft mc, ByteBuffer atlas, int w, int h) {
        IDS.clear();
        try {
            ResourceManager rm = mc.getResourceManager();
            TextureAtlas atlasObj = mc.getModelManager().getAtlas(TextureAtlas.LOCATION_BLOCKS);
            Map<ResourceLocation, Resource> metas = rm.listResources("textures", l -> l.getPath().endsWith(".png.mcmeta"));
            List<Anim> anims = new ArrayList<>();
            int rows = 0;
            List<Map.Entry<ResourceLocation, Resource>> metaList = new ArrayList<>(metas.entrySet());
            // s-0369: the table holds MAX_ANIMS sprites; vanilla ones (water, lava, fire, portal ...) come first so a resource pack with
            // many animated textures can never push them out
            metaList.sort((x, y) -> {
                boolean vx = x.getKey().getNamespace().equals("minecraft"), vy = y.getKey().getNamespace().equals("minecraft");
                if (vx != vy) return vx ? -1 : 1;
                return x.getKey().compareTo(y.getKey());
            });
            for (Map.Entry<ResourceLocation, Resource> e : metaList) {
                String path = e.getKey().getPath();
                if (!path.startsWith("textures/")) continue;
                String spritePath = path.substring("textures/".length(), path.length() - ".png.mcmeta".length());
                ResourceLocation spriteId = ResourceLocation.fromNamespaceAndPath(e.getKey().getNamespace(), spritePath);
                JsonObject animObj;
                try (Reader r = e.getValue().openAsReader()) {
                    JsonElement root = JsonParser.parseReader(r);
                    if (!root.isJsonObject()) continue;
                    JsonElement a = root.getAsJsonObject().get("animation");
                    if (a == null || !a.isJsonObject()) continue;
                    animObj = a.getAsJsonObject();
                } catch (Exception ex) {
                    continue;
                }
                if (anims.size() >= MAX_ANIMS) break;
                TextureAtlasSprite sp = atlasObj.getSprite(spriteId);
                if (sp == null || !sp.contents().name().equals(spriteId)) continue;      // not a block-atlas sprite
                int sw = sp.contents().width(), sh = sp.contents().height();
                int sx = sp.getX(), sy = sp.getY();
                if (sw <= 0 || sh <= 0 || sx < 0 || sy < 0 || sx + sw > w || sy + sh > h) continue;
                Anim a = new Anim();
                a.sprite = spriteId; a.sx = sx; a.sy = sy; a.sw = sw; a.sh = sh;
                a.frametime = animObj.has("frametime") ? Math.max(1, animObj.get("frametime").getAsInt()) : 1;
                a.interpolate = animObj.has("interpolate") && animObj.get("interpolate").getAsBoolean();
                Resource png;
                try {
                    png = rm.getResource(spriteId.withPrefix("textures/").withSuffix(".png")).orElse(null);
                } catch (Exception ex) {
                    png = null;
                }
                if (png == null) continue;
                try (InputStream in = png.open(); NativeImage img = NativeImage.read(in)) {
                    int iw = img.getWidth(), ih = img.getHeight();
                    if (iw <= 0 || ih < iw) continue;
                    int nTotal = ih / iw;                                   // frames in the strip
                    if (nTotal <= 1) continue;                              // a still texture: nothing to animate
                    List<Integer> order = new ArrayList<>();
                    if (animObj.has("frames") && animObj.get("frames").isJsonArray()) {
                        for (JsonElement fr : animObj.getAsJsonArray("frames")) {
                            if (fr.isJsonPrimitive()) order.add(fr.getAsInt());
                            else if (fr.isJsonObject() && fr.getAsJsonObject().has("index")) order.add(fr.getAsJsonObject().get("index").getAsInt());
                        }
                    }
                    if (order.isEmpty()) for (int i = 0; i < nTotal; i++) order.add(i);
                    int n = Math.min(order.size(), MAX_FRAMES);
                    for (int i = 0; i < n; i++) a.frames.add(new int[]{ Math.max(0, Math.min(nTotal - 1, order.get(i))) });
                    int need = n * sh;
                    if (h + rows + need > MAX_HEIGHT) continue;
                    anims.add(a);
                    rows += need;
                } catch (Exception ex) {
                    dev.texelrt.TexelRtMod.LOG.warn("TexelRT: cannot read animated texture {}: {}", spriteId, ex.toString());
                }
            }
            if (anims.isEmpty()) return null;
            int newH = h + rows;
            ByteBuffer out = MemoryUtil.memAlloc(w * newH * 4);
            out.order(ByteOrder.LITTLE_ENDIAN);
            IntBuffer dst = out.asIntBuffer();
            IntBuffer src = atlas.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            for (int i = 0, n = w * h; i < n; i++) dst.put(i, src.get(i));
            int[] table = new int[MAX_ANIMS * ENTRY];
            int count = 0, frames = 0, baseY = h;
            for (Anim a : anims) {
                Resource png = rm.getResource(a.sprite.withPrefix("textures/").withSuffix(".png")).orElse(null);
                if (png == null) continue;
                try (InputStream in = png.open(); NativeImage img = NativeImage.read(in)) {
                    int iw = img.getWidth();
                    int n = a.frames.size();
                    for (int k = 0; k < n; k++) {
                        int fi = a.frames.get(k)[0];
                        for (int r = 0; r < a.sh; r++) {
                            int sy2 = fi * iw + Math.min(iw - 1, (int) ((r + 0.5) * iw / a.sh));
                            int row = (baseY + k * a.sh + r) * w + a.sx;
                            for (int x = 0; x < a.sw; x++) {
                                dst.put(row + x, img.getPixelRGBA(Math.min(iw - 1, (int) ((x + 0.5) * iw / a.sw)), sy2));
                            }
                        }
                    }
                    int id = ++count;
                    IDS.put(a.sprite, id);
                    float vAdd = (float) (baseY - a.sy) / newH;
                    float vStep = (float) a.sh / newH;
                    int o = (id - 1) * ENTRY;
                    table[o] = Float.floatToRawIntBits(vAdd);
                    table[o + 1] = Float.floatToRawIntBits(vStep);
                    table[o + 2] = n;
                    table[o + 3] = (a.frametime & 0xFF) | (a.interpolate ? 1 << 8 : 0);
                    baseY += n * a.sh;
                    frames += n;
                    dev.texelrt.TexelRtMod.LOG.info("TexelRT: animated sprite #{} {} ({} frames, frametime {} ticks{})", id, a.sprite, n, a.frametime, a.interpolate ? ", interpolated" : "");
                } catch (Exception ex) {
                    dev.texelrt.TexelRtMod.LOG.warn("TexelRT: cannot read animated frames of {}: {}", a.sprite, ex.toString());
                }
            }
            if (count == 0) { MemoryUtil.memFree(out); return null; }
            return new Result(out, newH, table, count, frames, rows);
        } catch (Exception ex) {
            dev.texelrt.TexelRtMod.LOG.warn("TexelRT: animated texture build failed: {}", ex.toString());
            IDS.clear();
            return null;
        }
    }

    private AnimTextures() {}
}
