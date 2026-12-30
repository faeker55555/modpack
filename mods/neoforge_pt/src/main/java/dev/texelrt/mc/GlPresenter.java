package dev.texelrt.mc;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import dev.texelrt.TexelRtMod;
import dev.texelrt.vk.RtRenderer;
import dev.texelrt.vk.SharedBuffer;
import dev.texelrt.vk.VulkanContext;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.lwjgl.opengl.EXTMemoryObject;
import org.lwjgl.opengl.EXTMemoryObjectFD;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/**
 * Shows the ray traced image over the vanilla frame and writes its depth, so everything drawn afterwards (OverlayPass: particles, rain, outline ...) is hidden by
 * exactly the surfaces that are on screen.
 *
 * <p><b>Zero-copy path (s-0537).</b> The tracer leaves the frame in a Vulkan buffer whose memory OpenGL has imported (VK_KHR_external_memory_fd +
 * GL_EXT_memory_object_fd). It is bound as pixel unpack buffer and copied into the textures by the GPU: nothing crosses PCIe and the game thread copies nothing.
 * Three buffers rotate; Vulkan's fence is waited for before GL reads one, a GL fence before Vulkan writes it again.
 * <b>Host path.</b> If the extensions are missing, GL runs on another GPU or an import fails, the frame goes through host memory as before.
 *
 * <p>All texture work goes through {@link GlStateManager} (so nothing gets out of sync with the state Minecraft
 * tracks) and every GL call that touches a client buffer sets the complete pixel-store state first: a stale
 * UNPACK_ROW_LENGTH / UNPACK_SKIP_* left behind by other GL code makes the driver read past the end of our frame
 * buffer, which is the kind of out-of-bounds copy that took the NVIDIA GL driver down (crash_reports/151226, see
 * README "Crash while the tracer runs").
 */
public final class GlPresenter {
    /** Every pixel-store parameter that changes how a 2D upload reads its client buffer. */
    private static final int[] UNPACK_PARAMS = {
        GL11.GL_UNPACK_ALIGNMENT, GL11.GL_UNPACK_ROW_LENGTH, GL11.GL_UNPACK_SKIP_PIXELS,
        GL11.GL_UNPACK_SKIP_ROWS, GL11.GL_UNPACK_SWAP_BYTES, GL11.GL_UNPACK_LSB_FIRST
    };
    private static final int[] UNPACK_VALUES = {4, 0, 0, 0, GL11.GL_FALSE, GL11.GL_FALSE};
    /** -Dtexelrt.glCheck=true: drain GL errors after our uploads so a driver complaint shows up in latest.log. */
    private static final boolean GL_CHECK = Boolean.getBoolean("texelrt.glCheck");
    private static int glErrors = 0;

    private int tex = 0, w = 0, h = 0, depthTex = 0, dw = 0, dh = 0;
    private int program = 0, vao = 0, uDepth = -1;
    private long skipped = 0;

    /** GL names of an imported frame buffer and the fence behind our last read of it. */
    private static final class Slot {
        SharedBuffer src;
        int memory, buffer;
        long fence;
    }
    private final Slot[] slots = new Slot[RtRenderer.SHARED_SLOTS];
    private int share = 0;             // 0 not checked yet, 1 usable, -1 not usable

    // ------------------------------------------------------------------ zero-copy path
    public boolean canShare(VulkanContext ctx) {
        if (share == 0) {
            String why = shareProblem(ctx);
            share = why == null ? 1 : -1;
            if (why == null) TexelRtMod.LOG.info("TexelRT: zero-copy present on (frames stay in video memory)");
            else TexelRtMod.LOG.info("TexelRT: zero-copy present off, frames go through host memory: {}", why);
        }
        return share > 0;
    }

    /** One word for the log / HUD. */
    public String path() { return share > 0 ? "zero-copy" : "host"; }

