// Copyright (c) 2026. All rights reserved.
package com.dorsetstudios.opentalk.whisper;

import android.content.Context;
import java.io.File;
import org.json.JSONObject;

/**
 * Thread-safe native whisper.cpp session wrapper for OpenTalk Android (Stage 1.4.1).
 *
 * Lightweight APK architecture:
 * - Loads ONLY genuinely verified (exact byte size + recalculated SHA-256 + GGML magic +
 *   multilingual) GGML models from persistent app-private storage (`filesDir/models/`).
 * - Rejects corrupted or English-only models BEFORE JNI initialization.
 * - Never bundles models in APK assets.
 * - Retains loaded session across recording sessions and releases safely before model deletion.
 */
public final class NativeWhisperEngine {
    public static final int STATUS_OK = 0;
    public static final int STATUS_ERR_MODEL_MISSING = -1;
    public static final int STATUS_ERR_MODEL_TOO_SMALL = -2;
    public static final int STATUS_ERR_MODEL_BAD_MAGIC = -3;
    public static final int STATUS_ERR_INIT_FAILED = -4;
    public static final int STATUS_ERR_INVALID_HANDLE = -5;
    public static final int STATUS_ERR_INVALID_AUDIO = -6;
    public static final int STATUS_ERR_ABORTED = -7;
    public static final int STATUS_ERR_INFERENCE_FAILED = -8;
    public static final int STATUS_ERR_UNSUPPORTED_LANGUAGE = -9;
    public static final int STATUS_ERR_MODEL_NOT_MULTILINGUAL = -10;
    public static final int STATUS_ERR_MODEL_CORRUPT = -11;

    public static final class InitResult {
        public final boolean ok;
        public final int statusCode;
        public final boolean multilingual;
        public final String sourceDescription;
        public final String errorMessage;

        public InitResult(boolean ok, int statusCode, boolean multilingual, String sourceDescription, String errorMessage) {
            this.ok = ok;
            this.statusCode = statusCode;
            this.multilingual = multilingual;
            this.sourceDescription = sourceDescription;
            this.errorMessage = errorMessage;
        }
    }

    public static final class AvailabilityResult {
        public final boolean available;
        public final boolean nativeLibraryLoaded;
        public final boolean modelPresent;
        public final boolean multilingualVerified;
        public final String modelPath;
        public final String reason;

        public AvailabilityResult(
            boolean available,
            boolean nativeLibraryLoaded,
            boolean modelPresent,
            boolean multilingualVerified,
            String modelPath,
            String reason
        ) {
            this.available = available;
            this.nativeLibraryLoaded = nativeLibraryLoaded;
            this.modelPresent = modelPresent;
            this.multilingualVerified = multilingualVerified;
            this.modelPath = modelPath;
            this.reason = reason;
        }
    }

    public static final class TranscriptResult {
        public final int statusCode;
        public final String fullText;
        public final String resolvedLanguage;
        public final float overallConfidence;
        public final long inferenceDurationMs;
        public final String errorMessage;

        public TranscriptResult(
            int statusCode,
            String fullText,
            String resolvedLanguage,
            float overallConfidence,
            long inferenceDurationMs,
            String errorMessage
        ) {
            this.statusCode = statusCode;
            this.fullText = fullText;
            this.resolvedLanguage = resolvedLanguage;
            this.overallConfidence = overallConfidence;
            this.inferenceDurationMs = inferenceDurationMs;
            this.errorMessage = errorMessage;
        }
    }

    private final WhisperNativeBridge bridge = new WhisperNativeBridge();
    private final Object sessionLock = new Object();
    private final Object controlLock = new Object();

    private volatile long sessionHandle = 0L;
    private volatile long activeControlHandle = 0L;
    private volatile String loadedModelPath = null;
    private volatile boolean multilingualModel = false;

    public boolean isInitialized() {
        return sessionHandle != 0L;
    }

    public boolean isMultilingual() {
        return multilingualModel;
    }

    public String getLoadedModelPath() {
        return loadedModelPath;
    }

