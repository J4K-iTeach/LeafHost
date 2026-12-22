package com.j4k.leafhost;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Resumes desired-running bots after reboot, quick boot, app update
 * (MY_PACKAGE_REPLACED) and first unlock. Auto-start defaults ON.
 */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String a = intent.getAction();
        boolean known = Intent.ACTION_BOOT_COMPLETED.equals(a)
                || "android.intent.action.QUICKBOOT_POWERON".equals(a)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)
                || Intent.ACTION_USER_UNLOCKED.equals(a);
        if (!known) return;
        if (!Ui.prefs(context).getBoolean("auto_start_boot", true)) return;
        BotEngine.resumeDesired(context, a);
    }
}
