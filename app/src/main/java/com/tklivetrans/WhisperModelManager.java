package com.tklivetrans;

import android.content.Context;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

public final class WhisperModelManager {
    public interface ProgressListener { void onProgress(String message); }

    public static final class ModelFiles {
        public final File encoder;
        public final File decoder;
        public final File tokens;
        public final File vad;
        ModelFiles(File dir) {
            encoder = new File(dir, "tiny-encoder.int8.onnx");
            decoder = new File(dir, "tiny-decoder.int8.onnx");
            tokens = new File(dir, "tiny-tokens.txt");
            vad = new File(dir, "silero_vad.onnx");
        }
    }

    private static final String BASE =
            "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-tiny/resolve/main/";
    private static final String DIR = "whisper_tiny_multilingual";

    private WhisperModelManager() {}

    public static File getModelRoot(Context context) {
        return new File(context.getFilesDir(), DIR);
    }

    public static synchronized ModelFiles ensureInstalled(Context context, ProgressListener listener)
            throws Exception {
        File dir = getModelRoot(context);
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建本地模型目录");
        ModelFiles files = new ModelFiles(dir);
        if (valid(files)) {
            if (listener != null) listener.onProgress("多语言模型已就绪");
            return files;
        }

        downloadIfNeeded(BASE + "tiny-encoder.int8.onnx", files.encoder, 5_000_000L,
                "正在下载 Whisper Tiny 编码器（约 13 MB）", listener);
        downloadIfNeeded(BASE + "tiny-decoder.int8.onnx", files.decoder, 50_000_000L,
                "正在下载 Whisper Tiny 解码器（约 90 MB）", listener);
        downloadIfNeeded(BASE + "tiny-tokens.txt", files.tokens, 100_000L,
                "正在下载多语言词表", listener);

        downloadIfNeeded("https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
                files.vad, 100_000L, "正在下载 Silero 语音活动检测模型（用于过滤背景音乐和静音）", listener);

        if (!valid(files)) throw new IOException("模型文件校验失败，请检查网络后重试");
        if (listener != null) listener.onProgress("Whisper Tiny 多语言模型下载并校验成功");
        return files;
    }

    private static boolean valid(ModelFiles f) {
        return f.encoder.isFile() && f.encoder.length() > 5_000_000L
                && f.decoder.isFile() && f.decoder.length() > 50_000_000L
                && f.tokens.isFile() && f.tokens.length() > 100_000L
                && f.vad.isFile() && f.vad.length() > 100_000L;
    }

    private static void downloadIfNeeded(String address, File target, long minimumBytes,
                                         String label, ProgressListener listener) throws Exception {
        if (target.isFile() && target.length() > minimumBytes) return;
        File part = new File(target.getParentFile(), target.getName() + ".part");
        if (part.exists() && !part.delete()) throw new IOException("无法清理未完成下载文件：" + part.getName());
        if (listener != null) listener.onProgress(label);
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setConnectTimeout(30000);
        connection.setReadTimeout(180000);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("User-Agent", "TKLiveTrans Android");
        connection.setRequestProperty("Accept-Encoding", "identity");
        try {
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) throw new IOException("模型下载 HTTP " + code);
            long expected = connection.getContentLengthLong();
            try (InputStream in = new BufferedInputStream(connection.getInputStream());
                 BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(part))) {
                byte[] buffer = new byte[256 * 1024];
                long count = 0;
                int n;
                while ((n = in.read(buffer)) != -1) {
                    out.write(buffer, 0, n);
                    count += n;
                    if (listener != null && expected > 0 && count % (4 * 1024 * 1024) < n) {
                        listener.onProgress(label + "（" + (count / (1024 * 1024)) + "/"
                                + Math.max(1, expected / (1024 * 1024)) + " MB）");
                    }
                }
                out.flush();
                if (count <= minimumBytes) throw new IOException("下载文件大小异常：" + target.getName());
            }
            if (target.exists() && !target.delete()) throw new IOException("无法替换旧模型文件：" + target.getName());
            if (!part.renameTo(target)) throw new IOException("无法保存模型文件：" + target.getName());
        } catch (Exception e) {
            part.delete();
            throw e;
        } finally {
            connection.disconnect();
        }
    }
}
