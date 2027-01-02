package dev.texelrt.mc;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.tree.CommandNode;
import dev.texelrt.TexelRtMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import org.slf4j.Logger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.Map;

/**
 * Scripted live-client test driver (s-0446). Enabled with -Dtexelrt.autotest=SCRIPT [-Dtexelrt.autotestOut=DIR] (mcrun.sh start does it).
 * One command per line, `#` comments. All waits are in client ticks (20/s).
 *   world [NAME]       create + enter a fresh superflat creative world (default name tx_auto_<time>), waits until the player is in
 *   wait N             wait N ticks            waitsec N   wait N seconds
 *   cmd TEXT           send a chat command (no leading slash), e.g. cmd gamemode spectator
 *   chat TEXT          send raw chat
 *   usage NODE         log the client-side command usage tree of a root literal (e.g. usage sable)
 *   rt on|off          enable / disable the path tracer      view N   cycle debug view N times
 *   shot NAME          screenshot of the main framebuffer (includes the RT frame) -> OUT/NAME.png
 *   stat               log player pos, loaded sub-levels around the player (Sable) and RT enabled state
 *   worldn [NAME]      like world, but a NORMAL (noise terrain) world, seed 1234 (s-0459)
 *   pregen R           generate (FULL status) every chunk within R chunks of the player on the integrated server, 48 at a time; blocks the script until done
 *   waitlod SEC        wait until the terrain LOD worker queue has been idle for 3 s (or SEC seconds); needs rt on
 *   lodstat            log the terrain LOD statistics            lod on|off   far terrain LOD     lodrange N   its range in chunks
 *   dynres on|off      automatic (dynamic) internal resolution    res X        render.resolutionScale (0.2 .. 1.0)
 *   capture            write a scene .rtcap capture for the captured-scene benchmark (s-0533)
 *   hud on|off         TexelRT performance overlay on the HUD (s-0533)
 *   preset N           apply quality preset N (0 Performance, 1 Balanced, 2 Quality, 3 Ultimate) + reset the cache (s-0533)
 *   settings           log the effective quality settings (s-0533)
 *   log TEXT           log a marker line                  quit   save+exit (also exits after texelrt.autotestMax seconds, default 600)
 * Results: grep AUTOTEST in the client log; screenshots in the OUT dir.
 */
public final class AutoTest {
    private static final Logger LOG = TexelRtMod.LOG;
    private static List<String> lines;
    private static Path out;
    private static int pc, wait, ticks, maxTicks = 12000;
    private static boolean inited, creating, done;
    private static boolean pregenActive;
    private static int viewX, viewY = 140, viewZ;
    private static List<int[]> pre;
    private static int preIdx, lodWait, lodIdle;
    private static final List<CompletableFuture<?>> preFut = new ArrayList<>();
    private static net.minecraft.server.level.ServerLevel preLevel;

    private AutoTest() {}

    public static void tick() {
        if (done) return;
        if (!inited) {
            inited = true;
            String f = System.getProperty("texelrt.autotest");
            if (f == null || f.isEmpty()) { done = true; return; }
            try {
                lines = Files.readAllLines(Path.of(f));
                out = Path.of(System.getProperty("texelrt.autotestOut", "autotest_out"));
                Files.createDirectories(out);
                maxTicks = Integer.getInteger("texelrt.autotestMax", 600) * 20;
                LOG.info("AUTOTEST start script={} out={}", f, out);
            } catch (Exception e) {
                LOG.error("AUTOTEST cannot read script", e);
                done = true;
                return;
            }
        }
        Minecraft mc = Minecraft.getInstance();
        if (++ticks > maxTicks) { LOG.error("AUTOTEST TIMEOUT"); finish(mc, 2); return; }
        if (glide > 0 && mc.player != null) {
            glide--;
            double a = Math.toRadians(mc.player.getYRot());
            double fx = -Math.sin(a), fz = Math.cos(a);
            mc.player.setDeltaMovement(0, 0, 0);
            mc.player.setPos(mc.player.getX() + fx * glF - fz * glS, mc.player.getY(), mc.player.getZ() + fz * glF + fx * glS);
            mc.player.setYRot(mc.player.getYRot() + glT);
            return;
        }
        if (Tour.tick(mc)) return;               // s-0535: player-like movement (walkto / wander / flick), the script waits like it does for glide
        if (wait > 0) { wait--; return; }
        if (creating) {
            if (mc.level != null && mc.player != null && mc.screen == null && mc.player.tickCount > 40) { creating = false; LOG.info("AUTOTEST world ready"); }
            return;
        }
        if (pregenActive && !pregenStep()) return;
        if (lodWait > 0 && lodWaitStep()) return;
        while (pc < lines.size()) {
            String raw = lines.get(pc++).trim();
            if (raw.isEmpty() || raw.startsWith("#")) continue;
            String[] sp = raw.split("\\s+", 2);
            String arg = sp.length > 1 ? sp[1] : "";
            try {
                if (!run(mc, sp[0], arg)) return;      // command asked to stop this tick (wait / world creation)
            } catch (Throwable t) {
                LOG.error("AUTOTEST error in line `{}`", raw, t);
            }
        }
        LOG.info("AUTOTEST script end");
        finish(mc, 0);
    }

