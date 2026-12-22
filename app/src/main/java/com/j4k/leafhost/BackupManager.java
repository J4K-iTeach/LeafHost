package com.j4k.leafhost;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Source survives uninstall: bots are backed up as leafhost-backup.zip into
 * a user-chosen folder (SAF tree URI with persisted permission, e.g.
 * Documents/LeafHost). Uninstalling LeafHost does NOT delete that folder;
 * reinstalling offers restore. A factory reset / wiping shared storage DOES
 * delete it - documented in-app and in Privacy/Terms.
 *
 * Backup contains bot code + bot.json + requirements.txt/package.json +
 * data.db. Env secrets are EXCLUDED by default; including them is an
 * explicit toggle with a warning. Installed packages (node_modules,
 * .leafhost-packages, libs) are excluded - reinstall from manifests.
 */
public final class BackupManager {
    private BackupManager() {}

    public static final String BACKUP_NAME = "leafhost-backup.zip";
    private static final Handler HANDLER = new Handler(Looper.getMainLooper());
    private static Runnable pendingAuto;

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

    public static byte[] buildBackupZip(Context c) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ZipOutputStream zip = new ZipOutputStream(bos);
        JSONObject meta = new JSONObject();
        meta.put("app", "LeafHost");
        meta.put("version", "0.3.1");
        meta.put("leafHostId", Identity.leafHostId(c));
        meta.put("createdAt", System.currentTimeMillis());
        meta.put("includeEnv", includeEnv(c));
        zip.putNextEntry(new ZipEntry("leafhost-backup.json"));
        zip.write(meta.toString(2).getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
        for (BotStore.Bot b : BotStore.list(c)) {
            zipBot(zip, b.dir, "bots/" + b.id + "/", includeEnv(c));
        }
        zip.close();
        return bos.toByteArray();
    }

    private static void zipBot(ZipOutputStream zip, File dir, String prefix, boolean env)
            throws Exception {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            String name = k.getName();
            if (k.isDirectory()) {
                if (name.equals("node_modules") || name.equals(PipInstaller.PACKAGES_DIR)
                        || name.equals("libs") || name.equals(".dex-opt")
                        || name.equals(".leafhost-build")) continue;
                zipBot(zip, k, prefix + name + "/", env);
            } else {
                if (name.equals("logs.txt") || name.equals("logs.1.txt")
                        || name.equals(".stop")) continue;
                if (name.equals("env.properties") && !env) continue;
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

    public static int restoreFromZip(Context c, byte[] data) throws Exception {
        ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(data));
        ZipEntry entry;
        int bots = 0;
        java.util.Set<String> seen = new java.util.HashSet<>();
        while ((entry = zip.getNextEntry()) != null) {
            String name = entry.getName().replace('\\', '/');
            if (!name.startsWith("bots/") || name.contains("..")) continue;
            String rel = name.substring(5);
            int slash = rel.indexOf('/');
            if (slash <= 0) continue;
            String botId = rel.substring(0, slash);
            String fileRel = rel.substring(slash + 1);
            if (fileRel.isEmpty()) continue;
            File dir = new File(BotStore.botsRoot(c), botId);
            File out = new File(dir, fileRel);
            File parent = out.getParentFile();
            if (parent != null) parent.mkdirs();
            java.io.FileOutputStream fos = new java.io.FileOutputStream(out);
            byte[] buf = new byte[8192];
            int n;
            long total = 0;
            while ((n = zip.read(buf)) > 0) {
                total += n;
                if (total > 128L * 1024 * 1024) throw new Exception("Backup entry too large");
                fos.write(buf, 0, n);
            }
            fos.close();
            if (seen.add(botId)) bots++;
        }
        zip.close();
        for (BotStore.Bot b : BotStore.list(c)) BotStore.ensureDb(b.dir);
        ActivityLog.record(c, "backup_restored", "", bots + " bots");
        return bots;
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
