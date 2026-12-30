package dev.faekpack.bootstrap;

import cpw.mods.modlauncher.api.IEnvironment;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforgespi.ILaunchContext;
import net.neoforged.neoforgespi.locating.IDiscoveryPipeline;
import net.neoforged.neoforgespi.locating.IModFileCandidateLocator;
import net.neoforged.neoforgespi.locating.IOrderedProvider;
import net.neoforged.neoforgespi.locating.IncompatibleFileReporting;
import net.neoforged.neoforgespi.locating.ModFileDiscoveryAttributes;

/**
 * Runs in FML's early SERVICE layer BEFORE ModsFolderLocator so all downloaded
 * mods (including TexelRT from GitHub Releases) load in the exact same launch.
 */
public final class BootstrapLocator implements IModFileCandidateLocator {
    private static final String COMPANION_RESOURCE = "/META-INF/faekpack/faekpack-companion.jar";

    @Override
    public int getPriority() {
        return IOrderedProvider.HIGHEST_SYSTEM_PRIORITY + 100;
    }

    @Override
    public void findCandidates(ILaunchContext context, IDiscoveryPipeline pipeline) {
        Path gameDir = resolveGameDir(context);
        String side = detectSide();
        PackLog.info("[FaekPack] Bootstrap locator starting (gameDir=" + gameDir + ", side=" + side + ")");

        try {
            PackConfig cfg = PackConfig.loadOrCreate(gameDir);
            if (cfg.autoSync()) {
                try (ProgressWindow ui = ProgressWindow.openIfSupported(cfg.showProgressWindow(), "FaekPack Bootstrapper")) {
                    PackSyncer.SyncReport report = new PackSyncer().sync(gameDir, cfg, side, ui);
                    PackLog.info(String.format("[FaekPack] Sync complete: %s v%s [%s] -> downloaded=%d, verified=%d, removed=%d, skipped=%d (%d ms)",
                        report.packName(), report.packVersion(), report.profile(),
                        report.downloaded(), report.verified(), report.removed(), report.skipped(), report.elapsedMs()));
                }
            } else {
                PackLog.info("[FaekPack] autoSync=false in config/faekpack-bootstrap.json; skipping download check.");
            }
        } catch (Exception e) {
            PackLog.error("[FaekPack] Auto-sync failed: " + e.getMessage(), e);
        }

        injectCompanionMod(gameDir, pipeline);
    }

    private void injectCompanionMod(Path gameDir, IDiscoveryPipeline pipeline) {
        try (InputStream in = BootstrapLocator.class.getResourceAsStream(COMPANION_RESOURCE)) {
            if (in == null) {
                PackLog.warn("[FaekPack] Embedded companion jar not found at " + COMPANION_RESOURCE);
                return;
            }
            Path cacheDir = gameDir.resolve(".faekpack").resolve("cache");
            Files.createDirectories(cacheDir);
            Path companionPath = cacheDir.resolve("faekpack-companion-0.1.0.jar");
            Path tmp = cacheDir.resolve("faekpack-companion-0.1.0.jar.tmp");
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            Files.move(tmp, companionPath, StandardCopyOption.REPLACE_EXISTING);
            pipeline.addPath(
                companionPath,
                ModFileDiscoveryAttributes.DEFAULT.withLocator(this),
                IncompatibleFileReporting.WARN_ALWAYS
            );
        } catch (IOException e) {
            PackLog.warn("[FaekPack] Could not stage companion mod: " + e.getMessage());
        }
    }

    private static Path resolveGameDir(ILaunchContext context) {
        try {
            Path p = FMLPaths.GAMEDIR.get();
            if (p != null) return p;
        } catch (Throwable ignored) {}
        return context.environment()
            .getProperty(IEnvironment.Keys.GAMEDIR.get())
            .orElseGet(() -> Path.of(".").toAbsolutePath().normalize());
    }

    private static String detectSide() {
        try {
            return FMLEnvironment.dist.name().equalsIgnoreCase("DEDICATED_SERVER") ? "server" : "client";
        } catch (Throwable ignored) {
            return "client";
        }
    }
}
