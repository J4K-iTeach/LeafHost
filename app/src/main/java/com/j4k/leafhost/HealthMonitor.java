package com.j4k.leafhost;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.Debug;
import android.os.Process;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-bot health dashboard data (V0.6.0).
 *
 * Counters (starts / restarts / crashes) persist per bot in
 * bots/<id>/health.json and survive app restart. They are synced from
 * sources that already exist, without touching the engine: the
 * disclosed ActivityLog (bot_started / bot_restarted / bot_crashed
 * events, counted once via a time watermark) and the persisted last
 * crash record. If old activity events have rotated away before the
 * health card was ever opened, early counts can undercount; the card
 * says counts are recorded on this phone.
 *
 * Memory is labelled accurately: Python/Java bots share the LeafHost
 * app process, so the figure is that process's PSS with an equal-share
 * estimate per running bot, not a per-bot measurement. Node bots share
 * the separate :node process; its PSS is read by pid when available.
 *
 * Snapshot cost is bounded for the Samsung A05: log stats scan the
 * capped in-memory ring, storage size is cached for 30 seconds, and
 * counter sync reads the activity log at most once per 10 seconds per
 * bot. Callers refresh only while the card is visible (~2s).
 */
public final class HealthMonitor {
    private HealthMonitor() {}

    public static final String HEALTH_FILE = "health.json";

    public static final class Snapshot {
        public String status = "Stopped";
        public boolean running;
        public long uptimeMs;
        public String uptimeText = "-";
        public int starts;
        public int restarts;
        public int crashes;
        public long lastCrashAt;
        public String lastCrashReason = "";
        /** App-process PSS in KB (shared), 0 when unavailable. */
        public long appPssKb;
        /** Equal-share estimate for this bot in KB, 0 when stopped. */
        public long sharePssKb;
        public int runningBots;
        /** Node :node process PSS in KB, 0 when unavailable/not Node. */
        public long nodePssKb;
        public boolean nodeBot;
        public long storageBytes;
        public long dbBytes;
        public int logLines;
        public int logErrorsLastHour;
        public int batteryPct = -1;
        public boolean charging;
        public String network = "Unknown";
        /** Healthy / Warning / Critical. */
        public String state = "Healthy";
        public final List<String> reasons = new ArrayList<>();

        public int stateColor() {
            if ("Critical".equals(state)) return 0xFFF87171;
            if ("Warning".equals(state)) return 0xFFFBBF24;
            return 0xFF34D399;
        }
    }

    private static final Map<String, long[]> STORAGE_CACHE =
            new ConcurrentHashMap<>(); // botId -> {atMs, bytes}
    private static final Map<String, Long> SYNC_AT = new ConcurrentHashMap<>();
    private static List<ActivityLog.Event> eventsCache;
    private static long eventsCacheAt;
    private static final long STORAGE_TTL_MS = 30000;
    private static final long SYNC_TTL_MS = 10000;

    public static Snapshot snapshot(Context c, BotStore.Bot bot) {
        Snapshot s = new Snapshot();
        if (bot == null) return s;
        Context app = c.getApplicationContext();
        BotEngine.State st = BotEngine.state(bot.id);
        s.status = BotEngine.statusText(bot.id);
        s.running = st.running;
        s.uptimeMs = BotEngine.uptimeMs(bot.id);
        s.uptimeText = s.running ? durationText(s.uptimeMs) : "-";
        s.nodeBot = "node".equals(bot.language)
                || "typescript".equals(bot.language);

        int[] counters = syncCounters(app, bot);
        s.starts = counters[0];
        s.restarts = counters[1];
        s.crashes = counters[2];

        String[] crash = BotEngine.lastCrash(app, bot.id);
        if (crash != null) {
            try { s.lastCrashAt = Long.parseLong(crash[0]); }
            catch (Exception ignored) {}
            s.lastCrashReason = lastLine(crash[1]);
        } else if (st.lastCrashAt > 0) {
            s.lastCrashAt = st.lastCrashAt;
            s.lastCrashReason = lastLine(st.lastError);
        }

        // Memory: shared app process PSS + equal-share estimate.
        try {
            Debug.MemoryInfo mi = new Debug.MemoryInfo();
            Debug.getMemoryInfo(mi);
            s.appPssKb = mi.getTotalPss();
        } catch (Exception ignored) {}
        s.runningBots = BotEngine.runningCount();
        if (s.running && s.appPssKb > 0) {
            s.sharePssKb = s.appPssKb / Math.max(1, s.runningBots);
        }
        if (s.nodeBot) s.nodePssKb = nodePssKb(app);

        s.storageBytes = storageBytes(bot);
        s.dbBytes = bot.dbFile().isFile() ? bot.dbFile().length() : 0;

        long hourAgo = System.currentTimeMillis() - 3600000L;
        long[] logStats = LogStore.stats(bot.id, hourAgo);
        s.logLines = (int) Math.min(Integer.MAX_VALUE, logStats[0]);
        s.logErrorsLastHour = (int) Math.min(Integer.MAX_VALUE, logStats[1]);

        try {
            BatteryManager bm = (BatteryManager)
                    app.getSystemService(Context.BATTERY_SERVICE);
            if (bm != null) {
                s.batteryPct = bm.getIntProperty(
                        BatteryManager.BATTERY_PROPERTY_CAPACITY);
                s.charging = bm.isCharging();
            }
        } catch (Exception ignored) {}
        s.network = networkText(app);

        evaluate(s, bot, st);
        return s;
    }

