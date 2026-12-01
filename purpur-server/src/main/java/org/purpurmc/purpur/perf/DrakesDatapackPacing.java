package org.purpurmc.purpur.perf;

import com.mojang.logging.LogUtils;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;

/**
 * Spreads datapack work over ticks when it does not fit in one, with the same rule for every datapack namespace.
 * While the average cost of all tick and scheduled functions fits the budget, nothing changes. Above it, the
 * costliest namespaces take turns resting for a tick; no namespace ever rests two ticks in a row. A resting
 * namespace skips its tick functions and has its scheduled functions moved to the next tick. Main thread only.
 *
 * <p>Settings in {@code drakes-data/perf.yml}: {@code datapack-pacing.enabled} (default true) and
 * {@code datapack-pacing.budget-ms} (default 20).</p>
 */
public final class DrakesDatapackPacing {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Map<String, Load> LOADS = new TreeMap<>();
    private static final double SMOOTHING = 0.05;
    private static final double NEGLIGIBLE_MS = 0.5;
    private static final int REPORT_TICKS = 6000;
    private static int ticks;

    private DrakesDatapackPacing() {
    }

    private static final class Load {
        private double averageMs;
        private long spentNanos;
        private boolean resting;
        private int rests;
    }

    /** Called once per server tick, before any tick or scheduled function runs. */
    public static void beginTick() {
        double total = 0.0;
        for (final Load load : LOADS.values()) {
            if (!load.resting) {
                load.averageMs += (load.spentNanos / 1.0e6 - load.averageMs) * SMOOTHING;
            }
            load.spentNanos = 0L;
            total += load.averageMs;
        }
        final boolean enabled = DrakesPerf.cfg().getBoolean("datapack-pacing.enabled", true);
        final double budget = DrakesPerf.cfg().getDouble("datapack-pacing.budget-ms", 20.0);
        final List<Load> costliestFirst = new ArrayList<>(LOADS.values());
        costliestFirst.sort(Comparator.comparingDouble((Load load) -> load.averageMs).reversed());
        for (final Load load : costliestFirst) {
            final boolean rest = enabled && total > budget && !load.resting && load.averageMs >= NEGLIGIBLE_MS;
            load.resting = rest;
            if (rest) {
                total -= load.averageMs;
                load.rests++;
            }
        }
        if (++ticks >= REPORT_TICKS) {
            report(budget);
        }
    }

    public static boolean resting(final String namespace) {
        final Load load = LOADS.get(namespace);
        return load != null && load.resting;
    }

    public static void run(final String namespace, final Runnable function) {
        final long start = System.nanoTime();
        try {
            function.run();
        } finally {
            LOADS.computeIfAbsent(namespace, key -> new Load()).spentNanos += System.nanoTime() - start;
        }
    }

    private static void report(final double budget) {
        final StringBuilder rested = new StringBuilder();
        LOADS.forEach((namespace, load) -> {
            if (load.rests > 0) {
                rested.append(String.format(Locale.ROOT, " %s %.1f ms (rested %d)", namespace, load.averageMs, load.rests));
                load.rests = 0;
            }
        });
        if (!rested.isEmpty()) {
            LOGGER.info("[DrakesDatapackPacing] over the {} ms budget in the last {} ticks:{}", budget, ticks, rested);
        }
        ticks = 0;
    }
}
