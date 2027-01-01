package dev.texelrt.scene;

import dev.texelrt.vk.FrameParams;
import dev.texelrt.vk.RtRenderer;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Temporal scene capture: the stream of everything {@link RtRenderer} receives (atlases, sections, LOD tiles,
 * entities, edit events, sizes) plus the complete {@link FrameParams} of every frame, in call order. Replaying it
 * into a fresh renderer draws the same sequence without Minecraft.
 *
 * <p>File: GZIP of magic "RTELSEQ1", int version, then records (byte opcode + payload, big endian; vertex and texture
 * bytes verbatim). FrameParams are written by field name, so a newer build with more fields still reads old files
 * (missing fields keep their defaults, unknown ones are skipped). The file ends with an END record; a file without
 * one is reported as truncated.
 */
public final class SceneRecording {
    public static final String MAGIC = "RTELSEQ1";
    public static final int VERSION = 1;
    private static final int VERTEX_SIZE = 32;
    private static final int MAX_BLOB = 256 << 20;

    private static final int END = 0, SCHEMA = 1, FRAME = 2, PUT = 3, REMOVE = 4, PUT_LOD = 5, REMOVE_LOD = 6,
        ATLAS = 7, ANIM = 8, PBR = 9, PBR_CLEAR = 10, ENT_ATLAS = 11, ENTITIES = 12, ENTITIES_SAME = 13,
        INVALIDATE = 14, LOD_RING = 15, LOD_MASK = 16, RESIZE = 17, OUTPUT = 18, CACHE_BITS = 19, RESET = 20;

    private static final Field[] FIELDS = Arrays.stream(FrameParams.class.getFields())
        .filter(f -> !Modifier.isStatic(f.getModifiers())).toArray(Field[]::new);

    // ------------------------------------------------------------------ writer
    /** Records on the render thread; compression and disk IO run on a background thread. */
    public static final class Writer implements AutoCloseable {
        private static final int QUEUE_KB = 384 << 10;
        private static final byte[] STOP = new byte[0];
        private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
        private final Semaphore room = new Semaphore(QUEUE_KB);
        private final Thread io;
        private final Path file;
        private final int maxFrames;
        private final long maxRawBytes;
        private final Map<String, Object> lastArrays = new HashMap<>();
        private final Map<Integer, int[]> lastState = new HashMap<>();
        private byte[] lastEntities;
        private long rawBytes, lastFrameNs;
        private int frames;
        private volatile IOException error;
        private boolean closed;

        public Writer(Path file, int maxFrames, long maxRawBytes) throws IOException {
            this.file = file;
            this.maxFrames = maxFrames;
            this.maxRawBytes = maxRawBytes;
            if (file.toAbsolutePath().getParent() != null) Files.createDirectories(file.toAbsolutePath().getParent());
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(
                new GZIPOutputStream(Files.newOutputStream(file), 1 << 16) {{ def.setLevel(Deflater.BEST_SPEED); }}, 1 << 16));
            out.writeBytes(MAGIC);
            out.writeInt(VERSION);
            io = new Thread(() -> drain(out), "texelrt-recording");
            io.start();
            emit(SCHEMA, o -> {
                o.writeInt(FIELDS.length);
                for (Field f : FIELDS) {
                    o.writeUTF(f.getName());
                    o.writeUTF(f.getType().getSimpleName());
                }
            });
        }

        private void drain(DataOutputStream out) {
            try (out) {
                while (true) {
                    byte[] b = queue.take();
                    if (b == STOP) break;
                    try {
                        if (error == null) out.write(b);
                    } catch (IOException e) {
                        error = e;
                    } finally {
                        room.release(permits(b));
                    }
                }
                if (error == null) out.writeByte(END);
            } catch (IOException e) {
                error = e;
            } catch (InterruptedException e) {
                error = new IOException("recording thread interrupted", e);
            }
        }

        private static int permits(byte[] b) { return Math.max(1, Math.min(QUEUE_KB, b.length >> 10)); }

        private interface Body { void write(DataOutputStream o) throws IOException; }

        private void emit(int op, Body body) {
            if (closed || error != null) return;
            try {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream(256);
                DataOutputStream o = new DataOutputStream(bytes);
                o.writeByte(op);
                body.write(o);
                byte[] b = bytes.toByteArray();
                rawBytes += b.length;
                room.acquireUninterruptibly(permits(b));       // a slow disk stalls the game instead of dropping data
                queue.add(b);
            } catch (IOException e) {
                error = e;
            }
        }

