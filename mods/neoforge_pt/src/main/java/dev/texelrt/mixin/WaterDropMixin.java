package dev.texelrt.mixin;

import dev.texelrt.TexelRtMod;
import dev.texelrt.mc.RtConfig;
import dev.texelrt.mc.RtController;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.WaterDropParticle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Rain drops and splashes use a strong blue sprite; in traced light water is nearly colourless, so they get the same tint as the rain (OverlayPass) while the tracer is on (s-0537). */
@Mixin(WaterDropParticle.class)
public abstract class WaterDropMixin {
    @Inject(method = "<init>", at = @At("TAIL"), require = 0)
    private void texelrt$neutral(ClientLevel level, double x, double y, double z, CallbackInfo ci) {
        RtController c = TexelRtMod.controller();
        if (c != null && c.isEnabled() && RtConfig.WORLD_OVERLAY.get()) ((Particle) (Object) this).setColor(1f, 0.80f, 0.42f);
    }
}
