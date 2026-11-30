// Copyright (c) 2026. All rights reserved.
package com.dorsetstudios.opentalk;

import android.Manifest;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.MediaRecorder;
import android.os.Build;
import androidx.core.content.ContextCompat;
import com.dorsetstudios.opentalk.whisper.BoundedUtteranceQueue;
import com.dorsetstudios.opentalk.whisper.CaptureSessionController;
import com.dorsetstudios.opentalk.whisper.NativeModelManager;
import com.dorsetstudios.opentalk.whisper.NativeWhisperEngine;
import com.dorsetstudios.opentalk.whisper.VadUtteranceSegmenter;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import java.io.File;

/**
 * Native Android Local Whisper Capacitor Plugin (Stage 1.4.2).
 *
 * - Strictly session-scoped BoundedUtteranceQueue, VadUtteranceSegmenter, and TeardownCallbacks
 *   per recording session so an old session's teardown can never close, clear, or inject a
 *   sentinel into a newer session's queue or callbacks.
 * - Offloads getModelStatus() and checkAvailability() onto background threads off the UI thread.
 */
@CapacitorPlugin(
    name = "LocalWhisper",
    permissions = {
        @Permission(
            strings = { Manifest.permission.RECORD_AUDIO },
            alias = "localWhisperAudio"
        )
    }
)
public class LocalWhisperPlugin extends Plugin {
    private static final int[] CANDIDATE_SAMPLE_RATES = new int[] { 16000, 48000, 44100 };
    private static final int MAX_PENDING_UTTERANCES = BoundedUtteranceQueue.DEFAULT_MAX_CAPACITY;
    private static final long CAPTURE_JOIN_TIMEOUT_MS = 1000L;
    private static final long INFERENCE_DRAIN_TIMEOUT_MS = 5000L;

    private static final class UtteranceTask {
        final long sessionId;
        final long utteranceId;
        final float[] pcm16kMono;
        final String language;
        final boolean isFinal;
        final boolean isShutdownSentinel;

        UtteranceTask(long sessionId, long utteranceId, float[] pcm16kMono, String language, boolean isFinal, boolean isShutdownSentinel) {
            this.sessionId = sessionId;
            this.utteranceId = utteranceId;
            this.pcm16kMono = pcm16kMono;
            this.language = language;
            this.isFinal = isFinal;
            this.isShutdownSentinel = isShutdownSentinel;
        }

        static UtteranceTask utterance(long sessionId, long utteranceId, float[] pcm, String lang, boolean isFinal) {
            return new UtteranceTask(sessionId, utteranceId, pcm, lang, isFinal, false);
        }

        static UtteranceTask shutdownSentinel(long sessionId) {
            return new UtteranceTask(sessionId, -1L, null, "", true, true);
        }
    }

    private static final class AudioRecordFrameSource implements CaptureSessionController.AudioFrameSource {
        private final AudioRecord record;

        AudioRecordFrameSource(AudioRecord record) {
            this.record = record;
        }

        @Override
        public int read(short[] buffer, int offset, int length) {
            return record.read(buffer, offset, length);
        }

