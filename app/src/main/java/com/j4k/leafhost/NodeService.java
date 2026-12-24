package com.j4k.leafhost;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.ActivityManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.AssetManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.Process;
import android.system.Os;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.InputStream;

/**
 * Node.js foreground service in its own :node process. Node can start only
 * once per process, so force-stop = kill this process; the main process
 * starts it again on the next Node bot start. Supervisor + Sucrase assets
 * are extracted to filesDir/node-runtime on first run.
 */
public class NodeService extends Service {
    public static final String ACTION_KILL = "com.j4k.leafhost.NODE_KILL";
    private static final String CHANNEL = "leafhost_node";
    private static boolean nodeStarted;
    private PowerManager.WakeLock wakeLock;

    @Override public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL, "LeafHost Node bots", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Shown while Node.js bots are running on this phone");
            nm.createNotificationChannel(ch);
        }
        startInForeground();
        applyWakeLock();
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        // Swipe-close must not stop Node bots.
        appendLog("leafhost", "INFO", "App closed from Recents; Node bots keep running.");
        super.onTaskRemoved(rootIntent);
    }

    private void applyWakeLock() {
        try {
            if (Ui.prefs(this).getBoolean("keep_awake", true)
                    && (wakeLock == null || !wakeLock.isHeld())) {
                PowerManager pm = getSystemService(PowerManager.class);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(
                            PowerManager.PARTIAL_WAKE_LOCK, "LeafHost:node");
                    wakeLock.setReferenceCounted(false);
                    wakeLock.acquire(6 * 60 * 60 * 1000L);
                }
            }
        } catch (Exception ignored) {}
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        startInForeground();
        applyWakeLock();
        if (intent != null && ACTION_KILL.equals(intent.getAction())) {
            appendLog("leafhost", "WARN", "Node engine force-stopped (process restart)");
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            // Node cannot restart in-process; a fresh process is required.
            Process.killProcess(Process.myPid());
            return START_NOT_STICKY;
        }
        startNodeOnce();
        return START_STICKY;
    }

    private void startNodeOnce() {
        synchronized (NodeService.class) {
            if (nodeStarted) return;
            nodeStarted = true;
        }
        new Thread(() -> {
            try {
                File runtime = extractRuntime();
                NodeBridge.load();
                String supervisor = new File(runtime, "supervisor.js").getAbsolutePath();
                boolean hyper = Perf.hyper(this);
                // Size the V8 heap to the phone: a quarter of total RAM,
                // clamped so a spammy bot cannot OOM the whole device.
                long totalMb = 2048;
                ActivityManager am = getSystemService(ActivityManager.class);
                if (am != null) {
                    ActivityManager.MemoryInfo mi =
                            new ActivityManager.MemoryInfo();
                    am.getMemoryInfo(mi);
                    if (mi.totalMem > 0) totalMb = mi.totalMem / (1024 * 1024);
                }
                long heapMb = Perf.nodeHeapMb(this, totalMb);
                try {
                    Os.setenv("UV_THREADPOOL_SIZE",
                            String.valueOf(Perf.nodeThreadPool(this)),
                            true);
                    Os.setenv("LEAFHOST_PERF", Perf.mode(this), true);
                    Os.setenv("LEAFHOST_ANTI_SPAM", Perf.antiSpamEnv(this), true);
                    Os.setenv("LEAFHOST_CONCURRENT", String.valueOf(Perf.concurrentUpdates(this)), true);
                    Os.setenv("LEAFHOST_POOL", String.valueOf(Perf.poolSize(this)), true);
                } catch (Exception ignored) {}
                try {
                    Process.setThreadPriority(hyper
                            ? Process.THREAD_PRIORITY_FOREGROUND
                            : Process.THREAD_PRIORITY_DEFAULT);
                } catch (Exception ignored) {}
                int code = NodeBridge.startNodeWithArguments(new String[]{
                        "node", "--max-old-space-size=" + heapMb,
                        supervisor, getFilesDir().getAbsolutePath()});
                if (code == -2) {
                    appendLog("leafhost", "ERROR",
                            "Node.js is not available on this device architecture ("
                            + (Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "unknown")
                            + "). JavaScript/TypeScript bots need arm64-v8a, armeabi-v7a "
                            + "or x86_64; Python and Java bots still work here.");
                } else {
                    appendLog("leafhost", code == 0 ? "INFO" : "ERROR",
                            "Node engine exited with code " + code);
                }
            } catch (Throwable t) {
                appendLog("leafhost", "ERROR", "Node engine failed to start: " + t);
            }
            // Exit so the next start gets a clean process for Node.
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            Process.killProcess(Process.myPid());
        }, "leafhost-node").start();
    }

    private File extractRuntime() throws Exception {
        File runtime = new File(getFilesDir(), "node-runtime");
        File marker = new File(runtime, ".version-18");
        if (!marker.exists()) {
            copyAssetDir(getAssets(), "node", runtime);
            FileWriter w = new FileWriter(marker);
            w.write("18");
            w.close();
        }
        return runtime;
    }

    private void copyAssetDir(AssetManager am, String assetPath, File outDir) throws Exception {
        String[] kids = am.list(assetPath);
        if (kids == null || kids.length == 0) {
            // file
            if (outDir.getParentFile() != null) outDir.getParentFile().mkdirs();
            InputStream in = am.open(assetPath);
            FileOutputStream out = new FileOutputStream(outDir);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            out.close();
            return;
        }
        outDir.mkdirs();
        for (String kid : kids) {
            copyAssetDir(am, assetPath + "/" + kid, new File(outDir, kid));
        }
    }

    private void appendLog(String botId, String level, String message) {
        try {
            FileWriter w = new FileWriter(new File(getFilesDir(), "node-logs.log"), true);
            w.write(botId + "\t" + level + "\t"
                    + String.valueOf(message).replaceAll("[\\t\\r\\n]+", " ") + "\n");
            w.close();
        } catch (Exception ignored) {}
    }

    private void startInForeground() {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 1, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification notif = new Notification.Builder(this, CHANNEL)
                .setContentTitle("LeafHost Node — running 24/7")
                .setContentText("Node.js bots running locally")
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentIntent(pi)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .addAction(new Notification.Action.Builder(null, "Open LeafHost", pi).build())
                .build();
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(1002, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(1002, notif);
            }
        } catch (Exception e) {
            appendLog("leafhost", "WARN", "Node startForeground failed: " + e.getMessage());
        }
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
