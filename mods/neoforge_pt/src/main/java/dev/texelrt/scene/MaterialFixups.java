package dev.texelrt.scene;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/**
 * s-0641: corrections applied to the finished specular atlas, whatever painted it (resource pack or AutoPbr).
 * Some packs (SPBR Legacy) ship _s.png with F0 = 0 for snow and ice. That removed the snow marker (no glitter)
 * and left opaque ice without a head-on reflection.
 */
public final class MaterialFixups {
    /** F0 byte that marks snow; pass_resolve.comp SNOW_F0_BYTE. */
    public static final int SNOW_F0 = 7;
    /** Lowest F0 of ice: the standard dielectric value used for unmapped sprites (10/255, about 0.04). */
    public static final int ICE_MIN_F0 = 10;

    /** {@code spec}: labPBR _s atlas, RGBA8 (G = F0). Returns the number of sprites touched. */
    public static int apply(ByteBuffer spec, int w, int h, List<AutoPbr.Sprite> sprites) {
        ByteBuffer b = spec.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int touched = 0;
        for (AutoPbr.Sprite s : sprites) {
            if (s.x() < 0 || s.y() < 0 || s.x() + s.w() > w || s.y() + s.h() > h) continue;
            String name = "_" + s.name().substring(s.name().lastIndexOf('/') + 1) + "_";
            boolean snow = name.contains("_snow_"), ice = name.contains("_ice_");
            if (!snow && !ice) continue;
            for (int y = s.y(); y < s.y() + s.h(); y++) {
                for (int x = s.x(); x < s.x() + s.w(); x++) {
                    int at = (y * w + x) * 4;
                    int px = b.getInt(at), f0 = px >>> 8 & 255;
                    if (f0 > 229) continue;                 // metal ids of a custom pack stay
                    int to = ice ? Math.max(f0, ICE_MIN_F0) : SNOW_F0;
                    b.putInt(at, px & 0xFFFF00FF | to << 8);
                }
            }
            touched++;
        }
        return touched;
    }

    private MaterialFixups() {}
}
