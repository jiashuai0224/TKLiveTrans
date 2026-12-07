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
    private static final String BASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/";
    private SherpaModelManager() {}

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

        if (listener != null) listener.onProgress("正在下载本地语音模型（首次使用）…");
        File packed = new File(root, archive + ".part");
        download(BASE + archive, packed, listener);
        File ready = new File(root, archive);
        if (ready.exists()) ready.delete();
        if (!packed.renameTo(ready)) throw new IOException("模型文件保存失败");

        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建模型解压目录");
        if (listener != null) listener.onProgress("正在安装本地语音模型…");
        Set<String> allowed = new HashSet<>();
        allowed.add(encoder); allowed.add(decoder); allowed.add(joiner); allowed.add("tokens.txt");
        try (InputStream raw = new BufferedInputStream(new FileInputStream(ready));
             BZip2CompressorInputStream bz = new BZip2CompressorInputStream(raw);
             TarArchiveInputStream tar = new TarArchiveInputStream(bz)) {
            TarArchiveEntry entry;
            byte[] buffer = new byte[32768];
            while ((entry = tar.getNextTarEntry()) != null) {
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                int slash = name.lastIndexOf('/');
                String baseName = slash >= 0 ? name.substring(slash + 1) : name;
                if (!allowed.contains(baseName)) continue;
                File out = new File(dir, baseName);
                try (OutputStream os = new BufferedOutputStream(new FileOutputStream(out))) {
                    int n;
                    while ((n = tar.read(buffer)) != -1) os.write(buffer, 0, n);
                }
            }
        }
        ready.delete();
        if (!valid(files)) throw new IOException("模型解压不完整，请重新下载");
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
        HttpURLConnection c = (HttpURLConnection) new URL(address).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(90000);
        c.setRequestProperty("User-Agent", "TKLiveTrans Android");
        try {
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new IOException("模型下载 HTTP " + code);
            long total = c.getContentLengthLong();
            try (InputStream in = new BufferedInputStream(c.getInputStream());
                 OutputStream out = new BufferedOutputStream(new FileOutputStream(target))) {
                byte[] buffer = new byte[65536];
                long done = 0;
                int n;
                int last = -1;
                while ((n = in.read(buffer)) != -1) {
                    out.write(buffer, 0, n);
                    done += n;
                    if (total > 0) {
                        int percent = (int) (done * 100 / total);
                        if (percent / 10 != last / 10) {
                            last = percent;
                            if (listener != null) listener.onProgress("正在下载本地语音模型 " + percent + "%");
                        }
                    }
                }
            }
        } catch (Exception e) {
            target.delete();
            throw e;
        } finally {
            c.disconnect();
        }
    }
}