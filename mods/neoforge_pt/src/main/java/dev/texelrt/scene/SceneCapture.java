package dev.texelrt.scene;

import dev.texelrt.vk.FrameParams;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * A captured TexelRT scene: everything the renderer needs to draw frames of a real world without Minecraft.
 *
 * <p>The mod writes one file per capture (default key F7, or the options screen button): the meshed 16^3 sections in
 * the same 32-byte vertex layout the GPU uses, the block texture atlas, the camera and the full {@link FrameParams}
 * off that moment (sun, sky, fog, labPBR/water/glass flags, quality settings). The headless benchmark
 * ({@code dev.texelrt.harness.CaptureBench}) reads such a file and measures frame times on the same geometry and
 * camera, so two versions of the tracer can be compared on a real scene instead of a synthetic preset.
 *
 * <p>File layout (little endian, GZIP compressed): magic {@code RTELCAP1}, version, name, dimension, capture time,
 * the frame parameters, the atlas (PNG), the section count and then per section: key, section coordinates, opaque and
 * cutout triangle counts, vertex byte count and the vertex data.
 */
public final class SceneCapture {
    public static final String MAGIC = "RTELCAP1";
    public static final int VERSION = 2;   // 2 (s-0367): water medium fields after the fog fields; version 1 files still load
    public static final int VERTEX_SIZE = 32;
    /** Sanity limits for reading files from disk. */
    public static final int MAX_SECTIONS = 16384;
    private static final long MAX_VERTEX_BYTES = 512L << 20;

    /** One 16^3 section: origin (sx<<4, sy<<4, sz<<4), triangle counts and the triangle-list vertex data. */
    public static final class Section {
        public long key;
        public int sx, sy, sz;
        public int nOpaque, nCutout;
        /** (nOpaque + nCutout) * 3 vertices of {@link #VERTEX_SIZE} bytes, opaque triangles first. */
        public ByteBuffer verts;

        public int triangles() { return nOpaque + nCutout; }

        public int vertexCount() { return triangles() * 3; }
    }

    public String name = "scene";
    public String dimension = "";
    public long createdEpochMs = System.currentTimeMillis();
    /** Camera, sun, sky, fog, quality flags and quality settings of the captured frame. */
    public FrameParams params = new FrameParams();
    public int atlasW, atlasH;
    /** The block atlas of the captured frame as PNG (row 0 = top), or null when none was stored. */
    public byte[] atlasPng;
    /** labPBR normal / specular atlases of the captured frame (same size as the block atlas), null when absent. */
    public byte[] pbrNormalPng, pbrSpecPng;
    public final List<Section> sections = new ArrayList<>();

    public long vertexBytes() {
        long n = 0;
        for (Section s : sections) n += (long) s.vertexCount() * VERTEX_SIZE;
        return n;
    }

    public int triangles() {
        int n = 0;
        for (Section s : sections) n += s.triangles();
        return n;
    }

    /** Decodes the stored block atlas into a direct RGBA8 buffer (row 0 = top) or null. */
    public ByteBuffer atlasRgba() throws IOException {
        return decodePng(atlasPng, atlasW, atlasH);
    }

    /** Decodes the stored labPBR normal atlas (direct RGBA8) or null. */
    public ByteBuffer pbrNormalRgba() throws IOException {
        return decodePng(pbrNormalPng, atlasW, atlasH);
    }

    /** Decodes the stored labPBR specular atlas (direct RGBA8) or null. */
    public ByteBuffer pbrSpecRgba() throws IOException {
        return decodePng(pbrSpecPng, atlasW, atlasH);
    }

