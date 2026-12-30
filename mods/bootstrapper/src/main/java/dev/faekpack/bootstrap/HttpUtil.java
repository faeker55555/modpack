package dev.faekpack.bootstrap;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;

public final class HttpUtil {
    private static final String USER_AGENT = "FaekPack-Bootstrapper/0.1.0 (+https://github.com/faeker55555/modpack)";

    private final HttpClient client;

    public HttpUtil() {
        this.client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build();
    }

    public record TextFetchResult(boolean notModified, String body, String etag) {}

    @FunctionalInterface
    public interface ProgressListener {
        void onProgress(long bytesRead, long totalBytes);
    }

    public TextFetchResult fetchText(String url, String previousEtag) throws IOException, InterruptedException {
        URI uri = parseUri(url);
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            String body = Files.readString(Path.of(uri), StandardCharsets.UTF_8);
            return new TextFetchResult(false, body, "");
        }
        IOException lastErr = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(25))
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json, text/plain;q=0.9, */*;q=0.8")
                    .GET();
                if (previousEtag != null && !previousEtag.isBlank()) {
                    b.header("If-None-Match", previousEtag);
                }
                HttpResponse<String> resp = client.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() == 304) {
                    return new TextFetchResult(true, "", previousEtag);
                }
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    String etag = resp.headers().firstValue("ETag").orElse("");
                    return new TextFetchResult(false, resp.body(), etag);
                }
                throw new IOException("HTTP " + resp.statusCode() + " fetching " + url);
            } catch (IOException e) {
                lastErr = e;
                if (attempt < 3) Thread.sleep(400L * attempt);
            }
        }
        throw lastErr;
    }

    public void downloadFile(String url, Path destPart, ProgressListener listener) throws IOException, InterruptedException {
        URI uri = parseUri(url);
        Files.createDirectories(destPart.getParent());
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            Path src = Path.of(uri);
            long size = Files.size(src);
            Files.copy(src, destPart, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            if (listener != null) listener.onProgress(size, size);
            return;
        }
        IOException lastErr = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(120))
                    .header("User-Agent", USER_AGENT)
                    .GET()
                    .build();
                HttpResponse<InputStream> resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    try (InputStream errIn = resp.body()) {
                        errIn.readNBytes(512);
                    }
                    throw new IOException("HTTP " + resp.statusCode() + " downloading " + url);
                }
                long total = resp.headers().firstValueAsLong("Content-Length").orElse(-1L);
                long readTotal = 0L;
                byte[] buf = new byte[65536];
                try (InputStream in = resp.body(); OutputStream out = Files.newOutputStream(destPart)) {
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                        readTotal += n;
                        if (listener != null) listener.onProgress(readTotal, total);
                    }
                }
                return;
            } catch (IOException e) {
                lastErr = e;
                Files.deleteIfExists(destPart);
                if (attempt < 3) Thread.sleep(600L * attempt);
            }
        }
        throw lastErr;
    }

    private static URI parseUri(String url) {
        if (!url.contains("://")) {
            return Path.of(url).toAbsolutePath().normalize().toUri();
        }
        return URI.create(url);
    }
}
