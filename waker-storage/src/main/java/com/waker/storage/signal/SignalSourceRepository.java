package com.waker.storage.signal;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Repository contract for proactive signal sources ({@code signal_sources}).
 */
public interface SignalSourceRepository {

    void create(SignalSourceRecord record);

    Optional<SignalSourceRecord> findById(String id);

    Optional<SignalSourceRecord> findByIdAndUser(String id, String userId);

    List<SignalSourceRecord> listByProject(String projectId, String userId);

    List<SignalSourceRecord> listEnabled();

    int update(
            String id,
            String userId,
            String name,
            String endpointUrl,
            String configJson,
            String cronExpr,
            String employeeId,
            boolean enabled);

    int updatePollState(String id, Instant lastPolledAt, String lastFingerprint);

    int deleteByIdAndUser(String id, String userId);
}
