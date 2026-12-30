package dev.winter.candy;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import com.simibubi.create.content.kinetics.base.KineticBlockEntityRenderer;
import dev.engine_room.flywheel.lib.model.baked.PartialModel;
import net.createmod.catnip.render.CachedBuffers;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.inventory.InventoryMenu;
import org.joml.Vector3f;

final class PullerRenderer implements BlockEntityRenderer<Puller> {
    static final PartialModel HOOK = PartialModel.of(Candy.id("block/candy_hook"));
    private static final ResourceLocation GLAZE = Candy.id("block/candy_cream");
    private static final int SIDES = 8, SECTIONS = 48;
    // Scratch space belongs to the single render-thread renderer, never to the block entity.
    private final Vector3f[] spine = new Vector3f[SECTIONS + 1];
    private final Vector3f[][] rings = new Vector3f[SECTIONS + 1][SIDES];

    PullerRenderer() {
        for (int i = 0; i <= SECTIONS; i++) {
            spine[i] = new Vector3f();
            for (int j = 0; j < SIDES; j++) rings[i][j] = new Vector3f();
        }
    }

    private static float smooth(float x) {
        x = Mth.clamp(x, 0, 1);
        return x*x*(3 - 2*x);
    }

    public void render(Puller machine, float tick, PoseStack ms, MultiBufferSource buffers, int light, int overlay) {
        VertexConsumer out = buffers.getBuffer(RenderType.solid());
        var axis = KineticBlockEntityRenderer.getRotationAxisOf(machine);
        KineticBlockEntityRenderer.renderRotatingKineticBlock(machine, KineticBlockEntityRenderer.shaft(axis), ms, out, light);
        float p = machine.renderedProgress(tick);
        float phase = p * Mth.TWO_PI * 4;
        float shape = smooth((p - .74f) / .26f);
        float reach = 3.8f - 1.65f * Mth.cos(phase);
        float swing = .88f * Mth.sin(phase) * (1 - shape);
        float release = 1.3f * Mth.sin(shape * Mth.PI);
        ms.pushPose();
        ms.translate(.5, 0, .5);
        if (axis == Direction.Axis.Z) ms.mulPose(Axis.YP.rotationDegrees(-90));
        for (int sign = -1; sign <= 1; sign += 2) {
            ms.pushPose();
            ms.translate(sign * reach / 16, 0, (sign * swing - release) / 16);
            if (sign > 0) ms.mulPose(Axis.YP.rotationDegrees(180));
            ms.translate(-.5, 0, -.5);
            CachedBuffers.partial(HOOK, machine.getBlockState()).light(light).renderInto(ms, out);
            ms.popPose();
        }
        if (machine.loaded()) {
            ms.scale(1/16f, 1/16f, 1/16f);
            formRibbon(p, shape, reach, swing);
            renderRibbon(ms.last(), out, light);
        }
        ms.popPose();
    }

    // Sample one continuous spine in model pixels. The two moving ends ride the hooks,
    // the excess length folds into a wave, then a die curls the free end onto the front tray.
    private void formRibbon(float p, float shape, float reach, float swing) {
        for (int i = 0; i <= SECTIONS; i++) {
            float t = (float)i / SECTIONS;
            float u = 2*t - 1;
            float slack = Math.max(0, (5.45f - reach) / 3.3f);
            float x = u * (reach + .35f);
            float y = 12.65f + slack * 1.18f * Mth.sin(t * Mth.TWO_PI);
            float z = u * (swing - .85f) + slack * 1.25f * Mth.sin(t * Mth.PI);
            float angle = Mth.clamp((t - .56f) / .44f, 0, 1) * Mth.PI;
            float caneX = t < .56f ? -5.8f + 8.2f * t / .56f : 2.4f + 1.95f * Mth.sin(angle);
            float caneY = 11.05f + 1.95f * (1 - Mth.cos(angle));
            spine[i].set(Mth.lerp(shape, x, caneX), Mth.lerp(shape, y, caneY), Mth.lerp(shape, z, 3.75f));
        }

        // Adjacent faces share every vertex. Narrow stretched candy and round folded candy
        // use the same amount of material to first order (area inversely proportional to length).
        float length = 0;
        for (int i = 1; i <= SECTIONS; i++) length += spine[i].distance(spine[i - 1]);
        float radius = Math.min(1.15f, Mth.sqrt(10f / length));
        Vector3f tangent = new Vector3f(), up = new Vector3f(), across = new Vector3f();
        for (int i = 0; i <= SECTIONS; i++) {
            tangent.set(spine[Math.min(i + 1, SECTIONS)]).sub(spine[Math.max(0, i - 1)]).normalize();
            up.set(-tangent.y, tangent.x, 0).normalize();
            across.set(tangent).cross(up);
            float twist = 4.5f * smooth(p / .81f) * i / SECTIONS;
            for (int j = 0; j < SIDES; j++) {
                float a = ((j + .5f) / SIDES - twist) * Mth.TWO_PI;
                rings[i][j].set(spine[i]).fma(radius * Mth.cos(a), up).fma(radius * Mth.sin(a), across);
            }
        }
    }

    private void renderRibbon(PoseStack.Pose pose, VertexConsumer out, int light) {
        TextureAtlasSprite glaze = Minecraft.getInstance().getTextureAtlas(InventoryMenu.BLOCK_ATLAS).apply(GLAZE);
        float u = glaze.getU(.03f), v = glaze.getV(.03f);
        Vector3f normal = new Vector3f(), edge = new Vector3f();
        for (int i = 0; i < SECTIONS; i++) {
            for (int j = 0; j < SIDES; j++) {
                int k = (j + 1) % SIDES;
                // The berry strand rotates continuously with the cross sections.
                boolean red = j < 3;
                quad(pose, out, normal, edge, rings[i][j], rings[i][k], rings[i+1][k], rings[i+1][j],
                     red, light, u, v);
                if (i == 0) quad(pose, out, normal, edge, rings[0][k], rings[0][j], spine[0], spine[0], red, light, u, v);
                if (i == SECTIONS-1) quad(pose, out, normal, edge, rings[i+1][j], rings[i+1][k], spine[i+1], spine[i+1], red, light, u, v);
            }
        }
    }

    private static void quad(PoseStack.Pose pose, VertexConsumer out, Vector3f normal, Vector3f edge,
                             Vector3f a, Vector3f b, Vector3f c, Vector3f d, boolean red, int light, float u, float v) {
        normal.set(b).sub(a).cross(edge.set(c).sub(a)).normalize();
        float shade = .82f + normal.y * .16f + normal.z * .065f;
        int color = 0xff000000 | ((int)(shade * (red ? 233 : 255)) << 16)
                | ((int)(shade * (red ? 47 : 249)) << 8) | (int)(shade * (red ? 55 : 226));
        vertex(pose, out, a, normal, color, light, u, v);
        vertex(pose, out, b, normal, color, light, u, v);
        vertex(pose, out, c, normal, color, light, u, v);
        vertex(pose, out, d, normal, color, light, u, v);
    }

    private static void vertex(PoseStack.Pose pose, VertexConsumer out, Vector3f pos, Vector3f n,
                               int color, int light, float u, float v) {
        out.addVertex(pose.pose(), pos.x, pos.y, pos.z).setColor(color).setUv(u, v)
            .setLight(light).setNormal(pose, n.x, n.y, n.z);
    }
}
