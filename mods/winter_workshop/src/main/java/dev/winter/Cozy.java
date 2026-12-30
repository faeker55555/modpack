package dev.winter;

import com.simibubi.create.content.kinetics.base.KineticBlock;
import com.simibubi.create.content.kinetics.base.KineticBlockEntity;
import com.simibubi.create.foundation.block.IBE;
import net.minecraft.core.*;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.sounds.*;
import net.minecraft.util.RandomSource;
import net.minecraft.world.*;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.*;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.*;
import net.minecraft.world.level.block.state.*;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.*;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.*;

import static net.minecraft.world.level.block.state.properties.BlockStateProperties.*;

final class Cozy {
    private static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(WinterWorkshop.ID);
    private static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(WinterWorkshop.ID);
    private static final DeferredRegister<BlockEntityType<?>> TYPES =
        DeferredRegister.create(Registries.BLOCK_ENTITY_TYPE, WinterWorkshop.ID);

    static final DeferredBlock<Mug> CUP = BLOCKS.register("mug", () -> new Mug(false));
    static final DeferredBlock<Mug> COCOA = BLOCKS.register("hot_chocolate", () -> new Mug(true));
    static final DeferredBlock<Stove> STOVE = BLOCKS.register("cast_iron_stove", Stove::new);
    static final DeferredBlock<Theatre> LAMP = BLOCKS.register("lantern_theatre", Theatre::new);
    static final DeferredBlock<Globe> GLOBE = BLOCKS.register("snow_globe", Globe::new);
    static final DeferredHolder<BlockEntityType<?>, BlockEntityType<Drum>> DRUM =
        TYPES.register("drum", () -> BlockEntityType.Builder.of(Drum::new, LAMP.get()).build(null));
    static final DeferredHolder<BlockEntityType<?>, BlockEntityType<Village>> VILLAGE =
        TYPES.register("village", () -> BlockEntityType.Builder.of(Village::new, GLOBE.get()).build(null));

    static void init(IEventBus bus) {
        ITEMS.registerSimpleBlockItem(CUP);
        ITEMS.register("hot_chocolate", () -> new BlockItem(COCOA.get(), new Item.Properties().stacksTo(1)
            .food(new FoodProperties.Builder().nutrition(6).saturationModifier(.6f)
                .alwaysEdible().usingConvertsTo(CUP.get()).build())) {
            @Override public UseAnim getUseAnimation(ItemStack stack) { return UseAnim.DRINK; }
            @Override public SoundEvent getEatingSound() { return SoundEvents.HONEY_DRINK; }
        });
        ITEMS.registerSimpleBlockItem(STOVE);
        ITEMS.registerSimpleBlockItem(LAMP);
        ITEMS.registerSimpleBlockItem(GLOBE);
        BLOCKS.register(bus);
        ITEMS.register(bus);
        TYPES.register(bus);
    }

    private abstract static class Furniture extends Block {
        Furniture(Properties properties) { super(properties.noOcclusion()); }
        @Override protected void createBlockStateDefinition(StateDefinition.Builder<Block,BlockState> builder) {
            builder.add(HORIZONTAL_FACING);
        }
        @Override public BlockState getStateForPlacement(BlockPlaceContext c) {
            return defaultBlockState().setValue(HORIZONTAL_FACING, c.getHorizontalDirection().getOpposite());
        }
        @Override protected BlockState rotate(BlockState state, Rotation rot) {
            return state.setValue(HORIZONTAL_FACING, rot.rotate(state.getValue(HORIZONTAL_FACING)));
        }
        @Override protected BlockState mirror(BlockState state, Mirror mirror) {
            return rotate(state, mirror.getRotation(state.getValue(HORIZONTAL_FACING)));
        }
    }

