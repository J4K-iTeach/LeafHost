package com.j4k.leafhost;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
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
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Runtime pip installer for Python bots.
 *
 * Chaquopy has no real runtime pip, so LeafHost installs pure-Python
 * wheels directly from PyPI: resolve name/version, download the
 * py3-none-any wheel, verify its SHA-256 against PyPI metadata, extract
 * safely into the bot's .leafhost-packages/ folder (added to sys.path by
 * runner.py), and record what was installed for list/uninstall.
 *
 * Packages that only ship native/platform wheels cannot be installed at
 * runtime on Android; those must be bundled at build time (see the
 * chaquopy pip block in app/build.gradle.kts) and this installer says so
 * clearly instead of faking success.
 */
public final class PipInstaller {
    private PipInstaller() {}

    public interface Progress {
        void onProgress(String level, String message);
    }

    public static final String PACKAGES_DIR = ".leafhost-packages";
    private static final String RECORD = ".leafhost-installed.json";
    private static final long MAX_WHEEL_BYTES = 60L * 1024 * 1024;
    private static final long MAX_EXTRACT_BYTES = 250L * 1024 * 1024;
    private static final int MAX_FILES = 12000;
    private static final int MAX_CANDIDATES = 40;

    /** Packages bundled into the APK at build time (cannot uninstall). */
    public static final String[] BUNDLED = {
            "requests", "httpx", "aiohttp", "python-telegram-bot",
            "beautifulsoup4", "python-dotenv", "schedule"
    };

    /** Native deps that are optional in practice; skipped with a warning. */
    private static final Set<String> SKIP_NATIVE_OPTIONAL = new HashSet<>();
    static {
        // discord.py voice-only helper; text bots work without it.
        SKIP_NATIVE_OPTIONAL.add("audioop-lts");
        // Optional speedups; pure-Python fallbacks exist.
        SKIP_NATIVE_OPTIONAL.add("cryptg");
        SKIP_NATIVE_OPTIONAL.add("tgcrypto");
    }

    public static File packagesDir(File botDir) {
        return new File(botDir, PACKAGES_DIR);
    }

