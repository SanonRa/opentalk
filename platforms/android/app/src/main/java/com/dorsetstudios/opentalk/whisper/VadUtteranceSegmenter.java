// Copyright (c) 2026. All rights reserved.
package com.dorsetstudios.opentalk.whisper;

import java.util.Arrays;

/**
 * Energy/RMS dBFS Voice Activity Detection (VAD) utterance segmenter for 16 kHz mono PCM16.
 *
 * Replaces OpenTalk's broken un-gated 1.5s sliding window with measured speech onset,
 * pre-roll retention, trailing-silence finalization, and maximum utterance duration capping.
 * Pure silence never emits an utterance.
 */
public final class VadUtteranceSegmenter {
    public static final int SAMPLE_RATE_HZ = 16000;
    public static final double DEFAULT_SPEECH_ONSET_DBFS = -40.0;
    public static final int DEFAULT_TRAILING_SILENCE_MS = 700;
    public static final int DEFAULT_MIN_UTTERANCE_MS = 400;
    public static final int DEFAULT_MAX_UTTERANCE_MS = 15000;
    public static final int DEFAULT_PRE_ROLL_MS = 250;

    public interface Listener {
        void onSpeechStart();
        void onSpeechEnd();
        void onUtteranceReady(float[] pcm16kMono, long utteranceId, boolean isFinal);
    }

    private final double speechOnsetDbfs;
    private final int trailingSilenceSamples;
    private final int minUtteranceSamples;
    private final int maxUtteranceSamples;
    private final int preRollCapacity;
    private final Listener listener;

    private final short[] preRollBuffer;
    private int preRollLen = 0;

    private short[] activeBuffer;
    private int activeLen = 0;
    private boolean inSpeech = false;
    private int consecutiveSilenceSamples = 0;
    private long nextUtteranceId = 1L;

    public VadUtteranceSegmenter(Listener listener) {
        this(
            DEFAULT_SPEECH_ONSET_DBFS,
            DEFAULT_TRAILING_SILENCE_MS,
            DEFAULT_MIN_UTTERANCE_MS,
            DEFAULT_MAX_UTTERANCE_MS,
            DEFAULT_PRE_ROLL_MS,
            listener
        );
    }

    public VadUtteranceSegmenter(
        double speechOnsetDbfs,
        int trailingSilenceMs,
        int minUtteranceMs,
        int maxUtteranceMs,
        int preRollMs,
        Listener listener
    ) {
        this.speechOnsetDbfs = speechOnsetDbfs;
        this.trailingSilenceSamples = (SAMPLE_RATE_HZ * trailingSilenceMs) / 1000;
        this.minUtteranceSamples = (SAMPLE_RATE_HZ * minUtteranceMs) / 1000;
        this.maxUtteranceSamples = (SAMPLE_RATE_HZ * maxUtteranceMs) / 1000;
        this.preRollCapacity = (SAMPLE_RATE_HZ * preRollMs) / 1000;
        this.listener = listener;
        this.preRollBuffer = new short[Math.max(1, preRollCapacity)];
        this.activeBuffer = new short[this.maxUtteranceSamples + SAMPLE_RATE_HZ];
    }

    public static double computeRmsDbfs(short[] samples, int count) {
        int n = Math.max(0, Math.min(count, samples.length));
        if (n == 0) return -120.0;
        double sumSq = 0.0;
        for (int i = 0; i < n; i++) {
            double norm = (double) samples[i] / 32768.0;
            sumSq += norm * norm;
        }
        double rms = Math.sqrt(sumSq / (double) n);
        if (rms <= 1e-6) return -120.0;
        return 20.0 * Math.log10(rms);
    }

    public static float[] pcm16ToNormalizedFloat(short[] pcm16, int count) {
        int n = Math.max(0, Math.min(count, pcm16.length));
        float[] out = new float[n];
        for (int i = 0; i < n; i++) {
            float v = (float) pcm16[i] / 32768.0f;
            if (v < -1.0f) v = -1.0f;
            else if (v > 1.0f) v = 1.0f;
            out[i] = v;
        }
        return out;
    }

    public synchronized void processFrame(short[] pcm16kFrame, int count) {
        int n = Math.max(0, Math.min(count, pcm16kFrame.length));
        if (n == 0) return;

        double dbfs = computeRmsDbfs(pcm16kFrame, n);
        boolean isSpeechFrame = dbfs >= speechOnsetDbfs;

        if (!inSpeech) {
            if (isSpeechFrame) {
                inSpeech = true;
                consecutiveSilenceSamples = 0;
                activeLen = 0;
                appendActive(preRollBuffer, preRollLen);
                preRollLen = 0;
                appendActive(pcm16kFrame, n);
                if (listener != null) listener.onSpeechStart();
            } else {
                appendPreRoll(pcm16kFrame, n);
            }
            return;
        }

        // Currently in speech
        appendActive(pcm16kFrame, n);
        if (isSpeechFrame) {
            consecutiveSilenceSamples = 0;
        } else {
            consecutiveSilenceSamples += n;
        }

        if (activeLen >= maxUtteranceSamples) {
            emitActiveUtterance(true);
            return;
        }

        if (consecutiveSilenceSamples >= trailingSilenceSamples) {
            emitActiveUtterance(true);
        }
    }

    public synchronized void flush() {
        if (inSpeech && activeLen >= minUtteranceSamples) {
            emitActiveUtterance(true);
        } else {
            reset();
        }
    }

    public synchronized void reset() {
        inSpeech = false;
        activeLen = 0;
        preRollLen = 0;
        consecutiveSilenceSamples = 0;
    }

    private void emitActiveUtterance(boolean isFinal) {
        int len = activeLen;
        inSpeech = false;
        activeLen = 0;
        consecutiveSilenceSamples = 0;
        if (listener != null) listener.onSpeechEnd();

        if (len >= minUtteranceSamples && listener != null) {
            float[] floatPcm = pcm16ToNormalizedFloat(activeBuffer, len);
            long uid = nextUtteranceId++;
            listener.onUtteranceReady(floatPcm, uid, isFinal);
        }
    }

    private void appendPreRoll(short[] frame, int n) {
        if (n >= preRollCapacity) {
            System.arraycopy(frame, n - preRollCapacity, preRollBuffer, 0, preRollCapacity);
            preRollLen = preRollCapacity;
            return;
        }
        int overflow = (preRollLen + n) - preRollCapacity;
        if (overflow > 0) {
            int keep = preRollLen - overflow;
            System.arraycopy(preRollBuffer, overflow, preRollBuffer, 0, keep);
            preRollLen = keep;
        }
        System.arraycopy(frame, 0, preRollBuffer, preRollLen, n);
        preRollLen += n;
    }

    private void appendActive(short[] frame, int n) {
        if (n <= 0) return;
        if (activeLen + n > activeBuffer.length) {
            activeBuffer = Arrays.copyOf(activeBuffer, Math.max(activeBuffer.length * 2, activeLen + n));
        }
        System.arraycopy(frame, 0, activeBuffer, activeLen, n);
        activeLen += n;
    }
}
