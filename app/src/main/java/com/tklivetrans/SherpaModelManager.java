package com.tklivetrans;

import android.content.Context;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashSet;
import java.util.Set;

public final class SherpaModelManager {
    public interface ProgressListener { void onProgress(String message); }
    public static final class ModelFiles {
        public final File encoder, decoder, joiner, tokens;
        ModelFiles(File dir, String encoderName, String decoderName, String joinerName) {
            encoder = new File(dir, encoderName);
            decoder = new File(dir, decoderName);
            joiner = new File(dir, joinerName);
            tokens = new File(dir, "tokens.txt");
        }
    }
    private static final String GITHUB_BASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/";
    private static final String HUGGINGFACE_BASE = "https://huggingface.co/xumo/onnx_models/resolve/main/";
    private static final String PREF_SOURCE = "model_download_source";
    private SherpaModelManager() {}

    public static String getDownloadSource(Context context) {
        return context.getSharedPreferences("recognition", Context.MODE_PRIVATE).getString(PREF_SOURCE, "github");
    }

    public static ModelFiles ensureInstalled(Context context, String key, ProgressListener listener) throws Exception {
        final String folder, archive, encoder, decoder, joiner;
        if ("ko".equals(key)) {
            folder = "sherpa-onnx-streaming-zipformer-korean-2024-06-16";
            archive = folder + ".tar.bz2";
            encoder = "encoder-epoch-99-avg-1.int8.onnx";
            decoder = "decoder-epoch-99-avg-1.onnx";
            joiner = "joiner-epoch-99-avg-1.int8.onnx";
        } else {
            folder = "sherpa-onnx-streaming-zipformer-small-bilingual-zh-en-2023-02-16";
            archive = folder + ".tar.bz2";
            encoder = "encoder-epoch-99-avg-1.int8.onnx";
            decoder = "decoder-epoch-99-avg-1.onnx";
            joiner = "joiner-epoch-99-avg-1.int8.onnx";
        }
        File root = getModelRoot(context);
        if (listener != null) listener.onProgress("模型保存位置：" + root.getAbsolutePath());
        if (!root.exists() && !root.mkdirs()) throw new IOException("无法创建模型目录");
        File dir = new File(root, folder);
        ModelFiles files = new ModelFiles(dir, encoder, decoder, joiner);
        if (valid(files)) return files;

        String source = getDownloadSource(context);
        String base = "huggingface".equals(source) ? HUGGINGFACE_BASE : GITHUB_BASE;
        String sourceName = "huggingface".equals(source) ? "Hugging Face" : "GitHub 官方源";
        if (listener != null) listener.onProgress("下载源：" + sourceName + "；支持断点续传");
        File packed = new File(root, archive + ("huggingface".equals(source) ? ".huggingface.part" : ".github.part"));
        download(base + archive, packed, listener);
        File ready = new File(root, archive);
        if (ready.exists() && !ready.delete()) throw new IOException("无法替换旧模型压缩包");
        if (!packed.renameTo(ready)) throw new IOException("模型文件保存失败");

        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建模型解压目录");
        if (listener != null) listener.onProgress("正在解压本地语音模型…");
        Set<String> allowed = new HashSet<>();
        allowed.add(encoder); allowed.add(decoder); allowed.add(joiner); allowed.add("tokens.txt");
        try (InputStream raw = new BufferedInputStream(new FileInputStream(ready));
             BZip2CompressorInputStream bz = new BZip2CompressorInputStream(raw);
             TarArchiveInputStream tar = new TarArchiveInputStream(bz)) {
            TarArchiveEntry entry;
            byte[] buffer = new byte[256 * 1024];
            long extractedBytes = 0L;
            long lastExtractReport = System.currentTimeMillis();
            long extractStarted = lastExtractReport;
            while ((entry = tar.getNextTarEntry()) != null) {
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                int slash = name.lastIndexOf('/');
                String baseName = slash >= 0 ? name.substring(slash + 1) : name;
                if (!allowed.contains(baseName)) continue;
                File out = new File(dir, baseName);
                if (listener != null) listener.onProgress("正在解压：" + baseName);
                try (OutputStream os = new BufferedOutputStream(new FileOutputStream(out), 256 * 1024)) {
                    int n;
                    while ((n = tar.read(buffer)) != -1) {
                        os.write(buffer, 0, n);
                        extractedBytes += n;
                        long now = System.currentTimeMillis();
                        if (listener != null && now - lastExtractReport >= 800L) {
                            lastExtractReport = now;
                            listener.onProgress("解压中：" + baseName + " · 已写入 " + formatMb(extractedBytes)
                                    + " MB · 用时 " + ((now - extractStarted) / 1000L) + " 秒");
                        }
                    }
                }
            }
        } catch (Exception e) {
            throw new IOException("模型解压失败，压缩包已保留，可重新尝试：" + e.getMessage(), e);
        }
        if (!valid(files)) throw new IOException("模型解压不完整，压缩包已保留，请重新尝试");
        if (listener != null) listener.onProgress("模型文件校验完成，正在清理压缩包…");
        if (!ready.delete()) ready.deleteOnExit();
        if (listener != null) listener.onProgress("本地语音模型已就绪");
        return files;
    }

