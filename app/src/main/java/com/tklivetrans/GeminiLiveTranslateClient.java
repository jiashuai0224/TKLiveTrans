package com.tklivetrans;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

public final class GeminiLiveTranslateClient {
    private static final String TAG = "GeminiLiveTrans";
    private static final String WS_ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/"
                    + "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=";
    private static final long SESSION_REFRESH_INTERVAL_MS = 180_000L;

    public interface SubtitleListener {
        void onSubtitleUpdated(String originalText, String translatedText, boolean isFinal);
        void onStatusChanged(String status);
        void onError(String message);
    }

    private final Context context;
    private final OkHttpClient httpClient;
    private final String apiKey;
    private final String modelName;
    private final String targetLangCode;
    private final SubtitleListener listener;

    private volatile WebSocket webSocket;
    private final AtomicBoolean isSetupComplete = new AtomicBoolean(false);
    private final AtomicBoolean isRunning = new AtomicBoolean(false);
    private volatile long sessionStartMs = 0L;

    private final ScheduledExecutorService translationExecutor = Executors.newSingleThreadScheduledExecutor();
    private final AtomicLong translationRevision = new AtomicLong(0L);
    private ScheduledFuture<?> pendingTranslation;
    private String currentOriginal = "";
    private String interimOriginal = "";

    public GeminiLiveTranslateClient(Context context, String apiKey, String modelName, String targetLangCode, SubtitleListener listener) {
        this.context = context.getApplicationContext();
        this.apiKey = apiKey;
        this.modelName = (modelName == null || modelName.trim().isEmpty())
                ? "models/gemini-3.5-transcribe-live" : modelName.trim();
        this.targetLangCode = (targetLangCode == null || targetLangCode.trim().isEmpty())
                ? "zh-CN" : targetLangCode.trim();
        this.listener = listener;
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build();
    }

    public void start() {
        if (isRunning.compareAndSet(false, true)) {
            connectInternal();
        }
    }

    public void stop() {
        isRunning.set(false);
        isSetupComplete.set(false);
        WebSocket ws = this.webSocket;
        this.webSocket = null;
        if (ws != null) {
            ws.close(1000, "Client stopped");
        }
        if (pendingTranslation != null) pendingTranslation.cancel(false);
        translationExecutor.shutdownNow();
    }

    public void sendPcmChunk(byte[] pcmBytes, int length) {
        if (!isRunning.get() || !isSetupComplete.get()) return;
        if (sessionStartMs > 0 && (System.currentTimeMillis() - sessionStartMs) > SESSION_REFRESH_INTERVAL_MS) {
            reconnect();
            return;
        }
        WebSocket ws = this.webSocket;
        if (ws == null) return;
        try {
            String base64Audio = Base64.encodeToString(pcmBytes, 0, length, Base64.NO_WRAP);
            JSONObject audioObj = new JSONObject();
            audioObj.put("data", base64Audio);
            audioObj.put("mimeType", "audio/pcm;rate=16000");

            JSONObject realtimeInput = new JSONObject();
            realtimeInput.put("audio", audioObj);

            JSONObject root = new JSONObject();
            root.put("realtimeInput", realtimeInput);
            ws.send(root.toString());
        } catch (Exception e) {
            Log.e(TAG, "Failed to send audio chunk", e);
        }
    }

    private void reconnect() {
        isSetupComplete.set(false);
        WebSocket oldWs = this.webSocket;
        this.webSocket = null;
        if (oldWs != null) {
            oldWs.close(1000, "Session refresh");
        }
        if (isRunning.get()) {
            connectInternal();
        }
    }

    private void connectInternal() {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            listener.onError("请先在主界面填写 Gemini API Key");
            return;
        }
        listener.onStatusChanged("正在连接 " + modelName + "...");
        Request request = new Request.Builder()
                .url(WS_ENDPOINT + apiKey.trim())
                .build();

