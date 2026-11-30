// Copyright (c) 2026. All rights reserved.
package com.dorsetstudios.opentalk.whisper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

/**
 * Production JVM unit tests for VadUtteranceSegmenter.java, including a dedicated
 * regression test for the Stage 1 final-buffer loss bug on Stop.
 */
public class VadUtteranceSegmenterTest {

    private static short[] makeSilence(int samples) {
        return new short[samples];
    }

    private static short[] makeSpeechTone(int samples, int amplitude) {
        short[] buf = new short[samples];
        for (int i = 0; i < samples; i++) {
            buf[i] = (short) Math.round(amplitude * Math.sin(2.0 * Math.PI * 440.0 * i / 16000.0));
        }
        return buf;
    }

    private static void feedIn50msFrames(VadUtteranceSegmenter seg, short[] audio) {
        final int frame = 800; // 50ms @ 16 kHz
        for (int off = 0; off < audio.length; off += frame) {
            int len = Math.min(frame, audio.length - off);
            short[] slice = new short[len];
            System.arraycopy(audio, off, slice, 0, len);
            seg.processFrame(slice, len);
        }
    }

    @Test
    public void pureSilence_producesZeroUtterances() {
        List<float[]> emitted = new ArrayList<>();
        VadUtteranceSegmenter seg = new VadUtteranceSegmenter(new VadUtteranceSegmenter.Listener() {
            @Override public void onSpeechStart() {}
            @Override public void onSpeechEnd() {}
            @Override public void onUtteranceReady(float[] pcm16kMono, long utteranceId, boolean isFinal) {
                emitted.add(pcm16kMono);
            }
        });

        feedIn50msFrames(seg, makeSilence(48000)); // 3.0s silence
        seg.flush();
        assertEquals(0, emitted.size());
    }

    @Test
    public void speechOnsetIncludesPreRoll_andTrailingSilenceFinalizes() {
        List<float[]> emitted = new ArrayList<>();
        AtomicBoolean started = new AtomicBoolean(false);
        AtomicBoolean ended = new AtomicBoolean(false);

        VadUtteranceSegmenter seg = new VadUtteranceSegmenter(new VadUtteranceSegmenter.Listener() {
            @Override public void onSpeechStart() { started.set(true); }
            @Override public void onSpeechEnd() { ended.set(true); }
            @Override public void onUtteranceReady(float[] pcm16kMono, long utteranceId, boolean isFinal) {
                emitted.add(pcm16kMono);
            }
        });

        feedIn50msFrames(seg, makeSilence(8000));          // 500ms silence (fills 250ms = 4000-sample pre-roll)
        feedIn50msFrames(seg, makeSpeechTone(16000, 9000)); // 1.0s speech
        feedIn50msFrames(seg, makeSilence(16000));         // 1.0s trailing silence (>700ms finalize threshold)

        assertTrue("onSpeechStart must fire", started.get());
        assertTrue("onSpeechEnd must fire", ended.get());
        assertEquals(1, emitted.size());
        // Expect at least 1.0s speech + 250ms pre-roll + 700ms trailing silence (~31,200 samples)
        assertTrue("Utterance must include pre-roll + speech + trailing silence", emitted.get(0).length >= 30000);
    }

    @Test
    public void shortNoiseBurst_belowMinDurationIsRejected() {
        List<float[]> emitted = new ArrayList<>();
        VadUtteranceSegmenter seg = new VadUtteranceSegmenter(
            -40.0, 200, 400, 15000, 0, // 0ms pre-roll so 100ms burst + 200ms trail = 300ms < 400ms min
            new VadUtteranceSegmenter.Listener() {
                @Override public void onSpeechStart() {}
                @Override public void onSpeechEnd() {}
                @Override public void onUtteranceReady(float[] pcm16kMono, long utteranceId, boolean isFinal) {
                    emitted.add(pcm16kMono);
                }
            }
        );

        feedIn50msFrames(seg, makeSpeechTone(1600, 9000)); // 100ms burst
        feedIn50msFrames(seg, makeSilence(4000));          // 250ms silence
        assertEquals("Short burst below minUtteranceMs must not emit", 0, emitted.size());
    }

