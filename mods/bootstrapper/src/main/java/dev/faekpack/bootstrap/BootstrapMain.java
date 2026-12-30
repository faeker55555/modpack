package dev.faekpack.bootstrap;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Standalone CLI entrypoint (`java -jar faekpack-bootstrapper-0.1.0.jar ...`)
 * for CI verification, headless server provisioning, and manual syncing.
 */
public final class BootstrapMain {
    public static void main(String[] args) throws Exception {
        String command = "sync";
        Path gameDir = Path.of(".").toAbsolutePath().normalize();
        String manifestOverride = null;
        String profileOverride = null;
        String side = "client";
        boolean offline = false;

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "sync", "verify", "status", "profiles" -> command = a;
                case "--game-dir" -> gameDir = Path.of(args[++i]).toAbsolutePath().normalize();
                case "--manifest" -> manifestOverride = args[++i];
                case "--profile" -> profileOverride = args[++i];
                case "--side" -> side = args[++i];
                case "--offline" -> offline = true;
                case "-h", "--help" -> {
                    printHelp();
                    return;
                }
                default -> throw new IllegalArgumentException("Unknown argument: " + a);
            }
        }

        PackConfig cfg = PackConfig.loadOrCreate(gameDir);
        cfg = new PackConfig(
            manifestOverride != null ? manifestOverride : cfg.manifestUrl(),
            profileOverride != null ? profileOverride : cfg.profile(),
            cfg.autoSync(),
            offline || cfg.offline(),
            false,
            cfg.ignoredIds()
        );

        PackSyncer syncer = new PackSyncer();
        switch (command) {
            case "sync" -> {
                try (ProgressWindow ui = ProgressWindow.openIfSupported(false, "FaekPack")) {
                    PackSyncer.SyncReport r = syncer.sync(gameDir, cfg, side, ui);
                    System.out.printf("Synced %s v%s (profile=%s, side=%s): downloaded=%d verified=%d removed=%d skipped=%d (%d ms)%n",
                        r.packName(), r.packVersion(), r.profile(), r.side(),
                        r.downloaded(), r.verified(), r.removed(), r.skipped(), r.elapsedMs());
                    for (String w : r.warnings()) System.out.println("WARN: " + w);
                }
            }
            case "verify" -> {
                List<String> issues = syncer.verifyLocal(gameDir, cfg, side);
                if (issues.isEmpty()) {
                    System.out.println("All managed files verified cleanly.");
                } else {
                    issues.forEach(System.out::println);
                    System.exit(1);
                }
            }
            case "status" -> {
                Path report = gameDir.resolve(".faekpack").resolve("last-sync.json");
                if (Files.exists(report)) {
                    System.out.println(Files.readString(report, StandardCharsets.UTF_8));
                } else {
                    System.out.println("No sync has been run in " + gameDir);
                }
            }
            case "profiles" -> {
                var res = new HttpUtil().fetchText(cfg.manifestUrl(), "");
                PackManifest m = PackManifest.parse(res.body());
                System.out.println(m.packName() + " v" + m.packVersion() + " profiles:");
                m.profiles().forEach((k, v) -> System.out.println("  - " + k + ": " + v));
            }
        }
    }

    private static void printHelp() {
        System.out.println("""
            FaekPack Bootstrapper CLI
            Usage: java -jar faekpack-bootstrapper.jar [sync|verify|status|profiles] [options]
              --game-dir <dir>    Minecraft instance directory (default: .)
              --manifest <url>    Override manifest URL or local file path
              --profile <name>    Profile name (default, full, minimal)
              --side <client|server>
              --offline           Use cached manifest and fail only on missing required files
            """);
    }
}
