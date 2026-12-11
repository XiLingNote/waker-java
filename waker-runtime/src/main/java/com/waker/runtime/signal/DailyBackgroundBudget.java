package com.waker.runtime.signal;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Thread-safe, lock-free daily (UTC) quota tracker preventing background proactive signal scoring
 * from exhausting LLM budgets.
 */
public final class DailyBackgroundBudget {

    private final ConcurrentHashMap<LocalDate, AtomicInteger> dailyUsage = new ConcurrentHashMap<>();
    private final Clock clock;

    public DailyBackgroundBudget() {
        this(Clock.systemUTC());
    }

    public DailyBackgroundBudget(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Atomically reserves one background LLM scoring slot for the current UTC day if below {@code dailyLimit}.
     *
     * @return {@code true} if reserved; {@code false} if daily quota has been reached or {@code dailyLimit <= 0}.
     */
    public boolean tryConsume(int dailyLimit) {
        if (dailyLimit <= 0) {
            return false;
        }
        LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        cleanupStaleDays(today);
        AtomicInteger counter = dailyUsage.computeIfAbsent(today, key -> new AtomicInteger(0));
        AtomicBoolean reserved = new AtomicBoolean(false);
        counter.updateAndGet(current -> {
            if (current >= dailyLimit) {
                reserved.set(false);
                return current;
            }
            reserved.set(true);
            return current + 1;
        });
        return reserved.get();
    }

    public int currentUsage() {
        LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        AtomicInteger counter = dailyUsage.get(today);
        return counter == null ? 0 : counter.get();
    }

    public int remaining(int dailyLimit) {
        if (dailyLimit <= 0) {
            return 0;
        }
        return Math.max(0, dailyLimit - currentUsage());
    }

    private void cleanupStaleDays(LocalDate today) {
        if (dailyUsage.size() > 7) {
            dailyUsage.keySet().removeIf(day -> day.isBefore(today.minusDays(2)));
        }
    }
}
