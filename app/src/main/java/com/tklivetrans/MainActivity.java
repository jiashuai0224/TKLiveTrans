package com.tklivetrans;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

public final class MainActivity extends Activity {
    private static final int REQUEST_MEDIA_PROJECTION = 4201;
    private static final int REQUEST_RECORD_AUDIO = 4202;

    private static final String[] COLOR_NAMES = {"白色", "黄色", "青色", "绿色", "橙色", "粉色", "红色"};
    private static final int[] COLOR_VALUES = {
            0xFFFFFFFF, 0xFFFFE066, 0xFF25F4EE, 0xFF4ADE80, 0xFFFB923C, 0xFFF472B6, 0xFFFE2C55
    };
    private static final String[] FONT_NAMES = {"系统默认", "无衬线", "衬线", "等宽"};
    private static final String[] FONT_FAMILIES = {"default", "sans-serif", "serif", "monospace"};
    private static final String[] LIVE_MODEL_LABELS = {
            "gemini-3.5-transcribe-live（低延迟实时识别 + 增量翻译）"
    };
    private static final String[] LIVE_MODEL_IDS = {
            "models/gemini-3.5-transcribe-live"
    };

    private EditText geminiKeyInput;
    private Spinner liveModelSpinner;
    private Spinner translatedColorSetting;
    private Spinner originalColorSetting;
    private Spinner translatedFontSetting;
    private Spinner originalFontSetting;
    private SeekBar translatedSizeSetting;
    private SeekBar originalSizeSetting;
    private TextView previewOrig;
    private TextView previewTrans;
    private TextView audioStatus;
    private TextView operationStatus;
    private TextView transcriptView;

