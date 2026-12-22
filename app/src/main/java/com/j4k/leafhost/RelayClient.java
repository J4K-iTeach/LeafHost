package com.j4k.leafhost;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * User-side relay sync for the public LeafHost app. The relay is a PRIVATE
 * server (later phase, never in this public repo); Owner/Moderator review
 * happens in the separate private LeafHost Admin app. This client contains
 * no moderation actions and no credential: it only registers this
 * LeafHost ID, uploads disclosed activity metadata and the bot list
 * (name/language/running), fetches this user's own status, and uploads
 * bot files when the relay flags a pending review. See docs/RELAY_API.md.
 * Bug reports (Settings > Report a Bug) POST to /v1/reports; while
 * no relay is configured they queue on-device in report-queue.json
 * (cap 20) and flush on the next sync. See docs/RELAY_API.md.
 *
 * While Identity.RELAY_URL is empty (or not https) every call is an
 * offline no-op and the app runs fully local. When configured, sync runs
 * on a background thread, best-effort: failures are swallowed and retried
 * on the next trigger (app start, or debounced after activity events).
 */
public final class RelayClient {
    private RelayClient() {}

    static final int MAX_ACTIVITY_BATCH = 200;
    static final int MAX_REVIEW_FILES = 50;
    static final long MAX_REVIEW_FILE_BYTES = 256 * 1024;
    static final long MAX_REVIEW_TOTAL_BYTES = 2 * 1024 * 1024;
    private static final long DEBOUNCE_MS = 5000;
    private static final int TIMEOUT_MS = 10000;
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    static final int MAX_QUEUED_REPORTS = 20;
    private static final Object REPORT_LOCK = new Object();

    private static final Handler HANDLER = new Handler(Looper.getMainLooper());
    private static final Object LOCK = new Object();
    private static boolean running;
    private static boolean pendingAgain;
    private static Runnable pendingCallback;

    public static boolean configured() {
        return Identity.relayConfigured();
    }

    /** Immediate background sync (app start). Callback runs on the sync
     *  thread after a completed sync attempt; may be null. */
    public static void syncNow(Context c, Runnable afterSync) {
        if (c == null || !configured() || inNodeProcess(c)) return;
        start(c.getApplicationContext(), afterSync);
    }

    /** Debounced background sync after activity events. */
    public static void scheduleSync(Context c) {
        if (c == null || !configured() || inNodeProcess(c)) return;
        final Context app = c.getApplicationContext();
        HANDLER.removeCallbacksAndMessages(null);
        HANDLER.postDelayed(() -> start(app, null), DEBOUNCE_MS);
    }

    // The :node process must stay light and its bot-running state is not
    // authoritative; the main process syncs on start and on its own events,
    // and unsynced events recorded by either process are picked up then.
    private static boolean inNodeProcess(Context c) {
        try {
            return LeafApp.processName(c).endsWith(":node");
        } catch (Exception e) {
            return false;
        }
    }

    private static void start(Context app, Runnable afterSync) {
        synchronized (LOCK) {
            if (running) {
                pendingAgain = true;
                if (afterSync != null) pendingCallback = afterSync;
                return;
            }
            running = true;
        }
        new Thread(() -> {
            try {
                syncOnce(app);
            } catch (Exception ignored) {
                // Best-effort: retried on the next trigger.
            }
            Runnable cb = afterSync;
            boolean again;
            synchronized (LOCK) {
                running = false;
                again = pendingAgain;
                pendingAgain = false;
                if (cb == null) cb = pendingCallback;
                pendingCallback = null;
            }
            if (cb != null) {
                try { cb.run(); } catch (Exception ignored) {}
            }
            if (again) scheduleSync(app);
        }, "leafhost-relay-sync").start();
    }

    // --------------------------------------------------------- bug reports

    public interface ReportCallback {
        /** sent=true: relay accepted it. sent=false: queued on-device. */
        void onResult(boolean sent);
    }

    private static File reportQueueFile(Context c) {
        return new File(c.getFilesDir(), "report-queue.json");
    }

