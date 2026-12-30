package dev.winter.candy;

import com.simibubi.create.content.kinetics.base.HorizontalAxisKineticBlock;
import com.simibubi.create.foundation.block.IBE;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.*;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

public final class PullerBlock extends HorizontalAxisKineticBlock implements IBE<Puller> {
    PullerBlock() {
        super(Properties.ofFullCopy(Blocks.COPPER_BLOCK).noOcclusion().strength(2));
    }

    public Class<Puller> getBlockEntityClass() { return Puller.class; }
    public BlockEntityType<? extends Puller> getBlockEntityType() { return Candy.TYPE.get(); }

    @Override
    protected ItemInteractionResult useItemOn(ItemStack stack, BlockState state, Level level, BlockPos pos,
                                             Player player, InteractionHand hand, BlockHitResult hit) {
        if (!stack.is(Candy.BLANK.get())) return ItemInteractionResult.PASS_TO_DEFAULT_BLOCK_INTERACTION;
        return onBlockEntityUseItemOn(level, pos, machine -> {
            if (!level.isClientSide) {
                if (!machine.inventory.isItemValid(0, stack)) {
                    player.displayClientMessage(Component.translatable("hint.winter_workshop.plain_blank"), true);
                } else if (machine.inventory.insertItem(0, stack.copyWithCount(1), false).isEmpty()) {
                    stack.consume(1, player);
                }
            }
            return ItemInteractionResult.sidedSuccess(level.isClientSide);
        });
    }

    @Override
    protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos,
                                               Player player, BlockHitResult hit) {
        return onBlockEntityUse(level, pos, machine -> {
            if (!level.isClientSide && player.getMainHandItem().isEmpty()) {
                ItemStack out = machine.inventory.extractItem(0, 1, false);
                if (!out.isEmpty() && !player.addItem(out)) player.drop(out, false);
            }
            return InteractionResult.sidedSuccess(level.isClientSide);
        });
    }
}
