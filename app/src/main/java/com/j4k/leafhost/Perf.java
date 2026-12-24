package com.j4k.leafhost;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;

/**
 * Smart + Hypersonic performance, built into the system (V0.6.6+):
 * always on, no Settings toggle. A Smart governor reads CPU cores,
 * battery, charging and thermal state and scales concurrency,
 * connection pools and log rate to the maximum this phone can
 * sustain: Boost while charging and cool, Normal for everyday use,
 * Eco when hot or low on battery (bots keep running, never killed
 * for performance). Screen-off stability comes from the foreground
 * service + wake/Wi-Fi locks in RuntimeService and the watchdog in
 * KeepAlive. Bots read LEAFHOST_PERF / LEAFHOST_CONCURRENT /
 * LEAFHOST_POOL at start.
 */
public final class Perf {
    private Perf() {}

    public static final int ECO = 0;
    public static final int NORMAL = 1;
    public static final int BOOST = 2;

    public static boolean hyper(Context c) {
        return true; // built in, always on (old perf_hypersonic pref ignored)
    }

    public static String mode(Context c) {
        return "hypersonic";
    }

    public static String label(Context c) {
        return "Your device";
    }

    /** Current Smart governor state from battery + thermal. */
    public static int state(Context c) {
        if (c == null) return NORMAL;
        int thermal = -1;
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                PowerManager pm = c.getSystemService(PowerManager.class);
                if (pm != null) thermal = pm.getCurrentThermalStatus();
            }
        } catch (Exception ignored) {}
        boolean charging = false;
        int pct = -1;
        try {
            Intent b = c.registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (b != null) {
                int status = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                        || status == BatteryManager.BATTERY_STATUS_FULL;
                int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                if (level >= 0 && scale > 0) pct = level * 100 / scale;
            }
        } catch (Exception ignored) {}
        // Severe heat or low battery: ease off so Android does not
        // thermal-throttle or kill us; bots keep running.
        if (thermal >= 3) return ECO;
        if (!charging && pct >= 0 && pct <= 15) return ECO;
        // Charging and not hot: maximum sustainable power.
        if (charging && thermal < 2) return BOOST;
        return NORMAL;
    }

    public static String stateLabel(Context c) {
        switch (state(c)) {
            case BOOST: return "Boost (charging)";
            case ECO: return "Eco (hot or low battery)";
            default: return "Normal";
        }
    }

    /** Concurrent update handlers for bot templates, scaled by cores. */
    public static int concurrentUpdates(Context c) {
        int cores = cpuCores();
        switch (state(c)) {
            case BOOST: return Math.min(64, Math.max(16, cores * 8));
            case ECO: return Math.min(24, Math.max(8, cores * 3));
            default: return Math.min(48, Math.max(12, cores * 6));
        }
    }

    /** HTTP connection pool size for bot templates. */
    public static int poolSize(Context c) {
        switch (state(c)) {
            case BOOST: return 32;
            case ECO: return 16;
            default: return 24;
        }
    }

    /** Node V8 heap cap (MB): a quarter of RAM, governor-capped. */
    public static long nodeHeapMb(Context c, long totalMb) {
        long cap = state(c) == BOOST ? 768 : state(c) == ECO ? 384 : 640;
        return Math.max(128, Math.min(cap, totalMb / 4));
    }

    /** Node libuv threadpool size. */
    public static int nodeThreadPool(Context c) {
        return state(c) == ECO ? Math.max(2, cpuCores())
                : Math.min(16, cpuCores() * 2);
    }

    /** Max unique log lines accepted per bot per second (ERROR exempt-ish). */
    public static int logLinesPerSecond(Context c) {
        return state(c) == ECO ? 500 : 1000;
    }

    /** Live Logs UI refresh interval. */
    public static long logUiRefreshMs(Context c) {
        switch (state(c)) {
            case BOOST: return 120;
            case ECO: return 300;
            default: return 160;
        }
    }

    /** Anti-spam (per-user cooldown + log coalescing). User choice in
     *  Settings > Performance, on by default. Off = every message is
     *  answered and every log line is shown separately. */
    public static boolean antiSpam(Context c) {
        return c == null || Ui.prefs(c).getBoolean("anti_spam", true);
    }

    public static String antiSpamEnv(Context c) {
        return antiSpam(c) ? "1" : "0";
    }

    public static int cpuCores() {
        return Math.max(1, Runtime.getRuntime().availableProcessors());
    }
}
