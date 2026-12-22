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
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Bot storage: filesDir/bots/<id>/ {main.py|index.js|index.ts|main.php|
 * main.go|bot.jar, bot.json, env.properties, data.db, logs.txt}.
 * Languages: python + node/typescript run locally; java runs dex jars;
 * php/go are detected/imported with a runtime-module-coming state.
 */
public final class BotStore {
    private BotStore() {}

    public static final class Bot {
        public String id;
        public String name;
        public String platform;   // Telegram / Discord / Python
        public String template;
        public String language;   // python / node / typescript / java / php / go
        public long createdAt;
        public File dir;
        public File mainPy() { return new File(dir, "main.py"); }
        public File mainFile() {
            String[] names = {"main.py", "index.ts", "index.js", "main.php", "main.go", "bot.jar"};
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
            return "python".equals(language) || "node".equals(language)
                    || "typescript".equals(language) || "java".equals(language);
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
            b.platform = j.optString("platform", "Python");
            b.template = j.optString("template", "blank");
            b.language = j.optString("language", "");
            if (b.language.isEmpty()) b.language = detectLanguage(dir); // V0.1 compat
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
        j.put("createdAt", System.currentTimeMillis());
        writeText(new File(dir, "bot.json"), j.toString(2));
        writeText(new File(dir, mainFileName(language)), code);
        writeText(new File(dir, "env.properties"), defaultEnv(template));
        ensureDb(dir);
        return read(dir);
    }

    public static Bot duplicate(Context c, Bot src) throws Exception {
        Bot copy = create(c, src.name + " copy", src.platform, src.template, src.language,
                "java".equals(src.language) ? "" : readText(src.mainFile()));
        if ("java".equals(src.language)) {
            // binary jar copy
            try (FileInputStream in = new FileInputStream(src.mainFile());
                 FileOutputStream out = new FileOutputStream(copy.mainFile())) {
                byte[] buf = new byte[8192]; int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } catch (Exception ignored) {}
        }
        writeText(new File(copy.dir, "env.properties"),
                readText(new File(src.dir, "env.properties")));
        return copy;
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
        if (new File(dir, "main.php").exists()) return "php";
        if (new File(dir, "main.go").exists()) return "go";
        if (new File(dir, "bot.jar").exists()) return "java";
        return "python";
    }

    public static String languageForFile(String name) {
        String n = name == null ? "" : name.toLowerCase();
        if (n.endsWith(".ts")) return "typescript";
        if (n.endsWith(".js") || n.endsWith(".mjs") || n.endsWith(".cjs")) return "node";
        if (n.endsWith(".php")) return "php";
        if (n.endsWith(".go")) return "go";
        if (n.endsWith(".jar")) return "java";
        return "python";
    }

    // ---- env ------------------------------------------------------------

