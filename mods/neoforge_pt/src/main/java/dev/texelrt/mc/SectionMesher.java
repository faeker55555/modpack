package dev.texelrt.mc;

import dev.texelrt.geom.GeometryService;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.neoforged.neoforge.common.Tags;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.neoforged.neoforge.client.model.data.ModelData;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/**
 * Extracts the REAL geometry of a 16^3 section: the baked block-model quads (stairs, slabs, torches,
 * fences... exactly what the vanilla chunk mesher sees), face-culled against neighbours, with biome tint,
 * atlas UVs and block light emission. Output is a triangle list in the 32-byte vertex layout shared with
 * the Rust helper and the GPU shaders. Runs on the client thread (world access).
 */
public final class SectionMesher {
    public record Result(ByteBuffer verts, int vertexCount, int hash) {}

    private static final Direction[] DIRS = Direction.values();

    private ByteBuffer buf = ByteBuffer.allocateDirect(1 << 20).order(ByteOrder.LITTLE_ENDIAN);
    private final RandomSource random = RandomSource.create();
    private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
    private final BlockPos.MutableBlockPos rel = new BlockPos.MutableBlockPos();
    private final BlockPos.MutableBlockPos wq = new BlockPos.MutableBlockPos();
    private final BlockPos.MutableBlockPos wa = new BlockPos.MutableBlockPos();
    private float wu0, wv0, wu1, wv1;
    private float lu0, lv0, lu1, lv1;       // lava_still sprite
    private float cu0, cv0, cu1, cv1;       // sprite of the fluid being emitted
    private int wAnim, lAnim;               // animation ids of water_still / lava_still (s-0368), 0 = static
    private net.minecraft.tags.TagKey<net.minecraft.world.level.material.Fluid> fluidTag = FluidTags.WATER;

    /** @return null when the chunk is not loaded, an empty result when the section holds no geometry */
    public Result mesh(ClientLevel level, int sx, int sy, int sz) {
        if (sy < level.getMinSection() || sy >= level.getMaxSection()) return new Result(null, 0, 0);
        LevelChunk chunk = level.getChunkSource().getChunkNow(sx, sz);
        if (chunk == null) return null;
        LevelChunkSection section = chunk.getSection(chunk.getSectionIndexFromSectionY(sy));
        if (section.hasOnlyAir()) return new Result(null, 0, 0);
        Result r = meshView(level, section.getStates(), sx, sy, sz);
        if (r.vertexCount() == 0) return r;
        ByteBuffer copy = ByteBuffer.allocateDirect(r.verts().remaining()).order(ByteOrder.LITTLE_ENDIAN);
        copy.put(r.verts()).flip();
        return new Result(copy, r.vertexCount(), r.hash());
    }