        this.webSocket = httpClient.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket ws, Response response) {
                sessionStartMs = System.currentTimeMillis();
                sendSetupMessage(ws);
            }

            @Override
            public void onMessage(WebSocket ws, String text) {
                handleServerMessage(text);
            }

            @Override
            public void onMessage(WebSocket ws, ByteString bytes) {
                handleServerMessage(bytes.utf8());
            }

            @Override
            public void onClosing(WebSocket ws, int code, String reason) {
                isSetupComplete.set(false);
            }

            @Override
            public void onFailure(WebSocket ws, Throwable t, Response response) {
                isSetupComplete.set(false);
                String msg = (t != null && t.getMessage() != null) ? t.getMessage() : "网络或代理异常";
                listener.onError("连接中断: " + msg);
                if (isRunning.get()) {
                    new Thread(() -> {
                        try {
                            Thread.sleep(2500);
                            if (isRunning.get()) connectInternal();
                        } catch (InterruptedException ignored) {}
                    }).start();
                }
            }
        });
    }

    private void sendSetupMessage(WebSocket ws) {
        try {
            JSONObject setup = new JSONObject();
            setup.put("model", modelName);
            JSONObject inputConfig = new JSONObject();
            inputConfig.put("mode", "VERBATIM");
            setup.put("inputAudioTranscription", inputConfig);

            // Use the dedicated low-latency transcription stream. Translation is handled
            // separately from rolling transcript snapshots so interim text can be revised.
            JSONObject generationConfig = new JSONObject();
            generationConfig.put("responseModalities", new JSONArray().put("TEXT"));
            setup.put("generationConfig", generationConfig);

            JSONObject root = new JSONObject();
            root.put("setup", setup);
            ws.send(root.toString());
        } catch (Exception e) {
            listener.onError("初始化请求失败: " + e.getMessage());
        }
    }

    private synchronized void handleServerMessage(String jsonText) {
        try {
            JSONObject root = new JSONObject(jsonText);
            if (root.has("setupComplete")) {
                isSetupComplete.set(true);
                listener.onStatusChanged("Gemini Live 实时听写已就绪，正在边说边识别");
                return;
            }
            if (root.has("goAway")) {
                reconnect();
                return;
            }
            JSONObject serverContent = root.optJSONObject("serverContent");
            if (serverContent == null) return;

            boolean changed = false;
            boolean finalizedChunk = false;
            JSONObject interimTrans = serverContent.optJSONObject("interimInputTranscription");
            if (interimTrans != null) {
                String interim = interimTrans.optString("text", "");
                if (!interim.isEmpty()) {
                    // Interim transcription is a rolling hypothesis: replace, never append.
                    interimOriginal = interim;
                    changed = true;
                }
            }

            JSONObject inputTrans = serverContent.optJSONObject("inputTranscription");
            if (inputTrans != null) {
                String chunk = inputTrans.optString("text", "");
                if (!chunk.isEmpty()) {
                    currentOriginal += chunk;
                    interimOriginal = "";
                    changed = true;
                    finalizedChunk = true;
                }
            }

            boolean turnComplete = serverContent.optBoolean("turnComplete", false);
            String snapshot = (currentOriginal + interimOriginal).trim();
            if (!snapshot.isEmpty()) {
                // Publish the recognized words immediately; do not wait for the network translator.
                if (changed) {
                    listener.onSubtitleUpdated(snapshot, "", false);
                }
                if (finalizedChunk || turnComplete) {
                    // Wait briefly for out-of-order transcription updates, then commit the utterance.
                    scheduleTranslation(snapshot, true, 900L);
                } else if (changed) {
                    scheduleTranslation(snapshot, false, 400L);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Error parsing server message", e);
        }
    }

    private synchronized void scheduleTranslation(String source, boolean isFinal, long delayMs) {
        if (source == null || source.trim().isEmpty() || !isRunning.get()) return;
        if (pendingTranslation != null) pendingTranslation.cancel(false);
        final long revision = translationRevision.incrementAndGet();
        final String snapshot = source.trim();
        pendingTranslation = translationExecutor.schedule(() -> {
            try {
                String translated = TranslationClient.translate(context, snapshot);
                if (isRunning.get() && translationRevision.get() == revision && !translated.isEmpty()) {
                    listener.onSubtitleUpdated(snapshot, translated, isFinal);
                    if (isFinal) {
                        synchronized (GeminiLiveTranslateClient.this) {
                            if ((currentOriginal + interimOriginal).trim().equals(snapshot)) {
                                currentOriginal = "";
                                interimOriginal = "";
                            }
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Incremental translation failed: " + e.getMessage());
                if (isRunning.get() && translationRevision.get() == revision) {
                    listener.onSubtitleUpdated(snapshot, "", isFinal);
                    listener.onError("临时翻译失败: " + e.getMessage());
                }
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }
}
