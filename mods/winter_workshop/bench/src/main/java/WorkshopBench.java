package dev.winter.test;

import com.simibubi.create.AllBlocks;
import com.simibubi.create.content.kinetics.belt.*;
import com.simibubi.create.content.kinetics.belt.transport.TransportedItemStack;
import com.simibubi.create.content.kinetics.motor.CreativeMotorBlockEntity;
import com.simibubi.create.content.logistics.funnel.BeltFunnelBlock;
import net.minecraft.core.Direction;
import static net.minecraft.world.level.block.state.properties.BlockStateProperties.*;
import com.simibubi.create.content.processing.basin.*;
import com.simibubi.create.content.processing.burner.BlazeBurnerBlock;
import com.simibubi.create.content.fluids.spout.FillingBySpout;
import com.simibubi.create.content.kinetics.deployer.DeployerApplicationRecipe;
import com.simibubi.create.content.kinetics.press.PressingRecipe;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.*;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler.FluidAction;
import net.neoforged.neoforge.gametest.*;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.neoforged.neoforge.items.wrapper.RecipeWrapper;

@Mod("winter_test")
@GameTestHolder("winter_test")
@PrefixGameTestTemplate(false)
public class WorkshopBench {
    static ResourceLocation id(String key){return ResourceLocation.fromNamespaceAndPath("winter_workshop",key);}
    static Item item(String key){return BuiltInRegistries.ITEM.get(id(key));}

    @GameTest(template="room")
    public static void caramel(GameTestHelper h) {
        var world=h.getLevel();
        var recipes=world.getRecipeManager();
        var pos=new BlockPos(1,2,1);
        h.setBlock(pos.below(),AllBlocks.BLAZE_BURNER.getDefaultState().setValue(BlazeBurnerBlock.HEAT_LEVEL,BlazeBurnerBlock.HeatLevel.KINDLED));
        h.setBlock(pos,AllBlocks.BASIN.getDefaultState());
        var basin=(BasinBlockEntity)h.getBlockEntity(pos);
        basin.inputInventory.insertItem(0,new ItemStack(Items.SUGAR,2),false);
        var fluids=world.getCapability(Capabilities.FluidHandler.BLOCK,h.absolutePos(pos),null);
        h.assertTrue(fluids.fill(new FluidStack(Fluids.WATER,250),FluidAction.EXECUTE)==250,"fill basin");
        var mixing=recipes.byKey(id("mixing/caramel_syrup")).orElseThrow().value();
        h.assertTrue(BasinRecipe.match(basin,mixing)&&BasinRecipe.apply(basin,mixing),"hot mixing");
        h.assertTrue(basin.inputInventory.getStackInSlot(0).isEmpty(),"sugar consumed");
        var syrup=fluids.drain(new FluidStack(BuiltInRegistries.FLUID.get(id("caramel_syrup")),250),FluidAction.EXECUTE);
        h.assertTrue(syrup.getAmount()==250,"syrup volume");
        var mold=new ItemStack(item("candy_mold"));
        var press=(PressingRecipe)recipes.byKey(id("pressing/caramel")).orElseThrow().value();
        var deploy=(DeployerApplicationRecipe)recipes.byKey(id("deploying/striped_blank")).orElseThrow().value();
        for(int i=0;i<2;i++){
            int dose=FillingBySpout.getRequiredAmountForItem(world,mold,syrup);
            h.assertTrue(dose==125,"spout dose");
            var filled=FillingBySpout.fillItem(world,dose,mold,syrup);
            h.assertTrue(mold.isEmpty()&&press.matches(new SingleRecipeInput(filled),world),"press input");
            var result=press.rollResults(world.random);
            h.assertTrue(result.size()==2&&result.get(1).is(item("candy_mold"))&&result.get(1).getCount()==1,"mold return");
            mold=result.get(1);
            var contents=new ItemStackHandler(2);
            contents.setStackInSlot(0,result.getFirst());
            contents.setStackInSlot(1,new ItemStack(Items.SWEET_BERRIES));
            h.assertTrue(deploy.matches(new RecipeWrapper(contents),world)&&!deploy.shouldKeepHeldItem(),"deployer input");
            h.assertTrue(deploy.rollResults(world.random).getFirst().is(item("striped_blank")),"blank output");
        }
        h.assertTrue(syrup.isEmpty(),"syrup consumed");
        h.succeed();
    }