        /** True when the frame or size limit is reached (or writing failed): the owner should detach and close. */
        public boolean full() { return frames >= maxFrames || rawBytes >= maxRawBytes || error != null; }
        public int frames() { return frames; }
        public Path file() { return file; }

        public void frame(FrameParams p) {
            if (full()) return;
            long now = System.nanoTime();
            long dt = lastFrameNs == 0L ? 0L : now - lastFrameNs;
            lastFrameNs = now;
            emit(FRAME, o -> {
                o.writeLong(dt);
                for (Field f : FIELDS) writeField(o, f, p);
            });
            frames++;
        }

        private void writeField(DataOutputStream o, Field f, FrameParams p) throws IOException {
            try {
                Class<?> t = f.getType();
                if (t == double.class) o.writeDouble(f.getDouble(p));
                else if (t == float.class) o.writeFloat(f.getFloat(p));
                else if (t == int.class) o.writeInt(f.getInt(p));
                else if (t == boolean.class) o.writeBoolean(f.getBoolean(p));
                else if (t == float[].class) {
                    float[] a = (float[]) f.get(p);
                    float[] last = (float[]) lastArrays.get(f.getName());
                    if (a == null) o.writeByte(0);
                    else if (last != null && Arrays.equals(a, last)) o.writeByte(1);
                    else {
                        o.writeByte(2);
                        o.writeInt(a.length);
                        for (float v : a) o.writeFloat(v);
                        lastArrays.put(f.getName(), a.clone());
                    }
                } else if (t == int[].class) {
                    int[] a = (int[]) f.get(p);
                    int[] last = (int[]) lastArrays.get(f.getName());
                    if (a == null) o.writeByte(0);
                    else if (last != null && Arrays.equals(a, last)) o.writeByte(1);
                    else {
                        o.writeByte(2);
                        o.writeInt(a.length);
                        for (int v : a) o.writeInt(v);
                        lastArrays.put(f.getName(), a.clone());
                    }
                } else throw new IOException("FrameParams field type not recordable: " + f);
            } catch (IllegalAccessException e) {
                throw new IOException(e);
            }
        }

        private static byte[] copy(ByteBuffer src, int bytes) {
            byte[] b = new byte[bytes];
            ByteBuffer d = src.duplicate();
            d.position(0).limit(bytes);
            d.get(b);
            return b;
        }

        private static void blob(DataOutputStream o, byte[] b) throws IOException {
            o.writeInt(b.length);
            o.write(b);
        }

        public void putSection(long key, int ox, int oy, int oz, ByteBuffer verts, int nOpaque, int nCutout) {
            int bytes = (nOpaque + nCutout) * 3 * VERTEX_SIZE;
            emit(PUT, o -> {
                o.writeLong(key); o.writeInt(ox); o.writeInt(oy); o.writeInt(oz); o.writeInt(nOpaque); o.writeInt(nCutout);
                blob(o, bytes == 0 ? new byte[0] : copy(verts, bytes));
            });
        }

        public void removeSection(long key) { emit(REMOVE, o -> o.writeLong(key)); }

        public void putLodTile(long key, int ox, int oy, int oz, ByteBuffer verts, int tris, int level) {
            int bytes = tris * 3 * VERTEX_SIZE;
            emit(PUT_LOD, o -> {
                o.writeLong(key); o.writeInt(ox); o.writeInt(oy); o.writeInt(oz); o.writeInt(tris); o.writeInt(level);
                blob(o, bytes == 0 ? new byte[0] : copy(verts, bytes));
            });
        }

        public void removeLodTile(long key) { emit(REMOVE_LOD, o -> o.writeLong(key)); }

        public void atlas(ByteBuffer rgba, int w, int h) {
            emit(ATLAS, o -> { o.writeInt(w); o.writeInt(h); blob(o, copy(rgba, w * h * 4)); });
        }

        public void animTable(int[] table, int count, float uvScale) {
            emit(ANIM, o -> {
                o.writeInt(table.length);
                for (int v : table) o.writeInt(v);
                o.writeInt(count);
                o.writeFloat(uvScale);
            });
        }

        public void pbrAtlas(ByteBuffer normal, ByteBuffer spec, int w, int h) {
            emit(PBR, o -> { o.writeInt(w); o.writeInt(h); blob(o, copy(normal, w * h * 4)); blob(o, copy(spec, w * h * 4)); });
        }

        public void clearPbr() { emit(PBR_CLEAR, o -> { }); }

