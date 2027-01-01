package dev.faekpack.frost.client;

import com.mojang.blaze3d.platform.NativeImage;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.model.data.ModelData;

/**
 * Ice or snow? Metal and very smooth surfaces glaze over with ice, rough ones collect rime and snow. Read from the labPBR
 * specular map (SPBR: red = smoothness, green 230+ = metal); without one, from the block's sound.
 */
final class FrostSurface {
    private FrostSurface() {}

    private static final Map<BlockState, Boolean> CACHE = new HashMap<>();

    static void clear() { CACHE.clear(); }

    static boolean icy(BlockState state) {
        return CACHE.computeIfAbsent(state, FrostSurface::classify);
    }

    private static boolean classify(BlockState state) {
        if (state.is(BlockTags.ICE)) return true;
        Minecraft mc = Minecraft.getInstance();
        ResourceLocation sprite = mc.getBlockRenderer().getBlockModel(state).getParticleIcon(ModelData.EMPTY).contents().name();
        var spec = mc.getResourceManager().getResource(
            ResourceLocation.fromNamespaceAndPath(sprite.getNamespace(), "textures/" + sprite.getPath() + "_s.png"));
        if (spec.isPresent()) {
            try (InputStream in = spec.get().open(); NativeImage img = NativeImage.read(in)) {
                int side = Math.min(img.getWidth(), img.getHeight()), icy = 0;
                for (int y = 0; y < side; y++) for (int x = 0; x < side; x++) {
                    int p = img.getPixelRGBA(x, y);                       // ABGR
                    if ((p >> 8 & 255) >= 230 || (p & 255) > 204) icy++;
                }
                return icy * 2 > side * side;
            } catch (Exception e) {
                // unreadable map: fall back to the sound
            }
        }
        SoundType s = state.getSoundType();
        return s == SoundType.METAL || s == SoundType.COPPER || s == SoundType.NETHERITE_BLOCK || s == SoundType.GLASS;
    }
}
