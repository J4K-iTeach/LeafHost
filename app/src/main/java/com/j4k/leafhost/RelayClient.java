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
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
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
 * V0.4.7 command queue + live logs (disclosed in Privacy/Terms): the
 * Owner/Moderators may queue moderation commands for this device
 * (request_directory, view_file, stop_bot, start_bot, restart_bot,
 * request_logs; edit_file is Owner-only on the relay). This client
 * polls GET /v1/device/commands on launch/sync and on every 60s
 * heartbeat, executes each command locally, and POSTs the result to
 * /v1/device/commands/:id/complete. Env/secrets, installed packages
 * and databases are always excluded from directory trees and file
 * view/edit, file content and logs are token-masked before upload,
 * and a remote edit keeps a .bak backup and writes an activity-log
 * entry. While a bot runs, its masked log tail (max 100 lines) is
 * uploaded to POST /v1/logs on each heartbeat so moderators can
 * follow live logs. No command can read env/secrets or run shell.
 *
 * Webhook tunnel (V0.6.0, see WebhookManager): while any bot webhook
 * is enabled, WebhookManager long-polls the relay for queued payloads
 * and delivers them to the bot's local HTTP endpoint. This client only
 * nudges WebhookManager.ensurePolling() on launch, service-alive and
 * heartbeat; the secret hash registration and delivery live there.
 *
 * Identity.RELAY_URL points at the deployed relay by default (V0.4.6).
 * On every main-process launch the app registers its LeafHost ID and
 * syncs existing unsynced activity + queued bug reports, then sends a
 * silent heartbeat every 60s while the app process and/or the
 * RuntimeService foreground service is alive, so the Admin panel shows
 * the user online with a running-bot count. Sync/heartbeat run on
 * background threads, best-effort: failures back off and never spam logs.
 * If RELAY_URL were empty/non-https every call would be an offline no-op.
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
    // Command queue + live logs (V0.4.7) caps. The relay enforces the
    // same limits server-side; these keep uploads small on mobile data.
    static final int MAX_TREE_ENTRIES = 500;
    static final long MAX_COMMAND_FILE_BYTES = 256 * 1024;
    static final int MAX_COMMAND_LOG_LINES = 200;
    static final int MAX_HEARTBEAT_LOG_LINES = 100;
    private static final Object REPORT_LOCK = new Object();

    public static final String APP_VERSION = "0.6.0";
    private static final long HEARTBEAT_MS = 60_000L;
    private static final long HEARTBEAT_MAX_BACKOFF_MS = 5 * 60_000L;

    private static final Handler HANDLER = new Handler(Looper.getMainLooper());
    private static final Object LOCK = new Object();
    private static boolean running;
    private static long syncStartedAt;
    private static boolean pendingAgain;
    private static Runnable pendingCallback;
    private static Runnable debounceRunnable;

    // Heartbeat keep-alive sources: the app process (LeafApp/MainActivity)
    // and the RuntimeService foreground service. One deduped scheduler
    // serves both, so swipe-close (service alive, UI gone) and normal use
    // (UI alive, no bots/service) both keep the user online exactly once.
    private static Context heartbeatCtx;
    private static boolean appAlive;
    private static boolean serviceAlive;
    private static boolean heartbeatScheduled;
    private static boolean heartbeatInFlight;
    private static long heartbeatDelayMs = HEARTBEAT_MS;

    public static boolean configured() {
        return Identity.relayConfigured();
    }

    /**
     * Main-process launch (LeafApp): register this LeafHost ID, sync
     * existing unsynced activity + queued bug reports + bot list + own
     * status, and start the heartbeat scheduler. All deduped, so the
     * MainActivity/RuntimeService calls that follow are no-ops.
     */
    public static void onAppLaunch(Context c) {
        if (c == null || !configured() || inNodeProcess(c)) return;
        synchronized (LOCK) { appAlive = true; }
        startHeartbeat(c);
        WebhookManager.ensurePolling(c);
        SiteManager.ensurePolling(c);
        syncNow(c, null);
    }

    /** RuntimeService foreground alive: keep heartbeating after swipe-close. */
    public static void onServiceAlive(Context c) {
        if (c == null || !configured() || inNodeProcess(c)) return;
        synchronized (LOCK) { serviceAlive = true; }
        startHeartbeat(c);
        WebhookManager.ensurePolling(c);
        SiteManager.ensurePolling(c);
    }

    /** Service gone: heartbeat continues only while the app process lives. */
    public static void onServiceDestroyed() {
        synchronized (LOCK) { serviceAlive = false; }
        maybeStopHeartbeat();
    }

    /** Start the single heartbeat scheduler if it is not already running. */
    public static void startHeartbeat(Context c) {
        if (c == null || !configured() || inNodeProcess(c)) return;
        synchronized (LOCK) {
            heartbeatCtx = c.getApplicationContext();
            if (heartbeatScheduled || heartbeatInFlight) return;
            heartbeatScheduled = true;
        }
        // First heartbeat shortly after launch (registration sync runs
        // alongside it; the small delay lets resume claim starting bots
        // so runningBots is accurate); then one POST every 60s.
        HANDLER.postDelayed(HEARTBEAT_TICK, 5000L);
    }

    private static void maybeStopHeartbeat() {
        synchronized (LOCK) {
            if (appAlive || serviceAlive) return;
            heartbeatScheduled = false;
        }
        HANDLER.removeCallbacks(HEARTBEAT_TICK);
    }

    private static final Runnable HEARTBEAT_TICK = new Runnable() {
        @Override public void run() {
            final Context app;
            synchronized (LOCK) {
                heartbeatScheduled = false;
                if ((!appAlive && !serviceAlive) || heartbeatCtx == null
                        || !configured()) return;
                if (heartbeatInFlight) {
                    // Previous POST still running: check again in 60s
                    // instead of stacking a second heartbeat.
                    heartbeatScheduled = true;
                    HANDLER.postDelayed(this, HEARTBEAT_MS);
                    return;
                }
                heartbeatInFlight = true;
                app = heartbeatCtx;
            }
            new Thread(() -> {
                boolean ok = false;
                try {
                    JSONObject body = new JSONObject();
                    body.put("leafhostId", Identity.leafHostId(app));
                    body.put("runningBots", BotEngine.runningCount());
                    body.put("appVersion", APP_VERSION);
                    body.put("platform", "android");
                    postJson("/v1/users/heartbeat", body);
                    ok = true;
                    // Relay reachable: execute any queued moderation
                    // commands, then push masked live-log tails for
                    // running bots. Both best-effort, never throw.
                    try { pollCommands(app); } catch (Exception ignored) {}
                    try { uploadLiveLogs(app); } catch (Exception ignored) {}
                    // Restart webhook long-poll if it exited (e.g. all
                    // webhooks were disabled, then one was re-enabled
                    // while the UI was gone). No-op while polling.
                    try { WebhookManager.ensurePolling(app); }
                    catch (Exception ignored) {}
                    try { SiteManager.ensurePolling(app); }
                    catch (Exception ignored) {}
                } catch (Exception ignored) {
                    // Silent: no log spam for a dead relay / no internet.
                }
                long delay;
                synchronized (LOCK) {
                    heartbeatInFlight = false;
                    heartbeatDelayMs = ok ? HEARTBEAT_MS
                            : Math.min(HEARTBEAT_MAX_BACKOFF_MS,
                                    Math.max(HEARTBEAT_MS, heartbeatDelayMs * 2));
                    delay = heartbeatDelayMs;
                    if ((appAlive || serviceAlive) && !heartbeatScheduled) {
                        heartbeatScheduled = true;
                        HANDLER.postDelayed(HEARTBEAT_TICK, delay);
                    }
                }
            }, "leafhost-heartbeat").start();
        }
    };

    /** Immediate background sync (app start). Callback runs on the sync
     *  thread after a completed sync attempt; may be null. A second call
     *  while the launch sync is still running only attaches its callback
     *  (LeafApp + MainActivity must not sync twice back-to-back). */
    public static void syncNow(Context c, Runnable afterSync) {
        if (c == null || !configured() || inNodeProcess(c)) return;
        start(c.getApplicationContext(), afterSync, false);
    }

    /** Debounced background sync after activity events. */
    public static void scheduleSync(Context c) {
        if (c == null || !configured() || inNodeProcess(c)) return;
        final Context app = c.getApplicationContext();
        synchronized (LOCK) {
            // Remove only our own debounce runnable: wiping every handler
            // callback would also kill the heartbeat scheduler.
            if (debounceRunnable != null) {
                HANDLER.removeCallbacks(debounceRunnable);
            }
            debounceRunnable = () -> start(app, null, true);
            HANDLER.postDelayed(debounceRunnable, DEBOUNCE_MS);
        }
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

    private static void start(Context app, Runnable afterSync,
                              boolean forceAgain) {
        synchronized (LOCK) {
            if (running) {
                // Activity events during a sync need one more pass; a
                // duplicate launch syncNow within 20s does not.
                if (forceAgain
                        || System.currentTimeMillis() - syncStartedAt > 20_000L) {
                    pendingAgain = true;
                }
                if (afterSync != null) pendingCallback = afterSync;
                return;
            }
            running = true;
            syncStartedAt = System.currentTimeMillis();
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

        // 3) Bot list metadata (id/name/platform/language/running only,
        // never code/env). The id lets Admin queue commands per bot.
        try {
            JSONArray bots = new JSONArray();
            for (BotStore.Bot b : BotStore.list(c)) {
                JSONObject j = new JSONObject();
                j.put("id", b.id == null ? "" : b.id);
                j.put("name", b.name == null ? "" : b.name);
                j.put("platform", b.platform == null ? "" : b.platform);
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

        // 5) Moderation command queue: poll + execute on launch/sync
        // (the 60s heartbeat polls too). Best-effort.
        try { pollCommands(c); } catch (Exception ignored) {}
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
                || n.equals("__pycache__") || n.equals(".git")
                || n.equals(".leafhost-build") || n.equals(".dex-opt")
                || n.equals(".venv") || n.equals("venv")
                || n.equals(".idea") || n.equals("libs");
    }

    private static boolean isExcludedFile(String name) {
        String n = name.toLowerCase(Locale.US);
        if (n.equals("env.properties") || n.equals(".env")
                || n.startsWith(".env.") || n.endsWith(".env")
                || n.contains("secret") || n.contains("password")
                || n.contains("credential") || n.startsWith("id_rsa")
                || n.startsWith("id_ed25519") || n.startsWith("id_ecdsa")
                || n.contains("token") || n.equals(".npmrc")
                || n.equals(".pypirc")
                || (n.startsWith("service-account") && n.endsWith(".json"))
                || n.equals(".stop") || n.equals(".restart")) return true;
        return n.endsWith(".key") || n.endsWith(".pem") || n.endsWith(".p12")
                || n.endsWith(".pfx") || n.endsWith(".keystore")
                || n.endsWith(".jks")
                || n.endsWith(".db") || n.endsWith(".sqlite")
                || n.endsWith(".sqlite3") || n.endsWith(".db-journal")
                || n.endsWith(".db-wal") || n.endsWith(".db-shm")
                || n.endsWith(".jar")
                || n.endsWith(".zip") || n.endsWith(".pyc")
                || n.endsWith(".bak")
                || n.endsWith(".so") || n.endsWith(".node");
    }

    /** True when any path segment is an excluded dir or the file itself
     *  is an excluded (env/secret/package/database/binary) file. */
    private static boolean isExcludedPath(String rel) {
        if (rel == null) return true;
        String[] parts = rel.replace('\\', '/').split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if (isExcludedDir(parts[i])) return true;
        }
        return parts.length == 0 || isExcludedFile(parts[parts.length - 1]);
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

    // ------------------------------------------ command queue + live logs

    /**
     * Poll GET /v1/device/commands?leafhostId= and execute each queued
     * moderation command, POSTing its result to
     * /v1/device/commands/:id/complete. Called on launch/sync and on
     * every heartbeat. One failing command never blocks the rest; a
     * command whose completion POST fails is redelivered by the relay
     * after its lease expires.
     */
    private static void pollCommands(Context c) throws Exception {
        String id = Identity.leafHostId(c);
        JSONObject resp = getJson("/v1/device/commands?leafhostId="
                + URLEncoder.encode(id, "UTF-8"));
        JSONArray commands = resp.optJSONArray("commands");
        if (commands == null) return;
        for (int i = 0; i < commands.length(); i++) {
            JSONObject cmd = commands.optJSONObject(i);
            if (cmd == null) continue;
            String cmdId = cmd.optString("id", "");
            if (cmdId.isEmpty()) continue;
            JSONObject complete;
            try {
                complete = executeCommand(c, cmd);
            } catch (Exception e) {
                complete = failedResult("Command failed: "
                        + String.valueOf(e.getMessage()));
            }
            try {
                complete.put("leafhostId", id);
                postJson("/v1/device/commands/"
                        + URLEncoder.encode(cmdId, "UTF-8") + "/complete",
                        complete);
            } catch (Exception ignored) {
                // Relay redelivers after the lease; edit_file keeps a
                // .bak, so a repeated apply is recoverable.
            }
        }
    }

    private static JSONObject failedResult(String error) throws Exception {
        JSONObject body = new JSONObject();
        body.put("status", "failed");
        body.put("error", LogStore.mask(error == null ? "failed" : error));
        return body;
    }

    private static JSONObject okResult(String result) throws Exception {
        JSONObject body = new JSONObject();
        body.put("status", "completed");
        body.put("result", result == null ? "" : result);
        return body;
    }

    /** Resolve a command's botId: exact bot id first, then bot name. */
    private static BotStore.Bot findBot(Context c, String botId) {
        if (botId == null || botId.isEmpty()) return null;
        BotStore.Bot byName = null;
        for (BotStore.Bot b : BotStore.list(c)) {
            if (botId.equals(b.id)) return b;
            if (byName == null && botId.equalsIgnoreCase(
                    b.name == null ? "" : b.name)) byName = b;
        }
        return byName;
    }

    private static JSONObject executeCommand(Context c, JSONObject cmd)
            throws Exception {
        String type = cmd.optString("type", "");
        String botId = cmd.optString("botId", "");
        String path = cmd.isNull("path") ? "" : cmd.optString("path", "");
        BotStore.Bot bot = findBot(c, botId);
        if (bot == null || bot.dir == null || !bot.dir.isDirectory()) {
            return failedResult("Bot not found on this device: " + botId);
        }
        switch (type) {
            case "request_directory": {
                File root = bot.dir;
                String rel = path == null ? "" : path.trim();
                if (!rel.isEmpty()) {
                    if (isExcludedPath(rel)) {
                        return failedResult("Path is excluded (env/secrets, "
                                + "packages and databases are never listed): "
                                + rel);
                    }
                    root = BotStore.safeResolve(bot, rel);
                    if (root == null || !root.isDirectory()) {
                        return failedResult("Folder not found: " + rel);
                    }
                }
                JSONArray files = new JSONArray();
                int[] count = {0};
                collectTree(bot.dir, root, 0, files, count);
                JSONObject body = okResult(count[0] + " entries in "
                        + bot.name + (rel.isEmpty() ? "" : "/" + rel)
                        + " (env/secrets, packages, databases excluded)");
                body.put("files", files);
                return body;
            }
            case "view_file": {
                File f = resolveCommandFile(bot, path);
                if (f == null) return failedResult(excludedOrUnsafe(path));
                if (!f.isFile()) return failedResult("File not found: " + path);
                if (f.length() > MAX_COMMAND_FILE_BYTES) {
                    return failedResult("File too large to view (" + f.length()
                            + " bytes, max " + MAX_COMMAND_FILE_BYTES + "): "
                            + path);
                }
                byte[] data = readFileCapped(f, MAX_COMMAND_FILE_BYTES);
                if (data == null) return failedResult("Could not read: " + path);
                if (looksBinary(data)) {
                    return failedResult("Binary file cannot be viewed: " + path);
                }
                JSONObject body = okResult(path + " (" + data.length
                        + " bytes, secrets masked)");
                body.put("content", LogStore.mask(
                        new String(data, StandardCharsets.UTF_8)));
                return body;
            }
            case "edit_file": {
                if (!cmd.has("content") || cmd.isNull("content")) {
                    return failedResult("edit_file content missing");
                }
                String content = cmd.optString("content", "");
                if (content.getBytes(StandardCharsets.UTF_8).length
                        > MAX_COMMAND_FILE_BYTES) {
                    return failedResult("Edited content too large (max "
                            + MAX_COMMAND_FILE_BYTES + " bytes)");
                }
                File f = resolveCommandFile(bot, path);
                if (f == null) return failedResult(excludedOrUnsafe(path));
                if (f.isDirectory()) {
                    return failedResult("Path is a folder: " + path);
                }
                File parent = f.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                String backupNote = "new file";
                if (f.isFile()) {
                    // Always keep the previous version as <file>.bak so
                    // a remote edit is recoverable on-device.
                    File bak = new File(parent, f.getName() + ".bak");
                    copyFile(f, bak);
                    backupNote = "backup " + path + ".bak";
                }
                File tmp = new File(parent, f.getName() + ".leafhost-tmp");
                try (OutputStream out = new FileOutputStream(tmp)) {
                    out.write(content.getBytes(StandardCharsets.UTF_8));
                }
                if (!tmp.renameTo(f)) {
                    if (f.exists()) f.delete();
                    if (!tmp.renameTo(f)) {
                        tmp.delete();
                        return failedResult("Could not write: " + path);
                    }
                }
                ActivityLog.record(c, "remote_file_edited", bot.id,
                        bot.name + " " + path + " (" + backupNote
                        + ", by LeafHost Owner)");
                LogStore.add(bot.id, "INFO", "File edited by LeafHost Owner: "
                        + path + " (" + backupNote + ")");
                boolean running = BotEngine.isRunning(bot.id);
                return okResult("Edited " + path + " (" + backupNote + ")"
                        + (running ? ". Bot is running; restart it to apply."
                                   : ""));
            }
            case "stop_bot": {
                boolean wasRunning = BotEngine.isRunning(bot.id);
                BotEngine.stop(c, bot);
                ActivityLog.record(c, "remote_bot_stop", bot.id,
                        bot.name + " (by LeafHost moderation)");
                LogStore.add(bot.id, "INFO",
                        "Bot stopped by LeafHost moderation");
                return okResult(wasRunning
                        ? "Stopped " + bot.name
                        : bot.name + " was already stopped");
            }
            case "start_bot":
            case "restart_bot": {
                if (Identity.isBanned(c)) {
                    return failedResult("This LeafHost ID is "
                            + (Identity.isPermanentBan(c)
                                ? "permanently banned" : "suspended")
                            + "; bots cannot start");
                }
                if (!bot.runtimeReady()) {
                    return failedResult(bot.languageLabel()
                            + " runtime module is not available yet");
                }
                if ("restart_bot".equals(type)) {
                    BotEngine.restart(c, bot);
                    ActivityLog.record(c, "remote_bot_restart", bot.id,
                            bot.name + " (by LeafHost moderation)");
                    LogStore.add(bot.id, "INFO",
                            "Bot restarted by LeafHost moderation");
                    return okResult("Restarting " + bot.name);
                }
                boolean already = BotEngine.isRunning(bot.id);
                boolean started = BotEngine.start(c, bot, false);
                ActivityLog.record(c, "remote_bot_start", bot.id,
                        bot.name + " (by LeafHost moderation)");
                LogStore.add(bot.id, "INFO",
                        "Bot started by LeafHost moderation");
                return okResult(already || !started
                        ? bot.name + " is already running"
                        : "Starting " + bot.name);
            }
            case "request_logs": {
                JSONArray lines = tailLogLines(bot, MAX_COMMAND_LOG_LINES);
                JSONObject body = okResult(lines.length()
                        + " log lines for " + bot.name + " (secrets masked)");
                body.put("logs", lines);
                return body;
            }
            default:
                return failedResult("Unknown command type: " + type);
        }
    }

    private static String excludedOrUnsafe(String path) {
        return "Path is excluded or unsafe (env/secrets, packages and "
                + "databases are never accessed): " + path;
    }

    /** Resolve a view/edit path inside the bot folder, or null when it
     *  escapes the folder or names an excluded env/secret/package/db file. */
    private static File resolveCommandFile(BotStore.Bot bot, String path) {
        if (path == null || path.trim().isEmpty()) return null;
        String rel = path.trim();
        if (isExcludedPath(rel)) return null;
        File f = BotStore.safeResolve(bot, rel);
        if (f == null || !insideRoot(bot.dir, f)) return null;
        return f;
    }

    private static void copyFile(File from, File to) throws Exception {
        try (InputStream in = new FileInputStream(from);
             OutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static boolean looksBinary(byte[] data) {
        int n = Math.min(data.length, 8192);
        for (int i = 0; i < n; i++) if (data[i] == 0) return true;
        return false;
    }

    /**
     * Directory tree for request_directory: flat [{path,type,size,
     * modifiedAt}] entries relative to the bot folder, folders first,
     * capped at MAX_TREE_ENTRIES. Env/secrets, installed packages,
     * databases and binaries are excluded (same rules as review upload).
     */
    private static void collectTree(File botRoot, File dir, int depth,
                                    JSONArray out, int[] count)
            throws Exception {
        if (depth > 8 || count[0] >= MAX_TREE_ENTRIES) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        Arrays.sort(kids, (a, b) -> {
            if (a.isDirectory() != b.isDirectory()) {
                return a.isDirectory() ? -1 : 1;
            }
            return a.getName().compareToIgnoreCase(b.getName());
        });
        for (File f : kids) {
            if (count[0] >= MAX_TREE_ENTRIES) return;
            String name = f.getName();
            if (f.isDirectory()) {
                if (isExcludedDir(name) || !insideRoot(botRoot, f)) continue;
                JSONObject j = new JSONObject();
                j.put("path", relPath(botRoot, f));
                j.put("type", "dir");
                j.put("size", 0);
                j.put("modifiedAt", f.lastModified());
                out.put(j);
                count[0]++;
                collectTree(botRoot, f, depth + 1, out, count);
            } else if (f.isFile() && !isExcludedFile(name)
                    && insideRoot(botRoot, f)) {
                JSONObject j = new JSONObject();
                j.put("path", relPath(botRoot, f));
                j.put("type", "file");
                j.put("size", f.length());
                j.put("modifiedAt", f.lastModified());
                out.put(j);
                count[0]++;
            }
        }
    }

    /**
     * Masked log tail for one bot, oldest first, formatted
     * "HH:mm:ss LEVEL message". Prefers the in-memory LogStore; after
     * an app restart it falls back to the bot's logs.txt tail.
     */
    private static JSONArray tailLogLines(BotStore.Bot bot, int max)
            throws Exception {
        JSONArray lines = new JSONArray();
        List<LogStore.Entry> entries = LogStore.snapshot(bot.id);
        if (!entries.isEmpty()) {
            int from = Math.max(0, entries.size() - max);
            for (int i = from; i < entries.size(); i++) {
                LogStore.Entry e = entries.get(i);
                lines.put(LogStore.mask(e.timeText() + " " + e.level + " "
                        + e.displayMessage()));
            }
            return lines;
        }
        File logFile = new File(bot.dir, "logs.txt");
        if (!logFile.isFile() || logFile.length() == 0) return lines;
        long tailBytes = Math.min(logFile.length(), 64 * 1024);
        byte[] data = new byte[(int) tailBytes];
        try (RandomAccessFile raf = new RandomAccessFile(logFile, "r")) {
            raf.seek(logFile.length() - tailBytes);
            raf.readFully(data);
        }
        String[] parts = new String(data, StandardCharsets.UTF_8).split("\n");
        int from = Math.max(0, parts.length - max);
        for (int i = from; i < parts.length; i++) {
            String line = parts[i].trim();
            if (!line.isEmpty()) lines.put(LogStore.mask(line));
        }
        return lines;
    }

    /**
     * Heartbeat live logs: upload each running bot's masked log tail
     * (max 100 lines) to POST /v1/logs. The relay overlap-merges
     * snapshots into a 500-line tail per bot, so resending the same
     * tail every 60s does not duplicate lines.
     */
    private static void uploadLiveLogs(Context c) {
        String id = Identity.leafHostId(c);
        for (BotStore.Bot bot : BotStore.list(c)) {
            if (!BotEngine.isRunning(bot.id)) continue;
            try {
                JSONArray lines = tailLogLines(bot, MAX_HEARTBEAT_LOG_LINES);
                if (lines.length() == 0) continue;
                JSONObject body = new JSONObject();
                body.put("leafhostId", id);
                body.put("botId", bot.id);
                body.put("lines", lines);
                postJson("/v1/logs", body);
            } catch (Exception ignored) {
                // Best-effort per bot; retried next heartbeat.
            }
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
        conn.setRequestProperty("User-Agent", "LeafHost/" + APP_VERSION);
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
