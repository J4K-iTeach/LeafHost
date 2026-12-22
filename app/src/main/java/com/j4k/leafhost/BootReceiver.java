package com.j4k.leafhost;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import java.util.Set;

/** Optional auto-start after reboot for bots that were running. */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        if (!Ui.prefs(context).getBoolean("auto_start_boot", false)) return;
        BotEngine.init(context);
        Set<String> ids = BotEngine.wasRunning(context);
        for (String id : ids) {
            BotStore.Bot bot = BotStore.get(context, id);
            if (bot != null) BotEngine.start(context, bot);
        }
    }
}
