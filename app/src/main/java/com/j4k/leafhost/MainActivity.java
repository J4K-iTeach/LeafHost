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
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * LeafHost V0.6.1 - local bot hosting on this phone. Platform safety
 * review is handled by LeafHost moderators, as disclosed in the Privacy Policy.
 * Programmatic native Views, compact dark-emerald UI matching the preview:
 * Home / Bots / Logs / Database / Settings, real bot avatars, live logs.
 */
public class MainActivity extends Activity {

    private static final int TAB_HOME = 0, TAB_BOTS = 1, TAB_LOGS = 2, TAB_DB = 3, TAB_SETTINGS = 4;
    private static final int REQ_IMPORT = 41, REQ_EXPORT_ZIP = 42, REQ_EXPORT_DB = 43, REQ_NOTIF = 44, REQ_BACKUP_TREE = 45,
            REQ_UPLOAD_FILE = 46, REQ_EXPORT_FILE = 47, REQ_IMPORT_DB = 48;

    private int tab = TAB_HOME;
    private String detailBotId = null;
    private int detailTab = 0; // 0 overview, 1 code, 2 env, 3 files, 4 packages (python)
    private String logsBotFilter = null; // null = All
    private boolean logsPaused = false;
    private boolean logsAutoScroll = true;
    private String logsSearch = "";
    private String logsLevelFilter = "All"; // All / Errors / Warnings
    private long lastLogRenderVersion = -1;
    private long lastLogRenderAt = 0;
    private String dbBotId = null;

    private FrameLayout content;
    private LinearLayout navBar;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable ticker;
    private int lastRunningCount = -1;
    private int refreshSeq;
    private String lastStatusSnapshot = "";
    private BotStore.Bot pendingExportBot;
    private boolean pendingExportEnv;
    private boolean pendingExportDb;
    private BotStore.Bot pendingUploadBot;
    private String pendingUploadFolder = "";
    private File pendingExportFile;
    private final java.util.Set<String> expandedFolders = new java.util.HashSet<>();
    private String filesFolder = "";
    private BotStore.Bot pendingExportDbBot;
    private BotStore.Bot pendingImportDbBot;
    private String overlay = null; // permissions / activity
    private String botSearch = "";
    private int wizardStep = 1;
    private String wizPlatform = "Telegram";
    private String wizLanguage = "python";
    private String wizName = "";
    private int botSort = 0; // 0 created, 1 name, 2 running first, 3 size
    private String reportCategory = "Other";
    // Health dashboard in-place refresh (visible card only, ~2s ticker).
    private boolean activityVisible = true;
    private String healthBotId = null;
    private TextView healthStateView;
    private TextView healthReasonsView;
    private final List<TextView> healthValueViews = new ArrayList<>();
    private TextView homeHealthView;
    // Crash auto-fix -> editor target (file + line), consumed by Code tab.
    // Package installs: exactly one at a time, UI callbacks guarded so a
    // finished/recreated Activity can never crash or yank the user Home.
    private volatile boolean packageInstalling = false;
    private volatile long lastPackageStatusAt = 0;
    private String pendingEditorBotId = null;
    private String pendingEditorRel = null;
    private int pendingEditorLine = 0;

