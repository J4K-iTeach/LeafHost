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
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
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
 * LeafHost V0.3.3 - local bot hosting on this phone (public user app;
 * Owner/Moderator moderation lives in a separate private LeafHost Admin app).
 * Programmatic native Views, compact dark-emerald UI matching the preview:
 * Home / Bots / Logs / Database / Settings, real bot avatars, live logs.
 */
public class MainActivity extends Activity {

    private static final int TAB_HOME = 0, TAB_BOTS = 1, TAB_LOGS = 2, TAB_DB = 3, TAB_SETTINGS = 4;
    private static final int REQ_IMPORT = 41, REQ_EXPORT_ZIP = 42, REQ_EXPORT_DB = 43, REQ_NOTIF = 44, REQ_BACKUP_TREE = 45;

    private int tab = TAB_HOME;
    private String detailBotId = null;
    private int detailTab = 0; // 0 overview, 1 code, 2 env, 3 files, 4 packages (python)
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
    private String overlay = null; // permissions / activity
    private String botSearch = "";
    private int botSort = 0; // 0 created, 1 name, 2 running first, 3 size

    // ------------------------------------------------------------------ life

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        BotEngine.init(this);
        Identity.leafHostId(this);
        // User-side relay sync (register/activity/bots/status/review upload).
        // Offline no-op until Identity.RELAY_URL is set; refresh the UI if
        // the relay status changed our ban state while we were away.
        final String statusBefore = Identity.state(this) + "|" + Identity.statusReason(this);
        RelayClient.syncNow(this, () -> runOnUiThread(() -> {
            boolean statusChanged = !statusBefore.equals(
                    Identity.state(this) + "|" + Identity.statusReason(this));
            if (!statusChanged) return;
            if (Identity.isBanned(this) && tab != TAB_SETTINGS) {
                detailBotId = null;
                overlay = null;
                showTab(tab);
            } else if (overlay == null && detailBotId == null) {
                showTab(tab, true);
            }
        }));
        buildShell();
        showTab(TAB_HOME);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }
        if (!Ui.prefs(this).getBoolean("acceptable_use_accepted", false)) {
            showAcceptableUse(true);
        } else if (!Ui.prefs(this).getBoolean("permissions_onboarded", false)) {
            showOverlay("permissions");
        } else {
            maybeOfferRestore();
        }
        ticker = new Runnable() {
            @Override public void run() {
                refreshLivePill();
                int running = BotEngine.runningCount();
                if (detailBotId == null && (tab == TAB_HOME || tab == TAB_BOTS)
                        && running != lastRunningCount) {
                    lastRunningCount = running;
                    if (overlay == null) showTab(tab, true);
                } else if (detailBotId == null && overlay == null && tab == TAB_LOGS && !logsPaused) {
                    renderLogs(false);
                }
                BotEngine.checkScheduledRestarts(MainActivity.this);
            handler.postDelayed(this, 2000);
            }
        };
        handler.postDelayed(ticker, 2000);
    }

    @Override protected void onResume() {
        super.onResume();
        if ("permissions".equals(overlay)) showOverlay("permissions");
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (overlay != null) {
            overlay = null;
            showTab(TAB_SETTINGS);
        } else if (detailBotId != null) {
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

        View navDivider = new View(this);
        navDivider.setBackgroundColor(Ui.border(this));
        root.addView(navDivider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
        navBar = new LinearLayout(this);
        navBar.setOrientation(LinearLayout.HORIZONTAL);
        navBar.setBackgroundColor(Ui.navBg(this));
        navBar.setPadding(dp(4), dp(4), dp(4), dp(6));
        root.addView(navBar);
        buildNav();
        setContentView(root);
    }

    private void buildNav() {
        navBar.removeAllViews();
        String[] labels = {"Home", "Bots", "Logs", "Database", "Settings"};
        for (int i = 0; i < labels.length; i++) {
            final int t = i;
            boolean selected = tab == t && detailBotId == null;
            int color = selected ? Ui.accent() : Ui.muted(this);
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            item.setPadding(0, dp(2), 0, dp(2));
            // No colored pill/background: selected is green icon + label only.
            item.addView(new Ui.NavIconView(this, t, color),
                    new LinearLayout.LayoutParams(dp(27), dp(27)));
            TextView label = text(labels[t], 11, color, selected);
            label.setGravity(Gravity.CENTER);
            label.setSingleLine(true);
            item.addView(label);
            item.setOnClickListener(v -> {
                detailBotId = null;
                showTab(t);
            });
            navBar.addView(item, new LinearLayout.LayoutParams(0, dp(56), 1));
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
        overlay = null;
        if (Identity.isBanned(this) && t != TAB_SETTINGS) {
            buildNav();
            refreshLivePill();
            content.removeAllViews();
            content.addView(bannedScreen());
            return;
        }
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

        LinearLayout searchRow = row();
        searchRow.setPadding(0, dp(12), 0, 0);
        EditText search = editorBox();
        search.setHint("Search bots");
        search.setSingleLine(true);
        search.setText(botSearch);
        search.setSelection(botSearch.length());
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence q, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence q, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable q) {
                if (!q.toString().equals(botSearch)) {
                    botSearch = q.toString();
                    handler.postDelayed(() -> { if (tab == TAB_BOTS && detailBotId == null) showTab(TAB_BOTS, true); }, 350);
                }
            }
        });
        searchRow.addView(search, new LinearLayout.LayoutParams(0, dp(48), 1));
        searchRow.addView(spacer(8));
        String[] sortNames = {"Sort: Created", "Sort: Name", "Sort: Running", "Sort: Size"};
        searchRow.addView(chipBtn(sortNames[botSort], false, v -> {
            botSort = (botSort + 1) % sortNames.length;
            showTab(TAB_BOTS, true);
        }), new LinearLayout.LayoutParams(dp(132), dp(48)));
        col.addView(searchRow);

        List<BotStore.Bot> bots = BotStore.list(this);
        String q = botSearch.trim().toLowerCase(Locale.US);
        if (!q.isEmpty()) {
            bots.removeIf(b -> !(b.name + " " + b.platform + " " + b.languageLabel())
                    .toLowerCase(Locale.US).contains(q));
        }
        if (botSort == 1) bots.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
        else if (botSort == 2) bots.sort((a, b) -> Boolean.compare(
                BotEngine.isRunning(b.id), BotEngine.isRunning(a.id)));
        else if (botSort == 3) bots.sort((a, b) -> Long.compare(
                BotStore.dirSize(b.dir), BotStore.dirSize(a.dir)));
        if (bots.isEmpty()) {
            col.addView(emptyCard(q.isEmpty() ? "No bots yet." : "No bots match search."));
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
        mid.addView(text(b.platform + " · " + b.languageLabel() + " · " + b.mainFile().getName()
                + " · " + BotStore.humanSize(BotStore.dirSize(b.dir)), 13, Ui.muted(this), false));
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
        if (Identity.isBanned(this)) { toast("Banned/suspended: cannot create bots"); return; }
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
                                    ActivityLog.record(this, "bot_created", bot.id, bot.name + " (" + language + ")");
                                    BackupManager.scheduleAutoBackup(this);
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

        String[] tabs = {"Overview", "Code", "Env", "Files", "Pkgs"};
        if (detailTab >= tabs.length) detailTab = 0;
        LinearLayout tabRow = row();
        tabRow.setPadding(0, dp(14), 0, dp(4));
        for (int i = 0; i < tabs.length; i++) {
            final int t = i;
            Button btn = chipBtn(tabs[t], detailTab == t,
                    v -> { detailTab = t; openDetail(b.id); });
            tabRow.addView(btn, weightLp(40));
            if (i < tabs.length - 1) tabRow.addView(spacer(6));
        }
        col.addView(tabRow);

        if (detailTab == 1) col.addView(codeEditor(b));
        else if (detailTab == 2) col.addView(envEditor(b));
        else if (detailTab == 3) col.addView(filesList(b));
        else if (detailTab == 4) col.addView(packagesView(b));
        else col.addView(overview(b));

        content.addView(scrollOf(col));
    }

    private View overview(BotStore.Bot b) {
        LinearLayout col = column();
        LinearLayout info = card();
        info.addView(text("OVERVIEW", 12, Ui.accent(), true));
        info.addView(infoLine("Platform", b.platform));
        info.addView(infoLine("Language", b.languageLabel()));
        info.addView(infoLine("Runtime", "python".equals(b.language) ? "Python 3.13 (local, pip in Pkgs tab)"
                : "node".equals(b.language) ? "Node.js 18 (local, stdlib)"
                : "typescript".equals(b.language) ? "TypeScript via Sucrase on Node.js 18"
                : "java".equals(b.language) ? "Java dex jar (classes.dex)"
                : b.languageLabel() + " runtime module coming"));
        info.addView(infoLine("Folder", "bots/" + b.id));
        info.addView(infoLine("Database", "data.db · " + BotStore.humanSize(b.dbFile().length())));
        info.addView(infoLine("Storage", BotStore.humanSize(BotStore.dirSize(b.dir)) + " total"));
        info.addView(infoLine("Status", BotEngine.isRunning(b.id)
                ? "Running · uptime " + BotEngine.uptimeText(b.id) : "Stopped"));
        String err = BotEngine.state(b.id).lastError;
        if (err != null && !err.isEmpty()) {
            info.addView(pad(text("Last error:\n" + LogStore.mask(err), 12, 0xFFF87171, false), 0, 8, 0, 0));
        }
        col.addView(info);

        int sched = Ui.prefs(this).getInt("sched_restart_" + b.id, 0);
        LinearLayout schedRow = row();
        schedRow.setPadding(0, dp(12), 0, 0);
        schedRow.addView(ghostBtn("Scheduled restart: " + (sched == 0 ? "Off" : "every " + sched + "h"), v -> {
            int[] options = {0, 6, 12, 24};
            int cur = Ui.prefs(this).getInt("sched_restart_" + b.id, 0);
            int next = options[0];
            for (int i = 0; i < options.length; i++) {
                if (options[i] == cur) next = options[(i + 1) % options.length];
            }
            Ui.prefs(this).edit().putInt("sched_restart_" + b.id, next).apply();
            toast(next == 0 ? "Scheduled restart off" : "Restart every " + next + "h");
            openDetail(b.id);
        }), weightLp());
        col.addView(schedRow);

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
                    ActivityLog.record(this, "bot_deleted", b.id, b.name);
                    BotStore.delete(b);
                    BackupManager.scheduleAutoBackup(this);
                    detailBotId = null;
                    toast("Bot deleted");
                    showTab(TAB_BOTS);
                })
                .setNegativeButton("Cancel", null)
                .show());
        delete.setTextColor(0xFFF87171);
        LinearLayout delWrap = column();
        delWrap.setPadding(0, dp(10), 0, 0);
        delWrap.addView(delete, fullLp());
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
                ActivityLog.record(this, "file_saved", b.id, b.mainFile().getName());
                BackupManager.scheduleAutoBackup(this);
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
                ActivityLog.record(this, "env_saved", b.id, "values hidden");
                toast("Env saved. Restart bot to apply.");
            } catch (Exception e) { toast("Save failed: " + e.getMessage()); }
        }), weightLp());
        col.addView(btns);
        return col;
    }


    private View pythonPackagesView(BotStore.Bot b) {
        LinearLayout col = column();
        TextView status = text("", 13, Ui.muted(this), false);
        col.addView(pad(text("Install Python packages for this bot (pip). Bundled already: "
                + "requests, httpx, aiohttp, python-telegram-bot, beautifulsoup4, "
                + "python-dotenv, schedule. Runtime install supports pure-Python "
                + "packages from PyPI with SHA-256 verification; native-only packages "
                + "must be bundled into LeafHost at build time. discord.py installs "
                + "without its voice helper; aiogram needs native pydantic-core, so "
                + "it cannot run yet. Pyrogram/Telethon install pure-Python "
                + "(crypto speedups unavailable, slower). Restart the bot after installing.",
                13, Ui.muted(this), false), 0, 6, 0, 10));

        col.addView(text("QUICK INSTALL", 12, Ui.accent(), true));
        String[] quick = {"requests", "python-telegram-bot", "discord.py", "aiohttp",
                "beautifulsoup4", "python-dotenv", "pyrogram", "telethon",
                "schedule", "httpx", "aiogram"};
        LinearLayout chipRow = null;
        for (int i = 0; i < quick.length; i++) {
            if (i % 3 == 0) {
                chipRow = row();
                chipRow.setPadding(0, dp(6), 0, 0);
                col.addView(chipRow);
            }
            final String pkg = quick[i];
            chipRow.addView(chipBtn(pkg, false, v -> runPipInstall(b, pkg, status)), weightLp(40));
            if (i % 3 < 2) chipRow.addView(spacer(6));
        }

        fillChipRow(chipRow, quick.length);
        LinearLayout inputRow = row();
        inputRow.setPadding(0, dp(14), 0, 0);
        EditText input = editorBox();
        input.setHint("package, name==1.2.3, name>=1.0");
        input.setSingleLine(true);
        inputRow.addView(input, new LinearLayout.LayoutParams(0, dp(48), 1));
        inputRow.addView(spacer(8));
        inputRow.addView(primaryBtn("Install", v -> {
            String spec = input.getText().toString().trim();
            if (spec.isEmpty()) { toast("Type a package name first"); return; }
            runPipInstall(b, spec, status);
        }));
        col.addView(inputRow);

        if (new File(b.dir, "requirements.txt").isFile()) {
            LinearLayout reqRow = row();
            reqRow.setPadding(0, dp(10), 0, 0);
            reqRow.addView(primaryBtn("Install requirements.txt", v -> {
                status.setText("Installing requirements.txt...");
                new Thread(() -> {
                    try {
                        int n = PipInstaller.installRequirements(b.dir, pipProgress(b, status));
                        ActivityLog.record(this, "package_installed", b.id, "pip requirements.txt");
                        handler.post(() -> {
                            status.setText("requirements.txt installed (" + n + " lines). Restart bot.");
                            toast("Requirements installed");
                            if (b.id.equals(detailBotId)) openDetail(b.id);
                        });
                    } catch (Exception e) {
                        LogStore.add(b.id, "ERROR", "pip: " + e.getMessage());
                        handler.post(() -> status.setText("Failed: " + e.getMessage()));
                    }
                }, "leafhost-pip").start();
            }), weightLp());
            col.addView(reqRow);
        }

        col.addView(pad(status, 0, 12, 0, 0));

        LinearLayout installedCard = card();
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.topMargin = dp(14);
        installedCard.setLayoutParams(ilp);
        installedCard.addView(text("INSTALLED FOR THIS BOT", 12, Ui.accent(), true));
        java.util.Map<String, String> installed = PipInstaller.installed(b.dir);
        if (installed.isEmpty()) {
            installedCard.addView(pad(text("No runtime packages yet. Bundled packages above work without installing.",
                    13, Ui.muted(this), false), 0, 8, 0, 0));
        }
        for (java.util.Map.Entry<String, String> e : installed.entrySet()) {
            LinearLayout r = row();
            r.setPadding(0, dp(8), 0, 0);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.addView(text(e.getKey() + " " + e.getValue(), 13, Ui.text(this), false),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            final String pkgName = e.getKey();
            r.addView(chipBtn("Uninstall", false, v -> new AlertDialog.Builder(this)
                    .setTitle("Uninstall " + pkgName + "?")
                    .setMessage("Files for " + pkgName + " will be removed from this bot. Restart the bot after.")
                    .setPositiveButton("Uninstall", (d, w) -> {
                        try {
                            PipInstaller.uninstall(b.dir, pkgName);
                            LogStore.add(b.id, "OK", "pip: uninstalled " + pkgName);
                            toast("Uninstalled " + pkgName);
                            openDetail(b.id);
                        } catch (Exception ex) { toast(ex.getMessage()); }
                    })
                    .setNegativeButton("Cancel", null)
                    .show()));
            installedCard.addView(r);
        }
        col.addView(installedCard);
        return col;
    }

    private View packagesView(BotStore.Bot b) {
        if ("python".equals(b.language)) return pythonPackagesView(b);
        if ("node".equals(b.language) || "typescript".equals(b.language)) return npmPackagesView(b);
        if ("java".equals(b.language)) return mavenPackagesView(b);
        LinearLayout col = column();
        col.addView(emptyCard(b.languageLabel() + " runtime module is coming. "
                + ("php".equals(b.language)
                    ? "Composer packages (vendor/) will install here when the PHP runtime lands."
                    : "Go modules (go.mod) will install here when the Go runtime lands.")
                + " Your code and manifest files are saved and backed up; nothing is faked."));
        return col;
    }

    private NpmInstaller.Progress npmProgress(BotStore.Bot b, TextView status) {
        return (level, message) -> {
            LogStore.add(b.id, level, message);
            handler.post(() -> status.setText(message));
        };
    }

    private void runNpmInstall(BotStore.Bot b, String spec, TextView status) {
        status.setText("Installing " + spec + "...");
        new Thread(() -> {
            try {
                NpmInstaller.install(b.dir, spec, npmProgress(b, status));
                ActivityLog.record(this, "package_installed", b.id, "npm " + spec);
                BackupManager.scheduleAutoBackup(this);
                handler.post(() -> {
                    status.setText("Done: " + spec + ". Restart bot to use it.");
                    toast("Installed " + spec);
                    if (b.id.equals(detailBotId)) openDetail(b.id);
                });
            } catch (Exception e) {
                LogStore.add(b.id, "ERROR", String.valueOf(e.getMessage()));
                handler.post(() -> status.setText("Failed: " + e.getMessage()));
            }
        }, "leafhost-npm").start();
    }

    private View npmPackagesView(BotStore.Bot b) {
        LinearLayout col = column();
        TextView status = text("", 13, Ui.muted(this), false);
        col.addView(pad(text("Install npm packages for this bot. Pure-JS packages from "
                + "registry.npmjs.org with integrity verification, dependencies included, "
                + "saved to node_modules and recorded in package.json. Native addon "
                + "packages (.node) cannot build on this phone and will say so clearly. "
                + "Restart the bot after installing.", 13, Ui.muted(this), false), 0, 6, 0, 10));
        col.addView(text("QUICK INSTALL", 12, Ui.accent(), true));
        LinearLayout chipRow = null;
        for (int i = 0; i < NpmInstaller.QUICK.length; i++) {
            if (i % 3 == 0) {
                chipRow = row();
                chipRow.setPadding(0, dp(6), 0, 0);
                col.addView(chipRow);
            }
            final String pkg = NpmInstaller.QUICK[i];
            chipRow.addView(chipBtn(pkg, false, v -> runNpmInstall(b, pkg, status)), weightLp(40));
            if (i % 3 < 2) chipRow.addView(spacer(6));
        }
        fillChipRow(chipRow, NpmInstaller.QUICK.length);
        LinearLayout inputRow = row();
        inputRow.setPadding(0, dp(14), 0, 0);
        EditText input = editorBox();
        input.setHint("package, name@1.2.3, name@^4.0.0");
        input.setSingleLine(true);
        inputRow.addView(input, new LinearLayout.LayoutParams(0, dp(48), 1));
        inputRow.addView(spacer(8));
        inputRow.addView(primaryBtn("Install", v -> {
            String spec = input.getText().toString().trim();
            if (spec.isEmpty()) { toast("Type a package name first"); return; }
            runNpmInstall(b, spec, status);
        }));
        col.addView(inputRow);
        if (new File(b.dir, "package.json").isFile()) {
            LinearLayout r = row();
            r.setPadding(0, dp(10), 0, 0);
            r.addView(primaryBtn("Install package.json dependencies", v -> {
                status.setText("Installing package.json dependencies...");
                new Thread(() -> {
                    try {
                        int n = NpmInstaller.installPackageJson(b.dir, npmProgress(b, status));
                        ActivityLog.record(this, "package_installed", b.id, "npm package.json (" + n + ")");
                        handler.post(() -> {
                            status.setText("Dependencies installed (" + n + "). Restart bot.");
                            if (b.id.equals(detailBotId)) openDetail(b.id);
                        });
                    } catch (Exception e) {
                        handler.post(() -> status.setText("Failed: " + e.getMessage()));
                    }
                }, "leafhost-npm").start();
            }), weightLp());
            col.addView(r);
        }
        col.addView(pad(status, 0, 12, 0, 0));
        col.addView(installedCard(b, NpmInstaller.installed(b.dir), name -> {
            NpmInstaller.uninstall(b.dir, name);
            ActivityLog.record(this, "package_uninstalled", b.id, "npm " + name);
        }));
        return col;
    }

    private interface Uninstaller { void run(String name) throws Exception; }

    private View installedCard(BotStore.Bot b, java.util.Map<String, String> installed,
                               Uninstaller uninstaller) {
        LinearLayout card = card();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        card.setLayoutParams(lp);
        card.addView(text("INSTALLED FOR THIS BOT", 12, Ui.accent(), true));
        if (installed.isEmpty()) {
            card.addView(pad(text("No packages installed yet.", 13, Ui.muted(this), false), 0, 8, 0, 0));
        }
        for (java.util.Map.Entry<String, String> e : installed.entrySet()) {
            LinearLayout r = row();
            r.setPadding(0, dp(8), 0, 0);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.addView(text(e.getKey() + " " + e.getValue(), 13, Ui.text(this), false),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            final String pkgName = e.getKey();
            r.addView(chipBtn("Uninstall", false, v -> new AlertDialog.Builder(this)
                    .setTitle("Uninstall " + pkgName + "?")
                    .setPositiveButton("Uninstall", (d, w) -> {
                        try {
                            uninstaller.run(pkgName);
                            toast("Uninstalled " + pkgName);
                            openDetail(b.id);
                        } catch (Exception ex) { toast(String.valueOf(ex.getMessage())); }
                    })
                    .setNegativeButton("Cancel", null)
                    .show()));
            card.addView(r);
        }
        return card;
    }

    private View mavenPackagesView(BotStore.Bot b) {
        LinearLayout col = column();
        TextView status = text("", 13, Ui.muted(this), false);
        col.addView(pad(text("Install Java libraries from Maven Central into libs/ "
                + "(group:artifact:version, SHA-1 verified). Jars with classes.dex join "
                + "the bot classpath. Plain JVM jars need d8 dex conversion before "
                + "Android can run them - LeafHost reports that honestly.", 13, Ui.muted(this), false), 0, 6, 0, 10));
        col.addView(text("QUICK INSTALL", 12, Ui.accent(), true));
        for (String coord : MavenInstaller.QUICK) {
            LinearLayout r = row();
            r.setPadding(0, dp(6), 0, 0);
            r.addView(ghostBtn(coord, v -> runMavenInstall(b, coord, status)), weightLp());
            col.addView(r);
        }
        LinearLayout inputRow = row();
        inputRow.setPadding(0, dp(14), 0, 0);
        EditText input = editorBox();
        input.setHint("group:artifact:version");
        input.setSingleLine(true);
        inputRow.addView(input, new LinearLayout.LayoutParams(0, dp(48), 1));
        inputRow.addView(spacer(8));
        inputRow.addView(primaryBtn("Install", v -> {
            String spec = input.getText().toString().trim();
            if (spec.isEmpty()) { toast("Type group:artifact:version first"); return; }
            runMavenInstall(b, spec, status);
        }));
        col.addView(inputRow);
        col.addView(pad(status, 0, 12, 0, 0));
        col.addView(installedCard(b, MavenInstaller.installed(b.dir), name -> {
            MavenInstaller.uninstall(b.dir, name);
            ActivityLog.record(this, "package_uninstalled", b.id, "maven " + name);
        }));
        return col;
    }

    private void runMavenInstall(BotStore.Bot b, String coord, TextView status) {
        status.setText("Installing " + coord + "...");
        new Thread(() -> {
            try {
                MavenInstaller.install(b.dir, coord, (level, message) -> {
                    LogStore.add(b.id, level, message);
                    handler.post(() -> status.setText(message));
                });
                ActivityLog.record(this, "package_installed", b.id, "maven " + coord);
                handler.post(() -> { if (b.id.equals(detailBotId)) openDetail(b.id); });
            } catch (Exception e) {
                handler.post(() -> status.setText("Failed: " + e.getMessage()));
            }
        }, "leafhost-maven").start();
    }

    private PipInstaller.Progress pipProgress(BotStore.Bot b, TextView status) {
        return (level, message) -> {
            LogStore.add(b.id, level, message);
            handler.post(() -> status.setText(message));
        };
    }

    private void runPipInstall(BotStore.Bot b, String spec, TextView status) {
        status.setText("Installing " + spec + "...");
        new Thread(() -> {
            try {
                PipInstaller.install(b.dir, spec, pipProgress(b, status));
                ActivityLog.record(this, "package_installed", b.id, "pip " + spec);
                BackupManager.scheduleAutoBackup(this);
                handler.post(() -> {
                    status.setText("Done: " + spec + ". Restart bot to use it.");
                    toast("Installed " + spec);
                    if (b.id.equals(detailBotId)) openDetail(b.id);
                });
            } catch (Exception e) {
                LogStore.add(b.id, "ERROR", String.valueOf(e.getMessage()));
                handler.post(() -> status.setText("Failed: " + e.getMessage()));
            }
        }, "leafhost-pip").start();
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
            if (k.isDirectory()) {
                if (PipInstaller.PACKAGES_DIR.equals(k.getName())
                        || "node_modules".equals(k.getName())
                        || "libs".equals(k.getName())) continue;
                collectFiles(k, out);
            } else out.add(k);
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
        filters.addView(chipBtn("All Bots", logsBotFilter == null,
                v -> { logsBotFilter = null; showTab(TAB_LOGS); }),
                new LinearLayout.LayoutParams(dp(104), dp(44)));
        for (BotStore.Bot b : BotStore.list(this)) {
            filters.addView(spacer(6));
            final String botId = b.id;
            filters.addView(chipBtn(shortName(b.name), botId.equals(logsBotFilter),
                    v -> { logsBotFilter = botId; showTab(TAB_LOGS); }),
                    new LinearLayout.LayoutParams(dp(104), dp(44)));
        }
        HorizontalScrollView filterScroll = new HorizontalScrollView(this);
        filterScroll.setHorizontalScrollBarEnabled(false);
        filterScroll.addView(filters);
        LinearLayout.LayoutParams fslp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        fslp.topMargin = dp(10);
        col.addView(filterScroll, fslp);

        EditText search = new EditText(this);
        search.setHint("Search logs\u2026");
        search.setText(logsSearch);
        search.setTextColor(Ui.text(this));
        search.setHintTextColor(Ui.muted(this));
        search.setBackground(Ui.cardBg(this));
        search.setPadding(dp(14), 0, dp(14), 0);
        search.setSingleLine(true);
        search.setTextSize(14);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                logsSearch = s.toString();
                renderLogs(false);
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        slp.topMargin = dp(10);
        col.addView(search, slp);

        LinearLayout toggles = row();
        toggles.setPadding(0, dp(10), 0, 0);
        toggles.addView(chipBtn(logsAutoScroll ? "\u25cf Auto" : "\u25cb Auto", logsAutoScroll, v -> {
            logsAutoScroll = !logsAutoScroll;
            showTab(TAB_LOGS);
        }), weightLp(40));
        toggles.addView(spacer(6));
        toggles.addView(chipBtn(logsPaused ? "Resume" : "Pause", false, v -> {
            logsPaused = !logsPaused;
            showTab(TAB_LOGS);
        }), weightLp(40));
        toggles.addView(spacer(6));
        toggles.addView(chipBtn("Copy", false, v -> copyText(logsPlainText())), weightLp(40));
        toggles.addView(spacer(6));
        toggles.addView(chipBtn("Share", false,
                v -> shareText("LeafHost logs", logsPlainText())), weightLp(40));
        toggles.addView(spacer(6));
        toggles.addView(chipBtn("Clear", false, v -> {
            LogStore.clear(logsBotFilter);
            renderLogs(true);
        }), weightLp(40));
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
        List<BotStore.Bot> pickBots = bots;
        for (int i = 0; i < pickBots.size(); i++) {
            BotStore.Bot b = pickBots.get(i);
            final String botId = b.id;
            if (i > 0) pick.addView(spacer(6));
            pick.addView(chipBtn(shortName(b.name), botId.equals(dbBotId),
                    v -> { dbBotId = botId; showTab(TAB_DB); }),
                    new LinearLayout.LayoutParams(dp(104), dp(44)));
        }
        HorizontalScrollView pickScroll = new HorizontalScrollView(this);
        pickScroll.setHorizontalScrollBarEnabled(false);
        pickScroll.addView(pick);
        col.addView(pickScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));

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
        fullWidthButtons(actions);
        col.addView(actions);

        LinearLayout about = card();
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.topMargin = dp(16);
        about.setLayoutParams(alp);
        about.addView(text("ABOUT", 12, Ui.accent(), true));
        about.addView(pad(text("LeafHost V0.3.3", 17, Ui.text(this), true), 0, 6, 0, 0));
        about.addView(text("Local bot hosting on your phone.\nPowered by J4K iTeach, Inc.",
                13, Ui.muted(this), false));
        about.addView(pad(text("Runtimes: Python 3.13 with pip, Node.js 18 + TypeScript "
                + "with npm, Java dex jars with Maven libs; PHP/Go runtime modules are "
                + "coming. Local SQLite, live logs, no login - your LeafHost ID below is "
                + "your identity. Activity metadata is logged on-device and, when the "
                + "private relay is connected, reviewable by the Owner/Moderators "
                + "in a separate private LeafHost Admin app (not part of this app) "
                + "under the Privacy Policy you accepted. Env secrets are never uploaded.",
                13, Ui.muted(this), false), 0, 8, 0, 0));
        col.addView(about);

        col.addView(identityCard());
        col.addView(backupCard());
        LinearLayout extra = column();
        extra.setPadding(0, dp(14), 0, 0);
        extra.addView(ghostBtn("Permissions & Battery Setup", v -> showOverlay("permissions")));
        extra.addView(spacerH(8));
        extra.addView(ghostBtn("My Activity Log", v -> showOverlay("activity")));
        fullWidthButtons(extra);
        col.addView(extra);

        LinearLayout legal = column();
        legal.setPadding(0, dp(14), 0, 0);
        legal.addView(ghostBtn("Privacy Policy", v -> showTextDialog("Privacy Policy", PRIVACY_TEXT)));
        legal.addView(spacerH(8));
        legal.addView(ghostBtn("Terms of Use", v -> showTextDialog("Terms of Use", TERMS_TEXT)));
        legal.addView(spacerH(8));
        legal.addView(ghostBtn("Acceptable Use", v -> showAcceptableUse(false)));
        fullWidthButtons(legal);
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

    // ------------------------------------------------- identity / backup / panels

    private LinearLayout sectionCard(String title) {
        LinearLayout c = card();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(16);
        c.setLayoutParams(lp);
        c.addView(text(title, 12, Ui.accent(), true));
        return c;
    }

    private View identityCard() {
        LinearLayout c = sectionCard("LEAFHOST ID (NO LOGIN)");
        c.addView(pad(text(Identity.leafHostId(this), 14, Ui.text(this), true), 0, 6, 0, 0));
        String statusReason = Identity.statusReason(this);
        c.addView(text("Status: " + Identity.statusText(this)
                + (statusReason.isEmpty() ? "" : " - " + statusReason)
                + "\nThis ID is your identity. Lose the device or factory-reset "
                + "without a backup and the identity is gone.", 13, Ui.muted(this), false));
        LinearLayout r = row();
        r.setPadding(0, dp(10), 0, 0);
        r.addView(ghostBtn("Copy ID", v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("LeafHost ID", Identity.leafHostId(this)));
            toast("LeafHost ID copied");
        }), weightLp());
        c.addView(r);
        return c;
    }

    private View backupCard() {
        LinearLayout c = sectionCard("BACKUP (SURVIVES UNINSTALL)");
        Uri tree = BackupManager.treeUri(this);
        long last = Ui.prefs(this).getLong("backup_last_at", 0);
        c.addView(pad(text(tree == null
                ? "No backup folder chosen. Pick e.g. Documents/LeafHost so bot code "
                  + "survives uninstalling LeafHost. Factory reset still wipes it."
                : "Folder set. " + (last > 0
                    ? "Last backup: " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm",
                        Locale.US).format(new java.util.Date(last))
                    : "No backup written yet.")
                  + "\nEnv secrets are excluded unless you turn that on below.",
                13, Ui.muted(this), false), 0, 6, 0, 0));
        c.addView(settingSwitch("Auto-backup on change", "Debounced, after edits/installs",
                "backup_auto", true, null));
        c.addView(settingSwitch("Include env secrets in backup",
                "WARNING: backup file then contains bot tokens", "backup_include_env", false, null));
        LinearLayout r = row();
        r.setPadding(0, dp(8), 0, 0);
        r.addView(ghostBtn(tree == null ? "Choose Backup Folder" : "Change Folder", v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(i, REQ_BACKUP_TREE);
        }), weightLp());
        r.addView(spacer(8));
        r.addView(primaryBtn("Backup Now", v -> {
            toast("Backing up...");
            new Thread(() -> {
                try {
                    BackupManager.backupNow(this);
                    ActivityLog.record(this, "backup_manual", "", BackupManager.BACKUP_NAME);
                    runOnUiThread(() -> { toast("Backup saved"); showTab(TAB_SETTINGS, true); });
                } catch (Exception e) {
                    runOnUiThread(() -> toast("Backup failed: " + e.getMessage()));
                }
            }, "leafhost-backup").start();
        }), weightLp());
        c.addView(r);
        LinearLayout r2 = row();
        r2.setPadding(0, dp(8), 0, 0);
        r2.addView(ghostBtn("Restore From Backup", v -> new AlertDialog.Builder(this)
                .setTitle("Restore bots?")
                .setMessage("Bots in the backup will be written to this phone, "
                        + "overwriting bots with the same ID.")
                .setPositiveButton("Restore", (d, w) -> new Thread(() -> {
                    try {
                        int n = BackupManager.restoreNow(this);
                        runOnUiThread(() -> { toast("Restored " + n + " bots"); showTab(TAB_BOTS); });
                    } catch (Exception e) {
                        runOnUiThread(() -> toast("Restore failed: " + e.getMessage()));
                    }
                }, "leafhost-restore").start())
                .setNegativeButton("Cancel", null)
                .show()), weightLp());
        c.addView(r2);
        return c;
    }

    private void maybeOfferRestore() {
        if (!BotStore.list(this).isEmpty()) return;
        if (Ui.prefs(this).getBoolean("restore_offered", false)) return;
        if (!BackupManager.backupExists(this)) return;
        Ui.prefs(this).edit().putBoolean("restore_offered", true).apply();
        new AlertDialog.Builder(this)
                .setTitle("Backup found")
                .setMessage("A LeafHost backup exists in your chosen folder. Restore your bots?")
                .setPositiveButton("Restore", (d, w) -> new Thread(() -> {
                    try {
                        int n = BackupManager.restoreNow(this);
                        runOnUiThread(() -> { toast("Restored " + n + " bots"); showTab(TAB_BOTS); });
                    } catch (Exception e) {
                        runOnUiThread(() -> toast("Restore failed: " + e.getMessage()));
                    }
                }, "leafhost-restore").start())
                .setNegativeButton("Later", null)
                .show();
    }

    private void showOverlay(String name) {
        overlay = name;
        detailBotId = null;
        buildNav();
        content.removeAllViews();
        View screen;
        switch (name) {
            case "permissions": screen = permissionsScreen(); break;
            case "activity": screen = activityScreen(); break;
            default: screen = settingsScreen(); break;
        }
        content.addView(screen);
    }

    private LinearLayout overlayHead(String title) {
        LinearLayout head = row();
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(ghostBtn("‹ Back", v -> { overlay = null; showTab(TAB_SETTINGS); }));
        head.addView(spacer(10));
        head.addView(text(title, 20, Ui.text(this), true));
        return head;
    }

    private View bannedScreen() {
        LinearLayout col = column();
        col.addView(text(Identity.isPermanentBan(this) ? "Permanently Banned" : "Suspended",
                24, 0xFFF87171, true));
        String reason = Identity.banReason(this);
        col.addView(pad(text("Your LeafHost ID " + Identity.leafHostId(this)
                + " was " + (Identity.isPermanentBan(this)
                    ? "permanently banned from the LeafHost platform for breaking the rules."
                    : Identity.banUntil(this) > 0
                        ? "suspended until " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm",
                            Locale.US).format(new java.util.Date(Identity.banUntil(this))) + "."
                        : "suspended until the Owner/Moderators lift the suspension.")
                + (reason.isEmpty() ? "" : "\n\nReason: " + reason)
                + "\n\nBots are stopped and cannot start or be created. "
                + "Appeal: contact J4K iTeach support with your LeafHost ID and explain. "
                + "Creating a new identity to evade a ban is also a violation.",
                14, Ui.text(this), false), 0, 12, 0, 0));
        LinearLayout r = row();
        r.setPadding(0, dp(16), 0, 0);
        r.addView(primaryBtn("Copy LeafHost ID for Appeal", v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("LeafHost ID", Identity.leafHostId(this)));
            toast("Copied");
        }), weightLp());
        col.addView(r);
        return scrollOf(col);
    }

    private View permissionsScreen() {
        LinearLayout col = column();
        col.addView(overlayHead("Permissions"));
        col.addView(pad(text("LeafHost needs these so bots keep running on your phone. "
                + "Status rechecks when you return to the app.", 13, Ui.muted(this), false), 0, 8, 0, 4));
        boolean notif = Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        == PackageManager.PERMISSION_GRANTED;
        col.addView(permRow("Notifications", "Running-bot notification + alerts", notif, v -> {
            if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
            }
        }));
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        boolean battery = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        col.addView(permRow("Battery unrestricted", "Allow LeafHost to run in background "
                + "(ignore battery optimizations)", battery, v -> {
            try {
                startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
                catch (Exception ignored) { toast("Open Settings > Battery manually"); }
            }
            ActivityLog.record(this, "permission_battery_requested", "", "");
        }));
        col.addView(permRow("Foreground service", "Declared special-use service keeps "
                + "user-started bots alive; no toggle needed", true, null));
        boolean folder = BackupManager.treeUri(this) != null;
        col.addView(permRow("Backup folder access", "Chosen folder survives uninstall",
                folder, v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(i, REQ_BACKUP_TREE);
        }));
        boolean boot = Ui.prefs(this).getBoolean("auto_start_boot", false);
        col.addView(permRow("Auto-start after reboot", boot ? "On" : "Off (Settings toggle)",
                boot, v -> {
            Ui.prefs(this).edit().putBoolean("auto_start_boot", !boot).apply();
            ActivityLog.record(this, "permission_boot_changed", "", String.valueOf(!boot));
            showOverlay("permissions");
        }));
        LinearLayout r = row();
        r.setPadding(0, dp(16), 0, 0);
        r.addView(primaryBtn("Done", v -> {
            Ui.prefs(this).edit().putBoolean("permissions_onboarded", true).apply();
            overlay = null;
            showTab(TAB_HOME);
            maybeOfferRestore();
        }), weightLp());
        col.addView(r);
        return scrollOf(col);
    }

    private View permRow(String title, String sub, boolean ok, View.OnClickListener action) {
        LinearLayout c = card();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        c.setLayoutParams(lp);
        LinearLayout r = row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout mid = column();
        mid.addView(text(title, 15, Ui.text(this), true));
        mid.addView(text(sub, 12, Ui.muted(this), false));
        r.addView(mid, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        r.addView(text(ok ? "ALLOWED" : "NEEDED", 12, ok ? Ui.accent() : 0xFFFBBF24, true));
        c.addView(r);
        if (action != null) {
            LinearLayout br = row();
            br.setPadding(0, dp(10), 0, 0);
            br.addView(ghostBtn(ok ? "Open Settings" : "Allow", action), weightLp());
            c.addView(br);
        }
        return c;
    }

    private View activityScreen() {
        LinearLayout col = column();
        col.addView(overlayHead("My Activity"));
        col.addView(pad(text("Metadata only: bot created/started/stopped/crashed, packages "
                + "installed, files imported/exported, permission changes. Never tokens, "
                + "secrets, private chats or code. When the relay is connected, the "
                + "Owner/Moderators can review this same metadata in a separate "
                + "private LeafHost Admin app; bot files only on report/violation, "
                + "env secrets never.", 13, Ui.muted(this), false), 0, 8, 0, 4));
        LinearLayout actions = row();
        actions.addView(ghostBtn("Export Activity", v ->
                shareText("LeafHost activity", ActivityLog.exportText(this))), weightLp());
        actions.addView(spacer(8));
        actions.addView(ghostBtn("Clear Local Copy", v -> new AlertDialog.Builder(this)
                .setTitle("Clear local activity?")
                .setMessage("Clears the on-device copy only.")
                .setPositiveButton("Clear", (d, w) -> { ActivityLog.clear(this); showOverlay("activity"); })
                .setNegativeButton("Cancel", null)
                .show()), weightLp());
        col.addView(actions);
        LinearLayout c = sectionCard("RECENT ACTIVITY");
        List<ActivityLog.Event> events = ActivityLog.list(this, 200);
        if (events.isEmpty()) c.addView(pad(text("No activity yet.", 13, Ui.muted(this), false), 0, 8, 0, 0));
        for (ActivityLog.Event e : events) {
            c.addView(pad(text(e.line(), 12, Ui.text(this), false), 0, 6, 0, 0));
        }
        col.addView(c);
        return scrollOf(col);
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
                conn.setRequestProperty("User-Agent", "LeafHost/0.3.1");
                int code = conn.getResponseCode();
                if (code == 404) {
                    runOnUiThread(() -> toast("No public release yet. You are on V0.3.1."));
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
                        .setMessage("Latest release: " + tag + "\nInstalled: V0.3.1")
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
        if (!firstRun) {
            new AlertDialog.Builder(this)
                    .setTitle("Acceptable Use")
                    .setMessage(ACCEPTABLE_TEXT)
                    .setPositiveButton("Close", null)
                    .show();
            return;
        }
        LinearLayout view = column();
        view.setPadding(dp(20), dp(8), dp(20), 0);
        view.addView(text(WELCOME_TEXT, 14, Ui.text(this), false));
        LinearLayout links = row();
        links.setPadding(0, dp(14), 0, 0);
        links.addView(chipBtn("View Terms", false,
                v -> showTextDialog("Terms of Use", TERMS_TEXT)), weightLp(40));
        links.addView(spacer(8));
        links.addView(chipBtn("View Privacy", false,
                v -> showTextDialog("Privacy Policy", PRIVACY_TEXT)), weightLp(40));
        view.addView(links);
        new AlertDialog.Builder(this)
                .setTitle("Welcome to LeafHost")
                .setView(view)
                .setCancelable(false)
                .setPositiveButton("Accept", (d, w) -> {
                    Ui.prefs(this).edit()
                            .putBoolean("acceptable_use_accepted", true).apply();
                    if (!Ui.prefs(this).getBoolean("permissions_onboarded", false)) {
                        showOverlay("permissions");
                    } else {
                        maybeOfferRestore();
                    }
                })
                .setNegativeButton("Decline", (d, w) -> finish())
                .show();
    }

    private static final String WELCOME_TEXT =
            "Welcome to LeafHost. Your bots run locally on this phone, "
            + "using your device and internet connection.\n\n"
            + "You are responsible for the bots you create and run. "
            + "By continuing, you agree to our Terms of Use and Privacy Policy.\n\n"
            + "For your security, please keep your bot tokens private and "
            + "never share them in code, logs, or screenshots.";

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
            "LeafHost runs your bots locally on your phone. You are responsible for your bots. By accepting you agree to the Terms of Use and Privacy Policy.\n\n"
            + "Not allowed: illegal services or content; scams, phishing, stolen accounts or tokens; spam or mass unsolicited messages; malware or code that harms people or devices; copyright abuse; evading a ban with a new identity.\n\n"
            + "Platform safety: LeafHost uses a LeafHost ID instead of a login. To keep the platform safe and fair for everyone, basic activity information is recorded as described in the Privacy Policy, and reported content may be reviewed by our support team. Your bot tokens and private secrets always stay on your phone and are never uploaded.\n\n"
            + "Accounts that break these rules may receive a warning, a temporary suspension, or permanent removal from the platform. If you believe a decision was made in error, you may contact support to appeal.\n\n"
            + "Keep bot tokens secret. Never share them in code, logs, or screenshots.\n\n";

    private static final String PRIVACY_TEXT =
            "LeafHost Privacy Policy (V0.3.3)\n\n"
            + "No login. Your identity is a random LeafHost ID generated on this device. Losing the device, clearing app data, or factory reset loses the identity unless you restore a backup containing it.\n\n"
            + "What stays on your phone: bot code, env secrets/tokens, local databases, logs, installed packages. Env secrets are never uploaded, never shown to the Owner/Moderators, and are excluded from backups unless you explicitly enable that toggle.\n\n"
            + "Activity metadata: LeafHost logs metadata events on-device (bot created/started/stopped/crashed, package installed, file imported/exported, permission/backup/ban changes, timestamps, LeafHost ID, bot name/language/running state). When the private relay is connected, this metadata and your bot list (name, language, running state) are sent to the relay so the Owner and Moderators, using a separate private LeafHost Admin app, can review platform activity and enforce the rules. You can view and export your activity log in Settings.\n\n"
            + "Bot file review: only on a user report or suspected rule violation, bot files (code, package manifests, logs) may be uploaded to the relay and reviewed by the Owner/Moderators in the separate private LeafHost Admin app. Uploads always exclude env/secrets, installed packages (.leafhost-packages, node_modules), databases and binaries, and are size-capped. This is disclosed moderation, so LeafHost is NOT end-to-end private from platform moderation: relay traffic is encrypted in transit (TLS) and at rest on the relay, but the authorized Owner/Moderators can review the metadata and reported files above. We do not claim otherwise.\n\n"
            + "Never collected: bot tokens, passwords, private chats, contacts, location, or secret code silently. Network traffic goes where your bots send it (Telegram/Discord APIs you configure), package registries when you install packages (PyPI, npm, Maven Central), and the optional GitHub update check.\n\n"
            + "Backup: if you choose a backup folder, leafhost-backup.zip is written there and survives uninstall. Factory reset or deleting that folder destroys it. Retention: on-device activity is capped and clearable; relay metadata is kept while needed for safety/audit, then deleted. Children: LeafHost is not for children under 13 (or your local minimum age).\n\n"
            + "Powered by J4K iTeach, Inc.\n\n";

    private static final String TERMS_TEXT =
            "LeafHost Terms of Use (V0.3.3)\n\n"
            + "LeafHost is local hosting software: bots run on your phone using your CPU, RAM, storage, battery and internet. Bots stop when the phone is off, out of battery, offline, or Android stops the app. No 24/7 uptime is guaranteed.\n\n"
            + "No login: your LeafHost ID is your identity. You are responsible for keeping your device, backup folder and bot tokens safe. A lost identity cannot be recovered by us without your backup.\n\n"
            + "Acceptable use: no illegal services/content, scams, phishing, stolen tokens/accounts, spam, malware, copyright abuse, or ban evasion. Follow the terms of Telegram, Discord and every platform your bots use. You are responsible for your bots and code; only run code you trust, as bot code is not sandboxed beyond Android app-private storage.\n\n"
            + "Enforcement: warnings, temporary suspension (Moderator or Owner), and permanent platform ban (Owner only), with appeal via J4K iTeach support using your LeafHost ID. Moderators cannot permanently ban or manage Moderators. Owner/Moderator actions, taken in a separate private LeafHost Admin app that is not part of this app, are audit-logged.\n\n"
            + "Moderation and encryption: as disclosed in the Privacy Policy, activity metadata and reported bot files can be reviewed by the Owner/Moderators; env secrets never leave your phone. Relay data is encrypted in transit and at rest, but LeafHost is not end-to-end private from platform moderation.\n\n"
            + "Backups survive uninstall only in your chosen folder; factory reset wipes them. LeafHost is provided as-is without warranty; liability is limited to the maximum extent allowed by law. Updates may change features and these terms; material changes will be disclosed in-app.\n\n"
            + "Powered by J4K iTeach, Inc.\n\n";

    // ------------------------------------------------------------------ results

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (requestCode == REQ_BACKUP_TREE) {
            try {
                int flags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                getContentResolver().takePersistableUriPermission(uri, flags);
            } catch (Exception ignored) {}
            Ui.prefs(this).edit().putString("backup_tree_uri", uri.toString())
                    .remove("restore_offered").apply();
            ActivityLog.record(this, "backup_folder_chosen", "", "");
            toast("Backup folder saved");
            if ("permissions".equals(overlay)) showOverlay("permissions");
            else showTab(TAB_SETTINGS, true);
            maybeOfferRestore();
            return;
        }
        try {
            if (requestCode == REQ_IMPORT) {
                String name = queryDisplayName(uri);
                InputStream in = getContentResolver().openInputStream(uri);
                if (in == null) throw new Exception("Could not open file");
                BotStore.Bot bot = BotStore.importBot(this, name, in);
                in.close();
                LogStore.add(bot.id, "OK", "Bot imported: " + bot.name);
                ActivityLog.record(this, "bot_imported", bot.id, bot.name + " (" + bot.languageLabel() + ")");
                BackupManager.scheduleAutoBackup(this);
                toast("Imported " + bot.name);
                openDetail(bot.id);
            } else if (requestCode == REQ_EXPORT_ZIP && pendingExportBot != null) {
                OutputStream out = getContentResolver().openOutputStream(uri);
                if (out == null) throw new Exception("Could not open destination");
                BotStore.exportZip(pendingExportBot, out);
                out.close();
                ActivityLog.record(this, "bot_exported", pendingExportBot.id, pendingExportBot.name);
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
                ActivityLog.record(this, "database_exported", pendingExportDbBot.id, pendingExportDbBot.name);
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

    /** Standard buttons: primary 48dp, ghost 48dp, chip 40dp, single line. */
    private Button baseBtn(String label, View.OnClickListener click, int heightDp, int textSp) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(textSp);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setMaxLines(1);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setGravity(Gravity.CENTER);
        b.setIncludeFontPadding(false);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(heightDp));
        b.setMinimumHeight(dp(heightDp));
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setStateListAnimator(null);
        b.setOnClickListener(click);
        return b;
    }

    private Button primaryBtn(String label, View.OnClickListener click) {
        Button b = baseBtn(label, click, 48, 13);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(Ui.onAccent());
        b.setBackground(Ui.round(this, Ui.accent(), 14));
        return b;
    }

    private Button ghostBtn(String label, View.OnClickListener click) {
        Button b = baseBtn(label, click, 48, 13);
        b.setTextColor(Ui.text(this));
        android.graphics.drawable.GradientDrawable g = Ui.round(this, Ui.card(this), 14);
        g.setStroke(Math.max(1, dp(1)), Ui.border(this));
        b.setBackground(g);
        return b;
    }

    private Button chipBtn(String label, boolean selected, View.OnClickListener click) {
        Button b = baseBtn(label, click, 40, 12);
        if (selected) {
            b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setTextColor(Ui.onAccent());
            b.setBackground(Ui.round(this, Ui.accent(), 12));
        } else {
            b.setTextColor(Ui.text(this));
            android.graphics.drawable.GradientDrawable g = Ui.round(this, Ui.card(this), 12);
            g.setStroke(Math.max(1, dp(1)), Ui.border(this));
            b.setBackground(g);
        }
        return b;
    }

    private LinearLayout.LayoutParams weightLp() { return weightLp(48); }

    private LinearLayout.LayoutParams weightLp(int heightDp) {
        return new LinearLayout.LayoutParams(0, dp(heightDp), 1);
    }

    private LinearLayout.LayoutParams fullLp() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
    }

    private void fullWidthButtons(LinearLayout col) {
        for (int i = 0; i < col.getChildCount(); i++) {
            View v = col.getChildAt(i);
            if (v instanceof Button) v.setLayoutParams(fullLp());
        }
    }

    private void fillChipRow(LinearLayout chipRow, int total) {
        if (chipRow == null) return;
        int rem = total % 3;
        if (rem == 0) return;
        for (int i = rem; i < 3; i++) {
            chipRow.addView(spacer(6));
            View empty = new View(this);
            chipRow.addView(empty, weightLp(40));
        }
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
