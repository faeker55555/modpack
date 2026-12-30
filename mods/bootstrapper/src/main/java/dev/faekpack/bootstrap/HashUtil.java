package dev.faekpack.bootstrap;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public final class HashUtil {
    private static final HexFormat HEX = HexFormat.of();

    private HashUtil() {}

    public static String digest(Path file, String algorithm) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance(algorithm);
            byte[] buf = new byte[65536];
            try (InputStream in = Files.newInputStream(file)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    md.update(buf, 0, n);
                }
            }
            return HEX.formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Missing digest algorithm: " + algorithm, e);
        }
    }

    public static boolean matches(Path file, String sha512, String sha256) throws IOException {
        if (!Files.isRegularFile(file)) return false;
        if (sha512 != null && !sha512.isBlank()) {
            return digest(file, "SHA-512").equalsIgnoreCase(sha512.trim());
        }
        if (sha256 != null && !sha256.isBlank()) {
            return digest(file, "SHA-256").equalsIgnoreCase(sha256.trim());
        }
        return true;
    }

    public static String preferredHash(Path file, String sha512, String sha256) throws IOException {
        if (sha512 != null && !sha512.isBlank()) return "sha512:" + digest(file, "SHA-512");
        return "sha256:" + digest(file, "SHA-256");
    }
}
