package dev.faekpack.companion;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Mod(FaekPackCompanionMod.MOD_ID)
public final class FaekPackCompanionMod {
    public static final String MOD_ID = "faekpack";
    private static final Logger LOG = LoggerFactory.getLogger("FaekPack");

    public FaekPackCompanionMod(IEventBus modBus) {
        if (FMLEnvironment.dist.isClient()) {
            new ClientIssueCatcher().register(modBus);
        }
        LOG.info("[FaekPack] Companion mod initialized.");
    }
}
