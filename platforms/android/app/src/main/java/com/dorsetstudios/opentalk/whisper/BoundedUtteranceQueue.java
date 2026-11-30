// Copyright (c) 2026. All rights reserved.
package com.dorsetstudios.opentalk.whisper;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Thread-safe bounded utterance queue with explicit backpressure and atomic
 * close-on-sentinel semantics (Stage 1.3).
 *
 * Guarantees:
 * - Accepted utterances are NEVER silently overwritten or dropped.
 * - When pending utterances reach maxCapacity, enqueueUtterance() returns false
 *   so callers can fail capture explicitly instead of growing PCM heap without bound.
 * - enqueueShutdownSentinel() atomically marks the queue closed and appends the sentinel
 *   even under 100% saturation, guaranteeing that NO late utterance can EVER be inserted
 *   behind the shutdown sentinel while preserving all already-accepted utterances.
 */
public final class BoundedUtteranceQueue<T> {
    public static final int DEFAULT_MAX_CAPACITY = 8;

    private final int maxCapacity;
    private final Deque<T> items = new ArrayDeque<>();
    private int pendingUtterances = 0;
    private boolean closed = false;

    public BoundedUtteranceQueue() {
        this(DEFAULT_MAX_CAPACITY);
    }

    public BoundedUtteranceQueue(int maxCapacity) {
        if (maxCapacity < 1) {
            throw new IllegalArgumentException("maxCapacity must be >= 1");
        }
        this.maxCapacity = maxCapacity;
    }

    public int getMaxCapacity() {
        return maxCapacity;
    }

    public synchronized boolean isClosed() {
        return closed;
    }

    public synchronized boolean enqueueUtterance(T item) {
        if (item == null || closed) return false;
        if (pendingUtterances >= maxCapacity) {
            return false;
        }
        items.addLast(item);
        pendingUtterances++;
        notifyAll();
        return true;
    }

    /**
     * Atomically closes the queue to any further utterances and appends the shutdown
     * sentinel even when pendingUtterances == maxCapacity.
     */
    public synchronized void enqueueShutdownSentinel(T sentinel) {
        if (sentinel == null) return;
        closed = true;
        items.addLast(sentinel);
        notifyAll();
    }

    public synchronized T take(java.util.function.Predicate<T> isSentinel) throws InterruptedException {
        while (items.isEmpty()) {
            wait();
        }
        T item = items.removeFirst();
        if (isSentinel == null || !isSentinel.test(item)) {
            if (pendingUtterances > 0) {
                pendingUtterances--;
            }
        }
        return item;
    }

    public synchronized void clearAndReopen() {
        items.clear();
        pendingUtterances = 0;
        closed = false;
        notifyAll();
    }

    public synchronized void clear() {
        items.clear();
        pendingUtterances = 0;
        notifyAll();
    }

    public synchronized int pendingUtteranceCount() {
        return pendingUtterances;
    }

    public synchronized int totalSize() {
        return items.size();
    }
}
