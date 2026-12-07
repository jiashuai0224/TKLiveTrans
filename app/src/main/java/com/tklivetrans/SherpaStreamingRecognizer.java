package com.tklivetrans;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineRecognizer;
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OnlineRecognizerResult;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;

public final class SherpaStreamingRecognizer implements AutoCloseable {
    public static final class Update {
        public final String text;
        public final boolean isFinal;
        Update(String text, boolean isFinal) { this.text = text; this.isFinal = isFinal; }
    }

    private final OnlineRecognizer recognizer;
    private final OnlineStream stream;

    public SherpaStreamingRecognizer(SherpaModelManager.ModelFiles files) {
        int threads = Math.max(1, Math.min(2, Runtime.getRuntime().availableProcessors() - 1));
        OnlineTransducerModelConfig transducer = OnlineTransducerModelConfig.builder()
                .setEncoder(files.encoder.getAbsolutePath())
                .setDecoder(files.decoder.getAbsolutePath())
                .setJoiner(files.joiner.getAbsolutePath())
                .build();
        OnlineModelConfig model = OnlineModelConfig.builder()
                .setTransducer(transducer)
                .setTokens(files.tokens.getAbsolutePath())
                .setNumThreads(threads)
                .setProvider("cpu")
                .setDebug(false)
                .build();
        OnlineRecognizerConfig config = OnlineRecognizerConfig.builder()
                .setFeatureConfig(FeatureConfig.builder().setSampleRate(16000).setFeatureDim(80).build())
                .setOnlineModelConfig(model)
                .setEnableEndpoint(true)
                .setDecodingMethod("greedy_search")
                .setMaxActivePaths(4)
                .build();
        recognizer = new OnlineRecognizer(config);
        stream = recognizer.createStream();
    }

    public Update accept(short[] pcm, int length) {
        if (length <= 0) return new Update("", false);
        float[] samples = new float[length];
        for (int i = 0; i < length; i++) samples[i] = pcm[i] / 32768.0f;
        stream.acceptWaveform(samples, 16000);
        while (recognizer.isReady(stream)) recognizer.decode(stream);
        OnlineRecognizerResult result = recognizer.getResult(stream);
        String text = result == null ? "" : result.getText();
        boolean endpoint = recognizer.isEndpoint(stream);
        if (endpoint) recognizer.reset(stream);
        return new Update(text == null ? "" : text.trim(), endpoint);
    }

    @Override public void close() {
        try { stream.release(); } catch (Throwable ignored) {}
        try { recognizer.release(); } catch (Throwable ignored) {}
    }
}