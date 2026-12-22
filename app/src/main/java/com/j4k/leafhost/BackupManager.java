package com.j4k.leafhost;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Backups (V0.6.0), two clearly separate routes:
 *
 * 1. Automatic backup folder (SAF): bots are backed up as
 *    leafhost-backup.zip into a user-chosen folder (persisted SAF tree
 *    URI, e.g. Documents/LeafHost). Uninstalling LeafHost does NOT
 *    delete that folder; reinstalling offers restore. A factory reset
 *    / wiping shared storage DOES delete it.
 * 2. One-tap Export / Share backup: a per-bot or all-bots zip with a
 *    leafhost-backup-manifest.json, written to Downloads/LeafHost via
 *    MediaStore and offered through the Android share sheet. Sharing
 *    to Drive/Telegram/etc. is the cloud route; LeafHost never uploads
 *    bot code or env secrets to its relay for backup.
 *
 * Backup contents: bot code + bot.json + requirements.txt/package.json
 * + data.db. Env secrets are EXCLUDED unless the user explicitly turns
 * the toggle on (default off, with a warning). Installed packages
 * (node_modules, .leafhost-packages, libs), logs, .bak files (may hold
 * a migrated secret), health counters and runtime markers are always
 * excluded; packages reinstall from their manifests after restore.
 * Import recognizes the manifest and restores, instead of treating a
 * backup as a plain project zip.
 */
public final class BackupManager {
    private BackupManager() {}

    public static final String BACKUP_NAME = "leafhost-backup.zip";
    public static final String MANIFEST_NAME = "leafhost-backup-manifest.json";
    public static final String LEGACY_MANIFEST_NAME = "leafhost-backup.json";
    public static final int FORMAT_VERSION = 1;
    private static final Handler HANDLER = new Handler(Looper.getMainLooper());
    private static Runnable pendingAuto;

    public static String appVersion(Context c) {
        try {
            String v = c.getPackageManager()
                    .getPackageInfo(c.getPackageName(), 0).versionName;
            return v == null ? "" : v;
        } catch (Exception e) {
            return "";
        }
    }

    public static Uri treeUri(Context c) {
        String s = Ui.prefs(c).getString("backup_tree_uri", "");
        return s == null || s.isEmpty() ? null : Uri.parse(s);
    }

    public static boolean includeEnv(Context c) {
        return Ui.prefs(c).getBoolean("backup_include_env", false);
    }

    public static boolean autoBackupEnabled(Context c) {
        return Ui.prefs(c).getBoolean("backup_auto", true);
    }

    /** Debounced auto-backup after bot changes (no-op without a folder). */
    public static void scheduleAutoBackup(Context c) {
        if (treeUri(c) == null || !autoBackupEnabled(c)) return;
        Context app = c.getApplicationContext();
        if (pendingAuto != null) HANDLER.removeCallbacks(pendingAuto);
        pendingAuto = () -> new Thread(() -> {
            try {
                backupNow(app);
                ActivityLog.record(app, "backup_auto", "", BACKUP_NAME);
            } catch (Exception e) {
                ActivityLog.record(app, "backup_failed", "", String.valueOf(e.getMessage()));
            }
        }, "leafhost-backup").start();
        HANDLER.postDelayed(pendingAuto, 4000);
    }

    // ---- manifest ---------------------------------------------------------

