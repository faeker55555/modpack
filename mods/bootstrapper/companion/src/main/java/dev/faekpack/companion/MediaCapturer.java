package dev.faekpack.companion;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class MediaCapturer {
    private static final Logger LOG = LoggerFactory.getLogger("FaekPack-MediaCapturer");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    private boolean pendingShot;
    private Consumer<Path> shotCallback;

    private boolean recording;
    private int recW, recH, recFps, recMaxSec;
    private long recStartNs, recNextFrameNs, recFrameIntervalNs;
    private Path recOutput;
    private Process ffmpegProc;
    private Thread writerThread;
    private BlockingQueue<byte[]> frameQueue;
    private final int[] pbos = new int[2];
    private int pboWriteIdx;
    private boolean pboPrimed;
    private Consumer<Path> recFinishedCallback;
    private Consumer<String> recErrorCallback;

    public boolean isRecording() {
        return recording;
    }

    public int elapsedSec() {
        if (!recording) return 0;
        return (int) Math.max(0, (System.nanoTime() - recStartNs) / 1_000_000_000L);
    }

    public int maxDurationSec() {
        return recMaxSec;
    }

    public void queueScreenshot(Consumer<Path> onCaptured) {
        this.pendingShot = true;
        this.shotCallback = onCaptured;
    }

    public String startRecording(Minecraft mc, IssueCatcherConfig cfg, Consumer<Path> onFinished, Consumer<String> onError) {
        if (recording) return "Already recording";
        String ffmpeg = cfg.resolveFfmpeg();
        if (ffmpeg == null) {
            return "ffmpeg not found on PATH (needed for MP4 recording; screenshots still work).";
        }
        RenderTarget rt = mc.getMainRenderTarget();
        int w = rt.width, h = rt.height;
        if (w <= 0 || h <= 0) return "Invalid framebuffer size";

        try {
            Files.createDirectories(IssueCatcherConfig.issuesDir());
            Path out = IssueCatcherConfig.issuesDir().resolve("clip-" + TS.format(Instant.now()) + ".mp4");
            List<String> cmd = new ArrayList<>();
            cmd.add(ffmpeg);
            cmd.add("-y");
            cmd.add("-f"); cmd.add("rawvideo");
            cmd.add("-pixel_format"); cmd.add("rgba");
            cmd.add("-video_size"); cmd.add(w + "x" + h);
            cmd.add("-framerate"); cmd.add(String.valueOf(cfg.fps));
            cmd.add("-i"); cmd.add("-");
            cmd.add("-vf"); cmd.add("vflip,pad=ceil(iw/2)*2:ceil(ih/2)*2");
            cmd.add("-c:v"); cmd.add("libx264");
            cmd.add("-preset"); cmd.add("ultrafast");
            cmd.add("-tune"); cmd.add("zerolatency");
            cmd.add("-crf"); cmd.add("23");
            cmd.add("-pix_fmt"); cmd.add("yuv420p");
            cmd.add("-movflags"); cmd.add("+faststart");
            cmd.add(out.toAbsolutePath().toString());

            Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            BlockingQueue<byte[]> q = new ArrayBlockingQueue<>(48);
            Thread wt = new Thread(() -> {
                try (OutputStream os = proc.getOutputStream()) {
                    while (true) {
                        byte[] frame = q.poll(200, TimeUnit.MILLISECONDS);
                        if (frame != null) {
                            if (frame.length == 0) break;
                            os.write(frame);
                        }
                    }
                    os.flush();
                } catch (Exception e) {
                    LOG.warn("ffmpeg writer ended: {}", e.getMessage());
                }
            }, "faekpack-mp4-writer");
            wt.setDaemon(true);
            wt.start();

            // Drain ffmpeg stdout/stderr asynchronously so pipe never blocks
            Thread dt = new Thread(() -> {
                try (var is = proc.getInputStream()) {
                    byte[] buf = new byte[4096];
                    while (is.read(buf) != -1) { }
                } catch (Exception ignored) {
                }
            }, "faekpack-ffmpeg-drain");
            dt.setDaemon(true);
            dt.start();

            int byteSize = w * h * 4;
            for (int i = 0; i < 2; i++) {
                pbos[i] = GL15.glGenBuffers();
                GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pbos[i]);
                GL15.glBufferData(GL21.GL_PIXEL_PACK_BUFFER, byteSize, GL15.GL_STREAM_READ);
            }
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);

            this.recW = w;
            this.recH = h;
            this.recFps = cfg.fps;
            this.recMaxSec = cfg.maxDurationSec;
            this.recFrameIntervalNs = 1_000_000_000L / Math.max(1, cfg.fps);
            this.recStartNs = System.nanoTime();
            this.recNextFrameNs = recStartNs;
            this.recOutput = out;
            this.ffmpegProc = proc;
            this.writerThread = wt;
            this.frameQueue = q;
            this.pboWriteIdx = 0;
            this.pboPrimed = false;
            this.recFinishedCallback = onFinished;
            this.recErrorCallback = onError;
            this.recording = true;
            return null;
        } catch (Exception e) {
            LOG.error("Failed to start MP4 recording", e);
            return "Failed to start ffmpeg: " + e.getMessage();
        }
    }

    public void stopRecording() {
        if (!recording) return;
        recording = false;

        for (int i = 0; i < 2; i++) {
            if (pbos[i] != 0) {
                GL15.glDeleteBuffers(pbos[i]);
                pbos[i] = 0;
            }
        }
        GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);

        final BlockingQueue<byte[]> q = this.frameQueue;
        final Thread wt = this.writerThread;
        final Process proc = this.ffmpegProc;
        final Path out = this.recOutput;
        final Consumer<Path> cb = this.recFinishedCallback;
        final Consumer<String> errCb = this.recErrorCallback;

        this.frameQueue = null;
        this.writerThread = null;
        this.ffmpegProc = null;

        Thread finisher = new Thread(() -> {
            try {
                if (q != null) q.put(new byte[0]);
                if (wt != null) wt.join(5000);
                if (proc != null) {
                    boolean exited = proc.waitFor(10, TimeUnit.SECONDS);
                    if (!exited) proc.destroyForcibly();
                }
                if (out != null && Files.exists(out) && Files.size(out) > 0) {
                    if (cb != null) Minecraft.getInstance().execute(() -> cb.accept(out));
                } else {
                    if (errCb != null) Minecraft.getInstance().execute(() -> errCb.accept("MP4 file was empty or ffmpeg failed."));
                }
            } catch (Exception e) {
                LOG.error("Error finalizing MP4", e);
                if (errCb != null) Minecraft.getInstance().execute(() -> errCb.accept("MP4 finalize error: " + e.getMessage()));
            }
        }, "faekpack-mp4-finish");
        finisher.setDaemon(true);
        finisher.start();
    }

    /** Called in RenderGuiEvent.Post BEFORE drawing any recording HUD badge. */
    public void onRenderFrame(Minecraft mc) {
        if (pendingShot) {
            pendingShot = false;
            Consumer<Path> cb = shotCallback;
            shotCallback = null;
            try {
                Files.createDirectories(IssueCatcherConfig.issuesDir());
                Path out = IssueCatcherConfig.issuesDir().resolve("shot-" + TS.format(Instant.now()) + ".png");
                try (NativeImage img = Screenshot.takeScreenshot(mc.getMainRenderTarget())) {
                    img.writeToFile(out);
                }
                if (cb != null) cb.accept(out);
            } catch (Exception e) {
                LOG.error("Failed to capture screenshot", e);
            }
        }

        if (!recording) return;
        long now = System.nanoTime();
        if (now - recStartNs >= recMaxSec * 1_000_000_000L) {
            stopRecording();
            return;
        }
        if (now < recNextFrameNs) return;
        recNextFrameNs += recFrameIntervalNs;
        if (recNextFrameNs < now - recFrameIntervalNs) recNextFrameNs = now + recFrameIntervalNs;

        RenderTarget rt = mc.getMainRenderTarget();
        if (rt.width != recW || rt.height != recH) {
            // Resolution changed mid-recording; stop cleanly so mp4 stays valid
            stopRecording();
            return;
        }
        if (ffmpegProc != null && !ffmpegProc.isAlive()) {
            stopRecording();
            return;
        }

        int readIdx = 1 - pboWriteIdx;
        if (pboPrimed && frameQueue != null && frameQueue.remainingCapacity() > 0) {
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pbos[readIdx]);
            ByteBuffer mapped = GL15.glMapBuffer(GL21.GL_PIXEL_PACK_BUFFER, GL15.GL_READ_ONLY);
            if (mapped != null) {
                byte[] copy = new byte[recW * recH * 4];
                mapped.get(copy);
                GL15.glUnmapBuffer(GL21.GL_PIXEL_PACK_BUFFER);
                frameQueue.offer(copy);
            }
        }

        GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 4);
        GL11.glPixelStorei(GL11.GL_PACK_ROW_LENGTH, 0);
        GL11.glPixelStorei(GL11.GL_PACK_SKIP_PIXELS, 0);
        GL11.glPixelStorei(GL11.GL_PACK_SKIP_ROWS, 0);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, rt.frameBufferId);
        GL11.glReadBuffer(rt.frameBufferId == 0 ? GL11.GL_BACK : GL30.GL_COLOR_ATTACHMENT0);
        GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pbos[pboWriteIdx]);
        GL11.glReadPixels(0, 0, recW, recH, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
        GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);

        pboWriteIdx = readIdx;
        pboPrimed = true;
    }
}
