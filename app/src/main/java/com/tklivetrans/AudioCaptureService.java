package com.tklivetrans;

import android.app.*;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.*;
import android.media.projection.*;
import android.os.*;
import java.io.File;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class AudioCaptureService extends Service {
    public static final String ACTION_START="com.tklivetrans.AUDIO_START", ACTION_STOP="com.tklivetrans.AUDIO_STOP";
    public static final String EXTRA_RESULT_CODE="result_code", EXTRA_RESULT_DATA="result_data";
    private static final String CHANNEL="asr";
    private volatile boolean running;
    private AudioRecord recorder;
    private MediaProjection projection;
    private Thread captureThread;
    private ThreadPoolExecutor translator;
    private SherpaStreamingRecognizer localRecognizer;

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
        if (running) return;
        if (Build.VERSION.SDK_INT < 29) {
            status("不支持", "需要 Android 10 或更高版本", 0);
            stopSelf();
            return;
        }
        try {
            getSharedPreferences("transcript", MODE_PRIVATE).edit()
                    .putString("text", "").putString("last_text", "")
                    .putString("translated", "").putString("last_translation", "").apply();
            startForeground(4300, notification("正在准备本地语音识别"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            projection = ((MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE)).getMediaProjection(code, data);
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() {
                    stopCapture("系统音频捕获已停止");
                    stopSelf();
                }
            }, new Handler(Looper.getMainLooper()));

            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME).build();

            translator = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(1), r -> new Thread(r, "TKLiveTrans-Translate"));
            running = true;
            captureThread = new Thread(() -> prepareAndCapture(cfg), "TKLiveTrans-Local-ASR");
            captureThread.start();
        } catch (Throwable e) {
            status("启动失败", e.getClass().getSimpleName() + ": " + e.getMessage(), 0);
            stopCapture(null);
            stopSelf();
        }
    }

    private void prepareAndCapture(AudioPlaybackCaptureConfiguration cfg) {
        try {
            String modelKey = getSharedPreferences("recognition", MODE_PRIVATE).getString("model", "zh_en");
            SherpaModelManager.ModelFiles files = SherpaModelManager.ensureInstalled(this, modelKey,
                    message -> status("本地模型准备中", message, 0));
            if (!running) return;
            localRecognizer = new SherpaStreamingRecognizer(files);

            AudioFormat format = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(16000)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build();
            int min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufferBytes = Math.max(min > 0 ? min * 4 : 16384, 16384);
            recorder = new AudioRecord.Builder().setAudioFormat(format)
                    .setBufferSizeInBytes(bufferBytes).setAudioPlaybackCaptureConfig(cfg).build();
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED)
                throw new IllegalStateException("AudioRecord 初始化失败");
            recorder.startRecording();
            String language = "ko".equals(modelKey) ? "韩语" : "中英双语";
            status("本地流式识别运行中", "引擎：Sherpa-ONNX；模型：" + language + "；音频不上传识别服务器。", 0);
            captureLoop();
        } catch (Throwable e) {
            if (running) status("本地识别启动失败", e.getClass().getSimpleName() + ": " + e.getMessage(), 0);
            stopCapture(null);
            stopSelf();
        }
    }

    private void captureLoop() {
        short[] pcm = new short[1600]; // 100 ms at 16 kHz
        String lastShown = "";
        while (running && recorder != null) {
            int n = recorder.read(pcm, 0, pcm.length);
            if (n < 0) {
                status("音频读取失败", "AudioRecord.read=" + n, 0);
                break;
            }
            if (n == 0) continue;
            try {
                SherpaStreamingRecognizer.Update update = localRecognizer.accept(pcm, n);
                String text = update.text == null ? "" : update.text.trim();
                if (!text.isEmpty() && !text.equals(lastShown)) {
                    lastShown = text;
                    getSharedPreferences("transcript", MODE_PRIVATE).edit()
                            .putString("text", text).putString("last_text", text)
                            .putString("translated", "").putString("last_translation", "").apply();
                    if (update.isFinal) {
                        try { translator.execute(() -> translateAndPublish(text)); }
                        catch (java.util.concurrent.RejectedExecutionException ignored) { }
                    }
                } else if (update.isFinal && !text.isEmpty()) {
                    try { translator.execute(() -> translateAndPublish(text)); }
                    catch (java.util.concurrent.RejectedExecutionException ignored) { }
                }
                if (update.isFinal) lastShown = "";
            } catch (Throwable e) {
                status("本地识别异常", e.getClass().getSimpleName() + ": " + e.getMessage(), 0);
                break;
            }
        }
        if (running) {
            stopCapture("音频读取结束");
            stopSelf();
        }
    }

    private void translateAndPublish(String text) {
        try {
            String translated = TranslationClient.translate(this, text);
            // Only the newest utterance may publish a translation.
            if (!text.equals(getSharedPreferences("transcript", MODE_PRIVATE).getString("last_text", ""))) return;
            getSharedPreferences("transcript", MODE_PRIVATE).edit()
                    .putString("translated", translated).putString("last_translation", translated).apply();
            status("识别并翻译成功", "中文翻译已更新", 0);
        } catch (Exception e) {
            status("识别成功，翻译失败", e.getClass().getSimpleName() + ": " + e.getMessage(), 0);
        }
    }

    private synchronized void stopCapture(String message) {
        running = false;
        try { if (recorder != null) { recorder.stop(); recorder.release(); } } catch (Throwable ignored) {}
        recorder = null;
        try { if (localRecognizer != null) localRecognizer.close(); } catch (Throwable ignored) {}
        localRecognizer = null;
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