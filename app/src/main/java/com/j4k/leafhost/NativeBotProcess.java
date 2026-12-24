package com.j4k.leafhost;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Shared supervisor for native child processes (PHP CLI, prebuilt Go
 * binary). One live process per bot: a second start for the same bot is
 * refused while the first is alive, so two instances can never poll the
 * same token. Stdout/stderr are pumped line by line into LogStore
 * (which owns masking and the formal "HH:mm:ss LEVEL message" format).
 * Exit is reported to BotEngine.Callback with the launch generation,
 * so stale exits never clobber a newer instance and crash
 * auto-restart / desired-state handling stay identical to Python bots.
 */
final class NativeBotProcess {
    private NativeBotProcess() {}

    private static final Map<String, Process> PROCESSES = new ConcurrentHashMap<>();
    private static final Map<String, Long> GENERATIONS = new ConcurrentHashMap<>();

    static boolean isAlive(String botId) {
        Process p = PROCESSES.get(botId);
        // GENERATIONS also covers the preparation window (Composer
        // install) before exec, so restart never overlaps it.
        return (p != null && p.isAlive()) || GENERATIONS.containsKey(botId);
    }

    /** Environment for a native bot: Env tab values plus LeafHost paths. */
    static Map<String, String> baseEnv(Context c, BotStore.Bot bot) {
        Map<String, String> env = new LinkedHashMap<>(BotStore.readEnv(bot));
        File tmp = new File(c.getCacheDir(), "bot-tmp-" + bot.id);
        tmp.mkdirs();
        env.put("LEAFHOST_BOT_DIR", bot.dir.getAbsolutePath());
        env.put("LEAFHOST_PERF", Perf.mode(c));
        env.put("LEAFHOST_ANTI_SPAM", Perf.antiSpamEnv(c));
        env.put("LEAFHOST_CONCURRENT", String.valueOf(Perf.concurrentUpdates(c)));
        env.put("LEAFHOST_POOL", String.valueOf(Perf.poolSize(c)));
        env.put("HOME", bot.dir.getAbsolutePath());
        env.put("TMPDIR", tmp.getAbsolutePath());
        env.put("LANG", "C.UTF-8");
        env.put("PATH", "/system/bin:/system/xbin");
        return env;
    }

    /**
     * Start the one process for this bot. Returns false (without
     * spawning) when an instance is already alive. preLaunch, when
     * non-null, runs on the supervisor thread before exec (Composer
     * install); it may log but must not throw. The generation is
     * re-checked after preLaunch so a Stop pressed during preparation
     * cancels the launch instead of starting a bot the user stopped.
     */
    static boolean start(Context c, BotStore.Bot bot, long generation,
                         List<String> command, Map<String, String> env,
                         String label, Runnable preLaunch) {
        if (isAlive(bot.id)) return false;
        // Claim the slot before any slow preparation so a duplicate
        // start/restart/resume cannot spawn a second instance.
        GENERATIONS.put(bot.id, generation);
        Thread supervisor = new Thread(() -> {
            Process process = null;
            String error = "";
            try {
                if (preLaunch != null) {
                    try { preLaunch.run(); } catch (Throwable ignored) {}
                }
                BotEngine.State st = BotEngine.state(bot.id);
                synchronized (st) {
                    if (st.generation != generation || !st.starting) {
                        GENERATIONS.remove(bot.id, generation);
                        return; // superseded by Stop / newer restart
                    }
                }
                ProcessBuilder pb = new ProcessBuilder(command);
                pb.directory(bot.dir);
                pb.environment().clear();
                pb.environment().putAll(env);
                pb.redirectErrorStream(false);
                process = pb.start();
                PROCESSES.put(bot.id, process);
                synchronized (st) {
                    if (st.generation == generation) {
                        st.starting = false;
                        st.restarting = false;
                        st.stopping = false;
                        st.running = true;
                        st.startedAt = System.currentTimeMillis();
                        st.lastError = "";
                    }
                    st.notifyAll();
                }
                LogStore.add(bot.id, "OK", label + " bot started.");
                pump(bot.id, process.getInputStream(), "INFO");
                pump(bot.id, process.getErrorStream(), "ERROR");
                int code = process.waitFor();
                if (code != 0) {
                    error = label + " bot exited with code " + code
                            + ". See the log lines above for the cause.";
                } else {
                    LogStore.add(bot.id, "INFO", label + " bot finished.");
                }
            } catch (Throwable t) {
                error = label + " bot failed to start: " + t.getMessage();
                LogStore.add(bot.id, "ERROR", error);
            } finally {
                if (process != null) PROCESSES.remove(bot.id, process);
                GENERATIONS.remove(bot.id, generation);
                // Generation-fenced in BotEngine: a stale exit only
                // wakes waiters, it never touches the newer run.
                new BotEngine.Callback().onExit(bot.id, error, generation);
            }
        }, "leafhost-native-" + bot.id);
        supervisor.start();
        return true;
    }

    private static void pump(String botId, InputStream in, String level) {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (!line.trim().isEmpty()) LogStore.add(botId, level, line);
                }
            } catch (Exception ignored) {
                // Stream closes when the process exits or is destroyed.
            }
        }, "leafhost-native-log-" + botId);
        t.setDaemon(true);
        t.start();
    }

    /**
     * Enforced stop: destroy (SIGTERM), give the bot a short grace
     * period to exit polling, then destroyForcibly (SIGKILL). Runs on
     * a side thread so the UI shows Stopped instantly; the supervisor
     * thread reports the exit and wakes any restart waiter, which
     * only launches the new instance after this process is gone.
     */
    static void stop(String botId) {
        Process p = PROCESSES.get(botId);
        if (p == null || !p.isAlive()) return;
        new Thread(() -> {
            try {
                p.destroy();
                if (!p.waitFor(3, TimeUnit.SECONDS) && p.isAlive()) {
                    p.destroyForcibly();
                    p.waitFor(3, TimeUnit.SECONDS);
                }
            } catch (Exception ignored) {}
        }, "leafhost-native-stop-" + botId).start();
    }

    /** Run a short helper process to completion, logging its output. */
    static int runHelper(String botId, List<String> command, File cwd,
                         Map<String, String> env, long timeoutSeconds) {
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(cwd);
            pb.environment().clear();
            pb.environment().putAll(env);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            pump(botId, p.getInputStream(), "INFO");
            if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return -1;
            }
            return p.exitValue();
        } catch (Exception e) {
            LogStore.add(botId, "ERROR", "Helper failed: " + e.getMessage());
            return -1;
        }
    }

    static List<String> command(String... parts) {
        List<String> out = new ArrayList<>();
        for (String part : parts) out.add(part);
        return out;
    }
}
