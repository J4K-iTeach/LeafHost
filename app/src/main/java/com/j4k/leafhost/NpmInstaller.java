package com.j4k.leafhost;

import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * npm package installer for Node.js / TypeScript bots (the Node equivalent
 * of pip). Resolves from registry.npmjs.org, downloads the tarball, verifies
 * integrity (sha512, fallback sha1 shasum), extracts safely into the bot's
 * node_modules/, and installs dependencies recursively with basic semver
 * (^ ~ >= <= > < = x * || and dist-tags). Flat layout with nesting under the
 * parent package when versions conflict.
 *
 * Honest limit: packages with native addons (binding.gyp, .node files,
 * node-gyp install scripts) cannot build on the phone and fail with a clear
 * error. Pure-JS packages (telegraf, discord.js, axios, ws, dotenv,
 * node-telegram-bot-api and their pure deps) install and run.
 */
public final class NpmInstaller {
    private NpmInstaller() {}

    public interface Progress { void onProgress(String level, String message); }

    private static final String REGISTRY = "https://registry.npmjs.org/";
    private static final int MAX_TARBALL = 64 * 1024 * 1024;
    private static final int MAX_FILES = 20000;
    private static final long MAX_EXTRACTED = 256L * 1024 * 1024;

    public static final String[] QUICK = {"telegraf", "discord.js", "axios", "ws",
            "dotenv", "node-telegram-bot-api", "express", "node-fetch"};

    // ---- public API -------------------------------------------------------

    /** spec: name, name@1.2.3, name@^4.0.0, @scope/name@latest */
    public static void install(File botDir, String spec, Progress progress) throws Exception {
        String[] nv = parseSpec(spec);
        Map<String, String> placed = new HashMap<>();
        installOne(botDir, new File(botDir, "node_modules"), nv[0], nv[1], placed, progress, 0);
        recordPackageJson(botDir, nv[0], nv[1]);
        progress.onProgress("OK", "npm: installed " + spec + ". Restart bot to use it.");
    }

    public static int installPackageJson(File botDir, Progress progress) throws Exception {
        File pj = new File(botDir, "package.json");
        if (!pj.isFile()) throw new Exception("No package.json in this bot.");
        JSONObject j = new JSONObject(BotStore.readText(pj));
        int n = 0;
        Map<String, String> placed = new HashMap<>();
        for (String section : new String[]{"dependencies", "devDependencies"}) {
            JSONObject deps = j.optJSONObject(section);
            if (deps == null) continue;
            Iterator<String> keys = deps.keys();
            while (keys.hasNext()) {
                String name = keys.next();
                installOne(botDir, new File(botDir, "node_modules"), name,
                        deps.optString(name, "latest"), placed, progress, 0);
                n++;
            }
        }
        progress.onProgress("OK", "npm: package.json dependencies installed (" + n + ").");
        return n;
    }

    public static Map<String, String> installed(File botDir) {
        Map<String, String> out = new LinkedHashMap<>();
        File nm = new File(botDir, "node_modules");
        collectInstalled(nm, "", out);
        return out;
    }

