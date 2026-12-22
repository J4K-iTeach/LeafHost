package com.j4k.leafhost;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;

import org.json.JSONObject;

import java.io.File;
import java.io.FileWriter;
import java.io.RandomAccessFile;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runtime supervisor. Same process as the UI by design: Chaquopy embeds one
 * CPython interpreter per process, and a separate :runtime process would
 * duplicate it and break the log callback bridge. Stability comes from the
 * foreground service + cooperative stop + crash capture + auto-restart.
 */
public final class BotEngine {
    private BotEngine() {}

    public static final class State {
        public boolean running;
        public long startedAt;
        public int restarts;
        public long nextRestartAt;
        public String lastError = "";
    }

    private static final Map<String, State> STATES = new ConcurrentHashMap<>();
    private static final Set<String> STOP_REQUESTED = ConcurrentHashMap.newKeySet();
    private static Context appCtx;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** Called from Python threads. Must stay public for Chaquopy. */
    public static class Callback {
        public void onLog(String botId, String level, String message) {
            String lvl = level;
            String msg = message == null ? "" : message;
            // Templates print "OK ...", "MSG ...", "WARN ...", "DB ...":
            // promote the prefix to a real level for colored live logs.
            String[] prefixes = {"OK ", "MSG ", "WARN ", "DB ", "ERROR ", "INFO "};
            for (String pre : prefixes) {
                if (msg.startsWith(pre)) {
                    lvl = pre.trim();
                    msg = msg.substring(pre.length());
                    break;
                }
            }
            LogStore.add(botId, lvl, msg);
            floodCheck(botId);
        }

        public void onExit(String botId, String error) {
            State st = state(botId);
            boolean wasStop = STOP_REQUESTED.remove(botId);
            st.running = false;
            if (error != null && !error.isEmpty()) st.lastError = error;
            if (wasStop || error == null || error.isEmpty()) removeDesired(botId);
            persistRunning();
            if (error != null && !error.isEmpty() && appCtx != null) {
                ActivityLog.record(appCtx, "bot_crashed", botId,
                        LogStore.mask(error));
            }
            boolean autoRestart = appCtx != null
                    && Ui.prefs(appCtx).getBoolean("auto_restart", true);
            if (!wasStop && error != null && !error.isEmpty() && autoRestart
                    && st.restarts < 5) {
                st.restarts++;
                long delay = Math.min(60, (long) Math.pow(2, st.restarts)) * 1000L;
                st.nextRestartAt = System.currentTimeMillis() + delay;
                LogStore.add(botId, "WARN",
                        "Crashed. Auto-restart " + st.restarts + "/5 in " + (delay / 1000) + "s");
                MAIN.postDelayed(() -> {
                    BotStore.Bot bot = BotStore.get(appCtx, botId);
                    if (bot != null && !state(botId).running) start(appCtx, bot, true);
                }, delay);
            } else if (!wasStop && error != null && !error.isEmpty()) {
                // Desired state kept: the 24/7 watchdog retries with a
                // longer backoff instead of giving up permanently.
                st.nextRestartAt = System.currentTimeMillis() + 5 * 60 * 1000L;
                LogStore.add(botId, "ERROR",
                        "Bot crashed. Watchdog will retry in about 5 minutes.");
            }
            updateService();
        }
    }

    private static final Callback CALLBACK = new Callback();

    // Resource guard: a bot flooding >600 log lines/minute is stopped so it
    // cannot drain battery/storage or bury real logs.
    private static final Map<String, long[]> FLOOD = new ConcurrentHashMap<>();
    public static void floodCheck(String botId) {
        if (botId == null || "leafhost".equals(botId) || appCtx == null) return;
        long now = System.currentTimeMillis();
        long[] w = FLOOD.get(botId);
        if (w == null || now - w[0] > 60000) {
            FLOOD.put(botId, new long[]{now, 1});
            return;
        }
        if (++w[1] == 601) {
            LogStore.add(botId, "ERROR",
                    "Log flood guard: bot stopped (>600 log lines/minute). "
                    + "Fix the loop, then start it again.");
            ActivityLog.record(appCtx, "bot_flood_stopped", botId, "");
            BotStore.Bot bot = BotStore.get(appCtx, botId);
            if (bot != null) MAIN.post(() -> stop(appCtx, bot));
        }
    }

