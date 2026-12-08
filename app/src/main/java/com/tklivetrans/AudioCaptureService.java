package com.tklivetrans;

import android.app.*;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.*;
import android.media.projection.*;
import android.os.*;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class AudioCaptureService extends Service {
    public static final String ACTION_START="com.tklivetrans.AUDIO_START", ACTION_STOP="com.tklivetrans.AUDIO_STOP";
    public static final String EXTRA_RESULT_CODE="result_code", EXTRA_RESULT_DATA="result_data";
    private static final String CHANNEL="asr";
    private static final int SAMPLE_RATE=16000;
    private static final int WINDOW_SAMPLES=80000; // 5 seconds
    private static final int HOP_SAMPLES=48000;    // new window every 3 seconds, 2 seconds overlap
    private volatile boolean running;
    private volatile AudioRecord recorder;
    private volatile MediaProjection projection;
    private volatile Thread captureThread;
    private volatile ThreadPoolExecutor translator;
    private volatile ThreadPoolExecutor recognitionExecutor;
    private volatile WhisperOfflineRecognizer localRecognizer;
    private volatile String previousWindowText="";

    @Override public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "TKLiveTrans 本地识别", NotificationManager.IMPORTANCE_LOW));
        }
    }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        if (i == null) return START_NOT_STICKY;
        if (ACTION_STOP.equals(i.getAction())) {
            stopCapture("已停止");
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
        if (running) {
            status("识别已在运行", "无需重复启动。", 0);
            return;
        }
        if (captureThread != null && captureThread.isAlive()) {
            status("正在结束上一次识别", "请稍等片刻，再重新开启本地实时识别。", 0);
            return;
        }
        if (Build.VERSION.SDK_INT < 29) {
            status("不支持", "需要 Android 10 或更高版本", 0);
            stopSelf();
            return;
        }
        try {
            getSharedPreferences("transcript", MODE_PRIVATE).edit()
                    .putString("text", "").putString("last_text", "")
                    .putString("translated", "").putString("last_translation", "").apply();
            startForeground(4300, notification("正在准备 Whisper 多语言识别"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            projection = ((MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE)).getMediaProjection(code, data);
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() {
                    if (running) {
                        stopCapture("系统音频捕获已停止");
                        stopSelf();
                    }
                }
            }, new Handler(Looper.getMainLooper()));

            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME).build();

            translator = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(1), r -> new Thread(r, "TKLiveTrans-Translate"));
            running = true;
            captureThread = new Thread(() -> prepareAndCapture(cfg), "TKLiveTrans-Whisper-Capture");
            captureThread.start();
        } catch (Throwable e) {
            status("启动失败", e.getClass().getSimpleName() + ": " + e.getMessage(), 0);
            stopCapture(null);
            stopSelf();
        }
    }

    private void prepareAndCapture(AudioPlaybackCaptureConfiguration cfg) {
        try {
            WhisperModelManager.ModelFiles files = WhisperModelManager.ensureInstalled(this,
                    message -> status("多语言模型准备中", message, 0));
            if (!running) return;
            localRecognizer = new WhisperOfflineRecognizer(files);
            recognitionExecutor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(1), r -> new Thread(r, "TKLiveTrans-Whisper-ASR"));
            AudioFormat format = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build();
            int min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufferBytes = Math.max(min > 0 ? min * 4 : 16384, 16384);
            recorder = new AudioRecord.Builder().setAudioFormat(format)
                    .setBufferSizeInBytes(bufferBytes).setAudioPlaybackCaptureConfig(cfg).build();
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED)
                throw new IllegalStateException("AudioRecord 初始化失败");
            recorder.startRecording();
            status("多语言本地识别运行中",
                    "引擎：Whisper Tiny multilingual；自动识别语种；约每 3 秒提交一次音频窗口；语音不上传识别服务器。", 0);
            captureLoop();
        } catch (Throwable e) {
            if (running) status("本地识别启动失败", e.getClass().getSimpleName() + ": " + e.getMessage(), 0);
            stopCapture(null);
            stopSelf();
        } finally {
            ThreadPoolExecutor worker = recognitionExecutor;
            recognitionExecutor = null;
            if (worker != null) {
                worker.shutdown();
                try {
                    if (!worker.awaitTermination(20, TimeUnit.SECONDS)) worker.shutdownNow();
                } catch (InterruptedException e) {
                    worker.shutdownNow();
                    Thread.currentThread().interrupt();
                }
            }
            WhisperOfflineRecognizer oldRecognizer = localRecognizer;
            localRecognizer = null;
            try { if (oldRecognizer != null) oldRecognizer.close(); } catch (Throwable ignored) {}

            AudioRecord oldRecorder = recorder;
            recorder = null;
            try {
                if (oldRecorder != null) {
                    try { oldRecorder.stop(); } catch (Throwable ignored) {}
                    oldRecorder.release();
                }
            } catch (Throwable ignored) {}
            captureThread = null;
            if (!running) {
                try { stopForeground(true); } catch (Throwable ignored) {}
            }
        }
    }

    private void captureLoop() {
        short[] pcm = new short[1600]; // 100 ms at 16 kHz
        short[] window = new short[WINDOW_SAMPLES];
        int filled = 0;
        while (running && recorder != null) {
            int n = recorder.read(pcm, 0, pcm.length);
            if (n < 0) {
                if (running) status("音频读取失败", "AudioRecord.read=" + n, 0);
                break;
            }
            if (n == 0) continue;
            int offset = 0;
            while (offset < n) {
                int count = Math.min(n - offset, WINDOW_SAMPLES - filled);
                System.arraycopy(pcm, offset, window, filled, count);
                filled += count;
                offset += count;
                if (filled == WINDOW_SAMPLES) {
                    enqueueRecognition(Arrays.copyOf(window, WINDOW_SAMPLES));
                    System.arraycopy(window, HOP_SAMPLES, window, 0, WINDOW_SAMPLES - HOP_SAMPLES);
                    filled = WINDOW_SAMPLES - HOP_SAMPLES;
                }
            }
        }
        if (running) {
            stopCapture("音频读取结束");
            stopSelf();
        }
    }

    private void enqueueRecognition(short[] audioWindow) {
        ThreadPoolExecutor worker = recognitionExecutor;
        if (worker == null || worker.isShutdown()) return;
        // Keep one pending window at most. If inference is slower than live audio,
        // discard stale pending audio rather than accumulating subtitle delay.
        worker.getQueue().clear();
        worker.purge();
        try { worker.execute(() -> recognizeAndTranslate(audioWindow)); }
        catch (java.util.concurrent.RejectedExecutionException ignored) { }
    }

    private void recognizeAndTranslate(short[] audioWindow) {
        WhisperOfflineRecognizer recognizer = localRecognizer;
        if (!running || recognizer == null) return;
        try {
            String raw = recognizer.recognize(audioWindow);
            String text = removeLeadingOverlap(previousWindowText, raw);
            if (text.isEmpty()) return;
            previousWindowText = raw;
            getSharedPreferences("transcript", MODE_PRIVATE).edit()
                    .putString("text", text).putString("last_text", text)
                    .putString("translated", "").putString("last_translation", "").apply();
            enqueueLatestTranslation(text);
        } catch (Throwable e) {
            status("本地识别异常", e.getClass().getSimpleName() + ": " + e.getMessage(), 0);
        }
    }

    private static String removeLeadingOverlap(String previous, String current) {
        if (current == null) return "";
        String next = current.trim();
        if (next.isEmpty() || previous == null || previous.isEmpty()) return next;
        int max = Math.min(previous.length(), next.length());
        for (int length = max; length >= 3; length--) {
            String suffix = previous.substring(previous.length() - length).trim();
            if (suffix.length() < 3) continue;
            if (next.regionMatches(true, 0, suffix, 0, suffix.length())) {
                return next.substring(suffix.length()).trim();
            }
        }
        return next;
    }

    private void enqueueLatestTranslation(String text) {
        ThreadPoolExecutor worker = translator;
        if (worker == null || worker.isShutdown()) return;
        worker.getQueue().clear();
        worker.purge();
        try { worker.execute(() -> translateAndPublish(text)); }
        catch (java.util.concurrent.RejectedExecutionException ignored) { }
    }

    private void translateAndPublish(String text) {
        try {
            String translated = TranslationClient.translate(this, text);
            if (!text.equals(getSharedPreferences("transcript", MODE_PRIVATE).getString("last_text", ""))) return;
            getSharedPreferences("transcript", MODE_PRIVATE).edit()
                    .putString("translated", translated).putString("last_translation", translated).apply();
            status("识别并翻译成功", "最新中文字幕已更新", 0);
        } catch (Exception e) {
            status("识别成功，翻译失败", e.getClass().getSimpleName() + ": " + e.getMessage(), 0);
        }
    }

    private synchronized void stopCapture(String message) {
        running = false;
        AudioRecord activeRecorder = recorder;
        if (activeRecorder != null) {
            try { activeRecorder.stop(); } catch (Throwable ignored) {}
        }
        ThreadPoolExecutor asr = recognitionExecutor;
        if (asr != null) asr.shutdownNow();
        if (translator != null) { translator.shutdownNow(); translator = null; }
        MediaProjection oldProjection = projection;
        projection = null;
        try { if (oldProjection != null) oldProjection.stop(); } catch (Throwable ignored) {}
        if (message != null) status(message, "", 0);
        try { stopForeground(true); } catch (Throwable ignored) {}
    }

    private void status(String title, String detail, long rms) {
        getSharedPreferences("audio", MODE_PRIVATE).edit()
                .putString("status", title).putString("detail", detail).putLong("rms", rms).apply();
        android.util.Log.i("TKLiveTrans-ASR", title + " / " + detail);
    }

    private Notification notification(String text) {
        if (Build.VERSION.SDK_INT >= 26)
            return new Notification.Builder(this, CHANNEL).setContentTitle("TKLiveTrans")
                    .setContentText(text).setSmallIcon(android.R.drawable.ic_btn_speak_now).setOngoing(true).build();
        return new Notification.Builder(this).setContentTitle("TKLiveTrans").setContentText(text)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now).setOngoing(true).build();
    }

    @Override public void onDestroy() { stopCapture(null); super.onDestroy(); }
    @Override public android.os.IBinder onBind(Intent i) { return null; }
}
