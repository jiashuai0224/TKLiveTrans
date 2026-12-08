package com.tklivetrans;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

public final class AudioCaptureService extends Service {
    public static final String ACTION_START = "com.tklivetrans.AUDIO_START";
    public static final String ACTION_STOP = "com.tklivetrans.AUDIO_STOP";
    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_RESULT_DATA = "result_data";

    private static final String CHANNEL = "asr";
    private static final int NOTIF_ID = 4201;
    private static final int SAMPLE_RATE = 16000;
    private static final int CHUNK_BYTES_100MS = 3200;
    private static final double SILENCE_RMS_THRESHOLD = 0.008;
    private static final int MAX_SILENT_CHUNKS = 12;

    private volatile boolean running;
    private MediaProjection projection;
    private Thread captureThread;
    private volatile GeminiLiveTranslateClient geminiClient;

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "实时语音同传", NotificationManager.IMPORTANCE_LOW));
        }
    }

    @Override
    public int onStartCommand(Intent i, int flags, int id) {
        if (i == null || ACTION_STOP.equals(i.getAction())) {
            stopCapture("已停止语音采集");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(i.getAction())) {
            int code = i.getIntExtra(EXTRA_RESULT_CODE, 0);
            Intent data = i.getParcelableExtra(EXTRA_RESULT_DATA);
            startCapture(code, data);
        }
        return START_NOT_STICKY;
    }

    private synchronized void startCapture(int code, Intent data) {
        stopCapture("重启采集");
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            status("系统版本过低", "内录需要 Android 10 及以上", 0);
            return;
        }
        if (data == null) {
            status("缺少录屏权限", "请重新点击开始并授权", 0);
            return;
        }
        startForeground(NOTIF_ID, notification("正在启动 Gemini Live 实时同传..."),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);

        getSharedPreferences("transcript", MODE_PRIVATE).edit()
                .putString("text", "")
                .putString("last_text", "")
                .putString("translated", "")
                .putString("last_translation", "")
                .apply();

        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            status("初始化失败", "无法获取 MediaProjectionManager", 0);
            return;
        }
        projection = mpm.getMediaProjection(code, data);
        if (projection == null) {
            status("授权失败", "MediaProjection 创建失败", 0);
            return;
        }
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                stopCapture("系统已停止音频投射");
                stopSelf();
            }
        }, new Handler(Looper.getMainLooper()));

        AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build();

        running = true;
        captureThread = new Thread(() -> prepareAndCapture(cfg), "TKLiveTrans-Gemini-Capture");
        captureThread.start();
    }

    private void prepareAndCapture(AudioPlaybackCaptureConfiguration cfg) {
        String apiKey;
        try {
            apiKey = ApiKeyStore.load(this);
        } catch (Exception e) {
            status("API Key 读取失败", e.getMessage(), 0);
            return;
        }
        if (apiKey == null || apiKey.trim().isEmpty()) {
            status("未配置 API Key", "请在主界面填写 Gemini API Key 并保存", 0);
            return;
        }

        String modelId = getSharedPreferences("translation", MODE_PRIVATE)
                .getString("gemini_model", "models/gemini-4-live-translate");
        String targetLang = getSharedPreferences("translation", MODE_PRIVATE)
                .getString("target", "zh-CN");

        status("连接中", "正在连接 " + modelId, 0);

        geminiClient = new GeminiLiveTranslateClient(apiKey, modelId, targetLang, new GeminiLiveTranslateClient.SubtitleListener() {
            @Override
            public void onSubtitleUpdated(String originalText, String translatedText, boolean isFinal) {
                publishTranscript(originalText, translatedText);
            }

            @Override
            public void onStatusChanged(String msg) {
                status("Gemini Live 运行中", msg, 0);
            }

            @Override
            public void onError(String message) {
                status("连接异常", message, 0);
            }
        });
        geminiClient.start();

        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf > 0 ? minBuf * 4 : 16384, 16384);

        AudioRecord record = null;
        try {
            record = new AudioRecord.Builder()
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build())
                    .setBufferSizeInBytes(bufSize)
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build();

            byte[] pcmBuf = new byte[CHUNK_BYTES_100MS];
            int silentChunks = 0;

            record.startRecording();
            while (running) {
                int offset = 0;
                while (offset < CHUNK_BYTES_100MS && running) {
                    int n = record.read(pcmBuf, offset, CHUNK_BYTES_100MS - offset);
                    if (n <= 0) break;
                    offset += n;
                }
                if (offset <= 0) continue;

                double rms = calculateRmsPcm16(pcmBuf, offset);
                long rmsInt = Math.round(rms * 10000);

                if (rms >= SILENCE_RMS_THRESHOLD) {
                    silentChunks = 0;
                    if (geminiClient != null) geminiClient.sendPcmChunk(pcmBuf, offset);
                    status("正在实时同传", modelId, rmsInt);
                } else {
                    silentChunks++;
                    if (silentChunks <= MAX_SILENT_CHUNKS && geminiClient != null) {
                        geminiClient.sendPcmChunk(pcmBuf, offset);
                    }
                }
            }
        } catch (Throwable t) {
            status("音频采集异常", t.getMessage(), 0);
        } finally {
            if (record != null) {
                try { record.stop(); } catch (Exception ignored) {}
                try { record.release(); } catch (Exception ignored) {}
            }
            if (geminiClient != null) {
                geminiClient.stop();
                geminiClient = null;
            }
        }
    }

    private void publishTranscript(String originalText, String translatedText) {
        getSharedPreferences("transcript", MODE_PRIVATE).edit()
                .putString("text", originalText)
                .putString("last_text", originalText)
                .putString("translated", translatedText)
                .putString("last_translation", translatedText)
                .apply();
    }

    private static double calculateRmsPcm16(byte[] pcm, int len) {
        long sumSq = 0;
        int samples = len / 2;
        for (int i = 0; i < samples; i++) {
            short s = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
            sumSq += (long) s * s;
        }
        return Math.sqrt((double) sumSq / Math.max(1, samples)) / 32768.0;
    }

    private synchronized void stopCapture(String message) {
        running = false;
        if (geminiClient != null) {
            geminiClient.stop();
            geminiClient = null;
        }
        if (captureThread != null) {
            captureThread.interrupt();
            captureThread = null;
        }
        if (projection != null) {
            try { projection.stop(); } catch (Exception ignored) {}
            projection = null;
        }
        status("已停止", message, 0);
    }

    private void status(String title, String detail, long rms) {
        getSharedPreferences("audio", MODE_PRIVATE).edit()
                .putString("status", title)
                .putString("detail", detail == null ? "" : detail)
                .putLong("rms", rms)
                .apply();
    }

    private Notification notification(String text) {
        return new Notification.Builder(this, CHANNEL)
                .setContentTitle("TKLiveTrans 实时同传")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setOngoing(true)
                .build();
    }

    @Override
    public void onDestroy() {
        stopCapture("服务已销毁");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }
}