        @Override
        public boolean isSilenced() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                AudioRecordingConfiguration cfg = record.getActiveRecordingConfiguration();
                return cfg != null && cfg.isClientSilenced();
            }
            return false;
        }

        @Override
        public void releaseQuietly() {
            try {
                if (record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop();
                }
            } catch (Exception ignored) {
            }
            try {
                record.release();
            } catch (Exception ignored) {
            }
        }
    }

    private final NativeWhisperEngine engine = new NativeWhisperEngine();
    private final CaptureSessionController sessionController =
        new CaptureSessionController(CAPTURE_JOIN_TIMEOUT_MS, INFERENCE_DRAIN_TIMEOUT_MS);
    private final Object managerLock = new Object();

    private volatile NativeModelManager modelManager = null;

    private NativeModelManager getOrCreateModelManager() {
        NativeModelManager mgr = modelManager;
        if (mgr == null) {
            synchronized (managerLock) {
                if (modelManager == null) {
                    File modelsDir = new File(getContext().getFilesDir(), "models");
                    modelManager = new NativeModelManager(modelsDir, engine::validateMultilingualFile);
                }
                mgr = modelManager;
            }
        }
        return mgr;
    }

    // ==================== Native Model Management APIs (Off-UI-Thread) ====================

    @PluginMethod
    public void getModelStatus(PluginCall call) {
        final NativeModelManager mgr = getOrCreateModelManager();
        new Thread(() -> call.resolve(toStatusJson(mgr.getModelStatus())), "OpenTalk-ModelStatus").start();
    }

    @PluginMethod
    public void downloadModel(PluginCall call) {
        final String modelId = call.getString("modelId", NativeModelManager.MODEL_BASE_Q5_1.id);
        final NativeModelManager mgr = getOrCreateModelManager();
        new Thread(() -> {
            NativeModelManager.ModelStatus st = mgr.downloadModel(modelId, (id, status, bytes, total, pct) -> {
                JSObject ev = new JSObject();
                ev.put("modelId", id);
                ev.put("status", status);
                ev.put("bytesDownloaded", bytes);
                ev.put("totalBytes", total);
                ev.put("progress", pct);
                notifyListeners("modelDownloadProgress", ev);
            });
            if ("installed".equals(st.state) && st.verified) {
                call.resolve(toStatusJson(st));
            } else {
                call.reject(st.errorMessage != null ? st.errorMessage : "Model download failed.", "MODEL_DOWNLOAD_FAILED");
            }
        }, "OpenTalk-ModelDownload").start();
    }

    @PluginMethod
    public void cancelDownload(PluginCall call) {
        boolean cancelled = getOrCreateModelManager().cancelDownload();
        JSObject ret = new JSObject();
        ret.put("cancelled", cancelled);
        call.resolve(ret);
    }

    @PluginMethod
    public void verifyModel(PluginCall call) {
        final NativeModelManager mgr = getOrCreateModelManager();
        new Thread(() -> call.resolve(toStatusJson(mgr.verifyInstalledModel())), "OpenTalk-ModelVerify").start();
    }

    @PluginMethod
    public void deleteModel(PluginCall call) {
        final NativeModelManager mgr = getOrCreateModelManager();
        new Thread(() -> {
            stopInternal(false, true);
            boolean deleted = mgr.deleteModel(engine::release);
            JSObject ret = toStatusJson(mgr.getModelStatus());
            ret.put("deleted", deleted);
            call.resolve(ret);
        }, "OpenTalk-ModelDelete").start();
    }

    private static JSObject toStatusJson(NativeModelManager.ModelStatus st) {
        JSObject obj = new JSObject();
        obj.put("state", st.state);
        obj.put("modelId", st.modelId);
        obj.put("displayName", st.displayName);
        obj.put("filename", st.filename);
        obj.put("sizeBytes", st.sizeBytes);
        obj.put("expectedBytes", st.expectedBytes);
        obj.put("sha256", st.sha256);
        obj.put("verified", st.verified);
        obj.put("multilingual", st.multilingual);
        if (st.localPath != null) obj.put("localPath", st.localPath);
        if (st.errorMessage != null) obj.put("errorMessage", st.errorMessage);

        JSArray catalog = new JSArray();
        for (NativeModelManager.ModelSpec spec : NativeModelManager.CATALOG) {
            JSObject item = new JSObject();
            item.put("id", spec.id);
            item.put("displayName", spec.displayName);
            item.put("filename", spec.filename);
            item.put("expectedBytes", spec.expectedBytes);
            item.put("expectedSha256", spec.expectedSha256);
            item.put("recommended", spec.recommended);
            catalog.put(item);
        }
        obj.put("catalog", catalog);
        return obj;
    }

    // ==================== ASR Session Lifecycle APIs ====================

    @PluginMethod
    public void checkAvailability(PluginCall call) {
        final NativeModelManager mgr = getOrCreateModelManager();
        new Thread(() -> {
            NativeWhisperEngine.AvailabilityResult avail = engine.checkAvailability(mgr);
            boolean hasPermission = ContextCompat.checkSelfPermission(
                getContext(),
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED;

            JSObject ret = new JSObject();
            ret.put("available", avail.available);
            ret.put("nativeLibraryLoaded", avail.nativeLibraryLoaded);
            ret.put("modelPresent", avail.modelPresent);
            ret.put("modelPath", avail.modelPath != null ? avail.modelPath : "");
            ret.put("hasPermission", hasPermission);
            ret.put("multilingual", avail.multilingualVerified);
            if (avail.reason != null) {
                ret.put("reason", avail.reason);
            }
            call.resolve(ret);
        }, "OpenTalk-Availability").start();
    }

    @PluginMethod
    public void start(PluginCall call) {
        if (ContextCompat.checkSelfPermission(getContext(), Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissionForAlias("localWhisperAudio", call, "permissionCallback");
            return;
        }
        startInternal(call);
    }

    @PermissionCallback
    private void permissionCallback(PluginCall call) {
        if (ContextCompat.checkSelfPermission(getContext(), Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            startInternal(call);
        } else {
            emitError("PERMISSION_DENIED", "Microphone permission was denied for native Local Whisper.", true);
            call.reject("Microphone permission denied", "PERMISSION_DENIED");
        }
    }

    private void startInternal(PluginCall call) {
        stopInternal(false, false);

        final String sessionLanguage = call.getString("language", "en-IN");
        final long sessionId = sessionController.beginPendingSession();

        emitState("connecting", "Initializing native Whisper model…", sessionId);

        new Thread(() -> {
            NativeWhisperEngine.InitResult init = engine.ensureInitialized(getContext(), getOrCreateModelManager());
            if (!init.ok) {
                if (!sessionController.isSuperseded(sessionId)) {
                    String code = mapInitErrorCode(init.statusCode);
                    emitError(code, init.errorMessage, true);
                    emitState("error", init.errorMessage, sessionId);
                    call.reject(init.errorMessage, code);
                } else {
                    call.resolve();
                }
                return;
            }

            if (sessionController.isSuperseded(sessionId)) {
                call.resolve();
                return;
            }

            int[] selectedRateHolder = new int[1];
            AudioRecord record = openValidatedAudioRecord(selectedRateHolder);
            if (record == null) {
                if (!sessionController.isSuperseded(sessionId)) {
                    String msg = "Unable to initialize Android AudioRecord at 16 kHz, 48 kHz, or 44.1 kHz mono PCM16.";
                    emitError("PERMISSION_DENIED", msg, true);
                    emitState("error", msg, sessionId);
                    call.reject(msg, "PERMISSION_DENIED");
                } else {
                    call.resolve();
                }
                return;
            }

            final int captureRate = selectedRateHolder[0];
            final CaptureSessionController.AudioFrameSource source = new AudioRecordFrameSource(record);

            // Dedicated session-scoped queue — NEVER shared across sessions
            final BoundedUtteranceQueue<UtteranceTask> sessionQueue =
                new BoundedUtteranceQueue<>(MAX_PENDING_UTTERANCES);

            final CaptureSessionController.TeardownCallbacks sessionCallbacks =
                new CaptureSessionController.TeardownCallbacks() {
                    @Override
                    public void abortActiveJob() {
                        // Only abort active native inference if this session has not been superseded
                        if (!sessionController.isSuperseded(sessionId)) {
                            engine.abortActiveJob();
                        }
                    }

                    @Override
                    public void enqueueShutdownSentinel(long id) {
                        sessionQueue.enqueueShutdownSentinel(UtteranceTask.shutdownSentinel(id));
                    }

                    @Override
                    public void clearQueue() {
                        sessionQueue.clear();
                    }

                    @Override
                    public void onError(long id, String code, String message) {
                        emitError(code, message, true);
                        emitState("error", message, id);
                    }

                    @Override
                    public void onIdle(long id, String detail) {
                        emitState("idle", detail, id);
                    }
                };

            final VadUtteranceSegmenter sessionSegmenter = new VadUtteranceSegmenter(new VadUtteranceSegmenter.Listener() {
                @Override
                public void onSpeechStart() {
                    if (!sessionController.isSuperseded(sessionId) && sessionController.isRunning()) {
                        JSObject ev = new JSObject();
                        ev.put("sessionId", sessionId);
                        notifyListeners("speechStart", ev);
                    }
                }

                @Override
                public void onSpeechEnd() {
                    if (!sessionController.isSuperseded(sessionId)) {
                        JSObject ev = new JSObject();
                        ev.put("sessionId", sessionId);
                        notifyListeners("speechEnd", ev);
                    }
                }

                @Override
                public void onUtteranceReady(float[] pcm16kMono, long utteranceId, boolean isFinal) {
                    if (!sessionController.isSuperseded(sessionId) && !sessionQueue.isClosed()) {
                        boolean accepted = sessionQueue.enqueueUtterance(
                            UtteranceTask.utterance(sessionId, utteranceId, pcm16kMono, sessionLanguage, isFinal)
                        );
                        if (!accepted && !sessionQueue.isClosed()) {
                            new Thread(() -> handleQueueSaturationError(sessionId), "OpenTalk-QueueSaturation-" + sessionId).start();
                        }
                    }
                }
            });

            Thread infThread = new Thread(
                () -> runInferenceLoop(sessionId, sessionQueue),
                "OpenTalk-WhisperInference-" + sessionId
            );
            Thread capThread = new Thread(
                () -> sessionController.runCaptureLoop(
                    sessionId,
                    source,
                    captureRate,
                    sessionSegmenter,
                    this::handleFatalCaptureError
                ),
                "OpenTalk-AudioCapture-" + sessionId
            );

            if (!sessionController.activateSession(
                    sessionId, source, sessionSegmenter, infThread, capThread, sessionCallbacks)) {
                call.resolve();
                return;
            }

            emitState("connected", "Listening locally (Native Whisper)", sessionId);
            JSObject ok = new JSObject();
            ok.put("sessionId", sessionId);
            ok.put("captureSampleRate", captureRate);
            ok.put("multilingual", init.multilingual);
            call.resolve(ok);
        }, "OpenTalk-WhisperInit-" + sessionId).start();
    }

    private static String mapInitErrorCode(int statusCode) {
        if (statusCode == NativeWhisperEngine.STATUS_ERR_MODEL_MISSING
                || statusCode == NativeWhisperEngine.STATUS_ERR_MODEL_TOO_SMALL
                || statusCode == NativeWhisperEngine.STATUS_ERR_MODEL_BAD_MAGIC
                || statusCode == NativeWhisperEngine.STATUS_ERR_MODEL_CORRUPT) {
            return "MODEL_NOT_DOWNLOADED";
        }
        if (statusCode == NativeWhisperEngine.STATUS_ERR_MODEL_NOT_MULTILINGUAL) {
            return "UPSTREAM_ERROR";
        }
        return "UNKNOWN";
    }

    @PluginMethod
    public void pause(PluginCall call) {
        sessionController.setPaused(true);
        emitState("paused", "Microphone paused", sessionController.getActiveSessionId());
        call.resolve();
    }

    @PluginMethod
    public void resume(PluginCall call) {
        if (sessionController.isRunning()) {
            sessionController.setPaused(false);
            emitState("connected", "Listening locally (Native Whisper)", sessionController.getActiveSessionId());
        }
        call.resolve();
    }

    @PluginMethod
    public void stop(PluginCall call) {
        new Thread(() -> {
            stopInternal(true, true);
            call.resolve();
        }, "OpenTalk-WhisperStop").start();
    }

    @Override
    protected void handleOnDestroy() {
        stopInternal(false, false);
        engine.release();
        super.handleOnDestroy();
    }

    private void stopInternal(boolean flushFinal, boolean emitIdleState) {
        sessionController.teardownSession(
            sessionController.getActiveSessionId(),
            flushFinal,
            emitIdleState,
            null,
            null
        );
    }

    private void handleQueueSaturationError(long sessionId) {
        sessionController.teardownSession(
            sessionId,
            false,
            true,
            "SESSION_LIMIT",
            "Local Whisper processing queue reached capacity (" + MAX_PENDING_UTTERANCES
                + " pending utterances). Capture stopped to preserve accepted transcripts and protect memory."
        );
    }

    private void handleFatalCaptureError(long sessionId, int errorCode) {
        sessionController.teardownSession(
            sessionId,
            false,
            true,
            "UPSTREAM_ERROR",
            "Android AudioRecord fatal stream error (code=" + errorCode + "). Capture stopped."
        );
    }

    private AudioRecord openValidatedAudioRecord(int[] outRate) {
        for (int rate : CANDIDATE_SAMPLE_RATES) {
            int minBuf = AudioRecord.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            );
            if (minBuf <= 0) continue;
            int bufferBytes = Math.max(minBuf * 4, rate * 2 * 2);
            try {
                AudioRecord candidate = new AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    rate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes
                );
                if (candidate.getState() == AudioRecord.STATE_INITIALIZED) {
                    candidate.startRecording();
                    if (candidate.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                        outRate[0] = rate;
                        return candidate;
                    }
                    candidate.release();
                } else {
                    candidate.release();
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private void runInferenceLoop(long sessionId, BoundedUtteranceQueue<UtteranceTask> sessionQueue) {
        while (!Thread.currentThread().isInterrupted()) {
            UtteranceTask task;
            try {
                task = sessionQueue.take(t -> t.isShutdownSentinel);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (task.isShutdownSentinel) {
                if (task.sessionId == sessionId) {
                    break;
                }
                continue;
            }
            if (task.sessionId != sessionId) {
                continue;
            }

            NativeWhisperEngine.TranscriptResult res = engine.transcribe(task.pcm16kMono, task.language, "");
            if (res.statusCode == NativeWhisperEngine.STATUS_ERR_ABORTED) {
                continue;
            }
            if (res.statusCode != NativeWhisperEngine.STATUS_OK) {
                if (!sessionController.isSuperseded(sessionId)) {
                    String code = (res.statusCode == NativeWhisperEngine.STATUS_ERR_UNSUPPORTED_LANGUAGE
                            || res.statusCode == NativeWhisperEngine.STATUS_ERR_MODEL_NOT_MULTILINGUAL)
                        ? "UPSTREAM_ERROR"
                        : "UNKNOWN";
                    emitError(code, res.errorMessage, true);
                }
                continue;
            }
            if (res.fullText == null || res.fullText.isEmpty()) {
                continue;
            }
            if (sessionController.isSuperseded(sessionId)) {
                continue;
            }

            JSObject payload = new JSObject();
            payload.put("sessionId", task.sessionId);
            payload.put("utteranceId", task.utteranceId);
            payload.put("text", res.fullText);
            payload.put("isFinal", task.isFinal);
            payload.put("confidence", res.overallConfidence);
            payload.put("language", task.language);
            payload.put("resolvedLanguage", res.resolvedLanguage);
            payload.put("inferenceDurationMs", res.inferenceDurationMs);
            payload.put("timestamp", System.currentTimeMillis());

            notifyListeners(task.isFinal ? "finalResult" : "partialResult", payload);
        }
    }

    private void emitError(String code, String message, boolean recoverable) {
        JSObject err = new JSObject();
        err.put("code", code);
        err.put("message", message);
        err.put("recoverable", recoverable);
        notifyListeners("error", err);
    }

    private void emitState(String state, String detail, long sessionId) {
        JSObject st = new JSObject();
        st.put("state", state);
        st.put("detail", detail);
        st.put("sessionId", sessionId);
        notifyListeners("stateChange", st);
    }
}