    private static JSONObject baseManifest(Context c, String kind,
                                           boolean env) throws Exception {
        JSONObject meta = new JSONObject();
        meta.put("app", "LeafHost");
        meta.put("kind", kind); // bot-backup / all-bots-backup
        meta.put("formatVersion", FORMAT_VERSION);
        meta.put("leafHostVersion", appVersion(c));
        meta.put("version", appVersion(c)); // legacy key
        meta.put("createdAt", System.currentTimeMillis());
        meta.put("createdAtText", new SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
        meta.put("includeEnv", env);
        meta.put("includesDatabase", true);
        meta.put("excludes", "installed packages, logs, .bak files");
        return meta;
    }

    private static JSONObject botMeta(BotStore.Bot b) throws Exception {
        JSONObject j = new JSONObject();
        j.put("id", b.id);
        j.put("name", b.name);
        j.put("platform", b.platform);
        j.put("language", b.language);
        j.put("template", b.template);
        j.put("entry", b.entry == null ? "" : b.entry);
        j.put("createdAt", b.createdAt);
        return j;
    }

    private static void writeManifest(ZipOutputStream zip, JSONObject meta)
            throws Exception {
        byte[] data = meta.toString(2).getBytes(StandardCharsets.UTF_8);
        zip.putNextEntry(new ZipEntry(MANIFEST_NAME));
        zip.write(data);
        zip.closeEntry();
        // Legacy name too, so older LeafHost versions still recognize it.
        zip.putNextEntry(new ZipEntry(LEGACY_MANIFEST_NAME));
        zip.write(data);
        zip.closeEntry();
    }

    // ---- building backup zips ----------------------------------------------

    /** All bots, for the automatic SAF backup folder. */
    public static byte[] buildBackupZip(Context c) throws Exception {
        return buildAllBotsBackupZip(c, includeEnv(c));
    }

    /** All bots in one zip: manifest + bots/<id>/... */
    public static byte[] buildAllBotsBackupZip(Context c, boolean env)
            throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ZipOutputStream zip = new ZipOutputStream(bos);
        JSONObject meta = baseManifest(c, "all-bots-backup", env);
        meta.put("leafHostId", Identity.leafHostId(c));
        JSONArray bots = new JSONArray();
        for (BotStore.Bot b : BotStore.list(c)) bots.put(botMeta(b));
        meta.put("bots", bots);
        writeManifest(zip, meta);
        for (BotStore.Bot b : BotStore.list(c)) {
            DbManager.checkpoint(b.dbFile());
            zipBot(zip, b.dir, "bots/" + b.id + "/", env, true);
        }
        zip.close();
        return bos.toByteArray();
    }

