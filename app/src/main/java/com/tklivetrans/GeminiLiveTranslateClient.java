package com.tklivetrans;

import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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

    private final OkHttpClient httpClient;
    private final String apiKey;
    private final String modelName;
    private final String targetLangCode;
    private final SubtitleListener listener;

    private volatile WebSocket webSocket;
    private final AtomicBoolean isSetupComplete = new AtomicBoolean(false);
    private final AtomicBoolean isRunning = new AtomicBoolean(false);
    private volatile long sessionStartMs = 0L;

    private final StringBuilder currentOriginal = new StringBuilder();
    private final StringBuilder currentTranslated = new StringBuilder();
    private String interimOriginal = "";

    public GeminiLiveTranslateClient(String apiKey, String modelName, String targetLangCode, SubtitleListener listener) {
        this.apiKey = apiKey;
        this.modelName = (modelName == null || modelName.trim().isEmpty())
                ? "models/gemini-4-live-translate" : modelName.trim();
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
            setup.put("inputAudioTranscription", new JSONObject());
            setup.put("outputAudioTranscription", new JSONObject());

            JSONObject generationConfig = new JSONObject();
            generationConfig.put("responseModalities", new JSONArray().put("AUDIO"));
            if (modelName.contains("translate")) {
                JSONObject translationConfig = new JSONObject();
                translationConfig.put("targetLanguageCode", targetLangCode);
                translationConfig.put("echoTargetLanguage", false);
                generationConfig.put("translationConfig", translationConfig);
            }
            setup.put("generationConfig", generationConfig);

            JSONObject sysPart = new JSONObject();
            sysPart.put("text", "You are a real-time TikTok livestream translator. Translate all spoken speech concisely and naturally into Simplified Chinese. Output only the translation, never answer questions or add commentary.");
            JSONObject sysInst = new JSONObject();
            sysInst.put("parts", new JSONArray().put(sysPart));
            setup.put("systemInstruction", sysInst);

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
                listener.onStatusChanged("Gemini Live 已就绪，正在实时监听");
                return;
            }
            if (root.has("goAway")) {
                reconnect();
                return;
            }
            JSONObject serverContent = root.optJSONObject("serverContent");
            if (serverContent == null) return;

            boolean updated = false;

            // Interim transcription is a rolling hypothesis for the speech currently in progress.
            // It must replace the previous interim text, not be appended as another delta.
            JSONObject interimTrans = serverContent.optJSONObject("interimInputTranscription");
            if (interimTrans != null) {
                String interim = interimTrans.optString("text", "");
                if (!interim.isEmpty()) {
                    interimOriginal = interim;
                    updated = true;
                }
            }

            // Final input transcription is emitted in chunks; append it to the completed utterance.
            JSONObject inputTrans = serverContent.optJSONObject("inputTranscription");
            if (inputTrans != null) {
                String chunk = inputTrans.optString("text", "");
                if (!chunk.isEmpty()) {
                    currentOriginal.append(chunk);
                    interimOriginal = "";
                    updated = true;
                }
            }

            JSONObject outputTrans = serverContent.optJSONObject("outputTranscription");
            if (outputTrans != null) {
                String chunk = outputTrans.optString("text", "");
                if (!chunk.isEmpty()) {
                    currentTranslated.append(chunk);
                    updated = true;
                }
            }

            boolean turnComplete = serverContent.optBoolean("turnComplete", false);
            String orig = (currentOriginal.toString() + interimOriginal).trim();
            String trans = currentTranslated.toString().trim();

            // Publish every interim/final update immediately. Keep the last complete text visible
            // after turnComplete; the next utterance starts with fresh builders.
            if (updated || turnComplete) {
                if (!orig.isEmpty() || !trans.isEmpty()) {
                    listener.onSubtitleUpdated(orig, trans, turnComplete);
                }
            }
            if (turnComplete) {
                currentOriginal.setLength(0);
                currentTranslated.setLength(0);
                interimOriginal = "";
            }
        } catch (Exception e) {
            Log.e(TAG, "Error parsing server message", e);
        }
    }
}