    // ------------------------------------------------------------------ s-0534: travel to real places (runs on the server thread, client waits)
    private static int glide = 0;
    private static double[] mark;
    private static float glF, glS, glT;
    private static net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> travelTo = net.minecraft.world.level.Level.OVERWORLD;
    private static float f(String[] a, int i) { return i < a.length && !a[i].isEmpty() ? Float.parseFloat(a[i]) : 0f; }

    private static void travel(Minecraft mc, java.util.function.Function<net.minecraft.server.level.ServerLevel, net.minecraft.core.BlockPos> find, float yaw, float pitch) throws Exception {
        var srv = mc.getSingleplayerServer();
        var dim = travelTo;
        travelTo = net.minecraft.world.level.Level.OVERWORLD;
        var id = mc.player.getUUID();
        String r = srv.submit(() -> {
            var sl = srv.getLevel(dim);
            var q = find.apply(sl);
            if (q == null) return "nothing found";
            srv.getPlayerList().getPlayer(id).teleportTo(sl, q.getX() + 0.5, q.getY() + 0.05, q.getZ() + 0.5, yaw, pitch);
            return dim.location() + " " + q.toShortString();
        }).get(120, java.util.concurrent.TimeUnit.SECONDS);
        LOG.info("AUTOTEST travel -> {}", r);
    }
    private static String trialRoom(net.minecraft.server.level.ServerLevel sl, net.minecraft.server.level.ServerPlayer pl, int nth) {
        var holder = sl.registryAccess().registryOrThrow(Registries.STRUCTURE).getHolderOrThrow(net.minecraft.world.level.levelgen.structure.BuiltinStructures.TRIAL_CHAMBERS);
        var found = sl.getChunkSource().getGenerator().findNearestMapStructure(sl, net.minecraft.core.HolderSet.direct(holder), new net.minecraft.core.BlockPos(0, 0, 0), 100, false);
        if (found == null) return "no trial chamber";
        var at = found.getFirst();
        var start = sl.getChunk(at.getX() >> 4, at.getZ() >> 4, net.minecraft.world.level.chunk.status.ChunkStatus.STRUCTURE_STARTS).getStartForStructure(holder.value());
        if (start == null) return "no structure start at " + at.toShortString();
        var boxes = new java.util.ArrayList<net.minecraft.world.level.levelgen.structure.BoundingBox>();
        for (var piece : start.getPieces()) boxes.add(piece.getBoundingBox());
        boxes.sort((a, b) -> Long.compare((long) b.getXSpan() * b.getYSpan() * b.getZSpan(), (long) a.getXSpan() * a.getYSpan() * a.getZSpan()));
        var p = new net.minecraft.core.BlockPos.MutableBlockPos();
        int seen = 0;
        for (var bb : boxes) {
            var c = bb.getCenter();
            net.minecraft.core.BlockPos spot = null;
            double best = 1e9;
            for (int x = bb.minX() + 1; x < bb.maxX(); x++) for (int z = bb.minZ() + 1; z < bb.maxZ(); z++) {
                sl.getChunk(x >> 4, z >> 4);
                for (int y = bb.minY() + 1; y < bb.maxY() - 1; y++) {
                    if (!sl.getBlockState(p.set(x, y, z)).isAir() || !sl.getBlockState(p.set(x, y + 1, z)).isAir() || !sl.getBlockState(p.set(x, y - 1, z)).isSolid()) continue;
                    double d = (x - c.getX()) * (x - c.getX()) + (z - c.getZ()) * (z - c.getZ()) + 2.0 * (y - bb.minY());
                    if (d < best) { best = d; spot = new net.minecraft.core.BlockPos(x, y, z); }
                    break;
                }
            }
            if (spot == null || seen++ < nth) continue;
            float yaw = 0;
            int far = -1;
            for (int k = 0; k < 8; k++) {
                double a = Math.toRadians(k * 45);
                int n = 0;
                while (n < 30 && sl.getBlockState(p.set(spot.getX() + 0.5 - Math.sin(a) * (n + 1), spot.getY() + 1.6, spot.getZ() + 0.5 + Math.cos(a) * (n + 1))).isAir()) n++;
                if (n > far) { far = n; yaw = k * 45; }
            }
            pl.teleportTo(sl, spot.getX() + 0.5, spot.getY() + 0.05, spot.getZ() + 0.5, yaw, 8f);
            return "room " + bb.getXSpan() + "x" + bb.getYSpan() + "x" + bb.getZSpan() + " at " + spot.toShortString() + " yaw " + yaw + " open " + far;
        }
        return "only " + seen + " rooms";
    }

