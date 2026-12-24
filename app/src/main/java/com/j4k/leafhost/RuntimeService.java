package com.j4k.leafhost;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

/**
 * 24/7 foreground service. Closing or swiping LeafHost away from Recents
 * does not stop bots (stopWithTask=false + onTaskRemoved recovery);
 * only Stop All, Force Stop, phone off, dead battery or no internet do.
 */
public class RuntimeService extends Service {
    public static final String ACTION_REFRESH = "com.j4k.leafhost.REFRESH";
    public static final String ACTION_STOP_ALL = "com.j4k.leafhost.STOP_ALL";
    private static final String CHANNEL = "leafhost_runtime";
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            BotEngine.watchdog(RuntimeService.this, "service");
            startInForeground();
            applyLocks();
            handler.postDelayed(this, 60 * 1000L);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        BotEngine.init(this);
        // Keep the relay heartbeat alive while the foreground service is
        // alive (e.g. after swipe-close), deduped with the app scheduler.
        RelayClient.onServiceAlive(this);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL, "LeafHost bots running", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Shown while local bots are running on this phone");
            nm.createNotificationChannel(ch);
        }
        startInForeground();
        applyLocks();
        handler.postDelayed(tick, 60 * 1000L);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        RelayClient.onServiceAlive(this);
        if (intent != null && ACTION_STOP_ALL.equals(intent.getAction())) {
            BotEngine.stopAll(this);
            releaseLocks();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        startInForeground();
        applyLocks();
        if (BotEngine.desiredRunning(this).isEmpty()) {
            handler.postDelayed(() -> {
                if (BotEngine.desiredRunning(this).isEmpty()) {
                    releaseLocks();
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                }
            }, 15000);
        } else {
            KeepAlive.scheduleWatchdog(this);
        }
        return START_STICKY;
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        // Swipe-close from Recents must NOT stop bots.
        if (!BotEngine.desiredRunning(this).isEmpty()) {
            LogStore.add("leafhost", "INFO",
                    "App closed from Recents; bots keep running 24/7.");
            KeepAlive.scheduleRecovery(this);
            KeepAlive.scheduleWatchdog(this);
        }
        super.onTaskRemoved(rootIntent);
    }

    private void startInForeground() {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, RuntimeService.class);
        stop.setAction(ACTION_STOP_ALL);
        PendingIntent stopPi = Build.VERSION.SDK_INT >= 26
                ? PendingIntent.getForegroundService(this, 2, stop,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE)
                : PendingIntent.getService(this, 2, stop,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        int n = BotEngine.runningCount();
        long up = BotEngine.longestUptimeMs();
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setContentTitle("LeafHost — bots running 24/7")
                .setContentText(n == 0 ? "Bot engine ready"
                        : n + (n == 1 ? " bot" : " bots")
                        + " running locally on this phone")
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentIntent(openPi)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(new Notification.Action.Builder(null, "Open LeafHost", openPi).build())
                .addAction(new Notification.Action.Builder(null, "Stop all", stopPi).build());
        if (up > 0) {
            b.setWhen(System.currentTimeMillis() - up).setUsesChronometer(true);
        }
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(1001, b.build(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(1001, b.build());
            }
        } catch (Exception e) {
            LogStore.add("leafhost", "WARN", "startForeground failed: " + e.getMessage());
        }
    }

    /** Wake + Wi-Fi locks only while bots are desired running. */
    private void applyLocks() {
        boolean keepAwake = Ui.prefs(this).getBoolean("keep_awake", true);
        boolean wanted = keepAwake && !BotEngine.desiredRunning(this).isEmpty();
        try {
            if (wanted && (wakeLock == null || !wakeLock.isHeld())) {
                PowerManager pm = getSystemService(PowerManager.class);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(
                            PowerManager.PARTIAL_WAKE_LOCK, "LeafHost:runtime");
                    wakeLock.setReferenceCounted(false);
                    wakeLock.acquire(6 * 60 * 60 * 1000L);
                }
            }
            if (wanted && (wifiLock == null || !wifiLock.isHeld())) {
                WifiManager wm = (WifiManager) getApplicationContext()
                        .getSystemService(WIFI_SERVICE);
                if (wm != null) {
                    // Smart governor: low-latency Wi-Fi in Boost/Normal
                    // (screen-off replies stay instant); plain full
                    // mode in Eco to save battery. CPU wake lock above
                    // keeps polling alive with the screen off either way.
                    int mode = Build.VERSION.SDK_INT >= 29
                            && Perf.state(this) != Perf.ECO
                            ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                            : WifiManager.WIFI_MODE_FULL;
                    wifiLock = wm.createWifiLock(mode, "LeafHost:runtime");
                    wifiLock.setReferenceCounted(false);
                    wifiLock.acquire();
                }
            }
            if (!wanted) releaseLocks();
        } catch (Exception ignored) {}
    }

    private void releaseLocks() {
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); }
        catch (Exception ignored) {}
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); }
        catch (Exception ignored) {}
    }

    @Override public void onDestroy() {
        RelayClient.onServiceDestroyed();
        handler.removeCallbacks(tick);
        releaseLocks();
        // Self-recovery if Android killed the service while bots are wanted.
        try {
            if (!BotEngine.desiredRunning(this).isEmpty()) {
                KeepAlive.scheduleRecovery(this);
            }
        } catch (Exception ignored) {}
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
