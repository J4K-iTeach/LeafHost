package com.j4k.leafhost;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.Uri;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Webhook tunnel (V0.6.0): each bot can expose a public HTTPS webhook URL
 * on the relay,
 *   https://leafhost-admin.onrender.com/hook/<leafHostId>/<botId>/<secret>
 * Senders (for example Telegram setWebhook) POST to that URL; the relay
 * queues the payload and this manager long-polls it (one held connection,
 * up to 25s per poll) while any webhook is enabled, POSTs the payload to
 * the bot's local HTTP endpoint (default http://127.0.0.1:8080/webhook),
 * and ACKs the bot's status/body back so the original caller receives it
 * when delivery completes within the relay's sync wait (~8s), otherwise
 * the caller already received 202 Accepted and delivery continues from
 * the queue (10 minute TTL, 100 pending per bot on the relay).
 *
 * The secret is generated on-device with SecureRandom and stored only in
 * app-private preferences; the relay receives and stores only its
 * SHA-256 hash. The secret and payload bodies are never logged. Bot
 * tokens/environment values are never part of the URL.
 *
 * Battery: polling runs only while at least one webhook is enabled. It
 * is a single long-poll connection (no rapid polling); on network errors
 * it backs off from 3s to 30s. Keeping a webhook enabled still keeps the
 * radio waking for deliveries, so disable it when the bot does not need
 * inbound webhooks.
 */
public final class WebhookManager {
    private WebhookManager() {}

    public static final int DEFAULT_PORT = 8080;
    public static final String DEFAULT_PATH = "/webhook";
    private static final int MAX_RESPONSE_BYTES = 64 * 1024;
    private static final int POLL_WAIT_S = 25;
    private static final Object LOCK = new Object();
    private static boolean polling;

    // ------------------------------------------------------------ state

    private static String key(String what, String botId) {
        return "wh_" + what + "_" + botId;
    }

    public static boolean isEnabled(Context c, String botId) {
        return Ui.prefs(c).getBoolean(key("enabled", botId), false);
    }

    private static String secret(Context c, String botId) {
        String s = Ui.prefs(c).getString(key("secret", botId), "");
        return s == null ? "" : s;
    }

    public static int localPort(Context c, String botId) {
        int p = Ui.prefs(c).getInt(key("port", botId), DEFAULT_PORT);
        return p >= 1 && p <= 65535 ? p : DEFAULT_PORT;
    }

    public static String localPath(Context c, String botId) {
        String p = Ui.prefs(c).getString(key("path", botId), DEFAULT_PATH);
        return normalizePath(p);
    }

    static String normalizePath(String p) {
        if (p == null) return DEFAULT_PATH;
        String t = p.trim();
        if (t.isEmpty()) return DEFAULT_PATH;
        if (!t.startsWith("/")) t = "/" + t;
        // Local endpoint only: no scheme/host smuggling, no spaces.
        t = t.replaceAll("\\s", "");
        if (t.length() > 256) t = t.substring(0, 256);
        return t;
    }

