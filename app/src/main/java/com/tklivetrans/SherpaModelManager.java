package com.tklivetrans;

import android.content.Context;
import android.content.ContentValues;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import androidx.documentfile.provider.DocumentFile;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Map;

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
    private static String archiveUriKey(String key) { return "model_archive_uri_" + key; }
    public static String getArchiveDisplayPath(String key) {
        return "/storage/emulated/0/Download/" + folderFor(key) + ".tar.bz2";
    }
    private SherpaModelManager() {}

    private static String folderFor(String key) {
        return "ko".equals(key) ? "sherpa-onnx-streaming-zipformer-korean-2024-06-16"
                : "sherpa-onnx-streaming-zipformer-small-bilingual-zh-en-2023-02-16";
    }
    private static String encoderName() { return "encoder-epoch-99-avg-1.int8.onnx"; }
    private static String decoderName() { return "decoder-epoch-99-avg-1.onnx"; }
    private static String joinerName() { return "joiner-epoch-99-avg-1.int8.onnx"; }

    public static String getDownloadSource(Context context) {
        return context.getSharedPreferences("recognition", Context.MODE_PRIVATE).getString(PREF_SOURCE, "github");
    }

    public static File getArchiveFile(Context context, String key) {
        return new File(getModelRoot(context), folderFor(key) + ".tar.bz2");
    }

    public static ModelFiles ensureInstalled(Context context, String key, ProgressListener listener) throws Exception {
        File root = getModelRoot(context);
        if (listener != null) listener.onProgress("模型保存位置：" + root.getAbsolutePath());
        if (!root.exists() && !root.mkdirs()) throw new IOException("无法创建模型目录");
        File dir = new File(root, folderFor(key));
        ModelFiles files = new ModelFiles(dir, encoderName(), decoderName(), joinerName());
        if (valid(files)) return files;

        String archiveName = folderFor(key) + ".tar.bz2";
        Uri existing = getPublishedArchiveUri(context, key);
        if (existing != null) {
            throw new IOException("模型压缩包已在 Download 文件夹中。请用手机解压工具解压，再点击“从本地导入模型”。位置："
                    + getArchiveDisplayPath(key));
        }

        String source = getDownloadSource(context);
        String base = "huggingface".equals(source) ? HUGGINGFACE_BASE : GITHUB_BASE;
        String sourceName = "huggingface".equals(source) ? "Hugging Face" : "GitHub 官方源";
        if (listener != null) listener.onProgress("下载源：" + sourceName + "；先下载到临时目录，再保存到 Download");
        File packed = new File(context.getCacheDir(), archiveName + ".part");
        download(base + archiveName, packed, listener);
        publishArchiveToDownloads(context, packed, archiveName, key);
        if (!packed.delete()) packed.deleteOnExit();
        throw new IOException("模型压缩包下载完成。请用手机解压工具解压，再点击“从本地导入模型”。位置："
                + getArchiveDisplayPath(key));
    }

    public static ModelFiles importFromFolder(Context context, Uri treeUri, String key,
                                               ProgressListener listener) throws Exception {
        String folder = folderFor(key);
        File root = getModelRoot(context);
        if (!root.exists() && !root.mkdirs()) throw new IOException("无法创建模型目录");
        File staging = new File(root, folder + ".importing");
        deleteRecursively(staging);
        if (!staging.mkdirs()) throw new IOException("无法创建模型临时目录");

        Map<String, DocumentFile> found = new HashMap<>();
        DocumentFile tree = DocumentFile.fromTreeUri(context, treeUri);
        if (tree == null || !tree.isDirectory()) throw new IOException("无法读取所选文件夹");
        findModelFiles(tree, found, listener, 0);
        String[] required = {encoderName(), decoderName(), joinerName(), "tokens.txt"};
        for (String name : required) {
            DocumentFile item = found.get(name);
            if (item == null || !item.isFile() || item.length() <= 0) {
                deleteRecursively(staging);
                throw new IOException("所选目录缺少模型文件：" + name + "。请选中解压后的模型目录。");
            }
            if (listener != null) listener.onProgress("正在导入：" + name);
            File out = new File(staging, name);
            try (InputStream in = context.getContentResolver().openInputStream(item.getUri());
                 OutputStream os = new BufferedOutputStream(new FileOutputStream(out), 256 * 1024)) {
                if (in == null) throw new IOException("无法读取文件：" + name);
                byte[] buffer = new byte[256 * 1024];
                int n;
                while ((n = in.read(buffer)) != -1) os.write(buffer, 0, n);
            }
        }

        ModelFiles staged = new ModelFiles(staging, encoderName(), decoderName(), joinerName());
        if (!valid(staged)) {
            deleteRecursively(staging);
            throw new IOException("模型文件校验失败，原文件未删除。请确认解压完整且模型版本正确。");
        }

        File destination = new File(root, folder);
        deleteRecursively(destination);
        if (!staging.renameTo(destination)) {
            copyDirectory(staging, destination);
            deleteRecursively(staging);
        }
        ModelFiles result = new ModelFiles(destination, encoderName(), decoderName(), joinerName());
        if (!valid(result)) throw new IOException("模型导入后校验失败");
        if (listener != null) listener.onProgress("模型文件已导入，等待识别引擎验证加载");
        return result;
    }

    private static void findModelFiles(DocumentFile dir, Map<String, DocumentFile> found,
                                       ProgressListener listener, int depth) throws IOException {
        if (depth > 12) return;
        for (DocumentFile child : dir.listFiles()) {
            if (child.isDirectory()) findModelFiles(child, found, listener, depth + 1);
            else if (child.isFile()) {
                String name = child.getName();
                if (name != null && (name.equals(encoderName()) || name.equals(decoderName())
                        || name.equals(joinerName()) || name.equals("tokens.txt"))) {
                    if (!found.containsKey(name)) found.put(name, child);
                }
            }
        }
    }

    private static Uri getPublishedArchiveUri(Context context, String key) {
        String value = context.getSharedPreferences("recognition", Context.MODE_PRIVATE)
                .getString(archiveUriKey(key), null);
        if (value == null) return null;
        Uri uri = Uri.parse(value);
        if ("file".equals(uri.getScheme())) {
            return new File(uri.getPath()).isFile() ? uri : null;
        }
        try (InputStream in = context.getContentResolver().openInputStream(uri)) {
            return in == null ? null : uri;
        } catch (Exception e) {
            context.getSharedPreferences("recognition", Context.MODE_PRIVATE).edit()
                    .remove(archiveUriKey(key)).apply();
            return null;
        }
    }

    private static void publishArchiveToDownloads(Context context, File source, String name, String key) throws IOException {
        if (Build.VERSION.SDK_INT < 29) {
            File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (!downloads.exists() && !downloads.mkdirs()) throw new IOException("无法创建 Download 文件夹");
            File target = new File(downloads, name);
            try (InputStream in = new FileInputStream(source); OutputStream out = new FileOutputStream(target)) {
                byte[] buffer = new byte[256 * 1024]; int n;
                while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
            }
            context.getSharedPreferences("recognition", Context.MODE_PRIVATE).edit()
                    .putString(archiveUriKey(key), Uri.fromFile(target).toString()).apply();
            return;
        }
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, name);
        values.put(MediaStore.Downloads.MIME_TYPE, "application/x-bzip2");
        values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        values.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("无法在 Download 文件夹创建模型压缩包");
        boolean success = false;
        try (InputStream in = new BufferedInputStream(new FileInputStream(source));
             OutputStream out = context.getContentResolver().openOutputStream(uri, "w")) {
            if (out == null) throw new IOException("无法写入 Download 文件夹");
            byte[] buffer = new byte[256 * 1024]; int n;
            while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
            out.flush();
            success = true;
        } finally {
            if (success) {
                ContentValues ready = new ContentValues();
                ready.put(MediaStore.Downloads.IS_PENDING, 0);
                context.getContentResolver().update(uri, ready, null, null);
                context.getSharedPreferences("recognition", Context.MODE_PRIVATE).edit()
                        .putString(archiveUriKey(key), uri.toString()).apply();
            } else {
                context.getContentResolver().delete(uri, null, null);
            }
        }
    }

    public static void deleteArchiveAfterSuccessfulLoad(Context context, String key, ProgressListener listener) {
        Uri uri = getPublishedArchiveUri(context, key);
        boolean deleted = false;
        if (uri != null) {
            try {
                if ("file".equals(uri.getScheme())) deleted = new File(uri.getPath()).delete();
                else deleted = context.getContentResolver().delete(uri, null, null) > 0;
            } catch (Exception ignored) {}
        }
        if (deleted) {
            context.getSharedPreferences("recognition", Context.MODE_PRIVATE).edit()
                    .remove(archiveUriKey(key)).apply();
            if (listener != null) listener.onProgress("识别引擎加载成功，已删除 Download 中的模型压缩包以节省空间");
        } else if (uri != null && listener != null) {
            listener.onProgress("模型已加载，但 Download 中的压缩包暂时无法删除");
        }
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

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) deleteRecursively(child);
        }
        file.delete();
    }

    private static void copyDirectory(File source, File target) throws IOException {
        if (source.isDirectory()) {
            if (!target.exists() && !target.mkdirs()) throw new IOException("无法创建模型目录");
            File[] children = source.listFiles();
            if (children != null) for (File child : children) copyDirectory(child, new File(target, child.getName()));
        } else {
            try (InputStream in = new FileInputStream(source);
                 OutputStream out = new FileOutputStream(target)) {
                byte[] buffer = new byte[128 * 1024];
                int n;
                while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
            }
        }
    }

    private static void download(String address, File target, ProgressListener listener) throws Exception {
        long offset = target.isFile() ? target.length() : 0L;
        HttpURLConnection c = (HttpURLConnection) new URL(address).openConnection();
        c.setConnectTimeout(30000); c.setReadTimeout(120000); c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "TKLiveTrans Android");
        c.setRequestProperty("Accept-Encoding", "identity");
        if (offset > 0) c.setRequestProperty("Range", "bytes=" + offset + "-");
        try {
            int code = c.getResponseCode();
            if (offset > 0 && code == HttpURLConnection.HTTP_OK) offset = 0;
            else if (offset > 0 && code != HttpURLConnection.HTTP_PARTIAL) throw new IOException("续传请求失败 HTTP " + code);
            else if (offset == 0 && code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL)
                throw new IOException("模型下载 HTTP " + code);
            long responseLength = c.getContentLengthLong();
            long total = responseLength > 0 ? offset + responseLength : -1L;
            try (InputStream in = new BufferedInputStream(c.getInputStream());
                 RandomAccessFile out = new RandomAccessFile(target, "rw")) {
                if (offset == 0) out.setLength(0); else out.seek(offset);
                byte[] buffer = new byte[65536]; long done = offset; int n, lastBucket = -1;
                long lastReport = System.currentTimeMillis();
                while ((n = in.read(buffer)) != -1) {
                    out.write(buffer, 0, n); done += n;
                    long now = System.currentTimeMillis();
                    if (total > 0) {
                        int percent = (int)Math.min(100, done * 100 / total);
                        if (percent / 2 != lastBucket || now - lastReport >= 1500) {
                            lastBucket = percent / 2; lastReport = now;
                            if (listener != null) listener.onProgress("下载 " + percent + "%（" + formatMb(done) + " / " + formatMb(total) + " MB）");
                        }
                    } else if (now - lastReport >= 1500) {
                        lastReport = now;
                        if (listener != null) listener.onProgress("已下载 " + formatMb(done) + " MB");
                    }
                }
            }
            if (total > 0 && target.length() != total) throw new IOException("下载文件长度不完整，已保留已下载部分，可继续续传");
        } finally { c.disconnect(); }
    }

    private static String formatMb(long bytes) {
        return String.format(java.util.Locale.US, "%.1f", bytes / 1048576.0);
    }
}
