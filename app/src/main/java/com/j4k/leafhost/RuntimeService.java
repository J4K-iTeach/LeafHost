package com.j4k.leafhost;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/** Foreground service keeping bot threads alive with a visible notification. */
public class RuntimeService extends Service {
    public static final String ACTION_REFRESH = "com.j4k.leafhost.REFRESH";
    private static final String CHANNEL = "leafhost_runtime";
    private PowerManager.WakeLock wakeLock;

    @Override public void onCreate() {
        super.onCreate();
        BotEngine.init(this);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL, "LeafHost bots running", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Shown while local bots are running on this phone");
            nm.createNotificationChannel(ch);
        }
        startInForeground();
        applyWakeLock();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        startInForeground();
        applyWakeLock();
        if (BotEngine.runningCount() == 0 && intent != null
                && ACTION_REFRESH.equals(intent.getAction())) {
            // Keep the service briefly so a restarting bot is not killed,
            // then stop when truly idle.
            new android.os.Handler(getMainLooper()).postDelayed(() -> {
                if (BotEngine.runningCount() == 0) {
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                }
            }, 15000);
        }
        return START_STICKY;
    }

    private void startInForeground() {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        int n = BotEngine.runningCount();
        Notification notif = new Notification.Builder(this, CHANNEL)
                .setContentTitle("LeafHost")
                .setContentText(n == 0 ? "Bot engine ready"
                        : n + (n == 1 ? " bot" : " bots") + " running locally")
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(1001, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(1001, notif);
            }
        } catch (Exception e) {
            LogStore.add("leafhost", "WARN", "startForeground failed: " + e.getMessage());
        }
    }

    private void applyWakeLock() {
        boolean keepAwake = Ui.prefs(this).getBoolean("keep_awake", false);
        try {
            if (keepAwake && (wakeLock == null || !wakeLock.isHeld())) {
                PowerManager pm = getSystemService(PowerManager.class);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LeafHost:runtime");
                    wakeLock.setReferenceCounted(false);
                    wakeLock.acquire(6 * 60 * 60 * 1000L);
                }
            } else if (!keepAwake && wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {}
    }

    @Override public void onDestroy() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {}
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
