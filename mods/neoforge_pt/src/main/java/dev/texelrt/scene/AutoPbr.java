package dev.texelrt.scene;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Material maps for blocks that have none (s-0534). Vanilla textures carry colour only, so without a labPBR resource pack everything is matte. This derives
 * labPBR 1.3 data from the texture itself, one value per TEXEL (no filtering, no higher resolution): the sprite's name says what it is made of (metal, gem, glass,
 * polished stone, wood, leaves, lamp ...), its brightness gives relief, cavities and the wear of the polish. Pure Java, no Minecraft types: the harness uses it too.
 *
 * Output layout = atlas layout. normal: rg = tangent normal (OpenGL, +Y up), b = ambient occlusion, a = height.
 * spec: r = smoothness, g = F0 (0..229) or metal id (230 iron, 231 gold, 234 copper, 255 = colour is the F0), b = 65..255 subsurface, a = emission (255 = none).
 */
public final class AutoPbr {
    public record Sprite(String name, int x, int y, int w, int h) {}

    /** base smoothness, smoothness swing with brightness, F0 / metal byte, subsurface 0..1, relief strength, texel selection (ALL, GREY = grey texels only, VIVID = coloured texels only) */
    private record Mat(float smooth, float swing, int f0, float sss, float relief, int sel, Mat rest) {}
    private static final int ALL = 0, GREY = 1, VIVID = 2;
    private static Mat m(double s, double sw, int f0, double sss, double r) { return new Mat((float) s, (float) sw, f0, (float) sss, (float) r, ALL, null); }
    private static final Mat STONE = m(0.18, 0.10, 10, 0, 1.0), ROUGH = m(0.06, 0.05, 8, 0, 1.1), WOOD = m(0.30, 0.12, 10, 0, 0.7), BARK = m(0.10, 0.06, 10, 0, 1.3),
        LEAF = m(0.32, 0.10, 10, 0.55, 0.9), PLANT = m(0.25, 0.08, 10, 0.60, 0.5), CLOTH = m(0.02, 0.02, 9, 0.10, 0.8), POLISHED = m(0.66, 0.12, 12, 0, 0.45),
        GEM = m(0.84, 0.10, 20, 0, 0.6), GLASS = m(0.95, 0.0, 11, 0, 0.0), ICE = m(0.86, 0.08, 6, 0.35, 0.3), IRON = m(0.74, 0.12, 230, 0, 0.5),
        GOLD = m(0.82, 0.10, 231, 0, 0.5), COPPER = m(0.72, 0.12, 234, 0, 0.5), DEFAULT = m(0.14, 0.08, 10, 0, 0.9);
    private static Mat part(Mat on, int sel, Mat rest) { return new Mat(on.smooth, on.swing, on.f0, on.sss, on.relief, sel, rest); }

    private static boolean has(String n, String... ks) { for (String k : ks) if (n.contains(k)) return true; return false; }

