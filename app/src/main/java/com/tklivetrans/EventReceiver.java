package com.tklivetrans;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class EventReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null || !"com.tklivetrans.EVENT".equals(intent.getAction())) return;
        String type = intent.getStringExtra("type");
        context.getSharedPreferences("status", Context.MODE_PRIVATE).edit()
                .putString("type", type)
                .putString("owner", intent.getStringExtra("owner"))
                .putString("method", intent.getStringExtra("method"))
                .putLong("time", intent.getLongExtra("time", 0L))
                .apply();
        if ("MODULE_LOADED".equals(type)) {
            context.getSharedPreferences("status", Context.MODE_PRIVATE).edit()
                    .putLong("module_loaded_time", intent.getLongExtra("time", System.currentTimeMillis()))
                    .putString("module_process", intent.getStringExtra("owner"))
                    .apply();
        }

        // A room visibility transition starts a fresh recognition generation.
        if ("LIVE_FRAGMENT_VISIBLE".equals(type) || "LIVE_ACTIVITY_RESUMED".equals(type)) {
            Intent room = new Intent(context, AudioCaptureService.class)
                    .setAction(AudioCaptureService.ACTION_ROOM_CHANGED)
                    .putExtra(AudioCaptureService.EXTRA_ROOM_ACTIVE, true);
            context.startService(room);
        } else if ("LIVE_FRAGMENT_HIDDEN".equals(type) || "LIVE_ACTIVITY_PAUSED".equals(type)) {
            Intent room = new Intent(context, AudioCaptureService.class)
                    .setAction(AudioCaptureService.ACTION_ROOM_CHANGED)
                    .putExtra(AudioCaptureService.EXTRA_ROOM_ACTIVE, false);
            context.startService(room);
        }
    }
}