    private static String baseUrl() {
        String u = Identity.RELAY_URL == null ? "" : Identity.RELAY_URL.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    /** Public webhook URL for this bot, or "" before a secret exists. */
    public static String webhookUrl(Context c, BotStore.Bot bot) {
        String s = secret(c, bot.id);
        if (s.isEmpty() || !Identity.relayConfigured()) return "";
        return baseUrl() + "/hook/" + Uri.encode(Identity.leafHostId(c))
                + "/" + Uri.encode(bot.id) + "/" + s;
    }

    private static String newSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.encodeToString(bytes,
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    private static String sha256Hex(String text) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(hash.length * 2);
        for (byte b : hash) sb.append(String.format(Locale.US, "%02x", b));
        return sb.toString();
    }

    // ------------------------------------------------------- relay calls

    /** Register (or update) this bot's webhook hash + enabled flag. */
    private static JSONObject register(Context c, BotStore.Bot bot)
            throws Exception {
        String s = secret(c, bot.id);
        if (s.isEmpty()) throw new IllegalStateException("no webhook secret");
        JSONObject body = new JSONObject();
        body.put("leafhostId", Identity.leafHostId(c));
        body.put("botId", bot.id);
        body.put("secretHash", sha256Hex(s));
        body.put("enabled", isEnabled(c, bot.id));
        JSONObject resp = postJson("/v1/device/webhooks/register", body, 15000);
        JSONObject hook = resp.optJSONObject("webhook");
        if (hook != null) applyStatus(c, bot.id, hook);
        return resp;
    }

    private static void applyStatus(Context c, String botId, JSONObject hook) {
        SharedPreferences.Editor e = Ui.prefs(c).edit();
        e.putInt(key("pending", botId), hook.optInt("pendingCount", 0));
        if (!hook.isNull("lastStatus")) {
            e.putInt(key("last_status", botId), hook.optInt("lastStatus", 0));
        }
        String at = hook.optString("lastDeliveryAt", "");
        if (!at.isEmpty()) e.putString(key("last_at", botId), at);
        e.apply();
    }

    /** Refresh pending/last-delivery display state from the relay. */
    private static void syncStatus(Context c) {
        try {
            JSONObject resp = getJson("/v1/device/webhooks?leafhostId="
                    + Uri.encode(Identity.leafHostId(c)), 15000);
            JSONArray hooks = resp.optJSONArray("webhooks");
            if (hooks == null) return;
            for (int i = 0; i < hooks.length(); i++) {
                JSONObject hook = hooks.optJSONObject(i);
                if (hook != null) {
                    applyStatus(c, hook.optString("botId", ""), hook);
                }
            }
        } catch (Exception ignored) {
            // Display state only; retried on the next poll cycle.
        }
    }

    // ------------------------------------------------------------- actions

    /**
     * Enable/disable from the Overview card. Enabling generates the
     * secret on first use. The relay registration runs in the background;
     * refresh (may be null) runs on the UI thread afterwards either way.
     */
    public static void setEnabled(Activity activity, BotStore.Bot bot,
                                  boolean enabled, Runnable refresh) {
        Context app = activity.getApplicationContext();
        SharedPreferences.Editor e = Ui.prefs(app).edit();
        e.putBoolean(key("enabled", bot.id), enabled);
        if (enabled && secret(app, bot.id).isEmpty()) {
            e.putString(key("secret", bot.id), newSecret());
        }
        e.apply();
        ActivityLog.record(app, enabled ? "webhook_enabled" : "webhook_disabled",
                bot.id, bot.name);
        new Thread(() -> {
            String error = null;
            try {
                register(app, bot);
            } catch (Exception ex) {
                error = ex.getMessage();
            }
            final String err = error;
            activity.runOnUiThread(() -> {
                toast(activity, err == null
                        ? (enabled ? "Webhook enabled." : "Webhook disabled.")
                        : "Saved on this phone; relay sync will retry ("
                                + err + ").");
                if (refresh != null) refresh.run();
            });
            if (enabled) ensurePolling(app);
        }, "leafhost-webhook-register").start();
    }

    /** Rotate the secret: the old URL stops working immediately. */
    public static void regenerate(Activity activity, BotStore.Bot bot,
                                  Runnable refresh) {
        Context app = activity.getApplicationContext();
        Ui.prefs(app).edit()
                .putString(key("secret", bot.id), newSecret())
                .putBoolean(key("enabled", bot.id), true)
                .apply();
        ActivityLog.record(app, "webhook_secret_regenerated", bot.id, bot.name);
        new Thread(() -> {
            String error = null;
            try {
                register(app, bot);
            } catch (Exception ex) {
                error = ex.getMessage();
            }
            final String err = error;
            activity.runOnUiThread(() -> {
                toast(activity, err == null
                        ? "New webhook URL ready. The old URL no longer works."
                        : "New secret saved; relay sync will retry (" + err + ").");
                if (refresh != null) refresh.run();
            });
            ensurePolling(app);
        }, "leafhost-webhook-register").start();
    }

    // ------------------------------------------------------------ polling

    /**
     * Start the single long-poll thread if any webhook is enabled.
     * Safe to call often (launch, service alive, heartbeat, enable);
     * the thread exits by itself when no webhook remains enabled.
     */
    public static void ensurePolling(Context c) {
        if (c == null || !Identity.relayConfigured()) return;
        final Context app = c.getApplicationContext();
        synchronized (LOCK) {
            if (polling) return;
            if (enabledBots(app).isEmpty()) return;
            polling = true;
        }
        new Thread(() -> pollLoop(app), "leafhost-webhook-poll").start();
    }

    private static List<BotStore.Bot> enabledBots(Context c) {
        List<BotStore.Bot> out = new ArrayList<>();
        for (BotStore.Bot b : BotStore.list(c)) {
            if (isEnabled(c, b.id) && !secret(c, b.id).isEmpty()) out.add(b);
        }
        return out;
    }

    private static void pollLoop(Context app) {
        long backoffMs = 3000;
        try {
            // Re-register on start so a relay restart (ephemeral disk)
            // or a rotated secret is healed without user action.
            for (BotStore.Bot b : enabledBots(app)) {
                try { register(app, b); } catch (Exception ignored) {}
            }
            while (true) {
                List<BotStore.Bot> bots = BotStore.list(app);
                pruneOrphans(app, bots);
                if (enabledBots(app).isEmpty()) return;
                try {
                    JSONObject resp = getJson(
                            "/v1/device/webhooks/poll?leafhostId="
                                    + Uri.encode(Identity.leafHostId(app))
                                    + "&wait=" + POLL_WAIT_S,
                            (POLL_WAIT_S + 15) * 1000);
                    backoffMs = 3000;
                    JSONArray deliveries = resp.optJSONArray("deliveries");
                    if (deliveries != null) {
                        for (int i = 0; i < deliveries.length(); i++) {
                            JSONObject d = deliveries.optJSONObject(i);
                            if (d != null) deliver(app, d);
                        }
                        if (deliveries.length() > 0) syncStatus(app);
                    }
                } catch (Exception e) {
                    // Relay asleep/offline: back off, never spam logs.
                    try { Thread.sleep(backoffMs); }
                    catch (InterruptedException ie) { return; }
                    backoffMs = Math.min(30000, backoffMs * 2);
                    // Heal registration after an outage/relay restart.
                    for (BotStore.Bot b : enabledBots(app)) {
                        try { register(app, b); } catch (Exception ignored) {}
                    }
                }
            }
        } finally {
            synchronized (LOCK) { polling = false; }
        }
    }

    /** Deleted bots: drop local webhook state and unregister on relay. */
    private static void pruneOrphans(Context app, List<BotStore.Bot> bots) {
        Set<String> live = new HashSet<>();
        for (BotStore.Bot b : bots) live.add(b.id);
        Set<String> orphans = new HashSet<>();
        for (String k : Ui.prefs(app).getAll().keySet()) {
            if (k.startsWith("wh_enabled_")) {
                String botId = k.substring("wh_enabled_".length());
                if (!live.contains(botId)) orphans.add(botId);
            }
        }
        for (String botId : orphans) {
            SharedPreferences.Editor e = Ui.prefs(app).edit();
            for (String what : new String[]{"enabled", "secret", "port",
                    "path", "pending", "last_status", "last_at"}) {
                e.remove(key(what, botId));
            }
            e.apply();
            try {
                JSONObject body = new JSONObject();
                body.put("leafhostId", Identity.leafHostId(app));
                body.put("botId", botId);
                postJson("/v1/device/webhooks/unregister", body, 10000);
            } catch (Exception ignored) {}
        }
    }

    /**
     * Deliver one payload to the bot's local endpoint and ACK the result.
     * No ACK (relay redelivers after its 30s lease, until the 10 minute
     * TTL) when the bot is stopped or the local endpoint is not up yet,
     * so a bot that starts a moment later still receives the payload.
     */
    private static void deliver(Context app, JSONObject d) {
        String deliveryId = d.optString("id", "");
        String botId = d.optString("botId", "");
        if (deliveryId.isEmpty() || botId.isEmpty()) return;
        BotStore.Bot bot = BotStore.get(app, botId);
        try {
            if (bot == null || !isEnabled(app, botId)) {
                ack(app, deliveryId, 410,
                        "{\"ok\":false,\"error\":\"webhook_disabled\"}",
                        "application/json");
                return;
            }
            if (!BotEngine.isRunning(botId)) return; // queue until it runs
            byte[] payload = Base64.decode(
                    d.optString("bodyBase64", ""), Base64.DEFAULT);
            int port = localPort(app, botId);
            String path = localPath(app, botId);
            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://127.0.0.1:" + port + path).openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(5000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setInstanceFollowRedirects(false);
            String contentType = d.optString("contentType", "");
            if (!contentType.isEmpty() && !"null".equals(contentType)) {
                conn.setRequestProperty("Content-Type", contentType);
            }
            JSONObject headers = d.optJSONObject("headers");
            if (headers != null) {
                Iterator<String> names = headers.keys();
                while (names.hasNext()) {
                    String name = names.next();
                    String lower = name.toLowerCase(Locale.US);
                    if (lower.equals("content-type")
                            || lower.equals("content-length")
                            || lower.equals("host")) continue;
                    conn.setRequestProperty(name,
                            headers.optString(name, ""));
                }
            }
            conn.setRequestProperty("X-LeafHost-Webhook-Id", deliveryId);
            conn.setRequestProperty("X-LeafHost-Bot-Id", botId);
            conn.setRequestProperty("X-LeafHost-Received-At",
                    d.optString("receivedAt", ""));
            conn.setFixedLengthStreamingMode(payload.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(payload);
            }
            int status = conn.getResponseCode();
            String responseBody = readCapped(status >= 400
                    ? conn.getErrorStream() : conn.getInputStream(),
                    MAX_RESPONSE_BYTES);
            String responseType = conn.getContentType();
            conn.disconnect();
            Ui.prefs(app).edit()
                    .putInt(key("last_status", botId), status)
                    .putString(key("last_at", botId), utcNow())
                    .apply();
            LogStore.add(botId, status >= 400 ? "WARN" : "INFO",
                    "Webhook delivered to 127.0.0.1:" + port + path
                            + " (HTTP " + status + ")");
            ack(app, deliveryId, status, responseBody,
                    responseType == null ? "application/json" : responseType);
        } catch (Exception e) {
            // Local endpoint unreachable (bot starting, wrong port):
            // leave unacked for lease redelivery; give up after a few
            // attempts so the queue does not spin until TTL.
            if (d.optInt("attempts", 1) >= 5) {
                try {
                    ack(app, deliveryId, 502,
                            "{\"ok\":false,\"error\":\"bot_unreachable\"}",
                            "application/json");
                } catch (Exception ignored) {}
                LogStore.add(botId, "WARN",
                        "Webhook delivery failed: bot endpoint unreachable "
                                + "on 127.0.0.1:" + localPort(app, botId)
                                + localPath(app, botId));
            }
        }
    }

    private static void ack(Context app, String deliveryId, int status,
                            String responseBody, String responseType)
            throws Exception {
        JSONObject body = new JSONObject();
        body.put("leafhostId", Identity.leafHostId(app));
        body.put("status", status);
        body.put("responseBody", responseBody == null ? "" : responseBody);
        body.put("responseContentType", responseType);
        postJson("/v1/device/webhooks/" + Uri.encode(deliveryId) + "/ack",
                body, 15000);
    }

    private static String utcNow() {
        SimpleDateFormat fmt = new SimpleDateFormat(
                "yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        fmt.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return fmt.format(new Date());
    }

    private static String readCapped(InputStream in, int cap) {
        if (in == null) return "";
        try (InputStream body = in;
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = body.read(buf)) > 0) {
                out.write(buf, 0, Math.min(n, cap - out.size()));
                if (out.size() >= cap) break;
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    // --------------------------------------------------------------- HTTP

    private static JSONObject postJson(String path, JSONObject body,
                                       int timeoutMs) throws Exception {
        HttpURLConnection conn = open(path, timeoutMs);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type",
                "application/json; charset=utf-8");
        byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(data.length);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(data);
        }
        return readResponse(conn);
    }

    private static JSONObject getJson(String path, int timeoutMs)
            throws Exception {
        HttpURLConnection conn = open(path, timeoutMs);
        conn.setRequestMethod("GET");
        return readResponse(conn);
    }

    private static HttpURLConnection open(String path, int timeoutMs)
            throws Exception {
        HttpURLConnection conn =
                (HttpURLConnection) new URL(baseUrl() + path).openConnection();
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("User-Agent",
                "LeafHost/" + RelayClient.APP_VERSION);
        return conn;
    }

    private static JSONObject readResponse(HttpURLConnection conn)
            throws Exception {
        int code = conn.getResponseCode();
        // A poll batch can hold 20 x 256KB payloads (base64), so the
        // relay cap is far above the 64KB bot-response cap.
        String text = readCapped(code >= 200 && code < 300
                ? conn.getInputStream() : conn.getErrorStream(),
                8 * 1024 * 1024);
        conn.disconnect();
        if (code < 200 || code >= 300) {
            throw new java.io.IOException("Relay HTTP " + code);
        }
        text = text.trim();
        return text.isEmpty() ? new JSONObject() : new JSONObject(text);
    }

    // ------------------------------------------------------------------ UI

    /**
     * Self-contained Overview webhook card. MainActivity adds it with one
     * line: col.addView(WebhookManager.card(this, b, () -> openDetail(b.id)));
     */
    public static View card(Activity activity, BotStore.Bot bot,
                            Runnable refresh) {
        Context c = activity;
        boolean enabled = isEnabled(c, bot.id);
        String url = webhookUrl(c, bot);

        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.cardBg(c));
        card.setPadding(dp(c, 12), dp(c, 11), dp(c, 12), dp(c, 11));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = dp(c, 12);
        card.setLayoutParams(cardLp);

        card.addView(text(c, "WEBHOOK", 12, Ui.accent(), true));
        card.addView(pad(c, text(c,
                "Public HTTPS URL that forwards incoming POST payloads to "
                        + "this bot on this phone (for example Telegram "
                        + "setWebhook). Your bot must run a local HTTP "
                        + "server on the port and path below. Payloads "
                        + "queue on the relay for up to 10 minutes while "
                        + "the phone or bot is offline. While enabled, "
                        + "LeafHost keeps one long-poll connection open, "
                        + "which uses some battery and data.",
                13, Ui.muted(c), false), 6));

        TextView urlView = text(c, url.isEmpty()
                ? "Enable the webhook to generate your URL."
                : url, 12, Ui.text(c), false);
        urlView.setTextIsSelectable(true);
        card.addView(pad(c, urlView, 8));

        LinearLayout row1 = row(c);
        row1.setPadding(0, dp(c, 10), 0, 0);
        row1.addView(enabled
                ? ghostBtn(c, "Disable", v -> setEnabled(activity, bot, false, refresh))
                : primaryBtn(c, "Enable Webhook",
                        v -> setEnabled(activity, bot, true, refresh)),
                weightLp(c));
        row1.addView(spacer(c, 8));
        row1.addView(ghostBtn(c, "Copy URL", v -> {
            String u = webhookUrl(c, bot);
            if (u.isEmpty()) {
                toast(activity, "Enable the webhook first.");
                return;
            }
            ClipboardManager cm = (ClipboardManager)
                    c.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("LeafHost webhook", u));
                toast(activity, "Webhook URL copied. Keep it private: "
                        + "anyone with it can send payloads to this bot.");
            }
        }), weightLp(c));
        card.addView(row1);

        LinearLayout row2 = row(c);
        row2.setPadding(0, dp(c, 8), 0, 0);
        EditText portInput = input(c, "Local port",
                String.valueOf(localPort(c, bot.id)), true);
        EditText pathInput = input(c, "Local path", localPath(c, bot.id), false);
        row2.addView(portInput, new LinearLayout.LayoutParams(
                0, dp(c, 44), 1));
        row2.addView(spacer(c, 8));
        row2.addView(pathInput, new LinearLayout.LayoutParams(
                0, dp(c, 44), 2));
        card.addView(row2);

        LinearLayout row3 = row(c);
        row3.setPadding(0, dp(c, 8), 0, 0);
        row3.addView(ghostBtn(c, "Save Port + Path", v -> {
            int port;
            try {
                port = Integer.parseInt(portInput.getText().toString().trim());
            } catch (Exception e) {
                port = -1;
            }
            if (port < 1 || port > 65535) {
                toast(activity, "Port must be 1-65535 (default 8080).");
                return;
            }
            String path = normalizePath(pathInput.getText().toString());
            Ui.prefs(c).edit()
                    .putInt(key("port", bot.id), port)
                    .putString(key("path", bot.id), path)
                    .apply();
            toast(activity, "Delivering to http://127.0.0.1:" + port + path
                    + ". Restart the bot if it listens elsewhere.");
            if (refresh != null) refresh.run();
        }), weightLp(c));
        row3.addView(spacer(c, 8));
        row3.addView(ghostBtn(c, "Regenerate Secret",
                v -> regenerate(activity, bot, refresh)), weightLp(c));
        card.addView(row3);

        TextView status = text(c, statusText(c, bot.id), 12,
                Ui.muted(c), false);
        card.addView(pad(c, status, 8));
        if (enabled) {
            ensurePolling(c);
            // Refresh pending/last-delivery from the relay once shown.
            new Thread(() -> {
                syncStatus(c.getApplicationContext());
                activity.runOnUiThread(
                        () -> status.setText(statusText(c, bot.id)));
            }, "leafhost-webhook-status").start();
        }
        return card;
    }

    private static String statusText(Context c, String botId) {
        int pending = Ui.prefs(c).getInt(key("pending", botId), 0);
        int lastStatus = Ui.prefs(c).getInt(key("last_status", botId), 0);
        String lastAt = Ui.prefs(c).getString(key("last_at", botId), "");
        StringBuilder sb = new StringBuilder();
        sb.append(isEnabled(c, botId) ? "Status: Enabled" : "Status: Disabled");
        sb.append(" · Pending: ").append(pending);
        if (lastStatus != 0) {
            sb.append(" · Last delivery: HTTP ").append(lastStatus);
            if (lastAt != null && !lastAt.isEmpty()) {
                sb.append(" at ").append(lastAt.replace('T', ' ')
                        .replace("Z", " UTC"));
            }
        } else {
            sb.append(" · No deliveries yet");
        }
        return sb.toString();
    }

    // --------------------------------------------------------- UI helpers
    // Mirrors MainActivity's compact fixed-size button style so the card
    // matches the rest of Overview without depending on its privates.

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

    private static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    private static View pad(Context c, View v, int topDp) {
        LinearLayout wrap = new LinearLayout(c);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(0, dp(c, topDp), 0, 0);
        wrap.addView(v);
        return wrap;
    }

    private static View spacer(Context c, int widthDp) {
        View v = new View(c);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(c, widthDp), 1));
        return v;
    }

    private static LinearLayout.LayoutParams weightLp(Context c) {
        return new LinearLayout.LayoutParams(0, dp(c, 44), 1);
    }

    private static Button baseBtn(Context c, String label,
                                  View.OnClickListener click) {
        Button b = new Button(c);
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
        b.setMinHeight(dp(c, 44));
        b.setMinimumHeight(dp(c, 44));
        b.setPadding(dp(c, 12), 0, dp(c, 12), 0);
        b.setStateListAnimator(null);
        b.setOnClickListener(click);
        return b;
    }

    private static Button primaryBtn(Context c, String label,
                                     View.OnClickListener click) {
        Button b = baseBtn(c, label, click);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(Ui.onAccent());
        b.setBackground(Ui.round(c, Ui.accent(), 14));
        return b;
    }

    private static Button ghostBtn(Context c, String label,
                                   View.OnClickListener click) {
        Button b = baseBtn(c, label, click);
        b.setTextColor(Ui.text(c));
        android.graphics.drawable.GradientDrawable g =
                Ui.round(c, Ui.card(c), 14);
        g.setStroke(Math.max(1, dp(c, 1)), Ui.border(c));
        b.setBackground(g);
        return b;
    }

    private static EditText input(Context c, String hint, String value,
                                  boolean numeric) {
        EditText e = new EditText(c);
        e.setHint(hint);
        e.setText(value);
        e.setTextSize(13);
        e.setTextColor(Ui.text(c));
        e.setHintTextColor(Ui.muted(c));
        e.setSingleLine(true);
        e.setInputType(numeric
                ? InputType.TYPE_CLASS_NUMBER
                : InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        android.graphics.drawable.GradientDrawable g =
                Ui.round(c, Ui.card(c), 14);
        g.setStroke(Math.max(1, dp(c, 1)), Ui.border(c));
        e.setBackground(g);
        e.setPadding(dp(c, 12), 0, dp(c, 12), 0);
        return e;
    }

    private static void toast(Activity activity, String msg) {
        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show();
    }
}
