package com.j4k.leafhost;

import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Bot storage: filesDir/bots/<id>/ {main.py|index.js|index.ts|main.php|
 * main.go|bot.jar, bot.json, env.properties, data.db, logs.txt}.
 * Languages: python + node/typescript run locally; java runs dex jars;
 * php runs the bundled PHP CLI (jniLibs libphp.so, see PhpRunner);
 * go runs a prebuilt Android binary via the system linker (GoRunner).
 */
public final class BotStore {
    private BotStore() {}

    public static final class Bot {
        public String id;
        public String name;
        public String platform;   // Telegram / Discord / Custom
        public String template;
        public String language;   // python / node / typescript / java / php / go
        public String entry;      // relative entry path, e.g. src/index.js
        public long createdAt;
        public File dir;
        public File mainPy() { return new File(dir, "main.py"); }
        public File mainFile() {
            if (entry != null && !entry.isEmpty()) {
                File ef = new File(dir, entry);
                if (ef.isFile()) return ef;
            }
            String[] names = {"main.py", "bot.py", "app.py", "run.py", "index.ts",
                    "index.js", "bot.js", "main.js", "main.php", "index.php",
                    "bot.php", "main.go", "bot", "main", "bot.jar",
                    "src/main.py", "src/index.ts", "src/index.js"};
            // Prefer the file matching the declared language.
            String want = "node".equals(language) ? "index.js"
                    : "typescript".equals(language) ? "index.ts"
                    : "php".equals(language) ? "main.php"
                    : "go".equals(language) ? "main.go"
                    : "java".equals(language) ? "bot.jar" : "main.py";
            File f = new File(dir, want);
            if (f.exists()) return f;
            for (String n : names) { File c = new File(dir, n); if (c.exists()) return c; }
            return f;
        }
        public String languageLabel() {
            if ("node".equals(language)) return "Node.js";
            if ("typescript".equals(language)) return "TypeScript";
            if ("java".equals(language)) return "Java";
            if ("php".equals(language)) return "PHP";
            if ("go".equals(language)) return "Go";
            return "Python";
        }
        public boolean runtimeReady() {
            // PHP readiness also depends on libphp.so being bundled for
            // this device ABI; BotEngine.start checks that exactly.
            // Go readiness needs a prebuilt binary; checked at start.
            return "python".equals(language) || "node".equals(language)
                    || "typescript".equals(language) || "java".equals(language)
                    || "php".equals(language) || "go".equals(language);
        }
        public File dbFile() { return new File(dir, "data.db"); }
    }

    public static File botsRoot(Context c) {
        File f = new File(c.getFilesDir(), "bots");
        if (!f.exists()) f.mkdirs();
        return f;
    }

    public static List<Bot> list(Context c) {
        List<Bot> out = new ArrayList<>();
        File[] dirs = botsRoot(c).listFiles();
        if (dirs == null) return out;
        for (File d : dirs) {
            if (!d.isDirectory()) continue;
            Bot b = read(d);
            if (b != null) out.add(b);
        }
        out.sort((a, b) -> Long.compare(a.createdAt, b.createdAt));
        return out;
    }

    public static Bot get(Context c, String id) {
        if (id == null) return null;
        return read(new File(botsRoot(c), id));
    }

    private static Bot read(File dir) {
        try {
            File meta = new File(dir, "bot.json");
            if (!meta.isFile()) return null;
            JSONObject j = new JSONObject(readText(meta));
            Bot b = new Bot();
            b.id = dir.getName();
            b.dir = dir;
            b.name = j.optString("name", "Bot");
            b.platform = j.optString("platform", "");
            if (!"Telegram".equals(b.platform) && !"Discord".equals(b.platform)) {
                // Backward compatible: old bots stored a language here.
                String tpl = j.optString("template", "");
                b.platform = tpl.startsWith("telegram") ? "Telegram"
                        : tpl.startsWith("discord") ? "Discord" : "Custom";
            }
            b.template = j.optString("template", "blank");
            b.language = j.optString("language", "");
            if (b.language.isEmpty()) b.language = detectLanguage(dir); // V0.1 compat
            b.entry = j.optString("entry", "");
            if (b.entry.isEmpty() || !new File(dir, b.entry).isFile()) {
                b.entry = detectEntry(dir, b.language);
            }
            b.createdAt = j.optLong("createdAt", dir.lastModified());
            return b;
        } catch (Exception e) {
            return null;
        }
    }

    public static Bot create(Context c, String name, String platform, String template, String code) throws Exception {
        return create(c, name, platform, template, "python", code);
    }

    public static Bot create(Context c, String name, String platform, String template,
                             String language, String code) throws Exception {
        String id = "bot-" + UUID.randomUUID().toString().substring(0, 8);
        File dir = new File(botsRoot(c), id);
        dir.mkdirs();
        JSONObject j = new JSONObject();
        j.put("name", name);
        j.put("platform", platform);
        j.put("template", template);
        j.put("language", language);
        j.put("entry", mainFileName(language));
        j.put("createdAt", System.currentTimeMillis());
        writeText(new File(dir, "bot.json"), j.toString(2));
        writeText(new File(dir, mainFileName(language)), code);
        writeText(new File(dir, "env.properties"), defaultEnv(template));
        ensureDb(dir);
        Bot created = read(dir);
        // A token pasted directly into code is accepted and moved to
        // the bot environment (.env) automatically.
        if (created != null) {
            try { TokenMigrator.migrate(created); } catch (Exception ignored) {}
        }
        return read(dir);
    }

    public static Bot duplicate(Context c, Bot src) throws Exception {
        Bot copy = create(c, src.name + " copy", src.platform, src.template,
                src.language, "");
        copyTree(src.dir, copy.dir);
        // Restore identity files for the copy (create() wrote fresh ones,
        // copyTree overwrote bot.json with the source identity).
        JSONObject j = new JSONObject(readText(new File(copy.dir, "bot.json")));
        j.put("name", src.name + " copy");
        j.put("createdAt", System.currentTimeMillis());
        writeText(new File(copy.dir, "bot.json"), j.toString(2));
        new File(copy.dir, "logs.txt").delete();
        new File(copy.dir, HealthMonitor.HEALTH_FILE).delete();
        HealthMonitor.invalidate(copy.id);
        new File(copy.dir, ".stop").delete();
        new File(copy.dir, ".restart").delete();
        Bot duplicated = read(copy.dir);
        if (duplicated != null) {
            try { TokenMigrator.migrate(duplicated); } catch (Exception ignored) {}
        }
        return read(copy.dir);
    }

    private static void copyTree(File from, File to) throws Exception {
        File[] kids = from.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (isSkippedDir(k.getName()) && k.isDirectory()) continue;
            File dest = new File(to, k.getName());
            if (k.isDirectory()) { dest.mkdirs(); copyTree(k, dest); }
            else {
                if (dest.getParentFile() != null) dest.getParentFile().mkdirs();
                try (FileInputStream in = new FileInputStream(k);
                     FileOutputStream out = new FileOutputStream(dest)) {
                    byte[] buf = new byte[8192]; int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
            }
        }
    }

    public static boolean isSkippedDir(String name) {
        return "__MACOSX".equals(name) || ".git".equals(name)
                || "node_modules".equals(name)
                || PipInstaller.PACKAGES_DIR.equals(name)
                || ".leafhost-build".equals(name) || ".dex-opt".equals(name)
                || "__pycache__".equals(name) || ".venv".equals(name)
                || "venv".equals(name) || ".idea".equals(name);
    }

    public static void delete(Bot b) {
        deleteRec(b.dir);
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRec(k);
        f.delete();
    }

    public static void ensureDb(File botDir) {
        try {
            android.database.sqlite.SQLiteDatabase db =
                    android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(
                            new File(botDir, "data.db"), null);
            db.execSQL("CREATE TABLE IF NOT EXISTS leafhost_meta (key TEXT PRIMARY KEY, value TEXT)");
            db.execSQL("INSERT OR IGNORE INTO leafhost_meta(key,value) VALUES('created_by','LeafHost V0.2')");
            db.close();
        } catch (Exception ignored) {}
    }

    public static String mainFileName(String language) {
        if ("node".equals(language)) return "index.js";
        if ("typescript".equals(language)) return "index.ts";
        if ("php".equals(language)) return "main.php";
        if ("go".equals(language)) return "main.go";
        if ("java".equals(language)) return "bot.jar";
        return "main.py";
    }

    public static String detectLanguage(File dir) {
        if (new File(dir, "index.ts").exists()) return "typescript";
        if (new File(dir, "index.js").exists()) return "node";
        if (new File(dir, "package.json").exists()) return "node";
        if (new File(dir, "main.php").exists()
                || new File(dir, "index.php").exists()
                || new File(dir, "bot.php").exists()) return "php";
        if (new File(dir, "main.go").exists()
                || GoRunner.isElf(new File(dir, "bot"))
                || GoRunner.isElf(new File(dir, "main"))) return "go";
        if (new File(dir, "bot.jar").exists()) return "java";
        return "python";
    }

    public static String languageForFile(String name) {
        String n = name == null ? "" : name.toLowerCase();
        if (n.endsWith(".ts")) return "typescript";
        if (n.endsWith(".js") || n.endsWith(".mjs") || n.endsWith(".cjs")) return "node";
        if (n.endsWith(".php")) return "php";
        if (n.endsWith(".go")) return "go";
        String base = n.substring(n.lastIndexOf('/') + 1);
        if (base.equals("bot") || base.equals("main") || base.equals("app")
                || base.equals("bot.bin") || base.equals("main.bin")) {
            return "go"; // prebuilt Go binary entry
        }
        if (n.endsWith(".jar")) return "java";
        return "python";
    }

    // ---- env ------------------------------------------------------------

    public static String defaultEnv(String template) {
        String tpl = template == null ? "" : template;
        if (tpl.startsWith("telegram"))
            return "# Telegram bot token from @BotFather\nBOT_TOKEN=\n";
        if (tpl.startsWith("discord"))
            return "# Discord bot token from the Developer Portal\nBOT_TOKEN=\n"
                    + "# Optional: channel webhook URL\nDISCORD_WEBHOOK_URL=\n";
        return "# KEY=VALUE per line\nBOT_TOKEN=\n";
    }

