package com.waker.storage.approval;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe in-memory implementation of {@link ToolApprovalRepository} with CAS transitions.
 * Uses {@link ConcurrentHashMap} and {@link ReentrantLock} without {@code synchronized} for virtual-thread safety.
 */
public class InMemoryToolApprovalRepository implements ToolApprovalRepository {

    private final ConcurrentHashMap<String, ToolApprovalRecord> store = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();

    @Override
    public void create(ToolApprovalRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Objects.requireNonNull(record.id(), "record.id must not be null");
        if (record.id().isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "approval id must not be blank");
        }

        writeLock.lock();
        try {
            if (store.containsKey(record.id())) {
                throw new WakerException(ErrorCode.CONFLICT, "Tool approval request already exists: " + record.id());
            }
            Instant now = record.createdAt() != null ? record.createdAt() : Instant.now();
            Instant updated = record.updatedAt() != null ? record.updatedAt() : now;
            Instant expiresAt = record.expiresAt() != null ? record.expiresAt() : now.plusSeconds(3600);
            ToolApprovalRecord normalized = new ToolApprovalRecord(
                    record.id(),
                    record.sessionId(),
                    record.runId(),
                    record.employeeId(),
                    record.userId(),
                    record.toolCallId(),
                    record.toolName(),
                    record.toolArgsJson() == null ? "{}" : record.toolArgsJson(),
                    (record.riskLevel() == null || record.riskLevel().isBlank()) ? "high" : record.riskLevel(),
                    (record.status() == null || record.status().isBlank()) ? "pending" : record.status(),
                    record.decidedBy(),
                    record.decisionNote() == null ? "" : record.decisionNote(),
                    expiresAt,
                    record.decidedAt(),
                    now,
                    updated);
            store.put(normalized.id(), normalized);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<ToolApprovalRecord> findById(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(store.get(id));
    }

    @Override
    public List<ToolApprovalRecord> listBySession(String sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        return store.values().stream()
                .filter(r -> Objects.equals(sessionId, r.sessionId()))
                .sorted(Comparator.comparing(
                                ToolApprovalRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed()
                        .thenComparing(ToolApprovalRecord::id, Comparator.reverseOrder()))
                .toList();
    }

    @Override
    public List<ToolApprovalRecord> listPendingByUser(String userId) {
        if (userId == null) {
            return List.of();
        }
        return store.values().stream()
                .filter(r -> Objects.equals(userId, r.userId()) && "pending".equals(r.status()))
                .sorted(Comparator.comparing(
                                ToolApprovalRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed()
                        .thenComparing(ToolApprovalRecord::id, Comparator.reverseOrder()))
                .toList();
    }

    @Override
    public List<ToolApprovalRecord> listExpiredPending(Instant now) {
        Instant cutoff = now == null ? Instant.now() : now;
        return store.values().stream()
                .filter(r -> "pending".equals(r.status())
                        && r.expiresAt() != null
                        && r.expiresAt().isBefore(cutoff))
                .sorted(Comparator.comparing(ToolApprovalRecord::expiresAt).thenComparing(ToolApprovalRecord::id))
                .toList();
    }

    @Override
    public int decide(
            String id,
            String expectedStatus,
            String newStatus,
            String decidedBy,
            String decisionNote,
            Instant decidedAt) {
        if (id == null || expectedStatus == null || newStatus == null) {
            return 0;
        }
        Instant ts = decidedAt == null ? Instant.now() : decidedAt;
        writeLock.lock();
        try {
            ToolApprovalRecord existing = store.get(id);
            if (existing == null || !Objects.equals(expectedStatus, existing.status())) {
                return 0;
            }
            ToolApprovalRecord updated = new ToolApprovalRecord(
                    existing.id(),
                    existing.sessionId(),
                    existing.runId(),
                    existing.employeeId(),
                    existing.userId(),
                    existing.toolCallId(),
                    existing.toolName(),
                    existing.toolArgsJson(),
                    existing.riskLevel(),
                    newStatus,
                    decidedBy,
                    decisionNote == null ? "" : decisionNote,
                    existing.expiresAt(),
                    ts,
                    existing.createdAt(),
                    ts);
            store.put(id, updated);
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int revokeApprovedBySession(
            String sessionId, String userId, String revokedBy, String reason, Instant revokedAt) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        Instant ts = revokedAt == null ? Instant.now() : revokedAt;
        String safeReason = reason == null ? "" : reason;
        boolean filterByUser = userId != null && !userId.isBlank();
        writeLock.lock();
        try {
            List<ToolApprovalRecord> toRevoke = new ArrayList<>();
            for (ToolApprovalRecord r : store.values()) {
                if (Objects.equals(sessionId, r.sessionId())
                        && "approved".equalsIgnoreCase(r.status())
                        && (!filterByUser || Objects.equals(userId, r.userId()))) {
                    toRevoke.add(r);
                }
            }
            for (ToolApprovalRecord r : toRevoke) {
                store.put(
                        r.id(),
                        new ToolApprovalRecord(
                                r.id(),
                                r.sessionId(),
                                r.runId(),
                                r.employeeId(),
                                r.userId(),
                                r.toolCallId(),
                                r.toolName(),
                                r.toolArgsJson(),
                                r.riskLevel(),
                                "revoked",
                                revokedBy,
                                safeReason,
                                r.expiresAt(),
                                r.decidedAt(),
                                r.createdAt(),
                                ts));
            }
            return toRevoke.size();
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int markExpired(Instant now) {
        Instant cutoff = now == null ? Instant.now() : now;
        writeLock.lock();
        try {
            List<ToolApprovalRecord> toExpire = new ArrayList<>();
            for (Map.Entry<String, ToolApprovalRecord> entry : store.entrySet()) {
                ToolApprovalRecord r = entry.getValue();
                if ("pending".equals(r.status())
                        && r.expiresAt() != null
                        && r.expiresAt().isBefore(cutoff)) {
                    toExpire.add(r);
                }
            }
            for (ToolApprovalRecord r : toExpire) {
                store.put(
                        r.id(),
                        new ToolApprovalRecord(
                                r.id(),
                                r.sessionId(),
                                r.runId(),
                                r.employeeId(),
                                r.userId(),
                                r.toolCallId(),
                                r.toolName(),
                                r.toolArgsJson(),
                                r.riskLevel(),
                                "expired",
                                r.decidedBy(),
                                r.decisionNote(),
                                r.expiresAt(),
                                r.decidedAt(),
                                r.createdAt(),
                                cutoff));
            }
            return toExpire.size();
        } finally {
            writeLock.unlock();
        }
    }
}