    @GameTest(template="room")
    public static void cocoa(GameTestHelper h) {
        var chocolate=new FluidStack(BuiltInRegistries.FLUID.get(ResourceLocation.parse("create:chocolate")),250);
        var cup=new ItemStack(item("mug"));
        int dose=FillingBySpout.getRequiredAmountForItem(h.getLevel(),cup,chocolate);
        var drink=FillingBySpout.fillItem(h.getLevel(),dose,cup,chocolate);
        h.assertTrue(chocolate.isEmpty()&&cup.isEmpty()&&drink.is(item("hot_chocolate")),"mug filling");
        h.succeed();
    }

    private static void power(GameTestHelper h,BlockPos pos,Direction face,int rpm){
        h.setBlock(pos,AllBlocks.CREATIVE_MOTOR.getDefaultState().setValue(FACING,face));
        ((CreativeMotorBlockEntity)h.getBlockEntity(pos)).generatedSpeed.setValue(rpm);
    }
    private static BeltBlockEntity conveyor(GameTestHelper h,int x,Direction side){
        var start=new BlockPos(x,1,1);
        for(int i=0;i<5;i++){
            h.setBlock(start.south(i),AllBlocks.BELT.getDefaultState().setValue(HORIZONTAL_FACING,Direction.SOUTH)
                .setValue(BeltBlock.SLOPE,BeltSlope.HORIZONTAL).setValue(BeltBlock.PART,i==0?BeltPart.START:i==4?BeltPart.END:BeltPart.MIDDLE));
        }
        BeltBlock.initBelt(h.getLevel(),h.absolutePos(start));
        power(h,start.relative(side),side.getOpposite(),side==Direction.WEST?32:-32);
        var mode=side==Direction.WEST?BeltFunnelBlock.Shape.PULLING:BeltFunnelBlock.Shape.PUSHING;
        h.setBlock(start.south(2).above(),AllBlocks.ANDESITE_BELT_FUNNEL.getDefaultState()
            .setValue(HORIZONTAL_FACING,side).setValue(BeltFunnelBlock.SHAPE,mode));
        return (BeltBlockEntity)h.getBlockEntity(start);
    }

    @GameTest(template="room",timeoutTicks=220)
    public static void logistics(GameTestHelper h){
        var machine=new BlockPos(3,2,3);
        h.setBlock(machine,BuiltInRegistries.BLOCK.get(id("candy_puller")).defaultBlockState().setValue(HORIZONTAL_AXIS,Direction.Axis.Z));
        power(h,machine.north(),Direction.SOUTH,64);
        var in=conveyor(h,2,Direction.WEST);
        var out=conveyor(h,4,Direction.EAST);
        h.runAfterDelay(12,()->{
            var input=new TransportedItemStack(new ItemStack(item("striped_blank")));
            input.beltPosition=.5f;
            in.getInventory().addItem(input);
            in.notifyUpdate();
        });
        h.succeedWhen(()->{
            var items=out.getInventory().getTransportedItems();
            h.assertTrue(items.size()==1&&items.getFirst().stack.is(item("candy_cane")),"no cane on output belt");
            var handler=h.getLevel().getCapability(Capabilities.ItemHandler.BLOCK,h.absolutePos(machine),Direction.SOUTH);
            h.assertTrue(handler.getStackInSlot(0).isEmpty()&&in.getInventory().getTransportedItems().isEmpty(),"duplication");
        });
    }
}
