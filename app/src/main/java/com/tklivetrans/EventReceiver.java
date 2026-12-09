package com.tklivetrans;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

public final class EventReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null || !"com.tklivetrans.EVENT".equals(intent.getAction())) return;
        String type = intent.getStringExtra("type");
        SharedPreferences status = context.getSharedPreferences("status", Context.MODE_PRIVATE);
        status.edit()
                .putString("type", type)
                .putString("owner", intent.getStringExtra("owner"))
                .putString("method", intent.getStringExtra("method"))
                .putLong("time", intent.getLongExtra("time", 0L))
                .apply();
        if ("MODULE_LOADED".equals(type)) {
            status.edit()
                    .putLong("module_loaded_time", intent.getLongExtra("time", System.currentTimeMillis()))
                    .putString("module_process", intent.getStringExtra("owner"))
                    .putBoolean("room_active", false)
                    .apply();
        }

        String method = intent.getStringExtra("method");
        boolean forceNewRoom = "startRoom".equals(method) || "enterRoom".equals(method)
                || "onRoomEnter".equals(method) || "onRoomStart".equals(method)
                || "onRoomChanged".equals(method);
        boolean active;
        if ("LIVE_FRAGMENT_VISIBLE".equals(type)) {
            active = true;
        } else if ("LIVE_FRAGMENT_HIDDEN".equals(type)) {
            active = false;
        } else {
            return;
        }

        // Several lifecycle callbacks may describe the same transition. Ignore duplicates.
        boolean previous = status.getBoolean("room_active", false);
        if (previous == active && !forceNewRoom) return;
        status.edit().putBoolean("room_active", active).apply();

        // Clear the visible transcript immediately on every new room entry, even if
        // the audio service is temporarily unable to receive the lifecycle event.
        if (active && (forceNewRoom || !previous)) {
            clearTranscript(context);
        }

        Intent room = new Intent(context, AudioCaptureService.class)
                .setAction(AudioCaptureService.ACTION_ROOM_CHANGED)
                .putExtra(AudioCaptureService.EXTRA_ROOM_ACTIVE, active);
        try {
            // The service is normally already running as a foreground service during capture.
            context.startService(room);
        } catch (IllegalStateException ignored) {
            // Do not start a background service just because TikTok emitted a lifecycle event.
        }
    }

    private void clearTranscript(Context context) {
        SharedPreferences transcript = context.getSharedPreferences("transcript", Context.MODE_PRIVATE);
        transcript.edit()
                .putString("text", "")
                .putString("last_text", "")
                .putString("translated", "")
                .putString("last_translation", "")
                .putString("history_json", "[]")
                .putString("live_original", "")
                .putString("live_translation", "")
                .putLong("revision", transcript.getLong("revision", 0L) + 1L)
                .apply();
    }
}
