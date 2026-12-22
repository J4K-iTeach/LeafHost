package com.j4k.leafhost;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Database import / export / backup for a bot project.
 *
 * Import accepts a real SQLite file (.db / .sqlite / .sqlite3, any name)
 * validated by the "SQLite format 3" header plus PRAGMA integrity_check,
 * or a .sql dump executed in one transaction. Replacing data.db always
 * auto-backs-up the previous database first (last 3 kept) and checkpoints
 * the WAL so no committed rows are lost.
 */
public final class DbManager {
    private DbManager() {}

    public static final int MAX_DB_BYTES = 100 * 1024 * 1024;
    public static final int MAX_SQL_BYTES = 20 * 1024 * 1024;
    public static final int KEEP_BACKUPS = 3;
    private static final byte[] SQLITE_HEADER =
            "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);

    public static final class TableInfo {
        public final String name;
        public final long rows;
        TableInfo(String name, long rows) { this.name = name; this.rows = rows; }
    }

    public static final class DbInfo {
        public long sizeBytes;
        public String integrity = "";
        public final List<TableInfo> tables = new ArrayList<>();
        public long totalRows() {
            long n = 0;
            for (TableInfo t : tables) if (t.rows > 0) n += t.rows;
            return n;
        }
        public String summary(String fileName) {
            StringBuilder sb = new StringBuilder();
            sb.append(fileName).append(" · ")
                    .append(BotStore.humanSize(sizeBytes)).append('\n');
            sb.append("Integrity check: ").append(integrity).append('\n');
            if (tables.isEmpty()) {
                sb.append("Tables: none");
            } else {
                sb.append("Tables (").append(tables.size()).append("):");
                int shown = 0;
                for (TableInfo t : tables) {
                    if (++shown > 12) {
                        sb.append("\n  …and ")
                                .append(tables.size() - 12).append(" more");
                        break;
                    }
                    sb.append("\n  ").append(t.name).append(" — ")
                            .append(t.rows < 0 ? "?" : t.rows + " rows");
                }
            }
            return sb.toString();
        }
    }

