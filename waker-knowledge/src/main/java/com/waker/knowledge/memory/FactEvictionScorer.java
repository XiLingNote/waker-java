package com.waker.knowledge.memory;

import com.waker.storage.memory.MemoryRecord;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;

/**
 * Computes half-life exponential decay scores for DeerMem long-term memory facts
 * and selects the lowest-scoring stale facts for capacity eviction.
 */
public final class FactEvictionScorer {

    public static final double DEFAULT_HALF_LIFE_DAYS = 30.0;
    private static final double MILLIS_PER_DAY = 86_400_000.0;
    private static final double LN_2 = Math.log(2.0);

    private FactEvictionScorer() {}

    /**
     * Computes {@code (confidence + correctionBoost) * exp(-ln(2) * ageDays / halfLifeDays)}
     * relative to {@code lastAccessedAt}.
     */
    public static double score(MemoryRecord record, Instant now) {
        return score(record, now, DEFAULT_HALF_LIFE_DAYS);
    }

    public static double score(MemoryRecord record, Instant now, double defaultHalfLifeDays) {
        if (record == null) {
            return 0.0;
        }
        Instant refTime = now == null ? Instant.now() : now;
        Instant lastAccess = resolveLastAccess(record, refTime);
        double ageMillis = Math.max(0.0, Duration.between(lastAccess, refTime).toMillis());
        double ageDays = ageMillis / MILLIS_PER_DAY;
        double fallbackHalfLife = defaultHalfLifeDays > 0.0 ? defaultHalfLifeDays : DEFAULT_HALF_LIFE_DAYS;
        double halfLife = record.halfLifeDays() > 0.0 ? record.halfLifeDays() : fallbackHalfLife;

        double decay = Math.exp(-LN_2 * ageDays / halfLife);
        double baseWeight = Math.max(0.0, record.confidence()) + Math.max(0.0, record.correctionBoost());
        return baseWeight * decay;
    }

    /**
     * Selects lowest-scoring (and oldest on ties) memory IDs to evict when count exceeds {@code maxCapacity}.
     */
    public static List<String> selectEvictionIds(List<MemoryRecord> records, int maxCapacity, Instant now) {
        return selectEvictionIds(records, maxCapacity, now, DEFAULT_HALF_LIFE_DAYS);
    }

    public static List<String> selectEvictionIds(
            List<MemoryRecord> records, int maxCapacity, Instant now, double defaultHalfLifeDays) {
        if (records == null || maxCapacity <= 0 || records.size() <= maxCapacity) {
            return List.of();
        }
        Instant refTime = now == null ? Instant.now() : now;
        int excess = records.size() - maxCapacity;
        return records.stream()
                .sorted(Comparator.comparingDouble((MemoryRecord r) -> score(r, refTime, defaultHalfLifeDays))
                        .thenComparing(r -> resolveLastAccess(r, refTime))
                        .thenComparing(r -> r.id() == null ? "" : r.id()))
                .limit(excess)
                .map(MemoryRecord::id)
                .toList();
    }

    private static Instant resolveLastAccess(MemoryRecord record, Instant fallback) {
        if (record.lastAccessedAt() != null) {
            return record.lastAccessedAt();
        }
        if (record.updatedAt() != null) {
            return record.updatedAt();
        }
        if (record.createdAt() != null) {
            return record.createdAt();
        }
        return fallback;
    }
}