    private static void evaluate(Snapshot s, BotStore.Bot bot,
                                 BotEngine.State st) {
        boolean critical = false;
        boolean warning = false;
        long now = System.currentTimeMillis();
        if (s.lastCrashAt > 0 && now - s.lastCrashAt < 3600000L
                && !s.running) {
            critical = true;
            s.reasons.add("Crashed within the last hour and is not running.");
        }
        if (s.logErrorsLastHour >= 20) {
            critical = true;
            s.reasons.add(s.logErrorsLastHour
                    + " error log lines in the last hour.");
        } else if (s.logErrorsLastHour > 0) {
            warning = true;
            s.reasons.add(s.logErrorsLastHour
                    + " error log line(s) in the last hour.");
        }
        if (st.nextRestartAt > now) {
            warning = true;
            s.reasons.add("Automatic restart is scheduled after a crash.");
        }
        if (s.batteryPct >= 0 && s.batteryPct <= 15 && !s.charging
                && s.running) {
            warning = true;
            s.reasons.add("Battery is low (" + s.batteryPct
                    + "%) and not charging.");
        }
        if ("No connection".equals(s.network) && s.running) {
            warning = true;
            s.reasons.add("No network connection; the bot cannot reach "
                    + "Telegram/Discord.");
        }
        if (s.storageBytes > 500L * 1024 * 1024) {
            warning = true;
            s.reasons.add("Bot storage is large ("
                    + BotStore.humanSize(s.storageBytes) + ").");
        }
        if (!bot.runtimeReady()) {
            warning = true;
            s.reasons.add(bot.languageLabel()
                    + " runtime module is in development; code is saved "
                    + "but cannot run yet.");
        }
        if (s.reasons.isEmpty()) {
            s.reasons.add(s.running
                    ? "Running with no recent errors."
                    : "Stopped. No recent errors recorded.");
        }
        s.state = critical ? "Critical" : warning ? "Warning" : "Healthy";
    }

    // ---- persisted counters ---------------------------------------------

    /**
     * Sync and return {starts, restarts, crashes}. Activity events are
     * counted once: watermark = newest counted event time, plus how
     * many events at exactly that time were counted (same-ms safety).
     */
    static synchronized int[] syncCounters(Context app, BotStore.Bot bot) {
        JSONObject h = readHealth(bot);
        int starts = h.optInt("starts", 0);
        int restarts = h.optInt("restarts", 0);
        int crashes = h.optInt("crashes", 0);
        long now = System.currentTimeMillis();
        Long lastSync = SYNC_AT.get(bot.id);
        if (lastSync != null && now - lastSync < SYNC_TTL_MS
                && h.has("syncedAt")) {
            return new int[]{starts, restarts, crashes};
        }
        SYNC_AT.put(bot.id, now);
        try {
            long wm = h.optLong("eventWatermark", 0);
            int atWm = h.optInt("eventsAtWatermark", 0);
            // One activity-log parse serves every bot for 10 seconds;
            // the Home summary snapshots all bots in one pass.
            List<ActivityLog.Event> events;
            if (eventsCache != null && now - eventsCacheAt < SYNC_TTL_MS) {
                events = eventsCache;
            } else {
                events = ActivityLog.list(app, 4000);
                eventsCache = events;
                eventsCacheAt = now;
            }
            // list() is newest first; walk oldest first for watermarking.
            int seenAtWm = 0;
            long newWm = wm;
            int newAtWm = atWm;
            for (int i = events.size() - 1; i >= 0; i--) {
                ActivityLog.Event e = events.get(i);
                if (!bot.id.equals(e.botId)) continue;
                if (!"bot_started".equals(e.type)
                        && !"bot_restarted".equals(e.type)
                        && !"bot_crashed".equals(e.type)) continue;
                boolean counted = e.time < wm
                        || (e.time == wm && ++seenAtWm <= atWm);
                if (counted) continue;
                if ("bot_started".equals(e.type)) starts++;
                else if ("bot_restarted".equals(e.type)) { restarts++; starts++; }
                else if ("bot_crashed".equals(e.type)) crashes++;
                if (e.time > newWm) { newWm = e.time; newAtWm = 1; }
                else if (e.time == newWm) { newAtWm++; }
            }
            // A crash recorded before activity events existed (or after
            // rotation) still counts once via the persisted crash time.
            String[] crash = BotEngine.lastCrash(app, bot.id);
            long countedCrashAt = h.optLong("countedCrashAt", 0);
            if (crash != null) {
                long at = 0;
                try { at = Long.parseLong(crash[0]); } catch (Exception ignored) {}
                if (at > countedCrashAt && crashes == 0 && at > wm) {
                    crashes = 1;
                }
                if (at > countedCrashAt) countedCrashAt = at;
            }
            boolean changed = !h.has("syncedAt")
                    || h.optInt("starts", -1) != starts
                    || h.optInt("restarts", -1) != restarts
                    || h.optInt("crashes", -1) != crashes
                    || h.optLong("eventWatermark", -1) != newWm
                    || h.optLong("countedCrashAt", -1) != countedCrashAt;
            h.put("starts", starts);
            h.put("restarts", restarts);
            h.put("crashes", crashes);
            h.put("eventWatermark", newWm);
            h.put("eventsAtWatermark", newAtWm);
            h.put("countedCrashAt", countedCrashAt);
            h.put("syncedAt", now);
            if (changed) writeHealth(bot, h);
        } catch (Exception ignored) {
            // Counters are best-effort; health display must never crash.
        }
        return new int[]{starts, restarts, crashes};
    }

