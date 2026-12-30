package dev.winter.festive;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.world.item.ItemDisplayContext;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.EntityRenderersEvent;
import org.joml.Quaternionf;

public final class FestiveClient {
    public static void init(IEventBus bus) {
        bus.addListener(FestiveClient::renderers);
    }

    private static void renderers(EntityRenderersEvent.RegisterRenderers event) {
        event.registerBlockEntityRenderer(Festive.BOX.get(), context -> (box, tick, poses, buffers, light, overlay) -> {
            var stack = box.preview();
            if (stack.isEmpty()) return;
            var renderer = context.getItemRenderer();
            boolean solid = renderer.getModel(stack, box.getLevel(), null, 0).isGui3d();
            boolean sack = ((GiftBlock)box.getBlockState().getBlock()).sack;
            float size = sack ? .38f : .52f;
            poses.pushPose();
            poses.translate(.5, (sack ? .82 : .52) + (solid ? size * .5 : .02), .5);
            poses.mulPose(Axis.YP.rotationDegrees(25));
            if (!solid) poses.mulPose(Axis.XP.rotationDegrees(90));
            poses.scale(size,size,size);
            renderer.renderStatic(stack, ItemDisplayContext.NONE, light, overlay, poses, buffers, box.getLevel(), 0);
            poses.popPose();
        });
        event.registerBlockEntityRenderer(Festive.REEL.get(), context -> new Lights());
    }

    private static final class Lights implements BlockEntityRenderer<GarlandBlock.Reel> {
        private static final ResourceLocation TEXTURE = ResourceLocation.fromNamespaceAndPath(
                "winter_workshop","textures/block/filament.png");
        private static final int[] COLORS = {0xff7053,0xffd683,0x76ce9f,0x8dbbee,0xffd683};
        private static final int[] WARM = {0xffdc90,0xffc465,0xffe6a1};

        @Override public AABB getRenderBoundingBox(GarlandBlock.Reel reel) {
            return new AABB(reel.getBlockPos()).expandTowards(Vec3.atLowerCornerOf(reel.offset)).inflate(1.7);
        }

        @Override public boolean shouldRenderOffScreen(GarlandBlock.Reel reel) { return true; }

        @Override public void render(GarlandBlock.Reel reel, float partialTick, PoseStack poses,
                                     MultiBufferSource buffers, int light, int overlay) {
            if (reel.offset.equals(net.minecraft.core.BlockPos.ZERO)) return;
            var state = reel.getBlockState();
            boolean lit = state.getValue(GarlandBlock.LIT);
            var colors = state.is(Festive.COLOR.get()) ? COLORS : WARM;
            Vec3 start = new Vec3(.5,.5,.5).relative(state.getValue(Ornament.FACE),-.39);
            Vec3 end = Vec3.atCenterOf(reel.offset).relative(reel.face,.61);
            var out = buffers.getBuffer(RenderType.entitySolid(TEXTURE));
            var painter = new Painter(poses,out,overlay);
            painter.cube(end,.19f,.19f,.19f,0x855937,light);
            int lamps = Math.max(2, (int)Math.round(start.distanceTo(end)*2));
            Vec3 last = start;
            for (int i=1; i<=lamps*2; i++) {
                Vec3 p = GarlandBlock.curve(start,end,(double)i/(lamps*2));
                Vec3 delta = p.subtract(last);
                var dir = delta.normalize();
                poses.pushPose();
                poses.translate(last.x,last.y,last.z);
                poses.mulPose(new Quaternionf().rotationTo(0,0,1,(float)dir.x,(float)dir.y,(float)dir.z));
                float length = (float)delta.length();
                painter.cube(new Vec3(0,0,length/2),.042f,.042f,length+.01f,0x384335,light);
                poses.popPose();
                last = p;
                if (i%2 == 0) continue;
                int color = colors[(i/2)%colors.length];
                int glass = lit ? LightTexture.FULL_BRIGHT : light;
                painter.cube(p.add(0,-.045,0),.09f,.12f,.09f,0xb38747,light);
                painter.cube(p.add(0,-.163,0),.131f,.123f,.131f,lit ? color : (color&0xfefefe)>>1,glass);
                painter.cube(p.add(0,-.245,0),.088f,.046f,.088f,lit ? color : (color&0xfefefe)>>1,glass);
            }
        }
    }

    private record Painter(PoseStack stack, VertexConsumer out, int overlay) {
        private static final int[][] SIDES = {
                {0,2,3,1, 0,0,-1}, {4,5,7,6, 0,0,1},
                {0,4,6,2, -1,0,0}, {1,3,7,5, 1,0,0},
                {0,1,5,4, 0,-1,0}, {2,6,7,3, 0,1,0}
        };

        void cube(Vec3 center, float w, float h, float d, int color, int light) {
            var pose = stack.last();
            float x = (float) center.x - w/2, y = (float) center.y - h/2, z = (float) center.z - d/2;
            for (int[] face : SIDES) {
                for (int i=0; i<4; i++) {
                    int n = face[i];
                    out.addVertex(pose, x + (n&1)*w, y + ((n>>1)&1)*h, z + (n>>2)*d)
                            .setColor(0xff000000 | color).setUv(i==0 || i==3 ? 0 : 1, i<2 ? 1 : 0)
                            .setOverlay(overlay).setLight(light).setNormal(pose,face[4],face[5],face[6]);
                }
            }
        }
    }
}
