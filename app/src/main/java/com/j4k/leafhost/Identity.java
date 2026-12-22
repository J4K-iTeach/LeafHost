package com.j4k.leafhost;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

/**
 * No-login device identity + platform status (ban state) for the public
 * LeafHost user app.
 *
 * LeafHost ID = random UUID generated on first run (primary). A SHA-256 hash
 * of Android ID is kept only as a fallback hint, never shown raw and never
 * uploaded by itself. Losing the device / clearing app data / factory reset
 * loses the identity unless the user restored a backup that contains it.
 *
 * This APK is user-side only: it contains no Owner/Moderator panel, no role
 * unlock and no moderation credential. Moderation happens in the separate
 * private LeafHost Admin app (Owner/Moderators) against the private relay,
 * neither of which is part of this public app. This app only receives its
 * own status (active / warned / suspended / banned) from the relay and
 * enforces it locally.
 */
public final class Identity {
    private Identity() {}

    // Relay config: private relay base URL (https), connected by default
    // since V0.4.6 so the Owner/Moderators see registered users, disclosed
    // activity metadata, queued reports and online heartbeat status.
    // Empty/non-https would make RelayClient an offline no-op. No secret
    // belongs in this APK; this URL is not a credential.
    public static final String RELAY_URL = "https://leafhost-admin.onrender.com";

    public static final String STATE_ACTIVE = "active";
    public static final String STATE_WARNED = "warned";
    public static final String STATE_SUSPENDED = "suspended";
    public static final String STATE_BANNED = "banned";

    public static synchronized String leafHostId(Context c) {
        SharedPreferences p = Ui.prefs(c);
        String id = p.getString("leafhost_id", "");
        if (id == null || id.isEmpty()) {
            id = "LH-" + UUID.randomUUID().toString();
            p.edit().putString("leafhost_id", id)
                    .putString("android_id_hash", androidIdHash(c)).apply();
        }
        return id;
    }

    public static String androidIdHash(Context c) {
        try {
            String aid = Settings.Secure.getString(
                    c.getContentResolver(), Settings.Secure.ANDROID_ID);
            if (aid == null) return "";
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] h = md.digest(("leafhost:" + aid).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    public static boolean relayConfigured() {
        return RELAY_URL != null && RELAY_URL.trim().startsWith("https://");
    }

    // ---- platform status / ban state (issued by relay, enforced locally) --

    public static String state(Context c) {
        if (isPermanentBan(c)) return STATE_BANNED;
        if (isBanned(c)) return STATE_SUSPENDED;
        String s = Ui.prefs(c).getString("status_state", STATE_ACTIVE);
        return STATE_WARNED.equals(s) ? STATE_WARNED : STATE_ACTIVE;
    }

    public static String statusText(Context c) {
        switch (state(c)) {
            case STATE_BANNED: return "Permanently banned";
            case STATE_SUSPENDED: return "Suspended";
            case STATE_WARNED: return "Warned";
            default: return "Active";
        }
    }

    public static String statusReason(Context c) {
        String r = banReason(c);
        if (!r.isEmpty()) return r;
        String w = Ui.prefs(c).getString("status_reason", "");
        return w == null ? "" : w;
    }

    public static boolean isBanned(Context c) {
        long until = Ui.prefs(c).getLong("ban_until", 0);
        if (until == -1 || until == -2) return true; // permanent / indefinite
        return until > System.currentTimeMillis();
    }

    public static boolean isPermanentBan(Context c) {
        return Ui.prefs(c).getLong("ban_until", 0) == -1;
    }

    public static long banUntil(Context c) { return Ui.prefs(c).getLong("ban_until", 0); }

    public static String banReason(Context c) {
        String r = Ui.prefs(c).getString("ban_reason", "");
        return r == null ? "" : r;
    }

    /**
     * Apply the relay status for this LeafHost ID. Returns true when the
     * stored state changed. Only real changes are written to the activity
     * log, so repeated syncs of the same status stay silent.
     *
     * @param untilMillis suspension end (epoch millis); ignored unless
     *                    suspended. A suspended state with no future until
     *                    is stored as ban_until=-2: suspended until the
     *                    relay clears it (not a permanent ban).
     */
    public static boolean applyStatus(Context c, String state, String reason,
                                      long untilMillis) {
        String s = state == null ? STATE_ACTIVE : state.trim().toLowerCase();
        String r = reason == null ? "" : reason;
        String before = state(c) + "|" + banUntil(c) + "|" + statusReason(c);
        switch (s) {
            case STATE_BANNED:
                applyBan(c, -1, r);
                break;
            case STATE_SUSPENDED:
                applyBan(c, untilMillis > System.currentTimeMillis()
                        ? untilMillis : -2, r);
                break;
            case STATE_WARNED:
                clearBanInternal(c);
                Ui.prefs(c).edit().putString("status_state", STATE_WARNED)
                        .putString("status_reason", r).apply();
                break;
            case STATE_ACTIVE:
            default:
                clearBanInternal(c);
                Ui.prefs(c).edit().remove("status_state")
                        .remove("status_reason").apply();
                break;
        }
        String after = state(c) + "|" + banUntil(c) + "|" + statusReason(c);
        boolean changed = !before.equals(after);
        if (changed && (STATE_WARNED.equals(s) || STATE_ACTIVE.equals(s))) {
            ActivityLog.record(c, STATE_WARNED.equals(s)
                    ? "warning_received" : "status_active", "", r);
        }
        return changed;
    }

    /** Called only from relay sync. Records only on an actual change. */
    public static void applyBan(Context c, long untilMillisOrMinusOne, String reason) {
        String r = reason == null ? "" : reason;
        if (banUntil(c) == untilMillisOrMinusOne && banReason(c).equals(r)) return;
        Ui.prefs(c).edit().putLong("ban_until", untilMillisOrMinusOne)
                .putString("ban_reason", r)
                .remove("status_state").remove("status_reason").apply();
        ActivityLog.record(c, "ban_applied", "", r);
    }

    public static void clearBan(Context c) {
        if (!isBanned(c) && banUntil(c) == 0 && banReason(c).isEmpty()) return;
        clearBanInternal(c);
        ActivityLog.record(c, "ban_cleared", "", "");
    }

    private static void clearBanInternal(Context c) {
        Ui.prefs(c).edit().remove("ban_until").remove("ban_reason").apply();
    }
}
