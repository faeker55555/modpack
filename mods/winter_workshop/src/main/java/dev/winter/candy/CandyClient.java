package dev.winter.candy;

import net.minecraft.resources.ResourceLocation;
import net.createmod.ponder.foundation.PonderIndex;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.EntityRenderersEvent;
import net.neoforged.neoforge.client.extensions.common.IClientFluidTypeExtensions;
import net.neoforged.neoforge.client.extensions.common.RegisterClientExtensionsEvent;

public final class CandyClient {
    public static void init(IEventBus bus) {
        var hook = PullerRenderer.HOOK; // Flywheel must discover partials before model baking.
        bus.addListener((FMLClientSetupEvent event) -> PonderIndex.addPlugin(new CandyPonder()));
        bus.addListener((EntityRenderersEvent.RegisterRenderers event) ->
            event.registerBlockEntityRenderer(Candy.TYPE.get(), ctx -> new PullerRenderer()));
        bus.addListener((RegisterClientExtensionsEvent event) ->
            event.registerFluidType(new IClientFluidTypeExtensions() {
                public ResourceLocation getStillTexture() { return Candy.id("block/caramel_syrup"); }
                public ResourceLocation getFlowingTexture() { return getStillTexture(); }
            }, Candy.SYRUP_TYPE.get()));
    }
}
