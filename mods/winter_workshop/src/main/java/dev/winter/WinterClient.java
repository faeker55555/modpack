package dev.winter;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.*;
import net.minecraft.client.resources.model.ModelResourceLocation;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.*;

@Mod(value=WinterWorkshop.ID, dist=Dist.CLIENT)
public final class WinterClient {
    private static ModelResourceLocation model(String id) {
        return ModelResourceLocation.standalone(ResourceLocation.fromNamespaceAndPath(WinterWorkshop.ID,"block/"+id));
    }
    private static final ModelResourceLocation DRUM=model("silhouettes"), VILLAGE=model("village"), FLAKE=model("flake");

    public WinterClient(IEventBus bus) {
        dev.winter.candy.CandyClient.init(bus);
        dev.winter.festive.FestiveClient.init(bus);
        bus.addListener((ModelEvent.RegisterAdditional event) -> {
            event.register(DRUM);
            event.register(VILLAGE);
            event.register(FLAKE);
        });
        bus.addListener((EntityRenderersEvent.RegisterRenderers event) -> {
            event.registerBlockEntityRenderer(Cozy.DRUM.get(), ctx -> (be,t,pose,out,light,overlay) ->
                draw(DRUM,be.degrees(t),pose,out,LightTexture.FULL_BRIGHT,overlay));
            event.registerBlockEntityRenderer(Cozy.VILLAGE.get(), ctx -> (be,t,pose,out,light,overlay) -> {
                draw(VILLAGE,be.degrees(t),pose,out,light,overlay);
                float age=be.age(t);
                if (age>=600) return;
                for(int i=0;i<12;i++){
                    float y=1-(age/(43+i)+i*.618f)%1;
                    pose.pushPose();
                    pose.translate(.5,.27+.47*y,.5);
                    pose.mulPose(Axis.YP.rotationDegrees(i*137+age*.9f));
                    pose.translate(-.25,-.5,-.5);
                    draw(FLAKE,0,pose,out,LightTexture.FULL_BRIGHT,overlay);
                    pose.popPose();
                }
            });
        });
    }

    private static void draw(ModelResourceLocation id,float degrees,PoseStack pose,MultiBufferSource out,int light,int overlay) {
        var mc=Minecraft.getInstance();
        pose.pushPose();
        pose.translate(.5,0,.5);
        pose.mulPose(Axis.YP.rotationDegrees(degrees));
        pose.translate(-.5,0,-.5);
        mc.getBlockRenderer().getModelRenderer().renderModel(pose.last(),out.getBuffer(Sheets.cutoutBlockSheet()),
            null,mc.getModelManager().getModel(id),1,1,1,light,overlay);
        pose.popPose();
    }
}