    private final Handler statusHandler = new Handler(Looper.getMainLooper());
    private final Runnable statusRefreshTask = new Runnable() {
        @Override
        public void run() {
            updateStatus();
            statusHandler.postDelayed(this, 1000);
        }
    };

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(0xFF080B12);
        getWindow().setNavigationBarColor(0xFF080B12);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFF080B12);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(16), dp(16), dp(28));
        scroll.addView(root);

        root.addView(buildHeroHeader());

        // 01 Gemini Live 配置与启停
        LinearLayout keyCard = card(root);
        section(keyCard, "01", "Gemini Live 实时同传");

        addLabel(keyCard, "Gemini API Key（Google AI Studio 免费申请）");
        geminiKeyInput = new EditText(this);
        geminiKeyInput.setHint("粘贴 AIza... 开头的 API Key");
        geminiKeyInput.setSingleLine(true);
        geminiKeyInput.setTextColor(0xFFFFFFFF);
        geminiKeyInput.setHintTextColor(0xFF64748B);
        geminiKeyInput.setPadding(dp(12), dp(11), dp(12), dp(11));
        geminiKeyInput.setBackground(round(0xFF1A2233, 0xFF2D3C56, 12));
        keyCard.addView(geminiKeyInput, match());

        space(keyCard, 10);
        addLabel(keyCard, "实时同传模型");
        liveModelSpinner = new Spinner(this);
        liveModelSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, LIVE_MODEL_LABELS));
        liveModelSpinner.setBackground(round(0xFF1A2233, 0xFF2D3C56, 12));
        keyCard.addView(liveModelSpinner, match());

        space(keyCard, 12);
        Button saveKeyBtn = actionButton("保存 Gemini 配置", false);
        saveKeyBtn.setOnClickListener(v -> saveGeminiConfig());
        keyCard.addView(saveKeyBtn);

        space(keyCard, 10);
        Button startBtn = actionButton("▶   开始实时同传翻译", true);
        startBtn.setOnClickListener(v -> beginPermissionFlow());
        keyCard.addView(startBtn);

        space(keyCard, 8);
        Button stopBtn = actionButton("■   停止语音采集", false);
        stopBtn.setOnClickListener(v -> {
            startService(new Intent(this, AudioCaptureService.class).setAction(AudioCaptureService.ACTION_STOP));
            setMessage("已请求停止语音采集");
        });
        keyCard.addView(stopBtn);

        // 02 悬浮字幕外观 + 实时预览
        LinearLayout styleCard = card(root);
        section(styleCard, "02", "悬浮字幕外观");

        LinearLayout previewBox = new LinearLayout(this);
        previewBox.setOrientation(LinearLayout.VERTICAL);
        previewBox.setGravity(Gravity.CENTER_HORIZONTAL);
        previewBox.setPadding(dp(14), dp(10), dp(14), dp(10));
        previewBox.setBackground(round(0xCC0B0F1A, 0x33FFFFFF, 14));
        previewOrig = label("Hello everyone, welcome to the live!", 14, 0xFFCBD5E1, false);
        previewTrans = label("大家好，欢迎来到直播间！", 19, 0xFFFFFFFF, true);
        previewBox.addView(previewOrig);
        previewBox.addView(previewTrans);
        styleCard.addView(previewBox, match());

        space(styleCard, 12);
        addLabel(styleCard, "中文字幕颜色");
        translatedColorSetting = colorSpinner();
        styleCard.addView(translatedColorSetting, match());

        space(styleCard, 8);
        addLabel(styleCard, "主播原文颜色");
        originalColorSetting = colorSpinner();
        styleCard.addView(originalColorSetting, match());

        space(styleCard, 8);
        addLabel(styleCard, "中文字幕字体");
        translatedFontSetting = fontSpinner();
        styleCard.addView(translatedFontSetting, match());

        space(styleCard, 8);
        addLabel(styleCard, "主播原文字体");
        originalFontSetting = fontSpinner();
        styleCard.addView(originalFontSetting, match());

        space(styleCard, 8);
        addLabel(styleCard, "中文字幕字号");
        translatedSizeSetting = sizeSeek();
        styleCard.addView(translatedSizeSetting, match());

        space(styleCard, 8);
        addLabel(styleCard, "主播原文字号");
        originalSizeSetting = sizeSeek();
        styleCard.addView(originalSizeSetting, match());

        space(styleCard, 12);
        Button saveStyleBtn = actionButton("保存字幕样式", false);
        saveStyleBtn.setOnClickListener(v -> saveSubtitleSettings());
        styleCard.addView(saveStyleBtn);

        // 03 悬浮字幕控制
        LinearLayout floatCard = card(root);
        section(floatCard, "03", "悬浮字幕控制");
        Button showFloatBtn = actionButton("显示悬浮字幕", true);
        showFloatBtn.setOnClickListener(v -> requestShowFloatingSubtitle());
        floatCard.addView(showFloatBtn);

        space(floatCard, 8);
        Button hideFloatBtn = actionButton("隐藏悬浮字幕", false);
        hideFloatBtn.setOnClickListener(v -> {
            startService(new Intent(this, FloatingSubtitleService.class).setAction(FloatingSubtitleService.ACTION_HIDE));
            setMessage("已隐藏悬浮字幕");
        });
        floatCard.addView(hideFloatBtn);

        // 04 运行状态与实时字幕
        LinearLayout statusCard = card(root);
        section(statusCard, "04", "运行状态与实时字幕");
        audioStatus = label("音频状态：未启动", 13, 0xFF94A3B8, false);
        operationStatus = label("提示：填好 Gemini API Key 后即可一键开译", 13, 0xFF25F4EE, false);
        transcriptView = label("最新字幕：暂无", 13.5f, 0xFFF1F5F9, false);
        statusCard.addView(audioStatus);
        space(statusCard, 6);
        statusCard.addView(operationStatus);
        space(statusCard, 6);
        statusCard.addView(transcriptView);

        setContentView(scroll);
        loadGeminiConfig();
        loadSubtitleSettings();
        updatePreview();
        updateStatus();
    }

    private LinearLayout buildHeroHeader() {
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setPadding(dp(18), dp(18), dp(18), dp(18));

        GradientDrawable heroBg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF131C2E, 0xFF171326, 0xFF1E1322});
        heroBg.setCornerRadius(dp(20));
        heroBg.setStroke(dp(1), 0x4425F4EE);
        hero.setBackground(heroBg);

        ImageView avatar = new ImageView(this);
        avatar.setImageResource(R.drawable.ic_launcher);
        avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
        avatar.setClipToOutline(true);
        avatar.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(16));
            }
        });
        LinearLayout.LayoutParams avatarLp = new LinearLayout.LayoutParams(dp(58), dp(58));
        avatarLp.rightMargin = dp(14);
        hero.addView(avatar, avatarLp);

        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.addView(label("TKLiveTrans", 21, 0xFFFFFFFF, true));
        right.addView(label("TikTok 直播实时 AI 同传字幕", 12.5f, 0xFF94A3B8, false));

        TextView chip = label("● Gemini Live 极速引擎", 11.5f, 0xFF25F4EE, true);
        chip.setPadding(dp(10), dp(4), dp(10), dp(4));
        chip.setBackground(round(0x2225F4EE, 0x5525F4EE, 999));
        LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        chipLp.topMargin = dp(8);
        right.addView(chip, chipLp);

        hero.addView(right);
        LinearLayout.LayoutParams lp = match();
        lp.bottomMargin = dp(14);
        hero.setLayoutParams(lp);
        return hero;
    }

    private void loadGeminiConfig() {
        try {
            String savedKey = ApiKeyStore.load(this);
            if (savedKey != null && !savedKey.isEmpty()) {
                geminiKeyInput.setText(savedKey);
            }
        } catch (Exception ignored) {}
        String savedModel = getSharedPreferences("translation", MODE_PRIVATE)
                .getString("gemini_model", LIVE_MODEL_IDS[0]);
        for (int i = 0; i < LIVE_MODEL_IDS.length; i++) {
            if (LIVE_MODEL_IDS[i].equals(savedModel)) {
                liveModelSpinner.setSelection(i);
                break;
            }
        }
    }

    private void saveGeminiConfig() {
        try {
            String key = geminiKeyInput.getText().toString().trim();
            ApiKeyStore.save(this, key);
            int idx = liveModelSpinner.getSelectedItemPosition();
            String modelId = (idx >= 0 && idx < LIVE_MODEL_IDS.length) ? LIVE_MODEL_IDS[idx] : LIVE_MODEL_IDS[0];
            getSharedPreferences("translation", MODE_PRIVATE).edit()
                    .putString("gemini_model", modelId)
                    .putString("target", "zh-CN")
                    .apply();
            setMessage("Gemini 配置已加密保存");
        } catch (Exception e) {
            setMessage("保存失败: " + e.getMessage());
        }
    }

    private void loadSubtitleSettings() {
        SharedPreferences sp = getSharedPreferences("subtitle_settings", MODE_PRIVATE);
        translatedColorSetting.setSelection(colorIndex(sp.getInt("translated_color", Color.WHITE)));
        originalColorSetting.setSelection(colorIndex(sp.getInt("original_color", Color.WHITE)));
        translatedFontSetting.setSelection(fontIndex(sp.getString("translated_font", "default")));
        originalFontSetting.setSelection(fontIndex(sp.getString("original_font", "default")));
        translatedSizeSetting.setProgress(Math.max(0, sp.getInt("translated_size", 12) - 8));
        originalSizeSetting.setProgress(Math.max(0, sp.getInt("original_size", 10) - 8));
    }

    private void saveSubtitleSettings() {
        getSharedPreferences("subtitle_settings", MODE_PRIVATE).edit()
                .putInt("translated_color", COLOR_VALUES[translatedColorSetting.getSelectedItemPosition()])
                .putInt("original_color", COLOR_VALUES[originalColorSetting.getSelectedItemPosition()])
                .putString("translated_font", FONT_FAMILIES[translatedFontSetting.getSelectedItemPosition()])
                .putString("original_font", FONT_FAMILIES[originalFontSetting.getSelectedItemPosition()])
                .putInt("translated_size", translatedSizeSetting.getProgress() + 8)
                 .putInt("original_size", originalSizeSetting.getProgress() + 8)
                .apply();
        updatePreview();
        if ("showing".equals(getSharedPreferences("status", MODE_PRIVATE).getString("floating_service", ""))) {
            startService(new Intent(this, FloatingSubtitleService.class).setAction(FloatingSubtitleService.ACTION_APPLY_STYLE));
        }
        setMessage("字幕样式已保存并立即应用");
    }

    private void updatePreview() {
        if (previewOrig == null || previewTrans == null) return;
        previewOrig.setVisibility(View.VISIBLE);
        previewOrig.setTextColor(COLOR_VALUES[originalColorSetting.getSelectedItemPosition()]);
        previewOrig.setTextSize(originalSizeSetting.getProgress() + 8);
        previewOrig.setTypeface(typefaceFor(originalFontSetting.getSelectedItemPosition()));
        previewTrans.setTextColor(COLOR_VALUES[translatedColorSetting.getSelectedItemPosition()]);
        previewTrans.setTextSize(translatedSizeSetting.getProgress() + 8);
        previewTrans.setTypeface(typefaceFor(translatedFontSetting.getSelectedItemPosition()));
    }

    private void requestShowFloatingSubtitle() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
            setMessage("请先授予悬浮窗权限");
            return;
        }
        Intent i = new Intent(this, FloatingSubtitleService.class).setAction(FloatingSubtitleService.ACTION_SHOW);
        startForegroundService(i);
        setMessage("悬浮字幕已显示");
    }

    private void beginPermissionFlow() {
        saveGeminiConfig();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_RECORD_AUDIO);
            return;
        }
        requestProjectionConsent();
    }

    private void requestProjectionConsent() {
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        if (mpm != null) {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQUEST_MEDIA_PROJECTION);
        }
    }

    @Override
    public void onRequestPermissionsResult(int r, String[] p, int[] g) {
        if (r == REQUEST_RECORD_AUDIO && g.length > 0 && g[0] == PackageManager.PERMISSION_GRANTED) {
            requestProjectionConsent();
        } else {
            setMessage("未授予录音权限，无法采集音频");
        }
    }

    @Override
    protected void onActivityResult(int r, int c, Intent d) {
        if (r == REQUEST_MEDIA_PROJECTION && c == RESULT_OK && d != null) {
            requestShowFloatingSubtitle();
            Intent svc = new Intent(this, AudioCaptureService.class)
                    .setAction(AudioCaptureService.ACTION_START)
                    .putExtra(AudioCaptureService.EXTRA_RESULT_CODE, c)
                    .putExtra(AudioCaptureService.EXTRA_RESULT_DATA, d);
            startForegroundService(svc);
            setMessage("实时同传已启动，请切换到 TikTok 直播间");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        statusHandler.removeCallbacks(statusRefreshTask);
        statusHandler.post(statusRefreshTask);
    }

    @Override
    protected void onPause() {
        statusHandler.removeCallbacks(statusRefreshTask);
        super.onPause();
    }

    private void updateStatus() {
        SharedPreferences audio = getSharedPreferences("audio", MODE_PRIVATE);
        String st = audio.getString("status", "未启动");
        String dt = audio.getString("detail", "");
        long rms = audio.getLong("rms", 0);
        audioStatus.setText("音频状态：" + st + (dt.isEmpty() ? "" : " · " + dt) + " (RMS " + rms + ")");

        SharedPreferences tr = getSharedPreferences("transcript", MODE_PRIVATE);
        String trans = tr.getString("last_translation", "");
        String orig = tr.getString("last_text", "");
        transcriptView.setText("最新字幕：" + (trans.isEmpty() ? (orig.isEmpty() ? "暂无" : orig) : trans));

    }

    private Spinner fontSpinner() {
        Spinner s = new Spinner(this);
        s.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, FONT_NAMES));
        s.setBackground(round(0xFF1A2233, 0xFF2D3C56, 12));
        s.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) { updatePreview(); }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        return s;
    }

    private int fontIndex(String family) {
        for (int i = 0; i < FONT_FAMILIES.length; i++) {
            if (FONT_FAMILIES[i].equals(family)) return i;
        }
        return 0;
    }

    private Typeface typefaceFor(int index) {
        String family = FONT_FAMILIES[Math.max(0, Math.min(index, FONT_FAMILIES.length - 1))];
        return "default".equals(family) ? Typeface.DEFAULT : Typeface.create(family, Typeface.NORMAL);
    }

    private int colorIndex(int color) {
        for (int i = 0; i < COLOR_VALUES.length; i++) {
            if (COLOR_VALUES[i] == color) return i;
        }
        return 0;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable round(int color, int stroke, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    private TextView label(String text, float size, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(size);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private LinearLayout card(LinearLayout parent) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(16), dp(16), dp(16));
        c.setBackground(round(0xFF111726, 0xFF1E293B, 18));
        LinearLayout.LayoutParams lp = match();
        lp.bottomMargin = dp(14);
        parent.addView(c, lp);
        return c;
    }

    private void section(LinearLayout root, String number, String title) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView badge = label(number, 11, 0xFF080B12, true);
        badge.setPadding(dp(8), dp(3), dp(8), dp(3));
        GradientDrawable badgeBg = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT, new int[]{0xFF25F4EE, 0xFF38BDF8});
        badgeBg.setCornerRadius(dp(999));
        badge.setBackground(badgeBg);

        TextView tv = label(title, 15.5f, 0xFFF1F5F9, true);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = dp(8);
        row.addView(badge);
        row.addView(tv, tlp);

        LinearLayout.LayoutParams rlp = match();
        rlp.bottomMargin = dp(12);
        root.addView(row, rlp);
    }

    private void addLabel(LinearLayout root, String text) {
        TextView tv = label(text, 12.5f, 0xFF94A3B8, false);
        LinearLayout.LayoutParams lp = match();
        lp.bottomMargin = dp(6);
        root.addView(tv, lp);
    }

    private void space(LinearLayout root, int h) {
        View v = new View(this);
        root.addView(v, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(h)));
    }

    private LinearLayout.LayoutParams match() {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private Button actionButton(String text, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(14.5f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(dp(16), dp(13), dp(16), dp(13));
        b.setStateListAnimator(null);

        GradientDrawable bg;
        if (primary) {
            bg = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{0xFF25F4EE, 0xFF3B82F6});
            b.setTextColor(0xFF061018);
        } else if (text.contains("停止") || text.contains("隐藏")) {
            bg = new GradientDrawable();
            bg.setColor(0x28FE2C55);
            bg.setStroke(dp(1), 0x88FE2C55);
            b.setTextColor(0xFFFF6B8A);
        } else {
            bg = new GradientDrawable();
            bg.setColor(0xFF1A2438);
            bg.setStroke(dp(1), 0xFF2B3B58);
            b.setTextColor(0xFFE2E8F0);
        }
        bg.setCornerRadius(dp(14));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), bg, null));
        b.setLayoutParams(match());
        return b;
    }

    private Spinner colorSpinner() {
        Spinner s = new Spinner(this);
        s.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, COLOR_NAMES));
        s.setBackground(round(0xFF1A2233, 0xFF2D3C56, 12));
        s.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) { updatePreview(); }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        return s;
    }

    private SeekBar sizeSeek() {
        SeekBar sb = new SeekBar(this);
        sb.setMax(22);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) { updatePreview(); }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        return sb;
    }

    private void setMessage(String s) {
        if (operationStatus != null) operationStatus.setText("提示：" + s);
    }
}
