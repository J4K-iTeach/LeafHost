package com.j4k.leafhost;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Auto-fix crash analysis (V0.6.0): maps a bot crash / error block to a
 * formal explanation plus one concrete, wired action (install the
 * missing package, open Env, open the editor at the error line, clean
 * restart, retry, open Files, copy error, report bug).
 *
 * Pure Java with no Android imports on purpose: the patterns are plain
 * named regex constants so they can be mirror-tested outside Android.
 * Analysis never invents a fix: native-only packages (for example
 * OpenCV) say so honestly instead of offering an install that cannot
 * work on this phone.
 */
public final class CrashAnalyzer {
    private CrashAnalyzer() {}

    // Action kinds understood by MainActivity's crash-fix wiring.
    public static final String ACT_NONE = "none";
    public static final String ACT_PIP_INSTALL = "pip_install";
    public static final String ACT_NPM_INSTALL = "npm_install";
    public static final String ACT_OPEN_ENV = "open_env";
    public static final String ACT_OPEN_EDITOR = "open_editor";
    public static final String ACT_OPEN_FILES = "open_files";
    public static final String ACT_RESTART_CLEAN = "restart_clean";
    public static final String ACT_RETRY = "retry";
    public static final String ACT_COPY_ERROR = "copy_error";
    public static final String ACT_REPORT_BUG = "report_bug";

    public static final class Fix {
        public String kind = "unknown";
        public String title = "Unrecognized error";
        public String explanation = "";
        public String action = ACT_COPY_ERROR;
        public String actionLabel = "Copy error";
        /** Package to install (pip/npm), or "". */
        public String packageName = "";
        /** Import/module name found in the error, or "". */
        public String moduleName = "";
        /** 1-based error line for the editor, or 0. */
        public int line = 0;
        /** Project-relative file for the editor, or "" (entry file). */
        public String file = "";
        /** Port for EADDRINUSE, or 0. */
        public int port = 0;
        /** True when no install can fix this on the phone (native). */
        public boolean unsupportedNative = false;
    }

    // ---- patterns (single-line constants; mirror-tested) ----------------
    static final String RE_PY_MODULE = "ModuleNotFoundError:\\s*No module named\\s*['\"]([A-Za-z0-9_\\.]+)['\"]";
    static final String RE_PY_IMPORT = "ImportError:\\s*(?:cannot import name\\s*['\"][^'\"]+['\"]\\s*from\\s*['\"]([A-Za-z0-9_\\.]+)['\"]|No module named\\s*['\"]([A-Za-z0-9_\\.]+)['\"])";
    static final String RE_NODE_MODULE = "Cannot find module\\s*['\"]([^'\"]+)['\"]";
    static final String RE_PY_SYNTAX = "(SyntaxError|IndentationError|TabError)\\b[^\\n]*";
    static final String RE_PY_FILE_LINE = "File\\s*\"([^\"]+)\",\\s*line\\s*(\\d+)";
    static final String RE_JS_FILE_LINE = "([A-Za-z0-9_\\-\\.\\/]+\\.(?:js|mjs|cjs|ts)):(\\d+)(?::\\d+)?";
    static final String RE_TOKEN = "(?i)(invalid token|unauthorized|improper token|token is invalid|invalid bot token|loginfailure|401\\s*unauthorized|error code:\\s*401|invalid access token)";
    static final String RE_CONFLICT = "(?i)(conflict:\\s*terminated by other getupdates|terminated by other getupdates|error code:\\s*409|409\\s*conflict|another instance.*(?:running|polling)|already running.*(?:instance|polling))";
    static final String RE_EADDRINUSE = "(?i)EADDRINUSE[^\\n]*(?::(\\d{2,5})\\b|port\\s*(\\d{2,5})\\b)?";
    static final String RE_PERMISSION = "(?i)(PermissionError|EACCES|\\[Errno 13\\]|permission denied)";
    static final String RE_NOT_FOUND = "(?i)(FileNotFoundError|ENOENT|no such file or directory|\\[Errno 2\\])";
    static final String RE_NETWORK = "(?i)(ConnectTimeout|ReadTimeout|ConnectionError|NewConnectionError|gaierror|getaddrinfo|name or service not known|temporary failure in name resolution|network is unreachable|ETIMEDOUT|ECONNRESET|ECONNREFUSED|socket\\.timeout|timed out|timeouterror|networkerror|failed to establish a new connection|max retries exceeded)";
    static final String RE_MEMORY = "(?i)(MemoryError|OutOfMemoryError|javascript heap out of memory|allocation failed|\\[Errno 12\\]|cannot allocate memory)";

