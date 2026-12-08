package com.tklivetrans;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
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
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

public final class FloatingSubtitleService extends Service {
    public static final String ACTION_SHOW = "com.tklivetrans.FLOAT_SHOW";
    public static final String ACTION_HIDE = "com.tklivetrans.FLOAT_HIDE";

    private static final String CHANNEL_ID = "tklivetrans_float";
    private static final int NOTIF_ID = 4301;
    private static final int MAX_HISTORY_ITEMS = 80;

    private WindowManager wm;
    private WindowManager.LayoutParams params;
    private LinearLayout container;
    private LinearLayout transcriptContent;
    private BoundedScrollView scrollView;
    private SubtitleScrollbar scrollbar;
    private TextView liveView;
    private TextView latestView;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private float downX, downY;
    private int startX, startY;
    private long lastRevision = Long.MIN_VALUE;
    private boolean followLatest = true;
    private int maxTranscriptHeight;

    private final Runnable updater = new Runnable() {
        @Override
        public void run() {
            if (container != null) {
                applyStyle();
                refreshTranscript();
                handler.postDelayed(this, 150);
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
        container.setMinimumWidth(dp(250));
        container.setPadding(dp(12), dp(8), dp(8), dp(8));

        GradientDrawable panelBg = new GradientDrawable();
        panelBg.setColor(0xE6101726);
        panelBg.setCornerRadius(dp(14));
        panelBg.setStroke(dp(1), 0x44FFFFFF);
        container.setBackground(panelBg);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        header.setPadding(0, 0, dp(2), dp(5));
        liveView = new TextView(this);
        liveView.setText("● LIVE");
        liveView.setTextColor(Color.rgb(98, 217, 197));
        liveView.setTextSize(11);
        liveView.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(liveView, new LinearLayout.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT));
        header.setOnTouchListener(this::dragTouch);
        container.addView(header, new LinearLayout.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT));

        LinearLayout transcriptRow = new LinearLayout(this);
        transcriptRow.setOrientation(LinearLayout.HORIZONTAL);
        transcriptRow.setGravity(Gravity.CENTER_VERTICAL);

        scrollView = new BoundedScrollView(this);
        scrollView.setFillViewport(false);
        scrollView.setVerticalScrollBarEnabled(false);
        scrollView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scrollView.setMaxHeight(maxTranscriptHeight());
        transcriptContent = new LinearLayout(this);
        transcriptContent.setOrientation(LinearLayout.VERTICAL);
        transcriptContent.setPadding(dp(2), dp(2), dp(5), dp(4));
        scrollView.addView(transcriptContent, new ScrollView.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT));

