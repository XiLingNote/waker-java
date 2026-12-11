package com.waker.sandbox;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Shared virtual-thread-safe keyed {@link ReentrantLock} registry with automatic reference-counted cleanup.
 */
final class KeyedLockRegistry {

    private final ConcurrentHashMap<String, RefCountedLock> locks = new ConcurrentHashMap<>();

    <T> T withLock(String key, Supplier<T> operation) {
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(operation, "operation must not be null");
        RefCountedLock entry = locks.compute(key, (k, existing) -> {
            RefCountedLock target = existing != null ? existing : new RefCountedLock();
            target.refs.incrementAndGet();
            return target;
        });
        entry.lock.lock();
        try {
            return operation.get();
        } finally {
            entry.lock.unlock();
            if (entry.refs.decrementAndGet() == 0) {
                locks.computeIfPresent(
                        key, (k, existing) -> (existing == entry && existing.refs.get() == 0) ? null : existing);
            }
        }
    }

    int activeLockCount() {
        return locks.size();
    }

    private static final class RefCountedLock {
        final ReentrantLock lock = new ReentrantLock();
        final AtomicInteger refs = new AtomicInteger(0);
    }
}
