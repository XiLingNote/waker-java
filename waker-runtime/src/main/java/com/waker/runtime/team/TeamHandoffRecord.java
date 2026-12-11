package com.waker.runtime.team;

import java.time.Instant;
import java.util.Map;

/**
 * Immutable handoff entry tracking delegation, artifact transfer, and review feedback between employees.
 */
public record TeamHandoffRecord(
        String handoffId,
        String taskId,
        String subtaskId,
        String fromEmployeeId,
        String toEmployeeId,
        TeamHandoffType handoffType,
        Map<String, Object> payload,
        Instant createdAt) {

    public TeamHandoffRecord {
        payload = payload == null ? Map.of() : Map.copyOf(payload);
    }
}
