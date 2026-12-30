package dev.winter.test;

import com.simibubi.create.AllBlocks;
import com.simibubi.create.content.kinetics.motor.CreativeMotorBlockEntity;
import net.minecraft.client.*;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.core.*;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.*;
import net.minecraft.world.*;
import net.minecraft.world.item.*;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.world.phys.*;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.bus.api.SubscribeEvent;
import static net.minecraft.world.level.block.state.properties.BlockStateProperties.*;

@EventBusSubscriber(modid="winter_test",value=net.neoforged.api.distmarker.Dist.CLIENT)
public class Flight {
    static boolean launched;
    static int time,age;
    static BlockPos deck,local;
    static ServerLevel l;
    static ServerPlayer p;
    static ItemStack cargo;
    static Object ship;
    static void log(String msg){com.mojang.logging.LogUtils.getLogger().info("AIR TEST "+msg);}
    static Block block(String id){return BuiltInRegistries.BLOCK.get(ResourceLocation.parse(id.contains(":")?id:"winter_workshop:"+id));}
    static void put(int x,int y,int z,Block b){l.setBlockAndUpdate(deck.offset(x,y,z),b.defaultBlockState());}
    static void build() throws Exception {
        for(int x=-4;x<=4;x++)for(int z=-1;z<=1;z++){
            if(x==4&&z!=0)continue;
            put(x,0,z,Blocks.SPRUCE_PLANKS);
            put(x,-1,z,block("aeronautics:levitite"));
            if(Math.abs(x)<4)put(x,-2,z,block("aeronautics:levitite"));
        }
        for(int x=-3;x<=3;x++)for(int z:new int[]{-2,2})
            put(x,-1,z,Math.abs(x)==3?Blocks.CUT_COPPER:Blocks.DARK_OAK_SLAB);
        for(int z:new int[]{-1,1}){
            put(-4,-1,z,AllBlocks.CREATIVE_MOTOR.get());
            BlockPos motor=deck.offset(-4,-1,z);
            l.setBlockAndUpdate(motor,AllBlocks.CREATIVE_MOTOR.getDefaultState().setValue(FACING,Direction.WEST));
            ((CreativeMotorBlockEntity)l.getBlockEntity(motor)).generatedSpeed.setValue(192);
            l.setBlockAndUpdate(motor.west(),block("aeronautics:andesite_propeller").defaultBlockState().setValue(FACING,Direction.WEST));
        }
        put(0,1,-1,block("simulated:physics_assembler"));
        put(2,1,-1,block("create:red_seat"));
        for(int x:new int[]{-3,3}){
            for(int y=1;y<4;y++)put(x,y,-1,Blocks.DARK_OAK_FENCE);
            put(x,4,-1,Blocks.LANTERN);
        }
        for(int x=-2;x<=2;x++)put(x,3,-1,(x%2==0?Blocks.RED_WOOL:Blocks.WHITE_WOOL));
        put(-3,1,1,Blocks.LANTERN);put(3,1,1,Blocks.LANTERN);
        put(-2,1,0,block("gift_sack"));
        put(0,1,0,block("red_gift"));
        put(2,1,0,block("blue_gift"));
        BlockPos present=deck.above();
        var hit=new BlockHitResult(present.getCenter(),Direction.UP,present,false);
        cargo=new ItemStack(Items.DIAMOND_AXE);
        cargo.setDamageValue(75);
        cargo.set(DataComponents.CUSTOM_NAME,Component.literal("Noël"));
        p.setItemInHand(InteractionHand.MAIN_HAND,cargo.copy());
        l.getBlockState(present).useItemOn(p.getMainHandItem(),l,p,InteractionHand.MAIN_HAND,hit);
        p.setItemInHand(InteractionHand.MAIN_HAND,ItemStack.EMPTY);
        l.getBlockState(present).useWithoutItem(l,p,hit);
        for(int i=-1;i<=1;i++){
            var ornament=block(new String[]{"glass_bauble","paper_star","brass_bell"}[i+1]);
            l.setBlockAndUpdate(deck.offset(i,2,-1),ornament.defaultBlockState().setValue(FACING,Direction.DOWN));
        }
        l.setBlockAndUpdate(deck.offset(1,1,0),block("candy_cane").defaultBlockState().setValue(FACING,Direction.UP));
        l.setBlockAndUpdate(deck.offset(-1,1,0),block("brass_bell").defaultBlockState().setValue(FACING,Direction.UP));
        l.addFreshEntity(new com.simibubi.create.content.contraptions.glue.SuperGlueEntity(l,AABB.encapsulatingFullBlocks(deck.offset(-5,-2,-2),deck.offset(4,4,2))));
        var helper=Class.forName("dev.simulated_team.simulated.util.SimAssemblyHelper");
        Object result=helper.getMethod("assembleFromSingleBlock",Level.class,BlockPos.class,BlockPos.class,boolean.class,boolean.class)
            .invoke(null,l,deck.north().above(),deck,true,true);
        local=deck.offset((BlockPos)result.getClass().getMethod("offset").invoke(result));
        ship=result.getClass().getMethod("subLevel").invoke(result);
        log("assembled "+local);
    }
    static void observe(int t) throws Exception {
        Object pose=ship.getClass().getMethod("logicalPose").invoke(ship);
        Vec3 here=(Vec3)pose.getClass().getMethod("transformPosition",Vec3.class).invoke(pose,local.getCenter());
        var prop=l.getBlockEntity(local.offset(-5,-1,1));
        var contents=l.getBlockEntity(local.above()).components().getOrDefault(DataComponents.CONTAINER,ItemContainerContents.EMPTY).copyOne();
        log("tick="+t+" deck="+here+" same="+ItemStack.matches(cargo,contents)+" bell="+l.getBlockState(local.above().west())+" cane="+l.getBlockState(local.above().east())+" star="+l.getBlockState(local.above(2).north())+" thrust="+prop.getClass().getMethod("getThrust").invoke(prop));
        if(t==103||t==168)p.teleportTo(l,here.x-5.8,here.y+2.55,here.z+10.7,-151,17);
        if(t==138)p.teleportTo(l,here.x-.68,here.y+.38,here.z+4.85,-172,10);
    }
    @SubscribeEvent public static void tick(ClientTickEvent.Post e) {
        Minecraft mc=Minecraft.getInstance();
        if(++age>2000)mc.stop();
        if(!launched&&mc.screen instanceof TitleScreen title&&mc.getOverlay()==null){
            launched=true;
            mc.createWorldOpenFlows().createFreshLevel("Flight-"+System.currentTimeMillis(),new LevelSettings("Sky",GameType.CREATIVE,false,Difficulty.PEACEFUL,true,new GameRules(),WorldDataConfiguration.DEFAULT),new WorldOptions(808,false,false),WorldPresets::createNormalWorldDimensions,title);
        }
        var srv=mc.getSingleplayerServer();
        if(mc.player==null||mc.level==null||srv==null)return;
        mc.options.hideGui=time<200;mc.options.pauseOnLostFocus=false;mc.getToasts().clear();
        int t=++time;
        if(t<200)srv.execute(()->{
            p=srv.getPlayerList().getPlayers().getFirst();l=p.serverLevel();
            try{
                if(t==10){
                    deck=p.blockPosition().above(31);
                    p.getAbilities().flying=true;p.onUpdateAbilities();
                    p.teleportTo(l,deck.getX()-5,deck.getY()+3,deck.getZ()+11,-152,14);
                }
                if(t==70)build();
                if(t==75||t==103||t==138||t==168||t==198)observe(t);
            }catch(Exception ex){log(ex.toString());ex.printStackTrace();}
        });
        if(t==203)mc.setScreen(net.createmod.ponder.foundation.ui.PonderUI.of(WorkshopBench.id("candy_puller")));
        if(t==240&&mc.screen instanceof net.createmod.ponder.foundation.ui.PonderUI ui)ui.seekToTime(278);
        if(t==121||t==150||t==184||t==258)Screenshot.grab(mc.gameDirectory,"test-"+t+".png",mc.getMainRenderTarget(),c->log(c.getString()));
        if(t==279)mc.stop();
    }
}
