package com.j4k.leafhost;

import android.content.Context;
import android.os.Build;

import java.io.BufferedReader;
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
import java.util.List;
import java.util.Map;

/**
 * PHP bot support. The PHP CLI binary and its shared-library closure
 * ship inside the APK as jniLibs (libphp.so + libphp_ext_*.so + renamed
 * dependency libraries, fetched and patchelf-rewritten in CI by
 * tools/fetch-php.py from the official Termux package repository,
 * which builds PHP against Android's Bionic libc for aarch64, arm,
 * i686 and x86_64). With useLegacyPackaging the package manager
 * extracts them to the read-only nativeLibraryDir, the one location
 * Android 10+ (targetSdk 29+, W^X) allows execve from; a binary
 * downloaded into app files could never be executed, so there is no
 * in-app runtime download. Availability is therefore checked against
 * the actual extracted libphp.so, never assumed from the ABI list.
 */
public final class PhpRunner {
    private PhpRunner() {}

    /** Ordered extensions CI bundles when present as shared modules. */
    private static final String[] EXTENSIONS = {
            "xml", "dom", "simplexml", "xmlreader", "xmlwriter",
            "openssl", "curl", "mbstring", "iconv", "ctype", "tokenizer",
            "fileinfo", "exif", "ftp", "sockets", "bcmath", "zip",
            "sqlite3", "pdo", "pdo_sqlite", "pcntl", "posix", "phar",
            "intl", "gd", "bz2", "zlib", "calendar", "gettext", "gmp"};

    public static File phpBinary(Context c) {
        String dir = c.getApplicationInfo().nativeLibraryDir;
        return dir == null ? null : new File(dir, "libphp.so");
    }

    /** True only when this APK really carries an extracted PHP binary
     *  for the running device ABI. */
    public static boolean isAvailable(Context c) {
        File bin = phpBinary(c);
        return bin != null && bin.isFile() && bin.length() > 0;
    }

    public static String unavailableReason(Context c) {
        String abi = Build.SUPPORTED_ABIS.length > 0
                ? Build.SUPPORTED_ABIS[0] : "unknown";
        return "PHP is not bundled in this APK for " + abi
                + " (APK ABIs: " + BuildConfig.LEAFHOST_ABIS
                + ", PHP ABIs: " + BuildConfig.PHP_ABIS + "). "
                + "Install the LeafHost APK for your device architecture; "
                + "your PHP code is saved locally either way.";
    }

    public static boolean isAlive(String botId) {
        return NativeBotProcess.isAlive(botId);
    }

    public static void stop(BotStore.Bot bot) {
        NativeBotProcess.stop(bot.id);
    }

    /** Entry file: chosen entry when it is PHP, else the usual names. */
    static File entryFile(BotStore.Bot bot) {
        if (bot.entry != null && bot.entry.toLowerCase().endsWith(".php")) {
            File f = new File(bot.dir, bot.entry);
            if (f.isFile()) return f;
        }
        for (String name : new String[]{"main.php", "index.php", "bot.php",
                "src/main.php", "src/index.php", "app.php"}) {
            File f = new File(bot.dir, name);
            if (f.isFile()) return f;
        }
        return null;
    }

