package com.waker.storage.signal;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Repository contract for deduplicated signal events ({@code signal_events}).
 */
public interface SignalEventRepository {

    /**
     * Atomically inserts a signal event if no row exists with the same {@code (sourceId, contentHash)}.
     *
     * @return {@code true} if inserted as a new signal event; {@code false} if deduplicated as a duplicate.
     */
    boolean insertIfAbsent(SignalEventRecord record);

    boolean existsBySourceAndHash(String sourceId, String contentHash);

    Optional<SignalEventRecord> findById(String id);

    Optional<SignalEventRecord> findBySourceAndHash(String sourceId, String contentHash);

    List<SignalEventRecord> listBySource(String sourceId, int limit, int offset);

    List<SignalEventRecord> listByGateDecision(String gateDecision, int limit);

    int updateGateResult(
            String id,
            Double relevanceScore,
            String gateDecision,
            String gateReason,
            String sessionId,
            String employeeId,
            Instant processedAt);

    int deleteById(String id);
}