    /** One bot in one zip: manifest + project files at the root. */
    public static byte[] buildBotBackupZip(Context c, BotStore.Bot bot,
                                           boolean env) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ZipOutputStream zip = new ZipOutputStream(bos);
        JSONObject meta = baseManifest(c, "bot-backup", env);
        meta.put("bot", botMeta(bot));
        writeManifest(zip, meta);
        DbManager.checkpoint(bot.dbFile());
        zipBot(zip, bot.dir, "", env, true);
        zip.close();
        return bos.toByteArray();
    }

    public static String botBackupFileName(BotStore.Bot bot) {
        String safe = bot.name.replaceAll("[^A-Za-z0-9_-]", "_");
        if (safe.isEmpty()) safe = "bot";
        return "leafhost-" + safe + "-backup-"
                + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US)
                        .format(new Date()) + ".zip";
    }

    public static String allBotsBackupFileName() {
        return "leafhost-all-bots-backup-"
                + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US)
                        .format(new Date()) + ".zip";
    }

    /** Excluded from every backup/export, whatever the toggles say. */
    static boolean isExcludedFromBackup(String name, boolean includeEnv,
                                        boolean includeDb) {
        String n = name.toLowerCase(Locale.US);
        if (n.equals("logs.txt") || n.equals("logs.1.txt")
                || n.equals(".stop") || n.equals(".restart")
                || n.equals(HealthMonitor.HEALTH_FILE)) return true;
        // .bak files may contain a migrated hardcoded secret.
        if (n.endsWith(".bak")) return true;
        if (!includeEnv && (n.equals("env.properties")
                || n.equals(".env"))) return true;
        if (n.equals("data.db-journal") || n.equals("data.db-wal")
                || n.equals("data.db-shm")) return true;
        if (!includeDb && n.equals("data.db")) return true;
        return false;
    }

    private static void zipBot(ZipOutputStream zip, File dir, String prefix,
                               boolean env, boolean includeDb)
            throws Exception {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            String name = k.getName();
            if (k.isDirectory()) {
                if (BotStore.isSkippedDir(name) || name.equals("libs")) {
                    continue;
                }
                zipBot(zip, k, prefix + name + "/", env, includeDb);
            } else {
                if (isExcludedFromBackup(name, env, includeDb)) continue;
                // The manifest at the zip root is ours; a stale copy
                // inside a bot folder must not duplicate the entry.
                if (prefix.isEmpty() && (name.equals(MANIFEST_NAME)
                        || name.equals(LEGACY_MANIFEST_NAME))) continue;
                zip.putNextEntry(new ZipEntry(prefix + name));
                FileInputStream in = new FileInputStream(k);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) zip.write(buf, 0, n);
                in.close();
                zip.closeEntry();
            }
        }
    }

    // ---- one-tap export to Downloads/LeafHost -------------------------------

    public static final class ExportResult {
        public Uri uri;
        /** Human-readable location, e.g. Downloads/LeafHost/name.zip. */
        public String location = "";
        /** True when the uri can go through the share sheet. */
        public boolean shareable;
    }

    /**
     * Write a backup zip to Downloads/LeafHost. Android 10+ uses
     * MediaStore (no storage permission, shareable content uri).
     * Android 9 and below has no MediaStore Downloads collection and
     * LeafHost holds no storage permission, so the file goes to the
     * app Downloads folder and cannot be shared directly; the result
     * says so honestly through shareable=false and the location.
     */
    public static ExportResult exportToDownloads(Context c, byte[] data,
                                                 String fileName)
            throws Exception {
        ExportResult result = new ExportResult();
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
            values.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/LeafHost");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = c.getContentResolver().insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                throw new Exception("Could not create file in Downloads.");
            }
            try {
                OutputStream out = c.getContentResolver()
                        .openOutputStream(uri);
                if (out == null) {
                    throw new Exception("Could not open Downloads file.");
                }
                out.write(data);
                out.close();
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                c.getContentResolver().update(uri, done, null, null);
            } catch (Exception e) {
                try { c.getContentResolver().delete(uri, null, null); }
                catch (Exception ignored) {}
                throw e;
            }
            result.uri = uri;
            result.location = "Downloads/LeafHost/" + fileName;
            result.shareable = true;
            return result;
        }
        File dir = new File(c.getExternalFilesDir(
                Environment.DIRECTORY_DOWNLOADS), "LeafHost");
        if (!dir.exists()) dir.mkdirs();
        File out = new File(dir, fileName);
        FileOutputStream fos = new FileOutputStream(out);
        fos.write(data);
        fos.close();
        result.uri = Uri.fromFile(out);
        result.location = out.getAbsolutePath();
        result.shareable = false;
        return result;
    }

    // ---- automatic SAF backup ----------------------------------------------

    /** Write/overwrite leafhost-backup.zip inside the chosen SAF folder. */
    public static void backupNow(Context c) throws Exception {
        Uri tree = treeUri(c);
        if (tree == null) throw new Exception("Choose a backup folder first (Settings > Backup).");
        byte[] data = buildBackupZip(c);
        Uri doc = findChild(c, tree, BACKUP_NAME);
        if (doc == null) {
            String treeDocId = DocumentsContract.getTreeDocumentId(tree);
            Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, treeDocId);
            doc = DocumentsContract.createDocument(c.getContentResolver(), parent,
                    "application/zip", BACKUP_NAME);
            if (doc == null) throw new Exception("Could not create backup file in chosen folder.");
        }
        OutputStream out = c.getContentResolver().openOutputStream(doc, "wt");
        if (out == null) throw new Exception("Could not open backup file for writing.");
        out.write(data);
        out.close();
        Ui.prefs(c).edit().putLong("backup_last_at", System.currentTimeMillis()).apply();
    }

    public static boolean backupExists(Context c) {
        try {
            Uri tree = treeUri(c);
            return tree != null && findChild(c, tree, BACKUP_NAME) != null;
        } catch (Exception e) {
            return false;
        }
    }

    /** Restore bots from the backup zip. Returns number of bots restored. */
    public static int restoreNow(Context c) throws Exception {
        Uri tree = treeUri(c);
        if (tree == null) throw new Exception("Choose the backup folder first.");
        Uri doc = findChild(c, tree, BACKUP_NAME);
        if (doc == null) throw new Exception("No " + BACKUP_NAME + " in the chosen folder.");
        InputStream in = c.getContentResolver().openInputStream(doc);
        if (in == null) throw new Exception("Could not open backup file.");
        byte[] data = BotStore.readAll(in, 256 * 1024 * 1024);
        in.close();
        return restoreFromZip(c, data);
    }

    // ---- recognizing + restoring backups ------------------------------------

    /**
     * The LeafHost backup manifest inside a zip, or null when the zip
     * is not a LeafHost backup. Also recognizes legacy all-bots zips
     * (leafhost-backup.json / bots/<id>/ layout) from before manifests
     * carried a kind.
     */
    public static JSONObject readManifest(byte[] data) {
        try {
            ZipInputStream zip = new ZipInputStream(
                    new ByteArrayInputStream(data));
            ZipEntry entry;
            boolean hasBotsLayout = false;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/');
                if (name.equals(MANIFEST_NAME)
                        || name.equals(LEGACY_MANIFEST_NAME)) {
                    byte[] raw = BotStore.readAll(zip, 1024 * 1024);
                    JSONObject meta = new JSONObject(
                            new String(raw, StandardCharsets.UTF_8));
                    if ("LeafHost".equals(meta.optString("app"))) {
                        if (!meta.has("kind")) {
                            meta.put("kind", "all-bots-backup");
                        }
                        zip.close();
                        return meta;
                    }
                }
                if (name.startsWith("bots/") && name.endsWith("/bot.json")) {
                    hasBotsLayout = true;
                }
            }
            zip.close();
            if (hasBotsLayout) {
                JSONObject meta = new JSONObject();
                meta.put("app", "LeafHost");
                meta.put("kind", "all-bots-backup");
                meta.put("legacy", true);
                return meta;
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static boolean isLeafHostBackup(byte[] data) {
        return readManifest(data) != null;
    }

    /**
     * Restore a LeafHost backup zip (all-bots or single-bot). Bots keep
     * their original ID, overwriting a bot with the same ID; a
     * single-bot backup whose ID is taken by a different bot still
     * restores over it only through this explicit restore path, never
     * silently on plain import. Returns bots restored.
     */
    public static int restoreFromZip(Context c, byte[] data) throws Exception {
        JSONObject manifest = readManifest(data);
        String kind = manifest == null ? "all-bots-backup"
                : manifest.optString("kind", "all-bots-backup");
        ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(data));
        ZipEntry entry;
        int bots = 0;
        java.util.Set<String> seen = new java.util.HashSet<>();
        String singleId = null;
        if ("bot-backup".equals(kind) && manifest != null) {
            JSONObject bot = manifest.optJSONObject("bot");
            if (bot != null) singleId = safeBotId(bot.optString("id", ""));
            if (singleId == null) {
                singleId = "bot-" + java.util.UUID.randomUUID()
                        .toString().substring(0, 8);
            }
        }
        while ((entry = zip.getNextEntry()) != null) {
            String name = entry.getName().replace('\\', '/');
            if (entry.isDirectory() || name.contains("..")
                    || name.startsWith("/")) continue;
            if (name.equals(MANIFEST_NAME)
                    || name.equals(LEGACY_MANIFEST_NAME)) continue;
            String botId;
            String fileRel;
            if (singleId != null) {
                botId = singleId;
                fileRel = name;
            } else {
                if (!name.startsWith("bots/")) continue;
                String rel = name.substring(5);
                int slash = rel.indexOf('/');
                if (slash <= 0) continue;
                botId = safeBotId(rel.substring(0, slash));
                if (botId == null) continue;
                fileRel = rel.substring(slash + 1);
            }
            if (fileRel.isEmpty()) continue;
            String base = fileRel.substring(fileRel.lastIndexOf('/') + 1);
            // Never restore packages, logs, .bak or health counters,
            // even from a hand-crafted backup zip.
            if (isExcludedFromBackup(base, true, true)) continue;
            boolean skipped = false;
            for (String part : fileRel.split("/")) {
                if (BotStore.isSkippedDir(part) || part.equals("libs")) {
                    skipped = true;
                    break;
                }
            }
            if (skipped) continue;
            File dir = new File(BotStore.botsRoot(c), botId);
            if (!seen.contains(botId)) {
                // First file for this bot: clear the old project so
                // stale files do not survive a restore. Env secrets
                // are preserved here; backup env entries (only present
                // when the user included them) overwrite them below.
                wipeBotDir(dir);
            }
            File out = new File(dir, fileRel);
            String root = dir.getCanonicalPath();
            if (!out.getCanonicalPath().startsWith(root + File.separator)) {
                continue;
            }
            File parent = out.getParentFile();
            if (parent != null) parent.mkdirs();
            FileOutputStream fos = new FileOutputStream(out);
            byte[] buf = new byte[8192];
            int n;
            long total = 0;
            while ((n = zip.read(buf)) > 0) {
                total += n;
                if (total > 128L * 1024 * 1024) {
                    fos.close();
                    throw new Exception("Backup entry too large");
                }
                fos.write(buf, 0, n);
            }
            fos.close();
            if (seen.add(botId)) bots++;
        }
        zip.close();
        // A single-bot backup always carries bot.json; rebuild it from
        // the manifest if a hand-made zip omitted it.
        if (singleId != null && bots > 0) {
            File dir = new File(BotStore.botsRoot(c), singleId);
            if (!new File(dir, "bot.json").isFile() && manifest != null) {
                JSONObject bot = manifest.optJSONObject("bot");
                if (bot != null) {
                    JSONObject j = new JSONObject();
                    j.put("name", bot.optString("name", "Restored Bot"));
                    j.put("platform", bot.optString("platform", "Custom"));
                    j.put("template", bot.optString("template", "imported"));
                    j.put("language", bot.optString("language", "python"));
                    j.put("entry", bot.optString("entry", ""));
                    j.put("createdAt", bot.optLong("createdAt",
                            System.currentTimeMillis()));
                    BotStore.writeText(new File(dir, "bot.json"),
                            j.toString(2));
                }
            }
        }
        for (BotStore.Bot b : BotStore.list(c)) {
            BotStore.ensureDb(b.dir);
            HealthMonitor.invalidate(b.id);
        }
        ActivityLog.record(c, "backup_restored", "", bots + " bots");
        return bots;
    }

    private static void wipeBotDir(File dir) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isFile() && (k.getName().equals("env.properties")
                    || k.getName().equals(".env"))) continue;
            deleteRec(k);
        }
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRec(k);
        f.delete();
    }

    private static String safeBotId(String id) {
        if (id == null || id.isEmpty() || id.length() > 64) return null;
        for (int i = 0; i < id.length(); i++) {
            char ch = id.charAt(i);
            if (!Character.isLetterOrDigit(ch) && ch != '-' && ch != '_') {
                return null;
            }
        }
        return id;
    }

    private static Uri findChild(Context c, Uri tree, String displayName) throws Exception {
        String treeDocId = DocumentsContract.getTreeDocumentId(tree);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeDocId);
        Cursor cursor = c.getContentResolver().query(children,
                new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                null, null, null);
        if (cursor == null) return null;
        try {
            while (cursor.moveToNext()) {
                if (displayName.equals(cursor.getString(1))) {
                    return DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0));
                }
            }
        } finally {
            cursor.close();
        }
        return null;
    }
}