    /**
     * Launch under BotEngine's single-instance claim. Returns false
     * with a formal log line when PHP or the entry file is missing;
     * BotEngine then keeps the bot stopped instead of faking a run.
     */
    public static boolean start(Context c, BotStore.Bot bot, long generation) {
        if (!isAvailable(c)) {
            LogStore.add(bot.id, "ERROR", unavailableReason(c));
            BotEngine.state(bot.id).lastError = unavailableReason(c);
            return false;
        }
        File entry = entryFile(bot);
        if (entry == null) {
            String msg = "No PHP entry file found. Expected main.php, "
                    + "index.php or bot.php in the bot folder.";
            LogStore.add(bot.id, "ERROR", msg);
            BotEngine.state(bot.id).lastError = msg;
            return false;
        }
        File bin = phpBinary(c);
        File ini;
        try {
            ini = writeIni(c, bot, bin.getParentFile());
        } catch (Exception e) {
            LogStore.add(bot.id, "ERROR",
                    "Could not prepare php.ini: " + e.getMessage());
            return false;
        }
        Map<String, String> env = NativeBotProcess.baseEnv(c, bot);
        // Dependency libraries sit beside libphp.so in nativeLibraryDir.
        env.put("LD_LIBRARY_PATH", bin.getParent());
        env.put("SSL_CERT_DIR", "/system/etc/security/cacerts");
        env.put("PHP_CLI_SERVER_WORKERS", "1");
        List<String> command = NativeBotProcess.command(
                bin.getAbsolutePath(), "-c", ini.getAbsolutePath(),
                entry.getAbsolutePath());
        boolean composerNeeded = new File(bot.dir, "composer.json").isFile()
                && !new File(bot.dir, "vendor/autoload.php").isFile();
        Runnable preLaunch = composerNeeded
                ? () -> installComposer(c, bot, bin, ini, env) : null;
        if (composerNeeded) {
            LogStore.add(bot.id, "INFO",
                    "composer.json found without vendor/. Installing "
                    + "Composer packages before start.");
        }
        return NativeBotProcess.start(c, bot, generation, command, env,
                "PHP", preLaunch);
    }

    /**
     * Generated php.ini: extension loading from nativeLibraryDir,
     * Android CA store for HTTPS, writable temp/session paths, then
     * the bot's own php.ini appended so user settings win.
     */
    private static File writeIni(Context c, BotStore.Bot bot, File libDir)
            throws Exception {
        File dir = new File(c.getFilesDir(), "php");
        dir.mkdirs();
        File tmp = new File(c.getCacheDir(), "bot-tmp-" + bot.id);
        tmp.mkdirs();
        StringBuilder ini = new StringBuilder();
        ini.append("; Generated by LeafHost. Edit php.ini in the bot "
                + "folder to override.\n");
        ini.append("extension_dir=\"").append(libDir.getAbsolutePath())
                .append("\"\n");
        for (String ext : bundledExtensions(c, libDir)) {
            ini.append("extension=\"").append(libDir.getAbsolutePath())
                    .append("/libphp_ext_").append(ext).append(".so\"\n");
        }
        ini.append("display_errors=1\nhtml_errors=0\nlog_errors=1\n");
        ini.append("memory_limit=512M\nmax_execution_time=0\n");
        ini.append("openssl.capath=\"/system/etc/security/cacerts\"\n");
        ini.append("curl.cainfo=\"\"\n");
        ini.append("session.save_path=\"").append(tmp.getAbsolutePath())
                .append("\"\n");
        ini.append("sys_temp_dir=\"").append(tmp.getAbsolutePath())
                .append("\"\n");
        ini.append("upload_tmp_dir=\"").append(tmp.getAbsolutePath())
                .append("\"\n");
        ini.append("date.timezone=\"UTC\"\n");
        File userIni = new File(bot.dir, "php.ini");
        if (userIni.isFile()) {
            ini.append("\n; Bot php.ini\n");
            ini.append(BotStore.readText(userIni)).append("\n");
        }
        File out = new File(dir, "php-" + bot.id + ".ini");
        BotStore.writeText(out, ini.toString());
        return out;
    }

    /** Extensions actually present: CI manifest first, folder scan as
     *  fallback. Only files that exist are ever listed in php.ini. */
    private static List<String> bundledExtensions(Context c, File libDir) {
        List<String> out = new ArrayList<>();
        try (InputStream in = c.getAssets().open("php/extensions.txt");
             BufferedReader r = new BufferedReader(
                     new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                String ext = line.trim();
                if (!ext.isEmpty() && !ext.startsWith("#")
                        && new File(libDir, "libphp_ext_" + ext + ".so").isFile()
                        && !out.contains(ext)) {
                    out.add(ext);
                }
            }
        } catch (Exception ignored) {
            // No manifest in this build: scan below.
        }
        if (out.isEmpty()) {
            for (String ext : EXTENSIONS) {
                if (new File(libDir, "libphp_ext_" + ext + ".so").isFile()) {
                    out.add(ext);
                }
            }
        }
        return out;
    }

