// Copyright (c) 2026. All rights reserved.
package com.dorsetstudios.opentalk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.dorsetstudios.opentalk.whisper.NativeModelManager;
import com.dorsetstudios.opentalk.whisper.NativeWhisperEngine;
import com.dorsetstudios.opentalk.whisper.StatefulPcm16Resampler;
import com.dorsetstudios.opentalk.whisper.VadUtteranceSegmenter;
import com.dorsetstudios.opentalk.whisper.WhisperNativeBridge;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Production-Path Android Instrumentation Integration Test (Stage 1.4).
 *
 * Exercises:
 * - Lightweight APK guarantee: zero .bin/.gguf models bundled inside APK assets/models/
 * - Capacitor plugin contract: all 10 @PluginMethod endpoints (ASR lifecycle + model management)
 * - End-to-end production Java pipeline using persistent app-private storage (filesDir/models/):
 *   androidTest/assets/jfk.wav -> StatefulPcm16Resampler -> VadUtteranceSegmenter
 *   -> NativeWhisperEngine -> whisper.cpp JNI -> Normalized WER <= 0.15
 */
@RunWith(AndroidJUnit4.class)
public class LocalWhisperIntegrationTest {

    private static final String JFK_REFERENCE =
        "And so my fellow Americans, ask not what your country can do for you, ask what you can do for your country.";

