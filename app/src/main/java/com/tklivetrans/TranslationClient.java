package com.tklivetrans;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

public final class TranslationClient {
    public static final String GOOGLE = "Google 翻译（免 Key）";

    private TranslationClient() {}

    public static String translate(Context context, String text) throws Exception {
        SharedPreferences preferences = context.getSharedPreferences("translation", Context.MODE_PRIVATE);
        String target = preferences.getString("target", "zh-CN");
        return google(text, target);
    }

    /**
     * Conservative foreground-speech gate. Only clearly sung background-song lyrics
     * are suppressed; host speech and ambiguous text are always retained.
     */
    public static boolean isLikelySongLyric(String apiKey, String text, String recentContext) throws Exception {
        if (apiKey == null || apiKey.trim().isEmpty() || text == null || text.trim().isEmpty()) return false;
        String prompt = "Classify this live-stream transcript segment. Reply with exactly one token: LYRIC or SPEECH. "
                + "LYRIC means the words are clearly sung by background music or a song track, including repeated chorus lines. "
                + "SPEECH means the foreground live host is naturally speaking, chatting, reacting, reading comments, or addressing viewers. "
                + "Treat uncertain, short, poetic, repetitive, or ambiguous phrases as SPEECH. "
                + "Do not label spoken host words as lyrics merely because music is playing underneath. "
                + "Use the audio-source context implied by the recent segments; only return LYRIC when singing is clear.\n"
                + "Recent host-speech context: " + (recentContext == null ? "" : recentContext)
                + "\nCURRENT SEGMENT: " + text;
        JSONObject part = new JSONObject().put("text", prompt);
        JSONObject content = new JSONObject().put("parts", new JSONArray().put(part));
        JSONObject generation = new JSONObject().put("temperature", 0).put("maxOutputTokens", 8);
        JSONObject requestBody = new JSONObject()
                .put("contents", new JSONArray().put(content))
                .put("generationConfig", generation);
        URL url = new URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.1-flash-lite:generateContent?key="
                + URLEncoder.encode(apiKey.trim(), "UTF-8"));
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(3000);
        connection.setUseCaches(false);
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        try {
            byte[] payload = requestBody.toString().getBytes("UTF-8");
            connection.getOutputStream().write(payload);
            int code = connection.getResponseCode();
            InputStream stream = code >= 200 && code < 300
                    ? connection.getInputStream() : connection.getErrorStream();
            String response = read(stream);
            if (code < 200 || code >= 300) throw new IOException("Gemini 歌词判断 HTTP " + code);
            JSONObject root = new JSONObject(response);
            JSONArray candidates = root.optJSONArray("candidates");
            if (candidates == null || candidates.length() == 0) return false;
            JSONObject candidate = candidates.optJSONObject(0);
            JSONObject responseContent = candidate == null ? null : candidate.optJSONObject("content");
            JSONArray parts = responseContent == null ? null : responseContent.optJSONArray("parts");
            if (parts == null || parts.length() == 0) return false;
            String result = parts.optJSONObject(0) == null ? "" : parts.optJSONObject(0).optString("text", "");
            return result != null && result.trim().toUpperCase(java.util.Locale.ROOT).startsWith("LYRIC");
        } finally {
            connection.disconnect();
        }
    }

    public static String test(Context context, String text) throws Exception {
        return translate(context, text);
    }

    private static String google(String text, String target) throws Exception {
        String to = target == null || target.isEmpty() || "zh-Hans".equals(target) ? "zh-CN" : target;
        String address = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl="
                + URLEncoder.encode(to, "UTF-8")
                + "&dt=t&q=" + URLEncoder.encode(text, "UTF-8");

        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setRequestMethod("GET");
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(12000);
        connection.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
        connection.setRequestProperty("Accept", "application/json,text/plain,*/*");

        int code;
        String response;
        try {
            code = connection.getResponseCode();
            InputStream stream = code >= 200 && code < 300
                    ? connection.getInputStream() : connection.getErrorStream();
            response = read(stream);
        } finally {
            connection.disconnect();
        }

        if (code < 200 || code >= 300) {
            throw new IOException("Google 翻译 HTTP " + code + (response.isEmpty() ? "" : "：" + response));
        }

        JSONArray segments = new JSONArray(response).optJSONArray(0);
        if (segments == null) throw new IOException("Google 翻译返回格式异常");

        StringBuilder result = new StringBuilder();
        for (int i = 0; i < segments.length(); i++) {
            JSONArray segment = segments.optJSONArray(i);
            if (segment != null && segment.length() > 0 && !segment.isNull(0)) {
                String part = segment.optString(0, "");
                if (!part.isEmpty()) result.append(part);
            }
        }

        String translated = result.toString().trim();
        if (translated.isEmpty()) throw new IOException("Google 翻译没有返回译文");
        return translated;
    }

    private static String read(InputStream stream) throws IOException {
        if (stream == null) return "";
        try (InputStream input = stream; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            return output.toString("UTF-8");
        }
    }
}