    /** Import name -> pip package name where they differ. */
    private static final Map<String, String> PIP_NAMES = new HashMap<>();
    static {
        PIP_NAMES.put("telegram", "python-telegram-bot");
        PIP_NAMES.put("discord", "discord.py");
        PIP_NAMES.put("PIL", "Pillow");
        PIP_NAMES.put("yaml", "PyYAML");
        PIP_NAMES.put("bs4", "beautifulsoup4");
        PIP_NAMES.put("dotenv", "python-dotenv");
        PIP_NAMES.put("Crypto", "pycryptodome");
        PIP_NAMES.put("Cryptodome", "pycryptodomex");
        PIP_NAMES.put("dateutil", "python-dateutil");
        PIP_NAMES.put("jwt", "PyJWT");
        PIP_NAMES.put("sklearn", "scikit-learn");
        PIP_NAMES.put("attr", "attrs");
        PIP_NAMES.put("attrs", "attrs");
        PIP_NAMES.put("fitz", "PyMuPDF");
        PIP_NAMES.put("docx", "python-docx");
        PIP_NAMES.put("pptx", "python-pptx");
        PIP_NAMES.put("serial", "pyserial");
        PIP_NAMES.put("usb", "pyusb");
        PIP_NAMES.put("google", "google-api-python-client");
        PIP_NAMES.put("OpenSSL", "pyOpenSSL");
        PIP_NAMES.put("psycopg2", "psycopg2-binary");
        PIP_NAMES.put("MySQLdb", "mysqlclient");
        PIP_NAMES.put("pymongo", "pymongo");
        PIP_NAMES.put("redis", "redis");
        PIP_NAMES.put("aiofiles", "aiofiles");
        PIP_NAMES.put("apscheduler", "apscheduler");
        PIP_NAMES.put("telethon", "telethon");
        PIP_NAMES.put("pyrogram", "pyrogram");
        PIP_NAMES.put("requests", "requests");
        PIP_NAMES.put("httpx", "httpx");
        PIP_NAMES.put("aiohttp", "aiohttp");
        PIP_NAMES.put("schedule", "schedule");
        PIP_NAMES.put("pytz", "pytz");
        PIP_NAMES.put("cachetools", "cachetools");
    }

    /** Imports that need native code LeafHost cannot install at runtime. */
    private static final Map<String, String> NATIVE_ONLY = new HashMap<>();
    static {
        NATIVE_ONLY.put("cv2", "OpenCV (cv2) is a native library. LeafHost pip "
                + "installs pure-Python packages only, so OpenCV cannot be "
                + "installed on this phone. Remove the cv2 import or replace "
                + "it with a pure-Python alternative (for example Pillow for "
                + "basic image work).");
        NATIVE_ONLY.put("numpy", "NumPy needs native wheels. LeafHost pip "
                + "installs pure-Python packages only, so NumPy cannot be "
                + "installed at runtime on this phone. Remove the numpy "
                + "import or rewrite that part in pure Python.");
        NATIVE_ONLY.put("pandas", "pandas needs native wheels (NumPy). "
                + "LeafHost pip installs pure-Python packages only, so "
                + "pandas cannot be installed at runtime on this phone.");
        NATIVE_ONLY.put("torch", "PyTorch is a large native library and "
                + "cannot be installed or run inside LeafHost on this phone.");
        NATIVE_ONLY.put("tensorflow", "TensorFlow is a large native library "
                + "and cannot be installed or run inside LeafHost on this phone.");
        NATIVE_ONLY.put("aiogram", "aiogram needs the native pydantic-core "
                + "package, which has no Android wheel for LeafHost yet. "
                + "Use python-telegram-bot (bundled) or Pyrogram/Telethon "
                + "from the Pkgs tab instead.");
    }

