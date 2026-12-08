package com.tklivetrans;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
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
    private final AtomicLong audioChunksSent = new AtomicLong(0L);
    private final AtomicLong audioSendRejected = new AtomicLong(0L);
    private final AtomicLong serverMessagesReceived = new AtomicLong(0L);
    private final AtomicLong transcriptionEventsReceived = new AtomicLong(0L);
    private volatile String lastServerEvent = "尚未收到服务器消息";
    private volatile String lastTranscription = "";

    private final ScheduledExecutorService translationExecutor = Executors.newSingleThreadScheduledExecutor();
    private final AtomicLong translationRevision = new AtomicLong(0L);
    private ScheduledFuture<?> pendingTranslation;
    private String currentOriginal = "";
    private String interimOriginal = "";
    // Text already translated from cumulative interim snapshots; strip it from later updates.
    private String interimCommittedPrefix = "";
    // Last cumulative final-transcription snapshot within the current Gemini turn.
    private String lastFinalTranscriptionSnapshot = "";
    private final Set<String> translatedSegmentKeys = new LinkedHashSet<>();
    private final List<String> recentSegments = new ArrayList<>();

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

    public boolean isSetupComplete() {
        return isRunning.get() && isSetupComplete.get();
    }

    public String getDiagnostics() {
        return "发送音频包=" + audioChunksSent.get()
                + " · 发送失败=" + audioSendRejected.get()
                + " · 服务器消息=" + serverMessagesReceived.get()
                + " · 转写事件=" + transcriptionEventsReceived.get()
                + " · 最近事件=" + lastServerEvent
                + (lastTranscription.isEmpty() ? "" : " · 最近转写=" + lastTranscription);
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
            if (ws.send(root.toString())) {
                audioChunksSent.incrementAndGet();
            } else {
                audioSendRejected.incrementAndGet();
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to send audio chunk", e);
        }
    }

    private synchronized void reconnect() {
        isSetupComplete.set(false);
        // Preserve recognized text that has not yet reached the translation queue.
        flushBufferedSpeech();
        currentOriginal = "";
        interimOriginal = "";
        interimCommittedPrefix = "";
        lastFinalTranscriptionSnapshot = "";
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
                listener.onError("Gemini WebSocket 正在关闭：" + code + " · " + reason);
            }

            @Override
            public void onClosed(WebSocket ws, int code, String reason) {
                isSetupComplete.set(false);
                if (isRunning.get()) listener.onError("Gemini WebSocket 已关闭：" + code + " · " + reason);
            }

            @Override
            public void onFailure(WebSocket ws, Throwable t, Response response) {
                isSetupComplete.set(false);
                String msg = (t != null && t.getMessage() != null) ? t.getMessage() : "网络或代理异常";
                if (response != null) msg += " · HTTP " + response.code();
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
            serverMessagesReceived.incrementAndGet();
            if (root.has("setupComplete")) lastServerEvent = "setupComplete";
            else if (root.has("serverContent")) lastServerEvent = "serverContent";
            else if (root.has("error")) lastServerEvent = "error";
            else if (root.has("goAway")) lastServerEvent = "goAway";
            else lastServerEvent = root.keys().hasNext() ? root.keys().next() : "空消息";
            JSONObject protocolError = root.optJSONObject("error");
            if (protocolError != null) {
                String errorMessage = protocolError.optString("message", protocolError.toString());
                int errorCode = protocolError.optInt("code", -1);
                isSetupComplete.set(false);
                listener.onError("Gemini API 返回错误 " + errorCode + "：" + errorMessage);
                return;
            }
            if (root.has("setupComplete")) {
                isSetupComplete.set(true);
                listener.onStatusChanged("Gemini Live 实时听写已就绪，正在按语义分段翻译");
                return;
            }
            if (root.has("goAway")) {
                reconnect();
                return;
            }
            JSONObject serverContent = root.optJSONObject("serverContent");
            if (serverContent == null) return;

            JSONObject interimTrans = serverContent.optJSONObject("interimInputTranscription");
            if (interimTrans != null) {
                String interim = interimTrans.optString("text", "").trim();
                if (!interim.isEmpty()) {
                    transcriptionEventsReceived.incrementAndGet();
                    lastTranscription = interim.length() > 64 ? interim.substring(0, 64) : interim;
                }
                if (!interim.isEmpty()) {
                    // Interim transcription is usually a growing snapshot, not a final event.
                    // Commit bounded phrases while the speaker is still talking.
                    String remaining = stripCommittedPrefix(interim);
                    if (remaining == null) {
                        interimCommittedPrefix = "";
                        remaining = interim;
                    }
                    interimOriginal = remaining;
                    // Split completed phrases first, then publish the remaining live
                    // buffer once at the end of this server event. Publishing the raw
                    // cumulative snapshot here caused brief duplicate/flash rows.
                    enqueueInterimSegments();
                }
            }

            JSONObject inputTrans = serverContent.optJSONObject("inputTranscription");
            if (inputTrans != null) {
                String chunk = inputTrans.optString("text", "").trim();
                if (!chunk.isEmpty()) {
                    transcriptionEventsReceived.incrementAndGet();
                    lastTranscription = chunk.length() > 64 ? chunk.substring(0, 64) : chunk;
                }
                if (!chunk.isEmpty()) {
                    String remaining = extractNewFinalSnapshot(chunk);

                    // inputTranscription is Gemini's completed transcription event.
                    // Do not leave short utterances in currentOriginal waiting for
                    // punctuation/64 characters: many speakers finish with a short
                    // sentence and the stream may not emit turnComplete for it.
                    if (!remaining.isEmpty()) {
                        currentOriginal = (currentOriginal + " " + remaining).trim();
                    }
                    interimOriginal = "";
                    enqueueCompletedSegments(true);
                    interimCommittedPrefix = "";
                }
            }

            boolean turnComplete = serverContent.optBoolean("turnComplete", false);
            if (turnComplete) {
                if (!interimOriginal.trim().isEmpty()) {
                    currentOriginal = (currentOriginal + " " + interimOriginal).trim();
                    interimOriginal = "";
                }
                enqueueCompletedSegments(true);
                interimCommittedPrefix = "";
                lastFinalTranscriptionSnapshot = "";
            }

            String live = (currentOriginal + " " + interimOriginal).trim();
            // Publish even an empty snapshot so the UI can retire the live row after
            // a segment is committed; its finalized copy is stored in history.
            listener.onSubtitleUpdated(live, "", false);
        } catch (Exception e) {
            Log.e(TAG, "Error parsing server message", e);
        }
    }


    /**
     * Gemini may emit progressively longer inputTranscription snapshots in one turn.
     * Ignore repeats/regressions and enqueue only the newly added suffix.
     */
    private String extractNewFinalSnapshot(String snapshot) {
        String current = snapshot == null ? "" : snapshot.trim();
        if (current.isEmpty()) return "";
        String previous = lastFinalTranscriptionSnapshot == null ? "" : lastFinalTranscriptionSnapshot.trim();
        lastFinalTranscriptionSnapshot = current;
        if (previous.isEmpty()) return current;

        String prevNorm = normalizeForMatch(previous);
        String currNorm = normalizeForMatch(current);
        if (prevNorm.isEmpty() || currNorm.isEmpty()) return current;
        if (currNorm.equals(prevNorm) || prevNorm.startsWith(currNorm)) return "";

        int common = 0;
        while (common < prevNorm.length() && common < currNorm.length()
                && prevNorm.charAt(common) == currNorm.charAt(common)) common++;
        int threshold = Math.max(8, Math.round(prevNorm.length() * 0.65f));
        if (common < threshold) return current;

        int consumed = 0;
        int normalizedCount = 0;
        while (consumed < current.length() && normalizedCount < common) {
            char c = Character.toLowerCase(current.charAt(consumed));
            if (Character.isLetterOrDigit(c)) normalizedCount++;
            consumed++;
        }
        return current.substring(consumed).trim();
    }

    /** Flush buffered recognized text before timed refresh or goAway reconnect. */
    private void flushBufferedSpeech() {
        String pending = ((currentOriginal == null ? "" : currentOriginal) + " "
                + (interimOriginal == null ? "" : interimOriginal)).trim();
        currentOriginal = pending;
        interimOriginal = "";
        if (!currentOriginal.isEmpty()) enqueueCompletedSegments(true);
    }

    /** Remove the already translated prefix from later cumulative/final snapshots. */
    private String stripCommittedPrefix(String snapshot) {
        if (interimCommittedPrefix == null || interimCommittedPrefix.isEmpty()) return snapshot;
        String prefix = normalizeForMatch(interimCommittedPrefix);
        String candidate = normalizeForMatch(snapshot);
        if (prefix.isEmpty() || candidate.isEmpty()) return snapshot;
        int common = 0;
        while (common < prefix.length() && common < candidate.length()
                && prefix.charAt(common) == candidate.charAt(common)) common++;
        int required = Math.max(6, Math.round(prefix.length() * 0.60f));
        if (common < required) {
            // A final transcription may be a delta rather than a cumulative snapshot.
            // If it does not contain the committed prefix, keep it intact; dropping it
            // here silently loses the segment and therefore prevents its translation.
            return snapshot;
        }
        int consumed = 0;
        int normalizedCount = 0;
        while (consumed < snapshot.length() && normalizedCount < common) {
            char c = Character.toLowerCase(snapshot.charAt(consumed));
            if (Character.isLetterOrDigit(c)) normalizedCount++;
            consumed++;
        }
        return snapshot.substring(consumed).trim();
    }

    private String normalizeForMatch(String value) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = Character.toLowerCase(value.charAt(i));
            if (Character.isLetterOrDigit(c)) out.append(c);
        }
        return out.toString();
    }

    private void enqueueInterimSegments() {
        String buffer = interimOriginal == null ? "" : interimOriginal.trim();
        while (!buffer.isEmpty()) {
            int cut = findInterimBoundary(buffer);
            if (cut <= 0) break;
            String segment = buffer.substring(0, cut).trim();
            if (segment.isEmpty()) break;
            enqueueTranslation(segment);
            interimCommittedPrefix = (interimCommittedPrefix + " " + segment).trim();
            buffer = buffer.substring(cut).trim();
        }
        interimOriginal = buffer;
    }

    /** Commit on punctuation, or split long uninterrupted speech at a bounded phrase length. */
    private int findInterimBoundary(String text) {
        for (int i = 0; i < text.length(); i++) {
            if ("。！？!?；;，,.".indexOf(text.charAt(i)) >= 0) return i + 1;
        }
        if (text.length() < 36) return -1;
        int limit = Math.min(48, text.length());
        int space = text.lastIndexOf(' ', limit);
        if (space >= 24) return space;
        return 36;
    }

    private boolean endsAtNaturalPause(String text) {
        if (text == null || text.isEmpty()) return false;
        char c = text.charAt(text.length() - 1);
        return "，。！？；,.!?;:：".indexOf(c) >= 0;
    }

    private void enqueueCompletedSegments(boolean flushRemainder) {
        String buffer = currentOriginal.trim();
        if (buffer.isEmpty() && flushRemainder) {
            buffer = interimOriginal.trim();
            interimOriginal = "";
        }
        while (!buffer.isEmpty()) {
            int cut = findSegmentBoundary(buffer, flushRemainder);
            if (cut <= 0) break;
            String segment = buffer.substring(0, cut).trim();
            if (!segment.isEmpty()) enqueueTranslation(segment);
            buffer = buffer.substring(cut).trim();
            flushRemainder = flushRemainder;
        }
        currentOriginal = buffer;
        if (flushRemainder && !currentOriginal.isEmpty()) {
            enqueueTranslation(currentOriginal);
            currentOriginal = "";
        }
    }

    private int findSegmentBoundary(String text, boolean flushRemainder) {
        int punctuation = -1;
        for (int i = 0; i < text.length(); i++) {
            if ("。！？!?；;，,.".indexOf(text.charAt(i)) >= 0) {
                punctuation = i + 1;
                break;
            }
        }
        if (punctuation > 0) return punctuation;
        if (text.length() >= 64) {
            int split = Math.min(72, text.length());
            int space = text.lastIndexOf(' ', split);
            if (space >= 32) return space;
            return split;
        }
        return flushRemainder ? text.length() : -1;
    }

    private synchronized void enqueueTranslation(String source) {
        if (source == null || source.trim().isEmpty() || !isRunning.get()) return;
        final String segment = source.trim();
        final String key = normalizeForMatch(segment);
        if (key.isEmpty() || translatedSegmentKeys.contains(key)) return;
        // Keep a bounded set for the current Live session so punctuation/case changes
        // cannot cause the same recognized phrase to be translated twice.
        translatedSegmentKeys.add(key);
        StringBuilder contextBuilder = new StringBuilder();
        int contextStart = Math.max(0, recentSegments.size() - 6);
        for (int i = contextStart; i < recentSegments.size(); i++) {
            if (contextBuilder.length() > 0) contextBuilder.append(" / ");
            contextBuilder.append(recentSegments.get(i));
        }
        final String recentContext = contextBuilder.toString();
        recentSegments.add(segment);
        while (recentSegments.size() > 8) recentSegments.remove(0);
        while (translatedSegmentKeys.size() > 160) {
            String first = translatedSegmentKeys.iterator().next();
            translatedSegmentKeys.remove(first);
        }
        translationRevision.incrementAndGet();
        translationExecutor.execute(() -> {
            try {
                boolean lyric = false;
                try {
                    lyric = TranslationClient.isLikelySongLyric(apiKey, segment, recentContext);
                } catch (Exception filterError) {
                    // Fail open: never suppress speech because the optional classifier failed.
                    Log.w(TAG, "Lyric filter unavailable; keep segment: " + filterError.getMessage());
                }
                if (!isRunning.get()) return;
                if (lyric) {
                    // The segment has already been removed from the live buffer before
                    // this asynchronous classifier runs. Never clear the live row here:
                    // it may now contain newer host speech.
                    Log.i(TAG, "Filtered likely background-song lyric segment");
                    return;
                }
                // Save source text before the translation request; the later callback
                // updates this same history row with the translated text.
                listener.onSubtitleUpdated(segment, "", true);
                String translated = TranslationClient.translate(context, segment);
                if (isRunning.get() && !translated.isEmpty()) {
                    listener.onSubtitleUpdated(segment, translated, true);
                } else if (isRunning.get()) {
                    listener.onSubtitleUpdated(segment, "", true);
                }
            } catch (Exception e) {
                synchronized (GeminiLiveTranslateClient.this) {
                    translatedSegmentKeys.remove(key);
                }
                Log.w(TAG, "Segment translation failed: " + e.getMessage());
                // Preserve recognized source text in history even if translation fails.
                if (isRunning.get()) {
                    listener.onSubtitleUpdated(segment, "", true);
                    listener.onError("分段翻译失败: " + e.getMessage());
                }
            }
        });
    }

    private synchronized void scheduleInterimTranslation(String source) {
        if (source == null || source.trim().isEmpty() || !isRunning.get()) return;
        if (pendingTranslation != null) pendingTranslation.cancel(false);
        final String snapshot = source.trim();
        final long revision = translationRevision.incrementAndGet();
        pendingTranslation = translationExecutor.schedule(() -> {
            try {
                String translated = TranslationClient.translate(context, snapshot);
                if (isRunning.get() && translationRevision.get() == revision && !translated.isEmpty()) {
                    listener.onSubtitleUpdated(snapshot, translated, false);
                }
            } catch (Exception e) {
                Log.w(TAG, "Interim translation failed: " + e.getMessage());
            }
        }, 700L, TimeUnit.MILLISECONDS);
    }
}
