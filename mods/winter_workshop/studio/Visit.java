package dev.winter;

import com.simibubi.create.AllBlocks;
import com.simibubi.create.content.contraptions.bearing.*;
import com.simibubi.create.content.contraptions.glue.SuperGlueEntity;
import com.simibubi.create.content.kinetics.belt.*;
import com.simibubi.create.content.kinetics.belt.transport.TransportedItemStack;
import com.simibubi.create.content.kinetics.motor.CreativeMotorBlockEntity;
import com.simibubi.create.content.logistics.funnel.BeltFunnelBlock;
import dev.winter.candy.*;
import dev.winter.festive.Festive;
import net.minecraft.client.*;
import net.minecraft.client.gui.screens.*;
import net.minecraft.core.*;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.*;
import net.minecraft.world.*;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.*;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.world.phys.*;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.bus.api.SubscribeEvent;
import static net.minecraft.world.level.block.state.properties.BlockStateProperties.*;

@EventBusSubscriber(modid="winter_workshop",value=net.neoforged.api.distmarker.Dist.CLIENT)
public class Visit {
    static boolean launched;
    static String resume=System.getProperty("winter.resume");
    static int time,age;
    static BlockPos base=new BlockPos(640,170,640);
    static BlockPos machine=base, belt=base.north(10), auto=belt.south(2).east().above(), pivot=base.west(10), ship=base.east(15).above(5), flown;
    static ServerLevel l;
    static ServerPlayer p;
    static ItemStack jewel;
    static void log(Object msg) { com.mojang.logging.LogUtils.getLogger().info("WINTER "+msg); }
    static Block block(String id) { return BuiltInRegistries.BLOCK.get(ResourceLocation.parse(id.contains(":")?id:"winter_workshop:"+id)); }
    static BlockState state(String id) { return block(id).defaultBlockState(); }
    static void set(BlockPos at,BlockState s) { l.setBlockAndUpdate(at,s); }
    static void motor(BlockPos at,Direction face,int rpm) {
        set(at,AllBlocks.CREATIVE_MOTOR.getDefaultState().setValue(FACING,face));
        ((CreativeMotorBlockEntity)l.getBlockEntity(at)).generatedSpeed.setValue(rpm);
    }
    static void scene(double x,double y,double z,float yaw,float pitch) {
        p.teleportTo(l,base.getX()+x,base.getY()+y,base.getZ()+z,yaw,pitch);
        p.setNoGravity(true);p.getAbilities().flying=true;p.onUpdateAbilities();
    }
    static void shot(Minecraft mc,String id) {
        mc.getToasts().clear();
        Screenshot.grab(mc.gameDirectory,id+".png",mc.getMainRenderTarget(),c->log(c.getString()));
    }
    static BlockHitResult hit(BlockPos pos){return new BlockHitResult(pos.getCenter(),Direction.UP,pos,false);}
    static void click(BlockPos pos) { l.getBlockState(pos).useWithoutItem(l,p,hit(pos)); }
    static void put(BlockPos pos,ItemStack stack) {
        p.setItemInHand(InteractionHand.MAIN_HAND,stack);
        l.getBlockState(pos).useItemOn(stack,l,p,InteractionHand.MAIN_HAND,hit(pos));
        p.setItemInHand(InteractionHand.MAIN_HAND,ItemStack.EMPTY);
    }
    static void pack(BlockPos pos,String id) {
        set(pos,state(id));
        jewel=new ItemStack(Items.DIAMOND_PICKAXE);
        jewel.setDamageValue(123);
        jewel.set(DataComponents.CUSTOM_NAME,Component.literal("Mittens"));
        put(pos,jewel.copy());
        click(pos);log("packed "+pos+" "+intact(pos));
    }
    static boolean intact(BlockPos at) {
        var be=l.getBlockEntity(at);
        return be!=null&&ItemStack.matches(jewel,be.components().getOrDefault(DataComponents.CONTAINER,ItemContainerContents.EMPTY).copyOne());
    }
    static void platform(BlockPos origin,boolean air) {
        int n=air?3:1;
        for(int x=-n;x<=n;x++)for(int z=-1;z<=1;z++){
            set(origin.offset(x,0,z),air?state("aeronautics:levitite"):Blocks.SPRUCE_PLANKS.defaultBlockState());
            if(air)set(origin.offset(x,-1,z),state("aeronautics:levitite"));
        }
        pack(origin.above(),"red_gift");
        set(origin.west().above(),state("brass_bell").setValue(FACING,Direction.UP));
        set(origin.east().above(),state("candy_cane").setValue(FACING,Direction.UP));
        if(air) {
            for(int x:new int[]{-3,3}) {
                for(int y=1;y<=2;y++)set(origin.offset(x,y,0),Blocks.SPRUCE_FENCE.defaultBlockState());
                set(origin.offset(x,3,0),Blocks.LANTERN.defaultBlockState());
            }
            set(origin.north().above(),state("simulated:physics_assembler"));
        }
        l.addFreshEntity(new SuperGlueEntity(l,AABB.encapsulatingFullBlocks(origin.offset(-n,air?-1:0,-1),origin.offset(n,air?3:1,1))));
    }
    static void fly() throws Exception {
        platform(ship,true);
        var helper=Class.forName("dev.simulated_team.simulated.util.SimAssemblyHelper");
        Object result=helper.getMethod("assembleFromSingleBlock",Level.class,BlockPos.class,BlockPos.class,boolean.class,boolean.class)
            .invoke(null,l,ship.north().above(),ship,true,true);
        flown=ship.offset((BlockPos)result.getClass().getMethod("offset").invoke(result));
        report("aeronautics",flown);
    }
    static void report(String id,BlockPos at) {
        log(id+" at="+at+" intact="+intact(at.above())+" gift="+l.getBlockState(at.above())+" bell="+l.getBlockState(at.west().above())+" cane="+l.getBlockState(at.east().above()));
    }
    static void workshop() {
        p.setGameMode(GameType.CREATIVE);p.getAbilities().flying=true;p.onUpdateAbilities();
        l.setDayTime(7500);
        l.getGameRules().getRule(GameRules.RULE_DAYLIGHT).set(false,l.getServer());
        for(int x=-6;x<=10;x++)for(int z=-2;z<5;z++){
            set(base.offset(x,-2,z),Blocks.SPRUCE_PLANKS.defaultBlockState());
            if(z==0||z==-1)set(base.offset(x,-1,z),Blocks.STRIPPED_SPRUCE_WOOD.defaultBlockState());
        }
        for(int x=-6;x<=10;x++)for(int y=-1;y<6;y++){
            var wall=base.offset(x,y,-2);
            set(wall,(x%5==2||y==3?Blocks.STRIPPED_DARK_OAK_LOG:Blocks.SPRUCE_PLANKS).defaultBlockState());
            if(y==3&&x%3==0)set(wall.south(),Blocks.SHROOMLIGHT.defaultBlockState());
        }
        for(int x=-5;x<=10;x++)set(base.offset(x,2,-1),Blocks.SPRUCE_LEAVES.defaultBlockState().setValue(PERSISTENT,true));
        set(machine,state("candy_puller").setValue(HORIZONTAL_AXIS,Direction.Axis.X));
        motor(machine.west(),Direction.EAST,16);
        set(machine.east(),AllBlocks.SHAFT.getDefaultState().setValue(AXIS,Direction.Axis.X));
        set(machine.east(2),state("candy_cane").setValue(FACING,Direction.UP));
        set(machine.west(2),state("cast_iron_stove").setValue(HORIZONTAL_FACING,Direction.SOUTH));
        set(machine.west(3),state("hot_chocolate").setValue(HORIZONTAL_FACING,Direction.SOUTH));
        set(machine.west(4),state("mug").setValue(HORIZONTAL_FACING,Direction.SOUTH));
        set(machine.east(3),state("lantern_theatre"));
        motor(machine.east(3).below(),Direction.UP,64);
        set(machine.east(4),state("snow_globe"));click(machine.east(4));
        for(int i=0;i<4;i++) {
            var a=machine.east(5+i);
            pack(a,new String[]{"red_gift","green_gift","blue_gift","gift_sack"}[i]);
            set(a.above().north(),state(new String[]{"glass_bauble","brass_bell","paper_star","candy_cane"}[i]).setValue(FACING,Direction.DOWN));
        }
        set(machine.east(9),state("green_gift"));
        set(machine.east(3).above().north(),state("wreath").setValue(FACING,Direction.SOUTH));
        set(machine.east(4).above().north(),state("spruce_sprig").setValue(FACING,Direction.SOUTH));
        for(int x:new int[]{-5,2})log("garland "+Festive.hang(l,block(x==-5?"warm_garland":"festive_garland"),
            machine.offset(x,2,-1),Direction.SOUTH,machine.offset(x+6,2,-1),Direction.SOUTH));
        for(int i=0;i<5;i++){
            set(belt.south(i),AllBlocks.BELT.getDefaultState().setValue(HORIZONTAL_FACING,Direction.SOUTH)
                .setValue(BeltBlock.SLOPE,BeltSlope.HORIZONTAL).setValue(BeltBlock.PART,i==0?BeltPart.START:i==4?BeltPart.END:BeltPart.MIDDLE));
        }
        BeltBlock.initBelt(l,belt);motor(belt.west(),Direction.EAST,32);
        set(auto,state("candy_puller").setValue(HORIZONTAL_AXIS,Direction.Axis.Z));
        motor(auto.north(),Direction.SOUTH,64);
        set(auto.west(),AllBlocks.ANDESITE_BELT_FUNNEL.getDefaultState().setValue(HORIZONTAL_FACING,Direction.WEST)
            .setValue(BeltFunnelBlock.SHAPE,BeltFunnelBlock.Shape.PULLING));
        set(pivot,AllBlocks.MECHANICAL_BEARING.getDefaultState().setValue(FACING,Direction.UP));
        platform(pivot.above(),false);
        scene(1.17,-.40,2.55f,162,17);
    }
    static void progress(BlockPos pos) {
        if(l.getBlockEntity(pos) instanceof Puller be)log("tick="+time+" "+pos+" rpm="+be.getSpeed()+" progress="+be.progress()+" slot="+l.getCapability(Capabilities.ItemHandler.BLOCK,pos,Direction.UP).getStackInSlot(0));
    }
    static void step(int t) throws Exception {
        switch(t) {
            case 5 -> workshop();
            case 7 -> {
                var contents=new String[]{"candy_mold","filled_candy_mold","caramel","striped_blank","wrapping_paper","ribbon"};
                for(int i=0;i<contents.length;i++){
                    var pos=base.offset(-4+i%3,1+i/3, -1);set(pos,Blocks.AIR.defaultBlockState());
                    var frame=new net.minecraft.world.entity.decoration.ItemFrame(l,pos,Direction.SOUTH);
                    frame.setItem(new ItemStack(BuiltInRegistries.ITEM.get(ResourceLocation.parse("winter_workshop:"+contents[i]))));
                    l.addFreshEntity(frame);
                }
            }
            case 10 -> {
                var h=base.west(4).north(8);
                set(h,state("candy_puller").setValue(HORIZONTAL_AXIS,Direction.Axis.X));
                set(h.west(),AllBlocks.HAND_CRANK.getDefaultState().setValue(FACING,Direction.WEST));
                put(h,new ItemStack(Candy.BLANK.get()));
                ((com.simibubi.create.content.kinetics.crank.HandCrankBlockEntity)l.getBlockEntity(h.west())).turn(false);
            }
            case 14 -> {
                put(machine,new ItemStack(Candy.BLANK.get()));
                var b=(BeltBlockEntity)l.getBlockEntity(belt);
                var item=new TransportedItemStack(new ItemStack(Candy.BLANK.get()));item.beltPosition=.5f;
                b.getInventory().addItem(item);b.notifyUpdate();
                log("belt="+b.getSpeed()+" facing="+b.getMovementFacing()+" funnel="+l.getBlockState(auto.west()));
                var bearing=(MechanicalBearingBlockEntity)l.getBlockEntity(pivot);
                bearing.assemble();
                log("bearing="+bearing.getMovedContraption().getContraption().getBlocks().size());
            }
            case 25 -> {
                ((MechanicalBearingBlockEntity)l.getBlockEntity(pivot)).disassemble();
                report("create",pivot.above());
            }
            case 36 -> { progress(machine);l.removeBlock(machine.west(),false);progress(auto); }
            case 41,56 -> {progress(machine);progress(base.west(4).north(8));}
            case 58 -> {motor(machine.west(),Direction.EAST,48);progress(auto);}
            case 83,99,117,180 -> {progress(machine);progress(auto);}
            case 118 -> scene(4.95,-.46,3.8,164,11);
            case 141 -> scene(-1.5,-.35,4.8,168,12);
            case 166 -> scene(7.55,-.34,6.8,176,4);
            case 195 -> scene(1.8,.15,13.5,180,3);
            case 210 -> {
                progress(machine);progress(auto);
                var h=l.getCapability(Capabilities.ItemHandler.BLOCK,auto,Direction.NORTH);
                log("output once="+h.extractItem(0,1,false)+" twice="+h.extractItem(0,1,false));
                h.insertItem(0,new ItemStack(Candy.BLANK.get()),false);
                if(net.neoforged.fml.ModList.get().isLoaded("aeronautics"))fly();
            }
            case 222 -> {
                l.destroyBlock(auto,true);
                log("break blanks="+l.getEntitiesOfClass(ItemEntity.class,new AABB(auto).inflate(.6)).stream().map(e->e.getItem().toString()).toList());
                scene(17,8,11,172,14);
            }
            case 254 -> {
                scene(1.17,-.40,2.55f,162,17);
            }
            case 280 -> {
                if(flown!=null)report("air later",flown);
                var h=l.getCapability(Capabilities.ItemHandler.BLOCK,machine,Direction.UP);
                h.extractItem(0,1,false);h.insertItem(0,new ItemStack(Candy.BLANK.get()),false);
            }
            case 281 -> scene(-2.5,.45,4.0,180,2);
            case 303 -> {l.removeBlock(machine.west(),false);progress(machine);scene(512,0,512,0,0);}
            case 384 -> {log("chunk unloaded="+!l.hasChunkAt(machine));scene(1.17,-.40,2.55f,162,17);}
            case 430 -> {progress(machine);log("after chunk gift intact="+intact(base.east(5)));}
        }
    }