    private static ByteBuffer decodePng(byte[] png, int w, int h) throws IOException {
        if (png == null || w <= 0 || h <= 0) return null;
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(png));
        if (img == null) return null;
        if (img.getWidth() != w || img.getHeight() != h) {
            throw new IOException("atlas size mismatch: header " + w + "x" + h + ", png " + img.getWidth() + "x" + img.getHeight());
        }
        ByteBuffer out = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.LITTLE_ENDIAN);
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            img.getRGB(0, y, w, 1, row, 0, w);
            for (int x = 0; x < w; x++) {
                int c = row[x];
                out.put((byte) (c >> 16)).put((byte) (c >> 8)).put((byte) c).put((byte) (c >>> 24));
            }
        }
        out.flip();
        return out;
    }

    /** Encodes a direct RGBA8 buffer (row 0 = top) as PNG, keeping the alpha channel (labPBR uses it). */
    public static byte[] pngFromRgbaAlpha(ByteBuffer rgba, int w, int h) throws IOException {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        ByteBuffer src = rgba.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int i = (y * w + x) * 4;
                row[x] = ((src.get(i + 3) & 0xFF) << 24) | ((src.get(i) & 0xFF) << 16) | ((src.get(i + 1) & 0xFF) << 8) | (src.get(i + 2) & 0xFF);
            }
            img.setRGB(0, y, w, 1, row, 0, w);
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream(1 << 16);
        ImageIO.write(img, "png", bos);
        return bos.toByteArray();
    }

    // ------------------------------------------------------------------ write / read
    public void write(Path file) throws IOException {
        Path abs = file.toAbsolutePath();
        if (abs.getParent() != null) Files.createDirectories(abs.getParent());
        List<Section> ordered = new ArrayList<>(sections);
        ordered.sort(Comparator.comparingLong(s -> s.key));
        try (DataOutputStream o = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(abs), 1 << 16), 1 << 16))) {
            o.write(MAGIC.getBytes(StandardCharsets.US_ASCII));
            o.writeInt(VERSION);
            writeStr(o, name);
            writeStr(o, dimension);
            o.writeLong(createdEpochMs);
            writeParams(o, params);
            o.writeInt(params.waterSteps);
            o.writeInt(params.waterSunSamples);
            o.writeBoolean(params.waterVanilla);
            o.writeBoolean(params.waterRefraction);
            o.writeFloat(params.waterDensity);
            o.writeFloat(params.waterReflectScale);
            o.writeInt(atlasW);
            o.writeInt(atlasH);
            writeBlob(o, atlasPng);
            writeBlob(o, pbrNormalPng);
            writeBlob(o, pbrSpecPng);
            o.writeInt(ordered.size());
            for (Section s : ordered) {
                o.writeLong(s.key);
                o.writeInt(s.sx);
                o.writeInt(s.sy);
                o.writeInt(s.sz);
                o.writeInt(s.nOpaque);
                o.writeInt(s.nCutout);
                int bytes = s.vertexCount() * VERTEX_SIZE;
                o.writeInt(bytes);
                if (bytes > 0) {
                    byte[] chunk = new byte[bytes];
                    ByteBuffer src = s.verts.duplicate().order(ByteOrder.LITTLE_ENDIAN);
                    src.position(0).limit(Math.min(bytes, src.capacity()));
                    src.get(chunk, 0, Math.min(bytes, src.remaining()));
                    o.write(chunk);
                }
            }
        }
    }

    public static SceneCapture read(Path file) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file)), 1 << 16))) {
            byte[] magic = new byte[MAGIC.length()];
            in.readFully(magic);
            if (!MAGIC.equals(new String(magic, StandardCharsets.US_ASCII))) throw new IOException("not a TexelRT scene capture: " + file);
            int version = in.readInt();
            if (version < 1 || version > VERSION) throw new IOException("unsupported capture version " + version + " (this build reads 1.." + VERSION + ")");
            SceneCapture c = new SceneCapture();
            c.name = readStr(in);
            c.dimension = readStr(in);
            c.createdEpochMs = in.readLong();
            c.params = readParams(in);
            if (version >= 2) {
                c.params.waterSteps = in.readInt();
                c.params.waterSunSamples = in.readInt();
                c.params.waterVanilla = in.readBoolean();
                c.params.waterRefraction = in.readBoolean();
                c.params.waterDensity = in.readFloat();
                c.params.waterReflectScale = in.readFloat();
            }
            c.atlasW = in.readInt();
            c.atlasH = in.readInt();
            c.atlasPng = readBlob(in, "block atlas");
            c.pbrNormalPng = readBlob(in, "labPBR normal atlas");
            c.pbrSpecPng = readBlob(in, "labPBR specular atlas");
            int n = in.readInt();
            if (n < 0 || n > MAX_SECTIONS) throw new IOException("implausible section count: " + n);
            long totalBytes = 0;
            for (int i = 0; i < n; i++) {
                Section s = new Section();
                s.key = in.readLong();
                s.sx = in.readInt();
                s.sy = in.readInt();
                s.sz = in.readInt();
                s.nOpaque = in.readInt();
                s.nCutout = in.readInt();
                int bytes = in.readInt();
                if (bytes < 0 || s.nOpaque < 0 || s.nCutout < 0) throw new IOException("corrupt section header at " + i);
                if (bytes != s.vertexCount() * VERTEX_SIZE) throw new IOException("section " + i + ": vertex byte count does not match its triangle counts");
                totalBytes += bytes;
                if (totalBytes > MAX_VERTEX_BYTES) throw new IOException("capture too large (> " + (MAX_VERTEX_BYTES >> 20) + " MB of vertices)");
                ByteBuffer buf = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
                byte[] chunk = new byte[bytes];
                in.readFully(chunk);
                buf.put(chunk).flip();
                s.verts = buf;
                c.sections.add(s);
            }
            return c;
        } catch (EOFException e) {
            throw new IOException("truncated scene capture: " + file, e);
        }
    }

    public static String describe(SceneCapture c) {
        return String.format(java.util.Locale.ROOT, "%s (%s): %d sections, %,d triangles, %.1f MB vertices, atlas %dx%d, captured %s",
            c.name, c.dimension.isEmpty() ? "?" : c.dimension, c.sections.size(), c.triangles(), c.vertexBytes() / 1048576.0,
            c.atlasW, c.atlasH, java.time.Instant.ofEpochMilli(c.createdEpochMs));
    }

    // ------------------------------------------------------------------ field helpers
    private static void writeBlob(DataOutputStream o, byte[] b) throws IOException {
        o.writeInt(b == null ? 0 : b.length);
        if (b != null) o.write(b);
    }

    private static byte[] readBlob(DataInputStream in, String what) throws IOException {
        int len = in.readInt();
        if (len == 0) return null;
        if (len < 0 || len > (64 << 20)) throw new IOException(what + ": implausible PNG size " + len);
        byte[] b = new byte[len];
        in.readFully(b);
        return b;
    }

    private static void writeStr(DataOutputStream o, String s) throws IOException {
        byte[] b = (s == null ? "" : s).getBytes(StandardCharsets.UTF_8);
        o.writeInt(b.length);
        o.write(b);
    }

    private static String readStr(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > 4096) throw new IOException("bad string length " + n);
        byte[] b = new byte[n];
        in.readFully(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    private static void writeVec(DataOutputStream o, float[] v) throws IOException {
        o.writeFloat(v[0]);
        o.writeFloat(v[1]);
        o.writeFloat(v[2]);
    }

    private static float[] readVec(DataInputStream in) throws IOException {
        return new float[]{in.readFloat(), in.readFloat(), in.readFloat()};
    }

    /** The complete {@link FrameParams} of the captured frame (all fields, so a benchmark can reproduce it exactly). */
    public static void writeParams(DataOutputStream o, FrameParams p) throws IOException {
        o.writeDouble(p.camX);
        o.writeDouble(p.camY);
        o.writeDouble(p.camZ);
        writeVec(o, p.right);
        writeVec(o, p.up);
        writeVec(o, p.forward);
        o.writeFloat(p.tanHalfFovY);
        writeVec(o, p.lightDir);
        writeVec(o, p.lightColor);
        o.writeFloat(p.dayFactor);
        o.writeFloat(p.skyIntensity);
        o.writeFloat(p.exposure);
        o.writeFloat(p.emissionScale);
        o.writeFloat(p.texelsPerBlock);
        o.writeFloat(p.historyCap);
        o.writeInt(p.bounces);
        o.writeInt(p.pathsPerTexel);
        o.writeBoolean(p.adaptive);
        o.writeInt(p.adaptiveMaxPaths);
        o.writeFloat(p.adaptiveTarget);
        o.writeInt(p.adaptiveProbePeriod);
        o.writeInt(p.adaptiveHorizon);
        o.writeFloat(p.adaptiveOutlierK);
        o.writeFloat(p.adaptiveBudgetMs);
        o.writeBoolean(p.adaptiveMotionThrottle);
        o.writeInt(p.debugView);
        o.writeDouble(p.maxDistance);
        o.writeInt(p.pbrFlags);
        o.writeFloat(p.normalStrength);
        o.writeFloat(p.aoStrength);
        o.writeFloat(p.reflectionStrength);
        o.writeFloat(p.time);
        o.writeBoolean(p.submerged);
        o.writeBoolean(p.lavaSubmerged);
        o.writeBoolean(p.mis);
        o.writeBoolean(p.spatialReuse);
        o.writeFloat(p.fogDensity);
        o.writeFloat(p.fogCaveMul);
        o.writeFloat(p.fogBaseY);
        o.writeInt(p.fogSteps);
        o.writeBoolean(p.fogCache);
        o.writeBoolean(p.fogTrilinear);
    }

    public static FrameParams readParams(DataInputStream in) throws IOException {
        FrameParams p = new FrameParams();
        p.camX = in.readDouble();
        p.camY = in.readDouble();
        p.camZ = in.readDouble();
        p.right = readVec(in);
        p.up = readVec(in);
        p.forward = readVec(in);
        p.tanHalfFovY = in.readFloat();
        p.lightDir = readVec(in);
        p.lightColor = readVec(in);
        p.dayFactor = in.readFloat();
        p.skyIntensity = in.readFloat();
        p.exposure = in.readFloat();
        p.emissionScale = in.readFloat();
        p.texelsPerBlock = in.readFloat();
        p.historyCap = in.readFloat();
        p.bounces = in.readInt();
        p.pathsPerTexel = in.readInt();
        p.adaptive = in.readBoolean();
        p.adaptiveMaxPaths = in.readInt();
        p.adaptiveTarget = in.readFloat();
        p.adaptiveProbePeriod = in.readInt();
        p.adaptiveHorizon = in.readInt();
        p.adaptiveOutlierK = in.readFloat();
        p.adaptiveBudgetMs = in.readFloat();
        p.adaptiveMotionThrottle = in.readBoolean();
        p.debugView = in.readInt();
        p.maxDistance = in.readDouble();
        p.pbrFlags = in.readInt();
        p.normalStrength = in.readFloat();
        p.aoStrength = in.readFloat();
        p.reflectionStrength = in.readFloat();
        p.time = in.readFloat();
        p.submerged = in.readBoolean();
        p.lavaSubmerged = in.readBoolean();
        p.mis = in.readBoolean();
        p.spatialReuse = in.readBoolean();
        p.fogDensity = in.readFloat();
        p.fogCaveMul = in.readFloat();
        p.fogBaseY = in.readFloat();
        p.fogSteps = in.readInt();
        p.fogCache = in.readBoolean();
        p.fogTrilinear = in.readBoolean();
        return p;
    }
}
