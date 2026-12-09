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
    public static final String ACTION_APPLY_STYLE = "com.tklivetrans.FLOAT_APPLY_STYLE";

    private static final String CHANNEL_ID = "tklivetrans_float";
    private static final int NOTIF_ID = 4301;
    private static final int MAX_HISTORY_ITEMS = 80;

    private WindowManager wm;
    private WindowManager.LayoutParams params;
    private LinearLayout container;
    private LinearLayout transcriptContent;
    private LinearLayout originalsSection;
    private LinearLayout translationsSection;
    private BoundedScrollView scrollView;
    private SubtitleScrollbar scrollbar;
    private TextView liveView;
    private TextView latestView;
    private ResizeHandle resizeHandle;
    private GradientDrawable panelBackground;
    private boolean hasRecognized;
    private boolean touchRevealed;
    private int minWindowWidth;
    private int maxWindowWidth;
    private int minTranscriptHeight;
    private final Runnable hideBackgroundTask = () -> {
        touchRevealed = false;
        applyPanelBackground();
    };
    private final Handler handler = new Handler(Looper.getMainLooper());

    private float downX, downY;
    private int startX, startY;
    private long lastRevision = Long.MIN_VALUE;
    private boolean followLatest = true;
    private int maxTranscriptHeight;
    private String renderedHistoryJson = null;
    private TextView originalStreamView;
    private TextView translationStreamView;
    private String renderedOriginalStream = "";
    private String renderedTranslationStream = "";
    private String appliedStyleKey = "";

    private final Runnable updater = new Runnable() {
        @Override
        public void run() {
            if (container != null) {
                refreshTranscript();
                updateResizeHandleVisibility();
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
        if (intent != null && ACTION_APPLY_STYLE.equals(intent.getAction())) {
            applyStyle();
            return START_STICKY;
        }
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
        minWindowWidth = dp(160);
        maxWindowWidth = Math.max(minWindowWidth, getResources().getDisplayMetrics().widthPixels - dp(24));
        minTranscriptHeight = dp(80);
        container.setMinimumWidth(minWindowWidth);
        container.setPadding(dp(12), dp(8), dp(8), dp(5));
        container.setOnTouchListener(this::panelTouch);
        hasRecognized = false;
        touchRevealed = false;
        applyPanelBackground();

        SharedPreferences windowPrefs = getSharedPreferences("floating_window", MODE_PRIVATE);
        int savedWidth = windowPrefs.getInt("width", dp(340));
        maxTranscriptHeight = windowPrefs.getInt("max_height", initialTranscriptHeight());
        maxTranscriptHeight = Math.max(minTranscriptHeight,
                Math.min(maxTranscriptHeight, Math.round(getResources().getDisplayMetrics().heightPixels * 0.82f)));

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
        scrollView.setMaxHeight(maxTranscriptHeight);
        scrollView.setMinimumHeight(maxTranscriptHeight);
        transcriptContent = new LinearLayout(this);
        transcriptContent.setOrientation(LinearLayout.VERTICAL);
        transcriptContent.setPadding(dp(2), dp(2), dp(5), dp(4));
        originalsSection = new LinearLayout(this);
        originalsSection.setOrientation(LinearLayout.VERTICAL);
        translationsSection = new LinearLayout(this);
        translationsSection.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams sourceLp = new LinearLayout.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
        sourceLp.bottomMargin = dp(7);
        transcriptContent.addView(originalsSection, sourceLp);
        transcriptContent.addView(translationsSection, new LinearLayout.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT));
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
        latestView.setOnTouchListener(this::panelTouch);

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        // Keep the resize grip anchored to the actual bottom-right corner.
        footer.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams latestLp = new LinearLayout.LayoutParams(
                0, WindowManager.LayoutParams.WRAP_CONTENT, 1f);
        footer.addView(latestView, latestLp);
        resizeHandle = new ResizeHandle();
        // Large invisible hit target at the bottom-right corner.
        LinearLayout.LayoutParams resizeLp = new LinearLayout.LayoutParams(dp(72), dp(64));
        resizeHandle.setMinimumWidth(dp(72));
        resizeHandle.setMinimumHeight(dp(64));
        resizeHandle.setClickable(true);
        footer.addView(resizeHandle, resizeLp);
        container.addView(footer, new LinearLayout.LayoutParams(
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
                Math.max(minWindowWidth, Math.min(savedWidth, maxWindowWidth)),
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        // Anchor at top-left so resizing moves only the right/bottom edges.
        params.gravity = Gravity.TOP | Gravity.LEFT;
        // Keep a small left margin so the right edge has room to expand across the screen.
        params.x = dp(12);
        params.y = dp(110);

        wm.addView(container, params);
        lastRevision = Long.MIN_VALUE;
        handler.removeCallbacks(updater);
        handler.post(updater);
    }

    private int initialTranscriptHeight() {
        int screenHeight = getResources().getDisplayMetrics().heightPixels;
        return Math.min(dp(320), Math.round(screenHeight * 0.38f));
    }

    private boolean panelTouch(View v, MotionEvent e) {
        if (e.getAction() == MotionEvent.ACTION_DOWN) revealBackground();
        else if (e.getAction() == MotionEvent.ACTION_UP || e.getAction() == MotionEvent.ACTION_CANCEL) releaseBackground();
        return false;
    }

    private void revealBackground() {
        handler.removeCallbacks(hideBackgroundTask);
        touchRevealed = true;
        applyPanelBackground();
    }

    private void releaseBackground() {
        handler.removeCallbacks(hideBackgroundTask);
        if (hasRecognized) handler.postDelayed(hideBackgroundTask, 1600L);
    }

    private void applyPanelBackground() {
        if (container == null) return;
        int fill;
        int stroke;
        if (!hasRecognized) {
            fill = 0xE6E8EEF5;
            stroke = 0xFFB8C5D6;
        } else if (touchRevealed) {
            fill = 0xE6101726;
            stroke = 0x887F91A8;
        } else {
            fill = 0x08000000;
            stroke = 0x00FFFFFF;
        }
        panelBackground = new GradientDrawable();
        panelBackground.setColor(fill);
        panelBackground.setCornerRadius(dp(14));
        panelBackground.setStroke(dp(1), stroke);
        container.setBackground(panelBackground);
        if (liveView != null) liveView.setTextColor(!hasRecognized ? 0xFF087F76 : Color.rgb(98, 217, 197));
        // The resize grip follows the panel border exactly: visible before the
        // first transcript and whenever a hidden panel is temporarily revealed.
        updateResizeHandleVisibility();
    }

    private boolean resizeTouch(View v, MotionEvent e) {
        if (params == null || wm == null || container == null || resizeHandle == null) return false;
        switch (e.getAction()) {
            case MotionEvent.ACTION_DOWN:
                resizeHandle.getParent().requestDisallowInterceptTouchEvent(true);
                revealBackground();
                downX = e.getRawX();
                downY = e.getRawY();
                startX = params.width;
                startY = maxTranscriptHeight;
                return true;
            case MotionEvent.ACTION_MOVE:
                int newWidth = Math.max(minWindowWidth,
                        Math.min(maxWindowWidth, startX + Math.round(e.getRawX() - downX)));
                int screenMaxHeight = Math.round(getResources().getDisplayMetrics().heightPixels * 0.72f);
                maxTranscriptHeight = Math.max(minTranscriptHeight,
                        Math.min(screenMaxHeight, startY + Math.round(e.getRawY() - downY)));
                params.width = newWidth;
                scrollView.setMaxHeight(maxTranscriptHeight);
                scrollView.setMinimumHeight(maxTranscriptHeight);
                scrollView.requestLayout();
                container.requestLayout();
                try { wm.updateViewLayout(container, params); } catch (Exception ignored) {}
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                getSharedPreferences("floating_window", MODE_PRIVATE).edit()
                        .putInt("width", params.width)
                        .putInt("max_height", maxTranscriptHeight).apply();
                releaseBackground();
                return true;
            default:
                return true;
        }
    }

    private boolean dragTouch(View v, MotionEvent e) {
        if (params == null || wm == null || container == null) return false;
        switch (e.getAction()) {
            case MotionEvent.ACTION_DOWN:
                revealBackground();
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
                releaseBackground();
                return true;
            default:
                return true;
        }
    }

    private void updateResizeHandleVisibility() {
        if (resizeHandle == null) return;
        boolean borderVisible = !hasRecognized || touchRevealed;
        resizeHandle.setVisibility(borderVisible ? View.VISIBLE : View.GONE);
    }

    private void applyStyle() {
        if (container == null) return;
        if (liveView != null) liveView.setTextColor(Color.rgb(98, 217, 197));
        if (originalsSection == null || translationsSection == null) return;
        SharedPreferences sp = getSharedPreferences("subtitle_settings", MODE_PRIVATE);
        int origColor = sp.getInt("original_color", Color.WHITE);
        int transColor = sp.getInt("translated_color", Color.WHITE);
        int origSize = sp.getInt("original_size", 15);
        int transSize = sp.getInt("translated_size", 20);
        Typeface origTypeface = resolveSubtitleTypeface(sp.getString("original_font", "default"));
        Typeface transTypeface = resolveSubtitleTypeface(sp.getString("translated_font", "default"));
        String styleKey = origColor + ":" + transColor + ":" + origSize + ":" + transSize
                + ":" + sp.getString("original_font", "default") + ":" + sp.getString("translated_font", "default");
        if (styleKey.equals(appliedStyleKey)) return;
        appliedStyleKey = styleKey;
        if (originalStreamView != null) {
            originalStreamView.setTextColor(origColor);
            originalStreamView.setTextSize(origSize);
            originalStreamView.setTypeface(origTypeface);
        }
        if (translationStreamView != null) {
            translationStreamView.setTextColor(transColor);
            translationStreamView.setTextSize(transSize);
            translationStreamView.setTypeface(transTypeface);
        }
    }

    private Typeface resolveSubtitleTypeface(String family) {
        if ("sans-serif".equals(family) || "serif".equals(family) || "monospace".equals(family)) {
            return Typeface.create(family, Typeface.NORMAL);
        }
        return Typeface.DEFAULT;
    }

    private void refreshTranscript() {
        SharedPreferences sp = getSharedPreferences("transcript", MODE_PRIVATE);
        long revision = sp.getLong("revision", 0L);
        if (revision == lastRevision) return;

        int oldScrollY = scrollView.getScrollY();
        boolean wasFollowing = followLatest;
        String historyJson = sp.getString("history_json", "[]");
        JSONArray history;
        try {
            history = new JSONArray(historyJson);
        } catch (Exception e) {
            history = new JSONArray();
            historyJson = "[]";
        }

        StringBuilder originalText = new StringBuilder();
        StringBuilder translatedText = new StringBuilder();
        for (int i = 0; i < history.length(); i++) {
            JSONObject item = history.optJSONObject(i);
            if (item == null) continue;
            appendContinuous(originalText, item.optString("original", ""));
            String translated = item.optString("translated", "");
            if (shouldShowTranslation(item.optString("original", ""), translated)) {
                appendContinuous(translatedText, translated);
            }
        }
        String liveOriginal = sp.getString("live_original", "");
        String liveTranslation = sp.getString("live_translation", "");
        appendContinuous(originalText, liveOriginal);
        appendContinuous(translatedText, liveTranslation);
        if (originalText.length() > 0 || translatedText.length() > 0 || history.length() > 0) {
            if (!hasRecognized) { hasRecognized = true; applyPanelBackground(); }
        }
        updateStreamView(false, originalText.toString());
        updateStreamView(true, translatedText.toString());
        renderedHistoryJson = historyJson;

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

    private void appendContinuous(StringBuilder target, String value) {
        if (value == null || value.trim().isEmpty()) return;
        if (target.length() > 0) target.append(" ");
        target.append(value.trim().replaceAll("\\s+", " "));
    }

    private void updateStreamView(boolean translated, String value) {
        LinearLayout section = translated ? translationsSection : originalsSection;
        TextView view = translated ? translationStreamView : originalStreamView;
        String previous = translated ? renderedTranslationStream : renderedOriginalStream;
        if (value == null) value = "";
        if (value.equals(previous)) return;
        if (view == null) {
            view = createTranscriptText(value, translated);
            section.addView(view, new LinearLayout.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT));
            if (translated) translationStreamView = view; else originalStreamView = view;
        } else {
            view.setText(value);
        }
        if (translated) renderedTranslationStream = value; else renderedOriginalStream = value;
        applyStyle();
    }

    private TextView createTranscriptText(String value, boolean translated) {
        TextView text = new TextView(this);
        text.setText(value == null ? "" : value);
        text.setTextColor(translated ? Color.rgb(98, 217, 197) : Color.WHITE);
        text.setTextSize(translated ? 18 : 15);
        if (translated) text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setGravity(Gravity.START);
        text.setIncludeFontPadding(false);
        // Keep each stream as one continuous paragraph: no per-segment line breaks.
        text.setSingleLine(false);
        text.setHorizontallyScrolling(false);
        text.setLineSpacing(0, 1.0f);
        text.setShadowLayer(dp(2), 0f, dp(1), 0x99000000);
        text.setOnTouchListener(this::panelTouch);
        return text;
    }

    // Do not render a second line when translation is effectively identical to source.
    // This commonly happens when the speaker already speaks the selected target language.
    private boolean shouldShowTranslation(String original, String translated) {
        if (translated == null || translated.trim().isEmpty()) return false;
        if (original == null || original.trim().isEmpty()) return true;
        return !normalizeSubtitleForCompare(original).equals(normalizeSubtitleForCompare(translated));
    }

    private String normalizeSubtitleForCompare(String value) {
        StringBuilder normalized = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char ch = Character.toLowerCase(value.charAt(i));
            if (Character.isLetterOrDigit(ch)) normalized.append(ch);
        }
        return normalized.toString();
    }

    private void removePanel() {
        handler.removeCallbacks(updater);
        if (container != null && wm != null) {
            try { wm.removeView(container); } catch (Exception ignored) {}
            container = null;
            transcriptContent = null;
            originalsSection = null;
            translationsSection = null;
            liveOriginalView = null;
            originalStreamView = null;
            translationStreamView = null;
            renderedOriginalStream = "";
            renderedTranslationStream = "";
            appliedStyleKey = "";
            scrollView = null;
            scrollbar = null;
            liveView = null;
            latestView = null;
            resizeHandle = null;
            panelBackground = null;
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

    private final class ResizeHandle extends View {
        private final Paint gripPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        ResizeHandle() {
            super(FloatingSubtitleService.this);
            setContentDescription("拖动调整字幕窗口大小");
            setOnTouchListener(FloatingSubtitleService.this::resizeTouch);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float density = getResources().getDisplayMetrics().density;
            float right = getWidth() - 7f * density;
            float bottom = getHeight() - 7f * density;
            gripPaint.setStyle(Paint.Style.STROKE);
            gripPaint.setStrokeWidth(2f * density);
            gripPaint.setStrokeCap(Paint.Cap.ROUND);
            gripPaint.setColor(0xCC25F4EE);
            // Three diagonal strokes indicate the free-resize corner.
            for (int i = 0; i < 3; i++) {
                float inset = (i + 1) * 5f * density;
                canvas.drawLine(right - inset, bottom, right, bottom - inset, gripPaint);
            }
        }
    }

    private final class BoundedScrollView extends ScrollView {
        private int maxHeight;
        private boolean longPressArmed;
        private boolean draggingWindow;
        private float dragDownRawX;
        private float dragDownRawY;
        private int dragStartWindowX;
        private int dragStartWindowY;
        private final Runnable beginWindowDrag = () -> {
            if (longPressArmed) {
                draggingWindow = true;
                revealBackground();
            }
        };

        BoundedScrollView(android.content.Context context) {
            super(context);
        }

        void setMaxHeight(int value) {
            maxHeight = value;
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    longPressArmed = true;
                    draggingWindow = false;
                    dragDownRawX = event.getRawX();
                    dragDownRawY = event.getRawY();
                    dragStartWindowX = params == null ? 0 : params.x;
                    dragStartWindowY = params == null ? 0 : params.y;
                    revealBackground();
                    handler.removeCallbacks(beginWindowDrag);
                    handler.postDelayed(beginWindowDrag, 500L);
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (draggingWindow) return true;
                    if (Math.abs(event.getRawX() - dragDownRawX) > dp(8)
                            || Math.abs(event.getRawY() - dragDownRawY) > dp(8)) {
                        longPressArmed = false;
                        handler.removeCallbacks(beginWindowDrag);
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    handler.removeCallbacks(beginWindowDrag);
                    break;
            }
            return super.onInterceptTouchEvent(event);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (draggingWindow) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_MOVE:
                        if (params != null && wm != null && container != null) {
                            params.x = dragStartWindowX + Math.round(event.getRawX() - dragDownRawX);
                            params.y = dragStartWindowY + Math.round(event.getRawY() - dragDownRawY);
                            try { wm.updateViewLayout(container, params); } catch (Exception ignored) {}
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        draggingWindow = false;
                        longPressArmed = false;
                        handler.removeCallbacks(beginWindowDrag);
                        releaseBackground();
                        return true;
                    default:
                        return true;
                }
            }
            if (event.getActionMasked() == MotionEvent.ACTION_UP
                    || event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                longPressArmed = false;
                handler.removeCallbacks(beginWindowDrag);
                releaseBackground();
            }
            return super.onTouchEvent(event);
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
                    revealBackground();
                    scrollToTouch(event.getY());
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (dragging) scrollToTouch(event.getY());
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    dragging = false;
                    releaseBackground();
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
