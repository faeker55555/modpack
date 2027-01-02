package dev.texelrt.vk;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static dev.texelrt.vk.VkUtil.align;
import static dev.texelrt.vk.VkUtil.check;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.VK12.*;

/**
 * Hardware ray-traced renderer. Geometry is real world geometry: one bottom-level acceleration structure
 * (BLAS) per 16^3 section built by the driver (traversed by the RT cores through ray queries), and one
 * top-level structure (TLAS) rebuilt every frame in camera-relative space.
 *
 * Passes (all compute): primary rays + texel claim -> texel path tracing into the world-space cache ->
 * resolve/tonemap. The result is copied into a host-visible buffer as RGBA8 (row 0 = top).
 */
public final class RtRenderer implements AutoCloseable {
    public static final int MAX_SECTIONS = 12000;
    /** Extra instance slots for terrain LOD tiles (s-0459). */
    public static final int MAX_LOD = 1800;
    /** Cache entries = 2^bits, 32 bytes each. 21 bits = 64 MB (default). */
    public static final int DEFAULT_CACHE_BITS = 21;
    public static final int MIN_CACHE_BITS = 16;
    /** 2^25 entries x 64 B = exactly 2 GiB (the largest byte offset still fits an int32 in the shaders). */
    public static final int MAX_CACHE_BITS = 25;
    public static final long CACHE_ENTRY_BYTES = 64L;
    public static final int VERTEX_SIZE = 32;
    /** Bytes per G-buffer pixel (PixP in common.glsl). */
    public static final int GBUF_BYTES = 48;
    /** s-0361 experiment switches (system properties) for the captured-scene A/B. */
    static final int TLAS_FLAGS = Boolean.getBoolean("texelrt.tlasFastTrace")
        ? VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR : VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_BUILD_BIT_KHR;
    static final boolean FORCE_OPAQUE_INST = Boolean.getBoolean("texelrt.forceOpaqueInst");
    /** Capacity of the per-frame dynamic entity BLAS (triangles). */
    public static final int ENTITY_MAX_TRIS = 131072;
    private static final int SECTION_INFO_SIZE = 40;
    private static final int EV_RING = 32;
    /** s-0368: animated texture table: per-animation (vAdd, vStep, frames, frametime|interp<<8). */
    public static final int MAX_ANIMS = 64;
    private final int[] animTable = new int[MAX_ANIMS * 4];
    private int animCount = 0;
    private float animUvScale = 1f;
    private static final int UBO_SIZE = 208 + 16 + EV_RING * 32 + 32 + 32 + 16 + MAX_ANIMS * 16 + 48 + 16 + 512 + 16 + 256 + 128 + 16;   // + lodOrigin + lodMask[32] + frost
    /** Volumetric fog cell cache: 2^19 cells of 32 bytes (mirrors FOG_MASK in common.glsl). */
    private static final long FOG_BYTES = (1L << 19) * 32L;
    /**
     * Water / glass texel pass (binding 19): 16 B indirect header, 2^22 texel slots of 16 B, list of up to 2^22 pixels (TexBuf in common.glsl).
     * Water and glass mirrors are only traced by pass_transl; pass_resolve reads this table.
     */
    private static final long MIRROR_BYTES = 16L + (1L << 22) * 16L + (1L << 22) * 4L;
    /** Emissive triangle light list: header (16 bytes) + MAX_LIGHTS * 5 vec4. */
    public static final int MAX_LIGHTS = 8192;
    private static final int LIGHT_STRIDE = 22;
    private static final String[] PASSES = {"pass_primary", "pass_trace", "pass_resolve"};

    private static final class Section {
        VramPool.Slice mem;      // vertices, then the BLAS (s-0535: a range of a shared block)
        long blas;
        long blasAddr;
        int nOpaque, nCutout, ox, oy, oz;
        boolean hasWater;
        boolean hasGlass;       // s-0540: translucent glass or ice (hasWater is true for both)
        boolean tinted = true;  // s-0537: the sun ray may pass glass or water on its way here (true until markTinted() looked)
        int lodLevel = -1;   // terrain LOD tile (s-0459): level, -1 = normal section
        float[] lights;     // LIGHT_STRIDE floats per emissive triangle (section-local)
        int[] lightMeta;    // tint, info per light
        int[] lpack;        // 16 ints per light: the camera-independent tail of a light-list record (e1,tint,e2,info,uv)
        int nLights;
        byte[] dbgVerts;         // CPU copy of the triangles, only with -Dtexelrt.keepGeometry=true (dumpScene)
        float lcx, lcy, lcz, lrad, lmaxEA;   // light bounding sphere (section-local) + max emission*area: weight upper bound
    }

    private final VulkanContext c;
    private final VkDevice dev;
    private int width, height;

    private long dsLayout, pipeLayout, descPool, descSet;
    private final long[] pipelines = new long[PASSES.length];
    private GpuBuffer lightBuf;
    private int lightCount;
    // per-frame light gathering (heap side; the mapped light buffer is only ever written, never read back)
    private Section[] visLightSec = new Section[0];
    private float[] visRx = new float[0], visRy = new float[0], visRz = new float[0];
    private int visLightN, lightCand;
    private long lightBuildNs;
    public int verifiedFrames;
    private Section[] cSec = new Section[0];
    private float[] cRx = new float[0], cRy = new float[0], cRz = new float[0];
    private float prevCut;
    /** -Dtexelrt.verifyLights=true: recompute the unpruned cut every frame and throw if the pruned one differs. */
    private static final boolean VERIFY_LIGHTS = Boolean.getBoolean("texelrt.verifyLights");
    private float[] wAll = new float[0], wSel = new float[0];
    private float lightCut;
    private java.nio.IntBuffer lightInts;
    private boolean lightsTrunc;
    private double lightTotal;
    /** s-0364: read back pass_compact's winner count (16 B copy of the winBuf header) for the texel-count statistics. */
    static final boolean STATS = Boolean.getBoolean("texelrt.stats");
    private GpuBuffer statBuf;
    private int lastWinners;

    private long capPx;                    // allocated capacity (pixels) of gbuf/winBuf/outBuf/readback; may exceed the active size
    private GpuBuffer winBuf;
    private long transListPipeline, translPipeline;
    private long compactPipeline, cellsPipeline, reconPipeline, reconNetPipeline, reconLatPipeline, skyPipeline, fogPipeline, regirPipeline;
    /** Sizes mirror SKY_W/SKY_H and FROX_W/H/D in common.glsl. */
    private static final int SKY_TEXELS = 64 * 48, FROX_COLS = 128 * 72, FROX_SLICES = 24;
    private GpuBuffer skyBuf, froxBuf, mirrorBuf, regirBuf;
    /** ReGIR grid, mirrors regir.glsl: 16384 cells (16 B header + 4 B tag + 4 B visTag + 32*4 B visBins) of 64 slots of 32 B. */
    private static final int REGIR_CELLS = 32 * 16 * 32, REGIR_SLOTS = 64, REGIR_VBINS = 32;
    private static final long REGIR_BYTES = REGIR_CELLS * (24L + REGIR_VBINS * 4L + 8 * 4L /* remembered lights */ + REGIR_SLOTS * 32L);
    /** Eye adaptation (autoExposure): multiplier on FrameParams.exposure, last metered average luminance. */
    private float autoExp = 1f;
    private float meterLum = 0f, meterTime = 0f;
    private boolean autoExpSeeded = false;
    /** s-0534: radiance cells (2^18 x 64 B, mirrors RC_MASK in common.glsl) and the reconstructed light per cache slot (16 B). */
    private static final int RC_BITS = 18;
    private GpuBuffer cellBuf, filtBuf;
    private boolean filtReady;
    /** s-0575: the latent net (reconstruct = 3) keeps one more vec4 per slot behind filt. Allocated on first use, so modes 0-2 cost what they did. */
    private boolean filtLatent, latentWanted, latentFailed;
    private double prevCellDrift;
    private int prevCellEvents;
    private GpuBuffer ubo, sectionBuf, instanceBuf, tlasBuf, tlasScratch, gbuf, cacheBuf, fogBuf, outBuf, readback, staging, scratch;
    /** Texel light reservoirs (spatial reuse of light samples): 32 B per cache slot, a 256 B dummy when unavailable. */
    private GpuBuffer rsvBuf;
    private boolean rsvReady;
    public static final long RSV_ENTRY_BYTES = 32L;
    private long tlas;
    private long sampler;
    /** A sampled RGBA8 image (albedo atlas, labPBR normal atlas, labPBR specular atlas). */
    private static final class Tex { long image, memory, view; }
    private final Tex atlas = new Tex(), atlasN = new Tex(), atlasS = new Tex(), atlasE = new Tex();
    // dynamic entity geometry: vertices are camera-relative triangles written by the host every frame, one BLAS rebuilt per frame
    private GpuBuffer entVerts, entBlasBuf;
    private long entBlas, entBlasAddr;
    private int entTris;
    private VkCommandBuffer frameCmd, uploadCmd;
    private long fence;
    private final Map<Long, Section> sections = new HashMap<>();
    /** Terrain LOD tiles (s-0459): separate key space, never culled by maxDistance, ring-culled instead. */
    private final Map<Long, Section> lodSections = new HashMap<>();
    private int lodPut = -1;
    private float lodInner, lodBase, lodMax;
    private int lodRealOx, lodRealOz, lodRealMinY, lodRealMaxY;
    private final int[] lodRealMask = new int[128];
    private int frameIndex = 0;
    private boolean cacheCleared = false;
    private int cacheBits = DEFAULT_CACHE_BITS;
    private int lastRequestedCacheBits = DEFAULT_CACHE_BITS;
    /** Device limit for one storage buffer descriptor (the cache is bound with VK_WHOLE_SIZE). */
    private long maxStorageRange = 0xFFFFFFFFL;
    // ---- TexelAS CPU side: change-driven aging clock + GPU time governor
    private double driftClock = 0;
    private float[] prevLDir, prevLCol;
    private float prevSky = -1f;
    private int prevSig = 0;
    private float budgetScale = 1f;
    private float motionScale = 1f;
    private double[] prevCam;
    private float[] prevFwd;
    public long lastFrameNanos;
    /** GPU stage names matching {@link #gpuMs}. */
    public static final String[] GPU_STAGES = {"setup+AS build", "pass_primary", "pass_trace", "pass_resolve", "total GPU"};
    /** GPU time in ms of the last frame per stage (timestamp queries); all zero if unsupported. */
    public final double[] gpuMs = new double[PASSES.length + 2];
    /** CPU stage names matching {@link #cpuMs}. */
    public static final String[] CPU_STAGES = {"instances+lights", "ubo", "record cmds", "submit", "fence wait", "read timestamps", "total CPU", "light build (part of instances+lights)"};
    /** Wall time in ms of the last frame per CPU stage (host side of render()). */
    public final double[] cpuMs = new double[CPU_STAGES.length];
    private long lastSubmitNs, lastWaitNs;
    private long queryPool;
    private double tsPeriodMs;
    private long tsMask;
    private boolean tsOk;

    public RtRenderer(VulkanContext ctx, int width, int height) {
        this.c = ctx;
        this.pool = new VramPool(ctx);
        this.dev = ctx.device;
        this.width = width;
        this.height = height;
        try (MemoryStack stack = stackPush()) {
            VkFenceCreateInfo fi = VkFenceCreateInfo.calloc(stack).sType$Default();
            LongBuffer pf = stack.mallocLong(1);
            check(vkCreateFence(dev, fi, null, pf), "vkCreateFence");
            fence = pf.get(0);
            createTimestamps(stack);
            frameCmd = allocCmd(stack);
            uploadCmd = allocCmd(stack);
        }
        createSampler();
        createDescriptorsAndPipelines();
        createStaticBuffers();
        createTlas();
        createEntityBlas();
        createTargets();
        uploadTexture(atlas, whitePixel(), 1, 1);
        uploadTexture(atlasE, whitePixel(), 1, 1);
        uploadDefaultPbr();
        updateDescriptors();
    }

    private void createTimestamps(MemoryStack stack) {
        VkPhysicalDeviceProperties pp = VkPhysicalDeviceProperties.calloc(stack);
        vkGetPhysicalDeviceProperties(c.physical, pp);
        maxStorageRange = pp.limits().maxStorageBufferRange() & 0xFFFFFFFFL;
        IntBuffer cnt = stack.mallocInt(1);
        vkGetPhysicalDeviceQueueFamilyProperties(c.physical, cnt, null);
        VkQueueFamilyProperties.Buffer qf = VkQueueFamilyProperties.calloc(cnt.get(0), stack);
        vkGetPhysicalDeviceQueueFamilyProperties(c.physical, cnt, qf);
        int bits = qf.get(c.queueFamily).timestampValidBits();
        float period = pp.limits().timestampPeriod();
        if (bits <= 0 || period <= 0f) return;
        tsMask = bits >= 64 ? -1L : (1L << bits) - 1;
        tsPeriodMs = period / 1e6;
        VkQueryPoolCreateInfo qi = VkQueryPoolCreateInfo.calloc(stack).sType$Default()
            .queryType(VK_QUERY_TYPE_TIMESTAMP).queryCount(PASSES.length + 2);
        LongBuffer pq = stack.mallocLong(1);
        check(vkCreateQueryPool(dev, qi, null, pq), "vkCreateQueryPool");
        queryPool = pq.get(0);
        tsOk = true;
    }

    private void stamp(VkCommandBuffer cb, int idx) {
        if (tsOk) vkCmdWriteTimestamp(cb, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queryPool, idx);
    }

    // ------------------------------------------------------------------ s-0370: texel-aware upscale (pass_upscale)
    private GpuBuffer upBuf;
    private long upCapPx, upLayout, upPipeline;
    private int outW, outH, upMode;

    public boolean upscalerAvailable() { return upPipeline != 0; }

    /**
     * Window-size output for the next frames. mode 0: the frame is read back at the internal size (the presenter stretches it);
     * mode 1: pass_upscale (texel-aware, see its header) produces an outW x outH image from the internal frame.
     */
    public void setOutput(int ow, int oh, int mode) {
        if (rec != null) rec.output(ow, oh, mode);
        if (upPipeline == 0) mode = 0;
        upMode = mode;
        outW = ow;
        outH = oh;
        long need = (long) ow * oh;
        if (mode > 0 && need > upCapPx) {
            idle();
            pendingImage = false;                  // the readback may be reallocated: any unread image is dropped
            if (upBuf != null) upBuf.close();
            upBuf = GpuBuffer.create(c, need * 4, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuBuffer.DEVICE_LOCAL);
            upCapPx = need;
            if (readback.size < (need + capPx) * 4) {
                readback.close();
                readback = GpuBuffer.create(c, (need + capPx) * 4, 0, GpuBuffer.HOST_CACHED, GpuBuffer.HOST);
            }
            updateDescriptors();
        }
    }

