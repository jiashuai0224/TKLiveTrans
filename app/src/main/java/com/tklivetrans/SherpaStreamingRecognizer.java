package com.tklivetrans;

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

        OnlineTransducerModelConfig transducer = new OnlineTransducerModelConfig();
        transducer.setEncoder(files.encoder.getAbsolutePath());
        transducer.setDecoder(files.decoder.getAbsolutePath());
        transducer.setJoiner(files.joiner.getAbsolutePath());

        OnlineModelConfig model = new OnlineModelConfig();
        model.setTransducer(transducer);
        model.setTokens(files.tokens.getAbsolutePath());
        model.setNumThreads(threads);
        model.setProvider("cpu");
        model.setModelType("zipformer");
        model.setDebug(false);

        OnlineRecognizerConfig config = new OnlineRecognizerConfig();
        config.setModelConfig(model);
        config.setEnableEndpoint(true);
        // Modified beam search considers multiple token paths and can improve accuracy over greedy search.
        // A small beam keeps CPU use reasonable on mid-range Android devices.
        config.setDecodingMethod("modified_beam_search");
        config.setMaxActivePaths(4);

        // null AssetManager tells sherpa-onnx to load the model from absolute app-private file paths.
        recognizer = new OnlineRecognizer(null, config);
        stream = recognizer.createStream("");
    }

    public Update accept(short[] pcm, int length) {
        if (length <= 0) return new Update("", false);
        float[] samples = new float[length];
        for (int i = 0; i < length; i++) samples[i] = pcm[i] / 32768.0f;
        stream.acceptWaveform(samples, 16000);
        while (recognizer.isReady(stream)) recognizer.decode(stream);
        boolean endpoint = recognizer.isEndpoint(stream);
        if (endpoint) {
            // Flush the final acoustic frames before reading the completed utterance.
            stream.acceptWaveform(new float[12800], 16000);
            while (recognizer.isReady(stream)) recognizer.decode(stream);
        }
        OnlineRecognizerResult result = recognizer.getResult(stream);
        String text = result == null ? "" : result.getText();
        if (endpoint) recognizer.reset(stream);
        return new Update(text == null ? "" : text.trim(), endpoint);
    }

    @Override public void close() {
        try { stream.release(); } catch (Throwable ignored) {}
        try { recognizer.release(); } catch (Throwable ignored) {}
    }
}