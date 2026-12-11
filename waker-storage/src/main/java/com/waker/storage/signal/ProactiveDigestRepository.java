package com.waker.storage.signal;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Repository contract for proactive digests ({@code proactive_digests}).
 */
public interface ProactiveDigestRepository {

    void create(ProactiveDigestRecord record);

    Optional<ProactiveDigestRecord> findById(String id);

    Optional<ProactiveDigestRecord> findByIdAndUser(String id, String userId);

    Optional<ProactiveDigestRecord> findBySessionId(String sessionId);

    List<ProactiveDigestRecord> listByUser(String userId, int limit, int offset);

    List<ProactiveDigestRecord> listByProject(String projectId, String userId, int limit, int offset);

    List<ProactiveDigestRecord> listByDeliveryStatus(String deliveryStatus, int limit);

    int updateDeliveryStatus(String id, String deliveryStatus, Instant deliveredAt);

    int deleteByIdAndUser(String id, String userId);
}
