package dev.texelrt.vk;

/**
 * Chooses the internal render scale from the measured ray tracing frame time (s-0363).
 *
 * <p>The live game does not run at the 960x540 the headless benchmark uses: {@code render.resolutionScale} multiplies the window
 * framebuffer, and the ray tracer's cost grows faster than the pixel count (more visible texels, each a winner that traces a path).
 * On a 1080p window with the quality-max settings the tracer alone can take 30 ms, which with vsync on means every frame misses
 * the 16.7 ms period and the game drops to 30 fps. This governor holds the tracer's own frame time under a budget by scaling the
 * internal resolution between {@code minScale} and the user's {@code resolutionScale}; the presenter stretches the result back
 * to the window (it already supports any internal size).
 *
 * <p>The controller sees one wall time per frame and decides every {@link #DECIDE_NS}. Decisions use the MEDIAN of the frames in
 * that window, not a mean: a chunk upload or a GC pause is one 60-100 ms frame among fifteen, and must not move the resolution.
 * Down-moves are proportional and immediate (a heavy scene recovers in a few frames), up-moves are slow and need several quiet
 * decisions in a row, so the scale does not pump around the budget.
 *
 * <p>Pure logic (no Vulkan, clock injected) so the decisions can be tested outside the game.
 */
public final class ResGovernor {
    /** Scale steps: changes are quantised to this grid so the scale does not crawl by tiny fractions. */
    private static final double STEP = 0.025;
    /** Minimum time between two decisions. */
    private static final long DECIDE_NS = 250_000_000L;
    /** Minimum time between two up-moves. */
    private static final long UP_INTERVAL_NS = 1_000_000_000L;
    /** Frames kept for the median (about 250 ms at 60 fps). */
    private static final int WINDOW = 16;

    private final double[] ring = new double[WINDOW];
    private int ringN = 0, ringI = 0;
    private double scale = -1.0;       // < 0: not initialised yet
    private int under = 0;
    private long lastDecideNs = Long.MIN_VALUE / 2, lastUpNs = Long.MIN_VALUE / 2, changes = 0;
    private double lastMedMs = 0.0;

    /** Forgets the history (tracer switched on, scene replaced, settings changed). */
    public void reset() {
        scale = -1.0;
        ringN = 0;
        ringI = 0;
        under = 0;
        lastDecideNs = Long.MIN_VALUE / 2;
        lastUpNs = Long.MIN_VALUE / 2;
        lastMedMs = 0.0;
    }

    /** Current scale after the last decision, clamped to the current bounds. */
    public double scale(double maxScale, double minScale) {
        return clamp(scale < 0 ? maxScale : scale, Math.min(minScale, maxScale), maxScale);
    }

    /** Median frame time of the last decision window (ms), for the perf log. */
    public double windowMedianMs() { return lastMedMs; }

    /** Number of scale changes since the last reset. */
    public long changeCount() { return changes; }

    /**
     * @param frameNs  wall time of the previous ray traced frame (0 = no measurement)
     * @param maxScale the user's render.resolutionScale (upper bound)
     * @param minScale lower bound, so the image never turns into a mosaic
     * @param budgetMs target wall time of the tracer
     * @param nowNs    caller's clock (System.nanoTime())
     * @return the scale to render this frame with
     */
    public double update(long frameNs, double maxScale, double minScale, double budgetMs, long nowNs) {
        double lo = Math.min(minScale, maxScale);
        if (scale < 0.0) scale = maxScale;
        if (frameNs <= 0L) return clamp(scale, lo, maxScale);          // no measurement yet: keep the scale
        ring[ringI] = Math.min(frameNs / 1e6, 1000.0);                 // clamp absurd values, they only cost a slot
        ringI = (ringI + 1) % WINDOW;
        if (ringN < WINDOW) ringN++;
        if (nowNs - lastDecideNs < DECIDE_NS || ringN < 3) return clamp(scale, lo, maxScale);
        lastDecideNs = nowNs;
        double med = median();
        lastMedMs = med;
        ringN = 0;
        ringI = 0;
        if (med > budgetMs * 1.10) {
            double f = clamp(budgetMs * 0.97 / med, 0.55, 0.94);       // aim just under the budget, never more than 1.8x a step
            double next = quantise(clamp(scale * f, lo, maxScale));
            under = 0;
            if (next < scale - 1e-6) change(next, nowNs);
        } else if (med < budgetMs * 0.75) {
            if (++under >= 2 && nowNs - lastUpNs >= UP_INTERVAL_NS) {
                double next = quantise(clamp(scale / 0.93, lo, maxScale));
                under = 0;
                if (next > scale + 1e-6) change(next, nowNs);
            }
        } else {
            under = 0;
        }
        return clamp(scale, lo, maxScale);
    }

    private void change(double next, long nowNs) {
        scale = next;
        lastUpNs = nowNs;              // rate-limits the next up-move, and is harmless for down-moves
        changes++;
    }

    private double median() {
        double[] v = new double[ringN];
        System.arraycopy(ring, 0, v, 0, ringN);
        java.util.Arrays.sort(v);
        return ringN % 2 == 1 ? v[ringN / 2] : 0.5 * (v[ringN / 2 - 1] + v[ringN / 2]);
    }

    private static double quantise(double v) { return Math.round(v / STEP) * STEP; }

    private static double clamp(double v, double lo, double hi) { return v < lo ? lo : (v > hi ? hi : v); }
}