    private static JSONObject readHealth(BotStore.Bot bot) {
        try {
            File f = new File(bot.dir, HEALTH_FILE);
            if (f.isFile()) return new JSONObject(BotStore.readText(f));
        } catch (Exception ignored) {}
        return new JSONObject();
    }

    private static void writeHealth(BotStore.Bot bot, JSONObject h) {
        try {
            BotStore.writeText(new File(bot.dir, HEALTH_FILE), h.toString());
        } catch (Exception ignored) {}
    }

    /** Forget cached sizes/sync for a bot (delete/duplicate/restore). */
    public static void invalidate(String botId) {
        if (botId == null) return;
        STORAGE_CACHE.remove(botId);
        SYNC_AT.remove(botId);
    }

    private static long storageBytes(BotStore.Bot bot) {
        long now = System.currentTimeMillis();
        long[] cached = STORAGE_CACHE.get(bot.id);
        if (cached != null && now - cached[0] < STORAGE_TTL_MS) {
            return cached[1];
        }
        long bytes = BotStore.dirSize(bot.dir);
        STORAGE_CACHE.put(bot.id, new long[]{now, bytes});
        return bytes;
    }

    /** PSS of the separate :node process by pid, 0 when unavailable. */
    private static long nodePssKb(Context app) {
        try {
            File f = new File(app.getFilesDir(), "node-state.json");
            if (!f.isFile()) return 0;
            int pid = new JSONObject(BotStore.readText(f)).optInt("pid", -1);
            if (pid <= 0 || pid == Process.myPid()) return 0;
            ActivityManager am = (ActivityManager)
                    app.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return 0;
            Debug.MemoryInfo[] infos =
                    am.getProcessMemoryInfo(new int[]{pid});
            if (infos == null || infos.length == 0 || infos[0] == null) {
                return 0;
            }
            return infos[0].getTotalPss();
        } catch (Exception ignored) {
            return 0;
        }
    }

    public static String networkText(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    c.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return "Unknown";
            Network net = cm.getActiveNetwork();
            if (net == null) return "No connection";
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            if (caps == null) return "No connection";
            if (!caps.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                return "No internet";
            }
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return "Wi-Fi";
            }
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                return "Mobile data";
            }
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                return "Ethernet";
            }
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                return "VPN";
            }
            return "Connected";
        } catch (Exception ignored) {
            return "Unknown";
        }
    }

    /** Battery via sticky intent fallback text, for completeness. */
    public static String batteryText(Context c) {
        try {
            Intent i = c.registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i == null) return "Unknown";
            int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
            if (level < 0 || scale <= 0) return "Unknown";
            int pct = Math.round(level * 100f / scale);
            return pct + "%" + (charging ? " · Charging" : "");
        } catch (Exception ignored) {
            return "Unknown";
        }
    }

    public static String durationText(long ms) {
        if (ms <= 0) return "-";
        long s = ms / 1000;
        if (s < 60) return s + "s";
        if (s < 3600) return (s / 60) + "m " + (s % 60) + "s";
        if (s < 86400) return (s / 3600) + "h " + ((s % 3600) / 60) + "m";
        return (s / 86400) + "d " + ((s % 86400) / 3600) + "h";
    }

    public static String mbText(long kb) {
        if (kb <= 0) return "-";
        return String.format(Locale.US, "%.0f MB", kb / 1024.0);
    }

    private static String lastLine(String text) {
        if (text == null) return "";
        String[] lines = text.trim().split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (!line.isEmpty()) {
                return line.length() > 160
                        ? line.substring(0, 160) + "..." : line;
            }
        }
        return "";
    }
}