    public static Map<String, String> readEnv(Bot b) {
        Map<String, String> map = new LinkedHashMap<>();
        try {
            String text = readText(new File(b.dir, "env.properties"));
            for (String line : text.split("\n")) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int eq = line.indexOf('=');
                if (eq > 0) map.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
            }
        } catch (Exception ignored) {}
        return map;
    }

    public static String envJson(Bot b) {
        return new JSONObject(readEnv(b)).toString();
    }

    // ---- structured projects: detection --------------------------------

    /** Result of analysing a bot project (zip contents or folder). */
    public static final class ProjectInfo {
        public String language = "python";
        public String platform = "Custom";
        public String entry = "";
        public int fileCount;
        public int folderCount;
        public int skipped;
        public long totalBytes;
        public boolean hasRequirements;
        public boolean hasPackageJson;
        public boolean hasComposerJson;
        public boolean hasGoMod;
        public boolean hasGoBinary;
        public boolean hasEnv;
        public boolean wrapperStripped;
        /** Database files found in the project (root or data/ first). */
        public final java.util.List<String> databases = new ArrayList<>();
        /** Database chosen to become the bot's main data.db, or "". */
        public String mainDatabase = "";
        public String summary() {
            return fileCount + " files, " + folderCount + " folders\n"
                    + "Platform: " + platform + "\n"
                    + "Language: " + language + "\n"
                    + "Entry file: " + (entry.isEmpty() ? "not detected" : entry) + "\n"
                    + "requirements.txt: " + (hasRequirements ? "found" : "no") + "\n"
                    + "package.json: " + (hasPackageJson ? "found" : "no") + "\n"
                    + "composer.json: " + (hasComposerJson
                        ? "found (vendor/ installs on first start if missing)"
                        : "no") + "\n"
                    + "Go: " + (hasGoBinary ? "prebuilt binary found"
                        : hasGoMod ? "source only (cross-compile to a "
                            + "binary named bot; see README guidance)"
                        : "no") + "\n"
                    + ".env file: " + (hasEnv
                        ? "found (imported to Env tab, values masked in logs)" : "no")
                    + (databases.isEmpty() ? "\nDatabase: none in zip"
                        : "\nDatabase: " + String.join(", ", databases)
                            + (mainDatabase.isEmpty() ? ""
                                : " (\"" + mainDatabase
                                    + "\" becomes the bot database data.db)"))
                    + (skipped > 0 ? "\nSkipped " + skipped
                        + " generated/VCS entries (node_modules, .git, caches); "
                        + "reinstall packages in the Pkgs tab." : "")
                    + (wrapperStripped ? "\nTop-level wrapper folder removed." : "");
        }
    }

    public static final class ZipImport {
        public final Map<String, byte[]> files = new LinkedHashMap<>();
        public ProjectInfo info = new ProjectInfo();
        public String botName = "Imported Bot";
        /** True when the zip is a LeafHost backup (manifest found). */
        public boolean isLeafHostBackup;
        /** bot-backup / all-bots-backup / "" for a plain project zip. */
        public String backupKind = "";
        public String backupBotId = "";
        /** Import the detected database as the bot's main data.db. */
        public boolean useDatabaseAsMain = true;
    }

    private static final String[] ENTRY_CANDIDATES = {
            "main.py", "bot.py", "app.py", "run.py", "__main__.py",
            "index.js", "bot.js", "main.js", "app.js", "server.js",
            "index.ts", "bot.ts", "main.ts", "app.ts",
            "src/main.py", "src/bot.py", "src/app.py",
            "src/index.js", "src/bot.js", "src/main.js",
            "src/index.ts", "src/bot.ts", "src/main.ts",
            "app/main.py", "app/index.js", "bot/main.py", "bot/index.js",
            "main.php", "index.php", "bot.php", "src/main.php",
            "src/index.php", "main.go", "cmd/main.go", "bot", "main",
            "bot.jar", "main.jar"};

    /** Candidate entry files present in a project folder, best first. */
    public static List<String> candidateEntries(File dir) {
        List<String> out = new ArrayList<>();
        for (String cand : ENTRY_CANDIDATES) {
            if (new File(dir, cand).isFile()) out.add(cand);
        }
        // Any other shallow code file can be chosen manually.
        collectCandidates(dir, dir, 0, out);
        return out;
    }

    private static void collectCandidates(File root, File dir, int depth,
                                          List<String> out) {
        if (depth > 3 || out.size() >= 40) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isDirectory()) {
                if (!isSkippedDir(k.getName())) collectCandidates(root, k, depth + 1, out);
            } else {
                String n = k.getName().toLowerCase();
                if (n.endsWith(".py") || n.endsWith(".js") || n.endsWith(".mjs")
                        || n.endsWith(".cjs") || n.endsWith(".ts")
                        || n.endsWith(".php") || n.endsWith(".go")
                        || n.endsWith(".jar")) {
                    String rel = root.toURI().relativize(k.toURI()).getPath();
                    if (!out.contains(rel)) out.add(rel);
                }
            }
        }
    }

    public static String detectEntry(File dir, String language) {
        // package.json main / scripts.start, Procfile first.
        String fromManifest = manifestEntry(readFileQuiet(new File(dir, "package.json")),
                readFileQuiet(new File(dir, "Procfile")));
        if (!fromManifest.isEmpty() && new File(dir, fromManifest).isFile()) {
            return fromManifest;
        }
        for (String cand : ENTRY_CANDIDATES) {
            if (new File(dir, cand).isFile()
                    && (language == null || language.isEmpty()
                        || languageForFile(cand).equals(language))) return cand;
        }
        List<String> cands = candidateEntries(dir);
        return cands.isEmpty() ? mainFileName(language == null ? "python" : language)
                : cands.get(0);
    }

    private static String readFileQuiet(File f) {
        try { return f.isFile() ? readText(f) : ""; } catch (Exception e) { return ""; }
    }

    /** Entry from package.json (main, scripts.start) or Procfile. */
    static String manifestEntry(String packageJson, String procfile) {
        try {
            if (packageJson != null && !packageJson.trim().isEmpty()) {
                JSONObject j = new JSONObject(packageJson);
                String main = j.optString("main", "").trim();
                if (!main.isEmpty()) return cleanRel(main);
                JSONObject scripts = j.optJSONObject("scripts");
                if (scripts != null) {
                    String start = scripts.optString("start", "");
                    String f = fileFromCommand(start);
                    if (!f.isEmpty()) return f;
                }
            }
        } catch (Exception ignored) {}
        if (procfile != null) {
            for (String line : procfile.split("\n")) {
                String s = line.trim();
                int colon = s.indexOf(':');
                if (colon > 0) {
                    String f = fileFromCommand(s.substring(colon + 1));
                    if (!f.isEmpty()) return f;
                }
            }
        }
        return "";
    }

    private static String fileFromCommand(String cmd) {
        if (cmd == null) return "";
        for (String tok : cmd.trim().split("\\s+")) {
            String s = cleanRel(tok.replace("\"", "").replace("'", ""));
            String l = s.toLowerCase();
            if (l.endsWith(".py") || l.endsWith(".js") || l.endsWith(".mjs")
                    || l.endsWith(".cjs") || l.endsWith(".ts")
                    || l.endsWith(".php") || l.endsWith(".go")
                    || l.endsWith(".jar")) return s;
        }
        return "";
    }

    private static String cleanRel(String s) {
        String out = s == null ? "" : s.trim().replace('\\', '/');
        while (out.startsWith("./")) out = out.substring(2);
        while (out.startsWith("/")) out = out.substring(1);
        return out;
    }

    /** 0 = root data.db, 1 = data/data.db, 2 = other db at root/data/. */
    private static int dbRank(String rel) {
        String r = rel.toLowerCase();
        if (r.equals("data.db")) return 0;
        if (r.equals("data/data.db")) return 1;
        if (!r.contains("/") || r.startsWith("data/")) return 2;
        return 3;
    }

    /** Detect language/platform/entry from a rel-path -> bytes map. */
    public static ProjectInfo analyzeProject(Map<String, byte[]> files) {
        ProjectInfo info = new ProjectInfo();
        info.fileCount = files.size();
        Set<String> folders = new HashSet<>();
        int py = 0, js = 0, ts = 0, php = 0, go = 0;
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            String rel = e.getKey();
            info.totalBytes += e.getValue().length;
            int slash = rel.lastIndexOf('/');
            if (slash > 0) {
                String[] parts = rel.substring(0, slash).split("/");
                StringBuilder acc = new StringBuilder();
                for (String part : parts) {
                    if (acc.length() > 0) acc.append('/');
                    acc.append(part);
                    folders.add(acc.toString());
                }
            }
            String base = rel.substring(slash + 1).toLowerCase();
            if (base.equals("requirements.txt")) info.hasRequirements = true;
            if (base.equals("composer.json")) info.hasComposerJson = true;
            if (base.equals("go.mod")) info.hasGoMod = true;
            if ((base.equals("bot") || base.equals("main"))
                    && e.getValue().length > 4
                    && e.getValue()[0] == 0x7f && e.getValue()[1] == 'E') {
                info.hasGoBinary = true;
            }
            if (base.equals("package.json")) info.hasPackageJson = true;
            if (base.equals(".env") || base.equals("env.properties")) info.hasEnv = true;
            if (DbManager.isDbFileName(base)) info.databases.add(rel);
            if (base.endsWith(".py")) py++;
            else if (base.endsWith(".ts")) ts++;
            else if (base.endsWith(".js") || base.endsWith(".mjs")
                    || base.endsWith(".cjs")) js++;
            else if (base.endsWith(".php")) php++;
            else if (base.endsWith(".go")) go++;
        }
        info.folderCount = folders.size();
        // Prefer root data.db, then data/data.db, then a single database
        // at root or in data/ as the bot's main database.
        info.databases.sort((a, b) -> {
            int ra = dbRank(a), rb = dbRank(b);
            return ra != rb ? Integer.compare(ra, rb)
                    : a.compareToIgnoreCase(b);
        });
        for (String rel : info.databases) {
            if (dbRank(rel) <= 2) { info.mainDatabase = rel; break; }
        }
        if (info.mainDatabase.isEmpty() && info.databases.size() == 1) {
            info.mainDatabase = info.databases.get(0);
        }
        String pkg = textOf(files, "package.json");
        String proc = textOf(files, "Procfile");
        String entry = manifestEntry(pkg, proc);
        if (entry.isEmpty() || !files.containsKey(entry)) {
            entry = "";
            for (String cand : ENTRY_CANDIDATES) {
                if (!files.containsKey(cand)) continue;
                if ((cand.equals("bot") || cand.equals("main"))
                        && !info.hasGoBinary) continue;
                entry = cand; break;
            }
        }
        if (entry.isEmpty()) {
            // Shallowest code file wins.
            int bestDepth = Integer.MAX_VALUE;
            for (String rel : files.keySet()) {
                String l = rel.toLowerCase();
                if (!(l.endsWith(".py") || l.endsWith(".js") || l.endsWith(".ts")
                        || l.endsWith(".php") || l.endsWith(".go")
                        || l.endsWith(".jar"))) continue;
                int depth = rel.split("/").length;
                if (depth < bestDepth) { bestDepth = depth; entry = rel; }
            }
        }
        info.entry = entry;
        if (!entry.isEmpty()) info.language = languageForFile(entry);
        else if (info.hasRequirements || py >= js + ts) info.language = "python";
        else if (ts > 0 && ts >= js) info.language = "typescript";
        else if (js > 0) info.language = "node";
        else if (php > 0) info.language = "php";
        else if (go > 0) info.language = "go";
        StringBuilder scan = new StringBuilder();
        scan.append(textOf(files, entry)).append('\n')
                .append(textOf(files, "requirements.txt")).append('\n')
                .append(pkg).append('\n').append(textOf(files, "README.md"));
        info.platform = guessPlatform(scan.toString(), info.language);
        return info;
    }

    private static String textOf(Map<String, byte[]> files, String rel) {
        byte[] data = rel == null ? null : files.get(rel);
        if (data == null) {
            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                if (e.getKey().endsWith("/" + rel)) { data = e.getValue(); break; }
            }
        }
        if (data == null) return "";
        int len = Math.min(data.length, 65536);
        return new String(data, 0, len, StandardCharsets.UTF_8);
    }

    // ---- import / export --------------------------------------------------

    /** Analyse a .zip project without creating anything (for the summary). */
    public static ZipImport analyzeZip(String displayName, byte[] zipBytes)
            throws Exception {
        ZipImport imp = new ZipImport();
        imp.botName = displayName == null ? "Imported Bot"
                : displayName.replaceAll("(?i)\\.zip$", "");
        Map<String, byte[]> raw = new LinkedHashMap<>();
        int skipped = 0;
        ZipInputStream zip = new ZipInputStream(
                new java.io.ByteArrayInputStream(zipBytes));
        ZipEntry entry;
        long total = 0;
        int count = 0;
        while ((entry = zip.getNextEntry()) != null) {
            String name = entry.getName().replace('\\', '/');
            if (entry.isDirectory()) continue;
            if (++count > 5000) throw new Exception("Zip has too many files (5000 limit)");
            // Zip-slip protection: reject absolute and parent-escaping paths.
            if (name.startsWith("/") || name.contains("../")
                    || name.endsWith("/..") || name.matches("^[A-Za-z]:.*")) {
                throw new Exception("Zip contains an unsafe path: " + name);
            }
            String[] parts = name.split("/");
            boolean skip = false;
            for (String part : parts) if (isSkippedDir(part)) { skip = true; break; }
            if (skip || name.endsWith(".DS_Store")) { skipped++; continue; }
            byte[] data = readAll(zip, 20 * 1024 * 1024);
            total += data.length;
            if (total > 100L * 1024 * 1024) {
                throw new Exception("Zip too large (100 MB uncompressed limit)");
            }
            raw.put(name, data);
        }
        zip.close();
        if (raw.isEmpty()) throw new Exception("Zip is empty");
        // Strip a single top-level wrapper folder (GitHub zip style).
        String wrapper = null;
        boolean allWrapped = true;
        for (String k : raw.keySet()) {
            int slash = k.indexOf('/');
            if (slash <= 0) { allWrapped = false; break; }
            String top = k.substring(0, slash);
            if (wrapper == null) wrapper = top;
            else if (!wrapper.equals(top)) { allWrapped = false; break; }
        }
        if (allWrapped && wrapper != null) {
            for (Map.Entry<String, byte[]> e : raw.entrySet()) {
                imp.files.put(e.getKey().substring(wrapper.length() + 1),
                        e.getValue());
            }
            imp.info.wrapperStripped = true;
            if (imp.botName.equalsIgnoreCase("Imported Bot")
                    || imp.botName.isEmpty()) imp.botName = wrapper;
        } else {
            imp.files.putAll(raw);
        }
        // LeafHost backup manifest: name/kind come from the manifest,
        // and the manifest files themselves are not project files.
        for (String manifestName : new String[]{
                BackupManager.MANIFEST_NAME,
                BackupManager.LEGACY_MANIFEST_NAME}) {
            byte[] rawManifest = imp.files.get(manifestName);
            if (rawManifest == null) continue;
            try {
                JSONObject meta = new JSONObject(new String(rawManifest,
                        StandardCharsets.UTF_8));
                if ("LeafHost".equals(meta.optString("app"))) {
                    imp.isLeafHostBackup = true;
                    imp.backupKind = meta.optString("kind", "all-bots-backup");
                    JSONObject bot = meta.optJSONObject("bot");
                    if (bot != null) {
                        imp.backupBotId = bot.optString("id", "");
                        String name = bot.optString("name", "");
                        if (!name.isEmpty()) imp.botName = name;
                    }
                }
            } catch (Exception ignored) {}
            imp.files.remove(manifestName);
        }
        ProjectInfo info = analyzeProject(imp.files);
        info.skipped = skipped;
        info.wrapperStripped = imp.info.wrapperStripped;
        imp.info = info;
        if (info.entry.isEmpty()) {
            throw new Exception("No entry file detected in zip. Expected "
                    + "main.py / bot.py / app.py, index.js / bot.js, "
                    + "main.php / index.php, main.go or a prebuilt Go "
                    + "binary named bot, src/index.*, package.json "
                    + "main, or a Procfile.");
        }
        return imp;
    }

    /** Create a bot from an analysed zip, preserving the full structure. */
    public static Bot importZip(Context c, ZipImport imp) throws Exception {
        ProjectInfo info = imp.info;
        Bot bot = create(c, imp.botName, info.platform, "imported",
                info.language, "");
        // Remove the placeholder entry create() wrote if the real entry
        // has a different name, so detection stays accurate.
        String placeholder = mainFileName(info.language);
        if (!placeholder.equals(info.entry)) {
            new File(bot.dir, placeholder).delete();
        }
        String envFromDotEnv = null;
        for (Map.Entry<String, byte[]> e : imp.files.entrySet()) {
            String rel = e.getKey();
            if (rel.equals("bot.json")) continue; // LeafHost identity wins
            if (rel.equals(HealthMonitor.HEALTH_FILE)
                    || rel.equals(BackupManager.MANIFEST_NAME)
                    || rel.equals(BackupManager.LEGACY_MANIFEST_NAME)
                    || rel.toLowerCase(Locale.US).endsWith(".bak")) continue;
            File out = safeResolve(bot, rel);
            if (out == null) continue;
            if (out.getParentFile() != null) out.getParentFile().mkdirs();
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(e.getValue());
            }
            if (rel.equals(".env")) {
                envFromDotEnv = new String(e.getValue(), StandardCharsets.UTF_8);
            }
        }
        // .env becomes the Env tab source (masked in logs, never uploaded).
        if (envFromDotEnv != null
                && !imp.files.containsKey("env.properties")) {
            writeText(new File(bot.dir, "env.properties"),
                    "# Imported from .env in your zip. Values are masked in logs.\n"
                            + envFromDotEnv);
        }
        setEntry(c, bot, info.entry);
        // A database inside the zip becomes the bot's main data.db when
        // chosen (validated first; an invalid file stays a plain file).
        if (imp.useDatabaseAsMain && !info.mainDatabase.isEmpty()
                && !info.mainDatabase.equals("data.db")) {
            byte[] dbBytes = imp.files.get(info.mainDatabase);
            if (dbBytes != null && DbManager.hasSqliteHeader(dbBytes)) {
                File tmp = new File(bot.dir, ".import-db.tmp");
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(dbBytes);
                }
                try {
                    DbManager.inspect(tmp);
                    DbManager.copyFile(tmp, bot.dbFile());
                } catch (Exception ignored) {
                    // Not a healthy SQLite file: keep it as a plain file
                    // and fall through to a fresh data.db below.
                    new File(bot.dir, "data.db").delete();
                } finally {
                    tmp.delete();
                }
            }
        }
        if (!new File(bot.dir, "data.db").isFile()) ensureDb(bot.dir);
        Bot imported = get(c, bot.id);
        if (imported != null) {
            try { TokenMigrator.migrate(imported); } catch (Exception ignored) {}
        }
        return get(c, bot.id);
    }

    /** Import .py/.js/.ts/.php/.go/.jar or a structured .zip project. */
    public static Bot importBot(Context c, String displayName, InputStream in)
            throws Exception {
        String lower = displayName == null ? "" : displayName.toLowerCase();
        if (lower.endsWith(".zip")) {
            byte[] bytes = readAll(in, 100 * 1024 * 1024);
            return importZip(c, analyzeZip(displayName, bytes));
        }
        String language = languageForFile(lower);
        String botName = displayName == null ? "Imported Bot"
                : displayName.replaceAll("(?i)\\.(py|js|mjs|cjs|ts|php|go|jar|bin)$", "");
        if ("go".equals(language)
                && !lower.endsWith(".go")) {
            // Prebuilt Go binary import: keep the bytes exactly.
            Bot bot = create(c, botName, "Custom", "imported", language, "");
            new File(bot.dir, "main.go").delete();
            FileOutputStream fos = new FileOutputStream(new File(bot.dir, "bot"));
            fos.write(readAll(in, 60 * 1024 * 1024));
            fos.close();
            setEntry(c, bot, "bot");
            return get(c, bot.id);
        }
        if ("java".equals(language)) {
            Bot bot = create(c, botName, "Custom", "imported", language, "");
            FileOutputStream fos = new FileOutputStream(bot.mainFile());
            fos.write(readAll(in, 30 * 1024 * 1024));
            fos.close();
            return bot;
        }
        String code = new String(readAll(in, 5 * 1024 * 1024), StandardCharsets.UTF_8);
        return create(c, botName, guessPlatform(code, language), "imported", language, code);
    }

    private static String guessPlatform(String code, String language) {
        String s = code == null ? "" : code.toLowerCase();
        if (s.contains("api.telegram.org") || s.contains("telegram")
                || s.contains("telegraf") || s.contains("aiogram")
                || s.contains("pyrogram") || s.contains("telethon")) return "Telegram";
        if (s.contains("discord")) return "Discord";
        return "Custom";
    }

    /** Persist the chosen entry file (and its language) in bot.json. */
    public static void setEntry(Context c, Bot bot, String rel) throws Exception {
        File meta = new File(bot.dir, "bot.json");
        JSONObject j = new JSONObject(readText(meta));
        j.put("entry", rel);
        j.put("language", languageForFile(rel));
        writeText(meta, j.toString(2));
        bot.entry = rel;
        bot.language = languageForFile(rel);
    }

    // ---- file manager helpers ----------------------------------------------

    /** Resolve a project-relative path, or null if it escapes the bot dir. */
    public static File safeResolve(Bot bot, String rel) {
        try {
            String clean = cleanRel(rel);
            if (clean.isEmpty() || clean.contains("../")
                    || clean.endsWith("/..")) return null;
            File out = new File(bot.dir, clean);
            String root = bot.dir.getCanonicalPath();
            String path = out.getCanonicalPath();
            return (path.equals(root) || path.startsWith(root + File.separator))
                    ? out : null;
        } catch (Exception e) {
            return null;
        }
    }

    public static String relPath(Bot bot, File f) {
        return bot.dir.toURI().relativize(f.toURI()).getPath();
    }

    public static boolean isTextFile(File f) {
        String n = f.getName().toLowerCase();
        String[] ext = {".py", ".js", ".mjs", ".cjs", ".ts", ".json", ".txt",
                ".md", ".env", ".properties", ".yml", ".yaml", ".toml", ".ini",
                ".cfg", ".php", ".go", ".java", ".html", ".css", ".xml", ".csv", ".sh",
                ".gitignore", ".gitkeep"};
        for (String e : ext) if (n.endsWith(e)) return true;
        return n.equals("procfile") || n.equals("dockerfile")
                || n.equals("requirements.txt") || n.equals(".env");
    }

    public static void deletePath(File f) { deleteRec(f); }

    // ---- export -------------------------------------------------------------

    public static void exportZip(Bot b, OutputStream out) throws Exception {
        exportZip(b, out, false, false);
    }

    /** Export preserving structure. Env secrets and data.db are excluded
     *  unless explicitly included; installed packages never export. */
    public static void exportZip(Bot b, OutputStream out,
                                 boolean includeEnv, boolean includeDb)
            throws Exception {
        ZipOutputStream zip = new ZipOutputStream(out);
        zipDir(zip, b.dir, "", includeEnv, includeDb);
        zip.close();
    }

    private static void zipDir(ZipOutputStream zip, File dir, String prefix,
                               boolean includeEnv, boolean includeDb)
            throws Exception {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            String rel = prefix + k.getName();
            if (k.isDirectory()) {
                if (isSkippedDir(k.getName()) || "libs".equals(k.getName())) continue;
                zipDir(zip, k, rel + "/", includeEnv, includeDb);
            } else {
                String n = k.getName();
                if (n.equals("logs.txt") || n.equals("logs.1.txt")
                        || n.equals(".stop") || n.equals(".restart")
                        || n.equals(HealthMonitor.HEALTH_FILE)
                        || n.equals("data.db-journal")
                        || n.equals("data.db-wal")
                        || n.equals("data.db-shm")) continue;
                // .bak files may contain a migrated hardcoded secret in
                // the original source; never export them.
                if (n.toLowerCase(Locale.US).endsWith(".bak")) continue;
                if (!includeEnv && (n.equals("env.properties")
                        || n.equals(".env"))) continue;
                if (!includeDb && (n.equals("data.db")
                        || n.equals("data.db-journal"))) continue;
                zip.putNextEntry(new ZipEntry(rel));
                try (FileInputStream fis = new FileInputStream(k)) {
                    byte[] buf = new byte[8192];
                    int n2;
                    while ((n2 = fis.read(buf)) > 0) zip.write(buf, 0, n2);
                }
                zip.closeEntry();
            }
        }
    }

    /** Structured starter folders for wizard-created bots. */
    public static void addStructuredTemplate(Bot bot) {
        try {
            new File(bot.dir, "data").mkdirs();
            writeText(new File(bot.dir, "data/.gitkeep"), "");
            if ("python".equals(bot.language)) {
                new File(bot.dir, "handlers").mkdirs();
                new File(bot.dir, "utils").mkdirs();
                writeText(new File(bot.dir, "handlers/__init__.py"),
                        "# Put command/message handlers in this package.\n"
                        + "# Example: from handlers.start import start_handler\n");
                writeText(new File(bot.dir, "handlers/start.py"),
                        "# Example handler module. Import it from main.py.\n"
                        + "WELCOME = 'Welcome. This bot runs locally with LeafHost.'\n");
                writeText(new File(bot.dir, "utils/__init__.py"), "");
                writeText(new File(bot.dir, "utils/text.py"),
                        "# Shared helpers live here.\n"
                        + "def clean(text):\n    return (text or '').strip()\n");
                if (!new File(bot.dir, "requirements.txt").exists()) {
                    writeText(new File(bot.dir, "requirements.txt"),
                            "# Add pip packages here, then install from the Pkgs tab.\n");
                }
            } else if ("php".equals(bot.language)) {
                new File(bot.dir, "src").mkdirs();
                writeText(new File(bot.dir, "src/.gitkeep"), "");
                if (!new File(bot.dir, "composer.json").exists()) {
                    writeText(new File(bot.dir, "composer.json"),
                            "{\n  \"name\": \"leafhost/php-bot\",\n"
                            + "  \"require\": {},\n"
                            + "  \"autoload\": { \"psr-4\": "
                            + "{ \"Bot\\\\\": \"src/\" } }\n}\n");
                }
            } else if ("go".equals(bot.language)) {
                new File(bot.dir, "internal").mkdirs();
                writeText(new File(bot.dir, "internal/.gitkeep"), "");
                if (!new File(bot.dir, "go.mod").exists()) {
                    writeText(new File(bot.dir, "go.mod"),
                            "module leafhost-bot\n\ngo 1.22\n");
                }
                if (!new File(bot.dir, "README.md").exists()) {
                    writeText(new File(bot.dir, "README.md"), GO_README);
                }
            } else if ("node".equals(bot.language)
                    || "typescript".equals(bot.language)) {
                boolean ts = "typescript".equals(bot.language);
                new File(bot.dir, "src/commands").mkdirs();
                new File(bot.dir, "src/utils").mkdirs();
                writeText(new File(bot.dir, "src/commands/hello." + (ts ? "ts" : "js")),
                        "// Example command module. Require it from the entry file.\n"
                        + "module.exports = { text: 'Hello from LeafHost.' };\n");
                writeText(new File(bot.dir, "src/utils/text." + (ts ? "ts" : "js")),
                        "// Shared helpers live here.\n"
                        + "module.exports = { clean: (s) => String(s || '').trim() };\n");
                if (!new File(bot.dir, "package.json").exists()) {
                    writeText(new File(bot.dir, "package.json"),
                            "{\n  \"name\": \"leafhost-bot\",\n  \"private\": true,\n"
                            + "  \"main\": \"" + bot.entry + "\",\n"
                            + "  \"scripts\": { \"start\": \"node " + bot.entry + "\" }\n}\n");
                }
            }
        } catch (Exception ignored) {}
    }

    // ---- io helpers -------------------------------------------------------

    public static String readText(File f) throws Exception {
        FileInputStream fis = new FileInputStream(f);
        byte[] data = readAll(fis, 10 * 1024 * 1024);
        fis.close();
        return new String(data, StandardCharsets.UTF_8);
    }

    public static void writeText(File f, String text) throws Exception {
        FileOutputStream fos = new FileOutputStream(f);
        fos.write(text.getBytes(StandardCharsets.UTF_8));
        fos.close();
    }

    public static byte[] readAll(InputStream in, int cap) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            if (out.size() > cap) throw new Exception("File too large");
        }
        return out.toByteArray();
    }

    public static long dirSize(File dir) {
        long total = 0;
        File[] kids = dir == null ? null : dir.listFiles();
        if (kids == null) return 0;
        for (File k : kids) total += k.isDirectory() ? dirSize(k) : k.length();
        return total;
    }

    public static String humanSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / 1048576.0);
        return String.format("%.2f GB", bytes / 1073741824.0);
    }

    // ---- templates (stdlib only) -------------------------------------------

    /** Wizard mapping: platform + language to a matching template. */
    public static String templateFor(String platform, String language) {
        String p = "Telegram".equals(platform) ? "telegram"
                : "Discord".equals(platform) ? "discord" : "custom";
        String l = language == null ? "python" : language;
        if ("node".equals(l)) return p + "-node";
        if ("typescript".equals(l)) return p + "-ts";
        if ("java".equals(l)) return p + "-java";
        if ("php".equals(l)) return p + "-php";
        if ("go".equals(l)) return p + "-go";
        return p + "-python";
    }

    public static String templateCode(String template) {
        String tpl = template == null ? "" : template;
        switch (tpl) {
            case "telegram": case "telegram-python": return TELEGRAM;
            case "discord": case "discord-python": return DISCORD;
            case "echo": case "custom-python": return ECHO;
            case "blank": return BLANK;
            case "telegram-node": return TELEGRAM_NODE;
            case "discord-node": return DISCORD_NODE;
            case "echo-node": case "custom-node": return ECHO_NODE;
            case "blank-node": return BLANK_NODE;
            case "telegram-ts": return TELEGRAM_TS;
            case "discord-ts": return DISCORD_TS;
            case "custom-ts": case "echo-ts": return ECHO_TS;
            case "telegram-php": return TELEGRAM_PHP;
            case "discord-php": return DISCORD_PHP;
            case "custom-php": return CUSTOM_PHP;
            case "telegram-go": return TELEGRAM_GO;
            case "discord-go": return DISCORD_GO;
            case "custom-go": return CUSTOM_GO;
            default:
                if (tpl.endsWith("-java")) return JAVA_TEMPLATE;
                return BLANK;
        }
    }

    public static String templateLanguage(String template) {
        if (template == null) return "python";
        if (template.endsWith("-ts")) return "typescript";
        if (template.endsWith("-node")) return "node";
        if (template.endsWith("-java")) return "java";
        if (template.endsWith("-php")) return "php";
        if (template.endsWith("-go")) return "go";
        return "python";
    }

    private static final String HEADER =
            "# LeafHost bot - runs locally on this phone.\n"
            + "# Secrets belong in the Env tab (.env). A token pasted into code\n"
            + "# is moved to the environment automatically on save and start.\n"
            + "import os, time\n"
            + "STOP = globals().get('LEAFHOST_STOP')\n"
            + "ENV = globals().get('BOT_ENV', {})\n"
            + "BOT_DIR = globals().get('LEAFHOST_BOT_DIR', os.getcwd())\n"
            + "def env(key, default=''):\n"
            + "    return ENV.get(key) or os.environ.get(key, default)\n"
            + "def should_stop():\n"
            + "    return bool(STOP and STOP.is_set())\n"
            + "def wait_stop(seconds):\n"
            + "    # Sleep that ends the moment LeafHost stops the bot, so\n"
            + "    # Stop/Restart never wait out a long tick interval.\n"
            + "    if STOP is not None:\n"
            + "        return STOP.wait(seconds)\n"
            + "    time.sleep(seconds)\n"
            + "    return False\n"
            + "# Hypersonic performance is built into LeafHost and always on.\n"
            + "PERF = 'hypersonic'\n"
            + "HYPER = True\n"
            + "# Clean first startup: library warnings are not bot errors,\n"
            + "# so they never flood Live Logs as ERROR lines.\n"
            + "import warnings as _warnings\n"
            + "_warnings.filterwarnings('ignore', message='Tasks created via.*')\n"
            + "_warnings.filterwarnings('ignore', category=DeprecationWarning)\n"
            + "# Anti-spam is a Settings choice (Performance). Off = answer\n"
            + "# every message, no cooldown.\n"
            + "ANTI_SPAM = env('LEAFHOST_ANTI_SPAM', '1') != '0'\n"
            + "# Per-user anti-spam cooldown: even if someone spams commands,\n"
            + "# the bot answers each user at most once per interval, so spam\n"
            + "# cannot hammer the Telegram/Discord API rate limits.\n"
            + "_cooldowns = {}\n"
            + "def cooled_down(user_id, seconds=0.25):\n"
            + "    if not ANTI_SPAM:\n"
            + "        return False\n"
            + "    now = time.monotonic()\n"
            + "    if now - _cooldowns.get(user_id, 0) < seconds:\n"
            + "        return True\n"
            + "    _cooldowns[user_id] = now\n"
            + "    if len(_cooldowns) > 10000:\n"
            + "        _cooldowns.clear()\n"
            + "    return False\n"
            + "def open_db(name='data.db'):\n"
            + "    # SQLite tuned for a phone: WAL + NORMAL sync + big cache =\n"
            + "    # fast writes under message spam without corrupting data.\n"
            + "    import sqlite3\n"
            + "    db = sqlite3.connect(os.path.join(BOT_DIR, name),\n"
            + "                         check_same_thread=False)\n"
            + "    db.execute('PRAGMA journal_mode=WAL')\n"
            + "    db.execute('PRAGMA synchronous=NORMAL')\n"
            + "    db.execute('PRAGMA cache_size=-8000')\n"
            + "    db.execute('PRAGMA temp_store=MEMORY')\n"
            + "    db.execute('PRAGMA busy_timeout=5000')\n"
            + "    return db\n\n";

    private static final String TELEGRAM = HEADER
            + "# Telegram bot (python-telegram-bot, bundled with LeafHost).\n"
            + "# Set BOT_TOKEN in the Env tab (token from @BotFather).\n"
            + "import asyncio\n"
            + "from telegram import Update\n"
            + "from telegram.error import Conflict, NetworkError\n"
            + "from telegram.ext import Application, CommandHandler, MessageHandler, filters, ContextTypes\n"
            + "from telegram.request import HTTPXRequest\n"
            + "\n"
            + "TOKEN = env('BOT_TOKEN')\n"
            + "if not TOKEN:\n"
            + "    print('ERROR set BOT_TOKEN in the Env tab first (from @BotFather)')\n"
            + "    raise SystemExit(1)\n"
            + "\n"
            + "# Weak mobile data: generous timeouts so a slow connection does not\n"
            + "# kill replies (defaults are only 5s). Polling gets an even longer\n"
            + "# read timeout because get_updates long-polls for 30s per request.\n"
            + "# Fast fail, fast retry: short connect/pool timeouts mean a\n"
            + "# dead connection is replaced in seconds instead of hanging\n"
            + "# a reply for 30s. Polling keeps a long read timeout.\n"
            + "_pool = max(4, int(env('LEAFHOST_POOL', '32') or 32))\n"
            + "_request = HTTPXRequest(connection_pool_size=_pool, connect_timeout=10,\n"
            + "                        read_timeout=20, write_timeout=20,\n"
            + "                        pool_timeout=10, media_write_timeout=60,\n"
            + "                        http_version='1.1')\n"
            + "_updates_request = HTTPXRequest(connection_pool_size=8, connect_timeout=10,\n"
            + "                                read_timeout=60, write_timeout=20,\n"
            + "                                pool_timeout=10, http_version='1.1')\n"
            + "\n"
            + "# Outgoing rate limiter: Telegram allows roughly 30 messages/\n"
            + "# second per bot. Staying under it means spam bursts queue for\n"
            + "# a moment instead of earning a flood-wait ban. (AIORateLimiter\n"
            + "# needs the aiolimiter extra, not bundled, so this is built in.)\n"
            + "from collections import deque as _deque\n"
            + "_send_times = _deque()\n"
            + "_send_lock = asyncio.Lock()\n"
            + "async def _rate_gate():\n"
            + "    async with _send_lock:\n"
            + "        now = asyncio.get_event_loop().time()\n"
            + "        while _send_times and now - _send_times[0] >= 1.0:\n"
            + "            _send_times.popleft()\n"
            + "        if len(_send_times) >= 28:\n"
            + "            await asyncio.sleep(1.0 - (now - _send_times[0]))\n"
            + "        _send_times.append(asyncio.get_event_loop().time())\n"
            + "\n"
            + "async def _reply(update, text):\n"
            + "    await _rate_gate()\n"
            + "    # Retry once on a network timeout instead of losing the reply.\n"
            + "    for attempt in range(2):\n"
            + "        try:\n"
            + "            await update.message.reply_text(text)\n"
            + "            return\n"
            + "        except NetworkError as e:\n"
            + "            if attempt == 0:\n"
            + "                print('WARN Telegram network error (' + type(e).__name__\n"
            + "                      + '), retrying reply in 1s...')\n"
            + "                await asyncio.sleep(1)\n"
            + "            else:\n"
            + "                print('WARN reply failed after retry: ' + type(e).__name__\n"
            + "                      + ' - check the phone internet connection')\n"
            + "\n"
            + "_conflict_count = 0\n"
            + "async def start(update: Update, context: ContextTypes.DEFAULT_TYPE):\n"
            + "    global _conflict_count\n"
            + "    _conflict_count = 0  # polling works again\n"
            + "    if cooled_down(update.effective_user.id):\n"
            + "        return  # rate limit: one answer per user per 0.25 seconds\n"
            + "    await _reply(update, 'Welcome. This bot runs locally on a phone with LeafHost.')\n"
            + "\n"
            + "async def echo(update: Update, context: ContextTypes.DEFAULT_TYPE):\n"
            + "    if cooled_down(update.effective_user.id):\n"
            + "        return  # rate limit: one answer per user per 0.25 seconds\n"
            + "    print('MSG ' + update.message.text[:80])\n"
            + "    await _reply(update, 'Hello from LeafHost. You said: ' + update.message.text)\n"
            + "\n"
            + "async def _on_error(update, context):\n"
            + "    # One concise line instead of a full traceback flood per timeout.\n"
            + "    global _conflict_count\n"
            + "    e = context.error\n"
            + "    if isinstance(e, Conflict):\n"
            + "        # Another instance is polling this token (same bot running\n"
            + "        # elsewhere, or a duplicate start). Count it, log once in\n"
            + "        # a while, and back off instead of spamming Conflict lines.\n"
            + "        _conflict_count += 1\n"
            + "        if _conflict_count == 1 or _conflict_count % 10 == 0:\n"
            + "            print('WARN Telegram Conflict: another instance is polling this token; backing off (x' + str(_conflict_count) + ')')\n"
            + "        await asyncio.sleep(min(30, 2 ** min(_conflict_count, 5)))\n"
            + "    elif isinstance(e, NetworkError):\n"
            + "        print('WARN Telegram network error: ' + type(e).__name__\n"
            + "              + ' - weak/no internet? Polling keeps retrying.')\n"
            + "    else:\n"
            + "        print('ERROR ' + type(e).__name__ + ': ' + str(e)[:200])\n"
            + "\n"
            + "# concurrent_updates: handle many spammed commands in parallel\n"
            + "# instead of one-by-one (your phone CPU does the work locally).\n"
            + "app = (Application.builder().token(TOKEN)\n"
            + "       .request(_request).get_updates_request(_updates_request)\n"
            + "       .concurrent_updates(max(4, int(env('LEAFHOST_CONCURRENT', '64') or 64))).build())\n"
            + "app.add_handler(CommandHandler('start', start))\n"
            + "app.add_handler(MessageHandler(filters.TEXT & ~filters.COMMAND, echo))\n"
            + "app.add_error_handler(_on_error)\n"
            + "# LeafHost bots run in a worker thread, where OS signal handlers\n"
            + "# are not allowed. stop_signals=None avoids the set_wakeup_fd\n"
            + "# crash; the watcher below stops polling via LEAFHOST_STOP.\n"
            + "async def _watch_stop(application):\n"
            + "    while not should_stop():\n"
            + "        await asyncio.sleep(0.1)\n"
            + "    # Total polling cancel: stop_running() ends get_updates\n"
            + "    # polling so Stop/Restart never leave a second poller.\n"
            + "    application.stop_running()\n"
            + "async def _post_init(application):\n"
            + "    # asyncio.create_task, not application.create_task: PTB warns\n"
            + "    # (PTBUserWarning) when create_task is called before the\n"
            + "    # application is running, and LeafHost logs that as ERROR.\n"
            + "    asyncio.create_task(_watch_stop(application))\n"
            + "app.post_init = _post_init\n"
            + "print('OK Telegram bot starting (polling)')\n"
            + "# bootstrap_retries: keep trying to connect on weak data at start.\n"
            + "# allowed_updates: only ask Telegram for message updates (less\n"
            + "# traffic/CPU). Add drop_pending_updates=True to skip the spam\n"
            + "# backlog that piled up while the bot was off.\n"
            + "app.run_polling(timeout=30, bootstrap_retries=10,\n"
            + "                allowed_updates=['message'],\n"
            + "                stop_signals=None, close_loop=False)\n";

    private static final String DISCORD = HEADER
            + "# Discord bot (discord.py). Install it first: Pkgs tab > discord.py\n"
            + "# Set BOT_TOKEN in the Env tab (Developer Portal > Bot > Token).\n"
            + "# Enable Message Content Intent in the Developer Portal.\n"
            + "# discord.py reconnects automatically on network drops.\n"
            + "try:\n"
            + "    import discord\n"
            + "except ImportError:\n"
            + "    print('ERROR discord.py is not installed. Open the Pkgs tab and install discord.py, then start again.')\n"
            + "    raise SystemExit(1)\n\n"
            + "TOKEN = env('BOT_TOKEN')\n"
            + "if not TOKEN:\n"
            + "    print('ERROR set BOT_TOKEN in the Env tab first')\n"
            + "    raise SystemExit(1)\n\n"
            + "# Minimal intents = less gateway traffic to process under spam.\n"
            + "intents = discord.Intents(guilds=True, guild_messages=True,\n"
            + "                          dm_messages=True, message_content=True)\n"
            + "client = discord.Client(intents=intents, max_messages=100)\n\n"
            + "# LeafHost stop watcher: bots run in a worker thread (no OS\n"
            + "# signal handlers), so stop via the LEAFHOST_STOP event.\n"
            + "import asyncio\n"
            + "_stop_watcher_started = False\n"
            + "async def _watch_stop():\n"
            + "    # Poll every 0.1s, including before the client is ready, so\n"
            + "    # Stop/Restart take effect immediately.\n"
            + "    while not should_stop():\n"
            + "        await asyncio.sleep(0.1)\n"
            + "    await client.close()\n\n"
            + "def _start_stop_watcher():\n"
            + "    global _stop_watcher_started\n"
            + "    if not _stop_watcher_started:\n"
            + "        _stop_watcher_started = True\n"
            + "        asyncio.create_task(_watch_stop())\n\n"
            + "@client.event\n"
            + "async def on_connect():\n"
            + "    _start_stop_watcher()  # watch for stop before ready, too\n\n"
            + "@client.event\n"
            + "async def on_ready():\n"
            + "    print('OK Discord connected as ' + str(client.user))\n"
            + "    _start_stop_watcher()\n\n"
            + "@client.event\n"
            + "async def on_message(message):\n"
            + "    if message.author == client.user or message.author.bot:\n"
            + "        return\n"
            + "    if cooled_down(message.author.id):\n"
            + "        return  # rate limit: one answer per user per 0.25 seconds\n"
            + "    print('MSG ' + message.content[:80])\n"
            + "    if message.content.startswith('!hello'):\n"
            + "        await message.channel.send('Hello from LeafHost (local phone hosting).')\n\n"
            + "# Signal handlers are guarded by the LeafHost runner (worker thread).\n"
            + "client.run(TOKEN)\n";

    private static final String ECHO = HEADER
            + "db = open_db()  # WAL + cache tuned, see header\n"
            + "db.execute('CREATE TABLE IF NOT EXISTS counter (id INTEGER PRIMARY KEY, n INTEGER)')\n"
            + "db.commit()\n"
            + "print('OK Echo bot running, local SQLite ready')\n"
            + "n = 0\n"
            + "while not should_stop():\n"
            + "    n += 1\n"
            + "    db.execute('INSERT OR REPLACE INTO counter(id,n) VALUES(1,?)', (n,))\n"
            + "    db.commit()\n"
            + "    print('INFO tick ' + str(n))\n"
            + "    wait_stop(5)  # ends at once when LeafHost stops the bot\n";

    private static final String BLANK = HEADER
            + "print('OK Blank bot running - edit main.py in the Code tab')\n"
            + "while not should_stop():\n"
            + "    wait_stop(5)  # ends at once when LeafHost stops the bot\n";

    // ---- Node.js / TypeScript templates (stdlib only, Node 18 fetch) ------
    private static final String JS_HEADER = """
            // LeafHost Node bot - runs locally on this phone.
            // Secrets: Env tab via leafhost.env('KEY'), never hardcode tokens.
            // Stop: poll leafhost.shouldStop() in loops, and export a
            // stop() function (module.exports = { stop }) that closes
            // your connection; LeafHost calls it on Stop/Restart.
            'use strict';
            const sleep = ms => new Promise(r => setTimeout(r, ms));
            // Sleep that ends promptly when LeafHost stops the bot.
            async function sleepOrStop(ms) {
              let left = ms;
              while (left > 0 && !leafhost.shouldStop()) {
                const step = Math.min(200, left);
                await sleep(step);
                left -= step;
              }
            }
            const HYPER = true; // Hypersonic is built in, always on
            // Anti-spam is a Settings choice (Performance).
            const ANTI_SPAM = leafhost.env('LEAFHOST_ANTI_SPAM') !== '0';
            // Per-user anti-spam cooldown: one answer per user per 0.25s,
            // so command spam cannot hammer API rate limits.
            const _cooldowns = new Map();
            function cooledDown(userId, ms = 250) {
              if (!ANTI_SPAM) return false;
              const now = Date.now();
              if (now - (_cooldowns.get(userId) || 0) < ms) return true;
              _cooldowns.set(userId, now);
              if (_cooldowns.size > 10000) _cooldowns.clear();
              return false;
            }
            """;

    private static final String TELEGRAM_NODE = JS_HEADER + """
            // Telegram bot (Telegraf). Install first: Pkgs tab > telegraf
            // Set BOT_TOKEN in the Env tab (token from @BotFather).
            let Telegraf;
            try { Telegraf = require('telegraf').Telegraf; }
            catch (e) { console.error('ERROR telegraf is not installed. Open the Pkgs tab and install telegraf, then start again.'); throw e; }
            const TOKEN = leafhost.env('BOT_TOKEN');
            if (!TOKEN) { console.error('ERROR set BOT_TOKEN in the Env tab first (from @BotFather)'); throw new Error('BOT_TOKEN missing'); }
            // Keep-alive agent with a big socket pool: spam bursts reuse
            // connections instead of paying a TLS handshake per reply.
            const https = require('https');
            const agent = new https.Agent({ keepAlive: true, maxSockets: parseInt(leafhost.env('LEAFHOST_POOL') || '32', 10) });
            const bot = new Telegraf(TOKEN, { telegram: { agent }, handlerTimeout: 30000 });
            bot.use((ctx, next) => {
              if (ctx.from && cooledDown(ctx.from.id)) return; // spam guard
              return next();
            });
            let _conflicts = 0;
            bot.catch((err, ctx) => {
              const msg = String((err && err.message) || err);
              if (/409|conflict|terminated by other getUpdates/i.test(msg)) {
                _conflicts++;
                if (_conflicts === 1 || _conflicts % 10 === 0) {
                  console.log('WARN Telegram Conflict: another instance is polling this token; backing off (x' + _conflicts + ')');
                }
                return new Promise(r => setTimeout(r, Math.min(30000, 1000 * 2 ** Math.min(_conflicts, 5))));
              }
              console.error('ERROR ' + msg.slice(0, 200));
            });
            bot.start(ctx => ctx.reply('Welcome. This bot runs locally on a phone with LeafHost.'));
            bot.on('text', ctx => { console.log('MSG ' + ctx.message.text.slice(0, 80)); return ctx.reply('Hello from LeafHost. You said: ' + ctx.message.text); });
            // allowedUpdates: only message updates (less traffic/CPU).
            // Add dropPendingUpdates: true to skip an offline spam backlog.
            bot.launch({ allowedUpdates: ['message'] })
              .then(() => console.log('OK Telegram bot running (Telegraf polling)'))
              .catch(e => { if (!leafhost.shouldStop()) console.error('ERROR ' + (e && e.message)); });
            // LeafHost calls this on Stop/Restart so polling ends at once.
            module.exports = { stop: async () => { try { bot.stop('LeafHost stop'); } catch (e) {} await sleep(500); } }; // let polling fully cancel before any restart
            """;

    private static final String DISCORD_NODE = JS_HEADER + """
            // Discord bot (discord.js). Install first: Pkgs tab > discord.js
            // Set BOT_TOKEN in the Env tab. Enable Message Content Intent
            // in the Discord Developer Portal.
            let Client, GatewayIntentBits;
            try { ({ Client, GatewayIntentBits } = require('discord.js')); }
            catch (e) { console.error('ERROR discord.js is not installed. Open the Pkgs tab and install discord.js, then start again.'); throw e; }
            const TOKEN = leafhost.env('BOT_TOKEN');
            if (!TOKEN) { console.error('ERROR set BOT_TOKEN in the Env tab first'); throw new Error('BOT_TOKEN missing'); }
            // Minimal intents + message cache sweeper = less RAM/CPU
            // spent on gateway spam. discord.js queues REST calls itself
            // to respect Discord rate limits.
            const client = new Client({
              intents: [GatewayIntentBits.Guilds, GatewayIntentBits.GuildMessages,
                        GatewayIntentBits.DirectMessages, GatewayIntentBits.MessageContent],
              sweepers: { messages: { interval: 300, lifetime: 300 } },
            });
            client.once('ready', () => console.log('OK Discord connected as ' + client.user.tag));
            client.on('messageCreate', msg => {
              if (msg.author.bot || cooledDown(msg.author.id)) return;
              console.log('MSG ' + msg.content.slice(0, 80));
              if (msg.content.startsWith('!hello')) msg.reply('Hello from LeafHost (local phone hosting).');
            });
            client.login(TOKEN)
              .catch(e => { if (!leafhost.shouldStop()) console.error('ERROR ' + (e && e.message)); });
            // LeafHost calls this on Stop/Restart so the gateway closes.
            module.exports = { stop: () => { try { return client.destroy(); } catch (e) {} } };
            """;

    private static final String ECHO_NODE = JS_HEADER + """
            const fs = require('fs');
            const path = require('path');
            const file = path.join(leafhost.botDir, 'counter.json');
            let n = 0;
            try { n = JSON.parse(fs.readFileSync(file, 'utf8')).n || 0; } catch (e) {}
            console.log('OK Echo Node bot running, local file storage ready');
            (async () => {
              while (!leafhost.shouldStop()) {
                n++;
                fs.writeFile(file, JSON.stringify({ n }), () => {}); // async: never blocks the loop
                console.log('INFO tick ' + n);
                await sleepOrStop(5000);
              }
            })();
            """;

    private static final String BLANK_NODE = JS_HEADER + """
            console.log('OK Blank Node bot running - edit index.js in the Code tab');
            (async () => { while (!leafhost.shouldStop()) await sleepOrStop(5000); })();
            """;

    private static final String TELEGRAM_TS = """
            // LeafHost Telegram TypeScript bot (Telegraf, Sucrase transpile).
            // Install first: Pkgs tab > telegraf. Set BOT_TOKEN in Env tab.
            declare const leafhost: any;
            declare const require: any;
            let Telegraf: any;
            try { Telegraf = require('telegraf').Telegraf; }
            catch (e) { console.error('ERROR telegraf is not installed. Open the Pkgs tab and install telegraf, then start again.'); throw e; }
            const TOKEN: string = leafhost.env('BOT_TOKEN');
            if (!TOKEN) { console.error('ERROR set BOT_TOKEN in the Env tab first'); throw new Error('BOT_TOKEN missing'); }
            const _cd: Map<any, number> = new Map();
            const cooledDown = (id: any): boolean => {
              if (leafhost.env('LEAFHOST_ANTI_SPAM') === '0') return false;
              const now: number = Date.now();
              if (now - (_cd.get(id) || 0) < 250) return true;
              _cd.set(id, now);
              if (_cd.size > 10000) _cd.clear();
              return false;
            };
            const https: any = require('https');
            const agent: any = new https.Agent({ keepAlive: true, maxSockets: parseInt(leafhost.env('LEAFHOST_POOL') || '32', 10) });
            const bot: any = new Telegraf(TOKEN, { telegram: { agent }, handlerTimeout: 30000 });
            bot.use((ctx: any, next: any) => (ctx.from && cooledDown(ctx.from.id)) ? undefined : next());
            let _conflicts: number = 0;
            bot.catch((err: any, ctx: any) => {
              const msg: string = String((err && err.message) || err);
              if (/409|conflict|terminated by other getUpdates/i.test(msg)) {
                _conflicts++;
                if (_conflicts === 1 || _conflicts % 10 === 0) {
                  console.log('WARN Telegram Conflict: another instance is polling this token; backing off (x' + _conflicts + ')');
                }
                return new Promise((r: any) => setTimeout(r, Math.min(30000, 1000 * 2 ** Math.min(_conflicts, 5))));
              }
              console.error('ERROR ' + msg.slice(0, 200));
            });
            bot.start((ctx: any) => ctx.reply('Welcome. This bot runs locally on a phone with LeafHost.'));
            bot.on('text', (ctx: any) => { console.log('MSG ' + String(ctx.message.text).slice(0, 80)); return ctx.reply('Hello from LeafHost TypeScript. You said: ' + ctx.message.text); });
            bot.launch({ allowedUpdates: ['message'] })
              .then(() => console.log('OK Telegram TypeScript bot running'))
              .catch((e: any) => { if (!leafhost.shouldStop()) console.error('ERROR ' + (e && e.message)); });
            // LeafHost calls this on Stop/Restart so polling ends at once.
            export const stop = async (): Promise<void> => { try { bot.stop('LeafHost stop'); } catch (e) {} await new Promise((r: any) => setTimeout(r, 500)); };
            """;

    private static final String DISCORD_TS = """
            // LeafHost Discord TypeScript bot (discord.js, Sucrase transpile).
            // Install first: Pkgs tab > discord.js. Set BOT_TOKEN in Env tab.
            declare const leafhost: any;
            declare const require: any;
            let discord: any;
            try { discord = require('discord.js'); }
            catch (e) { console.error('ERROR discord.js is not installed. Open the Pkgs tab and install discord.js, then start again.'); throw e; }
            const TOKEN: string = leafhost.env('BOT_TOKEN');
            if (!TOKEN) { console.error('ERROR set BOT_TOKEN in the Env tab first'); throw new Error('BOT_TOKEN missing'); }
            const _cd: Map<any, number> = new Map();
            const cooledDown = (id: any): boolean => {
              if (leafhost.env('LEAFHOST_ANTI_SPAM') === '0') return false;
              const now: number = Date.now();
              if (now - (_cd.get(id) || 0) < 250) return true;
              _cd.set(id, now);
              if (_cd.size > 10000) _cd.clear();
              return false;
            };
            const client: any = new discord.Client({
              intents: [discord.GatewayIntentBits.Guilds, discord.GatewayIntentBits.GuildMessages,
                        discord.GatewayIntentBits.DirectMessages, discord.GatewayIntentBits.MessageContent],
              sweepers: { messages: { interval: 300, lifetime: 300 } },
            });
            client.once('ready', () => console.log('OK Discord TypeScript connected as ' + client.user.tag));
            client.on('messageCreate', (msg: any) => {
              if (msg.author.bot || cooledDown(msg.author.id)) return;
              console.log('MSG ' + String(msg.content).slice(0, 80));
              if (String(msg.content).startsWith('!hello')) msg.reply('Hello from LeafHost TypeScript.');
            });
            client.login(TOKEN)
              .catch((e: any) => { if (!leafhost.shouldStop()) console.error('ERROR ' + (e && e.message)); });
            // LeafHost calls this on Stop/Restart so the gateway closes.
            export const stop = (): any => { try { return client.destroy(); } catch (e) {} };
            """;

    private static final String ECHO_TS = """
            // LeafHost custom TypeScript bot (Sucrase transpile on-device).
            declare const leafhost: any;
            const sleep = (ms: number): Promise<void> => new Promise(r => setTimeout(r, ms));
            // Sleep that ends promptly when LeafHost stops the bot.
            const sleepOrStop = async (ms: number): Promise<void> => {
              let left: number = ms;
              while (left > 0 && !leafhost.shouldStop()) {
                const step: number = Math.min(200, left);
                await sleep(step);
                left -= step;
              }
            };
            console.log('OK Custom TypeScript bot running');
            (async (): Promise<void> => {
              let n: number = 0;
              while (!leafhost.shouldStop()) { console.log('INFO tick ' + (++n)); await sleepOrStop(5000); }
            })();
            """;

    // ---- PHP templates (bundled PHP CLI, stdlib + curl ext) --------------
    // Secrets belong in the Env tab; getenv() reads them. vendor/ from
    // Composer is loaded when present.

    private static final String PHP_HEADER = """
            <?php
            // LeafHost PHP bot - runs locally on this phone.
            // Secrets belong in the Env tab (.env): getenv('BOT_TOKEN').
            declare(strict_types=1);
            if (file_exists(__DIR__ . '/vendor/autoload.php')) {
                require __DIR__ . '/vendor/autoload.php';
            }
            function env(string $key, string $default = ''): string {
                $value = getenv($key);
                return $value === false || $value === '' ? $default : $value;
            }
            function http_json(string $method, string $url, ?array $data = null): ?array {
                $body = $data === null ? null : json_encode($data);
                if (function_exists('curl_init')) {
                    $ch = curl_init($url);
                    curl_setopt_array($ch, [
                        CURLOPT_RETURNTRANSFER => true,
                        CURLOPT_CUSTOMREQUEST => $method,
                        CURLOPT_TIMEOUT => 70,
                        CURLOPT_HTTPHEADER => ['Content-Type: application/json'],
                    ]);
                    if ($body !== null) curl_setopt($ch, CURLOPT_POSTFIELDS, $body);
                    $raw = curl_exec($ch);
                    $code = (int) curl_getinfo($ch, CURLINFO_RESPONSE_CODE);
                    curl_close($ch);
                    if ($raw === false) return null;
                } else {
                    $ctx = stream_context_create(['http' => [
                        'method' => $method,
                        'header' => "Content-Type: application/json\r\n",
                        'content' => $body ?? '',
                        'timeout' => 70,
                        'ignore_errors' => true,
                    ]]);
                    $raw = @file_get_contents($url, false, $ctx);
                    $code = 0;
                    if (isset($http_response_header[0])
                            && preg_match('/\\s(\\d{3})\\s/', $http_response_header[0], $m)) {
                        $code = (int) $m[1];
                    }
                    if ($raw === false) return null;
                }
                $decoded = json_decode((string) $raw, true);
                if ($code === 409) {
                    echo "WARN Conflict: another instance is polling this token; backing off\n";
                }
                return is_array($decoded) ? $decoded : null;
            }
            """;

    private static final String TELEGRAM_PHP = PHP_HEADER + """
            // Telegram bot (long polling, no Composer packages needed).
            // Set BOT_TOKEN in the Env tab (token from @BotFather).
            $token = env('BOT_TOKEN');
            if ($token === '') {
                fwrite(STDERR, "ERROR set BOT_TOKEN in the Env tab first (from @BotFather)\n");
                exit(1);
            }
            $api = 'https://api.telegram.org/bot' . $token;
            $offsetFile = __DIR__ . '/data/offset.txt';
            @mkdir(dirname($offsetFile), 0777, true);
            $offset = (int) @file_get_contents($offsetFile);
            $cooldowns = [];
            echo "OK Telegram PHP bot running\n";
            while (true) {
                $res = http_json('GET', $api . '/getUpdates?timeout=30&offset=' . $offset);
                if ($res === null || empty($res['ok'])) {
                    echo "WARN Telegram network error - weak/no internet? Polling keeps retrying.\n";
                    sleep(5);
                    continue;
                }
                foreach ($res['result'] as $update) {
                    $offset = max($offset, (int) $update['update_id'] + 1);
                    @file_put_contents($offsetFile, (string) $offset);
                    $message = $update['message'] ?? null;
                    if (!$message || !isset($message['text'])) continue;
                    $chatId = $message['chat']['id'];
                    $userId = (string) ($message['from']['id'] ?? $chatId);
                    $now = microtime(true);
                    if (getenv('LEAFHOST_ANTI_SPAM') !== '0'
                            && ($cooldowns[$userId] ?? 0) > $now - 0.25) continue;
                    $cooldowns[$userId] = $now;
                    $text = trim((string) $message['text']);
                    echo 'MSG ' . substr($text, 0, 80) . "\n";
                    $reply = $text === '/start'
                        ? 'Welcome. This bot runs locally on a phone with LeafHost.'
                        : 'Hello from LeafHost. You said: ' . $text;
                    http_json('POST', $api . '/sendMessage',
                        ['chat_id' => $chatId, 'text' => $reply]);
                }
            }
            """;

    private static final String DISCORD_PHP = PHP_HEADER + """
            // Discord webhook bot. A webhook can send messages but cannot
            // receive commands; for a full gateway bot use Composer
            // packages in vendor/ or the Python/Node Discord templates.
            // Set DISCORD_WEBHOOK_URL in the Env tab.
            $webhook = env('DISCORD_WEBHOOK_URL');
            if ($webhook === '') {
                fwrite(STDERR, "ERROR set DISCORD_WEBHOOK_URL in the Env tab first\n");
                exit(1);
            }
            http_json('POST', $webhook,
                ['content' => 'LeafHost PHP bot is online.']);
            echo "OK Discord PHP webhook bot running\n";
            $n = 0;
            while (true) {
                sleep(60);
                echo 'INFO tick ' . (++$n) . "\n";
            }
            """;

    private static final String CUSTOM_PHP = PHP_HEADER + """
            // Custom PHP bot: replace the tick loop with your own work.
            echo "OK Custom PHP bot running\n";
            $n = 0;
            while (true) {
                echo 'INFO tick ' . (++$n) . "\n";
                sleep(5);
            }
            """;

    // ---- Go templates (source; cross-compile to a binary named bot) ------

    private static final String GO_README = """
            # LeafHost Go bot

            Go source cannot be compiled on the phone. Build an Android
            binary on a computer with the Android NDK, then import the
            binary as a file named `bot` (or zip it with this project).
            LeafHost launches it through the system linker, so it must be
            a position-independent Android executable. CGO is required
            for DNS on Android (the pure-Go resolver needs
            /etc/resolv.conf, which Android does not provide).

            arm64-v8a (most phones):

                CGO_ENABLED=1 GOOS=android GOARCH=arm64 \\
                  CC=<ndk>/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang \\
                  go build -buildmode=pie -o bot .

            Other devices: GOARCH=arm (armeabi-v7a), amd64 (x86_64) or
            386 (x86) with the matching NDK clang
            (armv7a-linux-androideabi26-clang,
            x86_64-linux-android26-clang, i686-linux-android26-clang).

            Set BOT_TOKEN in the LeafHost Env tab. The binary reads it
            from the environment; never hardcode it.
            """;

    private static final String TELEGRAM_GO = """
            package main

            // LeafHost Telegram Go bot (long polling, standard library).
            // Cross-compile to a binary named bot; see README.md.
            // Set BOT_TOKEN in the LeafHost Env tab (from @BotFather).
            import (
                "bytes"
                "encoding/json"
                "fmt"
                "net/http"
                "os"
                "path/filepath"
                "strconv"
                "strings"
                "time"
            )

            type tgUpdate struct {
                UpdateID int64 `json:"update_id"`
                Message  *struct {
                    Text string `json:"text"`
                    Chat struct {
                        ID int64 `json:"id"`
                    } `json:"chat"`
                    From *struct {
                        ID int64 `json:"id"`
                    } `json:"from"`
                } `json:"message"`
            }

            func main() {
                token := os.Getenv("BOT_TOKEN")
                if token == "" {
                    fmt.Fprintln(os.Stderr, "ERROR set BOT_TOKEN in the Env tab first (from @BotFather)")
                    os.Exit(1)
                }
                api := "https://api.telegram.org/bot" + token
                client := &http.Client{Timeout: 70 * time.Second}
                offsetFile := filepath.Join("data", "offset.txt")
                _ = os.MkdirAll("data", 0o755)
                var offset int64
                if raw, err := os.ReadFile(offsetFile); err == nil {
                    offset, _ = strconv.ParseInt(strings.TrimSpace(string(raw)), 10, 64)
                }
                cooldowns := map[int64]time.Time{}
                fmt.Println("OK Telegram Go bot running")
                for {
                    url := fmt.Sprintf("%s/getUpdates?timeout=30&offset=%d", api, offset)
                    resp, err := client.Get(url)
                    if err != nil {
                        fmt.Println("WARN Telegram network error - weak/no internet? Polling keeps retrying.")
                        time.Sleep(5 * time.Second)
                        continue
                    }
                    var body struct {
                        OK     bool       `json:"ok"`
                        Result []tgUpdate `json:"result"`
                    }
                    err = json.NewDecoder(resp.Body).Decode(&body)
                    resp.Body.Close()
                    if err != nil || !body.OK {
                        fmt.Println("WARN Telegram polling error; backing off")
                        time.Sleep(5 * time.Second)
                        continue
                    }
                    for _, update := range body.Result {
                        if update.UpdateID+1 > offset {
                            offset = update.UpdateID + 1
                            _ = os.WriteFile(offsetFile,
                                []byte(strconv.FormatInt(offset, 10)), 0o644)
                        }
                        if update.Message == nil || update.Message.Text == "" {
                            continue
                        }
                        userID := update.Message.Chat.ID
                        if update.Message.From != nil {
                            userID = update.Message.From.ID
                        }
                        if os.Getenv("LEAFHOST_ANTI_SPAM") != "0" && time.Since(cooldowns[userID]) < 250*time.Millisecond {
                            continue
                        }
                        cooldowns[userID] = time.Now()
                        text := strings.TrimSpace(update.Message.Text)
                        shown := text
                        if len(shown) > 80 {
                            shown = shown[:80]
                        }
                        fmt.Println("MSG " + shown)
                        reply := "Hello from LeafHost. You said: " + text
                        if text == "/start" {
                            reply = "Welcome. This bot runs locally on a phone with LeafHost."
                        }
                        payload, _ := json.Marshal(map[string]any{
                            "chat_id": update.Message.Chat.ID, "text": reply})
                        r, err := client.Post(api+"/sendMessage",
                            "application/json", bytes.NewReader(payload))
                        if err == nil {
                            r.Body.Close()
                        }
                    }
                }
            }
            """;

    private static final String DISCORD_GO = """
            package main

            // LeafHost Discord webhook Go bot. A webhook can send but
            // cannot receive commands. Cross-compile to a binary named
            // bot; see README.md. Set DISCORD_WEBHOOK_URL in the Env tab.
            import (
                "bytes"
                "encoding/json"
                "fmt"
                "net/http"
                "os"
                "time"
            )

            func main() {
                webhook := os.Getenv("DISCORD_WEBHOOK_URL")
                if webhook == "" {
                    fmt.Fprintln(os.Stderr, "ERROR set DISCORD_WEBHOOK_URL in the Env tab first")
                    os.Exit(1)
                }
                payload, _ := json.Marshal(map[string]string{
                    "content": "LeafHost Go bot is online."})
                resp, err := http.Post(webhook, "application/json",
                    bytes.NewReader(payload))
                if err != nil {
                    fmt.Fprintln(os.Stderr, "ERROR webhook send failed:", err)
                    os.Exit(1)
                }
                resp.Body.Close()
                fmt.Println("OK Discord Go webhook bot running")
                for n := 1; ; n++ {
                    time.Sleep(60 * time.Second)
                    fmt.Println("INFO tick", n)
                }
            }
            """;

    private static final String CUSTOM_GO = """
            package main

            // LeafHost custom Go bot. Cross-compile to a binary named
            // bot; see README.md.
            import (
                "fmt"
                "time"
            )

            func main() {
                fmt.Println("OK Custom Go bot running")
                for n := 1; ; n++ {
                    fmt.Println("INFO tick", n)
                    time.Sleep(5 * time.Second)
                }
            }
            """;

    private static final String JAVA_TEMPLATE =
            "LeafHost Java bot.\n\nImport a dex jar (bot.jar containing classes.dex) "
            + "to run a Java bot, or add Maven libraries in the Pkgs tab. "
            + "Set BOT_TOKEN in the Env tab.\n";
}
