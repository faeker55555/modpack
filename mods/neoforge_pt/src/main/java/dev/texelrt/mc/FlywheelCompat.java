package dev.texelrt.mc;

import dev.texelrt.TexelRtMod;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Flywheel (bundled with Create 6) draws kinetic blocks (shafts, cogs, belts, contraptions, ...) by GPU instancing, which bypasses vanilla
 * block entity renderers and therefore EntityCapture. While the path tracer is on the Flywheel backend is switched in memory only (the config
 * file of the user is never written) and the level renderer is reloaded:
 * <ul>
 * <li><b>native</b> (default, {@code flywheelNative}): TexelRT's own backend {@code texelrt:capture} ({@link FlywheelCapture}). Flywheel and all
 *     its visuals keep running, the instances are traced directly (also in Sable sub-levels).</li>
 * <li>fallback {@code flywheelOff}: Flywheel's "off" backend, Create falls back to its block entity / entity renderers.</li>
 * </ul>
 * The previous backend is restored when the tracer is switched off. Flywheel is reached reflectively here: no Flywheel on the classpath = no-op.
 */
public final class FlywheelCompat {
    private static boolean tried, ok;
    private static Object backendValue;       // ModConfigSpec.ConfigValue<String> of flywheel-client.toml
    private static Method get, set;
    private static String saved;               // backend of the user while we override it
    private static volatile boolean nativeOn;  // our capture backend was selected

    private FlywheelCompat() {}

    private static synchronized boolean init() {
        if (tried && ok) return true;
        try {
            Class<?> cfg = Class.forName("dev.engine_room.flywheel.impl.NeoForgeFlwConfig", false, FlywheelCompat.class.getClassLoader());
            Object inst = cfg.getField("INSTANCE").get(null);
            Object client = cfg.getField("client").get(inst);
            Field f = client.getClass().getField("backend");
            backendValue = f.get(client);
            get = backendValue.getClass().getMethod("get");
            set = backendValue.getClass().getMethod("set", Object.class);
            ok = true;
            tried = true;
        } catch (Throwable t) {
            ok = false;        // config not loaded yet: retry on the next call
        }
        return ok;
    }

    public static boolean available() { return init(); }

    /** Called from the mod constructor: registers the native capture backend in Flywheel's registry (no-op without Flywheel). */
    public static void registerBackend() {
        try {
            Class.forName("dev.engine_room.flywheel.api.backend.Backend", false, FlywheelCompat.class.getClassLoader());
        } catch (Throwable t) {
            return;
        }
        try {
            FlywheelCapture.register();       // harmless when unused; the config is not loaded yet at mod construction
        } catch (Throwable t) {
            TexelRtMod.LOG.warn("TexelRT: Flywheel capture backend registration failed: {}", t.toString());
        }
    }

    private static boolean nativeRegistered() {
        try {
            return RtConfig.FLYWHEEL_NATIVE.get() && FlywheelCapture.registered();
        } catch (Throwable t) {
            return false;
        }
    }

    /** True while Flywheel runs on the capture backend for this level (EntityCapture then asks it for instances). */
    public static boolean nativeActive(Object level) {
        if (!nativeOn) return false;
        try {
            return FlywheelCapture.engineActive(level);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void captureNative(CaptureSink sink, Minecraft mc, ClientLevel level, Camera camera, float partial, double range) {
        try {
            FlywheelCapture.capture(sink, mc, level, camera, partial, range);
        } catch (Throwable t) {
            TexelRtMod.LOG.warn("TexelRT: Flywheel capture failed: {}", t.toString());
        }
    }

    public static void cracks(ClientLevel level, net.minecraft.core.BlockPos bp, com.mojang.blaze3d.vertex.VertexConsumer out, float dx, float dy, float dz) {
        try {
            FlywheelCapture.cracks(level, bp, out, dx, dy, dz);
        } catch (Throwable t) {
            TexelRtMod.LOG.warn("TexelRT: Flywheel cracks failed: {}", t.toString());
        }
    }

    public static String stats() {
        try {
            return FlywheelCapture.stats();
        } catch (Throwable t) {
            return "";
        }
    }

    public static boolean skipVanilla(BlockEntity be) { return FlywheelCapture.skipVanilla(be); }

    public static boolean skipVanilla(Entity e) { return FlywheelCapture.skipVanilla(e); }

    /** @param rtOn the path tracer is active: true = switch Flywheel to the capture backend (or off), false = restore the user setting. */
    public static void apply(boolean rtOn) {
        if (!init()) return;
        try {
            String cur = (String) get.invoke(backendValue);
            String target = null;
            if (rtOn) {
                if (nativeRegistered()) target = FlywheelCapture.ID.toString();
                else if (RtConfig.FLYWHEEL_OFF.get()) target = "flywheel:off";
            }
            if (target != null) {
                if (target.equals(cur)) {
                    nativeOn = target.startsWith("texelrt:");
                    return;
                }
                if (saved == null) saved = cur;
                set.invoke(backendValue, target);
                nativeOn = target.startsWith("texelrt:");
            } else {
                nativeOn = false;
                if (saved == null || saved.equals(cur)) { saved = null; return; }
                set.invoke(backendValue, saved);
                saved = null;
            }
            Minecraft mc = Minecraft.getInstance();
            mc.execute(() -> { if (mc.levelRenderer != null) mc.levelRenderer.allChanged(); });   // Flywheel re-chooses its backend there
            TexelRtMod.LOG.info("TexelRT: Flywheel backend {} -> {}", cur, target != null ? target : "restored");
        } catch (Throwable t) {
            TexelRtMod.LOG.warn("TexelRT: Flywheel compat failed: {}", t.toString());
        }
    }
}
