package dev.winter.candy;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.*;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.minecraft.world.phys.shapes.*;

public final class CaneBlock extends Block {
    public static final DirectionProperty FACE = BlockStateProperties.FACING;

    CaneBlock() {
        super(Properties.of().instabreak().noCollission().sound(SoundType.BAMBOO_WOOD).noOcclusion());
    }

    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(FACE);
    }

    public BlockState getStateForPlacement(BlockPlaceContext context) {
        return defaultBlockState().setValue(FACE, context.getClickedFace());
    }

    protected boolean canSurvive(BlockState state, LevelReader world, BlockPos pos) {
        Direction face = state.getValue(FACE);
        BlockPos at = pos.relative(face.getOpposite());
        BlockState support = world.getBlockState(at);
        return support.is(BlockTags.LEAVES) || support.isFaceSturdy(world, at, face);
    }

    protected BlockState updateShape(BlockState state, Direction side, BlockState next, LevelAccessor world,
                                     BlockPos pos, BlockPos neighbour) {
        if (side == state.getValue(FACE).getOpposite() && !canSurvive(state, world, pos))
            return Blocks.AIR.defaultBlockState();
        return state;
    }

    public BlockState rotate(BlockState state, Rotation rot) {
        return state.setValue(FACE, rot.rotate(state.getValue(FACE)));
    }

    public BlockState mirror(BlockState state, Mirror mirror) {
        return state.setValue(FACE, mirror.mirror(state.getValue(FACE)));
    }

    protected VoxelShape getShape(BlockState state, BlockGetter world, BlockPos pos, CollisionContext ctx) {
        return switch (state.getValue(FACE)) {
            case NORTH -> box(4, 2, 12, 12, 14, 16);
            case SOUTH -> box(4, 2, 0, 12, 14, 4);
            case WEST -> box(12, 2, 4, 16, 14, 12);
            case EAST -> box(0, 2, 4, 4, 14, 12);
            case DOWN -> box(4, 3, 6, 12, 16, 10);
            case UP -> box(4, 0, 6, 12, 12, 10);
        };
    }
}
