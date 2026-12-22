package com.j4k.leafhost;

import android.content.Context;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

/**
 * Live logs, spam-proof: capped ring buffer, identical-line coalescing
 * with repeat counts, per-bot rate sampling for unique-line floods
 * (ERROR lines are never sampled away), and buffered async file writes
 * so a bot printing in a tight loop cannot freeze the UI, fill storage
 * or drain the battery through disk I/O. Tokens are masked before logs
 * reach UI or disk.
 */
public final class LogStore {
    private LogStore() {}

    public static final class Entry {
        public final long time;
        public final String botId;
        public final String level;
        public final String message;
        public volatile int repeat = 1;
        volatile boolean inBuffer = true;
        volatile long lastSeen;
        private final String timeText;
        Entry(long t, String b, String l, String m) {
            time = t; lastSeen = t; botId = b; level = l; message = m;
            timeText = TIME_FMT.format(Instant.ofEpochMilli(t));
        }
        public String timeText() { return timeText; }
        public String displayMessage() {
            return repeat > 1 ? message + "  (x" + repeat + ")" : message;
        }
    }

    public interface Listener { void onLog(Entry e); }

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
                    .withZone(ZoneId.systemDefault());
    private static final int CAP = 3000;
    private static final int MAX_MESSAGE = 2000;
    private static final long FILE_CAP = 512 * 1024;
    private static final long COALESCE_WINDOW_MS = 10000;
    private static final ArrayDeque<Entry> ENTRIES = new ArrayDeque<>();
    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    // botId|level|message -> last entry, for repeat coalescing.
    private static final Map<String, Entry> RECENT = new HashMap<>();
    // botId -> {windowStartMs, uniqueLines, droppedLines}
    private static final Map<String, long[]> RATE = new HashMap<>();
    private static Context appCtx;
    private static volatile long version;

    private static final Pattern TG_TOKEN =
            Pattern.compile("\\b\\d{8,}:[A-Za-z0-9_\\-]{30,}\\b");
    private static final Pattern BEARER =
            Pattern.compile("(?i)(bearer\\s+)[A-Za-z0-9._\\-]{12,}");
    private static final Pattern KEY_VALUE =
            Pattern.compile("(?i)\\b(token|secret|password|api[_\\-]?key|webhook)\\b\\s*[:=]\\s*\\S+");
    private static final Pattern REPEAT_SUFFIX =
            Pattern.compile("^(.*)\\s+\\(x(\\d+)\\)$");
    private static final Pattern WEBHOOK_URL =
            Pattern.compile("https://discord(?:app)?\\.com/api/webhooks/\\S+");

    public static synchronized void init(Context c) {
        appCtx = c.getApplicationContext();
        startWriter();
    }

    public static long version() { return version; }

    public static String mask(String s) {
        if (s == null) return "";
        // Fast path: most log lines contain no secret-shaped text at all.
        if (s.indexOf(':') < 0 && s.indexOf('=') < 0
                && !containsIgnoreCase(s, "bearer")
                && !containsIgnoreCase(s, "webhook")) {
            return s;
        }
        s = TG_TOKEN.matcher(s).replaceAll("***TOKEN***");
        s = WEBHOOK_URL.matcher(s).replaceAll("***WEBHOOK***");
        s = BEARER.matcher(s).replaceAll("$1***");
        s = KEY_VALUE.matcher(s).replaceAll("$1=***");
        return s;
    }

    private static boolean containsIgnoreCase(String s, String needle) {
        return s.toLowerCase(Locale.US).contains(needle);
    }

