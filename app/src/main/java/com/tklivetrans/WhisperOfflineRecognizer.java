package com.tklivetrans;

import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineStream;

public final class WhisperOfflineRecognizer implements AutoCloseable {
    private final OfflineRecognizer recognizer;

    public WhisperOfflineRecognizer(WhisperModelManager.ModelFiles files) {
        int available = Runtime.getRuntime().availableProcessors();
        int threads = Math.max(1, Math.min(2, available));
        OfflineModelConfig model = new OfflineModelConfig();
        model.getWhisper().setEncoder(files.encoder.getAbsolutePath());
        model.getWhisper().setDecoder(files.decoder.getAbsolutePath());
        // Empty language enables Whisper's multilingual automatic language detection.
        model.getWhisper().setLanguage("");
        model.getWhisper().setTask("transcribe");
        model.getWhisper().setTailPaddings(300);
        model.setTokens(files.tokens.getAbsolutePath());
        model.setNumThreads(threads);
        model.setProvider("cpu");
        model.setModelType("whisper");

        OfflineRecognizerConfig config = new OfflineRecognizerConfig();
        config.setModelConfig(model);
        config.setDecodingMethod("greedy_search");
        recognizer = new OfflineRecognizer(null, config);
    }

    public synchronized String recognize(short[] pcm) {
        if (pcm == null || pcm.length == 0) return "";
        float[] samples = new float[pcm.length];
        for (int i = 0; i < pcm.length; i++) samples[i] = pcm[i] / 32768.0f;
        return recognize(samples);
    }

    public synchronized String recognize(float[] samples) {
        if (samples == null || samples.length == 0) return "";
        OfflineStream stream = recognizer.createStream();
        try {
            stream.acceptWaveform(samples, 16000);
            recognizer.decode(stream);
            var result = recognizer.getResult(stream);
            return result == null || result.getText() == null ? "" : result.getText().trim();
        } finally {
            stream.release();
        }
    }

    @Override public void close() {
        try { recognizer.release(); } catch (Throwable ignored) {}
    }
}
