// Copyright (c) 2026. All rights reserved.
package com.dorsetstudios.opentalk.whisper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/**
 * Production JVM unit tests for BoundedUtteranceQueue.java (Stage 1.3):
 * verifies saturation rejection without silent drops, guaranteed shutdown-sentinel delivery
 * under 100% saturation, atomic close-on-sentinel preventing late utterances behind sentinel,
 * and multi-threaded concurrent producer/stopper/consumer shutdown safety.
 */
public class BoundedUtteranceQueueTest {

    private static final class TestItem {
        final int id;
        final boolean sentinel;
        TestItem(int id, boolean sentinel) {
            this.id = id;
            this.sentinel = sentinel;
        }
    }

    @Test
    public void queueSaturation_rejectsExcessWithoutDroppingAcceptedUtterances() throws Exception {
        BoundedUtteranceQueue<TestItem> q = new BoundedUtteranceQueue<>(3);
        assertTrue(q.enqueueUtterance(new TestItem(1, false)));
        assertTrue(q.enqueueUtterance(new TestItem(2, false)));
        assertTrue(q.enqueueUtterance(new TestItem(3, false)));
        assertEquals(3, q.pendingUtteranceCount());

        assertFalse(q.enqueueUtterance(new TestItem(4, false)));
        assertEquals(3, q.pendingUtteranceCount());

        assertEquals(1, q.take(i -> i.sentinel).id);
        assertEquals(2, q.take(i -> i.sentinel).id);
        assertEquals(3, q.take(i -> i.sentinel).id);
        assertEquals(0, q.pendingUtteranceCount());
    }

    @Test
    public void shutdownSentinel_acceptedUnderFullSaturationAndDrainsPendingJobs() throws Exception {
        BoundedUtteranceQueue<TestItem> q = new BoundedUtteranceQueue<>(2);
        assertTrue(q.enqueueUtterance(new TestItem(10, false)));
        assertTrue(q.enqueueUtterance(new TestItem(20, false)));
        assertFalse(q.enqueueUtterance(new TestItem(30, false)));

        q.enqueueShutdownSentinel(new TestItem(-1, true));
        assertTrue(q.isClosed());
        assertEquals(3, q.totalSize());

        List<Integer> drained = new ArrayList<>();
        CountDownLatch finished = new CountDownLatch(1);
        Thread consumer = new Thread(() -> {
            try {
                while (true) {
                    TestItem item = q.take(i -> i.sentinel);
                    if (item.sentinel) break;
                    drained.add(item.id);
                }
            } catch (InterruptedException ignored) {
            } finally {
                finished.countDown();
            }
        });
        consumer.start();

        assertTrue("Consumer must drain accepted items and exit deterministically", finished.await(3, TimeUnit.SECONDS));
        assertEquals(2, drained.size());
        assertEquals(Integer.valueOf(10), drained.get(0));
        assertEquals(Integer.valueOf(20), drained.get(1));
    }

    @Test
    public void enqueueAfterShutdownSentinel_rejectedNeverInsertedBehindSentinel() throws Exception {
        BoundedUtteranceQueue<TestItem> q = new BoundedUtteranceQueue<>(4);
        assertTrue(q.enqueueUtterance(new TestItem(1, false)));
        q.enqueueShutdownSentinel(new TestItem(-1, true));

        // Late utterance after sentinel MUST be rejected
        assertFalse("Late utterance must never be inserted behind sentinel", q.enqueueUtterance(new TestItem(2, false)));
        assertEquals(2, q.totalSize());
        assertEquals(1, q.take(i -> i.sentinel).id);
        assertTrue(q.take(i -> i.sentinel).sentinel);
        assertEquals(0, q.totalSize());

        // Reopen allows next session to enqueue cleanly
        q.clearAndReopen();
        assertFalse(q.isClosed());
        assertTrue(q.enqueueUtterance(new TestItem(3, false)));
    }

    @Test
    public void concurrentProducerAndShutdownSentinel_preservesAcceptedAndTerminatesCleanly() throws Exception {
        BoundedUtteranceQueue<TestItem> q = new BoundedUtteranceQueue<>(8);
        AtomicInteger acceptedCount = new AtomicInteger(0);
        AtomicInteger consumedCount = new AtomicInteger(0);
        AtomicBoolean stopProducer = new AtomicBoolean(false);
        CountDownLatch consumerDone = new CountDownLatch(1);

        Thread consumer = new Thread(() -> {
            try {
                while (true) {
                    TestItem item = q.take(i -> i.sentinel);
                    if (item.sentinel) break;
                    consumedCount.incrementAndGet();
                    Thread.sleep(5L);
                }
            } catch (InterruptedException ignored) {
            } finally {
                consumerDone.countDown();
            }
        });

        Thread producer = new Thread(() -> {
            int id = 1;
            while (!stopProducer.get() && id <= 40) {
                if (q.enqueueUtterance(new TestItem(id, false))) {
                    acceptedCount.incrementAndGet();
                    id++;
                }
                try {
                    Thread.sleep(2L);
                } catch (InterruptedException e) {
                    break;
                }
            }
        });

        consumer.start();
        producer.start();
        Thread.sleep(30L);

        // Stopper closes queue atomically with sentinel while producer may still be racing
        stopProducer.set(true);
        q.enqueueShutdownSentinel(new TestItem(-1, true));
        producer.join(1000L);

        assertTrue("Consumer must drain all accepted items and exit cleanly", consumerDone.await(3, TimeUnit.SECONDS));
        assertEquals("Every accepted utterance must be drained without silent loss", acceptedCount.get(), consumedCount.get());
        assertEquals("Zero late items may remain behind sentinel", 0, q.totalSize());
    }
}
