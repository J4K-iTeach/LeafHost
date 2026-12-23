package com.j4k.leafhost;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Log alerts (V0.6.0), enabled only in Settings.
 *
 * The master toggle is OFF by default and nothing is posted while it
 * is off. Turning it on is the moment the Android notification
 * permission is requested (API 33+). Per-type toggles cover bot crash,
 * bot stopped unexpectedly / offline, low battery while bots run,
 * health critical / not responding, and LeafHost update available.
 *
 * Alerts post to the "LeafHost Alerts" channel, name the bot, and
 * open its logs when tapped. Repeats for the same bot and type are
 * deduped with a cooldown and summarized ("N similar alerts were
 * suppressed"), so a crash loop cannot spam. Optional quiet hours
 * pause alerts overnight. Battery and health are checked from the
 * existing RuntimeService / UI tick (throttled here), never from a
 * new wakeup.
 */
public final class AlertManager {
    private AlertManager() {}

    public static final String EXTRA_BOT_ID = "alert_bot_id";
    public static final String EXTRA_OPEN = "alert_open";
    public static final String OPEN_LOGS = "logs";
    public static final String OPEN_SETTINGS = "settings";
    public static final String OPEN_HOME = "home";
    public static final int REQ_ALERTS = 49;

    public static final String TYPE_CRASH = "crash";
    public static final String TYPE_STOPPED = "stopped";
    public static final String TYPE_BATTERY = "battery";
    public static final String TYPE_HEALTH = "health";
    public static final String TYPE_UPDATE = "update";

    private static final String CHANNEL_ID = "leafhost_alerts";
    private static final long COOLDOWN_MS = 10 * 60 * 1000L;
    private static final long BATTERY_COOLDOWN_MS = 60 * 60 * 1000L;
    private static final long HEALTH_COOLDOWN_MS = 30 * 60 * 1000L;
    private static final long TICK_THROTTLE_MS = 55 * 1000L;
    private static final long HEALTH_CHECK_MS = 5 * 60 * 1000L;
    private static long lastTickAt = 0;
    private static long lastHealthCheckAt = 0;

    // ------------------------------------------------------------ settings

    private static SharedPreferences prefs(Context c) {
        return Ui.prefs(c.getApplicationContext());
    }

    public static boolean masterEnabled(Context c) {
        return prefs(c).getBoolean("alerts_master", false);
    }

    public static boolean typeEnabled(Context c, String type) {
        return prefs(c).getBoolean("alerts_" + type, true);
    }

    public static int batteryThreshold(Context c) {
        int v = prefs(c).getInt("alerts_battery_threshold", 20);
        return Math.max(5, Math.min(50, v));
    }

    public static boolean quietEnabled(Context c) {
        return prefs(c).getBoolean("alerts_quiet", false);
    }

    public static int quietStart(Context c) {
        return clampHour(prefs(c).getInt("alerts_quiet_start", 22));
    }

    public static int quietEnd(Context c) {
        return clampHour(prefs(c).getInt("alerts_quiet_end", 7));
    }

    private static int clampHour(int h) {
        return Math.max(0, Math.min(23, h));
    }

    static String hourLabel(int hour) {
        int h = clampHour(hour);
        int shown = h % 12 == 0 ? 12 : h % 12;
        return shown + ":00 " + (h < 12 ? "AM" : "PM");
    }

    // ----------------------------------------------------------- pure gate

    /** Quiet-hours test; supports ranges wrapping past midnight. */
    public static boolean inQuietHours(int hour, int start, int end) {
        int h = clampHour(hour), s = clampHour(start), e = clampHour(end);
        if (s == e) return false;
        if (s < e) return h >= s && h < e;
        return h >= s || h < e;
    }

    public static long cooldownFor(String type) {
        if (TYPE_BATTERY.equals(type)) return BATTERY_COOLDOWN_MS;
        if (TYPE_HEALTH.equals(type)) return HEALTH_COOLDOWN_MS;
        return COOLDOWN_MS;
    }

    /**
     * The whole send decision in one pure function: master switch,
     * per-type switch, quiet hours, then per bot+type cooldown.
     */
    public static boolean shouldNotify(boolean master, boolean typeOn,
                                       boolean quiet, int hour,
                                       int quietStart, int quietEnd,
                                       long lastSentAt, long now,
                                       long cooldownMs) {
        if (!master || !typeOn) return false;
        if (quiet && inQuietHours(hour, quietStart, quietEnd)) {
            return false;
        }
        return lastSentAt <= 0 || now - lastSentAt >= cooldownMs;
    }

    /** True when tag (e.g. "v0.6.0") is newer than the installed one. */
    public static boolean isNewerVersion(String tag, String installed) {
        int[] a = versionParts(tag);
        int[] b = versionParts(installed);
        if (a.length == 0) return false;
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int x = i < a.length ? a[i] : 0;
            int y = i < b.length ? b[i] : 0;
            if (x != y) return x > y;
        }
        return false;
    }

    private static int[] versionParts(String v) {
        if (v == null) return new int[0];
        String s = v.trim().toLowerCase(Locale.US);
        if (s.startsWith("v")) s = s.substring(1);
        int cut = s.length();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (!Character.isDigit(ch) && ch != '.') { cut = i; break; }
        }
        s = s.substring(0, cut);
        if (s.isEmpty()) return new int[0];
        String[] parts = s.split("\\.");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try { out[i] = Integer.parseInt(parts[i]); }
            catch (NumberFormatException e) { out[i] = 0; }
        }
        return out;
    }

    private static String installedVersion(Context c) {
        try {
            String v = c.getPackageManager()
                    .getPackageInfo(c.getPackageName(), 0).versionName;
            return v == null ? "" : v;
        } catch (Exception e) {
            return "";
        }
    }

    // -------------------------------------------------------- notification

    private static void ensureChannel(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager)
                c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || nm.getNotificationChannel(CHANNEL_ID) != null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "LeafHost Alerts",
                NotificationManager.IMPORTANCE_DEFAULT);
        channel.setDescription("Bot crash, stopped, battery, health "
                + "and update alerts you enabled in Settings");
        nm.createNotificationChannel(channel);
    }

    private static boolean permissionGranted(Context c) {
        return Build.VERSION.SDK_INT < 33
                || c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        == PackageManager.PERMISSION_GRANTED;
    }

    private static String botName(Context c, String botId) {
        BotStore.Bot bot = BotStore.get(c, botId);
        return bot != null && bot.name != null && !bot.name.isEmpty()
                ? bot.name : String.valueOf(botId);
    }

    private static String lastLine(String text) {
        if (text == null) return "";
        String[] lines = LogStore.mask(text).trim().split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (!line.isEmpty()) {
                return line.length() > 140
                        ? line.substring(0, 140) + "…" : line;
            }
        }
        return "";
    }

    /**
     * Post one alert if every gate passes. Returns true when a
     * notification was actually posted. Suppressed repeats are
     * counted and summarized on the next posted alert of the same
     * bot and type.
     */
    private static synchronized boolean post(Context context, String type,
                                             String botId, String title,
                                             String body, String open,
                                             String viewUrl) {
        return post(context, type, botId, title, body, open, viewUrl,
                false);
    }

    private static synchronized boolean post(Context context, String type,
                                             String botId, String title,
                                             String body, String open,
                                             String viewUrl,
                                             boolean bypassQuiet) {
        Context c = context.getApplicationContext();
        if (!masterEnabled(c) || !typeEnabled(c, type)) return false;
        if (!permissionGranted(c)) return false;
        SharedPreferences p = prefs(c);
        String key = type + "_" + (botId == null ? "" : botId);
        long now = System.currentTimeMillis();
        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        boolean allowed = shouldNotify(true, true,
                quietEnabled(c) && !bypassQuiet, hour,
                quietStart(c), quietEnd(c),
                p.getLong("alert_last_" + key, 0), now, cooldownFor(type));
        if (!allowed) {
            p.edit().putInt("alert_suppressed_" + key,
                    p.getInt("alert_suppressed_" + key, 0) + 1).apply();
            return false;
        }
        int suppressed = p.getInt("alert_suppressed_" + key, 0);
        String shownBody = body;
        if (suppressed > 0) {
            shownBody += " (" + suppressed + " similar alert"
                    + (suppressed == 1 ? " was" : "s were")
                    + " suppressed to avoid spam.)";
        }
        ensureChannel(c);
        Intent intent;
        if (viewUrl != null && !viewUrl.isEmpty()) {
            intent = new Intent(Intent.ACTION_VIEW, Uri.parse(viewUrl));
        } else {
            intent = new Intent(c, MainActivity.class);
            intent.putExtra(EXTRA_BOT_ID, botId == null ? "" : botId);
            intent.putExtra(EXTRA_OPEN, open == null ? OPEN_LOGS : open);
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int id = 2000 + Math.abs(key.hashCode() % 100000);
        PendingIntent pending = PendingIntent.getActivity(c, id, intent,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(c, CHANNEL_ID)
                : new Notification.Builder(c);
        Notification notification = builder
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(shownBody)
                .setStyle(new Notification.BigTextStyle()
                        .bigText(shownBody))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .build();
        NotificationManager nm = (NotificationManager)
                c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return false;
        try {
            nm.notify(id, notification);
        } catch (Exception e) {
            return false;
        }
        p.edit().putLong("alert_last_" + key, now)
                .putInt("alert_suppressed_" + key, 0).apply();
        LogStore.add(botId == null || botId.isEmpty() ? "leafhost" : botId,
                "WARN", "Alert sent: " + title);
        return true;
    }

    // -------------------------------------------------------------- events

    public static void notifyCrash(Context c, String botId, String error) {
        if (c == null || botId == null) return;
        String name = botName(c, botId);
        String detail = lastLine(error);
        post(c, TYPE_CRASH, botId, name + " has crashed",
                "Your bot " + name + " crashed and stopped."
                        + (detail.isEmpty() ? "" : " " + detail)
                        + " Open LeafHost to view its logs.",
                OPEN_LOGS, null);
    }

    public static void notifyStoppedUnexpectedly(Context c, String botId,
                                                 String reason) {
        if (c == null || botId == null) return;
        String name = botName(c, botId);
        post(c, TYPE_STOPPED, botId, name + " has stopped",
                "Your bot " + name + " stopped unexpectedly"
                        + (reason == null || reason.isEmpty()
                                ? "." : ": " + reason)
                        + " Open LeafHost to view its logs.",
                OPEN_LOGS, null);
    }

    public static void notifyHealthCritical(Context c, BotStore.Bot bot,
                                            List<String> reasons) {
        if (c == null || bot == null) return;
        String detail = reasons == null || reasons.isEmpty()
                ? "It may not be responding."
                : reasons.get(0);
        post(c, TYPE_HEALTH, bot.id, bot.name + " requires attention",
                "Health is critical for " + bot.name + ". " + detail
                        + " Open LeafHost to view its logs.",
                OPEN_LOGS, null);
    }

    public static void notifyBatteryLow(Context c, int pct,
                                        int runningBots) {
        if (c == null) return;
        post(c, TYPE_BATTERY, "", "Battery low: " + pct + "%",
                "Battery is at " + pct + "% and not charging while "
                        + runningBots + (runningBots == 1
                                ? " bot is" : " bots are")
                        + " running. Connect the charger to keep them online.",
                OPEN_HOME, null);
    }

    /**
     * Tie-in for the existing update checker: call with its result.
     * Posts once per newer release tag, only when alerts are enabled.
     */
    public static void notifyUpdateAvailable(Context c, String tag,
                                             String releaseUrl) {
        if (c == null || tag == null || tag.trim().isEmpty()) return;
        if (!masterEnabled(c) || !typeEnabled(c, TYPE_UPDATE)) return;
        if (!isNewerVersion(tag, installedVersion(c))) return;
        SharedPreferences p = prefs(c);
        if (tag.equals(p.getString("alert_update_tag", ""))) return;
        boolean posted = post(c, TYPE_UPDATE, "",
                "LeafHost update available",
                "LeafHost " + tag + " is available (installed: "
                        + installedVersion(c)
                        + "). Open LeafHost to view the release page.",
                OPEN_SETTINGS, releaseUrl);
        if (posted) {
            p.edit().putString("alert_update_tag", tag).apply();
        }
    }

    // ------------------------------------------------- periodic tick checks

    /**
     * Battery, stopped-offline and health checks, driven by the
     * existing RuntimeService tick and the MainActivity ticker.
     * Throttled internally; a no-op while alerts are off, so it adds
     * no wakeups of its own.
     */
    public static void onRuntimeTick(Context context) {
        if (context == null) return;
        Context c = context.getApplicationContext();
        if (!masterEnabled(c)) return;
        long now = System.currentTimeMillis();
        synchronized (AlertManager.class) {
            if (now - lastTickAt < TICK_THROTTLE_MS) return;
            lastTickAt = now;
        }
        try {
            checkBattery(c);
        } catch (Exception ignored) {}
        synchronized (AlertManager.class) {
            if (now - lastHealthCheckAt < HEALTH_CHECK_MS) return;
            lastHealthCheckAt = now;
        }
        try {
            checkBots(c, now);
        } catch (Exception ignored) {}
    }

    private static void checkBattery(Context c) {
        if (!typeEnabled(c, TYPE_BATTERY)) return;
        BatteryManager bm = (BatteryManager)
                c.getSystemService(Context.BATTERY_SERVICE);
        if (bm == null) return;
        int pct = bm.getIntProperty(
                BatteryManager.BATTERY_PROPERTY_CAPACITY);
        if (pct < 0) return;
        int threshold = batteryThreshold(c);
        if (bm.isCharging() || pct > threshold + 5) {
            // Recovered: the next drop below the threshold alerts
            // again instead of waiting out the cooldown.
            prefs(c).edit().remove("alert_last_" + TYPE_BATTERY + "_")
                    .remove("alert_suppressed_" + TYPE_BATTERY + "_")
                    .apply();
            return;
        }
        int running = BotEngine.runningCount();
        if (pct <= threshold && running > 0) {
            notifyBatteryLow(c, pct, running);
        }
    }

    private static void checkBots(Context c, long now) {
        boolean wantStopped = typeEnabled(c, TYPE_STOPPED);
        boolean wantHealth = typeEnabled(c, TYPE_HEALTH);
        if (!wantStopped && !wantHealth) return;
        Set<String> desired = BotEngine.desiredRunning(c);
        for (BotStore.Bot bot : BotStore.list(c)) {
            BotEngine.State st = BotEngine.state(bot.id);
            boolean active = st.running || st.starting
                    || st.stopping || st.restarting;
            if (wantStopped && desired.contains(bot.id) && !active
                    && st.nextRestartAt <= now
                    && (st.lastCrashAt <= 0
                            || now - st.lastCrashAt > COOLDOWN_MS)) {
                // Desired running but offline, with no restart already
                // scheduled and no fresh crash alert covering it (for
                // example the Node engine died). The watchdog keeps
                // trying; this only informs the user.
                notifyStoppedUnexpectedly(c, bot.id,
                        "it should be running but is offline");
            }
            if (wantHealth && (active || desired.contains(bot.id)
                    || (st.lastCrashAt > 0
                            && now - st.lastCrashAt < 3600000L))) {
                HealthMonitor.Snapshot snap =
                        HealthMonitor.snapshot(c, bot);
                if ("Critical".equals(snap.state)) {
                    notifyHealthCritical(c, bot, snap.reasons);
                }
            }
        }
    }

    // ------------------------------------------------------- settings UI

    /**
     * Settings → Alerts section. Master toggle off by default;
     * enabling it requests the notification permission then and only
     * then. Per-type toggles are enabled only while the master is on.
     * State updates in place, so the Settings scroll position is kept;
     * refresh is accepted for callers that rebuild the screen.
     */
    public static View buildSettingsSection(Activity activity,
                                            Runnable refresh) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.cardBg(activity));
        card.setPadding(dp(activity, 12), dp(activity, 11),
                dp(activity, 12), dp(activity, 11));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(activity, 12);
        card.setLayoutParams(lp);
        card.addView(text(activity, "ALERTS", 12, Ui.accent(), true));
        card.addView(pad(activity, text(activity,
                "Notifications for bot crashes, unexpected stops, low "
                        + "battery and LeafHost updates. "
                        + "Off by default; nothing is sent while alerts "
                        + "are off.",
                12, Ui.muted(activity), false), 0, 6, 0, 0));

        List<View> gated = new ArrayList<>();
        TextView permissionNote = text(activity, "", 12,
                0xFFFBBF24, false);

        Switch master = new Switch(activity);
        master.setChecked(masterEnabled(activity));
        LinearLayout masterRow = switchRow(activity, "Enable alerts",
                "Master switch for every alert below", master);
        card.addView(masterRow);
        card.addView(permissionNote);

        String[][] types = {
                {TYPE_CRASH, "Bot crashed",
                        "A bot crashes with an error"},
                {TYPE_STOPPED, "Bot stopped unexpectedly",
                        "A bot stops on its own or goes offline"},
                {TYPE_BATTERY, "Low battery",
                        "Battery at or below the threshold while bots run"},
                {TYPE_UPDATE, "LeafHost update available",
                        "A newer LeafHost release is found by the "
                                + "update checker"},
        };
        for (String[] type : types) {
            Switch sw = new Switch(activity);
            sw.setChecked(typeEnabled(activity, type[0]));
            final String key = "alerts_" + type[0];
            sw.setOnCheckedChangeListener((btn, checked) ->
                    prefs(activity).edit().putBoolean(key, checked)
                            .apply());
            LinearLayout r = switchRow(activity, type[1], type[2], sw);
            gated.add(r);
            card.addView(r);
        }

        // Battery threshold chips.
        LinearLayout thresholdBox = new LinearLayout(activity);
        thresholdBox.setOrientation(LinearLayout.VERTICAL);
        thresholdBox.addView(pad(activity, text(activity,
                "Low-battery threshold", 13, Ui.text(activity), true),
                0, 8, 0, 6));
        LinearLayout chips = new LinearLayout(activity);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        int[] thresholds = {10, 15, 20, 25, 30};
        List<Button> chipButtons = new ArrayList<>();
        for (int i = 0; i < thresholds.length; i++) {
            final int value = thresholds[i];
            Button chip = baseBtn(activity, value + "%", 36);
            chip.setOnClickListener(v -> {
                prefs(activity).edit()
                        .putInt("alerts_battery_threshold", value).apply();
                styleChips(activity, chipButtons, thresholds, value);
            });
            chipButtons.add(chip);
            if (i > 0) chips.addView(spacer(activity, 6));
            chips.addView(chip, new LinearLayout.LayoutParams(0,
                    dp(activity, 36), 1));
        }
        styleChips(activity, chipButtons, thresholds,
                batteryThreshold(activity));
        thresholdBox.addView(chips);
        gated.add(thresholdBox);
        card.addView(thresholdBox);

        // Quiet hours.
        Switch quiet = new Switch(activity);
        quiet.setChecked(quietEnabled(activity));
        LinearLayout quietRow = switchRow(activity, "Quiet hours",
                "Pause alerts overnight; repeats are counted and "
                        + "summarized with the next alert", quiet);
        gated.add(quietRow);
        card.addView(quietRow);
        LinearLayout quietTimes = new LinearLayout(activity);
        quietTimes.setOrientation(LinearLayout.HORIZONTAL);
        quietTimes.setPadding(0, dp(activity, 4), 0, 0);
        Button startBtn = ghostBtn(activity,
                "From " + hourLabel(quietStart(activity)));
        Button endBtn = ghostBtn(activity,
                "To " + hourLabel(quietEnd(activity)));
        startBtn.setOnClickListener(v -> pickHour(activity,
                "Quiet hours start", quietStart(activity), hour -> {
                    prefs(activity).edit()
                            .putInt("alerts_quiet_start", hour).apply();
                    startBtn.setText("From " + hourLabel(hour));
                }));
        endBtn.setOnClickListener(v -> pickHour(activity,
                "Quiet hours end", quietEnd(activity), hour -> {
                    prefs(activity).edit()
                            .putInt("alerts_quiet_end", hour).apply();
                    endBtn.setText("To " + hourLabel(hour));
                }));
        quietTimes.addView(startBtn, weightLp(activity));
        quietTimes.addView(spacer(activity, 8));
        quietTimes.addView(endBtn, weightLp(activity));
        gated.add(quietTimes);
        card.addView(quietTimes);
        quiet.setOnCheckedChangeListener((btn, checked) -> {
            prefs(activity).edit().putBoolean("alerts_quiet", checked)
                    .apply();
            quietTimes.setAlpha(checked && masterEnabled(activity)
                    ? 1f : 0.45f);
        });

        Button test = ghostBtn(activity, "Send Test Alert");
        test.setOnClickListener(v -> {
            if (!masterEnabled(activity)) {
                Toast.makeText(activity,
                        "Enable alerts first, then send a test.",
                        Toast.LENGTH_LONG).show();
                return;
            }
            if (!permissionGranted(activity)) {
                requestPermission(activity);
                Toast.makeText(activity,
                        "Allow notifications, then send the test again.",
                        Toast.LENGTH_LONG).show();
                return;
            }
            // Test bypasses cooldown and quiet hours on purpose; the
            // master switch and permission above still apply.
            prefs(activity).edit()
                    .remove("alert_last_test_")
                    .remove("alert_suppressed_test_").apply();
            boolean sent = postTest(activity);
            Toast.makeText(activity, sent
                            ? "Test alert sent. Check your notifications."
                            : "Test alert could not be sent.",
                    Toast.LENGTH_LONG).show();
        });
        LinearLayout testRow = new LinearLayout(activity);
        testRow.setOrientation(LinearLayout.HORIZONTAL);
        testRow.setPadding(0, dp(activity, 10), 0, 0);
        testRow.addView(test, weightLp(activity));
        gated.add(testRow);
        card.addView(testRow);

        Runnable applyGate = () -> {
            boolean on = masterEnabled(activity);
            // Options appear only while alerts are enabled.
            for (View v : gated) {
                v.setVisibility(on ? View.VISIBLE : View.GONE);
                if (on) {
                    v.setAlpha(0f);
                    v.animate().alpha(1f).setDuration(180).start();
                }
                setEnabledDeep(v, on);
            }
            quietTimes.setVisibility(
                    on && quietEnabled(activity)
                            ? View.VISIBLE : View.GONE);
            setEnabledDeep(quietTimes, on && quietEnabled(activity));
            permissionNote.setText(on && !permissionGranted(activity)
                    ? "Android notification permission is not granted "
                            + "yet, so alerts cannot be shown. Turn "
                            + "alerts off and on to be asked again, or "
                            + "allow notifications for LeafHost in "
                            + "Android Settings."
                    : "");
            permissionNote.setVisibility(
                    permissionNote.getText().length() == 0
                            ? View.GONE : View.VISIBLE);
        };
        master.setOnCheckedChangeListener((btn, checked) -> {
            prefs(activity).edit().putBoolean("alerts_master", checked)
                    .apply();
            if (checked) {
                ensureChannel(activity);
                if (!permissionGranted(activity)) {
                    requestPermission(activity);
                }
                ActivityLog.record(activity, "alerts_enabled", "", "");
            } else {
                ActivityLog.record(activity, "alerts_disabled", "", "");
            }
            applyGate.run();
        });
        applyGate.run();
        return card;
    }

    private static boolean postTest(Context c) {
        // Reuse the real pipeline with a dedicated type key so the
        // channel, permission and tap target are proven end to end.
        // Quiet hours are bypassed for the test only.
        return post(c, "test", "", "LeafHost test alert",
                "Alerts are working. Bot crash, stopped, battery, "
                        + "health and update alerts will appear "
                        + "like this. Open Settings to review alert options.",
                OPEN_SETTINGS, null, true);
    }

    private static void requestPermission(Activity activity) {
        if (Build.VERSION.SDK_INT >= 33) {
            activity.requestPermissions(
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQ_ALERTS);
        }
    }

    private interface HourPick { void picked(int hour); }

    private static void pickHour(Activity activity, String title,
                                 int current, HourPick pick) {
        String[] labels = new String[24];
        for (int h = 0; h < 24; h++) labels[h] = hourLabel(h);
        new AlertDialog.Builder(activity)
                .setTitle(title)
                .setSingleChoiceItems(labels, clampHour(current),
                        (d, which) -> {
                            pick.picked(which);
                            d.dismiss();
                        })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static void setEnabledDeep(View v, boolean enabled) {
        v.setEnabled(enabled);
        if (v instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) v;
            for (int i = 0; i < group.getChildCount(); i++) {
                setEnabledDeep(group.getChildAt(i), enabled);
            }
        }
    }

    private static void styleChips(Activity a, List<Button> chips,
                                   int[] values, int selected) {
        for (int i = 0; i < chips.size(); i++) {
            Button chip = chips.get(i);
            if (values[i] == selected) {
                chip.setTypeface(Typeface.DEFAULT_BOLD);
                chip.setTextColor(Ui.onAccent());
                chip.setBackground(Ui.round(a, Ui.accent(), 12));
            } else {
                chip.setTypeface(Typeface.DEFAULT);
                chip.setTextColor(Ui.text(a));
                android.graphics.drawable.GradientDrawable g =
                        Ui.round(a, Ui.card(a), 12);
                g.setStroke(Math.max(1, dp(a, 1)), Ui.border(a));
                chip.setBackground(g);
            }
        }
    }

    // ------------------------------------------------------------- helpers

    private static int dp(Context c, float v) { return Ui.dp(c, v); }

    private static TextView text(Context c, String s, int sp, int color,
                                 boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private static LinearLayout switchRow(Activity a, String title,
                                          String sub, Switch sw) {
        LinearLayout r = new LinearLayout(a);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(a, 8), 0, dp(a, 8));
        LinearLayout mid = new LinearLayout(a);
        mid.setOrientation(LinearLayout.VERTICAL);
        mid.addView(text(a, title, 15, Ui.text(a), true));
        mid.addView(text(a, sub, 12, Ui.muted(a), false));
        r.addView(mid, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        r.addView(sw);
        return r;
    }

    private static Button baseBtn(Activity a, String label, int heightDp) {
        Button b = new Button(a);
        b.setText(label);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setMaxLines(1);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setGravity(Gravity.CENTER);
        b.setIncludeFontPadding(false);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(a, heightDp));
        b.setMinimumHeight(dp(a, heightDp));
        b.setPadding(dp(a, 12), 0, dp(a, 12), 0);
        b.setStateListAnimator(null);
        return b;
    }

    private static Button ghostBtn(Activity a, String label) {
        Button b = baseBtn(a, label, 44);
        b.setTextColor(Ui.text(a));
        android.graphics.drawable.GradientDrawable g =
                Ui.round(a, Ui.card(a), 14);
        g.setStroke(Math.max(1, dp(a, 1)), Ui.border(a));
        b.setBackground(g);
        return b;
    }

    private static LinearLayout.LayoutParams weightLp(Activity a) {
        return new LinearLayout.LayoutParams(0, dp(a, 44), 1);
    }

    private static View spacer(Activity a, int widthDp) {
        View v = new View(a);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(a, widthDp), 1));
        return v;
    }

    private static View pad(Activity a, View v, int l, int t, int r,
                            int b) {
        LinearLayout wrap = new LinearLayout(a);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(a, l), dp(a, t), dp(a, r), dp(a, b));
        wrap.addView(v);
        return wrap;
    }
}
