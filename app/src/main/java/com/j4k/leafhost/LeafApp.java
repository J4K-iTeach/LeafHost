package com.j4k.leafhost;

import android.app.ActivityManager;
import android.app.Application;
import android.content.Context;

import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;

/** Starts embedded Python only in the main process. The :node process
 *  must stay light and must not duplicate the CPython interpreter. */
public class LeafApp extends Application {

    public static String processName(Context c) {
        try {
            String n = Application.getProcessName();
            if (n != null) return n;
        } catch (Throwable ignored) {}
        try {
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
            int pid = android.os.Process.myPid();
            if (procs != null) for (ActivityManager.RunningAppProcessInfo p : procs) {
                if (p.pid == pid) return p.processName;
            }
        } catch (Throwable ignored) {}
        return "";
    }

    @Override public void onCreate() {
        super.onCreate();
        boolean nodeProcess = processName(this).endsWith(":node");
        if (!nodeProcess && !Python.isStarted()) {
            Python.start(new AndroidPlatform(this));
        }
        BotEngine.init(this);
        // Register + sync existing activity/reports and start the single
        // 60s heartbeat scheduler on every main-process launch (UI, boot,
        // package-replaced resume, service start). Deduped in RelayClient;
        // the :node process never syncs or heartbeats.
        if (!nodeProcess) RelayClient.onAppLaunch(this);
        Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                StringWriter sw = new StringWriter();
                error.printStackTrace(new PrintWriter(sw));
                File f = new File(getFilesDir(), "crash-log.txt");
                FileWriter w = new FileWriter(f, true);
                w.write("\n--- " + new java.util.Date() + " thread=" + thread.getName() + " ---\n");
                w.write(LogStore.mask(sw.toString()));
                w.close();
            } catch (Exception ignored) {}
            if (previous != null) previous.uncaughtException(thread, error);
        });
    }
}