    public static String defaultEnv(String template) {
        if ("telegram".equals(template)) return "# Telegram bot token from @BotFather\nBOT_TOKEN=\n";
        if ("discord".equals(template)) return "# Discord channel webhook URL\nDISCORD_WEBHOOK_URL=\n";
        return "# KEY=VALUE per line\n";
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

    // ---- import / export --------------------------------------------------

    /** Import .py/.js/.ts/.php/.go/.jar or .zip with a known entry file. */
    public static Bot importBot(Context c, String displayName, InputStream in) throws Exception {
        String lower = displayName == null ? "" : displayName.toLowerCase();
        if (lower.endsWith(".zip")) {
            Map<String, byte[]> files = new LinkedHashMap<>();
            ZipInputStream zip = new ZipInputStream(in);
            ZipEntry entry;
            long total = 0;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/');
                if (entry.isDirectory() || name.contains("..") || name.startsWith("/")) continue;
                if (name.contains("node_modules/")) continue; // keep imports lite
                if (name.contains(".leafhost-packages/")) continue; // reinstall via pip
                byte[] data = readAll(zip, 20 * 1024 * 1024);
                total += data.length;
                if (total > 50L * 1024 * 1024) throw new Exception("Zip too large (50 MB limit)");
                files.put(name, data);
            }
            String[] entries = {"main.py", "index.ts", "index.js", "main.php", "main.go", "bot.jar"};
            String mainKey = null;
            for (String want : entries) {
                for (String k : files.keySet()) {
                    if (k.equals(want) || k.endsWith("/" + want)) { mainKey = k; break; }
                }
                if (mainKey != null) break;
            }
            if (mainKey == null) {
                for (String k : files.keySet()) {
                    if (k.equals("package.json") || k.endsWith("/package.json")) { mainKey = k; break; }
                }
            }
            if (mainKey == null) throw new Exception("Zip has no main.py / index.js / index.ts / main.php / main.go / bot.jar");
            String base = mainKey.substring(mainKey.lastIndexOf('/') + 1);
            String prefix = mainKey.substring(0, mainKey.length() - base.length());
            String language = base.equals("package.json") ? "node" : languageForFile(base);
            String code = "java".equals(language) ? ""
                    : new String(files.get(mainKey), StandardCharsets.UTF_8);
            String botName = displayName.replaceAll("(?i)\\.zip$", "");
            Bot bot = create(c, botName, guessPlatform(code, language), "imported", language, code);
            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                String rel = e.getKey().startsWith(prefix)
                        ? e.getKey().substring(prefix.length()) : e.getKey();
                if (rel.isEmpty() || rel.equals("bot.json") || rel.contains("..")) continue;
                if (rel.equals(base) && !"java".equals(language) && !base.equals("package.json")) continue;
                File out = new File(bot.dir, rel);
                if (!out.getCanonicalPath().startsWith(bot.dir.getCanonicalPath())) continue;
                if (out.getParentFile() != null) out.getParentFile().mkdirs();
                FileOutputStream fos = new FileOutputStream(out);
                fos.write(e.getValue());
                fos.close();
            }
            // package.json main may point elsewhere; supervisor resolves it.
            return bot;
        }
        String language = languageForFile(lower);
        String botName = displayName == null ? "Imported Bot"
                : displayName.replaceAll("(?i)\\.(py|js|mjs|cjs|ts|php|go|jar)$", "");
        if ("java".equals(language)) {
            Bot bot = create(c, botName, "Java", "imported", language, "");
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
        if (s.contains("api.telegram.org") || s.contains("telegram")) return "Telegram";
        if (s.contains("discord")) return "Discord";
        if ("node".equals(language)) return "Node.js";
        if ("typescript".equals(language)) return "TypeScript";
        if ("php".equals(language)) return "PHP";
        if ("go".equals(language)) return "Go";
        if ("java".equals(language)) return "Java";
        return "Python";
    }

    public static void exportZip(Bot b, OutputStream out) throws Exception {
        ZipOutputStream zip = new ZipOutputStream(out);
        zipDir(zip, b.dir, "");
        zip.close();
    }

    private static void zipDir(ZipOutputStream zip, File dir, String prefix) throws Exception {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isDirectory()) {
                if (PipInstaller.PACKAGES_DIR.equals(k.getName())
                        || "node_modules".equals(k.getName())
                        || "libs".equals(k.getName())
                        || ".dex-opt".equals(k.getName())) continue;
                zipDir(zip, k, prefix + k.getName() + "/");
            } else if (!k.getName().equals("logs.txt") && !k.getName().equals("logs.1.txt")) {
                zip.putNextEntry(new ZipEntry(prefix + k.getName()));
                FileInputStream fis = new FileInputStream(k);
                byte[] buf = new byte[8192];
                int n;
                while ((n = fis.read(buf)) > 0) zip.write(buf, 0, n);
                fis.close();
                zip.closeEntry();
            }
        }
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

    public static String templateCode(String template) {
        if ("telegram".equals(template)) return TELEGRAM;
        if ("discord".equals(template)) return DISCORD;
        if ("echo".equals(template)) return ECHO;
        if ("telegram-node".equals(template)) return TELEGRAM_NODE;
        if ("discord-node".equals(template)) return DISCORD_NODE;
        if ("echo-node".equals(template)) return ECHO_NODE;
        if ("blank-node".equals(template)) return BLANK_NODE;
        if ("telegram-ts".equals(template)) return TELEGRAM_TS;
        return BLANK;
    }

    public static String templateLanguage(String template) {
        if (template != null && template.endsWith("-ts")) return "typescript";
        if (template != null && template.endsWith("-node")) return "node";
        return "python";
    }

    private static final String HEADER =
            "# LeafHost bot - runs locally on this phone.\n"
            + "# Secrets: put them in the Env tab (BOT_ENV), never hardcode tokens.\n"
            + "import os, time\n"
            + "STOP = globals().get('LEAFHOST_STOP')\n"
            + "ENV = globals().get('BOT_ENV', {})\n"
            + "BOT_DIR = globals().get('LEAFHOST_BOT_DIR', os.getcwd())\n"
            + "def env(key, default=''):\n"
            + "    return ENV.get(key) or os.environ.get(key, default)\n"
            + "def should_stop():\n"
            + "    return bool(STOP and STOP.is_set())\n\n";