    private static String shareProblem(VulkanContext ctx) {
        if (!ctx.externalMemoryFd) return "the Vulkan device has no VK_KHR_external_memory_fd";
        GLCapabilities caps = GL.getCapabilities();
        if (!caps.GL_EXT_memory_object || !caps.GL_EXT_memory_object_fd) return "the OpenGL driver has no GL_EXT_memory_object_fd";
        if (caps.glBufferStorageMemEXT == 0L) return "the OpenGL driver has no glBufferStorageMemEXT";
        try (MemoryStack st = MemoryStack.stackPush()) {
            ByteBuffer id = st.malloc(16);
            int n = GL11.glGetInteger(EXTMemoryObject.GL_NUM_DEVICE_UUIDS_EXT);
            for (int i = 0; i < n; i++) {
                EXTMemoryObject.glGetUnsignedBytei_vEXT(EXTMemoryObject.GL_DEVICE_UUID_EXT, i, id);
                boolean same = true;
                for (int k = 0; k < 16; k++) same &= id.get(k) == ctx.deviceUuid[k];
                if (same) return null;
            }
        }
        return "OpenGL and Vulkan run on different GPUs";
    }

    /** Waits until GL has read slot {@code i} for the last time (practically never: that was two frames ago), so Vulkan may write it. */
    public void awaitSlot(int i) {
        Slot s = slots[i];
        if (s == null || s.fence == 0L) return;
        GL32.glClientWaitSync(s.fence, GL32.GL_SYNC_FLUSH_COMMANDS_BIT, 50_000_000L);
        GL32.glDeleteSync(s.fence);
        s.fence = 0L;
    }