    /** Read the on-device report queue (JSON array). Caller holds REPORT_LOCK. */
    private static JSONArray readReportQueue(Context c) {
        try {
            File f = reportQueueFile(c);
            if (!f.isFile() || f.length() == 0) return new JSONArray();
            byte[] data = readFileCapped(f, 4 * 1024 * 1024);
            if (data == null || data.length == 0) return new JSONArray();
            return new JSONArray(new String(data, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    /** Persist the queue atomically. Caller holds REPORT_LOCK. */
    private static boolean writeReportQueue(Context c, JSONArray queue) {
        try {
            File f = reportQueueFile(c);
            File tmp = new File(c.getFilesDir(), "report-queue.json.tmp");
            try (OutputStream out = new FileOutputStream(tmp)) {
                out.write(queue.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (tmp.renameTo(f)) return true;
            // Rename can fail on some filesystems if the target exists.
            if (f.exists()) f.delete();
            return tmp.renameTo(f);
        } catch (Exception e) {
            return false;
        }
    }

    private static byte[] readFileCapped(File f, long cap) {
        try (InputStream in = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > cap) return null;
            }
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Persist a bug report to filesDir/report-queue.json (JSON array,
     * capped at 20; oldest dropped first so the newest report is kept).
     * Returns false only if the queue could not be written.
     */
    public static boolean queueReport(Context c, JSONObject report) {
        if (c == null || report == null) return false;
        try {
            if (report.optString("id", "").isEmpty()) {
                report.put("id", java.util.UUID.randomUUID().toString());
            }
        } catch (Exception ignored) {}
        synchronized (REPORT_LOCK) {
            JSONArray queue = readReportQueue(c);
            queue.put(report);
            while (queue.length() > MAX_QUEUED_REPORTS) queue.remove(0);
            return writeReportQueue(c, queue);
        }
    }

    /** Number of bug reports saved on this device waiting to be sent. */
    public static int queuedReportCount(Context c) {
        if (c == null) return 0;
        synchronized (REPORT_LOCK) {
            return readReportQueue(c).length();
        }
    }

    /**
     * Submit a bug report: immediate POST /v1/reports on a background
     * thread when the relay is configured; otherwise (or on failure) the
     * report is queued on-device and flushed by the next syncOnce.
     * Callback (may be null) runs on the calling thread for the queued
     * case, or on the background thread after a send attempt.
     */
    public static void submitReport(Context c, JSONObject report,
                                    ReportCallback callback) {
        if (c == null || report == null) {
            if (callback != null) callback.onResult(false);
            return;
        }
        final Context app = c.getApplicationContext();
        try {
            if (report.optString("id", "").isEmpty()) {
                report.put("id", java.util.UUID.randomUUID().toString());
            }
            if (!report.has("leafHostId")) {
                report.put("leafHostId", Identity.leafHostId(app));
            }
        } catch (Exception ignored) {}
        if (!configured() || inNodeProcess(app)) {
            queueReport(app, report);
            if (callback != null) callback.onResult(false);
            return;
        }
        new Thread(() -> {
            boolean sent = false;
            try {
                postJson("/v1/reports", report);
                sent = true;
            } catch (Exception ignored) {
                queueReport(app, report);
                scheduleSync(app);
            }
            if (callback != null) {
                try { callback.onResult(sent); } catch (Exception ignored) {}
            }
        }, "leafhost-report").start();
    }

    /** Flush queued bug reports: POST each, remove only on success. */
    private static void flushReportQueue(Context c) {
        JSONArray queue;
        synchronized (REPORT_LOCK) {
            queue = readReportQueue(c);
        }
        if (queue.length() == 0) return;
        JSONArray remaining = new JSONArray();
        for (int i = 0; i < queue.length(); i++) {
            JSONObject report = queue.optJSONObject(i);
            if (report == null) continue; // drop malformed entries
            try {
                if (!report.has("leafHostId")) {
                    report.put("leafHostId", Identity.leafHostId(c));
                }
                postJson("/v1/reports", report);
            } catch (Exception e) {
                remaining.put(report);
            }
        }
        synchronized (REPORT_LOCK) {
            // Merge back anything queued while we were sending, so a
            // report submitted mid-flush is never lost.
            JSONArray current = readReportQueue(c);
            java.util.Set<String> flushedIds = new HashSet<>();
            for (int i = 0; i < queue.length(); i++) {
                JSONObject q = queue.optJSONObject(i);
                if (q != null) flushedIds.add(q.optString("id", ""));
            }
            for (int i = 0; i < current.length(); i++) {
                JSONObject cur = current.optJSONObject(i);
                if (cur != null && !flushedIds.contains(cur.optString("id", ""))) {
                    remaining.put(cur);
                }
            }
            while (remaining.length() > MAX_QUEUED_REPORTS) remaining.remove(0);
            writeReportQueue(c, remaining);
        }
    }

    private static void syncOnce(Context c) throws Exception {
        String id = Identity.leafHostId(c);

        // 1) Register this LeafHost ID (idempotent on the relay).
        try {
            JSONObject body = new JSONObject();
            body.put("leafHostId", id);
            postJson("/v1/users/register", body);
        } catch (Exception ignored) {}

        // 1b) Flush queued bug reports (remove each only on success).
        try { flushReportQueue(c); } catch (Exception ignored) {}

        // 2) Upload unsynced disclosed activity metadata, then mark synced.
        try {
            List<ActivityLog.Event> events =
                    ActivityLog.unsynced(c, MAX_ACTIVITY_BATCH);
            if (!events.isEmpty()) {
                JSONArray arr = new JSONArray();
                Set<String> ids = new HashSet<>();
                for (ActivityLog.Event e : events) {
                    arr.put(e.toJson());
                    ids.add(e.id);
                }
                JSONObject body = new JSONObject();
                body.put("leafHostId", id);
                body.put("events", arr);
                postJson("/v1/activity", body);
                ActivityLog.markSynced(c, ids);
                if (events.size() >= MAX_ACTIVITY_BATCH) scheduleSync(c);
            }
        } catch (Exception ignored) {}

        // 3) Bot list metadata (name/language/running only, never code/env).
        try {
            JSONArray bots = new JSONArray();
            for (BotStore.Bot b : BotStore.list(c)) {
                JSONObject j = new JSONObject();
                j.put("name", b.name == null ? "" : b.name);
                j.put("language", b.language == null ? "" : b.language);
                j.put("running", BotEngine.isRunning(b.id));
                bots.put(j);
            }
            JSONObject body = new JSONObject();
            body.put("leafHostId", id);
            body.put("bots", bots);
            postJson("/v1/bots", body);
        } catch (Exception ignored) {}

        // 4) Own status: apply ban state, handle a pending file review.
        JSONObject status = getJson("/v1/me/status?leafHostId="
                + URLEncoder.encode(id, "UTF-8"));
        String state = status.optString("state", Identity.STATE_ACTIVE);
        String reason = status.optString("reason", "");
        long until = parseUntil(status);
        Identity.applyStatus(c, state, reason, until);
        if (Identity.isBanned(c)) BotEngine.stopAll(c);

        JSONObject review = status.optJSONObject("pendingReview");
        if (review != null) {
            uploadReviewFiles(c, id, review.optString("reviewId", review.optString("id", "")),
                    review.optString("botName", ""));
        }
    }

    private static long parseUntil(JSONObject status) {
        Object v = status.opt("until");
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            String t = ((String) v).trim();
            try { return Long.parseLong(t); } catch (Exception ignored) {}
            try { return java.time.Instant.parse(t).toEpochMilli(); }
            catch (Exception ignored) { return 0; }
        }
        return 0;
    }

    /**
     * Upload the flagged bot's files for Owner/Moderator review, as
     * disclosed in Privacy/Terms. Env/secrets, installed packages
     * (.leafhost-packages/, node_modules/), databases and binaries are
     * always excluded; file count and sizes are capped. Each review id is
     * uploaded at most once from this device.
     */
    private static void uploadReviewFiles(Context c, String leafHostId,
                                          String reviewId, String botName) {
        if (reviewId.isEmpty() || botName.isEmpty()) return;
        if (reviewId.equals(Ui.prefs(c).getString("last_review_uploaded", ""))) return;
        BotStore.Bot target = null;
        for (BotStore.Bot b : BotStore.list(c)) {
            if (botName.equals(b.name)) { target = b; break; }
        }
        if (target == null || target.dir == null || !target.dir.isDirectory()) return;
        final File targetDir = target.dir;
        try {
            List<File> files = new ArrayList<>();
            collectReviewFiles(targetDir, targetDir, 0, files);
            Collections.sort(files, (a, b) -> relPath(targetDir, a)
                    .compareTo(relPath(targetDir, b)));
            JSONArray arr = new JSONArray();
            long total = 0;
            for (File f : files) {
                if (arr.length() >= MAX_REVIEW_FILES) break;
                long len = f.length();
                if (len > MAX_REVIEW_FILE_BYTES) continue;
                if (total + len > MAX_REVIEW_TOTAL_BYTES) continue;
                byte[] data = readFile(f);
                if (data == null) continue;
                total += data.length;
                JSONObject j = new JSONObject();
                j.put("path", relPath(targetDir, f));
                j.put("contentBase64",
                        Base64.encodeToString(data, Base64.NO_WRAP));
                arr.put(j);
            }
            JSONObject body = new JSONObject();
            body.put("leafHostId", leafHostId);
            body.put("reviewId", reviewId);
            body.put("files", arr);
            postJson("/v1/review/upload", body);
            Ui.prefs(c).edit().putString("last_review_uploaded", reviewId).apply();
            ActivityLog.record(c, "review_files_uploaded", target.id,
                    target.name + " (" + arr.length() + " files)");
        } catch (Exception ignored) {
            // Best-effort: retried on the next sync while still pending.
        }
    }

    private static void collectReviewFiles(File root, File dir, int depth,
                                           List<File> out) {
        if (depth > 8) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            String name = f.getName();
            if (f.isDirectory()) {
                if (isExcludedDir(name)) continue;
                collectReviewFiles(root, f, depth + 1, out);
            } else if (f.isFile() && !isExcludedFile(name) && insideRoot(root, f)) {
                out.add(f);
            }
        }
    }

    private static boolean insideRoot(File root, File f) {
        try {
            String rp = root.getCanonicalPath();
            return f.getCanonicalPath().startsWith(rp + File.separator);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isExcludedDir(String name) {
        String n = name.toLowerCase(Locale.US);
        return n.equals("node_modules") || n.equals(".leafhost-packages")
                || n.equals("__pycache__") || n.equals(".git");
    }

    private static boolean isExcludedFile(String name) {
        String n = name.toLowerCase(Locale.US);
        if (n.equals("env.properties") || n.equals(".env")
                || n.startsWith(".env.") || n.contains("secret")
                || n.startsWith("credentials") || n.startsWith("id_rsa")
                || n.startsWith("token")) return true;
        return n.endsWith(".key") || n.endsWith(".pem") || n.endsWith(".p12")
                || n.endsWith(".keystore") || n.endsWith(".jks")
                || n.endsWith(".db") || n.endsWith(".sqlite")
                || n.endsWith(".sqlite3") || n.endsWith(".jar")
                || n.endsWith(".zip") || n.endsWith(".pyc")
                || n.endsWith(".so") || n.endsWith(".node");
    }

    private static String relPath(File root, File f) {
        String rp = root.getAbsolutePath();
        String fp = f.getAbsolutePath();
        String rel = fp.startsWith(rp) ? fp.substring(rp.length()) : f.getName();
        if (rel.startsWith(File.separator)) rel = rel.substring(1);
        return rel.replace(File.separatorChar, '/');
    }

    private static byte[] readFile(File f) {
        try (InputStream in = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > MAX_REVIEW_FILE_BYTES) return null;
            }
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------- HTTP ---

    private static String baseUrl() {
        String u = Identity.RELAY_URL == null ? "" : Identity.RELAY_URL.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    private static JSONObject postJson(String path, JSONObject body) throws Exception {
        HttpURLConnection conn = open(path);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(data.length);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(data);
        }
        return readResponse(conn);
    }

    private static JSONObject getJson(String path) throws Exception {
        HttpURLConnection conn = open(path);
        conn.setRequestMethod("GET");
        return readResponse(conn);
    }

    private static HttpURLConnection open(String path) throws Exception {
        HttpURLConnection conn =
                (HttpURLConnection) new URL(baseUrl() + path).openConnection();
        conn.setConnectTimeout(TIMEOUT_MS);
        conn.setReadTimeout(TIMEOUT_MS);
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("User-Agent", "LeafHost/0.4.5");
        return conn;
    }

    private static JSONObject readResponse(HttpURLConnection conn) throws Exception {
        int code = conn.getResponseCode();
        InputStream in = code >= 200 && code < 300
                ? conn.getInputStream() : conn.getErrorStream();
        String text = "";
        if (in != null) {
            try (InputStream body = in;
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = body.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    if (out.size() > MAX_RESPONSE_BYTES) break;
                }
                text = new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        }
        conn.disconnect();
        if (code < 200 || code >= 300) {
            throw new IOException("Relay HTTP " + code);
        }
        text = text.trim();
        return text.isEmpty() ? new JSONObject() : new JSONObject(text);
    }
}
