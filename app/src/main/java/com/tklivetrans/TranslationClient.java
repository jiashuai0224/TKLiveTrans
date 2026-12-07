package com.tklivetrans;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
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
        connection.setConnectTimeout(12000);
        connection.setReadTimeout(20000);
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
