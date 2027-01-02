package dev.texelrt.mc;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.SheetedDecalTextureGenerator;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexSorting;
import dev.texelrt.TexelRtMod;
import dev.texelrt.mixin.GameRendererAccess;
import dev.texelrt.mixin.LevelRendererAccess;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.FogRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.ClientHooks;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;

/**
 * Everything vanilla draws in the world that is not a surface the tracer knows (s-0537): mining cracks, the block outline, name tags, particles (torch flames, smoke,
 * portals, splashes ...), rain and snow, the world border, beacon beams, lightning, outlines of glowing entities. The traced image covers the vanilla frame, so without this pass all of it is gone while the tracer is on.
 *
 * <p>GlPresenter writes the depth of the traced image into the depth buffer first, so these things are hidden by exactly the surfaces that are on screen, in the overlay
 * mode and with fullOverride alike. All of them are plain texel quads drawn by vanilla's own code: mods that add particles or draw their own outline keep working.
 */
public final class OverlayPass {
    /** s-0704: snow is traced as lit flakes (pass_resolve) instead of vanilla's sheets; -Dtexelrt.litSnow=false turns it off. */
    static final boolean LIT_SNOW = !"false".equals(System.getProperty("texelrt.litSnow"));

    /** Snowfall at the camera 0..1, 0 when it rains or the weather is clear. */
    static float snowfall(ClientLevel level, Vec3 cam, float partial) {
        BlockPos at = BlockPos.containing(cam);
        boolean snow = level.getBiome(at).value().getPrecipitationAt(at) == net.minecraft.world.level.biome.Biome.Precipitation.SNOW;
        return LIT_SNOW && snow ? level.getRainLevel(partial) : 0f;
    }

    /**
     * Camera of one traced frame. With pipelining the image on screen was traced one game frame ago; drawing the overlay with that frame's matrices keeps both glued
     * together while the player turns. {@code proj} contains view bobbing and every FOV effect, like vanilla's.
     */
    public record View(Matrix4f proj, Matrix4f view, double x, double y, double z) {
        static View of(Camera c, Matrix4f proj, Matrix4f view) {
            Vec3 p = c.getPosition();
            return new View(new Matrix4f(proj), new Matrix4f(view), p.x, p.y, p.z);
        }
    }

    private int broken = 0;            // parts that threw once stay off: a broken particle mod must not take the tracer down

    public void draw(Minecraft mc, ClientLevel level, Camera camera, DeltaTracker dt, float partial, View v, boolean vanillaSkipped) {
        Matrix4f savedProj = new Matrix4f(RenderSystem.getProjectionMatrix());
        VertexSorting savedSort = RenderSystem.getVertexSorting();
        Matrix4fStack mv = RenderSystem.getModelViewStack();
        Vec3 cam = camera.getPosition();
        RenderSystem.setProjectionMatrix(new Matrix4f(v.proj()), VertexSorting.DISTANCE_TO_ORIGIN);
        mv.pushMatrix();
        mv.set(v.view()).translate((float) (cam.x - v.x()), (float) (cam.y - v.y()), (float) (cam.z - v.z()));
        RenderSystem.applyModelViewMatrix();
        FogRenderer.setupNoFog();
        RenderSystem.enableDepthTest();
        RenderSystem.depthMask(true);
        RenderSystem.setShaderColor(1f, 1f, 1f, 1f);
        LightTexture light = mc.gameRenderer.lightTexture();
        LevelRendererAccess lr = (LevelRendererAccess) mc.levelRenderer;
        try {
            part(0, "mining cracks", () -> cracks(mc, level, cam, lr));
            part(1, "block outline", () -> outline(mc, level, camera, cam, dt, lr));
            part(2, "name tags", () -> names(mc, level, camera, cam, partial));
            part(5, "beacon beams", () -> beams(mc, level, cam, partial));
            part(3, "particles", () -> mc.particleEngine.render(light, camera, partial));
            part(4, "weather", () -> {
                RenderSystem.depthMask(false);
                // vanilla's rain sprite is strong blue, made for its flat sky; in traced light water drops are nearly colourless. Snow stays white.
                BlockPos at = BlockPos.containing(cam);
                boolean snow = level.getBiome(at).value().getPrecipitationAt(at) == net.minecraft.world.level.biome.Biome.Precipitation.SNOW;
                if (!snow) RenderSystem.setShaderColor(1f, 0.90f, 0.50f, 0.62f);
                if (!snow || !LIT_SNOW) lr.texelrt$snowAndRain(light, partial, cam.x, cam.y, cam.z);
                RenderSystem.setShaderColor(1f, 1f, 1f, 1f);
                lr.texelrt$worldBorder(camera);
            });
            if (vanillaSkipped) part(6, "glowing outlines", () -> glow(mc, level, camera, cam, partial, dt, lr));
            else glowDirty = true;
        } finally {
            RenderSystem.depthMask(true);
            RenderSystem.enableDepthTest();
            RenderSystem.enableCull();
            RenderSystem.disableBlend();
            RenderSystem.defaultBlendFunc();
            RenderSystem.setShaderColor(1f, 1f, 1f, 1f);
            mv.popMatrix();
            RenderSystem.applyModelViewMatrix();
            RenderSystem.setProjectionMatrix(savedProj, savedSort);
        }
    }

