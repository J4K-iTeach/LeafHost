package com.j4k.leafhost;

import android.content.Context;

/**
 * Hypersonic performance is built into the system (V0.6.6): always on,
 * no Settings toggle. Bigger connection pools, concurrent update
 * handling, faster log batching and higher thread priority, tuned to
 * stay stable on mid-range phones. Bots read LEAFHOST_PERF=hypersonic
 * at start for compatibility with older templates.
 */
public final class Perf {
    private Perf() {}

    public static boolean hyper(Context c) {
        return true; // built in, always on (old perf_hypersonic pref ignored)
    }

    public static String mode(Context c) {
        return "hypersonic";
    }

    public static String label(Context c) {
        return "Hypersonic (built in)";
    }

    /** Max unique log lines accepted per bot per second (ERROR exempt-ish). */
    public static int logLinesPerSecond(Context c) {
        return 1000;
    }

    /** Live Logs UI refresh interval: at most ~6 renders/second. */
    public static long logUiRefreshMs(Context c) {
        return 160;
    }

    public static int cpuCores() {
        return Math.max(1, Runtime.getRuntime().availableProcessors());
    }
}