    public static File getModelRoot(Context context) {
        String location = context.getSharedPreferences("recognition", Context.MODE_PRIVATE)
                .getString("model_storage", "internal");
        if ("external".equals(location)) {
            File external = context.getExternalFilesDir("sherpa_models");
            if (external != null) return external;
        }
        return new File(context.getFilesDir(), "sherpa_models");
    }

    private static boolean valid(ModelFiles f) {
        return f.encoder.isFile() && f.encoder.length() > 100000
                && f.decoder.isFile() && f.decoder.length() > 100000
                && f.joiner.isFile() && f.joiner.length() > 100000
                && f.tokens.isFile() && f.tokens.length() > 1000;
    }

    private static void download(String address, File target, ProgressListener listener) throws Exception {
        long offset = target.isFile() ? target.length() : 0L;
        HttpURLConnection c = (HttpURLConnection) new URL(address).openConnection();
        c.setConnectTimeout(30000);
        c.setReadTimeout(120000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "TKLiveTrans Android");
        c.setRequestProperty("Accept-Encoding", "identity");
        if (offset > 0) c.setRequestProperty("Range", "bytes=" + offset + "-");
        try {
            int code = c.getResponseCode();
            if (offset > 0 && code == HttpURLConnection.HTTP_OK) {
                // Server ignored Range: restart cleanly rather than append a duplicate full file.
                offset = 0;
            } else if (offset > 0 && code != HttpURLConnection.HTTP_PARTIAL) {
                throw new IOException("续传请求失败 HTTP " + code);
            } else if (offset == 0 && code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                throw new IOException("模型下载 HTTP " + code);
            }
            long responseLength = c.getContentLengthLong();
            long total = responseLength > 0 ? offset + responseLength : -1L;
            try (InputStream in = new BufferedInputStream(c.getInputStream());
                 RandomAccessFile out = new RandomAccessFile(target, "rw")) {
                if (offset == 0) out.setLength(0);
                else out.seek(offset);
                byte[] buffer = new byte[65536];
                long done = offset;
                int n, lastBucket = -1;
                long lastReport = System.currentTimeMillis();
                while ((n = in.read(buffer)) != -1) {
                    out.write(buffer, 0, n);
                    done += n;
                    long now = System.currentTimeMillis();
                    if (total > 0) {
                        int percent = (int) Math.min(100, done * 100 / total);
                        if (percent / 2 != lastBucket || now - lastReport >= 1500) {
                            lastBucket = percent / 2;
                            lastReport = now;
                            if (listener != null) listener.onProgress("下载 " + percent + "%（" + formatMb(done) + " / " + formatMb(total) + " MB）");
                        }
                    } else if (now - lastReport >= 1500) {
                        lastReport = now;
                        if (listener != null) listener.onProgress("已下载 " + formatMb(done) + " MB");
                    }
                }
            }
            if (total > 0 && target.length() != total) throw new IOException("下载文件长度不完整，已保留已下载部分，可继续续传");
        } catch (Exception e) {
            // Keep the partial file so the next attempt can resume.
            throw e;
        } finally {
            c.disconnect();
        }
    }

    private static String formatMb(long bytes) {
        return String.format(java.util.Locale.US, "%.1f", bytes / 1048576.0);
    }
}
