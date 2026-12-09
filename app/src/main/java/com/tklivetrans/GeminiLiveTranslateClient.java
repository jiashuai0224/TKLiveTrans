package com.tklivetrans;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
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
        void onSubtitleUpdated(String originalText, String translatedText, boolean isFinal, long segmentId);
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
    private final AtomicBoolean reconnectScheduled = new AtomicBoolean(false);
    private volatile long sessionStartMs = 0L;
    private final AtomicLong audioChunksSent = new AtomicLong(0L);
    private final AtomicLong audioSendRejected = new AtomicLong(0L);
    private final AtomicLong serverMessagesReceived = new AtomicLong(0L);
    private final AtomicLong transcriptionEventsReceived = new AtomicLong(0L);
    private volatile String lastServerEvent = "尚未收到服务器消息";

    // The live transcription model filters non-host audio; do not add a second
    // network classifier request before each translation segment.
    private final ExecutorService translationExecutor = Executors.newFixedThreadPool(3);
    private final ScheduledExecutorService segmentScheduler = Executors.newSingleThreadScheduledExecutor();
    private final LinkedHashMap<Long, PendingSegment> pendingSegments = new LinkedHashMap<>();
    private ScheduledFuture<?> pendingFinalFlush;
    private ScheduledFuture<?> pendingInterimTranslation;
    private long finalFlushRevision = 0L;
    private long interimRevision = 0L;
    private boolean draftTranslationInFlight = false;
    private long nextSegmentId = 1L;

    private String currentOriginal = "";
    private String interimOriginal = "";
    // Confirmed final transcript already committed; used to trim rolling interim display.
    private String finalCommittedPrefix = "";
    private String lastFinalTranscriptionSnapshot = "";

    private static final class PendingSegment {
        final long id;
        final String text;
        PendingSegment(long id, String text) {
            this.id = id;
            this.text = text;
        }
    }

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
        cancelPendingFinalFlush();
        cancelPendingInterimTranslation();
        pendingSegments.clear();
        translationExecutor.shutdownNow();
        segmentScheduler.shutdownNow();
    }

    public boolean isSetupComplete() {
        return isRunning.get() && isSetupComplete.get();
    }

    public String getDiagnostics() {
        return "发送音频包=" + audioChunksSent.get()
                + " · 发送失败=" + audioSendRejected.get()
                + " · 服务器消息=" + serverMessagesReceived.get()
                + " · 转写事件=" + transcriptionEventsReceived.get()
                + " · 最近事件=" + lastServerEvent;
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
        cancelPendingInterimTranslation();
        currentOriginal = "";
        interimOriginal = "";
        finalCommittedPrefix = "";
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
                if (ws == GeminiLiveTranslateClient.this.webSocket) handleServerMessage(text);
            }

            @Override
            public void onMessage(WebSocket ws, ByteString bytes) {
                if (ws == GeminiLiveTranslateClient.this.webSocket) handleServerMessage(bytes.utf8());
            }

            @Override
            public void onClosing(WebSocket ws, int code, String reason) {
                isSetupComplete.set(false);
                listener.onError("Gemini WebSocket 正在关闭：" + code + " · " + reason);
                // Wait for onClosed before reconnecting; onClosed is the single
                // recovery point for server-initiated graceful session termination.
            }

            @Override
            public void onClosed(WebSocket ws, int code, String reason) {
                isSetupComplete.set(false);
                if (isRunning.get()) {
                    listener.onError("Gemini WebSocket 已关闭：" + code + " · " + reason);
                    scheduleReconnect(ws, "server closed websocket");
                }
            }

            @Override
            public void onFailure(WebSocket ws, Throwable t, Response response) {
                isSetupComplete.set(false);
                String msg = (t != null && t.getMessage() != null) ? t.getMessage() : "网络或代理异常";
                if (response != null) msg += " · HTTP " + response.code();
                listener.onError("连接中断: " + msg);
                scheduleReconnect(ws, "websocket failure");
            }
        });
    }

    /**
     * Recover a session when Gemini closes the socket without sending goAway.
     * Ignore callbacks from sockets that have already been replaced by a newer session.
     */
    private void scheduleReconnect(WebSocket source, String reason) {
        if (!isRunning.get() || source != webSocket) return;
        if (!reconnectScheduled.compareAndSet(false, true)) return;
        try {
            segmentScheduler.schedule(() -> {
                reconnectScheduled.set(false);
                synchronized (GeminiLiveTranslateClient.this) {
                    if (!isRunning.get() || source != webSocket) return;
                    Log.w(TAG, "Reconnecting after " + reason);
                    reconnect();
                }
            }, 1500L, TimeUnit.MILLISECONDS);
        } catch (RuntimeException rejected) {
            reconnectScheduled.set(false);
            Log.w(TAG, "Unable to schedule websocket reconnect", rejected);
        }
    }

    private void sendSetupMessage(WebSocket ws) {
        try {
            JSONObject setup = new JSONObject();
            setup.put("model", modelName);
            JSONObject speakerInstruction = new JSONObject();
            speakerInstruction.put("parts", new JSONArray().put(new JSONObject().put("text",
                    "You are a foreground live-host speech transcription engine. Transcribe only natural spoken words from the live host. Ignore background music, instrumental audio, sung vocals, song lyrics, jingles, sound effects, and other non-host audio. Do not invent words when no host speech is audible. Preserve the host's actual spoken wording.")));
            setup.put("systemInstruction", speakerInstruction);

            JSONObject inputConfig = new JSONObject();
            inputConfig.put("mode", "VERBATIM");
            setup.put("inputAudioTranscription", inputConfig);

            // Use the dedicated low-latency transcription stream. Translation is handled
            // separately from rolling transcript snapshots so interim text can be revised.
            JSONObject generationConfig = new JSONObject();
            generationConfig.put("responseModalities", new JSONArray().put("TEXT"));
            setup.put("generationConfig", generationConfig);

            // End a speech turn after a shorter natural pause so confirmed transcript
            // chunks arrive sooner instead of waiting for a long silence.
            JSONObject activityDetection = new JSONObject();
            activityDetection.put("disabled", false);
            activityDetection.put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH");
            activityDetection.put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH");
            activityDetection.put("prefixPaddingMs", 40);
            activityDetection.put("silenceDurationMs", 500);
            JSONObject realtimeInputConfig = new JSONObject();
            realtimeInputConfig.put("automaticActivityDetection", activityDetection);
            setup.put("realtimeInputConfig", realtimeInputConfig);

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
                    // Interim hypotheses are display-only: never save, segment, or translate.
                    String visible = stripCommittedPrefix(interim);
                    interimOriginal = visible == null ? interim : visible;
                    scheduleInterimTranslation(interimOriginal);
                }
            }

            JSONObject inputTrans = serverContent.optJSONObject("inputTranscription");
            if (inputTrans != null) {
                String chunk = inputTrans.optString("text", "").trim();
                if (!chunk.isEmpty()) {
                    transcriptionEventsReceived.incrementAndGet();
                    cancelPendingFinalFlush();
                    // Only confirmed final transcription can enter the translation queue.
                    String remaining = extractNewFinalSnapshot(chunk);
                    if (!remaining.isEmpty()) {
                        currentOriginal = appendText(currentOriginal, remaining);
                        finalCommittedPrefix = appendText(finalCommittedPrefix, remaining);
                        interimOriginal = stripCommittedPrefix(interimOriginal);
                        scheduleInterimTranslation(interimOriginal);
                    }
                    // Translate complete clauses/long segments immediately. Keep only a
                    // short confirmed tail so adjacent final updates can be combined.
                    enqueueCompletedSegments(false);
                    scheduleFinalFlush();
                }
            }

            boolean turnComplete = serverContent.optBoolean("turnComplete", false);
            if (turnComplete) {
                cancelPendingFinalFlush();
                interimOriginal = "";
                cancelPendingInterimTranslation();
                enqueueCompletedSegments(true);
                finalCommittedPrefix = "";
                lastFinalTranscriptionSnapshot = "";
            }

            publishLiveSnapshot();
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
        if (previous.isEmpty()) {
            lastFinalTranscriptionSnapshot = current;
            return current;
        }

        String prevNorm = normalizeForMatch(previous);
        String currNorm = normalizeForMatch(current);
        if (prevNorm.isEmpty() || currNorm.isEmpty()) {
            lastFinalTranscriptionSnapshot = current;
            return current;
        }
        // Ignore duplicate or regressive rolling snapshots without moving the baseline backward.
        if (currNorm.equals(prevNorm) || prevNorm.startsWith(currNorm)) return "";

        int common = 0;
        while (common < prevNorm.length() && common < currNorm.length()
                && prevNorm.charAt(common) == currNorm.charAt(common)) common++;
        int threshold = Math.max(8, Math.round(prevNorm.length() * 0.65f));
        if (common < threshold) {
            // No meaningful overlap: Gemini supplied a new delta rather than a cumulative snapshot.
            lastFinalTranscriptionSnapshot = current;
            return current;
        }
        lastFinalTranscriptionSnapshot = current;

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
        cancelPendingFinalFlush();
        // Never promote an unconfirmed interim hypothesis during reconnect.
        interimOriginal = "";
        cancelPendingInterimTranslation();
        if (!currentOriginal.isEmpty()) enqueueCompletedSegments(true);
    }

    /** Remove the already translated prefix from later cumulative/final snapshots. */
    private String stripCommittedPrefix(String snapshot) {
        if (finalCommittedPrefix == null || finalCommittedPrefix.isEmpty()) return snapshot;
        String prefix = normalizeForMatch(finalCommittedPrefix);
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

    /**
     * Prefer punctuation and clause boundaries. For long uninterrupted speech,
     * split at a nearby word boundary instead of waiting for silence.
     */
    private int findInterimBoundary(String text) {
        for (int i = 0; i < text.length(); i++) {
            if ("。！？!?；;，,.".indexOf(text.charAt(i)) >= 0) return i + 1;
        }
        if (text.length() < 24) return -1;

        int limit = Math.min(34, text.length());
        String[] clauses = {" and ", " but ", " because ", " so ", " which ", " when ", " while ", " that "};
        int clauseBoundary = -1;
        for (String clause : clauses) {
            int position = text.lastIndexOf(clause, limit);
            if (position >= 14 && position > clauseBoundary) clauseBoundary = position;
        }
        if (clauseBoundary > 0) return clauseBoundary;

        int space = text.lastIndexOf(' ', limit);
        if (space >= 14) return space;
        return safeBoundary(text, Math.min(28, text.length()));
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
            buffer = buffer.substring(cut).trim();
            currentOriginal = buffer;
            if (!segment.isEmpty()) enqueueTranslation(segment);
        }
        currentOriginal = buffer;
        if (flushRemainder && !currentOriginal.isEmpty()) {
            String remainder = currentOriginal;
            currentOriginal = "";
            enqueueTranslation(remainder);
        }
    }

    private int findSegmentBoundary(String text, boolean flushRemainder) {
        for (int i = 0; i < text.length(); i++) {
            if ("。！？!?；;，,.".indexOf(text.charAt(i)) >= 0) return i + 1;
        }
        // Keep confirmed chunks short enough for responsive translation, including
        // languages such as Chinese that do not use spaces between words.
        if (text.length() >= 26) {
            int split = Math.min(24, text.length());
            int space = text.lastIndexOf(' ', split);
            if (space >= 14) return space;
            return safeBoundary(text, split);
        }
        return flushRemainder ? text.length() : -1;
    }

    private int safeBoundary(String text, int boundary) {
        int safe = Math.max(1, Math.min(boundary, text.length()));
        if (safe < text.length()
                && Character.isHighSurrogate(text.charAt(safe - 1))
                && Character.isLowSurrogate(text.charAt(safe))) {
            safe--;
        }
        return safe;
    }

    private synchronized void enqueueTranslation(String source) {
        if (source == null || source.trim().isEmpty() || !isRunning.get()) return;
        final String segment = source.trim();
        // Do not deduplicate by transcript text: a host may legitimately repeat a phrase.
        // Rolling/cumulative Gemini snapshots are already filtered in extractNewFinalSnapshot();
        // each accepted segment receives its own stable ID so repeated speech remains visible.
        PendingSegment pending = new PendingSegment(nextSegmentId++, segment);
        pendingSegments.put(pending.id, pending);
        // Save source immediately; translation fills this stable history row asynchronously.
        listener.onSubtitleUpdated(pending.text, "", true, pending.id);
        pendingSegments.remove(pending.id);
        publishLiveSnapshot();
        try {
            translationExecutor.execute(() -> translateSegment(pending));
        } catch (RuntimeException rejected) {
            Log.w(TAG, "Unable to queue translation", rejected);
            listener.onError("翻译队列暂不可用");
        }
    }

    private void translateSegment(PendingSegment pending) {
        try {
            String translated = TranslationClient.translate(context, pending.text);
            if (isRunning.get() && translated != null && !translated.trim().isEmpty()) {
                listener.onSubtitleUpdated(pending.text, translated.trim(), true, pending.id);
            }
        } catch (Exception e) {
            Log.w(TAG, "Segment translation failed: " + e.getMessage());
            if (isRunning.get()) listener.onError("分段翻译失败: " + e.getMessage());
        }
    }

    /**
     * Flush only confirmed final text after a short quiet window. Interim hypotheses
     * never trigger translation, even when the recognizer pauses.
     */
    private synchronized void scheduleFinalFlush() {
        cancelPendingFinalFlush();
        final long revision = finalFlushRevision;
        pendingFinalFlush = segmentScheduler.schedule(() -> {
            synchronized (GeminiLiveTranslateClient.this) {
                if (!isRunning.get() || revision != finalFlushRevision) return;
                pendingFinalFlush = null;
                if (currentOriginal == null || currentOriginal.trim().isEmpty()) return;
                enqueueCompletedSegments(true);
                publishLiveSnapshot();
            }
        }, 450L, TimeUnit.MILLISECONDS);
    }

    private synchronized void cancelPendingFinalFlush() {
        finalFlushRevision++;
        if (pendingFinalFlush != null) {
            pendingFinalFlush.cancel(false);
            pendingFinalFlush = null;
        }
    }

    /** Translate a debounced interim snapshot for live preview without committing it to history. */
    private synchronized void scheduleInterimTranslation(String source) {
        interimRevision++;
        final long revision = interimRevision;
        if (pendingInterimTranslation != null) {
            pendingInterimTranslation.cancel(false);
            pendingInterimTranslation = null;
        }
        // Include the confirmed-but-not-yet-cut tail as well as the latest interim hypothesis.
        final String snapshot = appendText(currentOriginal, source).trim();
        if (!isRunning.get() || snapshot.length() < 2) return;

        pendingInterimTranslation = segmentScheduler.schedule(() -> {
            synchronized (GeminiLiveTranslateClient.this) {
                if (!isRunning.get() || revision != interimRevision) return;
                pendingInterimTranslation = null;
                // Never build a backlog of obsolete draft requests. The in-flight request
                // will schedule the newest snapshot when it finishes.
                if (draftTranslationInFlight) return;
                draftTranslationInFlight = true;
            }

            try {
                translationExecutor.execute(() -> {
                    String translated = null;
                    try {
                        translated = TranslationClient.translate(context, snapshot);
                    } catch (Exception e) {
                        Log.d(TAG, "Interim translation preview failed: " + e.getMessage());
                    }

                    synchronized (GeminiLiveTranslateClient.this) {
                        draftTranslationInFlight = false;
                        if (translated != null && !translated.trim().isEmpty()
                                && isRunning.get()
                                && revision == interimRevision
                                && snapshot.equals(appendText(currentOriginal, interimOriginal))) {
                            // isFinal=false updates only the live row; final text is saved
                            // separately under its stable segment ID.
                            listener.onSubtitleUpdated(snapshot, translated.trim(), false, 0L);
                        } else if (isRunning.get()
                                && interimOriginal != null
                                && !interimOriginal.trim().isEmpty()) {
                            scheduleInterimTranslation(interimOriginal);
                        }
                    }
                });
            } catch (RuntimeException rejected) {
                synchronized (GeminiLiveTranslateClient.this) {
                    draftTranslationInFlight = false;
                }
                Log.w(TAG, "Unable to queue interim translation preview", rejected);
            }
        }, 700L, TimeUnit.MILLISECONDS);
    }

    private synchronized void cancelPendingInterimTranslation() {
        interimRevision++;
        if (pendingInterimTranslation != null) {
            pendingInterimTranslation.cancel(false);
            pendingInterimTranslation = null;
        }
    }

    private synchronized String buildLiveTranscript() {
        StringBuilder live = new StringBuilder();
        for (PendingSegment pending : pendingSegments.values()) {
            if (live.length() > 0) live.append(' ');
            live.append(pending.text);
        }
        if (currentOriginal != null && !currentOriginal.trim().isEmpty()) {
            if (live.length() > 0) live.append(' ');
            live.append(currentOriginal.trim());
        }
        if (interimOriginal != null && !interimOriginal.trim().isEmpty()) {
            if (live.length() > 0) live.append(' ');
            live.append(interimOriginal.trim());
        }
        return live.toString().trim();
    }

    private static String appendText(String first, String second) {
        String left = first == null ? "" : first.trim();
        String right = second == null ? "" : second.trim();
        if (left.isEmpty()) return right;
        if (right.isEmpty()) return left;
        return left + " " + right;
    }

    private void publishLiveSnapshot() {
        if (isRunning.get()) listener.onSubtitleUpdated(buildLiveTranscript(), "", false, 0L);
    }
}
