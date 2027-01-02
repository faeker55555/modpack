package dev.texelrt;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.logging.LogUtils;
import dev.texelrt.mc.FlywheelCompat;
import dev.texelrt.mc.RtConfig;
import dev.texelrt.mc.RtController;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.network.chat.Component;
import dev.texelrt.mc.TexelRtScreen;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;

/** TexelRT client entry point. F9 toggles the path tracer, F10 cycles debug views, F7 captures the scene for the benchmark, F6 records a temporal capture, F8 options. */
@Mod(value = TexelRtMod.MODID, dist = Dist.CLIENT)
public final class TexelRtMod {
    public static final String MODID = "texelrt";
    public static final Logger LOG = LogUtils.getLogger();

    private static RtController instance;
    private final RtController controller = new RtController();
    private final KeyMapping toggleKey = new KeyMapping("key.texelrt.toggle", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F9, "key.categories.texelrt");
    private final KeyMapping debugKey = new KeyMapping("key.texelrt.debug", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F10, "key.categories.texelrt");
    private final KeyMapping optionsKey = new KeyMapping("key.texelrt.options", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F8, "key.categories.texelrt");
    private final KeyMapping resetCacheKey = new KeyMapping("key.texelrt.reset_cache", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_UNKNOWN, "key.categories.texelrt");
    private final KeyMapping captureKey = new KeyMapping("key.texelrt.capture", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F7, "key.categories.texelrt");
    private final KeyMapping recordKey = new KeyMapping("key.texelrt.record_sequence", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F4, "key.categories.texelrt");

    public TexelRtMod(IEventBus modBus, ModContainer container) {
        instance = controller;
        FlywheelCompat.registerBackend();       // s-0449: native Flywheel capture backend (before Flywheel freezes its registries)
        container.registerConfig(ModConfig.Type.CLIENT, RtConfig.SPEC);
        container.registerExtensionPoint(IConfigScreenFactory.class, (c, parent) -> new TexelRtScreen(parent));
        NeoForge.EVENT_BUS.addListener(this::onScreenInit);
        modBus.addListener(this::registerKeys);
        modBus.addListener(this::registerReload);
        NeoForge.EVENT_BUS.addListener(this::onClientTick);
        NeoForge.EVENT_BUS.addListener(this::onRenderLevel);
        NeoForge.EVENT_BUS.addListener(this::onRenderHud);
        NeoForge.EVENT_BUS.addListener(this::onLogout);
        Runtime.getRuntime().addShutdownHook(new Thread(controller::shutdown, "texelrt-shutdown"));
    }

    private void registerKeys(RegisterKeyMappingsEvent e) {
        e.register(toggleKey);
        e.register(debugKey);
        e.register(optionsKey);
        e.register(resetCacheKey);
        e.register(captureKey);
        e.register(recordKey);
    }

    /** Adds a TexelRT shortcut to the vanilla Video Settings screen. */
    private void onScreenInit(ScreenEvent.Init.Post e) {
        if (e.getScreen() instanceof VideoSettingsScreen screen) {
            e.addListener(Button.builder(Component.literal("TexelRT..."), b -> Minecraft.getInstance().setScreen(new TexelRtScreen(screen)))
                .bounds(6, 6, 80, 20).build());
        }
    }

    public static RtController controller() { return instance; }

    private void registerReload(RegisterClientReloadListenersEvent e) {
        e.registerReloadListener((ResourceManagerReloadListener) rm -> controller.onResourcesReloaded());
    }

    private void onClientTick(ClientTickEvent.Post e) {
        while (toggleKey.consumeClick()) controller.toggle();
        while (debugKey.consumeClick()) controller.cycleDebug();
        while (resetCacheKey.consumeClick()) controller.resetCache();
        while (captureKey.consumeClick()) controller.captureScene();
        while (recordKey.consumeClick()) controller.toggleRecording(600);
        while (optionsKey.consumeClick()) Minecraft.getInstance().setScreen(new TexelRtScreen(Minecraft.getInstance().screen));
        controller.prewarm();                  // s-0534: device + shaders start in the background as soon as the title screen is up
        controller.onClientTick();
        dev.texelrt.mc.AutoTest.tick();
    }

    private void onRenderLevel(RenderLevelStageEvent e) {
        if (e.getStage() != RenderLevelStageEvent.Stage.AFTER_LEVEL) return;
        controller.onRenderLevel(e.getCamera(), e.getPartialTick().getGameTimeDeltaPartialTick(false), e.getProjectionMatrix(), e.getModelViewMatrix());
    }

    /** s-0533: measured performance overlay, so 'does it run smoothly' is a number on screen and not a guess. */
    private void onRenderHud(RenderGuiEvent.Post e) {
        if (!RtConfig.HUD_SHOW.get()) return;
        RtController c = controller;
        if (c == null || !c.isEnabled()) return;
        String[] lines = c.perfHud();
        if (lines == null) return;
        var g = e.getGuiGraphics();
        var font = Minecraft.getInstance().font;
        int y = 4;
        for (String line : lines) {
            if (line == null) continue;
            g.drawString(font, line, 4, y, 0xFFE0A0, true);
            y += font.lineHeight + 1;
        }
    }

    private void onLogout(ClientPlayerNetworkEvent.LoggingOut e) {
        controller.reset();
    }
}