    static final class Mug extends Furniture {
        private final boolean full;
        Mug(boolean full) {
            super(Properties.of().strength(.35f).sound(SoundType.DECORATED_POT));
            this.full = full;
        }
        @Override protected VoxelShape getShape(BlockState s, BlockGetter l, BlockPos p, CollisionContext ctx) {
            return box(4,0,4,12,7,12);
        }
        @Override protected InteractionResult useWithoutItem(BlockState s, Level l, BlockPos p, Player player, BlockHitResult hit) {
            if (!player.mayBuild() || !player.getMainHandItem().isEmpty()) return InteractionResult.PASS;
            if (!l.isClientSide && l.removeBlock(p, false)) {
                player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(this));
                l.playSound(null,p,SoundEvents.DECORATED_POT_INSERT,SoundSource.BLOCKS,.35f,1.3f);
            }
            return InteractionResult.sidedSuccess(l.isClientSide);
        }
        @Override public void animateTick(BlockState s, Level l, BlockPos p, RandomSource r) {
            if (full && r.nextInt(8)==0)
                l.addParticle(ParticleTypes.POOF,p.getX()+.45+r.nextDouble()*.1,p.getY()+.46,p.getZ()+.5,0,.018,0);
        }
    }

    static final class Stove extends Furniture {
        Stove() {
            super(Properties.of().strength(2).sound(SoundType.METAL).lightLevel(s -> s.getValue(LIT) ? 14 : 0));
            registerDefaultState(defaultBlockState().setValue(LIT, true));
        }
        @Override protected void createBlockStateDefinition(StateDefinition.Builder<Block,BlockState> builder) {
            super.createBlockStateDefinition(builder);
            builder.add(LIT);
        }
        @Override protected VoxelShape getShape(BlockState s, BlockGetter l, BlockPos p, CollisionContext ctx) {
            return box(1,0,1,15,16,15);
        }
        @Override protected InteractionResult useWithoutItem(BlockState s, Level l, BlockPos p, Player player, BlockHitResult hit) {
            if (!player.mayBuild()) return InteractionResult.PASS;
            if (!l.isClientSide) {
                l.setBlockAndUpdate(p, s.cycle(LIT));
                l.playSound(null,p, SoundEvents.IRON_TRAPDOOR_CLOSE,SoundSource.BLOCKS,.25f,.85f);
            }
            return InteractionResult.sidedSuccess(l.isClientSide);
        }
        @Override public void animateTick(BlockState s, Level l, BlockPos p, RandomSource r) {
            if (!s.getValue(LIT)) return;
            Direction face = s.getValue(HORIZONTAL_FACING);
            if (r.nextInt(6)==0) l.addParticle(ParticleTypes.SMALL_FLAME,
                p.getX()+.5+face.getStepX()*.46,p.getY()+.39,p.getZ()+.5+face.getStepZ()*.46,0,.01,0);
            if (r.nextInt(11)==0) l.playLocalSound(p,SoundEvents.CAMPFIRE_CRACKLE,SoundSource.BLOCKS,.24f,.85f+r.nextFloat()*.25f,false);
        }
    }

    static final class Theatre extends KineticBlock implements IBE<Drum> {
        Theatre() { super(Properties.of().noOcclusion().strength(1.5f).sound(SoundType.LANTERN).lightLevel(s -> 13)); }
        @Override public Direction.Axis getRotationAxis(BlockState s) { return Direction.Axis.Y; }
        @Override public boolean hasShaftTowards(LevelReader l, BlockPos p, BlockState s, Direction d) { return d==Direction.DOWN; }
        @Override public Class<Drum> getBlockEntityClass() { return Drum.class; }
        @Override public BlockEntityType<? extends Drum> getBlockEntityType() { return DRUM.get(); }
        @Override protected VoxelShape getShape(BlockState s, BlockGetter l, BlockPos p, CollisionContext ctx) {
            return box(1,0,1,15,16,15);
        }
    }

    static final class Drum extends KineticBlockEntity {
        private float angle;
        Drum(BlockPos p, BlockState s) { super(DRUM.get(),p,s); }
        @Override public float calculateStressApplied() { return lastStressApplied = .5f; }
        float degrees(float partial) { return angle + partial * getSpeed() * .3f / 16; }
        @Override public void tick() {
            super.tick();
            angle = degrees(1) % 360;
        }
        @Override protected void write(CompoundTag tag, HolderLookup.Provider access, boolean packet) {
            super.write(tag,access,packet);
            tag.putFloat("DrumAngle",angle);
        }
        @Override protected void read(CompoundTag tag, HolderLookup.Provider access, boolean packet) {
            super.read(tag,access,packet);
            angle = tag.getFloat("DrumAngle");
        }
    }

    static final class Globe extends Block implements EntityBlock {
        Globe() { super(Properties.of().strength(.4f).noOcclusion().sound(SoundType.GLASS).lightLevel(s -> 5)); }
        @Override public BlockEntity newBlockEntity(BlockPos p, BlockState s) { return new Village(p,s); }
        @Override protected VoxelShape getShape(BlockState s, BlockGetter l, BlockPos p, CollisionContext ctx) {
            return box(1,0,1,15,15,15);
        }
        @Override protected InteractionResult useWithoutItem(BlockState s, Level l, BlockPos p, Player player, BlockHitResult hit) {
            if (!l.isClientSide && l.getBlockEntity(p) instanceof Village village) {
                village.wind();
                l.playSound(null,p,SoundEvents.AMETHYST_BLOCK_CHIME,SoundSource.BLOCKS,.65f,.92f);
            }
            return InteractionResult.sidedSuccess(l.isClientSide);
        }
    }

    static final class Village extends BlockEntity {
        private long start = -1000;
        private float phase;
        Village(BlockPos p, BlockState s) { super(VILLAGE.get(),p,s); }
        float age(float partial) { return Math.clamp(level.getGameTime()-start + partial,0f,600f); }
        float degrees(float partial) {
            float t = age(partial)/600;
            return phase + 720*t*(2-t);
        }
        void wind() {
            phase = degrees(0) % 360;
            start = level.getGameTime();
            setChanged();
            level.sendBlockUpdated(worldPosition,getBlockState(),getBlockState(),Block.UPDATE_CLIENTS);
        }
        @Override protected void saveAdditional(CompoundTag tag, HolderLookup.Provider access) {
            super.saveAdditional(tag,access);
            tag.putLong("Start",start);
            tag.putFloat("Phase",phase);
        }
        @Override protected void loadAdditional(CompoundTag tag, HolderLookup.Provider access) {
            super.loadAdditional(tag,access);
            start=tag.getLong("Start");
            phase=tag.getFloat("Phase");
        }
        @Override public CompoundTag getUpdateTag(HolderLookup.Provider access) { return saveWithoutMetadata(access); }
        @Override public net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket getUpdatePacket() {
            return net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket.create(this);
        }
    }
}