    public static String pipPackageFor(String moduleName) {
        String top = topModule(moduleName);
        String mapped = PIP_NAMES.get(top);
        return mapped != null ? mapped : top;
    }

    public static String topModule(String moduleName) {
        if (moduleName == null) return "";
        int dot = moduleName.indexOf('.');
        return dot > 0 ? moduleName.substring(0, dot) : moduleName;
    }

    /** npm package name for a require() target, or "" for local files. */
    public static String npmPackageFor(String target) {
        if (target == null) return "";
        String t = target.trim();
        if (t.isEmpty() || t.startsWith(".") || t.startsWith("/")
                || t.startsWith("node:")) return "";
        String[] parts = t.split("/");
        if (t.startsWith("@") && parts.length >= 2) {
            return parts[0] + "/" + parts[1];
        }
        return parts[0];
    }

    private static Matcher find(String regex, String text) {
        return Pattern.compile(regex).matcher(text);
    }

    /**
     * Analyse one error block. Order matters: specific causes first
     * (missing module, syntax, token, conflict, port) before broad
     * ones (network, memory), so the offered fix is the real one.
     */
    public static Fix analyze(String errorText, String language) {
        Fix fix = new Fix();
        String text = errorText == null ? "" : errorText;
        String lang = language == null ? "" : language.toLowerCase(Locale.US);
        boolean nodeLang = "node".equals(lang) || "typescript".equals(lang);

        // 1. Python missing module (native-only gets an honest message).
        Matcher m = find(RE_PY_MODULE, text);
        if (!m.find()) {
            m = find(RE_PY_IMPORT, text);
            if (m.find()) {
                String mod = m.group(1) != null ? m.group(1) : m.group(2);
                return pythonModuleFix(fix, mod);
            }
        } else {
            return pythonModuleFix(fix, m.group(1));
        }

        // 2. Node missing module.
        m = find(RE_NODE_MODULE, text);
        if (m.find()) {
            String target = m.group(1);
            String pkg = npmPackageFor(target);
            fix.moduleName = target;
            if (pkg.isEmpty()) {
                fix.kind = "missing_file";
                fix.title = "Local file not found";
                fix.explanation = "The bot tried to load \"" + target
                        + "\", a file inside this project, and it does not "
                        + "exist. Check the path and file name in Files, or "
                        + "upload the missing file.";
                fix.action = ACT_OPEN_FILES;
                fix.actionLabel = "Open Files";
            } else {
                fix.kind = "npm_module";
                fix.title = "Missing npm package";
                fix.packageName = pkg;
                fix.explanation = "The bot needs the npm package \"" + pkg
                        + "\", which is not installed for this bot yet. "
                        + "Install it, then restart the bot.";
                fix.action = ACT_NPM_INSTALL;
                fix.actionLabel = "Install " + pkg;
            }
            return fix;
        }

        // 3. Syntax / indentation error with a line number.
        m = find(RE_PY_SYNTAX, text);
        boolean jsSyntax = text.contains("SyntaxError")
                && (nodeLang || text.contains("Unexpected token")
                || text.contains("Unexpected identifier")
                || text.contains("Unexpected end of input"));
        if (m.find() || jsSyntax) {
            fix.kind = "syntax";
            fix.title = "Syntax error in code";
            Matcher fl = find(RE_PY_FILE_LINE, text);
            String lastFile = "";
            int lastLine = 0;
            while (fl.find()) {
                lastFile = fl.group(1);
                try { lastLine = Integer.parseInt(fl.group(2)); }
                catch (Exception ignored) {}
            }
            if (lastLine == 0) {
                Matcher jl = find(RE_JS_FILE_LINE, text);
                while (jl.find()) {
                    lastFile = jl.group(1);
                    try { lastLine = Integer.parseInt(jl.group(2)); }
                    catch (Exception ignored) {}
                }
            }
            fix.line = lastLine;
            fix.file = projectRelative(lastFile);
            fix.explanation = "The code could not be parsed"
                    + (lastLine > 0 ? " (line " + lastLine + ")" : "")
                    + ". Open the editor at that line, fix the syntax or "
                    + "indentation, save, then restart the bot.";
            fix.action = ACT_OPEN_EDITOR;
            fix.actionLabel = lastLine > 0
                    ? "Open editor at line " + lastLine : "Open editor";
            return fix;
        }

        // 4. Duplicate polling instance (Telegram Conflict).
        if (find(RE_CONFLICT, text).find()) {
            fix.kind = "conflict";
            fix.title = "Another instance is polling";
            fix.explanation = "Telegram reports that another instance of "
                    + "this bot is already polling with the same token "
                    + "(Conflict). Stop the other copy (another phone, "
                    + "server, or an old LeafHost run), then restart this "
                    + "bot cleanly. LeafHost itself runs only one instance "
                    + "per bot.";
            fix.action = ACT_RESTART_CLEAN;
            fix.actionLabel = "Restart clean";
            return fix;
        }

        // 5. Invalid / unauthorized token.
        if (find(RE_TOKEN, text).find()) {
            fix.kind = "token";
            fix.title = "Token rejected";
            fix.explanation = "The platform rejected the bot token "
                    + "(invalid or unauthorized). Open Env and check "
                    + "BOT_TOKEN: copy it again from @BotFather (Telegram) "
                    + "or the Discord Developer Portal, with no spaces or "
                    + "quotes, then restart the bot.";
            fix.action = ACT_OPEN_ENV;
            fix.actionLabel = "Open Env";
            return fix;
        }

        // 6. Port already in use.
        m = find(RE_EADDRINUSE, text);
        if (m.find()) {
            fix.kind = "port_in_use";
            fix.title = "Port already in use";
            String p = m.group(1) != null ? m.group(1) : m.group(2);
            if (p == null) {
                // "EADDRINUSE: address already in use :::8080" - the
                // port sits later on the same line.
                int from = m.start();
                int nl = text.indexOf('\n', from);
                String lineText = text.substring(from,
                        nl < 0 ? text.length() : nl);
                Matcher pm = Pattern.compile("(?::|port\\s*)(\\d{2,5})\\b")
                        .matcher(lineText);
                String last = null;
                while (pm.find()) last = pm.group(1);
                p = last;
            }
            if (p != null) {
                try { fix.port = Integer.parseInt(p); } catch (Exception ignored) {}
            }
            fix.explanation = "The bot tried to listen on "
                    + (fix.port > 0 ? "port " + fix.port : "a network port")
                    + ", but something on this phone already uses it "
                    + "(often another bot or a previous instance that has "
                    + "not fully stopped). Stop the other bot, wait a few "
                    + "seconds, or change the port in code/Env to a free "
                    + "one (for example 8081), then restart.";
            fix.action = ACT_RESTART_CLEAN;
            fix.actionLabel = "Restart clean";
            return fix;
        }

        // 7. Permission / missing file.
        if (find(RE_PERMISSION, text).find()) {
            fix.kind = "permission";
            fix.title = "File permission error";
            fix.explanation = "The bot was not allowed to read or write a "
                    + "file. Bots can use files inside their own project "
                    + "folder only. Check the path in Files and keep bot "
                    + "data inside the project (for example data.db).";
            fix.action = ACT_OPEN_FILES;
            fix.actionLabel = "Open Files";
            return fix;
        }
        if (find(RE_NOT_FOUND, text).find()) {
            fix.kind = "missing_file";
            fix.title = "File not found";
            fix.explanation = "The bot tried to open a file that does not "
                    + "exist in this project. Check the file name and path "
                    + "in Files, or upload/create the missing file, then "
                    + "restart the bot.";
            fix.action = ACT_OPEN_FILES;
            fix.actionLabel = "Open Files";
            return fix;
        }

        // 8. Out of memory.
        if (find(RE_MEMORY, text).find()) {
            fix.kind = "memory";
            fix.title = "Out of memory";
            fix.explanation = "The bot ran out of memory on this phone. "
                    + "Reduce in-memory caches and large lists, process "
                    + "files in chunks, close unused connections, and "
                    + "avoid loading whole databases into RAM. Stopping "
                    + "other bots also frees memory. Then restart the bot.";
            fix.action = ACT_RESTART_CLEAN;
            fix.actionLabel = "Restart clean";
            return fix;
        }

        // 9. Network timeout / DNS.
        if (find(RE_NETWORK, text).find()) {
            fix.kind = "network";
            fix.title = "Network problem";
            fix.explanation = "The bot could not reach the network "
                    + "(timeout, DNS, or connection reset). Check this "
                    + "phone's Wi-Fi/mobile data and any VPN, then retry. "
                    + "If only this bot fails, the remote service may be "
                    + "down; the watchdog also retries automatically.";
            fix.action = ACT_RETRY;
            fix.actionLabel = "Retry (restart bot)";
            return fix;
        }

        // 10. Unknown: copy / report, never a guessed fix.
        fix.kind = "unknown";
        fix.title = "Unrecognized error";
        fix.explanation = "LeafHost does not recognize this error yet, so "
                + "no automatic fix is offered. Copy the error report "
                + "(secrets are masked) or send a bug report so it can be "
                + "diagnosed.";
        fix.action = ACT_COPY_ERROR;
        fix.actionLabel = "Copy error";
        return fix;
    }

