package com.waker.storage.run;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Storage contract for agent execution runs backed by the V001 {@code runs} table.
 */
public interface RunRepository {

    void upsert(RunRecord record);

    Optional<RunRecord> findById(String runId);

    /**
     * Lists runs belonging to {@code userId} whose effective timestamp is on or after {@code since},
     * ordered newest-first.
     */
    List<RunRecord> listByUserSince(String userId, Instant since);

    /**
     * Lists runs belonging to {@code userId} with optional status filter, ordered newest-first.
     */
    List<RunRecord> listByUserPaged(String userId, String statusFilter, int limit, int offset);

    /**
     * Counts runs belonging to {@code userId} matching the optional status filter.
     */
    long countByUser(String userId, String statusFilter);

    /**
     * Lists runs belonging to {@code userId} under {@code threadId}, ordered newest-first.
     */
    List<RunRecord> listByThreadAndUser(String threadId, String userId);

    /**
     * Resolves a user-supplied status filter into matching database status values.
     * Returns an empty list when no filtering should be applied ({@code null}, blank, or {@code "all"}).
     */
    static List<String> expandStatusFilter(String rawFilter) {
        if (rawFilter == null || rawFilter.isBlank()) {
            return List.of();
        }
        String normalized = rawFilter.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "all" -> List.of();
            case "completed", "success", "succeeded" -> List.of("completed", "success", "succeeded");
            case "failed", "error", "timeout" -> List.of("failed", "error", "timeout");
            case "running", "queued", "pending" -> List.of("running", "queued", "pending");
            case "interrupted", "approval_required", "cancelled", "canceled", "rejected" -> List.of(
                    "interrupted", "approval_required", "cancelled", "canceled", "rejected");
            default -> List.of(normalized);
        };
    }

    /**
     * Maps raw run status strings into canonical display statuses:
     * {@code completed}, {@code failed}, {@code running}, or {@code interrupted}.
     */
    static String canonicalStatus(String rawStatus) {
        if (rawStatus == null || rawStatus.isBlank()) {
            return "completed";
        }
        String normalized = rawStatus.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "completed", "success", "succeeded" -> "completed";
            case "failed", "error", "timeout" -> "failed";
            case "running", "queued", "pending" -> "running";
            case "interrupted", "approval_required", "cancelled", "canceled", "rejected" -> "interrupted";
            default -> normalized;
        };
    }
}
