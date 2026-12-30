package dev.winter.candy;

import com.simibubi.create.api.stress.BlockStressValues;
import com.simibubi.create.content.fluids.VirtualFluid;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.material.Fluid;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.event.lifecycle.FMLCommonSetupEvent;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.fluids.BaseFlowingFluid;
import net.neoforged.neoforge.fluids.FluidType;
import net.neoforged.neoforge.registries.*;

public final class Candy {
    static final String MOD = "winter_workshop";
    static ResourceLocation id(String path) {
        return ResourceLocation.fromNamespaceAndPath(MOD, path);
    }
    private static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(MOD);
    private static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(MOD);
    private static final DeferredRegister<BlockEntityType<?>> TYPES =
        DeferredRegister.create(Registries.BLOCK_ENTITY_TYPE, MOD);
    private static final DeferredRegister<FluidType> FLUID_TYPES = DeferredRegister.create(NeoForgeRegistries.Keys.FLUID_TYPES, MOD);
    private static final DeferredRegister<Fluid> FLUIDS = DeferredRegister.create(Registries.FLUID, MOD);

    public static final DeferredBlock<PullerBlock> PULLER = BLOCKS.register("candy_puller", PullerBlock::new);
    public static final DeferredBlock<CaneBlock> CANE = BLOCKS.register("candy_cane", CaneBlock::new);
    public static final DeferredItem<Item> BLANK = ITEMS.registerSimpleItem("striped_blank");
    public static final DeferredHolder<BlockEntityType<?>, BlockEntityType<Puller>> TYPE =
        TYPES.register("candy_puller", () -> BlockEntityType.Builder.of(Puller::new, PULLER.get()).build(null));
    public static final DeferredHolder<FluidType, FluidType> SYRUP_TYPE = FLUID_TYPES.register("caramel_syrup",
        () -> new FluidType(FluidType.Properties.create().viscosity(3200).density(1300)
            .descriptionId("fluid.winter_workshop.caramel_syrup")));
    public static final DeferredHolder<Fluid, VirtualFluid> SYRUP =
        FLUIDS.register("caramel_syrup", () -> VirtualFluid.createSource(properties()));
    private static final DeferredHolder<Fluid, VirtualFluid> FLOWING =
        FLUIDS.register("flowing_caramel_syrup", () -> VirtualFluid.createFlowing(properties()));

    private static BaseFlowingFluid.Properties properties() {
        return new BaseFlowingFluid.Properties(SYRUP_TYPE, SYRUP, FLOWING);
    }

    private static Item.Properties sweet(int points) {
        return new Item.Properties().food(new FoodProperties.Builder()
            .nutrition(points).saturationModifier(.25f).fast().build());
    }

    public static void init(IEventBus bus) {
        ITEMS.registerSimpleBlockItem(PULLER);
        ITEMS.register("candy_cane", () -> new BlockItem(CANE.get(), sweet(4)));
        ITEMS.registerSimpleItem("candy_mold");
        ITEMS.registerSimpleItem("filled_candy_mold");
        ITEMS.registerSimpleItem("caramel", sweet(2));
        BLOCKS.register(bus);
        ITEMS.register(bus);
        TYPES.register(bus);
        FLUID_TYPES.register(bus);
        FLUIDS.register(bus);
        bus.addListener((RegisterCapabilitiesEvent event) ->
            event.registerBlockEntity(Capabilities.ItemHandler.BLOCK, TYPE.get(), (machine, side) -> machine.inventory));
        bus.addListener((FMLCommonSetupEvent event) ->
            event.enqueueWork(() -> BlockStressValues.IMPACTS.register(PULLER.get(), () -> 2.0)));
    }
}
