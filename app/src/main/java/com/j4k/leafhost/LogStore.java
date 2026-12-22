package com.j4k.leafhost;

import android.content.Context;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

/**
 * Live logs: capped in-memory ring buffer + per-bot file with rotation.
 * Tokens/secrets are masked before they ever reach UI or disk.
 */
public final class LogStore {
    private LogStore() {}

    public static final class Entry {
        public final long time;
        public final String botId;
        public final String level;
        public final String message;
        Entry(long t, String b, String l, String m) { time = t; botId = b; level = l; message = m; }
        public String timeText() {
            return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(time));
        }
    }

    public interface Listener { void onLog(Entry e); }

    private static final int CAP = 2000;
    private static final long FILE_CAP = 512 * 1024;
    private static final List<Entry> ENTRIES = new ArrayList<>();
    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static Context appCtx;

    private static final Pattern TG_TOKEN =
            Pattern.compile("\\b\\d{8,}:[A-Za-z0-9_\\-]{30,}\\b");
    private static final Pattern BEARER =
            Pattern.compile("(?i)(bearer\\s+)[A-Za-z0-9._\\-]{12,}");
    private static final Pattern KEY_VALUE =
            Pattern.compile("(?i)\\b(token|secret|password|api[_\\-]?key|webhook)\\b\\s*[:=]\\s*\\S+");
    private static final Pattern WEBHOOK_URL =
            Pattern.compile("https://discord(?:app)?\\.com/api/webhooks/\\S+");

    public static synchronized void init(Context c) {
        appCtx = c.getApplicationContext();
    }

    public static String mask(String s) {
        if (s == null) return "";
        s = TG_TOKEN.matcher(s).replaceAll("***TOKEN***");
        s = WEBHOOK_URL.matcher(s).replaceAll("***WEBHOOK***");
        s = BEARER.matcher(s).replaceAll("$1***");
        s = KEY_VALUE.matcher(s).replaceAll("$1=***");
        return s;
    }

    public static void add(String botId, String level, String message) {
        Entry e = new Entry(System.currentTimeMillis(),
                botId == null ? "leafhost" : botId,
                level == null ? "INFO" : level,
                mask(message));
        synchronized (ENTRIES) {
            ENTRIES.add(e);
            while (ENTRIES.size() > CAP) ENTRIES.remove(0);
        }
        appendFile(e);
        for (Listener l : LISTENERS) {
            try { l.onLog(e); } catch (Exception ignored) {}
        }
    }

    private static void appendFile(Entry e) {
        if (appCtx == null || "leafhost".equals(e.botId)) return;
        try {
            File dir = new File(appCtx.getFilesDir(), "bots/" + e.botId);
            if (!dir.isDirectory()) return;
            File f = new File(dir, "logs.txt");
            if (f.length() > FILE_CAP) {
                File old = new File(dir, "logs.1.txt");
                if (old.exists()) old.delete();
                f.renameTo(old);
            }
            FileWriter w = new FileWriter(f, true);
            w.write(e.timeText() + " " + e.level + " " + e.message + "\n");
            w.close();
        } catch (Exception ignored) {}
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
            if (botIdOrNull == null) ENTRIES.clear();
            else ENTRIES.removeIf(e -> botIdOrNull.equals(e.botId));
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
