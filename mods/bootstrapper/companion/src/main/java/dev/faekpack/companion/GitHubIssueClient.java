package dev.faekpack.companion;

import net.minecraft.client.Minecraft;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLPaths;

import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class GitHubIssueClient {
    public record IssueResult(int number, String htmlUrl, String mediaUrl) {}

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    public IssueResult submitIssue(
        IssueCatcherConfig cfg,
        String token,
        String title,
        String component,
        String notes,
        Path mediaFile,
        String diagnosticsText
    ) throws Exception {
        if (token == null || token.isBlank()) {
            throw new IllegalStateException("No GitHub token found. Run `gh auth login`, set GITHUB_TOKEN, or paste a token.");
        }
        String mediaUrl = null;
        boolean isVideo = false;
        long sizeBytes = 0;

        if (mediaFile != null && Files.exists(mediaFile)) {
            sizeBytes = Files.size(mediaFile);
            isVideo = mediaFile.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".mp4");
            ensureBranch(token, cfg.repoOwner, cfg.repoName, cfg.mediaBranch);
            String stamp = TS.format(Instant.now());
            String remotePath = "issues/" + stamp + "-" + mediaFile.getFileName().toString();
            byte[] data = Files.readAllBytes(mediaFile);
            putFile(token, cfg.repoOwner, cfg.repoName, cfg.mediaBranch, remotePath, data,
                "Add in-game issue media " + mediaFile.getFileName());
            mediaUrl = "https://raw.githubusercontent.com/" + cfg.repoOwner + "/" + cfg.repoName
                + "/" + cfg.mediaBranch + "/" + remotePath;
        }

        StringBuilder body = new StringBuilder();
        body.append("**Component:** `").append(component).append("`\n\n");
        if (notes != null && !notes.isBlank()) {
            body.append("### Description\n").append(notes.trim()).append("\n\n");
        }
        if (mediaUrl != null) {
            body.append("### Captured Media\n");
            if (isVideo) {
                double mb = sizeBytes / (1024.0 * 1024.0);
                String blobUrl = mediaUrl.replace("https://raw.githubusercontent.com/" + cfg.repoOwner + "/" + cfg.repoName + "/",
                    "https://github.com/" + cfg.repoOwner + "/" + cfg.repoName + "/blob/");
                body.append(String.format(Locale.ROOT, "- **MP4 Recording (%.2f MB):** [View / Download MP4](%s?raw=true) ([blob](%s))\n\n", mb, mediaUrl, blobUrl));
            } else {
                body.append("![").append(mediaFile.getFileName()).append("](").append(mediaUrl).append(")\n\n");
            }
        }
        if (diagnosticsText != null && !diagnosticsText.isBlank()) {
            body.append("<details>\n<summary>Environment & latest.log tail</summary>\n\n")
                .append(diagnosticsText)
                .append("\n</details>\n");
        }

        String cleanTitle = (title == null || title.isBlank()) ? "[In-Game Bug]: Issue report" : title.trim();
        String payload = "{"
            + "\"title\":\"" + jsonEsc(cleanTitle) + "\","
            + "\"body\":\"" + jsonEsc(body.toString()) + "\","
            + "\"labels\":[\"bug\"]"
            + "}";

        HttpRequest req = apiBuilder("https://api.github.com/repos/" + cfg.repoOwner + "/" + cfg.repoName + "/issues", token)
            .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
            .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("GitHub issue API HTTP " + resp.statusCode() + ": " + trimErr(resp.body(), token));
        }
        String respBody = resp.body();
        String htmlUrl = jsonStr(respBody, "html_url");
        int num = jsonInt(respBody, "number");
        return new IssueResult(num, htmlUrl != null ? htmlUrl : "", mediaUrl);
    }

    private void ensureBranch(String token, String owner, String repo, String branch) throws Exception {
        String refUrl = "https://api.github.com/repos/" + owner + "/" + repo + "/git/ref/heads/" + branch;
        HttpResponse<String> check = http.send(apiBuilder(refUrl, token).GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (check.statusCode() == 200) return;
        if (check.statusCode() != 404) {
            throw new IllegalStateException("Branch check HTTP " + check.statusCode() + ": " + trimErr(check.body(), token));
        }
        // Create an orphan branch via Git Data API so main branch history stays clean
        String blobJson = "{\"content\":\"FaekPack in-game issue media branch\\n\",\"encoding\":\"utf-8\"}";
        HttpResponse<String> blobResp = http.send(
            apiBuilder("https://api.github.com/repos/" + owner + "/" + repo + "/git/blobs", token)
                .POST(HttpRequest.BodyPublishers.ofString(blobJson, StandardCharsets.UTF_8)).build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (blobResp.statusCode() < 200 || blobResp.statusCode() >= 300) {
            throw new IllegalStateException("Create blob HTTP " + blobResp.statusCode() + ": " + trimErr(blobResp.body(), token));
        }
        String blobSha = jsonStr(blobResp.body(), "sha");

        String treeJson = "{\"tree\":[{\"path\":\"README.md\",\"mode\":\"100644\",\"type\":\"blob\",\"sha\":\"" + blobSha + "\"}]}";
        HttpResponse<String> treeResp = http.send(
            apiBuilder("https://api.github.com/repos/" + owner + "/" + repo + "/git/trees", token)
                .POST(HttpRequest.BodyPublishers.ofString(treeJson, StandardCharsets.UTF_8)).build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (treeResp.statusCode() < 200 || treeResp.statusCode() >= 300) {
            throw new IllegalStateException("Create tree HTTP " + treeResp.statusCode() + ": " + trimErr(treeResp.body(), token));
        }
        String treeSha = jsonStr(treeResp.body(), "sha");

        String commitJson = "{\"message\":\"Initialize issue-media branch\",\"tree\":\"" + treeSha + "\",\"parents\":[]}";
        HttpResponse<String> commitResp = http.send(
            apiBuilder("https://api.github.com/repos/" + owner + "/" + repo + "/git/commits", token)
                .POST(HttpRequest.BodyPublishers.ofString(commitJson, StandardCharsets.UTF_8)).build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (commitResp.statusCode() < 200 || commitResp.statusCode() >= 300) {
            throw new IllegalStateException("Create commit HTTP " + commitResp.statusCode() + ": " + trimErr(commitResp.body(), token));
        }
        String commitSha = jsonStr(commitResp.body(), "sha");

        String createRefJson = "{\"ref\":\"refs/heads/" + jsonEsc(branch) + "\",\"sha\":\"" + commitSha + "\"}";
        HttpResponse<String> createRefResp = http.send(
            apiBuilder("https://api.github.com/repos/" + owner + "/" + repo + "/git/refs", token)
                .POST(HttpRequest.BodyPublishers.ofString(createRefJson, StandardCharsets.UTF_8)).build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (createRefResp.statusCode() < 200 || createRefResp.statusCode() >= 300) {
            throw new IllegalStateException("Create ref HTTP " + createRefResp.statusCode() + ": " + trimErr(createRefResp.body(), token));
        }
    }

    private void putFile(String token, String owner, String repo, String branch, String remotePath, byte[] bytes, String msg) throws Exception {
        String b64 = Base64.getEncoder().encodeToString(bytes);
        String body = "{\"message\":\"" + jsonEsc(msg) + "\",\"content\":\"" + b64 + "\",\"branch\":\"" + jsonEsc(branch) + "\"}";
        HttpRequest req = apiBuilder("https://api.github.com/repos/" + owner + "/" + repo + "/contents/" + remotePath, token)
            .PUT(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("Upload media HTTP " + resp.statusCode() + ": " + trimErr(resp.body(), token));
        }
    }

    public static String collectDiagnostics(Minecraft mc, String tokenToScrub) {
        StringBuilder sb = new StringBuilder();
        sb.append("- **OS / Arch / Java:** ").append(System.getProperty("os.name"))
            .append(" ").append(System.getProperty("os.arch"))
            .append(" / Java ").append(System.getProperty("java.version")).append("\n");
        sb.append("- **NeoForge:** ").append(ModList.get().getModContainerById("neoforge").map(c -> c.getModInfo().getVersion().toString()).orElse("unknown")).append("\n");
        sb.append("- **Loaded Mods:** ").append(ModList.get().size()).append("\n");
        if (mc != null && mc.player != null && mc.level != null) {
            sb.append(String.format(Locale.ROOT, "- **Position:** `%s` `(%.1f, %.1f, %.1f)` yaw `%.1f` pitch `%.1f`\n",
                mc.level.dimension().location(), mc.player.getX(), mc.player.getY(), mc.player.getZ(),
                mc.player.getYRot(), mc.player.getXRot()));
        }
        try {
            Path sync = FMLPaths.GAMEDIR.get().resolve(".faekpack").resolve("last-sync.json");
            if (Files.exists(sync)) {
                sb.append("- **Last Sync:** `").append(Files.readString(sync, StandardCharsets.UTF_8).replaceAll("\\s+", " ").trim()).append("`\n");
            }
        } catch (Exception ignored) {
        }
        try {
            if (ModList.get().isLoaded("texelrt")) {
                Class<?> modCls = Class.forName("dev.texelrt.TexelRtMod");
                Object ctrl = modCls.getMethod("controller").invoke(null);
                if (ctrl != null) {
                    Method isEnabled = ctrl.getClass().getMethod("isEnabled");
                    Method perfHud = ctrl.getClass().getMethod("perfHud");
                    Object on = isEnabled.invoke(ctrl);
                    String[] hud = (String[]) perfHud.invoke(ctrl);
                    sb.append("- **TexelRT Active:** ").append(on).append("\n");
                    if (hud != null) {
                        sb.append("- **TexelRT HUD:** `").append(String.join(" | ", hud)).append("`\n");
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        Path logPath = FMLPaths.GAMEDIR.get().resolve("logs").resolve("latest.log");
        if (Files.exists(logPath)) {
            try {
                List<String> lines = Files.readAllLines(logPath, StandardCharsets.UTF_8);
                int from = Math.max(0, lines.size() - 60);
                String tail = String.join("\n", lines.subList(from, lines.size()));
                if (tail.length() > 5000) tail = tail.substring(tail.length() - 5000);
                if (tokenToScrub != null && !tokenToScrub.isEmpty()) tail = tail.replace(tokenToScrub, "<redacted>");
                sb.append("\n```\n").append(tail).append("\n```\n");
            } catch (Exception ignored) {
            }
        }
        return sb.toString();
    }

    private static HttpRequest.Builder apiBuilder(String url, String token) {
        return HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(60))
            .header("Authorization", "Bearer " + token)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("Content-Type", "application/json")
            .header("User-Agent", "FaekPack-IssueCatcher/0.1");
    }

    private static String trimErr(String body, String token) {
        if (body == null) return "";
        String s = body.replaceAll("\\s+", " ").trim();
        if (token != null && !token.isEmpty()) s = s.replace(token, "<redacted>");
        return s.length() > 300 ? s.substring(0, 300) : s;
    }

    private static String jsonEsc(String s) {
        StringBuilder out = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        return out.toString();
    }

    private static String jsonStr(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    private static int jsonInt(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\\d+)").matcher(json);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }
}