        public void entityAtlas(ByteBuffer rgba, int w, int h) {
            emit(ENT_ATLAS, o -> { o.writeInt(w); o.writeInt(h); blob(o, copy(rgba, w * h * 4)); });
        }

        public void entities(ByteBuffer verts, int tris) {
            int n = verts == null ? 0 : Math.max(0, tris);
            byte[] b = n == 0 ? new byte[0] : copy(verts, n * 3 * VERTEX_SIZE);
            if (lastEntities != null && Arrays.equals(b, lastEntities)) {
                emit(ENTITIES_SAME, o -> { });
                return;
            }
            lastEntities = b;
            emit(ENTITIES, o -> { o.writeInt(n); blob(o, b); });
        }

        public void invalidate(double x, double y, double z, float radius, float hardRadius, float shadowLength) {
            emit(INVALIDATE, o -> {
                o.writeDouble(x); o.writeDouble(y); o.writeDouble(z);
                o.writeFloat(radius); o.writeFloat(hardRadius); o.writeFloat(shadowLength);
            });
        }

        /** Settings the game re-sends every frame are written only when they change. */
        private void state(int op, int... v) {
            if (Arrays.equals(lastState.get(op), v)) return;
            lastState.put(op, v);
            emit(op, o -> { for (int x : v) o.writeInt(x); });
        }

        public void resize(int w, int h) { state(RESIZE, w, h); }
        public void output(int w, int h, int mode) { state(OUTPUT, w, h, mode); }
        public void cacheBits(int bits) { state(CACHE_BITS, bits); }
        public void lodRing(float inner, float base, float max) {
            state(LOD_RING, Float.floatToIntBits(inner), Float.floatToIntBits(base), Float.floatToIntBits(max));
        }
        public void lodMask(int ox, int oz, int minY, int maxY, int[] mask) {
            int[] v = new int[5 + (mask == null ? 0 : mask.length)];
            v[0] = ox; v[1] = oz; v[2] = minY; v[3] = maxY; v[4] = v.length - 5;
            if (mask != null) System.arraycopy(mask, 0, v, 5, mask.length);
            state(LOD_MASK, v);
        }

        public void resetCache() { emit(RESET, o -> { }); }

