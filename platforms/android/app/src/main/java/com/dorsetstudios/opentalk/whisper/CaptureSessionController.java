// Copyright (c) 2026. All rights reserved.
package com.dorsetstudios.opentalk.whisper;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Production session-isolated audio capture loop and serialized teardown coordinator (Stage 1.4.3).
 *
 * Guarantees:
 * - Each session owns its own isolated SessionState (running/paused/tornDown flags,
 *   AudioFrameSource, VadUtteranceSegmenter, captureThread, inferenceThread, and session-scoped
 *   TeardownCallbacks bound to that session's private BoundedUtteranceQueue).
 * - On capture-thread timeout: sets running=false, releases source, invalidates session immediately,
 *   does NOT touch the live segmenter, does NOT clear the queue before draining, atomically closes
 *   the session queue + appends its shutdown sentinel after previously accepted utterances, joins
 *   inference using inferenceDrainTimeoutMs, aborts ONLY if inference also times out, and emits an
 *   explicit error stating whether accepted utterances were drained or required forced abort.
 */
public final class CaptureSessionController {
    public static final int TARGET_SAMPLE_RATE = 16000;
    public static final int CAPTURE_FRAME_MS = 50;
    public static final int ERROR_DEAD_OBJECT = -6;
    public static final int ERROR_INVALID_OPERATION = -3;
    public static final int ERROR_BAD_VALUE = -2;

    /** Minimal injectable abstraction over Android AudioRecord. */
    public interface AudioFrameSource {
        int read(short[] buffer, int offset, int length);
        boolean isSilenced();
        void releaseQuietly();
    }

    public interface FatalCaptureCallback {
        void onFatalCaptureError(long sessionId, int errorCode);
    }

    /**
     * Session-scoped teardown callbacks bound exclusively to a single sessionId and its
     * dedicated BoundedUtteranceQueue.
     */
    public interface TeardownCallbacks {
        void abortActiveJob();
        void enqueueShutdownSentinel(long sessionId);
        void clearQueue();
        void onError(long sessionId, String code, String message);
        void onIdle(long sessionId, String detail);
    }

    private static final class SessionState {
        final long sessionId;
        final AudioFrameSource source;
        final VadUtteranceSegmenter segmenter;
        final Thread inferenceThread;
        final Thread captureThread;
        final TeardownCallbacks callbacks;
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicBoolean paused = new AtomicBoolean(false);
        final AtomicBoolean tornDown = new AtomicBoolean(false);

        SessionState(
            long sessionId,
            AudioFrameSource source,
            VadUtteranceSegmenter segmenter,
            Thread inferenceThread,
            Thread captureThread,
            TeardownCallbacks callbacks
        ) {
            this.sessionId = sessionId;
            this.source = source;
            this.segmenter = segmenter;
            this.inferenceThread = inferenceThread;
            this.captureThread = captureThread;
            this.callbacks = callbacks;
        }
    }

    private final Object lifecycleLock = new Object();
    private final Map<Long, SessionState> liveSessions = new HashMap<>();
    private final AtomicLong sessionCounter = new AtomicLong(0L);
    private final long captureJoinTimeoutMs;
    private final long inferenceDrainTimeoutMs;

    private volatile long activeSessionId = 0L;
    private volatile SessionState currentSession = null;

    public CaptureSessionController(long captureJoinTimeoutMs, long inferenceDrainTimeoutMs) {
        this.captureJoinTimeoutMs = captureJoinTimeoutMs;
        this.inferenceDrainTimeoutMs = inferenceDrainTimeoutMs;
    }

    public long beginPendingSession() {
        synchronized (lifecycleLock) {
            long id = sessionCounter.incrementAndGet();
            activeSessionId = id;
            return id;
        }
    }

    public long getActiveSessionId() {
        return activeSessionId;
    }

    /** Returns true if a newer session has superseded targetSessionId. */
    public boolean isSuperseded(long targetSessionId) {
        return activeSessionId != targetSessionId;
    }

    public boolean isRunning() {
        SessionState cur = currentSession;
        return cur != null && cur.running.get() && activeSessionId == cur.sessionId;
    }

    public boolean isPaused() {
        SessionState cur = currentSession;
        return cur != null && cur.paused.get();
    }

    public void setPaused(boolean isPaused) {
        SessionState cur = currentSession;
        if (cur == null) return;
        cur.paused.set(isPaused);
        if (isPaused && cur.segmenter != null) {
            cur.segmenter.flush();
        }
    }

    public boolean activateSession(
        long sessionId,
        AudioFrameSource source,
        VadUtteranceSegmenter sessionSegmenter,
        Thread infThread,
        Thread capThread,
        TeardownCallbacks sessionCallbacks
    ) {
        synchronized (lifecycleLock) {
            if (activeSessionId != sessionId) {
                source.releaseQuietly();
                return false;
            }
            SessionState state = new SessionState(
                sessionId,
                source,
                sessionSegmenter,
                infThread,
                capThread,
                sessionCallbacks
            );
            liveSessions.put(sessionId, state);
            currentSession = state;
            if (infThread != null) infThread.start();
            if (capThread != null) capThread.start();
            return true;
        }
    }

    public void runCaptureLoop(
        long sessionId,
        AudioFrameSource source,
        int captureRate,
        VadUtteranceSegmenter sessionSegmenter,
        FatalCaptureCallback fatalCallback
    ) {
        final SessionState state;
        synchronized (lifecycleLock) {
            state = liveSessions.get(sessionId);
        }
        if (state == null) return;

        final int frameSamples = (captureRate * CAPTURE_FRAME_MS) / 1000;
        final short[] readBuf = new short[frameSamples];
        final StatefulPcm16Resampler resampler = (captureRate != TARGET_SAMPLE_RATE)
            ? new StatefulPcm16Resampler(captureRate, TARGET_SAMPLE_RATE)
            : null;

        while (state.running.get() && activeSessionId == sessionId) {
            int read = source.read(readBuf, 0, readBuf.length);

            // Mandatory post-read session recheck BEFORE inspecting/forwarding any frame
            if (!state.running.get() || activeSessionId != sessionId) {
                return;
            }

            if (read == ERROR_DEAD_OBJECT
                    || read == ERROR_INVALID_OPERATION
                    || read == ERROR_BAD_VALUE) {
                if (fatalCallback != null) {
                    fatalCallback.onFatalCaptureError(sessionId, read);
                }
                return;
            }
            if (read <= 0) continue;

            if (state.paused.get()) continue;
            if (source.isSilenced()) continue;

            short[] pcm16k = (resampler != null) ? resampler.processChunk(readBuf, read) : readBuf;
            int pcm16kLen = (resampler != null) ? pcm16k.length : read;

            // Final session check immediately before feeding sessionSegmenter
            if (!state.running.get() || activeSessionId != sessionId) {
                return;
            }
            if (pcm16kLen > 0) {
                sessionSegmenter.processFrame(pcm16k, pcm16kLen);
            }
        }
    }

    public boolean teardownSession(
        long targetSessionId,
        boolean flushFinal,
        boolean emitStateEvents,
        String errorCode,
        String errorMessage
    ) {
        final SessionState state;
        synchronized (lifecycleLock) {
            if (targetSessionId == 0L) {
                return false;
            }
            state = liveSessions.get(targetSessionId);
            if (state == null || !state.tornDown.compareAndSet(false, true)) {
                return false;
            }
            state.running.set(false);
            state.paused.set(false);
            liveSessions.remove(targetSessionId);
            if (currentSession == state) {
                currentSession = null;
            }
        }

        final TeardownCallbacks callbacks = state.callbacks;

        if (state.source != null) {
            state.source.releaseQuietly();
        }
        boolean captureStoppedCleanly = joinCaptureBounded(state.captureThread);

        // Capture-thread timeout branch (Stage 1.4.3):
        // Preserve already-accepted queued utterances rather than clearing the queue prematurely.
        if (!captureStoppedCleanly && errorCode == null) {
            // Invalidate session immediately so late capture callbacks cannot pass session checks
            boolean wasActiveBeforeInvalidate = invalidateSessionIfStillActive(targetSessionId);

            // Do NOT touch or flush state.segmenter while captureThread is still alive.
            // Do NOT clear the queue before draining — atomically close queue + append sentinel.
            if (state.inferenceThread != null) {
                callbacks.enqueueShutdownSentinel(targetSessionId);
            }

            boolean inferenceStoppedCleanly = joinInferenceBounded(
                state.inferenceThread,
                inferenceDrainTimeoutMs,
                callbacks
            );
            callbacks.clearQueue();

            if (emitStateEvents && wasActiveBeforeInvalidate) {
                String msg = inferenceStoppedCleanly
                    ? "Audio capture thread did not terminate within " + captureJoinTimeoutMs
                        + " ms; previously accepted utterances were drained cleanly."
                    : "Audio capture thread did not terminate within " + captureJoinTimeoutMs
                        + " ms and inference drain timed out; active inference required forced abort.";
                callbacks.onError(targetSessionId, "UPSTREAM_ERROR", msg);
            }
            return true;
        }

        if (flushFinal && errorCode == null) {
            if (state.segmenter != null) state.segmenter.flush();
            if (state.inferenceThread != null) {
                callbacks.enqueueShutdownSentinel(targetSessionId);
            }
        } else if (errorCode != null) {
            if (captureStoppedCleanly && state.segmenter != null) {
                state.segmenter.reset();
            }
            if (state.inferenceThread != null) {
                callbacks.enqueueShutdownSentinel(targetSessionId);
            }
        } else {
            if (captureStoppedCleanly && state.segmenter != null) {
                state.segmenter.reset();
            }
            callbacks.clearQueue();
            callbacks.abortActiveJob();
            if (state.inferenceThread != null) {
                callbacks.enqueueShutdownSentinel(targetSessionId);
            }
        }

        boolean inferenceStoppedCleanly = joinInferenceBounded(
            state.inferenceThread,
            (flushFinal || errorCode != null) ? inferenceDrainTimeoutMs : 1000L,
            callbacks
        );
        boolean wasActiveBeforeInvalidate = invalidateSessionIfStillActive(targetSessionId);
        callbacks.clearQueue();

        if (!emitStateEvents || !wasActiveBeforeInvalidate) {
            return true;
        }

        if (errorCode != null) {
            String finalMsg = (!captureStoppedCleanly || !inferenceStoppedCleanly)
                ? errorMessage + " (Warning: background worker required forced abort during shutdown.)"
                : errorMessage;
            callbacks.onError(targetSessionId, errorCode, finalMsg);
        } else if (inferenceStoppedCleanly) {
            callbacks.onIdle(targetSessionId, "Stopped");
        } else {
            callbacks.onError(
                targetSessionId,
                "UPSTREAM_ERROR",
                "Whisper inference thread did not exit within timeout; active job was aborted."
            );
        }
        return true;
    }

    private boolean invalidateSessionIfStillActive(long targetSessionId) {
        synchronized (lifecycleLock) {
            if (activeSessionId == targetSessionId) {
                activeSessionId = sessionCounter.incrementAndGet();
                return true;
            }
            return false;
        }
    }

    private boolean joinCaptureBounded(Thread capToJoin) {
        if (capToJoin == null || capToJoin == Thread.currentThread()) {
            return true;
        }
        capToJoin.interrupt();
        try {
            capToJoin.join(captureJoinTimeoutMs);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return !capToJoin.isAlive();
    }

    private boolean joinInferenceBounded(Thread infToJoin, long timeoutMs, TeardownCallbacks callbacks) {
        if (infToJoin == null || infToJoin == Thread.currentThread()) {
            return true;
        }
        try {
            infToJoin.join(timeoutMs);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        if (infToJoin.isAlive()) {
            callbacks.abortActiveJob();
            callbacks.clearQueue();
            infToJoin.interrupt();
            try {
                infToJoin.join(500L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return false;
        }
        return true;
    }
}
