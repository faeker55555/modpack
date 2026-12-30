package dev.winter.festive;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

final class GarlandBlock extends Ornament implements EntityBlock {
    static final BooleanProperty LIT = BlockStateProperties.LIT;

    GarlandBlock(Properties properties) {
        super(properties, Form.CLIP);
        registerDefaultState(defaultBlockState().setValue(LIT,true));
    }

    @Override protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        super.createBlockStateDefinition(builder);
        builder.add(LIT);
    }

    @Override public Reel newBlockEntity(BlockPos pos, BlockState state) { return new Reel(pos,state); }

    // One inventory item, one physical switch, one possible drop. The other clip is visual only.
    boolean hang(Level level, BlockPos a, Direction faceA, BlockPos b, Direction faceB) {
        var pos = b.relative(faceB);
        double length = a.distSqr(b);
        if (level.isClientSide || length < 4 || length > 144 || !level.hasChunkAt(a)
                || !level.isInWorldBounds(pos) || !level.isEmptyBlock(pos)
                || !supports(level,a,faceA) || !supports(level,b,faceB)) return false;
        Vec3 start = Vec3.atCenterOf(b).relative(faceB,.61);
        Vec3 end = Vec3.atCenterOf(a).relative(faceA,.61);
        int steps = (int)Math.ceil(start.distanceTo(end)*5);
        for (int i=0; i<=steps; i++) {
            BlockPos p = BlockPos.containing(curve(start,end,(double)i/steps));
            if (!level.hasChunkAt(p) || level.getBlockState(p).isCollisionShapeFullBlock(level,p)) return false;
        }
        var state = defaultBlockState().setValue(FACE,faceB);
        if (!level.setBlockAndUpdate(pos, state)) return false;
        if (!(level.getBlockEntity(pos) instanceof Reel reel)) return false;
        reel.offset = a.subtract(pos);
        reel.face = faceA;
        reel.setChanged();
        level.sendBlockUpdated(pos, state, state, UPDATE_CLIENTS);
        level.scheduleTick(pos, this, 50);
        level.playSound(null, pos, SoundEvents.LANTERN_PLACE, SoundSource.BLOCKS, .6f, 1f);
        return true;
    }

    static Vec3 curve(Vec3 a, Vec3 b, double t) {
        double drop = Math.min(1.35, a.subtract(b).horizontalDistance() * .135);
        return a.lerp(b, t).add(0, -4 * t * (1-t) * drop, 0);
    }

    @Override protected void tick(BlockState state, ServerLevel level, BlockPos pos, RandomSource random) {
        if (!(level.getBlockEntity(pos) instanceof Reel reel)) return;
        var target = pos.offset(reel.offset);
        if (level.hasChunkAt(target) && !supports(level, target, reel.face)) level.destroyBlock(pos, true);
        else level.scheduleTick(pos, this, 50);
    }

    @Override protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player,
                                                         BlockHitResult hit) {
        if (!player.mayBuild()) return InteractionResult.FAIL;
        if (!level.isClientSide) {
            level.setBlockAndUpdate(pos, state.cycle(LIT));
            level.playSound(null, pos, SoundEvents.LEVER_CLICK, SoundSource.BLOCKS, .3f,
                    state.getValue(LIT) ? .65f : .85f);
        }
        return InteractionResult.sidedSuccess(level.isClientSide);
    }

    static final class Reel extends BlockEntity {
        BlockPos offset = BlockPos.ZERO;
        Direction face = Direction.DOWN;

        Reel(BlockPos pos, BlockState state) { super(Festive.REEL.get(), pos, state); }

        @Override protected void saveAdditional(CompoundTag tag, HolderLookup.Provider provider) {
            super.saveAdditional(tag,provider);
            tag.putLong("Hook",offset.asLong());
            tag.putInt("Face",face.get3DDataValue());
        }

        @Override protected void loadAdditional(CompoundTag tag, HolderLookup.Provider provider) {
            super.loadAdditional(tag,provider);
            var hook = BlockPos.of(tag.getLong("Hook"));
            offset = hook.distSqr(BlockPos.ZERO) <= 169 ? hook : BlockPos.ZERO;
            face = Direction.from3DDataValue(tag.getInt("Face"));
        }

        @Override public CompoundTag getUpdateTag(HolderLookup.Provider provider) {
            return saveWithoutMetadata(provider);
        }

        @Override public ClientboundBlockEntityDataPacket getUpdatePacket() {
            return ClientboundBlockEntityDataPacket.create(this);
        }
    }
}
