package com.j4k.leafhost;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

/**
 * Maven Central jar installer for Java bots: group:artifact:version ->
 * bot libs/<artifact>-<version>.jar with SHA-1 verification against the
 * published .sha1. Jars containing classes.dex join the DexClassLoader
 * classpath; plain JVM jars are stored but clearly reported as needing d8
 * dex conversion before Android can run them (never faked).
 */
public final class MavenInstaller {
    private MavenInstaller() {}

    public interface Progress { void onProgress(String level, String message); }

    private static final String REPO = "https://repo1.maven.org/maven2/";
    private static final int MAX_JAR = 64 * 1024 * 1024;

    public static final String[] QUICK = {
            "org.telegram:telegrambots:6.9.7.1",
            "net.dv8tion:JDA:5.0.0",
            "com.squareup.okhttp3:okhttp:4.12.0",
            "com.google.code.gson:gson:2.11.0"};

    public static File libsDir(File botDir) {
        File d = new File(botDir, "libs");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static void install(File botDir, String coordinate, Progress progress) throws Exception {
        String[] parts = coordinate == null ? new String[0] : coordinate.trim().split(":");
        if (parts.length != 3) {
            throw new Exception("Use group:artifact:version, e.g. com.google.code.gson:gson:2.11.0");
        }
        String group = parts[0].trim(), artifact = parts[1].trim(), version = parts[2].trim();
        String path = group.replace('.', '/') + "/" + artifact + "/" + version + "/"
                + artifact + "-" + version + ".jar";
        progress.onProgress("INFO", "maven: downloading " + coordinate.trim());
        byte[] jar = download(REPO + path, MAX_JAR);
        try {
            byte[] sha = download(REPO + path + ".sha1", 4096);
            String expected = new String(sha, StandardCharsets.UTF_8).trim().split("\\s+")[0];
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest(jar)) sb.append(String.format("%02x", b));
            if (!sb.toString().equalsIgnoreCase(expected)) {
                throw new Exception("SHA-1 verification failed for " + artifact);
            }
        } catch (Exception e) {
            if (e.getMessage() != null && e.getMessage().contains("verification")) throw e;
            progress.onProgress("WARN", "maven: no .sha1 published, jar not verified");
        }
        File out = new File(libsDir(botDir), artifact + "-" + version + ".jar");
        FileOutputStream fos = new FileOutputStream(out);
        fos.write(jar);
        fos.close();
        boolean dex = hasDex(out);
        progress.onProgress(dex ? "OK" : "WARN",
                "maven: " + artifact + " " + version + " saved to libs/"
                        + (dex ? " (classes.dex found, on classpath)"
                               : " (plain JVM jar: needs d8 dex conversion before it can run)"));
    }

    public static boolean hasDex(File jar) {
        try (ZipFile z = new ZipFile(jar)) {
            return z.getEntry("classes.dex") != null;
        } catch (Exception e) {
            return false;
        }
    }

    public static Map<String, String> installed(File botDir) {
        Map<String, String> out = new LinkedHashMap<>();
        File[] kids = libsDir(botDir).listFiles();
        if (kids == null) return out;
        for (File k : kids) {
            if (k.getName().endsWith(".jar")) {
                out.put(k.getName(), BotStore.humanSize(k.length())
                        + (hasDex(k) ? " · dex" : " · JVM jar"));
            }
        }
        return out;
    }

    public static void uninstall(File botDir, String fileName) throws Exception {
        File f = new File(libsDir(botDir), fileName);
        if (!f.isFile() || !f.delete()) throw new Exception("Could not remove " + fileName);
    }

    /** Dex jars in libs/ for the DexClassLoader classpath. */
    public static List<File> dexJars(File botDir) {
        List<File> out = new ArrayList<>();
        File[] kids = libsDir(botDir).listFiles();
        if (kids == null) return out;
        for (File k : kids) if (k.getName().endsWith(".jar") && hasDex(k)) out.add(k);
        return out;
    }

    private static byte[] download(String url, int cap) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(60000);
        conn.setRequestProperty("User-Agent", "LeafHost/0.3.1 maven-installer");
        int code = conn.getResponseCode();
        if (code != 200) throw new Exception("Download failed HTTP " + code + " for " + url);
        InputStream in = conn.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            if (out.size() > cap) throw new Exception("Jar too large");
        }
        in.close();
        return out.toByteArray();
    }
}
