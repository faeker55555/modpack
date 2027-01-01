package dev.texelrt.mc;

import dev.texelrt.TexelRtMod;
import dev.texelrt.vk.FrameParams;
import java.lang.reflect.Method;
import net.neoforged.fml.ModList;

/** s-0686: reads the frost field of the optional faek_frost mod, by reflection so neither mod needs the other. */
final class FrostCompat {
    private static boolean looked;
    private static Method data, version, far, ships;

    static void fill(FrameParams p, double camX, double camY, double camZ, float partial) {
        try {
            if (!looked) {
                looked = true;
                if (ModList.get() == null || !ModList.get().isLoaded("faek_frost")) return;
                Class<?> api = Class.forName("dev.faekpack.frost.client.FrostApi");
                version = api.getMethod("version");
                far = api.getMethod("farFrost");
                data = api.getMethod("data");
                ships = api.getMethod("ships", double.class, double.class, double.class, float.class);
                TexelRtMod.LOG.info("TexelRT: faek_frost found, drawing its frost");
            }
            if (data == null) return;
            p.frost = (int[]) data.invoke(null);
            p.frostVersion = (int) version.invoke(null);
            p.frostFar = (float) far.invoke(null);
            p.frostShips = (int[]) ships.invoke(null, camX, camY, camZ, partial);
        } catch (ReflectiveOperationException e) {
            TexelRtMod.LOG.warn("TexelRT: faek_frost API unavailable: {}", e.toString());
            data = null;
        }
    }
}
