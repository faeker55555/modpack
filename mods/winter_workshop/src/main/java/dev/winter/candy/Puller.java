package dev.winter.candy;

import com.simibubi.create.content.kinetics.base.KineticBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.items.IItemHandler;

public final class Puller extends KineticBlockEntity {
    // At 20 TPS one revolution takes 1200 RPM-ticks. A ratchet accepts either crank direction.
    private static final float WORK = 4 * 1200;
    private ItemStack stack = ItemStack.EMPTY;
    private float work;
    private float previous;

    Puller(BlockPos pos, BlockState state) {
        super(Candy.TYPE.get(), pos, state);
    }

    public float progress() { return work / WORK; }
    float renderedProgress(float partial) { return Mth.lerp(partial, previous, work) / WORK; }
    boolean loaded() { return !stack.isEmpty(); }

    // Only the finished piece may leave via a funnel. Breaking the machine recovers any unfinished blank.
    final IItemHandler inventory = new IItemHandler() {
        public int getSlots() { return 1; }
        public ItemStack getStackInSlot(int slot) { return stack; }
        public int getSlotLimit(int slot) { return 1; }
        public boolean isItemValid(int slot, ItemStack item) {
            return slot == 0 && item.is(Candy.BLANK.get()) && item.getComponentsPatch().isEmpty();
        }
        public ItemStack insertItem(int slot, ItemStack item, boolean simulate) {
            if (loaded() || isRemoved() || !isItemValid(slot, item)) return item;
            if (!simulate && !level.isClientSide) {
                stack = item.copyWithCount(1);
                work = 0;
                notifyUpdate();
            }
            return item.copyWithCount(item.getCount() - 1);
        }
        public ItemStack extractItem(int slot, int amount, boolean simulate) {
            if (slot != 0 || amount < 1 || isRemoved() || !stack.is(Candy.CANE.get().asItem())) return ItemStack.EMPTY;
            ItemStack out = stack.copy();
            if (!simulate && !level.isClientSide) {
                stack = ItemStack.EMPTY;
                work = 0;
                notifyUpdate();
            }
            return out;
        }
    };

    @Override
    public void destroy() {
        if (loaded() && level != null && !level.isClientSide) {
            ItemStack drop = stack;
            stack = ItemStack.EMPTY;
            Block.popResource(level, worldPosition, drop);
        }
        super.destroy();
    }

    @Override
    public void tick() {
        super.tick();
        previous = work;
        if (!stack.is(Candy.BLANK.get()) || getSpeed() == 0) return;
        work = Math.min(WORK, work + Math.abs(getSpeed()));
        if (level.isClientSide) return;
        setChanged();
        if (work >= WORK) {
            stack = new ItemStack(Candy.CANE.get());
            level.playSound(null, worldPosition, SoundEvents.AMETHYST_BLOCK_CHIME, SoundSource.BLOCKS, .38f, 1.35f);
            notifyUpdate();
        } else {
            if ((int)(previous / 1200) != (int)(work / 1200))
                level.playSound(null, worldPosition, SoundEvents.SLIME_BLOCK_STEP, SoundSource.BLOCKS,
                    .22f, 1.1f + progress() * .45f);
            if (level.getGameTime() % 10 == 0) sendData();
        }
    }

    @Override
    public void onSpeedChanged(float oldSpeed) {
        super.onSpeedChanged(oldSpeed);
        if (level != null && !level.isClientSide && loaded()) sendData();
    }

    @Override
    protected void write(CompoundTag tag, HolderLookup.Provider registries, boolean packet) {
        super.write(tag, registries, packet);
        tag.putFloat("PullWork", work);
        tag.put("Piece", stack.saveOptional(registries));
    }

    @Override
    protected void read(CompoundTag tag, HolderLookup.Provider registries, boolean packet) {
        super.read(tag, registries, packet);
        stack = ItemStack.parseOptional(registries, tag.getCompound("Piece"));
        previous = work = Mth.clamp(tag.getFloat("PullWork"), 0, WORK);
    }
}
