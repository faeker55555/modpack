package dev.texelrt.mc;

import dev.texelrt.TexelRtMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.neoforged.neoforge.common.ModConfigSpec;

import java.util.ArrayList;
import java.util.List;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleFunction;

/** In-game TexelRT options (F8, Video Settings button, or Mods > TexelRT > Config). Changes apply immediately. */
public final class TexelRtScreen extends Screen {
    private final Screen parent;

    public TexelRtScreen(Screen parent) {
        super(Component.translatable("texelrt.screen.title"));
        this.parent = parent;
    }

    private static RtController rt() { return TexelRtMod.controller(); }

    // s-0534: options are grouped in tabs (one flat grid of ~50 widgets did not fit the screen any more)
    private static final String[] TABS = {"Presets", "Lighting", "Materials", "Sky & air", "Water & mobs", "Performance"};
    private static final int GREEN = 0xFF76B900;
    private static int tab = 0;
    private final List<AbstractWidget> ws = new ArrayList<>();

    private void add(AbstractWidget w, String tip) {
        w.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.literal(tip)));
        ws.add(w);
    }
    private void toggle(ModConfigSpec.BooleanValue cfg, String label, String tip) {
        add(CycleButton.onOffBuilder(cfg.get()).create(0, 0, 100, 20, Component.literal(label), (b, v) -> cfg.set(v)), tip);
    }
    private void button(String label, String tip, Runnable r) { add(Button.builder(Component.literal(label), b -> r.run()).bounds(0, 0, 100, 20).build(), tip); }

    @Override
    protected void init() {
        ws.clear();
        int tw = Math.min(104, (width - 16) / TABS.length - 2), tx = (width - TABS.length * (tw + 2) + 2) / 2;
        for (int i = 0; i < TABS.length; i++) {
            final int k = i;
            Button t = Button.builder(Component.literal(TABS[i]), b -> { tab = k; rebuildWidgets(); }).bounds(tx + i * (tw + 2), 24, tw, 18).build();
            t.active = i != tab;
            addRenderableWidget(t);
        }
        switch (tab) {
            case 0 -> {
                add(CycleButton.onOffBuilder(rt().isEnabled()).create(0, 0, 100, 20, Component.literal("Path tracer"), (b, v) -> rt().setEnabled(v)), "Same as F9");
                toggle(RtConfig.HUD_SHOW, "Performance HUD", "Measured GPU time per pass on the game screen");
                for (int p = 0; p < RtPresets.NAMES.length; p++) { final int k = p; button("Preset: " + RtPresets.NAMES[p], RtPresets.describe(p), () -> applyPreset(k)); }
                add(dbl(RtConfig.EXPOSURE, 0.1, 4.0, 0.05, v -> String.format("Exposure: %.2f", v)), "Overall brightness (on top of eye adaptation)");
                button("Reset light cache", "Throw away all accumulated light and start fresh", () -> rt().resetCache());
            }
            case 1 -> {
                toggle(RtConfig.RADIANCE_CELLS, "Radiance cells", "Bounced light comes from a world-space table: cleaner, more bounces, fewer rays");
                add(intg(RtConfig.RECONSTRUCT, 0, 3, v -> "Reconstruction: " + (v == 0 ? "off" : v == 1 ? "fitted" : v == 2 ? "neural" : "latent")), "New texels borrow light from their neighbours until their own samples are good. Colour and texture are never blurred");
                toggle(RtConfig.RECONSTRUCT_ALWAYS, "Always-on filter", "Keep reconstruction on after texels converge");
                add(intg(RtConfig.BOUNCES, 1, 8, v -> "Bounces: " + v), "Longest light path. With radiance cells further bounces come for free");
                add(intg(RtConfig.PATHS_PER_TEXEL, 1, 16, v -> "Paths/texel: " + v), "Scales how much history a texel keeps");
                toggle(RtConfig.ADAPTIVE_ENABLED, "Adaptive sampling", "Noisy texels get more rays, finished ones none");
                add(intg(RtConfig.ADAPTIVE_MAX_PATHS, 1, 15, v -> "Burst paths: " + v), "Most paths one new texel may trace per frame");
                add(dbl(RtConfig.ADAPTIVE_TARGET, 0.02, 0.2, 0.01, v -> String.format("Noise target: %.0f%%", v * 100)), "Lower = cleaner and slower");
                add(intg(RtConfig.HISTORY, 1, 256, v -> "History: " + v), "Frames of light a texel remembers");
                add(dbl(RtConfig.EMISSION_SCALE, 0.0, 50.0, 1.0, v -> "Lamp strength: " + Math.round(v)), "Brightness of torches, lava, glowstone ...");
                toggle(RtConfig.HELD_LIGHT, "Light in hand", "A torch or lantern you carry lights the world, with shadows on the texel grid");
                toggle(RtConfig.MIS_ENABLED, "Direct lamp sampling", "Aim rays at lamps (multiple importance sampling)");
                toggle(RtConfig.REGIR, "ReGIR light grid", "World-space light reservoir grid with visibility learning");
                toggle(RtConfig.SPATIAL_REUSE, "Lamp sample reuse", "Reservoirs shared between texels; rarely worth its cost");
                toggle(RtConfig.SPECTRAL, "Spectral tracing", "Wavelengths instead of RGB. Turns radiance cells off");
            }
            case 2 -> {
                toggle(RtConfig.PBR_ENABLED, "Materials", "Metal, polish, relief: from labPBR resource packs and / or derived");
                toggle(RtConfig.AUTO_MATERIALS, "Auto materials", "Derive texel-exact materials for blocks no resource pack covers");
                toggle(RtConfig.PBR_REFLECTIONS, "Reflections", "Ray traced reflections on smooth surfaces");
                add(dbl(RtConfig.PBR_REFLECTION_STRENGTH, 0.0, 2.0, 0.05, v -> String.format("Reflection strength: %.2f", v)), "1 = physical");
                add(dbl(RtConfig.PBR_NORMAL_STRENGTH, 0.0, 2.0, 0.05, v -> String.format("Relief: %.2f", v)), "Strength of the normal maps");
                add(dbl(RtConfig.PBR_AO_STRENGTH, 0.0, 1.0, 0.05, v -> String.format("Cavity shading: %.2f", v)), "Ambient occlusion from the material maps");
                toggle(RtConfig.PBR_EMISSION, "Glow maps", "Only the flame of a torch glows, not its stick");
                toggle(RtConfig.PBR_SSS, "Translucency", "Leaves, plants and snow let light through");
                button("Reload materials", "Read the resource packs again", () -> rt().reloadPbr());
            }
            case 3 -> {
                toggle(RtConfig.PHYSICAL_SKY, "Physical sky", "Atmospheric scattering, square sun and moon, stars");
                toggle(RtConfig.CLOUDS, "Block clouds", "Traced clouds, also visible in reflections");
                toggle(RtConfig.AUTO_EXPOSURE, "Eye adaptation", "Dark places open up slowly, bright ones dim quickly");
                add(intg(RtConfig.TONE_MAP, 0, 1, v -> "Tone curve: " + (v == 0 ? "simple" : "filmic")), "How bright light is squeezed onto the screen");
                toggle(RtConfig.FOG_ENABLED, "Volumetric light", "Sun shafts and glowing air around lamps and lava");
                toggle(RtConfig.FOG_FROXELS, "Fast volumetrics", "One small grid per frame instead of marching every pixel");
                add(dbl(RtConfig.FOG_DENSITY, 0.0, 0.03, 0.001, v -> String.format("Air density: %.3f", v)), "Thicker air = stronger shafts, shorter view");
                toggle(RtConfig.WORLD_OVERLAY, "Particles & weather", "Flames, smoke, rain, snow, mining cracks, block outline and name tags in the traced world");
                toggle(RtConfig.WET_GROUND, "Wet ground", "Rain darkens the ground and fills puddles that mirror the world");
                add(dbl(RtConfig.FOG_CAVE_MULT, 0.0, 10.0, 0.5, v -> String.format("Cave density: x%.1f", v)), "Extra density under a roof");
            }
            case 4 -> {
                toggle(RtConfig.WATER_ENABLED, "Traced water", "Reflections, absorption and light shafts in water");
                toggle(RtConfig.WATER_VANILLA, "Vanilla water look", "On: Minecraft's own water texture. Off: clear physical water with waves and sun glint");
                toggle(RtConfig.WATER_REFRACTION, "Refraction", "Bend the view through the surface");
                add(dbl(RtConfig.WATER_REFLECTION, 0.0, 1.0, 0.05, v -> String.format("Water mirror: %.2f", v)), "1 = physical");
                add(dbl(RtConfig.WATER_DENSITY, 0.1, 4.0, 0.1, v -> String.format("Water murk: %.1f", v)), "How fast light dies under water");
                toggle(RtConfig.GLASS_ENABLED, "Traced glass", "Coloured filters and reflections on glass and ice");
                toggle(RtConfig.ICE_MIRROR, "Mirror ice", "Solid, specular-mapped ice (faster). Off: see-through refracting ice");
                toggle(RtConfig.SUN_FILTER, "Coloured sunlight", "Stained glass throws its own pixels onto the floor, deep water swallows the sun");
                toggle(RtConfig.CAUSTICS, "Caustics", "Soft moving light on everything under water");
                add(dbl(RtConfig.CAUSTIC_STRENGTH, 0.0, 1.0, 0.05, v -> String.format("Caustics: %.0f%%", v * 100)), "How strongly the light under water is bundled");
                add(dbl(RtConfig.SNOW_SPARKLE, 0.0, 2.0, 0.1, v -> v <= 0.0 ? "Snow sparkle: off" : String.format("Snow sparkle: %.1f", v)), "Texel-sized sun glints on snow");
                toggle(RtConfig.ENTITIES_ENABLED, "Traced mobs", "Mobs, players and items cast shadows and appear in mirrors");
                add(intg(RtConfig.ENTITY_RANGE, 8, 128, v -> "Mob range: " + v), "Blocks");
            }
            default -> {
                add(dbl(RtConfig.RESOLUTION_SCALE, 0.2, 1.0, 0.05, v -> "Resolution: " + Math.round(v * 100) + "%"), "Highest internal resolution relative to the window");
                toggle(RtConfig.DYNAMIC_RESOLUTION, "Auto resolution", "Lower the resolution before the frame rate drops");
                add(dbl(RtConfig.DYNAMIC_BUDGET_MS, 2.0, 33.0, 0.5, v -> String.format("Frame budget: %.1f ms", v)), "GPU time auto resolution aims for");
                toggle(RtConfig.UPSCALER, "Texel upscaler", "Sharp upscaling that never mixes two texels");
                toggle(RtConfig.PIPELINED, "Pipelined frames", "Game and tracer work at the same time");
                toggle(RtConfig.ZERO_COPY, "Zero-copy frames", "Finished frames stay in video memory on their way to the screen");
                toggle(RtConfig.FULL_OVERRIDE, "Full override", "Skip the vanilla world render completely");
                add(intg(RtConfig.RADIUS_CHUNKS, 2, 16, v -> "Traced radius: " + v + " ch"), "Full geometry around you");
                toggle(RtConfig.TERRAIN_LOD, "Far terrain", "Height-field terrain beyond the traced radius");
                add(intg(RtConfig.TERRAIN_LOD_CHUNKS, 16, 256, v -> "Far range: " + v + " ch"), "Chunks");
                toggle(RtConfig.LOD_ENABLED, "Texel LOD", "Light far faces on a coarser grid (the texture stays full)");
                add(intg(RtConfig.LOD_START, 4, 256, v -> "Texel LOD from: " + v + " blocks"), "First coarser level");
                add(intg(RtConfig.LOD_MAX_LEVEL, 1, 4, v -> "Texel LOD levels: " + v), "How many times the lighting grid may halve (4 = down to 1 texel per block)");
                add(dbl(RtConfig.LOD_BLEND, 0.0, 2.5, 0.1, v -> v < 0.05 ? "LOD blend: hard" : String.format("LOD blend: %.1f", v)), "Dithered transition between two LOD levels (and between far-terrain rings). 0 = hard rings");
                add(intg(RtConfig.TEXELS_PER_BLOCK, 1, 64, v -> "Texels/block: " + v), "16 = vanilla textures");
                add(intg(RtConfig.CACHE_SCALE_EXP, -5, 4, v -> {
                    long mb = RtConfig.cacheBytesFor(Math.max(16, Math.min(25, RtConfig.BASE_CACHE_BITS + v))) >> 20;
                    return "Light cache: " + mb + " MB";
                }), "Texels the renderer remembers");
                toggle(RtConfig.RENDER_IN_MENUS, "Trace in menus", "Keep tracing behind menus");
                button("Capture scene (F7)", "Save this view for the benchmark", () -> rt().captureScene());
            }
        }
        int cols = width >= 420 ? 2 : 1, rows = (ws.size() + cols - 1) / cols;
        if (rows * 22 > height - 110 && width >= 480) { cols = 3; rows = (ws.size() + 2) / 3; }
        int bw = Math.min(190, (width - 24) / cols - 6), x0 = (width - cols * (bw + 6) + 6) / 2, y0 = 52;
        for (int i = 0; i < ws.size(); i++) {
            AbstractWidget w = ws.get(i);
            w.setX(x0 + (i % cols) * (bw + 6));
            w.setY(y0 + (i / cols) * 22);
            w.setWidth(bw);
            addRenderableWidget(w);
        }
        addRenderableWidget(Button.builder(Component.literal("Done"), b -> onClose()).bounds(width / 2 - 60, height - 24, 120, 20).build());
    }

    private static String perfLine() {
        String[] h = rt().perfHud();
        return h == null || h.length == 0 || h[0] == null ? "" : h[0];
    }

    /** The traced world stays visible and keeps running behind the options (s-0537), so a change can be judged while the slider moves. */
    @Override
    public void renderBackground(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        if (minecraft == null || minecraft.level == null) super.renderBackground(g, mouseX, mouseY, partialTick);
        else g.fillGradient(0, 0, width, height, 0xA0101010, 0x38101010);
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        super.render(g, mouseX, mouseY, partialTick);
        g.drawCenteredString(font, title, width / 2, 9, 0xFFFFFF);
        g.fill(width / 2 - 60, 20, width / 2 + 60, 21, GREEN);
        int y = height - 24 - 2 * (font.lineHeight + 2) - 4;
        g.drawCenteredString(font, tab == 2 ? rt().pbrDescription() : rt().cacheDescription(), width / 2, y, 0xA0A0A0);
        g.drawCenteredString(font, tab == 5 ? rt().captureDescription() : perfLine(), width / 2, y + font.lineHeight + 2, 0xA0A0A0);
    }

    @Override
    public void onClose() {
        try {
            RtConfig.SPEC.save();
        } catch (Throwable t) {
            TexelRtMod.LOG.warn("TexelRT: could not save config: {}", t.toString());
        }
        if (minecraft != null) minecraft.setScreen(parent);
    }

    // ------------------------------------------------------------------ presets
    /** s-0533: quality tiers. Everything is applied live; the cache is dropped because the lighting was
     *  accumulated with the previous bounce / path / texel-grid settings. */
    private void applyPreset(int p) {
        RtPresets.apply(p);
        try {
            rt().resetCache();          // the cache holds light from the previous bounce / path settings
            RtConfig.SPEC.save();
        } catch (Throwable t) {
            TexelRtMod.LOG.warn("TexelRT: preset could not be saved: {}", t.toString());
        }
        var mc = Minecraft.getInstance();
        if (mc.player != null) mc.player.displayClientMessage(
            Component.literal("TexelRT preset: " + RtPresets.name(p) + " - " + RtPresets.describe(p) + " (light cache re-converging)"), true);
        mc.setScreen(new TexelRtScreen(parent));   // rebuild so every widget shows the value it now has
    }

    // ------------------------------------------------------------------ widgets
    private static AbstractWidget intg(ModConfigSpec.IntValue cfg, int min, int max, java.util.function.IntFunction<String> label) {
        return new Slider(min, max, 1.0, cfg.get(), v -> label.apply((int) Math.round(v)), v -> cfg.set((int) Math.round(v)));
    }

    private static AbstractWidget dbl(ModConfigSpec.DoubleValue cfg, double min, double max, double step, DoubleFunction<String> label) {
        return new Slider(min, max, step, cfg.get(), label, v -> cfg.set(Math.round(v / step) * step));
    }

    private static final class Slider extends AbstractSliderButton {
        private final double min, max, step;
        private final DoubleFunction<String> label;
        private final DoubleConsumer apply;

        Slider(double min, double max, double step, double cur, DoubleFunction<String> label, DoubleConsumer apply) {
            super(0, 0, 100, 20, Component.empty(), Mth.clamp((cur - min) / (max - min), 0.0, 1.0));
            this.min = min;
            this.max = max;
            this.step = step;
            this.label = label;
            this.apply = apply;
            updateMessage();
        }

        private double current() {
            double v = min + value * (max - min);
            v = Math.round(v / step) * step;
            return Mth.clamp(v, min, max);
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.literal(label.apply(current())));
        }

        @Override
        protected void applyValue() {
            apply.accept(current());
        }
    }
}
