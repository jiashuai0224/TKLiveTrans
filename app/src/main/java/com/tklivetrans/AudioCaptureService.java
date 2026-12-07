package com.tklivetrans;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.IBinder;

public final class AudioCaptureService extends Service {
    public static final String ACTION_START = "com.tklivetrans.AUDIO_START";
    public static final String ACTION_STOP = "com.tklivetrans.AUDIO_STOP";
    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_RESULT_DATA = "result_data";
    private static final String CHANNEL_ID = "audio_test";
    private static final int NOTIFICATION_ID = 4202;

    private volatile boolean running;
    private Thread captureThread;
    private AudioRecord audioRecord;
    private MediaProjection projection;

    @Override public void onCreate() {
        super.onCreate();
        createNotificationChannel();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        if (ACTION_STOP.equals(intent.getAction())) {
            stopCapture("已停止");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(intent.getAction())) {
            int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
            Intent data = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            startCapture(resultCode, data);
        }
        return START_NOT_STICKY;
    }

    private void startCapture(int resultCode, Intent data) {
        if (Build.VERSION.SDK_INT < 29) {
            updateStatus("不支持", "需要 Android 10 或更高版本", 0L, false);
            stopSelf();
            return;
        }
        if (running) stopCapture("重新启动测试");
        try {
            Notification notification = buildNotification("正在测试 TikTok 播放音频捕获");
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }

            MediaProjectionManager manager = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            projection = manager.getMediaProjection(resultCode, data);
            if (projection == null) throw new IllegalStateException("系统没有返回 MediaProjection");

            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() {
                    stopCapture("系统屏幕捕获授权已结束");
                    stopSelf();
                }
            }, null);

            AudioPlaybackCaptureConfiguration config =
                    new AudioPlaybackCaptureConfiguration.Builder(projection)
                            .addMatchingUsage(android.media.AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(android.media.AudioAttributes.USAGE_GAME)
                            .build();

            AudioFormat format = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(16000)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build();

            int minBuffer = AudioRecord.getMinBufferSize(16000,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuffer <= 0) minBuffer = 8192;
            int bufferSize = Math.max(minBuffer * 2, 8192);

            audioRecord = new AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferSize)
                    .setAudioPlaybackCaptureConfig(config)
                    .build();

            if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IllegalStateException("AudioRecord 初始化失败");
            }

            running = true;
            audioRecord.startRecording();
            updateStatus("采集中", "请切回 TikTok 直播播放主播声音；本测试只计算音量，不保存音频。", 0L, true);
            captureThread = new Thread(() -> readAudio(bufferSize), "TKLiveTrans-AudioCapture");
            captureThread.start();
        } catch (SecurityException e) {
            updateStatus("系统拒绝捕获", "TikTok 或系统不允许播放音频捕获：" + e.getMessage(), 0L, false);
            stopCapture(null);
            stopSelf();
        } catch (Throwable t) {
            updateStatus("启动失败", t.getClass().getSimpleName() + ": " + t.getMessage(), 0L, false);
            stopCapture(null);
            stopSelf();
        }
    }

    private void readAudio(int bufferSize) {
        short[] buffer = new short[Math.max(1024, bufferSize / 2)];
        while (running && audioRecord != null) {
            int count;
            try {
                count = audioRecord.read(buffer, 0, buffer.length);
            } catch (Throwable t) {
                updateStatus("读取失败", t.getClass().getSimpleName() + ": " + t.getMessage(), 0L, true);
                break;
            }
            if (count > 0) {
                double sum = 0;
                for (int i = 0; i < count; i++) {
                    double sample = buffer[i];
                    sum += sample * sample;
                }
                long rms = Math.round(Math.sqrt(sum / count));
                updateStatus("采集中", rms > 80 ? "检测到播放音频信号" : "暂未检测到明显音频；请确认 TikTok 正在播放且未静音", rms, true);
            } else if (count < 0) {
                updateStatus("读取错误", "AudioRecord.read 返回：" + count, 0L, true);
                break;
            }
        }
        if (running) stopCapture("音频读取已结束");
    }

    private synchronized void stopCapture(String finalStatus) {
        running = false;
        try { if (audioRecord != null) { audioRecord.stop(); audioRecord.release(); } } catch (Throwable ignored) {}
        audioRecord = null;
        try { if (projection != null) projection.stop(); } catch (Throwable ignored) {}
        projection = null;
        if (finalStatus != null) updateStatus(finalStatus, "", 0L, false);
        try { stopForeground(true); } catch (Throwable ignored) {}
    }

    private void updateStatus(String state, String detail, long rms, boolean active) {
        getSharedPreferences("audio", MODE_PRIVATE).edit()
                .putString("status", state)
                .putString("detail", detail == null ? "" : detail)
                .putLong("rms", rms)
                .putBoolean("active", active)
                .apply();
        android.util.Log.i("TKLiveTrans-Audio", state + " / " + detail + " / rms=" + rms);
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "音频采集测试", NotificationManager.IMPORTANCE_LOW);
            NotificationManager manager = getSystemService(NotificationManager.class);
            manager.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification(String text) {
        if (Build.VERSION.SDK_INT >= 26) {
            return new Notification.Builder(this, CHANNEL_ID)
                    .setContentTitle("TKLiveTrans 音频测试")
                    .setContentText(text)
                    .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                    .setOngoing(true)
                    .build();
        }
        return new Notification.Builder(this)
                .setContentTitle("TKLiveTrans 音频测试")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setOngoing(true)
                .build();
    }

    @Override public void onDestroy() {
        stopCapture(null);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
