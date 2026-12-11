package com.waker.common.limiter;

import com.waker.common.error.WakerException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Priority-aware LLM concurrency limiter protecting shared API key pools.
 * Foreground interactive requests can pre-empt background proactive tasks.
 */
public final class PriorityLlmLimiter {

    public enum Priority {
        FOREGROUND,
        BACKGROUND
    }

    public interface Permit extends AutoCloseable {
        @Override
        void close();
    }

    private final Semaphore semaphore;
    private final AtomicInteger waitingForeground = new AtomicInteger(0);

    public PriorityLlmLimiter(int maxConcurrentCalls) {
        if (maxConcurrentCalls < 1) {
            throw new IllegalArgumentException("maxConcurrentCalls must be >= 1");
        }
        this.semaphore = new Semaphore(maxConcurrentCalls, true);
    }

    public Permit acquire(Priority priority, long timeoutMillis) {
        if (priority == Priority.FOREGROUND) {
            return acquireForeground(timeoutMillis);
        }
        return acquireBackground(timeoutMillis);
    }

    private Permit acquireForeground(long timeoutMillis) {
        waitingForeground.incrementAndGet();
        try {
            if (!semaphore.tryAcquire(timeoutMillis, TimeUnit.MILLISECONDS)) {
                throw new WakerException("LLM_CONCURRENCY_TIMEOUT", "Foreground LLM concurrency limit reached");
            }
            return semaphore::release;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new WakerException("LLM_INTERRUPTED", "Interrupted while waiting for LLM permit", ex);
        } finally {
            waitingForeground.decrementAndGet();
        }
    }

    private Permit acquireBackground(long timeoutMillis) {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMillis));
        while (true) {
            if (waitingForeground.get() == 0 && semaphore.tryAcquire()) {
                return semaphore::release;
            }
            if (System.nanoTime() >= deadlineNanos) {
                throw new WakerException(
                        "LLM_BACKGROUND_DEFERRED", "Background LLM task deferred due to foreground load");
            }
            try {
                TimeUnit.MILLISECONDS.sleep(20);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new WakerException("LLM_INTERRUPTED", "Interrupted while waiting for background LLM permit", ex);
            }
        }
    }

    public int availablePermits() {
        return semaphore.availablePermits();
    }
}
