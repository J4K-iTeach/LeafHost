package com.j4k.leafhost;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Receives watchdog / recovery alarms and resumes desired-running bots. */
public class WatchdogReceiver extends BroadcastReceiver {
    public static final String ACTION_WATCHDOG = "com.j4k.leafhost.WATCHDOG";
    public static final String ACTION_RECOVER = "com.j4k.leafhost.RECOVER";

    @Override public void onReceive(Context context, Intent intent) {
        BotEngine.watchdog(context,
                intent != null && ACTION_RECOVER.equals(intent.getAction())
                        ? "recovery" : "watchdog");
    }
}