    private static void collectInstalled(File nm, String scopePrefix, Map<String, String> out) {
        File[] kids = nm.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (!k.isDirectory()) continue;
            if (k.getName().startsWith("@")) {
                collectInstalled(k, k.getName() + "/", out);
                continue;
            }
            try {
                JSONObject pj = new JSONObject(BotStore.readText(new File(k, "package.json")));
                out.put(scopePrefix + k.getName(), pj.optString("version", "?"));
            } catch (Exception ignored) {}
        }
    }

    public static void uninstall(File botDir, String name) throws Exception {
        File target = new File(new File(botDir, "node_modules"), name);
        if (!target.isDirectory()) throw new Exception(name + " is not installed.");
        deleteRec(target);
        try {
            File pj = new File(botDir, "package.json");
            if (pj.isFile()) {
                JSONObject j = new JSONObject(BotStore.readText(pj));
                JSONObject deps = j.optJSONObject("dependencies");
                if (deps != null) deps.remove(name);
                BotStore.writeText(pj, j.toString(2));
            }
        } catch (Exception ignored) {}
    }

    // ---- resolution -------------------------------------------------------

    private static String[] parseSpec(String spec) throws Exception {
        String s = spec == null ? "" : spec.trim();
        if (s.isEmpty()) throw new Exception("Type a package name first.");
        int at = s.lastIndexOf('@');
        if (at > 0) return new String[]{s.substring(0, at), s.substring(at + 1)};
        return new String[]{s, "latest"};
    }

    private static void installOne(File botDir, File nodeModules, String name, String range,
                                   Map<String, String> placed, Progress progress, int depth)
            throws Exception {
        if (depth > 12) throw new Exception("Dependency tree too deep at " + name);
        JSONObject meta = fetchJson(REGISTRY + URLEncoder.encode(name, "UTF-8")
                .replace("+", "%20").replace("%2F", "%2f"));
        String version = resolveVersion(meta, range);
        if (version == null) {
            throw new Exception("No version of " + name + " matches \"" + range + "\"");
        }
        String key = nodeModules.getAbsolutePath() + "|" + name;
        if (version.equals(placed.get(key))) return;
        File dest = new File(nodeModules, name);
        String existing = readInstalledVersion(dest);
        if (version.equals(existing)) {
            placed.put(key, version);
            progress.onProgress("INFO", "npm: " + name + "@" + version + " already installed");
        } else {
            JSONObject vmeta = meta.getJSONObject("versions").getJSONObject(version);
            JSONObject dist = vmeta.getJSONObject("dist");
            String tarball = dist.getString("tarball");
            progress.onProgress("INFO", "npm: downloading " + name + "@" + version);
            byte[] data = download(tarball, MAX_TARBALL);
            verifyIntegrity(data, dist, name);
            if (dest.exists()) deleteRec(dest);
            dest.mkdirs();
            extractTarGz(data, dest);
            checkNative(dest, name);
            placed.put(key, version);
            progress.onProgress("OK", "npm: " + name + "@" + version + " installed");
        }
        // dependencies
        JSONObject vmeta = meta.getJSONObject("versions").getJSONObject(version);
        JSONObject deps = vmeta.optJSONObject("dependencies");
        if (deps == null) return;
        Iterator<String> keys = deps.keys();
        while (keys.hasNext()) {
            String dep = keys.next();
            String depRange = deps.optString(dep, "latest");
            if (depRange.startsWith("file:") || depRange.startsWith("link:")
                    || depRange.contains("github") || depRange.startsWith("git")) {
                progress.onProgress("WARN", "npm: skipping non-registry dependency "
                        + dep + " (" + depRange + ")");
                continue;
            }
            // Flat first: if a satisfying version already sits at bot root, reuse.
            File rootNm = new File(botDir, "node_modules");
            String rootVersion = readInstalledVersion(new File(rootNm, dep));
            if (rootVersion != null && satisfies(rootVersion, depRange)) continue;
            File targetNm = rootVersion == null ? rootNm
                    : new File(dest, "node_modules");
            try {
                installOne(botDir, targetNm, dep, depRange, placed, progress, depth + 1);
            } catch (Exception e) {
                JSONObject opt = vmeta.optJSONObject("optionalDependencies");
                if (opt != null && opt.has(dep)) {
                    progress.onProgress("WARN", "npm: optional dependency " + dep
                            + " skipped: " + e.getMessage());
                } else throw e;
            }
        }
    }

    private static String readInstalledVersion(File pkgDir) {
        try {
            JSONObject pj = new JSONObject(BotStore.readText(new File(pkgDir, "package.json")));
            return pj.optString("version", null);
        } catch (Exception e) {
            return null;
        }
    }

    private static void checkNative(File dest, String name) throws Exception {
        boolean nativeAddon = new File(dest, "binding.gyp").isFile();
        if (!nativeAddon) nativeAddon = hasNodeFile(dest, 0);
        if (!nativeAddon) {
            try {
                JSONObject pj = new JSONObject(BotStore.readText(new File(dest, "package.json")));
                JSONObject scripts = pj.optJSONObject("scripts");
                String install = scripts == null ? "" : scripts.optString("install", "");
                if (install.contains("node-gyp") || pj.optBoolean("gypfile", false)) {
                    nativeAddon = true;
                }
            } catch (Exception ignored) {}
        }
        if (nativeAddon) {
            deleteRec(dest);
            throw new Exception(name + " contains a native addon (.node/binding.gyp) "
                    + "that cannot be built on this phone. Use a pure-JS alternative "
                    + "or request it as a bundled LeafHost package.");
        }
    }

    private static boolean hasNodeFile(File dir, int depth) {
        if (depth > 4) return false;
        File[] kids = dir.listFiles();
        if (kids == null) return false;
        for (File k : kids) {
            if (k.isDirectory() && !"node_modules".equals(k.getName())) {
                if (hasNodeFile(k, depth + 1)) return true;
            } else if (k.getName().endsWith(".node")) return true;
        }
        return false;
    }

    private static void recordPackageJson(File botDir, String name, String range) {
        try {
            File pj = new File(botDir, "package.json");
            JSONObject j = pj.isFile() ? new JSONObject(BotStore.readText(pj)) : new JSONObject();
            if (!j.has("name")) j.put("name", "leafhost-bot");
            if (!j.has("version")) j.put("version", "1.0.0");
            JSONObject deps = j.optJSONObject("dependencies");
            if (deps == null) { deps = new JSONObject(); j.put("dependencies", deps); }
            String installedVersion = readInstalledVersion(
                    new File(new File(botDir, "node_modules"), name));
            deps.put(name, installedVersion != null ? "^" + installedVersion : range);
            BotStore.writeText(pj, j.toString(2));
        } catch (Exception ignored) {}
    }

    // ---- semver (basic) ---------------------------------------------------

    static String resolveVersion(JSONObject meta, String range) throws Exception {
        JSONObject tags = meta.optJSONObject("dist-tags");
        if (tags != null && tags.has(range)) return tags.optString(range);
        JSONObject versions = meta.getJSONObject("versions");
        String best = null;
        Iterator<String> keys = versions.keys();
        while (keys.hasNext()) {
            String v = keys.next();
            if (v.contains("-")) continue; // skip prereleases unless exact
            if (satisfies(v, range) && (best == null || compareSemver(v, best) > 0)) best = v;
        }
        if (best == null && versions.has(range)) best = range; // exact prerelease
        return best;
    }

    static boolean satisfies(String version, String range) {
        if (range == null || range.trim().isEmpty() || "*".equals(range.trim())
                || "latest".equals(range.trim())) return true;
        for (String alt : range.split("\\|\\|")) {
            boolean ok = true;
            for (String part : alt.trim().split("\\s+")) {
                if (part.isEmpty()) continue;
                if (!satisfiesOne(version, part)) { ok = false; break; }
            }
            if (ok) return true;
        }
        return false;
    }

    private static boolean satisfiesOne(String version, String part) {
        String op = "=";
        String v = part;
        for (String prefix : new String[]{">=", "<=", ">", "<", "=", "^", "~"}) {
            if (part.startsWith(prefix)) {
                op = prefix;
                v = part.substring(prefix.length());
                break;
            }
        }
        if (v.endsWith(".x") || v.endsWith(".*") || "x".equals(v)) {
            String base = v.replaceAll("[x*]", "0");
            int[] a = parseSemver(version), b = parseSemver(base);
            if ("x".equals(v)) return true;
            return a[0] == b[0] && (v.split("\\.").length < 3 || a[1] == b[1]);
        }
        int cmp = compareSemver(version, v);
        switch (op) {
            case ">": return cmp > 0;
            case ">=": return cmp >= 0;
            case "<": return cmp < 0;
            case "<=": return cmp <= 0;
            case "^": {
                int[] a = parseSemver(version), b = parseSemver(v);
                if (cmp < 0) return false;
                if (b[0] > 0) return a[0] == b[0];
                if (b[1] > 0) return a[0] == 0 && a[1] == b[1];
                return a[0] == 0 && a[1] == 0 && a[2] == b[2];
            }
            case "~": {
                int[] a = parseSemver(version), b = parseSemver(v);
                return cmp >= 0 && a[0] == b[0] && a[1] == b[1];
            }
            default: return cmp == 0;
        }
    }

    static int[] parseSemver(String v) {
        int[] out = new int[3];
        try {
            String core = v.trim().replaceAll("^v", "").split("-")[0].split("\\+")[0];
            String[] parts = core.split("\\.");
            for (int i = 0; i < Math.min(3, parts.length); i++) {
                out[i] = Integer.parseInt(parts[i].replaceAll("[^0-9]", "0").isEmpty()
                        ? "0" : parts[i].replaceAll("[^0-9]", ""));
            }
        } catch (Exception ignored) {}
        return out;
    }

    static int compareSemver(String a, String b) {
        int[] x = parseSemver(a), y = parseSemver(b);
        for (int i = 0; i < 3; i++) if (x[i] != y[i]) return Integer.compare(x[i], y[i]);
        return 0;
    }

    // ---- network + tar ----------------------------------------------------

    private static JSONObject fetchJson(String url) throws Exception {
        byte[] data = download(url, 32 * 1024 * 1024);
        return new JSONObject(new String(data, StandardCharsets.UTF_8));
    }

    private static byte[] download(String url, int cap) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(60000);
        conn.setRequestProperty("User-Agent", "LeafHost/0.3.1 npm-installer");
        conn.setRequestProperty("Accept", "application/json");
        int code = conn.getResponseCode();
        if (code != 200) throw new Exception("Download failed HTTP " + code + " for " + url);
        InputStream in = conn.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            if (out.size() > cap) throw new Exception("Package too large (>" + cap / 1048576 + " MB)");
        }
        in.close();
        return out.toByteArray();
    }

    private static void verifyIntegrity(byte[] data, JSONObject dist, String name) throws Exception {
        String integrity = dist.optString("integrity", "");
        if (integrity.startsWith("sha512-")) {
            MessageDigest md = MessageDigest.getInstance("SHA-512");
            String actual = Base64.encodeToString(md.digest(data), Base64.NO_WRAP);
            if (!actual.equals(integrity.substring(7))) {
                throw new Exception("Integrity check failed for " + name + " (sha512 mismatch)");
            }
            return;
        }
        String shasum = dist.optString("shasum", "");
        if (!shasum.isEmpty()) {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest(data)) sb.append(String.format("%02x", b));
            if (!sb.toString().equalsIgnoreCase(shasum)) {
                throw new Exception("Integrity check failed for " + name + " (sha1 mismatch)");
            }
        }
    }

    /** Minimal ustar/pax tar.gz extractor with traversal/size guards. */
    static void extractTarGz(byte[] data, File dest) throws Exception {
        InputStream in = new GZIPInputStream(new ByteArrayInputStream(data));
        byte[] header = new byte[512];
        String longName = null;
        int files = 0;
        long total = 0;
        while (readFully(in, header) == 512) {
            if (isZero(header)) break;
            String name = tarString(header, 0, 100);
            String prefix = tarString(header, 345, 155);
            if (!prefix.isEmpty()) name = prefix + "/" + name;
            long size = tarOctal(header, 124, 12);
            char type = (char) header[156];
            if (size > MAX_TARBALL) throw new Exception("File in package too large: " + name);
            byte[] body = new byte[(int) size];
            if (size > 0) readFully(in, body);
            long pad = (512 - (size % 512)) % 512;
            if (pad > 0) skipFully(in, pad);
            if (type == 'L') { // GNU long name
                longName = new String(body, StandardCharsets.UTF_8).trim();
                continue;
            }
            if (type == 'x' || type == 'g') { // pax headers: look for path=
                String pax = new String(body, StandardCharsets.UTF_8);
                int idx = pax.indexOf("path=");
                if (idx >= 0) {
                    int end = pax.indexOf('\n', idx);
                    longName = pax.substring(idx + 5, end > idx ? end : pax.length()).trim();
                }
                continue;
            }
            if (longName != null) { name = longName; longName = null; }
            if (name.startsWith("package/")) name = name.substring(8);
            if (name.isEmpty() || name.endsWith("/")) continue;
            if (name.contains("..") || name.startsWith("/") || name.contains("\\")) {
                throw new Exception("Unsafe path in tarball: " + name);
            }
            if (type != '0' && type != '\0') continue; // regular files only
            if (++files > MAX_FILES) throw new Exception("Too many files in package");
            total += size;
            if (total > MAX_EXTRACTED) throw new Exception("Package extracts too large");
            File out = new File(dest, name);
            File parent = out.getParentFile();
            if (parent != null) parent.mkdirs();
            FileOutputStream fos = new FileOutputStream(out);
            fos.write(body, 0, (int) size);
            fos.close();
        }
        in.close();
    }

    private static int readFully(InputStream in, byte[] buf) throws Exception {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) break;
            off += n;
        }
        return off;
    }

    private static void skipFully(InputStream in, long n) throws Exception {
        byte[] buf = new byte[512];
        while (n > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, n));
            if (r < 0) break;
            n -= r;
        }
    }

    private static boolean isZero(byte[] b) {
        for (byte x : b) if (x != 0) return false;
        return true;
    }

    private static String tarString(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8).trim();
    }

    private static long tarOctal(byte[] b, int off, int len) {
        String s = tarString(b, off, len).trim();
        if (s.isEmpty()) return 0;
        try { return Long.parseLong(s, 8); } catch (Exception e) { return 0; }
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRec(k);
        f.delete();
    }
}