    private static final String TELEGRAM = HEADER
            + "import json, urllib.request, urllib.parse\n\n"
            + "TOKEN = env('BOT_TOKEN')\n"
            + "if not TOKEN:\n"
            + "    print('ERROR set BOT_TOKEN in the Env tab first (from @BotFather)')\n"
            + "    raise SystemExit(1)\n"
            + "API = 'https://api.telegram.org/bot' + TOKEN + '/'\n\n"
            + "def call(method, params=None):\n"
            + "    data = urllib.parse.urlencode(params or {}).encode()\n"
            + "    req = urllib.request.Request(API + method, data=data)\n"
            + "    with urllib.request.urlopen(req, timeout=35) as r:\n"
            + "        return json.loads(r.read().decode())\n\n"
            + "me = call('getMe')\n"
            + "print('OK Telegram connected @' + me['result'].get('username', '?'))\n"
            + "offset = 0\n"
            + "while not should_stop():\n"
            + "    try:\n"
            + "        updates = call('getUpdates', {'offset': offset, 'timeout': 25})\n"
            + "        for u in updates.get('result', []):\n"
            + "            offset = u['update_id'] + 1\n"
            + "            msg = u.get('message') or {}\n"
            + "            text = msg.get('text', '')\n"
            + "            chat = (msg.get('chat') or {}).get('id')\n"
            + "            if not chat or not text:\n"
            + "                continue\n"
            + "            print('MSG ' + text[:80])\n"
            + "            reply = 'Hello from LeafHost. You said: ' + text\n"
            + "            if text.startswith('/start'):\n"
            + "                reply = 'Welcome. This bot runs locally on a phone with LeafHost.'\n"
            + "            call('sendMessage', {'chat_id': chat, 'text': reply})\n"
            + "    except Exception as e:\n"
            + "        print('WARN ' + str(e))\n"
            + "        time.sleep(3)\n";

    private static final String DISCORD = HEADER
            + "import json, urllib.request\n\n"
            + "WEBHOOK = env('DISCORD_WEBHOOK_URL')\n"
            + "if not WEBHOOK:\n"
            + "    print('ERROR set DISCORD_WEBHOOK_URL in the Env tab first')\n"
            + "    raise SystemExit(1)\n\n"
            + "def send(text):\n"
            + "    data = json.dumps({'content': text}).encode()\n"
            + "    req = urllib.request.Request(WEBHOOK, data=data,\n"
            + "        headers={'Content-Type': 'application/json'})\n"
            + "    with urllib.request.urlopen(req, timeout=20) as r:\n"
            + "        return r.status\n\n"
            + "print('OK Discord webhook ready, status ' + str(send('LeafHost bot is online (local phone hosting).')))\n"
            + "beat = 0\n"
            + "while not should_stop():\n"
            + "    time.sleep(60)\n"
            + "    beat += 1\n"
            + "    print('INFO heartbeat ' + str(beat) + ' - edit main.py to add your logic')\n";

    private static final String ECHO = HEADER
            + "import sqlite3\n"
            + "db = sqlite3.connect(os.path.join(BOT_DIR, 'data.db'))\n"
            + "db.execute('CREATE TABLE IF NOT EXISTS counter (id INTEGER PRIMARY KEY, n INTEGER)')\n"
            + "db.commit()\n"
            + "print('OK Echo bot running, local SQLite ready')\n"
            + "n = 0\n"
            + "while not should_stop():\n"
            + "    n += 1\n"
            + "    db.execute('INSERT OR REPLACE INTO counter(id,n) VALUES(1,?)', (n,))\n"
            + "    db.commit()\n"
            + "    print('INFO tick ' + str(n))\n"
            + "    time.sleep(5)\n";

    private static final String BLANK = HEADER
            + "print('OK Blank bot running - edit main.py in the Code tab')\n"
            + "while not should_stop():\n"
            + "    time.sleep(5)\n";

    // ---- Node.js / TypeScript templates (stdlib only, Node 18 fetch) ------
    private static final String JS_HEADER = """
            // LeafHost Node bot - runs locally on this phone.
            // Secrets: Env tab via leafhost.env('KEY'), never hardcode tokens.
            // Stop: poll leafhost.shouldStop() in loops.
            'use strict';
            const sleep = ms => new Promise(r => setTimeout(r, ms));
            """;