    public static boolean isDbFileName(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.US);
        return n.endsWith(".db") || n.endsWith(".sqlite")
                || n.endsWith(".sqlite3");
    }

    public static boolean isSqlFileName(String name) {
        return name != null && name.toLowerCase(Locale.US).endsWith(".sql");
    }

    /** True when the bytes start with the SQLite file header. */
    public static boolean hasSqliteHeader(byte[] data) {
        if (data == null || data.length < SQLITE_HEADER.length) return false;
        for (int i = 0; i < SQLITE_HEADER.length; i++) {
            if (data[i] != SQLITE_HEADER[i]) return false;
        }
        return true;
    }

    /**
     * Validate + inspect a candidate database file (already written to a
     * temp file). Throws with a formal message when it is not a healthy
     * SQLite database.
     */
    public static DbInfo inspect(File f) throws Exception {
        if (f == null || !f.isFile() || f.length() == 0) {
            throw new Exception("The selected file is empty.");
        }
        if (f.length() > MAX_DB_BYTES) {
            throw new Exception("Database is too large (100 MB limit).");
        }
        byte[] head = new byte[SQLITE_HEADER.length];
        try (InputStream in = new FileInputStream(f)) {
            int read = 0;
            while (read < head.length) {
                int n = in.read(head, read, head.length - read);
                if (n < 0) break;
                read += n;
            }
        }
        if (!hasSqliteHeader(head)) {
            throw new Exception("Not a SQLite database. The file does not "
                    + "start with the \"SQLite format 3\" header. Choose a "
                    + ".db, .sqlite or .sqlite3 file, or a .sql dump.");
        }
        DbInfo info = new DbInfo();
        info.sizeBytes = f.length();
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(f.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READONLY);
            Cursor ic = db.rawQuery("PRAGMA integrity_check", null);
            info.integrity = ic.moveToFirst() ? ic.getString(0) : "unknown";
            ic.close();
            if (!"ok".equalsIgnoreCase(info.integrity)) {
                throw new Exception("Integrity check failed: "
                        + info.integrity
                        + ". The database may be corrupted; import cancelled.");
            }
            Cursor c = db.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type='table' "
                            + "AND name NOT LIKE 'sqlite_%' ORDER BY name", null);
            while (c.moveToNext()) {
                String table = c.getString(0);
                long count = -1;
                try {
                    Cursor cc = db.rawQuery("SELECT COUNT(*) FROM \""
                            + table.replace("\"", "\"\"") + "\"", null);
                    if (cc.moveToFirst()) count = cc.getLong(0);
                    cc.close();
                } catch (Exception ignored) {}
                info.tables.add(new TableInfo(table, count));
            }
            c.close();
        } finally {
            if (db != null) db.close();
        }
        return info;
    }

    /** Flush WAL/journal into the main file so a copy is complete. */
    public static void checkpoint(File dbFile) {
        if (dbFile == null || !dbFile.isFile()) return;
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READWRITE);
            Cursor c = db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null);
            if (c.moveToFirst()) { /* result consumed */ }
            c.close();
        } catch (Exception ignored) {
        } finally {
            if (db != null) db.close();
        }
    }

    private static void deleteSidecars(File dbFile) {
        new File(dbFile.getAbsolutePath() + "-wal").delete();
        new File(dbFile.getAbsolutePath() + "-shm").delete();
        new File(dbFile.getAbsolutePath() + "-journal").delete();
    }

    static void copyFile(File src, File dst) throws Exception {
        if (dst.getParentFile() != null) dst.getParentFile().mkdirs();
        try (InputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.getFD().sync();
        }
    }

    /**
     * Back up the bot's current data.db to
     * data-backup-<yyyyMMdd-HHmmss>.db, keeping the last 3.
     * Returns the backup file, or null when there was nothing to back up.
     */
    public static File backupCurrent(BotStore.Bot bot) throws Exception {
        File current = bot.dbFile();
        if (!current.isFile() || current.length() == 0) return null;
        checkpoint(current);
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                .format(new Date());
        File backup = new File(bot.dir, "data-backup-" + stamp + ".db");
        int suffix = 1;
        while (backup.exists()) {
            backup = new File(bot.dir,
                    "data-backup-" + stamp + "-" + (++suffix) + ".db");
        }
        copyFile(current, backup);
        pruneBackups(bot);
        return backup;
    }

    public static List<File> backups(BotStore.Bot bot) {
        List<File> out = new ArrayList<>();
        File[] kids = bot.dir.listFiles();
        if (kids != null) {
            for (File k : kids) {
                String n = k.getName();
                if (k.isFile() && n.startsWith("data-backup-")
                        && n.endsWith(".db")) out.add(k);
            }
        }
        out.sort(Comparator.comparing(File::getName).reversed());
        return out;
    }

    private static void pruneBackups(BotStore.Bot bot) {
        List<File> all = backups(bot); // newest first
        for (int i = KEEP_BACKUPS; i < all.size(); i++) all.get(i).delete();
    }

    /**
     * Replace the bot's data.db with a validated temp database file.
     * The previous database is auto-backed-up first. Caller must ensure
     * the bot is stopped.
     */
    public static File replaceMain(BotStore.Bot bot, File validatedTemp)
            throws Exception {
        File backup = backupCurrent(bot);
        File target = bot.dbFile();
        deleteSidecars(target);
        copyFile(validatedTemp, target);
        deleteSidecars(target);
        // Make sure the LeafHost meta table exists in the imported db.
        BotStore.ensureDb(bot.dir);
        return backup;
    }

    /** Restore a previous backup as data.db (current is backed up first). */
    public static File restoreBackup(BotStore.Bot bot, File backup)
            throws Exception {
        inspect(backup); // never restore a corrupt file
        return replaceMain(bot, backup);
    }

    /**
     * Keep an imported database under its original name inside the
     * project (root or data/ folder) instead of replacing data.db.
     * Returns the project-relative path written.
     */
    public static String keepAsFile(BotStore.Bot bot, File validatedTemp,
                                    String originalName, boolean inDataFolder)
            throws Exception {
        String name = new File(originalName == null ? "imported.db"
                : originalName).getName();
        if (!isDbFileName(name)) name = name + ".db";
        String rel = inDataFolder ? "data/" + name : name;
        File target = BotStore.safeResolve(bot, rel);
        if (target == null) throw new Exception("Invalid destination path.");
        if (target.getCanonicalPath().equals(
                bot.dbFile().getCanonicalPath())) {
            replaceMain(bot, validatedTemp);
            return "data.db";
        }
        deleteSidecars(target);
        copyFile(validatedTemp, target);
        return rel;
    }

    /** All .db/.sqlite/.sqlite3 files in the project (depth 3). */
    public static List<String> listDbFiles(BotStore.Bot bot) {
        List<String> out = new ArrayList<>();
        collectDb(bot.dir, bot.dir, 0, out);
        out.sort((a, b) -> {
            if (a.equals("data.db")) return -1;
            if (b.equals("data.db")) return 1;
            return a.compareToIgnoreCase(b);
        });
        return out;
    }

    private static void collectDb(File root, File dir, int depth,
                                  List<String> out) {
        if (depth > 3 || out.size() >= 60) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        Arrays.sort(kids, Comparator.comparing(File::getName));
        for (File k : kids) {
            if (k.isDirectory()) {
                String n = k.getName();
                if (!n.equals("node_modules") && !n.equals(".leafhost-packages")
                        && !n.equals(".leafhost-build") && !n.equals(".git")) {
                    collectDb(root, k, depth + 1, out);
                }
            } else if (isDbFileName(k.getName())) {
                out.add(root.toURI().relativize(k.toURI()).getPath());
            }
        }
    }

    // ---- .sql dump import -------------------------------------------------

    /** Split a SQL script into statements, respecting quotes/comments. */
    public static List<String> splitSql(String script) {
        List<String> out = new ArrayList<>();
        if (script == null) return out;
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false, inDouble = false, inLineComment = false,
                inBlockComment = false;
        for (int i = 0; i < script.length(); i++) {
            char ch = script.charAt(i);
            char next = i + 1 < script.length() ? script.charAt(i + 1) : 0;
            if (inLineComment) {
                if (ch == '\n') { inLineComment = false; cur.append(ch); }
                continue;
            }
            if (inBlockComment) {
                if (ch == '*' && next == '/') { inBlockComment = false; i++; }
                continue;
            }
            if (inSingle) {
                cur.append(ch);
                if (ch == '\'') {
                    if (next == '\'') { cur.append(next); i++; }
                    else inSingle = false;
                }
                continue;
            }
            if (inDouble) {
                cur.append(ch);
                if (ch == '"') inDouble = false;
                continue;
            }
            if (ch == '-' && next == '-') { inLineComment = true; i++; continue; }
            if (ch == '/' && next == '*') { inBlockComment = true; i++; continue; }
            if (ch == '\'') { inSingle = true; cur.append(ch); continue; }
            if (ch == '"') { inDouble = true; cur.append(ch); continue; }
            if (ch == ';') {
                String stmt = cur.toString().trim();
                if (!stmt.isEmpty()) out.add(stmt);
                cur.setLength(0);
                continue;
            }
            cur.append(ch);
        }
        String tail = cur.toString().trim();
        if (!tail.isEmpty()) out.add(tail);
        return out;
    }

    /**
     * Execute a .sql dump into the bot's data.db in one transaction.
     * The previous database is auto-backed-up first; on any error the
     * transaction rolls back and nothing changes.
     * Returns the number of statements executed.
     */
    public static int importSql(BotStore.Bot bot, String script)
            throws Exception {
        List<String> statements = splitSql(script);
        if (statements.isEmpty()) {
            throw new Exception("The .sql file contains no statements.");
        }
        backupCurrent(bot);
        BotStore.ensureDb(bot.dir);
        checkpoint(bot.dbFile());
        SQLiteDatabase db = SQLiteDatabase.openDatabase(
                bot.dbFile().getAbsolutePath(), null,
                SQLiteDatabase.OPEN_READWRITE);
        int done = 0;
        try {
            db.beginTransaction();
            for (String stmt : statements) {
                String lower = stmt.toLowerCase(Locale.US);
                // Transaction control inside a dump would break atomicity.
                if (lower.startsWith("begin") || lower.startsWith("commit")
                        || lower.startsWith("rollback")
                        || lower.startsWith("vacuum")
                        || lower.startsWith("attach")
                        || lower.startsWith("detach")) continue;
                db.execSQL(stmt);
                done++;
            }
            db.setTransactionSuccessful();
        } catch (Exception e) {
            throw new Exception("SQL import failed at statement "
                    + (done + 1) + " of " + statements.size() + ": "
                    + e.getMessage()
                    + " No changes were saved (transaction rolled back).");
        } finally {
            try { db.endTransaction(); } catch (Exception ignored) {}
            db.close();
        }
        BotStore.ensureDb(bot.dir);
        checkpoint(bot.dbFile());
        return done;
    }
}
