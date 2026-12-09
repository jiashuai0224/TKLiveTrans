package com.tklivetrans;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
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
    private volatile long sessionStartMs = 0L;
    private final AtomicLong audioChunksSent = new AtomicLong(0L);
    private final AtomicLong audioSendRejected = new AtomicLong(0L);
    private final AtomicLong serverMessagesReceived = new AtomicLong(0L);
    private final AtomicLong transcriptionEventsReceived = new AtomicLong(0L);
    private volatile String lastServerEvent = "尚未收到服务器消息";

    // Keep classification and translation off the WebSocket callback thread.
    // Classification is ordered; translations can run concurrently after approval.
    private final ExecutorService lyricFilterExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService translationExecutor = Executors.newFixedThreadPool(2);
    private final ScheduledExecutorService segmentScheduler = Executors.newSingleThreadScheduledExecutor();
    private final LinkedHashMap<Long, PendingSegment> pendingSegments = new LinkedHashMap<>();
    private ScheduledFuture<?> pendingInterimFlush;
    private long interimFlushRevision = 0L;
    private long nextSegmentId = 1L;

    private String currentOriginal = "";
    private String interimOriginal = "";
    // Prefixes already committed from cumulative interim snapshots.
    private String interimCommittedPrefix = "";
    private String lastFinalTranscriptionSnapshot = "";
    private final Set<String> translatedSegmentKeys = new LinkedHashSet<>();
    private final List<String> recentSegments = new ArrayList<>();

    private static final class PendingSegment {
        final long id;
        final String text;
        final String recentContext;

        PendingSegment(long id, String text, String recentContext) {
            this.id = id;
            this.text = text;
            this.recentContext = recentContext;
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
        cancelPendingInterimFlush();
        pendingSegments.clear();
        lyricFilterExecutor.shutdownNow();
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
                }
                if (!interim.isEmpty()) {
                    // Interim transcription is a rolling hypothesis. Keep its uncommitted
                    // tail visible, while committing phrase-sized chunks for screening.
                    String remaining = stripCommittedPrefix(interim);
                    interimOriginal = remaining == null ? interim : remaining;
                    enqueueInterimSegments();
                    scheduleInterimFlush();
                }
            }

            JSONObject inputTrans = serverContent.optJSONObject("inputTranscription");
            if (inputTrans != null) {
                String chunk = inputTrans.optString("text", "").trim();
                if (!chunk.isEmpty()) {
                    transcriptionEventsReceived.incrementAndGet();
                }
                if (!chunk.isEmpty()) {
                    cancelPendingInterimFlush();
                    String remaining = extractNewFinalSnapshot(chunk);
                    // Final transcription can repeat text already committed from an
                    // interim snapshot. Strip that prefix before queuing the final tail.
                    remaining = stripCommittedPrefix(remaining);
                    if (!remaining.isEmpty()) {
                        currentOriginal = appendText(currentOriginal, remaining);
                    }
                    interimOriginal = "";
                    enqueueCompletedSegments(true);
                    interimCommittedPrefix = "";
                }
            }

            boolean turnComplete = serverContent.optBoolean("turnComplete", false);
            if (turnComplete) {
                cancelPendingInterimFlush();
                if (!interimOriginal.trim().isEmpty()) {
                    currentOriginal = (currentOriginal + " " + interimOriginal).trim();
                    interimOriginal = "";
                }
                enqueueCompletedSegments(true);
                interimCommittedPrefix = "";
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
        cancelPendingInterimFlush();
        currentOriginal = appendText(currentOriginal, interimOriginal);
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
            buffer = buffer.substring(cut).trim();
            interimOriginal = buffer;
            interimCommittedPrefix = appendText(interimCommittedPrefix, segment);
            enqueueTranslation(segment);
        }
        interimOriginal = buffer;
    }

    /**
     * Prefer punctuation and clause boundaries. For long uninterrupted speech,
     * split at a nearby word boundary instead of waiting for silence.
     */
    private int findInterimBoundary(String text) {
        for (int i = 0; i < text.length(); i++) {
            if ("。！？!?；;，,.".indexOf(text.charAt(i)) >= 0) return i + 1;
        }
        if (text.length() < 48) return -1;

        int limit = Math.min(64, text.length());
        String[] clauses = {" and ", " but ", " because ", " so ", " which ", " when ", " while ", " that "};
        int clauseBoundary = -1;
        for (String clause : clauses) {
            int position = text.lastIndexOf(clause, limit);
            if (position >= 32 && position > clauseBoundary) clauseBoundary = position;
        }
        if (clauseBoundary > 0) return clauseBoundary;

        int space = text.lastIndexOf(' ', limit);
        if (space >= 32) return space;
        return safeBoundary(text, Math.min(52, text.length()));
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
        if (text.length() >= 80) {
            int split = Math.min(72, text.length());
            int space = text.lastIndexOf(' ', split);
            if (space >= 40) return space;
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
        final String key = normalizeForMatch(segment);
        if (key.isEmpty() || translatedSegmentKeys.contains(key)) return;

        translatedSegmentKeys.add(key);
        while (translatedSegmentKeys.size() > 240) {
            String first = translatedSegmentKeys.iterator().next();
            translatedSegmentKeys.remove(first);
        }

        PendingSegment pending = new PendingSegment(nextSegmentId++, segment, buildRecentContext());
        pendingSegments.put(pending.id, pending);
        publishLiveSnapshot();

        try {
            lyricFilterExecutor.execute(() -> classifyPendingSegment(pending));
        } catch (RuntimeException rejected) {
            pendingSegments.remove(pending.id);
            translatedSegmentKeys.remove(key);
            publishLiveSnapshot();
            Log.w(TAG, "Unable to queue speech classification", rejected);
        }
    }

    private String buildRecentContext() {
        StringBuilder context = new StringBuilder();
        int start = Math.max(0, recentSegments.size() - 6);
        for (int i = start; i < recentSegments.size(); i++) {
            if (context.length() > 0) context.append(" / ");
            context.append(recentSegments.get(i));
        }
        return context.toString();
    }

    private void classifyPendingSegment(PendingSegment pending) {
        boolean lyric = false;
        try {
            lyric = TranslationClient.isLikelySongLyric(apiKey, pending.text, pending.recentContext);
        } catch (Exception filterError) {
            // Fail open: a classifier/network failure must not discard genuine host speech.
            Log.w(TAG, "Speech filter unavailable; retain segment", filterError);
        }
        if (!isRunning.get()) return;

        synchronized (this) {
            if (pendingSegments.remove(pending.id) == null) return;
            if (lyric) {
                // Suppression is silent: no subtitle row and no user-facing filter status.
                Log.d(TAG, "Ignored background music lyric segment");
            } else {
                recentSegments.add(pending.text);
                while (recentSegments.size() > 8) recentSegments.remove(0);
                // Store the source immediately. The translation callback fills this exact
                // history row later using the stable segment ID.
                listener.onSubtitleUpdated(pending.text, "", true, pending.id);
                try {
                    translationExecutor.execute(() -> translateSegment(pending));
                } catch (RuntimeException rejected) {
                    Log.w(TAG, "Unable to queue translation", rejected);
                    listener.onError("翻译队列暂不可用");
                }
            }
            publishLiveSnapshot();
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
     * If the recognizer pauses between interim updates without sending turnComplete,
     * flush the short tail so music lyrics are screened too and short host phrases
     * do not remain stuck in the live row.
     */
    private synchronized void scheduleInterimFlush() {
        cancelPendingInterimFlush();
        final long revision = interimFlushRevision;
        pendingInterimFlush = segmentScheduler.schedule(() -> {
            synchronized (GeminiLiveTranslateClient.this) {
                if (!isRunning.get() || revision != interimFlushRevision) return;
                pendingInterimFlush = null;
                String tail = interimOriginal == null ? "" : interimOriginal.trim();
                if (tail.isEmpty()) return;
                interimOriginal = "";
                interimCommittedPrefix = appendText(interimCommittedPrefix, tail);
                currentOriginal = appendText(currentOriginal, tail);
                enqueueCompletedSegments(true);
                publishLiveSnapshot();
            }
        }, 1100L, TimeUnit.MILLISECONDS);
    }

    private synchronized void cancelPendingInterimFlush() {
        interimFlushRevision++;
        if (pendingInterimFlush != null) {
            pendingInterimFlush.cancel(false);
            pendingInterimFlush = null;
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
