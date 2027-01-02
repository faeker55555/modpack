package dev.texelrt.mc;

import com.mojang.blaze3d.platform.NativeImage;
import dev.texelrt.vk.FrameParams;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import java.util.Map;

/**
 * The light a player carries (s-0537). How strong: the light level of the block the item places (plus a few glowing items). Which colour: the brightest texels of the
 * item's own sprite, so soul torches are blue and modded lamps work without a table. The renderer evaluates it per texel with one shadow ray; nothing is cached, so
 * the light follows the hand without lag.
 */
final class HeldLight {
    private record Glow(int level, float r, float g, float b, boolean flame) {}
    private static final Glow NONE = new Glow(0, 0, 0, 0, false);
    private final Map<Item, Glow> known = new HashMap<>();
    /** Light level of what is carried right now, 0 = nothing: vanilla draws the hand, and it has to know (HandLightMixin). */
    int level = 0;

    /** Sprites changed (resource reload): read the colours again. */
    void clear() { known.clear(); }

    void fill(Minecraft mc, ClientLevel level, FrameParams p, float strength) {
        this.level = 0;
        LocalPlayer pl = mc.player;
        if (pl == null || pl.isSpectator() || strength <= 0f) return;
        ItemStack main = pl.getMainHandItem(), off = pl.getOffhandItem();
        Glow a = glow(mc, level, pl, main), b = glow(mc, level, pl, off);
        boolean useMain = a.level >= b.level;
        Glow g = useMain ? a : b;
        if (g.level <= 0) return;
        this.level = g.level;
        InteractionHand hand = useMain ? InteractionHand.MAIN_HAND : InteractionHand.OFF_HAND;
        boolean right = (pl.getMainArm() == HumanoidArm.RIGHT) == (hand == InteractionHand.MAIN_HAND);
        float sx = right ? 0.34f : -0.34f, sy = -0.22f, sz = 0.50f;
        float ox = p.right[0] * sx + p.up[0] * sy + p.forward[0] * sz;
        float oy = p.right[1] * sx + p.up[1] * sy + p.forward[1] * sz;
        float oz = p.right[2] * sx + p.up[2] * sy + p.forward[2] * sz;
        // never inside a wall: pull the light back in front of whatever is between the eye and the hand
        Vec3 eye = new Vec3(p.camX, p.camY, p.camZ), to = eye.add(ox, oy, oz);
        HitResult hit = level.clip(new ClipContext(eye, to, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, pl));
        float k = 1f;
        if (hit.getType() != HitResult.Type.MISS) k = (float) Math.max(0.0, hit.getLocation().distanceTo(eye) - 0.12) / (float) Math.max(1e-3, to.distanceTo(eye));
        p.heldPos = new float[]{ox * k, oy * k, oz * k};
        float l = g.level / 15f;
        float e = 7.5f * l * l * strength;
        if (g.flame) {                                   // a flame is never perfectly still; +-3 % is felt rather than seen
            double t = System.nanoTime() * 1e-9;
            e *= 1f + 0.02f * (float) Math.sin(t * 11.3) + 0.012f * (float) Math.sin(t * 23.7 + 1.3);
        }
        p.heldColor = new float[]{g.r * e, g.g * e, g.b * e};
        p.heldRadius = 5f + g.level * 1.1f;
    }

    /** Light level a dropped stack emits (0 = none). */
    static int levelOf(ItemStack st) { return st.isEmpty() ? 0 : level(st.getItem()); }

    /** s-0666 (#12): the eight nearest glowing item entities become lamps with the same strength as the same item held in hand. */
    void fillDropped(Minecraft mc, ClientLevel level, float partial, FrameParams p, float strength) {
        p.itemLights = 0;
        if (mc.player == null || strength <= 0f) return;
        Vec3 cam = new Vec3(p.camX, p.camY, p.camZ);
        List<ItemEntity> found = new ArrayList<>();
        for (Entity e : level.entitiesForRendering())
            if (e instanceof ItemEntity ie && !ie.isRemoved() && levelOf(ie.getItem()) > 0 && ie.distanceToSqr(cam) < 48.0 * 48.0) found.add(ie);
        found.sort(Comparator.comparingDouble(e -> e.distanceToSqr(cam)));
        for (ItemEntity e : found) {
            if (p.itemLights >= 8) break;
            Glow g = glow(mc, level, mc.player, e.getItem());
            if (g.level <= 0) continue;
            int i = p.itemLights++ * 4;
            Vec3 at = e.getPosition(partial);
            float l = g.level / 15f, s = 7.5f * l * l * strength;
            p.itemPos[i] = (float) (at.x - p.camX);
            p.itemPos[i + 1] = (float) (at.y + 0.35 - p.camY);
            p.itemPos[i + 2] = (float) (at.z - p.camZ);
            p.itemPos[i + 3] = 5f + g.level * 1.1f;
            p.itemColor[i + 3] = 0f;
            p.itemColor[i] = g.r * s;
            p.itemColor[i + 1] = g.g * s;
            p.itemColor[i + 2] = g.b * s;
        }
    }