    // ---- 24/7 desired state ----------------------------------------------
    // Bots the user started stay "desired running" across process kill,
    // swipe-close, app update and reboot, until the user stops them.
    public static Set<String> desiredRunning(Context c) {
        init(c);
        Set<String> ids = new HashSet<>(
                Ui.prefs(appCtx).getStringSet("desired_running", new HashSet<>()));
        if (ids.isEmpty()) { // migrate pre-V0.3.5 snapshot
            ids.addAll(Ui.prefs(appCtx).getStringSet("was_running", new HashSet<>()));
        }
        return ids;
    }

    private static void addDesired(String botId) {
        if (appCtx == null) return;
        Set<String> ids = desiredRunning(appCtx);
        ids.add(botId);
        Ui.prefs(appCtx).edit().putStringSet("desired_running", ids)
                .putStringSet("was_running", ids).apply();
        KeepAlive.scheduleWatchdog(appCtx);
    }

    private static void removeDesired(String botId) {
        if (appCtx == null) return;
        Set<String> ids = desiredRunning(appCtx);
        ids.remove(botId);
        Ui.prefs(appCtx).edit().putStringSet("desired_running", ids)
                .putStringSet("was_running", ids).apply();
        if (ids.isEmpty()) KeepAlive.cancelWatchdog(appCtx);
    }

    /** Resume every desired-running bot that is not currently running. */
    public static void resumeDesired(Context c, String reason) {
        init(c);
        if (Identity.isBanned(appCtx)) return;
        refreshNodeStates();
        boolean any = false;
        for (String id : desiredRunning(appCtx)) {
            BotStore.Bot bot = BotStore.get(appCtx, id);
            if (bot == null) { removeDesired(id); continue; }
            any = true;
            if (isRunning(id)) continue;
            if (state(id).nextRestartAt > System.currentTimeMillis()) continue;
            LogStore.add(id, "INFO", "24/7 resume (" + reason + "): " + bot.name);
            start(appCtx, bot, true);
        }
        if (any) { ensureService(); KeepAlive.scheduleWatchdog(appCtx); }
    }

    /** Periodic health check: crashed bots, dead Node process, service. */
    public static void watchdog(Context c, String reason) {
        init(c);
        Ui.prefs(appCtx).edit()
                .putLong("last_watchdog", System.currentTimeMillis()).apply();
        if (desiredRunning(appCtx).isEmpty()) return;
        refreshNodeStates();
        // Node desired but :node process dead -> restart the engine.
        boolean nodeWanted = false;
        for (String id : desiredRunning(appCtx)) {
            BotStore.Bot b = BotStore.get(appCtx, id);
            if (b != null && ("node".equals(b.language)
                    || "typescript".equals(b.language))) nodeWanted = true;
        }
        if (nodeWanted) ensureNodeService();
        resumeDesired(appCtx, reason);
        checkScheduledRestarts(appCtx);
        ensureService();
    }

    /** Scheduled restart: per-bot interval hours in prefs (0 = off). */
    public static void checkScheduledRestarts(Context c) {
        init(c);
        for (BotStore.Bot bot : BotStore.list(appCtx)) {
            int hours = Ui.prefs(appCtx).getInt("sched_restart_" + bot.id, 0);
            if (hours <= 0 || !isRunning(bot.id)) continue;
            if (uptimeMs(bot.id) > hours * 3600000L) {
                LogStore.add(bot.id, "WARN", "Scheduled restart (" + hours + "h)");
                ActivityLog.record(appCtx, "bot_scheduled_restart", bot.id, hours + "h");
                restart(appCtx, bot);
            }
        }
    }

