package com.j4k.leafhost;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.FileObserver;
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
 * foreground service, enforced stop (cooperative, then interruptible
 * waits, then a forced interrupt in runner.py), crash capture with a
 * copyable error report, and auto-restart.
 */
public final class BotEngine {
    private BotEngine() {}

    public static final class State {
        public volatile boolean running;
        /** Single-instance claim: a launch is in progress (or waiting for
         *  the previous instance to exit). Start/resume/watchdog are
         *  no-ops while running OR starting, so two instances of one bot
         *  can never poll at the same time. Guarded by synchronized(State)
         *  for every claim transition. */
        public volatile boolean starting;
        /** Stop signalled; the old instance may still be exiting.
         *  running is already false, so the UI shows Stopped at once. */
        public volatile boolean stopping;
        /** Manual restart in progress (stop, then start immediately). */
        public volatile boolean restarting;
        /** Incremented on every start. Exit reports carrying an older
         *  generation are stale and must not touch this state. */
        public volatile long generation;
        /** Incremented on every manual restart request. */
        public volatile long restartSeq;
        public long startedAt;
        public int restarts;
        public long nextRestartAt;
        public String lastError = "";
        /** Why the bot last stopped: user stop, restart, crash, finished. */
        public volatile String lastStopReason = "";
        /** When the bot last crashed (epoch ms, 0 = never / unknown). */
        public volatile long lastCrashAt;
    }

    /** Accurate display status, including the brief Stopping state
     *  while the previous instance exits. Stop is enforced by the
     *  runner, so Stopping resolves within a few seconds. */
    public static String statusText(String botId) {
        State st = state(botId);
        if (st.restarting) return "Restarting";
        if (st.starting) return "Starting";
        if (st.running) return "Running";
        if (st.stopping) return "Stopping";
        return "Stopped";
    }

    /** Persisted last crash for a bot: {epochMs, maskedError} or null.
     *  Survives app restart so Copy error works after a crash. */
    public static String[] lastCrash(Context c, String botId) {
        init(c);
        long at = Ui.prefs(appCtx).getLong("last_crash_at_" + botId, 0);
        String text = Ui.prefs(appCtx).getString("last_crash_" + botId, "");
        if (at <= 0 || text == null || text.isEmpty()) return null;
        return new String[]{String.valueOf(at), text};
    }

    static void recordCrash(String botId, String error) {
        State st = state(botId);
        st.lastCrashAt = System.currentTimeMillis();
        st.lastStopReason = "Crashed";
        if (appCtx == null || error == null || error.isEmpty()) return;
        String masked = LogStore.mask(error);
        if (masked.length() > 8000) {
            masked = masked.substring(0, 8000) + "\n[truncated]";
        }
        Ui.prefs(appCtx).edit()
                .putLong("last_crash_at_" + botId, st.lastCrashAt)
                .putString("last_crash_" + botId, masked)
                .apply();
    }

    public static boolean isStopping(String botId) {
        return state(botId).stopping;
    }

    public static boolean isRestarting(String botId) {
        return state(botId).restarting;
    }

    public static boolean isStarting(String botId) {
        return state(botId).starting;
    }

    private static final Map<String, State> STATES = new ConcurrentHashMap<>();
    private static final Set<String> STOP_REQUESTED = ConcurrentHashMap.newKeySet();
    private static Context appCtx;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** Called from Python threads. Must stay public for Chaquopy. */
    public static class Callback {
        public void onLog(String botId, String level, String message) {
            // LogStore owns the single formal format: it strips any
            // timestamp/level the bot printed itself, promotes explicit
            // OK/MSG/WARN/DB/ERROR prefixes, masks secrets, coalesces
            // repeats and samples floods. The bot itself is never
            // stopped for logging a lot.
            LogStore.add(botId, level, message == null ? "" : message);
        }

        public void onExit(String botId, String error) {
            onExit(botId, error, 0);
        }

