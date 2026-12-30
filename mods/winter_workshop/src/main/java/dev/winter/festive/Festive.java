package dev.winter.festive;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.material.PushReaction;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredRegister;

import java.util.function.Supplier;

public final class Festive {
    private static final String MOD = "winter_workshop";
    private static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(MOD);
    private static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(MOD);
    private static final DeferredRegister<BlockEntityType<?>> TYPES = DeferredRegister.create(Registries.BLOCK_ENTITY_TYPE, MOD);
    private static final DeferredBlock<GiftBlock> RED = gift("red_gift", false);
    private static final DeferredBlock<GiftBlock> GREEN = gift("green_gift", false);
    private static final DeferredBlock<GiftBlock> BLUE = gift("blue_gift", false);
    private static final DeferredBlock<GiftBlock> SACK = gift("gift_sack", true);
    static final Supplier<BlockEntityType<GiftBlock.Box>> BOX = TYPES.register("gift", () ->
            BlockEntityType.Builder.of(GiftBlock.Box::new, RED.get(), GREEN.get(), BLUE.get(), SACK.get()).build(null));

    private static final DeferredBlock<GarlandBlock> WARM = garland("warm_garland");
    static final DeferredBlock<GarlandBlock> COLOR = garland("festive_garland");
    static final Supplier<BlockEntityType<GarlandBlock.Reel>> REEL = TYPES.register("garland", () ->
            BlockEntityType.Builder.of(GarlandBlock.Reel::new, WARM.get(), COLOR.get()).build(null));

    private static DeferredBlock<GiftBlock> gift(String id, boolean sack) {
        var block = BLOCKS.register(id, () -> new GiftBlock(BlockBehaviour.Properties.of().strength(.35f)
                .noOcclusion().sound(SoundType.WOOL), sack));
        ITEMS.register(id, () -> new BlockItem(block.get(), new Item.Properties().stacksTo(1)) {
            @Override public boolean canFitInsideContainerItems(ItemStack stack) { return false; }
        });
        return block;
    }

    private static DeferredBlock<GarlandBlock> garland(String id) {
        var block = BLOCKS.register(id, () -> new GarlandBlock(tiny(SoundType.LANTERN)
                .lightLevel(state -> state.getValue(GarlandBlock.LIT) ? 11 : 0)));
        ITEMS.register(id, () -> new GarlandItem(block.get()));
        return block;
    }

    public static boolean hang(Level level, Block block, BlockPos supportA, Direction faceA,
                               BlockPos supportB, Direction faceB) {
        return block instanceof GarlandBlock garland && garland.hang(level, supportA, faceA, supportB, faceB);
    }

    private static BlockBehaviour.Properties tiny(SoundType sound) {
        return BlockBehaviour.Properties.of().noCollission().noOcclusion().strength(.15f).sound(sound)
                .pushReaction(PushReaction.DESTROY);
    }

    private static void ornament(String id, SoundType sound, Ornament.Form form) {
        var block = BLOCKS.register(id, () -> new Ornament(tiny(sound), form));
        ITEMS.registerSimpleBlockItem(block);
    }

    public static void init(IEventBus bus) {
        ITEMS.registerSimpleItem("wrapping_paper");
        ITEMS.registerSimpleItem("ribbon");
        ornament("glass_bauble", SoundType.GLASS, Ornament.Form.BAUBLE);
        ornament("brass_bell", SoundType.LANTERN, Ornament.Form.BELL);
        ornament("paper_star", SoundType.WOOL, Ornament.Form.STAR);
        ornament("wreath", SoundType.GRASS, Ornament.Form.WREATH);
        ornament("spruce_sprig", SoundType.GRASS, Ornament.Form.SPRIG);
        BLOCKS.register(bus);
        ITEMS.register(bus);
        TYPES.register(bus);
    }
}