    public static synchronized void init(Context c) {
        appCtx = c.getApplicationContext();
        LogStore.init(appCtx);
        startNodeLogTail();
        refreshNodeStates();
    }

    // ---- Node IPC (files, see supervisor.js) ------------------------------
    private static boolean tailStarted;
    private static synchronized void startNodeLogTail() {
        if (tailStarted || appCtx == null) return;
        // Only main process tails; :node process writes the file.
        String proc = "";
        try { proc = android.app.Application.getProcessName(); } catch (Throwable ignored) {}
        if (proc != null && proc.endsWith(":node")) return;
        tailStarted = true;
        new Thread(() -> {
            File logFile = new File(appCtx.getFilesDir(), "node-logs.log");
            long offset = Ui.prefs(appCtx).getLong("node_log_offset", 0);
            while (true) {
                try {
                    if (logFile.exists()) {
                        if (logFile.length() < offset) offset = 0; // rotated/reset
                        if (logFile.length() > offset) {
                            RandomAccessFile raf = new RandomAccessFile(logFile, "r");
                            raf.seek(offset);
                            String line;
                            while ((line = raf.readLine()) != null) {
                                String[] parts = line.split("\t", 3);
                                if (parts.length == 3) LogStore.add(parts[0], parts[1], parts[2]);
                            }
                            offset = raf.getFilePointer();
                            raf.close();
                            Ui.prefs(appCtx).edit().putLong("node_log_offset", offset).apply();
                            refreshNodeStates();
                        }
                    }
                    Thread.sleep(700);
                } catch (Exception e) {
                    try { Thread.sleep(2000); } catch (Exception ignored) {}
                }
            }
        }, "leafhost-node-tail").start();
    }

    private static File nodeDesiredFile() { return new File(appCtx.getFilesDir(), "node-desired.json"); }

    private static synchronized java.util.Set<String> readDesired() {
        java.util.Set<String> out = new HashSet<>();
        try {
            String text = BotStore.readText(nodeDesiredFile());
            org.json.JSONArray arr = new JSONObject(text).optJSONArray("bots");
            if (arr != null) for (int i = 0; i < arr.length(); i++) out.add(arr.optString(i));
        } catch (Exception ignored) {}
        return out;
    }

    private static synchronized void writeDesired(java.util.Set<String> ids) {
        try {
            JSONObject j = new JSONObject();
            j.put("bots", new org.json.JSONArray(ids));
            BotStore.writeText(nodeDesiredFile(), j.toString());
        } catch (Exception ignored) {}
    }

    /** Sync Node bot states from supervisor state file (pid-checked). */
    public static void refreshNodeStates() {
        if (appCtx == null) return;
        try {
            File f = new File(appCtx.getFilesDir(), "node-state.json");
            if (!f.exists()) return;
            JSONObject j = new JSONObject(BotStore.readText(f));
            long pid = j.optLong("pid", -1);
            boolean alive = pid > 0 && new File("/proc/" + pid).exists();
            JSONObject running = j.optJSONObject("running");
            JSONObject errors = j.optJSONObject("errors");
            for (BotStore.Bot b : BotStore.list(appCtx)) {
                if (!"node".equals(b.language) && !"typescript".equals(b.language)) continue;
                State st = state(b.id);
                boolean isRun = alive && running != null && running.has(b.id)
                        && running.optLong(b.id, 0) > 0;
                if (isRun && !st.running) {
                    st.running = true;
                    st.startedAt = running.optLong(b.id, System.currentTimeMillis());
                } else if (!isRun && st.running && !readDesired().contains(b.id)) {
                    st.running = false;
                } else if (!isRun && st.running && !alive) {
                    st.running = false;
                    st.lastError = "Node engine stopped";
                }
                if (errors != null && errors.has(b.id)) st.lastError = errors.optString(b.id, "");
            }
            persistRunning();
        } catch (Exception ignored) {}
    }

