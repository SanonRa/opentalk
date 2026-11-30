// Copyright (c) 2026. All rights reserved.
package com.dorsetstudios.opentalk.whisper;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import org.junit.Test;

/**
 * Production JVM unit tests for StatefulPcm16Resampler.java.
 * Verifies 48->16 kHz, 44.1->16 kHz, exact output counts, 50ms boundary continuity,
 * 1 kHz speech-band preservation, 14 kHz stopband attenuation, and silence/DC stability.
 */
public class StatefulPcm16ResamplerTest {

    @Test
    public void resample48kTo16k_preserves1kHzSpeechPassbandAndExactCount() {
        short[] in48k = new short[48000];
        for (int i = 0; i < in48k.length; i++) {
            in48k[i] = (short) Math.round(16000.0 * Math.sin(2.0 * Math.PI * 1000.0 * i / 48000.0));
        }
        StatefulPcm16Resampler resampler = new StatefulPcm16Resampler(48000, 16000);
        short[] out16k = resampler.processChunk(in48k, in48k.length);

        assertEquals(16000, out16k.length);
        int maxAmp = 0;
        for (int i = 200; i < out16k.length - 200; i++) {
            maxAmp = Math.max(maxAmp, Math.abs((int) out16k[i]));
        }
        assertTrue("Expected >90% 1 kHz passband preservation, got " + maxAmp, maxAmp > 14400);
    }

    @Test
    public void resample48kTo16k_attenuates14kHzOutOfBandAliasing() {
        short[] stop48k = new short[48000];
        for (int i = 0; i < stop48k.length; i++) {
            stop48k[i] = (short) Math.round(16000.0 * Math.sin(2.0 * Math.PI * 14000.0 * i / 48000.0));
        }
        StatefulPcm16Resampler resampler = new StatefulPcm16Resampler(48000, 16000);
        short[] out16k = resampler.processChunk(stop48k, stop48k.length);

        assertEquals(16000, out16k.length);
        int maxStop = 0;
        for (int i = 200; i < out16k.length - 200; i++) {
            maxStop = Math.max(maxStop, Math.abs((int) out16k[i]));
        }
        assertTrue("Expected >30 dB attenuation of 14 kHz stopband tone (<500), got " + maxStop, maxStop < 500);
    }

    @Test
    public void resample48kTo16k_isBitExactAcrossConsecutive50msFrames() {
        short[] in48k = new short[48000];
        for (int i = 0; i < in48k.length; i++) {
            in48k[i] = (short) Math.round(16000.0 * Math.sin(2.0 * Math.PI * 1000.0 * i / 48000.0));
        }

        StatefulPcm16Resampler oneShot = new StatefulPcm16Resampler(48000, 16000);
        short[] expected = oneShot.processChunk(in48k, in48k.length);

        StatefulPcm16Resampler chunked = new StatefulPcm16Resampler(48000, 16000);
        short[] actual = new short[expected.length];
        int outPos = 0;
        final int frameLen = 2400; // 50ms @ 48 kHz
        for (int offset = 0; offset < in48k.length; offset += frameLen) {
            short[] frame = Arrays.copyOfRange(in48k, offset, offset + frameLen);
            short[] part = chunked.processChunk(frame, frame.length);
            System.arraycopy(part, 0, actual, outPos, part.length);
            outPos += part.length;
        }

        assertEquals(expected.length, outPos);
        assertArrayEquals("50ms chunked resampling must match one-shot output with zero boundary glitches", expected, actual);
    }

    @Test
    public void resample44100To16k_producesExact16000SamplesOverTwenty50msChunks() {
        StatefulPcm16Resampler resampler = new StatefulPcm16Resampler(44100, 16000);
        short[] chunk44k = new short[2205]; // 50ms @ 44.1 kHz
        Arrays.fill(chunk44k, (short) 4000);

        int totalOut = 0;
        for (int c = 0; c < 20; c++) {
            short[] part = resampler.processChunk(chunk44k, chunk44k.length);
            totalOut += part.length;
            for (short s : part) {
                assertTrue("Constant DC input must remain stable near 4000, got " + s, Math.abs(s - 4000) <= 5);
            }
        }
        assertEquals(16000, totalOut);
    }

    @Test
    public void resample_silenceRemainsExactZero() {
        StatefulPcm16Resampler resampler = new StatefulPcm16Resampler(48000, 16000);
        short[] zeros = new short[4800];
        short[] out = resampler.processChunk(zeros, zeros.length);
        assertEquals(1600, out.length);
        for (short s : out) {
            assertEquals(0, s);
        }
    }
}