        @Override
        public void close() throws IOException {
            if (!closed) {
                closed = true;
                queue.add(STOP);
                try {
                    io.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted while finishing the recording", e);
                }
            }
            if (error != null) throw error;
        }
    }

    // ------------------------------------------------------------------ replay
    public interface FrameSink {
        /** Draw (or inspect) one recorded frame; all scene changes before it have been applied. */
        void frame(int index, long recordedDtNanos, FrameParams p) throws Exception;
    }

    private static ByteBuffer direct(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > MAX_BLOB) throw new IOException("corrupt recording: blob of " + n + " bytes");
        byte[] b = new byte[n];
        in.readFully(b);
        ByteBuffer d = ByteBuffer.allocateDirect(n).order(ByteOrder.LITTLE_ENDIAN);
        d.put(b).flip();
        return d;
    }

    private static int[] ints(DataInputStream in, int n) throws IOException {
        if (n < 0 || n > (MAX_BLOB >> 2)) throw new IOException("corrupt recording: array of " + n);
        int[] a = new int[n];
        for (int i = 0; i < n; i++) a[i] = in.readInt();
        return a;
    }

    /** Applies the whole recording to {@code rt}, calling {@code sink} at every frame. Returns the frame count. */
    public static int replay(Path file, RtRenderer rt, FrameSink sink) throws Exception {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file), 1 << 16), 1 << 16))) {
            byte[] magic = new byte[MAGIC.length()];
            in.readFully(magic);
            if (!MAGIC.equals(new String(magic, java.nio.charset.StandardCharsets.US_ASCII))) throw new IOException("not a TexelRT recording: " + file);
            int version = in.readInt();
            if (version != VERSION) throw new IOException("unsupported recording version " + version);
            List<String[]> schema = new ArrayList<>();
            Map<String, Object> arrays = new HashMap<>();
            ByteBuffer entVerts = null;
            int entTris = 0, frames = 0;
            while (true) {
                int op = in.read();
                if (op < 0) throw new IOException("truncated recording (no end record): " + file);
                switch (op) {
                    case END -> { return frames; }
                    case SCHEMA -> {
                        int n = in.readInt();
                        for (int i = 0; i < n; i++) schema.add(new String[]{in.readUTF(), in.readUTF()});
                    }
                    case FRAME -> {
                        long dt = in.readLong();
                        FrameParams p = new FrameParams();
                        for (String[] s : schema) readField(in, s[0], s[1], p, arrays);
                        sink.frame(frames++, dt, p);
                    }
                    case PUT -> {
                        long key = in.readLong();
                        int ox = in.readInt(), oy = in.readInt(), oz = in.readInt(), no = in.readInt(), nc = in.readInt();
                        rt.putSection(key, ox, oy, oz, direct(in), no, nc);
                    }
                    case REMOVE -> rt.removeSection(in.readLong());
                    case PUT_LOD -> {
                        long key = in.readLong();
                        int ox = in.readInt(), oy = in.readInt(), oz = in.readInt(), tris = in.readInt(), level = in.readInt();
                        rt.putLodTile(key, ox, oy, oz, direct(in), tris, level);
                    }
                    case REMOVE_LOD -> rt.removeLodTile(in.readLong());
                    case ATLAS -> { int w = in.readInt(), h = in.readInt(); rt.setAtlas(direct(in), w, h); }
                    case ANIM -> { int[] t = ints(in, in.readInt()); int c = in.readInt(); rt.setAnimTable(t, c, in.readFloat()); }
                    case PBR -> { int w = in.readInt(), h = in.readInt(); ByteBuffer n = direct(in); rt.setPbrAtlas(n, direct(in), w, h); }
                    case PBR_CLEAR -> rt.clearPbrAtlas();
                    case ENT_ATLAS -> { int w = in.readInt(), h = in.readInt(); rt.setEntityAtlas(direct(in), w, h); }
                    case ENTITIES -> {
                        entTris = in.readInt();
                        entVerts = direct(in);
                        rt.setEntities(entTris == 0 ? null : entVerts, entTris);
                    }
                    case ENTITIES_SAME -> rt.setEntities(entTris == 0 ? null : entVerts, entTris);
                    case INVALIDATE -> rt.invalidate(in.readDouble(), in.readDouble(), in.readDouble(), in.readFloat(), in.readFloat(), in.readFloat());
                    case LOD_RING -> rt.setLodRing(in.readFloat(), in.readFloat(), in.readFloat());
                    case LOD_MASK -> {
                        int ox = in.readInt(), oz = in.readInt(), lo = in.readInt(), hi = in.readInt(), n = in.readInt();
                        rt.setLodRealMask(ox, oz, lo, hi, n == 0 ? null : ints(in, n));
                    }
                    case RESIZE -> rt.resize(in.readInt(), in.readInt());
                    case OUTPUT -> rt.setOutput(in.readInt(), in.readInt(), in.readInt());
                    case CACHE_BITS -> rt.setCacheBits(in.readInt());
                    case RESET -> rt.resetCache();
                    default -> throw new IOException("corrupt recording: unknown record " + op);
                }
            }
        }
    }

    private static void readField(DataInputStream in, String name, String type, FrameParams p, Map<String, Object> arrays)
            throws IOException, IllegalAccessException {
        Field f = null;
        for (Field x : FIELDS) if (x.getName().equals(name) && x.getType().getSimpleName().equals(type)) f = x;
        Object v;
        switch (type) {
            case "double" -> v = in.readDouble();
            case "float" -> v = in.readFloat();
            case "int" -> v = in.readInt();
            case "boolean" -> v = in.readBoolean();
            case "float[]", "int[]" -> {
                int flag = in.readByte();
                if (flag == 2) {
                    int n = in.readInt();
                    if (type.equals("int[]")) arrays.put(name, ints(in, n));
                    else {
                        if (n < 0 || n > (MAX_BLOB >> 2)) throw new IOException("corrupt recording: array of " + n);
                        float[] a = new float[n];
                        for (int i = 0; i < n; i++) a[i] = in.readFloat();
                        arrays.put(name, a);
                    }
                }
                v = flag == 0 ? null : arrays.get(name);
            }
            default -> throw new IOException("unknown field type in recording: " + type);
        }
        if (f == null) return;
        if (Modifier.isFinal(f.getModifiers())) {                       // fixed-size arrays such as itemPos
            Object dst = f.get(p);
            if (v != null) System.arraycopy(v, 0, dst, 0, Math.min(java.lang.reflect.Array.getLength(v), java.lang.reflect.Array.getLength(dst)));
        } else {
            f.set(p, v instanceof float[] a ? a.clone() : v instanceof int[] b ? b.clone() : v);
        }
    }
}
