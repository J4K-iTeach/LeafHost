package com.j4k.leafhost;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Runtime pip installer for Python bots.
 *
 * Chaquopy has no real runtime pip, so LeafHost installs pure-Python
 * packages directly from PyPI: resolve name/version, download a
 * py3-none-any wheel (or a pure-Python sdist when no wheel exists, e.g.
 * pyaes), verify SHA-256 against PyPI metadata, extract safely into the
 * bot's .leafhost-packages/ folder (added to sys.path by runner.py),
 * and record what was installed for list/uninstall.
 *
 * Native-only packages (manylinux/win/mac wheels, C extensions) cannot
 * be installed at runtime on Android; they must be bundled at build
 * time and this installer says exactly that, naming the package.
 */
public final class PipInstaller {
    private PipInstaller() {}

    public interface Progress {
        void onProgress(String level, String message);
    }

    public static final String PACKAGES_DIR = ".leafhost-packages";
    private static final String RECORD = ".leafhost-installed.json";
    private static final long MAX_WHEEL_BYTES = 60L * 1024 * 1024;
    private static final long MAX_JSON_BYTES = 16L * 1024 * 1024;
    private static final long MAX_SDIST_BYTES = 25L * 1024 * 1024;
    private static final long MAX_EXTRACT_BYTES = 250L * 1024 * 1024;
    private static final int MAX_FILES = 12000;
    private static final int MAX_CANDIDATES = 40;
    private static final Object INSTALL_LOCK = new Object();

    /** Packages bundled into the APK at build time (cannot uninstall). */
    public static final String[] BUNDLED = {
            "requests", "httpx", "aiohttp", "python-telegram-bot",
            "beautifulsoup4", "python-dotenv", "schedule"
    };

    /**
     * Bundled packages plus their build-time dependencies (Chaquopy pip
     * installed them into the APK). Skipping these as dependencies is
     * essential: reinstalling e.g. aiohttp at runtime shadows the
     * bundled native build with a pure-Python copy and can break bots.
     */
    private static final Set<String> BUNDLED_ALL = new HashSet<>();
    static {
        for (String b : BUNDLED) BUNDLED_ALL.add(b);
        String[] deps = {
                // requests
                "certifi", "idna", "urllib3", "charset-normalizer",
                // httpx
                "anyio", "httpcore", "h11", "sniffio",
                // aiohttp
                "aiohappyeyeballs", "aiosignal", "attrs", "frozenlist",
                "multidict", "propcache", "yarl", "async-timeout",
                // beautifulsoup4
                "soupsieve", "typing-extensions",
                // python-telegram-bot / misc stdlib-adjacent
                "typing_extensions"
        };
        for (String d : deps) BUNDLED_ALL.add(normalize(d));
    }

    /** Native deps that are optional in practice; skipped with a warning. */
    private static final Set<String> SKIP_NATIVE_OPTIONAL = new HashSet<>();
    static {
        SKIP_NATIVE_OPTIONAL.add("audioop-lts"); // discord.py voice helper
        SKIP_NATIVE_OPTIONAL.add("cryptg");      // telethon speedup
        SKIP_NATIVE_OPTIONAL.add("tgcrypto");    // pyrogram speedup
        SKIP_NATIVE_OPTIONAL.add("uvloop");      // optional event loop
        SKIP_NATIVE_OPTIONAL.add("orjson");      // optional speed JSON
    }

    public static File packagesDir(File botDir) {
        return new File(botDir, PACKAGES_DIR);
    }

    public static boolean isBundled(String name) {
        return BUNDLED_ALL.contains(normalize(name));
    }

