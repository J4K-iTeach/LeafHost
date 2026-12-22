package com.j4k.leafhost;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.StatFs;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * LeafHost V0.2 - local bot hosting on this phone.
 * Programmatic native Views, compact dark-emerald UI matching the preview:
 * Home / Bots / Logs / Database / Settings, real bot avatars, live logs.
 */
public class MainActivity extends Activity {

    private static final int TAB_HOME = 0, TAB_BOTS = 1, TAB_LOGS = 2, TAB_DB = 3, TAB_SETTINGS = 4;
    private static final int REQ_IMPORT = 41, REQ_EXPORT_ZIP = 42, REQ_EXPORT_DB = 43, REQ_NOTIF = 44;

    private int tab = TAB_HOME;
    private String detailBotId = null;
    private int detailTab = 0; // 0 overview, 1 code, 2 env, 3 files
    private String logsBotFilter = null; // null = All
    private boolean logsPaused = false;
    private boolean logsAutoScroll = true;
    private String logsSearch = "";
    private String dbBotId = null;

    private FrameLayout content;
    private LinearLayout navBar;
    private TextView livePill;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable ticker;
    private int lastRunningCount = -1;
    private BotStore.Bot pendingExportBot;
    private BotStore.Bot pendingExportDbBot;

    // ------------------------------------------------------------------ life

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        BotEngine.init(this);
        buildShell();
        showTab(TAB_HOME);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }
        if (!Ui.prefs(this).getBoolean("acceptable_use_accepted", false)) {
            showAcceptableUse(true);
        }
        ticker = new Runnable() {
            @Override public void run() {
                refreshLivePill();
                int running = BotEngine.runningCount();
                if (detailBotId == null && (tab == TAB_HOME || tab == TAB_BOTS)
                        && running != lastRunningCount) {
                    lastRunningCount = running;
                    showTab(tab, true);
                } else if (detailBotId == null && tab == TAB_LOGS && !logsPaused) {
                    renderLogs(false);
                }
                handler.postDelayed(this, 2000);
            }
        };
        handler.postDelayed(ticker, 2000);
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (detailBotId != null) {
            detailBotId = null;
            showTab(TAB_BOTS);
        } else if (tab != TAB_HOME) {
            showTab(TAB_HOME);
        } else {
            super.onBackPressed();
        }
    }

    // ------------------------------------------------------------------ shell

    private void buildShell() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.bg(this));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(14), dp(16), dp(8));

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.mipmap.ic_launcher);
        header.addView(icon, new LinearLayout.LayoutParams(dp(46), dp(46)));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setPadding(dp(12), 0, 0, 0);
        titles.addView(text("LeafHost", 22, Ui.text(this), true));
        titles.addView(text("Local bot hosting", 13, Ui.muted(this), false));
        header.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        livePill = text("● LIVE", 13, Ui.onAccent(), true);
        livePill.setPadding(dp(14), dp(7), dp(14), dp(7));
        livePill.setBackground(Ui.round(this, Ui.accent(), 20));
        header.addView(livePill);
        root.addView(header);

        content = new FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        navBar = new LinearLayout(this);
        navBar.setOrientation(LinearLayout.HORIZONTAL);
        navBar.setBackgroundColor(Ui.navBg(this));
        navBar.setPadding(dp(6), dp(6), dp(6), dp(8));
        root.addView(navBar);
        buildNav();
        setContentView(root);
    }

    private void buildNav() {
        navBar.removeAllViews();
        String[] labels = {"Home", "Bots", "Logs", "Database", "Settings"};
        String[] glyphs = {"⌂", "", "≡", "⛁", "⚙"};
        for (int i = 0; i < labels.length; i++) {
            final int t = i;
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            item.setPadding(0, dp(4), 0, dp(2));
            if (tab == t && detailBotId == null) {
                item.setBackground(Ui.round(this, Ui.accentSoft(this), 16));
            }
            int color = (tab == t && detailBotId == null) ? Ui.accent() : Ui.muted(this);
            if (t == TAB_BOTS) {
                Ui.BotAvatarView avatar = new Ui.BotAvatarView(this, "Python", tab == t);
                item.addView(avatar, new LinearLayout.LayoutParams(dp(26), dp(26)));
            } else {
                TextView g = text(glyphs[t], 19, color, true);
                g.setGravity(Gravity.CENTER);
                item.addView(g);
            }
            TextView label = text(labels[t], 11, color, tab == t);
            label.setGravity(Gravity.CENTER);
            item.addView(label);
            item.setOnClickListener(v -> {
                detailBotId = null;
                showTab(t);
            });
            navBar.addView(item, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        }
    }

    private void refreshLivePill() {
        if (livePill == null) return;
        int n = BotEngine.runningCount();
        livePill.setText(n > 0 ? "● LIVE " + n : "● LIVE");
    }

    private void showTab(int t) { showTab(t, false); }

    private void showTab(int t, boolean keepScroll) {
        tab = t;
        buildNav();
        refreshLivePill();
        content.removeAllViews();
        View screen;
        switch (t) {
            case TAB_BOTS: screen = botsScreen(); break;
            case TAB_LOGS: screen = logsScreen(); break;
            case TAB_DB: screen = databaseScreen(); break;
            case TAB_SETTINGS: screen = settingsScreen(); break;
            default: screen = homeScreen(); break;
        }
        content.addView(screen);
    }

    private ScrollView scrollOf(LinearLayout inner) {
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        inner.setPadding(dp(16), dp(8), dp(16), dp(24));
        sv.addView(inner);
        return sv;
    }

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    // ------------------------------------------------------------------ home

    private View homeScreen() {
        LinearLayout col = column();

        LinearLayout phone = card();
        phone.addView(text("THIS PHONE", 12, Ui.accent(), true));
        phone.addView(text(Build.MANUFACTURER + " " + Build.MODEL + "  ·  Android "
                + Build.VERSION.RELEASE, 17, Ui.text(this), true));

        ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        if (am != null) am.getMemoryInfo(mi);
        long ramUsed = mi.totalMem - mi.availMem;
        phone.addView(statRow("RAM", fmtGb(ramUsed) + " / " + fmtGb(mi.totalMem),
                mi.totalMem == 0 ? 0 : (float) ramUsed / mi.totalMem));

        StatFs fs = new StatFs(getFilesDir().getAbsolutePath());
        long total = fs.getTotalBytes(), free = fs.getAvailableBytes();
        phone.addView(statRow("STORAGE", fmtGb(total - free) + " / " + fmtGb(total),
                total == 0 ? 0 : (float) (total - free) / total));

        BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
        int pct = bm == null ? -1 : bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
        boolean charging = bm != null && bm.isCharging();
        phone.addView(statRow("BATTERY", pct < 0 ? "—" : pct + "%" + (charging ? " · Charging" : ""),
                pct < 0 ? 0 : pct / 100f));
        col.addView(phone);

        LinearLayout head = row();
        head.setPadding(0, dp(18), 0, dp(8));
        TextView title = text("My Bots", 20, Ui.text(this), true);
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        head.addView(primaryBtn("+ New Bot", v -> showCreateBot()));
        col.addView(head);

        List<BotStore.Bot> bots = BotStore.list(this);
        if (bots.isEmpty()) {
            col.addView(emptyCard("No bots yet. Create one from a template or import a .py / .js / .ts / .zip file. "
                    + "It will run locally on this phone."));
        } else {
            for (BotStore.Bot b : bots) col.addView(botCard(b));
        }

        LinearLayout logHead = row();
        logHead.setPadding(0, dp(18), 0, dp(8));
        logHead.addView(text("Live Logs", 20, Ui.text(this), true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        logHead.addView(ghostBtn("Open Logs", v -> showTab(TAB_LOGS)));
        col.addView(logHead);
        col.addView(logBox(LogStore.snapshot(null), 6));

        return scrollOf(col);
    }

    private View statRow(String label, String value, float fraction) {
        LinearLayout wrap = column();
        wrap.setPadding(0, dp(10), 0, 0);
        LinearLayout r = row();
        r.addView(text(label, 12, Ui.muted(this), true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        r.addView(text(value, 13, Ui.text(this), false));
        wrap.addView(r);
        FrameLayout bar = new FrameLayout(this);
        bar.setBackground(Ui.round(this, Ui.border(this), 4));
        View fill = new View(this);
        fill.setBackground(Ui.round(this, Ui.accent(), 4));
        bar.addView(fill, new FrameLayout.LayoutParams(
                Math.max(dp(8), (int) ((getResources().getDisplayMetrics().widthPixels - dp(64)) * Math.min(1f, Math.max(0f, fraction)))), dp(7)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(7));
        lp.topMargin = dp(5);
        wrap.addView(bar, lp);
        return wrap;
    }

    private String fmtGb(long bytes) {
        return String.format(Locale.US, "%.1f GB", bytes / 1073741824.0);
    }

    // ------------------------------------------------------------------ bots

    private View botsScreen() {
        LinearLayout col = column();
        LinearLayout head = row();
        head.addView(text("My Bots", 22, Ui.text(this), true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        head.addView(primaryBtn("+ New Bot", v -> showCreateBot()));
        col.addView(head);
        col.addView(pad(text("Bots run locally using this phone's CPU, RAM and storage. "
                + "Python 3.13, Node.js 18 and TypeScript run locally. PHP/Go runtime modules are coming.",
                13, Ui.muted(this), false), 0, 6, 0, 12));

        LinearLayout actions = row();
        actions.addView(ghostBtn("Import .py/.js/.ts/.zip", v -> importBot()), weightLp());
        actions.addView(spacer(8));
        actions.addView(ghostBtn("Stop All", v -> {
            BotEngine.stopAll(this);
            toast("Stop requested for all bots");
            showTab(TAB_BOTS);
        }), weightLp());
        col.addView(actions);

        List<BotStore.Bot> bots = BotStore.list(this);
        if (bots.isEmpty()) {
            col.addView(emptyCard("No bots yet."));
        } else {
            for (BotStore.Bot b : bots) col.addView(botCard(b));
        }
        return scrollOf(col);
    }

    private View botCard(BotStore.Bot b) {
        boolean running = BotEngine.isRunning(b.id);
        LinearLayout card = card();
        LinearLayout r = row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        Ui.BotAvatarView avatar = new Ui.BotAvatarView(this, b.platform, running);
        r.addView(avatar, new LinearLayout.LayoutParams(dp(52), dp(52)));

        LinearLayout mid = column();
        mid.setPadding(dp(12), 0, dp(8), 0);
        mid.addView(text(b.name, 16, Ui.text(this), true));
        mid.addView(text(b.platform + " · " + b.languageLabel() + " · " + b.mainFile().getName(), 13, Ui.muted(this), false));
        r.addView(mid, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        LinearLayout right = column();
        right.setGravity(Gravity.END);
        TextView status = text(running ? "RUNNING" : "STOPPED", 12,
                running ? Ui.accent() : Ui.muted(this), true);
        status.setGravity(Gravity.END);
        right.addView(status);
        TextView up = text(BotEngine.uptimeText(b.id), 12, Ui.muted(this), false);
        up.setGravity(Gravity.END);
        right.addView(up);
        r.addView(right);
        card.addView(r);

        LinearLayout btns = row();
        btns.setPadding(0, dp(10), 0, 0);
        if (running) {
            btns.addView(ghostBtn("Stop", v -> { BotEngine.stop(this, b); refreshSoon(); }), weightLp());
            btns.addView(spacer(8));
            btns.addView(ghostBtn("Restart", v -> { BotEngine.restart(this, b); refreshSoon(); }), weightLp());
        } else {
            btns.addView(primaryBtn("Start", v -> { BotEngine.start(this, b); refreshSoon(); }), weightLp());
        }
        btns.addView(spacer(8));
        btns.addView(ghostBtn("Open", v -> openDetail(b.id)), weightLp());
        card.addView(btns);
        card.setOnClickListener(v -> openDetail(b.id));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        card.setLayoutParams(lp);
        return card;
    }

    private void refreshSoon() {
        handler.postDelayed(() -> {
            if (detailBotId != null) openDetail(detailBotId);
            else showTab(tab, true);
        }, 600);
    }

    private void showCreateBot() {
        String[] options = {
                "Telegram Bot (Python)",
                "Discord Webhook Bot (Python)",
                "Echo Bot + SQLite (Python)",
                "Blank Python Bot",
                "Telegram Bot (Node.js)",
                "Discord Webhook Bot (Node.js)",
                "Echo Bot (Node.js)",
                "Blank Node.js Bot",
                "Telegram Bot (TypeScript)",
                "Import .py/.js/.ts/.php/.go/.jar/.zip\u2026"};
        String[] templates = {"telegram", "discord", "echo", "blank",
                "telegram-node", "discord-node", "echo-node", "blank-node", "telegram-ts"};
        new AlertDialog.Builder(this)
                .setTitle("Create Bot")
                .setItems(options, (d, which) -> {
                    if (which == options.length - 1) { importBot(); return; }
                    String template = templates[which];
                    String language = BotStore.templateLanguage(template);
                    String platform = template.startsWith("telegram") ? "Telegram"
                            : template.startsWith("discord") ? "Discord"
                            : "node".equals(language) ? "Node.js"
                            : "typescript".equals(language) ? "TypeScript" : "Python";
                    String defName = template.startsWith("telegram") ? "Telegram Bot"
                            : template.startsWith("discord") ? "Discord Bot"
                            : template.startsWith("echo") ? "Echo Bot" : "My Bot";
                    EditText input = new EditText(this);
                    input.setText(defName);
                    input.setSelectAllOnFocus(true);
                    new AlertDialog.Builder(this)
                            .setTitle("Bot name")
                            .setView(input)
                            .setPositiveButton("Create", (d2, w2) -> {
                                try {
                                    String name = input.getText().toString().trim();
                                    if (name.isEmpty()) name = defName;
                                    BotStore.Bot bot = BotStore.create(this, name, platform,
                                            template, language, BotStore.templateCode(template));
                                    LogStore.add(bot.id, "OK", "Bot created from " + template + " template");
                                    openDetail(bot.id);
                                } catch (Exception e) {
                                    toast("Create failed: " + e.getMessage());
                                }
                            })
                            .setNegativeButton("Cancel", null)
                            .show();
                })
                .show();
    }

    private void importBot() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
"text/x-python", "text/javascript", "application/javascript", "text/plain",
                "application/zip", "application/octet-stream", "application/java-archive"});
        startActivityForResult(i, REQ_IMPORT);
    }

    // ------------------------------------------------------------------ detail

    private void openDetail(String botId) {
        detailBotId = botId;
        buildNav();
        BotStore.Bot b = BotStore.get(this, botId);
        content.removeAllViews();
        if (b == null) {
            detailBotId = null;
            showTab(TAB_BOTS);
            return;
        }
        LinearLayout col = column();
        LinearLayout head = row();
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(ghostBtn("‹ Back", v -> { detailBotId = null; showTab(TAB_BOTS); }));
        head.addView(spacer(10));
        boolean running = BotEngine.isRunning(b.id);
        head.addView(new Ui.BotAvatarView(this, b.platform, running),
                new LinearLayout.LayoutParams(dp(46), dp(46)));
        LinearLayout mid = column();
        mid.setPadding(dp(10), 0, 0, 0);
        mid.addView(text(b.name, 18, Ui.text(this), true));
        mid.addView(text(b.platform + " · " + b.languageLabel() + " · " + (running ? "RUNNING " + BotEngine.uptimeText(b.id) : "STOPPED"),
                13, running ? Ui.accent() : Ui.muted(this), false));
        head.addView(mid, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        col.addView(head);

        LinearLayout controls = row();
        controls.setPadding(0, dp(12), 0, 0);
        if (running) {
            controls.addView(ghostBtn("Stop", v -> { BotEngine.stop(this, b); refreshSoon(); }), weightLp());
            controls.addView(spacer(8));
            controls.addView(ghostBtn("Restart", v -> { BotEngine.restart(this, b); refreshSoon(); }), weightLp());
        } else {
            controls.addView(primaryBtn("Start Bot", v -> { BotEngine.start(this, b); refreshSoon(); }), weightLp());
        }
        controls.addView(spacer(8));
        controls.addView(ghostBtn("Logs", v -> {
            logsBotFilter = b.id;
            detailBotId = null;
            showTab(TAB_LOGS);
        }), weightLp());
        col.addView(controls);

        String[] tabs = {"Overview", "Code", "Env", "Files"};
        LinearLayout tabRow = row();
        tabRow.setPadding(0, dp(14), 0, dp(4));
        for (int i = 0; i < tabs.length; i++) {
            final int t = i;
            Button btn = detailTab == t
                    ? primaryBtn(tabs[t], v -> { detailTab = t; openDetail(b.id); })
                    : ghostBtn(tabs[t], v -> { detailTab = t; openDetail(b.id); });
            tabRow.addView(btn, weightLp());
            if (i < tabs.length - 1) tabRow.addView(spacer(6));
        }
        col.addView(tabRow);

        if (detailTab == 1) col.addView(codeEditor(b));
        else if (detailTab == 2) col.addView(envEditor(b));
        else if (detailTab == 3) col.addView(filesList(b));
        else col.addView(overview(b));

        content.addView(scrollOf(col));
    }

    private View overview(BotStore.Bot b) {
        LinearLayout col = column();
        LinearLayout info = card();
        info.addView(text("OVERVIEW", 12, Ui.accent(), true));
        info.addView(infoLine("Platform", b.platform));
        info.addView(infoLine("Language", b.languageLabel()));
        info.addView(infoLine("Runtime", "python".equals(b.language) ? "Python 3.13 (local, stdlib)"
                : "node".equals(b.language) ? "Node.js 18 (local, stdlib)"
                : "typescript".equals(b.language) ? "TypeScript via Sucrase on Node.js 18"
                : "java".equals(b.language) ? "Java dex jar (classes.dex)"
                : b.languageLabel() + " runtime module coming"));
        info.addView(infoLine("Folder", "bots/" + b.id));
        info.addView(infoLine("Database", "data.db · " + BotStore.humanSize(b.dbFile().length())));
        info.addView(infoLine("Status", BotEngine.isRunning(b.id)
                ? "Running · uptime " + BotEngine.uptimeText(b.id) : "Stopped"));
        String err = BotEngine.state(b.id).lastError;
        if (err != null && !err.isEmpty()) {
            info.addView(pad(text("Last error:\n" + LogStore.mask(err), 12, 0xFFF87171, false), 0, 8, 0, 0));
        }
        col.addView(info);

        col.addView(pad(text("Recent Logs", 16, Ui.text(this), true), 0, 16, 0, 8));
        col.addView(logBox(LogStore.snapshot(b.id), 8));

        LinearLayout actions = row();
        actions.setPadding(0, dp(16), 0, 0);
        actions.addView(ghostBtn("Duplicate", v -> {
            try {
                BotStore.Bot copy = BotStore.duplicate(this, b);
                toast("Duplicated as " + copy.name);
                openDetail(copy.id);
            } catch (Exception e) { toast("Duplicate failed: " + e.getMessage()); }
        }), weightLp());
        actions.addView(spacer(8));
        actions.addView(ghostBtn("Export .zip", v -> {
            pendingExportBot = b;
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/zip");
            i.putExtra(Intent.EXTRA_TITLE, b.name.replaceAll("[^A-Za-z0-9_-]", "_") + ".zip");
            startActivityForResult(i, REQ_EXPORT_ZIP);
        }), weightLp());
        col.addView(actions);

        Button delete = ghostBtn("Delete Bot", v -> new AlertDialog.Builder(this)
                .setTitle("Delete " + b.name + "?")
                .setMessage("Code, env secrets, database and logs of this bot will be deleted from this phone.")
                .setPositiveButton("Delete", (d, w) -> {
                    BotEngine.stop(this, b);
                    BotStore.delete(b);
                    detailBotId = null;
                    toast("Bot deleted");
                    showTab(TAB_BOTS);
                })
                .setNegativeButton("Cancel", null)
                .show());
        delete.setTextColor(0xFFF87171);
        LinearLayout delWrap = column();
        delWrap.setPadding(0, dp(10), 0, 0);
        delWrap.addView(delete);
        col.addView(delWrap);
        return col;
    }

    private View infoLine(String k, String v) {
        LinearLayout r = row();
        r.setPadding(0, dp(7), 0, 0);
        r.addView(text(k, 13, Ui.muted(this), true),
                new LinearLayout.LayoutParams(dp(110), ViewGroup.LayoutParams.WRAP_CONTENT));
        r.addView(text(v, 13, Ui.text(this), false));
        return r;
    }

    private View codeEditor(BotStore.Bot b) {
        LinearLayout col = column();
        col.addView(pad(text(b.mainFile().getName() + " \u2014 edit and save. Restart the bot to apply changes. "
                + ("python".equals(b.language)
                    ? "Use LEAFHOST_STOP / BOT_ENV in code (see templates)."
                    : "Use leafhost.env() / leafhost.shouldStop() in code (see templates)."),
                13, Ui.muted(this), false), 0, 6, 0, 8));
        EditText editor = editorBox();
        try { editor.setText("java".equals(b.language) ? "// Java dex jar bot. Import a new bot.jar to update." : BotStore.readText(b.mainFile())); }
        catch (Exception e) { editor.setText("// could not read code: " + e.getMessage()); }
        col.addView(editor, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(420)));
        LinearLayout btns = row();
        btns.setPadding(0, dp(10), 0, 0);
        btns.addView(primaryBtn("Save Code", v -> {
            try {
                BotStore.writeText(b.mainFile(), editor.getText().toString());
                LogStore.add(b.id, "OK", b.mainFile().getName() + " saved");
                toast("Code saved");
            } catch (Exception e) { toast("Save failed: " + e.getMessage()); }
        }), weightLp());
        btns.addView(spacer(8));
        btns.addView(ghostBtn("Save + Restart", v -> {
            try {
                BotStore.writeText(b.mainFile(), editor.getText().toString());
                BotEngine.restart(this, b);
                toast("Saved, restarting");
                refreshSoon();
            } catch (Exception e) { toast("Save failed: " + e.getMessage()); }
        }), weightLp());
        col.addView(btns);
        return col;
    }

    private View envEditor(BotStore.Bot b) {
        LinearLayout col = column();
        col.addView(pad(text("Environment variables, KEY=VALUE per line. Stored app-private on "
                + "this phone only, masked in logs, never uploaded by LeafHost.",
                13, Ui.muted(this), false), 0, 6, 0, 8));
        EditText editor = editorBox();
        try { editor.setText(BotStore.readText(new File(b.dir, "env.properties"))); }
        catch (Exception e) { editor.setText(""); }
        col.addView(editor, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(260)));
        LinearLayout btns = row();
        btns.setPadding(0, dp(10), 0, 0);
        btns.addView(primaryBtn("Save Env", v -> {
            try {
                BotStore.writeText(new File(b.dir, "env.properties"), editor.getText().toString());
                LogStore.add(b.id, "OK", "Environment saved (values hidden)");
                toast("Env saved. Restart bot to apply.");
            } catch (Exception e) { toast("Save failed: " + e.getMessage()); }
        }), weightLp());
        col.addView(btns);
        return col;
    }

    private View filesList(BotStore.Bot b) {
        LinearLayout col = column();
        LinearLayout card = card();
        card.addView(text("FILES", 12, Ui.accent(), true));
        List<File> files = new ArrayList<>();
        collectFiles(b.dir, files);
        if (files.isEmpty()) card.addView(text("No files.", 13, Ui.muted(this), false));
        for (File f : files) {
            String rel = b.dir.toURI().relativize(f.toURI()).getPath();
            card.addView(infoLine(rel, BotStore.humanSize(f.length())));
        }
        col.addView(card);
        col.addView(pad(text("Import a .zip to add more files. Export .zip from Overview to back up this bot.",
                13, Ui.muted(this), false), 0, 10, 0, 0));
        return col;
    }

    private void collectFiles(File dir, List<File> out) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isDirectory()) collectFiles(k, out);
            else out.add(k);
        }
    }

    private EditText editorBox() {
        EditText e = new EditText(this);
        e.setTypeface(Typeface.MONOSPACE);
        e.setTextSize(13);
        e.setTextColor(Ui.dark(this) ? 0xFFE5E7EB : 0xFF12211A);
        e.setBackground(Ui.round(this, Ui.dark(this) ? 0xFF050A08 : 0xFFFFFFFF, 14));
        e.setPadding(dp(14), dp(12), dp(14), dp(12));
        e.setGravity(Gravity.TOP | Gravity.START);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        e.setHorizontallyScrolling(true);
        return e;
    }

    // ------------------------------------------------------------------ logs

    private TextView logsView;
    private ScrollView logsScroll;

    private View logsScreen() {
        LinearLayout col = column();
        col.setPadding(dp(16), dp(8), dp(16), dp(16));
        col.addView(text("Live Logs", 22, Ui.text(this), true));

        LinearLayout filters = row();
        filters.setPadding(0, dp(10), 0, 0);
        filters.addView(logsBotFilter == null
                ? primaryBtn("All Bots", v -> { logsBotFilter = null; showTab(TAB_LOGS); })
                : ghostBtn("All Bots", v -> { logsBotFilter = null; showTab(TAB_LOGS); }), weightLp());
        for (BotStore.Bot b : BotStore.list(this)) {
            filters.addView(spacer(6));
            boolean sel = b.id.equals(logsBotFilter);
            Button btn = sel
                    ? primaryBtn(shortName(b.name), v -> { logsBotFilter = b.id; showTab(TAB_LOGS); })
                    : ghostBtn(shortName(b.name), v -> { logsBotFilter = b.id; showTab(TAB_LOGS); });
            filters.addView(btn, weightLp());
        }
        col.addView(filters);

        EditText search = new EditText(this);
        search.setHint("Search logs…");
        search.setText(logsSearch);
        search.setTextColor(Ui.text(this));
        search.setHintTextColor(Ui.muted(this));
        search.setBackground(Ui.cardBg(this));
        search.setPadding(dp(14), dp(10), dp(14), dp(10));
        search.setSingleLine(true);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                logsSearch = s.toString();
                renderLogs(false);
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(10);
        col.addView(search, slp);

        LinearLayout toggles = row();
        toggles.setPadding(0, dp(10), 0, 0);
        toggles.addView(ghostBtn(logsAutoScroll ? "● Auto-scroll" : "○ Auto-scroll", v -> {
            logsAutoScroll = !logsAutoScroll;
            showTab(TAB_LOGS);
        }), weightLp());
        toggles.addView(spacer(6));
        toggles.addView(ghostBtn(logsPaused ? "Resume" : "Pause", v -> {
            logsPaused = !logsPaused;
            showTab(TAB_LOGS);
        }), weightLp());
        toggles.addView(spacer(6));
        toggles.addView(ghostBtn("Copy", v -> copyText(logsPlainText())), weightLp());
        toggles.addView(spacer(6));
        toggles.addView(ghostBtn("Share", v -> shareText("LeafHost logs", logsPlainText())), weightLp());
        toggles.addView(spacer(6));
        toggles.addView(ghostBtn("Clear", v -> {
            LogStore.clear(logsBotFilter);
            renderLogs(true);
        }), weightLp());
        col.addView(toggles);

        logsScroll = new ScrollView(this);
        logsScroll.setBackground(Ui.round(this, Ui.logBg(), 16));
        logsView = new TextView(this);
        logsView.setTypeface(Typeface.MONOSPACE);
        logsView.setTextSize(12);
        logsView.setPadding(dp(14), dp(12), dp(14), dp(12));
        logsView.setTextColor(0xFFE5E7EB);
        logsScroll.addView(logsView);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1);
        llp.topMargin = dp(10);
        col.addView(logsScroll, llp);
        renderLogs(true);
        return col;
    }

    private String shortName(String name) {
        return name.length() > 12 ? name.substring(0, 12) + "…" : name;
    }

    private List<LogStore.Entry> filteredLogs() {
        List<LogStore.Entry> all = LogStore.snapshot(logsBotFilter);
        if (logsSearch == null || logsSearch.trim().isEmpty()) return all;
        String q = logsSearch.toLowerCase(Locale.US);
        List<LogStore.Entry> out = new ArrayList<>();
        for (LogStore.Entry e : all) {
            if ((e.level + " " + e.message).toLowerCase(Locale.US).contains(q)) out.add(e);
        }
        return out;
    }

    private void renderLogs(boolean force) {
        if (logsView == null) return;
        List<LogStore.Entry> entries = filteredLogs();
        logsView.setText(coloredLogs(entries, 500));
        if (logsAutoScroll && logsScroll != null) {
            logsScroll.post(() -> logsScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private String logsPlainText() {
        StringBuilder sb = new StringBuilder();
        for (LogStore.Entry e : filteredLogs()) {
            sb.append(e.timeText()).append(' ').append(e.level).append(' ')
                    .append(e.message).append('\n');
        }
        return sb.toString();
    }

    private View logBox(List<LogStore.Entry> entries, int maxLines) {
        TextView tv = new TextView(this);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(12);
        tv.setPadding(dp(14), dp(12), dp(14), dp(12));
        tv.setBackground(Ui.round(this, Ui.logBg(), 16));
        tv.setTextColor(0xFFE5E7EB);
        tv.setText(entries.isEmpty()
                ? "No logs yet. Start a bot to see live output here."
                : coloredLogs(entries, maxLines));
        return tv;
    }

    private CharSequence coloredLogs(List<LogStore.Entry> entries, int maxLines) {
        int from = Math.max(0, entries.size() - maxLines);
        SpannableStringBuilder sb = new SpannableStringBuilder();
        for (int i = from; i < entries.size(); i++) {
            LogStore.Entry e = entries.get(i);
            int start = sb.length();
            sb.append(e.timeText()).append("  ");
            sb.setSpan(new ForegroundColorSpan(0xFF6B7280), start, sb.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            start = sb.length();
            sb.append(e.level).append("  ");
            sb.setSpan(new ForegroundColorSpan(LogStore.levelColor(e.level)), start, sb.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append(e.message);
            if (i < entries.size() - 1) sb.append('\n');
        }
        return sb;
    }

    // ------------------------------------------------------------------ database

    private View databaseScreen() {
        LinearLayout col = column();
        col.addView(text("Database", 22, Ui.text(this), true));
        col.addView(pad(text("Each bot has its own local SQLite database (data.db) on this phone.",
                13, Ui.muted(this), false), 0, 6, 0, 12));

        List<BotStore.Bot> bots = BotStore.list(this);
        if (bots.isEmpty()) {
            col.addView(emptyCard("Create a bot first, then its database will appear here."));
            return scrollOf(col);
        }
        if (dbBotId == null || BotStore.get(this, dbBotId) == null) dbBotId = bots.get(0).id;

        LinearLayout pick = row();
        for (BotStore.Bot b : bots) {
            boolean sel = b.id.equals(dbBotId);
            Button btn = sel
                    ? primaryBtn(shortName(b.name), v -> { dbBotId = b.id; showTab(TAB_DB); })
                    : ghostBtn(shortName(b.name), v -> { dbBotId = b.id; showTab(TAB_DB); });
            pick.addView(btn, weightLp());
            pick.addView(spacer(6));
        }
        col.addView(pick);

        BotStore.Bot bot = BotStore.get(this, dbBotId);
        BotStore.ensureDb(bot.dir);

        LinearLayout tables = card();
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(12);
        tables.setLayoutParams(tlp);
        tables.addView(text("TABLES · data.db · " + BotStore.humanSize(bot.dbFile().length()),
                12, Ui.accent(), true));
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(bot.dbFile().getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READONLY);
            Cursor c = db.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name",
                    null);
            boolean any = false;
            while (c.moveToNext()) {
                any = true;
                String table = c.getString(0);
                long count = -1;
                try {
                    Cursor cc = db.rawQuery("SELECT COUNT(*) FROM \"" + table.replace("\"", "") + "\"", null);
                    if (cc.moveToFirst()) count = cc.getLong(0);
                    cc.close();
                } catch (Exception ignored) {}
                tables.addView(infoLine(table, count < 0 ? "?" : count + " rows"));
            }
            c.close();
            if (!any) tables.addView(text("No tables yet.", 13, Ui.muted(this), false));
        } catch (Exception e) {
            tables.addView(text("Could not open database: " + e.getMessage(), 13, 0xFFF87171, false));
        } finally {
            if (db != null) db.close();
        }
        col.addView(tables);

        col.addView(pad(text("Query Console (read-only SELECT)", 16, Ui.text(this), true), 0, 18, 0, 8));
        EditText query = editorBox();
        query.setText("SELECT * FROM leafhost_meta LIMIT 20;");
        col.addView(query, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(90)));
        TextView result = new TextView(this);
        result.setTypeface(Typeface.MONOSPACE);
        result.setTextSize(12);
        result.setTextColor(0xFFE5E7EB);
        result.setBackground(Ui.round(this, Ui.logBg(), 14));
        result.setPadding(dp(14), dp(12), dp(14), dp(12));
        result.setText("Results will appear here.");
        LinearLayout btns = row();
        btns.setPadding(0, dp(10), 0, 0);
        btns.addView(primaryBtn("Run SELECT", v -> result.setText(runSelect(bot, query.getText().toString()))),
                weightLp());
        btns.addView(spacer(8));
        btns.addView(ghostBtn("Export .db", v -> {
            pendingExportDbBot = bot;
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/octet-stream");
            i.putExtra(Intent.EXTRA_TITLE, bot.name.replaceAll("[^A-Za-z0-9_-]", "_") + ".db");
            startActivityForResult(i, REQ_EXPORT_DB);
        }), weightLp());
        col.addView(btns);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(10);
        col.addView(result, rlp);
        return scrollOf(col);
    }

    private String runSelect(BotStore.Bot bot, String sql) {
        String q = sql == null ? "" : sql.trim();
        String lower = q.toLowerCase(Locale.US);
        if (!lower.startsWith("select") && !lower.startsWith("pragma")) {
            return "Read-only: only SELECT / PRAGMA queries are allowed here.";
        }
        if (lower.contains(";") && lower.indexOf(';') < lower.length() - 1) {
            return "Read-only: one query at a time.";
        }
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(bot.dbFile().getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READONLY);
            Cursor c = db.rawQuery(q, null);
            StringBuilder sb = new StringBuilder();
            String[] cols = c.getColumnNames();
            sb.append(String.join(" | ", cols)).append('\n');
            int rows = 0;
            while (c.moveToNext() && rows < 200) {
                for (int i = 0; i < cols.length; i++) {
                    if (i > 0) sb.append(" | ");
                    sb.append(c.isNull(i) ? "NULL" : c.getString(i));
                }
                sb.append('\n');
                rows++;
            }
            c.close();
            sb.append("(").append(rows).append(" rows)");
            LogStore.add(bot.id, "DB", "SELECT query ran, " + rows + " rows");
            return sb.toString();
        } catch (Exception e) {
            return "Query error: " + e.getMessage();
        } finally {
            if (db != null) db.close();
        }
    }

    // ------------------------------------------------------------------ settings

    private View settingsScreen() {
        LinearLayout col = column();
        col.addView(text("Settings", 22, Ui.text(this), true));

        LinearLayout card = card();
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(12);
        card.setLayoutParams(clp);
        card.addView(settingSwitch("Dark theme", "Same layout, dark emerald", "dark", true,
                v -> recreate()));
        card.addView(settingSwitch("Auto-restart crashed bots", "Backoff restart, max 5 tries",
                "auto_restart", true, null));
        card.addView(settingSwitch("Keep awake while running", "Wake lock, uses more battery",
                "keep_awake", false, null));
        card.addView(settingSwitch("Auto-start after reboot", "Restart bots that were running",
                "auto_start_boot", false, null));
        col.addView(card);

        LinearLayout actions = column();
        actions.setPadding(0, dp(14), 0, 0);
        actions.addView(ghostBtn("Battery Optimization Exemption", v -> {
            try {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                    toast("Already exempted");
                    return;
                }
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) {
                try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
                catch (Exception ignored) { toast("Open Settings > Battery manually"); }
            }
        }));
        actions.addView(spacerH(8));
        actions.addView(ghostBtn("Check for Updates", v -> checkUpdates()));
        actions.addView(spacerH(8));
        actions.addView(ghostBtn("Force Restart Node Engine", v -> {
            BotEngine.forceRestartNode(this);
            toast("Node engine restarting");
        }));
        actions.addView(spacerH(8));
        actions.addView(ghostBtn("Force Restart Python Engine", v -> new AlertDialog.Builder(this)
                .setTitle("Force Restart Engine?")
                .setMessage("LeafHost will restart its process. Running bots will stop. "
                        + "Use this only if a bot ignores Stop.")
                .setPositiveButton("Restart", (d, w) -> {
                    Intent i = new Intent(this, MainActivity.class);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                    startActivity(i);
                    Runtime.getRuntime().exit(0);
                })
                .setNegativeButton("Cancel", null)
                .show()));
        col.addView(actions);

        LinearLayout about = card();
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.topMargin = dp(16);
        about.setLayoutParams(alp);
        about.addView(text("ABOUT", 12, Ui.accent(), true));
        about.addView(pad(text("LeafHost V0.2.0", 17, Ui.text(this), true), 0, 6, 0, 0));
        about.addView(text("Local bot hosting on your phone.\nPowered by J4K iTeach, Inc.",
                13, Ui.muted(this), false));
        about.addView(pad(text("Runtimes: Python 3.13, Node.js 18, TypeScript (Sucrase). "
                + "Java dex jars run; PHP/Go runtime modules are coming. Local SQLite, live logs. "
                + "No account, no telemetry: bots, code, secrets and databases stay on this phone.",
                13, Ui.muted(this), false), 0, 8, 0, 0));
        col.addView(about);

        LinearLayout legal = column();
        legal.setPadding(0, dp(14), 0, 0);
        legal.addView(ghostBtn("Privacy Policy", v -> showTextDialog("Privacy Policy", PRIVACY_TEXT)));
        legal.addView(spacerH(8));
        legal.addView(ghostBtn("Terms of Use", v -> showTextDialog("Terms of Use", TERMS_TEXT)));
        legal.addView(spacerH(8));
        legal.addView(ghostBtn("Acceptable Use", v -> showAcceptableUse(false)));
        col.addView(legal);
        return scrollOf(col);
    }

    private View settingSwitch(String title, String sub, String key, boolean def,
                               View.OnClickListener after) {
        LinearLayout r = row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(8), 0, dp(8));
        LinearLayout mid = column();
        mid.addView(text(title, 15, Ui.text(this), true));
        mid.addView(text(sub, 12, Ui.muted(this), false));
        r.addView(mid, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Switch sw = new Switch(this);
        sw.setChecked(Ui.prefs(this).getBoolean(key, def));
        sw.setOnCheckedChangeListener((btn, checked) -> {
            Ui.prefs(this).edit().putBoolean(key, checked).apply();
            if (after != null) after.onClick(btn);
        });
        r.addView(sw);
        return r;
    }

    private void checkUpdates() {
        toast("Checking for updates…");
        new Thread(() -> {
            try {
                URL url = new URL("https://api.github.com/repos/J4K-iTeach/LeafHost/releases/latest");
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(10000);
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", "LeafHost/0.2.0");
                int code = conn.getResponseCode();
                if (code == 404) {
                    runOnUiThread(() -> toast("No public release yet. You are on V0.2.0."));
                    return;
                }
                BufferedReader br = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();
                JSONObject j = new JSONObject(sb.toString());
                String tag = j.optString("tag_name", "");
                String html = j.optString("html_url",
                        "https://github.com/J4K-iTeach/LeafHost/releases");
                runOnUiThread(() -> new AlertDialog.Builder(this)
                        .setTitle("LeafHost Update")
                        .setMessage("Latest release: " + tag + "\nInstalled: V0.2.0")
                        .setPositiveButton("Open release", (d, w) ->
                                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(html))))
                        .setNegativeButton("Later", null)
                        .show());
            } catch (Exception e) {
                runOnUiThread(() -> toast("Update check failed: " + e.getMessage()));
            }
        }, "leafhost-update").start();
    }

    private void showAcceptableUse(boolean firstRun) {
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("Acceptable Use")
                .setMessage(ACCEPTABLE_TEXT)
                .setCancelable(!firstRun);
        if (firstRun) {
            b.setPositiveButton("I Accept", (d, w) ->
                    Ui.prefs(this).edit().putBoolean("acceptable_use_accepted", true).apply());
            b.setNegativeButton("Decline", (d, w) -> finish());
        } else {
            b.setPositiveButton("Close", null);
        }
        b.show();
    }

    private void showTextDialog(String title, String body) {
        TextView tv = new TextView(this);
        tv.setText(body);
        tv.setTextSize(14);
        tv.setPadding(dp(20), dp(16), dp(20), dp(16));
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this).setTitle(title).setView(sv)
                .setPositiveButton("Close", null).show();
    }

    private static final String ACCEPTABLE_TEXT =
            "LeafHost runs your bots locally on your phone. You are responsible for your bots.\n\n"
            + "Not allowed on LeafHost:\n"
            + "• Illegal services or content\n"
            + "• Scams, phishing, or stolen accounts/tokens\n"
            + "• Spam, mass unsolicited messages, or platform abuse\n"
            + "• Malware or code that harms other people or devices\n"
            + "• Copyright abuse\n\n"
            + "Keep your bot tokens secret. Never share them in code, logs, or screenshots.\n\n"
            + "Moderation note: LeafHost has no account and sends no telemetry. "
            + "If a future version adds optional accounts or safety review, exactly what "
            + "metadata is shared will be disclosed in the Privacy Policy first, and bot "
            + "tokens, private chats, and secret code will never be collected silently.";

    private static final String PRIVACY_TEXT =
            "LeafHost Privacy Policy\n\n"
            + "LeafHost runs bots locally on your phone. There is no LeafHost account, "
            + "no cloud hosting, and no telemetry: your bot code, environment secrets, local "
            + "databases, and logs stay in app-private storage on your device.\n\n"
            + "Network traffic goes only where your bots send it (for example Telegram or "
            + "Discord APIs you configure) plus the optional update check to GitHub when you "
            + "tap Check for Updates.\n\n"
            + "Tokens are masked in logs. Exporting a bot .zip includes its env file, so only "
            + "share exports with people you trust.\n\n"
            + "If a future version adds optional accounts or safety-review metadata, this "
            + "policy will be updated and disclosed before any data is shared. Bot tokens, "
            + "passwords, private chats, contacts, and location will never be collected silently.\n\n"
            + "Powered by J4K iTeach, Inc.";

    private static final String TERMS_TEXT =
            "LeafHost Terms of Use\n\n"
            + "LeafHost is local hosting software: bots run on your phone using your CPU, RAM, "
            + "storage, battery, and internet. Bots stop when the phone is off, out of battery, "
            + "offline, or when Android stops the app. LeafHost does not guarantee 24/7 uptime.\n\n"
            + "You are responsible for your bots and for following the Acceptable Use rules and "
            + "the terms of Telegram, Discord, and any other platform your bots use.\n\n"
            + "LeafHost is provided as-is, without warranty. Back up your bots with Export .zip.\n\n"
            + "Powered by J4K iTeach, Inc.";

    // ------------------------------------------------------------------ results

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        try {
            if (requestCode == REQ_IMPORT) {
                String name = queryDisplayName(uri);
                InputStream in = getContentResolver().openInputStream(uri);
                if (in == null) throw new Exception("Could not open file");
                BotStore.Bot bot = BotStore.importBot(this, name, in);
                in.close();
                LogStore.add(bot.id, "OK", "Bot imported: " + bot.name);
                toast("Imported " + bot.name);
                openDetail(bot.id);
            } else if (requestCode == REQ_EXPORT_ZIP && pendingExportBot != null) {
                OutputStream out = getContentResolver().openOutputStream(uri);
                if (out == null) throw new Exception("Could not open destination");
                BotStore.exportZip(pendingExportBot, out);
                out.close();
                toast("Bot exported. Warning: zip includes env secrets.");
            } else if (requestCode == REQ_EXPORT_DB && pendingExportDbBot != null) {
                OutputStream out = getContentResolver().openOutputStream(uri);
                if (out == null) throw new Exception("Could not open destination");
                InputStream in = new FileInputStream(pendingExportDbBot.dbFile());
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                in.close();
                out.close();
                toast("Database exported");
            }
        } catch (Exception e) {
            toast("Failed: " + e.getMessage());
            LogStore.add("leafhost", "ERROR", "File operation failed: " + e.getMessage());
        }
    }

    private String queryDisplayName(Uri uri) {
        String name = "Imported Bot";
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (idx >= 0 && c.getString(idx) != null) name = c.getString(idx);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return name;
    }

    // ------------------------------------------------------------------ helpers

    private int dp(float v) { return Ui.dp(this, v); }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    private LinearLayout card() {
        LinearLayout l = column();
        l.setBackground(Ui.cardBg(this));
        l.setPadding(dp(16), dp(14), dp(16), dp(14));
        return l;
    }

    private View emptyCard(String msg) {
        LinearLayout c = card();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        c.setLayoutParams(lp);
        c.addView(text(msg, 14, Ui.muted(this), false));
        return c;
    }

    private Button primaryBtn(String label, View.OnClickListener click) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(13);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(Ui.onAccent());
        b.setBackground(Ui.round(this, Ui.accent(), 20));
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        b.setAllCaps(false);
        b.setOnClickListener(click);
        return b;
    }

    private Button ghostBtn(String label, View.OnClickListener click) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(13);
        b.setTextColor(Ui.text(this));
        android.graphics.drawable.GradientDrawable g = Ui.round(this, Ui.card(this), 20);
        g.setStroke(Math.max(1, dp(1)), Ui.border(this));
        b.setBackground(g);
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        b.setAllCaps(false);
        b.setOnClickListener(click);
        return b;
    }

    private LinearLayout.LayoutParams weightLp() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
    }

    private View spacer(int widthDp) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(widthDp), 1));
        return v;
    }

    private View spacerH(int heightDp) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(heightDp)));
        return v;
    }

    private View pad(View v, int l, int t, int r, int b) {
        LinearLayout wrap = column();
        wrap.setPadding(dp(l), dp(t), dp(r), dp(b));
        wrap.addView(v);
        return wrap;
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private void copyText(String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("LeafHost logs", text));
            toast("Logs copied (tokens masked)");
        }
    }

    private void shareText(String title, String text) {
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_SUBJECT, title);
        i.putExtra(Intent.EXTRA_TEXT, text);
        startActivity(Intent.createChooser(i, title));
    }
}
