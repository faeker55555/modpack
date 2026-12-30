package dev.winter.festive;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;

class Ornament extends Block {
    static final DirectionProperty FACE = BlockStateProperties.FACING;
    enum Form {
        BAUBLE(4, 10, 7), BELL(4, 10, 7), STAR(5, 11, 5), WREATH(7, 14, 4), SPRIG(6, 9, 4), CLIP(2, 4, 3);

        final VoxelShape[] shapes = new VoxelShape[6];
        Form(int r, int h, int d) {
            int y = 8 - (h+1) / 2;
            for (Direction face : Direction.values()) shapes[face.ordinal()] = switch (face) {
                case DOWN -> box(8-r,16-h,8-r,8+r,16,8+r);
                case UP -> box(8-r,0,8-r,8+r,h,8+r);
                case NORTH -> box(8-r,y,16-d,8+r,y+h,16);
                case SOUTH -> box(8-r,y,0,8+r,y+h,d);
                case EAST -> box(0,y,8-r,d,y+h,8+r);
                case WEST -> box(16-d,y,8-r,16,y+h,8+r);
            };
        }
    }

    private final Form form;
    Ornament(Properties properties, Form form) {
        super(properties);
        this.form = form;
        registerDefaultState(defaultBlockState().setValue(FACE, Direction.DOWN));
    }

    @Override protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(FACE);
    }

    @Override public BlockState getStateForPlacement(BlockPlaceContext context) {
        BlockState state = defaultBlockState().setValue(FACE, context.getClickedFace());
        return state.canSurvive(context.getLevel(), context.getClickedPos()) ? state : null;
    }

    @Override protected VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext ctx) {
        return form.shapes[state.getValue(FACE).ordinal()];
    }

    static boolean supports(LevelReader level, BlockPos pos, Direction face) {
        var state = level.getBlockState(pos);
        return state.is(BlockTags.LEAVES) || state.is(BlockTags.FENCES) || Block.canSupportCenter(level,pos,face);
    }

    @Override protected boolean canSurvive(BlockState state, LevelReader level, BlockPos pos) {
        Direction face = state.getValue(FACE);
        return supports(level, pos.relative(face.getOpposite()), face);
    }

    @Override protected BlockState updateShape(BlockState state, Direction side, BlockState other, LevelAccessor level,
                                               BlockPos pos, BlockPos adjacent) {
        if (side == state.getValue(FACE).getOpposite() && !state.canSurvive(level, pos))
            return Blocks.AIR.defaultBlockState();
        return state;
    }

    @Override protected BlockState rotate(BlockState state, Rotation rotation) {
        return state.setValue(FACE, rotation.rotate(state.getValue(FACE)));
    }

    @Override protected BlockState mirror(BlockState state, Mirror mirror) {
        return state.setValue(FACE, mirror.mirror(state.getValue(FACE)));
    }

    @Override protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player,
                                                         BlockHitResult hit) {
        if (form != Form.BELL) return InteractionResult.PASS;
        if (!level.isClientSide)
            level.playSound(null, pos, SoundEvents.NOTE_BLOCK_BELL.value(), SoundSource.BLOCKS, .35f, 1.65f);
        return InteractionResult.sidedSuccess(level.isClientSide);
    }
}
