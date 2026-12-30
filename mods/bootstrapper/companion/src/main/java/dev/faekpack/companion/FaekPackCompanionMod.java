package dev.faekpack.companion;

import com.mojang.brigadier.arguments.StringArgumentType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Mod(FaekPackCompanionMod.MOD_ID)
public final class FaekPackCompanionMod {
    public static final String MOD_ID = "faekpack";
    private static final Logger LOG = LoggerFactory.getLogger("FaekPack");

    public FaekPackCompanionMod(IEventBus modBus) {
        if (FMLEnvironment.dist.isClient()) {
            NeoForge.EVENT_BUS.addListener(this::onRegisterClientCommands);
        }
        LOG.info("[FaekPack] Companion mod initialized.");
    }

    private void onRegisterClientCommands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(
            Commands.literal("faekpack")
                .then(Commands.literal("status").executes(ctx -> {
                    Path report = FMLPaths.GAMEDIR.get().resolve(".faekpack").resolve("last-sync.json");
                    if (!Files.exists(report)) {
                        ctx.getSource().sendSuccess(() -> Component.literal("[FaekPack] No sync report found yet."), false);
                        return 1;
                    }
                    try {
                        String txt = Files.readString(report, StandardCharsets.UTF_8).replaceAll("\\s+", " ");
                        ctx.getSource().sendSuccess(() -> Component.literal("[FaekPack] " + txt), false);
                    } catch (Exception e) {
                        ctx.getSource().sendFailure(Component.literal("[FaekPack] Failed to read status: " + e.getMessage()));
                    }
                    return 1;
                }))
                .then(Commands.literal("profile")
                    .then(Commands.argument("name", StringArgumentType.word()).executes(ctx -> {
                        String nextProfile = StringArgumentType.getString(ctx, "name");
                        Path cfg = FMLPaths.GAMEDIR.get().resolve("config").resolve("faekpack-bootstrap.json");
                        try {
                            if (Files.exists(cfg)) {
                                String raw = Files.readString(cfg, StandardCharsets.UTF_8);
                                String updated = raw.replaceAll("\"profile\"\\s*:\\s*\"[^\"]*\"", "\"profile\": \"" + nextProfile + "\"");
                                Files.writeString(cfg, updated, StandardCharsets.UTF_8);
                                ctx.getSource().sendSuccess(() -> Component.literal(
                                    "[FaekPack] Profile set to '" + nextProfile + "'. Restart Minecraft to sync."), false);
                            } else {
                                ctx.getSource().sendFailure(Component.literal("[FaekPack] Config not found at " + cfg));
                            }
                        } catch (Exception e) {
                            ctx.getSource().sendFailure(Component.literal("[FaekPack] Error: " + e.getMessage()));
                        }
                        return 1;
                    })))
        );
    }
}
