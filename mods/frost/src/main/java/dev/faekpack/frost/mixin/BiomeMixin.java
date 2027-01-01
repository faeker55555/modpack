package dev.faekpack.frost.mixin;

import dev.faekpack.frost.WorldSnow;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Every biome is cold enough to snow: worldgen's top layer, snowfall, freezing water and the weather renderer. */
@Mixin(Biome.class)
public abstract class BiomeMixin {
    @Inject(method = "warmEnoughToRain", at = @At("HEAD"), cancellable = true)
    private void faekFrost$neverRain(BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        if (WorldSnow.enabled()) cir.setReturnValue(false);
    }

    @Inject(method = "shouldSnow", at = @At("HEAD"), cancellable = true)
    private void faekFrost$metalStaysBare(net.minecraft.world.level.LevelReader level, BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        if (WorldSnow.enabled() && WorldSnow.glazes(level.getBlockState(pos.below()))) cir.setReturnValue(false);
    }

    @Inject(method = "getPrecipitationAt", at = @At("HEAD"), cancellable = true)
    private void faekFrost$snow(BlockPos pos, CallbackInfoReturnable<Biome.Precipitation> cir) {
        if (WorldSnow.enabled()) cir.setReturnValue(Biome.Precipitation.SNOW);
    }
}