    private static Fix pythonModuleFix(Fix fix, String moduleName) {
        String top = topModule(moduleName == null ? "" : moduleName);
        fix.moduleName = moduleName == null ? "" : moduleName;
        String nativeMsg = NATIVE_ONLY.get(top);
        if (nativeMsg != null) {
            fix.kind = "native_unsupported";
            fix.title = "Native package not supported";
            fix.explanation = nativeMsg;
            fix.action = ACT_OPEN_EDITOR;
            fix.actionLabel = "Open editor";
            fix.unsupportedNative = true;
            return fix;
        }
        String pkg = pipPackageFor(top);
        fix.kind = "pip_module";
        fix.title = "Missing Python package";
        fix.packageName = pkg;
        fix.explanation = "The bot imports \"" + top + "\", provided by "
                + "the pip package \"" + pkg + "\", which is not installed "
                + "for this bot yet. Install it, then restart the bot. "
                + "Pure-Python packages install on this phone; native-only "
                + "packages will say so clearly if they cannot.";
        fix.action = ACT_PIP_INSTALL;
        fix.actionLabel = "Install " + pkg;
        return fix;
    }

    /**
     * Best-effort project-relative path from a traceback file path.
     * Returns "" when the path is outside the bot project (library
     * code), so the editor opens the entry file instead.
     */
    static String projectRelative(String path) {
        if (path == null || path.isEmpty()) return "";
        String p = path.replace('\\', '/');
        int bots = p.indexOf("/bots/");
        if (bots >= 0) {
            String rest = p.substring(bots + 6);
            int slash = rest.indexOf('/');
            if (slash > 0 && slash + 1 < rest.length()) {
                return rest.substring(slash + 1);
            }
            return "";
        }
        if (p.contains("/site-packages/") || p.contains("/python")
                || p.startsWith("/")) {
            // Absolute library path: only keep a plain file name when it
            // looks like bot code, otherwise entry file is safer.
            String name = p.substring(p.lastIndexOf('/') + 1);
            return name.endsWith(".py") && !p.contains("site-packages")
                    ? name : "";
        }
        return p;
    }
}