    private static net.minecraft.core.BlockPos ground(net.minecraft.server.level.ServerLevel sl, int x, int z) {
        sl.getChunk(x >> 4, z >> 4);
        return new net.minecraft.core.BlockPos(x, sl.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z), z);
    }
    /** Nearest spot whose surroundings (48 blocks) belong to the biome too. */
    private static net.minecraft.core.BlockPos biomeSpot(net.minecraft.server.level.ServerLevel sl, String biome, net.minecraft.core.BlockPos from) {
        var key = net.minecraft.resources.ResourceKey.create(Registries.BIOME, net.minecraft.resources.ResourceLocation.parse(biome));
        var hit = sl.findClosestBiome3d(b -> b.is(key), from, 6400, 32, 64);
        if (hit == null) return null;
        int bx = hit.getFirst().getX(), bz = hit.getFirst().getZ(), best = -1, rx = bx, rz = bz;
        for (int dx = -192; dx <= 192; dx += 32) for (int dz = -192; dz <= 192; dz += 32) {
            int n = 0;
            for (int k = 0; k < 9; k++) if (sl.getBiome(new net.minecraft.core.BlockPos(bx + dx + (k % 3 - 1) * 48, 70, bz + dz + (k / 3 - 1) * 48)).is(key)) n++;
            if (n > best) { best = n; rx = bx + dx; rz = bz + dz; }
        }
        return ground(sl, rx, rz);
    }
    /** Most open air pocket with a floor near {@code c} between y0 and y1; {@code torches} are put on its floor. */
    private static net.minecraft.core.BlockPos pocket(net.minecraft.server.level.ServerLevel sl, net.minecraft.core.BlockPos c, int y0, int y1, int torches) {
        var m = new net.minecraft.core.BlockPos.MutableBlockPos();
        int best = 0;
        net.minecraft.core.BlockPos bp = null;
        for (int x = c.getX() - 56; x <= c.getX() + 56; x += 4) for (int z = c.getZ() - 56; z <= c.getZ() + 56; z += 4) {
            var ch = sl.getChunk(x >> 4, z >> 4);
            for (int y = y0; y <= y1; y++) {
                if (!ch.getBlockState(m.set(x, y, z)).isAir() || !ch.getBlockState(m.set(x, y + 1, z)).isAir() || !ch.getBlockState(m.set(x, y - 1, z)).isSolidRender(sl, m)) continue;
                int air = 0;
                for (int k = 0; k < 125; k++) if (sl.getBlockState(m.set(x + (k % 5 - 2) * 3, y + (k / 5 % 5) * 2, z + (k / 25 - 2) * 3)).isAir()) air++;
                if (air > best && air < 122) { best = air; bp = new net.minecraft.core.BlockPos(x, y, z); }
            }
        }
        if (bp != null) for (int k = 0, put = 0; k < 40 && put < torches; k++) {
            int x = bp.getX() + (int) (Math.cos(k * 2.4) * (3 + k * 0.3)), z = bp.getZ() + (int) (Math.sin(k * 2.4) * (3 + k * 0.3));
            for (int y = bp.getY() + 3; y > bp.getY() - 5; y--) {
                if (sl.getBlockState(m.set(x, y, z)).isAir() && sl.getBlockState(m.set(x, y - 1, z)).isSolidRender(sl, m)) {
                    sl.setBlockAndUpdate(new net.minecraft.core.BlockPos(x, y, z), net.minecraft.world.level.block.Blocks.TORCH.defaultBlockState());
                    put++;
                    break;
                }
            }
        }
        return bp;
    }

    /** s-0537: {x, y, z, yaw, open blocks}: dry ground of the biome, about {@code want} blocks of free view at eye height, something standing in the picture, land not rising ahead. */
    private static double[] vista(net.minecraft.server.level.ServerLevel sl, String biome, net.minecraft.core.BlockPos from, int want) {
        var c = biomeSpot(sl, biome, from);
        if (c == null) return null;
        var m = new net.minecraft.core.BlockPos.MutableBlockPos();
        double best = -1e9;
        double[] r = null;
        for (int dx = -60; dx <= 60; dx += 12) for (int dz = -60; dz <= 60; dz += 12) {
            var g = ground(sl, c.getX() + dx, c.getZ() + dz);
            if (!sl.getFluidState(g.below()).isEmpty() || !sl.getBlockState(g).isAir() && sl.getBlockState(g).isSolidRender(sl, g)) continue;
            for (int k = 0; k < 8; k++) {
                double a = k * Math.PI / 4, ux = -Math.sin(a), uz = Math.cos(a);
                int free = 0, things = 0;
                for (; free < want + 12; free++) {
                    m.set((int) Math.floor(g.getX() + 0.5 + ux * free), g.getY() + 1, (int) Math.floor(g.getZ() + 0.5 + uz * free));
                    boolean near = free < 9;
                    var eye = sl.getBlockState(m);
                    if (eye.isSolidRender(sl, m) || near && !eye.isAir()) break;
                    var above = sl.getBlockState(m.setY(g.getY() + 2));
                    if (above.isSolidRender(sl, m) || near && !above.isAir()) break;
                }
                for (int j = 5; j < 40; j += 2) for (int s = -1; s <= 1; s++) {
                    int hx = (int) (g.getX() + ux * j - uz * s * j * 0.4), hz = (int) (g.getZ() + uz * j + ux * s * j * 0.4);
                    if (!sl.getBlockState(m.set(hx, g.getY() + 5, hz)).isAir()) things++;
                }
                double score = Math.min(free, want) + Math.min(things, 14) * 1.2;
                if (score > best) {
                    best = score;
                    r = new double[]{g.getX() + 0.5, g.getY() + 0.05, g.getZ() + 0.5, k * 45.0, free};
                }
            }
        }
        return r;
    }

    private static boolean run(Minecraft mc, String c, String arg) throws Exception {
        switch (c) {
            case "world" -> {
                if (!(mc.screen instanceof TitleScreen) && mc.level == null) { pc--; wait = 20; return false; }
                String name = arg.isEmpty() ? "tx_auto_" + System.currentTimeMillis() % 100000000 : arg;
                LevelSettings ls = new LevelSettings(name, GameType.CREATIVE, false, Difficulty.PEACEFUL, true, new GameRules(), WorldDataConfiguration.DEFAULT);
                LOG.info("AUTOTEST creating world {}", name);
                mc.createWorldOpenFlows().createFreshLevel(name, ls, new WorldOptions(1234L, false, false),
                    ra -> ra.registryOrThrow(Registries.WORLD_PRESET).getHolderOrThrow(WorldPresets.FLAT).value().createWorldDimensions(), new TitleScreen());
                creating = true;
                return false;
            }
            case "worlds" -> {     // s-0704: a Snowbound world (faek_frost), seed 1234
                if (!(mc.screen instanceof TitleScreen) && mc.level == null) { pc--; wait = 20; return false; }
                String name = arg.isEmpty() ? "tx_snow_" + System.currentTimeMillis() : arg.trim();
                LevelSettings ls = new LevelSettings(name, GameType.CREATIVE, false, Difficulty.PEACEFUL, true, new GameRules(), WorldDataConfiguration.DEFAULT);
                var preset = net.minecraft.resources.ResourceKey.create(Registries.WORLD_PRESET, net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("faek_frost", "snowbound"));
                LOG.info("AUTOTEST creating snowbound world {}", name);
                mc.createWorldOpenFlows().createFreshLevel(name, ls, new WorldOptions(1234L, true, false),
                    ra -> ra.registryOrThrow(Registries.WORLD_PRESET).getHolderOrThrow(preset).value().createWorldDimensions(), new TitleScreen());
                creating = true;
                return false;
            }
            case "worldn" -> {
                if (!(mc.screen instanceof TitleScreen) && mc.level == null) { pc--; wait = 20; return false; }
                String name = arg.isEmpty() ? "tx_auto_n_" + System.currentTimeMillis() % 100000000 : arg;
                LevelSettings ls = new LevelSettings(name, GameType.CREATIVE, false, Difficulty.PEACEFUL, true, new GameRules(), WorldDataConfiguration.DEFAULT);
                LOG.info("AUTOTEST creating normal world {}", name);
                mc.createWorldOpenFlows().createFreshLevel(name, ls, new WorldOptions(1234L, name.startsWith("tx_trial"), false),
                    ra -> ra.registryOrThrow(Registries.WORLD_PRESET).getHolderOrThrow(WorldPresets.NORMAL).value().createWorldDimensions(), new TitleScreen());
                creating = true;
                return false;
            }
            case "pregen" -> {
                int rad = Integer.parseInt(arg.trim());
                var srv = mc.getSingleplayerServer();
                preLevel = srv.overworld();
                int cx0 = mc.player.chunkPosition().x, cz0 = mc.player.chunkPosition().z;
                pre = new ArrayList<>();
                for (int dz = -rad; dz <= rad; dz++) for (int dx = -rad; dx <= rad; dx++) pre.add(new int[]{cx0 + dx, cz0 + dz, Math.max(Math.abs(dx), Math.abs(dz))});
                pre.sort((a, b) -> Integer.compare(a[2], b[2]));
                preIdx = 0; preFut.clear(); pregenActive = true;
                LOG.info("AUTOTEST pregen {} chunks (radius {})", pre.size(), rad);
                return false;
            }
            case "findview" -> {
                // best hilly / land-rich viewpoint within +-R blocks of the player from the generator's own height function (no chunk loading)
                int rad = Integer.parseInt(arg.trim());
                var sl = mc.getSingleplayerServer().overworld();
                var gen = sl.getChunkSource().getGenerator();
                var rs = sl.getChunkSource().randomState();
                double best = -1; int bx = 0, bz = 0, by = 100;
                int step = rad > 1000 ? 96 : 48;
                int cx0 = (int) mc.player.getX(), cz0 = (int) mc.player.getZ();
                for (int x = cx0 - rad; x <= cx0 + rad; x += step) for (int z = cz0 - rad; z <= cz0 + rad; z += step) {
                    int h0 = gen.getBaseHeight(x, z, net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE_WG, sl, rs);
                    if (h0 < 66) continue;
                    int land = 0; double sum = 0, sq = 0, n = 0;
                    for (int k = 0; k < 16; k++) for (int ring = 1; ring <= 3; ring++) {
                        double a = k * Math.PI / 8; int px = x + (int) (Math.cos(a) * 150 * ring), pz = z + (int) (Math.sin(a) * 150 * ring);
                        int h = gen.getBaseHeight(px, pz, net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE_WG, sl, rs);
                        if (h > 64) land++;
                        sum += h; sq += (double) h * h; n++;
                    }
                    double var = sq / n - (sum / n) * (sum / n);
                    double score = land * 10 + Math.sqrt(Math.max(0, var)) * 3 + h0 * 0.2;
                    if (score > best) { best = score; bx = x; bz = z; by = h0; }
                }
                viewX = bx; viewZ = bz; viewY = by + 45;
                LOG.info("AUTOTEST findview x={} y={} z={} (ground {}) score={}", viewX, viewY, viewZ, by, best);
            }
            case "tpview" -> {
                String[] a = arg.trim().split("\\s+");
                mc.player.connection.sendCommand("tp @s " + viewX + " " + viewY + " " + viewZ + " " + a[0] + " " + a[1]);
            }
            case "waitlod" -> { lodWait = Math.max(1, Integer.parseInt(arg.trim())) * 20; lodIdle = 0; return false; }
            case "lodstat" -> LOG.info("AUTOTEST lodstat {}", TexelRtMod.controller().terrainStats());
            case "fx" -> {             // s-0537: fx held|glass|caustics|wet|overlay|share|override on|off
                String[] a = arg.trim().split("\\s+");
                (switch (a[0]) {
                    case "held" -> RtConfig.HELD_LIGHT;
                    case "glass" -> RtConfig.SUN_FILTER;
                    case "caustics" -> RtConfig.CAUSTICS;
                    case "wet" -> RtConfig.WET_GROUND;
                    case "overlay" -> RtConfig.WORLD_OVERLAY;
                    case "override" -> RtConfig.FULL_OVERRIDE;
                    default -> RtConfig.ZERO_COPY;
                }).set(a.length < 2 || a[1].equals("on"));
                LOG.info("AUTOTEST fx {}", arg);
            }
            case "screen" -> mc.setScreen(switch (arg.trim()) {      // s-0537: screen none|inventory|pause|options
                case "inventory" -> new net.minecraft.client.gui.screens.inventory.InventoryScreen(mc.player);
                case "pause" -> new net.minecraft.client.gui.screens.PauseScreen(true);
                case "options" -> new TexelRtScreen(null);
                default -> null;
            });
            case "crack" -> {          // s-0537: crack STAGE (0..9): mining cracks on the block under the crosshair
                if (mc.hitResult instanceof net.minecraft.world.phys.BlockHitResult bh) mc.levelRenderer.destroyBlockProgress(990001, bh.getBlockPos(), Integer.parseInt(arg.trim()));
                LOG.info("AUTOTEST crack {} on {}", arg, mc.hitResult == null ? "nothing" : mc.hitResult.getType());
            }
            case "vista" -> {          // s-0537: vista BIOME [FREE] [PITCH]: a spot on the ground of a biome with a long open view and trees / hills in it
                String[] a = arg.trim().split("\\s+");
                int free = a.length > 1 ? Integer.parseInt(a[1]) : 28;
                float pitch = a.length > 2 ? Float.parseFloat(a[2]) : 2f;
                var srv = mc.getSingleplayerServer();
                var id = mc.player.getUUID();
                String r = srv.submit(() -> {
                    var sl = srv.getLevel(net.minecraft.world.level.Level.OVERWORLD);
                    var pl = srv.getPlayerList().getPlayer(id);
                    double[] v = vista(sl, a[0], pl.blockPosition(), free);
                    if (v == null) return "nothing found";
                    pl.teleportTo(sl, v[0], v[1], v[2], (float) v[3], pitch);
                    return String.format(java.util.Locale.ROOT, "%s at %.1f %.1f %.1f yaw %.0f, %.0f blocks of open view", a[0], v[0], v[1], v[2], v[3], v[4]);
                }).get(240, java.util.concurrent.TimeUnit.SECONDS);
                LOG.info("AUTOTEST vista -> {}", r);
            }
            case "gotrial" -> {        // s-0565: gotrial N: stand in the N-th largest room of the nearest trial chamber, facing its longest open line
                int nth = Integer.parseInt(arg.trim());
                var srv = mc.getSingleplayerServer();
                var id = mc.player.getUUID();
                String r = srv.submit(() -> trialRoom(srv.overworld(), srv.getPlayerList().getPlayer(id), nth)).get(240, java.util.concurrent.TimeUnit.SECONDS);
                LOG.info("AUTOTEST gotrial {} -> {}", nth, r);
            }
            case "ice" -> RtConfig.ICE_MIRROR.set(arg.trim().equals("mirror"));      // s-0641: ice mirror|clear
            case "lod" -> RtConfig.TERRAIN_LOD.set(arg.trim().equals("on"));
            case "lodrange" -> RtConfig.TERRAIN_LOD_CHUNKS.set(Integer.parseInt(arg.trim()));
            case "dynres" -> { RtConfig.DYNAMIC_RESOLUTION.set(arg.trim().equals("on")); LOG.info("AUTOTEST dynamicResolution={}", RtConfig.DYNAMIC_RESOLUTION.get()); }
            case "res" -> RtConfig.RESOLUTION_SCALE.set(Double.parseDouble(arg.trim()));
            case "sparkle" -> RtConfig.SNOW_SPARKLE.set(Double.parseDouble(arg.trim()));      // s-0544: snow glitter strength 0..2
            case "recon" -> { RtConfig.RECONSTRUCT.set(Integer.parseInt(arg.trim())); LOG.info("AUTOTEST reconstruct={}", RtConfig.RECONSTRUCT.get()); }   // s-0575
            case "wait" -> { wait = Integer.parseInt(arg.trim()); return false; }
            case "waitsec" -> { wait = Integer.parseInt(arg.trim()) * 20; return false; }
            case "cmd" -> mc.player.connection.sendCommand(arg);
            case "chat" -> mc.player.connection.sendChat(arg);
            case "usage" -> {
                CommandDispatcher<SharedSuggestionProvider> d = mc.player.connection.getCommands();
                CommandNode<SharedSuggestionProvider> n = d.getRoot();
                for (String part : arg.trim().split("\\s+")) if (n != null) n = n.getChild(part);
                if (n == null) { LOG.info("AUTOTEST usage {}: no such command", arg); break; }
                for (Map.Entry<CommandNode<SharedSuggestionProvider>, String> e : d.getSmartUsage(n, mc.player.connection.getSuggestionsProvider()).entrySet())
                    LOG.info("AUTOTEST usage {} {}", arg, e.getValue());
            }
            case "rt" -> TexelRtMod.controller().setEnabled(arg.trim().equals("on"));
            case "view" -> { for (int i = Integer.parseInt(arg.trim()); i > 0; i--) TexelRtMod.controller().cycleDebug(); }
            case "shot" -> {
                NativeImage img = Screenshot.takeScreenshot(mc.getMainRenderTarget());
                Path p = out.resolve(arg.trim() + ".png");
                img.writeToFile(p);
                img.close();
                LOG.info("AUTOTEST shot {}", p);
            }
            case "stat" -> {
                var p = mc.player;
                LOG.info("AUTOTEST stat pos=({}, {}, {}) rt={} sable={} subLevelsNear={}", p.getX(), p.getY(), p.getZ(),
                    TexelRtMod.controller().isEnabled(), SableBridge.available(),
                    SableBridge.nearby(mc.level, p.getX(), p.getY(), p.getZ(), 128).size());
            }
            case "fwstat" -> LOG.info("AUTOTEST fwstat capture={} nativeFlywheel={}", TexelRtMod.controller().entityStats(),
                FlywheelCompat.nativeActive(mc.level));
            case "subs" -> {
                var p = mc.player;
                for (Object sub : SableBridge.nearby(mc.level, p.getX(), p.getY(), p.getZ(), 256)) {
                    LOG.info("AUTOTEST sub {} blocks(64ch)={} blocks(4096ch)={} be={} rect={}", SableBridge.idOf(sub),
                        SableBridge.modelBlocks(mc.level, sub, 64, 20000).length, SableBridge.modelBlocks(mc.level, sub, 4096, 20000).length,
                        SableBridge.blockEntities(mc.level, sub, 4096).size(), SableBridge.plotRect(sub));
                }
            }
            case "gobiome" -> { String[] a = arg.trim().split("\\s+"); travel(mc, sl -> biomeSpot(sl, a[0], mc.player.blockPosition()), f(a, 1), f(a, 2)); }     // gobiome minecraft:forest YAW PITCH
            case "govillage" -> { String[] a = arg.trim().split("\\s+"); travel(mc, sl -> { var q = sl.findNearestMapStructure(net.minecraft.tags.StructureTags.VILLAGE, mc.player.blockPosition(), 100, false); return q == null ? null : ground(sl, q.getX() + 14, q.getZ() + 14); }, f(a, 0), f(a, 1)); }
            case "gocave" -> { String[] a = arg.trim().split("\\s+"); travel(mc, sl -> pocket(sl, mc.player.blockPosition(), -45, 40, 8), f(a, 0), f(a, 1)); }                 // biggest cave pocket nearby, lit with 8 torches
            case "gonether" -> { String[] a = arg.trim().split("\\s+"); travelTo = net.minecraft.world.level.Level.NETHER; travel(mc, sl -> pocket(sl, new net.minecraft.core.BlockPos(40, 60, 40), 33, 90, 0), f(a, 0), f(a, 1)); }
            case "glide" -> {                                    // glide FORWARD STRAFE TURN SECONDS: blocks / blocks / degrees per tick, like a flying player
                String[] a = arg.trim().split("\\s+");
                glF = f(a, 0); glS = f(a, 1); glT = f(a, 2); glide = (int) (f(a, 3) * 20);
                mc.player.getAbilities().flying = true;
                return false;
            }
            case "look" -> { String[] a = arg.trim().split("\\s+"); mc.player.setYRot(f(a, 0)); mc.player.setXRot(f(a, 1)); }
            case "mark" -> { var q = mc.player.position(); mark = new double[]{q.x, q.y, q.z, mc.player.getYRot(), mc.player.getXRot()}; }
            case "tpback" -> { if (mark != null) mc.player.connection.sendCommand(String.format(java.util.Locale.ROOT, "tp @s %.3f %.3f %.3f %.2f %.2f", mark[0], mark[1], mark[2], mark[3], mark[4])); }
            case "fps" -> mc.options.framerateLimit().set(Integer.parseInt(arg.trim()));          // 260 = unlimited
            case "gui" -> mc.options.hideGui = !arg.trim().equals("on");
            case "rtx" -> { if (arg.trim().equals("on")) RtPresets.rtx(1); else RtPresets.classic(); TexelRtMod.controller().resetCache(); LOG.info("AUTOTEST rtx={}", arg.trim()); }
            case "capture" -> {   // s-0533: write the scene F7 capture the benchmark uses (texelrt/captures/scene-<UTC>.rtcap)
                TexelRtMod.controller().captureScene();
                LOG.info("AUTOTEST capture requested");
            }
            case "record" -> {   // record N: temporal capture of the next N frames; record stop
                if (arg.trim().equals("stop")) TexelRtMod.controller().stopRecording();
                else TexelRtMod.controller().toggleRecording(arg.trim().isEmpty() ? 600 : Integer.parseInt(arg.trim()));
                LOG.info("AUTOTEST record {}", arg.trim());
            }
            case "hud" -> { RtConfig.HUD_SHOW.set(arg.trim().equals("on")); LOG.info("AUTOTEST hud={}", RtConfig.HUD_SHOW.get()); }
            case "preset" -> {   // s-0533: apply a quality preset (0 Performance .. 3 Ultimate) and reset the cache
                int p = Integer.parseInt(arg.trim());
                RtPresets.apply(p);
                TexelRtMod.controller().resetCache();
                LOG.info("AUTOTEST preset {} {} applied, cache reset", p, RtPresets.name(p));
            }
            case "settings" -> LOG.info("AUTOTEST settings res={} dyn={} budget={} bounce={} paths={} burst={} target={} lod={} lodStart={} refl={} sss={} spectral={} fogSteps={} waterSteps={} entRange={} hud={}",
                RtConfig.RESOLUTION_SCALE.get(), RtConfig.DYNAMIC_RESOLUTION.get(), RtConfig.DYNAMIC_BUDGET_MS.get(),
                RtConfig.BOUNCES.get(), RtConfig.PATHS_PER_TEXEL.get(), RtConfig.ADAPTIVE_MAX_PATHS.get(), RtConfig.ADAPTIVE_TARGET.get(),
                RtConfig.LOD_ENABLED.get(), RtConfig.LOD_START.get(), RtConfig.PBR_REFLECTIONS.get(), RtConfig.PBR_SSS.get(),
                RtConfig.SPECTRAL.get(), RtConfig.FOG_STEPS.get(), RtConfig.WATER_VOLUME_STEPS.get(), RtConfig.ENTITY_RANGE.get(),
                RtConfig.HUD_SHOW.get());
            case "log" -> LOG.info("AUTOTEST {}", arg);
            case "quit" -> { finish(mc, 0); return false; }
            // s-0535: player-like movement (see Tour). walkto X Z [b/s] | flyto X Z [above] [b/s] | wander SEC [b/s] | lookto YAW PIT [deg/tick] | flick dYAW [ticks] | jitter AMP | stopwalk
            case "walkto" -> { String[] a = arg.trim().split("\\s+"); Tour.walkTo(Double.parseDouble(a[0]), Double.parseDouble(a[1]), a.length > 2 ? Double.parseDouble(a[2]) : 5.0); }
            case "flyto" -> { String[] a = arg.trim().split("\\s+"); Tour.flyTo(Double.parseDouble(a[0]), Double.parseDouble(a[1]), a.length > 2 ? Double.parseDouble(a[2]) : 6.0, a.length > 3 ? Double.parseDouble(a[3]) : 12.0); }
            case "wander" -> { String[] a = arg.trim().split("\\s+"); Tour.wander(Double.parseDouble(a[0]), a.length > 1 ? Double.parseDouble(a[1]) : 4.3); }
            case "lookto" -> { String[] a = arg.trim().split("\\s+"); Tour.lookTo(Float.parseFloat(a[0]), Float.parseFloat(a[1]), a.length > 2 ? Float.parseFloat(a[2]) : 25f); }
            case "flick" -> { String[] a = arg.trim().split("\\s+"); Tour.flick(Float.parseFloat(a[0]), a.length > 1 ? Integer.parseInt(a[1]) : 6); }
            case "jitter" -> Tour.jitter(Float.parseFloat(arg.trim()));
            case "stopwalk" -> Tour.stop();
            default -> LOG.warn("AUTOTEST unknown command {}", c);
        }
        return true;
    }

    private static boolean pregenStep() {
        preFut.removeIf(CompletableFuture::isDone);
        while (preFut.size() < 48 && preIdx < pre.size()) {
            int[] p = pre.get(preIdx++);
            preFut.add(preLevel.getChunkSource().getChunkFuture(p[0], p[1], net.minecraft.world.level.chunk.status.ChunkStatus.FULL, true));
            if (preIdx % 1000 == 0) LOG.info("AUTOTEST pregen {}/{}", preIdx, pre.size());
        }
        if (preIdx >= pre.size() && preFut.isEmpty()) { pregenActive = false; LOG.info("AUTOTEST pregen done"); return true; }
        return false;
    }

    private static boolean lodWaitStep() {
        lodWait--;
        if (TexelRtMod.controller().terrainIdle()) lodIdle++; else lodIdle = 0;
        if (lodIdle >= 60 || lodWait <= 0) { LOG.info("AUTOTEST waitlod over idle={} timeoutLeft={} {}", lodIdle, lodWait, TexelRtMod.controller().terrainStats()); lodWait = 0; return false; }
        return true;
    }

    private static void finish(Minecraft mc, int code) {
        done = true;
        LOG.info("AUTOTEST done code={}", code);
        mc.execute(() -> {
            try { mc.level.disconnect(); mc.disconnect(); } catch (Throwable ignored) { }
            mc.stop();
        });
    }
}