    private void part(int bit, String what, Runnable r) {
        if ((broken & 1 << bit) != 0) return;
        try {
            r.run();
        } catch (RuntimeException e) {
            broken |= 1 << bit;
            TexelRtMod.LOG.error("TexelRT overlay: {} failed and stays off for this session", what, e);
        }
    }

    private static void cracks(Minecraft mc, ClientLevel level, Vec3 cam, LevelRendererAccess lr) {
        var map = lr.texelrt$destruction();
        if (map.isEmpty()) return;
        var src = mc.renderBuffers().crumblingBufferSource();
        PoseStack ps = new PoseStack();
        for (var e : map.long2ObjectEntrySet()) {
            BlockPos bp = BlockPos.of(e.getLongKey());
            double dx = bp.getX() - cam.x, dy = bp.getY() - cam.y, dz = bp.getZ() - cam.z;
            var set = e.getValue();
            if (dx * dx + dy * dy + dz * dz > 1024.0 || set == null || set.isEmpty()) continue;
            ps.pushPose();
            ps.translate(dx, dy, dz);
            int stage = Mth.clamp(set.last().getProgress(), 0, ModelBakery.DESTROY_TYPES.size() - 1);
            VertexConsumer vc = new SheetedDecalTextureGenerator(src.getBuffer(ModelBakery.DESTROY_TYPES.get(stage)), ps.last(), 1.0F);
            mc.getBlockRenderer().renderBreakingTexture(level.getBlockState(bp), bp, level, ps, vc, level.getModelData(bp));
            // s-0688: kinetic blocks are drawn by Flywheel, whose own crumbling pass does not run on the capture backend
            if (FlywheelCompat.nativeActive(level)) FlywheelCompat.cracks(level, bp, vc, (float) dx, (float) dy, (float) dz);
            ps.popPose();
        }
        src.endBatch();
    }

