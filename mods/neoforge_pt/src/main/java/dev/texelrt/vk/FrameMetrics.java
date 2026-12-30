package dev.texelrt.vk;

import java.nio.ByteBuffer;
import java.util.Locale;

/**
 * s-0535: temporal spike stability - stray texels that receive a single strong illumination sample ("fireflies": one path found a lamp through a
 * one-texel gap and lit the whole texel ten times too bright). They show as stars that blink in and out while moving and are the worst kind of noise,
 * because a temporal filter cannot average them away without smearing real highlights.
 *
 * <p>Two numbers per sampled frame, both normalised per megapixel of the picture:
 * <ul>
 * <li><b>spikes</b> - texels clearly brighter than every one of their eight neighbours (luma more than 1.5x the neighbourhood maximum plus a small floor).
 *     A real light source is not a spike: it is bright together with the wall behind it.</li>
 * <li><b>flash</b> - of those, the ones that were dark in the previous sampled frame. This is the temporal part: a stray illumination that lasts one frame.</li>
 * </ul>
 * plus the mean and worst excess over the neighbourhood (how far over the top the spike is) and "stable", the count of texels that stay bright
 * (real lamps, lava): the same picture with a higher stable count should not be read as noisier.
 *
 * <p>Cost: one luma pass, two max-filter passes and one comparison pass over the frame, every {@link #EVERY}th frame (~0.5 ms per game frame on 1080p).
 * The luma of the previous sampled frame is kept, nothing else. Pure Java and no game types, so the headless benchmarks use the same code.
 */
public final class FrameMetrics {
    /** Sample every Nth frame: full resolution (a stray texel is one pixel wide) but not every frame. */
    private static final int EVERY = 4;

    private byte[] prev, lum, tmp;
    private int w, h, n, frames, spikes, flashes, stable;
    private double excess, worst;

    /** Reads one finished RGBA8 frame (row 0 = top). Absolute access, so the buffer's position does not matter. */
    public void sample(ByteBuffer rgba, int width, int height) {
        if (width <= 2 || height <= 2 || ++n % EVERY != 0) return;
        int px = width * height;
        if (prev == null || w != width || h != height) {
            prev = new byte[px];
            lum = new byte[px];
            tmp = new byte[px];
            w = width;
            h = height;
        }
        frames++;
        for (int i = 0, o = 0; i < px; i++, o += 4) {
            int l = ((rgba.get(o) & 255) * 54 + (rgba.get(o + 1) & 255) * 183 + (rgba.get(o + 2) & 255) * 19) >> 8;
            lum[i] = (byte) l;
        }
        for (int y = 0; y < height; y++) {                       // horizontal max of three
            int row = y * width;
            tmp[row] = lum[row];
            for (int x = 1; x < width - 1; x++) {
                int a = lum[row + x - 1] & 255, b = lum[row + x] & 255, c = lum[row + x + 1] & 255;
                tmp[row + x] = (byte) Math.max(b, Math.max(a, c));
            }
            tmp[row + width - 1] = lum[row + width - 1];
        }
        for (int i = 0; i < width; i++) tmp[i] = lum[i];          // first row: itself, no vertical window
        for (int y = 1; y < height - 1; y++) {
            int row = y * width;
            for (int x = 1; x < width - 1; x++) {
                int i = row + x;
                int l = lum[i] & 255;
                byte pl = prev[i];
                prev[i] = (byte) l;
                if (l < 60) continue;
                int a = tmp[i - width] & 255, c = tmp[i + width] & 255;      // rows above and below, three wide
                int side = Math.max(lum[i - 1] & 255, lum[i + 1] & 255);      // same row, left and right
                int mx = Math.max(side, Math.max(a, c));                      // the eight NEIGHBOURS, never the texel itself
                if (l > mx * 3 / 2 + 16) {                       // brighter than everything around it
                    spikes++;
                    double e = (l - mx) / 255.0;
                    excess += e;
                    if (e > worst) worst = e;
                    if ((pl & 255) * 2 < l) flashes++;           // and dark one frame ago
                } else if ((pl & 255) > 60) {
                    stable++;                                    // stayed bright: lamps, lava, sky - context for the two numbers above
                }
            }
        }
        int last = width * (height - 1);
        System.arraycopy(lum, last, prev, last, width);          // keep the border for the next comparison
    }

    /** Spikes and flashes since the previous call (per megapixel of the sampled pictures), then starts over. */
    public String summaryAndReset() {
        double mpx = Math.max(1e-6, w * (double) h * frames / 1e6);
        String s = String.format(Locale.ROOT, "spikes %.1f/Mpx flash %.1f/Mpx excess %.2f worst %.2f steady %.0f/Mpx",
            spikes / mpx, flashes / mpx, spikes > 0 ? excess / spikes : 0.0, worst, stable / mpx);
        frames = 0;
        spikes = 0;
        flashes = 0;
        stable = 0;
        excess = 0;
        worst = 0;
        return s;
    }
}
