package com.j4k.leafhost;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Disclosed local activity log (metadata only, never tokens/secrets/code).
 * Events: bot created/started/stopped/crashed, package installed, file
 * imported/exported, permission/backup/ban changes. Stored on-device in
 * activity.jsonl (capped, one rotated file kept). Each event carries an id
 * and a synced flag: when the private relay is connected, RelayClient
 * uploads unsynced events and marks them synced; the Owner/Moderators
 * review that metadata in the separate private LeafHost Admin app -
 * disclosed in Privacy/Terms and accepted on first run. Bot files are
 * reviewed only on report/violation and env secrets are never uploaded.
 * Recording an event schedules a debounced, best-effort relay sync
 * (a no-op while no relay is configured).
 */
public final class ActivityLog {
    private ActivityLog() {}

    private static final long CAP_BYTES = 512 * 1024;

    public static final class Event {
        public String id = "";
        public long time;
        public String type = "";
        public String botId = "";
        public String detail = "";
        public boolean synced;
        public String timeText() {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(time));
        }
        public String line() {
            return timeText() + "  " + type
                    + (botId.isEmpty() ? "" : "  [" + botId + "]")
                    + (detail.isEmpty() ? "" : "  " + detail);
        }
        public JSONObject toJson() throws Exception {
            JSONObject j = new JSONObject();
            j.put("id", id);
            j.put("t", time);
            j.put("type", type);
            j.put("bot", botId);
            j.put("detail", detail);
            return j;
        }
    }

    private static File file(Context c) {
        return new File(c.getFilesDir(), "activity.jsonl");
    }

    private static File rotatedFile(Context c) {
        return new File(c.getFilesDir(), "activity.1.jsonl");
    }

    public static synchronized void record(Context c, String type, String botId, String detail) {
        if (c == null) return;
        try {
            JSONObject j = new JSONObject();
            j.put("id", UUID.randomUUID().toString());
            j.put("t", System.currentTimeMillis());
            j.put("type", type == null ? "" : type);
            j.put("bot", botId == null ? "" : botId);
            j.put("detail", LogStore.mask(detail == null ? "" : detail));
            j.put("synced", false);
            File f = file(c);
            if (f.length() > CAP_BYTES) {
                File old = rotatedFile(c);
                if (old.exists()) old.delete();
                f.renameTo(old);
            }
            FileWriter w = new FileWriter(f, true);
            w.write(j.toString() + "\n");
            w.close();
        } catch (Exception ignored) {}
        RelayClient.scheduleSync(c);
    }

    private static Event parse(String line) {
        try {
            JSONObject j = new JSONObject(line);
            Event e = new Event();
            e.time = j.optLong("t", 0);
            e.type = j.optString("type", "");
            e.botId = j.optString("bot", "");
            e.detail = j.optString("detail", "");
            e.synced = j.optBoolean("synced", false);
            e.id = j.optString("id", "");
            if (e.id.isEmpty()) {
                // Pre-V0.3.1 events have no id; derive a stable one so the
                // relay can dedupe and markSynced can match the line.
                e.id = "legacy-" + e.time + "-" + e.type + "-" + e.botId
                        + "-" + e.detail.hashCode();
            }
            return e;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Chronological events, oldest first, rotated file included. */
    private static synchronized List<Event> all(Context c) {
        List<Event> out = new ArrayList<>();
        for (File f : new File[]{rotatedFile(c), file(c)}) {
            try {
                if (!f.isFile()) continue;
                for (String line : BotStore.readText(f).split("\n")) {
                    if (line.trim().isEmpty()) continue;
                    Event e = parse(line);
                    if (e != null) out.add(e);
                }
            } catch (Exception ignored) {}
        }
        return out;
    }

    public static synchronized List<Event> list(Context c, int max) {
        List<Event> events = all(c);
        List<Event> out = new ArrayList<>();
        for (int i = events.size() - 1; i >= 0 && out.size() < max; i--) {
            out.add(events.get(i));
        }
        return out;
    }

    /** Oldest unsynced events first, up to max. */
    public static synchronized List<Event> unsynced(Context c, int max) {
        List<Event> out = new ArrayList<>();
        for (Event e : all(c)) {
            if (!e.synced) {
                out.add(e);
                if (out.size() >= max) break;
            }
        }
        return out;
    }

    /** Mark the given event ids synced in both log files. */
    public static synchronized void markSynced(Context c, Set<String> ids) {
        if (ids == null || ids.isEmpty()) return;
        for (File f : new File[]{rotatedFile(c), file(c)}) {
            try {
                if (!f.isFile()) continue;
                StringBuilder sb = new StringBuilder();
                boolean changed = false;
                for (String line : BotStore.readText(f).split("\n")) {
                    if (line.trim().isEmpty()) continue;
                    Event e = parse(line);
                    if (e != null && !e.synced && ids.contains(e.id)) {
                        JSONObject j = new JSONObject(line);
                        j.put("id", e.id);
                        j.put("synced", true);
                        sb.append(j.toString()).append("\n");
                        changed = true;
                    } else {
                        sb.append(line).append("\n");
                    }
                }
                if (changed) BotStore.writeText(f, sb.toString());
            } catch (Exception ignored) {}
        }
    }

    public static String exportText(Context c) {
        StringBuilder sb = new StringBuilder();
        sb.append("LeafHost activity log (metadata only)\n");
        sb.append("LeafHost ID: ").append(Identity.leafHostId(c)).append("\n\n");
        List<Event> events = list(c, 2000);
        for (int i = events.size() - 1; i >= 0; i--) sb.append(events.get(i).line()).append("\n");
        return sb.toString();
    }

    public static synchronized void clear(Context c) {
        try { file(c).delete(); } catch (Exception ignored) {}
        try { rotatedFile(c).delete(); } catch (Exception ignored) {}
    }
}
