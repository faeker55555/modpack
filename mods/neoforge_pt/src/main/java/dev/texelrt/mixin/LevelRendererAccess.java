package dev.texelrt.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.BlockDestructionProgress;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.SortedSet;

/** Read / call access to the parts of the vanilla level renderer that OverlayPass draws again on top of the traced image (s-0537). Changes nothing. */
@Mixin(LevelRenderer.class)
public interface LevelRendererAccess {
    @Accessor("destructionProgress")
    Long2ObjectMap<SortedSet<BlockDestructionProgress>> texelrt$destruction();

    @Accessor("entityEffect")
    net.minecraft.client.renderer.PostChain texelrt$outlineEffect();

    @Invoker("renderSnowAndRain")
    void texelrt$snowAndRain(LightTexture light, float partial, double x, double y, double z);

    @Invoker("renderWorldBorder")
    void texelrt$worldBorder(Camera camera);

    @Invoker("renderHitOutline")
    void texelrt$hitOutline(PoseStack ps, VertexConsumer vc, Entity viewer, double x, double y, double z, BlockPos pos, BlockState state);
}