    private static final String TELEGRAM_NODE = JS_HEADER + """
            const TOKEN = leafhost.env('BOT_TOKEN');
            if (!TOKEN) { console.error('ERROR set BOT_TOKEN in the Env tab first (from @BotFather)'); throw new Error('BOT_TOKEN missing'); }
            const API = 'https://api.telegram.org/bot' + TOKEN + '/';
            async function call(method, params) {
              const res = await fetch(API + method, { method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(params || {}) });
              return res.json();
            }
            (async () => {
              const me = await call('getMe');
              console.log('OK Telegram connected @' + (me.result && me.result.username));
              let offset = 0;
              while (!leafhost.shouldStop()) {
                try {
                  const data = await call('getUpdates', { offset, timeout: 25 });
                  for (const u of data.result || []) {
                    offset = u.update_id + 1;
                    const msg = u.message || {};
                    if (!msg.chat || !msg.text) continue;
                    console.log('MSG ' + msg.text.slice(0, 80));
                    const reply = msg.text.startsWith('/start')
                      ? 'Welcome. This bot runs locally on a phone with LeafHost (Node.js).'
                      : 'Hello from LeafHost. You said: ' + msg.text;
                    await call('sendMessage', { chat_id: msg.chat.id, text: reply });
                  }
                } catch (e) { console.warn('WARN ' + e.message); await sleep(3000); }
              }
              console.log('INFO Telegram bot stopped');
            })();
            """;

    private static final String DISCORD_NODE = JS_HEADER + """
            // Discord webhook bot (stdlib fetch). A full Discord gateway bot
            // needs the 'ws'/'discord.js' package - package installer is a
            // later LeafHost phase; webhook bots work today.
            const WEBHOOK = leafhost.env('DISCORD_WEBHOOK_URL');
            if (!WEBHOOK) { console.error('ERROR set DISCORD_WEBHOOK_URL in the Env tab first'); throw new Error('DISCORD_WEBHOOK_URL missing'); }
            async function send(text) {
              const res = await fetch(WEBHOOK, { method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ content: text }) });
              return res.status;
            }
            (async () => {
              console.log('OK Discord webhook ready, status ' +
                await send('LeafHost Node bot is online (local phone hosting).'));
              let beat = 0;
              while (!leafhost.shouldStop()) {
                await sleep(60000);
                console.log('INFO heartbeat ' + (++beat) + ' - edit index.js to add your logic');
              }
            })();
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
                fs.writeFileSync(file, JSON.stringify({ n }));
                console.log('INFO tick ' + n);
                await sleep(5000);
              }
            })();
            """;

    private static final String BLANK_NODE = JS_HEADER + """
            console.log('OK Blank Node bot running - edit index.js in the Code tab');
            (async () => { while (!leafhost.shouldStop()) await sleep(5000); })();
            """;

    private static final String TELEGRAM_TS = """
            // LeafHost TypeScript bot - transpiled on-device with Sucrase.
            // Secrets: Env tab via leafhost.env('KEY'), never hardcode tokens.
            declare const leafhost: any;
            const sleep = (ms: number): Promise<void> => new Promise(r => setTimeout(r, ms));
            const TOKEN: string = leafhost.env('BOT_TOKEN');
            if (!TOKEN) { console.error('ERROR set BOT_TOKEN in the Env tab first'); throw new Error('BOT_TOKEN missing'); }
            const API: string = 'https://api.telegram.org/bot' + TOKEN + '/';
            async function call(method: string, params?: object): Promise<any> {
              const res: Response = await fetch(API + method, { method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(params || {}) });
              return res.json();
            }
            (async (): Promise<void> => {
              const me: any = await call('getMe');
              console.log('OK Telegram TS connected @' + (me.result && me.result.username));
              let offset: number = 0;
              while (!leafhost.shouldStop()) {
                try {
                  const data: any = await call('getUpdates', { offset, timeout: 25 });
                  for (const u of data.result || []) {
                    offset = u.update_id + 1;
                    const msg: any = u.message || {};
                    if (!msg.chat || !msg.text) continue;
                    console.log('MSG ' + String(msg.text).slice(0, 80));
                    await call('sendMessage', { chat_id: msg.chat.id,
                      text: 'Hello from LeafHost TypeScript. You said: ' + msg.text });
                  }
                } catch (e: any) { console.warn('WARN ' + e.message); await sleep(3000); }
              }
            })();
            """;
}
