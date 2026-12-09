package com.tklivetrans;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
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

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicLong;

public final class AudioCaptureService extends Service {
    public static final String ACTION_START = "com.tklivetrans.AUDIO_START";
    public static final String ACTION_STOP = "com.tklivetrans.AUDIO_STOP";
    public static final String ACTION_ROOM_CHANGED = "com.tklivetrans.ROOM_CHANGED";
    public static final String EXTRA_ROOM_ACTIVE = "room_active";
    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_RESULT_DATA = "result_data";

    private static final String CHANNEL = "asr";
    private static final int NOTIF_ID = 4201;
    private static final int SAMPLE_RATE = 16000;
    private static final int CHUNK_BYTES_100MS = 3200;
    private static final int MAX_HISTORY_ITEMS = 80;

    private volatile boolean running;
    private MediaProjection projection;
    private Thread captureThread;
    private volatile GeminiLiveTranslateClient geminiClient;
    private final AtomicLong roomGeneration = new AtomicLong(0L);
    private volatile boolean roomActive = true;
    private volatile String activeApiKey;
    private volatile String activeModelId;
    private volatile String activeTargetLang;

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
        if (i != null && ACTION_ROOM_CHANGED.equals(i.getAction())) {
            handleRoomChanged(i.getBooleanExtra(EXTRA_ROOM_ACTIVE, true));
            return START_NOT_STICKY;
        }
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
        roomActive = true;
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

        clearTranscript();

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
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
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
                .getString("gemini_model", "models/gemini-3.5-transcribe-live");
        String targetLang = getSharedPreferences("translation", MODE_PRIVATE)
                .getString("target", "zh-CN");

        status("连接中", "正在连接 " + modelId, 0);