    public static void add(String botId, String level, String message) {
        String bot = botId == null ? "leafhost" : botId;
        String lvl = level == null ? "INFO" : level;
        String msg = mask(message);
        if (msg.length() > MAX_MESSAGE) msg = msg.substring(0, MAX_MESSAGE) + "...";
        // Runner/supervisor may deliver pre-coalesced "line (xN)":
        // fold the count into the entry so repeats keep accumulating.
        int incomingRepeat = 1;
        java.util.regex.Matcher rm = REPEAT_SUFFIX.matcher(msg);
        if (rm.matches()) {
            try {
                incomingRepeat = Math.max(1, Integer.parseInt(rm.group(2)));
                msg = rm.group(1);
            } catch (Exception ignored) {}
        }
        long now = System.currentTimeMillis();
        Entry entry;
        boolean isNew;
        synchronized (ENTRIES) {
            String key = bot + '|' + lvl + '|' + msg;
            Entry prev = RECENT.get(key);
            if (prev != null && now - prev.lastSeen <= COALESCE_WINDOW_MS
                    && prev.inBuffer) {
                // Spam of the same line: bump the counter, no new row,
                // no disk write, no listener storm.
                prev.repeat += incomingRepeat;
                prev.lastSeen = now;
                version++;
                return;
            }
            if (!rateAllow(bot, lvl, now)) {
                version++;
                return; // sampled away; summary emitted by rateAllow
            }
            entry = new Entry(now, bot, lvl, msg);
            entry.repeat = incomingRepeat;
            ENTRIES.addLast(entry);
            while (ENTRIES.size() > CAP) {
                Entry dropped = ENTRIES.pollFirst();
                if (dropped != null) {
                    dropped.inBuffer = false;
                    RECENT.remove(dropped.botId + '|' + dropped.level
                            + '|' + dropped.message, dropped);
                }
            }
            if (RECENT.size() > CAP * 2) RECENT.clear();
            RECENT.put(key, entry);
            version++;
            isNew = true;
        }
        if (isNew) {
            enqueueFile(entry);
            for (Listener l : LISTENERS) {
                try { l.onLog(entry); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * Per-bot unique-line rate sampling. Identical spam is coalesced
     * before this point, so this only bounds floods of distinct lines.
     * ERROR lines always pass (a crash loop still coalesces). Dropped
     * lines are reported once per second as a single WARN summary.
     * Caller must hold the ENTRIES lock.
     */
    private static boolean rateAllow(String bot, String lvl, long now) {
        if ("ERROR".equals(lvl) || "leafhost".equals(bot)
                || "system".equals(bot)) return true;
        long[] w = RATE.get(bot);
        if (w == null || now - w[0] >= 1000) {
            if (w != null && w[2] > 0) {
                Entry summary = new Entry(now, bot, "WARN",
                        "Log spam guard: " + w[2]
                                + " extra log lines sampled in the last second "
                                + "(bot keeps running; identical lines show as xN)");
                ENTRIES.addLast(summary);
                while (ENTRIES.size() > CAP) { Entry d = ENTRIES.pollFirst(); if (d != null) d.inBuffer = false; }
                enqueueFile(summary);
            }
            RATE.put(bot, new long[]{now, 1, 0});
            return true;
        }
        int limit = Perf.logLinesPerSecond(appCtx);
        if (w[1] < limit) { w[1]++; return true; }
        w[2]++;
        return false;
    }

    // ---- buffered async file writer -------------------------------------
    // One daemon thread owns all logs.txt writes: callers only offer to a
    // bounded queue, writers stay open and flush in batches, rotation is
    // checked by bytes written instead of stat-ing the file per line.
    private static final ArrayBlockingQueue<Entry> FILE_QUEUE =
            new ArrayBlockingQueue<>(5000);
    private static boolean writerStarted;

    private static synchronized void startWriter() {
        if (writerStarted) return;
        writerStarted = true;
        Thread t = new Thread(LogStore::writerLoop, "leafhost-log-writer");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY + 1);
        t.start();
    }

    private static void enqueueFile(Entry e) {
        if (appCtx == null || "leafhost".equals(e.botId)
                || "system".equals(e.botId)) return;
        if (!FILE_QUEUE.offer(e) && "ERROR".equals(e.level)) {
            FILE_QUEUE.poll(); // make room for the error, drop oldest
            FILE_QUEUE.offer(e);
        }
    }

    private static void writerLoop() {
        Map<String, BufferedWriter> writers = new HashMap<>();
        Map<String, Long> bytes = new HashMap<>();
        List<Entry> batch = new ArrayList<>(256);
        while (true) {
            try {
                Entry first = FILE_QUEUE.take();
                batch.add(first);
                FILE_QUEUE.drainTo(batch, 255);
                for (Entry e : batch) writeEntry(e, writers, bytes);
                batch.clear();
                for (BufferedWriter w : writers.values()) {
                    try { w.flush(); } catch (Exception ignored) {}
                }
            } catch (InterruptedException ie) {
                return;
            } catch (Exception ignored) {
                batch.clear();
            }
        }
    }

    private static void writeEntry(Entry e, Map<String, BufferedWriter> writers,
                                   Map<String, Long> bytes) {
        if (appCtx == null) return;
        try {
            BufferedWriter w = writers.get(e.botId);
            long written = bytes.containsKey(e.botId) ? bytes.get(e.botId) : -1;
            if (w == null) {
                File dir = new File(appCtx.getFilesDir(), "bots/" + e.botId);
                if (!dir.isDirectory()) return;
                File f = new File(dir, "logs.txt");
                written = f.length();
                if (written > FILE_CAP) {
                    rotate(f);
                    written = 0;
                }
                w = new BufferedWriter(new FileWriter(f, true), 16384);
                writers.put(e.botId, w);
            }
            String line = e.timeText() + " " + e.level + " " + e.message + "\n";
            w.write(line);
            written += line.length();
            if (written > FILE_CAP) {
                w.flush();
                w.close();
                writers.remove(e.botId);
                File f = new File(appCtx.getFilesDir(),
                        "bots/" + e.botId + "/logs.txt");
                rotate(f);
                written = 0;
            }
            bytes.put(e.botId, written);
        } catch (Exception ignored) {
            BufferedWriter w = writers.remove(e.botId);
            if (w != null) try { w.close(); } catch (Exception ignored2) {}
            bytes.remove(e.botId);
        }
    }

    private static void rotate(File f) {
        File old = new File(f.getParentFile(), "logs.1.txt");
        if (old.exists()) old.delete();
        f.renameTo(old);
    }

    public static List<Entry> snapshot(String botIdOrNull) {
        List<Entry> out = new ArrayList<>();
        synchronized (ENTRIES) {
            for (Entry e : ENTRIES) {
                if (botIdOrNull == null || botIdOrNull.equals(e.botId)) out.add(e);
            }
        }
        return out;
    }

    public static void clear(String botIdOrNull) {
        synchronized (ENTRIES) {
            if (botIdOrNull == null) {
                for (Entry e : ENTRIES) e.inBuffer = false;
                ENTRIES.clear();
                RECENT.clear();
            } else {
                ENTRIES.removeIf(e -> { boolean m = botIdOrNull.equals(e.botId); if (m) e.inBuffer = false; return m; });
                RECENT.keySet().removeIf(k -> k.startsWith(botIdOrNull + "|"));
            }
            version++;
        }
    }

    public static void addListener(Listener l) { LISTENERS.add(l); }
    public static void removeListener(Listener l) { LISTENERS.remove(l); }

    public static int levelColor(String level) {
        if ("OK".equals(level)) return 0xFF34D399;
        if ("MSG".equals(level)) return 0xFFBFDBFE;
        if ("DB".equals(level)) return 0xFFFACC15;
        if ("WARN".equals(level)) return 0xFFFBBF24;
        if ("ERROR".equals(level)) return 0xFFF87171;
        return 0xFF6EE7B7; // INFO
    }
}