    /**
     * Standalone fail-closed multilingual verification for candidate files during download/verify.
     * Does not disturb any currently active inference session.
     */
    public String validateMultilingualFile(File candidateFile) {
        if (candidateFile == null || !candidateFile.isFile()) {
            return "Candidate model file does not exist.";
        }
        if (!WhisperNativeBridge.ensureLoaded()) {
            return "Native library libopentalk_whisper_jni.so failed to load: " + WhisperNativeBridge.getLastLoadError();
        }
        long probeHandle = bridge.nativeCreateSession();
        if (probeHandle == 0L) {
            return "Failed to allocate native probe session.";
        }
        try {
            int rc = bridge.nativeInitSession(probeHandle, candidateFile.getAbsolutePath(), true);
            if (rc != STATUS_OK) {
                return "GGML model failed native initialization (status=" + rc + ").";
            }
            if (!bridge.nativeIsMultilingual(probeHandle)) {
                return "Loaded Whisper GGML model is English-only (whisper_is_multilingual == false). Multilingual model required.";
            }
            return null;
        } finally {
            bridge.nativeDestroySession(probeHandle);
        }
    }

    /**
     * Checks native library + genuine SHA-256 & multilingual model verification.
     * Always agrees with NativeModelManager.getModelStatus() / verifyInstalledModel().
     * Call off the Android UI thread.
     */
    public AvailabilityResult checkAvailability(NativeModelManager modelManager) {
        boolean libLoaded = WhisperNativeBridge.ensureLoaded();
        if (!libLoaded) {
            return new AvailabilityResult(
                false, false, false, false, null,
                "Native library libopentalk_whisper_jni.so failed to load: " + WhisperNativeBridge.getLastLoadError()
            );
        }
        NativeModelManager.ModelStatus st = modelManager.verifyInstalledModel();
        if (!"installed".equals(st.state) || !st.verified || !st.multilingual || st.localPath == null) {
            // Release any stale session if on-disk model became corrupted or deleted
            if (sessionHandle != 0L) {
                release();
            }
            return new AvailabilityResult(
                false, true, false, false, null,
                st.errorMessage != null
                    ? st.errorMessage
                    : "No verified multilingual native Whisper model is installed. Download it once in Settings."
            );
        }
        if (sessionHandle != 0L && st.localPath.equals(loadedModelPath) && multilingualModel) {
            return new AvailabilityResult(true, true, true, true, st.localPath, null);
        }
        InitResult init = ensureInitializedFromFile(new File(st.localPath));
        return new AvailabilityResult(
            init.ok && init.multilingual,
            true,
            true,
            init.ok && init.multilingual,
            st.localPath,
            init.ok ? null : init.errorMessage
        );
    }

    /**
     * Enforces full checksum + metadata + multilingual verification BEFORE calling JNI.
     * Fails closed with STATUS_ERR_MODEL_CORRUPT / STATUS_ERR_MODEL_NOT_MULTILINGUAL /
     * STATUS_ERR_MODEL_MISSING whenever verification fails.
     */
    public InitResult ensureInitialized(Context context, NativeModelManager modelManager) {
        if (modelManager == null) {
            return new InitResult(false, STATUS_ERR_MODEL_MISSING, false, "null", "NativeModelManager is unavailable.");
        }
        NativeModelManager.ModelStatus st = modelManager.verifyInstalledModel();
        if (!"installed".equals(st.state) || !st.verified || !st.multilingual || st.localPath == null) {
            if (sessionHandle != 0L) {
                release();
            }
            if ("not_installed".equals(st.state)) {
                return new InitResult(
                    false,
                    STATUS_ERR_MODEL_MISSING,
                    false,
                    "filesDir/models",
                    "No verified multilingual Whisper model is installed. Open Settings to download it once for offline use."
                );
            }
            String err = st.errorMessage != null
                ? st.errorMessage
                : "Installed native Whisper model failed integrity verification.";
            int code = err.toLowerCase(java.util.Locale.US).contains("english-only")
                ? STATUS_ERR_MODEL_NOT_MULTILINGUAL
                : STATUS_ERR_MODEL_CORRUPT;
            return new InitResult(false, code, false, "filesDir/models", err);
        }
        return ensureInitializedFromFile(new File(st.localPath));
    }

