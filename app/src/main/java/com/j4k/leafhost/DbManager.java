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

    // ---- database management ----------------------------------------------
    // Caller must ensure the bot is stopped before any operation below.

    private static void requireBot(BotStore.Bot bot) throws Exception {
        if (bot == null || bot.dir == null) {
            throw new Exception("Invalid bot project.");
        }
    }

    private static File requireMainDb(BotStore.Bot bot) throws Exception {
        requireBot(bot);
        File main = bot.dbFile();
        if (!main.isFile()) {
            throw new Exception("The main database (data.db) does not exist.");
        }
        return main;
    }

    /**
     * Validate a table name and return it as a quoted SQL identifier.
     * The LeafHost meta table and internal SQLite tables are refused.
     */
    private static String requireTable(String table, String action)
            throws Exception {
        if (table == null || table.isEmpty() || table.indexOf('\0') >= 0) {
            throw new Exception("Invalid table name.");
        }
        if (table.equalsIgnoreCase("leafhost_meta")) {
            throw new Exception("The leafhost_meta table is managed by "
                    + "LeafHost and cannot be " + action + ".");
        }
        if (table.toLowerCase(Locale.US).startsWith("sqlite_")) {
            throw new Exception("Internal SQLite tables cannot be "
                    + action + ".");
        }
        return "\"" + table.replace("\"", "\"\"") + "\"";
    }

    private static void deleteChecked(File f) throws Exception {
        if (f.exists() && !f.delete() && f.exists()) {
            throw new Exception("The file could not be deleted: "
                    + f.getName() + ".");
        }
    }

    private static void deleteSidecarsChecked(File dbFile) throws Exception {
        deleteChecked(new File(dbFile.getAbsolutePath() + "-wal"));
        deleteChecked(new File(dbFile.getAbsolutePath() + "-shm"));
        deleteChecked(new File(dbFile.getAbsolutePath() + "-journal"));
    }

    /**
     * Delete the main database (data.db plus its -wal/-shm/-journal
     * sidecars) and create a fresh empty one in its place. When
     * backupFirst is set, the previous database is backed up first
     * (last 3 kept). Returns the backup file, or null when no backup
     * was made. Caller must ensure the bot is stopped.
     */
    public static File deleteMain(BotStore.Bot bot, boolean backupFirst)
            throws Exception {
        requireBot(bot);
        File main = bot.dbFile();
        File backup = backupFirst ? backupCurrent(bot) : null;
        // Flush the WAL first so no committed rows sit only in a sidecar
        // (backupCurrent already checkpoints when it makes a backup).
        if (backup == null) checkpoint(main);
        // Sidecars go first: a stale -wal must never be left behind for
        // the fresh database created below.
        deleteSidecarsChecked(main);
        deleteChecked(main);
        BotStore.ensureDb(bot.dir);
        if (!main.isFile()) {
            throw new Exception("A fresh main database (data.db) "
                    + "could not be created.");
        }
        return backup;
    }

    /**
     * Delete a database file inside the project. The path must resolve
     * inside the bot folder and name a .db/.sqlite/.sqlite3 file;
     * anything else (bot.json, env files, paths escaping the project)
     * is rejected. Deleting data.db itself delegates to deleteMain.
     * For other files, backupFirst copies the file to
     * <name>.backup-<yyyyMMdd-HHmmss>.db beside it before deleting.
     * Caller must ensure the bot is stopped.
     */
    public static void deleteDbFile(BotStore.Bot bot, String rel,
                                    boolean backupFirst) throws Exception {
        requireBot(bot);
        if (rel == null || rel.trim().isEmpty()) {
            throw new Exception("Invalid database path.");
        }
        File target = BotStore.safeResolve(bot, rel);
        if (target == null) {
            throw new Exception("Invalid database path. The path must "
                    + "stay inside the project folder.");
        }
        String root = bot.dir.getCanonicalPath();
        String path = target.getCanonicalPath();
        if (!path.startsWith(root + File.separator)) {
            throw new Exception("Invalid database path. The path must "
                    + "stay inside the project folder.");
        }
        if (!isDbFileName(target.getName())) {
            throw new Exception("Only database files (.db, .sqlite, "
                    + ".sqlite3) can be deleted here: "
                    + target.getName() + ".");
        }
        if (path.equals(bot.dbFile().getCanonicalPath())) {
            deleteMain(bot, backupFirst);
            return;
        }
        if (!target.isFile()) {
            throw new Exception("The selected database file does not exist: "
                    + target.getName() + ".");
        }
        checkpoint(target);
        if (backupFirst) {
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                    .format(new Date());
            File parent = target.getParentFile();
            String base = target.getName() + ".backup-" + stamp;
            File copy = new File(parent, base + ".db");
            int suffix = 1;
            while (copy.exists()) {
                copy = new File(parent, base + "-" + (++suffix) + ".db");
            }
            copyFile(target, copy);
        }
        deleteSidecarsChecked(target);
        deleteChecked(target);
    }

    /**
     * Drop a table from data.db. The current database is backed up
     * first (last 3 kept). The leafhost_meta table cannot be dropped.
     * Caller must ensure the bot is stopped.
     */
    public static void deleteTable(BotStore.Bot bot, String table)
            throws Exception {
        String quoted = requireTable(table, "deleted");
        File main = requireMainDb(bot);
        backupCurrent(bot);
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(main.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READWRITE);
            db.execSQL("DROP TABLE IF EXISTS " + quoted);
        } catch (Exception e) {
            throw new Exception("The table could not be deleted: "
                    + e.getMessage()
                    + " A backup of data.db was created before the operation.");
        } finally {
            if (db != null) db.close();
        }
        checkpoint(main);
    }

    /**
     * Delete every row of a table in data.db, keeping the table itself.
     * The current database is backed up first (last 3 kept), and the
     * table's AUTOINCREMENT counter is reset when sqlite_sequence
     * exists. Returns the number of rows deleted. The leafhost_meta
     * table cannot be cleared. Caller must ensure the bot is stopped.
     */
    public static long clearTable(BotStore.Bot bot, String table)
            throws Exception {
        String quoted = requireTable(table, "cleared");
        File main = requireMainDb(bot);
        backupCurrent(bot);
        long rows = 0;
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(main.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READWRITE);
            db.beginTransaction();
            try {
                Cursor c = db.rawQuery("SELECT COUNT(*) FROM " + quoted, null);
                rows = c.moveToFirst() ? c.getLong(0) : 0;
                c.close();
                db.execSQL("DELETE FROM " + quoted);
                Cursor seq = db.rawQuery(
                        "SELECT COUNT(*) FROM sqlite_master "
                                + "WHERE type='table' "
                                + "AND name='sqlite_sequence'", null);
                boolean hasSequence = seq.moveToFirst() && seq.getLong(0) > 0;
                seq.close();
                if (hasSequence) {
                    db.execSQL("DELETE FROM sqlite_sequence "
                            + "WHERE name = ? COLLATE NOCASE",
                            new Object[]{table});
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } catch (Exception e) {
            throw new Exception("The table could not be cleared: "
                    + e.getMessage()
                    + " A backup of data.db was created before the operation.");
        } finally {
            if (db != null) db.close();
        }
        checkpoint(main);
        return rows;
    }

    /**
     * Checkpoint and VACUUM data.db, reclaiming unused space.
     * Returns a formal summary of the size before and after.
     * Caller must ensure the bot is stopped.
     */
    public static String vacuum(BotStore.Bot bot) throws Exception {
        File main = requireMainDb(bot);
        checkpoint(main);
        long before = main.length();
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(main.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READWRITE);
            db.execSQL("VACUUM");
        } catch (Exception e) {
            throw new Exception("Vacuum could not be completed: "
                    + e.getMessage());
        } finally {
            if (db != null) db.close();
        }
        checkpoint(main);
        long after = main.length();
        StringBuilder sb = new StringBuilder();
        sb.append("Vacuum complete. Size before: ")
                .append(BotStore.humanSize(before))
                .append(". Size after: ")
                .append(BotStore.humanSize(after)).append('.');
        if (after < before) {
            sb.append(" Reclaimed ")
                    .append(BotStore.humanSize(before - after)).append('.');
        }
        return sb.toString();
    }

    /**
     * Run PRAGMA integrity_check and foreign_key_check on data.db
     * (read-only) and return a formal two-line result.
     */
    public static String integrityCheck(BotStore.Bot bot) throws Exception {
        File main = requireMainDb(bot);
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(main.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READONLY);
            List<String> problems = new ArrayList<>();
            Cursor ic = db.rawQuery("PRAGMA integrity_check", null);
            while (ic.moveToNext()) {
                String row = ic.getString(0);
                if (row != null && !"ok".equalsIgnoreCase(row)
                        && problems.size() < 5) {
                    problems.add(row);
                }
            }
            ic.close();
            long fkViolations = 0;
            Cursor fk = db.rawQuery("PRAGMA foreign_key_check", null);
            while (fk.moveToNext()) fkViolations++;
            fk.close();
            StringBuilder sb = new StringBuilder();
            if (problems.isEmpty()) {
                sb.append("Integrity check: ok");
            } else {
                sb.append("Integrity check: failed — ")
                        .append(String.join("; ", problems));
            }
            sb.append('\n');
            if (fkViolations == 0) {
                sb.append("Foreign key check: no violations.");
            } else {
                sb.append("Foreign key check: ").append(fkViolations)
                        .append(fkViolations == 1
                                ? " violation found."
                                : " violations found.");
            }
            return sb.toString();
        } catch (Exception e) {
            throw new Exception("The integrity check could not be completed: "
                    + e.getMessage());
        } finally {
            if (db != null) db.close();
        }
    }

    /**
     * Tables and row counts of data.db, ordered by name. Unlike
     * inspect(), a failed integrity check does not throw here; an
     * empty list is returned when the database cannot be read.
     */
    public static List<TableInfo> tables(BotStore.Bot bot) {
        List<TableInfo> out = new ArrayList<>();
        if (bot == null || bot.dir == null) return out;
        File main = bot.dbFile();
        if (!main.isFile() || main.length() == 0) return out;
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(main.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READONLY);
            Cursor c = db.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type='table' "
                            + "AND name NOT LIKE 'sqlite_%' ORDER BY name", null);
            while (c.moveToNext()) {
                String table = c.getString(0);
                long count = -1;
                try {
                    Cursor cc = db.rawQuery("SELECT COUNT(*) FROM \""
                            + table.replace("\"", "\"\"") + "\"", null);
                    try {
                        if (cc.moveToFirst()) count = cc.getLong(0);
                    } finally {
                        cc.close();
                    }
                } catch (Exception ignored) {}
                out.add(new TableInfo(table, count));
            }
            c.close();
            return out;
        } catch (Exception e) {
            return new ArrayList<>();
        } finally {
            if (db != null) db.close();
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

    // ---- database row / cell editor (V0.6.0) ------------------------------
    // Typed, parameterized row CRUD for one table of data.db. Identifiers
    // only ever come from the live schema (PRAGMA table_xinfo) and are
    // quoted; every value is bound, never interpolated. Identity is the
    // primary key when the table has one, otherwise the rowid. WITHOUT
    // ROWID tables are edited through their primary key. leafhost_meta,
    // sqlite_* internal tables, views and virtual tables are read-only.
    // Every write runs in one transaction with foreign keys enforced and
    // must affect exactly one row, or nothing is saved.

    public static final int ROW_PAGE_SIZE = 50;
    private static final int MAX_BLOB_CELL_BYTES = 8192;

    public static final class Column {
        public final String name;
        public final String type;        // declared type, may be ""
        public final boolean notNull;
        public final String defaultValue; // SQL text, null = no default
        public final int pkIndex;         // 0 = not in PK, else 1-based order
        public final boolean generated;   // GENERATED ALWAYS ... column

        Column(String name, String type, boolean notNull,
               String defaultValue, int pkIndex, boolean generated) {
            this.name = name;
            this.type = type == null ? "" : type;
            this.notNull = notNull;
            this.defaultValue = defaultValue;
            this.pkIndex = pkIndex;
            this.generated = generated;
        }

        /** SQLite column affinity: INTEGER / TEXT / BLOB / REAL / NUMERIC. */
        public String affinity() {
            String t = type.toUpperCase(Locale.US);
            if (t.contains("INT")) return "INTEGER";
            if (t.contains("CHAR") || t.contains("CLOB")
                    || t.contains("TEXT")) return "TEXT";
            if (t.contains("BLOB") || t.isEmpty()) return "BLOB";
            if (t.contains("REAL") || t.contains("FLOA")
                    || t.contains("DOUB")) return "REAL";
            return "NUMERIC";
        }

        public boolean isBlob() { return "BLOB".equals(affinity()); }

        /** Declared BLOB type (a no-type column may still hold text). */
        public boolean isDeclaredBlob() {
            return type.toUpperCase(Locale.US).contains("BLOB");
        }

        public String label() {
            StringBuilder sb = new StringBuilder(name);
            sb.append(" · ").append(type.isEmpty() ? "no type" : type);
            if (pkIndex > 0) sb.append(" · primary key");
            if (notNull) sb.append(" · not null");
            if (generated) sb.append(" · generated (read-only)");
            return sb.toString();
        }
    }

    public static final class TableSchema {
        public final String table;
        public final List<Column> columns = new ArrayList<>();
        public boolean withoutRowId;
        public boolean readOnly;
        public String readOnlyReason = "";

        TableSchema(String table) { this.table = table; }

        public Column column(String name) {
            for (Column c : columns) {
                if (c.name.equalsIgnoreCase(name)) return c;
            }
            return null;
        }

        /** Primary-key columns in key order, empty when there is no PK. */
        public List<Column> pkColumns() {
            List<Column> out = new ArrayList<>();
            for (Column c : columns) if (c.pkIndex > 0) out.add(c);
            out.sort(Comparator.comparingInt(c -> c.pkIndex));
            return out;
        }

        /** The single INTEGER PRIMARY KEY column (rowid alias), or null. */
        public Column singleIntegerPk() {
            List<Column> pk = pkColumns();
            if (pk.size() == 1 && "INTEGER".equals(pk.get(0).affinity())
                    && !withoutRowId) {
                return pk.get(0);
            }
            return null;
        }

        public String identityLabel() {
            List<Column> pk = pkColumns();
            if (!pk.isEmpty()) {
                StringBuilder sb = new StringBuilder("primary key ");
                for (int i = 0; i < pk.size(); i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(pk.get(i).name);
                }
                return sb.toString();
            }
            return withoutRowId ? "no primary key" : "rowid";
        }
    }

    /** One typed cell value. BLOB cells may hold a truncated preview. */
    public static final class Cell {
        public static final int NULL = 0, INTEGER = 1, REAL = 2,
                TEXT = 3, BLOB = 4;
        public final int kind;
        public final long longValue;
        public final double doubleValue;
        public final String textValue;
        public final byte[] blobValue;
        /** Full BLOB size in bytes (blobValue may be a preview). */
        public final long blobSize;

        private Cell(int kind, long l, double d, String t, byte[] b,
                     long blobSize) {
            this.kind = kind;
            this.longValue = l;
            this.doubleValue = d;
            this.textValue = t;
            this.blobValue = b;
            this.blobSize = blobSize;
        }

        public static Cell nullCell() {
            return new Cell(NULL, 0, 0, null, null, 0);
        }
        public static Cell ofLong(long v) {
            return new Cell(INTEGER, v, 0, null, null, 0);
        }
        public static Cell ofDouble(double v) {
            return new Cell(REAL, 0, v, null, null, 0);
        }
        public static Cell ofText(String v) {
            return v == null ? nullCell()
                    : new Cell(TEXT, 0, 0, v, null, 0);
        }
        public static Cell ofBlob(byte[] v, long fullSize) {
            return v == null ? nullCell()
                    : new Cell(BLOB, 0, 0, null, v,
                            Math.max(fullSize, v.length));
        }

        public boolean isNull() { return kind == NULL; }
        public boolean blobTruncated() {
            return kind == BLOB && blobValue != null
                    && blobSize > blobValue.length;
        }

        public String hexPreview(int maxBytes) {
            if (kind != BLOB || blobValue == null) return "";
            int n = Math.min(maxBytes, blobValue.length);
            StringBuilder sb = new StringBuilder(n * 3);
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(' ');
                sb.append(String.format(Locale.US, "%02X",
                        blobValue[i] & 0xFF));
            }
            if (blobSize > n) sb.append(" …");
            return sb.toString();
        }

        /** Short formal display for row lists and confirmations. */
        public String display(int maxLen) {
            String s;
            switch (kind) {
                case NULL: s = "NULL"; break;
                case INTEGER: s = String.valueOf(longValue); break;
                case REAL: s = String.valueOf(doubleValue); break;
                case BLOB:
                    s = "BLOB " + BotStore.humanSize(blobSize)
                            + " [" + hexPreview(8) + "]";
                    break;
                default: s = textValue == null ? "" : textValue; break;
            }
            s = s.replace('\n', ' ').replace('\r', ' ');
            if (maxLen > 0 && s.length() > maxLen) {
                s = s.substring(0, maxLen) + "…";
            }
            return s;
        }

        /** Initial text for an edit field ("" for NULL and BLOB). */
        public String editText() {
            switch (kind) {
                case INTEGER: return String.valueOf(longValue);
                case REAL: return String.valueOf(doubleValue);
                case TEXT: return textValue == null ? "" : textValue;
                default: return "";
            }
        }
    }

    public static final class Row {
        /** Cells aligned with TableSchema.columns. */
        public final List<Cell> cells = new ArrayList<>();
        /** rowid when the table has one, otherwise null. */
        public Long rowId;

        public Cell cell(TableSchema schema, String column) {
            for (int i = 0; i < schema.columns.size(); i++) {
                if (schema.columns.get(i).name.equalsIgnoreCase(column)
                        && i < cells.size()) {
                    return cells.get(i);
                }
            }
            return Cell.nullCell();
        }

        /** Formal one-line identity, e.g. "id = 7" or "rowid = 7". */
        public String identityText(TableSchema schema) {
            List<Column> pk = schema.pkColumns();
            if (pk.isEmpty()) {
                return "rowid = " + (rowId == null ? "?" : rowId);
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < pk.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(pk.get(i).name).append(" = ")
                        .append(cell(schema, pk.get(i).name).display(40));
            }
            return sb.toString();
        }
    }

    public static final class RowPage {
        public TableSchema schema;
        public final List<Row> rows = new ArrayList<>();
        public long total;
        public int page;      // 0-based, clamped to the last page
        public int pageSize;
        public int pageCount() {
            return total <= 0 ? 1
                    : (int) ((total + pageSize - 1) / pageSize);
        }
    }

    public static boolean isProtectedTable(String table) {
        return table != null
                && (table.equalsIgnoreCase("leafhost_meta")
                        || table.toLowerCase(Locale.US)
                                .startsWith("sqlite_"));
    }

    public static String quoteIdent(String ident) {
        return "\"" + String.valueOf(ident).replace("\"", "\"\"") + "\"";
    }

    private static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%")
                .replace("_", "\\_");
    }

    private static TableSchema schemaIn(SQLiteDatabase db, String table)
            throws Exception {
        if (table == null || table.isEmpty() || table.indexOf('\0') >= 0) {
            throw new Exception("Invalid table name.");
        }
        TableSchema schema = new TableSchema(table);
        String type = null;
        String sql = "";
        Cursor c = db.rawQuery(
                "SELECT type, sql FROM sqlite_master WHERE name = ?",
                new String[]{table});
        try {
            if (c.moveToFirst()) {
                type = c.getString(0);
                sql = c.getString(1) == null ? "" : c.getString(1);
            }
        } finally {
            c.close();
        }
        if (type == null) {
            throw new Exception("Table \"" + table + "\" no longer "
                    + "exists. Refresh the Database tab and try again.");
        }
        String upper = sql.toUpperCase(Locale.US);
        int tailAt = upper.lastIndexOf(')');
        String tail = tailAt >= 0 ? upper.substring(tailAt) : upper;
        schema.withoutRowId = tail.contains("WITHOUT ROWID");
        if ("view".equalsIgnoreCase(type)) {
            schema.readOnly = true;
            schema.readOnlyReason = "This is a view, so its rows are "
                    + "read-only. Edit the underlying table instead.";
        } else if (upper.startsWith("CREATE VIRTUAL TABLE")) {
            schema.readOnly = true;
            schema.readOnlyReason = "Virtual tables are read-only in "
                    + "the row editor.";
        } else if (isProtectedTable(table)) {
            schema.readOnly = true;
            schema.readOnlyReason = table.equalsIgnoreCase("leafhost_meta")
                    ? "The leafhost_meta table is managed by LeafHost "
                            + "and is read-only."
                    : "Internal SQLite tables are read-only.";
        }
        Cursor p = db.rawQuery(
                "PRAGMA table_xinfo(" + quoteIdent(table) + ")", null);
        try {
            while (p.moveToNext()) {
                int hidden = p.getColumnCount() > 6 ? p.getInt(6) : 0;
                if (hidden == 1) continue; // hidden virtual-table column
                schema.columns.add(new Column(
                        p.getString(1), p.getString(2),
                        p.getInt(3) != 0,
                        p.isNull(4) ? null : p.getString(4),
                        p.getInt(5), hidden >= 2));
            }
        } finally {
            p.close();
        }
        if (schema.columns.isEmpty()) {
            schema.readOnly = true;
            schema.readOnlyReason = "This table has no readable columns.";
        } else if (schema.withoutRowId && schema.pkColumns().isEmpty()) {
            schema.readOnly = true;
            schema.readOnlyReason = "This WITHOUT ROWID table has no "
                    + "primary key, so rows cannot be edited safely.";
        }
        return schema;
    }

    /** Schema of one table of data.db (read-only open). */
    public static TableSchema tableSchema(BotStore.Bot bot, String table)
            throws Exception {
        File main = requireMainDb(bot);
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(main.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READONLY);
            return schemaIn(db, table);
        } finally {
            if (db != null) db.close();
        }
    }

    private static String searchWhere(TableSchema schema, String search,
                                      List<String> args) {
        if (search == null || search.trim().isEmpty()) return "";
        String pattern = "%" + escapeLike(search.trim()) + "%";
        List<String> clauses = new ArrayList<>();
        for (Column col : schema.columns) {
            if (col.isDeclaredBlob()) continue; // binary is not searched
            clauses.add("CAST(" + quoteIdent(col.name)
                    + " AS TEXT) LIKE ? ESCAPE '\\'");
            args.add(pattern);
        }
        if (!schema.withoutRowId) {
            clauses.add("CAST(rowid AS TEXT) LIKE ? ESCAPE '\\'");
            args.add(pattern);
        }
        if (clauses.isEmpty()) return " WHERE 0";
        return " WHERE (" + String.join(" OR ", clauses) + ")";
    }

    /**
     * One page of rows (50 by default), ordered by primary key or rowid,
     * with an optional text search across the non-BLOB columns. The page
     * index is clamped, so refreshing after a delete stays accurate.
     */
    public static RowPage rowPage(BotStore.Bot bot, String table,
                                  String search, int page, int pageSize)
            throws Exception {
        File main = requireMainDb(bot);
        int size = Math.max(1, Math.min(200, pageSize));
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(main.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READONLY);
            try {
                Cursor bt = db.rawQuery("PRAGMA busy_timeout = 3000", null);
                if (bt.moveToFirst()) { /* consumed */ }
                bt.close();
            } catch (Exception ignored) {}
            TableSchema schema = schemaIn(db, table);
            List<String> countArgs = new ArrayList<>();
            String where = searchWhere(schema, search, countArgs);
            long total = 0;
            Cursor cc = db.rawQuery("SELECT COUNT(*) FROM "
                    + quoteIdent(table) + where,
                    countArgs.toArray(new String[0]));
            try {
                if (cc.moveToFirst()) total = cc.getLong(0);
            } finally {
                cc.close();
            }
            int pages = total <= 0 ? 1
                    : (int) ((total + size - 1) / size);
            int clamped = Math.max(0, Math.min(page, pages - 1));

            StringBuilder select = new StringBuilder("SELECT ");
            for (int i = 0; i < schema.columns.size(); i++) {
                Column col = schema.columns.get(i);
                if (i > 0) select.append(", ");
                // Cap BLOB bytes loaded into memory; size stays exact.
                select.append("CASE WHEN typeof(")
                        .append(quoteIdent(col.name))
                        .append(") = 'blob' THEN substr(")
                        .append(quoteIdent(col.name)).append(", 1, ")
                        .append(MAX_BLOB_CELL_BYTES).append(") ELSE ")
                        .append(quoteIdent(col.name)).append(" END")
                        .append(", typeof(").append(quoteIdent(col.name))
                        .append("), length(").append(quoteIdent(col.name))
                        .append(")");
            }
            if (!schema.withoutRowId) select.append(", rowid");
            select.append(" FROM ").append(quoteIdent(table)).append(where);
            List<Column> pk = schema.pkColumns();
            if (!pk.isEmpty()) {
                select.append(" ORDER BY ");
                for (int i = 0; i < pk.size(); i++) {
                    if (i > 0) select.append(", ");
                    select.append(quoteIdent(pk.get(i).name));
                }
            } else if (!schema.withoutRowId) {
                select.append(" ORDER BY rowid");
            } else if (!schema.columns.isEmpty()) {
                select.append(" ORDER BY ")
                        .append(quoteIdent(schema.columns.get(0).name));
            }
            select.append(" LIMIT ? OFFSET ?");
            List<String> args = new ArrayList<>(countArgs);
            args.add(String.valueOf(size));
            args.add(String.valueOf((long) clamped * size));

            RowPage out = new RowPage();
            out.schema = schema;
            out.total = total;
            out.page = clamped;
            out.pageSize = size;
            Cursor c = db.rawQuery(select.toString(),
                    args.toArray(new String[0]));
            try {
                while (c.moveToNext()) {
                    Row row = new Row();
                    for (int i = 0; i < schema.columns.size(); i++) {
                        int base = i * 3;
                        String kind = c.getString(base + 1);
                        long len = c.isNull(base + 2)
                                ? 0 : c.getLong(base + 2);
                        if (kind == null || "null".equals(kind)) {
                            row.cells.add(Cell.nullCell());
                        } else if ("integer".equals(kind)) {
                            row.cells.add(Cell.ofLong(c.getLong(base)));
                        } else if ("real".equals(kind)) {
                            row.cells.add(Cell.ofDouble(c.getDouble(base)));
                        } else if ("blob".equals(kind)) {
                            row.cells.add(Cell.ofBlob(c.getBlob(base), len));
                        } else {
                            row.cells.add(Cell.ofText(c.getString(base)));
                        }
                    }
                    if (!schema.withoutRowId) {
                        int rowIdAt = schema.columns.size() * 3;
                        row.rowId = c.isNull(rowIdAt)
                                ? null : c.getLong(rowIdAt);
                    }
                    out.rows.add(row);
                }
            } finally {
                c.close();
            }
            return out;
        } catch (Exception e) {
            if (e.getMessage() != null
                    && (e.getMessage().startsWith("Table \"")
                            || e.getMessage().startsWith("Invalid"))) {
                throw e;
            }
            throw new Exception("Rows could not be loaded: "
                    + e.getMessage());
        } finally {
            if (db != null) db.close();
        }
    }

    /**
     * Parse one edit-field value for a column. NULL is explicit; BLOB
     * columns are read-only here. Throws a formal message on bad input.
     */
    public static Cell parseCell(Column col, String text, boolean isNull)
            throws Exception {
        if (isNull) {
            if (col.notNull || col.pkIndex > 0) {
                throw new Exception("Column \"" + col.name
                        + "\" cannot be NULL.");
            }
            return Cell.nullCell();
        }
        String raw = text == null ? "" : text;
        String affinity = col.affinity();
        String type = col.type.toUpperCase(Locale.US);
        try {
            if ("INTEGER".equals(affinity)) {
                if (type.contains("BOOL")) {
                    String v = raw.trim().toLowerCase(Locale.US);
                    if (v.equals("true") || v.equals("1")) {
                        return Cell.ofLong(1);
                    }
                    if (v.equals("false") || v.equals("0")) {
                        return Cell.ofLong(0);
                    }
                    throw new NumberFormatException("boolean");
                }
                return Cell.ofLong(Long.parseLong(raw.trim()));
            }
            if ("REAL".equals(affinity)) {
                double d = Double.parseDouble(raw.trim());
                if (Double.isNaN(d) || Double.isInfinite(d)) {
                    throw new NumberFormatException("finite");
                }
                return Cell.ofDouble(d);
            }
            if ("TEXT".equals(affinity)) return Cell.ofText(raw);
            if (col.isBlob() && !col.type.isEmpty()) {
                throw new Exception("Column \"" + col.name
                        + "\" holds binary (BLOB) data and is read-only "
                        + "in the row editor.");
            }
            // No declared type / NUMERIC affinity: keep numbers numeric.
            String v = raw.trim();
            try { return Cell.ofLong(Long.parseLong(v)); }
            catch (NumberFormatException ignored) {}
            try {
                double d = Double.parseDouble(v);
                if (!Double.isNaN(d) && !Double.isInfinite(d)) {
                    return Cell.ofDouble(d);
                }
            } catch (NumberFormatException ignored) {}
            return Cell.ofText(raw);
        } catch (NumberFormatException e) {
            throw new Exception("Column \"" + col.name + "\" expects "
                    + ("REAL".equals(affinity)
                            ? "a number (for example 12.5)"
                            : type.contains("BOOL")
                                    ? "true or false"
                                    : "a whole number (for example 42)")
                    + ", but the value is \"" + raw.trim() + "\".");
        }
    }

    /**
     * Auto-backup before the first write of a row-edit session, using
     * the existing backup rotation (last 3 kept). Returns the backup
     * file, or null when there was nothing to back up. The caller keeps
     * the session flag and calls this once, before the first edit.
     */
    public static File beginRowEditSession(BotStore.Bot bot)
            throws Exception {
        requireBot(bot);
        return backupCurrent(bot);
    }

    private interface RowWork<T> {
        T run(SQLiteDatabase db, TableSchema schema) throws Exception;
    }

    private static <T> T rowWrite(BotStore.Bot bot, String table,
                                  String action, RowWork<T> work)
            throws Exception {
        File main = requireMainDb(bot);
        SQLiteDatabase db = null;
        T result;
        try {
            db = SQLiteDatabase.openDatabase(main.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READWRITE);
            try {
                Cursor bt = db.rawQuery("PRAGMA busy_timeout = 3000", null);
                if (bt.moveToFirst()) { /* consumed */ }
                bt.close();
                db.execSQL("PRAGMA foreign_keys = ON");
            } catch (Exception ignored) {}
            db.beginTransaction();
            try {
                TableSchema schema = schemaIn(db, table);
                if (schema.readOnly) {
                    throw new Exception(schema.readOnlyReason);
                }
                result = work.run(db, schema);
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } catch (android.database.sqlite.SQLiteException e) {
            // Constraint violations (unique / not null / foreign key /
            // check) land here with SQLite's own formal wording.
            throw new Exception("The row could not be " + action + ": "
                    + e.getMessage()
                    + " No changes were saved.");
        } finally {
            if (db != null) db.close();
        }
        checkpoint(main);
        return result;
    }

    /** Columns present in values, in schema order, fully validated. */
    private static List<Column> validatedColumns(
            TableSchema schema, java.util.Map<String, Cell> values)
            throws Exception {
        if (values == null) {
            throw new Exception("No values were provided.");
        }
        for (String name : values.keySet()) {
            Column col = schema.column(name);
            if (col == null) {
                throw new Exception("Column \"" + name
                        + "\" does not exist in table \""
                        + schema.table + "\". Refresh and try again.");
            }
            if (col.generated) {
                throw new Exception("Column \"" + col.name
                        + "\" is generated by SQLite and is read-only.");
            }
        }
        List<Column> out = new ArrayList<>();
        for (Column col : schema.columns) {
            for (String name : values.keySet()) {
                if (col.name.equalsIgnoreCase(name)) {
                    out.add(col);
                    break;
                }
            }
        }
        return out;
    }

    private static Cell valueFor(java.util.Map<String, Cell> values,
                                 Column col) {
        for (java.util.Map.Entry<String, Cell> e : values.entrySet()) {
            if (col.name.equalsIgnoreCase(e.getKey())) {
                return e.getValue() == null
                        ? Cell.nullCell() : e.getValue();
            }
        }
        return Cell.nullCell();
    }

    private static void bindCell(
            android.database.sqlite.SQLiteStatement stmt, int index,
            Cell cell) {
        switch (cell.kind) {
            case Cell.INTEGER: stmt.bindLong(index, cell.longValue); break;
            case Cell.REAL: stmt.bindDouble(index, cell.doubleValue); break;
            case Cell.TEXT:
                stmt.bindString(index,
                        cell.textValue == null ? "" : cell.textValue);
                break;
            case Cell.BLOB:
                if (cell.blobTruncated()) {
                    throw new IllegalStateException(
                            "Binary value is too large to copy here.");
                }
                stmt.bindBlob(index, cell.blobValue == null
                        ? new byte[0] : cell.blobValue);
                break;
            default: stmt.bindNull(index); break;
        }
    }

    /** Identity WHERE clause + bound values for one existing row. */
    private static String identityWhere(TableSchema schema, Row row,
                                        List<Cell> binds)
            throws Exception {
        List<Column> pk = schema.pkColumns();
        if (!pk.isEmpty()) {
            List<String> clauses = new ArrayList<>();
            for (Column col : pk) {
                // IS ? matches both NULL and a value, type-exactly.
                clauses.add(quoteIdent(col.name) + " IS ?");
                binds.add(row.cell(schema, col.name));
            }
            return String.join(" AND ", clauses);
        }
        if (schema.withoutRowId || row.rowId == null) {
            throw new Exception("This row has no primary key or rowid, "
                    + "so it cannot be edited safely.");
        }
        binds.add(Cell.ofLong(row.rowId));
        return "rowid IS ?";
    }

    private static void requireOneRow(int affected, String action)
            throws Exception {
        if (affected == 0) {
            throw new Exception("The row no longer exists (it may have "
                    + "been changed or deleted by the bot). Refresh "
                    + "the list and try again. Nothing was " + action
                    + ".");
        }
        if (affected > 1) {
            throw new Exception("More than one row matched, so the "
                    + "operation was cancelled and no changes were "
                    + "saved.");
        }
    }

    /**
     * Insert one row. Columns absent from values keep their DEFAULT
     * (or NULL / autoincrement). Returns the new rowid, or -1 for
     * WITHOUT ROWID tables.
     */
    public static long insertRow(BotStore.Bot bot, String table,
                                 java.util.Map<String, Cell> values)
            throws Exception {
        return rowWrite(bot, table, "inserted", (db, schema) -> {
            List<Column> cols = validatedColumns(schema, values);
            if (cols.isEmpty()) {
                db.execSQL("INSERT INTO " + quoteIdent(table)
                        + " DEFAULT VALUES");
                return schema.withoutRowId ? -1L : lastRowId(db);
            }
            StringBuilder sql = new StringBuilder("INSERT INTO ")
                    .append(quoteIdent(table)).append(" (");
            StringBuilder marks = new StringBuilder();
            for (int i = 0; i < cols.size(); i++) {
                if (i > 0) { sql.append(", "); marks.append(", "); }
                sql.append(quoteIdent(cols.get(i).name));
                marks.append('?');
            }
            sql.append(") VALUES (").append(marks).append(')');
            android.database.sqlite.SQLiteStatement stmt =
                    db.compileStatement(sql.toString());
            try {
                for (int i = 0; i < cols.size(); i++) {
                    bindCell(stmt, i + 1, valueFor(values, cols.get(i)));
                }
                long id = stmt.executeInsert();
                if (id < 0 && !schema.withoutRowId) {
                    throw new Exception("The row could not be inserted. "
                            + "No changes were saved.");
                }
                return id;
            } finally {
                stmt.close();
            }
        });
    }

    private static long lastRowId(SQLiteDatabase db) {
        Cursor c = db.rawQuery("SELECT last_insert_rowid()", null);
        try {
            return c.moveToFirst() ? c.getLong(0) : -1;
        } finally {
            c.close();
        }
    }

    /** Update one existing row, identified by primary key or rowid. */
    public static void updateRow(BotStore.Bot bot, String table, Row row,
                                 java.util.Map<String, Cell> values)
            throws Exception {
        rowWrite(bot, table, "updated", (db, schema) -> {
            List<Column> cols = validatedColumns(schema, values);
            if (cols.isEmpty()) {
                throw new Exception("No changes were provided.");
            }
            List<Cell> binds = new ArrayList<>();
            StringBuilder sql = new StringBuilder("UPDATE ")
                    .append(quoteIdent(table)).append(" SET ");
            for (int i = 0; i < cols.size(); i++) {
                if (i > 0) sql.append(", ");
                sql.append(quoteIdent(cols.get(i).name)).append(" = ?");
                binds.add(valueFor(values, cols.get(i)));
            }
            sql.append(" WHERE ").append(identityWhere(schema, row, binds));
            android.database.sqlite.SQLiteStatement stmt =
                    db.compileStatement(sql.toString());
            try {
                for (int i = 0; i < binds.size(); i++) {
                    bindCell(stmt, i + 1, binds.get(i));
                }
                requireOneRow(stmt.executeUpdateDelete(), "updated");
            } finally {
                stmt.close();
            }
            return null;
        });
    }

    /** Delete one existing row, identified by primary key or rowid. */
    public static void deleteRow(BotStore.Bot bot, String table, Row row)
            throws Exception {
        rowWrite(bot, table, "deleted", (db, schema) -> {
            List<Cell> binds = new ArrayList<>();
            String sql = "DELETE FROM " + quoteIdent(table)
                    + " WHERE " + identityWhere(schema, row, binds);
            android.database.sqlite.SQLiteStatement stmt =
                    db.compileStatement(sql);
            try {
                for (int i = 0; i < binds.size(); i++) {
                    bindCell(stmt, i + 1, binds.get(i));
                }
                requireOneRow(stmt.executeUpdateDelete(), "deleted");
            } finally {
                stmt.close();
            }
            return null;
        });
    }

    /**
     * Duplicate one row inside SQLite (binary values copy exactly).
     * A single INTEGER PRIMARY KEY and generated columns are left to
     * SQLite; other unique/primary-key values are copied as-is, so a
     * constraint error is reported formally when they must be changed
     * first (the editor then offers an editable copy).
     */
    public static void duplicateRow(BotStore.Bot bot, String table, Row row)
            throws Exception {
        rowWrite(bot, table, "duplicated", (db, schema) -> {
            Column intPk = schema.singleIntegerPk();
            List<Column> cols = new ArrayList<>();
            for (Column col : schema.columns) {
                if (col.generated) continue;
                if (intPk != null && col.name.equals(intPk.name)) continue;
                cols.add(col);
            }
            List<Cell> binds = new ArrayList<>();
            String where = identityWhere(schema, row, binds);
            String sql;
            if (cols.isEmpty()) {
                // Only an autoincrement key: verify the source row
                // still exists, then insert a fresh default row.
                android.database.sqlite.SQLiteStatement exists =
                        db.compileStatement("SELECT COUNT(*) FROM "
                                + quoteIdent(table) + " WHERE " + where);
                try {
                    for (int i = 0; i < binds.size(); i++) {
                        bindCell(exists, i + 1, binds.get(i));
                    }
                    requireOneRow((int) exists.simpleQueryForLong(),
                            "duplicated");
                } finally {
                    exists.close();
                }
                sql = "INSERT INTO " + quoteIdent(table)
                        + " DEFAULT VALUES";
                binds.clear();
            } else {
                StringBuilder names = new StringBuilder();
                for (int i = 0; i < cols.size(); i++) {
                    if (i > 0) names.append(", ");
                    names.append(quoteIdent(cols.get(i).name));
                }
                sql = "INSERT INTO " + quoteIdent(table) + " (" + names
                        + ") SELECT " + names + " FROM "
                        + quoteIdent(table) + " WHERE " + where;
            }
            android.database.sqlite.SQLiteStatement stmt =
                    db.compileStatement(sql);
            try {
                for (int i = 0; i < binds.size(); i++) {
                    bindCell(stmt, i + 1, binds.get(i));
                }
                requireOneRow(stmt.executeUpdateDelete(), "duplicated");
            } finally {
                stmt.close();
            }
            return null;
        });
    }
}
