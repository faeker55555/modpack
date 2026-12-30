package dev.texelrt.mixin;

import dev.texelrt.TexelRtMod;
import dev.texelrt.mc.RtController;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * "Full override" ({@code render.fullOverride}, F8 screen): the vanilla world render (terrain, entities, sky, clouds,
 * weather, particles) is skipped and TexelRT draws the whole world itself.
 *
 * <p>The RT pass is started from here because cancelling the level render also cancels the {@code RenderLevelStageEvent}
 * hooks the mod normally renders in. This injection is optional ({@code require = 0}) and must never throw: if it does
 * not apply (another mod replaced the level renderer) or the option is off, the mod keeps drawing over the vanilla
 * frame exactly as before. Nothing of the vanilla world render is required by the tracer itself (chunk data comes from
 * {@code ClientLevel}, mobs are captured into their own buffer, the block atlas is a normal texture).
 */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin {
    @Inject(method = "renderLevel", at = @At("HEAD"), cancellable = true, require = 0)
    private void texelrt$fullOverride(CallbackInfo ci) {
        try {
            RtController c = TexelRtMod.controller();
            if (c != null && c.onVanillaLevelRenderStart()) ci.cancel();
        } catch (Throwable t) {
            TexelRtMod.LOG.warn("TexelRT: full override check failed: {}", t.toString());
        }
    }
}
