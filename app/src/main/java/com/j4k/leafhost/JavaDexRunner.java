package com.j4k.leafhost;

import android.content.Context;

import java.io.File;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipFile;

import dalvik.system.DexClassLoader;

/**
 * Java bot support: runs a .jar that contains classes.dex (Android dex,
 * e.g. produced by d8) with an entry class exposing
 * public static void main(String[]). Plain JVM jars cannot run on Android;
 * LeafHost says so clearly instead of faking it. Entry class: bot.json
 * "mainClass" if present, else "Main", else "com.example.Main".
 * Stdout/stderr are routed to live logs by thread name.
 */
public final class JavaDexRunner {
    private JavaDexRunner() {}
    private static final Map<String, Thread> THREADS = new ConcurrentHashMap<>();
    private static boolean stdoutInstalled;

    /** Single-instance: a live thread for this bot is never replaced. */
    public static boolean isAlive(String botId) {
        Thread t = THREADS.get(botId);
        return t != null && t.isAlive();
    }

    public static synchronized boolean start(Context c, BotStore.Bot bot) {
        BotEngine.init(c);
        BotEngine.State st = BotEngine.state(bot.id);
        if (isAlive(bot.id)) return false;
        File jar = bot.mainFile();
        boolean hasDex = false;
        try (ZipFile z = new ZipFile(jar)) {
            hasDex = z.getEntry("classes.dex") != null;
        } catch (Exception e) {
            LogStore.add(bot.id, "ERROR", "Cannot read bot.jar: " + e.getMessage());
            return false;
        }
        if (!hasDex) {
            LogStore.add(bot.id, "ERROR",
                    "This .jar has no classes.dex. Plain JVM jars cannot run on Android; "
                    + "convert with d8 (Android SDK) first, then import again.");
            st.lastError = "The .jar file contains no classes.dex.";
            return false;
        }
        installStdoutRouting();
        Thread t = new Thread(() -> {
            try {
                File opt = new File(bot.dir, ".dex-opt");
                opt.mkdirs();
                StringBuilder cp = new StringBuilder(jar.getAbsolutePath());
                for (File lib : MavenInstaller.dexJars(bot.dir)) {
                    cp.append(File.pathSeparator).append(lib.getAbsolutePath());
                }
                DexClassLoader loader = new DexClassLoader(
                        cp.toString(), opt.getAbsolutePath(), null,
                        JavaDexRunner.class.getClassLoader());
                String[] candidates = {"Main", "com.example.Main", "bot.Main"};
                Class<?> cls = null;
                for (String name : candidates) {
                    try { cls = Class.forName(name, true, loader); break; }
                    catch (Throwable ignored) {}
                }
                if (cls == null) throw new ClassNotFoundException(
                        "No entry class Main / com.example.Main / bot.Main in jar");
                Method main = cls.getMethod("main", String[].class);
                LogStore.add(bot.id, "OK", "Java bot started (" + cls.getName() + ").");
                main.invoke(null, (Object) new String[0]);
                LogStore.add(bot.id, "INFO", "Java bot finished.");
            } catch (Throwable e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                if (cause instanceof InterruptedException) {
                    LogStore.add(bot.id, "INFO", "Java bot stopped.");
                } else {
                    java.io.StringWriter sw = new java.io.StringWriter();
                    cause.printStackTrace(new java.io.PrintWriter(sw));
                    String trace = sw.toString().trim();
                    LogStore.add(bot.id, "ERROR", trace);
                    BotEngine.state(bot.id).lastError = trace;
                    BotEngine.recordCrash(bot.id, trace);
                }
            } finally {
                // Stale suppression: only the current thread clears state.
                if (THREADS.remove(bot.id, Thread.currentThread())) {
                    BotEngine.State cur = BotEngine.state(bot.id);
                    synchronized (cur) {
                        if (!cur.starting && !cur.restarting) {
                            cur.running = false;
                            cur.stopping = false;
                        }
                    }
                }
            }
        }, "leafhost-java-" + bot.id);
        THREADS.put(bot.id, t);
        st.running = true;
        st.startedAt = System.currentTimeMillis();
        st.lastError = "";
        t.start();
        return true;
    }

    public static void stop(BotStore.Bot bot) {
        Thread t = THREADS.get(bot.id);
        if (t != null && t.isAlive()) {
            t.interrupt();
            LogStore.add(bot.id, "INFO", "Stop requested. Java bots are "
                    + "stopped by thread interrupt; code that ignores "
                    + "interrupts exits when its current operation returns. "
                    + "No new instance starts until it has exited.");
        }
        // BotEngine owns running/starting/stopping state (instant UI).
    }

    private static synchronized void installStdoutRouting() {
        if (stdoutInstalled) return;
        stdoutInstalled = true;
        PrintStream origOut = System.out;
        PrintStream origErr = System.err;
        System.setOut(new PrintStream(new RoutingStream(origOut, "INFO"), true));
        System.setErr(new PrintStream(new RoutingStream(origErr, "ERROR"), true));
    }

    private static final class RoutingStream extends OutputStream {
        private final PrintStream fallback;
        private final String level;
        private final StringBuilder buf = new StringBuilder();
        RoutingStream(PrintStream fallback, String level) {
            this.fallback = fallback;
            this.level = level;
        }
        @Override public synchronized void write(int b) {
            String name = Thread.currentThread().getName();
            if (!name.startsWith("leafhost-java-")) { fallback.write(b); return; }
            if (b == '\n') {
                LogStore.add(name.substring("leafhost-java-".length()), level, buf.toString());
                buf.setLength(0);
            } else if (b != '\r') {
                buf.append((char) b);
                if (buf.length() > 2000) {
                    LogStore.add(name.substring("leafhost-java-".length()), level, buf.toString());
                    buf.setLength(0);
                }
            }
        }
    }
}
