package dev.faekpack.frost.client;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.brigadier.arguments.FloatArgumentType;
import dev.faekpack.frost.FrostMod;
import dev.faekpack.frost.Temperature;
import java.io.IOException;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RegisterGuiLayersEvent;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;
import net.neoforged.neoforge.common.NeoForge;

public final class FrostClient {
    private FrostClient() {}

    private static boolean hud = true;

    public static void init(IEventBus modBus) {
        modBus.addListener(FrostClient::shaders);
        modBus.addListener(FrostClient::gui);
        NeoForge.EVENT_BUS.addListener(FrostClient::tick);
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.RenderFrameEvent.Pre e) -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.level != null) FrostField.frame(mc.level.isRaining(), mc.isPaused());
        });
        NeoForge.EVENT_BUS.addListener(FrostClient::commands);
        NeoForge.EVENT_BUS.addListener(FrostOverlay::render);
    }

    private static void shaders(RegisterShadersEvent event) {
        try {
            event.registerShader(new ShaderInstance(event.getResourceProvider(),
                    ResourceLocation.fromNamespaceAndPath(FrostMod.ID, "frost"), DefaultVertexFormat.BLOCK),
                s -> FrostOverlay.shader = s);
        } catch (IOException e) {
            throw new IllegalStateException("faek_frost: overlay shader failed to load", e);
        }
    }

    private static void tick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null || mc.isPaused()) return;
        long t0 = System.nanoTime();
        FrostField.tick(mc.level, mc.player.getBlockX(), mc.player.getBlockZ());
        FrostShips.tick(mc.level, mc.player.getX(), mc.player.getY(), mc.player.getZ());
        FrostPerf.tick(System.nanoTime() - t0);
    }

    private static void gui(RegisterGuiLayersEvent event) {
        event.registerAboveAll(ResourceLocation.fromNamespaceAndPath(FrostMod.ID, "temperature"), (g, delta) -> {
            Minecraft mc = Minecraft.getInstance();
            if (!hud || mc.options.hideGui || mc.level == null || mc.player == null) return;
            float t = Temperature.felt(mc.level, mc.player.blockPosition());
            int colour = t < -8 ? 0xFF8FCBFF : t < 1 ? 0xFFD6ECFF : 0xFFFFC27A;
            g.drawString(mc.font, String.format(Locale.ROOT, "%+.0f °C", t), 6, g.guiHeight() - 14, colour, true);
        });
    }

    /** /frost temp | set 0..1 | auto | hud */
    private static void commands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("frost")
            .then(Commands.literal("temp").executes(c -> {
                Minecraft mc = Minecraft.getInstance();
                float t = Temperature.felt(mc.level, mc.player.blockPosition());
                c.getSource().sendSuccess(() -> Component.literal(String.format(Locale.ROOT,
                    "%.1f °C, frost settles at %.0f%%", t, Temperature.frostFor(t) * 100)), false);
                return 1;
            }))
            .then(Commands.literal("set").then(Commands.argument("amount", FloatArgumentType.floatArg(0f, 1f)).executes(c -> {
                FrostField.forced = FloatArgumentType.getFloat(c, "amount");
                return 1;
            })))
            .then(Commands.literal("auto").executes(c -> { FrostField.forced = -1f; return 1; }))
            .then(Commands.literal("hud").executes(c -> { hud = !hud; return 1; })));
    }
}
