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
        public String platform;   // Telegram / Discord / Custom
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
        if (s.contains("api.telegram.org") || s.contains("telegram")) return "Telegram";
        if (s.contains("discord")) return "Discord";
        return "Custom";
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
            case "telegram-php": case "discord-php": case "custom-php": return PHP_TEMPLATE;
            case "telegram-go": case "discord-go": case "custom-go": return GO_TEMPLATE;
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
            + "# Telegram bot (python-telegram-bot, bundled with LeafHost).\n"
            + "# Set BOT_TOKEN in the Env tab (token from @BotFather).\n"
            + "from telegram import Update\n"
            + "from telegram.ext import Application, CommandHandler, MessageHandler, filters, ContextTypes\n\n"
            + "TOKEN = env('BOT_TOKEN')\n"
            + "if not TOKEN:\n"
            + "    print('ERROR set BOT_TOKEN in the Env tab first (from @BotFather)')\n"
            + "    raise SystemExit(1)\n\n"
            + "async def start(update: Update, context: ContextTypes.DEFAULT_TYPE):\n"
            + "    await update.message.reply_text('Welcome. This bot runs locally on a phone with LeafHost.')\n\n"
            + "async def echo(update: Update, context: ContextTypes.DEFAULT_TYPE):\n"
            + "    print('MSG ' + update.message.text[:80])\n"
            + "    await update.message.reply_text('Hello from LeafHost. You said: ' + update.message.text)\n\n"
            + "app = Application.builder().token(TOKEN).build()\n"
            + "app.add_handler(CommandHandler('start', start))\n"
            + "app.add_handler(MessageHandler(filters.TEXT & ~filters.COMMAND, echo))\n"
            + "print('OK Telegram bot starting (polling)')\n"
            + "app.run_polling()\n";

    private static final String DISCORD = HEADER
            + "# Discord bot (discord.py). Install it first: Pkgs tab > discord.py\n"
            + "# Set BOT_TOKEN in the Env tab (Developer Portal > Bot > Token).\n"
            + "# Enable Message Content Intent in the Developer Portal.\n"
            + "try:\n"
            + "    import discord\n"
            + "except ImportError:\n"
            + "    print('ERROR discord.py is not installed. Open the Pkgs tab and install discord.py, then start again.')\n"
            + "    raise SystemExit(1)\n\n"
            + "TOKEN = env('BOT_TOKEN')\n"
            + "if not TOKEN:\n"
            + "    print('ERROR set BOT_TOKEN in the Env tab first')\n"
            + "    raise SystemExit(1)\n\n"
            + "intents = discord.Intents.default()\n"
            + "intents.message_content = True\n"
            + "client = discord.Client(intents=intents)\n\n"
            + "@client.event\n"
            + "async def on_ready():\n"
            + "    print('OK Discord connected as ' + str(client.user))\n\n"
            + "@client.event\n"
            + "async def on_message(message):\n"
            + "    if message.author == client.user:\n"
            + "        return\n"
            + "    print('MSG ' + message.content[:80])\n"
            + "    if message.content.startswith('!hello'):\n"
            + "        await message.channel.send('Hello from LeafHost (local phone hosting).')\n\n"
            + "client.run(TOKEN)\n";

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
            // Telegram bot (Telegraf). Install first: Pkgs tab > telegraf
            // Set BOT_TOKEN in the Env tab (token from @BotFather).
            let Telegraf;
            try { Telegraf = require('telegraf').Telegraf; }
            catch (e) { console.error('ERROR telegraf is not installed. Open the Pkgs tab and install telegraf, then start again.'); throw e; }
            const TOKEN = leafhost.env('BOT_TOKEN');
            if (!TOKEN) { console.error('ERROR set BOT_TOKEN in the Env tab first (from @BotFather)'); throw new Error('BOT_TOKEN missing'); }
            const bot = new Telegraf(TOKEN);
            bot.start(ctx => ctx.reply('Welcome. This bot runs locally on a phone with LeafHost.'));
            bot.on('text', ctx => { console.log('MSG ' + ctx.message.text.slice(0, 80)); return ctx.reply('Hello from LeafHost. You said: ' + ctx.message.text); });
            bot.launch().then(() => console.log('OK Telegram bot running (Telegraf polling)'));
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
            const client = new Client({ intents: [GatewayIntentBits.Guilds, GatewayIntentBits.GuildMessages, GatewayIntentBits.MessageContent] });
            client.once('ready', () => console.log('OK Discord connected as ' + client.user.tag));
            client.on('messageCreate', msg => {
              if (msg.author.bot) return;
              console.log('MSG ' + msg.content.slice(0, 80));
              if (msg.content.startsWith('!hello')) msg.reply('Hello from LeafHost (local phone hosting).');
            });
            client.login(TOKEN);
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
            // LeafHost Telegram TypeScript bot (Telegraf, Sucrase transpile).
            // Install first: Pkgs tab > telegraf. Set BOT_TOKEN in Env tab.
            declare const leafhost: any;
            declare const require: any;
            let Telegraf: any;
            try { Telegraf = require('telegraf').Telegraf; }
            catch (e) { console.error('ERROR telegraf is not installed. Open the Pkgs tab and install telegraf, then start again.'); throw e; }
            const TOKEN: string = leafhost.env('BOT_TOKEN');
            if (!TOKEN) { console.error('ERROR set BOT_TOKEN in the Env tab first'); throw new Error('BOT_TOKEN missing'); }
            const bot: any = new Telegraf(TOKEN);
            bot.start((ctx: any) => ctx.reply('Welcome. This bot runs locally on a phone with LeafHost.'));
            bot.on('text', (ctx: any) => { console.log('MSG ' + String(ctx.message.text).slice(0, 80)); return ctx.reply('Hello from LeafHost TypeScript. You said: ' + ctx.message.text); });
            bot.launch().then(() => console.log('OK Telegram TypeScript bot running'));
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
            const client: any = new discord.Client({ intents: [discord.GatewayIntentBits.Guilds, discord.GatewayIntentBits.GuildMessages, discord.GatewayIntentBits.MessageContent] });
            client.once('ready', () => console.log('OK Discord TypeScript connected as ' + client.user.tag));
            client.on('messageCreate', (msg: any) => {
              if (msg.author.bot) return;
              console.log('MSG ' + String(msg.content).slice(0, 80));
              if (String(msg.content).startsWith('!hello')) msg.reply('Hello from LeafHost TypeScript.');
            });
            client.login(TOKEN);
            """;

    private static final String ECHO_TS = """
            // LeafHost custom TypeScript bot (Sucrase transpile on-device).
            declare const leafhost: any;
            const sleep = (ms: number): Promise<void> => new Promise(r => setTimeout(r, ms));
            console.log('OK Custom TypeScript bot running');
            (async (): Promise<void> => {
              let n: number = 0;
              while (!leafhost.shouldStop()) { console.log('INFO tick ' + (++n)); await sleep(5000); }
            })();
            """;

    private static final String PHP_TEMPLATE =
            "<?php\n// LeafHost PHP bot. The PHP runtime module is coming; "
            + "this file is saved and ready. Set BOT_TOKEN in the Env tab.\n"
            + "$token = getenv('BOT_TOKEN');\n"
            + "echo \"LeafHost PHP bot ready.\n\";\n";

    private static final String GO_TEMPLATE =
            "package main\n\n// LeafHost Go bot. The Go runtime module is coming; "
            + "this file is saved and ready. Set BOT_TOKEN in the Env tab.\n"
            + "import (\"fmt\"; \"os\")\n\n"
            + "func main() {\n	_ = os.Getenv(\"BOT_TOKEN\")\n"
            + "	fmt.Println(\"LeafHost Go bot ready.\")\n}\n";

    private static final String JAVA_TEMPLATE =
            "LeafHost Java bot.\n\nImport a dex jar (bot.jar containing classes.dex) "
            + "to run a Java bot, or add Maven libraries in the Pkgs tab. "
            + "Set BOT_TOKEN in the Env tab.\n";
}
