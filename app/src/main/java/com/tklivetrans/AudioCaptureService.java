package com.tklivetrans;

import android.app.*;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.*;
import android.media.projection.*;
import android.os.*;

import com.k2fsa.sherpa.onnx.SileroVadModelConfig;
import com.k2fsa.sherpa.onnx.SpeechSegment;
import com.k2fsa.sherpa.onnx.Vad;
import com.k2fsa.sherpa.onnx.VadModelConfig;

import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class AudioCaptureService extends Service {
    public static final String ACTION_START="com.tklivetrans.AUDIO_START", ACTION_STOP="com.tklivetrans.AUDIO_STOP";
    public static final String EXTRA_RESULT_CODE="result_code", EXTRA_RESULT_DATA="result_data";
    private static final String CHANNEL="asr";
    private static final int SAMPLE_RATE=16000;
    private static final int VAD_WINDOW=512;
    private volatile boolean running;
    private volatile AudioRecord recorder;
    private volatile MediaProjection projection;
    private volatile Thread captureThread;
    private volatile ThreadPoolExecutor translator;
    private volatile ThreadPoolExecutor recognitionExecutor;
    private volatile WhisperOfflineRecognizer localRecognizer;
    private volatile Vad speechVad;
    private volatile String lastAcceptedNormalized="";
    private volatile long lastAcceptedAt;

    @Override public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "TKLiveTrans 本地识别", NotificationManager.IMPORTANCE_LOW));
        }
    }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        if (i == null) return START_NOT_STICKY;
        if (ACTION_STOP.equals(i.getAction())) {
            stopCapture("已停止");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(i.getAction())) {
            int code = i.getIntExtra(EXTRA_RESULT_CODE, 0);
            Intent data = i.getParcelableExtra(EXTRA_RESULT_DATA);
            startCapture(code, data);
        }
        return START_NOT_STICKY;
    }

    private synchronized void startCapture(int code, Intent data) {
        if (running) {
            status("识别已在运行", "无需重复启动。", 0);
            return;
        }
        if (captureThread != null && captureThread.isAlive()) {
            status("正在结束上一次识别", "请稍等片刻，再重新开启本地实时识别。", 0);
            return;
        }
        if (Build.VERSION.SDK_INT < 29) {
            status("不支持", "需要 Android 10 或更高版本", 0);
            stopSelf();
            return;
        }
        try {
            getSharedPreferences("transcript", MODE_PRIVATE).edit()
                    .putString("text", "").putString("last_text", "")
                    .putString("translated", "").putString("last_translation", "").apply();
            lastAcceptedNormalized="";
            lastAcceptedAt=0;
            startForeground(4300, notification("正在准备语音过滤和多语言识别"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            projection = ((MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE)).getMediaProjection(code, data);
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() {
                    if (running) {
                        stopCapture("系统音频捕获已停止");
                        stopSelf();
                    }
                }
            }, new Handler(Looper.getMainLooper()));

            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME).build();

            translator = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(1), r -> new Thread(r, "TKLiveTrans-Translate"));
            running = true;
            captureThread = new Thread(() -> prepareAndCapture(cfg), "TKLiveTrans-Whisper-Capture");
            captureThread.start();
        } catch (Throwable e) {
            status("启动失败", e.getClass().getSimpleName() + ": " + e.getMessage(), 0);
            stopCapture(null);
            stopSelf();
        }
    }

    private void prepareAndCapture(AudioPlaybackCaptureConfiguration cfg) {
        try {
            WhisperModelManager.ModelFiles files = WhisperModelManager.ensureInstalled(this,
                    message -> status("语音过滤模型准备中", message, 0));
            if (!running) return;

            localRecognizer = new WhisperOfflineRecognizer(files);
            SileroVadModelConfig silero = SileroVadModelConfig.builder()
                    .setModel(files.vad.getAbsolutePath())
                    .setThreshold(0.60f)
                    .setMinSilenceDuration(0.35f)
                    .setMinSpeechDuration(0.60f)
                    .setMaxSpeechDuration(5.0f)
                    .setWindowSize(VAD_WINDOW)
                    .build();
            VadModelConfig vadConfig = VadModelConfig.builder()
                    .setSileroVadModelConfig(silero)
                    .setSampleRate(SAMPLE_RATE)
                    .setNumThreads(1)
                    .setDebug(false)
                    .setProvider("cpu")
                    .build();
            speechVad = new Vad(vadConfig);

            recognitionExecutor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(1), r -> new Thread(r, "TKLiveTrans-Whisper-ASR"));

            AudioFormat format = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build();
            int min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufferBytes = Math.max(min > 0 ? min * 4 : 16384, 16384);
            recorder = new AudioRecord.Builder().setAudioFormat(format)
                    .setBufferSizeInBytes(bufferBytes).setAudioPlaybackCaptureConfig(cfg).build();
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED)
                throw new IllegalStateException("AudioRecord 初始化失败");
            recorder.startRecording();
            status("语音过滤 + 多语言识别运行中",
                    "Silero VAD 先检测人声片段，再交给 Whisper；短静音、低音量和常见幻觉文本会被过滤。", 0);
            captureLoop();
        } catch (Throwable e) {
            if (running) status("本地识别启动失败", e.getClass().getSimpleName() + ": " + e.getMessage(), 0);
            stopCapture(null);
            stopSelf();
        } finally {
            Vad oldVad = speechVad;
            speechVad = null;
            try { if (oldVad != null) oldVad.release(); } catch (Throwable ignored) {}

            ThreadPoolExecutor worker = recognitionExecutor;
            recognitionExecutor = null;
            if (worker != null) {
                worker.shutdown();
                try {
                    if (!worker.awaitTermination(20, TimeUnit.SECONDS)) worker.shutdownNow();
                } catch (InterruptedException e) {
                    worker.shutdownNow();
                    Thread.currentThread().interrupt();
                }
            }
            WhisperOfflineRecognizer oldRecognizer = localRecognizer;
            localRecognizer = null;
            try { if (oldRecognizer != null) oldRecognizer.close(); } catch (Throwable ignored) {}

            AudioRecord oldRecorder = recorder;
            recorder = null;
            try {
                if (oldRecorder != null) {
                    try { oldRecorder.stop(); } catch (Throwable ignored) {}
                    oldRecorder.release();
                }
            } catch (Throwable ignored) {}
            captureThread = null;
            if (!running) {
                try { stopForeground(true); } catch (Throwable ignored) {}
            }
        }
    }

    private void captureLoop() {
        short[] readBuffer = new short[1600];
        short[] frame = new short[VAD_WINDOW];
        int frameFilled = 0;
        float[] vadFrame = new float[VAD_WINDOW];
        while (running && recorder != null) {
            int n = recorder.read(readBuffer, 0, readBuffer.length);
            if (n < 0) {
                if (running) status("音频读取失败", "AudioRecord.read=" + n, 0);
                break;
            }
            if (n == 0) continue;
            int offset=0;
            while(offset<n) {
                int count=Math.min(n-offset,VAD_WINDOW-frameFilled);
                System.arraycopy(readBuffer,offset,frame,frameFilled,count);
                frameFilled+=count;
                offset+=count;
                if(frameFilled==VAD_WINDOW) {
                    for(int i=0;i<VAD_WINDOW;i++) vadFrame[i]=frame[i]/32768.0f;
                    Vad vad=speechVad;
                    if(vad!=null) {
                        vad.acceptWaveform(vadFrame);
                        drainSpeechSegments(vad);
                    }
                    frameFilled=0;
                }
            }
        }
        Vad vad=speechVad;
        if(vad!=null) {
            try { vad.flush(); drainSpeechSegments(vad); } catch(Throwable ignored) {}
        }
        if (running) {
            stopCapture("音频读取结束");
            stopSelf();
        }
    }

    private void drainSpeechSegments(Vad vad) {
        while(!vad.empty()) {
            SpeechSegment segment=vad.front();
            float[] samples=segment.getSamples();
            if(samples!=null && isUsableSpeech(samples)) enqueueRecognition(samples.clone());
            vad.pop();
        }
    }

    private static boolean isUsableSpeech(float[] samples) {
        if(samples.length < 8000) return false; // at least 0.5 second
        double energy=0;
        float peak=0;
        for(float value:samples) {
            energy+=(double)value*value;
            peak=Math.max(peak,Math.abs(value));
        }
        double rms=Math.sqrt(energy/samples.length);
        return rms>=0.008 && peak>=0.025;
    }

    private void enqueueRecognition(float[] audioSegment) {
        ThreadPoolExecutor worker = recognitionExecutor;
        if (worker == null || worker.isShutdown()) return;
        // A slow phone should skip stale segments instead of building a long subtitle backlog.
        worker.getQueue().clear();
        worker.purge();
        try { worker.execute(() -> recognizeAndTranslate(audioSegment)); }
        catch (java.util.concurrent.RejectedExecutionException ignored) { }
    }

    private void recognizeAndTranslate(float[] audioSegment) {
        WhisperOfflineRecognizer recognizer = localRecognizer;
        if (!running || recognizer == null) return;
        try {
            String raw = recognizer.recognize(audioSegment);
            String text = filterUnreliableText(raw);
            if (text.isEmpty()) return;
            String normalized=normalizeForCompare(text);
            long now=SystemClock.elapsedRealtime();
            if(normalized.equals(lastAcceptedNormalized) && now-lastAcceptedAt<7000) return;
            lastAcceptedNormalized=normalized;
            lastAcceptedAt=now;
            getSharedPreferences("transcript", MODE_PRIVATE).edit()
                    .putString("text", text).putString("last_text", text)
                    .putString("translated", "").putString("last_translation", "").apply();
            enqueueLatestTranslation(text);
        } catch (Throwable e) {
            status("本地识别异常", e.getClass().getSimpleName() + ": " + e.getMessage(), 0);
        }
    }

    private static String filterUnreliableText(String raw) {
        if(raw==null) return "";
        String text=raw.trim();
        if(text.isEmpty()) return "";
        String lower=text.toLowerCase(Locale.ROOT).replaceAll("\\s+"," ").trim();
        String compact=normalizeForCompare(lower);
        if(compact.isEmpty() || compact.length()<2) return "";

        // Common Whisper outputs hallucinated over silence, music, or video outros.
        String[] rejected={
                "thankyouforwatching","thanksforwatching","pleasesubscribe",
                "subscribe tomychannel","likeshareandsubscribe","likeandsubscribe",
                "字幕由amaraorg社群提供","字幕由am ar aorg社群提供","请订阅我的频道",
                "感谢观看","谢谢观看","下期再见","ご視聴ありがとうございました",
                "시청해주셔서감사합니다","다음영상에서만나요"
        };
        for(String phrase:rejected) if(compact.contains(normalizeForCompare(phrase))) return "";

        // Do not publish explicit sound/music labels emitted by ASR.
        String label=lower.replaceAll("[\\[\\](){}♪♫🎵🎶]"," ").replaceAll("[.!?,，。\\s]+"," ").trim();
        if(label.matches("^(music|background music|instrumental|singing|song|lyrics|applause|laughter|silence|no speech|音乐|背景音乐|伴奏|歌词|唱歌|掌声|笑声|静音)$")) return "";

        // Reject pathological repeated-character / repeated-phrase hallucinations.
        for(int size=2;size<=Math.min(16,compact.length()/3);size++) {
            if(compact.length()%size==0) {
                String unit=compact.substring(0,size);
                int repeats=compact.length()/size;
                boolean same=true;
                for(int i=size;i<compact.length() && same;i++) if(compact.charAt(i)!=unit.charAt(i%size)) same=false;
                if(same && repeats>=3) return "";
            }
        }
        String[] words=lower.split("[^\\p{L}\\p{N}']+");
        if(words.length>=6) {
            int repeated=0;
            for(int i=1;i<words.length;i++) if(words[i].equals(words[i-1])) repeated++;
            if(repeated>=3) return "";
        }
        return text;
    }

    private static String normalizeForCompare(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]","");
    }

    private void enqueueLatestTranslation(String text) {
        ThreadPoolExecutor worker = translator;
        if (worker == null || worker.isShutdown()) return;
        worker.getQueue().clear();
        worker.purge();
        try { worker.execute(() -> translateAndPublish(text)); }
        catch (java.util.concurrent.RejectedExecutionException ignored) { }
    }

    private void translateAndPublish(String text) {
        try {
            String translated = TranslationClient.translate(this, text);
            if (!text.equals(getSharedPreferences("transcript", MODE_PRIVATE).getString("last_text", ""))) return;
            getSharedPreferences("transcript", MODE_PRIVATE).edit()
                    .putString("translated", translated).putString("last_translation", translated).apply();
            status("识别并翻译成功", "最新中文字幕已更新", 0);
        } catch (Exception e) {
            status("识别成功，翻译失败", e.getClass().getSimpleName() + ": " + e.getMessage(), 0);
        }
    }

    private synchronized void stopCapture(String message) {
        running = false;
        AudioRecord activeRecorder = recorder;
        if (activeRecorder != null) {
            try { activeRecorder.stop(); } catch (Throwable ignored) {}
        }
        ThreadPoolExecutor asr = recognitionExecutor;
        if (asr != null) asr.shutdownNow();
        if (translator != null) { translator.shutdownNow(); translator = null; }
        MediaProjection oldProjection = projection;
        projection = null;
        try { if (oldProjection != null) oldProjection.stop(); } catch (Throwable ignored) {}
        if (message != null) status(message, "", 0);
        try { stopForeground(true); } catch (Throwable ignored) {}
    }

    private void status(String title, String detail, long rms) {
        getSharedPreferences("audio", MODE_PRIVATE).edit()
                .putString("status", title).putString("detail", detail).putLong("rms", rms).apply();
        android.util.Log.i("TKLiveTrans-ASR", title + " / " + detail);
    }

    private Notification notification(String text) {
        if (Build.VERSION.SDK_INT >= 26)
            return new Notification.Builder(this, CHANNEL).setContentTitle("TKLiveTrans")
                    .setContentText(text).setSmallIcon(android.R.drawable.ic_btn_speak_now).setOngoing(true).build();
        return new Notification.Builder(this).setContentTitle("TKLiveTrans").setContentText(text)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now).setOngoing(true).build();
    }

    @Override public void onDestroy() { stopCapture(null); super.onDestroy(); }
    @Override public android.os.IBinder onBind(Intent i) { return null; }
}