        scrollbar = new SubtitleScrollbar();
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                0, WindowManager.LayoutParams.WRAP_CONTENT, 1f);
        transcriptRow.addView(scrollView, scrollLp);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(dp(10),
                WindowManager.LayoutParams.MATCH_PARENT);
        barLp.leftMargin = dp(3);
        transcriptRow.addView(scrollbar, barLp);
        container.addView(transcriptRow, new LinearLayout.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT));

        latestView = new TextView(this);
        latestView.setText("↓ 回到最新");
        latestView.setTextColor(Color.rgb(98, 217, 197));
        latestView.setTextSize(11);
        latestView.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        latestView.setPadding(dp(6), dp(5), dp(4), 0);
        latestView.setVisibility(View.GONE);
        latestView.setOnClickListener(v -> {
            followLatest = true;
            scrollView.post(() -> scrollView.fullScroll(View.FOCUS_DOWN));
        });
        container.addView(latestView, new LinearLayout.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT));

        scrollView.setOnScrollChangeListener((View v, int sx, int sy, int oldSx, int oldSy) -> {
            int range = Math.max(0, scrollView.getChildAt(0).getHeight() - scrollView.getHeight());
            boolean atBottom = range <= 0 || sy >= range - dp(3);
            if (atBottom) {
                followLatest = true;
                latestView.setVisibility(View.GONE);
            } else {
                if (sy < oldSy) followLatest = false;
                latestView.setVisibility(View.VISIBLE);
            }
            if (scrollbar != null) scrollbar.invalidate();
        });

        applyStyle();

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        params = new WindowManager.LayoutParams(
                dp(340),
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.y = dp(110);

        wm.addView(container, params);
        lastRevision = Long.MIN_VALUE;
        handler.removeCallbacks(updater);
        handler.post(updater);
    }

    private int maxTranscriptHeight() {
        int screenHeight = getResources().getDisplayMetrics().heightPixels;
        return Math.min(dp(320), Math.round(screenHeight * 0.38f));
    }

    private boolean dragTouch(View v, MotionEvent e) {
        if (params == null || wm == null || container == null) return false;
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
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                return true;
            default:
                return true;
        }
    }

    private void applyStyle() {
        SharedPreferences sp = getSharedPreferences("subtitle_settings", MODE_PRIVATE);
        int origColor = sp.getInt("original_color", Color.WHITE);
        int transColor = sp.getInt("translated_color", Color.rgb(98, 217, 197));
        int origSize = sp.getInt("original_size", 15);
        int transSize = sp.getInt("translated_size", 18);
        if (liveView != null) liveView.setTextColor(Color.rgb(98, 217, 197));
        if (transcriptContent != null) {
            for (int i = 0; i < transcriptContent.getChildCount(); i++) {
                View child = transcriptContent.getChildAt(i);
                if (child instanceof LinearLayout) {
                    LinearLayout pair = (LinearLayout) child;
                    if (pair.getChildCount() >= 2) {
                        ((TextView) pair.getChildAt(0)).setTextColor(origColor);
                        ((TextView) pair.getChildAt(0)).setTextSize(origSize);
                        ((TextView) pair.getChildAt(1)).setTextColor(transColor);
                        ((TextView) pair.getChildAt(1)).setTextSize(transSize);
                    }
                }
            }
        }
    }

    private void refreshTranscript() {
        SharedPreferences sp = getSharedPreferences("transcript", MODE_PRIVATE);
        long revision = sp.getLong("revision", 0L);
        if (revision == lastRevision) return;

        int oldScrollY = scrollView.getScrollY();
        boolean wasFollowing = followLatest;
        JSONArray history;
        try {
            history = new JSONArray(sp.getString("history_json", "[]"));
        } catch (Exception e) {
            history = new JSONArray();
        }

        transcriptContent.removeAllViews();
        for (int i = 0; i < history.length(); i++) {
            JSONObject item = history.optJSONObject(i);
            if (item != null) {
                addTranscriptPair(item.optString("original", ""), item.optString("translated", ""));
            }
        }

        String liveOriginal = sp.getString("live_original", "");
        String liveTranslation = sp.getString("live_translation", "");
        if (!liveOriginal.isEmpty() || !liveTranslation.isEmpty()) {
            addTranscriptPair(liveOriginal, liveTranslation);
        }

        lastRevision = revision;
        scrollView.post(() -> {
            if (wasFollowing) {
                scrollView.fullScroll(View.FOCUS_DOWN);
            } else {
                int range = Math.max(0, scrollView.getChildAt(0).getHeight() - scrollView.getHeight());
                scrollView.scrollTo(0, Math.min(oldScrollY, range));
            }
            if (scrollbar != null) scrollbar.invalidate();
        });
    }

    private void addTranscriptPair(String original, String translated) {
        if (original == null || original.isEmpty()) return;
        LinearLayout pair = new LinearLayout(this);
        pair.setOrientation(LinearLayout.VERTICAL);
        pair.setPadding(dp(2), dp(5), dp(5), dp(7));

        TextView originalText = new TextView(this);
        originalText.setText(original);
        originalText.setTextColor(Color.WHITE);
        originalText.setTextSize(15);
        originalText.setGravity(Gravity.START);
        originalText.setIncludeFontPadding(true);
        originalText.setLineSpacing(dp(1), 1.05f);
        pair.addView(originalText, new LinearLayout.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT));

        if (translated != null && !translated.isEmpty()) {
            TextView translatedText = new TextView(this);
            translatedText.setText(translated);
            translatedText.setTextColor(Color.rgb(98, 217, 197));
            translatedText.setTextSize(18);
            translatedText.setTypeface(Typeface.DEFAULT_BOLD);
            translatedText.setGravity(Gravity.START);
            translatedText.setIncludeFontPadding(true);
            translatedText.setLineSpacing(dp(1), 1.05f);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = dp(2);
            pair.addView(translatedText, tlp);
        }

        transcriptContent.addView(pair, new LinearLayout.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT));

        View divider = new View(this);
        divider.setBackgroundColor(0x335E718D);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, dp(1));
        dlp.leftMargin = dp(2);
        dlp.rightMargin = dp(5);
        transcriptContent.addView(divider, dlp);
    }

    private void removePanel() {
        handler.removeCallbacks(updater);
        if (container != null && wm != null) {
            try { wm.removeView(container); } catch (Exception ignored) {}
            container = null;
            transcriptContent = null;
            scrollView = null;
            scrollbar = null;
            liveView = null;
            latestView = null;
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

    private final class BoundedScrollView extends ScrollView {
        private int maxHeight;

        BoundedScrollView(android.content.Context context) {
            super(context);
        }

        void setMaxHeight(int value) {
            maxHeight = value;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int cappedHeight = MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST);
            super.onMeasure(widthMeasureSpec, cappedHeight);
        }
    }

    private final class SubtitleScrollbar extends View {
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean dragging;

        SubtitleScrollbar() {
            super(FloatingSubtitleService.this);
            trackPaint.setColor(0x667F91A8);
            thumbPaint.setColor(Color.rgb(98, 217, 197));
            setContentDescription("字幕历史滚动条，可拖动查看历史内容");
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (scrollView == null || scrollView.getChildCount() == 0) return;
            float w = getWidth();
            float h = getHeight();
            int contentHeight = scrollView.getChildAt(0).getHeight();
            int viewport = scrollView.getHeight();
            if (contentHeight <= viewport || h <= 0) return;

            float centerX = w / 2f;
            float trackWidth = dp(3);
            canvas.drawRoundRect(centerX - trackWidth / 2f, 0, centerX + trackWidth / 2f,
                    h, trackWidth, trackWidth, trackPaint);

            float thumbHeight = Math.max(dp(26), h * viewport / (float) contentHeight);
            thumbHeight = Math.min(h, thumbHeight);
            int range = contentHeight - viewport;
            float top = range <= 0 ? 0 : (h - thumbHeight) * scrollView.getScrollY() / range;
            float thumbWidth = dp(6);
            canvas.drawRoundRect(centerX - thumbWidth / 2f, top,
                    centerX + thumbWidth / 2f, top + thumbHeight,
                    thumbWidth, thumbWidth, thumbPaint);
        }

        private void scrollToTouch(float y) {
            if (scrollView == null || scrollView.getChildCount() == 0) return;
            int contentHeight = scrollView.getChildAt(0).getHeight();
            int viewport = scrollView.getHeight();
            int range = Math.max(0, contentHeight - viewport);
            if (range == 0 || getHeight() <= 0) return;
            float fraction = Math.max(0f, Math.min(1f, y / getHeight()));
            scrollView.scrollTo(0, Math.round(range * fraction));
            if (fraction >= 0.985f) followLatest = true;
            else followLatest = false;
            if (latestView != null) latestView.setVisibility(fraction >= 0.985f ? View.GONE : View.VISIBLE);
            invalidate();
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    dragging = true;
                    scrollToTouch(event.getY());
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (dragging) scrollToTouch(event.getY());
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    dragging = false;
                    performClick();
                    return true;
                default:
                    return true;
            }
        }

        @Override
        public boolean performClick() {
            super.performClick();
            return true;
        }
    }
}