    static boolean isTank(net.minecraft.world.level.block.state.BlockState st) {
        var id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(st.getBlock());
        return id.getNamespace().equals("create") && id.getPath().endsWith("fluid_tank");
    }

    /** s-0704 (#25): lit fluid tanks become steady point lamps in the slots dropped items leave free. */
    void fillTanks(ClientLevel level, FrameParams p, float strength) {
        if (strength <= 0f) return;
        var cam = new net.minecraft.world.phys.Vec3(p.camX, p.camY, p.camZ);
        List<net.minecraft.core.BlockPos> found = new ArrayList<>();
        int cx = net.minecraft.util.Mth.floor(p.camX) >> 4, cz = net.minecraft.util.Mth.floor(p.camZ) >> 4;
        for (int x = cx - 3; x <= cx + 3; x++) for (int z = cz - 3; z <= cz + 3; z++) {
            var chunk = level.getChunkSource().getChunkNow(x, z);
            if (chunk == null) continue;
            for (var be : chunk.getBlockEntities().values()) {
                var at = be.getBlockPos();
                var st = be.getBlockState();
                if (isTank(st) && st.getLightEmission(level, at) > 0) found.add(at);
            }
        }
        found.sort(Comparator.comparingDouble(b -> b.getCenter().distanceToSqr(cam)));
        List<net.minecraft.core.BlockPos> used = new ArrayList<>();
        for (var b : found) {
            if (p.itemLights >= 8) break;
            if (used.stream().anyMatch(u -> u.distSqr(b) < 5)) continue;       // one lamp for a cluster of tank blocks
            used.add(b);
            int lv = level.getBlockState(b).getLightEmission(level, b), i = p.itemLights++ * 4;
            float l = lv / 15f, s = 7.5f * l * l * strength;
            p.itemPos[i] = (float) (b.getX() + 0.5 - p.camX);
            p.itemPos[i + 1] = (float) (b.getY() + 0.5 - p.camY);
            p.itemPos[i + 2] = (float) (b.getZ() + 0.5 - p.camZ);
            p.itemPos[i + 3] = 5f + lv * 1.1f;
            p.itemColor[i] = s;
            p.itemColor[i + 1] = 0.62f * s;
            p.itemColor[i + 2] = 0.30f * s;
            p.itemColor[i + 3] = 0.9f;                 // shadow rays stop short of the tank itself
        }
    }

    private Glow glow(Minecraft mc, ClientLevel level, LocalPlayer pl, ItemStack st) {
        if (st.isEmpty()) return NONE;
        Glow g = known.get(st.getItem());
        if (g != null) return g;
        int lv = level(st.getItem());
        if (lv <= 0) g = NONE;
        else {
            float[] c = {1f, 0.66f, 0.36f};
            try {
                c = colour(mc.getItemRenderer().getModel(st, level, pl, 0).getParticleIcon(), c);
            } catch (RuntimeException ignored) {
                // odd custom model: keep the flame colour
            }
            g = new Glow(lv, c[0], c[1], c[2], c[0] > c[2] * 1.4f);
        }
        known.put(st.getItem(), g);
        return g;
    }

    private static int level(Item it) {
        if (it == Items.LAVA_BUCKET) return 15;
        if (it == Items.NETHER_STAR) return 12;
        if (it == Items.GLOW_BERRIES || it == Items.BLAZE_ROD || it == Items.END_CRYSTAL) return 10;
        if (it == Items.GLOWSTONE_DUST || it == Items.BLAZE_POWDER || it == Items.FIRE_CHARGE) return 8;
        if (it == Items.GLOW_INK_SAC || it == Items.MAGMA_CREAM || it == Items.SPECTRAL_ARROW) return 5;
        return it instanceof BlockItem b ? b.getBlock().defaultBlockState().getLightEmission() : 0;
    }

    /** Mean of the brightest texels in linear light, scaled so the strongest channel is 1. */
    private static float[] colour(TextureAtlasSprite s, float[] fallback) {
        if (s == null) return fallback;
        NativeImage im = s.contents().getOriginalImage();
        int w = s.contents().width(), h = s.contents().height();
        double r = 0, g = 0, b = 0, ws = 0;
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int v = im.getPixelRGBA(x, y);                      // 0xAABBGGRR
            if ((v >>> 24) < 128) continue;
            double cr = Math.pow((v & 255) / 255.0, 2.2), cg = Math.pow((v >> 8 & 255) / 255.0, 2.2), cb = Math.pow((v >> 16 & 255) / 255.0, 2.2);
            double m = Math.max(cr, Math.max(cg, cb)), wt = m * m * m * m;
            r += cr * wt; g += cg * wt; b += cb * wt; ws += wt;
        }
        if (ws < 1e-6) return fallback;
        double m = Math.max(r, Math.max(g, b));
        float[] c = {(float) (r / m), (float) (g / m), (float) (b / m)};
        if (c[0] >= c[1] && c[1] >= c[2]) {                       // fire: sprites are near white at the tip, real flames are not
            c[1] = Math.min(c[1], 0.70f);
            c[2] = Math.min(c[2], 0.40f);
        }
        return c;
    }
}