    public static String normalize(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.US)
                .replaceAll("[-_.]+", "-");
    }

    // ------------------------------------------------------------- record

    public static Map<String, String> installed(File botDir) {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            JSONObject rec = readRecord(botDir);
            Iterator<String> keys = rec.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                out.put(k, optStr(rec.getJSONObject(k), "version", "?"));
            }
        } catch (Exception ignored) {}
        // Also scan .dist-info folders so the list reflects reality
        // immediately even if the record file lagged or was lost.
        try {
            File[] kids = packagesDir(botDir).listFiles();
            if (kids != null) {
                for (File k : kids) {
                    String n = k.getName();
                    if (!k.isDirectory() || !n.endsWith(".dist-info")) continue;
                    String base = n.substring(0, n.length() - 10);
                    int dash = base.lastIndexOf('-');
                    if (dash <= 0) continue;
                    String name = normalize(base.substring(0, dash));
                    String version = base.substring(dash + 1);
                    if (!out.containsKey(name)) out.put(name, version);
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    private static JSONObject readRecord(File botDir) throws Exception {
        File f = new File(packagesDir(botDir), RECORD);
        if (!f.isFile()) return new JSONObject();
        return new JSONObject(new String(readAll(f), StandardCharsets.UTF_8));
    }

    private static void writeRecord(File botDir, JSONObject rec) throws Exception {
        File dir = packagesDir(botDir);
        if (!dir.exists()) dir.mkdirs();
        File tmp = new File(dir, RECORD + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(rec.toString(2).getBytes(StandardCharsets.UTF_8));
        }
        File target = new File(dir, RECORD);
        if (!tmp.renameTo(target)) {
            try (FileOutputStream out = new FileOutputStream(target)) {
                out.write(rec.toString(2).getBytes(StandardCharsets.UTF_8));
            }
            tmp.delete();
        }
    }

    /** Installed record is only trusted when its files are still present. */
    private static String installedVersion(File botDir, String name) {
        try {
            JSONObject entry = readRecord(botDir).optJSONObject(name);
            if (entry == null) return null;
            JSONArray files = entry.optJSONArray("files");
            if (files == null || files.length() == 0) return null;
            int present = 0;
            for (int i = 0; i < files.length(); i++) {
                if (new File(packagesDir(botDir), files.optString(i, "")).isFile()) present++;
            }
            if (present == 0) return null;
            return optStr(entry, "version", "?");
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------- install

    /** Install one requirement spec, e.g. "requests", "httpx==0.27.2", "discord.py". */
    public static void install(File botDir, String spec, Progress progress) throws Exception {
        synchronized (INSTALL_LOCK) {
            runInstall(() -> {
                for (String one : splitSpecs(spec)) {
                    installOne(botDir, one, new HashSet<>(),
                            new HashSet<>(), progress, 0);
                }
                return null;
            });
        }
    }

    /**
     * Accept what users actually paste: "pyrogram telethon",
     * "pyrogram, telethon", "pip install pyrogram -U",
     * "python -m pip install name==1.2.3", one per line.
     */
    static java.util.List<String> splitSpecs(String raw) {
        String t = raw == null ? "" : raw.trim();
        t = t.replaceAll("(?i)^python3?\\s+-m\\s+pip\\s+install\\s+", "");
        t = t.replaceAll("(?i)^pip3?\\s+install\\s+", "");
        java.util.List<String> out = new ArrayList<>();
        // Split on commas/newlines first, then spaces that are not
        // inside brackets and not part of a version operator.
        for (String chunk : t.split("[,\\n;]+")) {
            String c = chunk.trim();
            if (c.isEmpty()) continue;
            int depth = 0;
            StringBuilder cur = new StringBuilder();
            for (int i = 0; i < c.length(); i++) {
                char ch = c.charAt(i);
                if (ch == '[' || ch == '(') depth++;
                if (ch == ']' || ch == ')') depth--;
                if (depth == 0 && Character.isWhitespace(ch)) {
                    String piece = cur.toString().trim();
                    // Keep "name >= 1.0" together: operator or version
                    // pieces attach to the previous spec.
                    if (!piece.isEmpty() && !out.isEmpty()
                            && (piece.matches("(===|==|!=|<=|>=|<|>|~=).*")
                            || out.get(out.size() - 1)
                                    .matches(".*(===|==|!=|<=|>=|<|>|~=)$"))) {
                        out.set(out.size() - 1,
                                out.get(out.size() - 1) + piece);
                    } else if (!piece.isEmpty()) {
                        out.add(piece);
                    }
                    cur.setLength(0);
                } else {
                    cur.append(ch);
                }
            }
            String piece = cur.toString().trim();
            if (!piece.isEmpty()) {
                if (!out.isEmpty() && (piece.matches("(===|==|!=|<=|>=|<|>|~=).*")
                        || out.get(out.size() - 1)
                                .matches(".*(===|==|!=|<=|>=|<|>|~=)$"))) {
                    out.set(out.size() - 1, out.get(out.size() - 1) + piece);
                } else {
                    out.add(piece);
                }
            }
        }
        // Drop pip flags users paste (-U, --upgrade, --no-cache-dir...).
        out.removeIf(x -> x.startsWith("-"));
        if (out.isEmpty()) out.add(t);
        return out;
    }

    private interface InstallWork { Object run() throws Exception; }

    /**
     * Run install work on a thread with a large stack. Dependency
     * resolution, JSON metadata parsing and archive extraction recurse;
     * the default thread stack on low-RAM phones overflowed during
     * pyrogram/telethon resolution ("stack size 1039KB").
     */
    private static Object runInstall(InstallWork work) throws Exception {
        final Object[] result = new Object[1];
        final Throwable[] failure = new Throwable[1];
        Thread t = new Thread(null, () -> {
            try {
                result[0] = work.run();
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "leafhost-pip-install", 32L * 1024 * 1024);
        t.start();
        try {
            t.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Exception("pip: install interrupted");
        }
        if (failure[0] instanceof Exception) throw (Exception) failure[0];
        if (failure[0] instanceof Error) throw (Error) failure[0];
        if (failure[0] != null) throw new Exception(failure[0].getMessage());
        return result[0];
    }

    /** Install every line of requirements.txt in the bot folder. */
    public static int installRequirements(File botDir, Progress progress) throws Exception {
        synchronized (INSTALL_LOCK) {
            return (Integer) runInstall(() -> installRequirementsLocked(botDir, progress));
        }
    }

    private static int installRequirementsLocked(File botDir, Progress progress) throws Exception {
        {
            File req = new File(botDir, "requirements.txt");
            if (!req.isFile()) throw new Exception("No requirements.txt in this bot folder");
            int count = installRequirementsFile(botDir, req, progress, new HashSet<>());
            File dir = packagesDir(botDir);
            if (!dir.exists()) dir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(new File(dir, ".requirements.sha256"))) {
                out.write(sha256Hex(readAll(req)).getBytes(StandardCharsets.UTF_8));
            }
            return count;
        }
    }

    private static int installRequirementsFile(File botDir, File req, Progress progress,
                                               Set<String> seenFiles) throws Exception {
        if (!seenFiles.add(req.getCanonicalPath())) return 0;
        int count = 0;
        List<String> lines = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(req), StandardCharsets.UTF_8))) {
            String line;
            StringBuilder pending = new StringBuilder();
            while ((line = r.readLine()) != null) {
                String s = line.trim();
                if (s.endsWith("\\")) { // line continuation (incl. --hash lines)
                    pending.append(s, 0, s.length() - 1).append(' ');
                    continue;
                }
                pending.append(s);
                lines.add(pending.toString().trim());
                pending.setLength(0);
            }
            if (pending.length() > 0) lines.add(pending.toString().trim());
        }
        for (String raw : lines) {
            String s = raw;
            if (s.isEmpty() || s.startsWith("#")) continue;
            int hash = s.indexOf(" #");
            if (hash > 0) s = s.substring(0, hash).trim();
            s = s.replaceAll("\\s+--hash=\\S+", "").trim();
            if (s.startsWith("-r ") || s.startsWith("--requirement ")) {
                String rel = s.substring(s.indexOf(' ') + 1).trim();
                File sub = new File(req.getParentFile(), rel);
                if (sub.isFile()) {
                    progress.onProgress("INFO", "pip: reading " + rel);
                    count += installRequirementsFile(botDir, sub, progress, seenFiles);
                } else {
                    progress.onProgress("WARN", "pip: skipping missing requirements file: " + rel);
                }
                continue;
            }
            if (s.startsWith("-")) {
                progress.onProgress("WARN", "pip: skipping unsupported requirements line: " + s);
                continue;
            }
            if (s.contains("://") || s.startsWith("git+") || s.contains(" @ ")) {
                progress.onProgress("WARN", "pip: skipping URL requirement (install by name from PyPI instead): " + s);
                continue;
            }
            int semi = s.indexOf(';');
            if (semi > 0) {
                if (!markerApplies(s.substring(semi + 1), new HashSet<>())) {
                    progress.onProgress("INFO", "pip: skipping (environment marker): " + s);
                    continue;
                }
                s = s.substring(0, semi).trim();
            }
            progress.onProgress("INFO", "pip: installing " + s + " (requirements.txt)");
            installOne(botDir, s, new HashSet<>(), new HashSet<>(), progress, 0);
            count++;
        }
        return count;
    }

    public static boolean requirementsUpToDate(File botDir) {
        try {
            File req = new File(botDir, "requirements.txt");
            if (!req.isFile()) return true;
            File marker = new File(packagesDir(botDir), ".requirements.sha256");
            if (marker.isFile()) {
                String saved = new String(readAll(marker), StandardCharsets.UTF_8).trim();
                if (saved.equals(sha256Hex(readAll(req)))) return true;
            }
            // No (matching) install marker: still up to date when every
            // requirement is already bundled in the APK (e.g. the Telegram
            // template's python-telegram-bot) or installed for this bot.
            // Without this, bundled-only requirements warned on every start.
            return requirementsSatisfied(botDir, req, new HashSet<>());
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean requirementsSatisfied(File botDir, File req,
                                                 Set<String> seenFiles) throws Exception {
        if (!seenFiles.add(req.getCanonicalPath())) return true;
        List<String> lines = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(req), StandardCharsets.UTF_8))) {
            String line;
            StringBuilder pending = new StringBuilder();
            while ((line = r.readLine()) != null) {
                String t = line.trim();
                if (t.endsWith("\\")) {
                    pending.append(t, 0, t.length() - 1).append(' ');
                    continue;
                }
                pending.append(t);
                lines.add(pending.toString().trim());
                pending.setLength(0);
            }
            if (pending.length() > 0) lines.add(pending.toString().trim());
        }
        for (String raw : lines) {
            String t = raw;
            if (t.isEmpty() || t.startsWith("#")) continue;
            int hash = t.indexOf(" #");
            if (hash > 0) t = t.substring(0, hash).trim();
            t = t.replaceAll("\\s+--hash=\\S+", "").trim();
            if (t.startsWith("-r ") || t.startsWith("--requirement ")) {
                File sub = new File(req.getParentFile(),
                        t.substring(t.indexOf(' ') + 1).trim());
                if (!sub.isFile() || !requirementsSatisfied(botDir, sub, seenFiles)) {
                    return false;
                }
                continue;
            }
            if (t.startsWith("-")) continue; // pip option line, nothing to install
            if (t.contains("://") || t.startsWith("git+") || t.contains(" @ ")) {
                return false; // URL requirement cannot be verified as installed
            }
            int semi = t.indexOf(';');
            if (semi > 0) {
                if (!markerApplies(t.substring(semi + 1), new HashSet<>())) continue;
                t = t.substring(0, semi).trim();
            }
            Matcher m = SPEC.matcher(t);
            if (!m.matches()) return false;
            String name = normalize(m.group(1));
            if (isBundled(name)) continue;
            String versionSpec = m.group(4) == null ? "" : m.group(4).trim();
            if (versionSpec.startsWith("(") && versionSpec.endsWith(")")) {
                versionSpec = versionSpec.substring(1, versionSpec.length() - 1).trim();
            }
            String already = installedVersion(botDir, name);
            if (already == null || !satisfies(already, versionSpec)) return false;
        }
        return true;
    }

    // Name group is greedy: the old alternation
    // ([A-Za-z0-9]|[A-Za-z0-9][...]*[A-Za-z0-9]) matched the FIRST
    // single-character branch, so "discord.py" parsed as name "d" +
    // spec "iscord.py". Keep the whole name in one greedy group.
    private static final Pattern SPEC = Pattern.compile(
            "^([A-Za-z0-9][A-Za-z0-9._-]*?)(\\[([^\\]]+)\\])?\\s*((?:===|==|!=|<=|>=|<|>|~=|\\().*)?$");

    private static void installOne(File botDir, String spec, Set<String> extras,
                                   Set<String> stack, Progress progress, int depth) throws Exception {
        if (depth > 16) throw new Exception("pip: dependency chain too deep at " + spec);
        String clean = spec.trim();
        int semi = clean.indexOf(';');
        if (semi > 0) clean = clean.substring(0, semi).trim();
        if (clean.contains("://")) {
            String url = clean.contains(" @ ")
                    ? clean.substring(clean.indexOf(" @ ") + 3).trim()
                    : clean;
            if (url.toLowerCase(Locale.US).contains(".whl")) {
                installWheelUrl(botDir, url, progress, stack, depth);
                return;
            }
            throw new Exception("pip: only direct .whl links are supported "
                    + "for URL installs. Install by PyPI name instead: "
                    + spec);
        }
        Matcher m = SPEC.matcher(clean);
        if (!m.matches()) throw new Exception("pip: cannot parse requirement: " + spec);
        String name = normalize(m.group(1));
        Set<String> wantExtras = new HashSet<>(extras);
        if (m.group(3) != null) {
            for (String e : m.group(3).split(",")) {
                wantExtras.add(normalize(e.trim()));
            }
        }
        String versionSpec = m.group(4) == null ? "" : m.group(4).trim();
        if (versionSpec.startsWith("(") && versionSpec.endsWith(")")) {
            versionSpec = versionSpec.substring(1, versionSpec.length() - 1).trim();
        }

        // Bundled packages (and their bundled deps) are skipped at ANY
        // depth. Reinstalling them at runtime shadows the APK build.
        if (isBundled(name)) {
            progress.onProgress("OK", "pip: " + name + " is already bundled in LeafHost, no install needed");
            return;
        }
        if (depth > 0 && SKIP_NATIVE_OPTIONAL.contains(name)) {
            progress.onProgress("WARN", "pip: skipping optional native package " + name
                    + " (the related optional feature is unavailable)");
            return;
        }
        String already = installedVersion(botDir, name);
        if (already != null && satisfies(already, versionSpec)) {
            progress.onProgress("INFO", "pip: " + name + " " + already + " already installed");
            if (!wantExtras.isEmpty()) {
                // Extras may add dependencies that were not installed before.
                installDeps(botDir, name, already, wantExtras, stack, progress, depth);
            }
            return;
        }
        if (stack.contains(name)) {
            progress.onProgress("INFO", "pip: " + name + " is already being installed (dependency cycle), skipping");
            return;
        }
        stack.add(name);
        try {
            doInstall(botDir, name, spec, versionSpec, wantExtras, stack, progress, depth);
        } finally {
            stack.remove(name);
        }
    }


    /** Install a direct .whl link, then its Requires-Dist deps. */
    private static void installWheelUrl(File botDir, String url,
                                        Progress progress,
                                        Set<String> stack, int depth)
            throws Exception {
        String filename = url.substring(url.lastIndexOf('/') + 1);
        int q = filename.indexOf('?');
        if (q > 0) filename = filename.substring(0, q);
        String[] parts = filename.substring(0, filename.length() - 4)
                .split("-");
        if (parts.length < 2) {
            throw new Exception("pip: cannot read wheel name: " + filename);
        }
        String name = normalize(parts[0]);
        String version = parts[1];
        if (isBundled(name)) {
            progress.onProgress("OK", "pip: " + name
                    + " is already bundled in LeafHost");
            return;
        }
        progress.onProgress("INFO", "pip: downloading " + filename + " ...");
        File dir = packagesDir(botDir);
        if (!dir.exists()) dir.mkdirs();
        File tmp = new File(dir, ".download-" + name + ".tmp");
        List<String> files;
        try {
            downloadToFile(url, name, tmp);
            removeRecordedFiles(botDir, name);
            try (FileInputStream in = new FileInputStream(tmp)) {
                files = extractWheel(in, dir);
            }
        } finally {
            tmp.delete();
        }
        finishInstall(botDir, name, url, version, files, progress);
        // Dependencies from the wheel METADATA.
        try {
            File meta = null;
            for (String f : files) {
                if (f.endsWith(".dist-info/METADATA")) {
                    meta = new File(dir, f);
                    break;
                }
            }
            if (meta != null && meta.isFile()) {
                String text = new String(readAll(meta),
                        StandardCharsets.UTF_8);
                for (String line : text.split("\n")) {
                    if (!line.startsWith("Requires-Dist:")) continue;
                    String dep = line.substring(14).trim();
                    int semi = dep.indexOf(';');
                    if (semi > 0) {
                        if (!markerApplies(dep.substring(semi + 1),
                                new HashSet<>())) continue;
                        dep = dep.substring(0, semi).trim();
                    }
                    if (!dep.isEmpty()) {
                        installOne(botDir, dep, new HashSet<>(), stack,
                                progress, depth + 1);
                    }
                }
            }
        } catch (Exception e) {
            progress.onProgress("WARN", "pip: " + name
                    + " installed; a dependency could not be resolved: "
                    + e.getMessage());
        }
    }

    private static void doInstall(File botDir, String name, String spec, String versionSpec,
                                  Set<String> wantExtras, Set<String> stack,
                                  Progress progress, int depth) throws Exception {
        progress.onProgress("INFO", "pip: resolving " + spec + " from PyPI...");
        JSONObject meta = fetchJson("https://pypi.org/pypi/" + name + "/json", name);
        JSONObject info = meta.optJSONObject("info");
        JSONObject releases = meta.optJSONObject("releases");
        if (info == null || releases == null) {
            throw new Exception("pip: " + name + " was not found on PyPI. Check the package name.");
        }
        String latest = optStr(info, "version", "");
        List<String> versions = new ArrayList<>();
        Iterator<String> keys = releases.keys();
        while (keys.hasNext()) {
            String v = keys.next();
            if (isPrerelease(v) && !specMentionsPrerelease(versionSpec)
                    && !v.equals(latest)) continue;
            JSONArray files = releases.optJSONArray(v);
            if (files != null && files.length() > 0 && satisfies(v, versionSpec)) {
                versions.add(v);
            }
        }
        if (versions.isEmpty()) {
            throw new Exception("pip: no version of " + name + " matches \"" + versionSpec
                    + "\" (latest on PyPI is " + latest + ").");
        }
        Collections.sort(versions, (a, b) -> compareVersions(b, a));

        JSONObject chosenInfo = null;
        JSONObject chosenFile = null;
        String chosenVersion = null;
        boolean sawNativeOnly = false;
        boolean sawRequiresPython = false;
        String lastRequiresPython = "";
        int tried = 0;
        for (String v : versions) {
            if (++tried > MAX_CANDIDATES) break;
            JSONObject vm;
            JSONArray urls;
            JSONObject vinfo;
            if (v.equals(latest) && meta.optJSONArray("urls") != null) {
                vm = meta;
                urls = meta.optJSONArray("urls");
                vinfo = info;
            } else {
                try {
                    vm = fetchJson("https://pypi.org/pypi/" + name + "/" + v + "/json", name);
                } catch (Exception e) {
                    progress.onProgress("WARN", "pip: could not read " + name + " " + v
                            + " metadata (" + e.getMessage() + "), trying older version");
                    continue;
                }
                urls = vm.optJSONArray("urls");
                vinfo = vm.optJSONObject("info");
            }
            String rpInfo = optStr(vinfo, "requires_python", "");
            if (!requiresPythonOk(rpInfo)) {
                sawRequiresPython = true;
                lastRequiresPython = rpInfo;
                continue;
            }
            JSONObject f = pickInstallable(urls);
            if (f != null) {
                chosenInfo = vinfo;
                chosenFile = f;
                chosenVersion = v;
                break;
            }
            if (hasNativeWheel(urls)) sawNativeOnly = true;
        }
        if (chosenFile == null) {
            if (SKIP_NATIVE_OPTIONAL.contains(name)) {
                progress.onProgress("WARN", "pip: skipping optional native package " + name
                        + " (no pure-Python build; the related optional feature is unavailable)");
                return;
            }
            if (sawRequiresPython && !sawNativeOnly) {
                throw new Exception("pip: " + name + " needs Python " + lastRequiresPython
                        + " (LeafHost runs Python " + BuildConfig.PYTHON_VERSION + "). Try an older/newer version, e.g. "
                        + name + "==<version>.");
            }
            throw new Exception("pip: " + name + " is a native package with no pure-Python "
                    + "build for Android/Python " + BuildConfig.PYTHON_VERSION + ", so it cannot be installed at runtime. "
                    + "Try an older version with a pure-Python build, e.g. "
                    + name + "==<older-version>.");
        }

        String url = optStr(chosenFile, "url", "");
        String filename = optStr(chosenFile, "filename", name);
        String expectedSha = "";
        JSONObject digests = chosenFile.optJSONObject("digests");
        if (digests != null) expectedSha = optStr(digests, "sha256", "");
        progress.onProgress("INFO", "pip: downloading " + filename + " ...");
        File dir = packagesDir(botDir);
        if (!dir.exists()) dir.mkdirs();
        // Stream to disk and hash while downloading: holding a whole
        // wheel (up to 60 MB) in RAM beside Chaquopy and running bots
        // can OOM-kill the app on low-RAM phones mid-install.
        File tmp = new File(dir, ".download-" + name + ".tmp");
        try {
            String actualSha = downloadToFile(url, name, tmp);
            if (!expectedSha.isEmpty() && !actualSha.equalsIgnoreCase(expectedSha)) {
                throw new Exception("pip: SHA-256 mismatch for " + filename
                        + ". The download may be corrupted; tap Retry.");
            }
            removeRecordedFiles(botDir, name);
            List<String> files;
            if (filename.endsWith(".whl")) {
                try (FileInputStream in = new FileInputStream(tmp)) {
                    files = extractWheel(in, dir);
                }
            } else {
                if (tmp.length() > MAX_SDIST_BYTES) {
                    throw new Exception("pip: " + name
                            + " source package is too large to install on this phone.");
                }
                progress.onProgress("INFO", "pip: " + name + " has no wheel; installing pure-Python source package");
                files = extractSdist(readAll(tmp), filename, dir, name, chosenVersion);
            }
            finishInstall(botDir, name, spec, chosenVersion, files, progress);
        } finally {
            tmp.delete();
        }
        installDepsFromInfo(botDir, name, chosenInfo, wantExtras, stack, progress, depth);
    }

    private static void finishInstall(File botDir, String name, String spec,
                                      String chosenVersion, List<String> files,
                                      Progress progress) throws Exception {
        JSONObject rec = readRecord(botDir);
        JSONObject entry = new JSONObject();
        entry.put("version", chosenVersion);
        entry.put("spec", spec);
        entry.put("files", new JSONArray(files));
        rec.put(name, entry);
        writeRecord(botDir, rec);
        progress.onProgress("OK", "pip: installed " + name + " " + chosenVersion
                + " (" + files.size() + " files)");
    }

    /** Fetch metadata for an already-installed version to resolve extras. */
    private static void installDeps(File botDir, String name, String version,
                                    Set<String> extras, Set<String> stack,
                                    Progress progress, int depth) throws Exception {
        try {
            JSONObject vm = fetchJson("https://pypi.org/pypi/" + name + "/" + version + "/json", name);
            installDepsFromInfo(botDir, name, vm.optJSONObject("info"), extras, stack, progress, depth);
        } catch (Exception e) {
            progress.onProgress("WARN", "pip: could not resolve extras for " + name
                    + " (" + e.getMessage() + ")");
        }
    }

    private static void installDepsFromInfo(File botDir, String name, JSONObject info,
                                            Set<String> wantExtras, Set<String> stack,
                                            Progress progress, int depth) throws Exception {
        JSONArray deps = info == null ? null : info.optJSONArray("requires_dist");
        if (deps == null) return;
        for (int i = 0; i < deps.length(); i++) {
            String dep = deps.optString(i, "").trim();
            if (dep.isEmpty()) continue;
            String depSpec = dep;
            int semi = dep.indexOf(';');
            if (semi > 0) {
                if (!markerApplies(dep.substring(semi + 1), wantExtras)) continue;
                depSpec = dep.substring(0, semi).trim();
            }
            try {
                installOne(botDir, depSpec, new HashSet<>(), stack, progress, depth + 1);
            } catch (Exception e) {
                throw new Exception("pip: dependency of " + name + " failed: " + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------- uninstall

    public static void uninstall(File botDir, String name) throws Exception {
        synchronized (INSTALL_LOCK) {
            String n = normalize(name);
            if (isBundled(n)) throw new Exception(n + " is bundled in LeafHost and cannot be uninstalled");
            JSONObject rec = readRecord(botDir);
            if (!rec.has(n)) throw new Exception(n + " is not installed for this bot");
            removeRecordedFiles(botDir, n);
            rec.remove(n);
            writeRecord(botDir, rec);
        }
    }

    private static void removeRecordedFiles(File botDir, String name) {
        try {
            JSONObject rec = readRecord(botDir);
            JSONObject entry = rec.optJSONObject(name);
            if (entry == null) return;
            JSONArray files = entry.optJSONArray("files");
            File dir = packagesDir(botDir);
            String base = dir.getCanonicalPath();
            if (files != null) {
                for (int i = 0; i < files.length(); i++) {
                    File f = new File(dir, files.optString(i, ""));
                    if (f.getCanonicalPath().startsWith(base + File.separator)) f.delete();
                }
            }
            pruneEmptyDirs(dir, dir);
        } catch (Exception ignored) {}
    }

    private static void pruneEmptyDirs(File root, File dir) {
        File[] kids = dir.listFiles();
        if (kids != null) {
            for (File k : kids) if (k.isDirectory()) pruneEmptyDirs(root, k);
        }
        if (!dir.equals(root)) {
            String[] left = dir.list();
            if (left != null && left.length == 0) dir.delete();
        }
    }

    // ------------------------------------------------------------- wheel/sdist

    /**
     * Pick an installable file: pure wheel first (py3/cp313/abi3/py2.py3
     * -none-any; py27-none-any as last resort for compatible packages
     * like PySocks), then a pure-Python sdist. Native wheels rejected.
     */
    private static JSONObject pickInstallable(JSONArray urls) {
        if (urls == null) return null;
        JSONObject best = null;
        int bestScore = -1;
        JSONObject sdist = null;
        for (int i = 0; i < urls.length(); i++) {
            JSONObject f = urls.optJSONObject(i);
            if (f == null || f.optBoolean("yanked", false)) continue;
            String rp = optStr(f, "requires_python", "");
            if (!rp.isEmpty() && !requiresPythonOk(rp)) continue;
            String fn = optStr(f, "filename", "");
            String type = optStr(f, "packagetype", "");
            if ("sdist".equals(type) || fn.endsWith(".tar.gz") || fn.endsWith(".zip")) {
                if (sdist == null && (fn.endsWith(".tar.gz") || fn.endsWith(".zip"))) sdist = f;
                continue;
            }
            if (!fn.endsWith(".whl")) continue;
            String[] parts = fn.substring(0, fn.length() - 4).split("-");
            if (parts.length < 5) continue;
            String pyTag = parts[parts.length - 3];
            String abiTag = parts[parts.length - 2];
            String platTag = parts[parts.length - 1];
            boolean androidWheel = platTag.contains("android");
            if (!"any".equals(platTag) && !androidWheel) continue;
            if (!"none".equals(abiTag) && !"abi3".equals(abiTag)
                    && !abiTag.startsWith("cp3")) continue;
            int score = -1;
            for (String t : pyTag.split("\\.")) {
                if (t.equals("cp313") || t.equals("py313")) score = Math.max(score, 100);
                else if (t.equals("py3")) score = Math.max(score, 90);
                else if (t.equals("abi3") || t.startsWith("cp3")) score = Math.max(score, 80);
                else if (t.matches("py3(1[0-2]|[0-9])")) score = Math.max(score, 70);
                else if (t.equals("py2")) score = Math.max(score, 10);
            }
            if (androidWheel) score = Math.min(score, 60);
            if (score > bestScore) { bestScore = score; best = f; }
        }
        return best != null ? best : sdist;
    }

    private static boolean hasNativeWheel(JSONArray urls) {
        if (urls == null) return false;
        for (int i = 0; i < urls.length(); i++) {
            JSONObject f = urls.optJSONObject(i);
            if (f == null) continue;
            String fn = optStr(f, "filename", "");
            if (fn.endsWith(".whl") && !fn.endsWith("-none-any.whl")) return true;
        }
        return false;
    }

    private static String safeRel(String name) throws Exception {
        String rel = name.replace('\\', '/');
        if (rel.startsWith("/") || rel.matches("^[A-Za-z]:.*")) {
            throw new Exception("pip: unsafe path in package: " + name);
        }
        for (String seg : rel.split("/")) {
            if (seg.equals("..")) throw new Exception("pip: unsafe path in package: " + name);
        }
        return rel;
    }

    private static List<String> extractWheel(InputStream data, File dir) throws Exception {
        List<String> files = new ArrayList<>();
        String base = dir.getCanonicalPath();
        long total = 0;
        try (ZipInputStream zip = new ZipInputStream(data)) {
            ZipEntry entry;
            byte[] buf = new byte[16384];
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                String rel = safeRel(entry.getName());
                int dataIdx = rel.indexOf(".data/");
                if (dataIdx >= 0) {
                    String rest = rel.substring(dataIdx + 6);
                    if (rest.startsWith("purelib/")) rel = rest.substring(8);
                    else if (rest.startsWith("platlib/")) rel = rest.substring(8);
                    else if (rest.startsWith("data/")) rel = rest.substring(5);
                    else continue; // scripts/headers: not importable
                    if (rel.isEmpty()) continue;
                }
                File out = new File(dir, rel);
                if (!out.getCanonicalPath().startsWith(base + File.separator)) {
                    throw new Exception("pip: unsafe path in wheel: " + entry.getName());
                }
                File parent = out.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    int n;
                    while ((n = zip.read(buf)) > 0) {
                        total += n;
                        if (total > MAX_EXTRACT_BYTES) throw new Exception("pip: package too large to install");
                        fos.write(buf, 0, n);
                    }
                }
                files.add(rel);
                if (files.size() > MAX_FILES) throw new Exception("pip: too many files in package");
            }
        }
        if (files.isEmpty()) throw new Exception("pip: wheel contained no files");
        return files;
    }

    /**
     * Decide whether an sdist really needs a compiler, or is pure Python
     * we can install by copying files (e.g. pyaes 1.6.1: setup.py with
     * packages=['pyaes'] only -- an earlier version of this check, plus
     * the requires_python null bug, wrongly reported it as native).
     *
     * Rules, in order:
     *  - Compiled binaries (.so/.pyd/.dll) inside the importable package
     *    are native; ones under tests/examples/docs are ignored.
     *  - A native build backend declared in [build-system] of
     *    pyproject.toml (maturin, setuptools-rust, scikit-build,
     *    meson-python) is native. Cython as a build requirement alone is
     *    not: many projects ship pre-generated C with a pure fallback,
     *    and the generated C is only compiled if setup.py wires it up.
     *  - setup.py/setup.cfg only count when they actually declare
     *    compiled extensions (Extension(...), ext_modules=<non-empty>,
     *    cffi_modules, RustExtension, cythonize(...)), after stripping
     *    comments and docstrings/long descriptions so words like
     *    "extension" in prose cannot false-positive.
     *  - Loose C/C++/Rust/Cython sources (.c/.cpp/.rs/.pyx/.pxd,
     *    Cargo.toml) outside tests/examples/docs only count when the
     *    build config references them or declares extensions; an
     *    optional accelerator source with a pure-Python fallback still
     *    installs and imports as pure Python.
     * Returns a short reason, or null when the sdist is pure Python.
     */
    private static String nativeSdistReason(Map<String, byte[]> rel) {
        // Compiled binaries in importable locations.
        for (String p : rel.keySet()) {
            String low = p.toLowerCase(Locale.US);
            if ((low.endsWith(".so") || low.endsWith(".pyd") || low.endsWith(".dll"))
                    && !isNonImportablePath(low)) {
                return "contains compiled binary " + p;
            }
        }
        String setupPy = buildFileText(rel, "setup.py");
        String setupCfg = buildFileText(rel, "setup.cfg");
        String pyproject = buildFileText(rel, "pyproject.toml");
        String setupCode = stripPythonCommentsAndStrings(setupPy);
        String cfgCode = stripHashComments(setupCfg);
        String tomlCode = stripHashComments(pyproject);

        // Native build backends declared for building this sdist.
        String buildSystem = tomlSection(tomlCode, "build-system");
        String[] nativeBackends = {"maturin", "setuptools-rust", "setuptools_rust",
                "scikit-build", "scikit_build", "meson-python", "meson_python"};
        for (String backend : nativeBackends) {
            if (buildSystem.contains(backend)) return "build backend " + backend;
        }
        if (tomlCode.contains("[tool.maturin]") || tomlCode.contains("[tool.scikit-build]")
                || tomlCode.contains("[tool.meson-python]")) {
            return "native build configuration in pyproject.toml";
        }
        // Extensions actually declared in setup.py / setup.cfg.
        if (declaresExtensions(setupCode) || declaresExtensions(cfgCode)) {
            return "setup declares compiled extensions";
        }
        if (!hasOptionalExtensionFallback(setupCode)
                && (setupCode.contains("rustextension") || setupCode.contains("cffi_modules")
                || setupCode.contains("cythonize("))) {
            return "setup builds a compiled extension";
        }
        // Native sources only matter if the build config uses them.
        String buildText = setupCode + "\n" + cfgCode + "\n" + tomlCode;
        for (String p : rel.keySet()) {
            String low = p.toLowerCase(Locale.US);
            if (isNonImportablePath(low)) continue;
            boolean nativeSource = low.endsWith(".rs") || low.endsWith(".pyx")
                    || low.endsWith(".pxd") || low.endsWith("cargo.toml")
                    || low.endsWith(".c") || low.endsWith(".cpp")
                    || low.endsWith(".cc") || low.endsWith(".cxx");
            if (!nativeSource) continue;
            String base = low.substring(low.lastIndexOf('/') + 1);
            if (buildText.contains(base) || buildText.contains(low)) {
                return "build compiles " + p;
            }
            // A Cargo workspace at the root with a maturin/setuptools-rust
            // style layout but no backend line we recognized.
            if (low.equals("cargo.toml") && buildText.contains("rust")) {
                return "Rust build (Cargo.toml)";
            }
        }
        return null;
    }

    private static boolean isNonImportablePath(String lowPath) {
        String[] seg = lowPath.split("/");
        for (String part : seg) {
            if (part.equals("tests") || part.equals("test") || part.equals("testing")
                    || part.equals("examples") || part.equals("example")
                    || part.equals("docs") || part.equals("doc")
                    || part.equals("benchmarks") || part.equals("benchmark")
                    || part.equals("samples") || part.equals("__pycache__")) {
                return true;
            }
        }
        return false;
    }

    private static String buildFileText(Map<String, byte[]> rel, String name) {
        byte[] content = rel.get(name);
        if (content == null) {
            // src layout still keeps build files at the sdist root, but be
            // forgiving about one extra folder level.
            for (Map.Entry<String, byte[]> e : rel.entrySet()) {
                if (e.getKey().endsWith("/" + name)) { content = e.getValue(); break; }
            }
        }
        return content == null ? ""
                : new String(content, StandardCharsets.UTF_8).toLowerCase(Locale.US);
    }

    /** True when setup code declares a non-empty compiled extension list. */
    private static boolean declaresExtensions(String code) {
        if (code.isEmpty()) return false;
        // Optional accelerator with a pure-Python fallback, e.g.
        //   try: ext_modules = [Extension(...)]
        //   except Exception: ext_modules = []
        // Installing the .py files works, so do not reject it.
        if (hasOptionalExtensionFallback(code)) return false;
        if (Pattern.compile("\\bextension\\s*\\(").matcher(code).find()) return true;
        Matcher m = Pattern.compile("ext_modules\\s*=\\s*([^\\n\\]]*)").matcher(code);
        while (m.find()) {
            String value = m.group(1).trim();
            // ext_modules=[] / None / () means pure Python.
            if (!value.isEmpty() && !value.startsWith("[]") && !value.startsWith("()")
                    && !value.startsWith("none")) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasOptionalExtensionFallback(String code) {
        return code.contains("except")
                && Pattern.compile("ext_modules\\s*=\\s*(\\[\\]|none|\\(\\))")
                        .matcher(code).find();
    }

    /** Remove # comments (setup.cfg / pyproject.toml), keep the rest. */
    private static String stripHashComments(String text) {
        if (text == null || text.isEmpty()) return "";
        StringBuilder out = new StringBuilder(text.length());
        for (String line : text.split("\n", -1)) {
            int hash = line.indexOf('#');
            out.append(hash >= 0 ? line.substring(0, hash) : line).append('\n');
        }
        return out.toString();
    }

    /**
     * Remove comments and string literals from setup.py so prose in a
     * long_description (e.g. the word "extension") cannot trigger the
     * native check. Importable names/keywords outside strings remain.
     */
    private static String stripPythonCommentsAndStrings(String text) {
        if (text == null || text.isEmpty()) return "";
        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        int n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            if (c == '#') {
                while (i < n && text.charAt(i) != '\n') i++;
            } else if (c == '"' || c == '\'') {
                boolean triple = i + 2 < n && text.charAt(i + 1) == c
                        && text.charAt(i + 2) == c;
                if (triple) {
                    i += 3;
                    while (i + 2 < n && !(text.charAt(i) == c
                            && text.charAt(i + 1) == c && text.charAt(i + 2) == c)) i++;
                    i = Math.min(n, i + 3);
                } else {
                    i++;
                    while (i < n && text.charAt(i) != c && text.charAt(i) != '\n') {
                        if (text.charAt(i) == '\\') i++;
                        i++;
                    }
                    i = Math.min(n, i + 1);
                }
                out.append("\"\"");
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    /** Extract one [section] body from TOML text (already lowercased). */
    private static String tomlSection(String toml, String section) {
        String header = "[" + section + "]";
        int start = toml.indexOf(header);
        if (start < 0) return "";
        int bodyStart = start + header.length();
        int next = toml.indexOf("\n[", bodyStart);
        return next < 0 ? toml.substring(bodyStart) : toml.substring(bodyStart, next);
    }

    /**
     * Pure-Python sdist install (no wheel on PyPI, e.g. pyaes): unpack,
     * refuse C extensions, copy package dirs (with __init__.py) and
     * top-level modules from the root or src/ layout, synthesize
     * dist-info so importlib.metadata works.
     */
    private static List<String> extractSdist(byte[] data, String filename, File dir,
                                             String name, String version) throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        if (filename.endsWith(".zip")) {
            try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(data))) {
                ZipEntry e;
                while ((e = zip.getNextEntry()) != null) {
                    if (e.isDirectory()) continue;
                    entries.put(safeRel(e.getName()), readStream(zip, MAX_EXTRACT_BYTES));
                }
            }
        } else {
            readTarGz(data, entries);
        }
        if (entries.isEmpty()) throw new Exception("pip: " + name + " source package was empty");
        // Strip single top-level wrapper folder (name-version/).
        String prefix = commonPrefix(entries.keySet());
        Map<String, byte[]> rel = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            String p = prefix.isEmpty() ? e.getKey() : e.getKey().substring(prefix.length());
            if (!p.isEmpty()) rel.put(p, e.getValue());
        }
        String nativeReason = nativeSdistReason(rel);
        if (nativeReason != null) {
            throw new Exception("pip: " + name + " is a native package (" + nativeReason
                    + ") with no pure-Python build for Android/Python " + BuildConfig.PYTHON_VERSION + ", so it cannot "
                    + "be installed at runtime. It must be bundled into LeafHost at build "
                    + "time; request it from J4K iTeach support.");
        }
        String root = "";
        boolean srcLayout = false;
        for (String p : rel.keySet()) {
            if (p.startsWith("src/") && p.endsWith("/__init__.py")) srcLayout = true;
        }
        if (srcLayout) root = "src/";
        // Package dirs = dirs (under root) containing __init__.py, top level.
        Set<String> packages = new HashSet<>();
        for (String p : rel.keySet()) {
            if (!p.startsWith(root)) continue;
            String rest = p.substring(root.length());
            String[] seg = rest.split("/");
            if (seg.length == 2 && seg[1].equals("__init__.py")) packages.add(seg[0]);
        }
        List<String> files = new ArrayList<>();
        String base = dir.getCanonicalPath();
        long total = 0;
        for (Map.Entry<String, byte[]> e : rel.entrySet()) {
            String p = e.getKey();
            if (!p.startsWith(root)) continue;
            String rest = p.substring(root.length());
            String[] seg = rest.split("/");
            boolean inPackage = packages.contains(seg[0]);
            boolean topModule = seg.length == 1 && seg[0].endsWith(".py")
                    && !seg[0].equals("setup.py") && !seg[0].equals("conftest.py");
            if (!inPackage && !topModule) continue;
            if (seg[0].equals("tests") || seg[0].equals("test")) continue;
            File out = new File(dir, rest);
            if (!out.getCanonicalPath().startsWith(base + File.separator)) continue;
            File parent = out.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(e.getValue());
            }
            total += e.getValue().length;
            if (total > MAX_EXTRACT_BYTES) throw new Exception("pip: package too large to install");
            files.add(rest);
            if (files.size() > MAX_FILES) throw new Exception("pip: too many files in package");
        }
        if (files.isEmpty()) {
            throw new Exception("pip: " + name + " source package has no importable Python "
                    + "package LeafHost can install automatically.");
        }
        // Synthesize dist-info.
        String dist = name.replace('-', '_') + "-" + version + ".dist-info";
        File di = new File(dir, dist);
        di.mkdirs();
        String metadata = "Metadata-Version: 2.1\nName: " + name + "\nVersion: " + version + "\n";
        writeText(new File(di, "METADATA"), metadata);
        writeText(new File(di, "WHEEL"), "Wheel-Version: 1.0\nGenerator: LeafHost pip\nRoot-Is-Purelib: true\nTag: py3-none-any\n");
        StringBuilder top = new StringBuilder();
        for (String p : packages) top.append(p).append('\n');
        writeText(new File(di, "top_level.txt"), top.toString());
        StringBuilder record = new StringBuilder();
        for (String f : files) record.append(f).append(",,\n");
        record.append(dist).append("/METADATA,,\n").append(dist).append("/WHEEL,,\n")
                .append(dist).append("/top_level.txt,,\n").append(dist).append("/RECORD,,\n");
        writeText(new File(di, "RECORD"), record.toString());
        files.add(dist + "/METADATA");
        files.add(dist + "/WHEEL");
        files.add(dist + "/top_level.txt");
        files.add(dist + "/RECORD");
        return files;
    }

    private static void writeText(File f, String text) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String commonPrefix(Set<String> paths) {
        String prefix = null;
        for (String p : paths) {
            int slash = p.indexOf('/');
            if (slash < 0) return "";
            String first = p.substring(0, slash + 1);
            if (prefix == null) prefix = first;
            else if (!prefix.equals(first)) return "";
        }
        return prefix == null ? "" : prefix;
    }

    private static byte[] readStream(InputStream in, long cap) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] b = new byte[16384];
        int n;
        while ((n = in.read(b)) > 0) {
            buf.write(b, 0, n);
            if (buf.size() > cap) throw new Exception("pip: package too large to install");
        }
        return buf.toByteArray();
    }

    /** Minimal ustar/pax/GNU-longname tar reader for .tar.gz sdists. */
    private static void readTarGz(byte[] data, Map<String, byte[]> entries) throws Exception {
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(data))) {
            byte[] header = new byte[512];
            String longName = null;
            while (true) {
                int read = readFully(gz, header);
                if (read < 512) break;
                boolean empty = true;
                for (byte x : header) if (x != 0) { empty = false; break; }
                if (empty) break;
                String name = tarString(header, 0, 100);
                String prefix = tarString(header, 345, 155);
                if (!prefix.isEmpty()) name = prefix + "/" + name;
                long size = tarOctal(header, 124, 12);
                char type = (char) header[156];
                byte[] content = new byte[(int) Math.min(size, MAX_EXTRACT_BYTES)];
                readFully(gz, content);
                long skip = ((size + 511) / 512) * 512 - size;
                skipFully(gz, skip);
                if (type == 'L') { // GNU long name
                    longName = new String(content, StandardCharsets.UTF_8).replace("\0", "");
                    continue;
                }
                if (type == 'x') { // pax extended header
                    String pax = new String(content, StandardCharsets.UTF_8);
                    Matcher pm = Pattern.compile("path=([^\\n]+)").matcher(pax);
                    if (pm.find()) longName = pm.group(1);
                    continue;
                }
                if (longName != null) { name = longName; longName = null; }
                if (type != '0' && type != 0) continue; // regular files only
                if (name.endsWith("/")) continue;
                entries.put(safeRel(name), content);
                if (entries.size() > MAX_FILES) throw new Exception("pip: too many files in package");
            }
        }
    }

    private static int readFully(InputStream in, byte[] buf) throws Exception {
        int total = 0;
        while (total < buf.length) {
            int n = in.read(buf, total, buf.length - total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }

    private static void skipFully(InputStream in, long bytes) throws Exception {
        byte[] buf = new byte[8192];
        long left = bytes;
        while (left > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) break;
            left -= n;
        }
    }

    private static String tarString(byte[] h, int off, int len) {
        int end = off;
        while (end < off + len && h[end] != 0) end++;
        return new String(h, off, end - off, StandardCharsets.UTF_8).trim();
    }

    private static long tarOctal(byte[] h, int off, int len) {
        String s = tarString(h, off, len).trim();
        if (s.isEmpty()) return 0;
        try { return Long.parseLong(s, 8); } catch (Exception e) { return 0; }
    }

    // ------------------------------------------------------------- versions

    static boolean isPrerelease(String v) {
        return v.toLowerCase(Locale.US)
                .matches(".*(\\.?(a|b|c|rc|alpha|beta|pre|preview|dev)\\.?[0-9]+)$");
    }

    private static boolean specMentionsPrerelease(String spec) {
        return spec != null && spec.toLowerCase(Locale.US)
                .matches(".*(a|b|c|rc|alpha|beta|pre|preview|dev)[0-9].*");
    }

    static boolean satisfies(String version, String spec) {
        if (spec == null || spec.trim().isEmpty()) return true;
        for (String part : spec.split(",")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            String op = "==";
            String v = p;
            for (String cand : new String[]{"===", "==", "!=", ">=", "<=", "~=", ">", "<"}) {
                if (p.startsWith(cand)) { op = cand; v = p.substring(cand.length()).trim(); break; }
            }
            boolean prefix = v.endsWith(".*");
            if (prefix) v = v.substring(0, v.length() - 2);
            boolean ok;
            if (prefix && (op.equals("==") || op.equals("!="))) {
                String[] vs = version.split("\\.");
                String[] ps = v.split("\\.");
                boolean match = vs.length >= ps.length;
                for (int i = 0; match && i < ps.length; i++) {
                    match = parseInt(vs[i]) == parseInt(ps[i]);
                }
                ok = op.equals("==") ? match : !match;
            } else {
                int cmp = compareVersions(version, v);
                switch (op) {
                    case "!=": ok = cmp != 0; break;
                    case ">=": ok = cmp >= 0; break;
                    case "<=": ok = cmp <= 0; break;
                    case ">": ok = cmp > 0; break;
                    case "<": ok = cmp < 0; break;
                    case "~=": {
                        String[] seg = v.split("\\.");
                        String upper = seg.length >= 3
                                ? seg[0] + "." + (parseInt(seg[1]) + 1)
                                : (parseInt(seg[0]) + 1) + "";
                        ok = cmp >= 0 && compareVersions(version, upper) < 0;
                        break;
                    }
                    default: ok = cmp == 0; break;
                }
            }
            if (!ok) return false;
        }
        return true;
    }

    /**
     * Android JSONObject.optString coerces JSON null to the string
     * "null" (PyPI sends requires_python: null for pytz etc.), so every
     * metadata string read goes through here: JSON null/missing becomes
     * the fallback, never the literal text "null".
     */
    private static String optStr(JSONObject o, String key, String fallback) {
        if (o == null || o.isNull(key)) return fallback;
        String v = o.optString(key, fallback);
        return v == null || "null".equals(v) ? fallback : v;
    }

    private static boolean requiresPythonOk(String spec) {
        if (spec == null) return true;
        String s = spec.trim();
        // null/empty requires_python means "any Python" on PyPI.
        if (s.isEmpty() || s.equalsIgnoreCase("null")) return true;
        // Unparseable spec (no version number): do not block the install.
        if (!s.matches(".*[0-9].*")) return true;
        return satisfies(BuildConfig.PYTHON_VERSION + ".0", s);
    }

    static int compareVersions(String a, String b) {
        int[] pa = versionParts(a);
        int[] pb = versionParts(b);
        int len = Math.max(pa.length, pb.length);
        for (int i = 0; i < len; i++) {
            int va = i < pa.length ? pa[i] : 0;
            int vb = i < pb.length ? pb[i] : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        // dev < pre-release < release < post-release (approximate PEP 440).
        int ra = releaseRank(a);
        int rb = releaseRank(b);
        if (ra != rb) return Integer.compare(ra, rb);
        return Integer.compare(rankNumber(a), rankNumber(b));
    }

    private static int[] versionParts(String v) {
        String core = v.toLowerCase(Locale.US);
        int bang = core.indexOf('!'); // epoch
        int epoch = 0;
        if (bang > 0) {
            epoch = parseInt(core.substring(0, bang));
            core = core.substring(bang + 1);
        }
        core = core.split("\\+")[0]; // local version ignored
        Matcher m = Pattern.compile("^[0-9]+(\\.[0-9]+)*").matcher(core);
        String num = m.find() ? m.group() : "0";
        String[] seg = num.split("\\.");
        int[] out = new int[seg.length + 1];
        out[0] = epoch;
        for (int i = 0; i < seg.length; i++) out[i + 1] = parseInt(seg[i]);
        return out;
    }

    private static int releaseRank(String v) {
        String low = v.toLowerCase(Locale.US);
        if (low.contains("dev")) return 0;
        if (isPrerelease(low)) return 1;
        if (low.contains("post") || low.matches(".*-[0-9]+$")) return 3;
        return 2;
    }

    private static int rankNumber(String v) {
        Matcher m = Pattern.compile("(?:a|b|c|rc|alpha|beta|pre|preview|dev|post)\\.?([0-9]+)$")
                .matcher(v.toLowerCase(Locale.US));
        return m.find() ? parseInt(m.group(1)) : 0;
    }

    private static int parseInt(String s) {
        try { return Integer.parseInt(s.replaceAll("[^0-9]", "")); }
        catch (Exception e) { return 0; }
    }

    // ------------------------------------------------------------- markers

    /**
     * Environment markers for Android + this build's CPython version (sys.platform is
     * "android", os.name "posix"). Supports and/or/parentheses and the
     * common variables; unknown comparisons pass so a dependency is
     * attempted rather than silently dropped.
     */
    static boolean markerApplies(String marker, Set<String> extras) {
        if (marker == null || marker.trim().isEmpty()) return true;
        for (String orPart : splitTopLevel(marker, "or")) {
            boolean all = true;
            for (String andPart : splitTopLevel(orPart, "and")) {
                if (!markerTerm(andPart.trim(), extras)) { all = false; break; }
            }
            if (all) return true;
        }
        return false;
    }

    private static List<String> splitTopLevel(String s, String keyword) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        int start = 0;
        String low = s.toLowerCase(Locale.US);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth--;
            else if (depth == 0 && low.startsWith(" " + keyword + " ", i)) {
                out.add(s.substring(start, i));
                start = i + keyword.length() + 2;
                i = start - 1;
            }
        }
        out.add(s.substring(start));
        return out;
    }

    private static final Pattern MARKER_CMP = Pattern.compile(
            "^([A-Za-z_][A-Za-z0-9_.]*)\\s*(===|==|!=|>=|<=|>|<|not in|in)\\s*[\"']([^\"']*)[\"']$");
    private static final Pattern MARKER_CMP_REV = Pattern.compile(
            "^[\"']([^\"']*)[\"']\\s*(===|==|!=|>=|<=|>|<|not in|in)\\s*([A-Za-z_][A-Za-z0-9_.]*)$");

    private static boolean markerTerm(String term, Set<String> extras) {
        String t = term.trim();
        while (t.startsWith("(") && t.endsWith(")")) t = t.substring(1, t.length() - 1).trim();
        if (t.toLowerCase(Locale.US).contains(" and ") || t.toLowerCase(Locale.US).contains(" or ")) {
            return markerApplies(t, extras);
        }
        String var;
        String op;
        String value;
        Matcher m = MARKER_CMP.matcher(t);
        if (m.matches()) {
            var = m.group(1); op = m.group(2); value = m.group(3);
        } else {
            Matcher r = MARKER_CMP_REV.matcher(t);
            if (!r.matches()) return true; // unknown term: attempt the dep
            value = r.group(1); op = r.group(2); var = r.group(3);
            if (op.equals("in")) op = "contains";
            else if (op.equals("not in")) op = "notcontains";
            else if (op.equals(">")) op = "<";
            else if (op.equals("<")) op = ">";
            else if (op.equals(">=")) op = "<=";
            else if (op.equals("<=")) op = ">=";
        }
        String actual;
        switch (var) {
            case "extra":
                actual = null;
                if (op.equals("==")) return extras.contains(normalize(value));
                if (op.equals("!=")) return !extras.contains(normalize(value));
                return true;
            case "python_version": actual = BuildConfig.PYTHON_VERSION; break;
            case "python_full_version": actual = BuildConfig.PYTHON_VERSION + ".0"; break;
            case "sys_platform": actual = "android"; break;
            case "platform_system": actual = "Android"; break;
            case "os_name": actual = "posix"; break;
            case "platform_machine": actual = "aarch64"; break;
            case "platform_python_implementation":
            case "implementation_name": actual = "CPython"; break;
            case "implementation_version": actual = BuildConfig.PYTHON_VERSION + ".0"; break;
            default: return true;
        }
        boolean versionVar = var.contains("version");
        switch (op) {
            case "==":
            case "===":
                if (value.endsWith(".*")) {
                    return actual.startsWith(value.substring(0, value.length() - 1));
                }
                return versionVar ? compareVersions(actual, value) == 0
                        : actual.equalsIgnoreCase(value);
            case "!=":
                if (value.endsWith(".*")) {
                    return !actual.startsWith(value.substring(0, value.length() - 1));
                }
                return versionVar ? compareVersions(actual, value) != 0
                        : !actual.equalsIgnoreCase(value);
            case ">=": return compareVersions(actual, value) >= 0;
            case "<=": return compareVersions(actual, value) <= 0;
            case ">": return compareVersions(actual, value) > 0;
            case "<": return compareVersions(actual, value) < 0;
            case "in": return value.contains(actual);
            case "not in": return !value.contains(actual);
            case "contains": return actual.contains(value);
            case "notcontains": return !actual.contains(value);
            default: return true;
        }
    }

    // ------------------------------------------------------------- network

    private static JSONObject fetchJson(String url, String name) throws Exception {
        synchronized (META_CACHE) {
            JSONObject cached = META_CACHE.get(url);
            if (cached != null) return cached;
        }
        byte[] data = download(url, true, name);
        try {
            JSONObject json = new JSONObject(new String(data, StandardCharsets.UTF_8));
            synchronized (META_CACHE) { META_CACHE.put(url, json); }
            return json;
        } catch (Exception e) {
            throw new Exception("pip: PyPI returned unreadable metadata for " + name + ". Tap Retry.");
        }
    }

    private static byte[] download(String url, boolean json, String name) throws Exception {
        Exception last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return downloadOnce(url, json, name);
            } catch (UnknownHostException e) {
                throw new Exception("pip: no internet connection (cannot reach PyPI for "
                        + name + "). Check Wi-Fi/data, then tap Retry.");
            } catch (SocketTimeoutException e) {
                last = new Exception("pip: download timed out for " + name
                        + " (attempt " + attempt + " of 3).");
            } catch (HttpStatusException e) {
                if (e.code == 404) {
                    throw new Exception("pip: " + name + " was not found on PyPI. Check the package name.");
                }
                if (e.code != 429 && e.code < 500) {
                    throw new Exception("pip: download failed for " + name + " (HTTP " + e.code + ").");
                }
                last = new Exception("pip: PyPI is busy (HTTP " + e.code + ") for " + name + ".");
            } catch (Exception e) {
                if (e.getMessage() != null && e.getMessage().startsWith("pip:")) throw e;
                last = e;
            }
            if (attempt < 3) {
                try { Thread.sleep(1200L * attempt); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
            }
        }
        throw new Exception(last == null ? "pip: download failed for " + name
                : last.getMessage() + " Tap Retry.");
    }

    private static final class HttpStatusException extends Exception {
        final int code;
        HttpStatusException(int code) { super("HTTP " + code); this.code = code; }
    }

    private static byte[] downloadOnce(String url, boolean json, String name) throws Exception {
        String current = url;
        for (int redirect = 0; redirect <= 5; redirect++) {
            if (!current.startsWith("https://")) {
                throw new Exception("pip: refusing non-HTTPS download for " + name);
            }
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(90000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", "LeafHost/0.6.5 (Android; pip installer)");
            conn.setRequestProperty("Accept", json ? "application/json" : "*/*");
            int code = conn.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null) throw new HttpStatusException(code);
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            if (code != 200) {
                conn.disconnect();
                throw new HttpStatusException(code);
            }
            long cap = json ? MAX_JSON_BYTES : MAX_WHEEL_BYTES;
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] b = new byte[16384];
                int n;
                while ((n = in.read(b)) > 0) {
                    buf.write(b, 0, n);
                    if (buf.size() > cap) {
                        throw new Exception("pip: " + name + " is too large to install on this phone.");
                    }
                }
                return buf.toByteArray();
            } finally {
                conn.disconnect();
            }
        }
        throw new Exception("pip: too many redirects downloading " + name);
    }

    private static byte[] readAll(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) buf.write(b, 0, n);
            return buf.toByteArray();
        }
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte x : digest) sb.append(String.format(Locale.US, "%02x", x));
        return sb.toString();
    }

    // PyPI metadata cache for this process: requirements installs ask
    // for the same package metadata repeatedly (direct + dependency).
    // Bounded so it can never grow into a memory problem itself.
    private static final Map<String, JSONObject> META_CACHE =
            new LinkedHashMap<String, JSONObject>(32, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        Map.Entry<String, JSONObject> eldest) {
                    return size() > 32;
                }
            };

    /** Download to a file, returning its SHA-256 hex. Retries like
     *  download(); the file is never held in memory. */
    private static String downloadToFile(String url, String name, File out)
            throws Exception {
        Exception last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return downloadToFileOnce(url, name, out);
            } catch (UnknownHostException e) {
                throw new Exception("pip: no internet connection (cannot reach PyPI for "
                        + name + "). Check Wi-Fi/data, then tap Retry.");
            } catch (SocketTimeoutException e) {
                last = new Exception("pip: download timed out for " + name
                        + " (attempt " + attempt + " of 3).");
            } catch (HttpStatusException e) {
                if (e.code == 404) {
                    throw new Exception("pip: " + name + " was not found on PyPI. Check the package name.");
                }
                if (e.code != 429 && e.code < 500) {
                    throw new Exception("pip: download failed for " + name + " (HTTP " + e.code + ").");
                }
                last = new Exception("pip: PyPI is busy (HTTP " + e.code + ") for " + name + ".");
            } catch (Exception e) {
                if (e.getMessage() != null && e.getMessage().startsWith("pip:")) throw e;
                last = e;
            }
            if (attempt < 3) {
                try { Thread.sleep(1200L * attempt); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
            }
        }
        throw new Exception(last == null ? "pip: download failed for " + name
                : last.getMessage() + " Tap Retry.");
    }

    private static String downloadToFileOnce(String url, String name, File out)
            throws Exception {
        String current = url;
        for (int redirect = 0; redirect <= 5; redirect++) {
            if (!current.startsWith("https://")) {
                throw new Exception("pip: refusing non-HTTPS download for " + name);
            }
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(90000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", "LeafHost/0.6.5 (Android; pip installer)");
            int code = conn.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null) throw new HttpStatusException(code);
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            if (code != 200) {
                conn.disconnect();
                throw new HttpStatusException(code);
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long total = 0;
            try (InputStream in = conn.getInputStream();
                 FileOutputStream fos = new FileOutputStream(out)) {
                byte[] b = new byte[32768];
                int n;
                while ((n = in.read(b)) > 0) {
                    total += n;
                    if (total > MAX_WHEEL_BYTES) {
                        throw new Exception("pip: " + name
                                + " is too large to install on this phone.");
                    }
                    md.update(b, 0, n);
                    fos.write(b, 0, n);
                }
            } finally {
                conn.disconnect();
            }
            StringBuilder sb = new StringBuilder();
            for (byte x : md.digest()) sb.append(String.format(Locale.US, "%02x", x));
            return sb.toString();
        }
        throw new Exception("pip: too many redirects downloading " + name);
    }
}
