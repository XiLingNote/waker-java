package com.waker.sandbox;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Virtual-thread-safe bounded byte collector backing stdout/stderr truncation in sandboxes.
 */
final class BoundedByteBuffer {

    private final int maxBytes;
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    private final ReentrantLock lock = new ReentrantLock();

    BoundedByteBuffer(int maxBytes) {
        this.maxBytes = maxBytes;
    }

    void append(byte[] data, int offset, int length) {
        if (data == null || length <= 0) {
            return;
        }
        lock.lock();
        try {
            int remaining = (maxBytes + 1) - buffer.size();
            if (remaining > 0) {
                buffer.write(data, offset, Math.min(remaining, length));
            }
        } finally {
            lock.unlock();
        }
    }

    Utf8ByteTruncator.TruncationResult toTruncatedResult() {
        byte[] raw;
        lock.lock();
        try {
            raw = buffer.toByteArray();
        } finally {
            lock.unlock();
        }
        return Utf8ByteTruncator.truncate(raw, maxBytes);
    }
}
