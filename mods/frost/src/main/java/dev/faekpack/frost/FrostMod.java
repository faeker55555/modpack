package dev.faekpack.frost;

import dev.faekpack.frost.client.FrostClient;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.common.NeoForge;

@Mod(FrostMod.ID)
public final class FrostMod {
    public static final String ID = "faek_frost";

    public FrostMod(IEventBus modBus, ModContainer container) {
        // STARTUP: readable before the first world generates
        container.registerConfig(ModConfig.Type.STARTUP, WorldSnow.SPEC);
        NeoForge.EVENT_BUS.addListener(WorldSnow::tick);
        if (FMLEnvironment.dist == Dist.CLIENT) FrostClient.init(modBus);
    }
}
