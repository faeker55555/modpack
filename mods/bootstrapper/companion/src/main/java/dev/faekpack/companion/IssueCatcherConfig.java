package dev.faekpack.companion;

import net.neoforged.fml.loading.FMLPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class IssueCatcherConfig {
    private static final Logger LOG = LoggerFactory.getLogger("FaekPack-IssueCatcher");

    public String repoOwner = "faeker55555";
    public String repoName = "modpack";
    public String mediaBranch = "issue-media";
    public int fps = 30;
    public int maxDurationSec = 30;
    public String ffmpegPath = "";

    public static Path baseDir() {
        return FMLPaths.GAMEDIR.get().resolve(".faekpack");
    }

    public static Path issuesDir() {
        return baseDir().resolve("issues");
    }

    public static Path configFile() {
        return baseDir().resolve("issue-catcher.json");
    }

    public static Path tokenFile() {
        return baseDir().resolve("github-token");
    }

    public static IssueCatcherConfig load() {
        IssueCatcherConfig cfg = new IssueCatcherConfig();
        Path p = configFile();
        try {
            if (Files.exists(p)) {
                String raw = Files.readString(p, StandardCharsets.UTF_8);
                String owner = str(raw, "repoOwner");
                if (owner != null && !owner.isBlank()) cfg.repoOwner = owner;
                String repo = str(raw, "repoName");
                if (repo != null && !repo.isBlank()) cfg.repoName = repo;
                String branch = str(raw, "mediaBranch");
                if (branch != null && !branch.isBlank()) cfg.mediaBranch = branch;
                Integer fps = num(raw, "fps");
                if (fps != null && fps >= 5 && fps <= 60) cfg.fps = fps;
                Integer maxS = num(raw, "maxDurationSec");
                if (maxS != null && maxS >= 5 && maxS <= 120) cfg.maxDurationSec = maxS;
                String ff = str(raw, "ffmpegPath");
                if (ff != null) cfg.ffmpegPath = ff;
            } else {
                cfg.save();
            }
        } catch (Exception e) {
            LOG.warn("Failed to load {}: {}", p, e.getMessage());
        }
        return cfg;
    }

    public void save() {
        try {
            Files.createDirectories(baseDir());
            String json = "{\n"
                + "  \"repoOwner\": \"" + esc(repoOwner) + "\",\n"
                + "  \"repoName\": \"" + esc(repoName) + "\",\n"
                + "  \"mediaBranch\": \"" + esc(mediaBranch) + "\",\n"
                + "  \"fps\": " + fps + ",\n"
                + "  \"maxDurationSec\": " + maxDurationSec + ",\n"
                + "  \"ffmpegPath\": \"" + esc(ffmpegPath) + "\"\n"
                + "}\n";
            Files.writeString(configFile(), json, StandardCharsets.UTF_8);
        } catch (Exception e) {
            LOG.warn("Failed to save issue-catcher config: {}", e.getMessage());
        }
    }

    public static void saveToken(String token) throws Exception {
        Files.createDirectories(baseDir());
        Path tf = tokenFile();
        Files.writeString(tf, token.trim() + "\n", StandardCharsets.UTF_8);
        try {
            Set<PosixFilePermission> perms = EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
            Files.setPosixFilePermissions(tf, perms);
        } catch (UnsupportedOperationException ignored) {
        }
    }

    public static String resolveToken() {
        try {
            Path tf = tokenFile();
            if (Files.exists(tf)) {
                String t = Files.readString(tf, StandardCharsets.UTF_8).trim();
                if (!t.isEmpty()) return t;
            }
        } catch (Exception ignored) {
        }
        String env = System.getenv("GITHUB_TOKEN");
        if (env != null && !env.isBlank()) return env.trim();
        env = System.getenv("GH_TOKEN");
        if (env != null && !env.isBlank()) return env.trim();
        return detectGhCliToken();
    }

    public static String tokenSource() {
        try {
            Path tf = tokenFile();
            if (Files.exists(tf) && !Files.readString(tf, StandardCharsets.UTF_8).trim().isEmpty()) {
                return "saved token (.faekpack/github-token)";
            }
        } catch (Exception ignored) {
        }
        if (System.getenv("GITHUB_TOKEN") != null && !System.getenv("GITHUB_TOKEN").isBlank()) return "env GITHUB_TOKEN";
        if (System.getenv("GH_TOKEN") != null && !System.getenv("GH_TOKEN").isBlank()) return "env GH_TOKEN";
        if (detectGhCliToken() != null) return "gh CLI (logged in)";
        return null;
    }

    public static String detectGhCliToken() {
        for (String bin : List.of("gh", "/usr/bin/gh", "/usr/local/bin/gh", "/opt/homebrew/bin/gh")) {
            try {
                Process p = new ProcessBuilder(bin, "auth", "token")
                    .redirectErrorStream(true)
                    .start();
                boolean ok = p.waitFor(3, TimeUnit.SECONDS);
                if (!ok) {
                    p.destroyForcibly();
                    continue;
                }
                if (p.exitValue() == 0) {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                        String line = br.readLine();
                        if (line != null && !line.isBlank()) return line.trim();
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    public String resolveFfmpeg() {
        if (ffmpegPath != null && !ffmpegPath.isBlank()) {
            Path p = Path.of(ffmpegPath);
            if (Files.isExecutable(p)) return ffmpegPath;
        }
        for (String cand : List.of("ffmpeg", "/usr/bin/ffmpeg", "/usr/local/bin/ffmpeg", "/opt/homebrew/bin/ffmpeg", "C:\\ffmpeg\\bin\\ffmpeg.exe")) {
            if (!cand.equals("ffmpeg") && !Files.exists(Path.of(cand))) continue;
            try {
                Process p = new ProcessBuilder(cand, "-version").redirectErrorStream(true).start();
                if (p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0) return cand;
                p.destroyForcibly();
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static String str(String raw, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"").matcher(raw);
        return m.find() ? m.group(1) : null;
    }

    private static Integer num(String raw, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\\d+)").matcher(raw);
        return m.find() ? Integer.parseInt(m.group(1)) : null;
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
