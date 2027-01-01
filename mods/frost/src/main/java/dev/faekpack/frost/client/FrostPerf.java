package dev.faekpack.frost.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** -Dfaek_frost.perf=true logs the CPU cost every 5 s: field tick, overlay frame (update + draw calls), chunk mesh builds. */
final class FrostPerf {
    private FrostPerf() {}

    private static final boolean ON = Boolean.getBoolean("faek_frost.perf");
    private static final Logger LOG = LoggerFactory.getLogger("faek_frost");
    private static final long[] SUM = new long[3], MAX = new long[3], N = new long[3];
    private static long since = System.nanoTime();

    static void tick(long ns) { add(0, ns); }
    static void frame(long ns) { add(1, ns); }
    static void build(long ns) { add(2, ns); }

    private static void add(int i, long ns) {
        if (!ON) return;
        SUM[i] += ns;
        MAX[i] = Math.max(MAX[i], ns);
        N[i]++;
        if (System.nanoTime() - since < 5_000_000_000L) return;
        since = System.nanoTime();
        LOG.info(String.format("FROSTPERF tick %.2f/%.2f ms (avg/max, n=%d) | overlay frame %.2f/%.2f ms (n=%d) | chunk build %.2f/%.2f ms (n=%d)",
            ms(0), MAX[0] / 1e6, N[0], ms(1), MAX[1] / 1e6, N[1], ms(2), MAX[2] / 1e6, N[2]));
        for (int k = 0; k < 3; k++) SUM[k] = MAX[k] = N[k] = 0;
    }

    private static double ms(int i) { return N[i] == 0 ? 0 : SUM[i] / 1e6 / N[i]; }
}
