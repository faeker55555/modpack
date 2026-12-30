package dev.winter.festive;

import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;

final class GarlandItem extends BlockItem {
    private static final String ANCHOR = "WinterHook";

    GarlandItem(GarlandBlock block) { super(block, new Properties()); }

    @Override public void appendHoverText(ItemStack stack, Item.TooltipContext context, List<Component> lines, TooltipFlag flag) {
        boolean marked = stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).contains(ANCHOR);
        lines.add(Component.translatable("hint.winter_workshop." + (marked ? "next" : "start")).withStyle(ChatFormatting.GRAY));
    }

    @Override public InteractionResult useOn(UseOnContext context) {
        Level level = context.getLevel();
        var player = context.getPlayer();
        if (player == null || !player.mayBuild()) return InteractionResult.FAIL;
        if (level.isClientSide) return InteractionResult.SUCCESS;
        ItemStack stack = context.getItemInHand();
        var data = stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag();
        var pos = context.getClickedPos();
        var face = context.getClickedFace();
        var dimension = level.dimension().location().toString();
        String hint;
        if (player.isShiftKeyDown()) {
            data.remove(ANCHOR);
            hint = "cancel";
        } else if (!Ornament.supports(level, pos, face) || !level.mayInteract(player, pos)) {
            hint = "invalid";
        } else if (!dimension.equals(data.getCompound(ANCHOR).getString("World"))) {
            var anchor = new net.minecraft.nbt.CompoundTag();
            anchor.putLong("Pos", pos.asLong());
            anchor.putInt("Face", face.get3DDataValue());
            anchor.putString("World", dimension);
            data.put(ANCHOR, anchor);
            hint = "next";
        } else {
            var anchor = data.getCompound(ANCHOR);
            var first = BlockPos.of(anchor.getLong("Pos"));
            var startFace = Direction.from3DDataValue(anchor.getInt("Face"));
            var end = pos.relative(face);
            if (level.mayInteract(player, first) && level.mayInteract(player, end)
                    && player.mayUseItemAt(end, face, stack)
                    && Festive.hang(level, getBlock(), first, startFace, pos, face)) {
                data.remove(ANCHOR);
                stack.consume(1, player);
                hint = "switch";
            } else hint = "invalid";
        }
        if (!stack.isEmpty()) CustomData.set(DataComponents.CUSTOM_DATA, stack, data);
        player.displayClientMessage(Component.translatable("hint.winter_workshop." + hint), true);
        return InteractionResult.CONSUME;
    }
}