    private void upscaleInit(MemoryStack stack, LongBuffer p) {
        try {
            VkPushConstantRange.Buffer pcr = VkPushConstantRange.calloc(1, stack)
                .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(16);
            VkPipelineLayoutCreateInfo pli = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                .pSetLayouts(stack.longs(dsLayout)).pPushConstantRanges(pcr);
            check(vkCreatePipelineLayout(dev, pli, null, p), "upscale pipeline layout");
            long lay = p.get(0);
            ByteBuffer code = loadSpirv("/texelrt/shaders/pass_upscale.spv");
            VkShaderModuleCreateInfo smi = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code);
            check(vkCreateShaderModule(dev, smi, null, p), "shader module pass_upscale");
            long module = p.get(0);
            VkComputePipelineCreateInfo.Buffer pci = VkComputePipelineCreateInfo.calloc(1, stack);
            pci.get(0).sType$Default().layout(lay);
            pci.get(0).stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
            check(vkCreateComputePipelines(dev, VK_NULL_HANDLE, pci, null, p), "pipeline pass_upscale");
            upPipeline = p.get(0);
            upLayout = lay;
            vkDestroyShaderModule(dev, module, null);
            MemoryUtil.memFree(code);
        } catch (Exception e) {
            upPipeline = 0;                        // the upscaler is optional: without it the presenter stretches as before
            System.err.println("TexelRT: texel-aware upscaler unavailable: " + e);
        }
    }

    // ------------------------------------------------------------------ s-0370: pipelined frames
    // submitFrame() records and submits the frame and returns at once; finishFrame() (next game frame) waits for the fence and hands out the
    // readback. The game thread and the GPU therefore overlap (HUD, hand, swap, tick, next frame prep run while the tracer works) instead of
    // the old blocking submit+wait. Everything that touches buffers/descriptors the in-flight frame uses calls settle() first.
    private boolean inFlight = false, pendingImage = false, flightAsync = false;
    private long flightT0, flightSubmitDone;
    private int flightW, flightH;

    // ------------------------------------------------------------------ s-0537: shared output (zero-copy present) and the depth of the image
    /** Frames in rotation between Vulkan (writes) and GL (reads): one on screen, one being traced, one spare. */
    public static final int SHARED_SLOTS = 3;
    private final SharedBuffer[] shared = new SharedBuffer[SHARED_SLOTS];
    private boolean sharedWanted, depthWanted;
    private int sharedNext = 0, flightSlot = -1, flightDW, flightDH;
    private String sharedProblem;

    /**
     * Where the next frames go. {@code share}: into a SharedBuffer that the presenter imports into GL, instead of the host readback. {@code depth}: the linear view depth of the
     * internal image (float, in blocks, 1e9 = sky) follows the colour, row 0 = top. A shared frame always carries it.
     */
    public void setShared(boolean share, boolean depth) {
        sharedWanted = share && c.externalMemoryFd && sharedProblem == null;
        depthWanted = depth;
    }
    /** Slot the next submitFrame() writes: GL must be done reading it. */
    public int nextSharedSlot() { return sharedNext; }
    public SharedBuffer sharedBuffer(int slot) { return shared[slot]; }
    /** Why sharing was given up, or null. */
    public String sharedProblem() { return sharedProblem; }
    public int finishedDepthWidth() { return flightDW; }
    public int finishedDepthHeight() { return flightDH; }

    /** finishFrame() for a shared frame: waits for it and returns its slot; -1 when the pending frame is not a shared one. */
    public int finishShared() {
        settle();
        if (!pendingImage || flightSlot < 0) return -1;
        pendingImage = false;
        return flightSlot;
    }

    /** Depth of the frame finishFrame() just handed out (host path), or null. */
    public ByteBuffer finishedDepth() {
        if (flightSlot >= 0 || flightDW <= 0) return null;
        int col = flightW * flightH * 4;
        ByteBuffer d = readback.mapped.duplicate();
        d.position(col).limit(col + flightDW * flightDH * 4);
        return d.slice().order(ByteOrder.LITTLE_ENDIAN);
    }

    private SharedBuffer sharedFor(long bytes) {
        try {
            SharedBuffer b = shared[sharedNext];
            if (b == null || b.size < bytes) {
                if (b != null) b.close();              // settle() ran: the GPU is done with it, and GL keeps its own reference to the memory
                shared[sharedNext] = null;
                shared[sharedNext] = b = SharedBuffer.create(c, Math.max(bytes, (Math.max(capPx, upCapPx) + capPx) * 4));
            }
            return b;
        } catch (RuntimeException e) {
            sharedProblem = String.valueOf(e.getMessage());
            sharedWanted = false;
            return null;
        }
    }

    /** Waits for the frame in flight (if any) and reads its timestamps; its image stays available for {@link #finishFrame}. */
    private void settle() {
        if (!inFlight) return;
        long w0 = System.nanoTime();
        check(vkWaitForFences(dev, fence, true, Long.MAX_VALUE), "vkWaitForFences");
        check(vkResetFences(dev, fence), "vkResetFences");
        inFlight = false;
        retire();
        long tD = System.nanoTime();
        lastWaitNs = tD - w0;
        lastWinners = statBuf.mapped.getInt(12);
        lastWant = (statBuf.mapped.getInt(28) & 0xFFFFFFFFL) / 16.0;
        int mN = statBuf.mapped.getInt(20);
        if (mN != 0) {      // half log average (typical brightness), half plain average (bright parts count more, so sunlit ground does not wash out in the shade)
            double w = mN & 0xFFFFFFFFL, lg = (statBuf.mapped.getInt(16) & 0xFFFFFFFFL) / 64.0 / w - 12.0, av = (statBuf.mapped.getInt(24) & 0xFFFFFFFFL) / 256.0 / w;
            meterLum = (float) Math.pow(2.0, 0.5 * lg + 0.5 * Math.log(Math.max(av, 1e-5)) / Math.log(2.0));
        } else meterLum = 0f;
        readTimestamps();
        long tE = System.nanoTime();
        if (flightAsync) {
            // pipelined: the wall time since submit includes the overlapped game work, so report what the tracer itself costs:
            // the larger of its GPU time and its CPU-side record+submit time
            double gpu = tsOk ? gpuMs[gpuMs.length - 1] : 0.0;
            lastFrameNanos = gpu > 0.0 ? Math.max(flightSubmitDone - flightT0, (long) (gpu * 1e6)) : (tE - flightT0);
        } else {
            lastFrameNanos = tE - flightT0;
        }
        cpuMs[4] = lastWaitNs / 1e6;
        cpuMs[5] = (tE - tD) / 1e6;
        cpuMs[6] = lastFrameNanos / 1e6;
        pendingImage = true;
    }

    /** Device idle that also retires the frame in flight (use instead of vkDeviceWaitIdle). */
    private void idle() {
        settle();
        vkDeviceWaitIdle(dev);
    }

    /** Result of the last submitted frame (RGBA8, finishedWidth x finishedHeight, row 0 = top), or null when none is pending. Blocks until it is done. */
    public ByteBuffer finishFrame() {
        settle();
        if (!pendingImage || flightSlot >= 0) return null;
        pendingImage = false;
        ByteBuffer out = readback.mapped.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        out.position(0).limit(flightW * flightH * 4);
        return out;
    }

    public boolean frameInFlight() { return inFlight; }
    public int finishedWidth() { return flightW; }
    public int finishedHeight() { return flightH; }

    private void readTimestamps() {
        if (!tsOk) return;
        try (MemoryStack stack = stackPush()) {
            int n = PASSES.length + 2;
            LongBuffer r = stack.mallocLong(n);
            if (vkGetQueryPoolResults(dev, queryPool, 0, n, r, 8, VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WAIT_BIT) != VK_SUCCESS) return;
            for (int i = 0; i < n - 1; i++) gpuMs[i] = ((r.get(i + 1) - r.get(i)) & tsMask) * tsPeriodMs;
            gpuMs[n - 1] = ((r.get(n - 1) - r.get(0)) & tsMask) * tsPeriodMs;
        }
    }

    // ------------------------------------------------------------------ public API

    public int sectionCount() { return sections.size() + lodSections.size(); }

    /** Terrain LOD ring (blocks): level 0 starts at inner, level j ends at base * 2^j, nothing beyond max. Also goes into the UBO (evB[0..2].z). */
    private dev.texelrt.scene.SceneRecording.Writer rec;

    /**
     * Temporal capture: from now on every scene change and frame goes to {@code w} (null stops). The current sizes are
     * written at once; atlases and geometry already uploaded are NOT, the caller re-sends them after attaching.
     */
    public void setRecorder(dev.texelrt.scene.SceneRecording.Writer w) {
        rec = w;
        if (w == null) return;
        w.cacheBits(cacheBits);
        w.resize(width, height);
        w.output(outW, outH, upMode);
        w.lodRing(lodInner, lodBase, lodMax);
        w.lodMask(lodRealOx, lodRealOz, lodRealMinY, lodRealMaxY, lodRealMask);
    }

    public void setLodRing(float inner, float base, float max) {
        if (rec != null) rec.lodRing(inner, base, max);
        lodInner = inner; lodBase = base; lodMax = max;
    }
    public void setLodRealMask(int ox, int oz, int minY, int maxY, int[] mask) {
        if (rec != null) rec.lodMask(ox, oz, minY, maxY, mask);
        lodRealOx = ox; lodRealOz = oz; lodRealMinY = minY; lodRealMaxY = maxY;
        if (mask == null) java.util.Arrays.fill(lodRealMask, 0);
        else System.arraycopy(mask, 0, lodRealMask, 0, Math.min(mask.length, lodRealMask.length));
    }

    public int lodTileCount() { return lodSections.size(); }

    /** Emissive triangles in the light list of the last rendered frame. */
    public int lightCount() { return lightCount; }

    /** Emissive triangles of visible sections before the MAX_LIGHTS cut (last frame). */
    public int lightCandidates() { return lightCand; }

    public boolean lightsTruncated() { return lightsTrunc; }

    public long triangleCount() {
        long n = 0;
        for (Section s : sections.values()) n += s.nOpaque + s.nCutout;
        for (Section s : lodSections.values()) n += s.nOpaque + s.nCutout;
        return n + entTris;
    }

    public int entityTriangles() { return entTris; }

    public String deviceName() { return c.deviceName; }

    public void resize(int w, int h) {
        if (rec != null) rec.resize(w, h);
        settle();
        if (w == width && h == height) return;
        // s-0363: the per-pixel targets are indexed linearly by the active size (view.z/w in the UBO), so any smaller frame fits the
        // existing allocation. Only growing past the capacity reallocates, which lets the live controller change the internal
        // resolution every few hundred milliseconds without a device-idle + 200 MB realloc.
        if ((long) w * h <= capPx) {
            width = w;
            height = h;
            return;
        }
        idle();
        width = w;
        height = h;
        gbuf.close();
        winBuf.close();
        outBuf.close();
        readback.close();
        createTargets();
        updateDescriptors();
    }

    /** Active frame width in pixels (the internal resolution; may be smaller than the capacity). */
    /** Number of distinct texels that traced paths in the last frame (pass_compact's winner count). */
    public int winnerCount() { return lastWinners; }

    public int frameWidth() { return width; }
    /** Active frame height in pixels. */
    public int frameHeight() { return height; }

    /** Clears the world-space texel cache (all accumulated lighting) before the next frame. */
    public void resetCache() {
        if (rec != null) rec.resetCache();
        cacheCleared = false;
    }

    // ------------------------------------------------------------------ edit invalidation (events sent by Java)
    // Ring of the last EV_RING block edit events in world space, mirrored camera-relative into the Frame UBO each frame. The cache stores
    // for every texel the number of the last event it has seen (count >> 16) and pass_primary replays the missed ones for the texels
    // it sees (see applyInvalidation), so only texels near an edit lose their history and nothing is scanned or cleared on the CPU.
    private final double[] evPos = new double[EV_RING * 3];
    private final float[] evRadius = new float[EV_RING], evHard = new float[EV_RING], evShadow = new float[EV_RING];
    private int evCount = 0;

    /**
     * Reports a change of the scene around world position (x, y, z): cached light within {@code hardRadius} blocks is dropped, up to
     * {@code radius} blocks (and {@code shadowLength} blocks into the sun's shadow cone behind the edit) it is shortened so it
     * re-converges quickly. Takes effect in the next {@link #render}. Returns the new event number.
     */
    public int invalidate(double x, double y, double z, float radius, float hardRadius, float shadowLength) {
        if (rec != null) rec.invalidate(x, y, z, radius, hardRadius, shadowLength);
        int slot = evCount & (EV_RING - 1);          // event id = evCount + 1, slot = (id - 1) & 31
        evPos[slot * 3] = x;
        evPos[slot * 3 + 1] = y;
        evPos[slot * 3 + 2] = z;
        evRadius[slot] = radius;
        evHard[slot] = Math.min(hardRadius, radius);
        evShadow[slot] = shadowLength;
        return ++evCount;
    }

    /** Number of edit events sent so far. */
    public int editEvents() { return evCount; }

    public int cacheBits() { return cacheBits; }

    public long cacheEntries() { return 1L << cacheBits; }

    public long cacheBytes() { return (1L << cacheBits) * CACHE_ENTRY_BYTES; }

    /** Largest cache (log2 entries) this device can bind as one storage buffer. */
    public int maxCacheBits() {
        int b = MAX_CACHE_BITS;
        while (b > MIN_CACHE_BITS && (1L << b) * CACHE_ENTRY_BYTES > maxStorageRange) b--;
        return b;
    }

    /** Current TexelAS spp budget scale (1 = unlimited, lower when the GPU time governor is throttling). */
    public float adaptiveBudgetScale() { return budgetScale; }

    /** Current TexelAS camera-motion throttle (1 = camera still, down to 0.3 in fast turns / runs). */
    public float adaptiveMotionScale() { return motionScale; }

    /** Accumulated lighting change (sun / sky / quality settings) that ages the texel histories. */
    public double driftClock() { return driftClock; }

    /** Re-allocates the cache with 2^bits entries (clamped to the supported range). The new cache starts empty. */
    public void setCacheBits(int bits) {
        if (rec != null) rec.cacheBits(bits);
        if (bits == lastRequestedCacheBits) return;       // already asked for this size (it may have been reduced to fit the GPU)
        lastRequestedCacheBits = bits;
        bits = Math.max(MIN_CACHE_BITS, Math.min(maxCacheBits(), bits));
        if (bits == cacheBits) return;
        idle();
        cacheBuf.close();
        GpuBuffer nb = null;
        while (nb == null) {
            try {
                nb = GpuBuffer.create(c, (1L << bits) * CACHE_ENTRY_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuBuffer.DEVICE_LOCAL);
            } catch (RuntimeException ex) {
                if (bits <= MIN_CACHE_BITS) throw ex;
                System.err.println("[TexelRT] light cache of 2^" + bits + " entries does not fit in GPU memory (" + ex.getMessage() + "), trying half");
                bits--;
            }
        }
        cacheBits = bits;
        cacheBuf = nb;
        rsvBuf.close();
        rsvBuf = createRsvBuffer();
        filtBuf.close();
        filtBuf = createFiltBuffer();
        cacheCleared = false;
        updateDescriptors();
    }

    // ------------------------------------------------------------------ opaque promotion (s-0361)
    /** Cutout triangles whose whole atlas UV footprint passes the alpha test are moved into the OPAQUE BLAS geometry: no shader round trip per candidate hit. */
    static final boolean PROMOTE_OPAQUE = Boolean.getBoolean("texelrt.promoteOpaque");
    private int[] alphaSat;            // summed-area table of "alpha test fails" texels (alpha byte <= 25, i.e. al <= 0.1), (w+1)*(h+1)
    private int satW, satH;
    public long promotedTris, cutoutTrisSeen;
    /** s-0578: greedy merging of identical block faces at upload (-Dtexelrt.mergeFaces=false turns it off), with running totals of section triangles. */
    static final boolean MERGE_FACES = !"false".equals(System.getProperty("texelrt.mergeFaces"));
    public long inputTris, mergedAway;
    private int atlasTexW, atlasTexH;

    private void buildAlphaSat(ByteBuffer rgba, int w, int h) {
        int[] sat = new int[(w + 1) * (h + 1)];
        for (int y = 0; y < h; y++) {
            int rowSum = 0;
            for (int x = 0; x < w; x++) {
                int a = rgba.get((y * w + x) * 4 + 3) & 0xFF;
                if (a <= 25) rowSum++;
                sat[(y + 1) * (w + 1) + x + 1] = sat[y * (w + 1) + x + 1] + rowSum;
            }
        }
        alphaSat = sat; satW = w; satH = h;
    }

    private boolean footprintOpaque(float umin, float vmin, float umax, float vmax) {
        if (umin < 0f || vmin < 0f || umax > 1f || vmax > 1f) return false;
        int x0 = Math.max(0, (int) Math.floor(umin * satW) - 1), x1 = Math.min(satW - 1, (int) Math.floor(umax * satW) + 1);
        int y0 = Math.max(0, (int) Math.floor(vmin * satH) - 1), y1 = Math.min(satH - 1, (int) Math.floor(vmax * satH) + 1);
        int W1 = satW + 1;
        int bad = alphaSat[(y1 + 1) * W1 + x1 + 1] - alphaSat[y0 * W1 + x1 + 1] - alphaSat[(y1 + 1) * W1 + x0] + alphaSat[y0 * W1 + x0];
        return bad == 0;
    }

    /** Returns {reordered vertices, new nOpaque, new nCutout}; the input is returned unchanged when nothing can be promoted. */
    private Object[] promoteOpaque(ByteBuffer verts, int nOpaque, int nCutout) {
        ByteBuffer src = verts.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        boolean[] pr = new boolean[nCutout];
        int promoted = 0;
        for (int t = 0; t < nCutout; t++) {
            int base = (nOpaque + t) * 3 * VERTEX_SIZE;
            if ((src.getInt(base + 24) & (0x200 | 0x400 | 0x800 | 0x1000)) != 0) continue;   // water, entity, entity atlas, glass keep the alpha test
            float umin = Float.MAX_VALUE, vmin = Float.MAX_VALUE, umax = -Float.MAX_VALUE, vmax = -Float.MAX_VALUE;
            for (int k = 0; k < 3; k++) {
                float u = src.getFloat(base + k * VERTEX_SIZE + 12), v = src.getFloat(base + k * VERTEX_SIZE + 16);
                umin = Math.min(umin, u); umax = Math.max(umax, u); vmin = Math.min(vmin, v); vmax = Math.max(vmax, v);
            }
            if (footprintOpaque(umin, vmin, umax, vmax)) { pr[t] = true; promoted++; }
        }
        cutoutTrisSeen += nCutout;
        promotedTris += promoted;
        if (promoted == 0) return new Object[]{verts, nOpaque, nCutout};
        int tb = 3 * VERTEX_SIZE;
        ByteBuffer out = ByteBuffer.allocateDirect((nOpaque + nCutout) * tb).order(ByteOrder.LITTLE_ENDIAN);
        src.limit(nOpaque * tb).position(0);
        out.put(src);
        src.limit(src.capacity());
        for (int pass = 0; pass < 2; pass++) {
            for (int t = 0; t < nCutout; t++) {
                if (pr[t] != (pass == 0)) continue;
                src.limit((nOpaque + t + 1) * tb).position((nOpaque + t) * tb);
                out.put(src);
                src.limit(src.capacity());
            }
        }
        out.clear();
        return new Object[]{out, nOpaque + promoted, nCutout - promoted};
    }

    /**
     * Uploads (or replaces) a section: {@code verts} holds (nOpaque+nCutout)*3 vertices of {@link #VERTEX_SIZE}
     * bytes, opaque triangles first. Builds the BLAS immediately (blocking).
     */
    public void putSection(long key, int ox, int oy, int oz, ByteBuffer verts, int nOpaque, int nCutout) {
        if (lodPut < 0) {                  // an outer call, not the second half of putLodTile
            if (rec != null) rec.putSection(key, ox, oy, oz, verts, nOpaque, nCutout);
            dropSection(key);
        }
        int tris = nOpaque + nCutout;
        if (tris == 0) return;
        if (PROMOTE_OPAQUE && alphaSat != null && nCutout > 0 && lodPut < 0) {
            Object[] pv = promoteOpaque(verts, nOpaque, nCutout);
            verts = (ByteBuffer) pv[0]; nOpaque = (Integer) pv[1]; nCutout = (Integer) pv[2];
        }
        inputTris += tris;
        if (MERGE_FACES && lodPut < 0) {                          // s-0578: see QuadMerger
            ByteBuffer m = QuadMerger.merge(verts, nOpaque, atlasTexW, Math.round(atlasTexH * animUvScale));
            if (m != null) {
                int mOpaque = m.remaining() / (3 * VERTEX_SIZE);
                ByteBuffer all = ByteBuffer.allocateDirect((mOpaque + nCutout) * 3 * VERTEX_SIZE).order(ByteOrder.LITTLE_ENDIAN);
                ByteBuffer cut = verts.duplicate();
                cut.limit(tris * 3 * VERTEX_SIZE).position(nOpaque * 3 * VERTEX_SIZE);
                all.put(m).put(cut).flip();
                verts = all;
                mergedAway += nOpaque - mOpaque;
                nOpaque = mOpaque;
                tris = nOpaque + nCutout;
            }
        }
        Section s = new Section();
        s.nOpaque = nOpaque;
        s.nCutout = nCutout;
        ByteBuffer sv = verts.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        for (int t = 0; t < nCutout && !s.hasGlass; t++) s.hasGlass = (sv.getInt((nOpaque + t) * 3 * VERTEX_SIZE + 24) & 0x1000) != 0;
        for (int t = 0; t < nCutout && !s.hasWater; t++) {
            if ((sv.getInt((nOpaque + t) * 3 * VERTEX_SIZE + 24) & 0x1200) != 0) s.hasWater = true;   // water or translucent glass: instance mask bit 2
        }
        extractLights(s, sv, tris);
        s.ox = ox;
        s.oy = oy;
        s.oz = oz;
        long vbytes = (long) tris * 3 * VERTEX_SIZE;
        try (MemoryStack stack = stackPush()) {
            // 1. sizes
            VkAccelerationStructureGeometryKHR.Buffer geoms = blasGeometries(stack, 0, nOpaque, nCutout);
            VkAccelerationStructureBuildGeometryInfoKHR bi = blasBuildInfo(stack, geoms);
            VkAccelerationStructureBuildSizesInfoKHR sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
            vkGetAccelerationStructureBuildSizesKHR(dev, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, bi,
                stack.ints(nOpaque, nCutout), sizes);
            long asOffset = align(vbytes, 256);
            s.mem = pool.alloc(asOffset + sizes.accelerationStructureSize());
            Pending pd = new Pending();
            pd.s = s; pd.bytes = vbytes; pd.scratch = align(sizes.buildScratchSize(), 256);
            Chunk ck = stagingFor(vbytes);
            pd.chunk = ck; pd.off = ck.used;
            ck.used = align(ck.used + vbytes, 256);
            ByteBuffer src = verts.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            src.position(0).limit((int) vbytes);
            ck.buf.mapped.duplicate().position((int) pd.off).put(src);
            pending.add(pd);
            pendingBytes += vbytes;

            // 2. acceleration structure object inside the same buffer
            VkAccelerationStructureCreateInfoKHR ci = VkAccelerationStructureCreateInfoKHR.calloc(stack).sType$Default()
                .buffer(s.mem.buffer).offset(s.mem.off + asOffset).size(sizes.accelerationStructureSize())
                .type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR);
            LongBuffer pas = stack.mallocLong(1);
            check(vkCreateAccelerationStructureKHR(dev, ci, null, pas), "vkCreateAccelerationStructureKHR(BLAS)");
            s.blas = pas.get(0);

            VkAccelerationStructureDeviceAddressInfoKHR ai = VkAccelerationStructureDeviceAddressInfoKHR.calloc(stack)
                .sType$Default().accelerationStructure(s.blas);
            s.blasAddr = vkGetAccelerationStructureDeviceAddressKHR(dev, ai);
        }
        s.lodLevel = lodPut;
        if (KEEP_GEOMETRY) s.dbgVerts = copy(verts, tris * 3 * VERTEX_SIZE);
        if (lodPut >= 0) lodSections.put(key, s); else sections.put(key, s);
        if (pendingBytes > (96L << 20)) flushUploads();          // bulk loading without frames in between (world join, harness)
    }

    // ------------------------------------------------------------------ s-0534: section builds without waiting
    // putSection() used to submit its own command buffer and wait for the GPU, removeSection() waited for the whole device: every chunk that came into view while
    // flying cost the game thread a stall. Now the vertex copy and the BLAS build are recorded at the start of the next frame's command buffer, and buffers the
    // frame in flight may still use are destroyed only after its fence (settle()).
    private static final class Chunk { GpuBuffer buf; long used; }
    private static final class Pending { Section s; Chunk chunk; long off, bytes, scratch; }
    private final List<Pending> pending = new ArrayList<>();
    private long pendingBytes = 0;
    private final List<Chunk> freeChunks = new ArrayList<>(), curChunks = new ArrayList<>(), flightChunks = new ArrayList<>();
    private final List<Section> graves = new ArrayList<>();
    private final VramPool pool;
    /** Video memory of the section geometry, for the logs. */
    public String vramStats() { return String.format(java.util.Locale.ROOT, ", vram %d of %d MB, %d stalls", pool.usedBytes() >> 20, pool.capacityBytes() >> 20, pool.stalls); }
    private GpuBuffer batchScratch;
    /** Sections built in the last submitted frame. */
    public int lastBuilds;

    private Chunk stagingFor(long bytes) {
        if (!curChunks.isEmpty()) {
            Chunk c0 = curChunks.get(curChunks.size() - 1);
            if (c0.used + bytes <= c0.buf.size) return c0;
        }
        Chunk k = null;
        for (int j = 0; j < freeChunks.size(); j++) if (freeChunks.get(j).buf.size >= bytes) { k = freeChunks.remove(j); break; }
        if (k == null) { k = new Chunk(); k.buf = GpuBuffer.create(c, Math.max(bytes, 8L << 20), 0, GpuBuffer.HOST); }
        k.used = 0;
        curChunks.add(k);
        return k;
    }

    private void destroySection(Section s) {
        vkDestroyAccelerationStructureKHR(dev, s.blas, null);
        pool.free(s.mem);
    }

    /** Destroys a section now, or after the frame in flight when that may still read it. */
    private void bury(Section s) {
        for (int j = 0; j < pending.size(); j++) if (pending.get(j).s == s) { pendingBytes -= pending.get(j).bytes; pending.remove(j); break; }
        if (inFlight) graves.add(s); else destroySection(s);
    }

    /** Called when no frame is in flight any more. */
    private void retire() {
        for (Section g : graves) destroySection(g);
        graves.clear();
        for (Chunk k : flightChunks) if (freeChunks.size() < 4 && k.buf.size <= (32L << 20)) freeChunks.add(k); else k.buf.close();
        flightChunks.clear();
    }

    /** Records all waiting copies and BLAS builds. The caller has made sure that nothing is in flight. */
    private void recordUploads(VkCommandBuffer cb, MemoryStack outer) {
        lastBuilds = pending.size();
        if (pending.isEmpty()) return;
        long most = 0, total = 0;
        for (Pending p : pending) { most = Math.max(most, p.scratch); total += p.scratch; }
        long want = Math.max(most, Math.min(total, 48L << 20)) + 256;
        if (batchScratch == null || batchScratch.size < want) {
            if (batchScratch != null) batchScratch.close();
            batchScratch = GpuBuffer.create(c, Math.max(want, 24L << 20), VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT, GpuBuffer.DEVICE_LOCAL);
        }
        for (Pending p : pending) try (MemoryStack stack = stackPush()) {
            vkCmdCopyBuffer(cb, p.chunk.buf.buffer, p.s.mem.buffer, VkBufferCopy.calloc(1, stack).srcOffset(p.off).dstOffset(p.s.mem.off).size(p.bytes));
        }
        memBarrier(cb, outer, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
        long base = align(batchScratch.address, 256), room = batchScratch.size - 256, at = 0;
        for (Pending p : pending) try (MemoryStack stack = stackPush()) {
            if (at + p.scratch > room) {                         // scratch is used up: let the builds so far finish, then reuse it
                memBarrier(cb, stack, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                    VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR, VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR | VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR);
                at = 0;
            }
            VkAccelerationStructureGeometryKHR.Buffer g2 = blasGeometries(stack, p.s.mem.address, p.s.nOpaque, p.s.nCutout);
            VkAccelerationStructureBuildGeometryInfoKHR b2 = blasBuildInfo(stack, g2);
            b2.dstAccelerationStructure(p.s.blas);
            b2.scratchData().deviceAddress(base + at);
            VkAccelerationStructureBuildRangeInfoKHR.Buffer ranges = VkAccelerationStructureBuildRangeInfoKHR.calloc(2, stack);
            ranges.get(0).primitiveCount(p.s.nOpaque).primitiveOffset(0).firstVertex(0).transformOffset(0);
            ranges.get(1).primitiveCount(p.s.nCutout).primitiveOffset(0).firstVertex(0).transformOffset(0);
            vkCmdBuildAccelerationStructuresKHR(cb, VkAccelerationStructureBuildGeometryInfoKHR.create(b2.address(), 1), stack.pointers(ranges.address()));
            at += p.scratch;
        }
        memBarrier(cb, outer, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR, VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
        pending.clear();
        pendingBytes = 0;
        flightChunks.addAll(curChunks);
        curChunks.clear();
    }

    /** Builds everything that waits right now (blocking). */
    private void flushUploads() {
        settle();
        try (MemoryStack stack = stackPush()) {
            VkCommandBuffer cb = beginCmd(uploadCmd, stack);
            recordUploads(cb, stack);
            check(vkEndCommandBuffer(cb), "end upload cmd");
            submitWait(cb, stack);
        }
        retire();
    }

    /** Terrain LOD tile (s-0459): all triangles go into the cutout class so the ring test in candidateSolidX runs; vertices carry INFO_FLAT. */
    // ------------------------------------------------------------------ debug: scene dump for the traversal-cost views (tools/travcost)
    private static final boolean KEEP_GEOMETRY = Boolean.getBoolean("texelrt.keepGeometry");
    private byte[] dbgAtlas, dbgEnt;
    private int dbgAtlasW, dbgAtlasH;

    private static byte[] copy(ByteBuffer b, int bytes) {
        byte[] out = new byte[bytes];
        ByteBuffer d = b.duplicate();
        d.position(0).limit(bytes);
        d.get(out);
        return out;
    }

    /** Writes the geometry, light list, atlas and camera of the frame that was just rendered (needs -Dtexelrt.keepGeometry=true). */
    public void dumpScene(java.nio.file.Path file, FrameParams p) throws java.io.IOException {
        if (!KEEP_GEOMETRY) throw new IllegalStateException("start with -Dtexelrt.keepGeometry=true");
        double[] cam = {p.camX, p.camY, p.camZ};
        java.util.List<Section> list = new java.util.ArrayList<>();
        double max2 = p.maxDistance > 0 ? (p.maxDistance + 16) * (p.maxDistance + 16) : Double.MAX_VALUE;
        for (int pass = 0; pass < 2; pass++) for (Section s : (pass == 0 ? sections : lodSections).values()) {
            double dx = s.ox + 8 - cam[0], dy = s.oy + 8 - cam[1], dz = s.oz + 8 - cam[2];
            if (pass == 0 ? dx * dx + dy * dy + dz * dz > max2 : lodCulled(s, cam)) continue;
            list.add(s);
        }
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer h = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN);
            h.putInt(width).putInt(height);
            for (float[] v : new float[][]{p.right, p.up, p.forward, p.lightDir}) h.putFloat(v[0]).putFloat(v[1]).putFloat(v[2]);
            h.putFloat(p.tanHalfFovY).putInt(list.size()).putInt(entTris).putInt(lightCount).putInt(dbgAtlasW).putInt(dbgAtlasH).putFloat(animUvScale);
            h.flip(); ch.write(h);
            for (Section s : list) {
                ByteBuffer q = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN);
                q.putFloat((float) (s.ox - cam[0])).putFloat((float) (s.oy - cam[1])).putFloat((float) (s.oz - cam[2]))
                    .putInt(s.nOpaque).putInt(s.nCutout).putInt(s.lodLevel).putInt(0).flip();
                ch.write(q);
                ByteBuffer o = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
                o.putInt(s.ox).putInt(s.oz).flip(); ch.write(o);
                ch.write(ByteBuffer.wrap(s.dbgVerts));
            }
            if (entTris > 0) ch.write(ByteBuffer.wrap(dbgEnt, 0, entTris * 3 * VERTEX_SIZE));
            ByteBuffer l = lightBuf.mapped.duplicate();
            l.position(16).limit(16 + lightCount * 80);
            ch.write(l);
            ch.write(ByteBuffer.wrap(dbgAtlas));
        }
    }

    public void putLodTile(long key, int ox, int oy, int oz, ByteBuffer verts, int tris, int level) {
        if (rec != null) rec.putLodTile(key, ox, oy, oz, verts, tris, level);
        dropLodTile(key);
        lodPut = level;
        try { putSection(key, ox, oy, oz, verts, 0, tris); } finally { lodPut = -1; }
    }

    public void removeLodTile(long key) {
        if (rec != null) rec.removeLodTile(key);
        dropLodTile(key);
    }

    private void dropLodTile(long key) {
        Section s = lodSections.remove(key);
        if (s != null) bury(s);
    }

    /** True when the tile's whole footprint lies outside its distance ring (it would be hidden by the shader anyway). */
    private boolean lodCulled(Section s, double[] cam) {
        int lv = s.lodLevel, c = 1 << lv;
        double S = 32.0 * c;
        double d = Math.hypot(s.ox + S * 0.5 - cam[0], s.oz + S * 0.5 - cam[2]), hd = S * 0.7072;
        double lo = lv == 0 ? lodInner : lodBase * (1 << (lv - 1));
        double hi = Math.min(lodBase * (1 << lv) + 4.0 * c, lodMax);
        return lodInner <= 0f || d - hd >= hi || d + hd < lo;
    }

    public void removeSection(long key) {
        if (rec != null) rec.removeSection(key);
        dropSection(key);
    }

    private void dropSection(long key) {
        Section s = sections.remove(key);
        if (s != null) bury(s);
    }

    /**
     * Installs the animated-texture table (s-0368) that belongs to the atlas set with {@link #setAtlas}: per animation
     * (v offset of its frame 0, v step between frames, frame count, frametime ticks | interpolate bit) and the v scale of
     * the original atlas inside the (taller) animated atlas. Call after setAtlas (setAtlas resets it to "no animation").
     */
    public void setAnimTable(int[] table, int count, float uvScale) {
        if (rec != null) rec.animTable(table, count, uvScale);
        animCount = Math.max(0, Math.min(MAX_ANIMS, count));
        animUvScale = uvScale > 0f ? uvScale : 1f;
        for (int i = 0; i < MAX_ANIMS * 4; i++) animTable[i] = table != null && i < table.length ? table[i] : 0;
    }

    /** Uploads the block texture atlas (RGBA8, row 0 = top, sRGB-encoded). Resets the animation table: static sprites only. */
    public void setAtlas(ByteBuffer rgba, int w, int h) {
        if (KEEP_GEOMETRY) { dbgAtlas = copy(rgba, w * h * 4); dbgAtlasW = w; dbgAtlasH = h; }
        if (rec != null) rec.atlas(rgba, w, h);
        settle();
        animCount = 0;
        animUvScale = 1f;
        java.util.Arrays.fill(animTable, 0);
        if (PROMOTE_OPAQUE) buildAlphaSat(rgba, w, h);
        uploadTexture(atlas, rgba, w, h);
        atlasTexW = w;
        atlasTexH = h;
        updateDescriptors();
    }

    /** Uploads the runtime entity texture atlas (RGBA8, row 0 = top). */
    public void setEntityAtlas(ByteBuffer rgba, int w, int h) {
        if (rec != null) rec.entityAtlas(rgba, w, h);
        settle();
        uploadTexture(atlasE, rgba, w, h);
        updateDescriptors();
    }

    /**
     * Sets this frame's entity geometry: {@code tris} triangles (3 vertices of {@link #VERTEX_SIZE} bytes each) already in
     * camera-relative space. The BLAS is rebuilt inside the frame command buffer. {@code tris == 0} removes all entities.
     */
    public void setEntities(ByteBuffer verts, int tris) {
        if (KEEP_GEOMETRY && tris > 0) dbgEnt = copy(verts, tris * 3 * VERTEX_SIZE);
        if (rec != null) rec.entities(verts, tris);
        settle();
        tris = Math.max(0, Math.min(ENTITY_MAX_TRIS, tris));
        entTris = verts == null ? 0 : tris;
        if (entTris > 0) {
            ByteBuffer src = verts.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            src.position(0).limit(entTris * 3 * VERTEX_SIZE);
            entVerts.mapped.clear();
            entVerts.mapped.put(src);
            entVerts.mapped.clear();
        }
    }

    /**
     * Uploads the labPBR companions of the atlas (same size and layout as the albedo atlas, RGBA8, row 0 = top):
     * normal = (nx, ny, ao, height), specular = (smoothness, f0/metal, porosity/sss, emission).
     */
    public void setPbrAtlas(ByteBuffer normal, ByteBuffer specular, int w, int h) {
        if (rec != null) rec.pbrAtlas(normal, specular, w, h);
        settle();
        uploadTexture(atlasN, normal, w, h);
        uploadTexture(atlasS, specular, w, h);
        updateDescriptors();
    }

    /** Back to "no material data": flat normals, F0 4%, fully rough, no emission. */
    public void clearPbrAtlas() {
        if (rec != null) rec.clearPbr();
        settle();
        uploadDefaultPbr();
        updateDescriptors();
    }

    private void uploadDefaultPbr() {
        uploadTexture(atlasN, pixel(128, 128, 255, 255), 1, 1);
        uploadTexture(atlasS, pixel(0, 10, 0, 255), 1, 1);
    }

    private static ByteBuffer pixel(int r, int g, int b, int a) {
        ByteBuffer p = ByteBuffer.allocateDirect(4);
        p.put((byte) r).put((byte) g).put((byte) b).put((byte) a).flip();
        return p;
    }

    private void destroyTexture(Tex t) {
        if (t.image == 0) return;
        vkDestroyImageView(dev, t.view, null);
        vkDestroyImage(dev, t.image, null);
        vkFreeMemory(dev, t.memory, null);
        t.image = 0;
        t.view = 0;
        t.memory = 0;
    }

    private void uploadTexture(Tex t, ByteBuffer rgba, int w, int h) {
        idle();
        destroyTexture(t);
        long bytes = (long) w * h * 4;
        ensureStaging(bytes);
        ByteBuffer src = rgba.duplicate();
        src.position(0).limit((int) bytes);
        staging.mapped.clear();
        staging.mapped.put(src);
        staging.mapped.clear();
        try (MemoryStack stack = stackPush()) {
            VkImageCreateInfo ici = VkImageCreateInfo.calloc(stack).sType$Default()
                .imageType(VK_IMAGE_TYPE_2D).format(VK_FORMAT_R8G8B8A8_UNORM)
                .mipLevels(1).arrayLayers(1).samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE).initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            ici.extent().set(w, h, 1);
            LongBuffer pi = stack.mallocLong(1);
            check(vkCreateImage(dev, ici, null, pi), "vkCreateImage(atlas)");
            t.image = pi.get(0);
            VkMemoryRequirements req = VkMemoryRequirements.calloc(stack);
            vkGetImageMemoryRequirements(dev, t.image, req);
            VkMemoryAllocateInfo mai = VkMemoryAllocateInfo.calloc(stack).sType$Default().allocationSize(req.size())
                .memoryTypeIndex(c.findMemoryType(req.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT));
            LongBuffer pm = stack.mallocLong(1);
            check(vkAllocateMemory(dev, mai, null, pm), "alloc atlas");
            t.memory = pm.get(0);
            check(vkBindImageMemory(dev, t.image, t.memory, 0), "bind atlas");

            VkImageViewCreateInfo vi = VkImageViewCreateInfo.calloc(stack).sType$Default()
                .image(t.image).viewType(VK_IMAGE_VIEW_TYPE_2D).format(VK_FORMAT_R8G8B8A8_UNORM);
            vi.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
            LongBuffer pv = stack.mallocLong(1);
            check(vkCreateImageView(dev, vi, null, pv), "atlas view");
            t.view = pv.get(0);

            VkCommandBuffer cb = beginCmd(uploadCmd, stack);
            imageBarrier(cb, stack, t.image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 0,
                VK_ACCESS_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT);
            VkBufferImageCopy.Buffer bic = VkBufferImageCopy.calloc(1, stack);
            bic.get(0).bufferOffset(0).bufferRowLength(0).bufferImageHeight(0);
            bic.get(0).imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            bic.get(0).imageExtent().set(w, h, 1);
            vkCmdCopyBufferToImage(cb, staging.buffer, t.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, bic);
            imageBarrier(cb, stack, t.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            check(vkEndCommandBuffer(cb), "end atlas cmd");
            submitWait(cb, stack);
        }
    }

    /** Renders one frame; returns the mapped RGBA8 result (width*height*4 bytes, row 0 = top). Blocking. */
    public ByteBuffer render(FrameParams p) {
        submitFrame(p, false);
        return finishFrame();
    }

    /** Records and submits one frame without waiting; collect it with {@link #finishFrame}. {@code async} only changes how lastFrameNanos is reported. */
    public void submitFrame(FrameParams p, boolean async) {
        if (rec != null) rec.frame(p);
        settle();
        pendingImage = false;
        long t0 = System.nanoTime();
        frameIndex++;
        double[] cam = {p.camX, p.camY, p.camZ};
        int n = writeInstances(p, cam);
        long tA = System.nanoTime();
        writeUbo(p, n);
        long tB = System.nanoTime();
        if (p.reconstruct >= 3 && !latentWanted) {                 // s-0575: first frame with the latent net
            latentWanted = true;
            idle();
            filtBuf.close();
            filtBuf = createFiltBuffer();                          // without room for the latents it falls back to the plain buffer (= standard net)
            cacheCleared = false;
            updateDescriptors();
        }
        long tC = tB;
        int fw = width, fh = height;               // size of the image that is read back
        int slot = -1;
        boolean withDepth;
        try (MemoryStack stack = stackPush()) {
            VkCommandBuffer cb = beginCmd(frameCmd, stack);
            if (tsOk) {
                vkCmdResetQueryPool(cb, queryPool, 0, PASSES.length + 2);
                vkCmdWriteTimestamp(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, queryPool, 0);
            }
            if (!cacheCleared) {
                vkCmdFillBuffer(cb, cacheBuf.buffer, 0, VK_WHOLE_SIZE, 0);
                vkCmdFillBuffer(cb, rsvBuf.buffer, 0, VK_WHOLE_SIZE, 0);
                vkCmdFillBuffer(cb, fogBuf.buffer, 0, VK_WHOLE_SIZE, 0);
                vkCmdFillBuffer(cb, cellBuf.buffer, 0, VK_WHOLE_SIZE, 0);
                vkCmdFillBuffer(cb, filtBuf.buffer, 0, VK_WHOLE_SIZE, 0);
                vkCmdFillBuffer(cb, mirrorBuf.buffer, 0, VK_WHOLE_SIZE, 0);
                vkCmdFillBuffer(cb, regirBuf.buffer, 0, VK_WHOLE_SIZE, 0);
                memBarrier(cb, stack, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
                cacheCleared = true;
            }
            recordUploads(cb, stack);
            // dynamic entity BLAS (rebuilt every frame from this frame's vertices)
            if (entTris > 0) {
                VkAccelerationStructureGeometryKHR.Buffer eg = entityGeometry(stack, entVerts.address, entTris);
                VkAccelerationStructureBuildGeometryInfoKHR eb = entityBuildInfo(stack, eg);
                eb.dstAccelerationStructure(entBlas);
                eb.scratchData().deviceAddress(scratch.address);
                VkAccelerationStructureBuildRangeInfoKHR.Buffer er = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack)
                    .primitiveCount(entTris).primitiveOffset(0).firstVertex(0).transformOffset(0);
                vkCmdBuildAccelerationStructuresKHR(cb, VkAccelerationStructureBuildGeometryInfoKHR.create(eb.address(), 1),
                    stack.pointers(er.address()));
                memBarrier(cb, stack, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                    VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR, VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
            }
            // TLAS
            VkAccelerationStructureGeometryKHR.Buffer g = tlasGeometry(stack, instanceBuf.address);
            VkAccelerationStructureBuildGeometryInfoKHR bi = VkAccelerationStructureBuildGeometryInfoKHR.calloc(stack)
                .sType$Default().type(VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
                .flags(TLAS_FLAGS)
                .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                .dstAccelerationStructure(tlas).geometryCount(1).pGeometries(g);
            bi.scratchData().deviceAddress(tlasScratch.address);
            VkAccelerationStructureBuildRangeInfoKHR.Buffer range = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack)
                .primitiveCount(n).primitiveOffset(0).firstVertex(0).transformOffset(0);
            vkCmdBuildAccelerationStructuresKHR(cb, VkAccelerationStructureBuildGeometryInfoKHR.create(bi.address(), 1),
                stack.pointers(range.address()));
            memBarrier(cb, stack, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR, VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR | VK_ACCESS_SHADER_READ_BIT);

            vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayout, 0, stack.longs(descSet), null);
            if (p.physicalSky) {                           // sky table first: every pass reads it (part of the setup stage)
                vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, skyPipeline);
                vkCmdDispatch(cb, SKY_TEXELS / 64, 1, 1);
                memBarrier(cb, stack, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            }
            stamp(cb, 1);
            int gx = (width + 7) / 8, gy = (height + 7) / 8;
            for (int i = 0; i < PASSES.length; i++) {
                if (i == 1) {
                    // s-0361: compact this frame's texel winners into winBuf, pass_trace then runs indirectly over the dense list
                    vkCmdUpdateBuffer(cb, winBuf.buffer, 0, stack.ints(0, 1, 1, 0, 0, 0, 0, 0));
                    memBarrier(cb, stack, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
                    vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, compactPipeline);
                    vkCmdDispatch(cb, gx, gy, 1);
                    memBarrier(cb, stack, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                        VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
                    if (regirOn(p)) {                        // ReGIR: refill the light grid cells the last frames asked for (part of the trace stage)
                        vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, regirPipeline);
                        vkCmdDispatch(cb, REGIR_CELLS * REGIR_SLOTS / 64, 1, 1);
                        memBarrier(cb, stack, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                            VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
                    }
                }
                if (i == 2 && fogFroxelsOn(p)) {                // s-0534: fog grid, part of the resolve stage it replaces work in
                    vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, fogPipeline);
                    vkCmdDispatch(cb, FROX_COLS / 64, 1, 1);
                    memBarrier(cb, stack, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
                }
                if (i == 2) recordTranslucentTexels(cb, stack, gx, gy);     // part of the resolve stage it replaces work in
                vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipelines[i]);
                if (i == 1) vkCmdDispatchIndirect(cb, winBuf.buffer, 0);
                else vkCmdDispatch(cb, gx, gy, 1);
                if (i == 1 && (p.radianceCells || (p.reconstruct > 0 && filtReady))) {      // s-0534: both count as part of the trace stage
                    memBarrier(cb, stack, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
                    if (p.radianceCells) {
                        vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, cellsPipeline);
                        vkCmdDispatch(cb, (1 << RC_BITS) / 64, 1, 1);
                    }
                    if (p.reconstruct > 0 && filtReady) {
                        vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, p.reconstruct >= 3 && filtLatent ? reconLatPipeline : p.reconstruct >= 2 ? reconNetPipeline : reconPipeline);
                        vkCmdDispatchIndirect(cb, winBuf.buffer, 0);
                    }
                }
                stamp(cb, 2 + i);
                memBarrier(cb, stack, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    i == PASSES.length - 1 ? VK_PIPELINE_STAGE_TRANSFER_BIT : VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT,
                    i == PASSES.length - 1 ? VK_ACCESS_TRANSFER_READ_BIT : (VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT));
            }
            {                                              // header of winBuf: groups, 1, 1, winner count, exposure meter sum + weight
                VkBufferCopy.Buffer sr = VkBufferCopy.calloc(1, stack);
                sr.srcOffset(0).dstOffset(0).size(32);
                vkCmdCopyBuffer(cb, winBuf.buffer, statBuf.buffer, sr);
            }
            long copySrc = outBuf.buffer;
            if (upMode > 0 && upPipeline != 0 && upBuf != null && outW > 0 && outH > 0 && (outW != width || outH != height)
                    && (long) outW * outH <= upCapPx) {
                memBarrier(cb, stack, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
                vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, upPipeline);
                vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, upLayout, 0, stack.longs(descSet), null);
                vkCmdPushConstants(cb, upLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, stack.ints(outW, outH, upMode, 0));
                vkCmdDispatch(cb, (outW + 7) / 8, (outH + 7) / 8, 1);
                memBarrier(cb, stack, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
                copySrc = upBuf.buffer;
                fw = outW;
                fh = outH;
            }
            long colBytes = (long) fw * fh * 4, depBytes = (long) width * height * 4;
            SharedBuffer sb = sharedWanted ? sharedFor(colBytes + depBytes) : null;
            withDepth = sb != null || depthWanted;
            long dst = sb != null ? sb.buffer : readback.buffer;
            VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, stack).size(colBytes);
            vkCmdCopyBuffer(cb, copySrc, dst, region);
            if (withDepth) vkCmdCopyBuffer(cb, outBuf.buffer, dst, VkBufferCopy.calloc(1, stack).srcOffset(depBytes).dstOffset(colBytes).size(depBytes));
            if (sb != null) {                              // hand the buffer over to the other API; the fence says when
                VkBufferMemoryBarrier.Buffer rel = VkBufferMemoryBarrier.calloc(1, stack);
                rel.get(0).sType$Default().srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(0)
                    .srcQueueFamilyIndex(c.queueFamily).dstQueueFamilyIndex(VK_QUEUE_FAMILY_EXTERNAL).buffer(sb.buffer).offset(0).size(VK_WHOLE_SIZE);
                vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, null, rel, null);
                slot = sharedNext;
                sharedNext = (sharedNext + 1) % SHARED_SLOTS;
            } else {
                memBarrier(cb, stack, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
            }
            check(vkEndCommandBuffer(cb), "end frame cmd");
            tC = System.nanoTime();
            long s0 = System.nanoTime();
            VkSubmitInfo si = VkSubmitInfo.calloc(stack).sType$Default().pCommandBuffers(stack.pointers(cb.address()));
            check(vkQueueSubmit(c.queue, si, fence), "vkQueueSubmit");
            lastSubmitNs = System.nanoTime() - s0;
            inFlight = true;
        }
        flightT0 = t0;
        flightAsync = async;
        flightSubmitDone = System.nanoTime();
        flightW = fw;
        flightH = fh;
        flightSlot = slot;
        flightDW = withDepth ? width : 0;
        flightDH = withDepth ? height : 0;
        cpuMs[0] = (tA - t0) / 1e6;
        cpuMs[1] = (tB - tA) / 1e6;
        cpuMs[2] = (tC - tB) / 1e6;
        cpuMs[3] = lastSubmitNs / 1e6;
        cpuMs[7] = lightBuildNs / 1e6;
    }

    /**
     * Water and glass per texel. The list holds what the previous resolve pass asked for (panes behind the first one); pass_translist adds the first surface
     * of every pixel, pass_transl traces the listed texels, then the list is emptied for this frame's resolve to ask again.
     */
    private void recordTranslucentTexels(VkCommandBuffer cb, MemoryStack stack, int gx, int gy) {
        memBarrier(cb, stack, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
        vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, transListPipeline);
        vkCmdDispatch(cb, gx, gy, 1);
        memBarrier(cb, stack, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
            VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
        vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, translPipeline);
        vkCmdDispatchIndirect(cb, mirrorBuf.buffer, 0);
        memBarrier(cb, stack, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
        vkCmdUpdateBuffer(cb, mirrorBuf.buffer, 0, stack.ints(0, 1, 1, 0));
        memBarrier(cb, stack, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
    }

    // ------------------------------------------------------------------ frame data

    private long tintNs = 0L;
    private boolean glassNear = false;       // s-0540: a section with glass within 80 blocks: the fog grid looks for coloured shafts

    /**
     * s-0537: marks the sections whose sunlight can come through glass or water: the walk towards the sun (128 blocks, one section per step) meets a translucent section or one
     * of its neighbours. Bounce light asks for the colour of the sun only there (top bit of nCutout), so an ordinary forest pays nothing for it. Twice a second is enough: new
     * sections start marked, and the sun moves 0.3 degrees a second.
     */
    /** Deterministic replay: periodic work is timed by the frame counter instead of the clock. */
    public boolean fixedTimestep;

    private void markTinted(FrameParams p) {
        long now = fixedTimestep ? frameIndex * 16_666_667L : System.nanoTime();     // replay: frame-counted, so runs agree
        if (!p.sunFilter || now - tintNs < 500_000_000L) return;
        tintNs = now;
        HashSet<Long> near = new HashSet<>();
        glassNear = false;
        for (Section s : sections.values()) {
            if (!s.hasWater) continue;
            double gx = s.ox + 8 - p.camX, gy = s.oy + 8 - p.camY, gz = s.oz + 8 - p.camZ;
            if (s.hasGlass && gx * gx + gy * gy + gz * gz < 6400.0) glassNear = true;
            for (int k = 0; k < 27; k++) near.add(cell((s.ox >> 4) + k % 3 - 1, (s.oy >> 4) + k / 3 % 3 - 1, (s.oz >> 4) + k / 9 - 1));
        }
        for (Section s : sections.values()) {
            boolean t = false;
            for (int k = 0; k <= 8 && !t && !near.isEmpty(); k++) {
                t = near.contains(cell((int) Math.floor((s.ox + 8 + p.lightDir[0] * 16 * k) / 16.0), (int) Math.floor((s.oy + 8 + p.lightDir[1] * 16 * k) / 16.0),
                    (int) Math.floor((s.oz + 8 + p.lightDir[2] * 16 * k) / 16.0)));
            }
            s.tinted = t;
        }
    }
    private static long cell(int x, int y, int z) { return (x & 0x3FFFFFL) << 42 | (z & 0x3FFFFFL) << 20 | (y & 0xFFFFFL); }

    private int writeInstances(FrameParams p, double[] cam) {
        markTinted(p);
        ByteBuffer inst = instanceBuf.mapped;
        ByteBuffer si = sectionBuf.mapped;
        double max2 = p.maxDistance > 0 ? (p.maxDistance + 16) * (p.maxDistance + 16) : Double.MAX_VALUE;
        int n = 0;
        lightCount = 0;
        lightsTrunc = false;
        lightTotal = 0;
        visLightN = 0;
        lightCand = 0;
        if (visLightSec.length < MAX_SECTIONS) {
            visLightSec = new Section[MAX_SECTIONS]; visRx = new float[MAX_SECTIONS]; visRy = new float[MAX_SECTIONS]; visRz = new float[MAX_SECTIONS];
        }
        for (int pass = 0; pass < 2; pass++) for (Section s : (pass == 0 ? sections : lodSections).values()) {
            if (n >= (pass == 0 ? MAX_SECTIONS : MAX_SECTIONS + MAX_LOD)) break;
            double dx = s.ox + 8 - cam[0], dy = s.oy + 8 - cam[1], dz = s.oz + 8 - cam[2];
            if (pass == 0 ? dx * dx + dy * dy + dz * dz > max2 : lodCulled(s, cam)) continue;
            float rx = (float) (s.ox - cam[0]), ry = (float) (s.oy - cam[1]), rz = (float) (s.oz - cam[2]);
            int o = n * 64;
            inst.putFloat(o, 1f).putFloat(o + 4, 0f).putFloat(o + 8, 0f).putFloat(o + 12, rx);
            inst.putFloat(o + 16, 0f).putFloat(o + 20, 1f).putFloat(o + 24, 0f).putFloat(o + 28, ry);
            inst.putFloat(o + 32, 0f).putFloat(o + 36, 0f).putFloat(o + 40, 1f).putFloat(o + 44, rz);
            inst.putInt(o + 48, n | ((s.lodLevel >= 0 ? 0x04 : s.hasWater ? 0x03 : 0x01) << 24));       // bit 0 blocks + mobs, 1 water / glass, 2 far terrain
            inst.putInt(o + 52, (VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR
                | (FORCE_OPAQUE_INST && s.nCutout == 0 ? VK_GEOMETRY_INSTANCE_FORCE_OPAQUE_BIT_KHR : 0)) << 24);
            inst.putLong(o + 56, s.blasAddr);
            int q = n * SECTION_INFO_SIZE;
            si.putLong(q, s.mem.address).putInt(q + 8, s.ox).putInt(q + 12, s.oy).putInt(q + 16, s.oz)
                .putInt(q + 20, s.nOpaque).putFloat(q + 24, rx).putFloat(q + 28, ry).putFloat(q + 32, rz)
                .putInt(q + 36, s.nCutout | (s.tinted && s.lodLevel < 0 ? 0x80000000 : 0));       // top bit: see markTinted()
            if (s.nLights > 0) {
                visLightSec[visLightN] = s; visRx[visLightN] = rx; visRy[visLightN] = ry; visRz[visLightN] = rz;
                visLightN++;
                lightCand += s.nLights;
            }
            n++;
        }
        long lb0 = System.nanoTime();
        buildLights();
        lightBuildNs = System.nanoTime() - lb0;
        if (entTris > 0) {
            int o = n * 64;
            inst.putFloat(o, 1f).putFloat(o + 4, 0f).putFloat(o + 8, 0f).putFloat(o + 12, 0f);
            inst.putFloat(o + 16, 0f).putFloat(o + 20, 1f).putFloat(o + 24, 0f).putFloat(o + 28, 0f);
            inst.putFloat(o + 32, 0f).putFloat(o + 36, 0f).putFloat(o + 40, 1f).putFloat(o + 44, 0f);
            inst.putInt(o + 48, n | (0x01 << 24));
            inst.putInt(o + 52, VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR << 24);
            inst.putLong(o + 56, entBlasAddr);
            int q = n * SECTION_INFO_SIZE;
            si.putLong(q, entVerts.address).putInt(q + 8, 0).putInt(q + 12, 0).putInt(q + 16, 0)
                .putInt(q + 20, 0).putFloat(q + 24, 0f).putFloat(q + 28, 0f).putFloat(q + 32, 0f)
                .putInt(q + 36, entTris);
            n++;
        }
        return n;
    }

    // ------------------------------------------------------------------ emissive light list (MIS / fog)

    /** Collects every emissive (block light > 0), non-water triangle of a section as a light-list entry. */
    private static void extractLights(Section s, ByteBuffer sv, int tris) {
        int cnt = 0;
        for (int t = 0; t < tris; t++) {
            int info = sv.getInt(t * 3 * VERTEX_SIZE + 24);
            if ((info & 15) != 0 && (info & 0x200) == 0) cnt++;
        }
        if (cnt == 0) return;
        float[] f = new float[cnt * LIGHT_STRIDE];
        int[] m = new int[cnt * 2];
        int[] lp = new int[cnt * 16];
        int n = 0;
        float[] v = new float[15];
        for (int t = 0; t < tris; t++) {
            int base = t * 3 * VERTEX_SIZE;
            int info = sv.getInt(base + 24);
            if ((info & 15) == 0 || (info & 0x200) != 0) continue;
            for (int j = 0; j < 3; j++) {
                int o = base + j * VERTEX_SIZE;
                for (int k = 0; k < 5; k++) v[j * 5 + k] = sv.getFloat(o + k * 4);
            }
            float e1x = v[5] - v[0], e1y = v[6] - v[1], e1z = v[7] - v[2];
            float e2x = v[10] - v[0], e2y = v[11] - v[1], e2z = v[12] - v[2];
            float cx = e1y * e2z - e1z * e2y, cy = e1z * e2x - e1x * e2z, cz = e1x * e2y - e1y * e2x;
            float area = 0.5f * (float) Math.sqrt(cx * cx + cy * cy + cz * cz);
            if (area < 1e-6f) continue;
            int k = n * LIGHT_STRIDE;
            f[k] = v[0]; f[k + 1] = v[1]; f[k + 2] = v[2];
            f[k + 3] = e1x; f[k + 4] = e1y; f[k + 5] = e1z;
            f[k + 6] = e2x; f[k + 7] = e2y; f[k + 8] = e2z;
            f[k + 9] = v[3]; f[k + 10] = v[4]; f[k + 11] = v[8]; f[k + 12] = v[9]; f[k + 13] = v[13]; f[k + 14] = v[14];
            f[k + 17] = (v[0] + v[5] + v[10]) / 3f; f[k + 18] = (v[1] + v[6] + v[11]) / 3f; f[k + 19] = (v[2] + v[7] + v[12]) / 3f;
            f[k + 20] = area;
            f[k + 21] = (info & 15) / 15f;
            m[n * 2] = sv.getInt(base + 20);
            m[n * 2 + 1] = info;
            int q = n * 16;
            lp[q] = Float.floatToRawIntBits(e1x); lp[q + 1] = Float.floatToRawIntBits(e1y); lp[q + 2] = Float.floatToRawIntBits(e1z);
            lp[q + 3] = m[n * 2];
            lp[q + 4] = Float.floatToRawIntBits(e2x); lp[q + 5] = Float.floatToRawIntBits(e2y); lp[q + 6] = Float.floatToRawIntBits(e2z);
            lp[q + 7] = info;
            lp[q + 8] = Float.floatToRawIntBits(v[3]); lp[q + 9] = Float.floatToRawIntBits(v[4]);
            lp[q + 10] = Float.floatToRawIntBits(v[8]); lp[q + 11] = Float.floatToRawIntBits(v[9]);
            lp[q + 12] = Float.floatToRawIntBits(v[13]); lp[q + 13] = Float.floatToRawIntBits(v[14]);
            n++;
        }
        if (n == 0) return;
        s.lights = f;
        s.lightMeta = m;
        s.lpack = lp;
        s.nLights = n;
        float sx = 0, sy = 0, sz = 0, mx = 0;
        for (int i = 0; i < n; i++) {
            int k = i * LIGHT_STRIDE;
            sx += f[k + 17]; sy += f[k + 18]; sz += f[k + 19];
            mx = Math.max(mx, f[k + 21] * f[k + 20]);
        }
        s.lcx = sx / n; s.lcy = sy / n; s.lcz = sz / n;
        float r2 = 0;
        for (int i = 0; i < n; i++) {
            int k = i * LIGHT_STRIDE;
            float dx = f[k + 17] - s.lcx, dy = f[k + 18] - s.lcy, dz = f[k + 19] - s.lcz;
            r2 = Math.max(r2, dx * dx + dy * dy + dz * dz);
        }
        s.lrad = (float) Math.sqrt(r2) + 1e-3f;
        s.lmaxEA = mx;
    }

    /**
     * Builds the emissive light list for this frame. Weight = emission * area / (d^2 + 64), mirrored in the shader (hit lw).
     * If more than MAX_LIGHTS candidates exist, the MAX_LIGHTS heaviest are kept (quickselect on the weights) and the cut weight is
     * published in the header (word 3); the shader treats hits with lw <= cut as "not in the list", so MIS stays consistent.
     * Weights live in heap arrays: the mapped buffer is write-only here (reads from write-combined memory are very slow).
     */
    private void buildLights() {
        if (lightInts == null) lightInts = lightBuf.mapped.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        java.nio.IntBuffer li = lightInts;
        int total = lightCand;
        lightCut = 0f;
        if (total == 0) { lightCount = 0; lightTotal = 0; prevCut = 0f; li.put(0, 0).put(1, 0).put(2, 0).put(3, 0); return; }
        if (cSec.length < visLightN) { cSec = new Section[visLightN + 64]; cRx = new float[cSec.length]; cRy = new float[cSec.length]; cRz = new float[cSec.length]; }
        boolean trunc = total > MAX_LIGHTS;
        // Exact pruning: a section whose weight upper bound (maxEA / (max(0, dist-radius)^2 + 64)) cannot reach last frame's cut / 2
        // is skipped; the result is only used if the cut found among the rest is provably the global cut (else: unpruned retry).
        float prune = trunc ? prevCut * 0.5f : 0f;
        float cut = 0f;
        int cn, m;
        while (true) {
            cn = 0;
            int cand = 0;
            for (int v = 0; v < visLightN; v++) {
                Section s = visLightSec[v];
                if (prune > 0f) {
                    float dx = visRx[v] + s.lcx, dy = visRy[v] + s.lcy, dz = visRz[v] + s.lcz;
                    float d = (float) Math.sqrt(dx * dx + dy * dy + dz * dz) - s.lrad;
                    if (d < 0f) d = 0f;
                    if (s.lmaxEA * 1.001f / (d * d + 64f) <= prune) continue;
                }
                cSec[cn] = s; cRx[cn] = visRx[v]; cRy[cn] = visRy[v]; cRz[cn] = visRz[v];
                cn++;
                cand += s.nLights;
            }
            if (wAll.length < cand) { wAll = new float[cand + (cand >> 2)]; wSel = new float[wAll.length]; }
            m = 0;
            for (int v = 0; v < cn; v++) {
                Section s = cSec[v];
                float rx = cRx[v], ry = cRy[v], rz = cRz[v];
                float[] a = s.lights;
                for (int i = 0, k = 0; i < s.nLights; i++, k += LIGHT_STRIDE) {
                    float cx = rx + a[k + 17], cy = ry + a[k + 18], cz = rz + a[k + 19];
                    float w = a[k + 21] * a[k + 20] / (cx * cx + cy * cy + cz * cz + 64f);
                    wAll[m++] = w > 0f ? w : 0f;       // also maps NaN to 0
                }
            }
            cut = 0f;
            boolean ok = true;
            if (trunc) {
                if (m > MAX_LIGHTS) {
                    System.arraycopy(wAll, 0, wSel, 0, m);
                    cut = selectKth(wSel, m, m - 1 - MAX_LIGHTS);     // heaviest dropped light; keep w > cut (at most MAX_LIGHTS)
                    if (prune > 0f && !(cut > prune)) ok = false;
                } else if (prune > 0f) ok = false;
            }
            if (ok) break;
            prune = 0f;
        }
        if (VERIFY_LIGHTS && trunc) {
            float[] all = new float[total];
            int q = 0;
            for (int v = 0; v < visLightN; v++) {
                Section s = visLightSec[v];
                float[] a = s.lights;
                for (int i = 0, k = 0; i < s.nLights; i++, k += LIGHT_STRIDE) {
                    float cx = visRx[v] + a[k + 17], cy = visRy[v] + a[k + 18], cz = visRz[v] + a[k + 19];
                    float w = a[k + 21] * a[k + 20] / (cx * cx + cy * cy + cz * cz + 64f);
                    all[q++] = w > 0f ? w : 0f;
                }
            }
            float ref = selectKth(all, q, q - 1 - MAX_LIGHTS);
            if (ref != cut) throw new IllegalStateException("light cut mismatch: pruned=" + cut + " full=" + ref);
            verifiedFrames++;
        }
        lightCut = cut;
        prevCut = trunc ? cut : 0f;
        double tot = 0;
        int keep = 0;
        for (int i = 0; i < m; i++) {
            float w = wAll[i];
            if (w > cut) { tot += w; keep++; }
        }
        lightsTrunc = trunc;
        if (keep == 0 || !(tot > 0)) { lightCount = 0; lightTotal = 0; li.put(0, 0).put(1, 0).put(2, 0).put(3, 0); return; }
        double acc = 0;
        int n = 0, idx = 0;
        for (int v = 0; v < cn && n < keep; v++) {
            Section s = cSec[v];
            float rx = cRx[v], ry = cRy[v], rz = cRz[v];
            float[] a = s.lights;
            int[] pk = s.lpack;
            for (int i = 0, k = 0; i < s.nLights; i++, k += LIGHT_STRIDE, idx++) {
                float w = wAll[idx];
                if (!(w > cut)) continue;
                acc += w;
                int o = 4 + n * 20;
                li.put(o, Float.floatToRawIntBits(rx + a[k])).put(o + 1, Float.floatToRawIntBits(ry + a[k + 1]))
                  .put(o + 2, Float.floatToRawIntBits(rz + a[k + 2]))
                  .put(o + 3, Float.floatToRawIntBits(n == keep - 1 ? 1.0f : (float) Math.min(1.0, acc / tot)));
                li.position(o + 4).put(pk, i * 16, 16);
                li.position(0);
                n++;
                if (n >= keep) break;
            }
        }
        lightCount = n;
        lightTotal = tot;
        li.put(0, n).put(1, Float.floatToRawIntBits((float) tot)).put(2, trunc ? 1 : 0).put(3, Float.floatToRawIntBits(cut));
    }

    /** k-th smallest (0-based) of a[0..n), reordering a. */
    private static float selectKth(float[] a, int n, int k) {
        int lo = 0, hi = n - 1;
        while (lo < hi) {
            float pivot = a[(lo + hi) >>> 1];
            int i = lo, j = hi;
            while (i <= j) {
                while (a[i] < pivot) i++;
                while (a[j] > pivot) j--;
                if (i <= j) { float t = a[i]; a[i] = a[j]; a[j] = t; i++; j--; }
            }
            if (k <= j) hi = j; else if (k >= i) lo = i; else return a[k];
        }
        return a[k];
    }

    /** TexelAS: advance the drift clock when lighting moved and update the GPU-time governor from the previous frame's pass_trace time. */
    private void updateAdaptive(FrameParams p) {
        float[] d = p.lightDir, c = p.lightColor;
        int sig = java.util.Objects.hash(p.bounces, Float.floatToIntBits(p.emissionScale), p.mis, p.pbrFlags, Float.floatToIntBits(p.texelsPerBlock), p.pathsPerTexel, p.spatialReuse && rsvReady, p.spectral, p.radianceCells, p.physicalSky, regirOn(p));
        if (prevLDir != null) {
            double dot = d[0] * prevLDir[0] + d[1] * prevLDir[1] + d[2] * prevLDir[2];
            double ang = Math.acos(Math.max(-1.0, Math.min(1.0, dot)));
            double cs = Math.abs(c[0]) + Math.abs(c[1]) + Math.abs(c[2]);
            double pcs = Math.abs(prevLCol[0]) + Math.abs(prevLCol[1]) + Math.abs(prevLCol[2]);
            double dcol = (Math.abs(c[0] - prevLCol[0]) + Math.abs(c[1] - prevLCol[1]) + Math.abs(c[2] - prevLCol[2])) / Math.max(0.05, Math.max(cs, pcs));
            double dsky = Math.abs(p.skyIntensity - prevSky) / Math.max(0.05, Math.max(p.skyIntensity, prevSky));
            // history decays by exp(-clock delta). 20 per unit of relative lighting change = a stored sample is worth nothing once the light
            // it saw differs by ~5 % (the noise target), so a drifting sun costs a few paths per second and a switch-on resets the texel.
            driftClock += 20.0 * (ang + dcol + dsky);
            if (sig != prevSig) driftClock += 50.0;          // render quality settings changed: every cached value is outdated
        }
        prevLDir = d.clone();
        prevLCol = c.clone();
        prevSky = p.skyIntensity;
        prevSig = sig;
        // Motion throttle: texels revealed by a fast turn / run are on screen for a few frames only, so the full burst is wasted on them. The paths
        // per fresh texel scale down with camera speed (floor 0.3) and are back at full strength as soon as the camera slows down or stops.
        float m = 1f;
        if (prevCam != null && p.adaptiveMotionThrottle) {
            double fd = p.forward[0] * prevFwd[0] + p.forward[1] * prevFwd[1] + p.forward[2] * prevFwd[2];
            double degPerFrame = Math.toDegrees(Math.acos(Math.max(-1.0, Math.min(1.0, fd))));
            double dx = p.camX - prevCam[0], dy = p.camY - prevCam[1], dz = p.camZ - prevCam[2];
            double blocksPerFrame = Math.sqrt(dx * dx + dy * dy + dz * dz);
            m = (float) Math.max(0.3, Math.min(1.0, 1.0 - degPerFrame / 2.0 - blocksPerFrame / 0.25));
        }
        motionScale = m;
        prevCam = new double[]{p.camX, p.camY, p.camZ};
        prevFwd = p.forward.clone();
        budgetScale = 1f;                   // s-0535: adaptiveBudgetMs is now met inside the frame, see pathBudget()
    }

    // ------------------------------------------------------------------ s-0535: path budget
    private double lastWant, lastBudget, steady = 0.3e6;
    // running fit of trace ms = c0 + c1 * paths (recon, cells and one reflection ray per texel cost the same however few paths are traced)
    private double c0 = 1.5, c1 = 3.5e-6, sw = 0, sx = 0, sy = 0, sxx = 0, sxy = 0;

    /**
     * Paths one frame may trace (0 = no limit), from FrameParams.adaptiveBudgetMs and the measured cost of a path. Reacting to the time of the last frame
     * comes one frame too late for a burst: the frame that shows a thousand new block faces is the one that must not take 40 ms. The shaders therefore add up
     * what all texels want before tracing and scale down to this number.
     */
    private float pathBudget(FrameParams p) {
        if (!p.adaptive || p.adaptiveBudgetMs <= 0f) { lastBudget = 0; return 0f; }
        double traced = lastBudget > 0 ? Math.min(lastWant, lastBudget) : lastWant, ms = gpuMs[2];
        if (ms > 0.0 && ms < 200.0) {
            double x = traced * 1e-6, k = 0.985;                                     // about the last 70 frames
            sw = sw * k + 1; sx = sx * k + x; sy = sy * k + ms; sxx = sxx * k + x * x; sxy = sxy * k + x * ms;
            // slope around the means, held near 3.5 ns by a weak prior: in a calm scene all frames look alike and say nothing about the slope
            double vx = sxx - sx * sx / sw, vy = sxy - sx * sy / sw;
            double s = Math.max(1.0, Math.min(12.0, (vy + 3.5 * 4.0) / (vx + 4.0)));
            c1 = s * 1e-6;
            c0 = Math.max(0.3, (sy - s * sx) / sw);
        }
        // What a scene asks for all the time (a cave full of lamps: 2 million paths) is not a burst: the resolution governor deals with that, cutting it here would only
        // cost quality. So the limit never falls below the slowly learnt calm-camera level. While the camera moves nothing is learnt: noise is hard to see then.
        if (motionScale > 0.99f) steady += (lastWant > steady ? 0.02 : 0.1) * (Math.min(lastWant, 2 * steady) - steady);
        lastBudget = Math.max(300_000, Math.max(motionScale > 0.99f ? steady : 0.0, (p.adaptiveBudgetMs - c0) / c1));
        return (float) lastBudget;
    }

    public double pathsWanted() { return lastWant; }
    public double pathLimit() { return lastBudget; }
    /** Paths the texels of the last frame asked for / the limit it had (0 = none) / measured cost of a path. */
    public String pathStats() { return String.format(java.util.Locale.ROOT, "paths wanted %.2fM limit %.2fM, %.1f ms + %.1f ns each", lastWant / 1e6, lastBudget / 1e6, c0, c1 * 1e6); }

    private void writeUbo(FrameParams p, int sectionCount) {
        updateAdaptive(p);
        ByteBuffer b = ubo.mapped;
        b.clear();
        putVec(b, p.right, 0);
        putVec(b, p.up, 0);
        putVec(b, p.forward, 0);
        b.putFloat(p.tanHalfFovY).putFloat((float) width / height).putFloat(width).putFloat(height);
        putVec(b, p.lightDir, p.dayFactor);
        putVec(b, p.lightColor, p.skyIntensity);
        b.putInt(frameIndex).putInt(p.debugView).putInt(p.bounces).putInt(Math.max(1, p.pathsPerTexel));
        b.putFloat(p.exposure * adaptExposure(p)).putFloat(p.emissionScale).putFloat(p.texelsPerBlock).putFloat(p.historyCap);
        b.putInt((1 << cacheBits) - 1).putInt(sectionCount).putInt(p.pbrFlags).putInt(p.submerged ? 1 : 0);
        b.putFloat(p.normalStrength).putFloat(p.aoStrength).putFloat(p.reflectionStrength).putFloat(p.time);
        b.putFloat(p.fogDensity).putFloat(p.fogCaveMul).putFloat(p.fogBaseY).putFloat((float) p.camY);
        int uf = (p.mis ? 1 : 0) | (p.fogDensity > 0f && p.fogSteps > 0 ? 2 : 0) | (p.lavaSubmerged ? 4 : 0);
        if (p.fogCache) uf |= 8;
        if (p.fogTrilinear) uf |= 16;
        if (p.spatialReuse && rsvReady) uf |= 32;
        if (p.spectral) uf |= 64;
        if (p.radianceCells) uf |= 128;
        if (p.reconstruct > 0 && filtReady) uf |= 256;
        if (p.reconstruct > 0 && filtReady && p.reconstructAlways) uf |= 16384;
        if (p.physicalSky) uf |= 512;
        if (p.clouds) uf |= 1024;
        if (p.toneMap == 1) uf |= 2048;
        if (p.autoExposure) uf |= 4096;
        if (fogFroxelsOn(p)) uf |= 8192;
        uf |= 32768;
        if (regirOn(p)) uf |= 65536;
        if (regirVisOn(p)) uf |= 131072;
        // radiance cells age like the texel histories: with the drift clock, plus a cut when blocks changed since the last frame
        float cellKeep = (float) Math.exp(-Math.max(0.0, driftClock - prevCellDrift));
        if (evCount != prevCellEvents) cellKeep *= 0.15f;
        prevCellDrift = driftClock;
        prevCellEvents = evCount;
        int cx = (int) Math.floor(p.camX), cy = (int) Math.floor(p.camY), cz = (int) Math.floor(p.camZ);
        b.putInt(uf).putInt(Math.max(0, p.fogSteps)).putInt(cx).putInt(cz);
        b.putFloat((float) (p.camX - cx)).putFloat((float) (p.camY - cy)).putFloat((float) (p.camZ - cz)).putFloat((float) cy);
        b.putInt(evCount).putInt(EV_RING).putInt(Float.floatToRawIntBits(Math.max(0f, p.lodStart))).putInt(Math.max(0, Math.min(4, p.lodMaxLevel)) | (Math.max(0, Math.min(250, Math.round(p.lodBlend * 100f))) << 8));   // ev0.zw: texel LOD (s-0458)
        for (int s = 0; s < EV_RING; s++) {
            b.putFloat((float) (evPos[s * 3] - p.camX)).putFloat((float) (evPos[s * 3 + 1] - p.camY)).putFloat((float) (evPos[s * 3 + 2] - p.camZ)).putFloat(evRadius[s]);
        }
        for (int s = 0; s < EV_RING; s++) {
            b.putFloat(evHard[s]).putFloat(evShadow[s]).putFloat(s == 0 ? lodInner : s == 1 ? lodBase : s == 2 ? lodMax : s == 3 ? pathBudget(p) : 0f).putFloat(0f);   // evB[0..2].z: terrain LOD ring (s-0459)
        }
        b.putFloat((float) (driftClock % 4096.0)).putFloat(budgetScale * motionScale).putFloat(Math.max(0.005f, p.adaptiveTarget)).putFloat(p.adaptiveOutlierK);
        b.putInt(p.adaptive ? 1 : 0).putInt(Math.max(1, Math.min(15, p.adaptiveMaxPaths))).putInt(Math.max(1, p.adaptiveProbePeriod)).putInt(Math.max(1, p.adaptiveHorizon));
        // s-0367 water medium: w0 = (steps, vanilla style, refraction, sun shadow samples), w1 = (density, reflection scale, sun/ambient in-scatter scales)
        b.putFloat(Math.max(0, Math.min(32, p.waterSteps))).putFloat(p.waterVanilla ? 1f : 0f)
            .putFloat(p.waterRefraction ? 1f : 0f).putFloat(Math.max(0, Math.min(8, p.waterSunSamples)));
        b.putFloat(Math.max(0f, p.waterDensity)).putFloat(Math.max(0f, p.waterReflectScale)).putFloat(1f).putFloat(1f);
        // s-0368 native animated sprites: x = v scale of the original atlas inside the (taller) animated atlas, y = animation count
        b.putFloat(animUvScale).putFloat(animCount).putFloat(cellKeep).putFloat(Math.max(0f, Math.min(1f, p.overcast)));
        for (int i = 0; i < MAX_ANIMS * 4; i++) b.putInt(animTable[i]);
        // s-0537: hl0 = held light position + reach, hl1 = its colour + rain wetness, fx = switches
        putVec(b, p.heldPos, p.heldRadius);
        putVec(b, p.heldColor, Math.max(0f, Math.min(1f, p.wetness)));
        b.putInt((p.sunFilter ? 1 : 0) | (p.caustics ? 2 : 0)).putInt(p.sunFilter && glassNear ? 1 : 0).putInt(Float.floatToRawIntBits(Math.max(0f, Math.min(1f, p.causticStrength)))).putInt(Float.floatToRawIntBits(Math.max(0f, Math.min(2f, p.snowSparkle))));
        b.putInt(lodRealOx).putInt(lodRealOz).putInt(lodRealMinY).putInt(lodRealMaxY);
        for (int i = 0; i < 128; i++) b.putInt(lodRealMask[i]);
        b.putFloat(p.itemLights).putFloat(p.haze ? 1f : 0f).putFloat(0f).putFloat(0f);
        for (int i = 0; i < 32; i++) b.putFloat(p.itemPos[i]);
        for (int i = 0; i < 32; i++) b.putFloat(p.itemColor[i]);
        for (int i = 0; i < 32; i++) b.putFloat(p.hazeEnd[i]);
        if (p.frost != null && p.frostVersion != frostSeen) {
            frostBuf.mapped.asIntBuffer().put(p.frost);
            frostSeen = p.frostVersion;
        }
        if (p.frostShips != null) frostBuf.mapped.asIntBuffer().put(65536, p.frostShips);
        else frostBuf.mapped.putInt(65536 * 4, 0);
        b.putLong(frostBuf.address).putInt((p.frost != null ? 1 : 0) | (Math.round(Math.max(0f, Math.min(1f, p.snowfall)) * 255f) << 8)).putFloat(p.frostFar);
        b.clear();
    }

    /** A/B switch: -Dtexelrt.regir=false forces the old light sampling; -Dtexelrt.regirVis=false disables cell visibility bins. */
    private static final boolean NO_REGIR = "false".equals(System.getProperty("texelrt.regir"));
    private static final boolean NO_REGIR_VIS = "false".equals(System.getProperty("texelrt.regirVis"));
    private static boolean regirOn(FrameParams p) { return p.regir && !NO_REGIR; }
    private static boolean regirVisOn(FrameParams p) { return regirOn(p) && !NO_REGIR_VIS; }

    private static boolean fogFroxelsOn(FrameParams p) { return p.fogFroxels && p.fogDensity > 0f && p.fogSteps > 0 && !p.submerged && !p.lavaSubmerged; }

    /** Eye adaptation from the previous frame's log-average luminance: partial (dark places stay darker than bright ones), limited, quick to dim and slow to open up. */
    private float adaptExposure(FrameParams p) {
        if (!p.autoExposure) { autoExp = 1f; autoExpSeeded = false; return 1f; }
        float dt = p.time - meterTime;
        meterTime = p.time;
        if (!(dt > 0f) || dt > 0.25f) dt = 1f / 60f;
        if (meterLum > 0f) {
            float want = (float) Math.pow(0.30 / Math.max(meterLum, 1e-4), 0.42);
            want = Math.max(0.5f, Math.min(3.2f, want));        // s-0538: 0.6 left sunlit ground at noon a stop too bright
            if (!autoExpSeeded) { autoExp = want; autoExpSeeded = true; }
            else autoExp += (want - autoExp) * (1f - (float) Math.exp(-dt / (want < autoExp ? 0.35 : 1.1)));
        }
        return autoExp;
    }
    /** Current eye adaptation multiplier (1 when autoExposure is off). */
    public float autoExposureScale() { return autoExp; }

    private static void putVec(ByteBuffer b, float[] v, float w) {
        b.putFloat(v[0]).putFloat(v[1]).putFloat(v[2]).putFloat(w);
    }

    // ------------------------------------------------------------------ AS helpers

    private VkAccelerationStructureGeometryKHR.Buffer blasGeometries(MemoryStack stack, long baseAddr, int nOpaque, int nCutout) {
        VkAccelerationStructureGeometryKHR.Buffer geoms = VkAccelerationStructureGeometryKHR.calloc(2, stack);
        int[] counts = {nOpaque, nCutout};
        long off = 0;
        for (int i = 0; i < 2; i++) {
            VkAccelerationStructureGeometryKHR g = geoms.get(i);
            g.sType$Default().geometryType(VK_GEOMETRY_TYPE_TRIANGLES_KHR)
                .flags(i == 0 ? VK_GEOMETRY_OPAQUE_BIT_KHR : 0);
            VkAccelerationStructureGeometryTrianglesDataKHR t = g.geometry().triangles();
            t.sType$Default().vertexFormat(VK_FORMAT_R32G32B32_SFLOAT).vertexStride(VERTEX_SIZE)
                .maxVertex(Math.max(0, counts[i] * 3 - 1)).indexType(VK_INDEX_TYPE_NONE_KHR);
            t.vertexData().deviceAddress(baseAddr + off);
            off += (long) counts[i] * 3 * VERTEX_SIZE;
        }
        return geoms;
    }

    private VkAccelerationStructureBuildGeometryInfoKHR blasBuildInfo(MemoryStack stack, VkAccelerationStructureGeometryKHR.Buffer geoms) {
        return VkAccelerationStructureBuildGeometryInfoKHR.calloc(stack).sType$Default()
            .type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
            .flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
            .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
            .geometryCount(2).pGeometries(geoms);
    }

    private VkAccelerationStructureGeometryKHR.Buffer entityGeometry(MemoryStack stack, long addr, int count) {
        VkAccelerationStructureGeometryKHR.Buffer geoms = VkAccelerationStructureGeometryKHR.calloc(1, stack);
        VkAccelerationStructureGeometryKHR g = geoms.get(0);
        g.sType$Default().geometryType(VK_GEOMETRY_TYPE_TRIANGLES_KHR).flags(0);      // not opaque: alpha tested in the shader
        VkAccelerationStructureGeometryTrianglesDataKHR t = g.geometry().triangles();
        t.sType$Default().vertexFormat(VK_FORMAT_R32G32B32_SFLOAT).vertexStride(VERTEX_SIZE)
            .maxVertex(Math.max(0, count * 3 - 1)).indexType(VK_INDEX_TYPE_NONE_KHR);
        t.vertexData().deviceAddress(addr);
        return geoms;
    }

    private VkAccelerationStructureBuildGeometryInfoKHR entityBuildInfo(MemoryStack stack, VkAccelerationStructureGeometryKHR.Buffer geoms) {
        return VkAccelerationStructureBuildGeometryInfoKHR.calloc(stack).sType$Default()
            .type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
            .flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_BUILD_BIT_KHR)
            .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
            .geometryCount(1).pGeometries(geoms);
    }

    private void createEntityBlas() {
        try (MemoryStack stack = stackPush()) {
            entVerts = GpuBuffer.create(c, (long) ENTITY_MAX_TRIS * 3 * VERTEX_SIZE,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT
                    | VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR,
                GpuBuffer.HOST_VRAM, GpuBuffer.HOST);
            VkAccelerationStructureGeometryKHR.Buffer g = entityGeometry(stack, 0, ENTITY_MAX_TRIS);
            VkAccelerationStructureBuildGeometryInfoKHR bi = entityBuildInfo(stack, g);
            VkAccelerationStructureBuildSizesInfoKHR sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
            vkGetAccelerationStructureBuildSizesKHR(dev, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, bi, stack.ints(ENTITY_MAX_TRIS), sizes);
            entBlasBuf = GpuBuffer.create(c, sizes.accelerationStructureSize(),
                VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT, GpuBuffer.DEVICE_LOCAL);
            VkAccelerationStructureCreateInfoKHR ci = VkAccelerationStructureCreateInfoKHR.calloc(stack).sType$Default()
                .buffer(entBlasBuf.buffer).offset(0).size(sizes.accelerationStructureSize())
                .type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR);
            LongBuffer p = stack.mallocLong(1);
            check(vkCreateAccelerationStructureKHR(dev, ci, null, p), "vkCreateAccelerationStructureKHR(entity BLAS)");
            entBlas = p.get(0);
            VkAccelerationStructureDeviceAddressInfoKHR ai = VkAccelerationStructureDeviceAddressInfoKHR.calloc(stack)
                .sType$Default().accelerationStructure(entBlas);
            entBlasAddr = vkGetAccelerationStructureDeviceAddressKHR(dev, ai);
            ensureScratch(sizes.buildScratchSize());
        }
    }

    private VkAccelerationStructureGeometryKHR.Buffer tlasGeometry(MemoryStack stack, long instanceAddr) {
        VkAccelerationStructureGeometryKHR.Buffer g = VkAccelerationStructureGeometryKHR.calloc(1, stack);
        g.get(0).sType$Default().geometryType(VK_GEOMETRY_TYPE_INSTANCES_KHR).flags(VK_GEOMETRY_OPAQUE_BIT_KHR);
        g.get(0).geometry().instances().sType$Default().arrayOfPointers(false).data().deviceAddress(instanceAddr);
        return g;
    }

    private void createTlas() {
        try (MemoryStack stack = stackPush()) {
            instanceBuf = GpuBuffer.create(c, (long) (MAX_SECTIONS + MAX_LOD + 1) * 64,
                VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
                GpuBuffer.HOST_VRAM, GpuBuffer.HOST);
            VkAccelerationStructureGeometryKHR.Buffer g = tlasGeometry(stack, 0);
            VkAccelerationStructureBuildGeometryInfoKHR bi = VkAccelerationStructureBuildGeometryInfoKHR.calloc(stack).sType$Default()
                .type(VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
                .flags(TLAS_FLAGS)
                .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR).geometryCount(1).pGeometries(g);
            VkAccelerationStructureBuildSizesInfoKHR sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
            vkGetAccelerationStructureBuildSizesKHR(dev, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, bi,
                stack.ints(MAX_SECTIONS + MAX_LOD + 1), sizes);
            tlasBuf = GpuBuffer.create(c, sizes.accelerationStructureSize(),
                VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT, GpuBuffer.DEVICE_LOCAL);
            tlasScratch = GpuBuffer.create(c, sizes.buildScratchSize(),
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT, GpuBuffer.DEVICE_LOCAL);
            VkAccelerationStructureCreateInfoKHR ci = VkAccelerationStructureCreateInfoKHR.calloc(stack).sType$Default()
                .buffer(tlasBuf.buffer).offset(0).size(sizes.accelerationStructureSize())
                .type(VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR);
            LongBuffer p = stack.mallocLong(1);
            check(vkCreateAccelerationStructureKHR(dev, ci, null, p), "vkCreateAccelerationStructureKHR(TLAS)");
            tlas = p.get(0);
        }
    }

    private void ensureStaging(long bytes) {
        if (staging != null && staging.size >= bytes) return;
        idle();
        if (staging != null) staging.close();
        staging = GpuBuffer.create(c, Math.max(bytes, 4L << 20), 0, GpuBuffer.HOST);
    }

    private void ensureScratch(long bytes) {
        if (scratch != null && scratch.size >= bytes + 512) return;
        idle();
        if (scratch != null) scratch.close();
        scratch = GpuBuffer.create(c, Math.max(bytes + 512, 8L << 20),
            VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT, GpuBuffer.DEVICE_LOCAL);
    }

    // ------------------------------------------------------------------ pipelines / descriptors / targets

    private GpuBuffer frostBuf;
    private int frostSeen = -1;

    private void createStaticBuffers() {
        frostBuf = GpuBuffer.create(c, (65536 + 4 + 8 * 16 + 8 * 4096) * 4, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT, GpuBuffer.HOST_VRAM, GpuBuffer.HOST);
        ubo = GpuBuffer.create(c, UBO_SIZE, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, GpuBuffer.HOST_VRAM, GpuBuffer.HOST);
        sectionBuf = GpuBuffer.create(c, (long) (MAX_SECTIONS + MAX_LOD + 1) * SECTION_INFO_SIZE, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuBuffer.HOST_VRAM, GpuBuffer.HOST);
        lightBuf = GpuBuffer.create(c, 16L + (long) MAX_LIGHTS * 80L, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuBuffer.HOST_VRAM, GpuBuffer.HOST);
        lightBuf.mapped.putInt(0, 0).putInt(4, 0).putInt(8, 0).putInt(12, 0);
        cacheBuf = GpuBuffer.create(c, cacheBytes(), VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuBuffer.DEVICE_LOCAL);
        rsvBuf = createRsvBuffer();
        fogBuf = GpuBuffer.create(c, FOG_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuBuffer.DEVICE_LOCAL);
        cellBuf = GpuBuffer.create(c, (1L << RC_BITS) * 64L, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuBuffer.DEVICE_LOCAL);
        filtBuf = createFiltBuffer();
        skyBuf = GpuBuffer.create(c, SKY_TEXELS * 16L, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuBuffer.DEVICE_LOCAL);
        froxBuf = GpuBuffer.create(c, (long) FROX_COLS * FROX_SLICES * 16L, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuBuffer.DEVICE_LOCAL);
        regirBuf = GpuBuffer.create(c, REGIR_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuBuffer.DEVICE_LOCAL);
        mirrorBuf = GpuBuffer.create(c, MIRROR_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT, GpuBuffer.DEVICE_LOCAL);
    }

    /** Reconstructed light per cache slot; a dummy (reconstruction off) when it does not fit. */
    private GpuBuffer createFiltBuffer() {
        filtReady = false;
        filtLatent = false;
        try {
            GpuBuffer b = GpuBuffer.create(c, (1L << cacheBits) * (latentWanted && !latentFailed ? 32L : 16L), VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuBuffer.DEVICE_LOCAL);
            filtReady = true;
            filtLatent = latentWanted && !latentFailed;
            return b;
        } catch (RuntimeException ex) {
            if (latentWanted && !latentFailed) {                   // s-0575: keep the standard modes working
                System.err.println("[TexelRT] latent reconstruction buffer does not fit, using the standard net");
                latentFailed = true;
                return createFiltBuffer();
            }
            System.err.println("[TexelRT] reconstruction buffer does not fit (" + ex.getMessage() + "), reconstruction disabled");
            return GpuBuffer.create(c, 256, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuBuffer.DEVICE_LOCAL);
        }
    }

    /** Copies the first {@code bytes} of a renderer buffer to host memory (harness only): "gbuf", "cache", "filt", "cells", "win". */
    public ByteBuffer dumpBuffer(String which, long offset, int bytes) {
        settle();
        GpuBuffer src = switch (which) { case "gbuf" -> gbuf; case "cache" -> cacheBuf; case "filt" -> filtBuf; case "cells" -> cellBuf; default -> winBuf; };
        bytes = (int) Math.min(bytes, src.size - offset);
        GpuBuffer dst = GpuBuffer.create(c, bytes, 0, GpuBuffer.HOST_CACHED, GpuBuffer.HOST);
        try (MemoryStack stack = stackPush()) {
            VkCommandBuffer cb = beginCmd(uploadCmd, stack);
            vkCmdCopyBuffer(cb, src.buffer, dst.buffer, VkBufferCopy.calloc(1, stack).srcOffset(offset).dstOffset(0).size(bytes));
            memBarrier(cb, stack, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
            check(vkEndCommandBuffer(cb), "end dump cmd");
            submitWait(cb, stack);
        }
        ByteBuffer out = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
        out.put(dst.mapped.duplicate().position(0).limit(bytes)).flip();
        dst.close();
        return out;
    }

    /** One reservoir per cache slot; falls back to a tiny dummy (spatial reuse off) if it does not fit the device or memory. */
    private GpuBuffer createRsvBuffer() {
        rsvReady = false;
        long bytes = (1L << cacheBits) * RSV_ENTRY_BYTES;
        if (!Boolean.getBoolean("texelrt.noreservoirs") && bytes <= maxStorageRange) {
            try {
                GpuBuffer b = GpuBuffer.create(c, bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuBuffer.DEVICE_LOCAL);
                rsvReady = true;
                return b;
            } catch (RuntimeException ex) {
                System.err.println("[TexelRT] light reservoirs (" + (bytes >> 20) + " MB) do not fit (" + ex.getMessage() + "), spatial reuse disabled");
            }
        }
        return GpuBuffer.create(c, 256, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuBuffer.DEVICE_LOCAL);
    }

    /** True when the reservoir buffer exists, i.e. FrameParams.spatialReuse can take effect. */
    public boolean spatialReuseAvailable() { return rsvReady; }

    private void createTargets() {
        long px = Math.max(capPx, (long) width * height);
        capPx = px;
        gbuf = GpuBuffer.create(c, px * GBUF_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuBuffer.DEVICE_LOCAL);
        winBuf = GpuBuffer.create(c, 32 + px * 4 + 64, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT, GpuBuffer.DEVICE_LOCAL);
        statBuf = GpuBuffer.create(c, 64, 0, GpuBuffer.HOST_CACHED, GpuBuffer.HOST);
        outBuf = GpuBuffer.create(c, px * 8, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuBuffer.DEVICE_LOCAL);        // colour, then view depth (s-0537)
        readback = GpuBuffer.create(c, (Math.max(px, upCapPx) + px) * 4, 0, GpuBuffer.HOST_CACHED, GpuBuffer.HOST);
    }

    private void createSampler() {
        try (MemoryStack stack = stackPush()) {
            VkSamplerCreateInfo si = VkSamplerCreateInfo.calloc(stack).sType$Default()
                .magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST).mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(0f);
            LongBuffer p = stack.mallocLong(1);
            check(vkCreateSampler(dev, si, null, p), "vkCreateSampler");
            sampler = p.get(0);
        }
    }

    private void createDescriptorsAndPipelines() {
        try (MemoryStack stack = stackPush()) {
            int[] types = {VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
                VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER};
            VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(types.length, stack);
            for (int i = 0; i < types.length; i++) {
                bindings.get(i).binding(i).descriptorType(types[i]).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            }
            VkDescriptorSetLayoutCreateInfo li = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(bindings);
            LongBuffer p = stack.mallocLong(1);
            check(vkCreateDescriptorSetLayout(dev, li, null, p), "descriptor set layout");
            dsLayout = p.get(0);

            VkPipelineLayoutCreateInfo pli = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(dsLayout));
            check(vkCreatePipelineLayout(dev, pli, null, p), "pipeline layout");
            pipeLayout = p.get(0);

            VkDescriptorPoolSize.Buffer ps = VkDescriptorPoolSize.calloc(4, stack);
            ps.get(0).type(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1);
            ps.get(1).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(4);
            ps.get(2).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(17);
            ps.get(3).type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1);
            VkDescriptorPoolCreateInfo dpi = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default().maxSets(1).pPoolSizes(ps);
            check(vkCreateDescriptorPool(dev, dpi, null, p), "descriptor pool");
            descPool = p.get(0);
            VkDescriptorSetAllocateInfo dai = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                .descriptorPool(descPool).pSetLayouts(stack.longs(dsLayout));
            check(vkAllocateDescriptorSets(dev, dai, p), "allocate descriptor set");
            descSet = p.get(0);

            compileAll(stack);
            upscaleInit(stack, p);
        }
    }

    /** Where compiled shaders are kept between starts (set by the mod; null = no file). */
    public static volatile java.nio.file.Path pipelineCacheFile;

    /** All passes at once on worker threads: the driver needs many seconds for them the first time after an update, and one core per pass is free then. */
    private void compileAll(MemoryStack stack) {
        ByteBuffer old = null;
        try {
            java.nio.file.Path f = pipelineCacheFile;
            if (f != null && java.nio.file.Files.isRegularFile(f)) {
                byte[] d = java.nio.file.Files.readAllBytes(f);
                old = MemoryUtil.memAlloc(d.length).put(d).flip();
            }
        } catch (Exception ignored) { }
        LongBuffer pc = stack.mallocLong(1);
        VkPipelineCacheCreateInfo ci = VkPipelineCacheCreateInfo.calloc(stack).sType$Default();
        if (old != null) ci.pInitialData(old);
        check(vkCreatePipelineCache(dev, ci, null, pc), "vkCreatePipelineCache");
        final long cache = pc.get(0);
        String[] names = {"pass_primary", "pass_trace", "pass_resolve", "pass_compact", "pass_cells", "pass_recon", "pass_reconnet", "pass_sky", "pass_fog", "pass_reconlat", "pass_translist", "pass_transl", "pass_regir"};
        long[] out = new long[names.length];
        Throwable[] err = new Throwable[1];
        Thread[] ts = new Thread[names.length];
        for (int i = 0; i < names.length; i++) {
            final int k = i;
            ts[i] = new Thread(() -> { try { out[k] = computePipeline(names[k], cache); } catch (Throwable t) { err[0] = t; } }, "texelrt-" + names[i]);
            ts[i].setDaemon(true);
            ts[i].start();
        }
        try { for (Thread t : ts) t.join(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
        if (err[0] != null) throw new IllegalStateException(err[0]);
        pipelines[0] = out[0]; pipelines[1] = out[1]; pipelines[2] = out[2];
        compactPipeline = out[3]; cellsPipeline = out[4]; reconPipeline = out[5]; reconNetPipeline = out[6]; skyPipeline = out[7]; fogPipeline = out[8]; reconLatPipeline = out[9];
        transListPipeline = out[10]; translPipeline = out[11]; regirPipeline = out[12];
        try {
            if (pipelineCacheFile != null) {
                PointerBuffer n = stack.mallocPointer(1);
                vkGetPipelineCacheData(dev, cache, n, null);
                if (n.get(0) > 0 && (old == null || n.get(0) != old.capacity())) {
                    ByteBuffer d = MemoryUtil.memAlloc((int) n.get(0));
                    if (vkGetPipelineCacheData(dev, cache, n, d) == VK_SUCCESS) {
                        byte[] arr = new byte[(int) n.get(0)];
                        d.get(arr);
                        java.nio.file.Files.createDirectories(pipelineCacheFile.getParent());
                        java.nio.file.Files.write(pipelineCacheFile, arr);
                    }
                    MemoryUtil.memFree(d);
                }
            }
        } catch (Exception ignored) { }
        if (old != null) MemoryUtil.memFree(old);
        vkDestroyPipelineCache(dev, cache, null);
    }

    private long computePipeline(String name, long cache) {
        try (MemoryStack stack = stackPush()) {
            LongBuffer p = stack.mallocLong(1);
            ByteBuffer code = loadSpirv("/texelrt/shaders/" + name + ".spv");
            VkShaderModuleCreateInfo smi = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code);
            check(vkCreateShaderModule(dev, smi, null, p), "shader module " + name);
            long module = p.get(0);
            VkComputePipelineCreateInfo.Buffer pci = VkComputePipelineCreateInfo.calloc(1, stack);
            pci.get(0).sType$Default().layout(pipeLayout);
            pci.get(0).stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
            check(vkCreateComputePipelines(dev, cache, pci, null, p), "pipeline " + name);
            vkDestroyShaderModule(dev, module, null);
            MemoryUtil.memFree(code);
            return p.get(0);
        }
    }

    private void updateDescriptors() {
        try (MemoryStack stack = stackPush()) {
            VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(21, stack);
            VkWriteDescriptorSetAccelerationStructureKHR asw = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack)
                .sType$Default().pAccelerationStructures(stack.longs(tlas));
            w.get(0).sType$Default().dstSet(descSet).dstBinding(0).descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR)
                .descriptorCount(1).pNext(asw.address());
            Tex[] texs = {atlas, atlasN, atlasS, atlasE};
            int[] texBindings = {1, 7, 8, 9};
            int[] texSlots = {1, 7, 8, 9};
            for (int i = 0; i < texs.length; i++) {
                VkDescriptorImageInfo.Buffer ii = VkDescriptorImageInfo.calloc(1, stack)
                    .sampler(sampler).imageView(texs[i].view).imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                w.get(texSlots[i]).sType$Default().dstSet(descSet).dstBinding(texBindings[i])
                    .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).pImageInfo(ii);
            }
            GpuBuffer[] bufs = {sectionBuf, gbuf, cacheBuf, outBuf, ubo};
            int[] bindings = {2, 3, 4, 5, 6};
            for (int i = 0; i < bufs.length; i++) {
                VkDescriptorBufferInfo.Buffer bi = VkDescriptorBufferInfo.calloc(1, stack)
                    .buffer(bufs[i].buffer).offset(0).range(VK_WHOLE_SIZE);
                w.get(2 + i).sType$Default().dstSet(descSet).dstBinding(bindings[i])
                    .descriptorType(bindings[i] == 6 ? VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER : VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                    .descriptorCount(1).pBufferInfo(bi);
            }
            VkDescriptorBufferInfo.Buffer lbi = VkDescriptorBufferInfo.calloc(1, stack)
                .buffer(lightBuf.buffer).offset(0).range(VK_WHOLE_SIZE);
            w.get(10).sType$Default().dstSet(descSet).dstBinding(10)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).pBufferInfo(lbi);
            VkDescriptorBufferInfo.Buffer fbi = VkDescriptorBufferInfo.calloc(1, stack)
                .buffer(fogBuf.buffer).offset(0).range(VK_WHOLE_SIZE);
            w.get(11).sType$Default().dstSet(descSet).dstBinding(11)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).pBufferInfo(fbi);
            VkDescriptorBufferInfo.Buffer rbi = VkDescriptorBufferInfo.calloc(1, stack)
                .buffer(rsvBuf.buffer).offset(0).range(VK_WHOLE_SIZE);
            w.get(12).sType$Default().dstSet(descSet).dstBinding(12)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).pBufferInfo(rbi);
            VkDescriptorBufferInfo.Buffer wbi = VkDescriptorBufferInfo.calloc(1, stack)
                .buffer(winBuf.buffer).offset(0).range(VK_WHOLE_SIZE);
            w.get(13).sType$Default().dstSet(descSet).dstBinding(13)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).pBufferInfo(wbi);
            VkDescriptorBufferInfo.Buffer ubi = VkDescriptorBufferInfo.calloc(1, stack)
                .buffer((upBuf != null ? upBuf : outBuf).buffer).offset(0).range(VK_WHOLE_SIZE);
            w.get(14).sType$Default().dstSet(descSet).dstBinding(14)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).pBufferInfo(ubi);
            GpuBuffer[] extra = {cellBuf, filtBuf, skyBuf, froxBuf, mirrorBuf, regirBuf};
            for (int i = 0; i < extra.length; i++) {
                w.get(15 + i).sType$Default().dstSet(descSet).dstBinding(15 + i).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
                    .pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(extra[i].buffer).offset(0).range(VK_WHOLE_SIZE));
            }
            vkUpdateDescriptorSets(dev, w, null);
        }
    }

    // ------------------------------------------------------------------ small vulkan helpers

    private VkCommandBuffer allocCmd(MemoryStack stack) {
        VkCommandBufferAllocateInfo ai = VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
            .commandPool(c.commandPool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1);
        PointerBuffer pb = stack.mallocPointer(1);
        check(vkAllocateCommandBuffers(dev, ai, pb), "allocate command buffer");
        return new VkCommandBuffer(pb.get(0), dev);
    }

    private VkCommandBuffer beginCmd(VkCommandBuffer cb, MemoryStack stack) {
        check(vkResetCommandBuffer(cb, 0), "reset cmd");
        VkCommandBufferBeginInfo bi = VkCommandBufferBeginInfo.calloc(stack).sType$Default()
            .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
        check(vkBeginCommandBuffer(cb, bi), "begin cmd");
        return cb;
    }

    private void submitWait(VkCommandBuffer cb, MemoryStack stack) {
        settle();
        VkSubmitInfo si = VkSubmitInfo.calloc(stack).sType$Default().pCommandBuffers(stack.pointers(cb.address()));
        long s0 = System.nanoTime();
        check(vkQueueSubmit(c.queue, si, fence), "vkQueueSubmit");
        long s1 = System.nanoTime();
        check(vkWaitForFences(dev, fence, true, Long.MAX_VALUE), "vkWaitForFences");
        check(vkResetFences(dev, fence), "vkResetFences");
        lastSubmitNs = s1 - s0;
        lastWaitNs = System.nanoTime() - s1;
    }

    private void memBarrier(VkCommandBuffer cb, MemoryStack stack, int srcStage, int dstStage, int srcAccess, int dstAccess) {
        VkMemoryBarrier.Buffer mb = VkMemoryBarrier.calloc(1, stack).sType$Default().srcAccessMask(srcAccess).dstAccessMask(dstAccess);
        vkCmdPipelineBarrier(cb, srcStage, dstStage, 0, mb, null, null);
    }

    private void imageBarrier(VkCommandBuffer cb, MemoryStack stack, long image, int oldLayout, int newLayout, int srcAccess, int dstAccess,
                              int srcStage, int dstStage) {
        VkImageMemoryBarrier.Buffer ib = VkImageMemoryBarrier.calloc(1, stack).sType$Default()
            .srcAccessMask(srcAccess).dstAccessMask(dstAccess).oldLayout(oldLayout).newLayout(newLayout)
            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).image(image);
        ib.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
        vkCmdPipelineBarrier(cb, srcStage, dstStage, 0, null, null, ib);
    }

    private static ByteBuffer loadSpirv(String resource) {
        try (InputStream in = RtRenderer.class.getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("missing shader resource " + resource);
            byte[] bytes = in.readAllBytes();
            ByteBuffer b = MemoryUtil.memAlloc(bytes.length);
            b.put(bytes).flip();
            return b;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ByteBuffer whitePixel() {
        ByteBuffer b = ByteBuffer.allocateDirect(4);
        b.put((byte) 255).put((byte) 255).put((byte) 255).put((byte) 255).flip();
        return b;
    }

    @Override
    public void close() {
        vkDeviceWaitIdle(dev);
        for (int i = 0; i < SHARED_SLOTS; i++) {
            if (shared[i] != null) shared[i].close();
            shared[i] = null;
        }
        idle();
        for (Pending p : pending) p.s.nOpaque = 0;
        pending.clear();
        retire();
        for (List<Chunk> l : List.of(freeChunks, curChunks)) { for (Chunk k : l) k.buf.close(); l.clear(); }
        if (batchScratch != null) batchScratch.close();
        for (Section s : new ArrayList<>(sections.values())) {
            vkDestroyAccelerationStructureKHR(dev, s.blas, null);
            pool.free(s.mem);
        }
        sections.clear();
        for (Section s : new ArrayList<>(lodSections.values())) {
            vkDestroyAccelerationStructureKHR(dev, s.blas, null);
            pool.free(s.mem);
        }
        lodSections.clear();
        pool.close();
        vkDestroyAccelerationStructureKHR(dev, tlas, null);
        vkDestroyAccelerationStructureKHR(dev, entBlas, null);
        for (GpuBuffer b : new GpuBuffer[]{entVerts, entBlasBuf, lightBuf, ubo, sectionBuf, instanceBuf, tlasBuf, tlasScratch, gbuf, winBuf, statBuf, frostBuf, cacheBuf, rsvBuf, fogBuf, cellBuf, filtBuf, skyBuf, froxBuf, mirrorBuf, regirBuf, outBuf, readback, staging, scratch}) {
            if (b != null) b.close();
        }
        for (long p : pipelines) vkDestroyPipeline(dev, p, null);
        if (upPipeline != 0) {
            vkDestroyPipeline(dev, upPipeline, null);
            vkDestroyPipelineLayout(dev, upLayout, null);
        }
        if (upBuf != null) upBuf.close();
        vkDestroyPipeline(dev, compactPipeline, null);
        vkDestroyPipeline(dev, transListPipeline, null);
        vkDestroyPipeline(dev, translPipeline, null);
        vkDestroyPipeline(dev, cellsPipeline, null);
        vkDestroyPipeline(dev, reconPipeline, null);
        vkDestroyPipeline(dev, reconNetPipeline, null);
        vkDestroyPipeline(dev, reconLatPipeline, null);
        vkDestroyPipeline(dev, skyPipeline, null);
        vkDestroyPipeline(dev, fogPipeline, null);
        vkDestroyPipeline(dev, regirPipeline, null);
        vkDestroyPipelineLayout(dev, pipeLayout, null);
        vkDestroyDescriptorPool(dev, descPool, null);
        vkDestroyDescriptorSetLayout(dev, dsLayout, null);
        vkDestroySampler(dev, sampler, null);
        destroyTexture(atlas);
        destroyTexture(atlasN);
        destroyTexture(atlasS);
        destroyTexture(atlasE);
        if (queryPool != 0) vkDestroyQueryPool(dev, queryPool, null);
        vkDestroyFence(dev, fence, null);
    }
}
