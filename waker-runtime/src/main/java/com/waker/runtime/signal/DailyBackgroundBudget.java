package com.waker.runtime.signal;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Thread-safe, lock-free daily (UTC) quota tracker preventing background proactive signal scoring
 * from exhausting LLM budgets.
 */
public final class DailyBackgroundBudget {

    private final ConcurrentHashMap<LocalDate, AtomicInteger> dailyUsage = new ConcurrentHashMap<>();
    private final Clock clock;
    private final Function<LocalDate, Integer> persistedUsageLoader;

    public DailyBackgroundBudget() {
        this(Clock.systemUTC(), null);
    }

    public DailyBackgroundBudget(Clock clock) {
        this(clock, null);
    }

    public DailyBackgroundBudget(Clock clock, Function<LocalDate, Integer> persistedUsageLoader) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.persistedUsageLoader = persistedUsageLoader;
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
        AtomicInteger counter = counterForDay(today);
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
        return counterForDay(today).get();
    }

    private AtomicInteger counterForDay(LocalDate day) {
        AtomicInteger existing = dailyUsage.get(day);
        if (existing != null) {
            return existing;
        }
        int seed = 0;
        if (persistedUsageLoader != null) {
            try {
                Integer loaded = persistedUsageLoader.apply(day);
                if (loaded != null && loaded > 0) {
                    seed = loaded;
                }
            } catch (Exception ignored) {
                // Fall back to in-memory zero baseline if database is temporarily unavailable
            }
        }
        final int initialSeed = seed;
        return dailyUsage.computeIfAbsent(day, ignored -> new AtomicInteger(initialSeed));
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
