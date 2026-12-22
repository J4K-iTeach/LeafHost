package com.j4k.leafhost;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Automatic migration of hardcoded secrets from bot source code to the
 * per-bot environment store.
 *
 * <p>The migrator scans Python and JavaScript/TypeScript source files for
 * Telegram and Discord bot tokens written as string literals, and for
 * quoted values assigned to secret-named variables (for example
 * {@code API_KEY = "..."}). Each secret found is moved into
 * {@code env.properties} (the Env tab source) and mirrored into a
 * {@code .env} file in the bot root, and the literal in the source is
 * replaced with an environment lookup that works with the LeafHost
 * runners. The original source is preserved once as {@code <file>.bak}
 * before it is rewritten.
 *
 * <p>Safety rules:
 * <ul>
 *   <li>Secret values are never logged, printed, or included in
 *       exception messages.</li>
 *   <li>Placeholder values (for example {@code your_token_here}) and
 *       values that already come from an environment lookup are never
 *       migrated.</li>
 *   <li>An existing non-placeholder value in {@code env.properties} is
 *       never overwritten. The source literal is still removed, so the
 *       environment value wins.</li>
 *   <li>Environment files are updated before any source file is
 *       rewritten, so a failure cannot strand a secret only in a
 *       backup file.</li>
 * </ul>
 *
 * <p>This class uses only {@code java.io}, {@code java.nio.file},
 * {@code java.util}, and {@code java.util.regex}; it has no Android
 * dependencies and the text transform is unit-testable through
 * {@link #migrateText(String, String, Map)}.
 */
public final class TokenMigrator {
    private TokenMigrator() {}

    /** Outcome of one {@link #migrate(BotStore.Bot)} run. */
    public static final class Result {
        /** Number of source files rewritten. */
        public int filesChanged;
        /** Number of distinct secret keys moved to the environment. */
        public int secretsMoved;
        /** Environment keys that were populated, in discovery order. */
        public final List<String> keys = new ArrayList<>();

        public boolean changed() { return secretsMoved > 0; }
    }

    private static final long MAX_FILE_BYTES = 2L * 1024L * 1024L;

    /** Clean-file scan cache (V0.5.1): canonical path -> {mtime, size}
     *  of a file already scanned and found to contain no secret (or
     *  just rewritten by migration). Restart/start no longer re-reads
     *  and re-scans every unchanged source file. Any edit that changes
     *  mtime or size, and any new file, is scanned in full. In-memory
     *  only, so an app restart rescans once. */
    private static final ConcurrentHashMap<String, long[]> SCAN_CACHE =
            new ConcurrentHashMap<>();

    private static String cacheKey(File file) {
        try {
            return file.getCanonicalPath();
        } catch (Exception e) {
            return file.getAbsolutePath();
        }
    }

    private static boolean cacheHit(File file, long mtime, long size) {
        long[] hit = SCAN_CACHE.get(cacheKey(file));
        return hit != null && hit[0] == mtime && hit[1] == size;
    }

    private static void rememberClean(File file) {
        if (SCAN_CACHE.size() > 4096) SCAN_CACHE.clear();
        SCAN_CACHE.put(cacheKey(file),
                new long[]{file.lastModified(), file.length()});
    }

    /**
     * Read-only cache warm-up, safe to run while the previous instance
     * is still exiting: scans source files and remembers the clean
     * ones, but never writes anything. A file containing a secret is
     * deliberately not cached, so the real {@link #migrate} before
     * launch still rewrites it (after the old instance is gone, so a
     * running bot never sees its source change under it).
     */
    public static void warmCache(BotStore.Bot bot) {
        if (bot == null || bot.dir == null || !bot.dir.isDirectory()) return;
        for (File file : collectSourceFiles(bot)) {
            long mtime = file.lastModified();
            long size = file.length();
            if (cacheHit(file, mtime, size)) continue;
            try {
                String original = BotStore.readText(file);
                String updated = migrateText(file.getName(), original,
                        new LinkedHashMap<>());
                if (updated.equals(original)
                        && file.lastModified() == mtime
                        && file.length() == size) {
                    rememberClean(file);
                }
            } catch (Exception ignored) {
                // Unreadable file: the real migration will retry it.
            }
        }
    }
    private static final int MAX_FILES = 200;
    private static final int MAX_DEPTH = 32;

    private static final Set<String> SKIP_DIRS = unmodifiableSet(
            "node_modules", ".leafhost-packages", ".leafhost-build", ".git",
            "__pycache__", "venv", ".venv", ".dex-opt");

    private static final Set<String> SECRET_NAMES = unmodifiableSet(
            "TOKEN", "BOT_TOKEN", "DISCORD_TOKEN", "TELEGRAM_TOKEN",
            "API_KEY", "API_SECRET", "SECRET", "PASSWORD");

    private static final Set<String> PLACEHOLDER_EXACT = unmodifiableSet(
            "token", "bot_token", "discord_token", "telegram_token",
            "api_key", "apikey", "api_secret", "secret", "password",
            "passwd", "secret_key", "private_key", "access_token",
            "auth_token", "your_token", "your-token", "yourtoken",
            "your_bot_token", "your_api_key", "your_secret",
            "your_password", "bot-token", "api-key", "changeme",
            "change_me", "change-me", "placeholder", "example", "test",
            "testing", "dummy", "sample", "fake", "mock", "redacted",
            "masked", "none", "null", "undefined", "default", "todo",
            "insert_token", "replace_me", "xxx", "xxxx", "...", "****",
            "n/a", "na");

    private static final String[] PLACEHOLDER_SUBSTRINGS = {
            "your_", "your-", "your ", "example", "placeholder",
            "changeme", "change_me", "change-me", "xxx", "${",
            "process.env", "os.environ", "os.getenv", "leafhost.env",
            "env(", "getenv(", "environ.get", "insert_", "insert-",
            "replace_me", "replace-me", "replace_", "todo", "dummy",
            "sample", "fake", "redacted", "masked", "_here", "-here",
            "paste_", "paste-", "enter_", "enter-", "botfather",
            "developer portal", "qwerty", "123456", "abcdef",
            "letmein"
    };

    private static final Set<String> PLACEHOLDER_SEGMENTS = unmodifiableSet(
            "your", "example", "placeholder", "changeme", "todo", "dummy",
            "sample", "fake", "mock", "insert", "replace", "redacted",
            "masked", "paste", "enter");

    /** Telegram bot token: numeric bot id, colon, 30-40 token chars. */
    private static final Pattern TELEGRAM_TOKEN =
            Pattern.compile("\\d{8,10}:[A-Za-z0-9_-]{30,40}");

    /** Discord bot token: three dot-separated base64url segments. */
    private static final Pattern DISCORD_TOKEN = Pattern.compile(
            "[A-Za-z0-9_-]{24,}\\.[A-Za-z0-9_-]{6}\\.[A-Za-z0-9_-]{27,}");

    /** Discord multi-factor user token. */
    private static final Pattern DISCORD_MFA_TOKEN =
            Pattern.compile("mfa\\.[A-Za-z0-9_-]{80,}");

    /** Any single-line quoted literal; groups 1/2/3 are double/single/backtick. */
    private static final Pattern QUOTED = Pattern.compile(
            "\"((?:\\\\.|[^\"\\\\\\r\\n])*)\""
                    + "|'((?:\\\\.|[^'\\\\\\r\\n])*)'"
                    + "|`((?:\\\\.|[^`\\\\\\r\\n])*)`");

    /**
     * Assignment or object entry with a quoted value. Group 1 is an
     * optional declaration prefix, group 2 the variable name, group 3
     * the type annotation and operator, groups 4/5/6 the quoted value.
     * Comparisons ({@code ==}, {@code !=}) do not match because a quote
     * must follow the operator directly.
     */
    private static final Pattern ASSIGNMENT = Pattern.compile(
            "(?<![A-Za-z0-9_$.'\"`])"
                    + "((?:export\\s+)?(?:const|let|var)\\s+)?"
                    + "([A-Za-z_$][A-Za-z0-9_$]*)"
                    + "(\\s*:\\s*[A-Za-z_][A-Za-z0-9_<>\\[\\].| ]*?\\s*=\\s*"
                    + "|\\s*=\\s*|\\s*:\\s*)"
                    + "(?:\"((?:\\\\.|[^\"\\\\\\r\\n])*)\""
                    + "|'((?:\\\\.|[^'\\\\\\r\\n])*)'"
                    + "|`((?:\\\\.|[^`\\\\\\r\\n])*)`)");

    /**
     * Quoted-key entry such as {@code {"BOT_TOKEN": "..."}}. Group 1 is
     * the key and colon, group 3 the key name, groups 4/5/6 the value.
     */
    private static final Pattern QUOTED_KEY_ASSIGNMENT = Pattern.compile(
            "(?<![A-Za-z0-9_$])"
                    + "((\"|')([A-Za-z_$][A-Za-z0-9_$]*)\\2\\s*:\\s*)"
                    + "(?:\"((?:\\\\.|[^\"\\\\\\r\\n])*)\""
                    + "|'((?:\\\\.|[^'\\\\\\r\\n])*)'"
                    + "|`((?:\\\\.|[^`\\\\\\r\\n])*)`)");

    /** Python template helper definition, for example {@code def env(key):}. */
    private static final Pattern PYTHON_ENV_HELPER = Pattern.compile(
            "(?m)^[ \\t]*(?:async[ \\t]+)?def[ \\t]+env[ \\t]*\\(");

    private static Set<String> unmodifiableSet(String... values) {
        return Collections.unmodifiableSet(
                new HashSet<>(Arrays.asList(values)));
    }

    // ---- project migration -------------------------------------------------

    /**
     * Scans the bot project for hardcoded secrets, moves them into
     * {@code env.properties} and {@code .env}, and rewrites the source
     * files to read the values from the environment.
     *
     * <p>At most {@value #MAX_FILES} source files of at most 2 MB each
     * are scanned. Dependency, build, virtual-environment, and VCS
     * directories are skipped, as are symbolic links and {@code *.bak}
     * backups. Each rewritten file keeps its first pre-migration
     * content in {@code <file>.bak}; an existing backup is never
     * overwritten.
     *
     * @return counts and environment keys; never contains secret values
     */
    public static Result migrate(BotStore.Bot bot) throws Exception {
        Result result = new Result();
        if (bot == null || bot.dir == null || !bot.dir.isDirectory()) {
            return result;
        }

        Map<String, String> found = new LinkedHashMap<>();
        List<PendingFile> pending = new ArrayList<>();
        for (File file : collectSourceFiles(bot)) {
            long mtime = file.lastModified();
            long size = file.length();
            if (cacheHit(file, mtime, size)) continue; // unchanged, clean
            String original;
            try {
                original = BotStore.readText(file);
            } catch (Exception unreadable) {
                // An unreadable file is left untouched; the remaining
                // files are still migrated.
                continue;
            }
            String updated = migrateText(file.getName(), original, found);
            if (!updated.equals(original)) {
                pending.add(new PendingFile(file, original, updated));
            } else if (file.lastModified() == mtime
                    && file.length() == size) {
                // Clean and unchanged while reading: skip next start.
                rememberClean(file);
            }
        }
        if (found.isEmpty() || pending.isEmpty()) {
            return result;
        }

        // Write the environment first. If a source write then fails, the
        // secret is already stored in the environment and a later run
        // can finish the remaining files.
        File envProperties = new File(bot.dir, "env.properties");
        Map<String, String> effective = effectiveValues(envProperties, found);
        updateEnvFile(envProperties, found);
        updateEnvFile(new File(bot.dir, ".env"), effective);

        for (PendingFile p : pending) {
            File backup = new File(p.file.getParentFile(),
                    p.file.getName() + ".bak");
            if (!backup.exists()) {
                BotStore.writeText(backup, p.original);
            }
            BotStore.writeText(p.file, p.updated);
            rememberClean(p.file); // rewritten source is clean now
            result.filesChanged++;
        }
        result.keys.addAll(found.keySet());
        result.secretsMoved = result.keys.size();
        return result;
    }

    private static final class PendingFile {
        final File file;
        final String original;
        final String updated;

        PendingFile(File file, String original, String updated) {
            this.file = file;
            this.original = original;
            this.updated = updated;
        }
    }

    private static List<File> collectSourceFiles(BotStore.Bot bot) {
        List<File> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        // The entry file is always considered first, so it is migrated
        // even in a project larger than the scan cap.
        try {
            File main = bot.mainFile();
            if (main != null && isEligibleSource(main)
                    && isInsideBot(bot.dir, main)
                    && !hasSkippedSegment(bot.dir, main)) {
                addFile(out, seen, main);
            }
        } catch (Exception ignored) {
            // Entry detection is best-effort; the recursive scan follows.
        }
        collectRecursive(bot.dir, out, seen, 0);
        return out;
    }

    private static void collectRecursive(File dir, List<File> out,
                                         Set<String> seen, int depth) {
        if (out.size() >= MAX_FILES || depth > MAX_DEPTH) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        Arrays.sort(kids, (a, b) ->
                a.getName().compareToIgnoreCase(b.getName()));
        for (File kid : kids) {
            if (out.size() >= MAX_FILES) return;
            if (Files.isSymbolicLink(kid.toPath())) continue;
            if (kid.isDirectory()) {
                if (SKIP_DIRS.contains(kid.getName())) continue;
                collectRecursive(kid, out, seen, depth + 1);
            } else if (isEligibleSource(kid)) {
                addFile(out, seen, kid);
            }
        }
    }

    private static void addFile(List<File> out, Set<String> seen, File file) {
        String key;
        try {
            key = file.getCanonicalPath();
        } catch (Exception e) {
            key = file.getAbsolutePath();
        }
        if (seen.add(key)) out.add(file);
    }

    private static boolean isEligibleSource(File file) {
        if (!file.isFile() || Files.isSymbolicLink(file.toPath())) {
            return false;
        }
        if (file.length() > MAX_FILE_BYTES) return false;
        String name = file.getName().toLowerCase(Locale.ROOT);
        if (name.endsWith(".bak")) return false;
        return name.endsWith(".py") || name.endsWith(".js")
                || name.endsWith(".mjs") || name.endsWith(".cjs")
                || name.endsWith(".ts");
    }

    private static boolean isInsideBot(File root, File file) {
        try {
            String rootPath = root.getCanonicalPath();
            String filePath = file.getCanonicalPath();
            return filePath.startsWith(rootPath + File.separator);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean hasSkippedSegment(File root, File file) {
        try {
            String rootPath = root.getCanonicalPath();
            String filePath = file.getCanonicalPath();
            if (!filePath.startsWith(rootPath + File.separator)) return true;
            String relative = filePath.substring(rootPath.length() + 1);
            for (String segment : relative.split(
                    Pattern.quote(File.separator))) {
                if (SKIP_DIRS.contains(segment)) return true;
            }
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    // ---- environment files ---------------------------------------------------

    /**
     * The values that will be effective after migration: an existing
     * non-placeholder {@code env.properties} value wins over the literal
     * found in source. The {@code .env} mirror receives these effective
     * values so both files agree.
     */
    private static Map<String, String> effectiveValues(
            File envProperties, Map<String, String> found) throws Exception {
        List<String> lines = envLines(envProperties);
        Map<String, String> effective = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : found.entrySet()) {
            String existing = lastEnvValue(lines, entry.getKey());
            String check = existing == null
                    ? null : stripSurroundingQuotes(existing);
            if (check != null && !check.isEmpty() && !isPlaceholder(check)) {
                effective.put(entry.getKey(), existing);
            } else {
                effective.put(entry.getKey(), entry.getValue());
            }
        }
        return effective;
    }

    /**
     * Creates or updates one KEY=VALUE environment file. Existing lines
     * and comments are preserved. An existing key line is replaced only
     * when its value is empty or a placeholder; a real existing value is
     * kept. When a key appears more than once, the last line is the
     * effective one (matching {@link BotStore#readEnv(BotStore.Bot)}),
     * so that is the line updated.
     */
    private static void updateEnvFile(File file, Map<String, String> values)
            throws Exception {
        boolean existed = file.isFile();
        List<String> lines = envLines(file);
        boolean changed = false;
        for (Map.Entry<String, String> entry : values.entrySet()) {
            String key = entry.getKey();
            String newLine = key + "=" + entry.getValue();
            int lastIndex = lastEnvLineIndex(lines, key);
            if (lastIndex >= 0) {
                String existing = envLineValue(lines.get(lastIndex), key);
                String check = existing == null
                        ? "" : stripSurroundingQuotes(existing);
                if (check.isEmpty() || isPlaceholder(check)) {
                    if (!lines.get(lastIndex).equals(newLine)) {
                        lines.set(lastIndex, newLine);
                        changed = true;
                    }
                }
                // A real existing value is kept; the environment wins.
            } else if (!existed && lines.size() == 1
                    && lines.get(0).isEmpty()) {
                lines.set(0, newLine);
                changed = true;
            } else if (!lines.isEmpty()
                    && lines.get(lines.size() - 1).isEmpty()) {
                // Append before the trailing newline marker.
                lines.add(lines.size() - 1, newLine);
                changed = true;
            } else {
                lines.add(newLine);
                changed = true;
            }
        }
        if (changed) {
            String out = String.join("\n", lines);
            if (!out.endsWith("\n")) out += "\n";
            BotStore.writeText(file, out);
        }
    }

    private static List<String> envLines(File file) throws Exception {
        if (!file.isFile()) return new ArrayList<>(Arrays.asList(""));
        String text = BotStore.readText(file)
                .replace("\r\n", "\n").replace('\r', '\n');
        return new ArrayList<>(Arrays.asList(text.split("\n", -1)));
    }

    private static int lastEnvLineIndex(List<String> lines, String key) {
        int last = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (envLineValue(lines.get(i), key) != null) last = i;
        }
        return last;
    }

    private static String lastEnvValue(List<String> lines, String key) {
        String value = null;
        for (String line : lines) {
            String v = envLineValue(line, key);
            if (v != null) value = v;
        }
        return value;
    }

    /** Trimmed value of a {@code KEY=VALUE} line, or null if not that key. */
    private static String envLineValue(String line, String key) {
        Matcher m = Pattern.compile(
                "^\\s*(?:export\\s+)?" + Pattern.quote(key) + "\\s*=(.*)$")
                .matcher(line);
        return m.matches() ? m.group(1).trim() : null;
    }

    private static String stripSurroundingQuotes(String value) {
        String v = value.trim();
        if (v.length() >= 2) {
            char first = v.charAt(0);
            char last = v.charAt(v.length() - 1);
            if ((first == '"' || first == '\'') && first == last) {
                return v.substring(1, v.length() - 1).trim();
            }
        }
        return v;
    }

    // ---- pure text transform -------------------------------------------------

    /**
     * Migrates hardcoded secrets in one source file's text.
     *
     * <p>Processing is line-aware: pure comment lines (starting with
     * {@code #} or {@code //}) are left unchanged, and line endings are
     * preserved. Recognised forms are Telegram and Discord token
     * literals in quotes anywhere in code (assigned, passed to a login
     * call, returned, and so on), and quoted values of at least 12
     * characters assigned to secret-named variables such as
     * {@code TOKEN}, {@code BOT_TOKEN}, {@code API_KEY},
     * {@code API_SECRET}, {@code SECRET}, {@code PASSWORD},
     * {@code DISCORD_TOKEN}, or {@code TELEGRAM_TOKEN}, including
     * prefixed names such as {@code OPENAI_API_KEY} and camelCase names
     * such as {@code apiKey}. Token-shaped literals always move to
     * {@code BOT_TOKEN}; other secrets keep their variable name,
     * normalised to upper snake case.
     *
     * @param fileName used only to select the language by extension
     *                 ({@code .py}, {@code .js}, {@code .mjs},
     *                 {@code .cjs}, {@code .ts}); other extensions are
     *                 returned unchanged
     * @param text     source text
     * @param found    receives key to secret value entries; the first
     *                 value seen for a key wins and is never replaced
     * @return the rewritten text, equal to the input when nothing moved
     */
    public static String migrateText(String fileName, String text,
                                     Map<String, String> found) {
        if (text == null || fileName == null) return text;
        String lowerName = fileName.toLowerCase(Locale.ROOT);
        boolean python = lowerName.endsWith(".py");
        boolean node = lowerName.endsWith(".js") || lowerName.endsWith(".mjs")
                || lowerName.endsWith(".cjs") || lowerName.endsWith(".ts");
        if (!python && !node) return text;

        Map<String, String> secrets = found == null
                ? new LinkedHashMap<>() : found;
        boolean hasEnvHelper = python
                && PYTHON_ENV_HELPER.matcher(text).find();

        StringBuilder out = new StringBuilder(text.length());
        int start = 0;
        int length = text.length();
        while (start < length) {
            int end = start;
            while (end < length && text.charAt(end) != '\n'
                    && text.charAt(end) != '\r') {
                end++;
            }
            String line = text.substring(start, end);
            String ending = "";
            if (end < length) {
                if (text.charAt(end) == '\r' && end + 1 < length
                        && text.charAt(end + 1) == '\n') {
                    ending = "\r\n";
                    end += 2;
                } else {
                    ending = text.substring(end, end + 1);
                    end += 1;
                }
            }
            out.append(processLine(line, python, hasEnvHelper, secrets));
            out.append(ending);
            start = end;
        }
        return out.toString();
    }

    private static String processLine(String line, boolean python,
                                      boolean hasEnvHelper,
                                      Map<String, String> found) {
        String trimmed = line.trim();
        if (trimmed.startsWith("\uFEFF")) {
            trimmed = trimmed.substring(1).trim();
        }
        if (trimmed.startsWith("#") || trimmed.startsWith("//")) {
            return line;
        }
        // Strong token shapes first: they always become BOT_TOKEN,
        // wherever the literal appears. Generic secret assignments
        // then handle the remaining quoted values.
        String out = replaceStrongTokens(line, python, hasEnvHelper, found);
        out = replaceQuotedKeyAssignments(out, python, hasEnvHelper, found);
        out = replaceAssignments(out, python, hasEnvHelper, found);
        return out;
    }

    private static String replaceStrongTokens(String line, boolean python,
                                              boolean hasEnvHelper,
                                              Map<String, String> found) {
        Matcher m = QUOTED.matcher(line);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String content = quotedContent(m, 1);
            boolean backtick = m.group(3) != null;
            String value = content == null ? "" : content.trim();
            if ((python && backtick) || content == null
                    || content.contains("${")
                    || !isStrongToken(value) || isPlaceholder(value)
                    || hasUnsafeNeighbour(line, m.start(), m.end())) {
                m.appendReplacement(sb,
                        Matcher.quoteReplacement(m.group()));
                continue;
            }
            found.putIfAbsent("BOT_TOKEN", value);
            m.appendReplacement(sb, Matcher.quoteReplacement(
                    replacementExpression("BOT_TOKEN", python, hasEnvHelper)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String replaceQuotedKeyAssignments(
            String line, boolean python, boolean hasEnvHelper,
            Map<String, String> found) {
        Matcher m = QUOTED_KEY_ASSIGNMENT.matcher(line);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String content = quotedContent(m, 4);
            String value = content == null ? null : unescape(content, python);
            String key = keyForName(m.group(3), value);
            if (key == null || !isGenericSecretValue(value)
                    || (python && m.group(6) != null)
                    || (content != null && content.contains("${"))
                    || hasUnsafeNeighbour(line, valueQuoteStart(m, 4),
                            m.end())) {
                m.appendReplacement(sb,
                        Matcher.quoteReplacement(m.group()));
                continue;
            }
            found.putIfAbsent(key, value);
            m.appendReplacement(sb, Matcher.quoteReplacement(
                    m.group(1)
                            + replacementExpression(key, python, hasEnvHelper)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String replaceAssignments(String line, boolean python,
                                             boolean hasEnvHelper,
                                             Map<String, String> found) {
        Matcher m = ASSIGNMENT.matcher(line);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String content = quotedContent(m, 4);
            String value = content == null ? null : unescape(content, python);
            String key = keyForName(m.group(2), value);
            if (key == null || !isGenericSecretValue(value)
                    || (python && m.group(6) != null)
                    || (content != null && content.contains("${"))
                    || hasUnsafeNeighbour(line, valueQuoteStart(m, 4),
                            m.end())) {
                m.appendReplacement(sb,
                        Matcher.quoteReplacement(m.group()));
                continue;
            }
            found.putIfAbsent(key, value);
            String prefix = m.group(1) == null ? "" : m.group(1);
            m.appendReplacement(sb, Matcher.quoteReplacement(
                    prefix + m.group(2) + m.group(3)
                            + replacementExpression(key, python, hasEnvHelper)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** Content of the matched quoted literal, groups base/base+1/base+2. */
    private static String quotedContent(Matcher m, int base) {
        for (int g = base; g <= base + 2; g++) {
            if (m.group(g) != null) return m.group(g);
        }
        return null;
    }

    /** Index of the opening quote of the matched value literal. */
    private static int valueQuoteStart(Matcher m, int base) {
        for (int g = base; g <= base + 2; g++) {
            if (m.group(g) != null) return m.start(g) - 1;
        }
        return m.start();
    }

    /**
     * True when replacing the literal could change program meaning:
     * a string prefix or tagged template directly before the quote
     * (for example Python {@code f"..."} or {@code b"..."}) , string
     * concatenation or implicit concatenation next to the literal, or
     * percent formatting. Such literals are left for manual review.
     */
    private static boolean hasUnsafeNeighbour(String line, int quoteStart,
                                              int quoteEnd) {
        if (quoteStart > 0) {
            char immediate = line.charAt(quoteStart - 1);
            if (Character.isLetterOrDigit(immediate) || immediate == '_'
                    || immediate == '$') {
                return true;
            }
        }
        int i = quoteStart - 1;
        while (i >= 0 && Character.isWhitespace(line.charAt(i))) i--;
        if (i >= 0 && "+%\"'`".indexOf(line.charAt(i)) >= 0) return true;
        int j = quoteEnd;
        while (j < line.length() && Character.isWhitespace(line.charAt(j))) {
            j++;
        }
        return j < line.length() && "+%\"'`".indexOf(line.charAt(j)) >= 0;
    }

    /**
     * Environment lookup expression for the target language. Python
     * templates define an {@code env(key)} helper reading the
     * {@code BOT_ENV} module global; user code without the helper reads
     * {@code BOT_ENV} directly with an {@code os.environ} fallback.
     * Node code reads the per-bot {@code leafhost.env(key)} helper with
     * a {@code process.env} fallback, both populated by the supervisor
     * from {@code env.properties}.
     */
    private static String replacementExpression(String key, boolean python,
                                                boolean hasEnvHelper) {
        if (python) {
            if (hasEnvHelper) return "env('" + key + "')";
            return "(globals().get('BOT_ENV', {}).get('" + key
                    + "') or __import__('os').environ.get('" + key + "', ''))";
        }
        return "(globalThis.leafhost ? leafhost.env('" + key
                + "') : process.env." + key + " || '')";
    }

    // ---- recognition rules ---------------------------------------------------

    private static boolean isStrongToken(String value) {
        return TELEGRAM_TOKEN.matcher(value).matches()
                || DISCORD_TOKEN.matcher(value).matches()
                || DISCORD_MFA_TOKEN.matcher(value).matches();
    }

    /**
     * Environment key for a variable name, or null when the name is not
     * secret-like. Names are normalised to upper snake case, so
     * {@code apiKey} becomes {@code API_KEY}. A plain {@code TOKEN}
     * becomes {@code BOT_TOKEN} only when the value has a Telegram or
     * Discord token shape; otherwise it stays {@code TOKEN}. Prefixed
     * names keep their full name, for example {@code OPENAI_API_KEY}
     * and {@code DB_PASSWORD}.
     */
    private static String keyForName(String name, String value) {
        if (name == null) return null;
        String normalized = normalizeName(name);
        if (!isSecretName(normalized)) return null;
        if (normalized.equals("TOKEN") && value != null
                && isStrongToken(value.trim())) {
            return "BOT_TOKEN";
        }
        return normalized;
    }

    private static boolean isSecretName(String normalized) {
        if (SECRET_NAMES.contains(normalized)) return true;
        for (String secret : SECRET_NAMES) {
            if (normalized.endsWith("_" + secret)) return true;
        }
        return normalized.equals("SECRET_KEY")
                || normalized.endsWith("_SECRET_KEY")
                || normalized.equals("SECRET_ACCESS_KEY")
                || normalized.endsWith("_SECRET_ACCESS_KEY")
                || normalized.equals("PRIVATE_KEY")
                || normalized.endsWith("_PRIVATE_KEY");
    }

    private static String normalizeName(String name) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '$') continue;
            if (Character.isUpperCase(c) && sb.length() > 0) {
                char prev = name.charAt(i - 1);
                boolean nextIsLower = i + 1 < name.length()
                        && Character.isLowerCase(name.charAt(i + 1));
                if (Character.isLowerCase(prev) || Character.isDigit(prev)
                        || (Character.isUpperCase(prev) && nextIsLower)) {
                    sb.append('_');
                }
            }
            sb.append(Character.toUpperCase(c));
        }
        String normalized = sb.toString().replaceAll("_+", "_");
        while (normalized.startsWith("_")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("_")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    /**
     * A quoted value worth migrating under a secret-named variable:
     * at least 12 characters, not a placeholder, not a URL, file name,
     * format string, or environment reference, and able to round-trip
     * through a single KEY=VALUE line (no control characters and no
     * leading or trailing whitespace, which the environment reader
     * trims).
     */
    private static boolean isGenericSecretValue(String value) {
        if (value == null || value.length() < 12) return false;
        if (!value.equals(value.trim())) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7F) return false;
        }
        if (isPlaceholder(value)) return false;
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.contains("://")) return false;
        if (value.contains("${") || value.contains("{{")
                || value.contains("}}") || value.contains("{}")
                || value.contains("{0}") || value.contains("%s")
                || value.contains("%d")) {
            return false;
        }
        if (value.matches("\\$[A-Za-z_][A-Za-z0-9_]*")
                || value.matches("%[A-Za-z_][A-Za-z0-9_]*%")) {
            return false;
        }
        String[] fileSuffixes = {".py", ".js", ".mjs", ".cjs", ".ts",
                ".json", ".txt", ".md", ".html", ".css", ".png", ".jpg",
                ".db", ".sqlite", ".env", ".properties"};
        for (String suffix : fileSuffixes) {
            if (lower.endsWith(suffix)) return false;
        }
        Set<Character> distinct = new HashSet<>();
        for (int i = 0; i < value.length(); i++) {
            distinct.add(value.charAt(i));
        }
        return distinct.size() > 2;
    }

    /**
     * Placeholder recognition shared by source values and existing
     * environment values. Covers documented examples, template
     * fill-ins, repeated or sequential filler, angle-bracket prompts,
     * and values that are already environment lookups written as text.
     */
    private static boolean isPlaceholder(String value) {
        if (value == null) return true;
        String trimmed = stripSurroundingQuotes(value);
        if (trimmed.isEmpty()) return true;
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (PLACEHOLDER_EXACT.contains(lower)) return true;
        for (String needle : PLACEHOLDER_SUBSTRINGS) {
            if (lower.contains(needle)) return true;
        }
        if (trimmed.contains("<") && trimmed.contains(">")) return true;
        if (lower.startsWith("your") || lower.startsWith("insert")
                || lower.startsWith("replace") || lower.startsWith("enter")
                || lower.startsWith("paste")) {
            return true;
        }
        if (lower.matches("[x\\*._\\-\\s]+")) return true;
        boolean allSame = true;
        for (int i = 1; i < trimmed.length(); i++) {
            if (trimmed.charAt(i) != trimmed.charAt(0)) {
                allSame = false;
                break;
            }
        }
        if (allSame) return true;
        Set<String> segments = new HashSet<>(
                Arrays.asList(lower.split("[^a-z0-9]+")));
        for (String segment : segments) {
            if (PLACEHOLDER_SEGMENTS.contains(segment)) return true;
        }
        if (segments.contains("here") && (segments.contains("token")
                || segments.contains("secret") || segments.contains("key")
                || segments.contains("password")
                || segments.contains("your"))) {
            return true;
        }
        // Template tokens with a filler bot id or filler suffix, for
        // example 000000000:AA followed by repeated characters.
        if (TELEGRAM_TOKEN.matcher(trimmed).matches()) {
            int colon = trimmed.indexOf(':');
            String id = trimmed.substring(0, colon);
            String suffix = trimmed.substring(colon + 1);
            boolean idAllSame = true;
            for (int i = 1; i < id.length(); i++) {
                if (id.charAt(i) != id.charAt(0)) idAllSame = false;
            }
            Set<Character> suffixChars = new HashSet<>();
            for (int i = 0; i < suffix.length(); i++) {
                suffixChars.add(suffix.charAt(i));
            }
            if (idAllSame || id.startsWith("123456")
                    || suffixChars.size() <= 3) {
                return true;
            }
        }
        return false;
    }

    /**
     * Decodes backslash escapes so the stored environment value equals
     * the runtime string value. Unknown escapes keep the backslash in
     * Python and drop it in JavaScript, matching each language.
     */
    private static String unescape(String content, boolean python) {
        if (content.indexOf('\\') < 0) return content;
        StringBuilder sb = new StringBuilder(content.length());
        int i = 0;
        while (i < content.length()) {
            char c = content.charAt(i);
            if (c != '\\' || i + 1 >= content.length()) {
                sb.append(c);
                i++;
                continue;
            }
            char n = content.charAt(i + 1);
            int consumed = 2;
            switch (n) {
                case 'n': sb.append('\n'); break;
                case 't': sb.append('\t'); break;
                case 'r': sb.append('\r'); break;
                case 'b': sb.append('\b'); break;
                case 'f': sb.append('\f'); break;
                case 'v': sb.append('\u000B'); break;
                case 'a':
                    sb.append(python ? '\u0007' : 'a');
                    break;
                case '\\': sb.append('\\'); break;
                case '\'': sb.append('\''); break;
                case '"': sb.append('"'); break;
                case '`': sb.append('`'); break;
                case '$': sb.append('$'); break;
                case '/': sb.append('/'); break;
                case 'x': {
                    Integer decoded = decodeHex(content, i + 2, 2);
                    if (decoded != null) {
                        sb.append((char) decoded.intValue());
                        consumed = 4;
                    } else {
                        appendUnknownEscape(sb, n, python);
                    }
                    break;
                }
                case 'u': {
                    Integer decoded = decodeHex(content, i + 2, 4);
                    if (decoded != null) {
                        sb.append((char) decoded.intValue());
                        consumed = 6;
                    } else {
                        appendUnknownEscape(sb, n, python);
                    }
                    break;
                }
                case 'U': {
                    Integer decoded = python
                            ? decodeHex(content, i + 2, 8) : null;
                    if (decoded != null
                            && decoded.intValue() <= 0xFFFF) {
                        sb.append((char) decoded.intValue());
                        consumed = 10;
                    } else {
                        appendUnknownEscape(sb, n, python);
                    }
                    break;
                }
                default:
                    if (n >= '0' && n <= '7') {
                        int value = 0;
                        int digits = 0;
                        while (digits < 3 && i + 1 + digits < content.length()) {
                            char d = content.charAt(i + 1 + digits);
                            if (d < '0' || d > '7') break;
                            value = value * 8 + (d - '0');
                            digits++;
                        }
                        sb.append((char) value);
                        consumed = 1 + digits;
                    } else {
                        appendUnknownEscape(sb, n, python);
                    }
                    break;
            }
            i += consumed;
        }
        return sb.toString();
    }

    private static void appendUnknownEscape(StringBuilder sb, char n,
                                            boolean python) {
        if (python) sb.append('\\');
        sb.append(n);
    }

    private static Integer decodeHex(String s, int start, int digits) {
        if (start + digits > s.length()) return null;
        try {
            return Integer.valueOf(
                    Integer.parseInt(s.substring(start, start + digits), 16));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
