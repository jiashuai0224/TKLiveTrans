package com.tklivetrans;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.text.DateFormat;
import java.util.Date;

public final class MainActivity extends Activity {
    private static final int REQUEST_MEDIA_PROJECTION = 4201;
    private static final int REQUEST_RECORD_AUDIO = 4202;
    private TextView status;
    private TextView audioStatus;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(28, 28, 28, 28);

        TextView title = new TextView(this);
        title.setText("TKLiveTrans · Audio Test 0.2");
        title.setTextSize(23);
        root.addView(title);

        TextView desc = new TextView(this);
        desc.setText("第二阶段：TikTok 直播音频采集测试\n目标版本：TikTok 48.0.4\n此版本只测试系统播放音频捕获，不进行录音保存、语音识别或翻译。\n\n使用方法：先打开 TikTok 直播，再返回这里授权并开始测试，然后切回直播间。");
        desc.setTextSize(15);
        desc.setPadding(0, 20, 0, 18);
        root.addView(desc);

        Button start = new Button(this);
        start.setText("授权并开始音频测试");
        start.setOnClickListener(v -> beginPermissionFlow());
        root.addView(start);

        Button stop = new Button(this);
        stop.setText("停止音频测试");
        stop.setOnClickListener(v -> {
            Intent i = new Intent(this, AudioCaptureService.class);
            i.setAction(AudioCaptureService.ACTION_STOP);
            startService(i);
            audioStatus.setText("音频状态：正在请求停止");
        });
        root.addView(stop);

        audioStatus = new TextView(this);
        audioStatus.setTextSize(16);
        audioStatus.setPadding(0, 14, 0, 14);
        root.addView(audioStatus);

        status = new TextView(this);
        status.setTextSize(14);
        root.addView(status);

        Button refresh = new Button(this);
        refresh.setText("刷新状态");
        refresh.setOnClickListener(v -> updateStatus());
        root.addView(refresh);

        setContentView(root);
        updateStatus();
    }

    private void beginPermissionFlow() {
        if (Build.VERSION.SDK_INT < 29) {
            audioStatus.setText("音频状态：当前 Android 版本不支持系统播放音频捕获（需要 Android 10 及以上）");
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_RECORD_AUDIO);
            return;
        }
        requestProjectionConsent();
    }

    private void requestProjectionConsent() {
        MediaProjectionManager manager = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_MEDIA_PROJECTION);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQUEST_RECORD_AUDIO) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
                requestProjectionConsent();
            } else {
                audioStatus.setText("音频状态：未获得录音权限，无法进行播放音频捕获测试");
            }
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_MEDIA_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                Intent service = new Intent(this, AudioCaptureService.class);
                service.setAction(AudioCaptureService.ACTION_START);
                service.putExtra(AudioCaptureService.EXTRA_RESULT_CODE, resultCode);
                service.putExtra(AudioCaptureService.EXTRA_RESULT_DATA, data);
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(service);
                else startService(service);
                audioStatus.setText("音频状态：已授权，正在启动采集测试");
            } else {
                audioStatus.setText("音频状态：你取消了系统捕获授权");
            }
        }
    }

    @Override protected void onResume() {
        super.onResume();
        updateStatus();
    }

    private void updateStatus() {
        if (status == null) return;
        var p = getSharedPreferences("status", MODE_PRIVATE);
        String type = p.getString("type", "尚未收到事件");
        String owner = p.getString("owner", "-");
        String method = p.getString("method", "-");
        long time = p.getLong("time", 0L);
        String when = time == 0L ? "-" : DateFormat.getDateTimeInstance().format(new Date(time));
        status.setText("直播间最近事件：" + type + "\n类：" + owner + "\n方法：" + method + "\n时间：" + when);

        var a = getSharedPreferences("audio", MODE_PRIVATE);
        String audio = a.getString("status", "尚未开始");
        String detail = a.getString("detail", "");
        long rms = a.getLong("rms", 0L);
        audioStatus.setText("音频状态：" + audio + (detail.isEmpty() ? "" : "\n" + detail)
                + (a.contains("rms") ? "\n音量检测值：" + rms : ""));
    }
}
