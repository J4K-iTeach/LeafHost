package com.j4k.leafhost;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;

/** 24/7 watchdog scheduling: periodic health check + fast service recovery. */
public final class KeepAlive {
    private KeepAlive() {}
    private static final int REQ_PERIODIC = 7001;
    private static final int REQ_RECOVERY = 7002;

    private static PendingIntent pending(Context c, int req, String action) {
        Intent i = new Intent(c, WatchdogReceiver.class);
        i.setAction(action);
        return PendingIntent.getBroadcast(c, req, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Inexact 15-minute health check while any bot is desired running. */
    public static void scheduleWatchdog(Context c) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            am.setInexactRepeating(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + 15 * 60 * 1000L,
                    AlarmManager.INTERVAL_FIFTEEN_MINUTES,
                    pending(c, REQ_PERIODIC, WatchdogReceiver.ACTION_WATCHDOG));
        } catch (Exception ignored) {}
    }

    public static void cancelWatchdog(Context c) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.cancel(pending(c, REQ_PERIODIC, WatchdogReceiver.ACTION_WATCHDOG));
        } catch (Exception ignored) {}
    }

    /** One-shot recovery ~5s after task removal / service destruction. */
    public static void scheduleRecovery(Context c) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            long at = SystemClock.elapsedRealtime() + 5000;
            PendingIntent pi = pending(c, REQ_RECOVERY, WatchdogReceiver.ACTION_RECOVER);
            try {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
            } catch (Exception e) {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
            }
        } catch (Exception ignored) {}
    }
}
