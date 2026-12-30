package dev.faekpack.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PackSyncerTest {
    @TempDir
    Path tempDir;

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static String sha512(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512").digest(data));
    }

    @Test
    void syncDownloadsVerifiesUpdatesAndPreservesUserMods() throws Exception {
        byte[] modA1 = "texelrt-v1".getBytes(StandardCharsets.UTF_8);
        byte[] modA2 = "texelrt-v2".getBytes(StandardCharsets.UTF_8);
        byte[] modFull = "cc-tweaked".getBytes(StandardCharsets.UTF_8);
        byte[] cfgBytes = "default-cfg=1".getBytes(StandardCharsets.UTF_8);

        AtomicReference<String> manifestRef = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String base = "http://127.0.0.1:" + port;

        server.createContext("/manifest.json", ex -> {
            byte[] body = manifestRef.get().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("ETag", "\"v1\"");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/texelrt-1.jar", ex -> {
            ex.sendResponseHeaders(200, modA1.length);
            ex.getResponseBody().write(modA1);
            ex.close();
        });
        server.createContext("/texelrt-2.jar", ex -> {
            ex.sendResponseHeaders(200, modA2.length);
            ex.getResponseBody().write(modA2);
            ex.close();
        });
        server.createContext("/cc.jar", ex -> {
            ex.sendResponseHeaders(200, modFull.length);
            ex.getResponseBody().write(modFull);
            ex.close();
        });
        server.createContext("/cfg.toml", ex -> {
            ex.sendResponseHeaders(200, cfgBytes.length);
            ex.getResponseBody().write(cfgBytes);
            ex.close();
        });
        server.start();

        try {
            Path gameDir = tempDir.resolve("mc");
            Path userMod = gameDir.resolve("mods/user-personal-mod.jar");
            Files.createDirectories(userMod.getParent());
            Files.writeString(userMod, "keep-me");

            manifestRef.set("""
                {
                  "schemaVersion": 1,
                  "packId": "faekpack",
                  "packName": "FaekPack",
                  "packVersion": "0.1.0",
                  "minecraft": "1.21.1",
                  "neoforge": "21.1.268",
                  "profiles": { "default": "Core", "full": "Full" },
                  "entries": [
                    {
                      "id": "texelrt",
                      "name": "TexelRT",
                      "kind": "mod",
                      "targetPath": "mods/texelrt-0.1.0.jar",
                      "url": "%s/texelrt-1.jar",
                      "sha256": "%s",
                      "size": %d,
                      "side": "client",
                      "profiles": ["default", "full"],
                      "overwrite": true
                    },
                    {
                      "id": "cc-tweaked",
                      "name": "CC: Tweaked",
                      "kind": "mod",
                      "targetPath": "mods/cc.jar",
                      "url": "%s/cc.jar",
                      "sha512": "%s",
                      "size": %d,
                      "side": "both",
                      "profiles": ["full"],
                      "overwrite": true
                    },
                    {
                      "id": "sample-cfg",
                      "name": "Sample Config",
                      "kind": "config",
                      "targetPath": "config/sample.toml",
                      "url": "%s/cfg.toml",
                      "sha256": "%s",
                      "side": "both",
                      "profiles": ["default", "full"],
                      "overwrite": false
                    }
                  ]
                }
                """.formatted(
                base, sha256(modA1), modA1.length,
                base, sha512(modFull), modFull.length,
                base, sha256(cfgBytes)
            ));

            PackConfig cfg = new PackConfig(base + "/manifest.json", "default", true, false, false, List.of());
            PackSyncer syncer = new PackSyncer();
            ProgressWindow ui = ProgressWindow.openIfSupported(false, "test");

            // Initial sync on client default profile
            PackSyncer.SyncReport r1 = syncer.sync(gameDir, cfg, "client", ui);
            assertEquals(2, r1.downloaded());
            assertEquals(1, r1.skipped()); // cc-tweaked is full-only
            assertTrue(Files.exists(gameDir.resolve("mods/texelrt-0.1.0.jar")));
            assertFalse(Files.exists(gameDir.resolve("mods/cc.jar")));
            assertTrue(Files.exists(userMod));

            // User customizes config with overwrite=false -> must not be clobbered on resync
            Files.writeString(gameDir.resolve("config/sample.toml"), "user-edited=true");
            PackSyncer.SyncReport r2 = syncer.sync(gameDir, cfg, "client", ui);
            assertEquals(0, r2.downloaded());
            assertEquals(2, r2.verified());
            assertEquals("user-edited=true", Files.readString(gameDir.resolve("config/sample.toml")));

            // Update texelrt to v0.2.0 -> old managed jar removed, user mod untouched
            manifestRef.set("""
                {
                  "schemaVersion": 1,
                  "packId": "faekpack",
                  "packName": "FaekPack",
                  "packVersion": "0.2.0",
                  "entries": [
                    {
                      "id": "texelrt",
                      "name": "TexelRT",
                      "kind": "mod",
                      "targetPath": "mods/texelrt-0.2.0.jar",
                      "url": "%s/texelrt-2.jar",
                      "sha256": "%s",
                      "side": "client",
                      "profiles": ["default"],
                      "overwrite": true
                    }
                  ]
                }
                """.formatted(base, sha256(modA2)));

            PackSyncer.SyncReport r3 = syncer.sync(gameDir, cfg, "client", ui);
            assertEquals(1, r3.downloaded());
            assertEquals(2, r3.removed()); // old texelrt-0.1.0.jar + sample-cfg removed from managed list
            assertFalse(Files.exists(gameDir.resolve("mods/texelrt-0.1.0.jar")));
            assertTrue(Files.exists(gameDir.resolve("mods/texelrt-0.2.0.jar")));
            assertTrue(Files.exists(userMod));

            // Server side skips client-only texelrt
            PackSyncer.SyncReport rSrv = syncer.sync(gameDir, cfg, "server", ui);
            assertEquals(1, rSrv.skipped());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsPathTraversalAndBadChecksums() throws Exception {
        assertThrows(IOException.class, () -> PackSyncer.resolveSafe(tempDir, "../escape.jar"));

        byte[] badBytes = "corrupted".getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String base = "http://127.0.0.1:" + port;
        server.createContext("/bad.jar", ex -> {
            ex.sendResponseHeaders(200, badBytes.length);
            ex.getResponseBody().write(badBytes);
            ex.close();
        });
        String manifest = """
            {
              "schemaVersion": 1,
              "entries": [{
                "id": "bad",
                "targetPath": "mods/bad.jar",
                "url": "%s/bad.jar",
                "sha256": "0000000000000000000000000000000000000000000000000000000000000000"
              }]
            }
            """.formatted(base);
        server.createContext("/manifest.json", ex -> {
            byte[] b = manifest.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        try {
            PackConfig cfg = new PackConfig(base + "/manifest.json", "default", true, false, false, List.of());
            assertThrows(IOException.class, () ->
                new PackSyncer().sync(tempDir.resolve("mc2"), cfg, "client", ProgressWindow.openIfSupported(false, "t")));
        } finally {
            server.stop(0);
        }
    }
}
