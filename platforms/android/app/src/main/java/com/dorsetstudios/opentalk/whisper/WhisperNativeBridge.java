// Copyright (c) 2026 Dorset Studios for OpenTalk-authored changes only.
// This file includes code derived from LiveBard; upstream rights and licence are unestablished. See docs/release/third-party-notices.md.
package com.dorsetstudios.opentalk.whisper;

import java.nio.ByteBuffer;

/**
 * JNI bridge to libopentalk_whisper_jni.so (whisper.cpp v1.7.4 / ggml v0.9.4).
 * Ported from LiveBard's proven WhisperNativeBridge with multilingual language parameterization.
 */
public final class WhisperNativeBridge {
    private static volatile boolean loaded = false;
    private static volatile String loadError = null;

    public static synchronized boolean ensureLoaded() {
        if (loaded) return true;
        try {
            System.loadLibrary("opentalk_whisper_jni");
            loaded = true;
            loadError = null;
            return true;
        } catch (UnsatisfiedLinkError e) {
            loadError = e.getMessage();
            return false;
        }
    }

    public static String getLastLoadError() {
        return loadError;
    }

    public native long nativeGetSystemPageSize();

    public native int nativeValidateModelFile(String modelPath, boolean requireProductionSize);

    public native long nativeCreateSession();

    public native int nativeInitSession(long sessionHandle, String modelPath, boolean requireProductionSize);

    public native int nativeInitSessionFromDirectBuffer(
        long sessionHandle,
        ByteBuffer directByteBuffer,
        boolean requireProductionSize
    );

    public native boolean nativeIsMultilingual(long sessionHandle);

    public native String nativeTranscribePcm(
        long sessionHandle,
        float[] pcmSamples,
        int numThreads,
        String languageCode,
        String initialPrompt,
        long controlHandle
    );

    public native void nativeDestroySession(long sessionHandle);

    public native long nativeCreateJobControl();

    public native void nativeSetJobPaused(long controlHandle, boolean paused);

    public native void nativeAbortJob(long controlHandle);

    public native int nativeGetJobProgress(long controlHandle);

    public native void nativeDestroyJobControl(long controlHandle);
}
