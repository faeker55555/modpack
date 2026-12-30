package dev.faekpack.bootstrap;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record PackManifest(
    int schemaVersion,
    String packId,
    String packName,
    String packVersion,
    String minecraft,
    String neoforge,
    Map<String, String> profiles,
    List<Entry> entries
) {
    public record Entry(
        String id,
        String name,
        String kind,
        String targetPath,
        String url,
        String sha256,
        String sha512,
        long size,
        String side,
        List<String> profiles,
        boolean overwrite,
        boolean optional
    ) {
        public boolean matchesProfile(String activeProfile) {
            if (profiles.isEmpty()) return true;
            return profiles.contains(activeProfile);
        }

        public boolean matchesSide(String currentSide) {
            if (side == null || side.isBlank() || "both".equalsIgnoreCase(side)) return true;
            return side.equalsIgnoreCase(currentSide);
        }
    }

    public static PackManifest parse(String json) {
        Map<String, Object> root = JsonMini.parseObject(json);
        int schemaVersion = (int) JsonMini.asLong(root.get("schemaVersion"), 1);
        String packId = JsonMini.asString(root.get("packId"), "faekpack");
        String packName = JsonMini.asString(root.get("packName"), "FaekPack");
        String packVersion = JsonMini.asString(root.get("packVersion"), "0.1.0");
        String minecraft = JsonMini.asString(root.get("minecraft"), "1.21.1");
        String neoforge = JsonMini.asString(root.get("neoforge"), "21.1.268");

        Map<String, String> profiles = new LinkedHashMap<>();
        for (var e : JsonMini.asMap(root.get("profiles")).entrySet()) {
            profiles.put(e.getKey(), JsonMini.asString(e.getValue(), ""));
        }

        List<Entry> entries = new ArrayList<>();
        for (Object raw : JsonMini.asList(root.get("entries"))) {
            Map<String, Object> m = JsonMini.asMap(raw);
            List<String> entryProfiles = new ArrayList<>();
            for (Object p : JsonMini.asList(m.get("profiles"))) {
                if (p instanceof String s && !s.isBlank()) entryProfiles.add(s);
            }
            entries.add(new Entry(
                requireNonBlank(JsonMini.asString(m.get("id"), ""), "entry.id"),
                JsonMini.asString(m.get("name"), JsonMini.asString(m.get("id"), "")),
                JsonMini.asString(m.get("kind"), "mod"),
                requireNonBlank(JsonMini.asString(m.get("targetPath"), ""), "entry.targetPath"),
                requireNonBlank(JsonMini.asString(m.get("url"), ""), "entry.url"),
                JsonMini.asString(m.get("sha256"), ""),
                JsonMini.asString(m.get("sha512"), ""),
                JsonMini.asLong(m.get("size"), -1L),
                JsonMini.asString(m.get("side"), "both"),
                List.copyOf(entryProfiles),
                JsonMini.asBoolean(m.get("overwrite"), true),
                JsonMini.asBoolean(m.get("optional"), false)
            ));
        }
        return new PackManifest(schemaVersion, packId, packName, packVersion, minecraft, neoforge, Map.copyOf(profiles), List.copyOf(entries));
    }

    private static String requireNonBlank(String val, String field) {
        if (val == null || val.isBlank()) {
            throw new IllegalArgumentException("Missing required manifest field: " + field);
        }
        return val;
    }
}
