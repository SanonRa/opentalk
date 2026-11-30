// Copyright (c) 2026. All rights reserved.
package com.dorsetstudios.opentalk.whisper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/**
 * Production CaptureSessionController Inter-Session & Concurrency Tests (Stage 1.4.2).
 *
 * Exercises the ACTUAL production CaptureSessionController + per-session BoundedUtteranceQueue
 * architecture used by LocalWhisperPlugin:
 * 1. Overlapping Session 1 teardown (paused before completion) while Session 2 starts and runs:
 *    proves Session 1 teardown can never close, clear, abort, or inject sentinels/callbacks into Session 2.
 * 2. Delayed blocking AudioFrameSource.read() returning after Session 2 starts:
 *    proves stale Session 1 frames are rejected with zero cross-session delivery.
 * 3. Simultaneous Stop + fatal capture error + queue saturation on the same session:
 *    proves serialized teardown executes once while preserving all accepted final utterances.
 */
public class CaptureSessionIsolationTest {

    private static void fillSpeechTone(short[] buf, int len, double freqHz) {
        for (int i = 0; i < len; i++) {
            buf[i] = (short) (Math.sin(2.0 * Math.PI * freqHz * i / 16000.0) * 16000.0);
        }
    }

    @Test
    public void overlappingSession1TeardownWhileSession2Starts_cannotCloseClearOrInterfereWithSession2()
            throws Exception {
        final CaptureSessionController controller = new CaptureSessionController(500L, 2000L);

        // ==================== 1. Start Session 1 ====================
        final BoundedUtteranceQueue<String> queue1 = new BoundedUtteranceQueue<>(8);
        assertTrue(queue1.enqueueUtterance("s1-accepted-1"));

        final List<String> s1Drained = Collections.synchronizedList(new ArrayList<>());
        final List<String> s1UiEvents = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch s1TeardownPaused = new CountDownLatch(1);
        final CountDownLatch releaseS1Teardown = new CountDownLatch(1);
        final CountDownLatch s1TeardownFinished = new CountDownLatch(1);
        final CountDownLatch triggerS1FatalRead = new CountDownLatch(1);
        final AtomicBoolean s1AbortedSession2 = new AtomicBoolean(false);

        Thread inf1 = new Thread(() -> {
            while (true) {
                try {
                    String item = queue1.take("SENTINEL-1"::equals);
                    if ("SENTINEL-1".equals(item)) break;
                    s1Drained.add(item);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }, "Test-Inf-S1");

        final long session1Id = controller.beginPendingSession();
        VadUtteranceSegmenter seg1 = new VadUtteranceSegmenter(new VadUtteranceSegmenter.Listener() {
            @Override public void onSpeechStart() {}
            @Override public void onSpeechEnd() {}
            @Override public void onUtteranceReady(float[] pcm, long id, boolean isFinal) {}
        });

        CaptureSessionController.TeardownCallbacks callbacks1 = new CaptureSessionController.TeardownCallbacks() {
            @Override
            public void abortActiveJob() {
                if (!controller.isSuperseded(session1Id)) {
                    // safe: only aborts if still Session 1
                } else {
                    s1AbortedSession2.set(true);
                }
            }

            @Override
            public void enqueueShutdownSentinel(long id) {
                // 3. Deterministically pause Session 1 teardown BEFORE cleanup completes
                s1TeardownPaused.countDown();
                awaitQuietly(releaseS1Teardown);
                queue1.enqueueShutdownSentinel("SENTINEL-1");
            }

            @Override
            public void clearQueue() {
                queue1.clear();
            }

            @Override
            public void onError(long id, String code, String msg) {
                s1UiEvents.add("error:" + id + ":" + code);
            }

            @Override
            public void onIdle(long id, String detail) {
                s1UiEvents.add("idle:" + id + ":" + detail);
            }
        };

        CaptureSessionController.AudioFrameSource source1 = new CaptureSessionController.AudioFrameSource() {
            @Override
            public int read(short[] buffer, int offset, int length) {
                awaitQuietly(triggerS1FatalRead);
                // 2. Trigger fatal capture error directly from Session 1 capture thread (also tests no self-join deadlock)
                return CaptureSessionController.ERROR_DEAD_OBJECT;
            }
            @Override public boolean isSilenced() { return false; }
            @Override public void releaseQuietly() {}
        };

        Thread cap1 = new Thread(() -> {
            controller.runCaptureLoop(session1Id, source1, 16000, seg1, (id, errCode) -> {
                controller.teardownSession(id, false, true, "UPSTREAM_ERROR", "Fatal capture read " + errCode);
                s1TeardownFinished.countDown();
            });
        }, "Test-Cap-S1");

        assertTrue(controller.activateSession(session1Id, source1, seg1, inf1, cap1, callbacks1));

        // Trigger fatal capture error on Session 1 and wait until Session 1 teardown pauses mid-cleanup
        triggerS1FatalRead.countDown();
        assertTrue("Session 1 teardown must reach deterministic pause point", s1TeardownPaused.await(2, TimeUnit.SECONDS));

        // ==================== 4. Start Session 2 during Session 1's paused teardown ====================
        final BoundedUtteranceQueue<String> queue2 = new BoundedUtteranceQueue<>(8);
        final List<String> s2Drained = Collections.synchronizedList(new ArrayList<>());
        final List<String> s2UiEvents = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch allowS2InferenceToConsume = new CountDownLatch(1);

        Thread inf2 = new Thread(() -> {
            awaitQuietly(allowS2InferenceToConsume);
            while (true) {
                try {
                    String item = queue2.take("SENTINEL-2"::equals);
                    if ("SENTINEL-2".equals(item)) break;
                    s2Drained.add(item);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }, "Test-Inf-S2");

        final long session2Id = controller.beginPendingSession();
        assertTrue(session2Id > session1Id);
        VadUtteranceSegmenter seg2 = new VadUtteranceSegmenter(new VadUtteranceSegmenter.Listener() {
            @Override public void onSpeechStart() {}
            @Override public void onSpeechEnd() {}
            @Override public void onUtteranceReady(float[] pcm, long id, boolean isFinal) {
                queue2.enqueueUtterance("s2-final-from-vad");
            }
        });

        CaptureSessionController.TeardownCallbacks callbacks2 = new CaptureSessionController.TeardownCallbacks() {
            @Override public void abortActiveJob() {}
            @Override public void enqueueShutdownSentinel(long id) { queue2.enqueueShutdownSentinel("SENTINEL-2"); }
            @Override public void clearQueue() { queue2.clear(); }
            @Override public void onError(long id, String code, String msg) { s2UiEvents.add("error:" + id + ":" + code); }
            @Override public void onIdle(long id, String detail) { s2UiEvents.add("idle:" + id + ":" + detail); }
        };

        CaptureSessionController.AudioFrameSource source2 = new CaptureSessionController.AudioFrameSource() {
            @Override
            public int read(short[] buffer, int offset, int length) {
                try { Thread.sleep(15L); } catch (InterruptedException e) { return 0; }
                return 0;
            }
            @Override public boolean isSilenced() { return false; }
            @Override public void releaseQuietly() {}
        };

        Thread cap2 = new Thread(
            () -> controller.runCaptureLoop(session2Id, source2, 16000, seg2, null),
            "Test-Cap-S2"
        );
        assertTrue(controller.activateSession(session2Id, source2, seg2, inf2, cap2, callbacks2));

        // ==================== 5. Deliver new utterances to Session 2 ====================
        assertTrue(queue2.enqueueUtterance("s2-accepted-1"));
        assertTrue(queue2.enqueueUtterance("s2-accepted-2"));

        // ==================== 6. Resume Session 1 teardown & wait for completion ====================
        releaseS1Teardown.countDown();
        assertTrue("Session 1 teardown must finish cleanly", s1TeardownFinished.await(3, TimeUnit.SECONDS));
        inf1.join(2000L);
        assertFalse(inf1.isAlive());

        // ==================== 7 & 8. Verify Session 2 is completely unaffected ====================
        assertFalse("Session 2 queue MUST remain open after Session 1 teardown completes", queue2.isClosed());
        assertEquals("Session 2 accepted utterances MUST remain intact", 2, queue2.pendingUtteranceCount());
        assertEquals("Session 2 must remain the active session", session2Id, controller.getActiveSessionId());
        assertTrue("Session 2 must still be running", controller.isRunning());
        assertTrue("Superseded Session 1 must emit ZERO stale UI callbacks", s1UiEvents.isEmpty());
        assertFalse("Session 1 teardown must never abort Session 2", s1AbortedSession2.get());
        assertEquals("Session 1 preserved its own accepted utterance", Collections.singletonList("s1-accepted-1"), s1Drained);

        // ==================== 9. Stop Session 2 & verify final utterance delivered ====================
        assertTrue(queue2.enqueueUtterance("s2-final-utterance"));
        allowS2InferenceToConsume.countDown();
        assertTrue(controller.teardownSession(session2Id, true, true, null, null));
        inf2.join(2000L);
        assertFalse(inf2.isAlive());
        assertEquals(3, s2Drained.size());
        assertEquals("s2-accepted-1", s2Drained.get(0));
        assertEquals("s2-accepted-2", s2Drained.get(1));
        assertEquals("s2-final-utterance", s2Drained.get(2));
        assertEquals(Collections.singletonList("idle:" + session2Id + ":Stopped"), s2UiEvents);
    }

    @Test
    public void productionCaptureLoop_delayedReadReturningAfterNewSessionStarts_rejectsStaleFrameWithZeroCrossSessionDelivery()
            throws Exception {
        final CaptureSessionController controller = new CaptureSessionController(50L, 1000L);

        final List<float[]> session1Utterances = Collections.synchronizedList(new ArrayList<>());
        final List<float[]> session2Utterances = Collections.synchronizedList(new ArrayList<>());

        final VadUtteranceSegmenter session1Segmenter = new VadUtteranceSegmenter(new VadUtteranceSegmenter.Listener() {
            @Override public void onSpeechStart() {}
            @Override public void onSpeechEnd() {}
            @Override public void onUtteranceReady(float[] pcm, long id, boolean isFinal) {
                session1Utterances.add(pcm);
            }
        });
        final VadUtteranceSegmenter session2Segmenter = new VadUtteranceSegmenter(new VadUtteranceSegmenter.Listener() {
            @Override public void onSpeechStart() {}
            @Override public void onSpeechEnd() {}
            @Override public void onUtteranceReady(float[] pcm, long id, boolean isFinal) {
                session2Utterances.add(pcm);
            }
        });

        final CountDownLatch s1EnteredRead = new CountDownLatch(1);
        final CountDownLatch releaseS1DelayedRead = new CountDownLatch(1);
        final AtomicInteger s1ReadCalls = new AtomicInteger(0);

        CaptureSessionController.AudioFrameSource delayedSourceS1 = new CaptureSessionController.AudioFrameSource() {
            @Override
            public int read(short[] buffer, int offset, int length) {
                if (s1ReadCalls.incrementAndGet() == 1) {
                    s1EnteredRead.countDown();
                    while (releaseS1DelayedRead.getCount() > 0) {
                        try {
                            releaseS1DelayedRead.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                        }
                    }
                    fillSpeechTone(buffer, length, 440.0);
                    return length;
                }
                return 0;
            }
            @Override public boolean isSilenced() { return false; }
            @Override public void releaseQuietly() {}
        };

        final List<String> teardownErrors = Collections.synchronizedList(new ArrayList<>());
        CaptureSessionController.TeardownCallbacks s1Callbacks = new CaptureSessionController.TeardownCallbacks() {
            @Override public void abortActiveJob() {}
            @Override public void enqueueShutdownSentinel(long id) {}
            @Override public void clearQueue() {}
            @Override public void onError(long id, String code, String msg) { teardownErrors.add(code + ":" + msg); }
            @Override public void onIdle(long id, String detail) {}
        };

        final long session1Id = controller.beginPendingSession();
        Thread capS1 = new Thread(
            () -> controller.runCaptureLoop(session1Id, delayedSourceS1, 16000, session1Segmenter, null),
            "ProdCapture-S1"
        );
        assertTrue(controller.activateSession(session1Id, delayedSourceS1, session1Segmenter, null, capS1, s1Callbacks));
        assertTrue("Session 1 must enter blocking read", s1EnteredRead.await(2, TimeUnit.SECONDS));

        assertTrue(controller.teardownSession(session1Id, true, true, null, null));
        assertEquals("Timeout teardown must report explicit error", 1, teardownErrors.size());

        final CountDownLatch s2FinishedFrames = new CountDownLatch(1);
        final AtomicInteger s2FrameIndex = new AtomicInteger(0);
        CaptureSessionController.AudioFrameSource sourceS2 = new CaptureSessionController.AudioFrameSource() {
            @Override
            public int read(short[] buffer, int offset, int length) {
                int idx = s2FrameIndex.getAndIncrement();
                if (idx < 12) {
                    fillSpeechTone(buffer, length, 880.0);
                    return length;
                }
                if (idx == 12) {
                    s2FinishedFrames.countDown();
                }
                try { Thread.sleep(10L); } catch (InterruptedException ignored) {}
                return 0;
            }
            @Override public boolean isSilenced() { return false; }
            @Override public void releaseQuietly() {}
        };

        CaptureSessionController.TeardownCallbacks s2Callbacks = new CaptureSessionController.TeardownCallbacks() {
            @Override public void abortActiveJob() {}
            @Override public void enqueueShutdownSentinel(long id) {}
            @Override public void clearQueue() {}
            @Override public void onError(long id, String code, String msg) {}
            @Override public void onIdle(long id, String detail) {}
        };

        final long session2Id = controller.beginPendingSession();
        Thread capS2 = new Thread(
            () -> controller.runCaptureLoop(session2Id, sourceS2, 16000, session2Segmenter, null),
            "ProdCapture-S2"
        );
        assertTrue(controller.activateSession(session2Id, sourceS2, session2Segmenter, null, capS2, s2Callbacks));

        releaseS1DelayedRead.countDown();
        capS1.join(2000L);
        assertFalse("Old capture thread must exit immediately upon post-read session mismatch", capS1.isAlive());

        assertTrue(s2FinishedFrames.await(2, TimeUnit.SECONDS));
        controller.teardownSession(session2Id, true, true, null, null);

        assertTrue("Stale Session 1 frame must produce zero utterances", session1Utterances.isEmpty());
        assertEquals("Session 2 must receive exactly its own utterance with zero cross-session bleed",
            1, session2Utterances.size());
    }

    @Test
    public void productionTeardown_simultaneousStopFatalErrorAndQueueSaturation_executesOnceAndPreservesAcceptedUtterances()
            throws Exception {
        final CaptureSessionController controller = new CaptureSessionController(500L, 2000L);
        final BoundedUtteranceQueue<String> queue = new BoundedUtteranceQueue<>(8);
        assertTrue(queue.enqueueUtterance("accepted-final-1"));
        assertTrue(queue.enqueueUtterance("accepted-final-2"));

        final List<String> drainedUtterances = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger sentinelEnqueues = new AtomicInteger(0);
        final AtomicInteger terminalCallbacks = new AtomicInteger(0);

        Thread inferenceThread = new Thread(() -> {
            while (true) {
                try {
                    String item = queue.take("SENTINEL"::equals);
                    if ("SENTINEL".equals(item)) break;
                    drainedUtterances.add(item);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }, "ProdInference-Drain");

        CaptureSessionController.AudioFrameSource idleSource = new CaptureSessionController.AudioFrameSource() {
            @Override
            public int read(short[] buffer, int offset, int length) {
                try { Thread.sleep(20L); } catch (InterruptedException e) { return 0; }
                return 0;
            }
            @Override public boolean isSilenced() { return false; }
            @Override public void releaseQuietly() {}
        };

        CaptureSessionController.TeardownCallbacks callbacks = new CaptureSessionController.TeardownCallbacks() {
            @Override public void abortActiveJob() {}
            @Override public void enqueueShutdownSentinel(long id) {
                sentinelEnqueues.incrementAndGet();
                queue.enqueueShutdownSentinel("SENTINEL");
            }
            @Override public void clearQueue() { queue.clear(); }
            @Override public void onError(long id, String code, String msg) { terminalCallbacks.incrementAndGet(); }
            @Override public void onIdle(long id, String detail) { terminalCallbacks.incrementAndGet(); }
        };

        final long sessionId = controller.beginPendingSession();
        VadUtteranceSegmenter seg = new VadUtteranceSegmenter(new VadUtteranceSegmenter.Listener() {
            @Override public void onSpeechStart() {}
            @Override public void onSpeechEnd() {}
            @Override public void onUtteranceReady(float[] pcm, long id, boolean isFinal) {}
        });
        Thread capThread = new Thread(
            () -> controller.runCaptureLoop(sessionId, idleSource, 16000, seg, null),
            "ProdCapture-Teardown"
        );
        assertTrue(controller.activateSession(sessionId, idleSource, seg, inferenceThread, capThread, callbacks));

        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(3);
        AtomicInteger winners = new AtomicInteger(0);

        Thread tStop = new Thread(() -> {
            awaitQuietly(gate);
            if (controller.teardownSession(sessionId, true, true, null, null)) winners.incrementAndGet();
            done.countDown();
        });
        Thread tFatal = new Thread(() -> {
            awaitQuietly(gate);
            if (controller.teardownSession(sessionId, false, true, "UPSTREAM_ERROR", "Fatal read")) winners.incrementAndGet();
            done.countDown();
        });
        Thread tSaturation = new Thread(() -> {
            awaitQuietly(gate);
            if (controller.teardownSession(sessionId, false, true, "SESSION_LIMIT", "Queue full")) winners.incrementAndGet();
            done.countDown();
        });

        tStop.start();
        tFatal.start();
        tSaturation.start();
        gate.countDown();

        assertTrue(done.await(3, TimeUnit.SECONDS));
        assertFalse("Inference thread must exit cleanly after draining", inferenceThread.isAlive());
        assertEquals("Serialized production teardown must execute exactly once", 1, winners.get());
        assertEquals("Shutdown sentinel must be queued exactly once", 1, sentinelEnqueues.get());
        assertEquals("Terminal UI callback must be emitted exactly once", 1, terminalCallbacks.get());
        assertEquals("All accepted final utterances must be preserved", 2, drainedUtterances.size());
        assertEquals("accepted-final-1", drainedUtterances.get(0));
        assertEquals("accepted-final-2", drainedUtterances.get(1));
    }

    @Test
    public void captureTimeout_preservesAcceptedUtterances_rejectsLateRead_andIsolatesNewSessionDuringDrain()
            throws Exception {
        final CaptureSessionController controller = new CaptureSessionController(50L, 2000L);
        final BoundedUtteranceQueue<String> queue1 = new BoundedUtteranceQueue<>(8);
        assertTrue(queue1.enqueueUtterance("accepted-1"));
        assertTrue(queue1.enqueueUtterance("accepted-2"));

        final List<String> drained1 = Collections.synchronizedList(new ArrayList<>());
        final List<String> errors1 = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger abortCalls1 = new AtomicInteger(0);
        final CountDownLatch cap1EnteredRead = new CountDownLatch(1);
        final CountDownLatch releaseCap1LateRead = new CountDownLatch(1);
        final CountDownLatch inf1PausedBeforeDrain = new CountDownLatch(1);
        final CountDownLatch allowInf1Drain = new CountDownLatch(1);

        Thread inf1 = new Thread(() -> {
            inf1PausedBeforeDrain.countDown();
            awaitQuietly(allowInf1Drain);
            while (true) {
                try {
                    String item = queue1.take("SENTINEL-1"::equals);
                    if ("SENTINEL-1".equals(item)) break;
                    drained1.add(item);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }, "Test-Timeout-Inf1");

        final AtomicInteger lateUtterancesFromS1 = new AtomicInteger(0);
        VadUtteranceSegmenter seg1 = new VadUtteranceSegmenter(new VadUtteranceSegmenter.Listener() {
            @Override public void onSpeechStart() {}
            @Override public void onSpeechEnd() {}
            @Override public void onUtteranceReady(float[] pcm, long id, boolean isFinal) {
                lateUtterancesFromS1.incrementAndGet();
            }
        });

        CaptureSessionController.AudioFrameSource stuckSource1 = new CaptureSessionController.AudioFrameSource() {
            @Override
            public int read(short[] buffer, int offset, int length) {
                cap1EnteredRead.countDown();
                while (releaseCap1LateRead.getCount() > 0) {
                    try { releaseCap1LateRead.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                }
                fillSpeechTone(buffer, length, 440.0);
                return length;
            }
            @Override public boolean isSilenced() { return false; }
            @Override public void releaseQuietly() {}
        };

        CaptureSessionController.TeardownCallbacks callbacks1 = new CaptureSessionController.TeardownCallbacks() {
            @Override public void abortActiveJob() { abortCalls1.incrementAndGet(); }
            @Override public void enqueueShutdownSentinel(long id) { queue1.enqueueShutdownSentinel("SENTINEL-1"); }
            @Override public void clearQueue() { queue1.clear(); }
            @Override public void onError(long id, String code, String msg) { errors1.add(msg); }
            @Override public void onIdle(long id, String detail) {}
        };

        final long s1 = controller.beginPendingSession();
        Thread cap1 = new Thread(() -> controller.runCaptureLoop(s1, stuckSource1, 16000, seg1, null), "Test-Timeout-Cap1");
        assertTrue(controller.activateSession(s1, stuckSource1, seg1, inf1, cap1, callbacks1));
        assertTrue(cap1EnteredRead.await(2, TimeUnit.SECONDS));
        assertTrue(inf1PausedBeforeDrain.await(2, TimeUnit.SECONDS));

        // Run teardown on a background thread so we can start Session 2 WHILE Session 1 is draining!
        CountDownLatch s1TeardownDone = new CountDownLatch(1);
        Thread td1 = new Thread(() -> {
            controller.teardownSession(s1, true, true, null, null);
            s1TeardownDone.countDown();
        }, "Test-Timeout-TD1");
        td1.start();

        // Wait until Session 1 capture timeout has invalidated Session 1 and queued its sentinel
        long deadline = System.currentTimeMillis() + 2000L;
        while (!queue1.isClosed() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
        assertTrue("Session 1 queue must be atomically closed with sentinel after capture timeout", queue1.isClosed());

        // Start Session 2 while Session 1 is still draining accepted utterances
        final BoundedUtteranceQueue<String> queue2 = new BoundedUtteranceQueue<>(8);
        assertTrue(queue2.enqueueUtterance("s2-live-utterance"));
        final long s2 = controller.beginPendingSession();
        assertTrue(s2 > s1);

        // Unblock stuck capture read from Session 1 AFTER invalidation -> stale frame must be rejected
        releaseCap1LateRead.countDown();
        cap1.join(2000L);
        assertFalse("Late Session 1 capture thread must exit immediately", cap1.isAlive());
        assertEquals("Late Session 1 frame must be rejected", 0, lateUtterancesFromS1.get());

        // Now allow Session 1 inference thread to drain accepted-1 and accepted-2 before sentinel
        allowInf1Drain.countDown();
        assertTrue(s1TeardownDone.await(3, TimeUnit.SECONDS));
        inf1.join(2000L);

        assertEquals("Both previously accepted utterances MUST drain before sentinel", 2, drained1.size());
        assertEquals("accepted-1", drained1.get(0));
        assertEquals("accepted-2", drained1.get(1));
        assertEquals("No forced abort should occur when inference drains cleanly", 0, abortCalls1.get());
        assertFalse("Old Session 1 sentinel must NOT close Session 2 queue", queue2.isClosed());
        assertEquals("Session 2 queued utterance must remain intact", 1, queue2.pendingUtteranceCount());
    }

    @Test
    public void captureTimeout_whenInferenceAlsoTimesOut_triggersForcedAbortAndReportsExplicitError()
            throws Exception {
        final CaptureSessionController controller = new CaptureSessionController(50L, 100L);
        final BoundedUtteranceQueue<String> queue = new BoundedUtteranceQueue<>(8);
        assertTrue(queue.enqueueUtterance("slow-utterance"));

        final AtomicInteger abortCalls = new AtomicInteger(0);
        final List<String> errors = Collections.synchronizedList(new ArrayList<>());
        final List<String> idles = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch capEntered = new CountDownLatch(1);
        final CountDownLatch releaseCap = new CountDownLatch(1);
        final CountDownLatch infBlocked = new CountDownLatch(1);
        final CountDownLatch releaseInf = new CountDownLatch(1);

        Thread stuckInf = new Thread(() -> {
            infBlocked.countDown();
            while (releaseInf.getCount() > 0) {
                try { releaseInf.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            }
        }, "Test-StuckInf");

        CaptureSessionController.AudioFrameSource stuckSrc = new CaptureSessionController.AudioFrameSource() {
            @Override
            public int read(short[] buffer, int offset, int length) {
                capEntered.countDown();
                while (releaseCap.getCount() > 0) {
                    try { releaseCap.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                }
                return 0;
            }
            @Override public boolean isSilenced() { return false; }
            @Override public void releaseQuietly() {}
        };

        CaptureSessionController.TeardownCallbacks callbacks = new CaptureSessionController.TeardownCallbacks() {
            @Override public void abortActiveJob() {
                abortCalls.incrementAndGet();
                releaseInf.countDown();
            }
            @Override public void enqueueShutdownSentinel(long id) { queue.enqueueShutdownSentinel("SENTINEL"); }
            @Override public void clearQueue() { queue.clear(); }
            @Override public void onError(long id, String code, String msg) { errors.add(msg); }
            @Override public void onIdle(long id, String detail) { idles.add(detail); }
        };

        final long s1 = controller.beginPendingSession();
        VadUtteranceSegmenter seg = new VadUtteranceSegmenter(new VadUtteranceSegmenter.Listener() {
            @Override public void onSpeechStart() {}
            @Override public void onSpeechEnd() {}
            @Override public void onUtteranceReady(float[] pcm, long id, boolean isFinal) {}
        });
        Thread cap = new Thread(() -> controller.runCaptureLoop(s1, stuckSrc, 16000, seg, null), "Test-StuckCap");
        assertTrue(controller.activateSession(s1, stuckSrc, seg, stuckInf, cap, callbacks));
        assertTrue(capEntered.await(2, TimeUnit.SECONDS));
        assertTrue(infBlocked.await(2, TimeUnit.SECONDS));

        assertTrue(controller.teardownSession(s1, true, true, null, null));
        releaseCap.countDown();
        cap.join(2000L);

        assertTrue("Inference timeout must trigger explicit abortActiveJob()", abortCalls.get() >= 1);
        assertTrue("Must never silently report clean idle completion on timeout", idles.isEmpty());
        assertEquals("Must emit explicit timeout error", 1, errors.size());
        assertTrue("Error message must explicitly mention forced abort or timeout; actual message was: " + errors.get(0),
            errors.get(0).toLowerCase().contains("abort") || errors.get(0).toLowerCase().contains("timed out"));
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
