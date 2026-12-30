package dev.texelrt.mixin;

import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Asks vanilla whether the block outline should be drawn (adventure mode, hidden HUD, spectator ...), so the overlay follows the same rules (s-0537). */
@Mixin(GameRenderer.class)
public interface GameRendererAccess {
    @Invoker("shouldRenderBlockOutline")
    boolean texelrt$outlineWanted();
}
