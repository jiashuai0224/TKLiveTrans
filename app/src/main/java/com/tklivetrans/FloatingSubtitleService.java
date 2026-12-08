package com.tklivetrans;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class FloatingSubtitleService extends Service {
    public static final String ACTION_SHOW = "com.tklivetrans.FLOAT_SHOW";
    public static final String ACTION_HIDE = "com.tklivetrans.FLOAT_HIDE";

    private static final String CHANNEL_ID = "tklivetrans_float";
    private static final int NOTIF_ID = 4301;

    private WindowManager wm;
    private WindowManager.LayoutParams params;
    private LinearLayout container;
    private TextView originalView;
    private TextView translatedView;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private float downX, downY;
    private int startX, startY;

    private final Runnable updater = new Runnable() {
        @Override
        public void run() {
            if (container != null) {
                applyStyle();
                SharedPreferences sp = getSharedPreferences("transcript", MODE_PRIVATE);
                String orig = sp.getString("last_text", "");
                String trans = sp.getString("last_translation", "");
                if (!orig.isEmpty()) originalView.setText(orig);
                if (!trans.isEmpty()) translatedView.setText(trans);
                handler.postDelayed(this, 120);
            }
        }
    };

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void recordState(String state, String detail) {
        getSharedPreferences("status", MODE_PRIVATE).edit()
                .putString("floating_service", state)
                .putString("floating_detail", detail)
                .putLong("floating_time", System.currentTimeMillis())
                .apply();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        createNotification();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && ACTION_HIDE.equals(intent.getAction())) {
            removePanel();
            recordState("hidden", "已隐藏悬浮字幕");
            stopSelf();
            return START_NOT_STICKY;
        }
        startForeground(NOTIF_ID, notification());
        if (Settings.canDrawOverlays(this)) {
            showPanel();
            recordState("showing", "悬浮字幕运行中");
        } else {
            recordState("no_permission", "未授予悬浮窗权限");
        }
        return START_STICKY;
    }

    private void createNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID, "悬浮字幕服务", NotificationManager.IMPORTANCE_LOW));
        }
    }

    private Notification notification() {
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("TKLiveTrans 悬浮字幕")
                .setContentText("正在显示实时翻译字幕")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setOngoing(true)
                .build();
    }

    private void showPanel() {
        if (container != null || wm == null) return;

        container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setGravity(Gravity.CENTER_HORIZONTAL);
        container.setMinimumWidth(dp(230));
        container.setMinimumHeight(dp(48));
        container.setPadding(dp(14), dp(8), dp(14), dp(10));

        GradientDrawable panelBg = new GradientDrawable();
        panelBg.setColor(0xCC0B0F1A);
        panelBg.setCornerRadius(dp(14));
        panelBg.setStroke(dp(1), 0x33FFFFFF);
        container.setBackground(panelBg);

        View dragHandle = new View(this);
        GradientDrawable handleBg = new GradientDrawable();
        handleBg.setColor(0x55FFFFFF);
        handleBg.setCornerRadius(dp(99));
        dragHandle.setBackground(handleBg);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(dp(34), dp(3));
        hlp.bottomMargin = dp(6);
        container.addView(dragHandle, hlp);

        originalView = new TextView(this);
        originalView.setGravity(Gravity.CENTER_HORIZONTAL);
        originalView.setShadowLayer(4f, 0f, 1.5f, 0xCC000000);
        originalView.setMaxWidth(dp(320));
        container.addView(originalView);

        translatedView = new TextView(this);
        translatedView.setGravity(Gravity.CENTER_HORIZONTAL);
        translatedView.setTypeface(Typeface.DEFAULT_BOLD);
        translatedView.setShadowLayer(5f, 0f, 2f, 0xDD000000);
        translatedView.setMaxWidth(dp(320));
        translatedView.setText("字幕窗口已就绪");
        container.addView(translatedView);

        applyStyle();
        container.setOnTouchListener(this::dragTouch);

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.y = dp(110);

        wm.addView(container, params);
        handler.removeCallbacks(updater);
        handler.post(updater);
    }

    private boolean dragTouch(View v, MotionEvent e) {
        if (params == null || wm == null) return false;
        switch (e.getAction()) {
            case MotionEvent.ACTION_DOWN:
                downX = e.getRawX();
                downY = e.getRawY();
                startX = params.x;
                startY = params.y;
                return true;
            case MotionEvent.ACTION_MOVE:
                params.x = startX + Math.round(e.getRawX() - downX);
                params.y = startY + Math.round(e.getRawY() - downY);
                wm.updateViewLayout(container, params);
                return true;
            default:
                return false;
        }
    }

    private void applyStyle() {
        SharedPreferences sp = getSharedPreferences("subtitle_settings", MODE_PRIVATE);
        boolean showOrig = sp.getBoolean("show_original", false);
        int origColor = sp.getInt("original_color", Color.WHITE);
        int transColor = sp.getInt("translated_color", Color.WHITE);
        int origSize = sp.getInt("original_size", 15);
        int transSize = sp.getInt("translated_size", 20);

        originalView.setVisibility(showOrig ? View.VISIBLE : View.GONE);
        originalView.setTextColor(origColor);
        originalView.setTextSize(origSize);
        translatedView.setTextColor(transColor);
        translatedView.setTextSize(transSize);
    }

    private void removePanel() {
        handler.removeCallbacks(updater);
        if (container != null && wm != null) {
            try { wm.removeView(container); } catch (Exception ignored) {}
            container = null;
        }
    }

    @Override
    public void onDestroy() {
        removePanel();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }
}
