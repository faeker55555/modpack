package dev.faekpack.bootstrap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class PackSyncer {

    public record SyncReport(
        String packName,
        String packVersion,
        String profile,
        String side,
        boolean offlineFallback,
        int downloaded,
        int verified,
        int skipped,
        int removed,
        long elapsedMs,
        List<String> warnings
    ) {}

    private final HttpUtil http;

    public PackSyncer() {
        this(new HttpUtil());
    }

    public PackSyncer(HttpUtil http) {
        this.http = http;
    }

    public SyncReport sync(Path gameDir, PackConfig config, String side, ProgressWindow ui) throws IOException {
        long startMs = System.currentTimeMillis();
        Path stateDir = gameDir.resolve(".faekpack");
        Path tmpDir = stateDir.resolve("tmp");
        Files.createDirectories(tmpDir);

        List<String> warnings = new ArrayList<>();
        boolean offlineFallback = config.offline();
        String manifestJson = loadManifestJson(stateDir, config, warnings);
        if (manifestJson == null) {
            throw new IOException("No remote manifest reachable and no cached manifest in " + stateDir);
        }
        if (!warnings.isEmpty()) offlineFallback = true;

        PackManifest manifest = PackManifest.parse(manifestJson);
        Map<String, String> previousManaged = loadManagedState(stateDir);
        Map<String, String> nextManaged = new LinkedHashMap<>();

        List<PackManifest.Entry> activeEntries = new ArrayList<>();
        Set<String> ignored = new LinkedHashSet<>(config.ignoredIds());
        int skipped = 0;

        for (PackManifest.Entry entry : manifest.entries()) {
            if (ignored.contains(entry.id()) || !entry.matchesProfile(config.profile()) || !entry.matchesSide(side)) {
                skipped++;
                continue;
            }
            activeEntries.add(entry);
        }

        int downloaded = 0;
        int verified = 0;
        int removed = 0;
        Set<Path> desiredPaths = new LinkedHashSet<>();

        for (int i = 0; i < activeEntries.size(); i++) {
            PackManifest.Entry entry = activeEntries.get(i);
            Path target = resolveSafe(gameDir, entry.targetPath());
            desiredPaths.add(target);
            nextManaged.put(entry.id(), entry.targetPath());

            boolean alreadyOk = false;
            if (Files.isRegularFile(target)) {
                if (!entry.overwrite()) {
                    alreadyOk = true;
                } else {
                    alreadyOk = HashUtil.matches(target, entry.sha512(), entry.sha256());
                }
            }

            if (alreadyOk) {
                verified++;
                ui.update("Verified " + entry.name() + " (" + (i + 1) + "/" + activeEntries.size() + ")",
                    (int) (((i + 1) * 100L) / Math.max(1, activeEntries.size())), false);
                continue;
            }

            if (config.offline()) {
                String msg = "Offline mode: missing or outdated " + entry.targetPath();
                if (entry.optional()) {
                    warnings.add(msg + " (optional, skipped)");
                    continue;
                }
                throw new IOException(msg);
            }

            ui.update("Downloading " + entry.name() + " (" + (i + 1) + "/" + activeEntries.size() + ")",
                (int) ((i * 100L) / Math.max(1, activeEntries.size())), false);
            PackLog.info("[FaekPack] Downloading " + entry.url() + " -> " + entry.targetPath());

            Path part = tmpDir.resolve(entry.id().replaceAll("[^a-zA-Z0-9._-]", "_") + ".part");
            try {
                final int idx = i;
                final int totalEntries = Math.max(1, activeEntries.size());
                http.downloadFile(entry.url(), part, (bytes, total) -> {
                    if (total > 0) {
                        double entryFrac = (double) bytes / (double) total;
                        int pct = (int) (((idx + entryFrac) * 100.0) / totalEntries);
                        ui.update(String.format("Downloading %s (%.1f / %.1f MB)",
                            entry.name(), bytes / 1048576.0, total / 1048576.0), pct, false);
                    }
                });

                if (entry.size() > 0 && Files.size(part) != entry.size()) {
                    throw new IOException("Size mismatch for " + entry.id() + ": expected "
                        + entry.size() + ", got " + Files.size(part));
                }
                if (!HashUtil.matches(part, entry.sha512(), entry.sha256())) {
                    throw new IOException("Checksum verification failed for " + entry.id() + " (" + entry.url() + ")");
                }

                Files.createDirectories(target.getParent());
                Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
                downloaded++;
            } catch (Exception ex) {
                Files.deleteIfExists(part);
                if (entry.optional()) {
                    String warn = "Optional entry failed (" + entry.id() + "): " + ex.getMessage();
                    PackLog.warn("[FaekPack] " + warn);
                    warnings.add(warn);
                } else if (ex instanceof IOException io) {
                    throw io;
                } else {
                    throw new IOException("Failed downloading " + entry.id() + ": " + ex.getMessage(), ex);
                }
            }
        }

        // Remove stale managed files from previous syncs that are no longer desired (never touches user-added mods!)
        for (var prev : previousManaged.entrySet()) {
            Path oldPath = resolveSafe(gameDir, prev.getValue());
            if (!desiredPaths.contains(oldPath) && Files.isRegularFile(oldPath)) {
                Files.deleteIfExists(oldPath);
                removed++;
                PackLog.info("[FaekPack] Removed stale managed file " + prev.getValue());
            }
        }

        saveManagedState(stateDir, nextManaged);
        long elapsed = System.currentTimeMillis() - startMs;
        SyncReport report = new SyncReport(
            manifest.packName(),
            manifest.packVersion(),
            config.profile(),
            side,
            offlineFallback,
            downloaded,
            verified,
            skipped,
            removed,
            elapsed,
            List.copyOf(warnings)
        );
        saveLastReport(stateDir, report);
        return report;
    }

    public List<String> verifyLocal(Path gameDir, PackConfig config, String side) throws IOException {
        Path cached = gameDir.resolve(".faekpack").resolve("cached-manifest.json");
        if (!Files.exists(cached)) {
            return List.of("No cached manifest found yet; run sync first.");
        }
        PackManifest manifest = PackManifest.parse(Files.readString(cached, StandardCharsets.UTF_8));
        List<String> issues = new ArrayList<>();
        Set<String> ignored = new LinkedHashSet<>(config.ignoredIds());
        for (PackManifest.Entry e : manifest.entries()) {
            if (ignored.contains(e.id()) || !e.matchesProfile(config.profile()) || !e.matchesSide(side)) continue;
            Path target = resolveSafe(gameDir, e.targetPath());
            if (!Files.isRegularFile(target)) {
                issues.add("MISSING: " + e.targetPath());
            } else if (e.overwrite() && !HashUtil.matches(target, e.sha512(), e.sha256())) {
                issues.add("HASH MISMATCH: " + e.targetPath());
            }
        }
        return issues;
    }

    private String loadManifestJson(Path stateDir, PackConfig config, List<String> warnings) throws IOException {
        Path cached = stateDir.resolve("cached-manifest.json");
        Path etagFile = stateDir.resolve("manifest.etag");

        if (config.offline()) {
            return Files.exists(cached) ? Files.readString(cached, StandardCharsets.UTF_8) : null;
        }

        String prevEtag = Files.exists(etagFile) ? Files.readString(etagFile, StandardCharsets.UTF_8).trim() : "";
        try {
            HttpUtil.TextFetchResult res = http.fetchText(config.manifestUrl(), prevEtag);
            if (res.notModified() && Files.exists(cached)) {
                return Files.readString(cached, StandardCharsets.UTF_8);
            }
            Files.writeString(cached, res.body(), StandardCharsets.UTF_8);
            if (res.etag() != null && !res.etag().isBlank()) {
                Files.writeString(etagFile, res.etag(), StandardCharsets.UTF_8);
            }
            return res.body();
        } catch (Exception e) {
            String msg = "Could not fetch manifest (" + e.getMessage() + "); using cached copy";
            PackLog.warn("[FaekPack] " + msg);
            warnings.add(msg);
            if (Files.exists(cached)) {
                return Files.readString(cached, StandardCharsets.UTF_8);
            }
            return null;
        }
    }

    private static Map<String, String> loadManagedState(Path stateDir) throws IOException {
        Path stateFile = stateDir.resolve("state.json");
        if (!Files.exists(stateFile)) return Map.of();
        Map<String, Object> raw = JsonMini.parseObject(Files.readString(stateFile, StandardCharsets.UTF_8));
        Map<String, Object> managed = JsonMini.asMap(raw.get("managed"));
        Map<String, String> out = new LinkedHashMap<>();
        for (var e : managed.entrySet()) {
            if (e.getValue() instanceof String s) out.put(e.getKey(), s);
        }
        return out;
    }

    private static void saveManagedState(Path stateDir, Map<String, String> managed) throws IOException {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("updatedAt", Instant.now().toString());
        root.put("managed", managed);
        Files.writeString(stateDir.resolve("state.json"), JsonMini.stringify(root), StandardCharsets.UTF_8);
    }

    private static void saveLastReport(Path stateDir, SyncReport r) throws IOException {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("timestamp", Instant.now().toString());
        root.put("packName", r.packName());
        root.put("packVersion", r.packVersion());
        root.put("profile", r.profile());
        root.put("side", r.side());
        root.put("offlineFallback", r.offlineFallback());
        root.put("downloaded", r.downloaded());
        root.put("verified", r.verified());
        root.put("skipped", r.skipped());
        root.put("removed", r.removed());
        root.put("elapsedMs", r.elapsedMs());
        root.put("warnings", r.warnings());
        Files.writeString(stateDir.resolve("last-sync.json"), JsonMini.stringify(root), StandardCharsets.UTF_8);
    }

    public static Path resolveSafe(Path gameDir, String relativePath) throws IOException {
        Path normRoot = gameDir.toAbsolutePath().normalize();
        Path resolved = normRoot.resolve(relativePath).normalize();
        if (!resolved.startsWith(normRoot) || resolved.equals(normRoot)) {
            throw new IOException("Unsafe targetPath outside gameDir: " + relativePath);
        }
        return resolved;
    }
}
