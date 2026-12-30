package dev.winter.festive;

import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.List;

final class GiftBlock extends Block implements EntityBlock {
    private static final BooleanProperty SEALED = BooleanProperty.create("sealed");
    private final VoxelShape shape;
    final boolean sack;

    GiftBlock(Properties properties, boolean sack) {
        super(properties);
        this.sack = sack;
        shape = sack ? box(2, 0, 2, 14, 14, 14) : box(2, 0, 2, 14, 10, 14);
        registerDefaultState(defaultBlockState().setValue(SEALED, false));
    }

    @Override protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(SEALED);
    }

    @Override public BlockState getStateForPlacement(BlockPlaceContext context) {
        return defaultBlockState().setValue(SEALED, context.getItemInHand().has(DataComponents.CONTAINER));
    }

    @Override protected VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext ctx) {
        return shape;
    }

    @Override public void appendHoverText(ItemStack stack, Item.TooltipContext context, List<Component> lines, TooltipFlag flag) {
        String hint = stack.has(DataComponents.CONTAINER) ? "open" : "pack";
        lines.add(Component.translatable("hint.winter_workshop." + hint).withStyle(ChatFormatting.GRAY));
    }

    @Override public Box newBlockEntity(BlockPos pos, BlockState state) { return new Box(pos, state); }

    // Vanilla saves these components in the BE, applies them on placement and copies them in loot.
    static final class Box extends BlockEntity {
        Box(BlockPos pos, BlockState state) { super(Festive.BOX.get(), pos, state); }

        ItemStack content() {
            return components().getOrDefault(DataComponents.CONTAINER, ItemContainerContents.EMPTY).copyOne();
        }

        @Override public CompoundTag getUpdateTag(HolderLookup.Provider provider) {
            // A sealed parcel never sends the hidden item to nearby observers.
            if (!getBlockState().getValue(SEALED)) return saveWithoutMetadata(provider);
            var tag = new CompoundTag();
            tag.putBoolean("Sealed", true);
            return tag;
        }

        @Override public ClientboundBlockEntityDataPacket getUpdatePacket() {
            return ClientboundBlockEntityDataPacket.create(this);
        }

        ItemStack preview() {
            return getBlockState().getValue(SEALED) ? ItemStack.EMPTY : content();
        }

        void store(ItemStack item) {
            var data = DataComponentMap.builder().addAll(components());
            data.set(DataComponents.CONTAINER, item.isEmpty() ? null : ItemContainerContents.fromItems(List.of(item)));
            setComponents(data.build());
            setChanged();
        }
    }

    @Override protected ItemInteractionResult useItemOn(ItemStack stack, BlockState state, Level level,
            BlockPos pos, Player player, InteractionHand hand, BlockHitResult hit) {
        if (stack.isEmpty()) return ItemInteractionResult.PASS_TO_DEFAULT_BLOCK_INTERACTION;
        if (!player.mayBuild()) return ItemInteractionResult.FAIL;
        if (!level.isClientSide && level.getBlockEntity(pos) instanceof Box box) {
            if (stack.is(Items.PAPER) && stack.has(DataComponents.CUSTOM_NAME)) {
                Component label = Component.literal(stack.getHoverName().getString(32));
                var data = DataComponentMap.builder().addAll(box.components());
                data.set(DataComponents.CUSTOM_NAME, label);
                box.setComponents(data.build());
                box.setChanged();
                stack.consume(1, player);
                player.displayClientMessage(label, true);
            } else if (!state.getValue(SEALED) && box.content().isEmpty() && stack.canFitInsideContainerItems()) {
                box.store(stack.split(1));
                level.sendBlockUpdated(pos, state, state, UPDATE_CLIENTS);
                player.displayClientMessage(Component.translatable("hint.winter_workshop.close"), true);
            } else {
                player.displayClientMessage(Component.translatable("hint.winter_workshop.unavailable"), true);
                return ItemInteractionResult.CONSUME;
            }
            level.playSound(null, pos, SoundEvents.BOOK_PAGE_TURN, SoundSource.BLOCKS, .55f, 1.15f);
        }
        return ItemInteractionResult.sidedSuccess(level.isClientSide);
    }

    @Override protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player,
                                                         BlockHitResult hit) {
        if (!player.mayBuild()) return InteractionResult.FAIL;
        if (!level.isClientSide && level.getBlockEntity(pos) instanceof Box box) {
            ItemStack content = box.content();
            boolean opening = state.getValue(SEALED);
            if (content.isEmpty() && !opening) {
                player.displayClientMessage(Component.translatable("hint.winter_workshop.pack"), true);
                return InteractionResult.CONSUME;
            }
            if (opening) box.store(ItemStack.EMPTY);
            level.setBlockAndUpdate(pos, state.setValue(SEALED, !opening));
            if (opening && !content.isEmpty()) player.getInventory().placeItemBackInInventory(content);
            level.playSound(null, pos, opening ? SoundEvents.BUNDLE_DROP_CONTENTS : SoundEvents.BUNDLE_INSERT,
                    SoundSource.BLOCKS, .65f, .95f + level.random.nextFloat() * .15f);
            var label = box.components().get(DataComponents.CUSTOM_NAME);
            if (label != null) player.displayClientMessage(label, true);
        }
        return InteractionResult.sidedSuccess(level.isClientSide);
    }

    @Override public BlockState playerWillDestroy(Level level, BlockPos pos, BlockState state, Player player) {
        if (!level.isClientSide && player.isCreative() && level.getBlockEntity(pos) instanceof Box box
                && !box.content().isEmpty()) {
            var stack = new ItemStack(this);
            stack.applyComponents(box.collectComponents());
            popResource(level, pos, stack);
        }
        return super.playerWillDestroy(level, pos, state, player);
    }
}