    /**
     * Initializes from persistent app-private file path with fail-closed multilingual enforcement.
     * Reuses an already-initialized session if the same verified file is already loaded.
     */
    public InitResult ensureInitializedFromFile(File modelFile) {
        synchronized (sessionLock) {
            if (!WhisperNativeBridge.ensureLoaded()) {
                return new InitResult(
                    false,
                    STATUS_ERR_INIT_FAILED,
                    false,
                    modelFile != null ? modelFile.getAbsolutePath() : "null",
                    "Failed to load native library libopentalk_whisper_jni.so: "
                        + WhisperNativeBridge.getLastLoadError()
                );
            }
            if (modelFile == null || !modelFile.isFile()) {
                return new InitResult(
                    false,
                    STATUS_ERR_MODEL_MISSING,
                    false,
                    modelFile != null ? modelFile.getAbsolutePath() : "null",
                    "Native Whisper model file is missing. Download it once in Settings."
                );
            }

            String absPath = modelFile.getAbsolutePath();
            if (sessionHandle != 0L && absPath.equals(loadedModelPath) && multilingualModel) {
                return new InitResult(true, STATUS_OK, true, "cached:" + absPath, null);
            }

            if (sessionHandle != 0L) {
                bridge.nativeDestroySession(sessionHandle);
                sessionHandle = 0L;
                loadedModelPath = null;
                multilingualModel = false;
            }

            long handle = bridge.nativeCreateSession();
            if (handle == 0L) {
                return new InitResult(false, STATUS_ERR_INIT_FAILED, false, absPath, "Failed to allocate native Whisper session.");
            }
            int rc = bridge.nativeInitSession(handle, absPath, true);
            if (rc != STATUS_OK) {
                bridge.nativeDestroySession(handle);
                return new InitResult(
                    false,
                    rc,
                    false,
                    absPath,
                    "Native Whisper init from file failed (status=" + rc + ")."
                );
            }

            boolean isMulti = bridge.nativeIsMultilingual(handle);
            if (!isMulti) {
                bridge.nativeDestroySession(handle);
                return new InitResult(
                    false,
                    STATUS_ERR_MODEL_NOT_MULTILINGUAL,
                    false,
                    absPath,
                    "Loaded Whisper GGML model (" + absPath
                        + ") is English-only (whisper_is_multilingual == false). Multilingual model required."
                );
            }

            sessionHandle = handle;
            loadedModelPath = absPath;
            multilingualModel = true;
            return new InitResult(true, STATUS_OK, true, "file:" + absPath, null);
        }
    }

    public TranscriptResult transcribe(float[] pcm16kMono, String languageCode, String initialPrompt) {
        synchronized (sessionLock) {
            long handle = sessionHandle;
            if (handle == 0L) {
                return new TranscriptResult(STATUS_ERR_INVALID_HANDLE, "", languageCode, 0f, 0L, "Native Whisper session is not initialized.");
            }
            if (pcm16kMono == null || pcm16kMono.length == 0) {
                return new TranscriptResult(STATUS_ERR_INVALID_AUDIO, "", languageCode, 0f, 0L, "Empty PCM audio buffer.");
            }

            long ctrl = bridge.nativeCreateJobControl();
            synchronized (controlLock) {
                activeControlHandle = ctrl;
            }
            try {
                int threads = WhisperCpuConfig.computeOptimalThreads(false, false);
                String json = bridge.nativeTranscribePcm(
                    handle,
                    pcm16kMono,
                    threads,
                    languageCode != null ? languageCode : "en-IN",
                    initialPrompt != null ? initialPrompt : "",
                    ctrl
                );
                return parseJson(json, languageCode);
            } finally {
                synchronized (controlLock) {
                    activeControlHandle = 0L;
                    bridge.nativeDestroyJobControl(ctrl);
                }
            }
        }
    }

    public void setPaused(boolean paused) {
        synchronized (controlLock) {
            if (activeControlHandle != 0L) {
                bridge.nativeSetJobPaused(activeControlHandle, paused);
            }
        }
    }

    public void abortActiveJob() {
        synchronized (controlLock) {
            if (activeControlHandle != 0L) {
                bridge.nativeAbortJob(activeControlHandle);
            }
        }
    }

    public void release() {
        abortActiveJob();
        synchronized (sessionLock) {
            if (sessionHandle != 0L) {
                bridge.nativeDestroySession(sessionHandle);
                sessionHandle = 0L;
            }
            loadedModelPath = null;
            multilingualModel = false;
        }
    }

    private static TranscriptResult parseJson(String json, String fallbackLang) {
        if (json == null || json.trim().isEmpty()) {
            return new TranscriptResult(STATUS_ERR_INFERENCE_FAILED, "", fallbackLang, 0f, 0L, "Empty native JSON payload.");
        }
        try {
            JSONObject root = new JSONObject(json);
            return new TranscriptResult(
                root.optInt("status", STATUS_ERR_INFERENCE_FAILED),
                root.optString("fullText", "").trim(),
                root.optString("resolvedLanguage", fallbackLang),
                (float) root.optDouble("overallConfidence", 0.0),
                root.optLong("inferenceDurationMs", 0L),
                root.optString("errorMessage", "")
            );
        } catch (Exception e) {
            return new TranscriptResult(STATUS_ERR_INFERENCE_FAILED, "", fallbackLang, 0f, 0L, "Failed to parse native JSON: " + e.getMessage());
        }
    }
}