    @Test
    public void multipleSequentialUtterances_receiveDistinctIds() {
        List<Long> ids = new ArrayList<>();
        VadUtteranceSegmenter seg = new VadUtteranceSegmenter(new VadUtteranceSegmenter.Listener() {
            @Override public void onSpeechStart() {}
            @Override public void onSpeechEnd() {}
            @Override public void onUtteranceReady(float[] pcm16kMono, long utteranceId, boolean isFinal) {
                ids.add(utteranceId);
            }
        });

        feedIn50msFrames(seg, makeSpeechTone(16000, 9000));
        feedIn50msFrames(seg, makeSilence(16000));
        feedIn50msFrames(seg, makeSpeechTone(16000, 9000));
        feedIn50msFrames(seg, makeSilence(16000));

        assertEquals(2, ids.size());
        assertEquals(Long.valueOf(1L), ids.get(0));
        assertEquals(Long.valueOf(2L), ids.get(1));
    }

    @Test
    public void maxDurationCap_splitsContinuous18sSpeechAt15s() {
        List<float[]> emitted = new ArrayList<>();
        VadUtteranceSegmenter seg = new VadUtteranceSegmenter(new VadUtteranceSegmenter.Listener() {
            @Override public void onSpeechStart() {}
            @Override public void onSpeechEnd() {}
            @Override public void onUtteranceReady(float[] pcm16kMono, long utteranceId, boolean isFinal) {
                emitted.add(pcm16kMono);
            }
        });

        feedIn50msFrames(seg, makeSpeechTone(18 * 16000, 9000));
        seg.flush();

        assertTrue("18s continuous speech must split into >= 2 utterances", emitted.size() >= 2);
        assertTrue("First utterance must respect 15s max cap", emitted.get(0).length <= 15 * 16000 + 800);
    }

    @Test
    public void pauseAndResume_flushesInProgressAndCapturesNextUtterance() {
        List<Long> ids = new ArrayList<>();
        VadUtteranceSegmenter seg = new VadUtteranceSegmenter(new VadUtteranceSegmenter.Listener() {
            @Override public void onSpeechStart() {}
            @Override public void onSpeechEnd() {}
            @Override public void onUtteranceReady(float[] pcm16kMono, long utteranceId, boolean isFinal) {
                ids.add(utteranceId);
            }
        });

        feedIn50msFrames(seg, makeSpeechTone(12000, 9000)); // 750ms speech
        seg.flush(); // Pause flushes active speech immediately
        assertEquals(1, ids.size());

        // Resume: capture second utterance
        feedIn50msFrames(seg, makeSpeechTone(12000, 9000));
        seg.flush();
        assertEquals(2, ids.size());
    }

    /**
     * Regression test for Stage 1 final-buffer loss bug in LocalWhisperPlugin.stopInternal(true):
     * Flushing the segmenter BEFORE invalidating activeSessionId must accept and deliver
     * the final in-progress utterance.
     */
    @Test
    public void stopFlushBeforeSessionInvalidation_preservesFinalUtteranceRegression() {
        final long sessionId = 42L;
        final AtomicLong activeSessionId = new AtomicLong(sessionId);
        final List<float[]> acceptedQueue = new ArrayList<>();

        VadUtteranceSegmenter seg = new VadUtteranceSegmenter(new VadUtteranceSegmenter.Listener() {
            @Override public void onSpeechStart() {}
            @Override public void onSpeechEnd() {}
            @Override public void onUtteranceReady(float[] pcm16kMono, long utteranceId, boolean isFinal) {
                // Mirrors LocalWhisperPlugin.onUtteranceReady session check
                if (activeSessionId.get() == sessionId) {
                    acceptedQueue.add(pcm16kMono);
                }
            }
        });

        // User speaks 800ms and immediately taps Stop (no trailing silence yet)
        feedIn50msFrames(seg, makeSpeechTone(12800, 10000));
        assertEquals("Utterance still in progress before stop", 0, acceptedQueue.size());

        // Correct Stage 1.1 order: flush BEFORE invalidating activeSessionId
        seg.flush();
        activeSessionId.incrementAndGet();

        assertEquals("Final utterance must be accepted before session invalidation", 1, acceptedQueue.size());
        assertTrue(acceptedQueue.get(0).length >= 12800);
    }
}