        /** Called from Python threads with the run's generation. */
        public void onExit(String botId, String error, long generation) {
            State st = state(botId);
            // Stale exit from an instance replaced by an instant
            // restart (or a quick stop/start): never clobber the newer
            // run's state, desired entry, or restart counters.
            if (generation != 0 && generation != st.generation) {
                // Old instance is gone: a pending start/restart waiter
                // may proceed at once. Never touch the newer run's flags.
                synchronized (st) {
                    if (!st.running) st.stopping = false;
                    st.notifyAll();
                }
                return;
            }
            boolean wasStop = STOP_REQUESTED.remove(botId);
            synchronized (st) {
                st.running = false;
                st.starting = false;
                st.stopping = false;
                st.notifyAll(); // wake start/restart waiters instantly
            }
            if (error != null && !error.isEmpty()) st.lastError = error;
            if (!wasStop && error != null && !error.isEmpty()) {
                recordCrash(botId, error);
            } else if (wasStop) {
                st.lastStopReason = "Stopped by user";
            } else if (error == null || error.isEmpty()) {
                st.lastStopReason = "Finished";
            }
            // During a manual restart the desired entry and the
            // restarting flag belong to the restart in progress; the
            // restart sequence starts the bot again immediately, with
            // no crash backoff.
            if (st.restarting) {
                persistRunning();
                updateService();
                return;
            }
            if (wasStop || error == null || error.isEmpty()) removeDesired(botId);
            persistRunning();
            if (error != null && !error.isEmpty() && !wasStop && appCtx != null) {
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
                        "Bot crashed. Automatic restart " + st.restarts
                        + " of 5 in " + (delay / 1000) + " seconds. "
                        + "Use Copy error in Logs to copy the full error.");
                final long genAtCrash = st.generation;
                MAIN.postDelayed(() -> {
                    State cur = state(botId);
                    // A manual start/stop/restart since the crash wins;
                    // never resurrect a bot the user stopped meanwhile.
                    if (cur.running || cur.starting || cur.stopping
                            || cur.restarting) return;
                    if (cur.generation != genAtCrash) return;
                    if (appCtx == null
                            || !desiredRunning(appCtx).contains(botId)) return;
                    BotStore.Bot bot = BotStore.get(appCtx, botId);
                    if (bot != null) start(appCtx, bot, true);
                }, delay);
            } else if (!wasStop && error != null && !error.isEmpty()) {
                // Desired state kept: the 24/7 watchdog retries with a
                // longer backoff instead of giving up permanently.
                st.nextRestartAt = System.currentTimeMillis() + 5 * 60 * 1000L;
                LogStore.add(botId, "ERROR",
                        "Bot crashed. The watchdog will retry in about "
                        + "5 minutes. Use Copy error in Logs to copy the "
                        + "full error.");
            }
            updateService();
        }
    }

    private static final Callback CALLBACK = new Callback();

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
            // Single-instance: a running/starting/stopping/restarting bot
            // already has its one instance (or its one pending launch).
            // Resume after MY_PACKAGE_REPLACED / watchdog must never spawn
            // a second polling instance next to it.
            State st = state(id);
            if (st.running || st.starting || st.stopping || st.restarting) continue;
            if (st.nextRestartAt > System.currentTimeMillis()) continue;
            if (start(appCtx, bot, true)) {
                LogStore.add(id, "INFO",
                        "Resuming bot (" + reason + "): " + bot.name);
            }
        }
        if (any) { ensureService(); KeepAlive.scheduleWatchdog(appCtx); }
    }

    /** Periodic health check: crashed bots, dead Node process, service. */
    public static void watchdog(Context c, String reason) {
        init(c);
        Ui.prefs(appCtx).edit()
                .putLong("last_watchdog", System.currentTimeMillis()).apply();
        if (desiredRunning(appCtx).isEmpty()) return;
        // Re-arm the 60-second watchdog chain (KeepAlive) so screen-off
        // / recents-swipe process kills revive in about a minute.
        KeepAlive.scheduleWatchdog(appCtx);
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
            State st = state(bot.id);
            if (hours <= 0 || !st.running || st.starting || st.stopping
                    || st.restarting) continue;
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
    private static FileObserver nodeObserver; // kept referenced
    private static final Object NODE_WAKE = new Object();
    private static synchronized void startNodeLogTail() {
        if (tailStarted || appCtx == null) return;
        // Only main process tails; :node process writes the file.
        String proc = "";
        try { proc = android.app.Application.getProcessName(); } catch (Throwable ignored) {}
        if (proc != null && proc.endsWith(":node")) return;
        tailStarted = true;
        // Event-driven Node IPC: the supervisor appends node-logs.log
        // and atomically renames node-state.json; watching the files
        // directory wakes the tail and refreshes bot states (waking
        // restart waiters) the moment either changes, instead of on a
        // 250ms poll. The poll remains only as a fallback.
        try {
            @SuppressWarnings("deprecation")
            FileObserver observer = new FileObserver(
                    appCtx.getFilesDir().getAbsolutePath(),
                    FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO
                            | FileObserver.CREATE) {
                @Override public void onEvent(int event, String path) {
                    if (path == null) return;
                    if ("node-state.json".equals(path)) {
                        refreshNodeStates();
                    }
                    if ("node-logs.log".equals(path)
                            || "node-state.json".equals(path)) {
                        synchronized (NODE_WAKE) { NODE_WAKE.notifyAll(); }
                    }
                }
            };
            observer.startWatching();
            nodeObserver = observer;
        } catch (Throwable ignored) {
            // Fallback poll below still covers Node state and logs.
        }
        new Thread(() -> {
            File logFile = new File(appCtx.getFilesDir(), "node-logs.log");
            long offset = Ui.prefs(appCtx).getLong("node_log_offset", 0);
            long lastOffsetSave = 0;
            while (true) {
                try {
                    if (logFile.exists()) {
                        if (logFile.length() < offset) offset = 0; // rotated/reset
                        if (logFile.length() > offset) {
                            RandomAccessFile raf = new RandomAccessFile(logFile, "r");
                            raf.seek(offset);
                            String line;
                            int lines = 0;
                            while (lines < 4000
                                    && (line = raf.readLine()) != null) {
                                lines++;
                                String[] parts = line.split("\t", 3);
                                if (parts.length == 3) LogStore.add(parts[0], parts[1], parts[2]);
                            }
                            offset = raf.getFilePointer();
                            raf.close();
                            long nowMs = System.currentTimeMillis();
                            if (nowMs - lastOffsetSave > 5000) {
                                lastOffsetSave = nowMs;
                                Ui.prefs(appCtx).edit()
                                        .putLong("node_log_offset", offset).apply();
                            }
                            refreshNodeStates();
                        }
                    }
                    synchronized (NODE_WAKE) { NODE_WAKE.wait(250); }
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
            j.put("perf", Perf.mode(appCtx));
            // Atomic rename: the supervisor watches this file, so it
            // must never observe a half-written desired set (which
            // would look like "stop everything").
            File tmp = new File(appCtx.getFilesDir(), "node-desired.json.tmp");
            BotStore.writeText(tmp, j.toString());
            if (!tmp.renameTo(nodeDesiredFile())) {
                BotStore.writeText(nodeDesiredFile(), j.toString());
            }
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
            org.json.JSONArray stoppingArr = j.optJSONArray("stopping");
            java.util.Set<String> supStopping = new HashSet<>();
            if (stoppingArr != null) {
                for (int i = 0; i < stoppingArr.length(); i++) {
                    supStopping.add(stoppingArr.optString(i));
                }
            }
            java.util.Set<String> nodeDesired = readDesired();
            for (BotStore.Bot b : BotStore.list(appCtx)) {
                if (!"node".equals(b.language) && !"typescript".equals(b.language)) continue;
                State st = state(b.id);
                boolean isRun = alive && running != null && running.has(b.id)
                        && running.optLong(b.id, 0) > 0;
                boolean wanted = nodeDesired.contains(b.id);
                synchronized (st) {
                    if (isRun && !wanted
                            && (st.stopping || st.starting || st.restarting)) {
                        // Stop/restart was just pressed; the supervisor
                        // state file still shows the old instance. Do
                        // not resurrect it or clear the restart: the
                        // old instance is stopping, confirmed gone only
                        // when the supervisor drops it (below).
                        st.stopping = true;
                        if (!st.starting && !st.restarting) st.running = false;
                    } else if (isRun) {
                        if (!st.running) {
                            st.startedAt = running.optLong(b.id,
                                    System.currentTimeMillis());
                        }
                        st.running = true;
                        st.starting = false;
                        st.stopping = false;
                        st.restarting = false;
                    } else if (supStopping.contains(b.id)) {
                        // Supervisor is still cancelling the old instance
                        // (stop hook not settled): no new start yet.
                        st.stopping = true;
                        if (!st.starting && !st.restarting) st.running = false;
                    } else if (!wanted) {
                        // Supervisor confirmed the old instance is gone.
                        st.stopping = false;
                        if (!st.starting && !st.restarting) st.running = false;
                    } else if (!alive && !st.starting && !st.restarting) {
                        st.running = false;
                        st.lastError = "Node engine stopped.";
                    }
                    st.notifyAll(); // wake restart waiters on state change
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
                State st = state(b.id);
                synchronized (st) {
                    st.running = false;
                    st.starting = false;
                    st.stopping = false;
                    st.restarting = false;
                    st.generation++;
                    st.restartSeq++;
                    st.notifyAll();
                }
                // Desired bots start fresh when the engine returns; a
                // stale restart marker must not restart them again.
                try { new File(b.dir, ".restart").delete(); }
                catch (Exception ignored) {}
            }
        }
        LogStore.add("leafhost", "WARN", "Node engine restart requested.");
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
        for (State st : STATES.values()) if (st.running || st.starting) n++;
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

    private static boolean isNode(BotStore.Bot bot) {
        return "node".equals(bot.language) || "typescript".equals(bot.language);
    }

    private static void writeMarker(BotStore.Bot bot, String name) {
        try {
            FileWriter w = new FileWriter(new File(bot.dir, name));
            w.write(name);
            w.close();
        } catch (Exception ignored) {}
    }

    private static void deleteMarker(BotStore.Bot bot, String name) {
        try { new File(bot.dir, name).delete(); } catch (Exception ignored) {}
    }

    public static void start(Context c, BotStore.Bot bot) {
        start(c, bot, false);
    }

    /**
     * Single-instance start. The claim (starting=true, new generation) is
     * taken atomically under the per-bot State lock: if the bot is already
     * running, starting or restarting this is a no-op and returns false,
     * so resume (MY_PACKAGE_REPLACED/boot), watchdog, auto-restart and a
     * manual Start tap can never spawn two polling instances of one bot.
     * If the previous instance is still exiting (stopping), the claim is
     * held as STARTING in the UI and the launch waits for that thread to
     * actually exit instead of replacing it while it still polls.
     */
    public static boolean start(Context c, BotStore.Bot bot, boolean isRestart) {
        init(c);
        State st = state(bot.id);
        if (Identity.isBanned(appCtx)) {
            synchronized (st) { st.restarting = false; st.starting = false; }
            LogStore.add(bot.id, "ERROR", "This LeafHost ID is "
                    + (Identity.isPermanentBan(appCtx) ? "permanently banned" : "suspended")
                    + ". Bots cannot start. See Settings for appeal info.");
            return false;
        }
        // PHP/Go pre-checks run before the claim so a bot that cannot
        // run on this device/APK never enters desired-running and the
        // watchdog never retries it in a loop.
        if ("php".equals(bot.language) && !PhpRunner.isAvailable(appCtx)) {
            synchronized (st) { st.restarting = false; st.starting = false; }
            LogStore.add(bot.id, "ERROR", PhpRunner.unavailableReason(appCtx));
            st.lastError = PhpRunner.unavailableReason(appCtx);
            return false;
        }
        if ("php".equals(bot.language) && PhpRunner.entryFile(bot) == null) {
            synchronized (st) { st.restarting = false; st.starting = false; }
            String msg = "No PHP entry file found. Expected main.php, "
                    + "index.php or bot.php in the bot folder.";
            LogStore.add(bot.id, "ERROR", msg);
            st.lastError = msg;
            return false;
        }
        if ("go".equals(bot.language) && !GoRunner.hasBinary(bot)) {
            synchronized (st) { st.restarting = false; st.starting = false; }
            String msg = "Go source cannot be compiled on this phone. "
                    + GoRunner.BUILD_GUIDANCE;
            LogStore.add(bot.id, "ERROR", msg);
            st.lastError = msg;
            return false;
        }
        return claimAndLaunch(bot, isRestart, 0, true);
    }

    /** Read-only launch preparation done in parallel while the previous
     *  instance exits, so restart latency is the old exit only, not the
     *  old exit plus preparation. Token scan is cache warm-up only
     *  (actual migration rewrites source after the old instance is
     *  gone); the environment is deliberately NOT prepared here, it is
     *  read fresh after migration so a just-migrated token is included
     *  and Env edits made during the wait win. */
    private static final class PreparedLaunch {
        String entry;
        boolean requirementsWarning;
    }

    private static PreparedLaunch prepareLaunch(BotStore.Bot bot) {
        PreparedLaunch prepared = new PreparedLaunch();
        prepared.entry = bot.entry == null ? "main.py" : bot.entry;
        try { TokenMigrator.warmCache(bot); } catch (Throwable ignored) {}
        if (!isNode(bot) && !"java".equals(bot.language)
                && !"php".equals(bot.language)
                && !"go".equals(bot.language)) {
            try {
                prepared.requirementsWarning =
                        !PipInstaller.requirementsUpToDate(bot.dir);
            } catch (Throwable ignored) {}
        }
        return prepared;
    }

    /** Atomically claim the one launch slot, then launch (waiting for a
     *  still-exiting previous instance first when needed). restartSeq>0
     *  means this claim belongs to that manual restart. */
    private static boolean claimAndLaunch(BotStore.Bot bot, boolean isRestart,
                                          long restartSeq, boolean logActivity) {
        return claimAndLaunch(bot, isRestart, restartSeq, logActivity, null);
    }

    private static boolean claimAndLaunch(BotStore.Bot bot, boolean isRestart,
                                          long restartSeq, boolean logActivity,
                                          PreparedLaunch prepared) {
        State st = state(bot.id);
        final long gen;
        final boolean waitForOld;
        synchronized (st) {
            if (st.running || st.starting) return false; // already the one instance
            // A restart claim is valid only while that exact restart is
            // still the latest command: a Stop pressed after the waiter
            // woke but before this claim must win (latest command wins).
            if (restartSeq != 0
                    && (restartSeq != st.restartSeq || !st.restarting)) return false;
            if (restartSeq == 0) st.restarting = false;
            st.starting = true;
            gen = ++st.generation;
            waitForOld = st.stopping;
            if (!isRestart) st.restarts = 0;
            st.nextRestartAt = 0;
            st.lastError = "";
            st.notifyAll();
        }
        addDesired(bot.id);
        if (logActivity) {
            ActivityLog.record(appCtx, isRestart ? "bot_restarted" : "bot_started",
                    bot.id, bot.name + " (" + bot.languageLabel() + ")");
        }
        STOP_REQUESTED.remove(bot.id);
        ensureService();
        persistRunning();
        if (!waitForOld) {
            launch(bot, gen, isRestart, prepared);
            return true;
        }
        // Previous instance still exiting: UI shows STARTING/RESTARTING
        // instantly, launch only once its polling thread is really gone.
        // Preparation runs in parallel with the exit on this thread.
        new Thread(() -> {
            PreparedLaunch ready = prepared != null ? prepared
                    : prepareLaunch(bot);
            if (waitForOldExit(bot, gen, restartSeq)) {
                launch(bot, gen, isRestart, ready);
            }
        }, "leafhost-start-wait").start();
        return true;
    }

    /** True while the previous instance may still be polling/alive. */
    private static boolean oldInstanceAlive(BotStore.Bot bot) {
        try {
            if (isNode(bot)) {
                refreshNodeStates();
                return state(bot.id).stopping;
            }
            if ("java".equals(bot.language)) return JavaDexRunner.isAlive(bot.id);
            if ("php".equals(bot.language)) return PhpRunner.isAlive(bot.id);
            if ("go".equals(bot.language)) return GoRunner.isAlive(bot.id);
            return Python.getInstance().getModule("runner")
                    .callAttr("is_running", bot.id).toBoolean();
        } catch (Throwable t) {
            return state(bot.id).stopping;
        }
    }

    /**
     * Wait for the previous instance to exit, event-driven: Callback
     * .onExit (Python), refreshNodeStates (Node, via FileObserver on
     * the supervisor state file) and every command transition notify
     * the State, so the waiter wakes the moment the old instance is
     * gone instead of on a 50ms poll. A short timed slice remains as
     * fallback for exits with no callback (Java thread end) and any
     * missed notify; slices widen after the first seconds so a bot
     * stuck in a native call does not burn CPU. The new instance is
     * never started while the previous one may still be polling.
     * Returns false when this claim was superseded (manual stop /
     * newer restart): the latest command always wins.
     */
    private static boolean waitForOldExit(BotStore.Bot bot, long claimGen,
                                          long restartSeq) {
        State st = state(bot.id);
        long startedAt = System.currentTimeMillis();
        long deadline = startedAt + 3000;
        boolean logged = false;
        while (true) {
            synchronized (st) {
                if (superseded(st, claimGen, restartSeq)) return false;
            }
            if (!oldInstanceAlive(bot)) {
                synchronized (st) {
                    if (superseded(st, claimGen, restartSeq)) return false;
                    st.stopping = false;
                    st.notifyAll();
                }
                return true;
            }
            long now = System.currentTimeMillis();
            if (now >= deadline && !logged) {
                logged = true;
                LogStore.add(bot.id, "WARN", "The previous instance is "
                        + "still stopping. The new instance will start "
                        + "when it has fully stopped.");
            }
            long elapsed = now - startedAt;
            long slice = elapsed < 1000 ? 15 : elapsed < 3000 ? 50 : 250;
            synchronized (st) {
                if (superseded(st, claimGen, restartSeq)) return false;
                // Exit was notified between the alive check and this
                // lock (stopping cleared under the lock): recheck the
                // instance almost at once instead of sleeping through
                // the notify, but never spin if state is inconsistent.
                try {
                    st.wait(st.stopping ? slice : 5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
    }

    /** True when a newer command replaced the claim being waited on. */
    private static boolean superseded(State st, long claimGen, long restartSeq) {
        if (claimGen == 0 && restartSeq == 0) return true;
        if (claimGen != 0 && st.generation != claimGen) return true;
        return restartSeq != 0
                && (st.restartSeq != restartSeq || !st.restarting);
    }

    /**
     * Move any hardcoded bot token/secret in the project source to the
     * bot environment (.env / Env tab) before launch, so a token pasted
     * into main.py is accepted and secured automatically. The secret
     * value is never logged; only the key names are recorded.
     */
    public static TokenMigrator.Result migrateTokens(BotStore.Bot bot) {
        try {
            TokenMigrator.Result r = TokenMigrator.migrate(bot);
            if (r.changed()) {
                LogStore.add(bot.id, "WARN",
                        "A hardcoded secret was detected in the bot code "
                        + "and moved to the bot environment (.env): "
                        + String.join(", ", r.keys)
                        + ". The source now reads it from the environment; "
                        + "the original file was backed up with a .bak "
                        + "extension.");
                if (appCtx != null) {
                    ActivityLog.record(appCtx, "token_migrated", bot.id,
                            String.join(", ", r.keys));
                }
            }
            return r;
        } catch (Throwable t) {
            LogStore.add(bot.id, "WARN",
                    "Secret check could not be completed: " + t.getMessage());
            return new TokenMigrator.Result();
        }
    }

    /** Launch the claimed instance. Caller holds the starting claim and
     *  the previous instance is gone. */
    private static void launch(BotStore.Bot bot, long gen, boolean isRestart,
                               PreparedLaunch prepared) {
        State st = state(bot.id);
        BotStore.ensureDb(bot.dir);
        if (isNode(bot) || "java".equals(bot.language)
                || "php".equals(bot.language)
                || "go".equals(bot.language)) {
            migrateTokens(bot);
        }
        if (isNode(bot)) {
            synchronized (st) {
                if (st.generation != gen || !st.starting) return;
                deleteMarker(bot, ".stop");
                deleteMarker(bot, ".restart");
                java.util.Set<String> desired = readDesired();
                desired.add(bot.id);
                writeDesired(desired);
                st.stopping = false;
                st.restarting = false;
                st.starting = false;
                st.running = true;
                st.startedAt = System.currentTimeMillis();
                st.lastError = "";
                st.notifyAll();
            }
            persistRunning();
            ensureService();
            ensureNodeService();
            LogStore.add(bot.id, "INFO", bot.languageLabel() + " bot start requested");
            return;
        }
        if ("php".equals(bot.language) || "go".equals(bot.language)) {
            synchronized (st) {
                if (st.generation != gen || !st.starting) return;
            }
            boolean started = "php".equals(bot.language)
                    ? PhpRunner.start(appCtx, bot, gen)
                    : GoRunner.start(appCtx, bot, gen);
            synchronized (st) {
                if (st.generation != gen) {
                    // Stop raced the launch: kill this process only
                    // when no newer claim owns the bot now.
                    if (!st.starting && !st.running) {
                        if ("php".equals(bot.language)) PhpRunner.stop(bot);
                        else GoRunner.stop(bot);
                    }
                    st.notifyAll();
                    return;
                }
                if (!started) {
                    st.starting = false;
                    st.restarting = false;
                    st.stopping = false;
                    st.running = false;
                    // Pre-checks in start() cover the permanent cases;
                    // a launch failure here is transient, so let the
                    // watchdog retry after a pause instead of looping.
                    st.nextRestartAt = System.currentTimeMillis() + 30000;
                    st.notifyAll();
                    persistRunning();
                    updateService();
                }
                // On success NativeBotProcess owns starting->running
                // and the exit report (generation-fenced).
            }
            return;
        }
        if ("java".equals(bot.language)) {
            synchronized (st) {
                if (st.generation != gen || !st.starting) return;
            }
            boolean started = JavaDexRunner.start(appCtx, bot);
            synchronized (st) {
                if (st.generation != gen) {
                    // Stop raced the launch: interrupt this thread only
                    // when no newer claim owns the bot now, so a late
                    // stop can never kill the replacement instance.
                    if (!st.starting && !st.running) JavaDexRunner.stop(bot);
                    st.notifyAll();
                    return;
                }
                st.starting = false;
                st.restarting = false;
                st.stopping = false;
                if (started || JavaDexRunner.isAlive(bot.id)) {
                    st.running = true;
                    st.startedAt = System.currentTimeMillis();
                    st.lastError = "";
                } else {
                    st.running = false;
                    // Do not let resume/watchdog retry a broken jar in a loop.
                    st.nextRestartAt = System.currentTimeMillis() + 30000;
                }
                st.notifyAll();
            }
            persistRunning();
            updateService();
            return;
        }
        if (prepared != null ? prepared.requirementsWarning
                : !PipInstaller.requirementsUpToDate(bot.dir)) {
            LogStore.add(bot.id, "WARN", "requirements.txt was found but "
                    + "its packages are not installed yet. Open this bot, "
                    + "then Packages, then Install requirements, and restart.");
        }
        Thread startThread = new Thread(() -> {
            try {
                migrateTokens(bot);
                PyObject runner = Python.getInstance().getModule("runner");
                JSONObject env = new JSONObject(BotStore.envJson(bot));
                env.put("LEAFHOST_PERF", Perf.mode(appCtx));
                env.put("LEAFHOST_ANTI_SPAM", Perf.antiSpamEnv(appCtx));
                env.put("LEAFHOST_CONCURRENT", String.valueOf(Perf.concurrentUpdates(appCtx)));
                env.put("LEAFHOST_POOL", String.valueOf(Perf.poolSize(appCtx)));
                boolean started = false;
                for (int attempt = 0; attempt < 2 && !started; attempt++) {
                    synchronized (st) {
                        if (st.generation != gen || !st.starting
                                || STOP_REQUESTED.contains(bot.id)) {
                            if (st.generation == gen) {
                                st.starting = false;
                                st.restarting = false;
                            }
                            st.notifyAll();
                            updateService();
                            return;
                        }
                    }
                    started = runner.callAttr("start_bot", bot.id,
                            bot.dir.getAbsolutePath(), env.toString(), CALLBACK,
                            prepared != null ? prepared.entry
                                    : bot.entry == null ? "main.py" : bot.entry,
                            gen)
                            .toBoolean();
                    if (!started) {
                        // Runner still sees the previous thread (or a stop
                        // raced ahead of this claim): join that instance,
                        // then retry once. Generation-fenced: a newer
                        // instance is never joined or disturbed.
                        runner.callAttr("wait_stopped", bot.id, 5.0, gen);
                    }
                }
                synchronized (st) {
                    if (st.generation != gen) {
                        // Stop/restart raced this launch. That command
                        // already signalled the runner with its own
                        // generation; stopping again here could kill a
                        // newer instance that replaced this one.
                        st.notifyAll();
                        return;
                    }
                    st.starting = false;
                    st.restarting = false;
                    st.stopping = false;
                    if (started) {
                        st.running = true;
                        st.startedAt = System.currentTimeMillis();
                        st.lastError = "";
                    } else if (runner.callAttr("is_running", bot.id).toBoolean()) {
                        // The one existing instance owns the state.
                        st.running = true;
                        LogStore.add(bot.id, "WARN", "Bot is already running.");
                    } else {
                        st.running = false;
                        st.nextRestartAt = System.currentTimeMillis() + 30000;
                        LogStore.add(bot.id, "WARN",
                                "Bot did not start. The watchdog will retry.");
                    }
                    st.notifyAll();
                }
                if (STOP_REQUESTED.contains(bot.id)) {
                    synchronized (st) {
                        if (st.generation == gen) {
                            // Stop recorded without a generation bump
                            // (defensive): cancel this instance only.
                            try { runner.callAttr("stop_bot", bot.id, gen); }
                            catch (Throwable ignored) {}
                            st.running = false;
                            st.stopping = true;
                            st.notifyAll();
                        }
                    }
                }
                persistRunning();
            } catch (Throwable t) {
                synchronized (st) {
                    if (st.generation == gen) {
                        st.running = false;
                        st.starting = false;
                        st.restarting = false;
                        st.stopping = false;
                        st.lastError = String.valueOf(t);
                        st.nextRestartAt = System.currentTimeMillis() + 30000;
                        st.notifyAll();
                    }
                }
                LogStore.add(bot.id, "ERROR", "Engine failed to start bot: " + t);
            }
            updateService();
        }, "leafhost-start");
        startThread.setPriority(Perf.hyper(appCtx)
                ? Thread.MAX_PRIORITY - 2 : Thread.NORM_PRIORITY);
        startThread.start();
    }

    /**
     * Instant stop state: running/starting/restarting are cleared and the
     * generation is bumped immediately (cancelling any pending launch), so
     * the UI shows Stopped at once while the old instance cancels polling
     * cooperatively. Returns whether an instance/claim was active.
     */
    private static boolean stopInternal(BotStore.Bot bot, boolean forRestart,
                                        long restartSeq) {
        State st = state(bot.id);
        final boolean wasActive;
        final long stopGen;
        synchronized (st) {
            wasActive = st.running || st.starting || st.stopping || st.restarting;
            boolean wasInstance = st.running || st.starting || st.stopping;
            st.nextRestartAt = 0;
            if (forRestart) {
                st.restarts = 0;
                st.restarting = true;
            } else {
                st.restartSeq++; // cancel any restart waiter
                st.restarting = false;
            }
            st.starting = false;
            st.running = false;
            st.stopping = wasInstance;
            stopGen = ++st.generation; // invalidate pending launch claims
            st.notifyAll(); // superseded waiters exit at once
        }
        if (!forRestart) removeDesired(bot.id);
        if (isNode(bot)) {
            java.util.Set<String> desired = readDesired();
            desired.remove(bot.id);
            writeDesired(desired);
            deleteMarker(bot, ".restart");
            writeMarker(bot, ".stop");
            persistRunning();
            if (!forRestart && wasActive) LogStore.add(bot.id, "INFO", "Bot stopped");
            return wasActive;
        }
        if ("java".equals(bot.language)) {
            JavaDexRunner.stop(bot);
            if (!forRestart && wasActive) LogStore.add(bot.id, "INFO", "Bot stopped");
            return wasActive;
        }
        if ("php".equals(bot.language) || "go".equals(bot.language)) {
            STOP_REQUESTED.add(bot.id);
            if ("php".equals(bot.language)) PhpRunner.stop(bot);
            else GoRunner.stop(bot);
            if (!forRestart && wasActive) LogStore.add(bot.id, "INFO", "Bot stopped");
            return wasActive;
        }
        STOP_REQUESTED.add(bot.id);
        if (!forRestart && wasActive) LogStore.add(bot.id, "INFO", "Bot stopped");
        // Signal + join on a side thread: UI stays instant, and the
        // runner records stopGen so a launch claim that raced ahead of
        // this stop can never register a polling instance afterwards.
        new Thread(() -> {
            try {
                Python.getInstance().getModule("runner")
                        .callAttr("stop_bot", bot.id, stopGen);
            } catch (Throwable ignored) {}
        }, "leafhost-stop").start();
        return wasActive;
    }

    public static void stop(Context c, BotStore.Bot bot) {
        init(c);
        boolean wasActive = stopInternal(bot, false, 0);
        if (wasActive) ActivityLog.record(appCtx, "bot_stopped", bot.id, bot.name);
        persistRunning();
        updateService();
    }

    /**
     * Instant RESTARTING UI, single instance: the old instance is stopped
     * totally (polling cancelled), the restart waiter joins it (fast poll
     * about 5s, then slower — never a duplicate start), and only then
     * claims and launches the new instance. Double-tap restart, resume
     * and watchdog during the wait are all no-ops. Crash backoff never
     * applies to a manual restart.
     */
    public static void restart(Context c, BotStore.Bot bot) {
        init(c);
        State st = state(bot.id);
        if (Identity.isBanned(appCtx)) {
            start(c, bot, true);
            return;
        }
        final long seq;
        final boolean hadInstance;
        synchronized (st) {
            if (st.restarting) return; // one restart already in progress
            hadInstance = st.running || st.starting || st.stopping;
            seq = ++st.restartSeq;
            st.restarts = 0;
            st.nextRestartAt = 0;
            st.restarting = true; // RESTARTING shows instantly
        }
        LogStore.add(bot.id, "INFO", "Restarting bot");
        ActivityLog.record(appCtx, "bot_restarted", bot.id,
                bot.name + " (" + bot.languageLabel() + ")");
        addDesired(bot.id);
        ensureService();
        stopInternal(bot, true, seq);
        if (!hadInstance) {
            claimAndLaunch(bot, true, seq, false);
            return;
        }
        new Thread(() -> {
            // Prepare (token cache warm, entry, requirements) while the
            // old instance exits, so the new launch is immediate.
            PreparedLaunch prepared = prepareLaunch(bot);
            if (!waitForOldExit(bot, 0, seq)) return;
            synchronized (st) {
                if (st.restartSeq != seq || !st.restarting) return;
                st.stopping = false;
                st.notifyAll();
            }
            claimAndLaunch(bot, true, seq, false, prepared);
        }, "leafhost-restart").start();
    }

    public static void stopAll(Context c) {
        init(c);
        Set<String> ids = desiredRunning(appCtx);
        for (BotStore.Bot bot : BotStore.list(appCtx)) {
            if (isRunning(bot.id) || isStarting(bot.id) || isStopping(bot.id)
                    || isRestarting(bot.id) || ids.contains(bot.id)) {
                stop(appCtx, bot);
            }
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