    // ------------------------------------------------------------------ life

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        installCrashHandler();
        BotEngine.init(this);
        Identity.leafHostId(this);
        // User-side relay sync (register/activity/reports/bots/status/review
        // upload) + heartbeat. LeafApp already kicked this off on process
        // launch; this call is deduped and only attaches the UI refresh
        // callback if the relay status changed our ban state while away.
        RelayClient.startHeartbeat(this);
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
        restoreNavigation(savedInstanceState);
        handleAlertIntent(getIntent());
        maybeShowCrashLog();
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
            private long lastSlowTick = 0;
            @Override public void run() {
                long now = System.currentTimeMillis();
                // Fast path (Logs tab): only the throttled log render,
                // at most ~4x/second. Slow path (~2s): pill, running
                // count and scheduled restarts.
                if (detailBotId == null && overlay == null
                        && tab == TAB_LOGS && !logsPaused) {
                    renderLogs(false);
                }
                if (now - lastSlowTick >= 2000) {
                    lastSlowTick = now;
                            int running = BotEngine.runningCount();
                    if (detailBotId == null
                            && (tab == TAB_HOME || tab == TAB_BOTS)
                            && running != lastRunningCount) {
                        lastRunningCount = running;
                        if (overlay == null) showTab(tab, true);
                    }
                    BotEngine.checkScheduledRestarts(MainActivity.this);
                    AlertManager.onRuntimeTick(MainActivity.this);
                    // Health refresh: only while visible, in place so
                    // scroll position and typing are never disturbed.
                    if (activityVisible && overlay == null) {
                        if (detailBotId != null && detailTab == 0
                                && detailBotId.equals(healthBotId)) {
                            BotStore.Bot hb = BotStore.get(
                                    MainActivity.this, detailBotId);
                            if (hb != null) updateHealthCard(hb);
                        } else if (detailBotId == null
                                && tab == TAB_HOME) {
                            updateHomeHealth();
                        }
                    }
                }
                handler.postDelayed(this, tab == TAB_LOGS
                        ? Perf.logUiRefreshMs(MainActivity.this) : 2000);
            }
        };
        handler.postDelayed(ticker, 1000);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("tab", tab);
        out.putString("detailBotId", detailBotId);
        out.putInt("detailTab", detailTab);
        out.putString("logsBotFilter", logsBotFilter);
    }

    /** After Android recreates the Activity (memory pressure during a
     *  heavy install, rotation, theme change), return to the exact
     *  screen the user was on instead of dropping them on Home. */
    private void restoreNavigation(Bundle saved) {
        if (saved == null) { showTab(TAB_HOME); return; }
        tab = saved.getInt("tab", TAB_HOME);
        detailTab = saved.getInt("detailTab", 0);
        logsBotFilter = saved.getString("logsBotFilter");
        String botId = saved.getString("detailBotId");
        if (botId != null && BotStore.get(this, botId) != null) {
            openDetail(botId);
        } else {
            detailBotId = null;
            showTab(tab);
        }
    }

    private boolean uiAlive() {
        return !isFinishing() && !isDestroyed();
    }

    /** Formal, accurate install error text; OutOfMemoryError and other
     *  Errors are reported, never allowed to kill the app. */
    private static String installErrorText(Throwable e) {
        if (e instanceof OutOfMemoryError) {
            return "Not enough free memory on this phone to finish the "
                    + "install. Stop running bots, close other apps, "
                    + "then tap Retry.";
        }
        String m = e == null ? null : e.getMessage();
        return (m == null || m.trim().isEmpty())
                ? "Install failed (" + (e == null ? "unknown"
                        : e.getClass().getSimpleName()) + "). Tap Retry."
                : m;
    }

    /** Claim the single package-install slot. False = one is running. */
    private boolean beginPackageInstall(TextView status) {
        synchronized (this) {
            if (packageInstalling) {
                toast("A package install is already running. "
                        + "Please wait for it to finish.");
                return false;
            }
            packageInstalling = true;
        }
        lastPackageStatusAt = 0;
        return true;
    }

    private void endPackageInstall() {
        synchronized (this) { packageInstalling = false; }
    }

    @Override protected void onResume() {
        super.onResume();
        activityVisible = true;
        if ("permissions".equals(overlay)) showOverlay("permissions");
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleAlertIntent(intent);
    }

    /** Alert notification tap: open the bot's logs (or Settings/Home). */
    private void handleAlertIntent(Intent intent) {
        if (intent == null) return;
        String open = intent.getStringExtra(AlertManager.EXTRA_OPEN);
        if (open == null) return;
        String botId = intent.getStringExtra(AlertManager.EXTRA_BOT_ID);
        intent.removeExtra(AlertManager.EXTRA_OPEN);
        intent.removeExtra(AlertManager.EXTRA_BOT_ID);
        detailBotId = null;
        overlay = null;
        if (AlertManager.OPEN_SETTINGS.equals(open)) {
            showTab(TAB_SETTINGS);
        } else if (AlertManager.OPEN_HOME.equals(open)) {
            showTab(TAB_HOME);
        } else {
            if (botId != null && BotStore.get(this, botId) != null) {
                logsBotFilter = botId;
            }
            showTab(TAB_LOGS);
        }
    }

    @Override protected void onPause() {
        activityVisible = false;
        super.onPause();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if ("create".equals(overlay) && wizardStep > 1) {
            wizardStep--;
            showOverlay("create");
        } else if (overlay != null) {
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

    // ------------------------------------------------------------- crashes

    private static boolean crashHandlerInstalled = false;

    /** Write any uncaught crash to filesDir/crash.log, then delegate. */
    private void installCrashHandler() {
        if (crashHandlerInstalled) return;
        crashHandlerInstalled = true;
        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        final Context app = getApplicationContext();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                StringWriter sw = new StringWriter();
                error.printStackTrace(new PrintWriter(sw));
                File f = new File(app.getFilesDir(), "crash.log");
                try (FileOutputStream out = new FileOutputStream(f)) {
                    out.write((new java.util.Date() + " thread=" + thread.getName()
                            + "\n" + sw).getBytes(StandardCharsets.UTF_8));
                }
            } catch (Throwable ignored) {
            }
            if (previous != null) previous.uncaughtException(thread, error);
        });
    }

    private void maybeShowCrashLog() {
        try {
            File f = new File(getFilesDir(), "crash.log");
            if (!f.isFile() || f.length() == 0) return;
            long seen = Ui.prefs(this).getLong("crash_log_seen", 0);
            if (f.lastModified() <= seen) return;
            Ui.prefs(this).edit().putLong("crash_log_seen", f.lastModified()).apply();
            String log = BotStore.readText(f);
            if (log.length() > 3000) log = log.substring(0, 3000);
            final String shown = log;
            new AlertDialog.Builder(this)
                    .setTitle("LeafHost closed unexpectedly")
                    .setMessage("The previous session ended unexpectedly. "
                            + "The crash report was saved on this device. "
                            + "You can copy it and send it for a fix.\n\n" + shown)
                    .setPositiveButton("Copy crash log", (d, w) -> {
                        ClipboardManager cm = (ClipboardManager)
                                getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm != null) cm.setPrimaryClip(
                                ClipData.newPlainText("LeafHost crash", shown));
                        toast("Crash log copied");
                    })
                    .setNegativeButton("Close", null)
                    .show();
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ shell

    private void buildShell() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.bg(this));

        // No top header bar: each screen starts directly with its own
        // page title. Small top inset keeps content clear of the
        // status bar; bottom navigation is unchanged.
        root.setPadding(0, dp(8), 0, 0);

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
        navBar.setPadding(dp(4), dp(2), dp(4), dp(4));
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
                    new LinearLayout.LayoutParams(dp(24), dp(24)));
            TextView label = text(labels[t], 10, color, selected);
            label.setGravity(Gravity.CENTER);
            label.setSingleLine(true);
            item.addView(label);
            item.setOnClickListener(v -> {
                detailBotId = null;
                showTab(t);
            });
            navBar.addView(item, new LinearLayout.LayoutParams(0, dp(52), 1));
        }
    }

    private void showTab(int t) { showTab(t, false); }

    private void showTab(int t, boolean keepScroll) {
        tab = t;
        overlay = null;
        if (Identity.isBanned(this) && t != TAB_SETTINGS) {
            buildNav();
            content.removeAllViews();
            content.addView(bannedScreen());
            return;
        }
        buildNav();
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
        inner.setPadding(dp(14), dp(14), dp(14), dp(20));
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
        col.addView(pad(text("Home", 19, Ui.text(this), true), 0, 0, 0, 10));

        LinearLayout phone = card();
        phone.addView(text("THIS PHONE", 12, Ui.accent(), true));
        phone.addView(text(Build.MANUFACTURER + " " + Build.MODEL + "  ·  Android "
                + Build.VERSION.RELEASE, 15, Ui.text(this), true));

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
        // Resource governor: what the bots may use, and thermal state.
        android.os.Debug.MemoryInfo appMem = new android.os.Debug.MemoryInfo();
        android.os.Debug.getMemoryInfo(appMem);
        int thermal = Build.VERSION.SDK_INT >= 29 && bpmThermal() != null
                ? bpmThermal().getCurrentThermalStatus() : -1;
        phone.addView(pad(text("PERFORMANCE  " + Perf.label(this)
                + "  ·  " + Perf.cpuCores() + " CPU cores"
                + "  ·  LeafHost RAM " + (appMem.getTotalPss() / 1024) + " MB"
                + (thermal >= 0 ? "  ·  Thermal " + thermalLabel(thermal) : ""),
                12, Ui.muted(this), true), 0, 12, 0, 0));
        if (thermal >= 3) {
            phone.addView(pad(text("Phone is hot: Android may throttle CPU "
                    + "until it cools. Bots keep running, replies may slow.",
                    12, 0xFFFBBF24, false), 0, 6, 0, 0));
        } else if (pct >= 0 && pct <= 15 && !charging) {
            phone.addView(pad(text("Battery is low and not charging: plug in "
                    + "to keep bots fast and running 24/7.",
                    12, 0xFFFBBF24, false), 0, 6, 0, 0));
        }
        col.addView(phone);
        col.addView(homeHealthCard());
        PowerManager bpm = (PowerManager) getSystemService(POWER_SERVICE);
        if (bpm == null || !bpm.isIgnoringBatteryOptimizations(getPackageName())) {
            col.addView(batterySetupCard());
        }

        LinearLayout head = row();
        head.setPadding(0, dp(14), 0, dp(6));
        TextView title = text("My Bots", 17, Ui.text(this), true);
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
        logHead.setPadding(0, dp(14), 0, dp(6));
        logHead.addView(text("Live Logs", 17, Ui.text(this), true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        logHead.addView(ghostBtn("Open Logs", v -> showTab(TAB_LOGS)));
        col.addView(logHead);
        col.addView(logBox(LogStore.snapshot(null), 6));

        return scrollOf(col);
    }

    private PowerManager bpmThermal() {
        return (PowerManager) getSystemService(POWER_SERVICE);
    }

    private String thermalLabel(int status) {
        switch (status) {
            case 0: return "None";
            case 1: return "Light";
            case 2: return "Moderate";
            case 3: return "Severe";
            case 4: return "Critical";
            case 5: return "Emergency";
            default: return "Shutdown";
        }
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
        head.addView(text("My Bots", 19, Ui.text(this), true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        head.addView(primaryBtn("+ New Bot", v -> showCreateBot()));
        col.addView(head);
        col.addView(pad(text("Bots run locally using this phone's CPU, RAM and storage. "
                + "Python " + BuildConfig.PYTHON_VERSION + ", Node.js 18, TypeScript and PHP run locally. Go runs a prebuilt Android binary.",
                13, Ui.muted(this), false), 0, 6, 0, 12));

        LinearLayout actions = row();
        actions.addView(ghostBtn("Import .py/.js/.ts/.zip", v -> importBot()), weightLp());
        actions.addView(spacer(8));
        actions.addView(ghostBtn("Stop All", v -> {
            BotEngine.stopAll(this);
            toast("Stop requested for all bots.");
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
        searchRow.addView(search, new LinearLayout.LayoutParams(0, dp(44), 1));
        searchRow.addView(spacer(8));
        String[] sortNames = {"Sort: Created", "Sort: Name", "Sort: Running", "Sort: Size"};
        searchRow.addView(chipBtn(sortNames[botSort], false, v -> {
            botSort = (botSort + 1) % sortNames.length;
            showTab(TAB_BOTS, true);
        }), new LinearLayout.LayoutParams(dp(124), dp(44)));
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
        // Starting/Restarting count as active: Stop cancels the pending
        // start, and Start is never offered twice for one instance.
        boolean active = BotEngine.isRunning(b.id)
                || BotEngine.isStarting(b.id) || BotEngine.isRestarting(b.id);
        boolean stoppingOnly = BotEngine.isStopping(b.id) && !active;
        boolean running = active || stoppingOnly;
        LinearLayout card = card();
        LinearLayout r = row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        Ui.BotAvatarView avatar = new Ui.BotAvatarView(this, b.platform, running);
        r.addView(avatar, new LinearLayout.LayoutParams(dp(44), dp(44)));

        LinearLayout mid = column();
        mid.setPadding(dp(10), 0, dp(8), 0);
        mid.addView(text(b.name, 14, Ui.text(this), true));
        LinearLayout sub = row();
        sub.setGravity(Gravity.CENTER_VERTICAL);
        sub.addView(new Ui.LanguageIconView(this, b.language),
                new LinearLayout.LayoutParams(dp(18), dp(18)));
        TextView subText = text("  " + b.platform + " · " + b.languageLabel() + " · "
                + b.mainFile().getName() + " · "
                + BotStore.humanSize(BotStore.dirSize(b.dir)), 12, Ui.muted(this), false);
        subText.setSingleLine(true);
        subText.setEllipsize(TextUtils.TruncateAt.END);
        sub.addView(subText, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        mid.addView(sub);
        r.addView(mid, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        LinearLayout right = column();
        right.setGravity(Gravity.END);
        TextView status = text(BotEngine.statusText(b.id).toUpperCase(Locale.US), 12,
                running ? Ui.accent() : Ui.muted(this), true);
        status.setGravity(Gravity.END);
        right.addView(status);
        TextView up = text(BotEngine.uptimeText(b.id), 12, Ui.muted(this), false);
        up.setGravity(Gravity.END);
        right.addView(up);
        r.addView(right);
        card.addView(r);

        LinearLayout btns = row();
        btns.setPadding(0, dp(8), 0, 0);
        if (active) {
            btns.addView(ghostBtn("Stop", v -> { BotEngine.stop(this, b); refreshSoon(); }), weightLp());
            btns.addView(spacer(8));
            btns.addView(ghostBtn("Restart", v -> { BotEngine.restart(this, b); refreshSoon(); }), weightLp());
        } else if (stoppingOnly) {
            // Latest command wins: Start queues behind the exit, Stop
            // cancels that queue. Never a duplicate instance.
            btns.addView(primaryBtn("Start", v -> { BotEngine.start(this, b); refreshSoon(); }), weightLp());
            btns.addView(spacer(8));
            btns.addView(ghostBtn("Stop", v -> { BotEngine.stop(this, b); refreshSoon(); }), weightLp());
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

    /** Instant status UI (V0.5.1): rebuild now so Starting/Stopping/
     *  Restarting shows the moment a button is tapped, then confirm at
     *  short intervals, rebuilding only when a status actually changed
     *  (Running/Stopped landing, including a slow Node stop hook).
     *  Rapid taps coalesce: only the latest sequence confirms, and a
     *  confirm never yanks the user back after they navigated away. */
    private String statusSnapshot() {
        if (detailBotId != null) {
            return detailBotId + ":" + BotEngine.statusText(detailBotId);
        }
        StringBuilder sb = new StringBuilder();
        for (BotStore.Bot b : BotStore.list(this)) {
            sb.append(b.id).append(':')
                    .append(BotEngine.statusText(b.id)).append(';');
        }
        return sb.toString();
    }

    private void refreshSoon() {
        final int seq = ++refreshSeq;
        final String detail = detailBotId;
        final int atTab = tab;
        Runnable rebuild = () -> {
            if (detail != null) openDetail(detail);
            else showTab(atTab, true);
        };
        rebuild.run();
        lastStatusSnapshot = statusSnapshot();
        for (long delay : new long[]{120, 400, 1000, 2500}) {
            handler.postDelayed(() -> {
                if (seq != refreshSeq || overlay != null) return;
                if (detail == null ? detailBotId != null
                        : !detail.equals(detailBotId)) return;
                if (detail == null && tab != atTab) return;
                String snap = statusSnapshot();
                if (snap.equals(lastStatusSnapshot)) return;
                lastStatusSnapshot = snap;
                rebuild.run();
            }, delay);
        }
    }

    // ---------------------------------------------------------- create wizard

    private void showCreateBot() {
        try {
            if (Identity.isBanned(this)) {
                toast("Your account is suspended. New bots cannot be created.");
                return;
            }
            wizardStep = 1;
            wizPlatform = "Telegram";
            wizLanguage = "python";
            wizName = "";
            showOverlay("create");
        } catch (Throwable e) {
            // New Bot must never crash the app: log and fall back to a
            // simple create dialog.
            try { LogStore.add("system", "ERROR", "Create wizard failed: " + e); }
            catch (Throwable ignored) {}
            showCreateBotFallback();
        }
    }

    private void showCreateBotFallback() {
        try {
            EditText input = new EditText(this);
            input.setHint("Bot name");
            input.setSingleLine(true);
            new AlertDialog.Builder(this)
                    .setTitle("Create Bot")
                    .setMessage("Choose a platform. Python template will be used.")
                    .setView(input)
                    .setPositiveButton("Telegram", (d, w) ->
                            createBotSimple(input.getText().toString(), "Telegram"))
                    .setNeutralButton("Discord", (d, w) ->
                            createBotSimple(input.getText().toString(), "Discord"))
                    .setNegativeButton("Cancel", null)
                    .show();
        } catch (Throwable e) {
            toast("Could not open Create Bot. Please restart LeafHost.");
        }
    }

    private void createBotSimple(String rawName, String platform) {
        try {
            String name = rawName == null ? "" : rawName.trim();
            if (name.isEmpty()) name = platform + " Bot";
            String template = BotStore.templateFor(platform, "python");
            BotStore.Bot bot = BotStore.create(this, name, platform, template,
                    "python", BotStore.templateCode(template));
            BotStore.addStructuredTemplate(bot);
            overlay = null;
            detailTab = 0;
            openDetail(bot.id);
        } catch (Throwable e) {
            toast("Create failed: " + e.getMessage());
        }
    }

    private View wizardScreen() {
        LinearLayout col = column();
        LinearLayout head = row();
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(ghostBtn("‹ Back", v -> {
            if (wizardStep > 1) { wizardStep--; showOverlay("create"); }
            else { overlay = null; showTab(TAB_BOTS); }
        }));
        head.addView(spacer(10));
        head.addView(text("Create Bot", 17, Ui.text(this), true));
        col.addView(head);
        col.addView(pad(text(wizardStep == 1
                        ? "Choose the platform for your bot."
                        : wizardStep == 2
                        ? "Choose the programming language."
                        : "Name your bot and confirm the template.",
                12, Ui.muted(this), false), 0, 6, 0, 10));
        col.addView(stepIndicator());
        if (wizardStep == 1) col.addView(wizardPlatformStep());
        else if (wizardStep == 2) col.addView(wizardLanguageStep());
        else col.addView(wizardConfirmStep());
        return scrollOf(col);
    }

    private View stepIndicator() {
        LinearLayout r = row();
        String[] labels = {"1  Platform", "2  Language", "3  Create"};
        for (int i = 0; i < labels.length; i++) {
            final int step = i + 1;
            Button b = chipBtn(labels[i], wizardStep == step, v -> {
                if (step < wizardStep) { wizardStep = step; showOverlay("create"); }
            });
            r.addView(b, weightLp(36));
            if (i < labels.length - 1) r.addView(spacer(6));
        }
        LinearLayout wrap = column();
        wrap.setPadding(0, 0, 0, dp(12));
        wrap.addView(r);
        return wrap;
    }

    private View wizardPlatformStep() {
        LinearLayout col = column();
        LinearLayout big = row();
        big.addView(platformCard("Telegram", "Bots for Telegram chats and channels."),
                weightLp(132));
        big.addView(spacer(10));
        big.addView(platformCard("Discord", "Bots for Discord servers and channels."),
                weightLp(132));
        col.addView(big);

        LinearLayout small = row();
        small.setPadding(0, dp(10), 0, 0);
        small.addView(smallOptionCard("Custom", "Custom / Other", "Any other service or task."),
                weightLp(64));
        small.addView(spacer(10));
        small.addView(smallOptionCard("Import", "Import Existing", "Import a bot file or .zip."),
                weightLp(64));
        col.addView(small);

        LinearLayout note = card();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        note.setLayoutParams(lp);
        note.addView(text("Your bot will run locally on this phone. "
                + "You will add its token securely in the Env tab after creation.",
                12, Ui.muted(this), false));
        col.addView(note);
        return col;
    }

    private View platformCard(String platform, String desc) {
        boolean selected = platform.equals(wizPlatform);
        LinearLayout c = column();
        c.setGravity(Gravity.CENTER);
        c.setPadding(dp(12), dp(14), dp(12), dp(12));
        c.setBackground(Ui.selectableCardBg(this, selected));
        c.addView(new Ui.PlatformIconView(this, platform),
                new LinearLayout.LayoutParams(dp(54), dp(54)));
        TextView name = text(platform + (selected ? "  ✓" : ""), 15, Ui.text(this), true);
        name.setGravity(Gravity.CENTER);
        name.setPadding(0, dp(8), 0, 0);
        c.addView(name);
        TextView d = text(desc, 11, Ui.muted(this), false);
        d.setGravity(Gravity.CENTER);
        d.setPadding(0, dp(3), 0, 0);
        c.addView(d);
        c.setOnClickListener(v -> {
            wizPlatform = platform;
            wizardStep = 2;
            showOverlay("create");
        });
        return c;
    }

    private View smallOptionCard(String icon, String title, String desc) {
        boolean selected = icon.equals(wizPlatform);
        LinearLayout c = row();
        c.setGravity(Gravity.CENTER_VERTICAL);
        c.setPadding(dp(10), dp(8), dp(10), dp(8));
        c.setBackground(Ui.selectableCardBg(this, selected));
        c.addView(new Ui.PlatformIconView(this, icon),
                new LinearLayout.LayoutParams(dp(34), dp(34)));
        LinearLayout mid = column();
        mid.setPadding(dp(8), 0, 0, 0);
        TextView name = text(title + (selected ? "  ✓" : ""), 13, Ui.text(this), true);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        mid.addView(name);
        TextView d = text(desc, 11, Ui.muted(this), false);
        d.setSingleLine(true);
        d.setEllipsize(TextUtils.TruncateAt.END);
        mid.addView(d);
        c.addView(mid, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        c.setOnClickListener(v -> {
            if ("Import".equals(icon)) { importBot(); return; }
            wizPlatform = icon;
            wizardStep = 2;
            showOverlay("create");
        });
        return c;
    }

    private View wizardLanguageStep() {
        LinearLayout col = column();
        LinearLayout container = card();
        container.addView(text("LANGUAGE", 11, Ui.accent(), true));
        String[][] langs = {
                {"python", "Python", "Recommended. Runs locally with pip packages.", "Ready"},
                {"node", "JavaScript", "Node.js 18 with npm packages.", "Ready"},
                {"typescript", "TypeScript", "Typed JavaScript, transpiled on this phone.", "Ready"},
                {"java", "Java", "Dex jar bots with Maven libraries.", "Ready"},
                {"php", "PHP", PhpRunner.isAvailable(this)
                        ? "Bundled PHP CLI with Composer support."
                        : "PHP is not bundled in this APK for this device.",
                        PhpRunner.isAvailable(this) ? "Ready" : "Not in this APK"},
                {"go", "Go", "Prebuilt Android binary named bot. Source needs cross-compile.", "Ready"}};
        for (String[] lang : langs) {
            container.addView(languageRow(lang[0], lang[1], lang[2], lang[3]));
        }
        col.addView(container);
        LinearLayout nav = row();
        nav.setPadding(0, dp(12), 0, 0);
        nav.addView(ghostBtn("Back", v -> { wizardStep = 1; showOverlay("create"); }),
                weightLp());
        nav.addView(spacer(8));
        nav.addView(primaryBtn("Continue", v -> { wizardStep = 3; showOverlay("create"); }),
                weightLp());
        col.addView(nav);
        return col;
    }

    private View languageRow(String language, String name, String desc, String status) {
        boolean selected = language.equals(wizLanguage);
        LinearLayout r = row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(10), dp(8), dp(10), dp(8));
        r.setBackground(Ui.selectableCardBg(this, selected));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(60));
        lp.topMargin = dp(8);
        r.setLayoutParams(lp);
        r.addView(new Ui.LanguageIconView(this, language),
                new LinearLayout.LayoutParams(dp(38), dp(38)));
        LinearLayout mid = column();
        mid.setPadding(dp(10), 0, dp(6), 0);
        TextView title = text(name + (selected ? "  ✓" : ""), 14, Ui.text(this), true);
        title.setSingleLine(true);
        mid.addView(title);
        TextView d = text(desc, 11, Ui.muted(this), false);
        d.setSingleLine(true);
        d.setEllipsize(TextUtils.TruncateAt.END);
        mid.addView(d);
        r.addView(mid, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView pill = text(status, 10,
                "Ready".equals(status) ? Ui.onAccent() : Ui.muted(this), true);
        pill.setPadding(dp(8), dp(4), dp(8), dp(4));
        pill.setBackground(Ui.round(this,
                "Ready".equals(status) ? Ui.accent() : Ui.border(this), 12));
        r.addView(pill);
        r.setOnClickListener(v -> { wizLanguage = language; showOverlay("create"); });
        return r;
    }

    private String languageLabelFor(String language) {
        if ("node".equals(language)) return "JavaScript";
        if ("typescript".equals(language)) return "TypeScript";
        if ("java".equals(language)) return "Java";
        if ("php".equals(language)) return "PHP";
        if ("go".equals(language)) return "Go";
        return "Python";
    }

    private String templateDescription() {
        String key = wizPlatform + "/" + wizLanguage;
        switch (key) {
            case "Telegram/python": return "Telegram template using python-telegram-bot with polling. Set BOT_TOKEN in the Env tab.";
            case "Telegram/node": return "Telegram template using Telegraf. Install telegraf in the Pkgs tab, then set BOT_TOKEN in the Env tab.";
            case "Telegram/typescript": return "Telegram TypeScript template using Telegraf. Install telegraf in the Pkgs tab, then set BOT_TOKEN in the Env tab.";
            case "Discord/python": return "Discord template using discord.py. Install discord.py in the Pkgs tab, then set BOT_TOKEN in the Env tab.";
            case "Discord/node": return "Discord template using discord.js. Install discord.js in the Pkgs tab, then set BOT_TOKEN in the Env tab.";
            case "Discord/typescript": return "Discord TypeScript template using discord.js. Install discord.js in the Pkgs tab, then set BOT_TOKEN in the Env tab.";
            default:
                if ("java".equals(wizLanguage)) return "Java bot. Import a dex jar (bot.jar with classes.dex) to run it, and set BOT_TOKEN in the Env tab.";
                if ("php".equals(wizLanguage))
                    return PhpRunner.isAvailable(this)
                            ? "PHP template with long polling. Composer packages install on first start. Set BOT_TOKEN in the Env tab."
                            : "PHP is not bundled in this APK for this device; files will be saved. Set BOT_TOKEN in the Env tab.";
                if ("go".equals(wizLanguage))
                    return "Go source template. Cross-compile to a binary named bot (see README.md in the bot folder), then import it. Set BOT_TOKEN in the Env tab.";
                return "Custom echo template with local storage. Set BOT_TOKEN in the Env tab if your service requires one.";
        }
    }

    private View wizardConfirmStep() {
        LinearLayout col = column();
        LinearLayout summary = card();
        summary.addView(text("TEMPLATE", 11, Ui.accent(), true));
        LinearLayout r = row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(10), 0, 0);
        r.addView(new Ui.PlatformIconView(this, wizPlatform),
                new LinearLayout.LayoutParams(dp(42), dp(42)));
        r.addView(spacer(8));
        r.addView(new Ui.LanguageIconView(this, wizLanguage),
                new LinearLayout.LayoutParams(dp(38), dp(38)));
        LinearLayout mid = column();
        mid.setPadding(dp(10), 0, 0, 0);
        mid.addView(text(wizPlatform + "  ·  " + languageLabelFor(wizLanguage),
                14, Ui.text(this), true));
        mid.addView(text(BotStore.mainFileName(wizLanguage) + "  ·  BOT_TOKEN in Env tab",
                11, Ui.muted(this), false));
        r.addView(mid, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        summary.addView(r);
        summary.addView(pad(text(templateDescription(), 12, Ui.muted(this), false),
                0, 10, 0, 0));
        col.addView(summary);

        LinearLayout nameCard = card();
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = dp(12);
        nameCard.setLayoutParams(nlp);
        nameCard.addView(text("BOT NAME", 11, Ui.accent(), true));
        EditText input = editorBox();
        String defName = "Telegram".equals(wizPlatform) ? "Telegram Bot"
                : "Discord".equals(wizPlatform) ? "Discord Bot" : "My Bot";
        input.setText(wizName.isEmpty() ? defName : wizName);
        input.setSingleLine(true);
        input.setSelectAllOnFocus(true);
        input.setGravity(Gravity.CENTER_VERTICAL);
        input.setTypeface(Typeface.DEFAULT);
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        ilp.topMargin = dp(8);
        nameCard.addView(input, ilp);
        col.addView(nameCard);

        LinearLayout nav = row();
        nav.setPadding(0, dp(12), 0, 0);
        nav.addView(ghostBtn("Back", v -> {
            wizName = input.getText().toString();
            wizardStep = 2;
            showOverlay("create");
        }), weightLp());
        nav.addView(spacer(8));
        nav.addView(primaryBtn("Create Bot", v -> {
            try {
                String name = input.getText().toString().trim();
                if (name.isEmpty()) name = defName;
                String template = BotStore.templateFor(wizPlatform, wizLanguage);
                String code = "java".equals(wizLanguage) ? ""
                        : BotStore.templateCode(template);
                BotStore.Bot bot = BotStore.create(this, name, wizPlatform,
                        template, wizLanguage, code);
                if ("java".equals(wizLanguage)) {
                    BotStore.writeText(new File(bot.dir, "README.txt"),
                            BotStore.templateCode(template));
                }
                BotStore.addStructuredTemplate(bot);
                LogStore.add(bot.id, "OK", "Bot created: " + wizPlatform
                        + " / " + languageLabelFor(wizLanguage));
                ActivityLog.record(this, "bot_created", bot.id,
                        bot.name + " (" + wizPlatform + "/" + wizLanguage + ")");
                BackupManager.scheduleAutoBackup(this);
                overlay = null;
                detailTab = 0;
                openDetail(bot.id);
            } catch (Exception e) {
                toast("Create failed: " + e.getMessage());
            }
        }), weightLp());
        col.addView(nav);
        return col;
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
        boolean active = BotEngine.isRunning(b.id)
                || BotEngine.isStarting(b.id) || BotEngine.isRestarting(b.id);
        boolean stoppingOnly = BotEngine.isStopping(b.id) && !active;
        boolean running = active || stoppingOnly;
        head.addView(new Ui.BotAvatarView(this, b.platform, running),
                new LinearLayout.LayoutParams(dp(40), dp(40)));
        LinearLayout mid = column();
        mid.setPadding(dp(10), 0, 0, 0);
        mid.addView(text(b.name, 16, Ui.text(this), true));
        mid.addView(text(b.platform + " · " + b.languageLabel() + " · "
                + BotEngine.statusText(b.id).toUpperCase(Locale.US)
                + (BotEngine.isRunning(b.id) ? " " + BotEngine.uptimeText(b.id) : ""),
                13, running ? Ui.accent() : Ui.muted(this), false));
        head.addView(mid, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        col.addView(head);

        LinearLayout controls = row();
        controls.setPadding(0, dp(12), 0, 0);
        if (active) {
            controls.addView(ghostBtn("Stop", v -> { BotEngine.stop(this, b); refreshSoon(); }), weightLp());
            controls.addView(spacer(8));
            controls.addView(ghostBtn("Restart", v -> { BotEngine.restart(this, b); refreshSoon(); }), weightLp());
        } else if (stoppingOnly) {
            controls.addView(primaryBtn("Start Bot", v -> { BotEngine.start(this, b); refreshSoon(); }), weightLp());
            controls.addView(spacer(8));
            controls.addView(ghostBtn("Stop", v -> { BotEngine.stop(this, b); refreshSoon(); }), weightLp());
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
            tabRow.addView(btn, weightLp(36));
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


    // ------------------------------------------------------------------ health

    private View homeHealthCard() {
        LinearLayout c = card();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        c.setLayoutParams(lp);
        c.addView(text("BOT HEALTH", 12, Ui.accent(), true));
        homeHealthView = text("", 13, Ui.text(this), false);
        c.addView(pad(homeHealthView, 0, 6, 0, 0));
        updateHomeHealth();
        return c;
    }

    private void updateHomeHealth() {
        if (homeHealthView == null || !homeHealthView.isShown()
                && detailBotId != null) return;
        try {
            List<BotStore.Bot> bots = BotStore.list(this);
            if (bots.isEmpty()) {
                homeHealthView.setText("No bots yet. Create a bot to see "
                        + "its health here.");
                return;
            }
            int healthy = 0, warning = 0, critical = 0, errors = 0;
            for (BotStore.Bot b : bots) {
                HealthMonitor.Snapshot snap = HealthMonitor.snapshot(this, b);
                if ("Critical".equals(snap.state)) critical++;
                else if ("Warning".equals(snap.state)) warning++;
                else healthy++;
                errors += snap.logErrorsLastHour;
            }
            homeHealthView.setText(bots.size() + " bot(s) · "
                    + BotEngine.runningCount() + " running · "
                    + healthy + " Healthy · " + warning + " Warning · "
                    + critical + " Critical\n"
                    + errors + " error log line(s) in the last hour · "
                    + "Network " + HealthMonitor.networkText(this)
                    + " · Battery " + HealthMonitor.batteryText(this)
                    + "\nOpen a bot Overview for its full health card.");
        } catch (Exception ignored) {}
    }

    private static final String[] HEALTH_LABELS = {
            "Status", "Uptime", "Starts", "Restarts", "Crashes",
            "Last crash", "Memory", "Bot storage", "Database",
            "Log lines", "Errors (1h)", "Battery", "Network"};

    private View healthCard(BotStore.Bot b) {
        healthBotId = b.id;
        healthValueViews.clear();
        LinearLayout c = card();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        c.setLayoutParams(lp);
        LinearLayout head = row();
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(text("HEALTH", 12, Ui.accent(), true),
                new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        healthStateView = text("", 13, Ui.accent(), true);
        head.addView(healthStateView);
        c.addView(head);
        healthReasonsView = text("", 12, Ui.muted(this), false);
        c.addView(pad(healthReasonsView, 0, 6, 0, 0));
        for (String label : HEALTH_LABELS) {
            LinearLayout r = row();
            r.setPadding(0, dp(7), 0, 0);
            r.addView(text(label, 13, Ui.muted(this), true),
                    new LinearLayout.LayoutParams(dp(110),
                            ViewGroup.LayoutParams.WRAP_CONTENT));
            TextView value = text("-", 13, Ui.text(this), false);
            healthValueViews.add(value);
            r.addView(value, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            c.addView(r);
        }
        c.addView(pad(text("Counters are recorded on this phone per bot "
                + "and survive app restart. Memory is a shared-process "
                + "estimate, labelled in the Memory row. Refreshes every "
                + "2 seconds while this card is visible.",
                11, Ui.muted(this), false), 0, 10, 0, 0));
        updateHealthCard(b);
        return c;
    }

    private void updateHealthCard(BotStore.Bot b) {
        if (healthStateView == null || !b.id.equals(healthBotId)) return;
        try {
            HealthMonitor.Snapshot s = HealthMonitor.snapshot(this, b);
            healthStateView.setText(s.state);
            healthStateView.setTextColor(s.stateColor());
            StringBuilder reasons = new StringBuilder();
            for (String reason : s.reasons) {
                if (reasons.length() > 0) reasons.append("\n");
                reasons.append(reason);
            }
            healthReasonsView.setText(reasons.toString());
            String lastCrash = s.lastCrashAt > 0
                    ? new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                            Locale.US).format(new java.util.Date(s.lastCrashAt))
                        + (s.lastCrashReason.isEmpty() ? ""
                            : "\n" + LogStore.mask(s.lastCrashReason))
                    : "None recorded";
            String memory;
            if (s.nodeBot && s.nodePssKb > 0) {
                memory = "Node process PSS "
                        + HealthMonitor.mbText(s.nodePssKb)
                        + " (shared by Node bots)";
            } else if (s.running && s.sharePssKb > 0) {
                memory = "App process PSS "
                        + HealthMonitor.mbText(s.appPssKb)
                        + " · approx. " + HealthMonitor.mbText(s.sharePssKb)
                        + " share (" + Math.max(1, s.runningBots)
                        + " running)";
            } else {
                memory = "Not running · app process PSS "
                        + HealthMonitor.mbText(s.appPssKb);
            }
            String[] values = {
                    s.status,
                    s.uptimeText,
                    String.valueOf(s.starts),
                    String.valueOf(s.restarts),
                    String.valueOf(s.crashes),
                    lastCrash,
                    memory,
                    BotStore.humanSize(s.storageBytes) + " total",
                    "data.db · " + BotStore.humanSize(s.dbBytes),
                    s.logLines + " (in memory)",
                    String.valueOf(s.logErrorsLastHour),
                    s.batteryPct < 0 ? "-"
                            : s.batteryPct + "%"
                            + (s.charging ? " · Charging" : ""),
                    s.network};
            for (int i = 0; i < values.length
                    && i < healthValueViews.size(); i++) {
                healthValueViews.get(i).setText(values[i]);
            }
        } catch (Exception ignored) {}
    }

    /** Formal crash card with copyable error, or null if no crash recorded. */
    private View crashCard(BotStore.Bot b) {
        String[] crash = BotEngine.lastCrash(this, b.id);
        if (crash == null) return null;
        long at = 0;
        try { at = Long.parseLong(crash[0]); } catch (Exception ignored) {}
        String when = at > 0
                ? new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                        Locale.US).format(new java.util.Date(at))
                : "unknown time";
        String[] lines = crash[1].split("\n");
        String summary = lines.length > 0 ? lines[lines.length - 1] : crash[1];
        LinearLayout card = card();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        card.setLayoutParams(lp);
        card.addView(text("LAST CRASH", 12, 0xFFF87171, true));
        card.addView(pad(text(when + "\n" + LogStore.mask(summary),
                13, Ui.text(this), false), 0, 6, 0, 0));
        CrashAnalyzer.Fix fix = CrashAnalyzer.analyze(crash[1], b.language);
        card.addView(pad(text("AUTO-FIX · " + fix.title, 12,
                Ui.accent(), true), 0, 12, 0, 0));
        card.addView(pad(text(fix.explanation, 13, Ui.text(this), false),
                0, 6, 0, 0));
        LinearLayout fixRow = row();
        fixRow.setPadding(0, dp(10), 0, 0);
        fixRow.addView(primaryBtn(fix.actionLabel,
                v -> runCrashFix(b, fix)), weightLp());
        if (CrashAnalyzer.ACT_COPY_ERROR.equals(fix.action)) {
            fixRow.addView(spacer(8));
            fixRow.addView(ghostBtn("Report Bug", v -> showOverlay("report")),
                    weightLp());
        }
        card.addView(fixRow);
        LinearLayout row = row();
        row.setPadding(0, dp(8), 0, 0);
        row.addView(ghostBtn("Copy error", v -> copyText(errorReportText(b))),
                weightLp());
        row.addView(spacer(8));
        row.addView(ghostBtn("View logs", v -> {
            logsBotFilter = b.id;
            logsLevelFilter = "Errors";
            detailBotId = null;
            showTab(TAB_LOGS);
        }), weightLp());
        card.addView(row);
        return card;
    }


    /** Run the auto-fix action chosen by CrashAnalyzer. */
    private void runCrashFix(BotStore.Bot b, CrashAnalyzer.Fix fix) {
        switch (fix.action) {
            case CrashAnalyzer.ACT_PIP_INSTALL:
                installWithDialog(b, fix.packageName, true);
                break;
            case CrashAnalyzer.ACT_NPM_INSTALL:
                installWithDialog(b, fix.packageName, false);
                break;
            case CrashAnalyzer.ACT_OPEN_ENV:
                detailTab = 2;
                openDetail(b.id);
                break;
            case CrashAnalyzer.ACT_OPEN_EDITOR:
                pendingEditorBotId = b.id;
                pendingEditorRel = fix.file == null || fix.file.isEmpty()
                        ? null : fix.file;
                pendingEditorLine = fix.line;
                detailTab = 1;
                openDetail(b.id);
                break;
            case CrashAnalyzer.ACT_OPEN_FILES:
                detailTab = 3;
                openDetail(b.id);
                break;
            case CrashAnalyzer.ACT_RESTART_CLEAN:
            case CrashAnalyzer.ACT_RETRY:
                BotEngine.restart(this, b);
                toast("Restarting " + b.name + " cleanly.");
                if (b.id.equals(detailBotId)) refreshSoon();
                else showTab(TAB_LOGS);
                break;
            case CrashAnalyzer.ACT_REPORT_BUG:
                showOverlay("report");
                break;
            default:
                copyText(errorReportText(b));
                break;
        }
        ActivityLog.record(this, "crash_fix", b.id,
                fix.kind + " " + fix.action);
    }

    /**
     * Install one package from a crash fix, with live status and a
     * Restart action when done. Uses the same verified installers as
     * the Pkgs tab; nothing is faked if the install fails.
     */
    private void installWithDialog(BotStore.Bot b, String spec, boolean pip) {
        if (!beginPackageInstall(null)) return;
        TextView status = text("Installing " + spec + "...", 13,
                Ui.text(this), false);
        LinearLayout wrap = column();
        wrap.setPadding(dp(20), dp(8), dp(20), 0);
        wrap.addView(status);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(pip ? "Install Python package"
                        : "Install npm package")
                .setView(wrap)
                .setPositiveButton("Restart bot", (d, w) -> {
                    BotEngine.restart(this, b);
                    toast("Restarting " + b.name);
                    if (b.id.equals(detailBotId)) refreshSoon();
                })
                .setNegativeButton("Close", null)
                .create();
        dialog.show();
        Button restartBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (restartBtn != null) restartBtn.setEnabled(false);
        new Thread(() -> {
            try {
                if (pip) {
                    PipInstaller.install(b.dir, spec, pipProgress(b, status));
                } else {
                    NpmInstaller.install(b.dir, spec, npmProgress(b, status));
                }
                ActivityLog.record(this, "package_installed", b.id,
                        (pip ? "pip " : "npm ") + spec + " (crash fix)");
                BackupManager.scheduleAutoBackup(this);
                handler.post(() -> {
                    if (!uiAlive()) return;
                    status.setText("Installed " + spec
                            + ". Restart the bot to use it.");
                    if (restartBtn != null) restartBtn.setEnabled(true);
                });
            } catch (Throwable e) {
                String msg = installErrorText(e);
                LogStore.add(b.id, "ERROR", msg);
                handler.post(() -> {
                    if (!uiAlive()) return;
                    status.setText("Install failed: " + msg);
                    if (pip) pipErrorDialog(b, spec, status, e);
                });
            } finally {
                endPackageInstall();
            }
        }, pip ? "leafhost-pip" : "leafhost-npm").start();
    }

    /**
     * Auto-fix card for the Logs tab, based on the latest error block
     * for the current filter (or the bot that produced the latest
     * error when showing all bots). Null when there is no error.
     */
    private View logsCrashFixCard() {
        List<LogStore.Entry> block = LogStore.latestErrorBlock(logsBotFilter);
        String botId = logsBotFilter;
        String errorText;
        if (!block.isEmpty()) {
            if (botId == null) botId = block.get(block.size() - 1).botId;
            StringBuilder sb = new StringBuilder();
            for (LogStore.Entry e : block) {
                sb.append(e.displayMessage()).append('\n');
            }
            errorText = sb.toString();
        } else if (botId != null) {
            String[] crash = BotEngine.lastCrash(this, botId);
            if (crash == null) return null;
            errorText = crash[1];
        } else {
            return null;
        }
        BotStore.Bot b = botId == null ? null : BotStore.get(this, botId);
        if (b == null) return null;
        CrashAnalyzer.Fix fix = CrashAnalyzer.analyze(errorText, b.language);
        LinearLayout c = card();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        c.setLayoutParams(lp);
        c.addView(text("AUTO-FIX · " + b.name + " · " + fix.title, 12,
                Ui.accent(), true));
        c.addView(pad(text(fix.explanation, 13, Ui.text(this), false),
                0, 6, 0, 0));
        LinearLayout r = row();
        r.setPadding(0, dp(10), 0, 0);
        r.addView(primaryBtn(fix.actionLabel, v -> runCrashFix(b, fix)),
                weightLp());
        if (CrashAnalyzer.ACT_COPY_ERROR.equals(fix.action)) {
            r.addView(spacer(8));
            r.addView(ghostBtn("Report Bug", v -> showOverlay("report")),
                    weightLp());
        }
        c.addView(r);
        return c;
    }

    /**
     * Copyable formal error report: bot, time, LeafHost/Python/ABI
     * versions, the latest error block (or last recorded crash), and
     * the most recent log lines. Secrets are masked.
     */
    private String errorReportText(BotStore.Bot onlyBot) {
        String botId = onlyBot != null ? onlyBot.id : logsBotFilter;
        BotStore.Bot bot = onlyBot != null ? onlyBot
                : (botId != null ? BotStore.get(this, botId) : null);
        StringBuilder sb = new StringBuilder();
        sb.append("LeafHost error report\n");
        sb.append("Bot: ").append(bot != null ? bot.name : "All bots").append('\n');
        sb.append("Time: ").append(new java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(new java.util.Date())).append('\n');
        sb.append("LeafHost: V0.6.1\n");
        sb.append("Python: ").append(BuildConfig.PYTHON_VERSION).append('\n');
        sb.append("Device ABI: ")
                .append(Build.SUPPORTED_ABIS.length > 0
                        ? Build.SUPPORTED_ABIS[0] : "unknown")
                .append(" (APK: ").append(BuildConfig.LEAFHOST_ABIS)
                .append(")\n");
        sb.append("Android: ").append(Build.VERSION.RELEASE)
                .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n");
        java.util.List<LogStore.Entry> block = LogStore.latestErrorBlock(botId);
        sb.append("\nError:\n");
        if (!block.isEmpty()) {
            for (LogStore.Entry e : block) {
                sb.append(e.timeText()).append(' ').append(e.level)
                        .append(' ').append(LogStore.mask(e.displayMessage()))
                        .append('\n');
            }
        } else if (bot != null && BotEngine.lastCrash(this, bot.id) != null) {
            sb.append(LogStore.mask(BotEngine.lastCrash(this, bot.id)[1]))
                    .append('\n');
        } else {
            sb.append("No error has been recorded for this bot.\n");
        }
        sb.append("\nRecent logs:\n");
        for (LogStore.Entry e : LogStore.lastEntries(botId, 50)) {
            sb.append(e.timeText()).append(' ').append(e.level).append(' ');
            if (botId == null) sb.append('[').append(botName(e.botId)).append("] ");
            sb.append(LogStore.mask(e.displayMessage())).append('\n');
        }
        return sb.toString();
    }

    private String botName(String botId) {
        if (botId == null || "leafhost".equals(botId)
                || "system".equals(botId)) return "LeafHost";
        BotStore.Bot b = BotStore.get(this, botId);
        return b != null ? b.name : botId;
    }

    private View overview(BotStore.Bot b) {
        LinearLayout col = column();
        LinearLayout info = card();
        info.addView(text("OVERVIEW", 12, Ui.accent(), true));
        info.addView(infoLine("Platform", b.platform));
        info.addView(infoLine("Language", b.languageLabel()));
        info.addView(infoLine("Entry file", b.entry == null ? b.mainFile().getName() : b.entry));
        info.addView(infoLine("Runtime", "python".equals(b.language) ? "Python " + BuildConfig.PYTHON_VERSION + " (local, pip in Pkgs tab)"
                : "node".equals(b.language) ? "Node.js 18 (local, stdlib)"
                : "typescript".equals(b.language) ? "TypeScript via Sucrase on Node.js 18"
                : "java".equals(b.language) ? "Java dex jar (classes.dex)"
                : "php".equals(b.language) ? (PhpRunner.isAvailable(this)
                        ? "PHP CLI (bundled, Composer supported)"
                        : "PHP not bundled in this APK for this device")
                : "go".equals(b.language) ? (GoRunner.hasBinary(b)
                        ? "Go prebuilt Android binary (system linker)"
                        : "Go source only - cross-compile to a binary named bot")
                : b.languageLabel()));
        info.addView(infoLine("Folder", "bots/" + b.id));
        info.addView(infoLine("Database", "data.db · " + BotStore.humanSize(b.dbFile().length())));
        info.addView(infoLine("Storage", BotStore.humanSize(BotStore.dirSize(b.dir)) + " total"));
        info.addView(infoLine("Status", BotEngine.statusText(b.id)
                + (BotEngine.isRunning(b.id)
                    ? " · uptime " + BotEngine.uptimeText(b.id) : "")));
        String stopReason = BotEngine.state(b.id).lastStopReason;
        if (stopReason != null && !stopReason.isEmpty()
                && !BotEngine.isRunning(b.id)) {
            info.addView(infoLine("Last stop", stopReason));
        }
        col.addView(info);
        col.addView(healthCard(b));
        View crashCard = crashCard(b);
        if (crashCard != null) col.addView(crashCard);
        col.addView(WebhookManager.card(this, b, () -> openDetail(b.id)));
        col.addView(SiteManager.card(this, b, () -> openDetail(b.id)));

        LinearLayout entryRow = row();
        entryRow.setPadding(0, dp(12), 0, 0);
        entryRow.addView(ghostBtn("Entry file: "
                + (b.entry == null ? b.mainFile().getName() : b.entry)
                + "  (select to change)", v -> chooseEntry(b)), weightLp());
        col.addView(entryRow);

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

        col.addView(pad(text("Recent Logs", 15, Ui.text(this), true), 0, 16, 0, 8));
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
        actions.addView(ghostBtn("Export / Share backup", v -> exportOptions(b)), weightLp());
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
        // Crash auto-fix can target a specific file + line; otherwise
        // the entry file is edited as before.
        String rel = b.entry == null || b.entry.isEmpty()
                ? b.mainFile().getName() : b.entry;
        if (b.id.equals(pendingEditorBotId) && pendingEditorRel != null
                && BotStore.safeResolve(b, pendingEditorRel) != null
                && BotStore.safeResolve(b, pendingEditorRel).isFile()) {
            rel = pendingEditorRel;
        }
        final String editRel = rel;
        final File editFile = BotStore.safeResolve(b, editRel) != null
                ? BotStore.safeResolve(b, editRel) : b.mainFile();
        LinearLayout col = column();
        col.addView(pad(text(editRel + " \u2014 edit and save. Restart the bot to apply changes. "
                + ("python".equals(b.language)
                    ? "Use LEAFHOST_STOP / BOT_ENV in code (see templates)."
                    : "Use leafhost.env() / leafhost.shouldStop() in code (see templates).")
                + " Syntax is checked on save ("
                + ("python".equals(b.language)
                    ? "real Python compile, code is not run"
                    : "basic bracket/string check") + ").",
                13, Ui.muted(this), false), 0, 6, 0, 8));
        String initial;
        try { initial = "java".equals(b.language) && editRel.endsWith(".jar")
                ? "// Java dex jar bot. Import a new bot.jar to update."
                : BotStore.readText(editFile); }
        catch (Exception e) { initial = "// could not read code: " + e.getMessage(); }
        CodeEditor editor = new CodeEditor(this,
                CodeEditor.languageForFileName(editRel), initial);
        col.addView(editor, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(520)));
        if (b.id.equals(pendingEditorBotId) && pendingEditorLine > 0) {
            final int line = pendingEditorLine;
            editor.post(() -> {
                editor.setErrorLine(line);
                editor.goToLine(line);
            });
            pendingEditorLine = 0;
            pendingEditorRel = null;
            pendingEditorBotId = null;
        }
        LinearLayout btns = row();
        btns.setPadding(0, dp(10), 0, 0);
        btns.addView(primaryBtn("Save Code", v ->
                saveCode(b, editFile, editRel, editor, false)), weightLp());
        btns.addView(spacer(8));
        btns.addView(ghostBtn("Save + Restart", v ->
                saveCode(b, editFile, editRel, editor, true)), weightLp());
        col.addView(btns);
        return col;
    }

    /**
     * Save with syntax check first. Python compile runs off the UI
     * thread with a 3 second guard so a busy bot holding the Python
     * interpreter can never freeze saving; on timeout the save proceeds
     * and says the check was skipped. A failed check offers the error
     * line, Save anyway, or Cancel - the user's code is never blocked.
     */
    private void saveCode(BotStore.Bot b, File file, String rel,
                          CodeEditor editor, boolean restartAfter) {
        String code = editor.getText();
        String lang = CodeEditor.languageForFileName(rel);
        if (!"python".equals(lang)) {
            CodeEditor.SyntaxResult result =
                    CodeEditor.checkSyntax(code, lang, rel);
            if (result.ok) {
                writeCode(b, file, rel, editor, restartAfter);
            } else {
                syntaxErrorDialog(b, file, rel, editor, restartAfter, result);
            }
            return;
        }
        toast("Checking Python syntax...");
        final boolean[] done = {false};
        new Thread(() -> {
            CodeEditor.SyntaxResult result =
                    CodeEditor.checkSyntax(code, lang, rel);
            handler.post(() -> {
                if (done[0]) return;
                done[0] = true;
                if (result.ok) {
                    writeCode(b, file, rel, editor, restartAfter);
                } else {
                    syntaxErrorDialog(b, file, rel, editor,
                            restartAfter, result);
                }
            });
        }, "leafhost-syntax-check").start();
        handler.postDelayed(() -> {
            if (done[0]) return;
            done[0] = true;
            toast("Syntax check timed out (bot busy). Saving without it.");
            writeCode(b, file, rel, editor, restartAfter);
        }, 3000);
    }

    private void syntaxErrorDialog(BotStore.Bot b, File file, String rel,
                                   CodeEditor editor, boolean restartAfter,
                                   CodeEditor.SyntaxResult result) {
        if (result.line > 0) editor.setErrorLine(result.line);
        new AlertDialog.Builder(this)
                .setTitle("Syntax check failed")
                .setMessage(rel + (result.line > 0
                        ? " line " + result.line : "")
                        + " (" + result.method + ")\n\n"
                        + LogStore.mask(result.message)
                        + "\n\nThe file was not saved yet.")
                .setPositiveButton(result.line > 0
                        ? "Go to line " + result.line : "Fix code",
                        (d, w) -> {
                            if (result.line > 0) editor.goToLine(result.line);
                        })
                .setNeutralButton("Save anyway", (d, w) ->
                        writeCode(b, file, rel, editor, restartAfter))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void writeCode(BotStore.Bot b, File file, String rel,
                           CodeEditor editor, boolean restartAfter) {
        try {
            BotStore.writeText(file, editor.getText());
            TokenMigrator.Result moved = BotEngine.migrateTokens(b);
            if (moved.changed()) {
                editor.setText(BotStore.readText(file), true);
                toast("Hardcoded secret moved to the bot environment (.env).");
            } else {
                editor.markClean();
                editor.setErrorLine(0);
                toast(restartAfter ? "Saved. Restarting bot." : "Code saved.");
            }
            LogStore.add(b.id, "OK", rel + " saved.");
            ActivityLog.record(this, "file_saved", b.id, rel);
            BackupManager.scheduleAutoBackup(this);
            if (restartAfter) {
                BotEngine.restart(this, b);
                refreshSoon();
            }
        } catch (Exception e) {
            toast("Save failed: " + e.getMessage());
        }
    }

    private View envEditor(BotStore.Bot b) {
        LinearLayout col = column();
        col.addView(pad(text("Environment variables, KEY=VALUE per line (.env). "
                + "Stored app-private on this phone only, masked in logs, "
                + "and never uploaded by LeafHost. A token pasted directly "
                + "into bot code is moved here automatically.",
                13, Ui.muted(this), false), 0, 6, 0, 8));
        String initial;
        try { initial = BotStore.readText(new File(b.dir, "env.properties")); }
        catch (Exception e) { initial = ""; }
        CodeEditor editor = new CodeEditor(this, "env", initial);
        col.addView(editor, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(340)));
        LinearLayout btns = row();
        btns.setPadding(0, dp(10), 0, 0);
        btns.addView(primaryBtn("Save Env", v -> {
            try {
                BotStore.writeText(new File(b.dir, "env.properties"), editor.getText());
                BotStore.writeText(new File(b.dir, ".env"), editor.getText());
                editor.markClean();
                LogStore.add(b.id, "OK", "Environment saved. Values are hidden.");
                ActivityLog.record(this, "env_saved", b.id, "values hidden");
                toast("Environment saved. Restart the bot to apply.");
            } catch (Exception e) { toast("Save failed: " + e.getMessage()); }
        }), weightLp());
        col.addView(btns);
        return col;
    }

    /** Pkgs header with the actual language logo. */
    private View pkgsHeader(BotStore.Bot b, String title) {
        LinearLayout r = row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, 0, 0, dp(8));
        r.addView(new Ui.LanguageIconView(this, b.language),
                new LinearLayout.LayoutParams(dp(34), dp(34)));
        LinearLayout mid = column();
        mid.setPadding(dp(10), 0, 0, 0);
        mid.addView(text(title, 15, Ui.text(this), true));
        mid.addView(text(b.platform + " · " + b.languageLabel(), 11,
                Ui.muted(this), false));
        r.addView(mid, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        r.addView(new Ui.PlatformIconView(this, b.platform),
                new LinearLayout.LayoutParams(dp(30), dp(30)));
        return r;
    }

    private View pythonPackagesView(BotStore.Bot b) {
        LinearLayout col = column();
        col.addView(pkgsHeader(b, "Python packages (pip)"));
        TextView status = text("", 13, Ui.muted(this), false);
        col.addView(pad(text("Install Python packages for this bot (pip). Bundled already: "
                + "requests, httpx, aiohttp, python-telegram-bot, beautifulsoup4, "
                + "python-dotenv, schedule. Runtime install supports pure-Python "
                + "packages from PyPI with SHA-256 verification; native-only packages "
                + "must be bundled into LeafHost at build time. discord.py, Pyrogram "
                + "and Telethon install here (voice/crypto speedups unavailable). "
                + "aiogram cannot run yet because it needs native pydantic-core. "
                + "Restart the bot after installing.",
                13, Ui.muted(this), false), 0, 6, 0, 10));

        col.addView(text("BUNDLED (READY TO USE)", 12, Ui.accent(), true));
        String[] bundled = {"requests", "python-telegram-bot", "aiohttp", "httpx",
                "beautifulsoup4", "python-dotenv", "schedule"};
        LinearLayout bundledRow = null;
        for (int i = 0; i < bundled.length; i++) {
            if (i % 3 == 0) {
                bundledRow = row();
                bundledRow.setPadding(0, dp(6), 0, 0);
                col.addView(bundledRow);
            }
            final String pkg = bundled[i];
            bundledRow.addView(chipBtn(pkg + " \u2713", true,
                    v -> toast(pkg + " is bundled in LeafHost and ready to use")), weightLp(36));
            if (i % 3 < 2) bundledRow.addView(spacer(6));
        }
        fillChipRow(bundledRow, bundled.length);
        col.addView(pad(text("QUICK INSTALL", 12, Ui.accent(), true), 0, 14, 0, 0));
        String[] quick = {"discord.py", "pyrogram", "telethon",
                "apscheduler", "cachetools", "aiolimiter",
                "aiofiles", "pytz", "python-dateutil"};
        LinearLayout chipRow = null;
        for (int i = 0; i < quick.length; i++) {
            if (i % 3 == 0) {
                chipRow = row();
                chipRow.setPadding(0, dp(6), 0, 0);
                col.addView(chipRow);
            }
            final String pkg = quick[i];
            chipRow.addView(chipBtn(pkg, false, v -> runPipInstall(b, pkg, status)), weightLp(36));
            if (i % 3 < 2) chipRow.addView(spacer(6));
        }

        fillChipRow(chipRow, quick.length);
        LinearLayout inputRow = row();
        inputRow.setPadding(0, dp(14), 0, 0);
        EditText input = editorBox();
        input.setHint("package, name==1.2.3, name>=1.0");
        input.setSingleLine(true);
        inputRow.addView(input, new LinearLayout.LayoutParams(0, dp(44), 1));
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
            reqRow.addView(primaryBtn("Install requirements.txt",
                    v -> runPipRequirements(b, status)), weightLp());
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
        col.addView(pkgsHeader(b, b.languageLabel() + " packages"));
        col.addView(emptyCard("php".equals(b.language)
                ? "Composer packages live in vendor/. If composer.json is present without vendor/, LeafHost downloads Composer (SHA-256 verified) and installs packages automatically on first start. A zip that already contains vendor/ runs as-is."
                : "Go modules are compiled into your binary on a computer (see README.md in the bot folder). Import the prebuilt Android binary named bot; there is no on-phone Go compiler."));
        return col;
    }

    private NpmInstaller.Progress npmProgress(BotStore.Bot b, TextView status) {
        return (level, message) -> {
            LogStore.add(b.id, level, message);
            handler.post(() -> status.setText(message));
        };
    }

    private void runNpmInstall(BotStore.Bot b, String spec, TextView status) {
        if (!beginPackageInstall(status)) return;
        status.setText("Installing " + spec + "...");
        new Thread(() -> {
            try {
                NpmInstaller.install(b.dir, spec, npmProgress(b, status));
                ActivityLog.record(this, "package_installed", b.id, "npm " + spec);
                BackupManager.scheduleAutoBackup(this);
                handler.post(() -> {
                    if (!uiAlive()) return;
                    status.setText("Done: " + spec + ". Restart bot to use it.");
                    toast("Installed " + spec);
                    if (b.id.equals(detailBotId) && detailTab == 4) openDetail(b.id);
                });
            } catch (Throwable e) {
                String msg = installErrorText(e);
                LogStore.add(b.id, "ERROR", msg);
                handler.post(() -> {
                    if (uiAlive()) status.setText("Failed: " + msg);
                });
            } finally {
                endPackageInstall();
            }
        }, "leafhost-npm").start();
    }

    private View npmPackagesView(BotStore.Bot b) {
        LinearLayout col = column();
        col.addView(pkgsHeader(b, "npm packages"));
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
            chipRow.addView(chipBtn(pkg, false, v -> runNpmInstall(b, pkg, status)), weightLp(36));
            if (i % 3 < 2) chipRow.addView(spacer(6));
        }
        fillChipRow(chipRow, NpmInstaller.QUICK.length);
        LinearLayout inputRow = row();
        inputRow.setPadding(0, dp(14), 0, 0);
        EditText input = editorBox();
        input.setHint("package, name@1.2.3, name@^4.0.0");
        input.setSingleLine(true);
        inputRow.addView(input, new LinearLayout.LayoutParams(0, dp(44), 1));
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
                if (!beginPackageInstall(status)) return;
                status.setText("Installing package.json dependencies...");
                new Thread(() -> {
                    try {
                        int n = NpmInstaller.installPackageJson(b.dir, npmProgress(b, status));
                        ActivityLog.record(this, "package_installed", b.id, "npm package.json (" + n + ")");
                        handler.post(() -> {
                            if (!uiAlive()) return;
                            status.setText("Dependencies installed (" + n + "). Restart bot.");
                            if (b.id.equals(detailBotId) && detailTab == 4) openDetail(b.id);
                        });
                    } catch (Throwable e) {
                        String msg = installErrorText(e);
                        handler.post(() -> {
                            if (uiAlive()) status.setText("Failed: " + msg);
                        });
                    } finally {
                        endPackageInstall();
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
        col.addView(pkgsHeader(b, "Java libraries (Maven)"));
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
        inputRow.addView(input, new LinearLayout.LayoutParams(0, dp(44), 1));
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
        if (!beginPackageInstall(status)) return;
        status.setText("Installing " + coord + "...");
        new Thread(() -> {
            try {
                MavenInstaller.install(b.dir, coord, (level, message) -> {
                    LogStore.add(b.id, level, message);
                    handler.post(() -> status.setText(message));
                });
                ActivityLog.record(this, "package_installed", b.id, "maven " + coord);
                handler.post(() -> {
                    if (uiAlive() && b.id.equals(detailBotId) && detailTab == 4) {
                        openDetail(b.id);
                    }
                });
            } catch (Throwable e) {
                String msg = installErrorText(e);
                handler.post(() -> {
                    if (uiAlive()) status.setText("Failed: " + msg);
                });
            } finally {
                endPackageInstall();
            }
        }, "leafhost-maven").start();
    }

    private PipInstaller.Progress pipProgress(BotStore.Bot b, TextView status) {
        return (level, message) -> {
            LogStore.add(b.id, level, message);
            // Coalesce status updates: a requirements install emits many
            // lines, and posting every one floods the main thread on a
            // low-RAM phone. Logs keep every line; the status text
            // updates at most about 5x/second, always for OK/ERROR.
            long now = System.currentTimeMillis();
            boolean important = "OK".equals(level) || "ERROR".equals(level);
            if (!important && now - lastPackageStatusAt < 200) return;
            lastPackageStatusAt = now;
            handler.post(() -> { if (uiAlive()) status.setText(message); });
        };
    }

    private void runPipInstall(BotStore.Bot b, String spec, TextView status) {
        if (!beginPackageInstall(status)) return;
        status.setText("Installing " + spec + "...");
        new Thread(() -> {
            try {
                PipInstaller.install(b.dir, spec, pipProgress(b, status));
                ActivityLog.record(this, "package_installed", b.id, "pip " + spec);
                BackupManager.scheduleAutoBackup(this);
                handler.post(() -> {
                    if (!uiAlive()) return;
                    status.setText("Done: " + spec + ". Restart bot to use it.");
                    toast("Installed " + spec);
                    // Refresh the installed list only when the user is
                    // still on this bot's Pkgs tab; never pull them
                    // back from wherever they navigated to.
                    if (b.id.equals(detailBotId) && detailTab == 4) openDetail(b.id);
                });
            } catch (Throwable e) {
                String msg = installErrorText(e);
                LogStore.add(b.id, "ERROR", msg);
                handler.post(() -> {
                    if (uiAlive()) pipErrorDialog(b, spec, status, e);
                });
            } finally {
                endPackageInstall();
            }
        }, "leafhost-pip").start();
    }

    private void runPipRequirements(BotStore.Bot b, TextView status) {
        if (!beginPackageInstall(status)) return;
        status.setText("Installing requirements.txt...");
        new Thread(() -> {
            try {
                int n = PipInstaller.installRequirements(b.dir, pipProgress(b, status));
                ActivityLog.record(this, "package_installed", b.id, "pip requirements.txt");
                BackupManager.scheduleAutoBackup(this);
                handler.post(() -> {
                    if (!uiAlive()) return;
                    status.setText("requirements.txt installed (" + n
                            + " lines). Restart bot.");
                    toast("Requirements installed");
                    if (b.id.equals(detailBotId) && detailTab == 4) openDetail(b.id);
                });
            } catch (Throwable e) {
                String msg = installErrorText(e);
                LogStore.add(b.id, "ERROR", "pip: " + msg);
                handler.post(() -> {
                    if (uiAlive()) pipErrorDialog(b, "requirements.txt", status, e);
                });
            } finally {
                endPackageInstall();
            }
        }, "leafhost-pip").start();
    }

    /** Formal pip error dialog with Retry and Copy error actions. */
    private void pipErrorDialog(BotStore.Bot b, String spec, TextView status, Throwable e) {
        if (!uiAlive()) return;
        String message = installErrorText(e);
        status.setText("Failed: " + message);
        new AlertDialog.Builder(this)
                .setTitle("Package install failed")
                .setMessage(message)
                .setPositiveButton("Retry", (d, w) -> {
                    if ("requirements.txt".equals(spec)) {
                        runPipRequirements(b, status);
                    } else {
                        runPipInstall(b, spec, status);
                    }
                })
                .setNeutralButton("Copy error", (d, w) -> copyText(message))
                .setNegativeButton("Close", null)
                .show();
    }

    // ---- file manager (structured project tree) ---------------------------

    private View filesList(BotStore.Bot b) {
        LinearLayout col = column();
        col.addView(pad(text("Project files. Folders expand with a tap; tap a "
                + "text file to edit it. Uploads go to: "
                + (filesFolder.isEmpty() ? "project root" : filesFolder + "/"),
                12, Ui.muted(this), false), 0, 6, 0, 8));
        LinearLayout tools = row();
        tools.addView(chipBtn("New File", false, v -> newFileDialog(b, false)),
                weightLp(36));
        tools.addView(spacer(6));
        tools.addView(chipBtn("New Folder", false, v -> newFileDialog(b, true)),
                weightLp(36));
        tools.addView(spacer(6));
        tools.addView(chipBtn("Upload", false, v -> {
            pendingUploadBot = b;
            pendingUploadFolder = filesFolder;
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_UPLOAD_FILE);
        }), weightLp(36));
        tools.addView(spacer(6));
        tools.addView(chipBtn("Backup", false, v -> exportOptions(b)),
                weightLp(36));
        col.addView(tools);

        LinearLayout card = card();
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(10);
        card.setLayoutParams(clp);
        card.addView(text("FILES", 12, Ui.accent(), true));
        addTreeRows(b, card, b.dir, 0);
        col.addView(card);
        return col;
    }

    private void addTreeRows(BotStore.Bot b, LinearLayout card, File dir, int depth) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        java.util.Arrays.sort(kids, (x, y) -> {
            if (x.isDirectory() != y.isDirectory()) return x.isDirectory() ? -1 : 1;
            return x.getName().compareToIgnoreCase(y.getName());
        });
        for (File k : kids) {
            if (k.isDirectory() && BotStore.isSkippedDir(k.getName())) continue;
            if (k.getName().equals(".stop") || k.getName().equals("logs.txt")
                    || k.getName().equals("logs.1.txt")
                    || k.getName().equals(HealthMonitor.HEALTH_FILE)) continue;
            final File file = k;
            final String rel = BotStore.relPath(b, k);
            LinearLayout r = row();
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(dp(6 + depth * 16), dp(5), 0, dp(5));
            boolean isDir = k.isDirectory();
            boolean expanded = expandedFolders.contains(b.id + ":" + rel);
            String label = isDir
                    ? (expanded ? "▾ " : "▸ ") + k.getName() + "/"
                    : k.getName() + (rel.equals(b.entry) ? "  · entry" : "");
            TextView name = text(label, 13,
                    rel.equals(b.entry) ? Ui.accent() : Ui.text(this), isDir);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            r.addView(name, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            if (!isDir) {
                r.addView(text(BotStore.humanSize(k.length()), 11,
                        Ui.muted(this), false));
                r.addView(spacer(6));
            }
            r.addView(chipBtn("···", false, v -> fileMenu(b, file, rel)));
            r.setOnClickListener(v -> {
                if (isDir) {
                    String key = b.id + ":" + rel;
                    if (expanded) expandedFolders.remove(key);
                    else expandedFolders.add(key);
                    filesFolder = rel;
                    openDetail(b.id);
                } else if (BotStore.isTextFile(file)) {
                    editFileDialog(b, file, rel);
                } else {
                    fileMenu(b, file, rel);
                }
            });
            card.addView(r);
            if (isDir && expanded) addTreeRows(b, card, k, depth + 1);
        }
    }

    private void fileMenu(BotStore.Bot b, File file, String rel) {
        boolean isDir = file.isDirectory();
        List<String> items = new ArrayList<>();
        if (!isDir && BotStore.isTextFile(file)) items.add("Edit");
        if (!isDir) items.add("Export file");
        if (!isDir && isEntryCandidate(rel)) items.add("Set as entry file");
        if (isDir) items.add("Upload file here");
        items.add("Rename");
        items.add("Delete");
        new AlertDialog.Builder(this)
                .setTitle(rel)
                .setItems(items.toArray(new String[0]), (d, which) -> {
                    String action = items.get(which);
                    try {
                        if (action.equals("Edit")) editFileDialog(b, file, rel);
                        else if (action.equals("Export file")) {
                            pendingExportFile = file;
                            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                            i.addCategory(Intent.CATEGORY_OPENABLE);
                            i.setType("*/*");
                            i.putExtra(Intent.EXTRA_TITLE, file.getName());
                            startActivityForResult(i, REQ_EXPORT_FILE);
                        } else if (action.equals("Set as entry file")) {
                            BotStore.setEntry(this, b, rel);
                            toast("Entry file: " + rel + ". Restart bot to apply.");
                            openDetail(b.id);
                        } else if (action.equals("Upload file here")) {
                            filesFolder = rel;
                            pendingUploadBot = b;
                            pendingUploadFolder = rel;
                            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                            i.addCategory(Intent.CATEGORY_OPENABLE);
                            i.setType("*/*");
                            startActivityForResult(i, REQ_UPLOAD_FILE);
                        } else if (action.equals("Rename")) {
                            renameDialog(b, file, rel);
                        } else if (action.equals("Delete")) {
                            new AlertDialog.Builder(this)
                                    .setTitle("Delete " + rel + "?")
                                    .setMessage(isDir
                                            ? "The folder and everything inside it will be deleted."
                                            : "This file will be deleted from the bot project.")
                                    .setPositiveButton("Delete", (d2, w2) -> {
                                        BotStore.deletePath(file);
                                        ActivityLog.record(this, "file_deleted",
                                                b.id, rel);
                                        BackupManager.scheduleAutoBackup(this);
                                        toast("Deleted " + rel);
                                        openDetail(b.id);
                                    })
                                    .setNegativeButton("Cancel", null)
                                    .show();
                        }
                    } catch (Exception e) {
                        toast("Failed: " + e.getMessage());
                    }
                })
                .show();
    }

    private boolean isEntryCandidate(String rel) {
        String l = rel.toLowerCase();
        return l.endsWith(".py") || l.endsWith(".js") || l.endsWith(".mjs")
                || l.endsWith(".cjs") || l.endsWith(".ts")
                || l.endsWith(".php") || l.endsWith(".go")
                || l.endsWith(".jar");
    }

    private void editFileDialog(BotStore.Bot b, File file, String rel) {
        String initial;
        try { initial = BotStore.readText(file); }
        catch (Exception e) { toast("Could not read file: " + e.getMessage()); return; }
        CodeEditor editor = new CodeEditor(this,
                CodeEditor.languageForFileName(rel), initial);
        LinearLayout wrap = column();
        wrap.setPadding(dp(16), dp(8), dp(16), 0);
        wrap.addView(editor, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(460)));
        LinearLayout btns = row();
        btns.setPadding(0, dp(10), 0, dp(6));
        final AlertDialog[] dialogRef = new AlertDialog[1];
        btns.addView(primaryBtn("Save", v -> {
            String lang = CodeEditor.languageForFileName(rel);
            Runnable write = () -> {
                try {
                    BotStore.writeText(file, editor.getText());
                    editor.markClean();
                    ActivityLog.record(this, "file_saved", b.id, rel);
                    BackupManager.scheduleAutoBackup(this);
                    toast("Saved " + rel);
                    if (dialogRef[0] != null) dialogRef[0].dismiss();
                } catch (Exception e) {
                    toast("Save failed: " + e.getMessage());
                }
            };
            if ("python".equals(lang)) {
                // Real compile off the UI thread, 3s guard (see saveCode).
                final boolean[] done = {false};
                String code = editor.getText();
                new Thread(() -> {
                    CodeEditor.SyntaxResult result =
                            CodeEditor.checkSyntax(code, lang, rel);
                    handler.post(() -> {
                        if (done[0]) return;
                        done[0] = true;
                        if (result.ok) write.run();
                        else {
                            if (result.line > 0) {
                                editor.setErrorLine(result.line);
                            }
                            toast("Syntax error"
                                    + (result.line > 0
                                        ? " at line " + result.line : "")
                                    + ". Fix it, or close without saving.");
                        }
                    });
                }, "leafhost-syntax-check").start();
                handler.postDelayed(() -> {
                    if (done[0]) return;
                    done[0] = true;
                    toast("Syntax check timed out. Saving without it.");
                    write.run();
                }, 3000);
            } else {
                CodeEditor.SyntaxResult result = CodeEditor.checkSyntax(
                        editor.getText(), lang, rel);
                if (result.ok) {
                    write.run();
                } else {
                    if (result.line > 0) editor.setErrorLine(result.line);
                    toast("Syntax error"
                            + (result.line > 0
                                ? " at line " + result.line : "")
                            + " (" + result.method + "). Not saved.");
                }
            }
        }), weightLp());
        btns.addView(spacer(8));
        btns.addView(ghostBtn("Cancel", v -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
        }), weightLp());
        wrap.addView(btns);
        dialogRef[0] = new AlertDialog.Builder(this)
                .setTitle(rel)
                .setView(wrap)
                .create();
        dialogRef[0].show();
    }

    private void newFileDialog(BotStore.Bot b, boolean folder) {
        EditText input = editorBox();
        input.setHint(folder ? "folder name (e.g. handlers)"
                : "path (e.g. handlers/start.py)");
        input.setSingleLine(true);
        LinearLayout wrap = column();
        wrap.setPadding(dp(16), dp(8), dp(16), 0);
        wrap.addView(input, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));
        new AlertDialog.Builder(this)
                .setTitle(folder ? "New folder" : "New file")
                .setMessage("Created inside: "
                        + (filesFolder.isEmpty() ? "project root" : filesFolder + "/"))
                .setView(wrap)
                .setPositiveButton("Create", (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) { toast("Type a name first"); return; }
                    String rel = filesFolder.isEmpty() ? name
                            : filesFolder + "/" + name;
                    File target = BotStore.safeResolve(b, rel);
                    if (target == null) { toast("Invalid path"); return; }
                    try {
                        if (folder) {
                            if (!target.mkdirs() && !target.isDirectory()) {
                                throw new Exception("Could not create folder");
                            }
                            expandedFolders.add(b.id + ":" + rel);
                        } else {
                            if (target.exists()) throw new Exception("File already exists");
                            if (target.getParentFile() != null) {
                                target.getParentFile().mkdirs();
                            }
                            BotStore.writeText(target, "");
                        }
                        ActivityLog.record(this, folder ? "folder_created"
                                : "file_created", b.id, rel);
                        BackupManager.scheduleAutoBackup(this);
                        toast("Created " + rel);
                        openDetail(b.id);
                    } catch (Exception e) {
                        toast("Failed: " + e.getMessage());
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void renameDialog(BotStore.Bot b, File file, String rel) {
        EditText input = editorBox();
        input.setText(file.getName());
        input.setSingleLine(true);
        input.setSelectAllOnFocus(true);
        LinearLayout wrap = column();
        wrap.setPadding(dp(16), dp(8), dp(16), 0);
        wrap.addView(input, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));
        new AlertDialog.Builder(this)
                .setTitle("Rename")
                .setView(wrap)
                .setPositiveButton("Rename", (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty() || name.contains("/")) {
                        toast("Invalid name");
                        return;
                    }
                    File dest = new File(file.getParentFile(), name);
                    if (dest.exists()) { toast("That name already exists"); return; }
                    if (!file.renameTo(dest)) { toast("Rename failed"); return; }
                    try {
                        if (rel.equals(b.entry)) {
                            String parent = rel.contains("/")
                                    ? rel.substring(0, rel.lastIndexOf('/') + 1) : "";
                            BotStore.setEntry(this, b, parent + name);
                        }
                    } catch (Exception ignored) {}
                    ActivityLog.record(this, "file_renamed", b.id,
                            rel + " -> " + name);
                    BackupManager.scheduleAutoBackup(this);
                    toast("Renamed to " + name);
                    openDetail(b.id);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void chooseEntry(BotStore.Bot b) {
        List<String> cands = BotStore.candidateEntries(b.dir);
        if (cands.isEmpty()) {
            toast("No entry candidates found. Import or create a code file first.");
            return;
        }
        String[] labels = new String[cands.size()];
        int checked = -1;
        for (int i = 0; i < cands.size(); i++) {
            labels[i] = cands.get(i)
                    + "  (" + BotStore.languageForFile(cands.get(i)) + ")";
            if (cands.get(i).equals(b.entry)) checked = i;
        }
        new AlertDialog.Builder(this)
                .setTitle("Entry file")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    try {
                        BotStore.setEntry(this, b, cands.get(which));
                        toast("Entry file: " + cands.get(which)
                                + ". Restart bot to apply.");
                    } catch (Exception e) {
                        toast("Failed: " + e.getMessage());
                    }
                    d.dismiss();
                    openDetail(b.id);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /**
     * One-tap Export / Share backup for one bot. The zip carries a
     * LeafHost backup manifest (version, date, bot metadata), code and
     * database; env secrets are off by default with a warning;
     * packages/logs/.bak are excluded. Sharing to Drive/Telegram is
     * the cloud route - LeafHost never uploads code/env to its relay.
     */
    private void exportOptions(BotStore.Bot b) {
        boolean[] opts = {false};
        new AlertDialog.Builder(this)
                .setTitle("Export / Share backup")
                .setMessage(b.name + " backup zip: code + database + "
                        + "LeafHost backup manifest. Installed packages, "
                        + "logs and .bak files are excluded; reinstall "
                        + "packages from the Pkgs tab after restore.\n\n"
                        + "Save writes to Downloads/LeafHost. Share sends "
                        + "the zip through Android (for example Drive or "
                        + "Telegram) - that share is the cloud copy; "
                        + "LeafHost does not upload your code or env "
                        + "secrets anywhere.")
                .setMultiChoiceItems(new String[]{
                        "Include env secrets (.env / Env tab) - WARNING: "
                                + "backup then contains bot tokens"},
                        opts, (d, which, isChecked) -> opts[which] = isChecked)
                .setPositiveButton("Share backup", (d, w) ->
                        exportBackup(b, opts[0], true))
                .setNeutralButton("Save to Downloads", (d, w) ->
                        exportBackup(b, opts[0], false))
                .setNegativeButton("Choose location", (d, w) -> {
                    pendingExportBot = b;
                    pendingExportEnv = opts[0];
                    pendingExportDb = true;
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("application/zip");
                    i.putExtra(Intent.EXTRA_TITLE,
                            BackupManager.botBackupFileName(b));
                    startActivityForResult(i, REQ_EXPORT_ZIP);
                })
                .show();
    }

    /** All-bots version of Export / Share backup (Settings). */
    private void exportAllBotsOptions() {
        boolean[] opts = {false};
        new AlertDialog.Builder(this)
                .setTitle("Export / Share backup (all bots)")
                .setMessage("One zip with every bot: code + databases + "
                        + "LeafHost backup manifest. Installed packages, "
                        + "logs and .bak files are excluded.\n\n"
                        + "Save writes to Downloads/LeafHost. Share sends "
                        + "the zip through Android (for example Drive or "
                        + "Telegram) - that share is the cloud copy; "
                        + "LeafHost does not upload your code or env "
                        + "secrets anywhere.")
                .setMultiChoiceItems(new String[]{
                        "Include env secrets - WARNING: backup then "
                                + "contains bot tokens"},
                        opts, (d, which, isChecked) -> opts[which] = isChecked)
                .setPositiveButton("Share backup", (d, w) ->
                        exportBackup(null, opts[0], true))
                .setNeutralButton("Save to Downloads", (d, w) ->
                        exportBackup(null, opts[0], false))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void exportBackup(BotStore.Bot onlyBot, boolean includeEnv,
                              boolean shareAfter) {
        toast("Preparing backup...");
        new Thread(() -> {
            try {
                byte[] data = onlyBot != null
                        ? BackupManager.buildBotBackupZip(this, onlyBot,
                                includeEnv)
                        : BackupManager.buildAllBotsBackupZip(this,
                                includeEnv);
                String name = onlyBot != null
                        ? BackupManager.botBackupFileName(onlyBot)
                        : BackupManager.allBotsBackupFileName();
                BackupManager.ExportResult result =
                        BackupManager.exportToDownloads(this, data, name);
                ActivityLog.record(this, "backup_exported",
                        onlyBot == null ? "" : onlyBot.id,
                        name + (includeEnv ? " (env included)" : ""));
                runOnUiThread(() -> {
                    toast("Backup saved to " + result.location
                            + (includeEnv
                                ? ". Warning: includes env secrets." : ""));
                    if (shareAfter) {
                        if (result.shareable) {
                            shareBackupFile(result.uri, name);
                        } else {
                            toast("Share is not available on this Android "
                                    + "version. The backup file is at "
                                    + result.location);
                        }
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() ->
                        toast("Backup failed: " + e.getMessage()));
            }
        }, "leafhost-backup-export").start();
    }

    private void shareBackupFile(Uri uri, String name) {
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("application/zip");
        i.putExtra(Intent.EXTRA_STREAM, uri);
        i.putExtra(Intent.EXTRA_SUBJECT, name);
        i.setClipData(ClipData.newUri(getContentResolver(), name, uri));
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(i, "Share LeafHost backup"));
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
        col.addView(text("Live Logs", 19, Ui.text(this), true));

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
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        slp.topMargin = dp(10);
        col.addView(search, slp);

        LinearLayout levelRow = row();
        levelRow.setPadding(0, dp(10), 0, 0);
        for (String lvl : new String[]{"All", "Errors", "Warnings"}) {
            if (levelRow.getChildCount() > 0) levelRow.addView(spacer(6));
            levelRow.addView(chipBtn(lvl, lvl.equals(logsLevelFilter), v -> {
                logsLevelFilter = lvl;
                showTab(TAB_LOGS);
            }), weightLp(36));
        }
        col.addView(levelRow);

        LinearLayout toggles = row();
        toggles.setPadding(0, dp(8), 0, 0);
        toggles.addView(chipBtn(logsAutoScroll ? "\u25cf Auto" : "\u25cb Auto", logsAutoScroll, v -> {
            logsAutoScroll = !logsAutoScroll;
            showTab(TAB_LOGS);
        }), weightLp(36));
        toggles.addView(spacer(6));
        toggles.addView(chipBtn(logsPaused ? "Resume" : "Pause", false, v -> {
            logsPaused = !logsPaused;
            showTab(TAB_LOGS);
        }), weightLp(36));
        toggles.addView(spacer(6));
        toggles.addView(chipBtn("Copy error", false, v -> {
            copyText(errorReportText(null));
            toast("Error report copied.");
        }), weightLp(36));
        toggles.addView(spacer(6));
        toggles.addView(chipBtn("Copy all", false, v -> copyText(logsPlainText())), weightLp(36));
        toggles.addView(spacer(6));
        toggles.addView(chipBtn("Share", false,
                v -> shareText("LeafHost logs", logsPlainText())), weightLp(36));
        toggles.addView(spacer(6));
        toggles.addView(chipBtn("Clear", false, v -> {
            LogStore.clear(logsBotFilter);
            renderLogs(true);
        }), weightLp(36));
        col.addView(toggles);
        col.addView(pad(text("Long-press the log text to select and copy "
                + "individual lines. Copy error copies the latest error "
                + "with bot, version and recent log context.",
                11, Ui.muted(this), false), 0, 8, 0, 0));

        View fixCard = logsCrashFixCard();
        if (fixCard != null) col.addView(fixCard);

        logsScroll = new ScrollView(this);
        logsScroll.setBackground(Ui.round(this, Ui.logBg(), 16));
        logsView = new TextView(this);
        logsView.setTypeface(Typeface.MONOSPACE);
        logsView.setTextSize(12);
        logsView.setPadding(dp(14), dp(12), dp(14), dp(12));
        logsView.setTextColor(0xFFE5E7EB);
        logsView.setTextIsSelectable(true);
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
        String q = logsSearch == null ? "" : logsSearch.trim()
                .toLowerCase(Locale.US);
        List<LogStore.Entry> out = new ArrayList<>();
        for (LogStore.Entry e : all) {
            if ("Errors".equals(logsLevelFilter)
                    && !"ERROR".equals(e.level)) continue;
            if ("Warnings".equals(logsLevelFilter)
                    && !"WARN".equals(e.level)
                    && !"ERROR".equals(e.level)) continue;
            if (!q.isEmpty() && !(e.level + " " + e.message)
                    .toLowerCase(Locale.US).contains(q)) continue;
            out.add(e);
        }
        return out;
    }

    private void renderLogs(boolean force) {
        if (logsView == null) return;
        long now = System.currentTimeMillis();
        // Spam-proof UI: re-render at most ~4x/second, and only when
        // the log actually changed since the last render.
        if (!force && LogStore.version() == lastLogRenderVersion) return;
        if (!force && now - lastLogRenderAt < Perf.logUiRefreshMs(this)) return;
        lastLogRenderVersion = LogStore.version();
        lastLogRenderAt = now;
        List<LogStore.Entry> entries = filteredLogs();
        logsView.setText(coloredLogs(entries, 300));
        if (logsAutoScroll && logsScroll != null) {
            logsScroll.post(() -> logsScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private String logsPlainText() {
        StringBuilder sb = new StringBuilder();
        for (LogStore.Entry e : filteredLogs()) {
            sb.append(e.timeText()).append(' ').append(e.level).append(' ');
            if (logsBotFilter == null) {
                sb.append('[').append(botName(e.botId)).append("] ");
            }
            sb.append(LogStore.mask(e.displayMessage())).append('\n');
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
                ? "No logs yet. Start a bot to view live output here."
                : coloredLogs(entries, maxLines));
        return tv;
    }

    private CharSequence coloredLogs(List<LogStore.Entry> entries, int maxLines) {
        int from = Math.max(0, entries.size() - maxLines);
        SpannableStringBuilder sb = new SpannableStringBuilder();
        for (int i = from; i < entries.size(); i++) {
            LogStore.Entry e = entries.get(i);
            int start = sb.length();
            sb.append(e.timeText()).append(' ');
            sb.setSpan(new ForegroundColorSpan(0xFF6B7280), start, sb.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            start = sb.length();
            sb.append(e.level).append(' ');
            sb.setSpan(new ForegroundColorSpan(LogStore.levelColor(e.level)), start, sb.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (logsBotFilter == null && detailBotId == null) {
                start = sb.length();
                sb.append('[').append(botName(e.botId)).append("] ");
                sb.setSpan(new ForegroundColorSpan(0xFF9CA3AF), start,
                        sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            // Final exception line of a traceback: keep it visually
            // distinct so the actual error is easy to find and copy.
            if ("ERROR".equals(e.level)
                    && e.message.matches("^[A-Za-z_][A-Za-z0-9_.]*(Error|Exception|Exit|Interrupt|Timeout|Conflict|Failure|Warning)\\b.*")) {
                start = sb.length();
                sb.append(e.displayMessage());
                sb.setSpan(new android.text.style.StyleSpan(
                        android.graphics.Typeface.BOLD), start, sb.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else {
                sb.append(e.displayMessage());
            }
            if (i < entries.size() - 1) sb.append('\n');
        }
        return sb;
    }

    // ------------------------------------------------------------------ database

    private View databaseScreen() {
        LinearLayout col = column();
        col.addView(text("Database", 19, Ui.text(this), true));
        col.addView(pad(text("Each bot has its own local SQLite database (data.db) on this phone. "
                        + "Import a .db / .sqlite / .sqlite3 file or a .sql dump, or export a backup.",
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
        tables.addView(text("TABLES · data.db · " + BotStore.humanSize(bot.dbFile().length())
                        + " · select a table for actions",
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
                View tRow = infoLine(table,
                        count < 0 ? "row count unavailable" : count + " rows");
                // leafhost_meta opens read-only in the row editor;
                // clear/delete stay blocked for protected tables.
                final String tableName = table;
                tRow.setOnClickListener(v -> dbTableActions(bot, tableName));
                tables.addView(tRow);
            }
            c.close();
            if (!any) tables.addView(text("No tables yet.", 13, Ui.muted(this), false));
        } catch (Exception e) {
            tables.addView(text("Could not open database: " + e.getMessage(), 13, 0xFFF87171, false));
        } finally {
            if (db != null) db.close();
        }
        col.addView(tables);

        col.addView(pad(text("Query Console (read-only SELECT)", 15, Ui.text(this), true), 0, 18, 0, 8));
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
        col.addView(btns);
        LinearLayout ioBtns = row();
        ioBtns.setPadding(0, dp(8), 0, 0);
        ioBtns.addView(primaryBtn("Import Database", v -> {
            pendingImportDbBot = bot;
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "application/octet-stream", "application/x-sqlite3",
                    "application/vnd.sqlite3", "text/plain", "*/*"});
            startActivityForResult(i, REQ_IMPORT_DB);
        }), weightLp());
        ioBtns.addView(spacer(8));
        ioBtns.addView(ghostBtn("Export .db", v -> {
            pendingExportDbBot = bot;
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/octet-stream");
            i.putExtra(Intent.EXTRA_TITLE,
                    bot.name.replaceAll("[^A-Za-z0-9_-]", "_") + "-data.db");
            startActivityForResult(i, REQ_EXPORT_DB);
        }), weightLp());
        col.addView(ioBtns);
        LinearLayout manageBtns = row();
        manageBtns.setPadding(0, dp(8), 0, 0);
        manageBtns.addView(ghostBtn("Integrity check", v -> {
            try {
                showDbResult("Integrity check", DbManager.integrityCheck(bot));
            } catch (Exception e) {
                showDbResult("Integrity check", "Failed: " + e.getMessage());
            }
        }), weightLp());
        manageBtns.addView(spacer(8));
        manageBtns.addView(ghostBtn("Optimize", v ->
                confirmDbAction(bot, "Optimize database?",
                        "Vacuum rebuilds data.db and reclaims unused "
                        + "space. The bot must be stopped first.",
                        "Optimize", () -> {
                            try {
                                showDbResult("Optimize", DbManager.vacuum(bot));
                                ActivityLog.record(this, "database_vacuum",
                                        bot.id, "data.db");
                            } catch (Exception e) {
                                showDbResult("Optimize",
                                        "Failed: " + e.getMessage());
                            }
                            showTab(TAB_DB);
                        })), weightLp());
        manageBtns.addView(spacer(8));
        Button deleteDb = ghostBtn("Delete database", v ->
                confirmDbAction(bot, "Delete database?",
                        "The main database (data.db) will be deleted and "
                        + "replaced with a fresh empty database. A backup "
                        + "is created automatically first and can be "
                        + "restored from Auto-backups below. The bot must "
                        + "be stopped first.",
                        "Delete", () -> {
                            try {
                                java.io.File backup =
                                        DbManager.deleteMain(bot, true);
                                ActivityLog.record(this, "database_deleted",
                                        bot.id, "data.db");
                                LogStore.add(bot.id, "WARN",
                                        "Main database deleted. A fresh empty "
                                        + "database was created"
                                        + (backup == null ? "."
                                            : "; backup: " + backup.getName() + "."));
                                toast("Database deleted. Backup created.");
                            } catch (Exception e) {
                                toast("Delete failed: " + e.getMessage());
                            }
                            showTab(TAB_DB);
                        }));
        deleteDb.setTextColor(0xFFF87171);
        manageBtns.addView(deleteDb, weightLp());
        col.addView(manageBtns);
        col.addView(dbFilesCard(bot));
        col.addView(dbBackupsCard(bot));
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


    private void showDbResult(String title, String message) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("OK", null)
                .show();
    }

    /** Confirm a database action, stopping the bot first if running. */
    private void confirmDbAction(BotStore.Bot bot, String title,
                                 String message, String positive,
                                 Runnable action) {
        boolean running = BotEngine.isRunning(bot.id)
                || BotEngine.isStarting(bot.id)
                || BotEngine.isRestarting(bot.id);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message + (running
                        ? "\n\nThis bot is currently running. It will be "
                          + "stopped first."
                        : ""))
                .setPositiveButton(running ? "Stop Bot and Continue" : positive,
                        (d, w) -> {
                            if (running) {
                                BotEngine.stop(this, bot);
                                handler.postDelayed(action, 1200);
                            } else {
                                action.run();
                            }
                        })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void dbTableActions(BotStore.Bot bot, String table) {
        boolean protectedTable = DbManager.isProtectedTable(table);
        new AlertDialog.Builder(this)
                .setTitle(table)
                .setItems(protectedTable
                        ? new String[]{"Browse rows (read-only)"}
                        : new String[]{"Browse / edit rows",
                                "Clear table (delete all rows)",
                                "Delete table"}, (d, which) -> {
                    if (which == 0) {
                        RowEditor.show(this, bot, table,
                                () -> showTab(TAB_DB));
                    } else if (which == 1) {
                        confirmDbAction(bot, "Clear table?",
                                "All rows in \"" + table + "\" will be "
                                + "deleted. The table itself is kept. A "
                                + "database backup is created automatically "
                                + "first.",
                                "Clear", () -> {
                                    try {
                                        long rows = DbManager.clearTable(bot, table);
                                        ActivityLog.record(this,
                                                "database_table_cleared",
                                                bot.id, table);
                                        LogStore.add(bot.id, "DB",
                                                "Table " + table + " cleared ("
                                                + rows + " rows deleted).");
                                        toast("Table cleared: " + rows
                                                + " rows deleted.");
                                    } catch (Exception e) {
                                        toast("Clear failed: " + e.getMessage());
                                    }
                                    showTab(TAB_DB);
                                });
                    } else {
                        confirmDbAction(bot, "Delete table?",
                                "Table \"" + table + "\" and all of its "
                                + "rows will be deleted. A database backup "
                                + "is created automatically first and can be "
                                + "restored from Auto-backups.",
                                "Delete", () -> {
                                    try {
                                        DbManager.deleteTable(bot, table);
                                        ActivityLog.record(this,
                                                "database_table_deleted",
                                                bot.id, table);
                                        LogStore.add(bot.id, "DB",
                                                "Table " + table + " deleted.");
                                        toast("Table deleted.");
                                    } catch (Exception e) {
                                        toast("Delete failed: " + e.getMessage());
                                    }
                                    showTab(TAB_DB);
                                });
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private LinearLayout dbFilesCard(BotStore.Bot bot) {
        LinearLayout c = card();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        c.setLayoutParams(lp);
        c.addView(text("DATABASE FILES IN PROJECT", 12, Ui.accent(), true));
        java.util.List<String> files = DbManager.listDbFiles(bot);
        if (files.isEmpty()) {
            c.addView(pad(text("No database files yet.", 13, Ui.muted(this), false),
                    0, 6, 0, 0));
        }
        for (String rel : files) {
            File f = new File(bot.dir, rel);
            boolean main = rel.equals("data.db");
            LinearLayout r = row();
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(0, dp(7), 0, dp(7));
            LinearLayout texts = column();
            texts.addView(text(rel + (main ? "  ·  main" : ""), 13,
                    Ui.text(this), main));
            texts.addView(text(BotStore.humanSize(f.length())
                    + (main ? " · main database · select for actions"
                            : " · select for actions"),
                    11, Ui.muted(this), false));
            r.addView(texts, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            final String relPath = rel;
            r.setOnClickListener(v -> dbFileActions(bot, relPath));
            r.addView(text("›", 18, Ui.muted(this), false));
            c.addView(r);
        }
        c.addView(pad(text("Bot code can open any of these with a relative "
                + "path from the project root, for example data.db or "
                + "data/users.sqlite.", 12, Ui.muted(this), false), 0, 6, 0, 0));
        return c;
    }

    private void dbFileActions(BotStore.Bot bot, String rel) {
        boolean main = rel.equals("data.db");
        String[] items = main
                ? new String[]{"Export this file", "Delete database"}
                : new String[]{"Make main database (data.db)",
                        "Export this file", "Delete this file"};
        new AlertDialog.Builder(this)
                .setTitle(rel)
                .setItems(items, (d, which) -> {
                    int action = main ? which + 1 : which;
                    if (action == 2) {
                        confirmDbAction(bot, "Delete database file?",
                                "\"" + rel + "\" will be deleted. A backup "
                                + "copy is created automatically first."
                                + (main ? " A fresh empty main database "
                                        + "will be created." : ""),
                                "Delete", () -> {
                                    try {
                                        DbManager.deleteDbFile(bot, rel, true);
                                        ActivityLog.record(this,
                                                "database_deleted", bot.id, rel);
                                        LogStore.add(bot.id, "WARN",
                                                "Database file deleted: " + rel
                                                + ". A backup copy was created.");
                                        toast("Database file deleted.");
                                    } catch (Exception e) {
                                        toast("Delete failed: " + e.getMessage());
                                    }
                                    showTab(TAB_DB);
                                });
                        return;
                    }
                    if (action == 0) {
                        confirmDbReplace(bot, new File(bot.dir, rel), rel,
                                () -> {
                                    try {
                                        File backup = DbManager.replaceMain(
                                                bot, new File(bot.dir, rel));
                                        ActivityLog.record(this,
                                                "database_imported", bot.id,
                                                rel + " became data.db");
                                        toast("Main database updated"
                                                + (backup == null ? ""
                                                    : "; previous saved as "
                                                        + backup.getName()));
                                    } catch (Exception e) {
                                        toast("Failed: " + e.getMessage());
                                    }
                                    showTab(TAB_DB);
                                });
                    } else {
                        pendingExportFile = new File(bot.dir, rel);
                        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                        i.addCategory(Intent.CATEGORY_OPENABLE);
                        i.setType("application/octet-stream");
                        i.putExtra(Intent.EXTRA_TITLE,
                                new File(rel).getName());
                        startActivityForResult(i, REQ_EXPORT_FILE);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private LinearLayout dbBackupsCard(BotStore.Bot bot) {
        LinearLayout c = card();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        c.setLayoutParams(lp);
        c.addView(text("AUTO-BACKUPS · LAST " + DbManager.KEEP_BACKUPS,
                12, Ui.accent(), true));
        java.util.List<File> backups = DbManager.backups(bot);
        if (backups.isEmpty()) {
            c.addView(pad(text("No backups yet. Importing a database "
                    + "automatically backs up the current one first.",
                    13, Ui.muted(this), false), 0, 6, 0, 0));
        }
        for (File backup : backups) {
            LinearLayout r = row();
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(0, dp(7), 0, dp(7));
            LinearLayout texts = column();
            texts.addView(text(backup.getName(), 12, Ui.text(this), false));
            texts.addView(text(BotStore.humanSize(backup.length())
                    + " · select to restore", 11, Ui.muted(this), false));
            r.addView(texts, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            r.addView(text("›", 18, Ui.muted(this), false));
            final File chosen = backup;
            r.setOnClickListener(v -> confirmDbReplace(bot, chosen,
                    chosen.getName(), () -> {
                        try {
                            DbManager.restoreBackup(bot, chosen);
                            ActivityLog.record(this, "database_restored",
                                    bot.id, chosen.getName());
                            toast("Backup restored as data.db");
                        } catch (Exception e) {
                            toast("Restore failed: " + e.getMessage());
                        }
                        showTab(TAB_DB);
                    }));
            c.addView(r);
        }
        return c;
    }

    /** Warn/stop when running, then run the replace action. */
    private void confirmDbReplace(BotStore.Bot bot, File source,
                                  String label, Runnable action) {
        if (!BotEngine.isRunning(bot.id)) {
            new AlertDialog.Builder(this)
                    .setTitle("Replace main database?")
                    .setMessage("\"" + label + "\" will become this bot's "
                            + "main database (data.db). The current database "
                            + "is backed up automatically first (last "
                            + DbManager.KEEP_BACKUPS + " kept).")
                    .setPositiveButton("Replace", (d, w) -> action.run())
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Bot is running")
                .setMessage("This bot is currently running. Its database "
                        + "cannot be replaced safely while it is writing. "
                        + "Stop the bot first, then the import will continue. "
                        + "The current database is backed up automatically.")
                .setPositiveButton("Stop Bot and Continue", (d, w) -> {
                    BotEngine.stop(this, bot);
                    handler.postDelayed(action, 1500);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Handle a picked database / .sql file for the Database tab. */
    private void handleDbImport(BotStore.Bot bot, Uri uri) throws Exception {
        String name = queryDisplayName(uri);
        boolean sql = DbManager.isSqlFileName(name);
        int cap = sql ? DbManager.MAX_SQL_BYTES : DbManager.MAX_DB_BYTES;
        byte[] bytes;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new Exception("Could not open file");
            bytes = BotStore.readAll(in, cap);
        }
        if (sql) {
            String script = new String(bytes, StandardCharsets.UTF_8);
            int count = DbManager.splitSql(script).size();
            if (count == 0) throw new Exception(
                    "The .sql file contains no statements.");
            String msg = name + " · " + BotStore.humanSize(bytes.length)
                    + "\nStatements: " + count
                    + "\n\nThe script runs into data.db in one transaction. "
                    + "If any statement fails, nothing is saved. The current "
                    + "database is backed up automatically first.";
            Runnable run = () -> {
                try {
                    int done = DbManager.importSql(bot, script);
                    ActivityLog.record(this, "database_imported", bot.id,
                            name + " (.sql, " + done + " statements)");
                    LogStore.add(bot.id, "DB", "Imported SQL dump " + name
                            + " (" + done + " statements)");
                    toast("SQL imported: " + done + " statements");
                } catch (Exception e) {
                    toast(e.getMessage());
                }
                showTab(TAB_DB);
            };
            if (BotEngine.isRunning(bot.id)) {
                confirmDbReplace(bot, null, name, run);
            } else {
                new AlertDialog.Builder(this)
                        .setTitle("Import SQL dump?")
                        .setMessage(msg)
                        .setPositiveButton("Import", (d, w) -> run.run())
                        .setNegativeButton("Cancel", null)
                        .show();
            }
            return;
        }
        // SQLite file: write temp, validate, preview, then choose target.
        File tmp = new File(getCacheDir(), "leafhost-import-db.tmp");
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) {
            fos.write(bytes);
        }
        final DbManager.DbInfo info;
        try {
            info = DbManager.inspect(tmp);
        } catch (Exception e) {
            tmp.delete();
            throw e;
        }
        String[] choices = {
                "Replace main database (data.db)",
                "Keep original name: " + name,
                "Keep in data folder: data/" + name};
        new AlertDialog.Builder(this)
                .setTitle("Import database?")
                .setMessage(info.summary(name)
                        + "\n\nReplacing data.db backs up the current "
                        + "database automatically (last "
                        + DbManager.KEEP_BACKUPS + " kept).")
                .setItems(choices, (d, which) -> {
                    Runnable run = () -> {
                        try {
                            String detail;
                            if (which == 0) {
                                File backup = DbManager.replaceMain(bot, tmp);
                                detail = name + " became data.db"
                                        + (backup == null ? ""
                                            : "; backup " + backup.getName());
                                toast("Database imported as data.db");
                            } else {
                                String rel = DbManager.keepAsFile(bot, tmp,
                                        name, which == 2);
                                detail = name + " kept as " + rel;
                                toast("Database saved as " + rel);
                            }
                            ActivityLog.record(this, "database_imported",
                                    bot.id, detail);
                            LogStore.add(bot.id, "DB",
                                    "Imported database " + detail);
                        } catch (Exception e) {
                            toast("Import failed: " + e.getMessage());
                        } finally {
                            tmp.delete();
                        }
                        showTab(TAB_DB);
                    };
                    if (which == 0 && BotEngine.isRunning(bot.id)) {
                        confirmDbReplace(bot, tmp, name, run);
                    } else {
                        run.run();
                    }
                })
                .setNegativeButton("Cancel", (d, w) -> tmp.delete())
                .show();
    }

    // ------------------------------------------------------------------ 24/7

    private void requestBatteryUnrestricted() {
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
            catch (Exception ignored) { toast("Open Android Settings, then Battery, to allow unrestricted use."); }
        }
        ActivityLog.record(this, "permission_battery_requested", "", "");
    }

    private View batterySetupCard() {
        LinearLayout c = card();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        c.setLayoutParams(lp);
        c.addView(text("24/7 SETUP NEEDED", 12, 0xFFFBBF24, true));
        c.addView(pad(text("Allow unrestricted battery so Android does not stop "
                + "your bots in the background.", 13, Ui.text(this), false), 0, 6, 0, 0));
        LinearLayout r = row();
        r.setPadding(0, dp(10), 0, 0);
        r.addView(primaryBtn("Allow Unrestricted Battery",
                v -> requestBatteryUnrestricted()), weightLp());
        c.addView(r);
        return c;
    }

    private View statusRow(String label, String value, boolean ok) {
        LinearLayout r = row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(6), 0, dp(6));
        r.addView(text(label, 13, Ui.text(this), false),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        r.addView(text(value, 12, ok ? Ui.accent() : 0xFFFBBF24, true));
        return r;
    }

    private View keepAliveCard() {
        LinearLayout c = card();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        c.setLayoutParams(lp);
        c.addView(text("24/7 RUNNING", 12, Ui.accent(), true));
        int desired = BotEngine.desiredRunning(this).size();
        int running = BotEngine.runningCount();
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        boolean battery = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        boolean boot = Ui.prefs(this).getBoolean("auto_start_boot", true);
        boolean awake = Ui.prefs(this).getBoolean("keep_awake", true);
        long last = Ui.prefs(this).getLong("last_watchdog", 0);
        c.addView(statusRow("Foreground service",
                desired > 0 ? "ON · " + running + " running" : "Ready", true));
        c.addView(statusRow("Battery unrestricted",
                battery ? "Granted" : "Needed", battery));
        c.addView(statusRow("Auto-start on boot / update", boot ? "On" : "Off", boot));
        c.addView(statusRow("Keep awake while running", awake ? "On" : "Off", awake));
        c.addView(statusRow("Last watchdog check",
                last == 0 ? "Not yet" : new java.text.SimpleDateFormat(
                        "MMM d, h:mm a", Locale.US).format(new java.util.Date(last)), true));
        c.addView(pad(text("Closing or swiping LeafHost away does not stop your "
                + "bots. Bots stop only when you stop them, use Force Stop, the "
                + "phone is off or out of battery, or there is no internet. "
                + "On Samsung phones, also add LeafHost under Settings > Battery "
                + "> Background usage limits > Never sleeping apps.",
                12, Ui.muted(this), false), 0, 8, 0, 0));
        if (!battery) {
            LinearLayout r = row();
            r.setPadding(0, dp(10), 0, 0);
            r.addView(primaryBtn("Allow Unrestricted Battery",
                    v -> requestBatteryUnrestricted()), weightLp());
            c.addView(r);
        }
        return c;
    }

    // ------------------------------------------------------------------ settings

    private View performanceCard() {
        LinearLayout c = card();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        c.setLayoutParams(lp);
        c.addView(text("PERFORMANCE", 12, Ui.accent(), true));
        c.addView(settingSwitch("Hypersonic performance",
                "Concurrent updates, bigger connection pools, faster logs. "
                + "Off = Balanced (less battery/heat). Applies to bots on "
                + "next start; log pipeline applies immediately.",
                "perf_hypersonic", true, v -> showTab(TAB_SETTINGS)));
        c.addView(statusRow("Mode", Perf.label(this), Perf.hyper(this)));
        c.addView(statusRow("CPU cores available",
                String.valueOf(Perf.cpuCores()), true));
        c.addView(statusRow("Anti-spam protection",
                "Cooldown and log coalescing enabled", true));
        c.addView(pad(text("Your bots run on this phone's own CPU, RAM and "
                + "internet, so command bursts are handled locally with "
                + "concurrent handlers and per-user cooldowns. Telegram and "
                + "Discord still enforce their own API rate limits "
                + "(about 30 messages/second per Telegram bot); LeafHost "
                + "queues under them instead of triggering flood-wait limits.",
                12, Ui.muted(this), false), 0, 8, 0, 0));
        return c;
    }

    private View settingsScreen() {
        LinearLayout col = column();
        col.addView(text("Settings", 19, Ui.text(this), true));

        LinearLayout card = card();
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(12);
        card.setLayoutParams(clp);
        card.addView(settingSwitch("Dark theme", "Same layout, dark emerald", "dark", true,
                v -> recreate()));
        card.addView(settingSwitch("Auto-restart crashed bots", "Backoff restart, max 5 tries",
                "auto_restart", true, null));
        card.addView(settingSwitch("Keep awake while running",
                "Wake + Wi-Fi lock while bots run; uses more battery",
                "keep_awake", true, null));
        card.addView(settingSwitch("Auto-start after reboot",
                "Resume running bots after reboot or app update",
                "auto_start_boot", true, null));
        col.addView(card);
        col.addView(performanceCard());
        col.addView(keepAliveCard());
        col.addView(AlertManager.buildSettingsSection(this,
                () -> showTab(TAB_SETTINGS, true)));

        LinearLayout actions = column();
        actions.setPadding(0, dp(14), 0, 0);
        actions.addView(ghostBtn("Battery Optimization Exemption", v -> {
            try {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                    toast("Battery optimization is already disabled for LeafHost.");
                    return;
                }
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) {
                try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
                catch (Exception ignored) { toast("Open Android Settings, then Battery, to allow unrestricted use."); }
            }
        }));
        actions.addView(spacerH(8));
        actions.addView(ghostBtn("Check for Updates", v -> checkUpdates()));
        actions.addView(spacerH(8));
        actions.addView(ghostBtn("Restart Node Engine", v -> {
            BotEngine.forceRestartNode(this);
            toast("Node engine is restarting.");
        }));
        actions.addView(spacerH(8));
        actions.addView(ghostBtn("Restart Python Engine", v -> new AlertDialog.Builder(this)
                .setTitle("Restart Python Engine?")
                .setMessage("LeafHost will restart its process. Running bots will stop. "
                        + "Stop is enforced by the engine and normally needs no restart. "
                        + "Use this only in the rare case a bot remains stuck in a blocking native call.")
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
        about.addView(pad(text("LeafHost V0.6.1", 15, Ui.text(this), true), 0, 6, 0, 0));
        about.addView(text("Device ABI: " + (android.os.Build.SUPPORTED_ABIS.length > 0
                ? android.os.Build.SUPPORTED_ABIS[0] : "unknown")
                + " · Python " + BuildConfig.PYTHON_VERSION
                + " · APK ABIs: " + BuildConfig.LEAFHOST_ABIS,
                13, Ui.muted(this), false));
        about.addView(text("Local bot hosting on your phone.\nPowered by J4K iTeach, Inc.",
                13, Ui.muted(this), false));
        about.addView(pad(text("Runtimes: Python " + BuildConfig.PYTHON_VERSION + " with pip, Node.js 18 + TypeScript "
                + "with npm, Java dex jars with Maven libs, PHP CLI with Composer, and "
                + "prebuilt Go Android binaries. Local SQLite, live logs, and no login: your LeafHost ID below "
                + "is your identity. For platform safety, basic activity information may "
                + "be reviewed by LeafHost moderators, as described in the Privacy "
                + "Policy. Your bot tokens and private secrets are never uploaded.",
                13, Ui.muted(this), false), 0, 8, 0, 0));
        col.addView(about);

        col.addView(identityCard());
        col.addView(backupCard());
        col.addView(reportBugCard());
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
        lp.topMargin = dp(12);
        c.setLayoutParams(lp);
        c.addView(text(title, 11, Ui.accent(), true));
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
        LinearLayout c = sectionCard("BACKUP");
        c.addView(pad(text("Two routes: (1) Automatic backup folder below "
                + "- survives uninstall, restored after reinstall. "
                + "(2) Export / Share backup - one-tap zip to "
                + "Downloads/LeafHost that you can share to Drive or "
                + "Telegram as your cloud copy. LeafHost never uploads "
                + "bot code or env secrets to its relay for backup.",
                13, Ui.muted(this), false), 0, 6, 0, 0));
        LinearLayout exportRow = row();
        exportRow.setPadding(0, dp(10), 0, 0);
        exportRow.addView(primaryBtn("Export / Share backup (all bots)",
                v -> exportAllBotsOptions()), weightLp());
        c.addView(exportRow);
        c.addView(pad(text("AUTOMATIC BACKUP FOLDER (SURVIVES UNINSTALL)",
                11, Ui.accent(), true), 0, 14, 0, 0));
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
            case "create":
                try {
                    screen = wizardScreen();
                } catch (Throwable e) {
                    try { LogStore.add("system", "ERROR", "Create wizard failed: " + e); }
                    catch (Throwable ignored) {}
                    overlay = null;
                    showCreateBotFallback();
                    return;
                }
                break;
            case "permissions": screen = permissionsScreen(); break;
            case "activity": screen = activityScreen(); break;
            case "report": screen = reportScreen(); break;
            default: screen = settingsScreen(); break;
        }
        content.addView(screen);
    }

    private LinearLayout overlayHead(String title) {
        LinearLayout head = row();
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(ghostBtn("‹ Back", v -> { overlay = null; showTab(TAB_SETTINGS); }));
        head.addView(spacer(10));
        head.addView(text(title, 17, Ui.text(this), true));
        return head;
    }

    private View bannedScreen() {
        LinearLayout col = column();
        col.addView(text(Identity.isPermanentBan(this) ? "Permanently Banned" : "Suspended",
                21, 0xFFF87171, true));
        String reason = Identity.banReason(this);
        col.addView(pad(text("Your LeafHost ID " + Identity.leafHostId(this)
                + " was " + (Identity.isPermanentBan(this)
                    ? "permanently removed from the LeafHost platform for a violation of the rules."
                    : Identity.banUntil(this) > 0
                        ? "suspended until " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm",
                            Locale.US).format(new java.util.Date(Identity.banUntil(this))) + "."
                        : "suspended until the suspension is lifted by the LeafHost moderators.")
                + (reason.isEmpty() ? "" : "\n\nReason: " + reason)
                + "\n\nBots are stopped and cannot start or be created. "
                + "Appeal: please contact J4K iTeach support with your LeafHost ID. "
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
                catch (Exception ignored) { toast("Open Android Settings, then Battery, to allow unrestricted use."); }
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
        boolean boot = Ui.prefs(this).getBoolean("auto_start_boot", true);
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
        col.addView(pad(text("This log records basic activity only, such as bots "
                + "created, started, or stopped, packages installed, and files imported "
                + "or exported. It never includes tokens, secrets, or private chats. "
                + "For platform safety, this information may be reviewed by LeafHost "
                + "moderators, as described in the Privacy Policy.", 12, Ui.muted(this), false), 0, 8, 0, 4));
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


    // ------------------------------------------------------------- report bug

    private View reportBugCard() {
        LinearLayout c = sectionCard("SUPPORT");
        int queued = RelayClient.queuedReportCount(this);
        c.addView(pad(text("Something not working? Send a bug report to the "
                + "LeafHost Owner and Moderators. You choose what is attached; "
                + "bot tokens and environment secrets are never included."
                + (queued > 0 ? "\n" + queued + " report(s) saved on this device "
                        + "waiting to be sent." : ""),
                13, Ui.muted(this), false), 0, 6, 0, 0));
        LinearLayout r = row();
        r.setPadding(0, dp(10), 0, 0);
        r.addView(primaryBtn("Report a Bug", v -> showOverlay("report")), weightLp());
        c.addView(r);
        return c;
    }

    private android.widget.CheckBox reportCheck(String label, boolean checked) {
        android.widget.CheckBox cb = new android.widget.CheckBox(this);
        cb.setText(label);
        cb.setChecked(checked);
        cb.setTextColor(Ui.text(this));
        cb.setTextSize(14);
        cb.setPadding(0, dp(4), 0, dp(4));
        return cb;
    }

    private EditText reportField(String hint, boolean multiline, int maxLen) {
        EditText e = editorBox();
        e.setTypeface(Typeface.DEFAULT);
        e.setTextSize(14);
        e.setHint(hint);
        e.setHintTextColor(Ui.muted(this));
        e.setHorizontallyScrolling(false);
        e.setFilters(new android.text.InputFilter[]{
                new android.text.InputFilter.LengthFilter(maxLen)});
        if (multiline) {
            e.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            e.setMinLines(5);
        } else {
            e.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            e.setSingleLine(true);
        }
        return e;
    }

    private void styleReportChip(Button b, boolean selected) {
        if (selected) {
            b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setTextColor(Ui.onAccent());
            b.setBackground(Ui.round(this, Ui.accent(), 12));
        } else {
            b.setTypeface(Typeface.DEFAULT);
            b.setTextColor(Ui.text(this));
            android.graphics.drawable.GradientDrawable g =
                    Ui.round(this, Ui.card(this), 12);
            g.setStroke(Math.max(1, dp(1)), Ui.border(this));
            b.setBackground(g);
        }
    }

    private JSONObject reportDiagnostics() {
        JSONObject d = new JSONObject();
        try {
            d.put("appVersion", "0.6.1");
            d.put("androidRelease", String.valueOf(Build.VERSION.RELEASE));
            d.put("androidSdk", Build.VERSION.SDK_INT);
            d.put("manufacturer", String.valueOf(Build.MANUFACTURER));
            d.put("model", String.valueOf(Build.MODEL));
            d.put("leafHostId", Identity.leafHostId(this));
            d.put("perfMode", Perf.mode(this));
            d.put("runningBots", BotEngine.runningCount());
        } catch (Exception ignored) {}
        return d;
    }

    private String diagnosticsText() {
        return "App version: LeafHost V0.6.1\n"
                + "Android: " + Build.VERSION.RELEASE
                + " (SDK " + Build.VERSION.SDK_INT + ")\n"
                + "Device: " + Build.MANUFACTURER + " " + Build.MODEL + "\n"
                + "LeafHost ID: " + Identity.leafHostId(this) + "\n"
                + "Performance mode: " + Perf.label(this) + "\n"
                + "Running bots: " + BotEngine.runningCount();
    }

    private String cappedMasked(String raw, int maxChars) {
        String out = LogStore.mask(raw == null ? "" : raw);
        if (out.length() > maxChars) out = out.substring(0, maxChars) + "\n[truncated]";
        return out;
    }

    /** App crash log plus each bot's last recorded crash, masked. */
    private String lastCrashLog() {
        StringBuilder out = new StringBuilder();
        for (BotStore.Bot b : BotStore.list(this)) {
            String[] crash = BotEngine.lastCrash(this, b.id);
            if (crash != null) {
                out.append("Bot: ").append(b.name).append('\n')
                        .append(LogStore.mask(crash[1])).append("\n\n");
            }
        }
        try {
            File f = new File(getFilesDir(), "crash.log");
            if (f.isFile() && f.length() > 0) {
                out.append(cappedMasked(BotStore.readText(f), 16 * 1024));
            }
        } catch (Exception ignored) {}
        return cappedMasked(out.toString(), 16 * 1024);
    }

    private String recentLogsText() {
        List<LogStore.Entry> all = LogStore.snapshot(null);
        int from = Math.max(0, all.size() - 100);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < all.size(); i++) {
            LogStore.Entry e = all.get(i);
            if (sb.length() > 0) sb.append('\n');
            sb.append(e.timeText()).append(' ').append(e.level).append(' ')
                    .append(LogStore.mask(e.displayMessage()));
        }
        String out = sb.toString();
        // Cap ~16 KB, keeping the most recent lines.
        while (out.length() > 16 * 1024) {
            int nl = out.indexOf('\n');
            if (nl < 0) { out = out.substring(out.length() - 16 * 1024); break; }
            out = out.substring(nl + 1);
        }
        return out;
    }

    /** Validated report, or null (toast already shown). Title/description
     *  are required and capped at 120 / 4000 characters. */
    private JSONObject buildReport(EditText titleBox, EditText descBox,
                                   android.widget.CheckBox diagCheck,
                                   android.widget.CheckBox crashCheck,
                                   android.widget.CheckBox logsCheck) {
        String title = titleBox.getText().toString().trim();
        String desc = descBox.getText().toString().trim();
        if (title.isEmpty()) { toast("Please add a short title"); titleBox.requestFocus(); return null; }
        if (desc.isEmpty()) { toast("Please describe the bug"); descBox.requestFocus(); return null; }
        if (title.length() > 120) title = title.substring(0, 120);
        if (desc.length() > 4000) desc = desc.substring(0, 4000);
        JSONObject r = new JSONObject();
        try {
            r.put("id", java.util.UUID.randomUUID().toString());
            r.put("leafHostId", Identity.leafHostId(this));
            r.put("category", reportCategory);
            r.put("title", title);
            r.put("description", desc);
            r.put("appVersion", "0.6.1");
            r.put("createdAt", System.currentTimeMillis());
            if (diagCheck.isChecked()) r.put("diagnostics", reportDiagnostics());
            if (crashCheck.isChecked()) r.put("crashLog", lastCrashLog());
            if (logsCheck.isChecked()) r.put("recentLogs", recentLogsText());
        } catch (Exception ignored) {}
        return r;
    }

    private String reportText(JSONObject r) {
        StringBuilder sb = new StringBuilder();
        sb.append("LeafHost Bug Report\n");
        sb.append("Category: ").append(r.optString("category")).append('\n');
        sb.append("Title: ").append(r.optString("title")).append("\n\n");
        sb.append(r.optString("description")).append('\n');
        if (r.has("diagnostics")) {
            sb.append("\nDiagnostics:\n").append(diagnosticsText()).append('\n');
        } else {
            sb.append("\nLeafHost ID: ").append(Identity.leafHostId(this))
                    .append("\nApp version: LeafHost V0.6.1\n");
        }
        String crash = r.optString("crashLog", "");
        if (r.has("crashLog")) {
            sb.append("\nLast crash log:\n")
                    .append(crash.isEmpty() ? "(no crash log found)" : crash).append('\n');
        }
        String logs = r.optString("recentLogs", "");
        if (r.has("recentLogs")) {
            sb.append("\nRecent logs (tokens masked):\n")
                    .append(logs.isEmpty() ? "(no logs yet)" : logs).append('\n');
        }
        return sb.toString();
    }

    private View reportScreen() {
        LinearLayout col = column();
        col.addView(overlayHead("Report a Bug"));
        int queued = RelayClient.queuedReportCount(this);
        col.addView(pad(text("Tell the LeafHost Owner and Moderators what went "
                + "wrong. Never paste bot tokens or passwords in a report."
                + (queued > 0 ? "\n" + queued + " earlier report(s) are saved on "
                        + "this device waiting to be sent." : ""),
                13, Ui.muted(this), false), 0, 8, 0, 4));

        LinearLayout card = sectionCard("CATEGORY");
        String[] categories = {"Crash", "Bot not starting", "Packages", "Logs",
                "Database", "Performance", "Other"};
        final List<Button> chips = new ArrayList<>();
        LinearLayout chipRow = null;
        for (int i = 0; i < categories.length; i++) {
            if (i % 3 == 0) {
                chipRow = row();
                chipRow.setPadding(0, dp(i == 0 ? 8 : 6), 0, 0);
                card.addView(chipRow);
            } else {
                chipRow.addView(spacer(6));
            }
            final String cat = categories[i];
            Button chip = chipBtn(cat, cat.equals(reportCategory), null);
            chip.setOnClickListener(v -> {
                reportCategory = cat;
                for (Button b : chips) {
                    styleReportChip(b, b.getText().toString().equals(reportCategory));
                }
            });
            chips.add(chip);
            chipRow.addView(chip, weightLp(36));
        }
        fillChipRow(chipRow, categories.length);
        col.addView(card);

        LinearLayout form = sectionCard("DETAILS");
        form.addView(pad(text("Title (required, max 120 characters)",
                13, Ui.text(this), true), 0, 8, 0, 4));
        final EditText titleBox = reportField("Short summary of the bug", false, 120);
        form.addView(titleBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
        form.addView(pad(text("Description (required, max 4000 characters)",
                13, Ui.text(this), true), 0, 12, 0, 4));
        final EditText descBox = reportField(
                "What happened? What did you expect? Steps to reproduce it…",
                true, 4000);
        form.addView(descBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(140)));
        col.addView(form);

        LinearLayout attach = sectionCard("ATTACH");
        final android.widget.CheckBox diagCheck =
                reportCheck("Attach diagnostics", true);
        final android.widget.CheckBox crashCheck =
                reportCheck("Attach last crash log", false);
        final android.widget.CheckBox logsCheck =
                reportCheck("Attach recent logs (tokens masked)", false);
        attach.addView(diagCheck);
        attach.addView(pad(text(diagnosticsText(), 12, Ui.muted(this), false),
                0, 2, 0, 4));
        attach.addView(crashCheck);
        attach.addView(logsCheck);
        col.addView(attach);

        LinearLayout actions = column();
        actions.setPadding(0, dp(14), 0, 0);
        final Button submit = primaryBtn("Submit Report", null);
        submit.setOnClickListener(v -> {
            JSONObject report = buildReport(titleBox, descBox,
                    diagCheck, crashCheck, logsCheck);
            if (report == null) return;
            final String title = report.optString("title");
            final boolean configured = RelayClient.configured();
            submit.setEnabled(false);
            submit.setText(configured ? "Sending…" : "Saving…");
            RelayClient.submitReport(this, report, sent -> runOnUiThread(() -> {
                ActivityLog.record(this,
                        sent ? "bug_report_submitted" : "bug_report_queued",
                        "", title);
                String message = sent
                        ? "Thank you. Your bug report was sent to the LeafHost "
                                + "Owner and Moderators."
                        : configured
                                ? "Could not send right now. Your report is saved "
                                        + "on this device and will be sent to the "
                                        + "LeafHost Owner and Moderators when the "
                                        + "support service is reachable. You can also "
                                        + "share or email the report now."
                                : "Saved on this device and will be sent to the "
                                        + "LeafHost Owner and Moderators when the "
                                        + "support service is connected. You can also "
                                        + "share or email the report now.";
                new AlertDialog.Builder(this)
                        .setTitle(sent ? "Report sent" : "Report saved")
                        .setMessage(message)
                        .setCancelable(false)
                        .setPositiveButton("OK", (d, w) -> {
                            overlay = null;
                            showTab(TAB_SETTINGS);
                        })
                        .show();
            }));
        });
        actions.addView(submit);
        actions.addView(spacerH(8));
        LinearLayout shareRow = row();
        shareRow.addView(ghostBtn("Share Report", v -> {
            JSONObject report = buildReport(titleBox, descBox,
                    diagCheck, crashCheck, logsCheck);
            if (report != null) {
                shareText("[LeafHost Bug] " + report.optString("title"),
                        reportText(report));
            }
        }), weightLp());
        shareRow.addView(spacer(8));
        shareRow.addView(ghostBtn("Copy Report", v -> {
            JSONObject report = buildReport(titleBox, descBox,
                    diagCheck, crashCheck, logsCheck);
            if (report == null) return;
            ClipboardManager cm = (ClipboardManager)
                    getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(
                        "LeafHost bug report", reportText(report)));
                toast("Report copied");
            }
        }), weightLp());
        actions.addView(shareRow);
        actions.addView(spacerH(8));
        actions.addView(ghostBtn("Email Report", v -> {
            JSONObject report = buildReport(titleBox, descBox,
                    diagCheck, crashCheck, logsCheck);
            if (report == null) return;
            try {
                Intent i = new Intent(Intent.ACTION_SENDTO,
                        Uri.parse("mailto:j4kiteach@gmail.com"));
                i.putExtra(Intent.EXTRA_SUBJECT,
                        "[LeafHost Bug] " + report.optString("title"));
                i.putExtra(Intent.EXTRA_TEXT, reportText(report));
                startActivity(i);
            } catch (Exception e) {
                toast("No email app found. Use Share or Copy instead.");
            }
        }));
        fullWidthButtons(actions);
        col.addView(actions);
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
                conn.setRequestProperty("User-Agent", "LeafHost/0.6.1");
                int code = conn.getResponseCode();
                if (code == 404) {
                    runOnUiThread(() -> toast("No public release yet. You are on V0.6.1."));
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
                AlertManager.notifyUpdateAvailable(this, tag, html);
                runOnUiThread(() -> new AlertDialog.Builder(this)
                        .setTitle("LeafHost Update")
                        .setMessage("Latest release: " + tag + "\nInstalled: V0.6.1")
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
        view.setPadding(dp(18), dp(6), dp(18), 0);
        view.addView(text(WELCOME_TEXT, 13, Ui.text(this), false));
        LinearLayout links = row();
        links.setPadding(0, dp(14), 0, 0);
        links.addView(chipBtn("View Terms", false,
                v -> showTextDialog("Terms of Use", TERMS_TEXT)), weightLp(36));
        links.addView(spacer(8));
        links.addView(chipBtn("View Privacy", false,
                v -> showTextDialog("Privacy Policy", PRIVACY_TEXT)), weightLp(36));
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
        tv.setTextSize(13);
        tv.setPadding(dp(18), dp(14), dp(18), dp(14));
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this).setTitle(title).setView(sv)
                .setPositiveButton("Close", null).show();
    }

    private static final String ACCEPTABLE_TEXT =
            "LeafHost runs your bots locally on your phone. You are responsible for the bots you create and run. By using LeafHost, you agree to the Terms of Use and Privacy Policy.\n\n"
            + "The following are not allowed:\n"
            + "- Illegal services, content, or activity\n"
            + "- Scams, phishing, or stolen accounts or tokens\n"
            + "- Spam or mass unsolicited messages\n"
            + "- Malware, or code that harms people, devices, or services\n"
            + "- Harassment, threats, or abuse of other people\n"
            + "- Copyright abuse or infringement\n"
            + "- Evading a suspension or ban with a new identity\n\n"
            + "For platform safety, content and activity may be reviewed by LeafHost moderators. Your bot tokens and private secrets always stay on your phone and are never uploaded.\n\n"
            + "Violations may result in a warning, a temporary suspension, or a permanent ban from the platform. If you believe a decision was made in error, you may contact J4K iTeach support to appeal.\n\n"
            + "Keep bot tokens secret. Never share them in code, logs, or screenshots.\n\n";

    private static final String PRIVACY_TEXT =
            "LeafHost Privacy Policy (V0.6.1)\n\n"
            + "No login is required. Your identity is a random LeafHost ID generated on this device. Losing the device, clearing app data, or performing a factory reset removes the identity unless you restore a backup containing it.\n\n"
            + "What stays on your phone: your bot code, environment secrets and tokens, local databases, logs, and installed packages. Environment secrets are never uploaded and are excluded from backups unless you explicitly enable that option.\n\n"
            + "Activity information: LeafHost records basic activity on this device, such as bots created, started, stopped, or crashed, packages installed, files imported or exported, and permission or backup changes, together with timestamps, your LeafHost ID, and bot name, language, and running state. This information is sent to the LeafHost safety service so that LeafHost moderators can review platform activity and enforce the rules, and a silent heartbeat every 60 seconds while the app or its foreground service is alive reports your LeafHost ID, running-bot count, app version, and platform so moderators can see that you are online. You may view and export your activity log in Settings.\n\n"
            + "Bot file review: only following a user report or a suspected rule violation, bot files such as code, package manifests, and logs may be uploaded and reviewed by LeafHost moderators. Uploads always exclude environment secrets, installed packages, databases, and binaries, and are size-capped. Data is encrypted in transit and at rest; however, LeafHost is not end-to-end private from platform moderation, as authorized moderators may review the information described above.\n\n"
            + "Moderation commands and live logs (V0.4.7): to investigate reports and enforce the rules, the Owner and Moderators may request a bot's file list (names and sizes only), view a bot file, request recent logs, and start, stop, or restart a bot remotely; only the Owner may edit a bot file remotely, and every remote edit keeps a backup copy on your phone and is recorded in your activity log. While a bot is running, its recent log lines (secrets masked, at most 100 lines per minute) are sent to the safety service so moderators can follow live logs. Environment secrets, installed packages, and databases are always excluded from file lists, file viewing, and remote edits, and secrets are masked in uploaded file content and logs.\n\n"
            + "Webhooks (optional, V0.6.1): if you enable a webhook for a bot, LeafHost registers a public receiving address on the safety service. Only a hash of the webhook secret is stored there; the secret itself, your bot token and your environment values never appear in the address. Incoming payloads are held for a maximum of 10 minutes, delivered to your bot on this phone (127.0.0.1), and are not read by LeafHost moderators in normal operation. Keeping webhooks enabled uses a long-poll connection, which uses some battery and data.\n\n"
            + "Website hosting (optional, V0.6.1): if you enable website hosting for a bot, requests to its public address pass through the safety service and are held there only briefly (about 20 seconds) while your phone answers. Only a hash of the website secret is stored; request bodies and cookies are never logged. Anyone who has the website address can view the site, so share it only with people you trust.\n\n"
            + "Alerts and backups: alerts are off by default and are enabled only in Settings; they are shown on this device and are not sent to the safety service. Backup exports are written where you choose (for example Downloads/LeafHost) and include environment secrets only if you explicitly enable that option, which is off by default.\n\n"
            + "Never collected: bot tokens, passwords, private chats, contacts, or location. Network traffic goes to the services your bots use, to package registries when you install packages, and to the optional update check.\n\n"
            + "Backup: if you choose a backup folder, your backup file is written there and survives uninstalling the app. A factory reset or deleting that folder destroys it. On-device activity is capped and may be cleared; safety-service information is retained only while needed for safety and audit purposes. LeafHost is not intended for children under 13, or the minimum age in your country.\n\n"
            + "Powered by J4K iTeach, Inc.\n\n";

    private static final String TERMS_TEXT =
            "LeafHost Terms of Use (V0.6.1)\n\n"
            + "LeafHost is local hosting software. Your bots run on your phone using your processor, memory, storage, battery, and internet connection. Closing or swiping the app away does not stop running bots. Bots stop when you stop them, use Force Stop, the phone is off or out of battery, or there is no internet. Continuous uptime is not guaranteed.\n\n"
            + "No login is required. Your LeafHost ID is your identity, and you are responsible for keeping your device, backup folder, and bot tokens secure. A lost identity cannot be recovered without your backup.\n\n"
            + "Acceptable use: illegal activity, scams, phishing, stolen tokens or accounts, spam, malware, harassment, copyright abuse, and ban evasion are prohibited. You must follow the terms of Telegram, Discord, and every other platform your bots use. You are responsible for your bots and code, and you should only run code that you trust.\n\n"
            + "Enforcement: violations may result in a warning, a temporary suspension, or a permanent ban from the platform. For platform safety, content and activity may be reviewed by LeafHost moderators. You may appeal through J4K iTeach support using your LeafHost ID.\n\n"
            + "Moderation and encryption: as described in the Privacy Policy, activity information and reported bot files may be reviewed by LeafHost moderators, moderators may request file lists, file views and logs and may start, stop or restart a bot remotely (only the Owner may edit a bot file remotely, with an on-device backup), and recent masked log lines of running bots are sent to the safety service, while environment secrets never leave your phone. Data is encrypted in transit and at rest; LeafHost is not end-to-end private from platform moderation.\n\n"
            + "Webhooks and websites: if you enable a webhook or website address for a bot, you are responsible for what you receive and publish through it, and for keeping its secret private. Anyone who has a website address can view that site. Webhook and website traffic passes through the safety service as described in the Privacy Policy; do not use these features for illegal content, spam, phishing, or evading a suspension or ban.\n\n"
            + "Alerts are optional and off by default; enabling them does not guarantee delivery, because Android, battery settings, and network conditions can delay or suppress notifications.\n\n"
            + "Backups survive uninstalling the app only in your chosen folder; a factory reset removes them. LeafHost is provided as-is, without warranty, and liability is limited to the maximum extent permitted by law. Updates may change features and these terms, and material changes will be disclosed in the app.\n\n"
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
                if (name.toLowerCase().endsWith(".zip")) {
                    byte[] bytes = BotStore.readAll(in, 100 * 1024 * 1024);
                    in.close();
                    // LeafHost backup? Offer restore (same bot ID,
                    // overwriting) instead of a plain project import.
                    org.json.JSONObject manifest =
                            BackupManager.readManifest(bytes);
                    if (manifest != null) {
                        showBackupRestoreDialog(name, bytes, manifest);
                    } else {
                    BotStore.ZipImport imp = BotStore.analyzeZip(name, bytes);
                    LinearLayout zipBody = column();
                    zipBody.setPadding(dp(20), dp(8), dp(20), 0);
                    zipBody.addView(text(imp.info.summary()
                            + "\n\nThe full folder structure will be "
                            + "preserved and the entry file will run "
                            + "from the project root.", 14, Ui.text(this), false));
                    final android.widget.CheckBox dbCheck =
                            new android.widget.CheckBox(this);
                    boolean offerDbChoice = !imp.info.mainDatabase.isEmpty()
                            && !imp.info.mainDatabase.equals("data.db");
                    if (offerDbChoice) {
                        dbCheck.setText("Use \"" + imp.info.mainDatabase
                                + "\" as the bot database (data.db)");
                        dbCheck.setChecked(true);
                        dbCheck.setTextColor(Ui.text(this));
                        zipBody.addView(dbCheck);
                    }
                    new AlertDialog.Builder(this)
                            .setTitle("Import " + imp.botName + "?")
                            .setView(zipBody)
                            .setPositiveButton("Create Bot", (d, w) -> {
                                imp.useDatabaseAsMain = !offerDbChoice
                                        || dbCheck.isChecked();
                                try {
                                    BotStore.Bot bot = BotStore.importZip(this, imp);
                                    LogStore.add(bot.id, "OK", "Bot imported from zip: "
                                            + bot.name + " (entry " + bot.entry + ")");
                                    ActivityLog.record(this, "bot_imported", bot.id,
                                            bot.name + " (" + bot.languageLabel()
                                                    + ", entry " + bot.entry + ")");
                                    BackupManager.scheduleAutoBackup(this);
                                    toast("Imported " + bot.name);
                                    detailTab = 3;
                                    openDetail(bot.id);
                                } catch (Exception e) {
                                    toast("Import failed: " + e.getMessage());
                                }
                            })
                            .setNegativeButton("Cancel", null)
                            .show();
                    }
                } else {
                    BotStore.Bot bot = BotStore.importBot(this, name, in);
                    in.close();
                    LogStore.add(bot.id, "OK", "Bot imported: " + bot.name);
                    ActivityLog.record(this, "bot_imported", bot.id,
                            bot.name + " (" + bot.languageLabel() + ")");
                    BackupManager.scheduleAutoBackup(this);
                    toast("Imported " + bot.name);
                    openDetail(bot.id);
                }
            } else if (requestCode == REQ_UPLOAD_FILE && pendingUploadBot != null) {
                String name = queryDisplayName(uri);
                String rel = pendingUploadFolder == null
                        || pendingUploadFolder.isEmpty()
                        ? name : pendingUploadFolder + "/" + name;
                File target = BotStore.safeResolve(pendingUploadBot, rel);
                if (target == null) throw new Exception("Invalid destination path");
                if (target.getParentFile() != null) target.getParentFile().mkdirs();
                try (InputStream in = getContentResolver().openInputStream(uri);
                     OutputStream out = new java.io.FileOutputStream(target)) {
                    if (in == null) throw new Exception("Could not open file");
                    byte[] buf = new byte[8192];
                    int n;
                    long total = 0;
                    while ((n = in.read(buf)) > 0) {
                        total += n;
                        if (total > 50L * 1024 * 1024) {
                            throw new Exception("File too large (50 MB limit)");
                        }
                        out.write(buf, 0, n);
                    }
                }
                ActivityLog.record(this, "file_uploaded",
                        pendingUploadBot.id, rel);
                BackupManager.scheduleAutoBackup(this);
                toast("Uploaded " + rel);
                openDetail(pendingUploadBot.id);
            } else if (requestCode == REQ_EXPORT_FILE && pendingExportFile != null) {
                try (InputStream in = new FileInputStream(pendingExportFile);
                     OutputStream out = getContentResolver().openOutputStream(uri)) {
                    if (out == null) throw new Exception("Could not open destination");
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                toast("Exported " + pendingExportFile.getName());
            } else if (requestCode == REQ_EXPORT_ZIP && pendingExportBot != null) {
                OutputStream out = getContentResolver().openOutputStream(uri);
                if (out == null) throw new Exception("Could not open destination");
                out.write(BackupManager.buildBotBackupZip(this,
                        pendingExportBot, pendingExportEnv));
                out.close();
                ActivityLog.record(this, "bot_exported", pendingExportBot.id, pendingExportBot.name);
                toast(pendingExportEnv
                        ? "Backup exported. Warning: zip includes env secrets."
                        : "Backup exported (env secrets excluded).");
            } else if (requestCode == REQ_IMPORT_DB && pendingImportDbBot != null) {
                handleDbImport(pendingImportDbBot, uri);
            } else if (requestCode == REQ_EXPORT_DB && pendingExportDbBot != null) {
                DbManager.checkpoint(pendingExportDbBot.dbFile());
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


    /**
     * A picked zip is a LeafHost backup (manifest recognized): restore
     * it over the same bot ID(s), or import a single-bot backup as a
     * new bot. Restoring stops affected running bots first and keeps
     * existing env secrets when the backup excluded env.
     */
    private void showBackupRestoreDialog(String name, byte[] bytes,
                                         org.json.JSONObject manifest) {
        String kind = manifest.optString("kind", "all-bots-backup");
        boolean single = "bot-backup".equals(kind);
        org.json.JSONObject botMeta = manifest.optJSONObject("bot");
        String botName = botMeta == null ? ""
                : botMeta.optString("name", "");
        String version = manifest.optString("leafHostVersion",
                manifest.optString("version", ""));
        String created = manifest.optString("createdAtText", "");
        boolean envIncluded = manifest.optBoolean("includeEnv", false);
        String message = (single
                ? "LeafHost backup of \"" + botName + "\"."
                : "LeafHost backup of all bots.")
                + (version.isEmpty() ? "" : "\nLeafHost version: " + version)
                + (created.isEmpty() ? "" : "\nCreated: " + created)
                + "\nEnv secrets: " + (envIncluded
                        ? "included in this backup"
                        : "not included (existing env on this phone is kept)")
                + "\n\nRestore writes the backup over the bot(s) with "
                + "the same ID on this phone, stopping them first. "
                + "Installed packages are not in the backup; reinstall "
                + "them from the Pkgs tab after restore.";
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle("Restore LeafHost backup?")
                .setMessage(message)
                .setPositiveButton("Restore backup", (d, w) -> {
                    toast("Restoring backup...");
                    new Thread(() -> {
                        try {
                            java.util.Set<String> affected =
                                    new java.util.HashSet<>();
                            if (botMeta != null) {
                                affected.add(botMeta.optString("id", ""));
                            }
                            org.json.JSONArray botsArr =
                                    manifest.optJSONArray("bots");
                            if (botsArr != null) {
                                for (int i = 0; i < botsArr.length(); i++) {
                                    org.json.JSONObject bm =
                                            botsArr.optJSONObject(i);
                                    if (bm != null) {
                                        affected.add(bm.optString("id", ""));
                                    }
                                }
                            }
                            for (BotStore.Bot b : BotStore.list(this)) {
                                // Legacy backups carry no bot list:
                                // stop everything rather than restore
                                // under a running bot.
                                if (!affected.isEmpty()
                                        && !affected.contains(b.id)) {
                                    continue;
                                }
                                if (BotEngine.isRunning(b.id)
                                        || BotEngine.isStarting(b.id)) {
                                    BotEngine.stop(this, b);
                                }
                            }
                            int n = BackupManager.restoreFromZip(this, bytes);
                            BackupManager.scheduleAutoBackup(this);
                            runOnUiThread(() -> {
                                toast("Restored " + n + " bot(s) from backup");
                                detailBotId = null;
                                showTab(TAB_BOTS);
                            });
                        } catch (Exception e) {
                            runOnUiThread(() -> toast(
                                    "Restore failed: " + e.getMessage()));
                        }
                    }, "leafhost-restore").start();
                })
                .setNegativeButton("Cancel", null);
        if (single) {
            builder.setNeutralButton("Import as new bot", (d, w) -> {
                try {
                    BotStore.ZipImport imp =
                            BotStore.analyzeZip(name, bytes);
                    BotStore.Bot bot = BotStore.importZip(this, imp);
                    ActivityLog.record(this, "bot_imported", bot.id,
                            bot.name + " (from LeafHost backup)");
                    BackupManager.scheduleAutoBackup(this);
                    toast("Imported " + bot.name + " as a new bot");
                    openDetail(bot.id);
                } catch (Exception e) {
                    toast("Import failed: " + e.getMessage());
                }
            });
        }
        builder.show();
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
        l.setPadding(dp(12), dp(11), dp(12), dp(11));
        return l;
    }

    private View emptyCard(String msg) {
        LinearLayout c = card();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        c.setLayoutParams(lp);
        c.addView(text(msg, 13, Ui.muted(this), false));
        return c;
    }

    /** Standard buttons: primary/ghost 44dp, chip 36dp, single line. */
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
        Button b = baseBtn(label, click, 44, 13);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(Ui.onAccent());
        b.setBackground(Ui.round(this, Ui.accent(), 14));
        return b;
    }

    private Button ghostBtn(String label, View.OnClickListener click) {
        Button b = baseBtn(label, click, 44, 13);
        b.setTextColor(Ui.text(this));
        android.graphics.drawable.GradientDrawable g = Ui.round(this, Ui.card(this), 14);
        g.setStroke(Math.max(1, dp(1)), Ui.border(this));
        b.setBackground(g);
        return b;
    }

    private Button chipBtn(String label, boolean selected, View.OnClickListener click) {
        Button b = baseBtn(label, click, 36, 12);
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

    private LinearLayout.LayoutParams weightLp() { return weightLp(44); }

    private LinearLayout.LayoutParams weightLp(int heightDp) {
        return new LinearLayout.LayoutParams(0, dp(heightDp), 1);
    }

    private LinearLayout.LayoutParams fullLp() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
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
            chipRow.addView(empty, weightLp(36));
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
