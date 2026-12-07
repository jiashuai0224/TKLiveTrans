package com.tklivetrans;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class EventReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null || !"com.tklivetrans.EVENT".equals(intent.getAction())) return;
        context.getSharedPreferences("status", Context.MODE_PRIVATE).edit()
                .putString("type", intent.getStringExtra("type"))
                .putString("owner", intent.getStringExtra("owner"))
                .putString("method", intent.getStringExtra("method"))
                .putLong("time", intent.getLongExtra("time", 0L))
                .apply();
        if ("MODULE_LOADED".equals(intent.getStringExtra("type"))) {
            context.getSharedPreferences("status", Context.MODE_PRIVATE).edit()
                    .putLong("module_loaded_time", intent.getLongExtra("time", System.currentTimeMillis()))
                    .putString("module_process", intent.getStringExtra("owner"))
                    .apply();
        }
    }
}
