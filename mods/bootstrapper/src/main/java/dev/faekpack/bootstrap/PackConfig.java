package dev.faekpack.bootstrap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record PackConfig(
    String manifestUrl,
    String profile,
    boolean autoSync,
    boolean offline,
    boolean showProgressWindow,
    List<String> ignoredIds
) {
    public static final String DEFAULT_MANIFEST_URL =
        "https://raw.githubusercontent.com/faeker55555/modpack/main/pack/manifest.json";

    public static PackConfig defaults() {
        return new PackConfig(DEFAULT_MANIFEST_URL, "default", true, false, true, List.of());
    }

    public static PackConfig loadOrCreate(Path gameDir) throws IOException {
        Path cfgPath = gameDir.resolve("config").resolve("faekpack-bootstrap.json");
        if (!Files.exists(cfgPath)) {
            PackConfig cfg = defaults();
            cfg.save(gameDir);
            return cfg;
        }
        Map<String, Object> m = JsonMini.parseObject(Files.readString(cfgPath, StandardCharsets.UTF_8));
        List<String> ignored = new ArrayList<>();
        for (Object item : JsonMini.asList(m.get("ignoredIds"))) {
            if (item instanceof String s && !s.isBlank()) ignored.add(s);
        }
        return new PackConfig(
            JsonMini.asString(m.get("manifestUrl"), DEFAULT_MANIFEST_URL),
            JsonMini.asString(m.get("profile"), "default"),
            JsonMini.asBoolean(m.get("autoSync"), true),
            JsonMini.asBoolean(m.get("offline"), false),
            JsonMini.asBoolean(m.get("showProgressWindow"), true),
            List.copyOf(ignored)
        );
    }

    public void save(Path gameDir) throws IOException {
        Path cfgPath = gameDir.resolve("config").resolve("faekpack-bootstrap.json");
        Files.createDirectories(cfgPath.getParent());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("manifestUrl", manifestUrl);
        m.put("profile", profile);
        m.put("autoSync", autoSync);
        m.put("offline", offline);
        m.put("showProgressWindow", showProgressWindow);
        m.put("ignoredIds", ignoredIds);
        Files.writeString(cfgPath, JsonMini.stringify(m), StandardCharsets.UTF_8);
    }

    public PackConfig withProfile(String newProfile) {
        return new PackConfig(manifestUrl, newProfile, autoSync, offline, showProgressWindow, ignoredIds);
    }
}