    /** The same from any view of the world (s-0535: AsyncMesher.Snapshot on a worker thread). The vertices are only valid until this mesher is used again. */
    Result meshView(BlockAndTintGetter level, PalettedContainer<BlockState> section, int sx, int sy, int sz) {
        Minecraft mc = Minecraft.getInstance();
        BlockRenderDispatcher brd = mc.getBlockRenderer();
        buf.clear();
        iceMirror = RtConfig.ICE_MIRROR.get();
        TextureAtlasSprite ws = mc.getTextureAtlas(TextureAtlas.LOCATION_BLOCKS).apply(ResourceLocation.withDefaultNamespace("block/water_still"));
        wu0 = ws.getU0();
        wv0 = ws.getV0();
        wu1 = ws.getU1();
        wv1 = ws.getV1();
        TextureAtlasSprite ls = mc.getTextureAtlas(TextureAtlas.LOCATION_BLOCKS).apply(ResourceLocation.withDefaultNamespace("block/lava_still"));
        lu0 = ls.getU0();
        lv0 = ls.getV0();
        lu1 = ls.getU1();
        lv1 = ls.getV1();
        wAnim = AnimTextures.idOf(ws.contents().name());
        lAnim = AnimTextures.idOf(ls.contents().name());
        int verts = 0;
        int ox = sx << 4, oy = sy << 4, oz = sz << 4;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    BlockState st = section.get(x, y, z);
                    if (st.isAir()) continue;
                    pos.set(ox + x, oy + y, oz + z);
                    FluidState fs = st.getFluidState();
                    if (!fs.isEmpty() && fs.is(FluidTags.WATER)) {
                        fluidTag = FluidTags.WATER;
                        verts += emitWater(level, x, y, z, fs);
                    } else if (!fs.isEmpty() && fs.is(FluidTags.LAVA)) {
                        fluidTag = FluidTags.LAVA;      // lava: opaque, emission 15, regular rays see it
                        verts += emitWater(level, x, y, z, fs);
                    } else if (!fs.isEmpty()) {          // s-0688: any other fluid (Create honey and chocolate, ...): opaque surface
                        verts += emitModFluid(level, x, y, z, fs);
                    }
                    for (BlockState part : SnowCompat.parts(level, pos, st)) {
                    st = part;
                    if (st.getRenderShape() != RenderShape.MODEL) continue;
                    BakedModel model = brd.getBlockModel(st);
                    // s-0686: models like Snow Real Magic's build their quads from block entity data
                    ModelData data = model.getModelData(level, pos, st, level.getModelData(pos));
                    random.setSeed(st.getSeed(pos));
                    // one pass per render layer of the model, as vanilla does: composite models answer only for a named layer
                    // Snow! Real Magic's variants answer EVERY render type with all of their quads: asking each one stacked copies on one
                    // another, one of them flagged as glass (black holes, grey tops on snowy slabs and stairs). Ask once, as cutout.
                    for (RenderType rt : SnowCompat.isVariant(st) ? java.util.List.of(RenderType.cutoutMipped()) : model.getRenderTypes(st, random, data)) {
                    // s-0704 (#25): a tank's light belongs to the fluid inside, not to its walls (HeldLight.fillTanks lights the room)
                    int info = HeldLight.isTank(st) ? 0 : st.getLightEmission(level, pos) & 15;
                    // s-0538: vanilla draws all of these layers with back-face culling and its models are made for it: a plant is two crossed planes with a front and a back
                    // quad on EXACTLY the same spot and mirrored textures. Without the flag a ray hits either one by chance and a texel turns into pixel noise.
                    // s-0641: mirror ice is meshed as opaque geometry: specular path, no any-hit, no refraction walk
                    boolean solidIce = iceMirror && st.is(BlockTags.ICE);
                    if (rt != RenderType.solid() && !solidIce) info |= GeometryService.INFO_CUTOUT
                            | (st.getBlock() instanceof net.minecraft.world.level.block.LeavesBlock ? 0 : GeometryService.INFO_ONESIDED);   // s-0666 (#11): leaves show their back faces
                    if (rt == RenderType.translucent() && !solidIce) {
                        info |= GeometryService.INFO_GLASS;
                        if (st.is(BlockTags.ICE)) info |= GeometryService.INFO_ICE;
                    } else if (isGlass(st)) {
                        info |= GeometryService.INFO_GLASS | GeometryService.INFO_CLEAR;       // s-0565: clear glass is cut out in vanilla, but it is still glass
                    }
                    // s-0703 (#22): grass blocks and snow-covered variants are drawn cutout, but light must not treat them like a leaf
                    if ((info & GeometryService.INFO_CUTOUT) != 0 && hasBody(level, pos, st)) info |= GeometryService.INFO_BODY;
                    if (st.getBlock() instanceof LeavesBlock) info |= GeometryService.INFO_LEAVES;
                    if (st.is(BlockTags.ICE)) info |= GeometryService.INFO_ICEBLOCK;
                    long seed = st.getSeed(pos);
                    boolean leaf = st.getBlock() instanceof LeavesBlock;
                    for (int di = -1; di < DIRS.length; di++) {
                        Direction d = di < 0 ? null : DIRS[di];
                        if (d != null && !Block.shouldRenderFace(st, level, pos, d, rel.setWithOffset(pos, d))) continue;
                        // s-0373: leaf clusters are merged into one shell. A face between two leaf blocks is dropped on BOTH sides (s-0369 kept
                        // one, s-0372 kept it two-sided), so a ray through a transparent texel of the outer layer no longer sees the leaf layers
                        // behind it; only faces towards non-leaf neighbours (air, logs, glass, ...) are emitted. Works across section borders
                        // because the neighbour is read from the level, not the section.
                        if (leaf && d != null && level.getBlockState(rel).getBlock() instanceof LeavesBlock) continue;
                        random.setSeed(seed);
                        int faceInfo = info;
                        List<BakedQuad> quads = model.getQuads(st, d, random, data, rt);
                        for (int qi = 0; qi < quads.size(); qi++) {
                            BakedQuad q = quads.get(qi);
                            int tint = 0xFFFFFFFF;
                            if (q.isTinted()) {
                                int c = mc.getBlockColors().getColor(st, level, pos, q.getTintIndex());
                                if (c != -1) tint = 0xFF000000 | c;
                            }
                            // Layered models (grass block: dirt side + tinted overlay, ...) put several quads on exactly the
                            // same plane. Ray tracing has no draw order, and the geometry helper drops triangles with identical
                            // corners, so each later coincident layer is lifted by a hair along its normal: it wins the hit,
                            // its alpha test lets the ray fall through to the layer below where it is transparent.
                            int layer = 0;
                            for (int pj = 0; pj < qi; pj++) {
                                if (samePositions(quads.get(pj).getVertices(), q.getVertices())) layer++;
                            }
                            // Snow! Real Magic's own quads lie exactly on the block inside (a step's top); vanilla's draw order hides it
                            float lift = (layer + (SnowCompat.isVariant(st) ? 1 : 0)) * LAYER_LIFT;
                            Direction qd = q.getDirection();
                            TextureAtlasSprite qs = q.getSprite();
                            int anim = qs == null ? 0 : AnimTextures.idOf(qs.contents().name());
                            // s-0375: a block light level lights the whole quad only when its sprite has no emission map
                            int quadInfo = faceInfo;
                            if ((faceInfo & 15) != 0 && qs != null && PbrTextures.hasEmissionMap(qs.contents().name())) quadInfo |= GeometryService.INFO_EMAP;
                            verts += emitQuad(q.getVertices(), x, y, z, tint, quadInfo, anim,
                                lift * qd.getStepX(), lift * qd.getStepY(), lift * qd.getStepZ());
                        }
                    }
                    }
                    }
                }
            }
        }
        if (verts == 0) return new Result(null, 0, 0);
        ByteBuffer out = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        out.flip();
        int h = 1;
        for (int i = 0; i + 4 <= out.limit(); i += 4) h = h * 31 + out.getInt(i);
        return new Result(out, verts, h);
    }


    private static boolean hasBody(BlockAndTintGetter level, BlockPos p, BlockState st) {
        Block b = st.getBlock();
        return st.isSolidRender(level, p) || b instanceof SlabBlock || b instanceof StairBlock || b instanceof SnowLayerBlock;
    }

    // ------------------------------------------------------------------ water
    private boolean isWater(BlockAndTintGetter level, BlockPos p) {
        return same(level.getFluidState(p));
    }

    /** Same liquid as the one being emitted (water / lava by tag, a modded fluid by its type). */
    private boolean same(FluidState f) {
        return modFluid != null ? f.getType().isSame(modFluid) : f.is(fluidTag);
    }

    private net.minecraft.world.level.material.Fluid modFluid;     // s-0688: set while a fluid other than water / lava is emitted

    private int emitModFluid(BlockAndTintGetter level, int x, int y, int z, FluidState fs) {
        var ext = net.neoforged.neoforge.client.extensions.common.IClientFluidTypeExtensions.of(fs);
        ResourceLocation still = ext.getStillTexture(fs, level, pos);
        if (still == null) return 0;
        modFluid = fs.getType();
        try {
            return emitWater(level, x, y, z, fs);
        } finally {
            modFluid = null;
        }
    }

    /** Vanilla-like corner height of the water surface at block corner (cx, cz in {0,1}) of the block at {@link #pos}. */
    private float cornerHeight(BlockAndTintGetter level, int cx, int cz) {
        float sum = 0f, weight = 0f;
        for (int i = 0; i < 2; i++) {
            for (int j = 0; j < 2; j++) {
                wq.set(pos.getX() + cx - 1 + i, pos.getY(), pos.getZ() + cz - 1 + j);
                wa.set(wq.getX(), wq.getY() + 1, wq.getZ());
                if (isWater(level, wa)) return 1.0f;
                BlockState bs = level.getBlockState(wq);
                FluidState f = bs.getFluidState();
                if (same(f)) {
                    float h = f.getOwnHeight();
                    float w = h >= 0.8f ? 10f : 1f;
                    sum += h * w;
                    weight += w;
                } else if (!bs.isSolid()) {
                    weight += 1f;
                }
            }
        }
        return weight == 0f ? 0f : sum / weight;
    }

    /**
     * Water surface (top + exposed sides). Stored in the cutout class with INFO_WATER: regular rays ignore it, only the
     * dedicated water ray in the resolve pass sees it. Tint = biome water colour.
     */
    private boolean iceMirror;          // s-0641: read once per section

    private int emitWater(BlockAndTintGetter level, int x, int y, int z, FluidState fs) {
        boolean lava = modFluid == null && fluidTag.equals(FluidTags.LAVA);
        int tint = lava ? 0xFFFFFFFF : (0xFF000000 | BiomeColors.getAverageWaterColor(level, pos));
        int info = lava ? 15 : (GeometryService.INFO_CUTOUT | GeometryService.INFO_WATER);
        int anim = lava ? lAnim : wAnim;
        if (lava) { cu0 = lu0; cv0 = lv0; cu1 = lu1; cv1 = lv1; } else { cu0 = wu0; cv0 = wv0; cu1 = wu1; cv1 = wv1; }
        if (modFluid != null) {
            var ext = net.neoforged.neoforge.client.extensions.common.IClientFluidTypeExtensions.of(fs);
            TextureAtlasSprite sp = Minecraft.getInstance().getTextureAtlas(TextureAtlas.LOCATION_BLOCKS).apply(ext.getStillTexture(fs, level, pos));
            cu0 = sp.getU0(); cv0 = sp.getV0(); cu1 = sp.getU1(); cv1 = sp.getV1();
            anim = AnimTextures.idOf(sp.contents().name());
            tint = 0xFF000000 | ext.getTintColor(fs, level, pos);
            info = fs.getFluidType().getLightLevel(fs, level, pos) & 15;
        }
        boolean covered = isWater(level, wa.set(pos.getX(), pos.getY() + 1, pos.getZ()));
        float[][] h = new float[2][2];
        for (int cx = 0; cx < 2; cx++) for (int cz = 0; cz < 2; cz++) h[cx][cz] = covered ? 1.0f : cornerHeight(level, cx, cz);
        int n = 0;
        if (!covered) {
            n += waterQuad(x, y + h[0][0], z, x, y + h[0][1], z + 1, x + 1, y + h[1][1], z + 1, x + 1, y + h[1][0], z, tint, info, anim);
        }
        // sides
        for (int dir = 0; dir < 4; dir++) {
            int dx = dir == 2 ? -1 : dir == 3 ? 1 : 0, dz = dir == 0 ? -1 : dir == 1 ? 1 : 0;
            rel.set(pos.getX() + dx, pos.getY(), pos.getZ() + dz);
            if (isWater(level, rel)) continue;
            BlockState nb = level.getBlockState(rel);
            if (nb.isSolidRender(level, rel) || iceMirror && nb.is(BlockTags.ICE)) continue;
            // s-0565: a water side against glass or ice sits a hair inside the water, so the ray meets the two surfaces in a fixed order
            float inset = isGlass(nb) || nb.is(BlockTags.ICE) ? 0.002f : 0.0f;
            float ha, hb;      // heights at the two edge corners, a -> b
            float ax, az, bx, bz;
            switch (dir) {
                case 0 -> { ax = x; az = z; bx = x + 1; bz = z; ha = h[0][0]; hb = h[1][0]; }
                case 1 -> { ax = x + 1; az = z + 1; bx = x; bz = z + 1; ha = h[1][1]; hb = h[0][1]; }
                case 2 -> { ax = x; az = z + 1; bx = x; bz = z; ha = h[0][1]; hb = h[0][0]; }
                default -> { ax = x + 1; az = z; bx = x + 1; bz = z + 1; ha = h[1][0]; hb = h[1][1]; }
            }
            ax -= dx * inset; bx -= dx * inset; az -= dz * inset; bz -= dz * inset;
            n += waterQuad(ax, y, az, bx, y, bz, bx, y + hb, bz, ax, y + ha, az, tint, info, anim);
        }
        return n;
    }

    private static boolean isGlass(BlockState st) {
        return st.is(Tags.Blocks.GLASS_BLOCKS) || st.is(Tags.Blocks.GLASS_PANES);
    }

    private int waterQuad(float x0, float y0, float z0, float x1, float y1, float z1, float x2, float y2, float z2,
                          float x3, float y3, float z3, int tint, int info, int anim) {
        ensure(6 * 32);
        float[] p = {x0, y0, z0, x1, y1, z1, x2, y2, z2, x3, y3, z3};
        float[] uv = {cu0, cv1, cu1, cv1, cu1, cv0, cu0, cv0};
        int[] order = {0, 1, 2, 0, 2, 3};
        for (int k : order) {
            buf.putFloat(p[k * 3]).putFloat(p[k * 3 + 1]).putFloat(p[k * 3 + 2])
                .putFloat(uv[k * 2]).putFloat(uv[k * 2 + 1]).putInt(tint).putInt(info).putInt(anim);
        }
        return 6;
    }

    private void ensure(int extra) {
        if (buf.remaining() >= extra) return;
        ByteBuffer n = ByteBuffer.allocateDirect(Math.max(buf.capacity() * 2, buf.position() + extra)).order(ByteOrder.LITTLE_ENDIAN);
        buf.flip();
        n.put(buf);
        buf = n;
    }

    /** BLOCK vertex format: 8 ints/vertex = x y z (float) | color | u v (float) | light | normal. */
    private static final float LAYER_LIFT = 0.0006f;   // > 2/4096 (helper dedupe grid), < the 0.002 ray origin bias

    private static boolean samePositions(int[] a, int[] b) {
        for (int k = 0; k < 4; k++) {
            int o = k * 8;
            if (a[o] != b[o] || a[o + 1] != b[o + 1] || a[o + 2] != b[o + 2]) return false;
        }
        return true;
    }

    private int emitQuad(int[] v, int bx, int by, int bz, int tint, int info, int anim, float ox, float oy, float oz) {
        ensure(6 * 32);
        int[] order = {0, 1, 2, 0, 2, 3};
        for (int k : order) {
            int b = k * 8;
            buf.putFloat(bx + Float.intBitsToFloat(v[b]) + ox)
                .putFloat(by + Float.intBitsToFloat(v[b + 1]) + oy)
                .putFloat(bz + Float.intBitsToFloat(v[b + 2]) + oz)
                .putFloat(Float.intBitsToFloat(v[b + 4]))
                .putFloat(Float.intBitsToFloat(v[b + 5]))
                .putInt(tint).putInt(info).putInt(anim);
        }
        return 6;
    }
}
