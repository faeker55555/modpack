package dev.texelrt.vk;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR;
import static org.lwjgl.vulkan.VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT;
import static org.lwjgl.vulkan.VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;

/**
 * s-0535: video memory for section geometry (vertices + BLAS), carved out of a few 64 MB blocks.
 *
 * <p>Before this every section owned a VkBuffer with its own VkDeviceMemory. Flying over a forest means several uploads per frame and,
 * at every chunk border, a whole row of sections dropped at once; each of them was a driver call that allocates or frees video memory on the
 * render thread. Those calls were the 50-300 ms single-frame spikes in the perf log ("sections" for the allocations, "wait" for the frees,
 * which happen when the frame in flight is collected). Here an upload is a lookup in a free list and a removal puts the range back.
 *
 * <p>Blocks are created and released on a background thread: the next one is requested while the current ones still have {@link #LOW_WATER}
 * bytes left. All other methods run on the render thread. The caller only frees ranges no frame in flight can read (see RtRenderer.bury).
 */
public final class VramPool implements AutoCloseable {
    /** -Dtexelrt.vramPool=false (or this field, for benchmarks): one dedicated allocation per section, as before. Read when a renderer is created. */
    public static boolean enabled = !"false".equals(System.getProperty("texelrt.vramPool"));

    private static final long BLOCK = 64L << 20, GRAIN = 1024, LOW_WATER = 24L << 20;
    private static final int USAGE = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT
        | VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR | VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;

    /** One section's range: {@code off} bytes into {@code buffer}, first byte at device address {@code address}. */
    public static final class Slice {
        final Block block;
        final long size;
        public final long buffer, off, address;

        Slice(Block block, long off, long size) {
            this.block = block; this.off = off; this.size = size;
            this.buffer = block.buf.buffer;
            this.address = block.buf.address + off;
        }
    }

    static final class Block {
        final GpuBuffer buf;
        final boolean dedicated;
        final TreeMap<Long, Long> free = new TreeMap<>();      // offset -> length, neighbours always merged
        long used;

        Block(GpuBuffer buf, boolean dedicated) {
            this.buf = buf; this.dedicated = dedicated;
            if (!dedicated) free.put(0L, buf.size);
        }
    }

    private final VulkanContext ctx;
    private final boolean on = enabled;
    private final List<Block> blocks = new ArrayList<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "texelrt-vram");
        t.setDaemon(true);
        return t;
    });
    private Future<Block> growing;
    private long usedBytes, capBytes;
    /** Uploads that had to wait for a block (should stay at 1-2: the very first ones). */
    public int stalls;

    public VramPool(VulkanContext ctx) {
        this.ctx = ctx;
        if (on) growing = worker.submit(this::newBlock);
    }

    private Block newBlock() { return new Block(GpuBuffer.create(ctx, BLOCK, USAGE, GpuBuffer.DEVICE_LOCAL), false); }

    public Slice alloc(long bytes) {
        long need = (bytes + GRAIN - 1) & -GRAIN;
        if (!on || need > BLOCK / 2) {
            Block b = new Block(GpuBuffer.create(ctx, bytes, USAGE, GpuBuffer.DEVICE_LOCAL), true);
            usedBytes += bytes; capBytes += bytes;
            return new Slice(b, 0, bytes);
        }
        if (growing != null && growing.isDone()) takeGrown();
        Slice s = carve(need);
        if (s == null) {
            stalls++;
            if (growing != null) takeGrown();                 // already on its way: wait for it
            s = carve(need);
            if (s == null) { add(newBlock()); s = carve(need); }
        }
        if (growing == null && capBytes - usedBytes < LOW_WATER) growing = worker.submit(this::newBlock);
        return s;
    }

    private void takeGrown() {
        Future<Block> f = growing;
        growing = null;
        try { add(f.get()); } catch (Exception e) { /* out of memory in the background: the caller tries once more and reports it */ }
    }

    private void add(Block b) { blocks.add(b); capBytes += b.buf.size; }

    /** Best fit inside the oldest block that has room: young blocks run empty and can be given back. */
    private Slice carve(long need) {
        for (Block b : blocks) {
            if (b.buf.size - b.used < need) continue;
            long off = -1, len = Long.MAX_VALUE;
            for (Map.Entry<Long, Long> e : b.free.entrySet()) {
                long l = e.getValue();
                if (l >= need && l < len) { off = e.getKey(); len = l; if (l == need) break; }
            }
            if (off < 0) continue;
            b.free.remove(off);
            if (len > need) b.free.put(off + need, len - need);
            b.used += need;
            usedBytes += need;
            return new Slice(b, off, need);
        }
        return null;
    }

    public void free(Slice s) {
        Block b = s.block;
        usedBytes -= s.size;
        if (b.dedicated) {
            capBytes -= s.size;
            b.buf.close();
            return;
        }
        b.used -= s.size;
        long off = s.off, len = s.size;
        Map.Entry<Long, Long> lo = b.free.floorEntry(off);
        if (lo != null && lo.getKey() + lo.getValue() == off) { off = lo.getKey(); len += lo.getValue(); }
        Long hi = b.free.remove(s.off + s.size);
        if (hi != null) len += hi;
        b.free.put(off, len);
        if (b.used == 0 && capBytes - usedBytes > 3 * BLOCK) {      // plenty of room left without it
            blocks.remove(b);
            capBytes -= b.buf.size;
            worker.execute(b.buf::close);
        }
    }

    public long usedBytes() { return usedBytes; }
    public long capacityBytes() { return capBytes; }

    /** The device must be idle and every slice freed. */
    @Override
    public void close() {
        if (growing != null) takeGrown();
        worker.shutdown();
        try { worker.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        for (Block b : blocks) b.buf.close();
        blocks.clear();
    }
}