    @SubscribeEvent public static void tick(ClientTickEvent.Post e) {
        Minecraft mc=Minecraft.getInstance();
        if(Pair.name!=null){Pair.tick(mc);return;}
        if(++age>2800) mc.stop();
        if(!launched&&mc.screen instanceof TitleScreen title&&mc.getOverlay()==null){
            launched=true;
            if(resume!=null)mc.createWorldOpenFlows().openWorld(resume,mc::stop);
            else mc.createWorldOpenFlows().createFreshLevel("Studio-"+System.currentTimeMillis(),new LevelSettings("Winter",GameType.CREATIVE,false,Difficulty.PEACEFUL,true,new GameRules(),WorldDataConfiguration.DEFAULT),new WorldOptions(808,false,false),WorldPresets::createNormalWorldDimensions,title);
        }
        var srv=mc.getSingleplayerServer();
        if(mc.player==null||mc.level==null||srv==null)return;
        mc.options.hideGui=true;
        mc.options.pauseOnLostFocus=false;
        mc.getToasts().clear();
        int t=++time;
        if(resume==null){
            if(t==3)srv.execute(()->{
                p=srv.getPlayerList().getPlayers().getFirst();l=p.serverLevel();
                p.setGameMode(GameType.CREATIVE);scene(1,1,3,179,25);
            });
            if(t<135)return;
        }
        final int at=resume==null?t-135:t;
        srv.execute(()->{
            p=srv.getPlayerList().getPlayers().getFirst();l=p.serverLevel();
            try{
                if(resume==null)step(at);
                else if(t==55){
                    progress(machine);
                    var pick = l.getBlockEntity(base.east(5)).components().get(DataComponents.CONTAINER).copyOne();
                    log("saved gift "+pick.getHoverName().getString()+" damage="+pick.getDamageValue());
                    scene(4.62,-.43,2.38,176,14);
                    click(base.east(5));click(base.east(5));
                    log("opened twice "+p.getInventory().items.stream().filter(s->!s.isEmpty()).toList());
                    var pos=base.east(6);
                    var label=new ItemStack(Items.PAPER);
                    label.set(DataComponents.CUSTOM_NAME,Component.literal("Holly"));
                    put(pos,label);
                    var loot=Block.getDrops(l.getBlockState(pos),l,pos,l.getBlockEntity(pos));
                    log("loot count="+loot.size()+" label="+loot.getFirst().getHoverName().getString()+" same="+ItemStack.matches(pick,loot.getFirst().get(DataComponents.CONTAINER).copyOne()));
                    click(base.east(4));
                    log("lamp rpm="+((Cozy.Drum)l.getBlockEntity(base.east(3))).getSpeed());
                    motor(machine.west(),Direction.EAST,-96);
                }else if(t==104){
                    progress(machine);
                    scene(-2.87,-.49,2.15,162,20);
                }else if(t==135){
                    scene(3.92,-.51,2.45,166,12);
                }else if(t==168){
                    scene(7.5,-.4,4.0,170,0);
                    var gift=base.east(5);
                    put(gift,new ItemStack(block("candy_cane")));
                }else if(t==205){
                    var steam=base.west(3);
                    click(steam);
                    log("picked up="+p.getMainHandItem());
                    p.setGameMode(GameType.SURVIVAL);
                    var drink=new ItemStack(block("hot_chocolate"));
                    log("drink result="+drink.finishUsingItem(l,p));
                    log("recipes="+l.getRecipeManager().getRecipes().stream().filter(r->r.id().getNamespace().equals("winter_workshop")).count());
                }
            }catch(Throwable ex){log("failure at "+t+" "+ex);ex.printStackTrace();}
        });
        if(resume!=null){
            if(t==82)shot(mc,"village");
            if(t==125)shot(mc,"mugs");
            if(t==160)shot(mc,"theatre");
            if(t==194)shot(mc,"wrapping");
            if(t==224)mc.stop();
            return;
        }
        switch(at){
            case 94,113 -> shot(mc,"puller"+at);
            case 136 -> shot(mc,"globe");
            case 162 -> shot(mc,"hearth");
            case 187 -> shot(mc,"presents");
            case 216 -> shot(mc,"panorama");
            case 249 -> shot(mc,"ship");
            case 300 -> shot(mc,"supplies");
            case 274 -> shot(mc,"finished");
            case 454 -> mc.stop();
        }
    }
}
