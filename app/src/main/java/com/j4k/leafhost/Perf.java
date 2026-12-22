package com.j4k.leafhost;

import android.content.Context;

/**
 * Performance mode. Hypersonic (default) uses the phone's local CPU/RAM
 * harder: bigger connection pools, concurrent update handling, faster
 * log batching and higher thread priority. Balanced trades some of that
 * for battery/heat. Bots read the mode from LEAFHOST_PERF at start, so
 * changing it applies to bots on their next start/restart; the log
 * pipeline applies it immediately.
 */
public final class Perf {
    private Perf() {}

    public static boolean hyper(Context c) {
        return c == null || Ui.prefs(c).getBoolean("perf_hypersonic", true);
    }

    public static String mode(Context c) {
        return hyper(c) ? "hypersonic" : "balanced";
    }

    public static String label(Context c) {
        return hyper(c) ? "Hypersonic" : "Balanced";
    }

    /** Max unique log lines accepted per bot per second (ERROR exempt-ish). */
    public static int logLinesPerSecond(Context c) {
        return hyper(c) ? 1000 : 300;
    }

    /** Live Logs UI refresh interval: at most ~4 renders/second. */
    public static long logUiRefreshMs(Context c) {
        return hyper(c) ? 250 : 500;
    }

    public static int cpuCores() {
        return Math.max(1, Runtime.getRuntime().availableProcessors());
    }
}