    private static short[] loadTestAssetWav16kMono(String assetName) throws Exception {
        Context testCtx = InstrumentationRegistry.getInstrumentation().getContext();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (InputStream is = testCtx.getAssets().open(assetName)) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = is.read(buf)) != -1) {
                baos.write(buf, 0, r);
            }
        }
        byte[] raw = baos.toByteArray();
        assertTrue("WAV too small", raw.length > 44);
        assertEquals("RIFF", new String(raw, 0, 4));
        assertEquals("WAVE", new String(raw, 8, 4));

        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        int sampleRate = bb.getInt(24);
        int channels = bb.getShort(22) & 0xFFFF;
        int bitsPerSample = bb.getShort(34) & 0xFFFF;
        assertEquals(16000, sampleRate);
        assertEquals(1, channels);
        assertEquals(16, bitsPerSample);

        int offset = 12;
        while (offset + 8 <= raw.length) {
            String chunkId = new String(raw, offset, 4);
            int chunkSize = bb.getInt(offset + 4);
            offset += 8;
            if ("data".equals(chunkId)) {
                int avail = Math.min(chunkSize, raw.length - offset);
                int count = avail / 2;
                short[] pcm = new short[count];
                for (int i = 0; i < count; i++) {
                    pcm[i] = bb.getShort(offset + i * 2);
                }
                return pcm;
            }
            offset += chunkSize + (chunkSize % 2);
        }
        throw new IllegalStateException("WAV missing data chunk: " + assetName);
    }

    private static List<String> normalizeWords(String text) {
        String cleaned = text.toLowerCase(Locale.US).replaceAll("[^a-z0-9]+", " ").trim();
        if (cleaned.isEmpty()) return new ArrayList<>();
        return Arrays.asList(cleaned.split("\\s+"));
    }

    private static double computeNormalizedWer(String refText, String hypText) {
        List<String> ref = normalizeWords(refText);
        List<String> hyp = normalizeWords(hypText);
        if (ref.isEmpty()) return hyp.isEmpty() ? 0.0 : 1.0;
        int n = ref.size();
        int m = hyp.size();
        int[][] dp = new int[n + 1][m + 1];
        for (int i = 0; i <= n; i++) dp[i][0] = i;
        for (int j = 0; j <= m; j++) dp[0][j] = j;
        for (int i = 1; i <= n; i++) {
            for (int j = 1; j <= m; j++) {
                int cost = ref.get(i - 1).equals(hyp.get(j - 1)) ? 0 : 1;
                dp[i][j] = Math.min(
                    Math.min(dp[i - 1][j] + 1, dp[i][j - 1] + 1),
                    dp[i - 1][j - 1] + cost
                );
            }
        }
        return (double) dp[n][m] / (double) n;
    }

    @Test
    public void pluginRegistrationAndNativeLibraryLoad() {
        CapacitorPlugin annotation = LocalWhisperPlugin.class.getAnnotation(CapacitorPlugin.class);
        assertNotNull("LocalWhisperPlugin must carry @CapacitorPlugin", annotation);
        assertEquals("LocalWhisper", annotation.name());
        assertTrue(
            "libopentalk_whisper_jni.so must load cleanly: " + WhisperNativeBridge.getLastLoadError(),
            WhisperNativeBridge.ensureLoaded()
        );
    }

    @Test
    public void apkAssetsContainZeroBundledGgmlModels() throws Exception {
        Context appCtx = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String[] entries = appCtx.getAssets().list("models");
        if (entries != null) {
            for (String entry : entries) {
                String lower = entry.toLowerCase(Locale.US);
                assertFalse("APK must not bundle GGML binaries: " + entry,
                    lower.endsWith(".bin") || lower.endsWith(".gguf"));
            }
        }
    }

    @Test
    public void fullProductionJavaPipeline_jfkGoldenAudioWerAndSilenceAndCancellation() throws Exception {
        Context appCtx = InstrumentationRegistry.getInstrumentation().getTargetContext();
        NativeWhisperEngine engine = new NativeWhisperEngine();
        NativeModelManager modelManager = new NativeModelManager(
            new File(appCtx.getFilesDir(), "models"),
            engine::validateMultilingualFile
        );

        NativeWhisperEngine.AvailabilityResult avail = engine.checkAvailability(modelManager);
        assertTrue(
            "Install a verified multilingual Q5_1 model in app-private storage (filesDir/models/) before running end-to-end WER test: "
                + avail.reason,
            avail.available
        );
        assertTrue("Multilingual flag must be true", avail.multilingualVerified);

        NativeWhisperEngine.InitResult init = engine.ensureInitialized(appCtx, modelManager);
        assertTrue("Engine must initialize from app-private storage: " + init.errorMessage, init.ok);

        short[] jfkPcm16 = loadTestAssetWav16kMono("jfk.wav");
        assertEquals(176000, jfkPcm16.length);

        StatefulPcm16Resampler resampler = new StatefulPcm16Resampler(16000, 16000);
        List<float[]> utterances = new ArrayList<>();
        VadUtteranceSegmenter vad = new VadUtteranceSegmenter(new VadUtteranceSegmenter.Listener() {
            @Override public void onSpeechStart() {}
            @Override public void onSpeechEnd() {}
            @Override public void onUtteranceReady(float[] pcm16kMono, long utteranceId, boolean isFinal) {
                utterances.add(pcm16kMono);
            }
        });

        for (int off = 0; off < jfkPcm16.length; off += 800) {
            int len = Math.min(800, jfkPcm16.length - off);
            short[] frame = Arrays.copyOfRange(jfkPcm16, off, off + len);
            short[] resampled = resampler.processChunk(frame, frame.length);
            vad.processFrame(resampled, resampled.length);
        }
        vad.flush();
        assertFalse("Production VAD must emit at least 1 utterance for jfk.wav", utterances.isEmpty());

        StringBuilder combined = new StringBuilder();
        for (float[] utt : utterances) {
            NativeWhisperEngine.TranscriptResult res = engine.transcribe(utt, "en-IN", "");
            assertEquals("Inference must succeed: " + res.errorMessage, NativeWhisperEngine.STATUS_OK, res.statusCode);
            assertEquals("en", res.resolvedLanguage);
            if (combined.length() > 0 && !res.fullText.isEmpty()) combined.append(" ");
            combined.append(res.fullText);
        }

        double wer = computeNormalizedWer(JFK_REFERENCE, combined.toString());
        assertTrue("Normalized WER on jfk.wav must be <= 0.15, got " + wer + " (" + combined + ")", wer <= 0.15);

        float[] silence2s = new float[32000];
        NativeWhisperEngine.TranscriptResult silRes = engine.transcribe(silence2s, "en-IN", "");
        assertEquals(NativeWhisperEngine.STATUS_OK, silRes.statusCode);
        assertTrue("Silence must produce empty transcript, got: " + silRes.fullText, normalizeWords(silRes.fullText).isEmpty());

        NativeWhisperEngine.TranscriptResult hiRes = engine.transcribe(silence2s, "hi-IN", "");
        assertEquals("hi-IN must be accepted by multilingual model", NativeWhisperEngine.STATUS_OK, hiRes.statusCode);
        assertEquals("hi", hiRes.resolvedLanguage);

        AtomicReference<NativeWhisperEngine.TranscriptResult> cancelRes = new AtomicReference<>();
        Thread infThread = new Thread(() -> cancelRes.set(engine.transcribe(utterances.get(0), "en-IN", "")));
        infThread.start();
        Thread.sleep(100L);
        engine.abortActiveJob();
        infThread.join(5000L);
        assertNotNull(cancelRes.get());
        assertTrue(
            "Aborted job must return STATUS_ERR_ABORTED (-7) or complete cleanly if already finished",
            cancelRes.get().statusCode == NativeWhisperEngine.STATUS_ERR_ABORTED
                || cancelRes.get().statusCode == NativeWhisperEngine.STATUS_OK
        );

        engine.release();
        assertFalse("Engine must be uninitialized after release()", engine.isInitialized());
        NativeWhisperEngine.TranscriptResult postRelease = engine.transcribe(silence2s, "en-IN", "");
        assertEquals(NativeWhisperEngine.STATUS_ERR_INVALID_HANDLE, postRelease.statusCode);
    }

    @Test
    public void missingModelFailsClosed() {
        NativeWhisperEngine engine = new NativeWhisperEngine();
        NativeWhisperEngine.InitResult res = engine.ensureInitializedFromFile(
            new File("/data/local/tmp/does_not_exist_opentalk.bin")
        );
        assertFalse(res.ok);
        assertEquals(NativeWhisperEngine.STATUS_ERR_MODEL_MISSING, res.statusCode);
    }

    @Test
    public void pluginLifecycleAndModelManagementCapacitorContract() throws Exception {
        String[] requiredMethods = new String[] {
            "checkAvailability", "start", "pause", "resume", "stop",
            "getModelStatus", "downloadModel", "cancelDownload", "verifyModel", "deleteModel"
        };
        for (String name : requiredMethods) {
            Method m = LocalWhisperPlugin.class.getMethod(name, com.getcapacitor.PluginCall.class);
            assertNotNull("LocalWhisperPlugin." + name + " must carry @PluginMethod", m.getAnnotation(PluginMethod.class));
        }
    }
}
