package com.waker.common.limiter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.waker.common.error.WakerException;
import org.junit.jupiter.api.Test;

class PriorityLlmLimiterTest {

    @Test
    void acquireAndReleaseForegroundPermit() {
        PriorityLlmLimiter limiter = new PriorityLlmLimiter(2);
        assertEquals(2, limiter.availablePermits());
        try (PriorityLlmLimiter.Permit ignored = limiter.acquire(PriorityLlmLimiter.Priority.FOREGROUND, 500)) {
            assertEquals(1, limiter.availablePermits());
        }
        assertEquals(2, limiter.availablePermits());
    }

    @Test
    void backgroundDefersWhenPoolExhausted() {
        PriorityLlmLimiter limiter = new PriorityLlmLimiter(1);
        try (PriorityLlmLimiter.Permit ignored = limiter.acquire(PriorityLlmLimiter.Priority.FOREGROUND, 500)) {
            assertThrows(WakerException.class, () -> limiter.acquire(PriorityLlmLimiter.Priority.BACKGROUND, 60));
        }
        assertEquals(1, limiter.availablePermits());
    }
}