    /**
     * Composer: vendor/ shipped in the zip works as-is. When only
     * composer.json is present, download composer.phar once (SHA-256
     * verified against getcomposer.org's published checksum), cache
     * it in app files, and run `php composer.phar install` in the bot
     * folder. Failure is logged formally and the bot still starts, so
     * its own autoload error stays visible instead of a silent hang.
     */
    private static void installComposer(Context c, BotStore.Bot bot,
                                        File bin, File ini,
                                        Map<String, String> env) {
        try {
            File phar = new File(new File(c.getFilesDir(), "php"),
                    "composer.phar");
            phar.getParentFile().mkdirs();
            if (!phar.isFile() || phar.length() == 0) {
                downloadComposer(bot, phar);
            }
            if (!phar.isFile()) return;
            Map<String, String> composerEnv = new java.util.LinkedHashMap<>(env);
            composerEnv.put("COMPOSER_HOME",
                    new File(c.getFilesDir(), "php/composer-home")
                            .getAbsolutePath());
            composerEnv.put("COMPOSER_NO_INTERACTION", "1");
            int code = NativeBotProcess.runHelper(bot.id,
                    NativeBotProcess.command(bin.getAbsolutePath(), "-c",
                            ini.getAbsolutePath(), phar.getAbsolutePath(),
                            "install", "--no-interaction",
                            "--no-progress", "--prefer-dist"),
                    bot.dir, composerEnv, 600);
            if (code == 0 && new File(bot.dir, "vendor/autoload.php").isFile()) {
                LogStore.add(bot.id, "OK", "Composer packages installed "
                        + "into vendor/.");
            } else {
                LogStore.add(bot.id, "ERROR", "Composer install did not "
                        + "complete (exit " + code + "). The bot will "
                        + "start anyway; check composer.json and the "
                        + "phone internet connection, or import a zip "
                        + "that already contains vendor/.");
            }
        } catch (Exception e) {
            LogStore.add(bot.id, "ERROR", "Composer install failed: "
                    + e.getMessage() + ". Import a zip containing "
                    + "vendor/ to run without Composer.");
        }
    }

    private static void downloadComposer(BotStore.Bot bot, File phar)
            throws Exception {
        String expected = fetchText(
                "https://getcomposer.org/composer-stable.phar.sha256sum")
                .trim().split("\\s+")[0].toLowerCase();
        File tmp = new File(phar.getParentFile(), "composer.phar.tmp");
        HttpURLConnection conn = (HttpURLConnection) new URL(
                "https://getcomposer.org/composer-stable.phar")
                .openConnection();
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(120000);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = conn.getInputStream();
             FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[65536];
            int n;
            long total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > 20L * 1024 * 1024) {
                    throw new Exception("composer.phar download too large");
                }
                digest.update(buf, 0, n);
                out.write(buf, 0, n);
            }
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(String.format("%02x", b));
        if (!hex.toString().equals(expected)) {
            tmp.delete();
            throw new Exception("composer.phar SHA-256 mismatch; "
                    + "download discarded");
        }
        if (!tmp.renameTo(phar)) {
            try (FileInputStream in = new FileInputStream(tmp);
                 FileOutputStream out = new FileOutputStream(phar)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            tmp.delete();
        }
        LogStore.add(bot.id, "INFO", "Composer downloaded and "
                + "SHA-256 verified.");
    }

    private static String fetchText(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url)
                .openConnection();
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(30000);
        try (InputStream in = conn.getInputStream()) {
            return new String(BotStore.readAll(in, 65536),
                    StandardCharsets.UTF_8);
        }
    }
}