    private static Mat classify(String full) {
        String n = full.substring(full.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        if (has(n, "water", "lava", "fire", "portal", "destroy_stage", "particle", "debug")) return null;
        if (n.endsWith("_ore") || n.contains("_ore_")) {
            if (has(n, "gold")) return part(m(0.72, 0.1, 231, 0, 0.8), VIVID, STONE);
            if (has(n, "copper")) return part(m(0.62, 0.1, 234, 0, 0.8), VIVID, STONE);
            if (has(n, "iron")) return part(m(0.60, 0.1, 230, 0, 0.8), VIVID, STONE);
            return part(GEM, VIVID, STONE);
        }
        if (has(n, "glass", "beacon")) return GLASS;
        if (n.contains("ice") && !has(n, "dice", "lice")) return ICE;
        if (has(n, "gold_block", "bell_")) return GOLD;
        if (has(n, "raw_gold")) return m(0.38, 0.12, 231, 0, 1.2);
        if (has(n, "raw_iron")) return m(0.32, 0.12, 230, 0, 1.2);
        if (has(n, "raw_copper")) return m(0.34, 0.12, 234, 0, 1.2);
        if (has(n, "oxidized", "weathered") && has(n, "copper", "lightning")) return m(0.34, 0.10, 14, 0, 0.6);     // patina is not metallic any more
        if (has(n, "copper", "lightning_rod")) return COPPER;
        if (has(n, "netherite_block", "heavy_core")) return m(0.62, 0.12, 255, 0, 0.6);
        if (has(n, "iron_block", "iron_door", "iron_trapdoor", "iron_bars", "chain")) return IRON;
        if (has(n, "anvil", "hopper", "cauldron", "rail", "lantern", "piston_side", "piston_bottom", "blast_furnace", "stonecutter", "minecart", "smithing_table_top", "tripwire"))
            return part(m(0.62, 0.12, 230, 0, 0.7), GREY, WOOD);
        if (has(n, "diamond_block", "emerald_block", "amethyst", "redstone_block", "lapis_block", "sea_lantern", "prismarine_crystals")) return GEM;
        if (has(n, "obsidian")) return m(0.80, 0.14, 12, 0, 0.7);
        if (has(n, "polished", "quartz", "smooth_", "chiseled", "glazed", "purpur", "dark_prismarine", "lodestone", "_tiles", "end_portal_frame", "enchanting", "bookshelf_top")) return POLISHED;
        if (has(n, "prismarine")) return m(0.50, 0.14, 11, 0, 0.9);
        if (n.endsWith("concrete")) return m(0.42, 0.04, 10, 0, 0.3);
        if (has(n, "slime", "honey_block")) return m(0.82, 0.05, 10, 0.70, 0.3);
        if (has(n, "leaves", "azalea", "vine", "moss")) return LEAF;
        if (has(n, "grass_block_top", "grass_block_side", "podzol", "mycelium")) return m(0.10, 0.06, 9, 0.22, 1.0);
        if (has(n, "short_grass", "tall_grass", "fern", "flower", "tulip", "poppy", "dandelion", "orchid", "allium", "daisy", "bluet", "lily", "rose", "lilac", "peony", "sapling",
            "wheat", "carrots", "potatoes", "beetroots", "crop", "kelp", "seagrass", "sugar_cane", "cactus", "bamboo_stalk", "bamboo_large", "bamboo_small", "roots", "sprouts", "fungus", "mushroom", "petals", "propagule", "berry")) return PLANT;
        if (has(n, "wool", "carpet", "bed_", "banner")) return CLOTH;
        if (has(n, "snow")) return m(0.34, 0.10, 7, 0.40, 0.6);     // s-0544: F0 byte 7 = snow marker, pass_resolve adds the texel glitter (SNOW_F0_BYTE)
        if (has(n, "sand", "gravel", "dirt", "clay", "mud", "soul_soil", "path", "farmland", "powder", "netherrack", "sponge", "hay", "root")) return ROUGH;
        if (has(n, "planks", "crafting_table", "barrel", "chest", "door", "trapdoor", "bookshelf", "lectern", "loom", "composter", "note_block", "jukebox", "ladder", "scaffolding", "bee", "stripped")) return WOOD;
        if (has(n, "_log", "_stem", "_wood", "hyphae")) return BARK;
        if (has(n, "sculk")) return m(0.46, 0.20, 12, 0, 0.8);
        return has(n, "stone", "cobble", "andesite", "diorite", "granite", "deepslate", "tuff", "basalt", "blackstone", "bricks", "calcite", "dripstone", "furnace", "bedrock", "terracotta", "end_stone") ? STONE : DEFAULT;
    }

    /** Lamps: threshold below which a texel of the sprite does not glow (a torch glows at its flame, not at the stick). &lt; 0: not a light source. */
    private static float glow(String full) {
        String n = full.substring(full.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        if (has(n, "lava", "fire_", "portal", "glowstone", "shroomlight", "froglight")) return 0.10f;
        if (n.equals("lantern") || n.equals("soul_lantern") || has(n, "torch", "sea_lantern", "redstone_lamp_on", "jack_o_lantern", "campfire", "end_rod", "beacon", "conduit")) return n.contains("off") ? -1f : 0.55f;
        if (has(n, "front_on", "_lit", "respawn_anchor_top", "crying_obsidian", "magma", "glow_lichen", "glow_berries", "candle_lit", "ominous")) return 0.50f;
        return -1f;
    }

    public final ByteBuffer normal, spec;
    /** Names of sprites that got an emission map (the mesher then lets only those texels emit). */
    public final Set<String> emissive = new HashSet<>();
    public int painted;

    /** {@code normal} / {@code spec} may be existing maps (resource pack); sprites listed in {@code skipNormal} / {@code skipSpec} keep them. Null = start from defaults. */
    public AutoPbr(ByteBuffer rgba, int w, int h, List<Sprite> sprites, ByteBuffer normal, ByteBuffer spec, Set<String> skipNormal, Set<String> skipSpec) {
        this.normal = normal != null ? normal : fill(w * h, 0xFFFF8080);
        this.spec = spec != null ? spec : fill(w * h, 0xFF000A00);
        this.normal.order(ByteOrder.LITTLE_ENDIAN);
        this.spec.order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer src = rgba.duplicate().order(ByteOrder.LITTLE_ENDIAN).clear();
        for (Sprite s : sprites) {
            if (s.x < 0 || s.y < 0 || s.x + s.w > w || s.y + s.h > h || s.w < 1 || s.h < 1) continue;
            boolean n = skipNormal == null || !skipNormal.contains(s.name), p = skipSpec == null || !skipSpec.contains(s.name);
            if (n || p) paint(src, w, s, n, p);
        }
    }

    private static ByteBuffer fill(int n, int v) {
        ByteBuffer b = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < n; i++) b.putInt(i * 4, v);
        return b;
    }

    private void paint(ByteBuffer src, int W, Sprite s, boolean doN, boolean doS) {
        Mat mat = classify(s.name);
        float thr = glow(s.name);
        if (mat == null && thr < 0) return;
        if (mat == null) mat = DEFAULT;
        int n = s.w * s.h;
        float[] lum = new float[n], sat = new float[n];
        boolean[] op = new boolean[n];
        float mean = 0, lo = 1, hi = 0;
        int cnt = 0;
        for (int i = 0; i < n; i++) {
            int px = src.getInt(((s.y + i / s.w) * W + s.x + i % s.w) * 4);
            float r = (px & 255) / 255f, g = (px >> 8 & 255) / 255f, b = (px >> 16 & 255) / 255f;
            lum[i] = 0.30f * r + 0.59f * g + 0.11f * b;
            float mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
            sat[i] = mx <= 0.02f ? 0 : (mx - mn) / mx;
            op[i] = (px >>> 24) > 25;
            if (op[i]) { mean += lum[i]; lo = Math.min(lo, lum[i]); hi = Math.max(hi, lum[i]); cnt++; }
        }
        if (cnt == 0) return;
        mean /= cnt;
        float span = Math.max(0.06f, (hi - lo) * 0.5f);
        boolean any = false;
        for (int y = 0; y < s.h; y++) for (int x = 0; x < s.w; x++) {
            int i = y * s.w + x;
            if (!op[i]) continue;
            Mat m = mat;
            if (m.sel == GREY && sat[i] > 0.22f) m = m.rest;
            else if (m.sel == VIVID && !(sat[i] > 0.20f || lum[i] > mean + 0.22f)) m = m.rest;
            int at = ((s.y + y) * W + s.x + x) * 4;
            float c = Math.max(-1f, Math.min(1f, (lum[i] - mean) / span));
            if (doN) {
                float hl = at(lum, op, s, x - 1, y, lum[i]), hr = at(lum, op, s, x + 1, y, lum[i]), hu = at(lum, op, s, x, y - 1, lum[i]), hd = at(lum, op, s, x, y + 1, lum[i]);
                float k = m.relief * 1.15f, nx = (hl - hr) * k, ny = (hd - hu) * k, l = (float) Math.sqrt(nx * nx + ny * ny + 1);
                float loc = (hl + hr + hu + hd) * 0.25f, ao = 1f - Math.max(0f, Math.min(0.45f, (loc - lum[i]) * 2.2f * m.relief));
                normal.putInt(at, b8(nx / l * 0.5f + 0.5f) | b8(ny / l * 0.5f + 0.5f) << 8 | b8(ao) << 16 | Math.max(1, b8(0.5f + 0.5f * c)) << 24);
            }
            if (doS) {
                int em = 255;
                if (thr >= 0) {
                    float e = (lum[i] / Math.max(hi, 0.05f) - thr) / (1f - thr);
                    em = e <= 0 ? 0 : Math.max(1, Math.min(254, Math.round(254 * (float) Math.pow(Math.min(1f, e), 0.8))));
                    if (em > 0) any = true;
                }
                float sm = Math.max(0f, Math.min(0.97f, m.smooth + m.swing * c));
                spec.putInt(at, b8(sm) | m.f0 << 8 | (m.sss > 0 ? 65 + Math.round(190 * m.sss) : 0) << 16 | em << 24);
            }
        }
        if (any && doS) emissive.add(s.name);
        painted++;
    }

    private static float at(float[] l, boolean[] op, Sprite s, int x, int y, float own) {       // textures tile: wrap around the sprite
        int i = Math.floorMod(y, s.h) * s.w + Math.floorMod(x, s.w);
        return op[i] ? l[i] : own;
    }
    private static int b8(float v) { return Math.max(0, Math.min(255, Math.round(v * 255f))); }

    // ------------------------------------------------------------------ harness helper
    /** Finds vanilla block textures inside an atlas picture by comparing pixels (captures do not store sprite names). {@code files} = png name -> RGBA ints (ABGR), square, first frame. */
    public static List<Sprite> locate(ByteBuffer atlas, int w, int h, java.util.Map<String, int[]> files) {
        java.util.Map<Integer, List<String>> byHash = new java.util.HashMap<>();
        for (var e : files.entrySet()) byHash.computeIfAbsent(java.util.Arrays.hashCode(e.getValue()), k -> new ArrayList<>()).add(e.getKey());
        ByteBuffer src = atlas.duplicate().order(ByteOrder.LITTLE_ENDIAN).clear();
        List<Sprite> out = new ArrayList<>();
        int[] t = new int[256];
        for (int y = 0; y + 16 <= h; y += 16) for (int x = 0; x + 16 <= w; x += 16) {
            for (int i = 0; i < 256; i++) { int px = src.getInt(((y + i / 16) * w + x + i % 16) * 4); t[i] = (px >>> 24) == 0 ? 0 : px; }
            List<String> c = byHash.get(java.util.Arrays.hashCode(t));
            if (c != null) out.add(new Sprite(c.get(0), x, y, 16, 16));
        }
        return out;
    }
}