        activeApiKey = apiKey;
        activeModelId = modelId;
        activeTargetLang = targetLang;
        startGeminiClient();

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

            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                status("音频初始化失败", "AudioRecord 未初始化，无法读取直播声音", 0);
                return;
            }
            byte[] pcmBuf = new byte[CHUNK_BYTES_100MS];
            long lastDiagnosticUpdate = 0L;
            record.startRecording();
            if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                status("音频启动失败", "AudioRecord 未进入 RECORDSTATE_RECORDING", 0);
                return;
            }
            while (running) {
                int offset = 0;
                while (offset < CHUNK_BYTES_100MS && running) {
                    int n = record.read(pcmBuf, offset, CHUNK_BYTES_100MS - offset);
                    if (n < 0) {
                        status("音频读取失败", "AudioRecord.read 错误码：" + n, 0);
                        break;
                    }
                    if (n == 0) break;
                    offset += n;
                }
                if (offset <= 0) continue;

                double rms = calculateRmsPcm16(pcmBuf, offset);
                long rmsInt = Math.round(rms * 10000);

                // Keep the PCM stream continuous, including quiet speech and silence.
                // Gemini Live performs server-side voice activity detection; stopping
                // silence packets after a fixed count can prevent VAD from seeing speech
                // boundaries and can drop low-volume speakers entirely.
                boolean sessionReady = roomActive && geminiClient != null && geminiClient.isSetupComplete();
                if (roomActive && geminiClient != null) {
                    geminiClient.sendPcmChunk(pcmBuf, offset);
                }
                long now = System.currentTimeMillis();
                if (now - lastDiagnosticUpdate >= 1000L) {
                    String diagnostics = geminiClient == null ? "Gemini客户端未创建" : geminiClient.getDiagnostics();
                    status("音频采集中", "RMS=" + rmsInt + " · Gemini会话=" + (sessionReady ? "已就绪" : "未就绪/等待连接") + " · " + diagnostics, rmsInt);
                    lastDiagnosticUpdate = now;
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

    private void startGeminiClient() {
        if (!running || !roomActive || activeApiKey == null) return;
        final long generation = roomGeneration.get();
        GeminiLiveTranslateClient client = new GeminiLiveTranslateClient(
                this, activeApiKey, activeModelId, activeTargetLang,
                new GeminiLiveTranslateClient.SubtitleListener() {
                    @Override
                    public void onSubtitleUpdated(String originalText, String translatedText,
                                                  boolean isFinal, long segmentId) {
                        if (generation == roomGeneration.get() && roomActive) {
                            publishTranscript(originalText, translatedText, isFinal, generation, segmentId);
                        }
                    }

                    @Override
                    public void onStatusChanged(String msg) {
                        if (generation == roomGeneration.get() && roomActive) {
                            status("Gemini Live 运行中", msg, 0);
                        }
                    }

                    @Override
                    public void onError(String message) {
                        if (generation == roomGeneration.get() && roomActive) {
                            status("连接异常", message, 0);
                        }
                    }
                });
        geminiClient = client;
        client.start();
    }

    private synchronized void handleRoomChanged(boolean active) {
        roomGeneration.incrementAndGet();
        roomActive = active;
        clearTranscript();
        GeminiLiveTranslateClient old = geminiClient;
        geminiClient = null;
        if (old != null) old.stop();
        if (active && running && activeApiKey != null) {
            status("切换直播间", "已清空旧字幕，正在建立新直播间识别会话", 0);
            startGeminiClient();
        } else if (!active) {
            status("已离开直播间", "旧直播间识别已停止", 0);
        }
    }

    private synchronized void clearTranscript() {
        SharedPreferences prefs = getSharedPreferences("transcript", MODE_PRIVATE);
        prefs.edit()
                .putString("text", "")
                .putString("last_text", "")
                .putString("translated", "")
                .putString("last_translation", "")
                .putString("history_json", "[]")
                .putString("live_original", "")
                .putString("live_translation", "")
                // Keep the revision monotonic so the floating window always detects a clear.
                .putLong("revision", prefs.getLong("revision", 0L) + 1L)
                .apply();
    }

    private synchronized void publishTranscript(String originalText, String translatedText,
                                                boolean isFinal, long generation, long segmentId) {
        if (generation != roomGeneration.get() || !roomActive) return;
        SharedPreferences prefs = getSharedPreferences("transcript", MODE_PRIVATE);
        String safeOriginal = originalText == null ? "" : originalText.trim();
        String displayTranslation = translatedText == null ? "" : translatedText.trim();

        if (isFinal) {
            // A final callback means that ONE translation segment has completed.
            // It does not mean the live speech stream has ended. Never clear or
            // overwrite the current live row here: a newer interim phrase may
            // already be visible while this older translation finishes.
            if (safeOriginal.isEmpty()) {
                return;
            }

            JSONArray history;
            try {
                history = new JSONArray(prefs.getString("history_json", "[]"));
            } catch (Exception e) {
                history = new JSONArray();
            }

            // Stable segment IDs prevent repeated short phrases or out-of-order
            // translation callbacks from updating the wrong history row.
            boolean matched = false;
            long now = System.currentTimeMillis();
            if (segmentId > 0L) {
                for (int i = history.length() - 1; i >= 0; i--) {
                    JSONObject prior = history.optJSONObject(i);
                    if (prior == null || prior.optLong("segment_id", -1L) != segmentId) continue;
                    matched = true;
                    if (!displayTranslation.isEmpty()) {
                        try {
                            prior.put("translated", displayTranslation);
                            prior.put("updated", now);
                        } catch (org.json.JSONException e) {
                            android.util.Log.w("AudioCaptureService", "Failed to update subtitle translation", e);
                        }
                    }
                    break;
                }
                // A source callback creates the row. A translation callback only
                // updates it; it must never append a duplicate if the row was trimmed.
                if (!matched && displayTranslation.isEmpty()) {
                    JSONObject item = new JSONObject();
                    try {
                        item.put("segment_id", segmentId);
                        item.put("original", safeOriginal);
                        item.put("translated", "");
                        item.put("time", now);
                        history.put(item);
                    } catch (Exception ignored) {}
                }
            } else {
                // Compatibility path for callbacks from older recognizer versions.
                String sourceKey = normalizeTranscriptKey(safeOriginal);
                for (int i = history.length() - 1, checked = 0;
                     i >= 0 && checked < 80; i--, checked++) {
                    JSONObject prior = history.optJSONObject(i);
                    if (prior == null) continue;
                    if (sourceKey.equals(normalizeTranscriptKey(prior.optString("original", "")))
                            && normalizeTranscriptKey(prior.optString("translated", "")).isEmpty()) {
                        matched = true;
                        if (!displayTranslation.isEmpty()) {
                            try {
                                prior.put("translated", displayTranslation);
                                prior.put("updated", now);
                            } catch (org.json.JSONException e) {
                                android.util.Log.w("AudioCaptureService", "Failed to update subtitle translation", e);
                            }
                        }
                        break;
                    }
                }
                if (!matched) {
                    JSONObject item = new JSONObject();
                    try {
                        item.put("original", safeOriginal);
                        item.put("translated", displayTranslation);
                        item.put("time", now);
                        history.put(item);
                    } catch (Exception ignored) {}
                }
            }

            JSONArray trimmed = new JSONArray();
            int first = Math.max(0, history.length() - MAX_HISTORY_ITEMS);
            for (int i = first; i < history.length(); i++) {
                trimmed.put(history.opt(i));
            }
            prefs.edit()
                    .putString("history_json", trimmed.toString())
                    .putLong("revision", prefs.getLong("revision", 0L) + 1L)
                    .apply();
            return;
        }

        // Interim recognition updates only the live row. An empty snapshot means
        // the segment was committed; clear only the live row, never the history.
        if (safeOriginal.isEmpty()) {
            prefs.edit()
                    .putString("text", "")
                    .putString("last_text", "")
                    .putString("translated", "")
                    .putString("last_translation", "")
                    .putString("live_original", "")
                    .putString("live_translation", "")
                    .putLong("revision", prefs.getLong("revision", 0L) + 1L)
                    .apply();
            return;
        }
        String previousLiveOriginal = prefs.getString("live_original", "");
        String previousLiveTranslation = prefs.getString("live_translation", "");
        if (displayTranslation.isEmpty() && safeOriginal.equals(previousLiveOriginal)) {
            displayTranslation = previousLiveTranslation;
        }

        prefs.edit()
                .putString("text", safeOriginal)
                .putString("last_text", safeOriginal)
                .putString("translated", displayTranslation)
                .putString("last_translation", displayTranslation)
                .putString("live_original", safeOriginal)
                .putString("live_translation", displayTranslation)
                .putLong("revision", prefs.getLong("revision", 0L) + 1L)
                .apply();
    }

    private static String normalizeTranscriptKey(String value) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = Character.toLowerCase(value.charAt(i));
            if (Character.isLetterOrDigit(c)) out.append(c);
        }
        return out.toString();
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
        roomActive = false;
        roomGeneration.incrementAndGet();
        clearTranscript();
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
        activeApiKey = null;
        activeModelId = null;
        activeTargetLang = null;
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
