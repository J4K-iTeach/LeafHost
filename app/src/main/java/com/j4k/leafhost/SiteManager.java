package com.j4k.leafhost;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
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
import java.io.File;
import java.io.FileInputStream;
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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Website hosting (V0.6.0): each bot can expose a public mini-website
 * URL on the relay,
 *   https://leafhost-admin.onrender.com/site/<leafHostId>/<botId>/<secret>/
 * Visitors' GET/POST/HEAD requests are forwarded synchronously through
 * the same relay queue / long-poll / ack mechanism as webhooks
 * (delivery kind "site", kind-filtered polling so this poller and
 * WebhookManager never claim each other's deliveries). The visitor
 * waits up to about 20 seconds; if this phone is not polling, the relay
 * answers a formal 503 "This LeafHost site is offline" page at once
 * and nothing is queued for later.
 *
 * On the phone the request goes to the bot's local HTTP server at
 * 127.0.0.1:<port> (configured port, else the bot's PORT environment
 * value, else 3000). When the website is enabled, LeafHost injects
 * PORT=<effective port> into the bot environment at start for Python
 * and native (PHP/Go) bots; Node/Java bots read PORT from the Env tab
 * or fall back to 3000, which matches the default here. If no local
 * server responds and the bot has a public/ or www/ folder, LeafHost
 * serves static files from it itself (index.html default, no directory
 * listing, dotfiles/.env/env.properties/data.db/*.bak never served,
 * canonical-path traversal protection).
 *
 * Limits: 1 MB visitor request body, 2 MB response body, and the
 * phone must stay on with LeafHost alive. The public address is the
 * user's own custom domain (Host-routed by the relay); the secret
 * relay URL is internal and never shown. Use relative
 * links in pages (for example "style.css", not "/style.css"); absolute
 * redirect Locations are rewritten under the site URL automatically.
 *
 * The secret is generated on-device with SecureRandom and stored only
 * in app-private preferences; the relay receives and stores only its
 * SHA-256 hash. Anyone with the full URL can view the site, so keep it
 * private and regenerate the secret if it leaks. The secret, visitor
 * bodies and cookies are never logged.
 *
 * Battery: polling runs only while at least one website is enabled
 * (one long-poll connection, backoff on errors), like webhooks.
 */
public final class SiteManager {
    private SiteManager() {}

    public static final int DEFAULT_PORT = 3000;
    private static final int MAX_REQUEST_BYTES = 1024 * 1024;
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final int POLL_WAIT_S = 25;
    private static final Object LOCK = new Object();
    private static boolean polling;
    private static ExecutorService deliverPool;

    // ------------------------------------------------------------ state

    private static String key(String what, String botId) {
        return "site_" + what + "_" + botId;
    }

    public static boolean isEnabled(Context c, String botId) {
        return Ui.prefs(c).getBoolean(key("enabled", botId), false);
    }

    private static String secret(Context c, String botId) {
        String s = Ui.prefs(c).getString(key("secret", botId), "");
        return s == null ? "" : s;
    }

    /** Configured local port, or 0 for auto (PORT env, else 3000). */
    public static int configuredPort(Context c, String botId) {
        int p = Ui.prefs(c).getInt(key("port", botId), 0);
        return p >= 1 && p <= 65535 ? p : 0;
    }

    /** The user's own domain for this website, or "" when none. */
    public static String customDomain(Context c, String botId) {
        String d = Ui.prefs(c).getString(key("domain", botId), "");
        return d == null ? "" : d;
    }

    public static String domainStatus(Context c, String botId) {
        String d = Ui.prefs(c).getString(key("domain_status", botId), "");
        return d == null || d.isEmpty()
                ? (customDomain(c, botId).isEmpty() ? "none" : "pending_dns")
                : d;
    }

    /** Normalize a domain the same way the relay does, or "" invalid. */
    public static String normalizeDomain(String raw) {
        String d = raw == null ? "" : raw.trim().toLowerCase(Locale.US);
        d = d.replaceFirst("^https?://", "");
        int slash = d.indexOf('/');
        if (slash >= 0) d = d.substring(0, slash);
        int colon = d.indexOf(':');
        if (colon >= 0) d = d.substring(0, colon);
        if (d.endsWith(".")) d = d.substring(0, d.length() - 1);
        if (d.isEmpty() || d.length() > 253) return "";
        if (d.equals("leafhost-admin.onrender.com")
                || d.endsWith(".onrender.com")) return "";
        if (d.equals("localhost")
                || d.matches("\\d+\\.\\d+\\.\\d+\\.\\d+")) return "";
        String[] labels = d.split("\\.");
        if (labels.length < 2) return "";
        for (String label : labels) {
            if (!label.matches("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")) return "";
        }
        if (!labels[labels.length - 1].matches("[a-z]{2,}")) return "";
        return d;
    }

    /** PORT from the bot environment (Env tab), or 0 when unset/invalid. */
    public static int envPort(BotStore.Bot bot) {
        try {
            String v = BotStore.readEnv(bot).get("PORT");
            if (v == null) return 0;
            int p = Integer.parseInt(v.trim());
            return p >= 1 && p <= 65535 ? p : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /** Port requests are delivered to: configured, else PORT, else 3000. */
    public static int effectivePort(Context c, BotStore.Bot bot) {
        int configured = configuredPort(c, bot.id);
        if (configured != 0) return configured;
        int env = envPort(bot);
        return env != 0 ? env : DEFAULT_PORT;
    }

    private static String baseUrl() {
        String u = Identity.RELAY_URL == null ? "" : Identity.RELAY_URL.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    /** Path prefix of this bot's site URL (contains the secret). */
    private static String sitePrefix(Context c, BotStore.Bot bot) {
        String s = secret(c, bot.id);
        if (s.isEmpty()) return "";
        return "/site/" + Uri.encode(Identity.leafHostId(c))
                + "/" + Uri.encode(bot.id) + "/" + s;
    }

    /** Public website URL for this bot, or "" before a secret exists. */
    public static String siteUrl(Context c, BotStore.Bot bot) {
        String prefix = sitePrefix(c, bot);
        if (prefix.isEmpty() || !Identity.relayConfigured()) return "";
        return baseUrl() + prefix + "/";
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

    /**
     * Inject PORT=<effective port> into a bot environment map when the
     * website is enabled (native PHP/Go path, NativeBotProcess).
     * No-op when disabled, so existing bots are unchanged.
     */
    public static void applyPortEnv(Context c, BotStore.Bot bot,
                                    Map<String, String> env) {
        if (c == null || bot == null || env == null) return;
        if (!isEnabled(c, bot.id)) return;
        env.put("PORT", String.valueOf(effectivePort(c, bot)));
    }

    /** JSONObject variant for the Python runner environment. */
    public static void applyPortEnv(Context c, BotStore.Bot bot,
                                    JSONObject env) {
        if (c == null || bot == null || env == null) return;
        if (!isEnabled(c, bot.id)) return;
        try {
            env.put("PORT", String.valueOf(effectivePort(c, bot)));
        } catch (Exception ignored) {}
    }

    // ------------------------------------------------------- relay calls

    /** Register (or update) this bot's site hash + enabled flag. */
    private static JSONObject register(Context c, BotStore.Bot bot)
            throws Exception {
        return register(c, bot, false);
    }

    private static JSONObject register(Context c, BotStore.Bot bot,
                                       boolean verifyDomain)
            throws Exception {
        String s = secret(c, bot.id);
        if (s.isEmpty()) throw new IllegalStateException("no site secret");
        JSONObject body = new JSONObject();
        body.put("leafhostId", Identity.leafHostId(c));
        body.put("botId", bot.id);
        body.put("secretHash", sha256Hex(s));
        body.put("enabled", isEnabled(c, bot.id));
        body.put("customDomain", customDomain(c, bot.id));
        if (verifyDomain) body.put("verifyDomain", true);
        JSONObject resp = postJson("/v1/device/sites/register", body, 15000);
        JSONObject site = resp.optJSONObject("site");
        if (site != null) applyStatus(c, bot.id, site);
        return resp;
    }

    private static void applyStatus(Context c, String botId, JSONObject site) {
        SharedPreferences.Editor e = Ui.prefs(c).edit();
        if (!site.isNull("lastStatus")) {
            e.putInt(key("last_status", botId), site.optInt("lastStatus", 0));
        }
        String at = site.optString("lastRequestAt", "");
        if (!at.isEmpty()) e.putString(key("last_at", botId), at);
        int count = site.optInt("requestCount", -1);
        if (count >= 0) e.putInt(key("count", botId), count);
        String domain = site.optString("customDomain", "");
        e.putString(key("domain", botId), domain);
        String dStatus = site.optString("domainStatus", "");
        if (!dStatus.isEmpty()) e.putString(key("domain_status", botId), dStatus);
        e.apply();
    }

    /** Refresh last-request display state from the relay. */
    private static void syncStatus(Context c) {
        try {
            JSONObject resp = getJson("/v1/device/sites?leafhostId="
                    + Uri.encode(Identity.leafHostId(c)), 15000);
            JSONArray sites = resp.optJSONArray("sites");
            if (sites == null) return;
            for (int i = 0; i < sites.length(); i++) {
                JSONObject site = sites.optJSONObject(i);
                if (site != null) {
                    applyStatus(c, site.optString("botId", ""), site);
                }
            }
        } catch (Exception ignored) {
            // Display state only; retried on the next poll cycle.
        }
    }

    // ------------------------------------------------------------- actions

    /**
     * Enable/disable from the Overview card. Enabling generates the
     * secret on first use. Relay registration runs in the background;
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
        ActivityLog.record(app, enabled ? "site_enabled" : "site_disabled",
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
                        ? (enabled
                            ? "Website enabled. Restart the bot so it "
                                + "receives PORT=" + effectivePort(app, bot)
                                + "."
                            : "Website disabled.")
                        : "Saved on this phone; relay sync will retry ("
                                + err + ").");
                if (refresh != null) refresh.run();
            });
            if (enabled) ensurePolling(app);
        }, "leafhost-site-register").start();
    }

    /** Rotate the secret: the old URL stops working immediately. */
    public static void regenerate(Activity activity, BotStore.Bot bot,
                                  Runnable refresh) {
        Context app = activity.getApplicationContext();
        Ui.prefs(app).edit()
                .putString(key("secret", bot.id), newSecret())
                .putBoolean(key("enabled", bot.id), true)
                .apply();
        ActivityLog.record(app, "site_secret_regenerated", bot.id, bot.name);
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
                        ? "New website URL ready. The old URL no longer works."
                        : "New secret saved; relay sync will retry (" + err + ").");
                if (refresh != null) refresh.run();
            });
            ensurePolling(app);
        }, "leafhost-site-register").start();
    }

    /**
     * Save/remove the user's own domain and optionally ask the relay
     * to verify DNS + certificate setup. The domain is the only public
     * address shown for the website; no LeafHost/relay URL is given
     * to visitors.
     */
    public static void setDomain(Activity activity, BotStore.Bot bot,
                                 String rawDomain, boolean verify,
                                 Runnable refresh) {
        Context app = activity.getApplicationContext();
        String domain = normalizeDomain(rawDomain);
        if (rawDomain != null && !rawDomain.trim().isEmpty()
                && domain.isEmpty()) {
            toast(activity, "Enter a valid domain you own, "
                    + "for example mysite.com or www.mysite.com.");
            return;
        }
        SharedPreferences.Editor e = Ui.prefs(app).edit();
        e.putString(key("domain", bot.id), domain);
        e.putString(key("domain_status", bot.id),
                domain.isEmpty() ? "none" : "pending_dns");
        if (!domain.isEmpty()) {
            e.putBoolean(key("enabled", bot.id), true);
            if (secret(app, bot.id).isEmpty()) {
                e.putString(key("secret", bot.id), newSecret());
            }
        }
        e.apply();
        ActivityLog.record(app, domain.isEmpty()
                ? "site_domain_removed" : "site_domain_saved",
                bot.id, domain);
        new Thread(() -> {
            String error = null;
            try {
                register(app, bot, verify);
            } catch (Exception ex) {
                error = ex.getMessage();
            }
            final String err = error;
            activity.runOnUiThread(() -> {
                if (err != null && err.contains("domain_taken")) {
                    toast(activity, "That domain is already used by "
                            + "another LeafHost website.");
                } else if (err != null) {
                    toast(activity, "Saved on this phone; relay sync "
                            + "will retry (" + err + ").");
                } else if (domain.isEmpty()) {
                    toast(activity, "Domain removed.");
                } else if (verify) {
                    toast(activity, domainStatusText(app, bot.id));
                } else {
                    toast(activity, "Domain saved. Add the DNS record "
                            + "below, then tap Verify Domain.");
                }
                if (refresh != null) refresh.run();
            });
            if (!domain.isEmpty()) ensurePolling(app);
        }, "leafhost-site-domain").start();
    }

    public static String domainStatusText(Context c, String botId) {
        String domain = customDomain(c, botId);
        if (domain.isEmpty()) return "No domain added yet.";
        switch (domainStatus(c, botId)) {
            case "verified":
                return domain + " is verified and live.";
            case "pending_certificate":
                return domain + ": DNS is correct; the HTTPS "
                        + "certificate is being issued. Check again "
                        + "in a few minutes.";
            case "owner_setup_required":
                return domain + ": DNS is correct. LeafHost support "
                        + "must finish the domain setup before HTTPS "
                        + "works.";
            default:
                return domain + ": waiting for DNS. Add the record "
                        + "below, wait a few minutes, then tap "
                        + "Verify Domain.";
        }
    }

    // ------------------------------------------------------------ polling

    /**
     * Start the single site long-poll thread if any website is enabled.
     * Safe to call often (launch, service alive, heartbeat, enable);
     * the thread exits by itself when no website remains enabled.
     * Polls kind=site only, so it never claims webhook deliveries.
     */
    public static void ensurePolling(Context c) {
        if (c == null || !Identity.relayConfigured()) return;
        final Context app = c.getApplicationContext();
        synchronized (LOCK) {
            if (polling) return;
            if (enabledBots(app).isEmpty()) return;
            polling = true;
        }
        new Thread(() -> pollLoop(app), "leafhost-site-poll").start();
    }

    private static List<BotStore.Bot> enabledBots(Context c) {
        List<BotStore.Bot> out = new ArrayList<>();
        for (BotStore.Bot b : BotStore.list(c)) {
            if (isEnabled(c, b.id) && !secret(c, b.id).isEmpty()) out.add(b);
        }
        return out;
    }

    private static ExecutorService pool() {
        synchronized (LOCK) {
            if (deliverPool == null) {
                // Page assets arrive in parallel; deliver concurrently
                // (bounded) while the poll thread keeps polling, so the
                // relay always sees this phone as online.
                deliverPool = Executors.newFixedThreadPool(8, r -> {
                    Thread t = new Thread(r, "leafhost-site-deliver");
                    t.setDaemon(true);
                    return t;
                });
            }
            return deliverPool;
        }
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
                                    + "&kind=site&wait=" + POLL_WAIT_S,
                            (POLL_WAIT_S + 15) * 1000);
                    backoffMs = 3000;
                    JSONArray deliveries = resp.optJSONArray("deliveries");
                    if (deliveries != null) {
                        for (int i = 0; i < deliveries.length(); i++) {
                            JSONObject d = deliveries.optJSONObject(i);
                            if (d != null) {
                                pool().execute(() -> deliver(app, d));
                            }
                        }
                    }
                } catch (Exception e) {
                    // Relay asleep/offline: back off, never spam logs.
                    try { Thread.sleep(backoffMs); }
                    catch (InterruptedException ie) { return; }
                    backoffMs = Math.min(30000, backoffMs * 2);
                    for (BotStore.Bot b : enabledBots(app)) {
                        try { register(app, b); } catch (Exception ignored) {}
                    }
                }
            }
        } finally {
            synchronized (LOCK) { polling = false; }
        }
    }

    /** Deleted bots: drop local site state and unregister on relay. */
    private static void pruneOrphans(Context app, List<BotStore.Bot> bots) {
        Set<String> live = new HashSet<>();
        for (BotStore.Bot b : bots) live.add(b.id);
        Set<String> orphans = new HashSet<>();
        for (String k : Ui.prefs(app).getAll().keySet()) {
            if (k.startsWith("site_enabled_")) {
                String botId = k.substring("site_enabled_".length());
                if (!live.contains(botId)) orphans.add(botId);
            }
        }
        for (String botId : orphans) {
            SharedPreferences.Editor e = Ui.prefs(app).edit();
            for (String what : new String[]{"enabled", "secret", "port",
                    "domain", "domain_status",
                    "last_status", "last_at", "count", "last_mode"}) {
                e.remove(key(what, botId));
            }
            e.apply();
            try {
                JSONObject body = new JSONObject();
                body.put("leafhostId", Identity.leafHostId(app));
                body.put("botId", botId);
                postJson("/v1/device/sites/unregister", body, 10000);
            } catch (Exception ignored) {}
        }
    }

    // ----------------------------------------------------------- delivery

    private static final class SiteResponse {
        int status;
        JSONObject headers = new JSONObject();
        byte[] body = new byte[0];
        String mode = "";
    }

    /**
     * Serve one visitor request and ACK the response. Unlike webhooks
     * there is no redelivery: the visitor is waiting now, so every
     * outcome (bot response, static file, offline page) is ACKed.
     */
    private static void deliver(Context app, JSONObject d) {
        String deliveryId = d.optString("id", "");
        String botId = d.optString("botId", "");
        if (deliveryId.isEmpty() || botId.isEmpty()) return;
        String method = d.optString("method", "GET");
        String path = d.optString("path", "/");
        if (path.isEmpty()) path = "/";
        String query = d.optString("query", "");
        BotStore.Bot bot = BotStore.get(app, botId);
        SiteResponse resp;
        try {
            if (bot == null || !isEnabled(app, botId)) {
                resp = formalPage(503, "This LeafHost site is offline",
                        "This site is not available right now.");
            } else {
                resp = serve(app, bot, method, path, query, d);
            }
        } catch (Exception e) {
            resp = formalPage(502, "This LeafHost site had an error",
                    "The site could not handle this request.");
        }
        try {
            if (bot != null) recordStats(app, botId, resp);
            ack(app, deliveryId, resp);
        } catch (Exception ignored) {
            // Visitor already timed out or relay unreachable; site
            // requests are never queued, so there is nothing to retry.
        }
    }

    private static void recordStats(Context app, String botId,
                                    SiteResponse resp) {
        SharedPreferences prefs = Ui.prefs(app);
        prefs.edit()
                .putInt(key("last_status", botId), resp.status)
                .putString(key("last_at", botId), utcNow())
                .putInt(key("count", botId),
                        prefs.getInt(key("count", botId), 0) + 1)
                .putString(key("last_mode", botId), resp.mode)
                .apply();
        if (resp.status >= 500) {
            LogStore.add(botId, "WARN",
                    "Website request answered HTTP " + resp.status
                            + " (" + resp.mode + ")");
        }
    }

    /** Bot local server first; static folder when it does not respond. */
    private static SiteResponse serve(Context app, BotStore.Bot bot,
                                      String method, String path,
                                      String query, JSONObject d)
            throws Exception {
        File staticRoot = staticRoot(bot);
        boolean botRunning = BotEngine.isRunning(bot.id);
        // A stopped bot cannot answer locally; go straight to static
        // (or the offline page) instead of burning visitor wait time.
        if (botRunning || staticRoot == null) {
            SiteResponse local = tryLocal(app, bot, method, path, query, d);
            if (local != null) return local;
        }
        if (staticRoot != null) {
            if ("POST".equals(method)) {
                SiteResponse r = formalPage(405, "Method not allowed",
                        "This is a static LeafHost site and only accepts "
                                + "GET and HEAD requests.");
                r.mode = "Static folder";
                return r;
            }
            return serveStatic(staticRoot, method, path,
                    d.optJSONObject("headers"), sitePrefix(app, bot));
        }
        SiteResponse r = formalPage(503, "This LeafHost site is offline",
                "The bot hosting this site is not running, or its local "
                        + "web server is not responding on port "
                        + effectivePort(app, bot) + ".");
        r.mode = "Offline";
        return r;
    }

    /** One attempt against 127.0.0.1:<port>; null when unreachable. */
    private static SiteResponse tryLocal(Context app, BotStore.Bot bot,
                                         String method, String path,
                                         String query, JSONObject d) {
        HttpURLConnection conn = null;
        try {
            int port = effectivePort(app, bot);
            String url = "http://127.0.0.1:" + port + encodePath(path)
                    + (query.isEmpty() ? "" : "?" + query);
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(1500);
            conn.setReadTimeout(10000);
            conn.setRequestMethod(method);
            conn.setInstanceFollowRedirects(false);
            JSONObject headers = d.optJSONObject("headers");
            if (headers != null) {
                Iterator<String> names = headers.keys();
                while (names.hasNext()) {
                    String name = names.next();
                    String lower = name.toLowerCase(Locale.US);
                    if (lower.equals("host")
                            || lower.equals("content-length")
                            || lower.equals("connection")) continue;
                    conn.setRequestProperty(name,
                            headers.optString(name, ""));
                }
            }
            conn.setRequestProperty("X-LeafHost-Site", "1");
            conn.setRequestProperty("X-Forwarded-Proto", "https");
            byte[] payload = Base64.decode(
                    d.optString("bodyBase64", ""), Base64.DEFAULT);
            if ("POST".equals(method)) {
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(payload.length);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(payload);
                }
            }
            int status = conn.getResponseCode();
            SiteResponse resp = new SiteResponse();
            resp.status = status;
            resp.mode = "Bot server";
            resp.headers = responseHeaders(app, bot, conn);
            if ("HEAD".equals(method)) {
                resp.body = new byte[0];
                return resp;
            }
            InputStream in = status >= 400
                    ? conn.getErrorStream() : conn.getInputStream();
            byte[] body = readCappedBytes(in, MAX_RESPONSE_BYTES + 1);
            if (body.length > MAX_RESPONSE_BYTES) {
                SiteResponse r = formalPage(502,
                        "This LeafHost site sent too much data",
                        "Responses from this LeafHost site are limited "
                                + "to 2 MB.");
                r.mode = "Bot server";
                return r;
            }
            resp.body = body;
            return resp;
        } catch (Exception e) {
            // Connect refused / timeout: no local server responding.
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Allowlisted response headers; redirect Locations rewritten. */
    private static JSONObject responseHeaders(Context app, BotStore.Bot bot,
                                              HttpURLConnection conn)
            throws Exception {
        JSONObject out = new JSONObject();
        Set<String> keep = new HashSet<>(java.util.Arrays.asList(
                "content-type", "cache-control", "location", "etag",
                "last-modified", "expires", "content-disposition",
                "retry-after", "content-length"));
        for (Map.Entry<String, List<String>> e
                : conn.getHeaderFields().entrySet()) {
            String name = e.getKey();
            if (name == null) continue;
            String lower = name.toLowerCase(Locale.US);
            if (lower.equals("set-cookie")) {
                JSONArray cookies = new JSONArray();
                for (String v : e.getValue()) {
                    if (cookies.length() >= 5) break;
                    cookies.put(v);
                }
                out.put("set-cookie", cookies);
            } else if (keep.contains(lower) && !e.getValue().isEmpty()) {
                String value = e.getValue().get(0);
                if (lower.equals("location")) {
                    value = rewriteLocation(app, bot, value);
                }
                out.put(lower, value);
            }
        }
        return out;
    }

    /**
     * Keep redirects inside the site URL: "/login" and
     * "http://127.0.0.1:<port>/login" become "<site prefix>/login".
     * Relative and external Locations pass through unchanged.
     */
    private static String rewriteLocation(Context app, BotStore.Bot bot,
                                          String location) {
        if (location == null) return "";
        String prefix = sitePrefix(app, bot);
        if (prefix.isEmpty()) return location;
        String loc = location.trim();
        if (loc.startsWith(prefix + "/") || loc.equals(prefix)) return loc;
        if (loc.startsWith("/") && !loc.startsWith("//")) {
            return prefix + loc;
        }
        for (String origin : new String[]{
                "http://127.0.0.1:" + effectivePort(app, bot),
                "http://localhost:" + effectivePort(app, bot),
                "http://127.0.0.1", "http://localhost"}) {
            if (loc.equals(origin)) return prefix + "/";
            if (loc.startsWith(origin + "/")) {
                return prefix + loc.substring(origin.length());
            }
        }
        return loc;
    }

    /** Re-encode a decoded path per segment for the local server. */
    private static String encodePath(String path) {
        StringBuilder sb = new StringBuilder();
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty()) continue;
            sb.append('/').append(Uri.encode(segment));
        }
        if (sb.length() == 0) return "/";
        if (path.endsWith("/") && sb.charAt(sb.length() - 1) != '/') {
            sb.append('/');
        }
        return sb.toString();
    }

    // -------------------------------------------------------- static files

    /** public/ wins over www/; null when the bot has neither. */
    public static File staticRoot(BotStore.Bot bot) {
        if (bot == null || bot.dir == null) return null;
        File pub = new File(bot.dir, "public");
        if (pub.isDirectory()) return pub;
        File www = new File(bot.dir, "www");
        return www.isDirectory() ? www : null;
    }

    public static String staticRootName(BotStore.Bot bot) {
        File root = staticRoot(bot);
        return root == null ? "" : root.getName() + "/";
    }

    /**
     * Names never served from the static folder, in any subfolder:
     * dotfiles (covers .env), env.properties, data.db and *.bak.
     */
    static boolean isBlockedName(String name) {
        String n = name.toLowerCase(Locale.US);
        return n.startsWith(".")
                || n.equals("env.properties")
                || n.equals("data.db")
                || n.endsWith(".bak");
    }

    /**
     * Resolve a visitor path inside the static root, or null when it
     * is blocked, escapes the root, or does not exist. Directories
     * resolve to their index.html (no listing). The canonical-path
     * check is the final guard against "..", encoded traversal and
     * symlinks pointing outside the root.
     */
    static File resolveStatic(File root, String path) {
        try {
            String rootCanonical = root.getCanonicalPath();
            File current = root;
            for (String segment : path.split("/", -1)) {
                if (segment.isEmpty() || segment.equals(".")) continue;
                if (segment.equals("..") || segment.contains("\\")
                        || segment.contains("\0")
                        || isBlockedName(segment)) {
                    return null;
                }
                current = new File(current, segment);
            }
            if (current.isDirectory()) {
                current = new File(current, "index.html");
            }
            String canonical = current.getCanonicalPath();
            if (!canonical.equals(rootCanonical)
                    && !canonical.startsWith(
                            rootCanonical + File.separator)) {
                return null;
            }
            // Re-check the final name (index.html is fine; a symlink
            // to data.db inside the root is not), including the
            // canonical target name behind a symlink.
            if (isBlockedName(current.getName())
                    || isBlockedName(new File(canonical).getName())) {
                return null;
            }
            return current.isFile() ? current : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static SiteResponse serveStatic(File root, String method,
                                            String path, JSONObject reqHeaders,
                                            String prefix)
            throws Exception {
        File file = resolveStatic(root, path);
        // Directory without trailing slash: redirect so relative
        // links in its index.html resolve inside the directory.
        if (file != null && !path.endsWith("/")
                && "index.html".equals(file.getName())
                && file.getParentFile() != null
                && path.endsWith("/" + file.getParentFile().getName())) {
            SiteResponse r = new SiteResponse();
            r.status = 302;
            r.mode = "Static folder";
            r.headers.put("location", prefix + encodePath(path) + "/");
            r.headers.put("cache-control", "no-store");
            return r;
        }
        if (file == null) {
            SiteResponse r = formalPage(404, "Page not found",
                    "The requested page does not exist on this "
                            + "LeafHost site.");
            r.mode = "Static folder";
            return r;
        }
        if (file.length() > MAX_RESPONSE_BYTES) {
            SiteResponse r = formalPage(502,
                    "This LeafHost site sent too much data",
                    "Responses from this LeafHost site are limited "
                            + "to 2 MB.");
            r.mode = "Static folder";
            return r;
        }
        String mime = mimeType(file.getName());
        String etag = "\"" + file.length() + "-"
                + file.lastModified() + "\"";
        SiteResponse resp = new SiteResponse();
        resp.mode = "Static folder";
        resp.headers.put("content-type", mime);
        resp.headers.put("etag", etag);
        resp.headers.put("cache-control", mime.startsWith("text/html")
                ? "no-cache" : "public, max-age=300");
        String ifNoneMatch = reqHeaders == null ? ""
                : reqHeaders.optString("if-none-match", "");
        if (etag.equals(ifNoneMatch.trim())) {
            resp.status = 304;
            resp.body = new byte[0];
            return resp;
        }
        resp.status = 200;
        resp.headers.put("content-length",
                String.valueOf(file.length()));
        if ("HEAD".equals(method)) {
            resp.body = new byte[0];
            return resp;
        }
        try (InputStream in = new FileInputStream(file)) {
            resp.body = readCappedBytes(in, MAX_RESPONSE_BYTES + 1);
        }
        return resp;
    }

    static String mimeType(String name) {
        String n = name.toLowerCase(Locale.US);
        int dot = n.lastIndexOf('.');
        String ext = dot >= 0 ? n.substring(dot + 1) : "";
        switch (ext) {
            case "html": case "htm": return "text/html; charset=utf-8";
            case "css": return "text/css; charset=utf-8";
            case "js": case "mjs": return "text/javascript; charset=utf-8";
            case "json": return "application/json; charset=utf-8";
            case "txt": return "text/plain; charset=utf-8";
            case "md": return "text/markdown; charset=utf-8";
            case "xml": return "application/xml; charset=utf-8";
            case "csv": return "text/csv; charset=utf-8";
            case "png": return "image/png";
            case "jpg": case "jpeg": return "image/jpeg";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            case "svg": return "image/svg+xml";
            case "ico": return "image/x-icon";
            case "avif": return "image/avif";
            case "mp3": return "audio/mpeg";
            case "ogg": return "audio/ogg";
            case "wav": return "audio/wav";
            case "mp4": return "video/mp4";
            case "webm": return "video/webm";
            case "pdf": return "application/pdf";
            case "zip": return "application/zip";
            case "woff": return "font/woff";
            case "woff2": return "font/woff2";
            case "ttf": return "font/ttf";
            case "otf": return "font/otf";
            case "wasm": return "application/wasm";
            default: return "application/octet-stream";
        }
    }

    /** Formal standalone error page, matching the relay's pages. */
    private static SiteResponse formalPage(int status, String title,
                                           String message) {
        SiteResponse resp = new SiteResponse();
        resp.status = status;
        resp.mode = "Offline";
        try {
            resp.headers.put("content-type", "text/html; charset=utf-8");
            resp.headers.put("cache-control", "no-store");
        } catch (Exception ignored) {}
        String html = "<!DOCTYPE html><html lang=\"en\"><head>"
                + "<meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width, "
                + "initial-scale=1\">"
                + "<title>" + title + " - LeafHost</title>"
                + "<style>body{font-family:system-ui,sans-serif;margin:0;"
                + "min-height:100vh;display:flex;align-items:center;"
                + "justify-content:center;background:#0f2417;color:#e8f5ec}"
                + "main{max-width:26rem;padding:2rem;text-align:center}"
                + "h1{font-size:1.35rem;margin:0 0 .75rem}"
                + "p{line-height:1.55;color:#b9d6c2}</style></head>"
                + "<body><main><h1>" + title + "</h1><p>" + message
                + "</p><p>Powered by LeafHost.</p></main></body></html>";
        resp.body = html.getBytes(StandardCharsets.UTF_8);
        return resp;
    }

    private static void ack(Context app, String deliveryId,
                            SiteResponse resp) throws Exception {
        JSONObject body = new JSONObject();
        body.put("leafhostId", Identity.leafHostId(app));
        body.put("status", resp.status);
        body.put("responseBodyBase64", Base64.encodeToString(
                resp.body, Base64.NO_WRAP));
        body.put("responseHeaders", resp.headers);
        postJson("/v1/device/webhooks/" + Uri.encode(deliveryId) + "/ack",
                body, 20000);
    }

    private static String utcNow() {
        SimpleDateFormat fmt = new SimpleDateFormat(
                "yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        fmt.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return fmt.format(new Date());
    }

    private static byte[] readCappedBytes(InputStream in, int cap) {
        if (in == null) return new byte[0];
        try (InputStream body = in;
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = body.read(buf)) > 0) {
                out.write(buf, 0, Math.min(n, cap - out.size()));
                if (out.size() >= cap) break;
            }
            return out.toByteArray();
        } catch (Exception e) {
            return new byte[0];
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
        // A poll batch can hold 8 x 1 MB visitor bodies (base64).
        byte[] data = readCappedBytes(code >= 200 && code < 300
                ? conn.getInputStream() : conn.getErrorStream(),
                16 * 1024 * 1024);
        conn.disconnect();
        if (code < 200 || code >= 300) {
            throw new java.io.IOException("Relay HTTP " + code);
        }
        String text = new String(data, StandardCharsets.UTF_8).trim();
        return text.isEmpty() ? new JSONObject() : new JSONObject(text);
    }

    // ------------------------------------------------------------------ UI

    /** Current serving mode for display. */
    public static String modeText(Context c, BotStore.Bot bot) {
        if (!isEnabled(c, bot.id)) return "Offline (disabled)";
        if (BotEngine.isRunning(bot.id)) {
            return staticRoot(bot) != null
                    ? "Bot server (static " + staticRootName(bot)
                        + " fallback)"
                    : "Bot server";
        }
        if (staticRoot(bot) != null) {
            return "Static folder (" + staticRootName(bot) + ")";
        }
        return "Offline (bot not running)";
    }

    /**
     * Self-contained Overview website card. MainActivity adds it with
     * one line: col.addView(SiteManager.card(this, b, () -> openDetail(b.id)));
     */
    public static View card(Activity activity, BotStore.Bot bot,
                            Runnable refresh) {
        Context c = activity;
        boolean enabled = isEnabled(c, bot.id);
        String url = siteUrl(c, bot);

        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.cardBg(c));
        card.setPadding(dp(c, 12), dp(c, 11), dp(c, 12), dp(c, 11));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = dp(c, 12);
        card.setLayoutParams(cardLp);

        card.addView(text(c, "WEBSITE", 12, Ui.accent(), true));
        card.addView(pad(c, text(c,
                "Host this bot's website on your own domain. Add your "
                        + "domain below and point its DNS to LeafHost; "
                        + "visitors reach your bot's local web server "
                        + "or its public/ or www/ static folder. The "
                        + "phone must stay on with LeafHost running.",
                13, Ui.muted(c), false), 6));

        String domain = customDomain(c, bot.id);
        EditText domainInput = domainInput(c,
                "Your domain (mysite.com)", domain);
        LinearLayout domainRow = row(c);
        domainRow.setPadding(0, dp(c, 10), 0, 0);
        domainRow.addView(domainInput, new LinearLayout.LayoutParams(
                0, dp(c, 44), 1));
        domainRow.addView(spacer(c, 8));
        domainRow.addView(primaryBtn(c, "Save Domain", v ->
                setDomain(activity, bot,
                        domainInput.getText().toString(), false, refresh)),
                weightLp(c));
        card.addView(domainRow);

        card.addView(pad(c, text(c,
                "DNS setup at your domain provider:\n"
                        + "Subdomain (www): CNAME  www  ->  "
                        + "leafhost-admin.onrender.com\n"
                        + "Root domain: ALIAS/ANAME  @  ->  "
                        + "leafhost-admin.onrender.com "
                        + "(or A  @  ->  216.24.57.1)",
                12, Ui.muted(c), false), 8));
        TextView domainStatus = text(c, domainStatusText(c, bot.id),
                12, Ui.text(c), false);
        card.addView(pad(c, domainStatus, 8));

        LinearLayout row1 = row(c);
        row1.setPadding(0, dp(c, 10), 0, 0);
        row1.addView(primaryBtn(c, "Verify Domain", v -> {
            String d = domainInput.getText().toString().trim();
            if (d.isEmpty()) {
                toast(activity, "Add your domain first.");
                return;
            }
            setDomain(activity, bot, d, true, refresh);
        }), weightLp(c));
        row1.addView(spacer(c, 8));
        row1.addView(ghostBtn(c, "Open Website", v -> {
            String d = customDomain(c, bot.id);
            if (d.isEmpty()) {
                toast(activity, "Add your domain first.");
                return;
            }
            try {
                activity.startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://" + d + "/")));
            } catch (Exception e) {
                toast(activity, "No browser available to open the site.");
            }
        }), weightLp(c));
        card.addView(row1);

        LinearLayout row2 = row(c);
        row2.setPadding(0, dp(c, 8), 0, 0);
        row2.addView(enabled
                ? ghostBtn(c, "Disable", v -> setEnabled(activity, bot, false, refresh))
                : primaryBtn(c, "Enable Website",
                        v -> setEnabled(activity, bot, true, refresh)),
                weightLp(c));
        row2.addView(spacer(c, 8));
        row2.addView(ghostBtn(c, "Remove Domain", v ->
                setDomain(activity, bot, "", false, refresh)), weightLp(c));
        card.addView(row2);

        int configured = configuredPort(c, bot.id);
        LinearLayout row3 = row(c);
        row3.setPadding(0, dp(c, 8), 0, 0);
        EditText portInput = input(c, "Local port (blank = auto)",
                configured == 0 ? "" : String.valueOf(configured));
        row3.addView(portInput, new LinearLayout.LayoutParams(
                0, dp(c, 44), 1));
        row3.addView(spacer(c, 8));
        row3.addView(ghostBtn(c, "Save Port", v -> {
            String raw = portInput.getText().toString().trim();
            int port = 0;
            if (!raw.isEmpty()) {
                try {
                    port = Integer.parseInt(raw);
                } catch (Exception e) {
                    port = -1;
                }
                if (port < 1 || port > 65535) {
                    toast(activity, "Port must be 1-65535, or blank for "
                            + "auto (PORT environment, else 3000).");
                    return;
                }
            }
            Ui.prefs(c).edit().putInt(key("port", bot.id), port).apply();
            toast(activity, "Delivering to http://127.0.0.1:"
                    + effectivePort(c, bot)
                    + ". Restart the bot so it receives the matching "
                    + "PORT value.");
            if (refresh != null) refresh.run();
        }), weightLp(c));
        card.addView(row3);

        int detected = envPort(bot);
        String portLine = "Local port: " + effectivePort(c, bot)
                + (configured != 0 ? " (configured)"
                    : detected != 0 ? " (from PORT environment)"
                    : " (default)")
                + " · Detected PORT: "
                + (detected == 0 ? "not set" : String.valueOf(detected))
                + "\nMode: " + modeText(c, bot);
        card.addView(pad(c, text(c, portLine, 12, Ui.muted(c), false), 8));

        TextView status = text(c, statusText(c, bot.id), 12,
                Ui.muted(c), false);
        card.addView(pad(c, status, 8));
        card.addView(pad(c, text(c,
                "Anyone who knows your domain can view this site. "
                        + "Never put tokens or private files in "
                        + "public/ or www/.",
                12, Ui.muted(c), false), 8));
        if (enabled) {
            ensurePolling(c);
            new Thread(() -> {
                syncStatus(c.getApplicationContext());
                activity.runOnUiThread(
                        () -> status.setText(statusText(c, bot.id)));
            }, "leafhost-site-status").start();
        }
        return card;
    }

    private static String statusText(Context c, String botId) {
        int lastStatus = Ui.prefs(c).getInt(key("last_status", botId), 0);
        String lastAt = Ui.prefs(c).getString(key("last_at", botId), "");
        int count = Ui.prefs(c).getInt(key("count", botId), 0);
        StringBuilder sb = new StringBuilder();
        sb.append(isEnabled(c, botId) ? "Status: Enabled" : "Status: Disabled");
        sb.append(" · Requests served: ").append(count);
        if (lastStatus != 0) {
            sb.append(" · Last request: HTTP ").append(lastStatus);
            if (lastAt != null && !lastAt.isEmpty()) {
                sb.append(" at ").append(lastAt.replace('T', ' ')
                        .replace("Z", " UTC"));
            }
        } else {
            sb.append(" · No requests yet");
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

    private static EditText input(Context c, String hint, String value) {
        EditText e = new EditText(c);
        e.setHint(hint);
        e.setText(value);
        e.setTextSize(13);
        e.setTextColor(Ui.text(c));
        e.setHintTextColor(Ui.muted(c));
        e.setSingleLine(true);
        e.setInputType(InputType.TYPE_CLASS_NUMBER);
        android.graphics.drawable.GradientDrawable g =
                Ui.round(c, Ui.card(c), 14);
        g.setStroke(Math.max(1, dp(c, 1)), Ui.border(c));
        e.setBackground(g);
        e.setPadding(dp(c, 12), 0, dp(c, 12), 0);
        return e;
    }

    private static EditText domainInput(Context c, String hint,
                                        String value) {
        EditText e = input(c, hint, value);
        e.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI);
        return e;
    }

    private static void toast(Activity activity, String msg) {
        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show();
    }
}