    private Slot slot(SharedBuffer sb, int i) {
        Slot s = slots[i];
        if (s != null && s.src == sb) return s;
        if (s != null) free(s);
        slots[i] = null;
        for (int k = 0; k < 16 && GL11.glGetError() != 0; k++) { }        // errors of other code must not be blamed on the import
        s = new Slot();
        s.src = sb;
        s.memory = EXTMemoryObject.glCreateMemoryObjectsEXT();
        EXTMemoryObjectFD.glImportMemoryFdEXT(s.memory, sb.allocationSize, EXTMemoryObjectFD.GL_HANDLE_TYPE_OPAQUE_FD_EXT, sb.takeFd());
        s.buffer = GL15.glGenBuffers();
        GlStateManager._glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, s.buffer);
        EXTMemoryObject.glBufferStorageMemEXT(GL21.GL_PIXEL_UNPACK_BUFFER, sb.size, s.memory, 0L);
        GlStateManager._glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        int err = GL11.glGetError();
        if (err != 0) {
            free(s);
            share = -1;
            TexelRtMod.LOG.warn("TexelRT: importing a Vulkan frame buffer failed (GL error 0x{}), frames go through host memory from now on", Integer.toHexString(err));
            return null;
        }
        slots[i] = s;
        return s;
    }

    private static void free(Slot s) {
        if (s.fence != 0L) GL32.glDeleteSync(s.fence);
        if (s.buffer != 0) GL15.glDeleteBuffers(s.buffer);
        if (s.memory != 0) EXTMemoryObject.glDeleteMemoryObjectsEXT(s.memory);
    }

    /** Shows a frame the tracer left in {@code sb}: RGBA8 colour, then float view depth. False when it could not be shown. */
    public boolean presentShared(SharedBuffer sb, int i, int width, int height, int depthW, int depthH, Matrix4f proj) {
        if (sb == null || width <= 0 || height <= 0) return false;
        if (sb.size < ((long) width * height + (long) depthW * depthH) * 4L) return false;
        Slot s = slot(sb, i);
        if (s == null) return false;
        prepareTextures(width, height, depthW, depthH);
        GlStateManager._glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, s.buffer);       // from here on "pointers" are offsets into the shared buffer
        upload(width, height, depthW, depthH, 0L);
        GlStateManager._glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        if (s.fence != 0L) GL32.glDeleteSync(s.fence);
        s.fence = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        if (GL_CHECK) checkGl("shared frame copy");
        draw(proj, depthW, width);
        return true;
    }

    // ------------------------------------------------------------------ host path
    /** Shows a frame from host memory; {@code data} holds the colour and, when {@code depthW > 0}, the depth right behind it. */
    public boolean present(ByteBuffer data, int width, int height, int depthW, int depthH, Matrix4f proj) {
        if (data == null || width <= 0 || height <= 0) return false;
        long needed = ((long) width * height + (long) depthW * depthH) * 4L;
        if (data.remaining() < needed) {           // never hand the driver a short buffer
            if (skipped++ % 600 == 0) {
                TexelRtMod.LOG.warn("TexelRT: frame buffer too small ({} bytes for {}x{} + {}x{}), upload skipped",
                    data.remaining(), width, height, depthW, depthH);
            }
            return false;
        }
        prepareTextures(width, height, depthW, depthH);
        GlStateManager._glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        upload(width, height, depthW, depthH, MemoryUtil.memAddress(data));      // direct buffer: hand the driver the address
        if (GL_CHECK) checkGl("frame upload");
        draw(proj, depthW, width);
        return true;
    }

    // ------------------------------------------------------------------ shared by both
    private void prepareTextures(int width, int height, int depthW, int depthH) {
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);        // everything on texture unit 0, deterministic
        GlStateManager._glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        setUnpackState();
        if (tex == 0) tex = GlStateManager._genTexture();
        if (w != width || h != height) {
            GlStateManager._bindTexture(tex);
            GlStateManager._texImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, null);
            parameters(GL11.GL_LINEAR);
            w = width;
            h = height;
        }
        if (depthW > 0 && (depthTex == 0 || dw != depthW || dh != depthH)) {
            if (depthTex == 0) depthTex = GlStateManager._genTexture();
            GlStateManager._bindTexture(depthTex);
            GlStateManager._texImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_R32F, depthW, depthH, 0, GL11.GL_RED, GL11.GL_FLOAT, null);
            parameters(GL11.GL_NEAREST);
            dw = depthW;
            dh = depthH;
        }
    }

    private static void parameters(int filter) {
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, filter);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, filter);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, 0x812F); // GL_CLAMP_TO_EDGE
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, 0x812F);
    }

    private void upload(int width, int height, int depthW, int depthH, long base) {
        GlStateManager._bindTexture(tex);
        GlStateManager._texSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, width, height, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, base);
        if (depthW > 0) {
            GlStateManager._bindTexture(depthTex);
            GlStateManager._texSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, depthW, depthH, GL11.GL_RED, GL11.GL_FLOAT, base + (long) width * height * 4L);
        }
    }

    private static final String VERT = """
        #version 150
        out vec2 uv;
        void main() {
            vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
            uv = vec2(p.x, 1.0 - p.y);
            gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
        }
        """;
    /** Depth.xy = z and w terms of the projection, Depth.zw = bias: the image may be coarser than the window, cracks and outlines must still win on their own block. */
    private static final String FRAG = """
        #version 150
        uniform sampler2D Colour;
        uniform sampler2D ViewZ;
        uniform vec4 Depth;
        in vec2 uv;
        out vec4 frag;
        void main() {
            frag = vec4(texture(Colour, uv).rgb, 1.0);
            float z = max(texture(ViewZ, uv).r, 0.01) * Depth.z + Depth.w;
            gl_FragDepth = clamp((Depth.y / z - Depth.x) * 0.5 + 0.5, 0.0, 1.0);
        }
        """;

    private static int shader(int type, String src) {
        int s = GL20.glCreateShader(type);
        GL20.glShaderSource(s, src);
        GL20.glCompileShader(s);
        if (GL20.glGetShaderi(s, GL20.GL_COMPILE_STATUS) == 0) throw new IllegalStateException("TexelRT present shader: " + GL20.glGetShaderInfoLog(s));
        return s;
    }

    private Matrix4f lastProj;
    private int lastDepthW, lastW;

    /** Draws the last frame once more: no Vulkan work, no upload. False when there is none. */
    public boolean again() {
        if (tex == 0 || lastProj == null) return false;
        draw(lastProj, lastDepthW, lastW);
        return true;
    }

    /** True while frames stay in video memory. */
    public boolean sharing() { return share > 0 && RtConfig.ZERO_COPY.get(); }

    private void draw(Matrix4f m, int depthW, int width) {
        lastProj = m;
        lastDepthW = depthW;
        lastW = width;
        BufferUploader.reset();                                    // Minecraft remembers the vertex buffer it bound last
        int before = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        if (program == 0) {
            int v = shader(GL20.GL_VERTEX_SHADER, VERT), f = shader(GL20.GL_FRAGMENT_SHADER, FRAG);
            program = GL20.glCreateProgram();
            GL20.glAttachShader(program, v);
            GL20.glAttachShader(program, f);
            GL20.glLinkProgram(program);
            if (GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) == 0) throw new IllegalStateException("TexelRT present program: " + GL20.glGetProgramInfoLog(program));
            GL20.glDeleteShader(v);
            GL20.glDeleteShader(f);
            GlStateManager._glUseProgram(program);
            GL20.glUniform1i(GL20.glGetUniformLocation(program, "Colour"), 0);
            GL20.glUniform1i(GL20.glGetUniformLocation(program, "ViewZ"), 1);
            uDepth = GL20.glGetUniformLocation(program, "Depth");
            vao = GL30.glGenVertexArrays();
        }
        GlStateManager._glUseProgram(program);
        // projection = P0 * bobbing: row 2 = c * B2 + (0,0,0,d), row 3 = -B2, so c and d come out by projecting row 2 on row 3
        float c = -(m.m02() * m.m03() + m.m12() * m.m13() + m.m22() * m.m23()), d = m.m32() + c * m.m33();
        boolean coarse = depthW * 10 < Minecraft.getInstance().getWindow().getWidth() * 9;
        GL20.glUniform4f(uDepth, c, d, coarse ? 1.012f : 1.002f, coarse ? 0.02f : 0.004f);

        RenderSystem.disableBlend();
        RenderSystem.disableCull();
        RenderSystem.colorMask(true, true, true, true);
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(GL11.GL_ALWAYS);
        RenderSystem.depthMask(depthW > 0);                        // without a depth image vanilla's own depth stays
        GlStateManager._activeTexture(GL13.GL_TEXTURE1);
        GlStateManager._bindTexture(depthW > 0 ? depthTex : 0);
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        GlStateManager._bindTexture(tex);
        GlStateManager._glBindVertexArray(vao);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        GlStateManager._glBindVertexArray(0);

        RenderSystem.depthFunc(GL11.GL_LEQUAL);
        RenderSystem.depthMask(true);
        RenderSystem.enableCull();
        GlStateManager._glUseProgram(before);                      // Minecraft caches the program id: give it back what it had
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);           // unit 0 is what vanilla leaves active too
        if (GL_CHECK) checkGl("present draw");
    }

    /** Complete pixel-store state for a tightly packed RGBA8 upload (no stale row length / skips). */
    static void setUnpackState() {
        for (int i = 0; i < UNPACK_PARAMS.length; i++) GlStateManager._pixelStore(UNPACK_PARAMS[i], UNPACK_VALUES[i]);
    }

    /** Complete pixel-store state for a tightly packed RGBA8 readback. */
    static void setPackState() {
        GlStateManager._pixelStore(GL11.GL_PACK_ALIGNMENT, 4);
        GlStateManager._pixelStore(GL11.GL_PACK_ROW_LENGTH, 0);
        GlStateManager._pixelStore(GL11.GL_PACK_SKIP_PIXELS, 0);
        GlStateManager._pixelStore(GL11.GL_PACK_SKIP_ROWS, 0);
        GlStateManager._pixelStore(GL11.GL_PACK_SWAP_BYTES, GL11.GL_FALSE);
        GlStateManager._pixelStore(GL11.GL_PACK_LSB_FIRST, GL11.GL_FALSE);
    }

    static boolean glCheckEnabled() { return GL_CHECK; }

    /** Reports a GL error; the first ones disable the tracer through the controller's failure path. */
    static void checkGl(String what) {
        int err = GL11.glGetError();
        if (err == 0) return;
        String msg = String.format("TexelRT: GL error 0x%04X after %s", err, what);
        if (++glErrors == 1) TexelRtMod.LOG.error(msg);
        if (glErrors <= 8) throw new IllegalStateException(msg);
    }

    public void close() {
        if (!RenderSystem.isOnRenderThreadOrInit()) return;        // JVM shutdown hook: the GL context dies with the process, and GL calls from here only throw
        if (tex != 0) GlStateManager._deleteTexture(tex);
        if (depthTex != 0) GlStateManager._deleteTexture(depthTex);
        if (program != 0) GL20.glDeleteProgram(program);
        if (vao != 0) GL30.glDeleteVertexArrays(vao);
        for (int i = 0; i < slots.length; i++) {
            if (slots[i] != null) free(slots[i]);
            slots[i] = null;
        }
        tex = depthTex = program = vao = 0;
        w = h = dw = dh = 0;
    }
}
