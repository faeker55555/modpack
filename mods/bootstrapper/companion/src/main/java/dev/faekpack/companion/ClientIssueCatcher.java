package dev.faekpack.companion;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.lwjgl.glfw.GLFW;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public final class ClientIssueCatcher {
    private final IssueCatcherConfig config = IssueCatcherConfig.load();
    private final MediaCapturer capturer = new MediaCapturer();

    private final KeyMapping issueKey = new KeyMapping(
        "key.faekpack.issue_catcher", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F6, "key.categories.faekpack");
    private final KeyMapping recordKey = new KeyMapping(
        "key.faekpack.issue_record", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F12, "key.categories.faekpack");

    public void register(IEventBus modBus) {
        modBus.addListener(this::registerKeys);
        NeoForge.EVENT_BUS.addListener(this::onRegisterCommands);
        NeoForge.EVENT_BUS.addListener(this::onClientTick);
        NeoForge.EVENT_BUS.addListener(this::onRenderGui);
        NeoForge.EVENT_BUS.addListener(this::onScreenInit);
    }

    private void onScreenInit(ScreenEvent.Init.Post e) {
        if (e.getScreen() instanceof PauseScreen screen) {
            e.addListener(Button.builder(Component.literal("Report Issue..."), b -> Minecraft.getInstance().setScreen(new IssueCatcherScreen(screen, this, null)))
                .bounds(6, 6, 92, 20).build());
        }
    }

    public IssueCatcherConfig config() {
        return config;
    }

    public MediaCapturer capturer() {
        return capturer;
    }

    private void registerKeys(RegisterKeyMappingsEvent e) {
        e.register(issueKey);
        e.register(recordKey);
    }

    private void onClientTick(ClientTickEvent.Post e) {
        Minecraft mc = Minecraft.getInstance();
        while (issueKey.consumeClick()) {
            if (mc.screen instanceof IssueCatcherScreen) mc.setScreen(null);
            else captureAndOpen(mc.screen);
        }
        while (recordKey.consumeClick()) {
            toggleRecording();
        }
    }

    private void onRenderGui(RenderGuiEvent.Post e) {
        Minecraft mc = Minecraft.getInstance();
        capturer.onRenderFrame(mc);
        if (capturer.isRecording()) {
            GuiGraphics g = e.getGuiGraphics();
            int sec = capturer.elapsedSec();
            int max = capturer.maxDurationSec();
            String label = String.format("● REC %02d:%02d / %02d:%02d [F12 stop]", sec / 60, sec % 60, max / 60, max % 60);
            int tw = mc.font.width(label);
            int x = mc.getWindow().getGuiScaledWidth() - tw - 12;
            int y = 6;
            g.fill(x - 4, y - 2, x + tw + 4, y + mc.font.lineHeight + 2, 0xB0200000);
            int dotCol = ((System.currentTimeMillis() / 400) & 1) == 0 ? 0xFFFF3333 : 0xFF991111;
            g.drawString(mc.font, label, x, y, dotCol, true);
        }
    }

    public void captureAndOpen(Screen parent) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.screen != null) mc.setScreen(null);
        capturer.queueScreenshot(path -> mc.execute(() -> mc.setScreen(new IssueCatcherScreen(parent, this, path))));
    }

    public void toggleRecording() {
        Minecraft mc = Minecraft.getInstance();
        if (capturer.isRecording()) {
            say("Stopping MP4 recording...");
            capturer.stopRecording();
            return;
        }
        String err = capturer.startRecording(
            mc,
            config,
            mp4 -> {
                say("Recorded MP4: " + mp4.getFileName());
                mc.setScreen(new IssueCatcherScreen(null, this, mp4));
            },
            msg -> say("MP4 error: " + msg)
        );
        if (err != null) {
            say(err);
        } else {
            say("Recording MP4 (" + config.fps + " fps, max " + config.maxDurationSec + "s). Press F12 to stop.");
        }
    }

    private void onRegisterCommands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(
            Commands.literal("faekpack")
                .then(Commands.literal("status").executes(ctx -> {
                    Path report = IssueCatcherConfig.baseDir().resolve("last-sync.json");
                    if (!Files.exists(report)) {
                        ctx.getSource().sendSuccess(() -> Component.literal("[FaekPack] No sync report found yet."), false);
                        return 1;
                    }
                    try {
                        String txt = Files.readString(report).replaceAll("\\s+", " ");
                        ctx.getSource().sendSuccess(() -> Component.literal("[FaekPack] " + txt), false);
                    } catch (Exception ex) {
                        ctx.getSource().sendFailure(Component.literal("[FaekPack] Failed to read status: " + ex.getMessage()));
                    }
                    return 1;
                }))
                .then(Commands.literal("profile")
                    .then(Commands.argument("name", StringArgumentType.word()).executes(ctx -> {
                        String nextProfile = StringArgumentType.getString(ctx, "name");
                        Path cfg = net.neoforged.fml.loading.FMLPaths.GAMEDIR.get().resolve("config").resolve("faekpack-bootstrap.json");
                        try {
                            if (Files.exists(cfg)) {
                                String raw = Files.readString(cfg);
                                String updated = raw.replaceAll("\"profile\"\\s*:\\s*\"[^\"]*\"", "\"profile\": \"" + nextProfile + "\"");
                                Files.writeString(cfg, updated);
                                ctx.getSource().sendSuccess(() -> Component.literal(
                                    "[FaekPack] Profile set to '" + nextProfile + "'. Restart Minecraft to sync."), false);
                            } else {
                                ctx.getSource().sendFailure(Component.literal("[FaekPack] Config not found at " + cfg));
                            }
                        } catch (Exception ex) {
                            ctx.getSource().sendFailure(Component.literal("[FaekPack] Error: " + ex.getMessage()));
                        }
                        return 1;
                    })))
                .then(Commands.literal("issue")
                    .executes(ctx -> {
                        Minecraft mc = Minecraft.getInstance();
                        mc.execute(() -> mc.setScreen(new IssueCatcherScreen(null, this, null)));
                        return 1;
                    })
                    .then(Commands.literal("shot").executes(ctx -> {
                        Minecraft.getInstance().execute(() -> captureAndOpen(null));
                        return 1;
                    }))
                    .then(Commands.literal("rec").executes(ctx -> {
                        Minecraft.getInstance().execute(this::toggleRecording);
                        return 1;
                    }))
                    .then(Commands.literal("auth-gh").executes(ctx -> {
                        String src = IssueCatcherConfig.tokenSource();
                        if (src != null) {
                            ctx.getSource().sendSuccess(() -> Component.literal("[FaekPack] GitHub auth ready: " + src), false);
                        } else {
                            ctx.getSource().sendFailure(Component.literal("[FaekPack] No GitHub token found. Run `gh auth login` or `/faekpack issue auth <token>`."));
                        }
                        return 1;
                    }))
                    .then(Commands.literal("auth")
                        .then(Commands.argument("token", StringArgumentType.greedyString()).executes(ctx -> {
                            String tok = StringArgumentType.getString(ctx, "token").trim();
                            try {
                                IssueCatcherConfig.saveToken(tok);
                                ctx.getSource().sendSuccess(() -> Component.literal("[FaekPack] GitHub token saved privately."), false);
                            } catch (Exception ex) {
                                ctx.getSource().sendFailure(Component.literal("[FaekPack] Failed to save token: " + ex.getMessage()));
                            }
                            return 1;
                        }))))
        );
    }

    private static void say(String msg) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) mc.player.displayClientMessage(Component.literal("[FaekPack] " + msg), false);
    }
}