    private static void outline(Minecraft mc, ClientLevel level, Camera camera, Vec3 cam, DeltaTracker dt, LevelRendererAccess lr) {
        var dbg = mc.renderBuffers().bufferSource();
        mc.debugRenderer.render(new PoseStack(), dbg, cam.x, cam.y, cam.z);          // F3 + G chunk borders and friends
        dbg.endBatch();
        if (!(mc.hitResult instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK) return;
        if (!((GameRendererAccess) mc.gameRenderer).texelrt$outlineWanted()) return;
        BlockPos bp = hit.getBlockPos();
        BlockState st = level.getBlockState(bp);
        var src = mc.renderBuffers().bufferSource();
        PoseStack ps = new PoseStack();
        if (!ClientHooks.onDrawHighlight(mc.levelRenderer, camera, hit, dt, ps, src) && !st.isAir() && level.getWorldBorder().isWithinBounds(bp))
            lr.texelrt$hitOutline(ps, src.getBuffer(RenderType.lines()), camera.getEntity(), cam.x, cam.y, cam.z, bp, st);
        src.endBatch();
    }

    private final java.util.List<net.minecraft.world.level.block.entity.BeaconBlockEntity> beacons = new java.util.ArrayList<>();
    private long beaconNs = 0L;
    private ClientLevel beaconLevel;

    /** A beam is light, not a surface: vanilla's own renderer draws it. Loaded chunks are searched for beacons once a second. */
    private void beams(Minecraft mc, ClientLevel level, Vec3 cam, float partial) {
        long now = System.nanoTime();
        if (level != beaconLevel || now - beaconNs > 1_000_000_000L) {
            beaconNs = now;
            beaconLevel = level;
            beacons.clear();
            int r = mc.options.getEffectiveRenderDistance(), cx = Mth.floor(cam.x) >> 4, cz = Mth.floor(cam.z) >> 4;
            for (int x = cx - r; x <= cx + r; x++) for (int z = cz - r; z <= cz + r; z++) {
                var chunk = level.getChunkSource().getChunkNow(x, z);
                if (chunk == null) continue;
                for (var be : chunk.getBlockEntities().values()) if (be instanceof net.minecraft.world.level.block.entity.BeaconBlockEntity b) beacons.add(b);
            }
        }
        beacons.removeIf(net.minecraft.world.level.block.entity.BlockEntity::isRemoved);
        if (beacons.isEmpty()) return;
        var src = mc.renderBuffers().bufferSource();
        PoseStack ps = new PoseStack();
        for (var b : beacons) {
            ps.pushPose();
            ps.translate(b.getBlockPos().getX() - cam.x, b.getBlockPos().getY() - cam.y, b.getBlockPos().getZ() - cam.z);
            mc.getBlockEntityRenderDispatcher().render(b, partial, ps, src);
            ps.popPose();
        }
        src.endBatch();
    }

    /** Runs the renderer of named entities once more and keeps only its text (the model is already in the traced image); lightning is drawn completely. */
    private static void names(Minecraft mc, ClientLevel level, Camera camera, Vec3 cam, float partial) {
        if (mc.options.hideGui) return;
        var src = mc.renderBuffers().bufferSource();
        MultiBufferSource textOnly = null;
        PoseStack ps = new PoseStack();
        var disp = mc.getEntityRenderDispatcher();
        for (Entity e : level.entitiesForRendering()) {
            boolean bolt = e instanceof net.minecraft.world.entity.LightningBolt;
            if (!bolt && !(e instanceof Player) && !e.hasCustomName()) continue;
            if (e == camera.getEntity() && !camera.isDetached()) continue;
            double x = Mth.lerp(partial, e.xOld, e.getX()) - cam.x, y = Mth.lerp(partial, e.yOld, e.getY()) - cam.y, z = Mth.lerp(partial, e.zOld, e.getZ()) - cam.z;
            if (!bolt && x * x + y * y + z * z > 4096.0) continue;
            if (textOnly == null) textOnly = t -> isText(t) ? src.getBuffer(t) : NOWHERE;
            disp.render(e, x, y, z, Mth.lerp(partial, e.yRotO, e.getYRot()), partial, ps, bolt ? src : textOnly, LightTexture.FULL_BRIGHT);      // a name is there to be read, also in the dark
        }
        if (textOnly != null) src.endBatch();
    }

    private boolean glowDirty = true;           // the outline picture may still hold something

    /**
     * Outlines of glowing entities (spectral arrows, the glowing effect). GameRenderer lays vanilla's outline picture over every frame, also when full override skipped the pass
     * that fills it: it has to be drawn here then, or at least wiped once so that an old outline does not stay on the screen.
     */
    private void glow(Minecraft mc, ClientLevel level, Camera camera, Vec3 cam, float partial, DeltaTracker dt, LevelRendererAccess lr) {
        var target = mc.levelRenderer.entityTarget();
        var effect = lr.texelrt$outlineEffect();
        if (target == null || effect == null) return;
        java.util.List<Entity> lit = null;
        for (Entity e : level.entitiesForRendering()) {
            if (!mc.shouldEntityAppearGlowing(e) || e == camera.getEntity() && !camera.isDetached()) continue;
            if (lit == null) lit = new java.util.ArrayList<>();
            lit.add(e);
        }
        if (lit == null && !glowDirty) return;
        glowDirty = lit != null;
        target.clear(Minecraft.ON_OSX);
        mc.getMainRenderTarget().bindWrite(false);
        if (lit == null) return;
        var outline = mc.renderBuffers().outlineBufferSource();
        MultiBufferSource only = t -> t.isOutline() ? outline.getBuffer(t) : t.outline().map(outline::getBuffer).orElse(NOWHERE);
        PoseStack ps = new PoseStack();
        var disp = mc.getEntityRenderDispatcher();
        for (Entity e : lit) {
            int c = e.getTeamColor();
            outline.setColor(c >> 16 & 255, c >> 8 & 255, c & 255, 255);
            disp.render(e, Mth.lerp(partial, e.xOld, e.getX()) - cam.x, Mth.lerp(partial, e.yOld, e.getY()) - cam.y, Mth.lerp(partial, e.zOld, e.getZ()) - cam.z,
                Mth.lerp(partial, e.yRotO, e.getYRot()), partial, ps, only, LightTexture.FULL_BRIGHT);
        }
        outline.endOutlineBatch();
        effect.process(dt.getGameTimeDeltaTicks());
        mc.getMainRenderTarget().bindWrite(false);
    }

    /** By the name in front of the colon only: the state behind it mentions "texture" for nearly every type. */
    private static boolean isText(RenderType t) {
        String s = t.toString();
        int e = s.indexOf(':');
        return (e < 0 ? s : s.substring(0, e)).contains("text");
    }

    private static final VertexConsumer NOWHERE = new VertexConsumer() {
        @Override public VertexConsumer addVertex(float x, float y, float z) { return this; }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { return this; }
        @Override public VertexConsumer setUv(float u, float v) { return this; }
        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
    };
}
