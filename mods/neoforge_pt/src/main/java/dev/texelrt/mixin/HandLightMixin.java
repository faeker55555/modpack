package dev.texelrt.mixin;

import dev.texelrt.TexelRtMod;
import dev.texelrt.mc.RtController;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LightTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** Vanilla lights the hand with the light level of the block the player stands in: a lantern carried through a dark cave was black itself. It now counts its own light (s-0538). */
@Mixin(GameRenderer.class)
public abstract class HandLightMixin {
    @ModifyArg(method = "renderItemInHand", index = 4, require = 0, at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/ItemInHandRenderer;renderHandsWithItems(FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;Lnet/minecraft/client/player/LocalPlayer;I)V"))
    private int texelrt$ownLight(int packed) {
        RtController c = TexelRtMod.controller();
        int l = c == null ? 0 : c.handLight();
        return l > LightTexture.block(packed) ? LightTexture.pack(l, LightTexture.sky(packed)) : packed;
    }
}