    public static boolean isBundled(String name) {
        String n = normalize(name);
        for (String b : BUNDLED) if (normalize(b).equals(n)) return true;
        return false;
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
                out.put(k, rec.getJSONObject(k).optString("version", "?"));
            }
        } catch (Exception ignored) {}
        return out;
    }

    private static JSONObject readRecord(File botDir) throws Exception {
        File f = new File(packagesDir(botDir), RECORD);
        if (!f.isFile()) return new JSONObject();
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] b = new byte[8192]; int n;
            while ((n = in.read(b)) > 0) buf.write(b, 0, n);
            return new JSONObject(new String(buf.toByteArray(), StandardCharsets.UTF_8));
        }
    }

    private static void writeRecord(File botDir, JSONObject rec) throws Exception {
        File dir = packagesDir(botDir);
        if (!dir.exists()) dir.mkdirs();
        try (FileOutputStream out = new FileOutputStream(new File(dir, RECORD))) {
            out.write(rec.toString(2).getBytes(StandardCharsets.UTF_8));
        }
    }

    // ------------------------------------------------------------- install

    /** Install one requirement spec, e.g. "requests", "httpx==0.27.2", "aiogram>=3". */
    public static void install(File botDir, String spec, Progress progress) throws Exception {
        Set<String> visiting = new HashSet<>();
        installOne(botDir, spec.trim(), new HashSet<>(), visiting, progress, 0);
    }

    /** Install every line of requirements.txt in the bot folder. */
    public static int installRequirements(File botDir, Progress progress) throws Exception {
        File req = new File(botDir, "requirements.txt");
        if (!req.isFile()) throw new Exception("No requirements.txt in this bot folder");
        int count = 0;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(req), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                String s = line.trim();
                if (s.isEmpty() || s.startsWith("#")) continue;
                int hash = s.indexOf(" #");
                if (hash > 0) s = s.substring(0, hash).trim();
                if (s.startsWith("-")) {
                    progress.onProgress("WARN", "pip: skipping unsupported requirements line: " + s);
                    continue;
                }
                int semi = s.indexOf(';');
                if (semi > 0) {
                    if (!markerApplies(s.substring(semi + 1), new HashSet<>())) {
                        progress.onProgress("INFO", "pip: skipping (marker): " + s);
                        continue;
                    }
                    s = s.substring(0, semi).trim();
                }
                progress.onProgress("INFO", "pip: installing " + s + " (requirements.txt)");
                install(botDir, s, progress);
                count++;
            }
        }
        // Remember the requirements hash so BotEngine can tell whether
        // requirements changed since the last install.
        File dir = packagesDir(botDir);
        if (!dir.exists()) dir.mkdirs();
        try (FileOutputStream out = new FileOutputStream(new File(dir, ".requirements.sha256"))) {
            out.write(sha256Hex(readAll(req)).getBytes(StandardCharsets.UTF_8));
        }
        return count;
    }

    public static boolean requirementsUpToDate(File botDir) {
        try {
            File req = new File(botDir, "requirements.txt");
            if (!req.isFile()) return true;
            File marker = new File(packagesDir(botDir), ".requirements.sha256");
            if (!marker.isFile()) return false;
            String saved = new String(readAll(marker), StandardCharsets.UTF_8).trim();
            return saved.equals(sha256Hex(readAll(req)));
        } catch (Exception e) {
            return false;
        }
    }

    private static final Pattern SPEC = Pattern.compile(
            "^([A-Za-z0-9]|[A-Za-z0-9][A-Za-z0-9._-]*[A-Za-z0-9])(\\[([^\\]]+)\\])?\\s*(.*)$");

    private static void installOne(File botDir, String spec, Set<String> extras,
                                   Set<String> visiting, Progress progress, int depth) throws Exception {
        if (depth > 12) throw new Exception("pip: dependency chain too deep at " + spec);
        Matcher m = SPEC.matcher(spec.trim());
        if (!m.matches()) throw new Exception("pip: cannot parse requirement: " + spec);
        String name = normalize(m.group(1));
        Set<String> wantExtras = new HashSet<>(extras);
        if (m.group(3) != null) {
            for (String e : m.group(3).split(",")) wantExtras.add(e.trim().toLowerCase(Locale.US));
        }
        String versionSpec = m.group(4) == null ? "" : m.group(4).trim();
        if (versionSpec.startsWith("(") && versionSpec.endsWith(")")) {
            versionSpec = versionSpec.substring(1, versionSpec.length() - 1).trim();
        }

        if (isBundled(name) && depth == 0) {
            progress.onProgress("OK", "pip: " + name + " is already bundled in LeafHost, no install needed");
            return;
        }
        String already = installed(botDir).get(name);
        if (already != null && satisfies(already, versionSpec)) {
            progress.onProgress("INFO", "pip: " + name + " " + already + " already installed");
            return;
        }
        if (!visiting.add(name)) {
            progress.onProgress("INFO", "pip: " + name + " already in this install run, skipping");
            return;
        }

        progress.onProgress("INFO", "pip: resolving " + spec + " from PyPI...");
        JSONObject meta = fetchJson("https://pypi.org/pypi/" + name + "/json");
        JSONObject releases = meta.optJSONObject("releases");
        if (releases == null) throw new Exception("pip: no releases found for " + name);
        List<String> versions = new ArrayList<>();
        Iterator<String> keys = releases.keys();
        while (keys.hasNext()) {
            String v = keys.next();
            boolean prerelease = v.matches(".*(a|b|rc|dev|alpha|beta)[0-9]*$");
            if (prerelease && !versionSpec.matches(".*(a|b|rc|dev).*")) continue;
            if (satisfies(v, versionSpec) && releases.optJSONArray(v) != null
                    && releases.optJSONArray(v).length() > 0) versions.add(v);
        }
        Collections.sort(versions, (a, b) -> compareVersions(b, a));

        JSONObject chosen = null;
        JSONObject wheel = null;
        String chosenVersion = null;
        int tried = 0;
        for (String v : versions) {
            if (++tried > MAX_CANDIDATES) break;
            JSONObject vm = fetchJson("https://pypi.org/pypi/" + name + "/" + v + "/json");
            JSONObject info = vm.optJSONObject("info");
            if (info != null && !requiresPythonOk(info.optString("requires_python", ""))) continue;
            JSONObject w = pickPureWheel(vm.optJSONArray("urls"));
            if (w != null) { chosen = vm; wheel = w; chosenVersion = v; break; }
        }
        if (wheel == null) {
            if (SKIP_NATIVE_OPTIONAL.contains(name)) {
                progress.onProgress("WARN", "pip: skipping optional native package " + name
                        + " (no pure-Python wheel; related optional feature unavailable)");
                return;
            }
            throw new Exception("pip: " + name + " has no pure-Python wheel for Python 3.13. "
                    + "Native packages cannot be installed at runtime on Android; "
                    + "they must be bundled into LeafHost at build time. "
                    + "Request it from J4K iTeach support.");
        }

        String url = wheel.optString("url", "");
        String filename = wheel.optString("filename", name + ".whl");
        String expectedSha = "";
        JSONObject digests = wheel.optJSONObject("digests");
        if (digests != null) expectedSha = digests.optString("sha256", "");
        progress.onProgress("INFO", "pip: downloading " + filename + " ...");
        byte[] data = download(url);
        if (!expectedSha.isEmpty() && !sha256Hex(data).equalsIgnoreCase(expectedSha)) {
            throw new Exception("pip: SHA-256 mismatch for " + filename + ", install aborted");
        }

        File dir = packagesDir(botDir);
        if (!dir.exists()) dir.mkdirs();
        // Remove files from a previous version of this package first.
        removeRecordedFiles(botDir, name);
        List<String> files = extractWheel(data, dir);
        JSONObject rec = readRecord(botDir);
        JSONObject entry = new JSONObject();
        entry.put("version", chosenVersion);
        entry.put("spec", spec);
        entry.put("files", new JSONArray(files));
        rec.put(name, entry);
        writeRecord(botDir, rec);
        progress.onProgress("OK", "pip: installed " + name + " " + chosenVersion
                + " (" + files.size() + " files)");

        // Dependencies (pure-Python only, recursively).
        JSONObject info = chosen.optJSONObject("info");
        JSONArray deps = info == null ? null : info.optJSONArray("requires_dist");
        if (deps != null) {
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
                    installOne(botDir, depSpec, new HashSet<>(), visiting, progress, depth + 1);
                } catch (Exception e) {
                    throw new Exception("pip: dependency of " + name + " failed: " + e.getMessage());
                }
            }
        }
    }

    // ------------------------------------------------------------- uninstall

    public static void uninstall(File botDir, String name) throws Exception {
        String n = normalize(name);
        if (isBundled(n)) throw new Exception(n + " is bundled in LeafHost and cannot be uninstalled");
        JSONObject rec = readRecord(botDir);
        if (!rec.has(n)) throw new Exception(n + " is not installed for this bot");
        removeRecordedFiles(botDir, n);
        rec.remove(n);
        writeRecord(botDir, rec);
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
                    if (f.getCanonicalPath().startsWith(base)) f.delete();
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

    // ------------------------------------------------------------- wheel

    private static JSONObject pickPureWheel(JSONArray urls) {
        if (urls == null) return null;
        JSONObject fallback = null;
        for (int i = 0; i < urls.length(); i++) {
            JSONObject f = urls.optJSONObject(i);
            if (f == null) continue;
            if (f.optBoolean("yanked", false)) continue;
            String fn = f.optString("filename", "");
            if (!fn.endsWith(".whl")) continue;
            // name-version-pytag-abitag-platformtag.whl
            String[] parts = fn.substring(0, fn.length() - 4).split("-");
            if (parts.length < 5) continue;
            String pyTag = parts[parts.length - 3];
            String abiTag = parts[parts.length - 2];
            String platTag = parts[parts.length - 1];
            if (!"any".equals(platTag) || !"none".equals(abiTag)) continue;
            boolean pyOk = false;
            for (String t : pyTag.split("\\.")) {
                if (t.equals("py3") || t.equals("cp313") || t.equals("py313")
                        || t.equals("cp312") || t.equals("py312") || t.equals("py311")
                        || t.equals("py310") || t.equals("py39") || t.equals("py38")) pyOk = true;
            }
            if (!pyOk) continue;
            if (pyTag.contains("py3") && fallback == null) fallback = f;
            else if (fallback == null) fallback = f;
            if (pyTag.equals("py3") || pyTag.contains("cp313")) return f;
        }
        return fallback;
    }

    private static List<String> extractWheel(byte[] data, File dir) throws Exception {
        List<String> files = new ArrayList<>();
        String base = dir.getCanonicalPath();
        long total = 0;
        try (ZipInputStream zip = new ZipInputStream(
                new java.io.ByteArrayInputStream(data))) {
            ZipEntry entry;
            byte[] buf = new byte[16384];
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if (entry.isDirectory()) continue;
                if (name.startsWith("/") || name.contains("..")) {
                    throw new Exception("pip: unsafe path in wheel: " + name);
                }
                // Wheel .data/scripts etc. are not importable; keep only
                // package data at the root of the packages dir.
                String rel = name;
                int dataIdx = rel.indexOf(".data/");
                if (dataIdx >= 0) continue;
                File out = new File(dir, rel);
                if (!out.getCanonicalPath().startsWith(base + File.separator)) {
                    throw new Exception("pip: unsafe path in wheel: " + name);
                }
                File parent = out.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    int n;
                    while ((n = zip.read(buf)) > 0) {
                        total += n;
                        if (total > MAX_EXTRACT_BYTES) {
                            throw new Exception("pip: package too large to install");
                        }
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

    // ------------------------------------------------------------- versions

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
            if (v.endsWith(".*")) v = v.substring(0, v.length() - 2);
            int cmp = compareVersions(version, v);
            boolean ok;
            switch (op) {
                case "!=": ok = cmp != 0; break;
                case ">=": ok = cmp >= 0; break;
                case "<=": ok = cmp <= 0; break;
                case ">": ok = cmp > 0; break;
                case "<": ok = cmp < 0; break;
                case "~=": {
                    // ~=X.Y means >=X.Y and <X+1 ; ~=X.Y.Z means >=X.Y.Z and <X.Y+1
                    String[] seg = v.split("\\.");
                    String upper;
                    if (seg.length >= 3) upper = seg[0] + "." + (parseInt(seg[1]) + 1);
                    else upper = (parseInt(seg[0]) + 1) + "";
                    ok = cmp >= 0 && compareVersions(version, upper) < 0;
                    break;
                }
                default: ok = cmp == 0; break;
            }
            if (!ok) return false;
        }
        return true;
    }

    private static boolean requiresPythonOk(String spec) {
        if (spec == null || spec.trim().isEmpty()) return true;
        return satisfies("3.13.0", spec.trim());
    }

    static int compareVersions(String a, String b) {
        String[] pa = a.split("[^0-9]+");
        String[] pb = b.split("[^0-9]+");
        int len = Math.max(pa.length, pb.length);
        for (int i = 0; i < len; i++) {
            int va = i < pa.length ? parseInt(pa[i]) : 0;
            int vb = i < pb.length ? parseInt(pb[i]) : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        // Pre-releases sort before the release itself, approximately.
        boolean preA = a.matches(".*(a|b|rc|dev|alpha|beta)[0-9]*$");
        boolean preB = b.matches(".*(a|b|rc|dev|alpha|beta)[0-9]*$");
        if (preA && !preB) return -1;
        if (!preA && preB) return 1;
        return 0;
    }

    private static int parseInt(String s) {
        try { return Integer.parseInt(s.replaceAll("[^0-9]", "")); }
        catch (Exception e) { return 0; }
    }

    // ------------------------------------------------------------- markers

    private static final Pattern PYVER = Pattern.compile(
            "python_version\\s*(==|!=|>=|<=|>|<)\\s*[\"']([0-9.]+)[\"']");
    private static final Pattern EXTRA = Pattern.compile(
            "extra\\s*==\\s*[\"']([^\"']+)[\"']");

    /** Basic environment-marker handling for Android + Python 3.13. */
    static boolean markerApplies(String marker, Set<String> extras) {
        String mk = marker.trim();
        Matcher em = EXTRA.matcher(mk);
        if (em.find()) {
            String want = em.group(1).toLowerCase(Locale.US);
            if (!extras.contains(want)) return false;
        }
        Matcher pm = PYVER.matcher(mk);
        while (pm.find()) {
            if (!satisfies("3.13", pm.group(1) + pm.group(2))) return false;
        }
        String low = mk.toLowerCase(Locale.US);
        if (low.contains("sys_platform == \"win32\"") || low.contains("sys_platform == 'win32'")
                || low.contains("sys_platform == \"darwin\"") || low.contains("sys_platform == 'darwin'")
                || low.contains("platform_system == \"windows\"")
                || low.contains("os_name == \"nt\"")) return false;
        return true;
    }

    // ------------------------------------------------------------- network

    private static JSONObject fetchJson(String url) throws Exception {
        byte[] data = download(url);
        return new JSONObject(new String(data, StandardCharsets.UTF_8));
    }

    private static byte[] download(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(60000);
        conn.setRequestProperty("User-Agent", "LeafHost/0.3.1 (Android; pip installer)");
        conn.setRequestProperty("Accept", "application/json");
        int code = conn.getResponseCode();
        if (code != 200) throw new Exception("pip: download failed (HTTP " + code + ") for " + url);
        try (InputStream in = conn.getInputStream()) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] b = new byte[16384]; int n;
            while ((n = in.read(b)) > 0) {
                buf.write(b, 0, n);
                if (buf.size() > MAX_WHEEL_BYTES && url.endsWith(".whl")) {
                    throw new Exception("pip: package too large to install");
                }
            }
            return buf.toByteArray();
        } finally {
            conn.disconnect();
        }
    }

    private static byte[] readAll(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] b = new byte[8192]; int n;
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

    // Keep HashMap import used by future resolver merge work.
    @SuppressWarnings("unused")
    private static final Map<String, String> RESOLVER_CACHE = new HashMap<>();
}
