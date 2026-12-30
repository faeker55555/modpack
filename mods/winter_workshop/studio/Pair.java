package dev.winter;

import net.minecraft.client.*;
import net.minecraft.client.gui.screens.*;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.core.*;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.*;
import net.minecraft.world.item.*;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import static dev.winter.Visit.*;

final class Pair {
    static final String name=System.getProperty("winter.pair");
    static final boolean host="Cedar".equals(name);
    static int shared;
    static final String address="127.0.0.1:36572";
    static final BlockPos present=new BlockPos(0,185,0);
    static void tick(Minecraft mc) {
        mc.options.pauseOnLostFocus=false;
        if(++age>2500) {mc.stop();return;}
        if(!launched&&mc.screen instanceof TitleScreen title&&mc.getOverlay()==null){
            launched=true;
            if(host)mc.createWorldOpenFlows().createFreshLevel("Pair-"+System.currentTimeMillis(),new LevelSettings("Pair",GameType.SURVIVAL,false,Difficulty.PEACEFUL,true,new GameRules(),WorldDataConfiguration.DEFAULT),new WorldOptions(808,false,false),WorldPresets::createNormalWorldDimensions,title);
            else ConnectScreen.startConnecting(new JoinMultiplayerScreen(title),mc,ServerAddress.parseString(address),new ServerData("Co-op",address,ServerData.Type.LAN),false,null);
        }
        if(!host&&mc.screen instanceof DisconnectedScreen){log("guest disconnected");mc.stop();return;}
        if(mc.player==null||mc.level==null)return;
        int n=++time;
        if(!host){
            if(n==68||n==83){
                if(n==83)mc.player.getInventory().selected=2;
                log("guest use holding "+mc.player.getMainHandItem()+" "+mc.level.getBlockState(present));
                mc.gameMode.useItemOn(mc.player,InteractionHand.MAIN_HAND,hit(present));
            }
            if(n==105){
                var tools=mc.player.getInventory().items.stream().filter(s->s.is(Items.DIAMOND_PICKAXE)).toList();
                log("guest received="+tools.size());
                for(var s:tools)log("remote name="+s.getHoverName().getString()+" damage="+s.getDamageValue());
            }
            if(n==132)mc.stop();
            return;
        }
        var srv=mc.getSingleplayerServer();
        srv.execute(()->{
            p=srv.getPlayerList().getPlayers().getFirst();l=p.serverLevel();
            if(n==24){
                for(int x=-4;x<=4;x++)for(int z=-4;z<=4;z++)set(present.offset(x,-1,z),Blocks.SPRUCE_PLANKS.defaultBlockState());
                p.teleportTo(l,.5,185,-2,0,23);
                pack(present,"red_gift");
                var label=new ItemStack(Items.PAPER);
                label.set(DataComponents.CUSTOM_NAME,Component.literal("For Holly"));
                put(present,label);
                try{
                    srv.setUsesAuthentication(false);
                    srv.getConnection().startTcpServerListener(java.net.InetAddress.getByName("127.0.0.1"),36572);
                    log("loopback ready");
                }catch(Exception e){throw new RuntimeException(e);}
            }
            if(srv.getPlayerCount()>1){
                var visitor=srv.getPlayerList().getPlayers().get(1);
                if(++shared==4)visitor.teleportTo(l,.5,185,2.7,180,25);
                if(shared==79||shared==100)log("server count="+visitor.getInventory().items.stream().filter(s->ItemStack.matches(s,jewel)).count()+" gift still filled="+intact(present));
            }else if(shared>0)mc.execute(mc::stop);
        });
    }
}
