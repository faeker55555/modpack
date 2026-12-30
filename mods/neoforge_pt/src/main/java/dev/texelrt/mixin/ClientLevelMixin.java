package dev.texelrt.mixin;

import dev.texelrt.TexelRtMod;
import dev.texelrt.mc.RtController;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Event source for the path tracer: every visible block change on the client (own placement and breaking, server block / section
 * updates, ...) goes through ClientLevel#sendBlockUpdated, the same hook vanilla uses to rebuild its chunk meshes.
 * The injection is optional (require = 0) and must never throw: without it TexelRT falls back to polling section hashes.
 */
@Mixin(ClientLevel.class)
public abstract class ClientLevelMixin {
    @Inject(method = "sendBlockUpdated", at = @At("TAIL"), require = 0)
    private void texelrt$blockUpdated(BlockPos pos, BlockState oldState, BlockState newState, int flags, CallbackInfo ci) {
        try {
            RtController c = TexelRtMod.controller();
            if (c != null) c.onBlockChanged((ClientLevel) (Object) this, pos, oldState, newState);
        } catch (Throwable ignored) {
        }
    }
}