    private static void ensureNodeService() {
        Intent i = new Intent(appCtx, NodeService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) appCtx.startForegroundService(i);
            else appCtx.startService(i);
        } catch (Exception e) {
            LogStore.add("leafhost", "WARN", "Node service start failed: " + e.getMessage());
        }
    }

    public static void forceRestartNode(Context c) {
        init(c);
        Intent i = new Intent(appCtx, NodeService.class);
        i.setAction(NodeService.ACTION_KILL);
        try { appCtx.startService(i); } catch (Exception ignored) {}
        for (BotStore.Bot b : BotStore.list(appCtx)) {
            if ("node".equals(b.language) || "typescript".equals(b.language)) {
                state(b.id).running = false;
            }
        }
        LogStore.add("leafhost", "WARN", "Node engine force restart requested");
    }

    public static State state(String botId) {
        State st = STATES.get(botId);
        if (st == null) {
            st = new State();
            STATES.put(botId, st);
        }
        return st;
    }

    public static boolean isRunning(String botId) {
        return state(botId).running;
    }

    public static int runningCount() {
        refreshNodeStates();
        int n = 0;
        for (State st : STATES.values()) if (st.running) n++;
        return n;
    }

    public static long uptimeMs(String botId) {
        State st = state(botId);
        return st.running ? System.currentTimeMillis() - st.startedAt : 0;
    }

    public static String uptimeText(String botId) {
        long ms = uptimeMs(botId);
        if (ms <= 0) return "—";
        long s = ms / 1000;
        if (s < 60) return s + "s";
        if (s < 3600) return (s / 60) + "m";
        return (s / 3600) + "h " + ((s % 3600) / 60) + "m";
    }

    public static void start(Context c, BotStore.Bot bot) {
        start(c, bot, false);
    }

    public static void start(Context c, BotStore.Bot bot, boolean isRestart) {
        init(c);
        if (Identity.isBanned(appCtx)) {
            LogStore.add(bot.id, "ERROR", "This LeafHost ID is "
                    + (Identity.isPermanentBan(appCtx) ? "permanently banned" : "suspended")
                    + ". Bots cannot start. See Settings for appeal info.");
            return;
        }
        ActivityLog.record(appCtx, isRestart ? "bot_restarted" : "bot_started",
                bot.id, bot.name + " (" + bot.languageLabel() + ")");
        if ("php".equals(bot.language) || "go".equals(bot.language)) {
            LogStore.add(bot.id, "WARN", bot.languageLabel()
                    + " runtime module is coming in a later LeafHost phase. "
                    + "Your code is saved locally; Python, Node.js and TypeScript run today.");
            return;
        }
        addDesired(bot.id);
        if ("node".equals(bot.language) || "typescript".equals(bot.language)) {
            State st0 = state(bot.id);
            if (st0.running) return;
            if (!isRestart) st0.restarts = 0;
            BotStore.ensureDb(bot.dir);
            try { new File(bot.dir, ".stop").delete(); } catch (Exception ignored) {}
            java.util.Set<String> desired = readDesired();
            desired.add(bot.id);
            writeDesired(desired);
            st0.running = true;
            st0.startedAt = System.currentTimeMillis();
            st0.lastError = "";
            persistRunning();
            ensureService();
            ensureNodeService();
            LogStore.add(bot.id, "INFO", bot.languageLabel() + " bot start requested");
            return;
        }
        if ("java".equals(bot.language)) {
            JavaDexRunner.start(c, bot);
            return;
        }
        State st = state(bot.id);
        if (st.running) return;
        if (!PipInstaller.requirementsUpToDate(bot.dir)) {
            LogStore.add(bot.id, "WARN", "requirements.txt found but not installed yet. "
                    + "Open this bot > Packages > Install requirements, then restart.");
        }
        STOP_REQUESTED.remove(bot.id);
        if (!isRestart) st.restarts = 0;
        BotStore.ensureDb(bot.dir);
        ensureService();
        new Thread(() -> {
            try {
                PyObject runner = Python.getInstance().getModule("runner");
                boolean started = runner.callAttr("start_bot", bot.id,
                        bot.dir.getAbsolutePath(), BotStore.envJson(bot), CALLBACK,
                        bot.entry == null ? "main.py" : bot.entry)
                        .toBoolean();
                if (started) {
                    st.running = true;
                    st.startedAt = System.currentTimeMillis();
                    st.lastError = "";
                    persistRunning();
                } else {
                    LogStore.add(bot.id, "WARN", "Bot is already running");
                }
            } catch (Throwable t) {
                st.running = false;
                st.lastError = String.valueOf(t);
                LogStore.add(bot.id, "ERROR", "Engine failed to start bot: " + t);
            }
            updateService();
        }, "leafhost-start").start();
    }

    public static void stop(Context c, BotStore.Bot bot) {
        init(c);
        removeDesired(bot.id);
        state(bot.id).nextRestartAt = 0;
        ActivityLog.record(appCtx, "bot_stopped", bot.id, bot.name);
        if ("node".equals(bot.language) || "typescript".equals(bot.language)) {
            java.util.Set<String> desired = readDesired();
            desired.remove(bot.id);
            writeDesired(desired);
            try {
                FileWriter w = new FileWriter(new File(bot.dir, ".stop"));
                w.write("stop");
                w.close();
            } catch (Exception ignored) {}
            state(bot.id).running = false;
            persistRunning();
            LogStore.add(bot.id, "WARN", "Stop requested (Node cooperative stop)");
            return;
        }
        if ("java".equals(bot.language)) {
            JavaDexRunner.stop(bot);
            return;
        }
        STOP_REQUESTED.add(bot.id);
        LogStore.add(bot.id, "WARN", "Stop requested");
        new Thread(() -> {
            try {
                Python.getInstance().getModule("runner").callAttr("stop_bot", bot.id);
            } catch (Throwable ignored) {}
        }, "leafhost-stop").start();
    }

    public static void restart(Context c, BotStore.Bot bot) {
        stop(c, bot);
        MAIN.postDelayed(() -> start(c, bot), 1200);
    }

    public static void stopAll(Context c) {
        init(c);
        Set<String> ids = desiredRunning(appCtx);
        for (BotStore.Bot bot : BotStore.list(appCtx)) {
            if (isRunning(bot.id) || ids.contains(bot.id)) stop(appCtx, bot);
        }
        Ui.prefs(appCtx).edit().putStringSet("desired_running", new HashSet<>())
                .putStringSet("was_running", new HashSet<>()).apply();
        KeepAlive.cancelWatchdog(appCtx);
        updateService();
    }

    public static long longestUptimeMs() {
        long best = 0;
        for (State st : STATES.values()) {
            if (st.running && st.startedAt > 0) {
                best = Math.max(best, System.currentTimeMillis() - st.startedAt);
            }
        }
        return best;
    }

    private static void persistRunning() {
        // Desired state is authoritative (addDesired/removeDesired);
        // was_running mirrors it for boot/update resume.
        if (appCtx == null) return;
        Set<String> ids = desiredRunning(appCtx);
        Ui.prefs(appCtx).edit().putStringSet("was_running", ids).apply();
    }

    public static Set<String> wasRunning(Context c) {
        return Ui.prefs(c).getStringSet("was_running", new HashSet<>());
    }

    private static void ensureService() {
        if (appCtx == null) return;
        Intent i = new Intent(appCtx, RuntimeService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) appCtx.startForegroundService(i);
            else appCtx.startService(i);
        } catch (Exception e) {
            LogStore.add("leafhost", "WARN", "Foreground service start failed: " + e.getMessage());
        }
    }

    private static void updateService() {
        if (appCtx == null) return;
        Intent i = new Intent(appCtx, RuntimeService.class);
        i.setAction(RuntimeService.ACTION_REFRESH);
        try { appCtx.startService(i); } catch (Exception ignored) {}
    }
}
